package dev.wardenworks.anticheat.checks;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Check;
import dev.wardenworks.anticheat.platform.V;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Java players on our own version have an exact check (sim/Movement). That one has to wait now and then: chunks still on
 * their way, a riptide throw, a new game mode, starting over after any of those. It used to believe whatever the client
 * said for that long. This one goes by the most a real client could do until the exact one is back.
 */
public final class Guard extends Loose {
	/** Where it was before this tick. */
	private @Nullable Vec3 from;
	private @Nullable Vec3 safe;
	private long safeTick;

	public Guard(AcPlayer ac) {
		super(ac);
	}

	@Override
	protected int delay() {
		int ping = ac.lag.pingMs();
		return Mth.clamp((ping < 0 ? 350 : ping) * 3 / 2 + 200, 300, 4000);
	}

	@Override
	protected boolean answers() {
		return true;
	}

	@Override
	protected boolean tells() {
		return true;
	}

	@Override
	protected boolean ownBlocks(AABB feet) {
		return ac.world.unsureForSim(feet) || ac.world.hasGhostIn(feet);
	}

	@Override
	protected boolean flag(Check c, String type, double weight, String detail) {
		return ac.flag(c, type, weight, detail);
	}

	@Override
	protected void put(Vec3 to, String why) {
		pos = to;
		moves.reset(0, 0.2);
		landed();
		forgetGlide();
		forgetHold();
		ac.movement.startOver();
		ac.setback(to, Vec3.ZERO, why);
	}

	/** We sent it a push. */
	public void pushed(Vec3 v, boolean adds) {
		push(v.y, Math.hypot(v.x, v.z), adds);
	}

	public void entityEvent(int id, byte event) {
		pulled(id, event);
	}

	/** It let go of an item. Did a trident throw it? */
	public boolean threw(ServerPlayer pl, float pitch) {
		if (!riptide(pl, pitch)) return false;
		spinUntil = ticks + 60;
		return true;
	}

	/** The answer to a teleport came back: it's there now, with this speed. */
	public void teleported() {
		if (ac.awaitingTeleport()) return;
		ServerPlayer pl = ac.player();
		Vec3 v = pl.getDeltaMovement();
		pos = from = pl.position();
		forgetGlide();
		forgetHold();
		moves.reset(Math.max(0.42, v.y), Math.max(0.4, Math.hypot(v.x, v.z)));
	}

	/** New world or respawn. */
	public void respawned() {
		pos = from = safe = null;
		forgetAnchor();
		forgetGlide();
		forgetHold();
		pushes.clear();
		spinUntil = 0;
		moving();
		moves.reset(0.42, 0.4);
	}

	/** The exact check is sure it stands right there. */
	public void stands(Vec3 at) {
		safe = at;
		safeTick = ticks;
	}

	/**
	 * One tick of its game. claimed: where it says it is, null when it said nothing new. watch: the exact check can't tell
	 * right now. exact: it can. With neither nobody checks it (riding, creative). Returns true if it got put back.
	 */
	public boolean tick(@Nullable Vec3 claimed, boolean watch, boolean exact, float yaw, float pitch) {
		ticks++;
		this.yaw = yaw;
		this.pitch = pitch;
		livePushes();
		from = pos;
		moves.keep(pushes);
		Vec3 to = claimed != null ? claimed : pos;
		if (to == null) return false;
		if (pos == null) {
			pos = from = to;
			moves.reset(0.42, 0.4);
			return false;
		}
		if (watch) return judge(to);
		Vec3 d = to.subtract(pos);
		pos = to;
		forgetGlide();
		if (exact) {
			moves.track(d.y, Math.hypot(d.x, d.z));
			forgetHold();
			moving();
		} else {
			trust(d, 1, ac.player().isFallFlying());
			if (!ac.clientLoaded) waits(ac.player(), 0);
		}
		return false;
	}

	/** The exact check couldn't tell about this tick after all. */
	public boolean again(@Nullable Vec3 claimed) {
		if (from == null) return false;
		moves.undo(pushes);
		pos = from;
		return judge(claimed != null ? claimed : from);
	}

	private boolean judge(Vec3 to) {
		ServerPlayer pl = ac.player();
		Vec3 at = pos, d = to.subtract(at);
		pos = to;
		String why = unchecked(pl);
		if (why != null) {
			boolean glide = why.equals("gliding");
			trust(d, 1, glide);
			if (glide) return glides(pl, at, to, 1, true) && AntiCheat.config.setbacks;
			forgetGlide();
			return false;
		}
		forgetGlide();
		pos = at;
		Around s = look(pl, at, to);
		// (before 1.21.4 a client stands still until it has the chunk it's in)
		if (s.missing && !V.LOADED_PACKET && d.lengthSqr() < 1e-8) {
			pos = to;
			waits(pl, 0);
			return false;
		}
		moving();
		hold(s, d.y, 1);
		fill(pl, s, d, 1);
		String type = moves.step(step);
		if (type == null) {
			pos = to;
			if (s.ground && !s.odd && moves.clean() && Math.abs(d.y) < 0.01) stands(to);
			return false;
		}
		if (told(pl, type, to, d, ac.movement.saysGround())) {
			pos = to;
			return false;
		}
		String[] what = name(type, s, d);
		moves.forgive();
		boolean side = sideways(type);
		if (!flag(side ? Check.SPEED : Check.FLY, what[0], Math.min(5, 1 + moves.by), what[1]) || !AntiCheat.config.setbacks) {
			pos = to;
			return false;
		}
		boolean near = safe != null && ticks - safeTick < 200 && safe.distanceTo(at) < 24 && free(pl, safe);
		put(near ? safe : fallsTo(pl, at), side ? "speed" : "fly");
		return true;
	}

	/** Up in the air with nothing to hold on to, and we'd know if that was fine. Riding too. */
	private boolean up(ServerPlayer pl) {
		return pos != null && ac.clientLoaded && !ac.awaitingTeleport() && ticks >= 100 && normalRate(pl)
				&& (ac.movement.rideInAir() || ac.movement.airborne() && unchecked(pl) == null);
	}

	private void down(ServerPlayer pl) {
		if (!AntiCheat.config.setbacks) return;
		if (pl.isPassenger()) ac.movement.rideDown();
		else put(fallsTo(pl, pos), "fly");
	}

	/** One of its ticks came in. */
	public void tickEnd(long arrival) {
		ServerPlayer pl = ac.player();
		if (holdsBack(pl, arrival, up(pl))) down(pl);
	}

	/** End of a server tick. */
	public void serverTick() {
		if (pos == null || ac.exempt()) return;
		ServerPlayer pl = ac.player();
		if (silent(pl, up(pl))) down(pl);
	}
}
