package dev.wardenworks.anticheat.sim;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Check;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
//#if MC >= 1.21.11
import net.minecraft.world.entity.animal.happyghast.HappyGhast;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
//#elif MC >= 1.21.6
import net.minecraft.world.entity.animal.HappyGhast;
import net.minecraft.world.entity.vehicle.AbstractBoat;
//#else
import net.minecraft.world.entity.vehicle.AbstractBoat;
//#endif
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Vehicles the player steers (boats, horses, pigs...). Away from anything that holds it up, a vehicle falls: a boat
 * speeds up downward by exactly 0.04 a tick, a ridden animal by its gravity with 2% drag. One that hangs in the air
 * or floats down slowly is a vehicle fly cheat; it gets put back where it left the ground.
 */
final class VehicleCheck {
	private final AcPlayer ac;
	private int vehicleId = -1;
	/** Vehicle moves in a row for one the player doesn't control. */
	private int notSteering;
	/** A boat's sideways distance last tick (-1 unknown), and how far past what it can do it went lately. */
	private double lastSide = -1, speedExcess;
	private Vec3 speedSafe;
	private Vec3 last;
	private Vec3 safe;
	private double lastDy;
	private int airTicks;
	private double excess;
	/** The server pushed or moved the vehicle: unsure until the client has it. */
	private int nudgeStamp = -1;
	/** Put back: moves the client sent before it got that are dropped. */
	private int backStamp = -1;

	VehicleCheck(AcPlayer ac) {
		this.ac = ac;
	}

	void nudged(int id) {
		if (id == vehicleId) nudgeStamp = ac.lag.stamp();
	}

	/** Returns true to drop the packet (the vehicle was put back). */
	boolean move(ServerboundMoveVehiclePacket p) {
		ServerPlayer pl = ac.player();
		Entity v = pl.getRootVehicle();
		if (v != pl && v.getControllingPassenger() != pl) {
			// The client only steers what it controls (a saddle, a carrot on a stick...). After it lost control the
			// moves stop within a round trip; ones that keep coming are steering it anyway. The server ignores them.
			vehicleId = -1;
			if (++notSteering >= 40 && notSteering % 20 == 0) {
				ac.flag(Check.VEHICLE, "Entity Control", 1, "kept steering a " + v.getType().getDescription().getString().toLowerCase(Locale.ROOT) + " it doesn't control");
			}
			return false;
		}
		notSteering = 0;
		if (v == pl) {
			vehicleId = -1;
			return false;
		}
		//#if MC >= 1.21.4
		Vec3 pos = p.position();
		//#else
		Vec3 pos = new Vec3(p.getX(), p.getY(), p.getZ());
		//#endif
		if (v.getId() != vehicleId) {
			vehicleId = v.getId();
			reset(pos);
			return false;
		}
		if (backStamp >= 0) {
			if (!ac.lag.has(backStamp)) return true;
			backStamp = -1;
		}
		Vec3 prev = last;
		last = pos;
		if (!AntiCheat.config.enabled || !ac.on(Check.VEHICLE) || ac.exempt() || prev == null) {
			reset(pos);
			return false;
		}
		if (nudgeStamp >= 0) {
			if (!ac.lag.has(nudgeStamp)) {
				reset(pos);
				return false;
			}
			nudgeStamp = -1;
		}
		double dy = pos.y - prev.y;
		double expected;
		if (v instanceof AbstractBoat) {
			expected = lastDy - v.getGravity();
		} else if (v instanceof LivingEntity le && !happyGhast(v)) {
			if (le.hasEffect(MobEffects.LEVITATION) || le.hasEffect(MobEffects.SLOW_FALLING)) {
				reset(pos);
				return false;
			}
			expected = (lastDy - le.getGravity()) * 0.98;
		} else {
			reset(pos);
			return false;
		}
		// A boat speeds up by at most 0.04 a tick and keeps what the ground under it lets it keep (90% in water or
		// air, 98% on ice, 98.9% on blue ice), so this tick can't go farther than that from last tick's. Not knowing
		// last tick, it may have been going full speed for that ground. Boats and mobs bumping it: start over.
		if (v instanceof AbstractBoat) {
			double side = Math.hypot(pos.x - prev.x, pos.z - prev.z);
			if (crowded(v, pos)) {
				lastSide = side;
				speedExcess = 0;
				speedSafe = pos;
			} else {
				double f = Math.max(friction(v, prev), friction(v, pos));
				if (lastSide < 0) lastSide = 0.06 / (1 - f);
				double max = lastSide * f + 0.04 + 0.02;
				if (side > max + 0.01) speedExcess += side - max;
				else speedExcess = Math.max(0, speedExcess - 0.01);
				lastSide = Math.min(side, max);
				if (speedExcess == 0) speedSafe = pos;
			}
			if (speedExcess > 0.5) {
				String detail = String.format(Locale.ROOT, "boat went %.2f blocks in a tick, %.2f too far lately", side, speedExcess);
				speedExcess = 0;
				if (ac.flag(Check.VEHICLE, "Boat Speed", 1, detail) && AntiCheat.config.setbacks) {
					putBack(v, speedSafe != null && speedSafe.distanceTo(pos) < 64 ? speedSafe : prev);
					return true;
				}
			}
		}
		if (v.isNoGravity() || held(v, pos) || held(v, prev)) {
			safe = pos;
			airTicks = 0;
			excess = 0;
			lastDy = dy;
			return false;
		}
		airTicks++;
		// the first tick in the air can start with any speed (a jump, a bump); after that it has to fall
		if (airTicks >= 2 && dy > expected + 0.003) excess += dy - expected;
		lastDy = dy;
		if (excess < 0.3) return false;
		String detail = String.format(Locale.ROOT, "%s stayed up in the air for %d ticks (%.2f blocks too high)",
				v.getType().getDescription().getString().toLowerCase(Locale.ROOT), airTicks, excess);
		excess = 0;
		if (!ac.flag(Check.VEHICLE, v instanceof AbstractBoat ? "Boat Fly" : "Vehicle Fly", 1, detail) || !AntiCheat.config.setbacks) return false;
		putBack(v);
		return true;
	}

	private void reset(Vec3 pos) {
		last = pos;
		safe = pos;
		airTicks = 0;
		excess = 0;
		lastDy = 0;
		lastSide = -1;
		speedExcess = 0;
		speedSafe = pos;
	}

	/** The most speed a boat keeps a tick around here: 0.9 in water or air, more on ice. */
	private static double friction(Entity v, Vec3 pos) {
		AABB box = v.getDimensions(v.getPose()).makeBoundingBox(pos);
		double f = 0.9;
		for (BlockPos b : BlockPos.betweenClosed(Mth.floor(box.minX - 0.5), Mth.floor(box.minY - 1.0), Mth.floor(box.minZ - 0.5), Mth.floor(box.maxX + 0.5),
				Mth.floor(box.minY), Mth.floor(box.maxZ + 0.5))) {
			f = Math.max(f, v.level().getBlockState(b).getBlock().getFriction());
		}
		return Math.min(f, 0.995);
	}

	/** Something solid close enough to bump it (boats, mobs, players). */
	private static boolean crowded(Entity v, Vec3 pos) {
		AABB box = v.getDimensions(v.getPose()).makeBoundingBox(pos).inflate(1.5);
		return !v.level().getEntities(v, box, e -> !e.hasPassenger(v) && !v.hasPassenger(e) && !e.isSpectator() && (dev.wardenworks.anticheat.platform.V.collides(e, v) || e.isPushable())).isEmpty();
	}

	/** Back to where it left the ground, or straight down to the ground if that's far. */
	private void putBack(Entity v) {
		putBack(v, safe != null && last != null && safe.distanceTo(last) < 64 ? safe : ground(v, last));
	}

	private void putBack(Entity v, Vec3 to) {
		//#if MC >= 1.21.5
		v.absSnapTo(to.x, to.y, to.z);
		//#else
		v.absMoveTo(to.x, to.y, to.z);
		//#endif
		v.setDeltaMovement(Vec3.ZERO);
		//#if MC >= 1.21.4
		ac.conn.send(ClientboundMoveVehiclePacket.fromEntity(v));
		//#else
		ac.conn.send(new ClientboundMoveVehiclePacket(v));
		//#endif
		backStamp = ac.lag.stamp();
		ac.note("vehicle put back to " + String.format(Locale.ROOT, "%.2f %.2f %.2f", to.x, to.y, to.z));
		reset(to);
	}

	private static Vec3 ground(Entity v, Vec3 from) {
		AABB box = v.getDimensions(v.getPose()).makeBoundingBox(from);
		int drop = 0;
		while (drop < 64 && v.level().noCollision(v, box.move(0, -(drop + 1), 0))) drop++;
		return from.subtract(0, drop, 0);
	}

	/**
	 * Anything that can hold a vehicle up or push it: blocks close below or around (ground, water, lava, webs,
	 * ladders...), blocks the client may see differently, and solid entities like other boats.
	 */
	private boolean held(Entity v, Vec3 pos) {
		AABB box = v.getDimensions(v.getPose()).makeBoundingBox(pos);
		Level l = v.level();
		AABB near = box.inflate(0.3).expandTowards(0, -0.6, 0);
		if (!ac.world.hasChunks(near) || ac.world.unsureIn(near.inflate(1.0))) return true;
		for (BlockPos b : BlockPos.betweenClosed(Mth.floor(near.minX), Mth.floor(near.minY), Mth.floor(near.minZ), Mth.floor(near.maxX),
				Mth.floor(near.maxY), Mth.floor(near.maxZ))) {
			if (!l.getBlockState(b).isAir()) return true;
		}
		return !l.getEntities(v, box.inflate(1.0), e -> dev.wardenworks.anticheat.platform.V.collides(e, v) && !e.hasPassenger(v) && !v.hasPassenger(e)).isEmpty();
	}

	/** Happy ghasts (1.21.6+) fly on their own, so they aren't checked for falling. */
	private static boolean happyGhast(Entity v) {
		//#if MC >= 1.21.6
		return v instanceof HappyGhast;
		//#else
		return false;
		//#endif
	}
}
