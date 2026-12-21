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
		/** Removal sent with this stamp, or -1. */
		int removedStamp = -1;
		/** Stamp of its spawn: the client can't have it before the ping just before that is answered. */
		int spawnStamp;
		/** Size changes (scale, pose) not confirmed yet: keep the bigger box until then. */
		int sizeStamp = -1;
		double bigWidth, bigHeight;
		/** Pushes the player on the client (a mob, not an armor stand): how wide, and pushes a tick (players 2). 0 if not. */
		double pushWidth;
		int pushes;
		/** An end crystal, and whether this client hit it (client mods take a crystal away the moment they hit it). */
		boolean crystal, crystalHit;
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
			t.positions.remove(0);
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
		map.put(p.getId(), t);
		gone.remove(p.getId());
		if (AntiCheat.server != null) {
			var e = ac.player().level().getEntity(p.getId());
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

	public void remove(IntList ids) {
		int stamp = ac.lag.stamp();
		for (int i = 0; i < ids.size(); i++) {
			Tracked t = map.get(ids.getInt(i));
			if (t != null && t.removedStamp < 0) {
				t.removedStamp = stamp;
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

	public void passengers(ClientboundSetPassengersPacket p) {
		// riders move with their vehicle on the client; the vehicle's positions cover them well enough
	}

	public void data(ClientboundSetEntityDataPacket p) {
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
		t.bigWidth = Math.max(t.sizeStamp >= 0 ? t.bigWidth : 0, e.getBbWidth());
		t.bigHeight = Math.max(t.sizeStamp >= 0 ? t.bigHeight : 0, e.getBbHeight());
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
			t.positions.subList(0, keepFrom).clear();
			t.boundsOk = false;
		}
	}

	/**
	 * The box the entity could be in on the client right now: around every position it might be at or between.
	 * Null if we don't track it.
	 */
	public @Nullable AABB possibleBox(int id, double width, double height) {
		Tracked t = map.get(id);
		if (t == null || t.positions.isEmpty()) return null;
		prune(t);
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
		double w = width / 2;
		return new AABB(minX - w, minY, minZ - w, maxX + w, maxY + height, maxZ + w);
	}

	/**
	 * The box the entity surely is in on the client: only when it has had one spot for a while (the client finished
	 * moving it there) and no size change is on its way. Null otherwise, and for a crystal it hit (it may be gone
	 * there while the server still has it).
	 */
	public @Nullable AABB settledBox(int id, double width, double height) {
		Tracked t = map.get(id);
		if (t == null || t.positions.isEmpty() || t.removedStamp >= 0 || t.sizeStamp >= 0 || t.crystalHit) return null;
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

	/** The widest the entity may be on the client (a size change on its way), at least this. */
	public double widest(int id, double width) {
		Tracked t = map.get(id);
		return t != null && t.sizeStamp >= 0 ? Math.max(width, t.bigWidth) : width;
	}

	public int count() {
		return map.size();
	}
}
