package dev.wardenworks.anticheat.core;

import dev.wardenworks.anticheat.checks.Combat;
import dev.wardenworks.anticheat.core.Explain.Fact;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.EnderChestBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Says what a flag looks like the way a person watching would: "Pretty sure it's Scaffold. They placed 19 blocks under
 * themselves in 3 seconds and didn't look at 18 of them." Everything in it is counted, and what the names mean is in {@link
 * Explain}. It only changes what staff read: what gets caught, put back or kicked is the same with it off ("smart": false).
 * Server thread only.
 */
public final class Smart {
	/** Client ticks it remembers. */
	private static final int KEEP = 200;
	private static final int MAX_ACTS = 600;
	/** Looked this far away (degrees) from the spot it clicked, or from the middle of a block it breaks. */
	private static final double AWAY = 30, AWAY_BLOCK = 60;
	/** A turn this big in one tick, with the view right back after, is no mouse. */
	private static final double SNAP = 45, BACK = 5;
	/** How far back it counts how often something happened. Things that need an occasion (a totem popping) get longer. */
	private static final long REPEATS_MS = 10_000, RARE_MS = 300_000;
	/** Other flags this recent make it surer. */
	private static final long NOTES_MS = 60_000;
	/** Staff hear the same thing this often at most, and every 20 and then 40 seconds when it goes on. */
	private static final long TELL_MS = 10_000;
	/** Flags this close together are one thing that happened, not many. */
	private static final long ONE_THING_MS = 500;
	/** Nothing for this long, and the next one is a new round. */
	private static final long ROUND_MS = 60_000;
	/** Flags of one kind this close together get the same words. */
	private static final long SAME_WORDS_MS = 250;
	/** How long the surest one stands for a player, and for a replay (that's the last 20 seconds). */
	private static final long BEST_MS = 600_000, CLIP_MS = 20_000;
	/** Points for being sure, and for a maybe. */
	private static final int SURE = 5, MIGHT = 2;
	/** As long as a part should get. */
	private static final int LONG = 120;

	enum Kind { PLACE, CRYSTAL, ANCHOR, OPEN, TOUCH, HIT, CRYSTAL_HIT, DIG }

	enum Group { MOVE, FIGHT, BLOCK, PACKET, ITEMS, BOT }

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
		/** Clicks: what it is, "chest". */
		String what = "block";
		/** What the checks said about it: not looked at, or only just past it. Hits: through a wall, how far away, and on a player. */
		boolean missed, near, walled, player;
		double far;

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
		long ms;
	}

	/**
	 * What they were busy with: what it's called, what was counted, if there was something in it that only a cheat does, and
	 * why (null: the usual reason). guess: that's what they did, but nothing about it is odd.
	 */
	record Pattern(String name, String text, boolean tell, int acts, @Nullable String why, boolean guess) {
		/** The flag itself says it isn't normal. */
		Pattern certain() {
			return new Pattern(name, text, tell, acts, why, false);
		}
	}

	/** Something only a cheat does, and why nobody does that by hand (null: what's always said about that cheat). */
	private record Tell(String text, @Nullable String why) {
	}

	/** Every flag of one kind so far. */
	private static final class Past {
		private static final int RING = 24;
		final Check check;
		final String type;
		final Group group;
		/** When it happened, the last ones. Flags close together are one time. */
		final long[] at = new long[RING];
		int times;
		/** This round: since when, how many flags and separate times, and the biggest number of its kind. */
		long start, last = Long.MIN_VALUE / 2;
		int flags, moments;
		double most;
		String unit = "";
		/** How many rounds, and when the one before this ended. */
		int rounds;
		long before;
		/** The last words for it, and when that was. */
		@Nullable Says said;
		long saidAt;
		String name;

		Past(Check check, String type) {
			this.check = check;
			this.type = this.name = type;
			this.group = Explain.about(check, type).group();
		}

		void flagged(long ms, Fact f) {
			if (ms - last > ROUND_MS) {
				before = last;
				rounds++;
				start = ms;
				flags = moments = 0;
				unit = "";
			}
			if (moments == 0 || ms - at[(times - 1) % RING] >= ONE_THING_MS) {
				at[times++ % RING] = ms;
				moments++;
			}
			flags++;
			most = f.unit().equals(unit) ? Math.max(most, f.value()) : f.value();
			unit = f.unit();
			last = ms;
		}

		int since(long ms) {
			int n = 0;
			for (int i = Math.max(0, times - RING); i < times; i++) if (at[i % RING] >= ms) n++;
			return n;
		}
	}

	/** The surest words of the last while. */
	private record Kept(Says says, long ms) {
		static final Kept NONE = new Kept(Says.NOTHING, Long.MIN_VALUE / 2);

		Kept or(Says s, long at, long keep) {
			return s.sure() >= says.sure() || at - ms > keep ? new Kept(s, at) : this;
		}
	}

	private final ArrayDeque<Act> acts = new ArrayDeque<>();
	private final Tick[] ticks = new Tick[KEEP];
	/** Every way it looked this tick, the one from the tick before first. */
	private final List<float[]> looks = new ArrayList<>();
	long now;
	private @Nullable Vec3 feet;
	private double moved;
	private boolean slotNow;
	/** When and how high up it last said it was on the ground, -1 before we know. */
	private long groundTick = -1;
	private double groundY;
	private double usualPing = -1;
	/** On Bedrock, or a Java version that doesn't say when its ticks are over. */
	private boolean translated;
	boolean bedrock;
	/** What the player is busy with right now ("eating"), for the flags where that matters. */
	@Nullable String doing;

	/** Every kind of flag so far, by check and name. */
	private final Map<String, Past> past = new HashMap<>();
	/** What the last flag looks like, and the surest one lately. */
	private Says last = Says.NOTHING;
	private Kept best = Kept.NONE, clip = Kept.NONE;
	/** What staff heard lately, by name: how sure it was, when, and how often already. */
	private final Map<String, long[]> told = new HashMap<>();
	private long toldAt = -TELL_MS, sureAt = -TELL_MS;

	/** Who got flagged for what lately. When it hits several players at once it can be the server. */
	static final Map<String, Map<Object, Long>> EVERYONE = new HashMap<>();
	/** This many others look like the server: 2, or one in 20 when more are on. Three cheaters out of a hundred players are just that. */
	static int crowd = 2;
	private final Object me = new Object();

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
			case ServerboundPlayerActionPacket a when a.getAction() == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK ->
					act(Kind.DIG, a.getPos().asLong(), Vec3.atCenterOf(a.getPos()).subtract(eye(p)));
			case ServerboundUseItemOnPacket u -> use(p, u);
			case Packet<?> h when Combat.isAttack(h) -> {
				int id = Combat.targetId(h);
				Entity e = p.level().getEntity(id);
				// (a crystal can be gone on the server already)
				if (e instanceof EndCrystal) act(Kind.CRYSTAL_HIT, id, null);
				else if (e instanceof LivingEntity) act(Kind.HIT, id, null).player = e instanceof Player;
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
		// (never loads a place just to look at it)
		BlockState state = p.level().isLoaded(on) ? p.level().getBlockState(on) : Blocks.AIR.defaultBlockState();
		Block block = state.getBlock();
		Vec3 aim = u.getHitResult().getLocation().subtract(eye(p));
		// a chest or a door opens whatever they hold, unless they sneak with something in their hands
		boolean uses = !p.isSecondaryUseActive() || p.getMainHandItem().isEmpty() && p.getOffhandItem().isEmpty();
		String box = block instanceof ChestBlock || block instanceof EnderChestBlock ? "chest" : block instanceof BarrelBlock ? "barrel" : block instanceof ShulkerBoxBlock ? "shulker box" : null;
		if (uses && box != null) {
			act(Kind.OPEN, on.asLong(), aim).what = box;
		} else if (uses && (block instanceof DoorBlock || block instanceof TrapDoorBlock || block instanceof FenceGateBlock || block instanceof ButtonBlock || block instanceof LeverBlock || block instanceof BedBlock
				|| state.getMenuProvider(p.level(), on) != null)) {
			act(Kind.TOUCH, on.asLong(), aim);
		} else if (held.is(Items.END_CRYSTAL)) {
			act(Kind.CRYSTAL, on.asLong(), aim);
		} else if (held.is(Items.RESPAWN_ANCHOR) || block == Blocks.RESPAWN_ANCHOR) {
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
		} else {
			act(Kind.TOUCH, on.asLong(), aim);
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
		if (!on && groundTick >= 0) return;
		groundTick = now;
		if (feet != null) groundY = feet.y;
	}

	/** Something holds them up: water, a ladder, an elytra, a horse. So they're not hanging in the air. at: where a horse has them. */
	void held(@Nullable Vec3 at) {
		if (at != null) feet = at;
		ground(true);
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
			tickEnd(ac.clientTicks, System.currentTimeMillis());
			ServerPlayer p = ac.conn.player;
			if (p.isPassenger()) held(p.position());
			else if (groundTick != now && (p.isInWater() || p.isInLava() || p.isFallFlying() || p.getAbilities().flying || p.hasEffect(MobEffects.LEVITATION) || p.onClimbable())) held(null);
		} catch (Throwable e) {
			// never in the way of the checks
			AntiCheat.bug("watching what a player does", e);
		}
	}

	void tickEnd(long n, long ms) {
		now = n;
		Tick t = ticks[(int) (n % KEEP)];
		if (t == null) t = ticks[(int) (n % KEEP)] = new Tick();
		t.n = n;
		t.turn = 0;
		for (int i = 1; i < looks.size(); i++) t.turn = Math.max(t.turn, angle(dir(looks.get(i - 1)), dir(looks.get(i))));
		t.look = looks.isEmpty() ? null : looks.get(looks.size() - 1);
		t.moved = moved;
		t.ms = ms;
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

	/** A flag, {@code detail} is what the check wrote about it. Returns what to tell staff now, or null when they've been told lately. */
	@Nullable Says flagged(AcPlayer ac, Check c, String type, String detail, boolean force) {
		last = Says.NOTHING;
		if (!AntiCheat.config.smart) return null;
		try {
			if (!on(ac)) return null;
			now = ac.clientTicks;
			translated = ac.bed != null && !ac.bed.tells();
			bedrock = ac.bed != null && ac.bed.geyser();
			doing = doing(ac.conn.player, type);
			crowd = Math.max(2, AntiCheat.server == null ? 0 : AntiCheat.server.getPlayerCount() / 20);
			int ping = ac.pingMs();
			// (not answering is what makes the ping go up for Ping Spoof)
			String lag = AntiCheat.froze() ? "The server froze right then"
					: usualPing > 0 && ping > usualPing * 2 && ping - usualPing > 100 && c != Check.PONG ? "Their ping jumped to " + ping + " right then"
					: ac.onlineMillis() < 10_000 ? "They only just joined" : null;
			return flagged(c, type, detail, System.currentTimeMillis(), lag, force);
		} catch (Throwable e) {
			// never in the way of the checks
			AntiCheat.bug("working out what a flag looks like", e);
			return null;
		}
	}

	@Nullable Says flagged(Check c, String flag, String detail, long ms, @Nullable String lag, boolean force) {
		Act click = clicked();
		String type = reallyFor(c, flag, click);
		Fact f = Explain.read(c, type, detail, doing, click);
		Past p = past.computeIfAbsent(c.id + ' ' + type, k -> new Past(c, type));
		p.flagged(ms, f);
		mark(c, flag, f);
		int others = others(type, ms);
		if (!force && p.said != null && ms - p.saidAt < SAME_WORDS_MS) {
			last = p.said;
			return null;
		}
		Says s = judge(p, f, detail, ms, lag, others);
		p.said = last = s;
		p.saidAt = ms;
		p.name = s.name();
		best = best.or(s, ms, BEST_MS);
		clip = clip.or(s, ms, CLIP_MS);

		long[] before = told.get(s.name());
		boolean known = before != null && s.sure() <= before[0];
		if (!force && (ms - toldAt < 1000 || known && ms - before[1] < TELL_MS << Math.min(2, before[2])
				// they just heard something sure, a maybe on top only gets in the way
				|| s.sure() < Says.MIGHT && ms - sureAt < TELL_MS)) return null;
		told.values().removeIf(x -> ms - x[1] >= ROUND_MS);
		told.put(s.name(), new long[] {known ? before[0] : s.sure(), ms, known ? before[2] + 1 : 0});
		toldAt = ms;
		if (s.sure() == Says.SURE) sureAt = ms;
		return s;
	}

	/** What the last flag looks like. */
	public Says says() {
		return AntiCheat.config.smart ? last : Says.NOTHING;
	}

	/** What the player looks like all in all: the surest one of the last 10 minutes. */
	public Says best() {
		return AntiCheat.config.smart ? best.says : Says.NOTHING;
	}

	/** The same for a replay, that's about the last 20 seconds. "" when there was nothing. */
	public String text() {
		return text(System.currentTimeMillis());
	}

	String text(long ms) {
		return AntiCheat.config.smart && ms - clip.ms <= CLIP_MS + 5000 ? clip.says.text() : "";
	}

	/** Forgets their flags so far, so the next one counts as the first again. What they're doing right now stays. */
	public void forget() {
		past.clear();
		told.clear();
		toldAt = sureAt = -TELL_MS;
		last = Says.NOTHING;
		best = clip = Kept.NONE;
		for (Act a : acts) {
			a.missed = a.near = a.walled = false;
			a.far = 0;
		}
		for (Map<Object, Long> m : EVERYONE.values()) m.remove(me);
	}

	/** The checks call every click that isn't where they looked Scaffold, and a hit on a crystal Kill Aura. */
	private String reallyFor(Check c, String type, @Nullable Act click) {
		if (type.equals("Kill Aura")) {
			Act hit = hit();
			return hit != null && hit.kind == Kind.CRYSTAL_HIT ? "Auto Crystal" : type;
		}
		if (c != Check.PLACE || !type.equals("Scaffold") || click == null) return type;
		return switch (click.kind) {
			case OPEN -> "Chest Aura";
			case TOUCH -> "Auto Interact";
			case CRYSTAL -> "Auto Crystal";
			case ANCHOR -> "Anchor Macro";
			default -> type;
		};
	}

	/** Notes on the hit or the block it's about what the check said. */
	private void mark(Check c, String flag, Fact f) {
		boolean place = c == Check.PLACE && flag.equals("Scaffold");
		if (!place && c != Check.AIM && c != Check.REACH && c != Check.WALL) return;
		for (var it = acts.descendingIterator(); it.hasNext();) {
			Act a = it.next();
			if (now - a.tick > 1) return;
			boolean hit = a.kind == Kind.HIT || a.kind == Kind.CRYSTAL_HIT;
			if (place && !hit && a.kind != Kind.DIG && !a.missed && !a.near) {
				a.near = f.value() > 0 && f.value() < 0.5;
				a.missed = !a.near;
			} else if (hit && flag.equals("Kill Aura") && c == Check.AIM && !a.missed) a.missed = true;
			else if (hit && c == Check.REACH && a.far == 0) a.far = f.value();
			else if (hit && flag.equals("Hit Through Wall") && !a.walled) a.walled = true;
			else continue;
			return;
		}
	}

	/** How many others got flagged for the same thing in the last minute. */
	private int others(String type, long ms) {
		Map<Object, Long> m = EVERYONE.computeIfAbsent(type, k -> new HashMap<>());
		m.values().removeIf(x -> ms - x > NOTES_MS);
		m.put(me, ms);
		return m.size() - 1;
	}

	/**
	 * One point for every time it happened in the last 10 seconds (5 minutes for things that need an occasion), 3 for
	 * something only a cheat does, 1 when they get flagged for other things too, 1 when it keeps coming back and up to 4 when
	 * it just goes on. 2 less while they lag or when others get the same flag (the server can do a lot, but not what only a
	 * cheat does), 1 less when it was only just too much. 5 is pretty sure, 2 might be. Once is never sure.
	 */
	private Says judge(Past p, Fact f, String detail, long ms, @Nullable String lag, int others) {
		// what belongs to which tick is made up on the way here from some versions, so that says nothing
		Pattern busy = translated ? null : pattern(p, detail);
		String name = busy != null ? busy.name : family(p, ms);
		boolean vague = Explain.VAGUE.contains(name), tell = busy != null && busy.tell, bot = p.group == Group.BOT;
		if (others < crowd || tell || bot) others = 0;

		List<Past> same = new ArrayList<>(), rest = new ArrayList<>();
		for (Past q : past.values()) {
			(q == p || q.type.equals(p.type) || q.type.equals(name) || q.name.equals(name) || name.equals(FAMILY.get(q.type)) ? same : rest).add(q);
		}
		int times = times(same, ms - (bot || RARE.contains(name) ? RARE_MS : REPEATS_MS));
		List<String> also = also(rest, ms);

		// (one bot flag already goes by a lot of blocks)
		int points = times * (bot ? 2 : 1) + (tell ? 3 : 0) + (also.isEmpty() ? 0 : 1) + (p.rounds > 2 ? 1 : 0)
				+ (lag != null ? 0 : p.moments >= 24 ? 4 : p.moments >= 12 ? 3 : p.moments >= 6 ? 1 : 0)
				- (lag != null ? 2 : 0) - (others > 0 ? 2 : 0) - (f.tiny() ? 1 : 0);
		int sure = (times >= 2 || p.moments >= 12) && points >= SURE ? Says.SURE : points >= MIGHT ? Says.MIGHT : vague ? Says.NO_IDEA : Says.MAYBE;
		// what was wrong is clear, which cheat isn't
		if (busy != null && busy.guess || vague && !ONLY_CHEATS.contains(name) || busy == null && Explain.shaky(name, detail)) sure = Math.min(sure, Says.MIGHT);

		String often = STEADY.contains(p.type) ? goesOn(same, ms) : often(p);
		String main = busy != null ? busy.text : words(name, p, f, often);
		StringBuilder did = new StringBuilder("They ").append(main).append('.');
		if (main.indexOf(". ") < 0) {
			for (String m : more(p, busy, same, sure >= Says.MIGHT ? also : List.of(), !often.isEmpty() && main.contains(often), ms)) {
				if (did.length() + m.length() >= LONG) continue;
				did.append(' ').append(m);
				break;
			}
		}
		String why = busy != null && busy.why != null ? busy.why : busy == null && name.equals(p.type) ? f.why() : Explain.about(p.check, name).why();
		return new Says(name, sure, did.toString(), why, but(name, sure, times, p, detail, lag, others, tell, f.tiny()));
	}

	/** Separate times since then, over all of these. */
	private static int times(List<Past> l, long since) {
		if (l.size() == 1) return l.get(0).since(since);
		long[] all = new long[l.size() * Past.RING];
		int n = 0, times = 0;
		for (Past p : l) for (int i = Math.max(0, p.times - Past.RING); i < p.times; i++) if (p.at[i % Past.RING] >= since) all[n++] = p.at[i % Past.RING];
		Arrays.sort(all, 0, n);
		long counted = Long.MIN_VALUE / 2;
		for (int i = 0; i < n; i++) {
			if (all[i] - counted < ONE_THING_MS) continue;
			times++;
			counted = all[i];
		}
		return times;
	}

	/** Other things they got flagged for more than once in the last minute, most first. */
	private static List<String> also(List<Past> l, long ms) {
		Map<String, Integer> n = new HashMap<>();
		for (Past q : l) if (!Explain.VAGUE.contains(q.name)) n.merge(q.name, q.since(ms - NOTES_MS), Integer::sum);
		return n.entrySet().stream().filter(e -> e.getValue() >= 2).sorted((x, y) -> y.getValue() - x.getValue()).limit(2).map(Map.Entry::getKey).toList();
	}

	/** Several kinds of flags that are really one cheat get its name: hovering, gliding and jumping in mid-air is flying. */
	private String family(Past p, long ms) {
		long since = ms - REPEATS_MS;
		if (p.type.equals("Movement")) {
			// says nothing by itself, so it's whatever they do most
			Past most = null;
			for (Past q : past.values()) if ((FAMILY.containsKey(q.type) || STEADY.contains(q.type)) && q.group == Group.MOVE && q != p && q.since(since) > (most == null ? 0 : most.since(since))) most = q;
			return most == null ? p.type : family(most, ms);
		}
		String main = FAMILY.get(p.type);
		if (main == null) return p.type;
		Map<String, Integer> kinds = new HashMap<>();
		int all = 0, elytra = 0;
		for (Past q : past.values()) {
			int n = q.since(since);
			if (n == 0) continue;
			if (q.type.equals("Elytra Fly")) elytra += n;
			if (!main.equals(FAMILY.get(q.type))) continue;
			kinds.merge(q.type, n, Integer::sum);
			all += n;
		}
		int own = kinds.getOrDefault(p.type, 0), top = kinds.values().stream().mapToInt(x -> x).max().orElse(0);
		if (main.equals("Fly") && elytra >= 2 && elytra >= own) return "Elytra Fly";
		// (one kind most of the time is just that one)
		boolean mixed = kinds.size() >= 3 && (main.equals("Fly") || top <= all * 0.6);
		return mixed || kinds.getOrDefault(main, 0) >= Math.max(2, own) ? main : p.type;
	}

	/** What they did: by what we saw ourselves if that says more, or else by what the check wrote. */
	private String words(String name, Past p, Fact f, String often) {
		String s = null;
		if (p.group == Group.MOVE) s = moving(FAST.containsKey(p.type) ? p.type : name, often);
		else if (p.group == Group.FIGHT && !name.equals(p.type)) {
			Pattern x = fighting();
			if (x != null) s = x.text;
		}
		return s != null ? s : f.line().did(p.most, often);
	}

	/** How fast they go or how long they've been up, for the cheats that are about that. */
	private @Nullable String moving(String name, String often) {
		// (their ticks are made up on the way here)
		if (translated) return null;
		int up = feet == null || groundTick < 0 ? 0 : (int) Math.floor(feet.y - groundY + 1.0E-4);
		if (AIR.contains(name)) {
			long air = groundTick < 0 ? 0 : now - groundTick;
			return air < 30 ? null : "stayed in the air for " + time(air * 50) + (up >= 2 ? " and got " + Explain.num(up) + " blocks up" : " without landing once");
		}
		if (name.equals("Spider")) return up < 2 ? null : "climbed " + Explain.num(up) + " blocks straight up a wall" + often;
		if (name.equals("Timer")) {
			double r = rate();
			return r < 1.05 ? null : "ran their game about " + (r < 1.95 ? Math.round((r - 1) * (r < 1.15 ? 100 : 20)) * (r < 1.15 ? 1 : 5) + "% faster than" : (r < 2.05 ? "twice" : Explain.num(r) + " times") + " as fast as") + " normal" + often;
		}
		long v = Math.round(speed());
		if (v < FAST.getOrDefault(name, Integer.MAX_VALUE)) return null;
		String at = "about " + Explain.num(v) + " blocks a second";
		return switch (name) {
			case "Air Speed" -> "went through the air at " + at;
			case "Bhop" -> "hopped along at " + at;
			case "Long Jump" -> "jumped forward at " + at;
			case "No Slow" -> "kept going at " + at + (doing == null ? " when they had to be slow" : " while " + doing);
			case "Keep Sprint" -> "kept sprinting at " + at + (doing == null ? "" : " " + doing);
			case "Omni Sprint" -> "sprinted sideways or backwards at " + at;
			case "Anti Slowness" -> "went " + at + " with Slowness on them";
			case "Fast Swim" -> "went " + at + " through water or lava";
			case "Jesus" -> "went " + at + " on top of water or lava";
			case "Elytra Speed" -> "flew an elytra at " + at;
			case "Fly Speed" -> "flew at " + at;
			default -> "ran " + at;
		} + often;
	}

	/** Blocks a second over the last second. */
	private double speed() {
		double sum = 0;
		int n = 0;
		for (long i = now - 1; i >= now - 20; i--) {
			Tick t = at(i);
			if (t == null) break;
			sum += t.moved;
			n++;
		}
		return n >= 10 ? sum / n * 20 : 0;
	}

	/** How fast their game runs, 1 is normal. 0 when we can't tell. The fastest of the last 3, 6 and 10 seconds: it may only just be on. */
	private double rate() {
		double most = 0;
		for (int span : new int[] {60, 120, KEEP - 1}) most = Math.max(most, rate(span));
		return most;
	}

	/** A bad connection only ever makes things come late, so what came the least late at each end is the right time. */
	private double rate(int span) {
		long b = at(now) != null ? now : now - 1, part = span / 4;
		if (at(b) == null || at(b - span) == null) return 0;
		long from = 0, to = 0;
		double early = Double.MAX_VALUE, late = Double.MAX_VALUE;
		for (long i = b - span; i <= b; i++) {
			Tick t = at(i);
			if (t == null) return 0;
			double off = t.ms - i * 50.0;
			if (i <= b - span + part && off <= early) {
				early = off;
				from = i;
			}
			if (i >= b - part && off < late) {
				late = off;
				to = i;
			}
		}
		double took = (to - from) * 50.0 + late - early;
		return took <= 0 ? 0 : (to - from) * 50.0 / took;
	}

	/** Things worth adding, best first. */
	private List<String> more(Past p, @Nullable Pattern pattern, List<Past> same, List<String> also, boolean timed, long ms) {
		List<String> l = new ArrayList<>();
		if (pattern != null && p.group == Group.MOVE && pattern.name.equals("Scaffold")) {
			long v = Math.round(speed());
			l.add(v >= 8 ? "They ran about " + Explain.num(v) + " blocks a second while doing it." : "They also went faster than you can.");
		}
		if (!also.isEmpty()) l.add("Also flagged for " + String.join(" and ", also) + ".");
		if (p.rounds > 2) l.add("That's the " + nth(p.rounds) + " time now.");
		else if (p.rounds == 2) l.add("They did the same " + time(p.start - p.before) + " earlier.");
		long start = started(same, ms);
		if (!timed && ms - start >= 20_000) l.add("It's been going on for " + time(ms - start) + ".");
		String busy = p.group == Group.MOVE || p.group == Group.PACKET ? busy() : null;
		if (busy != null && pattern == null) l.add("They were " + busy + " at the time.");
		return l;
	}

	/** What speaks against it, and what to do when it isn't sure. */
	private String but(String name, int sure, int times, Past p, String detail, @Nullable String lag, int others, boolean tell, boolean tiny) {
		if (lag != null) return lag + (sure == Says.SURE ? ", keep that in mind." : sure == Says.MIGHT ? ", so see if it happens again." : ", so it's probably nothing.");
		if (others > 0) return others + " others got flagged for this in the last minute, so it could be the server.";
		String mod = tell ? "" : Explain.caveat(name, detail);
		if (sure == Says.SURE) return mod;
		return (times < 2 ? p.rounds > 1 ? "It only happens now and then." : sure == Says.MIGHT ? "Only happened once so far." : "Only happened once, so it could be nothing."
				: !mod.isEmpty() ? mod : tiny ? "It was only just too much." : bedrock ? "They play on Bedrock, that's harder to tell." : "Not enough to be sure yet.") + ' ' + first(p.check, name);
	}

	/** What to do before believing it. */
	private static String first(Check c, String name) {
		if (name.equals("Anti-Knockback")) return "Watch their next fight first.";
		return switch (Explain.about(c, name).group()) {
			case FIGHT, ITEMS -> "Watch their next fight first.";
			case BLOCK -> name.equals("Chest Aura") || name.equals("Auto Interact") ? "Watch them for a bit first." : digs(c, name) ? "Watch them mine for a bit first." : "Watch them build for a bit first.";
			case BOT -> name.equals("Auto Build") ? "Watch them build for a bit first." : "Say hi in chat and see if they answer.";
			case PACKET -> "See what else they get flagged for.";
			default -> "Watch them for a bit first.";
		};
	}

	private static boolean digs(Check c, String name) {
		return c == Check.BREAK || c == Check.NUKER || name.equals("Nuker") || name.equals("No Mining Trace") || c == Check.BUSY;
	}

	// ------------------------------------------------------------ what they were busy with

	/** What they were doing, when that says more than the name of the flag. */
	private @Nullable Pattern pattern(Past p, String detail) {
		String t = p.type;
		switch (p.group) {
			case MOVE -> {
				return onBlocks(p);
			}
			case FIGHT -> {
				Pattern x = t.equals("Auto Crystal") ? crystals() : t.equals("Anchor Macro") ? anchors() : "Kill Aura".equals(FAMILY.get(t)) ? fighting() : null;
				return x != null && x.tell ? x : null;
			}
			case BLOCK -> {
				Act click = clicked();
				Kind on = click == null ? Kind.PLACE : click.kind;
				if (digs(p.check, t) || detail.startsWith("started breaking")) {
					Pattern x = NUKES.contains(t) ? digging() : null;
					return x != null && x.tell ? x : null;
				}
				Pattern x = switch (on) {
					case OPEN -> chests();
					case CRYSTAL -> crystals();
					case ANCHOR -> anchors();
					case PLACE -> building();
					default -> null;
				};
				if (x == null || x.tell) return x;
				// they weren't looking, or did two at once: that's odd enough, and the rest is what it was for
				return t.equals("Scaffold") || t.equals("Multi Place") && !x.name.equals("Auto Build") && !x.name.equals("Chest Aura") ? x.certain() : null;
			}
			case PACKET -> {
				if (!ORDERS.contains(t)) return null;
				String did = Explain.verb(detail.startsWith("answered") ? detail.substring(detail.indexOf("right after ") + 12) : detail);
				boolean any = did == null || did.equals("switched slots") || t.equals("Extra Move");
				List<Pattern> l = new ArrayList<>();
				if (any || did.equals("hit") || did.equals("stabbed") || did.equals("swung their arm") || did.equals("clicked something")) {
					l.add(fighting());
					l.add(crystals());
				}
				if (any || did.equals("clicked a block")) {
					l.add(building());
					l.add(crystals());
					l.add(anchors());
				}
				if (any || did.equals("dug") || did.equals("started digging") || did.equals("finished a block")) l.add(digging());
				Pattern best = null;
				for (Pattern x : l) if (x != null && (best == null || (x.tell ? 1000 : 0) + x.acts > (best.tell ? 1000 : 0) + best.acts)) best = x;
				// just building or digging isn't odd, a fight where things come in the wrong order is
				return best == null || best.tell || best.acts >= 3 && !best.name.equals("Auto Build") && !best.name.equals("Nuker") ? best : null;
			}
			default -> {
				return null;
			}
		}
	}

	/** Going up or along on blocks they put under themselves: that's the cheat, and the odd moving comes with it. */
	private @Nullable Pattern onBlocks(Past p) {
		List<Act> l = last(10, Kind.PLACE);
		if (l.isEmpty()) return null;
		Pattern b = building();
		if (b == null) return null;
		if (b.name.equals("Tower") && p.check == Check.FLY) return b.certain();
		return b.name.equals("Scaffold") && b.tell && (FAST.containsKey(p.type) || p.type.equals("Movement") || p.type.equals("Safe Walk")) ? b : null;
	}

	private @Nullable Pattern building() {
		List<Act> l = last(100, Kind.PLACE);
		int n = l.size();
		if (n < 3) return null;
		int under = 0, around = 0, someone = 0, web = 0, swapped = 0, missed = 0, near = 0, most = 0;
		Map<Long, Set<Long>> perTick = new HashMap<>();
		int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
		Set<Long> columns = new HashSet<>();
		for (Act a : l) {
			BlockPos at = BlockPos.of(a.target);
			if (a.up <= -1 && a.up >= -2 && a.side < 1.8) under++;
			if (a.hard && a.up >= -1 && a.up <= 1 && a.side >= 0.5 && a.side < 1.8) around++;
			if (a.atSomeone) someone++;
			if (a.web) web++;
			if (a.swapped) swapped++;
			if (a.missed) missed++;
			if (a.near) near++;
			Set<Long> then = perTick.computeIfAbsent(a.tick, k -> new HashSet<>());
			then.add(a.target);
			most = Math.max(most, then.size());
			low = Math.min(low, at.getY());
			high = Math.max(high, at.getY());
			columns.add(BlockPos.asLong(at.getX(), 0, at.getZ()));
		}
		double mostly = n * 0.6;
		String name, text = "placed " + n + " blocks " + in(l);
		if (around >= mostly && l.get(n - 1).tick - l.get(0).tick <= 30) {
			name = "Surround";
			text = "put " + n + " blocks around themselves " + in(l);
		} else if (someone >= mostly) {
			name = web >= mostly ? "Auto Web" : "Auto Trap";
			text = "put " + n + (web >= mostly ? " cobwebs on someone " : " blocks around someone ") + in(l);
		} else if (under >= mostly && columns.size() <= 2 && high - low >= 2) {
			name = "Tower";
			text = "went " + (high - low + 1) + " blocks straight up " + in(l) + " on blocks they placed";
		} else if (under >= mostly) {
			name = "Scaffold";
			text = "placed " + n + " blocks under themselves " + in(l);
		} else {
			name = "Auto Build";
		}
		List<Tell> tells = tells(l, "a spot", name);
		if (most >= 3) tells.add(new Tell(", " + most + " of them in the same moment", null));
		if (n >= 20 && n / seconds(l) >= 18) tells.add(new Tell(" without ever pausing", null));
		else if (n >= 5 && swapped >= n * 0.8) tells.add(new Tell(" and switched to the block again for every one", null));
		String extra = missed > 0 ? " and weren't looking at " + of(missed) : near > 0 ? " and looked a bit past " + of(near) : most == 2 ? ", two of them in the same moment" : exact(l);
		return pattern(name, text, tells, extra, n, null);
	}

	private static String of(int n) {
		return (n == 1 ? "one" : n) + " of them";
	}

	private @Nullable Pattern chests() {
		List<Act> l = last(100, Kind.OPEN);
		Set<Long> which = new HashSet<>();
		Set<String> what = new HashSet<>();
		int missed = 0;
		for (Act a : l) {
			which.add(a.target);
			what.add(Explain.many(a.what));
			if (a.missed) missed++;
		}
		if (which.size() < 3) return null;
		String text = "clicked " + which.size() + ' ' + (what.size() == 1 ? what.iterator().next() : "containers") + ' ' + in(l);
		return pattern("Chest Aura", text, tells(l, "a chest", "Chest Aura"), missed == 0 ? "" : " and weren't looking at " + of(missed), l.size(), null);
	}

	private @Nullable Pattern crystals() {
		List<Act> l = last(60, Kind.CRYSTAL, Kind.CRYSTAL_HIT);
		int placed = 0;
		for (Act a : l) if (a.kind == Kind.CRYSTAL) placed++;
		int hit = l.size() - placed;
		if (l.size() < 4 || hit == 0) return null;
		String text = (placed == 0 ? "" : "placed " + placed + (placed == 1 ? " crystal and " : " crystals and ")) + "hit " + hit + (placed == 0 ? " crystals " : " ") + in(l);
		return pattern("Auto Crystal", text, tells(l, "a crystal", "Auto Crystal"), "", l.size(), "You have to look at the block you put a crystal on. Auto Crystal does it without looking.");
	}

	private @Nullable Pattern anchors() {
		List<Act> l = last(60, Kind.ANCHOR);
		return l.size() < 3 ? null : pattern("Anchor Macro", "clicked anchors " + l.size() + " times " + in(l), tells(l, "an anchor", "A macro"), "", l.size(),
				"You have to look at an anchor to fill it or set it off. A macro does it without looking.");
	}

	private @Nullable Pattern fighting() {
		List<Act> l = last(100, Kind.HIT);
		int n = l.size();
		if (n < 2) return null;
		Set<Long> who = new HashSet<>();
		int missed = 0, walled = 0;
		double far = 0;
		boolean players = true;
		for (Act a : l) {
			who.add(a.target);
			players &= a.player;
			if (a.missed) missed++;
			if (a.walled) walled++;
			far = Math.max(far, a.far);
		}
		String text = "hit " + (who.size() > 1 ? who.size() + (players ? " players " : " targets ") : "") + times(n) + ' ' + in(l) + (far > 0 ? " from up to " + Explain.num(far) + " blocks away" : "");
		List<Tell> tells = new ArrayList<>();
		if (missed >= 3) tells.add(new Tell(missed == n ? " and never looked at the target" : " and weren't looking at the target " + missed + " times", null));
		tells.addAll(tells(l, "a target", "Kill Aura"));
		int same = 1;
		for (int i = n - 1; i >= 2 && l.get(i).tick - l.get(i - 1).tick == l.get(i - 1).tick - l.get(i - 2).tick; i--) same++;
		long gap = l.get(n - 1).tick - l.get(n - 2).tick;
		if (gap >= 4 && same >= 7) tells.add(new Tell(", always exactly " + Explain.secs(gap) + " apart", "Nobody hits with the exact same gap every time. A mod does that for them."));
		String extra = missed > 0 ? " and weren't looking at the target " + times(missed) : walled > 0 ? " and went through a wall " + times(walled) : "";
		return pattern("Kill Aura", text, tells, extra, n, null);
	}

	private @Nullable Pattern digging() {
		List<Act> l = last(40, Kind.DIG);
		Set<Long> blocks = new HashSet<>();
		Map<Long, Integer> perTick = new HashMap<>();
		int most = 0;
		for (Act a : l) if (blocks.add(a.target)) most = Math.max(most, perTick.merge(a.tick, 1, Integer::sum));
		if (blocks.size() < 4) return null;
		List<Tell> tells = tells(l, "a block", "Nuker");
		if (most >= 3) tells.add(new Tell(", " + most + " of them in the same moment", "You can only dig one block at a time. Nuker starts on several in the same moment."));
		return pattern("Nuker", "started breaking " + blocks.size() + " blocks " + in(l), tells, "", l.size(), null);
	}

	/** The first tell goes into the text (one good reason says more than a list), or else the extra. */
	private static Pattern pattern(String name, String text, List<Tell> tells, String extra, int acts, @Nullable String why) {
		if (tells.isEmpty()) return new Pattern(name, text + extra, false, acts, null, true);
		Tell t = tells.get(0);
		return new Pattern(name, text + t.text, true, acts, t.why != null ? t.why : why, false);
	}

	/** Where it looked while doing these: the things no mouse does. */
	private List<Tell> tells(List<Act> l, String thing, String cheat) {
		List<Tell> out = new ArrayList<>();
		int away = 0, aimed = 0, snaps = 0;
		long lastSnap = -1;
		for (Act a : l) {
			if (a.aim != null && a.seen) aimed++;
			if (a.away()) away++;
			if (a.tick != lastSnap && snapped(a.tick)) {
				snaps++;
				lastSnap = a.tick;
			}
		}
		if (away >= 3 && away * 2 >= aimed) out.add(new Tell(away == aimed ? " and didn't look at any of them" : " and didn't look at " + away + " of them", null));
		if (snaps >= 2 && snaps * 4 >= l.size()) {
			out.add(new Tell(" and their view snapped away and right back " + times(snaps), "Nobody can turn to " + thing + " and back that fast every time. " + cheat + " does that for them."));
		}
		return out;
	}

	/** Only ever looked in exact 45 degree steps. No cheat by itself: some normal mods lock the view like that. */
	private static String exact(List<Act> l) {
		int n = 0;
		for (Act a : l) if (a.exact != null) n++;
		return n >= 5 && n >= l.size() * 0.9 ? " and only looked in perfect 45 degree steps" : "";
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

	/** What they've been up to in the last 5 seconds, if it's clear. */
	private @Nullable String busy() {
		int hits = 0, players = 0, crystals = 0, placed = 0, under = 0, dug = 0;
		for (var it = acts.descendingIterator(); it.hasNext();) {
			Act a = it.next();
			if (now - a.tick >= 100) break;
			switch (a.kind) {
				case HIT -> {
					hits++;
					if (a.player) players++;
				}
				case CRYSTAL, CRYSTAL_HIT -> crystals++;
				case PLACE -> {
					placed++;
					if (a.up <= -1 && a.up >= -2 && a.side < 1.8) under++;
				}
				case DIG -> dug++;
				default -> {
				}
			}
		}
		return crystals >= 4 ? "in a crystal fight" : hits >= 3 ? players * 2 >= hits ? "in a fight" : "fighting mobs" : placed >= 4 ? under * 2 >= placed ? "bridging" : "building" : dug >= 4 ? "mining" : null;
	}

	/** Eating, blocking, sneaking, starving: what they have to be slow for or can't do anything else with. */
	private static @Nullable String doing(ServerPlayer p, String type) {
		switch (type) {
			case "Keep Sprint" -> {
				int food = p.getFoodData().getFoodLevel();
				return food <= 6 ? "with " + drumsticks(food) + " left" : p.hasEffect(MobEffects.BLINDNESS) ? "while they were blind" : null;
			}
			case "No Slow", "Hit While Using", "Multitask" -> {
				ItemStack use = p.isUsingItem() ? p.getUseItem() : ItemStack.EMPTY;
				if (use.isEmpty()) return type.equals("No Slow") && p.isShiftKeyDown() ? "sneaking" : null;
				return use.is(Items.SHIELD) ? "blocking with a shield" : use.is(Items.BOW) ? "drawing a bow" : use.is(Items.CROSSBOW) ? "loading a crossbow" : use.is(Items.TRIDENT) ? "holding back a trident"
						: use.has(DataComponents.FOOD) ? "eating" : use.is(Items.POTION) ? "drinking a potion" : null;
			}
			default -> {
				return null;
			}
		}
	}

	static String drumsticks(int food) {
		return food <= 0 ? "no food" : food == 1 ? "half a drumstick" : food == 2 ? "one drumstick" : food / 2 + (food % 2 == 0 ? "" : " and a half") + " drumsticks";
	}

	// ------------------------------------------------------------ small things

	private List<Act> last(int span, Kind... kinds) {
		List<Kind> want = List.of(kinds);
		List<Act> out = new ArrayList<>();
		for (Act a : acts) if (now - a.tick < span && want.contains(a.kind)) out.add(a);
		return out;
	}

	/** The block they clicked just now. */
	private @Nullable Act clicked() {
		return just(Kind.PLACE, Kind.CRYSTAL, Kind.ANCHOR, Kind.OPEN, Kind.TOUCH);
	}

	private @Nullable Act hit() {
		return just(Kind.HIT, Kind.CRYSTAL_HIT);
	}

	private @Nullable Act just(Kind... kinds) {
		List<Kind> want = List.of(kinds);
		for (var it = acts.descendingIterator(); it.hasNext();) {
			Act a = it.next();
			if (now - a.tick > 1) return null;
			if (want.contains(a.kind)) return a;
		}
		return null;
	}

	private @Nullable Tick at(long n) {
		if (n < 0) return null;
		Tick t = ticks[(int) (n % KEEP)];
		return t != null && t.n == n ? t : null;
	}

	/** Seconds from the first to the last, both included. */
	private static double seconds(List<Act> l) {
		return (l.get(l.size() - 1).tick - l.get(0).tick + 1) / 20.0;
	}

	private static String in(List<Act> l) {
		return "in " + time((l.get(l.size() - 1).tick - l.get(0).tick + 1) * 50);
	}

	/** ", 5 times in 12 seconds", or nothing for the first time. Hits, blocks and items count one by one. */
	private static String often(Past p) {
		int n = p.group == Group.MOVE || p.group == Group.PACKET || p.group == Group.BOT ? p.moments : p.flags;
		return n < 2 ? "" : ", " + times(n) + " in " + time(p.last - p.start);
	}

	/** The same for things that go on: ", for 8 seconds straight" or ", on and off for 40 seconds". */
	private static String goesOn(List<Past> l, long ms) {
		long span = ms - started(l, ms);
		int n = 0;
		for (Past q : l) if (ms - q.last <= ROUND_MS) n += q.moments;
		n = (int) Math.min(n, span / ONE_THING_MS + 1);
		return n < 2 ? "" : n == 2 ? ", twice in " + time(span) : n * 1000L >= span * 0.8 ? ", for " + time(span) + " straight" : ", on and off for " + time(span);
	}

	/** Since when this round of it goes on. */
	private static long started(List<Past> l, long ms) {
		long start = ms;
		for (Past q : l) if (ms - q.last <= ROUND_MS) start = Math.min(start, q.start);
		return start;
	}

	static String times(int n) {
		return n == 1 ? "once" : n == 2 ? "twice" : n + " times";
	}

	static String nth(int n) {
		return n + (n / 10 % 10 == 1 ? "th" : n % 10 == 1 ? "st" : n % 10 == 2 ? "nd" : n % 10 == 3 ? "rd" : "th");
	}

	/** Time the way you'd say it: "a second", "3 seconds", "2 minutes", "3 hours". */
	static String time(long ms) {
		if (ms <= 100) return "a split second";
		if (ms < 400) return "a quarter second";
		if (ms < 750) return "half a second";
		long s = Math.round(ms / 1000.0);
		return s <= 1 ? "a second" : s < 90 ? s + " seconds" : s < 90 * 60 ? Math.round(s / 60.0) + " minutes" : Math.round(s / 3600.0) + " hours";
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

	/** Kinds of flags one cheat gets, and what it's called. */
	private static final Map<String, String> FAMILY = new HashMap<>();

	static {
		for (String s : new String[] {"Fly", "Hover", "Glide", "Air Jump", "High Jump", "Air Stop", "Lag Fly"}) FAMILY.put(s, "Fly");
		for (String s : new String[] {"Speed", "Air Speed", "Bhop", "Long Jump", "Omni Sprint", "Keep Sprint"}) FAMILY.put(s, "Speed");
		for (String s : new String[] {"Kill Aura", "Reach", "Hitboxes", "Multi Aura", "Hit Through Wall", "No Swing"}) FAMILY.put(s, "Kill Aura");
	}

	/** Where the time in the air says it all. */
	private static final Set<String> AIR = Set.of("Fly", "Hover", "Glide", "Air Jump", "High Jump", "Air Stop", "Lag Fly");
	/** Where the speed does, from this many blocks a second on: slower than that it would sound normal. */
	private static final Map<String, Integer> FAST = Map.ofEntries(Map.entry("Speed", 8), Map.entry("Air Speed", 8), Map.entry("Bhop", 8), Map.entry("Long Jump", 8), Map.entry("No Slow", 4),
			Map.entry("Keep Sprint", 5), Map.entry("Omni Sprint", 5), Map.entry("Anti Slowness", 5), Map.entry("Fast Swim", 6), Map.entry("Jesus", 5), Map.entry("Elytra Speed", 35), Map.entry("Fly Speed", 12));
	/** Things that go on for a while, the others happen one at a time. */
	private static final Set<String> STEADY = Set.of("Fly", "Hover", "Glide", "Lag Fly", "Elytra Fly", "Elytra Speed", "Fly Speed", "Jesus", "Fast Swim", "Fast Climb", "Spider", "Speed", "Air Speed", "Bhop",
			"No Slow", "Keep Sprint", "Omni Sprint", "Anti Slowness", "Anti Levitation", "Anti Water Push", "No Push", "Boat Fly", "Boat Speed", "Vehicle Fly", "Vehicle Speed", "Entity Control", "Timer",
			"Anti Hunger", "Movement");
	/** Things that need an occasion, so a few in 5 minutes is a lot. */
	private static final Set<String> RARE = Set.of("Auto Totem", "Offhand", "Auto Armor", "Chest Swap", "Inventory Click", "Inventory Cleaner", "Mace Damage", "Arrow Damage", "Trident Boost", "No Fall",
			"Attribute Swap", "Entity Control", "Fake Flying", "No Teleport", "No Rotate", "Ping Spoof", "Bad Slot", "Bad Rotation", "Blink");
	/** No cheat is called that, but only cheats do it. */
	private static final Set<String> ONLY_CHEATS = Set.of("Multi Place", "Action In Menu", "Bad Slot", "Bad Rotation");
	/** Things that came in the wrong order or twice: what they were busy with says what it was for. */
	private static final Set<String> ORDERS = Set.of("Packet Order", "Extra Move", "Slot Spam", "Action In Menu");
	/** Flags a nuker gets. */
	private static final Set<String> NUKES = Set.of("Nuker", "Fast Break", "Instant Rebreak", "Block Reach", "Ghost Hand", "No Mining Trace", "Wrong Side", "Multitask");
}
