package dev.wardenworks.anticheat.sim;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Check;
import dev.wardenworks.anticheat.platform.Fx;
import dev.wardenworks.anticheat.platform.V;
import java.util.ArrayDeque;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
//#if MC >= 1.21.11
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
//#else
import net.minecraft.world.entity.vehicle.AbstractBoat;
//#endif
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

/**
 * Vehicles the player steers (boats, horses, pigs...). The client works out where they go and the server takes nearly all
 * of it, so this has to: how high and how fast a real one could get from where it was, tick by tick (see
 * {@link VehicleMoves}). One that hangs in the air, climbs or stops moving up there gets put back where it left the ground.
 * Java and Bedrock both.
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
	/** Put back: moves the client sent before it got that are dropped. */
	private int backStamp = -1;

	private VehicleMoves limits;
	private final VehicleMoves.Near near = new VehicleMoves.Near();
	private final VehicleMoves.Animal animal = new VehicleMoves.Animal();
	private long ticks;
	/** It just got on: the client may have it a little off from where the server does. */
	private boolean first;
	private boolean movedNow;
	/** Ticks without a move, and ticks up in the air. */
	private int quiet, airTicks;
	/** Where this tick started, and how many ticks that one counts for. */
	private Vec3 tickFrom;
	private int tickN = 1;
	private double tickSide = -1, tickExcess;

	VehicleCheck(AcPlayer ac) {
		this.ac = ac;
	}

	private boolean bedrock() {
		return ac.bed != null && ac.bed.geyser();
	}

	private boolean on() {
		return AntiCheat.config.enabled && AntiCheat.config.on(Check.VEHICLE.id) && (ac.bed != null ? ac.bed.on() : !ac.exempt());
	}

	private boolean flag(String type, String detail) {
		return ac.bed != null ? ac.bed.flagged(Check.VEHICLE, type, detail) : ac.flag(Check.VEHICLE, type, 1, detail);
	}

	private static String name(Entity v) {
		return v.getType().getDescription().getString().toLowerCase(Locale.ROOT);
	}

	// ------------------------------------------------------------ what we send

	private final ArrayDeque<BedrockMoves.Push> pushes = new ArrayDeque<>();

	/** We pushed some entity. If it's the one it rides, that's the speed it has from then on. */
	void pushed(int id, Vec3 v) {
		if (!rides(id)) return;
		BedrockMoves.Push p = new BedrockMoves.Push(v.y, Math.hypot(v.x, v.z), false, 0);
		p.stamp = ac.lag.stamp();
		add(p);
	}

	/** The vehicle it steers right now is the one with this id. */
	private boolean rides(int id) {
		ServerPlayer pl = ac.player();
		Entity v = pl.getRootVehicle();
		if (v == pl || v.getId() != id || v.getControllingPassenger() != pl) return false;
		if (vehicleId != id) mounted(v);
		return true;
	}

	private void add(BedrockMoves.Push p) {
		pushes.add(p);
		while (pushes.size() > 40) pushes.poll();
	}

	private void livePushes() {
		if (pushes.isEmpty()) return;
		long now = System.nanoTime();
		pushes.removeIf(p -> {
			if (p.used()) return true;
			if (p.stamp < 0) return now > p.until;
			if (!ac.lag.has(p.stamp)) return false;
			if (p.got < 0) p.got = ticks;
			return ticks - p.got > 6;
		});
	}

	/** Spots we put it at. The client goes there and answers with that very spot. */
	private record Jump(Vec3 to, int stamp) {
	}

	private final ArrayDeque<Jump> jumps = new ArrayDeque<>(4);

	/** The server put it somewhere else. */
	void corrected(int id, Vec3 to) {
		if (!rides(id)) return;
		jumps.add(new Jump(to, ac.lag.stamp()));
		while (jumps.size() > 10) jumps.poll();
	}

	private boolean answers(Vec3 pos) {
		boolean yes = false;
		for (Jump j : jumps) yes |= j.to.distanceToSqr(pos) < 1.0E-6;
		if (!yes) {
			while (!jumps.isEmpty() && ac.lag.confirmed() - jumps.peek().stamp > 2) jumps.poll();
			return false;
		}
		while (jumps.poll().to.distanceToSqr(pos) >= 1.0E-6) {
		}
		return true;
	}

	private long dashTick = -1000;

	/** The rider let go of the jump key. A camel or a nautilus dashes then: far, but only every few seconds. */
	void dash(int power) {
		ServerPlayer pl = ac.player();
		if (!(pl.getRootVehicle() instanceof LivingEntity le) || le.getControllingPassenger() != pl) return;
		String kind = le.getType().toShortString();
		boolean camel = kind.startsWith("camel"), nautilus = kind.endsWith("nautilus");
		if (!camel && !nautilus || ticks - dashTick < (camel ? 45 : 32)) return;
		dashTick = ticks;
		double scale = power >= 90 ? 1 : 0.4 + 0.4 * Math.max(0, power) / 90, speed = le.getAttributeValue(Attributes.MOVEMENT_SPEED);
		add(new BedrockMoves.Push((camel ? 1.4285 * le.getAttributeValue(Attributes.JUMP_STRENGTH) + boost(le) : 1.2 * speed) * scale + 0.05,
				(camel ? 22.2222 : 1.2) * speed * scale + 0.1, true, System.nanoTime() + 2_000_000_000L));
	}

	private static double boost(LivingEntity le) {
		var hop = le.getEffect(Fx.JUMP_BOOST);
		return hop == null ? 0 : 0.1 * (hop.getAmplifier() + 1);
	}

	// ------------------------------------------------------------ its moves

	/** How far up and sideways its rides began from where we had them, lately. Getting on again and again is no way up. */
	private double offUp, offSide;
	private long offTick;

	/** Returns true to drop the packet (the vehicle was put back). */
	boolean move(ServerboundMoveVehiclePacket p) {
		ServerPlayer pl = ac.player();
		Entity v = pl.getRootVehicle();
		if (v != pl && v.getControllingPassenger() != pl) {
			// The client only steers what it controls (a saddle, a carrot on a stick...). After it lost control the
			// moves stop within a round trip; ones that keep coming are steering it anyway. The server ignores them.
			vehicleId = -1;
			if (++notSteering >= 40 && notSteering % 20 == 0 && ac.bed == null) {
				ac.flag(Check.VEHICLE, "Entity Control", 1, "kept steering a " + name(v) + " it doesn't control");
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
		if (backStamp >= 0) {
			// put back: what it sent before it got that counts for nothing
			if (!ac.lag.has(backStamp)) return true;
			backStamp = -1;
		}
		if (v.getId() != vehicleId) mounted(v);
		// (ViaVersion makes up the tick ends of older clients, but each of these is a tick of theirs)
		if (movedNow && ac.bed != null && !ac.bed.ticksItself()) tickEnd();
		if (!on()) {
			reset(pos);
			return false;
		}
		boolean bedrock = bedrock(), more = movedNow && tickFrom != null;
		int n = more ? tickN : bedrock ? Mth.clamp(quiet + 1, 1, 5) : 1;
		movedNow = true;
		quiet = 0;
		livePushes();
		if (answers(pos)) {
			last = tickFrom = pos;
			limits.keep(pushes);
			tickN = 1;
			tickSide = lastSide;
			tickExcess = speedExcess;
			return false;
		}
		if (first) {
			first = false;
			double up = pos.y - last.y, side = Math.hypot(pos.x - last.x, pos.z - last.z);
			offUp = Math.max(0, offUp - 0.005 * (ticks - offTick)) + Math.max(0, up);
			offSide = Math.max(0, offSide - 0.1 * (ticks - offTick)) + side;
			offTick = ticks;
			if (up > (bedrock ? 1.2 : 0.7) || side > 5 || offUp > (bedrock ? 2 : 1.4) || offSide > 10) {
				// it doesn't get to pick where the ride starts
				if (!AntiCheat.config.setbacks || AntiCheat.config.silent) return false;
				putBack(v, last);
				return true;
			}
			reset(pos);
			limits.reset(0, Math.min(1, side));
			lastSide = -1;
			return false;
		}
		// more than one move in a tick: the whole way from where the tick started has to fit into that one tick
		if (more) {
			limits.undo(pushes);
			lastSide = tickSide;
			speedExcess = tickExcess;
		} else {
			limits.keep(pushes);
			tickFrom = last;
			tickN = n;
			tickSide = lastSide;
			tickExcess = speedExcess;
		}
		Vec3 prev = last, from = tickFrom, d = pos.subtract(from), part = pos.subtract(prev);
		last = pos;
		VehicleMoves.Near a = around(v, from, pos, limits.dip(n));
		boolean boat = v instanceof AbstractBoat;
		String kind = v.getType().toShortString(), type = null;
		if (boat) type = limits.boat(a, n, d.x, d.y, d.z, v.getGravity(), pushes);
		else if (kind.equals("happy_ghast")) {
			if (tooFast(v, pos, part, n, more, 0.45 * flying(v) + 0.1, 20, "Vehicle Speed")) return true;
		} else if (v instanceof LivingEntity le) type = limits.animal(a, animal(le, kind), n, d.x, d.y, d.z, pushes);
		if (!more) airTicks = a.air() ? airTicks + n : 0;
		if (type == null) {
			if ((a.ground || a.fluid) && limits.clean()) safe = pos;
			if (bedrock) return !kind.equals("happy_ghast") && tooFast(v, pos, part, n, more, !boat ? VehicleMoves.average(animal) : a.slipMax > 0.9 ? 4.5 : 0.9, 40, boat ? "Boat Speed" : "Vehicle Speed");
			return boat && boatSpeed(v, from, pos, prev);
		}
		double by = limits.by;
		limits.forgive();
		boolean side = type.equals("Speed") || type.equals("Teleport");
		String detail = side ? String.format(Locale.ROOT, "%s went %.2f blocks in a tick, %.2f too far lately", name(v), Math.hypot(d.x, d.z), by)
				: airTicks > 1 ? String.format(Locale.ROOT, "%s stayed up in the air for %d ticks (%.2f blocks too high)", name(v), airTicks, by)
				: String.format(Locale.ROOT, "%s went up %.2f blocks in a tick, %.2f too many lately", name(v), d.y, by);
		if (!flag(side ? "Vehicle Speed" : boat ? "Boat Fly" : "Vehicle Fly", detail) || !AntiCheat.config.setbacks) return false;
		putBack(v);
		return true;
	}

	/**
	 * A boat speeds up by at most 0.04 a tick and keeps what the ground under it lets it keep (90% in water or air, 98% on
	 * ice, 98.9% on blue ice), so this tick can't go farther than that from last tick's. Not knowing last tick, it may have
	 * been going full speed for that ground. Boats and mobs bumping it: start over.
	 */
	private boolean boatSpeed(Entity v, Vec3 from, Vec3 pos, Vec3 prev) {
		double side = Math.hypot(pos.x - from.x, pos.z - from.z);
		if (crowded(v, pos) || !pushes.isEmpty()) {
			lastSide = side;
			speedExcess = 0;
			speedSafe = pos;
			return false;
		}
		double f = Math.max(friction(v, from), friction(v, pos));
		if (lastSide < 0) lastSide = 0.06 / (1 - f);
		double max = lastSide * f + 0.04 + 0.02;
		if (side > max + 0.01) speedExcess += side - max;
		else speedExcess = Math.max(0, speedExcess - 0.01);
		lastSide = Math.min(side, max);
		if (speedExcess == 0) speedSafe = pos;
		if (speedExcess <= 0.5) return false;
		String detail = String.format(Locale.ROOT, "boat went %.2f blocks in a tick, %.2f too far lately", side, speedExcess);
		speedExcess = 0;
		if (!flag("Boat Speed", detail) || !AntiCheat.config.setbacks) return false;
		putBack(v, speedSafe != null && speedSafe.distanceTo(pos) < 64 ? speedSafe : prev);
		return true;
	}

	private double wayLong, wayMost, wayMost2;
	private int wayTicks;

	/** How fast it goes on average: for a happy ghast, and on Bedrock, where one tick alone says little. */
	private boolean tooFast(Entity v, Vec3 pos, Vec3 d, int n, boolean more, double most, int over, String type) {
		if (!pushes.isEmpty()) {
			wayLong = wayTicks = 0;
			return false;
		}
		wayLong += type.equals("Vehicle Speed") && !bedrock() ? d.length() : Math.hypot(d.x, d.z);
		wayMost = Math.max(wayMost, most);
		if (!more) wayTicks += n;
		if (wayTicks < over) return false;
		double avg = wayLong / wayTicks;
		// it slides on for a while after it left the ice
		most = Math.max(wayMost, wayMost2);
		wayMost2 = wayMost;
		wayLong = wayTicks = 0;
		wayMost = 0;
		if (avg <= most) return false;
		if (!flag(type, String.format(Locale.ROOT, "%s went %.2f blocks a tick, over and over", name(v), avg)) || !AntiCheat.config.setbacks) return false;
		putBack(v, safe != null && safe.distanceTo(pos) < 64 ? safe : pos);
		return true;
	}

	/** How much faster than usual a happy ghast flies, by its attribute (that counts twice). */
	private static double flying(Entity v) {
		double f = v instanceof LivingEntity le && le.getAttributes().hasAttribute(Attributes.FLYING_SPEED) ? le.getAttributeValue(Attributes.FLYING_SPEED) / 0.05 : 1;
		return Math.max(1, f * f);
	}

	/** Its best speed lately: the server changes it before the client hears about that. */
	private double bestSpeed;
	private long bestUntil;

	private VehicleMoves.Animal animal(LivingEntity le, String kind) {
		VehicleMoves.Animal k = animal;
		double speed = le.getAttributeValue(Attributes.MOVEMENT_SPEED), boost = boost(le);
		if (speed >= bestSpeed || ticks > bestUntil) {
			bestSpeed = speed;
			bestUntil = ticks + 40;
		}
		speed = bestSpeed;
		double jump = le.getAttributes().hasAttribute(Attributes.JUMP_STRENGTH) ? le.getAttributeValue(Attributes.JUMP_STRENGTH) : 0.42;
		k.gravity = le.getGravity();
		k.sink = le.hasEffect(MobEffects.SLOW_FALLING) ? Math.min(0.01, k.gravity) : k.gravity;
		var up = le.getEffect(MobEffects.LEVITATION);
		k.levitation = up == null ? BedrockMoves.NOTHING : 0.05 * (up.getAmplifier() + 1) + 0.05;
		// (anything a player rides steps up a whole block)
		k.step = Math.max(1, le.maxUpStep());
		k.lift = 0.45;
		k.swim = 0.05;
		k.drag = 0.91;
		k.leap = 0;
		k.jump = 0;
		switch (kind) {
			case "horse", "donkey", "mule", "skeleton_horse", "zombie_horse" -> {
				k.speed = speed;
				k.jump = jump + boost;
				k.leap = 0.42;
				if (kind.equals("skeleton_horse")) k.drag = 0.97;
			}
			// these don't jump, they dash (see dash)
			case "camel", "camel_husk" -> k.speed = speed + 0.1;
			// with the boost from the stick
			case "pig" -> k.speed = speed * 0.225 * 2.2;
			case "strider" -> k.speed = speed * 0.55 * 2.2;
			case "nautilus", "zombie_nautilus" -> {
				k.speed = speed * 0.02 + 0.005;
				k.swim = speed * 0.036 + 0.005;
				k.lift = speed * 0.36 + 0.05;
			}
			default -> {
				k.speed = Math.max(0.1, speed) * 1.5;
				k.jump = jump + boost;
				k.leap = 0.42;
			}
		}
		return k;
	}

	// ------------------------------------------------------------ every client tick

	void tickEnd() {
		ticks++;
		ServerPlayer pl = ac.player();
		Entity v = pl.getRootVehicle();
		if (v == pl || v.getControllingPassenger() != pl) {
			vehicleId = -1;
			movedNow = false;
			return;
		}
		if (v.getId() != vehicleId) mounted(v);
		if (!movedNow && ++quiet >= (ac.bed == null ? 20 : 60) && quiet % 20 == 0) hangs(v);
		movedNow = false;
		tickFrom = last;
	}

	/** Its rider steers it, and a real client says where it is every tick. This one stopped doing that up in the air. */
	private void hangs(Entity v) {
		if (!on() || waiting() || !ac.clientLoaded || ac.awaitingTeleport() || !ac.movement.rideSettled() || !falls(v)) return;
		Vec3 at = v.position();
		if (!ac.world.hasChunks(box(v, at).inflate(20)) || !around(v, at, at, 0).air()) return;
		if (flag(v instanceof AbstractBoat ? "Boat Fly" : "Vehicle Fly", name(v) + " hung in the air for " + quiet + " ticks") && AntiCheat.config.setbacks) putBack(v, ground(v, at));
	}

	/** Its own game lets that fall when there's nothing under it. */
	private boolean falls(Entity v) {
		return (v instanceof AbstractBoat || v instanceof LivingEntity) && !v.isNoGravity() && !v.getType().toShortString().equals("happy_ghast") && (ac.bed == null || ac.bed.steers());
	}

	/** What it steers has been up in the air for a moment. */
	boolean inAir() {
		if (airTicks < 5 || vehicleId < 0 || waiting() || !on()) return false;
		ServerPlayer pl = ac.player();
		Entity v = pl.getRootVehicle();
		return v != pl && v.getId() == vehicleId && v.getControllingPassenger() == pl && falls(v);
	}

	/** Down to the ground with it. */
	void down() {
		Entity v = ac.player().getRootVehicle();
		if (v != ac.player()) putBack(v, ground(v, v.position()));
	}

	/** Put back, and the client may not have that yet. */
	private boolean waiting() {
		return backStamp >= 0 && !ac.lag.has(backStamp);
	}

	private void mounted(Entity v) {
		if (limits == null) limits = new VehicleMoves(bedrock());
		vehicleId = v.getId();
		pushes.clear();
		jumps.clear();
		quiet = 0;
		bestUntil = -1;
		reset(v.position());
		first = true;
	}

	private void reset(Vec3 pos) {
		last = tickFrom = pos;
		safe = pos;
		airTicks = 0;
		lastSide = tickSide = -1;
		speedExcess = tickExcess = 0;
		speedSafe = pos;
		wayLong = wayTicks = 0;
		wayMost = wayMost2 = 0;
		tickN = 1;
		if (limits == null) limits = new VehicleMoves(bedrock());
		limits.reset(0, 0);
		limits.keep(pushes);
	}

	// ------------------------------------------------------------ what's around it

	private static AABB box(Entity v, Vec3 pos) {
		return v.getDimensions(v.getPose()).makeBoundingBox(pos);
	}

	/** Ticks in a row, lately, that only blocks the player changed itself held it up. */
	private int ownBlocks;
	private long ownSince = -1000;

	/**
	 * What can hold it up or push it, on the way from one spot to the other. Walls next to it don't. On Java the client has
	 * the same boxes as we do, to the last digit; Bedrock gets some room.
	 */
	private VehicleMoves.Near around(Entity v, Vec3 a, Vec3 b, double dip) {
		VehicleMoves.Near s = near;
		s.clear();
		boolean bedrock = bedrock();
		Level l = v.level();
		if (a.distanceToSqr(b) > 64) a = b;
		AABB start = box(v, a), end = box(v, b), way = start.minmax(end);
		double low = Math.min(Math.min(a.y, b.y), a.y + dip), top = Math.max(a.y, b.y);
		double side = bedrock ? 0.3 : -1.0E-7, down = bedrock ? 0.35 : 0.1, up = bedrock ? 0.65 : 0.05;
		double x0 = way.minX - side, x1 = way.maxX + side, z0 = way.minZ - side, z1 = way.maxZ + side;
		double slipMin = 2, slipMax = 0.6;
		CollisionContext ctx = CollisionContext.of(v);
		BlockPos.MutableBlockPos over = new BlockPos.MutableBlockPos();
		for (BlockPos p : BlockPos.betweenClosed(Mth.floor(way.minX - 0.3), Mth.floor(low - 1.6), Mth.floor(way.minZ - 0.3), Mth.floor(way.maxX + 0.3), Mth.floor(way.maxY + 0.1), Mth.floor(way.maxZ + 0.3))) {
			if (!l.isLoaded(p)) {
				s.stuck = true;
				continue;
			}
			BlockState st = l.getBlockState(p);
			if (st.isAir()) continue;
			boolean touches = p.getX() + 1 > way.minX - 0.05 && p.getX() < way.maxX + 0.05 && p.getZ() + 1 > way.minZ - 0.05 && p.getZ() < way.maxZ + 0.05 && p.getY() < way.maxY + 0.05;
			if (touches) {
				var fluid = st.getFluidState();
				if (!fluid.isEmpty() && p.getY() + fluid.getHeight(l, p) > low - down) {
					s.fluid = true;
					s.surface = Math.max(s.surface, p.getY() + fluid.getHeight(l, p) - a.y);
				}
				if (p.getY() + 1 > low - down) kind(s, st);
				else if (p.getY() + 1 > low - 0.6) s.bounce |= bouncy(st.getBlock());
			}
			VoxelShape shape = st.getCollisionShape(l, p, ctx);
			if (shape.isEmpty()) continue;
			for (AABB part : shape.toAabbs()) {
				AABB q = part.move(p);
				if (q.maxX <= x0 || q.minX >= x1 || q.maxZ <= z0 || q.minZ >= z1 || q.maxY < low - down || q.minY > way.maxY) continue;
				if (q.maxY > top + up) {
					if (q.intersects(start.deflate(0.01)) || q.intersects(end.deflate(0.01))) s.stuck = true;
					continue;
				}
				if (bedrock) {
					over.set(p.getX(), Mth.floor(q.maxY + 0.05), p.getZ());
					if (over.getY() != p.getY() && l.isLoaded(over) && l.getBlockState(over).isCollisionShapeFullBlock(l, over)) continue;
				}
				s.ground = true;
				double slip = st.getBlock().getFriction();
				slipMin = Math.min(slipMin, slip);
				slipMax = Math.max(slipMax, slip);
			}
		}
		s.slipMax = slipMax;
		s.slipMin = slipMin > 1 ? 0.6 : slipMin;
		AABB wide = way.inflate(0.5);
		// the server just changed something here: the client may still have the old block, whatever that was
		if (ac.world.changingIn(wide) || ac.world.settledIn(wide, 3)) s.ground = s.fluid = s.stuck = true;
		if (!ac.world.hasChunks(wide)) s.stuck = true;
		if (ac.world.antiEspFakeIn(new AABB(way.minX, low - 0.3, way.minZ, way.maxX, top + 0.3, way.maxZ))) s.ground = true;
		if (AntiCheat.pistonNear(l, way.inflate(1.5)) || pulled(v)) s.piston = true;
		if (s.air() && ac.world.unsureIn(way.inflate(0.05, 0.3, 0.05))) {
			// it stands on a block it only just put there itself. Fine for a moment, but not all the time.
			if (ticks - ownSince > 200) {
				ownSince = ticks;
				ownBlocks = 0;
			}
			if (++ownBlocks <= 12) s.ground = s.stuck = true;
		}
		for (Entity e : l.getEntities(v, way.inflate(1.5), e -> !e.isSpectator() && e.getRootVehicle() != v)) {
			double moved = Math.min(1, Math.sqrt(e.distanceToSqr(e.xo, e.yo, e.zo))) * 3 + 0.3;
			if (!e.getBoundingBox().inflate(moved).intersects(way)) continue;
			// boats, shulkers, happy ghasts: the client sees them where they were a moment ago
			if (V.collides(e, v)) s.ground = s.stuck = true;
			else if (e.isPushable()) s.pushers++;
		}
		return s;
	}

	/** On a lead that someone else (or a happy ghast) holds: that can lift it. Never far, the lead snaps. */
	private boolean pulled(Entity v) {
		return v instanceof net.minecraft.world.entity.Leashable l && l.isLeashed() && l.getLeashHolder() != null && l.getLeashHolder() != ac.player();
	}

	private static void kind(VehicleMoves.Near s, BlockState st) {
		Block b = st.getBlock();
		s.climb |= st.is(BlockTags.CLIMBABLE) || b instanceof net.minecraft.world.level.block.ScaffoldingBlock;
		s.column |= b instanceof net.minecraft.world.level.block.BubbleColumnBlock;
		s.piston |= b instanceof net.minecraft.world.level.block.piston.MovingPistonBlock || b instanceof net.minecraft.world.level.block.ShulkerBoxBlock;
		s.stuck |= b instanceof net.minecraft.world.level.block.WebBlock || b instanceof net.minecraft.world.level.block.HoneyBlock
				|| b instanceof net.minecraft.world.level.block.SweetBerryBushBlock || b instanceof net.minecraft.world.level.block.PowderSnowBlock;
		s.bounce |= bouncy(b);
	}

	private static boolean bouncy(Block b) {
		return b instanceof net.minecraft.world.level.block.SlimeBlock || b instanceof net.minecraft.world.level.block.BedBlock;
	}

	/** The most speed a boat keeps a tick around here: 0.9 in water or air, more on ice. */
	private static double friction(Entity v, Vec3 pos) {
		AABB box = box(v, pos);
		double f = 0.9;
		for (BlockPos b : BlockPos.betweenClosed(Mth.floor(box.minX - 0.5), Mth.floor(box.minY - 1.0), Mth.floor(box.minZ - 0.5), Mth.floor(box.maxX + 0.5),
				Mth.floor(box.minY), Mth.floor(box.maxZ + 0.5))) {
			f = Math.max(f, v.level().getBlockState(b).getBlock().getFriction());
		}
		return Math.min(f, 0.995);
	}

	/** Something solid close enough to bump it (boats, mobs, players). */
	private static boolean crowded(Entity v, Vec3 pos) {
		AABB box = box(v, pos).inflate(1.5);
		return !v.level().getEntities(v, box, e -> !e.hasPassenger(v) && !v.hasPassenger(e) && !e.isSpectator() && (V.collides(e, v) || e.isPushable())).isEmpty();
	}

	// ------------------------------------------------------------ putting it back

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
		AABB box = box(v, from);
		int drop = 0;
		while (drop < 64 && v.level().noCollision(v, box.move(0, -(drop + 1), 0))) drop++;
		return from.subtract(0, drop, 0);
	}
}
