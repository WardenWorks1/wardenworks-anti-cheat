package dev.wardenworks.anticheat.world;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntList;
import java.util.ArrayList;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Where each entity is on this player's screen. We see every position we send; the client moves the entity to it
 * over a few ticks. Until a pong confirms a position (and the client had a few ticks to get there), the older
 * positions still count, so hits on them are fine.
 */
public final class ClientEntities {
	/** Ticks the client takes to move an entity to a new position (vanilla default is 3; some take longer). */
	static final int SETTLE_TICKS = 4;
	/** How long a spot it left still counts a little (see {@link #widen}). */
	static final int TRAIL_TICKS = 16;

	public static final class Pos {
		final double x, y, z;
		final int stamp;
		final long sentNanos;
		/** Client tick when the pong confirmed it, or -1. */
		long confirmedTick = -1;

		Pos(Vec3 v, int stamp) {
			this.x = v.x;
			this.y = v.y;
			this.z = v.z;
			this.stamp = stamp;
			this.sentNanos = System.nanoTime();
		}
	}

	public static final class Tracked {
		public final int id;
		final VecDeltaCodec codec = new VecDeltaCodec();
		final ArrayList<Pos> positions = new ArrayList<>(4);
		/** Spots from before those that it only left a few ticks ago, oldest first. */
		final ArrayList<Pos> left = new ArrayList<>(4);
		/** Where a client more than maxPing behind may still have it: {min x, y, z, max x, y, z}. Until it has the spot after those. */
		double @Nullable [] late;
		@Nullable Pos lateAfter;
		/** Removal sent with this stamp, or -1. */
		int removedStamp = -1;
		/** Stamp of its spawn: the client can't have it before the ping just before that is answered. */
		int spawnStamp;
		/** The size it had when we last sent anything about it. */
		double width, height;
		/** Size changes (scale, pose) not confirmed yet: keep the bigger box until then. */
		int sizeStamp = -1;
		double bigWidth, bigHeight;
		/** What it rides, as we last told the client. -1 for nothing. */
		int vehicle = -1;
		/** Got on or off something with this stamp, or -1. Where the client shows it isn't clear until it has that. */
		int rideStamp = -1;
		long rideNanos, rideTick = Long.MIN_VALUE / 2;
		/** Pushes the player on the client (a mob, not an armor stand): how wide, and pushes a tick (players 2). 0 if not. */
		double pushWidth;
		int pushes;
		/** An end crystal, and whether this client hit it (client mods take a crystal away the moment they hit it). */
		boolean crystal, crystalHit;
		/** A fishing hook: who threw it, and what it's stuck in (-1 for nothing). */
		int owner = -1, hooked = -1;
		boolean ravager;
		/** Something to stand on or bump into (boats, shulkers, happy ghasts). */
		boolean solid;
		/** Where its middle may be, over all positions kept (kept up to date while boundsOk). */
		double minX, minZ, maxX, maxZ;
		boolean boundsOk;

		Tracked(int id) {
			this.id = id;
		}

		Vec3 last() {
			Pos p = positions.get(positions.size() - 1);
			return new Vec3(p.x, p.y, p.z);
		}
	}

	/** False if we missed packets (the mod was off for a while): no ghost checks then. */
	public boolean complete = true;
	private final AcPlayer ac;
	private final Int2ObjectOpenHashMap<Tracked> map = new Int2ObjectOpenHashMap<>();
	/** Entities removed and confirmed, so a hit on them is a ghost hit. Cleared on respawn. */
	private final it.unimi.dsi.fastutil.ints.IntOpenHashSet gone = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
	/**
	 * Positions, removals and size changes in the order they went out (stamps only grow), so a pong only looks at
	 * the ones it confirms. Old entries for positions already dropped just get skipped.
	 */
	private final java.util.ArrayDeque<Pos> unconfirmed = new java.util.ArrayDeque<>();
	private final java.util.ArrayDeque<Tracked> marks = new java.util.ArrayDeque<>();
	private final it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue markStamps = new it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue();
	private int unconfirmedLimit = 4096, marksLimit = 4096;
	/** The ones a player can stand on. Ones that are gone drop out in {@link #solidLeft}. */
	private final ArrayList<Tracked> solids = new ArrayList<>(4);

	public ClientEntities(AcPlayer ac) {
		this.ac = ac;
	}

	public void clear() {
		clearStamp = ac.lag.stamp();
		map.clear();
		gone.clear();
		unconfirmed.clear();
		marks.clear();
		markStamps.clear();
		riders.clear();
		solids.clear();
	}

	public @Nullable Tracked get(int id) {
		return map.get(id);
	}

	/** Did the client ever get this entity, and might it still have it? */
	public boolean known(int id) {
		Tracked t = map.get(id);
		return t != null;
	}

	/**
	 * The box of an end crystal the client has or had until a moment ago, or null if this isn't one. The server may
	 * have taken it away already (someone else blew it up) while the client still sees it and hits it.
	 */
	public @Nullable AABB crystalBox(int id) {
		Tracked t = map.get(id);
		if (t == null || !t.crystal || t.positions.isEmpty()) return null;
		Vec3 at = t.last();
		return new AABB(at.x - 1, at.y, at.z - 1, at.x + 1, at.y + 2, at.z + 1);
	}

	/** The client hit this crystal: a mod like Crystal Optimizer takes it away right then, so it may not see it anymore. */
	public void crystalHit(int id) {
		Tracked t = map.get(id);
		if (t != null && t.crystal) t.crystalHit = true;
	}

	/** The respawn that last cleared the list: the client may still have the old world's entities until it has it. */
	private int clearStamp = -1;

	/**
	 * The last ping sent before this entity's spawn went out. Until that ping is answered the client can't have the
	 * entity. -1 if we can't tell (not tracked, a respawn on its way, nothing pinged before it).
	 */
	public int spawnPing(int id) {
		Tracked t = map.get(id);
		if (t == null || !complete || t.spawnStamp <= 0 || clearStamp >= 0 && !ac.lag.has(clearStamp)) return -1;
		return t.spawnStamp - 1;
	}

	public boolean surelyGone(int id) {
		return gone.contains(id) && !map.containsKey(id);
	}

	private void moved(Tracked t, Vec3 v) {
		// the server sends a mob's spot again now and then even when it didn't move: nothing new for the client
		if (!t.positions.isEmpty()) {
			Pos last = t.positions.get(t.positions.size() - 1);
			if (last.x == v.x && last.y == v.y && last.z == v.z) return;
		}
		Pos p = new Pos(v, ac.lag.stamp());
		t.positions.add(p);
		if (t.positions.size() == 1) {
			t.minX = t.maxX = p.x;
			t.minZ = t.maxZ = p.z;
			t.boundsOk = true;
		} else if (t.boundsOk) {
			t.minX = Math.min(t.minX, p.x);
			t.maxX = Math.max(t.maxX, p.x);
			t.minZ = Math.min(t.minZ, p.z);
			t.maxZ = Math.max(t.maxZ, p.z);
		}
		// keeps the list short for mobs nobody looks at
		if (t.positions.size() > 12) prune(t, p.sentNanos);
		if (t.positions.size() > 64) {
			late(t, t.positions.get(0), t.positions.get(1));
			t.positions.remove(0);
			t.left.clear();
			t.boundsOk = false;
		}
		unconfirmed.add(p);
		// a client that holds its pongs back: keep the line no longer than what's really waiting
		if (unconfirmed.size() > unconfirmedLimit) {
			ArrayList<Pos> all = new ArrayList<>();
			for (Tracked o : map.values()) for (Pos q : o.positions) if (q.confirmedTick < 0) all.add(q);
			all.sort((a, b) -> Integer.compare(a.stamp, b.stamp));
			unconfirmed.clear();
			unconfirmed.addAll(all);
			unconfirmedLimit = Math.max(4096, all.size() * 4);
		}
	}

	private void mark(Tracked t, int stamp) {
		marks.add(t);
		markStamps.enqueue(stamp);
		if (marks.size() > marksLimit) {
			ArrayList<long[]> all = new ArrayList<>();
			ArrayList<Tracked> ts = new ArrayList<>();
			for (Tracked o : map.values()) {
				if (o.removedStamp >= 0) {
					all.add(new long[] {o.removedStamp, ts.size()});
					ts.add(o);
				}
				if (o.sizeStamp >= 0) {
					all.add(new long[] {o.sizeStamp, ts.size()});
					ts.add(o);
				}
				if (o.rideStamp >= 0) {
					all.add(new long[] {o.rideStamp, ts.size()});
					ts.add(o);
				}
			}
			all.sort((a, b) -> Long.compare(a[0], b[0]));
			marks.clear();
			markStamps.clear();
			for (long[] e : all) {
				marks.add(ts.get((int) e[1]));
				markStamps.enqueue((int) e[0]);
			}
			marksLimit = Math.max(4096, all.size() * 4);
		}
	}

	public void add(ClientboundAddEntityPacket p) {
		Tracked t = new Tracked(p.getId());
		Vec3 v = new Vec3(p.getX(), p.getY(), p.getZ());
		t.codec.setBase(v);
		moved(t, v);
		// sent again before the client surely let go of the old one: it may still have that one
		Tracked old = map.get(p.getId());
		t.spawnStamp = old != null ? old.spawnStamp : t.positions.get(0).stamp;
		t.crystal = p.getType() == net.minecraft.world.entity.EntityType.END_CRYSTAL;
		if (p.getType() == net.minecraft.world.entity.EntityType.FISHING_BOBBER) t.owner = p.getData();
		t.ravager = p.getType() == net.minecraft.world.entity.EntityType.RAVAGER;
		map.put(p.getId(), t);
		gone.remove(p.getId());
		if (AntiCheat.server != null) {
			var e = ac.player().level().getEntity(p.getId());
			if (e != null) {
				t.width = e.getBbWidth();
				t.height = e.getBbHeight();
				t.solid = dev.wardenworks.anticheat.platform.V.collides(e, ac.player());
				//#if MC >= 1.21.6
				t.solid |= e.getType() == net.minecraft.world.entity.EntityType.HAPPY_GHAST;
				//#endif
				if (t.solid) solids.add(t);
			}
			if (e instanceof net.minecraft.world.entity.LivingEntity && !(e instanceof net.minecraft.world.entity.decoration.ArmorStand)) {
				t.pushWidth = e.getBbWidth();
				t.pushes = e instanceof net.minecraft.world.entity.player.Player ? 2 : 1;
			}
		}
	}

	/**
	 * Mobs the client may have touching this box that weren't counted yet (not in skip): ones the server already has
	 * far off (knocked away while the client lags behind) or took away (dead, the removal not surely there yet). Each
	 * as {min x, min z, max x, max z of where its middle may be, its width, pushes a tick}.
	 */
	public void clientPushers(AABB near, it.unimi.dsi.fastutil.ints.IntSet skip, java.util.function.Consumer<double[]> out) {
		for (Tracked t : map.values()) {
			if (t.pushes == 0 || t.positions.isEmpty()) continue;
			double w = Math.max(t.pushWidth, t.sizeStamp >= 0 ? t.bigWidth : 0) / 2;
			// every spot it has, old ones too: most mobs are nowhere near even then (dropping old spots only shrinks this)
			if (!t.boundsOk) bounds(t);
			if (t.maxX + w < near.minX || t.minX - w > near.maxX || t.maxZ + w < near.minZ || t.minZ - w > near.maxZ || skip.contains(t.id)) continue;
			prune(t);
			double[] c = range(t);
			if (c[2] + w < near.minX || c[0] - w > near.maxX || c[3] + w < near.minZ || c[1] - w > near.maxZ) continue;
			out.accept(new double[] {c[0], c[1], c[2], c[3], w * 2, t.pushes});
		}
	}

	/**
	 * Might the client still have something solid in this box that the server took away or moved off already? Breaking
	 * the boat you stand on takes it away here right with the hit, but the client stands on it until it hears about it.
	 */
	public boolean solidLeft(AABB near) {
		if (solids.isEmpty()) return false;
		var level = ac.player().level();
		boolean left = false;
		for (int i = solids.size() - 1; i >= 0; i--) {
			Tracked t = solids.get(i);
			if (map.get(t.id) != t) {
				solids.remove(i);
				continue;
			}
			if (left) continue;
			var e = level.getEntity(t.id);
			if (e != null && !e.isRemoved() && e.getBoundingBox().intersects(near)) continue;
			AABB b = possibleBox(t.id, 0, 0);
			left = b != null && b.intersects(near);
		}
		return left;
	}

	public void remove(IntList ids) {
		int stamp = ac.lag.stamp();
		for (int i = 0; i < ids.size(); i++) {
			Tracked t = map.get(ids.getInt(i));
			if (t != null && t.removedStamp < 0) {
				t.removedStamp = stamp;
				// whoever rode it falls off on the client, no packet says so
				int[] was = riders.remove(t.id);
				if (was != null) for (int r : was) getsOff(r, t.id);
				mark(t, stamp);
			}
		}
	}

	public void move(ClientboundMoveEntityPacket p) {
		if (!p.hasPosition()) return;
		Tracked t = map.get(dev.wardenworks.anticheat.platform.Priv.entityId(p));
		if (t == null) return;
		Vec3 v = t.codec.decode(p.getXa(), p.getYa(), p.getZa());
		t.codec.setBase(v);
		moved(t, v);
	}

	public void teleport(ClientboundTeleportEntityPacket p) {
		Tracked t = map.get(p.id());
		if (t == null) return;
		// relative parts are relative to where the client has it; the newest position is our best guess
		Vec3 base = t.last();
		Vec3 v = PositionMoveRotation.calculateAbsolute(new PositionMoveRotation(base, Vec3.ZERO, 0, 0), p.change(), p.relatives()).position();
		t.codec.setBase(v);
		moved(t, v);
		if (!p.relatives().isEmpty()) moved(t, base.add(p.change().position()));
	}

	public void sync(ClientboundEntityPositionSyncPacket p) {
		Tracked t = map.get(p.id());
		if (t == null) return;
		Vec3 v = p.values().position();
		t.codec.setBase(v);
		moved(t, v);
	}

	/** Who rides what, as we last sent it: vehicle id to its riders' ids. */
	private final Int2ObjectOpenHashMap<int[]> riders = new Int2ObjectOpenHashMap<>();

	public void passengers(ClientboundSetPassengersPacket p) {
		int v = p.getVehicle();
		int[] now = p.getPassengers(), was = now.length == 0 ? riders.remove(v) : riders.put(v, now);
		for (int id : now) rides(id, v);
		if (was != null) for (int id : was) if (!contains(now, id)) getsOff(id, v);
	}

	private static boolean contains(int[] ids, int id) {
		for (int i : ids) if (i == id) return true;
		return false;
	}

	private void getsOff(int id, int vehicle) {
		Tracked t = map.get(id);
		if (t != null && t.vehicle == vehicle) rides(id, -1);
	}

	private void rides(int id, int vehicle) {
		Tracked t = map.get(id);
		if (t == null || t.vehicle == vehicle) return;
		t.vehicle = vehicle;
		t.rideStamp = ac.lag.stamp();
		t.rideNanos = System.nanoTime();
		mark(t, t.rideStamp);
	}

	public void data(ClientboundSetEntityDataPacket p) {
		Tracked t = map.get(p.id());
		if (t != null && t.owner >= 0) {
			// FishingHook.DATA_HOOKED_ENTITY: the only number a hook has past Entity's own eight, the id plus one
			for (var v : p.packedItems()) if (v.id() >= 8 && v.value() instanceof Integer i) t.hooked = i - 1;
			return;
		}
		sizeMayChange(p.id());
	}

	public void attributes(ClientboundUpdateAttributesPacket p) {
		sizeMayChange(p.getEntityId());
	}

	private void sizeMayChange(int id) {
		Tracked t = map.get(id);
		if (t == null || AntiCheat.server == null) return;
		var e = ac.player().level().getEntity(id);
		if (e == null) return;
		// the size it had before counts too: a player who just sneaked or took off is still tall on the client
		t.bigWidth = Math.max(t.sizeStamp >= 0 ? t.bigWidth : t.width, e.getBbWidth());
		t.bigHeight = Math.max(t.sizeStamp >= 0 ? t.bigHeight : t.height, e.getBbHeight());
		t.width = e.getBbWidth();
		t.height = e.getBbHeight();
		t.sizeStamp = ac.lag.stamp();
		mark(t, t.sizeStamp);
	}

	/** Pongs arrived. */
	public void confirmed(int confirmed) {
		long tick = ac.clientTicks;
		while (!unconfirmed.isEmpty() && ac.lag.has(unconfirmed.peekFirst().stamp)) {
			Pos p = unconfirmed.pollFirst();
			if (p.confirmedTick < 0) p.confirmedTick = tick;
		}
		while (!marks.isEmpty() && ac.lag.has(markStamps.firstInt())) {
			Tracked t = marks.pollFirst();
			markStamps.dequeueInt();
			if (map.get(t.id) != t) continue; // sent again since, as a new one
			if (t.removedStamp >= 0 && ac.lag.has(t.removedStamp)) {
				map.remove(t.id);
				gone.add(t.id);
				continue;
			}
			if (t.sizeStamp >= 0 && ac.lag.has(t.sizeStamp)) t.sizeStamp = -1;
			if (t.rideStamp >= 0 && ac.lag.has(t.rideStamp)) {
				t.rideStamp = -1;
				t.rideTick = tick;
			}
		}
		if (gone.size() > 4096) gone.clear();
	}

	/** Drops positions the client surely moved past, and ones older than maxPing (backtrack). */
	private void prune(Tracked t) {
		prune(t, System.nanoTime());
	}

	private void prune(Tracked t, long now) {
		long tick = ac.clientTicks;
		long maxAge = AntiCheat.config.maxPing * 1_000_000L;
		int keepFrom = 0;
		for (int i = t.positions.size() - 1; i > 0; i--) {
			Pos p = t.positions.get(i);
			boolean settled = p.confirmedTick >= 0 && tick - p.confirmedTick >= SETTLE_TICKS;
			boolean tooOld = now - p.sentNanos > maxAge;
			if (settled || tooOld) {
				keepFrom = i;
				break;
			}
		}
		if (keepFrom > 0) {
			for (int i = 0; i < keepFrom; i++) {
				// it went on to the next spot when the client got that one
				Pos after = t.positions.get(i + 1);
				long next = after.confirmedTick;
				if (next >= 0 && tick - next < TRAIL_TICKS) t.left.add(t.positions.get(i));
				else t.left.clear();
				late(t, t.positions.get(i), after);
			}
			t.positions.subList(0, keepFrom).clear();
			t.boundsOk = false;
		}
		while (!t.left.isEmpty()) {
			long next = (t.left.size() > 1 ? t.left.get(1) : t.positions.get(0)).confirmedTick;
			if (next >= 0 && tick - next < TRAIL_TICKS) break;
			t.left.remove(0);
		}
	}

	/** This spot is too old to count. The client may still have it there if it's that far behind. */
	private void late(Tracked t, Pos p, Pos after) {
		if (movedOn(after)) return;
		double[] l = late(t);
		t.late = l == null ? new double[] {p.x, p.y, p.z, p.x, p.y, p.z}
				: new double[] {Math.min(l[0], p.x), Math.min(l[1], p.y), Math.min(l[2], p.z), Math.max(l[3], p.x), Math.max(l[4], p.y), Math.max(l[5], p.z)};
		t.lateAfter = after;
	}

	private double @Nullable [] late(Tracked t) {
		if (t.late != null && movedOn(t.lateAfter)) t.late = null;
		return t.late;
	}

	/** The client surely has it there by now, or somewhere newer. */
	private boolean movedOn(Pos p) {
		return p.confirmedTick >= 0 ? ac.clientTicks - p.confirmedTick >= SETTLE_TICKS : ac.lag.has(p.stamp);
	}

	/**
	 * Where a client that's seconds behind may still have it. Null for one that keeps up. A hit there is no cheat, but it
	 * comes too late to count.
	 */
	public @Nullable AABB lateBox(net.minecraft.world.entity.Entity e) {
		var root = e.getRootVehicle();
		Tracked t = map.get(root.getId());
		if (t == null || t.positions.isEmpty()) return null;
		prune(t);
		double[] l = late(t);
		if (l == null) return null;
		Vec3 seat = e.position().subtract(root.position());
		double w = Math.max(e.getBbWidth(), t.width) / 2 + Math.sqrt(seat.x * seat.x + seat.z * seat.z), h = Math.max(e.getBbHeight(), t.height);
		return new AABB(l[0] - w, l[1] + Math.min(0, seat.y), l[2] - w, l[3] + w, l[4] + h + Math.max(0, seat.y), l[5] + w);
	}

	/**
	 * Makes b = {min x, y, z, max x, y, z} wide enough for the spots it left a moment ago. The client moves an entity a
	 * third of what's left, then half, then all of it, but anything new about it (just turning its head does it) starts
	 * that over. So it may only get a third closer each tick, and still be a bit short of a spot it got a while ago:
	 * a hit on the back edge of a player who suddenly stopped missed our box.
	 */
	private void widen(Tracked t, double[] b) {
		if (t.left.isEmpty()) return;
		int old = t.left.size(), n = old + t.positions.size();
		Pos p = t.left.get(0);
		double[] lo = {p.x, p.y, p.z}, hi = {p.x, p.y, p.z};
		int at = 1;
		for (long k = spot(t, 1).confirmedTick; k < ac.clientTicks; k++) {
			while (at + 1 < n && spot(t, at + 1).confirmedTick >= 0 && spot(t, at + 1).confirmedTick <= k) at++;
			p = spot(t, at);
			for (int i = 0; i < 3; i++) {
				double to = i == 0 ? p.x : i == 1 ? p.y : p.z;
				lo[i] = to < lo[i] ? to : lo[i] + (to - lo[i]) / 3;
				hi[i] = to > hi[i] ? to : hi[i] + (to - hi[i]) / 3;
			}
		}
		for (int i = 0; i < 3; i++) {
			b[i] = Math.min(b[i], lo[i]);
			b[i + 3] = Math.max(b[i + 3], hi[i]);
		}
	}

	private static Pos spot(Tracked t, int i) {
		return i < t.left.size() ? t.left.get(i) : t.positions.get(i - t.left.size());
	}

	/** Boxes that aren't just a width and a height around the spot we sent. */
	private static @Nullable AABB shape(net.minecraft.world.entity.Entity e, @Nullable AABB box) {
		if (box == null) return null;
		// Item frames, paintings and leash knots are sent with the corner of their block and hang flat on the wall. They
		// never move. (A frame gets a bit bigger with a map in it.)
		if (e instanceof net.minecraft.world.entity.decoration.BlockAttachedEntity) return e.getBoundingBox().inflate(0.13);
		// an open shulker sticks out up to a whole block, and opens a bit earlier or later on the client
		if (e instanceof net.minecraft.world.entity.monster.Shulker s) {
			var d = s.getAttachFace().getOpposite();
			double open = s.getScale();
			return box.expandTowards(d.getStepX() * open, d.getStepY() * open, d.getStepZ() * open);
		}
		if (e.getType() == net.minecraft.world.entity.EntityType.WIND_CHARGE || e.getType() == net.minecraft.world.entity.EntityType.BREEZE_WIND_CHARGE) {
			return box.expandTowards(0, -0.15, 0);
		}
		return box;
	}

	/**
	 * The box a target could be in on the client right now. A rider's spot is never sent, it goes wherever the client
	 * has its vehicle. Null if we can't tell.
	 */
	public @Nullable AABB possibleBox(net.minecraft.world.entity.Entity e) {
		Tracked t = map.get(e.getId());
		if (t == null) return null;
		// getting on or off: it's somewhere between the two on the client
		if (t.vehicle != (e.getVehicle() == null ? -1 : e.getVehicle().getId())) return null;
		boolean late = System.nanoTime() - t.rideNanos > AntiCheat.config.maxPing * 1_000_000L;
		if (t.rideStamp >= 0 && !late || ac.clientTicks - t.rideTick < SETTLE_TICKS) return null;
		if (!e.isPassenger()) return shape(e, possibleBox(e.getId(), e.getBbWidth(), e.getBbHeight()));
		var root = e.getRootVehicle();
		AABB r = possibleBox(root.getId(), 0, 0);
		if (r == null) return null;
		Vec3 seat = e.position().subtract(root.position());
		double w = Math.max(e.getBbWidth(), t.width) / 2, h = Math.max(e.getBbHeight(), t.height);
		// the seat turns with the vehicle, and may bob a little
		double turn = Math.sqrt(seat.x * seat.x + seat.z * seat.z) + 0.1;
		Tracked rt = map.get(root.getId());
		double rw = Math.max(rt.width, rt.sizeStamp >= 0 ? rt.bigWidth : 0) / 2, rh = Math.max(rt.height, rt.sizeStamp >= 0 ? rt.bigHeight : 0);
		return new AABB(r.minX + rw - turn - w, r.minY + seat.y - 0.25, r.minZ + rw - turn - w, r.maxX - rw + turn + w, r.maxY - rh + seat.y + h + 0.25, r.maxZ - rw + turn + w);
	}

	/**
	 * The box the entity could be in on the client right now: around every position it might be at or between.
	 * Null if we don't track it.
	 */
	public @Nullable AABB possibleBox(int id, double width, double height) {
		Tracked t = map.get(id);
		if (t == null || t.positions.isEmpty()) return null;
		prune(t);
		// what we last sent it as, not just what it is now: the server changes the size before it says so
		width = Math.max(width, t.width);
		height = Math.max(height, t.height);
		if (t.sizeStamp >= 0) {
			width = Math.max(width, t.bigWidth);
			height = Math.max(height, t.bigHeight);
		}
		double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
		double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
		for (Pos p : t.positions) {
			minX = Math.min(minX, p.x);
			minY = Math.min(minY, p.y);
			minZ = Math.min(minZ, p.z);
			maxX = Math.max(maxX, p.x);
			maxY = Math.max(maxY, p.y);
			maxZ = Math.max(maxZ, p.z);
		}
		double[] b = {minX, minY, minZ, maxX, maxY, maxZ};
		widen(t, b);
		double w = width / 2;
		return new AABB(b[0] - w, b[1], b[2] - w, b[3] + w, b[4] + height, b[5] + w);
	}

	/**
	 * The box the entity surely is in on the client: only when it has had one spot for a while (the client finished
	 * moving it there) and no size change is on its way. Null otherwise, and for a crystal it hit (it may be gone
	 * there while the server still has it).
	 */
	public @Nullable AABB settledBox(int id, double width, double height) {
		Tracked t = map.get(id);
		if (t == null || t.positions.isEmpty() || t.removedStamp >= 0 || t.sizeStamp >= 0 || t.crystalHit) return null;
		if (Math.abs(width - t.width) > 1e-3 || Math.abs(height - t.height) > 1e-3) return null;
		prune(t);
		if (t.positions.size() != 1) return null;
		Pos p = t.positions.get(0);
		if (p.confirmedTick < 0 || ac.clientTicks - p.confirmedTick < SETTLE_TICKS * 2) return null;
		double w = width / 2;
		return new AABB(p.x - w, p.y, p.z - w, p.x + w, p.y + height, p.z + w);
	}

	/** {min x, min z, max x, max z} of the spots the entity's middle may be at on the client. Null if we don't track it. */
	public @Nullable double[] centerRange(int id) {
		Tracked t = map.get(id);
		if (t == null || t.positions.isEmpty()) return null;
		prune(t);
		return range(t);
	}

	private static double[] range(Tracked t) {
		if (!t.boundsOk) bounds(t);
		return new double[] {t.minX, t.minZ, t.maxX, t.maxZ};
	}

	private static void bounds(Tracked t) {
		double minX = Double.MAX_VALUE, minZ = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
		for (Pos p : t.positions) {
			minX = Math.min(minX, p.x);
			minZ = Math.min(minZ, p.z);
			maxX = Math.max(maxX, p.x);
			maxZ = Math.max(maxZ, p.z);
		}
		t.minX = minX;
		t.minZ = minZ;
		t.maxX = maxX;
		t.maxZ = maxZ;
		t.boundsOk = true;
	}

	/** Is this a fishing hook stuck in that entity on the client? */
	public boolean hookedIn(int hook, int entity) {
		Tracked t = map.get(hook);
		return t != null && t.owner >= 0 && t.hooked == entity;
	}

	/** Who threw this fishing hook, if the client has them too. -1 if not. */
	public int hookOwner(int hook) {
		Tracked t = map.get(hook);
		return t == null || !map.containsKey(t.owner) ? -1 : t.owner;
	}

	public boolean ravager(int id) {
		Tracked t = map.get(id);
		return t != null && t.ravager;
	}

	/**
	 * Where the client shows this entity when it reads the packet we just sent: {min x, y, z, max x, y, z}. Packets come
	 * in order, so that's on the way to the last spot we sent, however far behind the client is.
	 */
	public double @Nullable [] spotNow(int id) {
		Tracked t = map.get(id);
		if (t == null || t.positions.isEmpty()) return null;
		double[] b = {Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
		long now = System.nanoTime();
		for (int i = t.positions.size() - 1; i >= 0; i--) {
			Pos p = t.positions.get(i);
			b[0] = Math.min(b[0], p.x);
			b[1] = Math.min(b[1], p.y);
			b[2] = Math.min(b[2], p.z);
			b[3] = Math.max(b[3], p.x);
			b[4] = Math.max(b[4], p.y);
			b[5] = Math.max(b[5], p.z);
			// it got this one long enough ago to be all the way there
			if (now - p.sentNanos > 250_000_000L) break;
		}
		return b;
	}

	/** The widest the entity may be on the client (a size change on its way), at least this. */
	public double widest(int id, double width) {
		Tracked t = map.get(id);
		return t != null && t.sizeStamp >= 0 ? Math.max(width, t.bigWidth) : width;
	}

	public int count() {
		return map.size();
	}
}
