package dev.wardenworks.anticheat.core;

import dev.wardenworks.anticheat.checks.Combat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Says what a flag looks like the way a person watching would: "Pretty sure it's Auto Build. They placed 18 blocks in a
 * second and looked in the exact same direction the whole time." Everything in it is counted. It only changes what staff
 * read: what gets caught, put back or kicked is the same with it off ("smart": false). Server thread only.
 */
public final class Smart {
	/** Client ticks it remembers. */
	private static final int KEEP = 200;
	private static final int MAX_ACTS = 600;
	/** Looked this far away (degrees) from the spot it clicked, or from the middle of a block it breaks. */
	private static final double AWAY = 30, AWAY_BLOCK = 60;
	/** A turn this big in one tick, with the view right back after, is no mouse. */
	private static final double SNAP = 45, BACK = 5;
	private static final long REPEATS_MS = 10_000, NOTES_MS = 60_000, TELL_MS = 10_000;
	/** Flags this close together are one thing that happened, not many. */
	private static final long ONE_THING_MS = 500;
	/** Points for being sure, and for a maybe. */
	private static final int SURE = 5, MIGHT = 2;

	enum Kind { PLACE, CRYSTAL, ANCHOR, HIT, CRYSTAL_HIT, DIG, CLICK }

	enum Group { MOVE, FIGHT, BLOCK, PACKET, ITEMS }

	/** One thing the player did. */
	static final class Act {
		final long tick;
		final Kind kind;
		/** What it did it to, to tell different ones apart. */
		final long target;
		/** From its eyes to what it acted on. */
		final @Nullable Vec3 aim;
		double off = 180;
		boolean seen;
		/** The exact 45 degree look it had, if it had one. */
		float @Nullable [] exact;
		/** Placed blocks: up or down from the feet, sideways from the player, right at someone else, what kind. */
		int up;
		double side;
		boolean atSomeone, web, hard, swapped;

		Act(long tick, Kind kind, long target, @Nullable Vec3 aim) {
			this.tick = tick;
			this.kind = kind;
			this.target = target;
			this.aim = aim;
		}

		void look(float[] l) {
			if (aim != null && aim.lengthSqr() > 1.0E-4) off = Math.min(off, angle(aim, dir(l)));
			seen = true;
			if (exact == null && exact(l[0]) && exact(l[1])) exact = l;
		}

		boolean away() {
			return seen && aim != null && off > (kind == Kind.DIG ? AWAY_BLOCK : AWAY);
		}
	}

	private static final class Tick {
		long n = -1;
		float[] look;
		double turn, moved;
		boolean ground;
	}

	private record Note(long ms, Group group, String type) {
	}

	/** A pattern: what it's called, what was counted, and the things only a cheat does. */
	record Pattern(String name, String base, List<String> tells, int acts) {
	}

	private final ArrayDeque<Act> acts = new ArrayDeque<>();
	private final Tick[] ticks = new Tick[KEEP];
	private final ArrayDeque<Note> notes = new ArrayDeque<>();
	/** Every way it looked this tick, the one from the tick before first. */
	private final List<float[]> looks = new ArrayList<>();
	long now;
	private @Nullable Vec3 feet;
	private double moved;
	private boolean ground = true, slotNow;
	/** When it last said it was on the ground, -1 before we know. */
	private long groundTick = -1;
	private double usualPing = -1;
	/** On Bedrock, or a Java version that doesn't say when its ticks are over. */
	private boolean translated;

	/** What staff heard lately: the name, how sure it was and when. */
	private final Map<String, long[]> told = new HashMap<>();
	private String text = "";
	private int textSure;
	private long toldAt = -TELL_MS, textAt = -TELL_MS, judgedAt = -TELL_MS;

	// ------------------------------------------------------------ what the player does

	private static boolean on(AcPlayer ac) {
		return AntiCheat.config.smart && !ac.fake && ac.skipReason == null && (ac.bed == null || ac.bed.wanted());
	}

	/** Every packet, before anything is done with it. */
	void seen(AcPlayer ac, Packet<?> packet) {
		if (!on(ac)) return;
		try {
			read(ac, packet);
		} catch (Throwable e) {
			// never in the way of the checks
			AntiCheat.bug("watching what a player does", e);
		}
	}

	private void read(AcPlayer ac, Packet<?> packet) {
		now = ac.clientTicks;
		ServerPlayer p = ac.conn.player;
		switch (packet) {
			case ServerboundMovePlayerPacket m -> {
				if (m.hasRotation() && Float.isFinite(m.getYRot(0)) && Float.isFinite(m.getXRot(0))) look(m.getYRot(0), m.getXRot(0));
				// (the answer to a teleport is no walking)
				if (m.hasPosition()) move(new Vec3(m.getX(0), m.getY(0), m.getZ(0)), !ac.expectEcho);
				if (!ac.expectEcho) ground(m.isOnGround());
			}
			case ServerboundSetCarriedItemPacket s -> slotNow = true;
			case ServerboundContainerClickPacket c -> act(Kind.CLICK, c.slotNum(), null);
			case ServerboundPlayerActionPacket a when a.getAction() == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK ->
					act(Kind.DIG, a.getPos().asLong(), Vec3.atCenterOf(a.getPos()).subtract(eye(p)));
			case ServerboundUseItemOnPacket u -> use(p, u);
			case Packet<?> h when Combat.isAttack(h) -> {
				int id = Combat.targetId(h);
				Entity e = p.level().getEntity(id);
				// (a crystal can be gone on the server already)
				if (e instanceof EndCrystal) act(Kind.CRYSTAL_HIT, id, null);
				else if (e instanceof LivingEntity) act(Kind.HIT, id, null);
			}
			default -> {
			}
		}
	}

	private Vec3 eye(ServerPlayer p) {
		return (feet != null ? feet : p.position()).add(0, p.getEyeHeight(), 0);
	}

	private void use(ServerPlayer p, ServerboundUseItemOnPacket u) {
		ItemStack held = p.getItemInHand(u.getHand());
		BlockPos on = u.getHitResult().getBlockPos();
		Vec3 aim = u.getHitResult().getLocation().subtract(eye(p));
		if (held.is(Items.END_CRYSTAL)) {
			act(Kind.CRYSTAL, on.asLong(), aim);
		} else if (held.is(Items.RESPAWN_ANCHOR) || held.is(Items.GLOWSTONE) || p.level().getBlockState(on).is(Blocks.RESPAWN_ANCHOR)) {
			act(Kind.ANCHOR, on.asLong(), aim);
		} else if (held.getItem() instanceof BlockItem) {
			BlockPos at = on.relative(u.getHitResult().getDirection());
			Act a = act(Kind.PLACE, at.asLong(), aim);
			Vec3 me = feet != null ? feet : p.position();
			a.up = at.getY() - Mth.floor(me.y + 1.0E-4);
			a.side = Math.max(Math.abs(at.getX() + 0.5 - me.x), Math.abs(at.getZ() + 0.5 - me.z));
			a.web = held.is(Items.COBWEB);
			a.hard = held.is(Items.OBSIDIAN) || held.is(Items.CRYING_OBSIDIAN) || held.is(Items.ENDER_CHEST) || held.is(Items.NETHERITE_BLOCK);
			a.swapped = slotNow;
			for (Player o : p.level().players()) a.atSomeone |= o != p && o.position().distanceToSqr(Vec3.atBottomCenterOf(at)) < 2.3 * 2.3;
		}
	}

	void look(float yaw, float pitch) {
		looks.add(new float[] {yaw, pitch});
		if (looks.size() > 40) looks.remove(1);
	}

	void move(Vec3 to, boolean walked) {
		if (walked && feet != null) moved += Math.min(100, Math.hypot(to.x - feet.x, to.z - feet.z));
		feet = to;
	}

	void ground(boolean on) {
		ground = on;
		if (on || groundTick < 0) groundTick = now;
	}

	Act act(Kind kind, long target, @Nullable Vec3 aim) {
		Act a = new Act(now, kind, target, aim);
		for (float[] l : looks) a.look(l);
		acts.add(a);
		if (acts.size() > MAX_ACTS) acts.poll();
		return a;
	}

	/** The client finished a tick. */
	void tickEnd(AcPlayer ac) {
		if (!on(ac)) return;
		int ping = ac.pingMs();
		// slow, so a spike stands out against it
		if (ping > 0) usualPing = usualPing < 0 ? ping : usualPing + (ping - usualPing) * 0.004;
		try {
			tickEnd(ac.clientTicks);
		} catch (Throwable e) {
			// never in the way of the checks
			AntiCheat.bug("watching what a player does", e);
		}
	}

	void tickEnd(long n) {
		now = n;
		Tick t = ticks[(int) (n % KEEP)];
		if (t == null) t = ticks[(int) (n % KEEP)] = new Tick();
		t.n = n;
		t.turn = 0;
		for (int i = 1; i < looks.size(); i++) t.turn = Math.max(t.turn, angle(dir(looks.get(i - 1)), dir(looks.get(i))));
		t.look = looks.isEmpty() ? null : looks.get(looks.size() - 1);
		t.moved = moved;
		t.ground = ground;
		// the game sends where it looks after what it did with that look
		for (var it = acts.descendingIterator(); it.hasNext();) {
			Act a = it.next();
			if (a.tick != n) break;
			for (float[] l : looks) a.look(l);
		}
		if (looks.size() > 1) looks.subList(0, looks.size() - 1).clear();
		moved = 0;
		slotNow = false;
		while (!acts.isEmpty() && n - acts.peek().tick >= KEEP) acts.poll();
	}

	// ------------------------------------------------------------ the verdict

	/** A flag. Returns what to tell staff about it now, or null when they've been told lately. */
	@Nullable String flagged(AcPlayer ac, Check c, String type, boolean force) {
		if (!on(ac)) return null;
		try {
			now = ac.clientTicks;
			int ping = ac.pingMs();
			translated = ac.bed != null && !ac.bed.tells();
			String lag = AntiCheat.froze() ? "the server froze for a moment"
					: usualPing > 0 && ping > usualPing * 2 && ping - usualPing > 100 ? "their ping jumped to " + ping
					: ac.onlineMillis() < 10_000 ? "they just joined" : null;
			return flagged(c, type, System.currentTimeMillis(), lag, force);
		} catch (Throwable e) {
			AntiCheat.bug("working out what a flag looks like", e);
			return null;
		}
	}

	@Nullable String flagged(Check c, String type, long ms, @Nullable String lag, boolean force) {
		Group g = group(c, type);
		notes.add(new Note(ms, g, type));
		while (notes.size() > 2000 || ms - notes.peek().ms > NOTES_MS) notes.poll();
		if (!force && ms - judgedAt < 250) return null;
		judgedAt = ms;
		Judged j = judge(c, g, type, ms, lag);
		if (j.sure >= textSure || ms - textAt > REPEATS_MS) {
			text = j.text;
			textSure = j.sure;
			textAt = ms;
		}
		long[] before = told.get(j.name);
		if (!force && (ms - toldAt < 1000 || before != null && ms - before[1] < TELL_MS && j.sure <= before[0])) return null;
		told.values().removeIf(x -> ms - x[1] >= TELL_MS);
		told.put(j.name, new long[] {j.sure, ms});
		toldAt = ms;
		return j.text;
	}

	/** The best answer so far, "" if there was no flag. */
	public String text() {
		return AntiCheat.config.smart ? text : "";
	}

	record Judged(String name, int sure, String text) {
	}

	/**
	 * One point for every time it happened in the last 10 seconds, 3 for something only a cheat does, 1 when they get
	 * flagged for other things too, 2 less while they lag. 5 is pretty sure, 2 might be. Once is never sure.
	 */
	private Judged judge(Check c, Group g, String type, long ms, @Nullable String lag) {
		boolean generic = GENERIC.contains(type);
		// what belongs to which tick is made up on the way here, so that says nothing
		Pattern p = translated ? null : pattern(c, g, type, generic);
		String name = p != null && generic ? p.name : type;

		int times = 0;
		long counted = Long.MIN_VALUE / 2;
		Map<String, Integer> kinds = new HashMap<>(), others = new LinkedHashMap<>();
		for (Note n : notes) {
			if (n.group == g && ms - n.ms <= REPEATS_MS) {
				kinds.merge(n.type, 1, Integer::sum);
				if (n.ms - counted >= ONE_THING_MS) {
					times++;
					counted = n.ms;
				}
			}
			if (!GENERIC.contains(n.type)) others.merge(n.type, 1, Integer::sum);
		}
		if (g == Group.MOVE && p == null) {
			// every way of staying up is the same cheat
			int up = 0;
			for (String k : kinds.keySet()) if (UP.contains(k)) up++;
			if (UP.contains(type) && up >= 3) name = "Fly";
			else if (generic) name = kinds.entrySet().stream().filter(e -> !GENERIC.contains(e.getKey())).max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(type);
		}
		others.remove(name);
		others.remove(type);
		if (name.equals("Fly")) others.keySet().removeAll(UP);
		List<String> also = others.entrySet().stream().filter(e -> e.getValue() >= 2).sorted((x, y) -> y.getValue() - x.getValue()).limit(2).map(Map.Entry::getKey).toList();

		boolean own = p != null && p.name.equals(name), tell = p != null && !p.tells.isEmpty();
		int points = times + (tell ? 3 : 0) + (also.isEmpty() ? 0 : 1) - (lag != null ? 2 : 0);
		int sure = times >= 2 && points >= SURE ? 2 : points >= MIGHT ? 1 : 0;
		// what was wrong is clear, which cheat isn't
		boolean unnamed = GENERIC.contains(name) && !own;
		if (unnamed) sure = Math.min(sure, 1);

		StringBuilder b = new StringBuilder();
		if (sure == 2) b.append("Pretty sure it's ").append(name);
		else if (sure == 1) b.append(unnamed ? "Might be a mod, can't tell which" : "Might be " + name);
		else b.append(unnamed ? "Not sure what this is" : "Maybe " + name);
		if (lag != null) b.append(", but ").append(lag).append(sure == 0 ? " so it's probably nothing" : "");
		else if (times == 1) b.append(", only happened once");
		b.append(". They ").append(own ? p.base : MEANING.getOrDefault(name, "did something the normal game doesn't do"));
		// one good reason says more than a list of them
		String more = tell ? " and " + p.tells.get(0) : g == Group.MOVE ? moving(name) : "";
		b.append(more.isEmpty() && times >= 3 ? ", and it keeps happening" : more);
		b.append('.');
		if (sure == 2 && !also.isEmpty()) b.append(" Also flagged for ").append(String.join(" and ", also)).append('.');
		return new Judged(name, sure, b.toString());
	}

	/** What it was busy with, as far as that says something about this flag. */
	private @Nullable Pattern pattern(Check c, Group g, String type, boolean generic) {
		if (g == Group.MOVE) return null;
		if (g == Group.ITEMS) return clicking(type);
		if (g == Group.PACKET && !generic) return null;
		List<Pattern> l = new ArrayList<>();
		boolean dig = c == Check.BREAK || c == Check.NUKER;
		if (!dig) {
			l.add(crystals());
			l.add(anchors());
			if (generic || g == Group.BLOCK) l.add(building());
		}
		if (g != Group.BLOCK) l.add(fighting());
		if (c != Check.PLACE && (generic || g == Group.BLOCK)) l.add(digging(type));
		Pattern best = null;
		for (Pattern p : l) {
			if (p == null) continue;
			if (!generic && p.name.equals(type)) return p;
			if (best == null || score(p) > score(best)) best = p;
		}
		// for a flag that already has a name only the sure signs count, like turning for every hit
		return best != null && !generic && best.tells.isEmpty() ? null : best;
	}

	private static int score(Pattern p) {
		return (p.tells.isEmpty() ? 0 : 1000) + p.acts;
	}

	private @Nullable Pattern building() {
		List<Act> l = last(100, Kind.PLACE);
		int n = l.size();
		if (n < 3) return null;
		int under = 0, around = 0, someone = 0, web = 0, swapped = 0;
		int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
		Set<Long> columns = new HashSet<>();
		for (Act a : l) {
			BlockPos at = BlockPos.of(a.target);
			if (a.up <= -1 && a.up >= -2 && a.side < 1.8) under++;
			if (a.hard && a.up >= -1 && a.up <= 1 && a.side >= 0.5 && a.side < 1.8) around++;
			if (a.atSomeone) someone++;
			if (a.web) web++;
			if (a.swapped) swapped++;
			low = Math.min(low, at.getY());
			high = Math.max(high, at.getY());
			columns.add(BlockPos.asLong(at.getX(), 0, at.getZ()));
		}
		double most = n * 0.6;
		String name = around >= most && l.get(n - 1).tick - l.get(0).tick <= 30 ? "Surround"
				: someone >= most ? web >= most ? "Auto Web" : "Auto Trap"
				: under >= most ? columns.size() <= 2 && high - low >= 2 ? "Tower" : "Scaffold"
				: "Auto Build";
		List<String> tells = tells(l);
		if (n >= 8 && n / time(l) >= 18) tells.add("never missed a tick");
		else if (n >= 5 && swapped >= n * 0.8) tells.add("switched to the block again for every one");
		return new Pattern(name, "placed " + n + " blocks " + in(l), tells, n);
	}

	private @Nullable Pattern crystals() {
		List<Act> placed = last(60, Kind.CRYSTAL), hit = last(60, Kind.CRYSTAL_HIT);
		if (placed.size() + hit.size() < 4 || hit.isEmpty()) return null;
		List<Act> all = last(60, Kind.CRYSTAL, Kind.CRYSTAL_HIT);
		return new Pattern("Auto Crystal", "placed " + placed.size() + " crystals and hit " + hit.size() + " " + in(all), tells(all), all.size());
	}

	private @Nullable Pattern anchors() {
		List<Act> l = last(60, Kind.ANCHOR);
		if (l.size() < 3) return null;
		return new Pattern("Anchor Macro", "clicked anchors " + l.size() + " times " + in(l), tells(l), l.size());
	}

	private @Nullable Pattern fighting() {
		List<Act> l = last(100, Kind.HIT);
		int n = l.size();
		if (n < 2) return null;
		Set<Long> who = new HashSet<>();
		for (Act a : l) who.add(a.target);
		List<String> tells = tells(l);
		if (n >= 6) {
			long gap = l.get(n - 1).tick - l.get(n - 2).tick;
			boolean same = gap >= 4;
			for (int i = n - 5; i < n - 1; i++) same &= l.get(i).tick - l.get(i - 1).tick == gap;
			if (same) tells.add("waited exactly " + gap + " ticks between hits");
		}
		return new Pattern("Kill Aura", "hit " + (who.size() > 1 ? who.size() + " targets " : "") + n + " times " + in(l), tells, n);
	}

	private @Nullable Pattern digging(String type) {
		List<Act> l = last(40, Kind.DIG);
		Set<Long> blocks = new HashSet<>();
		Map<Long, Integer> perTick = new HashMap<>();
		int most = 0;
		for (Act a : l) if (blocks.add(a.target)) most = Math.max(most, perTick.merge(a.tick, 1, Integer::sum));
		if (blocks.size() < 4) return null;
		List<String> tells = tells(l);
		if (most >= 3) tells.add("hit " + most + " of them at the same moment");
		if (tells.isEmpty() && !type.equals("Fast Break")) return null;
		return new Pattern(tells.isEmpty() ? type : "Nuker", "started breaking " + blocks.size() + " blocks " + in(l), tells, l.size());
	}

	private @Nullable Pattern clicking(String type) {
		List<Act> l = last(40, Kind.CLICK);
		if (l.size() < 2) return null;
		List<String> tells = new ArrayList<>();
		if (l.size() >= 6 && l.size() / time(l) >= 20) tells.add("clicked faster than anyone can");
		return new Pattern(type.equals("Inventory Click") ? "Inventory Mod" : type, "moved items " + l.size() + " times " + in(l) + " with no inventory open", tells, l.size());
	}

	/** Where it looked while doing these: the things no mouse does. */
	private List<String> tells(List<Act> l) {
		List<String> out = new ArrayList<>();
		int exact = 0, away = 0, aimed = 0, snaps = 0;
		float[] look = null;
		boolean one = true;
		long lastSnap = -1;
		for (Act a : l) {
			if (a.exact != null) {
				exact++;
				if (look == null) look = a.exact;
				else one &= Mth.wrapDegrees(look[0] - a.exact[0]) == 0 && look[1] == a.exact[1];
			}
			if (a.aim != null && a.seen) aimed++;
			if (a.away()) away++;
			if (a.tick != lastSnap && snapped(a.tick)) {
				snaps++;
				lastSnap = a.tick;
			}
		}
		int n = l.size();
		if (away >= 3 && away * 2 >= aimed) out.add(away == aimed ? "didn't look at any of them" : "didn't look at " + away + " of them");
		if (snaps >= 2 && snaps * 4 >= n) out.add("flicked away and right back " + snaps + " times");
		if (n >= 3 && exact >= n * 0.9) {
			out.add(one ? "looked in the exact same direction the whole time" : "only looked in perfect 45 degree steps");
		}
		return out;
	}

	/** Turned far away in this tick and back to where it looked before within 3. */
	private boolean snapped(long n) {
		Tick before = at(n - 1), t = at(n);
		if (before == null || t == null || before.look == null || t.look == null || t.turn < SNAP) return false;
		for (int i = 0; i <= 3; i++) {
			Tick a = at(n + i);
			if (a != null && a.look != null && angle(dir(before.look), dir(a.look)) < BACK) return true;
		}
		return false;
	}

	/** How fast they go or how long they've been up, for the cheats that are about that. */
	private String moving(String name) {
		if (UP.contains(name)) {
			long air = groundTick < 0 ? 0 : now - groundTick;
			if (air >= 30) return " and didn't touch the ground for " + time(air);
		} else if (FAST.contains(name)) {
			double sum = 0;
			int n = 0;
			for (long i = now - 1; i >= now - 20; i--) {
				Tick t = at(i);
				if (t == null) break;
				sum += t.moved;
				n++;
			}
			long speed = n >= 10 ? Math.round(sum / n * 20) : 0;
			if (speed >= 3) return ", about " + speed + " blocks a second";
		}
		return "";
	}

	// ------------------------------------------------------------ small things

	private List<Act> last(int span, Kind... kinds) {
		List<Kind> want = List.of(kinds);
		List<Act> out = new ArrayList<>();
		for (Act a : acts) if (now - a.tick < span && want.contains(a.kind)) out.add(a);
		return out;
	}

	private @Nullable Tick at(long n) {
		if (n < 0) return null;
		Tick t = ticks[(int) (n % KEEP)];
		return t != null && t.n == n ? t : null;
	}

	/** Seconds from the first to the last, both included. */
	private static double time(List<Act> l) {
		return (l.get(l.size() - 1).tick - l.get(0).tick + 1) / 20.0;
	}

	private static String in(List<Act> l) {
		return "in " + time(l.get(l.size() - 1).tick - l.get(0).tick + 1);
	}

	/** Ticks the way you'd say it: "a second", "3 seconds". */
	static String time(long ticks) {
		if (ticks <= 2) return "a split second";
		if (ticks < 8) return "a quarter second";
		if (ticks < 15) return "half a second";
		long s = Math.round(ticks / 20.0);
		return s <= 1 ? "a second" : s + " seconds";
	}

	private static Vec3 dir(float[] look) {
		return Vec3.directionFromRotation(look[1], look[0]);
	}

	private static double angle(Vec3 a, Vec3 b) {
		return Math.toDegrees(Math.acos(Mth.clamp(a.normalize().dot(b.normalize()), -1, 1)));
	}

	private static boolean exact(float deg) {
		return Math.abs(deg - Math.rint(deg / 45.0) * 45.0) < 1.0E-4;
	}

	static Group group(Check c, String type) {
		return switch (c) {
			case MOVEMENT, FLY, SPEED, VELOCITY, GROUND, TIMER, SPRINT, VEHICLE -> Group.MOVE;
			case REACH, AIM, MULTI, SWING, GHOST, BUSY -> Group.FIGHT;
			case WALL -> type.equals("Hit Through Wall") ? Group.FIGHT : Group.BLOCK;
			case PLACE, BREAK, NUKER -> Group.BLOCK;
			case INVENTORY -> Group.ITEMS;
			default -> FIGHTING.contains(type) ? Group.FIGHT : type.equals("Fast Break") ? Group.BLOCK : Group.PACKET;
		};
	}

	/** Names that say what was wrong but not which cheat did it: what the player was busy with tells more. */
	static final Set<String> GENERIC = Set.of("Packet Order", "Extra Move", "Multitask", "Multi Place", "Slot Spam", "Action In Menu", "Movement", "Fast Break",
			"Scaffold", "Ghost Hand", "Wrong Side", "Air Place", "Block Reach", "No Entity Trace", "No Mining Trace", "Inventory Click");
	/** Named after a fight even when it was the packets that were wrong. */
	private static final Set<String> FIGHTING = Set.of("Kill Aura", "Auto Block", "Auto Crystal", "Anchor Macro", "Criticals", "Mace Damage", "Arrow Damage", "Attribute Swap");
	private static final Set<String> UP = Set.of("Fly", "Hover", "Glide", "Air Jump", "High Jump", "Air Stop", "Elytra Fly", "Fly Speed", "Boat Fly", "Vehicle Fly", "Lag Fly");
	private static final Set<String> FAST = Set.of("Speed", "Air Speed", "Bhop", "No Slow", "Keep Sprint", "Omni Sprint", "Anti Slowness", "Fast Swim", "Elytra Speed",
			"Boat Speed", "Vehicle Speed", "Long Jump", "Jesus", "Trident Boost");

	/** What each one means, said after "They", for flags where counting says nothing more. */
	static final Map<String, String> MEANING = Map.ofEntries(
			Map.entry("Fly", "flew without being allowed to"),
			Map.entry("Hover", "stayed up in the air"),
			Map.entry("Glide", "fell slower than you can"),
			Map.entry("Air Jump", "jumped again in mid-air"),
			Map.entry("High Jump", "jumped higher than you can"),
			Map.entry("Long Jump", "jumped further than you can"),
			Map.entry("Air Stop", "stopped dead in mid-air"),
			Map.entry("Fast Fall", "fell faster than you can"),
			Map.entry("Elytra Fly", "kept an elytra up with no rockets or dive"),
			Map.entry("Elytra Speed", "flew an elytra too fast"),
			Map.entry("Fly Speed", "flew faster than it's set to"),
			Map.entry("Jesus", "walked on water or lava"),
			Map.entry("Fast Swim", "moved through water or lava too fast"),
			Map.entry("Fast Climb", "went up a ladder or vine too fast"),
			Map.entry("Spider", "climbed up a wall"),
			Map.entry("Step", "went up a block without jumping"),
			Map.entry("Reverse Step", "dropped down a block in one go"),
			Map.entry("Safe Walk", "stopped at an edge without sneaking"),
			Map.entry("Phase", "went through a block"),
			Map.entry("Click TP", "jumped to another spot in one go"),
			Map.entry("Teleport", "jumped to another spot in one go"),
			Map.entry("Movement", "ended up where walking doesn't take you"),
			Map.entry("Speed", "moved too fast"),
			Map.entry("Air Speed", "moved too fast in the air"),
			Map.entry("Bhop", "hopped along too fast"),
			Map.entry("No Slow", "didn't slow down while eating, blocking or sneaking"),
			Map.entry("Keep Sprint", "kept sprinting when that has to stop"),
			Map.entry("Omni Sprint", "sprinted sideways or backwards"),
			Map.entry("Blind Sprint", "sprinted while blind"),
			Map.entry("Hungry Sprint", "sprinted with no food left"),
			Map.entry("Anti Slowness", "ignored slowness"),
			Map.entry("Anti Levitation", "ignored levitation"),
			Map.entry("Anti Water Push", "didn't get moved by flowing water"),
			Map.entry("No Push", "didn't get pushed by players or mobs"),
			Map.entry("Velocity", "didn't take knockback"),
			Map.entry("No Fall", "said they were on the ground to skip fall damage"),
			Map.entry("Trident Boost", "went further with riptide than it goes"),
			Map.entry("Boat Fly", "flew a boat"),
			Map.entry("Boat Speed", "drove a boat too fast"),
			Map.entry("Vehicle Fly", "flew what they ride"),
			Map.entry("Vehicle Speed", "rode faster than that animal goes"),
			Map.entry("Lag Fly", "held their game back in mid-air to fall slower"),
			Map.entry("Entity Control", "steered something you can't steer"),
			Map.entry("Timer", "ran the game faster than normal"),
			Map.entry("Blink", "held their moves back and sent them all at once"),
			Map.entry("Reach", "hit from too far away"),
			Map.entry("Hitboxes", "hit next to the target"),
			Map.entry("Kill Aura", "hit in a way you can't by hand"),
			Map.entry("Multi Aura", "hit more than one target at once"),
			Map.entry("Hit Through Wall", "hit through blocks"),
			Map.entry("No Swing", "hit without moving their arm"),
			Map.entry("Hit While Using", "hit while eating or drawing a bow"),
			Map.entry("Auto Block", "hit with the shield still up"),
			Map.entry("Criticals", "faked a tiny jump for a critical hit"),
			Map.entry("Mace Damage", "faked a fall for more mace damage"),
			Map.entry("Arrow Damage", "faked a run-up for stronger arrows"),
			Map.entry("Attribute Swap", "switched items in the middle of a hit"),
			Map.entry("Auto Crystal", "used crystals in a way you can't by hand"),
			Map.entry("Anchor Macro", "used anchors in a way you can't by hand"),
			Map.entry("Auto Totem", "moved a totem over in a way you can't by hand"),
			Map.entry("Offhand", "swapped their offhand in a way you can't by hand"),
			Map.entry("Auto Armor", "put armor on in a way you can't by hand"),
			Map.entry("Chest Swap", "swapped elytra and chestplate in a way you can't by hand"),
			Map.entry("Chest Stealer", "emptied a chest in a way you can't by hand"),
			Map.entry("Inventory Cleaner", "threw items out in a way you can't by hand"),
			Map.entry("Inventory Click", "moved items with no inventory open"),
			Map.entry("Fast Bow", "shot a bow too fast"),
			Map.entry("Fast Use", "used items too fast"),
			Map.entry("Multitask", "did two things at once"),
			Map.entry("Multi Place", "placed more than one block at once"),
			Map.entry("Fast Break", "broke blocks too fast"),
			Map.entry("Instant Rebreak", "broke a block again in no time"),
			Map.entry("Haste", "mined as if they had haste"),
			Map.entry("Anti Fatigue", "ignored mining fatigue"),
			Map.entry("Nuker", "broke blocks they didn't look at"),
			Map.entry("Scaffold", "placed blocks they didn't look at"),
			Map.entry("Ghost Hand", "clicked blocks through a wall"),
			Map.entry("Block Reach", "clicked blocks too far away"),
			Map.entry("No Entity Trace", "placed through a mob or player"),
			Map.entry("No Mining Trace", "mined through a mob or player"),
			Map.entry("Air Place", "placed a block against nothing"),
			Map.entry("Liquid Interact", "placed a block against water or lava"),
			Map.entry("Wrong Side", "clicked a side of a block they can't see"),
			Map.entry("Packet Order", "did things in an order the game never does"),
			Map.entry("Extra Move", "moved twice in one tick"),
			Map.entry("Action In Menu", "did things with a menu open"),
			Map.entry("Slot Spam", "switched hotbar slots like a macro"),
			Map.entry("Sprint Spam", "started sprinting again and again"),
			Map.entry("Anti Hunger", "hid their sprint to save food"),
			Map.entry("Bad Rotation", "looked further up or down than you can"),
			Map.entry("Bad Slot", "picked a hotbar slot that doesn't exist"),
			Map.entry("Fake Flying", "said they fly without being allowed to"),
			Map.entry("No Rotate", "didn't turn when a teleport turned them"),
			Map.entry("No Teleport", "ignored a teleport"),
			Map.entry("Ping Spoof", "didn't answer pings, to look laggy"),
			Map.entry("Packet Spam", "sent far too many packets"));
}
