package dev.wardenworks.anticheat.core;

import com.mojang.authlib.properties.PropertyMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundSwingPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.bukkit.block.data.BlockData;
import org.jetbrains.annotations.Nullable;

/**
 * The last 20 seconds of every player, and the ones that got kept: right before an anti-cheat kick, or when someone
 * got a lot of flags. /anticheat replay plays them (see cmd.ReplayShow). Positions are the ones the client said, not
 * where the server put it back to, so a cheat looks like it did for the cheater. Only in memory: a restart empties it.
 * Server thread only.
 */
public final class Replay {
	public static final int TICKS = 20 * 20;
	/** This many flags within the 20 seconds keep a replay, with a bit of what came after. */
	private static final int MANY_FLAGS = 5, AFTER = 40;
	/** Ticks until someone who keeps getting flagged gets a newer one, and until staff hear about it again. */
	private static final int SAVE_EVERY = 200, TELL_EVERY = 1200;
	private static final int MAX_CLIPS = 20, MAX_OTHERS = 10;
	/** Players this close at any point are in it too. */
	private static final double NEAR = 48;
	/** A client that says it's farther away than this from where it is here isn't believed. */
	private static final double FAR = 64;
	public static final EquipmentSlot[] SLOTS = {EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND, EquipmentSlot.FEET, EquipmentSlot.LEGS, EquipmentSlot.CHEST, EquipmentSlot.HEAD};

	/** One player at the end of one server tick. swing: 1 main hand, 2 off hand. Data and gear are shared while they stay the same. */
	public record Look(long tick, ResourceKey<Level> world, Vec3 at, float yaw, float pitch, boolean ground, boolean dead, int swing, boolean hurt,
			List<SynchedEntityData.DataValue<?>> data, ItemStack[] gear) {
	}

	/** A block a player broke or placed. */
	public record Change(long tick, int x, int y, int z, BlockData before, BlockData after) {
	}

	public record Note(long tick, String what) {
	}

	/** looks: one per tick of the clip, null while they weren't there. */
	public record Actor(String name, PropertyMap skin, @Nullable Look[] looks) {
	}

	/** The first actor is the one it's about. Ticks in blocks and flags count from the start of the clip. */
	public record Clip(String name, String why, String looks, long savedMs, ResourceKey<Level> world, List<Actor> actors, List<Change> blocks, List<Note> flags, int ticks) {
	}

	/** Lower case name to their newest one, oldest first. */
	private static final Map<String, Clip> CLIPS = new LinkedHashMap<>();

	private Replay() {
	}

	/** What gets recorded all the time, one per connection. */
	public static final class Track {
		private final Look[] ring = new Look[TICKS];
		private int next;
		private @Nullable Look last;
		private @Nullable Vec3 claim;
		private @Nullable ResourceKey<Level> claimWorld;
		private float yaw, pitch;
		private boolean turned, ground, broken;
		private int swing, hurtBefore;
		private final ArrayDeque<Change> blocks = new ArrayDeque<>();
		private final ArrayDeque<Note> flags = new ArrayDeque<>();
		private long saveAt = -1, savedAt = -100_000, toldAt = -100_000;

		void seen(ServerPlayer p, Packet<?> packet) {
			if (packet instanceof ServerboundMovePlayerPacket m) {
				if (m.hasPosition()) {
					double x = m.getX(0), y = m.getY(0), z = m.getZ(0);
					if (Math.abs(x) < 3.0E7 && Math.abs(y) < 1.0E5 && Math.abs(z) < 3.0E7) {
						claim = new Vec3(x, y, z);
						claimWorld = p.level().dimension();
					}
				}
				if (m.hasRotation() && Float.isFinite(m.getYRot(0)) && Float.isFinite(m.getXRot(0))) {
					yaw = m.getYRot(0);
					pitch = m.getXRot(0);
					turned = true;
				}
				ground = m.isOnGround();
			} else if (packet instanceof ServerboundSwingPacket s) {
				swing = s.getHand() == InteractionHand.OFF_HAND ? 2 : 1;
			}
		}

		public void block(int x, int y, int z, BlockData before, BlockData after) {
			blocks.add(new Change(AntiCheat.serverTicks, x, y, z, before, after));
			if (blocks.size() > 4000) blocks.poll();
		}

		void tick(ServerPlayer p) {
			long now = AntiCheat.serverTicks;
			ResourceKey<Level> world = p.level().dimension();
			Vec3 real = p.position();
			boolean own = AntiCheat.config.enabled && claim != null && claimWorld == world && !p.isPassenger() && claim.distanceToSqr(real) < FAR * FAR;
			List<SynchedEntityData.DataValue<?>> data = p.getEntityData().getNonDefaultValues();
			if (data == null) data = List.of();
			if (last != null && data.equals(last.data)) data = last.data;
			// (nothing recorded yet: just joined)
			ItemStack[] had = last != null ? last.gear : null, gear = had;
			for (int i = 0; i < SLOTS.length; i++) {
				ItemStack item = p.getItemBySlot(SLOTS[i]);
				if (gear != null && ItemStack.matches(gear[i], item)) continue;
				if (gear == null) {
					gear = new ItemStack[SLOTS.length];
					Arrays.fill(gear, ItemStack.EMPTY);
				} else if (gear == had) {
					gear = gear.clone();
				}
				gear[i] = item.copy();
			}
			last = new Look(now, world, own ? claim : real, own && turned ? yaw : p.getYRot(), own && turned ? pitch : p.getXRot(), own ? ground : p.onGround(),
					p.isDeadOrDying(), swing, p.hurtTime > hurtBefore, data, gear);
			swing = 0;
			hurtBefore = p.hurtTime;
			ring[next] = last;
			next = (next + 1) % TICKS;
			while (!blocks.isEmpty() && now - blocks.peek().tick >= TICKS) blocks.poll();
			while (!flags.isEmpty() && now - flags.peek().tick >= TICKS) flags.poll();
		}

		/** Oldest first, only from the world they're in now. */
		private List<Look> recent() {
			ArrayDeque<Look> out = new ArrayDeque<>();
			for (int i = 1; i <= TICKS; i++) {
				Look l = ring[Math.floorMod(next - i, TICKS)];
				if (l == null || last == null || l.world != last.world) break;
				out.addFirst(l);
			}
			return new ArrayList<>(out);
		}
	}

	// ------------------------------------------------------------ keeping one

	static void tick(AcPlayer ac) {
		Track t = ac.replay;
		if (t.broken) return;
		try {
			t.tick(ac.conn.player);
		} catch (Throwable e) {
			// recording is only extra: one error and it stays off for them until they join again
			t.broken = true;
			AntiCheat.bug("recording " + ac.name() + " for replays", e);
			return;
		}
		if (t.saveAt >= 0 && AntiCheat.serverTicks >= t.saveAt) save(ac, "getting a lot of flags", false);
	}

	static void flagged(AcPlayer ac, String what) {
		Track t = ac.replay;
		long now = AntiCheat.serverTicks;
		t.flags.add(new Note(now, what));
		if (t.flags.size() > 2000) t.flags.poll();
		if (t.saveAt < 0 && t.flags.size() >= MANY_FLAGS && now - t.savedAt >= SAVE_EVERY) t.saveAt = now + AFTER;
	}

	/** Right before the anti-cheat runs a punish command on them. */
	static void punished(AcPlayer ac, String command) {
		save(ac, "right before /" + command.split(" ", 2)[0], true);
	}

	static void left(AcPlayer ac) {
		if (ac.replay.saveAt >= 0) save(ac, "getting a lot of flags", false);
	}

	private static void save(AcPlayer ac, String why, boolean tell) {
		Track t = ac.replay;
		t.saveAt = -1;
		t.savedAt = AntiCheat.serverTicks;
		try {
			Clip c = make(ac, why);
			if (c == null) return;
			String key = c.name.toLowerCase(Locale.ROOT);
			CLIPS.remove(key);
			CLIPS.put(key, c);
			if (CLIPS.size() > MAX_CLIPS) CLIPS.remove(CLIPS.keySet().iterator().next());
			if (tell || AntiCheat.serverTicks - t.toldAt >= TELL_EVERY) {
				t.toldAt = AntiCheat.serverTicks;
				tellStaff(c.name);
			}
		} catch (Throwable e) {
			// never in the way of the kick itself
			AntiCheat.bug("saving a replay of " + ac.name(), e);
		}
	}

	private static void tellStaff(String name) {
		if (AntiCheat.server == null || !AntiCheat.config.alerts || AntiCheat.config.silent) return;
		String cmd = "/anticheat replay " + name;
		MutableComponent msg = Component.literal("[Anti-Cheat] ").withStyle(ChatFormatting.AQUA)
				.append(Component.literal("Click to watch what " + name + " just did").withStyle(ChatFormatting.GRAY))
				//#if MC >= 1.21.5
				.withStyle(st -> st.withClickEvent(new ClickEvent.RunCommand(cmd)));
				//#else
				.withStyle(st -> st.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, cmd)));
				//#endif
		for (ServerPlayer p : AntiCheat.server.getPlayerList().getPlayers()) {
			if (Flags.showsFlags(p.getUUID()) && dev.wardenworks.anticheat.platform.Perms.has(p, dev.wardenworks.anticheat.cmd.AntiCheatCommand.ADMIN)) p.sendSystemMessage(msg);
		}
	}

	/** The last 20 seconds of someone who's online, up to now. Null right after they joined. */
	public static @Nullable Clip live(AcPlayer ac) {
		return make(ac, "just now");
	}

	private static @Nullable Clip make(AcPlayer ac, String why) {
		List<Look> mine = ac.replay.recent();
		if (mine.isEmpty()) return null;
		long first = mine.get(0).tick;
		int n = (int) (mine.get(mine.size() - 1).tick - first) + 1;
		ResourceKey<Level> world = mine.get(0).world;
		Look[] me = new Look[n];
		for (Look l : mine) me[(int) (l.tick - first)] = l;

		record Other(Actor actor, Track track, double near) {
		}
		List<Other> others = new ArrayList<>();
		for (AcPlayer o : AntiCheat.all()) {
			if (o == ac) continue;
			Look[] looks = new Look[n];
			double near = Double.MAX_VALUE;
			for (Look l : o.replay.ring) {
				if (l == null || l.world != world || l.tick < first || l.tick >= first + n) continue;
				int i = (int) (l.tick - first);
				looks[i] = l;
				if (me[i] != null) near = Math.min(near, me[i].at.distanceToSqr(l.at));
			}
			if (near <= NEAR * NEAR) others.add(new Other(actor(o.conn.player, looks), o.replay, near));
		}
		others.sort(Comparator.comparingDouble(Other::near));
		if (others.size() > MAX_OTHERS) others.subList(MAX_OTHERS, others.size()).clear();

		List<Actor> actors = new ArrayList<>();
		List<Change> blocks = new ArrayList<>();
		actors.add(actor(ac.conn.player, me));
		changes(ac.replay, first, n, blocks);
		for (Other o : others) {
			actors.add(o.actor);
			changes(o.track, first, n, blocks);
		}
		blocks.sort(Comparator.comparingLong(Change::tick));
		List<Note> flags = new ArrayList<>();
		for (Note f : ac.replay.flags) if (f.tick >= first) flags.add(new Note(Math.min(f.tick - first, n - 1), f.what));
		return new Clip(ac.name(), why, ac.smart.text(), System.currentTimeMillis(), world, actors, blocks, flags, n);
	}

	private static void changes(Track t, long first, int n, List<Change> out) {
		for (Change c : t.blocks) if (c.tick >= first) out.add(new Change(Math.min(c.tick - first, n - 1), c.x, c.y, c.z, c.before, c.after));
	}

	private static Actor actor(ServerPlayer p, Look[] looks) {
		//#if MC >= 1.21.9
		PropertyMap skin = p.getGameProfile().properties();
		//#else
		PropertyMap skin = p.getGameProfile().getProperties();
		//#endif
		return new Actor(p.getScoreboardName(), skin, looks);
	}

	// ------------------------------------------------------------ the kept ones

	public static @Nullable Clip get(String name) {
		return CLIPS.get(name.toLowerCase(Locale.ROOT));
	}

	public static Collection<Clip> all() {
		return CLIPS.values();
	}

	static void clear() {
		CLIPS.clear();
	}
}
