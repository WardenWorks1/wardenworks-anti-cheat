package dev.wardenworks.anticheat.checks;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Check;
import dev.wardenworks.anticheat.core.Flags;
import dev.wardenworks.anticheat.platform.GeyserLink;
import dev.wardenworks.anticheat.platform.Priv;
import dev.wardenworks.anticheat.platform.V;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * The checks for players the exact ones can't be used on: Bedrock players (phones, consoles, Windows) who join through
 * Geyser, and Java players on another version who join through ViaVersion. They look for the same cheats as the exact ones
 * and do the same about them: set back, refuse the hit or block, flag.
 * <p>
 * Geyser makes up the Java packets of a Bedrock player, so their order says nothing about the player, and Bedrock moves,
 * reaches and shapes some blocks a little different. ViaVersion changes packets around too, and no two versions are quite
 * the same. A cheat can only change what gets passed on, though: where the player is, when, where it looks and what it hits,
 * places and breaks. That's what gets checked here, with room for the differences.
 */
public final class Bedrock extends Loose {
	/** Longer than this without an answer from Geyser about the ping: assume this much (ms). */
	private static final int UNKNOWN_PING = 350;
	private static final int REMEMBER = 40;

	/** 0 for Bedrock, else the protocol number of the Java version it's on. */
	private final int protocol;
	private final boolean java;
	/** Its game says when a tick is over (Java 1.21.2 and up, and Geyser does too). For older ones ViaVersion makes that up. */
	private final boolean ticksItself;
	/** On while we flag something ourselves. Flags from the exact checks don't count for this player. */
	private boolean flagging;

	private int ping = -1;
	private String input = "";
	private long askedAt;

	private @Nullable Vec3 before;
	/** Ticks that ended without a new spot. */
	private int quiet;
	private boolean movedNow;
	/** A real tick end ever came. With none (an old Geyser, or a cheat that leaves them out) every move is a tick. */
	private boolean endsSeen;
	/** Where this tick started, and how many ticks it counts for. */
	private @Nullable Vec3 tickFrom;
	private int tickN = 1;
	/** Waiting for the first spot after a teleport. */
	private long holdUntil = 100;
	/** Nothing gets checked about how it moves before this tick. */
	private long graceUntil;
	private float lastYaw, lastPitch;

	private @Nullable Vec3 safe;
	private long safeTick;
	private @Nullable Vec3 setbackTo;
	private final ArrayDeque<Vec3> trail = new ArrayDeque<>();

	/** protocol: 0 for Bedrock, else the Java version it plays. */
	public Bedrock(AcPlayer ac, int protocol) {
		super(ac);
		this.protocol = protocol;
		java = protocol > 0;
		ticksItself = !java || protocol >= 768;
		otherBlocks = java && protocol < SharedConstants.getProtocolVersion();
	}

	// ------------------------------------------------------------ what we know about its connection

	public boolean flagging() {
		return flagging;
	}

	/** A real Bedrock player, not a Java one on another version. */
	public boolean geyser() {
		return !java;
	}

	/** What kind of player this is, for the log. */
	public String who() {
		return java ? "Java player on another version" : "Bedrock player";
	}

	/** Taps on the screen: it can hit and click things it doesn't look at. Unknown counts as touch. */
	public boolean touch() {
		return !java && (input.isEmpty() || input.equals("TOUCH") || input.equals("UNKNOWN") || input.equals("VR"));
	}

	public String describe() {
		String at = ", ping " + (ping < 0 ? "unknown" : ping + " ms");
		return java ? "Java on protocol " + protocol + at : "Bedrock, " + (input.isEmpty() ? "device unknown" : input.toLowerCase(Locale.ROOT).replace('_', ' ')) + at;
	}

	/** Java since 1.17 answers our pings itself. Before that ViaVersion does it, and for Bedrock it's Geyser. */
	@Override
	protected boolean answers() {
		return protocol >= 755;
	}

	/** Both the answers to our pings and the ends of its ticks come from its own game. */
	@Override
	public boolean tells() {
		return java && ticksItself && answers();
	}

	/** Bedrock swims a bit different. */
	@Override
	protected double swimsUp() {
		return java ? 0.45 : 0.6;
	}

	@Override
	protected int delay() {
		return Mth.clamp((ping < 0 ? UNKNOWN_PING : ping) * 3 / 2 + 200, 300, 4000);
	}

	/** Turned on in the config. */
	public boolean wanted() {
		return java ? AntiCheat.config.otherVersions : AntiCheat.config.bedrock;
	}

	/** On for this player: turned on in the config, no bypass, not in a disabled world. */
	public boolean on() {
		return wanted() && !ac.spared();
	}

	/** In ms, or -1 when we don't know. */
	public int ping() {
		return ping;
	}

	private void ask() {
		long now = System.nanoTime();
		if (askedAt != 0 && now - askedAt < 1_000_000_000L) return;
		askedAt = now;
		int p = !java ? GeyserLink.ping(ac.uuid()) : answers() ? ac.lag.pingMs() : ac.conn.latency();
		// jumps up right away, comes back down slowly
		ping = p < 0 ? ping : ping < 0 || p > ping ? p : (ping * 3 + p) / 4;
		if (!java) input = GeyserLink.input(ac.uuid());
	}

	/** Answers to our pings that didn't come from the player: they count once it must have what came before. */
	private final ArrayDeque<long[]> pongs = new ArrayDeque<>();

	public void pong(int id, long arrived) {
		if (answers()) {
			ac.lag.pong(id, arrived);
			return;
		}
		pongs.add(new long[] {id, arrived, arrived + delay() * 1_000_000L});
		while (pongs.size() > 400) answer(pongs.poll());
	}

	private void answer(long[] p) {
		ac.lag.pong((int) p[0], p[2]);
	}

	/** It answered the ping we sent at this time, so all it did since then took at most as long as that's ago. */
	@Override
	public void answered(long sent) {
		super.answered(sent);
		// (after its game froze it catches up on 10 ticks at most)
		if (answers() && clock != 0) clock = Math.max(clock, sent - 500_000_000L);
	}

	/** End of a server tick. A client that sends no ticks (loading in) still gets its answers counted, later. */
	public void serverTick() {
		ask();
		long now = System.nanoTime();
		while (!pongs.isEmpty() && now - pongs.peek()[2] > 5_000_000_000L) answer(pongs.poll());
		if (!java || !ticksItself || pos == null || !on()) return;
		ServerPlayer pl = ac.player();
		if (silent(pl, up(pl) && ac.clientLoaded)) down(pl);
	}

	/** Up in the air with nothing to hold on to, and we'd know if that was fine. Riding too. */
	private boolean up(ServerPlayer pl) {
		return pos != null && !ac.awaitingTeleport() && ticks >= 100 && normalRate(pl) && (ac.movement.rideInAir() || lastAir && unchecked(pl) == null);
	}

	private void down(ServerPlayer pl) {
		if (!pl.isPassenger()) back(pl, "fly");
		else if (AntiCheat.config.setbacks) ac.movement.rideDown();
	}

	@Override
	protected boolean flag(Check c, String type, double weight, String detail) {
		flagging = true;
		try {
			return Flags.flag(ac, c, type, weight, detail);
		} finally {
			flagging = false;
		}
	}

	/** Its own game moves the boat or horse it steers (before 1.9 the server did that). */
	public boolean steers() {
		return !java || protocol >= 107;
	}

	/** Its own game says when a tick is over. */
	public boolean ticksItself() {
		return ticksItself;
	}

	/** For what it rides. */
	public boolean flagged(Check c, String type, String detail) {
		return flag(c, type, 1, detail);
	}

	// ------------------------------------------------------------ packets

	/** Before anything else looks at a packet. True to drop it. */
	public boolean before(Packet<?> packet) {
		if (!on()) {
			pos = null;
			return false;
		}
		return switch (packet) {
			case ServerboundMovePlayerPacket p -> move(p);
			case ServerboundPlayerActionPacket p -> action(p);
			case ServerboundUseItemOnPacket p -> click(p);
			case ServerboundUseItemPacket p -> {
				useTick = ticks;
				yield false;
			}
			case ServerboundContainerClickPacket p -> inventory(p);
			case ServerboundPlayerCommandPacket p -> {
				if (p.getAction() == ServerboundPlayerCommandPacket.Action.START_FALL_FLYING) openTick = ticks;
				yield false;
			}
			case Packet<?> p when Combat.isAttack(p) -> hit(p);
			default -> false;
		};
	}

	/** We sent it a push: knockback, an explosion, a launch pad. */
	public void pushed(Vec3 v, boolean adds) {
		push(v.y, Math.hypot(v.x, v.z), adds);
		if (!adds) knocked(v);
	}

	@Override
	protected @Nullable String unchecked(ServerPlayer pl) {
		if (ticks < (java ? 10 : REMEMBER)) return "just joined";
		if (ticks < graceUntil) return "grace";
		String why = super.unchecked(pl);
		return why == null && ticks < glideUntil ? "gliding" : why;
	}

	// ------------------------------------------------------------ moving

	/** When it last started using an item, and when it last opened an elytra. */
	private long useTick = -1000, openTick = -1000;
	/** Its own game may still be gliding (or already) until this tick, and when that was last believed. */
	private long glideUntil, passTick = -1000;
	private boolean glideNow;
	/** How far it fell since it last stood somewhere. */
	private double fell;
	private int unlanded;
	private boolean lastGround = true, lastOdd, lastAir;

	private boolean move(ServerboundMovePlayerPacket p) {
		// An older client says the same spot again when it uses an item, and now and then for no reason: that's no tick.
		boolean spot = p.hasPosition() && (ticksItself || pos == null || pos.distanceToSqr(p.getX(0), p.getY(0), p.getZ(0)) > 1e-8);
		if (movedNow && !endsSeen && spot) endTick(System.nanoTime());
		yaw = p.getYRot(yaw);
		pitch = p.getXRot(pitch);
		// vanilla ignores these too
		if (ac.awaitingTeleport()) return false;
		ServerPlayer pl = ac.player();
		if (!spot) {
			if (pos != null && p.isOnGround() && unchecked(pl) == null) claimsGround(p, Vec3.ZERO, look(pl, pos, pos));
			return false;
		}
		Vec3 to = new Vec3(p.getX(0), p.getY(0), p.getZ(0));
		// A second one in the same tick: the whole way from where the tick started has to fit into that one tick.
		boolean more = movedNow && pos != null && tickFrom != null;
		// Java says where it is every tick it moves. Geyser leaves some out, so the next one can be a few ticks.
		int n = more ? tickN : java ? 1 : Mth.clamp(quiet + 1, 1, 5);
		boolean skipped = !java && quiet > 4;
		quiet = 0;
		movedNow = true;
		// After a teleport it hangs there until it has the world around it. Geyser says once where it is before that.
		if (setbackTo != null || pos == null || pos.distanceToSqr(to) > 1e-4) holdUntil = 0;
		if (pos == null) {
			moves.reset(0, 0);
			moves.keep(pushes);
			pos = tickFrom = to;
			tickN = 1;
			return false;
		}
		if (!ticksItself) time(pl, System.nanoTime());
		if (more) moves.undo(pushes);
		else {
			moves.keep(pushes);
			tickFrom = pos;
			tickN = n;
		}
		Vec3 d = to.subtract(tickFrom), part = to.subtract(pos);
		int more0 = more ? 0 : n;
		String why = unchecked(pl);
		if (why != null) {
			follow(to, d, n, why);
			return false;
		}
		Around s = look(pl, tickFrom, to, n > 1 ? moves.dip(n, pl.getAttributeValue(Attributes.GRAVITY)) : 0);
		hold(s, part.y, more0);
		fill(pl, s, d, n);
		step.gaps = skipped;
		String type = moves.step(step);
		knockStep(part, s);
		if (type != null && cheated(pl, s, d, to, type)) return true;
		if (swims(pl, s, part, more0)) return true;
		if (waterWalk(pl, s, to, more0)) return true;
		eats(pl, s, part, more0);
		hops(s, d, n);

		stillFalls(pl, s, part, n);
		if (s.ground || s.odd || part.y > 0) fell = s.ground && !p.isOnGround() && part.y <= 0 ? fell - part.y : 0;
		else fell -= part.y;
		lastGround = s.ground;
		lastOdd = s.odd;
		lastAir = !s.ground && !s.odd && !s.missing;
		if (p.isOnGround()) claimsGround(p, part, s);
		if (s.ground && !s.odd && moves.clean() && Math.abs(d.y) < 0.01) {
			safe = to;
			safeTick = ticks;
		}
		go(to);
		return false;
	}

	private void go(Vec3 to) {
		before = pos;
		pos = to;
		trail.add(to);
		if (trail.size() > REMEMBER) trail.poll();
	}

	/** Nothing to check, just keep up with where it is. */
	private void follow(Vec3 to, Vec3 d, int n, String why) {
		boolean glide = why.equals("gliding");
		trust(d, n, glide);
		fell = 0;
		unlanded = 0;
		knock = null;
		lastGround = true;
		lastAir = false;
		glideNow = glide;
		if (!glide) forgetGlide();
		go(to);
	}

	/** A Java client says where it is every tick it moved, even a hair. No word of it: it stood still, up in the air too. */
	private void still(ServerPlayer pl) {
		if (!java || !ticksItself || pos == null || ac.awaitingTeleport() || !ac.clientLoaded || ticks < holdUntil) return;
		String why = unchecked(pl);
		if (why != null) {
			if (why.equals("gliding")) glideNow = true;
			else moves.rest();
			return;
		}
		// just standing there
		if (lastGround && quiet % 5 != 0) {
			moves.rest();
			return;
		}
		Around s = look(pl, pos, pos);
		lastGround = s.ground;
		lastOdd = s.odd;
		lastAir = !s.ground && !s.odd && !s.missing;
		if (s.missing) {
			moves.rest();
			return;
		}
		hold(s, 0, 1);
		fill(pl, s, Vec3.ZERO, 1);
		String type = moves.step(step);
		if (type != null) cheated(pl, s, Vec3.ZERO, pos, type);
	}

	/**
	 * It can open an elytra a moment before the server agrees, and close it a moment after. It glides then, and that's all it
	 * gets to do. Not over and over.
	 */
	private boolean glider(ServerPlayer pl) {
		int late = delayTicks() + 10;
		if (ticks - passTick < 100) return false;
		if (ticks - glideTick >= late) {
			// (Geyser may turn it down without a word to us)
			if (ticks - openTick >= late && java) return false;
			boolean wears = false;
			for (EquipmentSlot slot : EquipmentSlot.values()) wears |= pl.getItemBySlot(slot).has(DataComponents.GLIDER);
			if (!wears) return false;
		}
		passTick = ticks;
		glideUntil = ticks + Math.min(40, late);
		moves.forgive();
		return true;
	}

	/** It did something it can't. Returns true to drop the move (it got set back). */
	private boolean cheated(ServerPlayer pl, Around s, Vec3 d, Vec3 to, String type) {
		if (glider(pl)) return false;
		// Geyser put it back to where it was a moment ago (they don't agree on a block there), and it starts over
		if (!java && d.y > 0 && d.y < 2.5 && ticks - pulledTick > 100) {
			for (Vec3 v : trail) {
				if (v.distanceToSqr(to) > 0.01) continue;
				pulledTick = ticks;
				moves.reset(0, 0);
				return false;
			}
		}
		String[] what = name(type, s, d);
		moves.forgive();
		boolean side = sideways(type);
		if (!flag(side ? Check.SPEED : Check.FLY, what[0], Math.min(5, 1 + moves.by), what[1])) return false;
		return back(pl, side ? "speed" : "fly");
	}

	private long pulledTick = -1000;

	/** Puts it back on the ground it last stood on. With none near, it goes where it would have fallen to by now. */
	private boolean back(ServerPlayer pl, String why) {
		moves.forgive();
		if (!AntiCheat.config.setbacks || pos == null) return false;
		if (safe != null && ticks - safeTick < 200 && safe.distanceTo(pos) < 24 && free(pl, safe)) {
			fell = 0;
			put(safe, why);
		} else put(fallsTo(pl, pos), why);
		return true;
	}

	@Override
	protected void put(Vec3 to, String why) {
		setbackTo = to;
		pos = tickFrom = to;
		before = null;
		quiet = 0;
		knock = null;
		walked = 0;
		landed();
		forgetGlide();
		moves.reset(0, 0.2);
		holdUntil = ticks + (java ? 40 : 100);
		ac.setback(to, Vec3.ZERO, why);
	}

	@Override
	protected boolean dropElytra(ServerPlayer pl) {
		glideUntil = 0;
		passTick = ticks;
		return super.dropElytra(pl);
	}

	private long waitSince = -1;

	public void teleportSent() {
		if (waitSince < 0) waitSince = ticks;
	}

	/** The answer to a teleport came back: it's there now. */
	public void teleported() {
		if (ac.awaitingTeleport()) return;
		ServerPlayer pl = ac.player();
		Vec3 at = pl.position(), v = pl.getDeltaMovement();
		waitSince = -1;
		boolean ours = setbackTo != null && setbackTo.distanceToSqr(at) < 1e-4;
		pos = tickFrom = at;
		before = null;
		quiet = 0;
		movedNow = false;
		trail.clear();
		forgetGlide();
		// (Java goes on right away)
		holdUntil = ticks + (java ? 15 : 100);
		if (ours) {
			moves.reset(0, 0.2);
			return;
		}
		safe = setbackTo = null;
		forgetAnchor();
		fell = 0;
		knock = null;
		walked = 0;
		moves.reset(Math.max(0.42, v.y), Math.max(0.4, Math.hypot(v.x, v.z)));
	}

	/** New world or respawn. */
	public void respawned() {
		pos = tickFrom = before = safe = setbackTo = null;
		forgetAnchor();
		forgetGlide();
		trail.clear();
		pushes.clear();
		placed.clear();
		knock = null;
		fell = 0;
		quiet = walked = 0;
		waitSince = -1;
		claimTick = -1;
		graceUntil = ticks + (java ? 5 : delayTicks() + 20);
	}

	// ------------------------------------------------------------ no fall

	/** The last time it said it landed while it was falling, and how far it had fallen by then. */
	private long claimTick = -1;
	private double claimed;

	private void claimsGround(ServerboundMovePlayerPacket p, Vec3 d, Around s) {
		unlanded = 0;
		if (s.ground || s.odd || s.missing || !s.clean) {
			// it may be right, the next move tells
			if (fell > 0.5 && d.y < -0.2 && !s.odd) {
				claimTick = ticks;
				claimed = fell;
			}
			fell = 0;
			return;
		}
		// nothing but air anywhere near it: the fall goes on
		if (fell >= 1.5 && flag(Check.GROUND, "No Fall", 1, f("said it was on the ground with nothing under it (%.1f blocks into a fall)", fell))) Priv.setOnGround(p, false);
	}

	/** Landing stops a fall. One that's still going this fast a tick later never landed. */
	private void stillFalls(ServerPlayer pl, Around s, Vec3 d, int n) {
		if (claimTick < 0) return;
		boolean lied = n == 1 && ticks - claimTick <= 1 && d.y < -0.25 && !s.odd && !pushing;
		claimTick = -1;
		if (!lied) return;
		fell += claimed;
		if (flag(Check.GROUND, "No Fall", 1, f("said it landed and kept falling (%.1f blocks so far)", fell)) && claimed < 3) pl.fallDistance += claimed;
	}

	/** It stands, but never said it landed: so there was no fall damage. */
	private void landsSecretly(ServerPlayer pl) {
		boolean falling = movedNow && before != null && pos.y - before.y < -0.01;
		if (fell < 3.5 || falling || !lastGround || lastOdd || pl.onGround() || unchecked(pl) != null) {
			unlanded = 0;
			return;
		}
		if (++unlanded < 8) return;
		unlanded = 0;
		double was = fell;
		fell = 0;
		if (!flag(Check.GROUND, "No Fall", 1, f("landed after %.1f blocks and never said so", was))) return;
		pl.fallDistance = 0;
		pl.fallDistance += was;
		pl.doCheckFallDamage(0, -0.01, 0, true);
	}

	// ------------------------------------------------------------ water

	private int swimTicks, swimRun, walked;
	private double swimDist;

	/** Going through water faster than anyone swims. */
	private boolean swims(ServerPlayer pl, Around s, Vec3 d, int n) {
		if (!s.fluid || pushing || dolphin || ticks < spinUntil || s.ground && s.slipMax > 0.9) {
			swimTicks = swimRun = 0;
			swimDist = 0;
			return false;
		}
		// (it may have come in fast)
		if ((swimRun += n) < 12) return false;
		swimTicks += n;
		swimDist += Math.hypot(d.x, d.z);
		if (swimTicks < 20) return false;
		double avg = swimDist / swimTicks, most = 0.55 * Math.max(1, step.speed / 0.13);
		swimTicks = 0;
		swimDist = 0;
		if (avg <= most) return false;
		return flag(Check.SPEED, "Fast Swim", 1, f("%.2f blocks a tick through water or lava", avg)) && back(pl, "speed");
	}

	/** Staying right on top of water or lava with nothing to stand on. Bobbing up and down sinks back in all the time. */
	private boolean waterWalk(ServerPlayer pl, Around s, Vec3 at, int n) {
		boolean on = s.fluid && !s.ground && !pushing && at.y > s.surface - 0.06 && at.y < s.surface + 0.55;
		walked = on ? walked + n : Math.max(0, walked - 3 * n);
		if (walked < 25) return false;
		walked = 0;
		return flag(Check.FLY, "Jesus", 1, "stayed on top of water or lava") && back(pl, "fly");
	}

	// ------------------------------------------------------------ knockback

	private static final class Knock {
		final Vec3 v;
		final double side;
		final int stamp;
		double up = -10;
		/** How far it went along the push in the last 4 steps, and the most that ever was. */
		final double[] last = new double[4];
		int at;
		double best = -10;
		int after;
		boolean wall;
		/** The least it has to go up. */
		double needs;

		Knock(Vec3 v, int stamp) {
			this.v = v;
			this.stamp = stamp;
			needs = v.y * 0.5;
			side = Math.hypot(v.x, v.z);
		}
	}

	private @Nullable Knock knock;
	private long missedTick = -10_000;

	private void knocked(Vec3 v) {
		ServerPlayer pl = ac.player();
		boolean hit = v.y >= 0.25 && Math.hypot(v.x, v.z) >= 0.1;
		if (knock != null) {
			// another one on its way takes this one's place: not a hit, then we can't tell. From another side, only how high counts.
			if (!hit) knock = null;
			else {
				knock.needs = Math.min(knock.needs, v.y * 0.5);
				if (knock.v.x * v.x + knock.v.z * v.z < 0.8 * knock.side * Math.hypot(v.x, v.z)) knock.wall = true;
			}
			return;
		}
		if (!hit || pos == null || ac.awaitingTeleport() || unchecked(pl) != null) return;
		knock = new Knock(v, ac.lag.stamp());
	}

	private void knockStep(Vec3 d, Around s) {
		Knock k = knock;
		if (k == null) return;
		if (s.odd || s.ceiling) {
			knock = null;
			return;
		}
		k.wall |= s.wall || s.pushers > 1;
		k.up = Math.max(k.up, d.y);
		k.last[k.at++ & 3] = k.side < 1e-6 ? 0 : (d.x * k.v.x + d.z * k.v.z) / k.side;
		if (k.at >= 4) k.best = Math.max(k.best, k.last[0] + k.last[1] + k.last[2] + k.last[3]);
	}

	/** Every client tick: did it take the knockback by now? */
	private void knockEnd(ServerPlayer pl) {
		Knock k = knock;
		if (k == null) return;
		if (ac.awaitingTeleport() || unchecked(pl) != null) {
			knock = null;
			return;
		}
		if (!movedNow) knockStep(Vec3.ZERO, look(pl, pos, pos));
		if (knock == null || !ac.lag.has(k.stamp) || ++k.after < 12) return;
		knock = null;
		boolean up = k.up >= k.needs, side = k.side < 0.3 || k.wall || k.best >= k.side * 0.5;
		if (up && side) return;
		boolean again = ticks - missedTick < 1200;
		missedTick = ticks;
		// once can be a block or a plugin in the way
		if (!again) return;
		if (!flag(Check.VELOCITY, "Anti-Knockback", 1, up ? f("only went %.2f blocks with a hit that pushes it back", Math.max(0, k.best)) : "didn't get pushed by a hit") || !AntiCheat.config.setbacks) return;
		// so we push it ourselves
		Vec3 dir = new Vec3(k.v.x / k.side, 0, k.v.z / k.side), at = pos;
		for (double left = Math.min(3, 3.75 * k.side); left > 0; left -= 0.25) {
			Vec3 next = at.add(dir.scale(0.25));
			if (!free(pl, next)) break;
			at = next;
		}
		if (at.distanceToSqr(pos) > 0.01) put(at, "knockback");
	}

	// ------------------------------------------------------------ eating

	private int eating, eatTicks;
	private double eatDist;
	private long ateFast = -10_000;

	/** Running while it eats or drinks. */
	private void eats(ServerPlayer pl, Around s, Vec3 d, int n) {
		ItemStack use = pl.getUseItem();
		boolean food = pl.isUsingItem() && (use.has(DataComponents.FOOD) || use.is(Items.POTION));
		if (!food || s.odd || pushing || s.slipMax > 0.7 || s.pushers > 1) {
			eating = eatTicks = 0;
			eatDist = 0;
			return;
		}
		// what it had left from running is gone after this
		if ((eating += n) < 10) return;
		eatTicks += n;
		eatDist += Math.hypot(d.x, d.z);
		if (eatTicks < 12) return;
		double avg = eatDist / eatTicks, most = 0.17 * Math.max(1, step.speed / 0.13);
		eatTicks = 0;
		eatDist = 0;
		if (avg <= most) return;
		boolean again = ticks - ateFast < 1200 && ticks - ateFast > 0;
		ateFast = ticks;
		eating = 0;
		if (again && flag(Check.SPEED, "No Slow", 1, f("moved %.2f a tick while eating or drinking", avg))) pl.stopUsingItem();
	}

	// ------------------------------------------------------------ little hops for crits

	private long hopTick = -100, hopHit = -100, attackTick = -100;
	private int hops;

	private void hops(Around s, Vec3 d, int n) {
		// no real jump is this small on open flat ground
		if (n == 1 && s.ground && !s.odd && !s.wall && !s.ceiling && !pushing && s.pushers <= 1 && flatHere() && d.y > 0.005 && d.y < 0.3 && Math.hypot(d.x, d.z) < 0.35 && lastFlat) hopTick = ticks;
		lastFlat = Math.abs(d.y) < 1e-4;
	}

	private boolean lastFlat;

	/** Only whole blocks around its feet, all just as high. */
	private boolean flatHere() {
		if (pos == null || Math.abs(pos.y - Math.rint(pos.y)) > 1e-3) return false;
		ServerPlayer pl = ac.player();
		int y = (int) Math.rint(pos.y) - 1;
		for (BlockPos b : BlockPos.betweenClosed(Mth.floor(pos.x - 1), y, Mth.floor(pos.z - 1), Mth.floor(pos.x + 1), y + 1, Mth.floor(pos.z + 1))) {
			if (!pl.level().isLoaded(b)) return false;
			BlockState st = pl.level().getBlockState(b);
			if (b.getY() == y ? !st.isCollisionShapeFullBlock(pl.level(), b) : !st.isAir()) return false;
		}
		return true;
	}

	// ------------------------------------------------------------ every client tick

	private long clock, lastArrival, badTimer;

	public void tickEnd(long arrival) {
		endsSeen = true;
		endTick(arrival);
	}

	private void endTick(long arrival) {
		ServerPlayer pl = ac.player();
		// Real lag brings its ticks later all at once, lost ones get forgotten.
		if (ticksItself && lastArrival != 0) behind = (long) (Math.max(0, behind + arrival - lastArrival - 50_000_000L) * 0.97);
		while (!pongs.isEmpty() && pongs.peek()[2] + behind <= arrival) answer(pongs.poll());
		ticks++;
		if (!on()) {
			clock = 0;
			lastArrival = arrival;
			tickSeen(arrival);
			aims.clear();
			starts.clear();
			targets.clear();
			pushes.clear();
			movedNow = false;
			return;
		}
		if (ticksItself) time(pl, arrival);
		if (!movedNow) {
			quiet++;
			still(pl);
		}
		if (glideNow) {
			glideNow = false;
			if (pos != null && tickFrom != null && !ac.awaitingTeleport()) glides(pl, tickFrom, pos, movedNow ? tickN : 1, java);
		}
		if (pos != null && !ac.awaitingTeleport()) {
			hangs(pl);
			knockEnd(pl);
			landsSecretly(pl);
		}
		judge(pl);
		totemTick(pl);
		movedNow = false;
		tickFrom = pos;
		lastYaw = yaw;
		lastPitch = pitch;
		starts.clear();
		targets.clear();
	}

	/** One tick of its game came in. For Java before 1.21.2 only its moves tell that, ViaVersion makes up the rest. */
	private void time(ServerPlayer pl, long arrival) {
		timer(pl, arrival);
		if (holdsBack(pl, arrival, up(pl))) down(pl);
		lastArrival = arrival;
	}

	/** Not a single move while there's nothing under it. Geyser only sends a spot that changed, so that's hovering. */
	private void hangs(ServerPlayer pl) {
		// (with made up ticks it may just be lagging)
		int every = ticksItself ? 8 : 40;
		if (quiet < every || quiet % every != 0 || ticks < holdUntil || java && !ac.clientLoaded) return;
		String why = unchecked(pl);
		boolean glide = "gliding".equals(why);
		if (why != null && !glide) return;
		Around s = look(pl, pos, pos);
		pushing = livePushes();
		if (!glide && waterWalk(pl, s, pos, 8)) return;
		// right next to a wall it may hold on to something we don't know about, so that takes longer
		if (s.ground || s.odd || !s.sure || !s.clean && quiet < 24) return;
		if (glide) {
			if (quiet >= 16 && flag(Check.FLY, "Elytra Fly", 1, "stopped in mid-air with an elytra for " + quiet + " ticks")) dropElytra(pl);
			return;
		}
		if (flag(Check.FLY, "Hover", 1, "hung in the air for " + quiet + " ticks")) back(pl, "fly");
	}

	/** It ran more ticks than time went by. */
	private void timer(ServerPlayer pl, long arrival) {
		if (clock == 0 || ticks < 100 || !normalRate(pl)) {
			// learns the earliest its ticks come in
			clock = clock == 0 ? arrival : Math.min(clock + 50_000_000L, arrival);
			return;
		}
		clock += 50_000_000L;
		// a phone that was gone for a moment doesn't get to make up for more than this
		long bank = ticksItself || answers() ? 5_000_000_000L : 1_500_000_000L;
		if (arrival - clock > bank) clock = arrival - bank;
		// (and what it didn't make up for in a while is gone)
		if (arrival - clock > 100_000_000L) clock += (arrival - clock) / 200;
		long ahead = clock - arrival;
		if (ahead > (ticksItself ? 250_000_000L : 400_000_000L)) {
			clock = arrival + 150_000_000L;
			boolean again = ticks - badTimer < 200;
			badTimer = ticks;
			if (!again || pos == null || ac.awaitingTeleport() || unchecked(pl) != null) return;
			if (flag(Check.TIMER, "Timer", 1, f("ran %d ms ahead", ahead / 1_000_000L)) && AntiCheat.config.setbacks) {
				Vec3 to = trail.size() < 6 ? pos : trail.stream().skip(trail.size() - 6).findFirst().orElse(pos);
				put(free(pl, to) ? to : pos, "too many ticks");
			}
		} else if (ahead > 0) {
			clock -= Math.min(ahead, 250_000L);
		}
	}

	// ------------------------------------------------------------ hits, digging and clicking

	/** Something it did to a spot this tick, to compare with where it looked. */
	private record Aim(int kind, AABB box, List<Vec3> eyes, String what) {
	}

	private static final int HIT = 0, DIG = 1, CLICK = 2, TWO = 3, THREE = 4, WALL = 5, BURIED = 6, HIDDEN = 7, AIR = 8;
	private final List<Aim> aims = new ArrayList<>(2);
	private final Set<Integer> targets = new HashSet<>(4);
	private final Set<BlockPos> starts = new HashSet<>(4);
	private final Lock hitLock = new Lock(), blockLock = new Lock();
	/** Client ticks of the last few times it did that. */
	private final long[] awayTick = new long[9], awayTick2 = new long[9];

	{
		Arrays.fill(awayTick, -1000);
		Arrays.fill(awayTick2, -1000);
	}

	/** True the second (or third) time within this many ticks. */
	private boolean often(int kind, int within, boolean three) {
		long a = awayTick[kind], b = awayTick2[kind];
		if (ticks == a) return false;
		awayTick2[kind] = a;
		awayTick[kind] = ticks;
		return ticks - (three ? b : a) <= within;
	}

	/** Where its eyes may be: where it was, is and is about to be, standing, sneaking or lying down. */
	private List<Vec3> eyes(ServerPlayer pl) {
		List<Vec3> l = new ArrayList<>(9);
		Vec3 at = pos != null ? pos : pl.position();
		Vec3[] spots = before == null || before.distanceToSqr(at) > 9 ? new Vec3[] {at, pl.position()} : new Vec3[] {at, before, at.add(at.subtract(before)), pl.position()};
		Pose pose = pl.getPose();
		boolean low = pose != Pose.STANDING && pose != Pose.CROUCHING || pl.isInWater() || !free(pl, at);
		for (Vec3 v : spots) {
			l.add(v.add(0, 1.62, 0));
			l.add(v.add(0, 1.27, 0));
			if (low) l.add(v.add(0, 0.4, 0));
		}
		return l;
	}

	private boolean checksHands(ServerPlayer pl) {
		// (one that never takes a teleport doesn't get to do what it wants)
		return ticks >= REMEMBER && ticks >= graceUntil && pos != null && (!ac.awaitingTeleport() || waitSince >= 0 && ticks - waitSince > delayTicks() + 60) && !ac.mightBeSpectator() && !pl.isDeadOrDying();
	}

	private boolean hit(Packet<?> p) {
		attackTick = ticks;
		ServerPlayer pl = ac.player();
		if (!checksHands(pl)) return false;
		boolean cancels = AntiCheat.config.cancelBadHits;
		int id = Combat.targetId(p);
		Entity e = V.level(pl).getEntityOrPart(id);
		if (e == null || e.getRootVehicle() == pl.getRootVehicle()) return false;
		boolean drop = hitLock.on(ticks) && cancels;
		// a fake little hop off flat ground right before the hit, over and over
		if (ticks - hopTick <= 3 && hopTick != hopHit) {
			hopHit = hopTick;
			if (++hops >= 3) {
				hops = 1;
				if (flag(Check.FLY, "Criticals", 1, "keeps doing tiny hops right before it hits")) {
					hitLock.add(ticks, Lock.SHORT);
					drop |= cancels;
				}
			}
		} else if (ticks - hopHit > 200) hops = 0;
		if (targets.add(id) && (targets.size() >= 3 || targets.size() == 2 && often(TWO, 100, true))
				&& flag(Check.MULTI, "Multi Aura", 1, "hit " + targets.size() + " targets in one tick")) {
			hitLock.add(ticks, Lock.SHORT);
			drop |= cancels;
		}
		if (e instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon || !(e instanceof LivingEntity) && !(e instanceof net.minecraft.world.entity.boss.enderdragon.EndCrystal)) return drop;
		AABB box = ac.entities.possibleBox(e);
		if (box == null) return drop;
		box = box.inflate(e.getPickRadius() + 0.1);
		List<Vec3> eyes = eyes(pl);
		double range = Math.max(3, pl.getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE));
		//#if MC >= 1.21.11
		var ar = pl.getMainHandItem().get(DataComponents.ATTACK_RANGE);
		if (ar != null) range = Math.max(range, ar.maxRange() + ar.hitboxMargin());
		//#endif
		// (a creative player on touch reaches much farther)
		if (!ac.mightBeCreative()) {
			double best = Double.MAX_VALUE;
			for (Vec3 eye : eyes) best = Math.min(best, Combat.distance(eye, box));
			double room = (touch() ? 0.7 : java && ticksItself ? 0.25 : 0.4) + (pl.isPassenger() ? 1 : 0);
			// after a lag spike its hits come in late, and what it hit has moved on since
			boolean late = behind > 400_000_000L;
			if (best > range + room) {
				if (late) drop |= cancels && best > range + 1.5;
				else drop |= flag(Check.REACH, "Reach", best > range + 1.2 ? 2 : 1, f("%.2f blocks, max %.2f, %s", best, range, Combat.name(e))) && cancels;
			}
		}
		// On touch the camera can be outside the player and see over a wall it stands behind.
		if (!touch() && !pl.isPassenger() && !sees(pl, eyes, box, null) && often(WALL, 200, false)) {
			drop |= flag(Check.WALL, "Hit Through Wall", 1, "hit " + Combat.name(e) + " behind a wall") && cancels;
		}
		if (!pl.isPassenger()) aims.add(new Aim(HIT, box.inflate(0.3), eyes, Combat.name(e)));
		return drop;
	}

	/** A whole block the player surely has in front of it. */
	private boolean solid(ServerLevel level, BlockPos b) {
		return level.isLoaded(b) && level.getBlockState(b).isCollisionShapeFullBlock(level, b) && !(level.getBlockState(b).getBlock() instanceof net.minecraft.world.level.block.ShulkerBoxBlock)
				&& !ac.world.unsure(b) && !ac.world.settledIn(new AABB(b).deflate(0.1), 40);
	}

	/** Is there a line from its eyes to anywhere on that box with no whole block in the way? */
	private boolean sees(ServerPlayer pl, List<Vec3> eyes, AABB box, @Nullable BlockPos skip) {
		ServerLevel level = V.level(pl);
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		HashMap<Long, Boolean> known = new HashMap<>();
		for (Vec3 eye : eyes) {
			if (box.contains(eye)) return true;
			for (int i = 0; i < 27; i++) {
				Vec3 to = new Vec3(Mth.lerp((i % 3) * 0.5, box.minX, box.maxX), Mth.lerp((i / 3 % 3) * 0.5, box.minY, box.maxY), Mth.lerp((i / 9) * 0.5, box.minZ, box.maxZ));
				Vec3 way = to.subtract(eye);
				int n = (int) Math.ceil(way.length() / 0.15);
				boolean open = true;
				for (int k = 1; k < n && open; k++) {
					double x = eye.x + way.x * k / n, y = eye.y + way.y * k / n, z = eye.z + way.z * k / n;
					int bx = Mth.floor(x), by = Mth.floor(y), bz = Mth.floor(z);
					// only well inside a block: a corner it looks past doesn't count
					if (edge(x - bx) || edge(y - by) || edge(z - bz)) continue;
					m.set(bx, by, bz);
					if (m.equals(skip)) continue;
					Boolean s = known.get(m.asLong());
					if (s == null) known.put(m.asLong(), s = solid(level, m.immutable()));
					open = !s;
				}
				if (open) return true;
			}
		}
		return false;
	}

	private static boolean edge(double d) {
		return d < 0.12 || d > 0.88;
	}

	/** Whole blocks on every side of it: nobody can click or dig that. */
	private boolean buried(ServerLevel level, BlockPos b) {
		for (Direction d : Direction.values()) if (!solid(level, b.relative(d))) return false;
		return true;
	}

	/** What it's digging, since when, and how fast that goes at best. */
	private @Nullable BlockPos digPos;
	private long digTick;
	private double digRate;
	/** How much of each block it had really dug when it broke, for the last few that take a moment. */
	private final ArrayDeque<Double> dug = new ArrayDeque<>();

	private boolean action(ServerboundPlayerActionPacket p) {
		ServerPlayer pl = ac.player();
		BlockPos b = p.getPos();
		switch (p.getAction()) {
			case START_DESTROY_BLOCK -> {
				if (!checksHands(pl)) return false;
				ServerLevel level = V.level(pl);
				if (!level.isLoaded(b)) return false;
				digPos = b.immutable();
				digTick = ticks;
				digRate = ac.blocks.rate(b);
				boolean bad = blockLock.on(ticks);
				starts.add(b.immutable());
				// (a fire on the block it digs counts as one more)
				if (starts.size() >= 4 || starts.size() == 3 && often(THREE, 100, false)) bad |= flag(Check.NUKER, "Nuker", 1, "started breaking " + starts.size() + " blocks in one tick");
				if (buried(level, b)) bad |= often(BURIED, 200, false) && flag(Check.WALL, "Ghost Hand", 1, "started breaking a block with other blocks all around it");
				else if (!touch() && !pl.isPassenger() && !sees(pl, eyes(pl), new AABB(b), b) && often(HIDDEN, 200, false)) bad |= flag(Check.WALL, "Ghost Hand", 1, "started breaking a block behind a wall");
				aims.add(new Aim(DIG, new AABB(b), eyes(pl), "started breaking a block"));
				return bad && ac.blocks.refuse(b, p.getSequence(), null);
			}
			case STOP_DESTROY_BLOCK -> {
				BlockPos was = digPos;
				digPos = null;
				if (!checksHands(pl) || ac.mightBeCreative()) return false;
				if (blockLock.on(ticks)) return ac.blocks.refuse(b, p.getSequence(), null);
				if (was == null || !was.equals(b)) return false;
				double best = Math.max(digRate, ac.blocks.rate(b)) * ac.blocks.boost(b, ac.clientTicks - (ticks - digTick));
				// quick ones say nothing, a tick more or less is half of them
				// (Bedrock counts Haste a little different)
				if (best > 1 / 6.0 || !java && net.minecraft.world.effect.MobEffectUtil.hasDigSpeed(pl)) return false;
				dug.add(Math.min(1, (ticks - digTick + 1) * best));
				if (dug.size() > 8) dug.poll();
				double avg = 0;
				for (double d : dug) avg += d / dug.size();
				// Geyser lets it finish from 65%, so that's what a cheat can get out of it
				if (dug.size() < 8 || avg > (java && ticksItself ? 0.85 : 0.75)) return false;
				return flag(Check.BREAK, "Fast Break", 1, f("broke its last 8 blocks after %.0f%% of the time they take", avg * 100)) && ac.blocks.refuse(b, p.getSequence(), null);
			}
			case ABORT_DESTROY_BLOCK -> digPos = null;
			case RELEASE_USE_ITEM -> {
				if ((!ticksItself || ticks - useTick >= 7) && riptide(pl, pitch)) spinUntil = ticks + 60;
			}
			default -> {
			}
		}
		return false;
	}

	private boolean click(ServerboundUseItemOnPacket p) {
		ServerPlayer pl = ac.player();
		if (!checksHands(pl)) return false;
		var hit = p.getHitResult();
		BlockPos b = hit.getBlockPos();
		Direction side = hit.getDirection();
		ServerLevel level = V.level(pl);
		if (!level.isLoaded(b)) return false;
		if (blockLock.on(ticks)) return ac.blocks.refuse(b, p.getSequence(), side);
		if (level.getBlockState(b).isAir()) {
			// It clicks a block the server doesn't have. One that was only just there, or that Anti-ESP shows it, is fine.
			if (ac.world.unsure(b) || ac.world.settledIn(new AABB(b).deflate(0.1), 40)) return false;
			// One it placed itself a moment ago that got turned down is an honest mistake, but nothing goes on that.
			boolean own = false;
			for (Placed q : placed) own |= q.pos().equals(b);
			if (!own && often(AIR, 100, true)) flag(Check.PLACE, "Air Place", 1, "keeps clicking air to place blocks");
			return AntiCheat.config.on(Check.PLACE.id) && !AntiCheat.config.quiet(Check.PLACE.id) && ac.blocks.refuse(b, p.getSequence(), side);
		}
		if (solid(level, b.relative(side)) && level.getBlockState(b).isCollisionShapeFullBlock(level, b) && buried(level, b) && often(BURIED, 200, false)
				&& flag(Check.WALL, "Ghost Hand", 1, "clicked a block with other blocks all around it")) {
			return ac.blocks.refuse(b, p.getSequence(), side);
		}
		if (!touch() && !pl.isPassenger() && !sees(pl, eyes(pl), new AABB(b).inflate(0.05), b) && often(HIDDEN, 200, false)
				&& flag(Check.WALL, "Ghost Hand", 1, "clicked a block through a wall")) {
			return ac.blocks.refuse(b, p.getSequence(), side);
		}
		if (pl.getItemInHand(p.getHand()).getItem() instanceof net.minecraft.world.item.BlockItem) {
			placed.add(new Placed(b.relative(side).immutable(), ticks));
			if (placed.size() > 40) placed.poll();
			aims.add(new Aim(CLICK, new AABB(b), eyes(pl), "placed a block"));
		}
		return false;
	}

	/** Did it look anywhere near what it hit, dug or placed on this tick? */
	private void judge(ServerPlayer pl) {
		if (aims.isEmpty()) return;
		List<Aim> l = new ArrayList<>(aims);
		aims.clear();
		if (pl.isPassenger()) return;
		for (Aim a : l) {
			double off = 180;
			for (int i = 0; i <= 4; i++) {
				// it may have turned between two ticks and done it halfway
				Vec3 look = Combat.view(Mth.lerp(i / 4F, lastPitch, pitch), lastYaw + Mth.wrapDegrees(yaw - lastYaw) * i / 4F);
				for (Vec3 eye : a.eyes) off = Math.min(off, away(eye, look, a.box));
			}
			// On a phone you tap what you hit, and that can be anywhere on the screen, but not behind you. Bedrock also
			// lets you place in front of the block you stand on without looking at it.
			double most = a.kind == CLICK && !java ? 125 : touch() ? 95 : a.kind == HIT ? 40 : 50;
			if (off <= most || !often(a.kind, 100, a.kind != HIT || touch())) continue;
			String detail = a.what + f(" while looking %.0f degrees away from it", off);
			if (a.kind == HIT) {
				if (flag(Check.AIM, "Kill Aura", 1, "hit " + detail)) hitLock.add(ticks, Lock.SHORT);
			} else if (flag(a.kind == DIG ? Check.BREAK : Check.PLACE, a.kind == DIG ? "Nuker" : "Scaffold", 1, detail)) blockLock.add(ticks, Lock.SHORT);
		}
	}

	/** Degrees between where it looks and the nearest part of the box. 0 right next to it. */
	private static double away(Vec3 eye, Vec3 look, AABB box) {
		if (box.inflate(0.5).contains(eye)) return 0;
		double best = 180;
		for (int i = 0; i < 27; i++) {
			Vec3 to = new Vec3(Mth.lerp((i % 3) * 0.5, box.minX, box.maxX), Mth.lerp((i / 3 % 3) * 0.5, box.minY, box.maxY), Mth.lerp((i / 9) * 0.5, box.minZ, box.maxZ)).subtract(eye);
			double cos = to.dot(look) / Math.max(1e-6, to.length());
			best = Math.min(best, Math.toDegrees(Math.acos(Mth.clamp(cos, -1, 1))));
		}
		return best;
	}

	// ------------------------------------------------------------ totems

	private long poppedAt, clickedAt, fastTotemAt;
	private boolean totemOut;

	/** 35: one of its totems went off (the server just used it up). 31: a fishing rod pulls it in. */
	public void entityEvent(int id, byte event) {
		int self = ac.player().getId();
		pulled(id, event);
		if (event != 35 || id != self) return;
		if (ac.player().getOffhandItem().is(Items.TOTEM_OF_UNDYING)) return;
		poppedAt = System.nanoTime();
		totemOut = true;
	}

	/** Bedrock has no key for the other hand: a new totem there means opening the inventory and moving it. */
	private boolean inventory(ServerboundContainerClickPacket p) {
		clickedAt = System.nanoTime();
		if (java || !totemOut || ping < 0 || clickedAt - poppedAt > (ping + 100) * 1_000_000L) return false;
		// it did this before: this one is too fast to be a hand, so it doesn't go through
		if (fastTotemAt == 0 || clickedAt - fastTotemAt > 600_000_000_000L) return false;
		if (!flag(Check.INVENTORY, "Auto Totem", 1, f("reached for a new totem %d ms after the last one popped, with a ping of %d", (clickedAt - poppedAt) / 1_000_000L, ping))) return false;
		ac.player().containerMenu.sendAllDataToRemote();
		return true;
	}

	private void totemTick(ServerPlayer pl) {
		if (!totemOut) return;
		long now = System.nanoTime();
		if (pl.getOffhandItem().is(Items.TOTEM_OF_UNDYING)) {
			totemOut = false;
			if (ping >= 0 && clickedAt > poppedAt && clickedAt - poppedAt <= (ping + 100) * 1_000_000L) fastTotemAt = now;
		} else if (now - poppedAt > 3_000_000_000L) totemOut = false;
	}
}
