package dev.wardenworks.anticheat.world;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * How the client's blocks may differ from the server's. No copy of the world: just the spots that are unsure.
 * <ul>
 * <li>block updates sent but not confirmed: the client has the old or the new block</li>
 * <li>blocks the client changed itself (placing, breaking, opening doors) until the server's answer arrives</li>
 * <li>Anti-ESP's fake stone, if Anti-ESP is installed</li>
 * </ul>
 */
public final class ClientWorld {
	private final AcPlayer ac;
	/** Block position -> stamp of the newest update sent there. */
	private final StampMap pending = new StampMap();
	/** Block position -> sequence of the client's own change there. */
	private final Long2IntOpenHashMap predicted = new Long2IntOpenHashMap();
	/** Block position -> server tick it changed, before its update was sent. */
	private final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap unsent = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
	private int ackSequence = -1;
	/** "Changes confirmed" packets on their way: their sequence numbers by key, with the stamp they went out at. */
	private final StampMap acks = new StampMap();
	/** Chunks sent (with stamp) and forgotten. */
	private final StampMap chunkSent = new StampMap();
	private final LongOpenHashSet chunks = new LongOpenHashSet();
	/** Chunks we told it to drop, until it surely did. */
	private final StampMap forgetSent = new StampMap();
	/** Chunks it had before a respawn: it keeps them when it stays in the same world, so maybe it still has them. */
	private final LongOpenHashSet maybeKept = new LongOpenHashSet();

	/** Block position -> client tick its newest update counted as received, for the last few ticks. */
	private final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap settled = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
	private static final int SETTLED_TICKS = 3;

	public ClientWorld(AcPlayer ac) {
		this.ac = ac;
		predicted.defaultReturnValue(Integer.MIN_VALUE);
	}

	public void clear() {
		pending.clear();
		settled.clear();
		predicted.clear();
		putBacks.clear();
		ghosts.clear();
		unsent.clear();
		acks.clear();
		espGone.clear();
		espNear.clear();
		maybeKept.addAll(chunks);
		maybeKept.addAll(chunkSent.map.keySet());
		maybeKept.addAll(forgetSent.map.keySet());
		chunkSent.clear();
		chunks.clear();
		forgetSent.clear();
	}

	public void block(BlockPos pos, BlockState state) {
		long k = pos.asLong();
		if (!unsent.isEmpty()) unsent.remove(k);
		// grass turning to dirt and the like: the client stands and walks on it the same either way
		if (state == ac.player().level().getBlockState(pos) && dev.wardenworks.anticheat.core.AntiCheat.harmlessChange(ac.player().level(), k)) return;
		sent(pending, k);
	}

	/**
	 * A block, chunk or "changes confirmed" packet we just saw go out. Anti-ESP's Paper plugin takes those after us and
	 * holds them until its next tick, so they really go out after an unknown number of our pings (every crystal, totem
	 * and push sends some). Those count once the client answers the ping at the end of the next tick, when they surely
	 * went out; until then they wait with no stamp. With a stamp from now, a broken block counted as gone on the client
	 * while it still had it: No Fall and Air Speed when someone digs under you, Air Place when you click it.
	 */
	private void sent(StampMap m, long k) {
		if (espTest != null ? espTest.apply(ac.uuid()) != null : antiEspHolds()) m.hold(k);
		else m.put(k, ac.lag.stamp());
	}

	/** Which end-of-tick ping the closed ones wait for. */
	private int waitPing;

	/** End of a server tick, before its ping goes out. */
	public void endServerTick() {
		if (pending.close() | chunkSent.close() | forgetSent.close() | acks.close() | espTick()) waitPing = ac.lag.wantTickPing();
	}

	/** The ping at the end of a server tick went out: its number, and which end of a tick it was for. */
	public void tickPing(int index, int which) {
		if (which < waitPing) return;
		pending.stampClosed(index);
		chunkSent.stampClosed(index);
		forgetSent.stampClosed(index);
		acks.stampClosed(index);
		for (var it = espGone.descendingIterator(); it.hasNext();) {
			Shown s = it.next();
			if (s.stamp >= 0) break;
			s.stamp = index;
		}
	}

	private static boolean antiEspHolds;
	/** (Not Long.MIN_VALUE: now minus that is a negative number, so it never got looked up and Anti-ESP counted as off.) */
	private static long antiEspCheckedAt = -1000;

	/** Is Anti-ESP's Paper plugin on? Looked up once a second. */
	public static boolean antiEspHolds() {
		long now = dev.wardenworks.anticheat.core.AntiCheat.serverTicks;
		if (now < antiEspCheckedAt || now - antiEspCheckedAt >= 20) {
			antiEspCheckedAt = now;
			try {
				antiEspHolds = org.bukkit.Bukkit.getPluginManager().isPluginEnabled("WardenWorksAntiESP");
			} catch (Throwable t) {
				antiEspHolds = false;
			}
		}
		return antiEspHolds;
	}

	/** Changed on the server, not sent yet. */
	public void changing(BlockPos pos) {
		unsent.put(pos.asLong(), dev.wardenworks.anticheat.core.AntiCheat.serverTicks);
	}

	public void chunk(int x, int z) {
		long k = ChunkPos.asLong(x, z);
		sent(chunkSent, k);
		chunks.remove(k);
		forgetSent.remove(k);
		maybeKept.remove(k);
	}

	public void forget(int x, int z) {
		long k = ChunkPos.asLong(x, z);
		chunkSent.remove(k);
		chunks.remove(k);
		sent(forgetSent, k);
	}

	/**
	 * The client surely doesn't have this chunk: never sent, or surely dropped. A real client stands still in a chunk
	 * it doesn't have (it stops ticking the player there).
	 */
	public boolean surelyMissing(int x, int z) {
		if (chunksUntracked) return false;
		long k = ChunkPos.asLong(x, z);
		return !chunks.contains(k) && !chunkSent.containsKey(k) && !forgetSent.containsKey(k) && !maybeKept.contains(k);
	}

	/** Every chunk this box touches is {@link #surelyMissing}. */
	public boolean surelyMissing(net.minecraft.world.phys.AABB box) {
		int x0 = ((int) Math.floor(box.minX)) >> 4, z0 = ((int) Math.floor(box.minZ)) >> 4;
		int x1 = ((int) Math.floor(box.maxX)) >> 4, z1 = ((int) Math.floor(box.maxZ)) >> 4;
		for (int x = x0; x <= x1; x++)
			for (int z = z0; z <= z1; z++) if (!surelyMissing(x, z)) return false;
		return true;
	}

	/** A mod sent chunks off the server thread, where we don't see them: then no chunk counts as surely missing. */
	public static volatile boolean chunksUntracked;

	public void ack(int sequence) {
		// an answer to the old world's numbers, sent after the client started counting again
		if (sequence > lastSeq && lastSeq >= 0) return;
		sent(acks, sequence);
		for (PutBack b : putBacks) {
			if (b.nanos != 0 || b.sequence > sequence) continue;
			b.nanos = System.nanoTime();
			b.body = comesBack(b.pos);
		}
	}

	/**
	 * The answer to a change of this block goes out now: what the client gets back there, or null if it surely knows the
	 * block is gone. The server may have broken it just now without having told the client (a dig that got here too fast
	 * is finished a few ticks late), then the old block comes back for a moment too.
	 */
	private @Nullable AABB comesBack(BlockPos pos) {
		var level = ac.player().level();
		if (!level.isLoaded(pos)) return null;
		var shape = level.getBlockState(pos).getCollisionShape(level, pos);
		if (!shape.isEmpty()) return shape.bounds().move(pos);
		long k = pos.asLong();
		boolean untold = unsent.containsKey(k) || antiEspHolds() && pending.containsKey(k)
				|| dev.wardenworks.anticheat.platform.ChunkChanges.unsentIn(level, pos.getX(), pos.getY(), pos.getZ(), pos.getX(), pos.getY(), pos.getZ());
		return untold ? new AABB(pos) : null;
	}

	/**
	 * A block the client may have changed itself, and where it stood then. If the server says no and the block that
	 * comes back is in the player, the client jumps back to where it stood when it changed it
	 * (ClientLevel.syncBlockState), without a teleport and before it sends any move from there. So digging protected
	 * ground flagged Nuker: the next dig came from two blocks above where the server had the player.
	 */
	private static final class PutBack {
		final BlockPos pos;
		final Vec3 at;
		int sequence;
		/** When the answer went out (0: not yet), and the client tick it surely got there. */
		long nanos, gotTick = -1;
		/** The block that came back with the answer, if one did. */
		@Nullable AABB body;

		PutBack(BlockPos pos, int sequence, Vec3 at) {
			this.pos = pos;
			this.sequence = sequence;
			this.at = at;
		}
	}

	private final java.util.ArrayList<PutBack> putBacks = new java.util.ArrayList<>();

	/** The client may have changed this block itself just now, standing here. */
	public void changedFrom(BlockPos pos, int sequence, Vec3 at) {
		long now = System.nanoTime();
		java.util.List<Vec3> spots = new java.util.ArrayList<>(4);
		spots.add(at);
		// it may have jumped back since the last move it sent, then it stands there now
		putBackSpots(at, spots);
		// A newer change of the same block keeps where it stood at the first one, as long as the last answer isn't there
		// yet, and waits for the newer answer. Clicking a trapdoor over and over in a water elevator went back to the
		// first click every time, and the next click from there flagged Scaffold.
		for (PutBack b : putBacks) {
			if (!b.pos.equals(pos)) continue;
			if (b.nanos == 0) b.sequence = sequence;
			else if (!over(b, now, PUT_BACK_KEEP)) spots.add(b.at);
		}
		next:
		for (Vec3 spot : spots) {
			for (PutBack b : putBacks) if (b.nanos == 0 && b.at.equals(spot) && b.pos.equals(pos)) continue next;
			if (putBacks.size() >= PUT_BACKS) {
				int drop = 1;
				for (int i = 0; i < putBacks.size(); i++) {
					if (putBacks.get(i).nanos == 0) continue;
					drop = i;
					break;
				}
				putBacks.remove(drop);
			}
			putBacks.add(new PutBack(pos.immutable(), sequence, spot));
		}
	}

	private static final int PUT_BACKS = 48;

	/** Adds the spots the client, last seen at from, may have jumped back to because the server put a block back into it. */
	public void putBackSpots(Vec3 from, java.util.List<Vec3> to) {
		if (putBacks.isEmpty()) return;
		long now = System.nanoTime();
		var level = ac.player().level();
		for (int i = putBacks.size() - 1; i >= 0; i--) {
			PutBack b = putBacks.get(i);
			if (b.nanos == 0) continue;
			// the client's next move after it got the answer already comes from there
			if (over(b, now, PUT_BACK_KEEP)) {
				putBacks.remove(i);
				continue;
			}
			if (over(b, now, 1) || !level.isLoaded(b.pos)) continue;
			if (b.body == null && level.getBlockState(b.pos).getCollisionShape(level, b.pos).isEmpty()) continue;
			// only when it's in the player (with room for the move since the last one it sent)
			if (new AABB(b.pos).inflate(1).intersects(ac.player().getDimensions(ac.player().getPose()).makeBoundingBox(from))) to.add(b.at);
		}
	}

	/** With Anti-ESP on, the answer can get there a tick or two later than we think. */
	private static final int PUT_BACK_KEEP = 3;

	private boolean over(PutBack b, long now, int ticks) {
		return b.gotTick >= 0 && ac.clientTicks - b.gotTick > ticks || now - b.nanos > AntiCheat.config.maxPing * 1_000_000L;
	}

	/** Did the client change blocks lately that may still come back? */
	public boolean changedBlocks() {
		return !putBacks.isEmpty();
	}

	/** Where the client, with its body here, may have jumped back to since its last move because a block came back into it. */
	public java.util.List<Vec3> jumpBackSpots(AABB body) {
		java.util.List<Vec3> to = new java.util.ArrayList<>(2);
		long now = System.nanoTime();
		AABB in = body.deflate(1.0E-6);
		// (oldest first: it goes back to where it stood at the first change)
		for (PutBack b : putBacks) {
			if (b.nanos == 0 || b.body == null || over(b, now, antiEspHolds() ? PUT_BACK_KEEP : 1)) continue;
			if (b.body.intersects(in) && !to.contains(b.at)) to.add(b.at);
			if (to.size() >= 16) break;
		}
		return to;
	}

	/** It did jump back there. Each change only does that once. What it changed again since then, it changed from there. */
	public void jumpedBack(Vec3 at) {
		java.util.List<PutBack> again = new java.util.ArrayList<>(1);
		for (PutBack j : java.util.List.copyOf(putBacks)) {
			if (j.nanos == 0 || !j.at.equals(at)) continue;
			int newer = -1;
			for (PutBack b : putBacks) if (b.nanos == 0 && b.pos.equals(j.pos)) newer = Math.max(newer, b.sequence);
			if (newer >= 0) again.add(new PutBack(j.pos, newer, at));
			putBacks.removeIf(b -> b.pos.equals(j.pos));
		}
		putBacks.addAll(again);
	}

	/**
	 * Blocks the client still has on its screen where the server has none, and the client tick it last ran into one. We
	 * can't know how it got one. It's told by running into it: stopped right at the edge of a block that isn't there.
	 */
	private final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap ghosts = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
	private static final int GHOST_TICKS = 200, GHOSTS = 64;

	/** It ran into a block here that isn't there. */
	public void ghost(BlockPos pos) {
		if (ghosts.size() >= GHOSTS) ghosts.values().removeIf(t -> ac.clientTicks - t > GHOST_TICKS);
		if (ghosts.size() < GHOSTS || ghosts.containsKey(pos.asLong())) ghosts.put(pos.asLong(), ac.clientTicks);
	}

	/** Did it run into a block here lately that isn't there? */
	public boolean hasGhost(BlockPos pos) {
		if (ghosts.isEmpty()) return false;
		long k = pos.asLong();
		return ghosts.containsKey(k) && ac.clientTicks - ghosts.get(k) <= GHOST_TICKS;
	}

	/** The same for any block touching this (small) box. */
	public boolean hasGhostIn(AABB box) {
		if (ghosts.isEmpty()) return false;
		for (BlockPos p : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ))) {
			if (hasGhost(p)) return true;
		}
		return false;
	}

	/** The newest sequence number the client used. */
	private int lastSeq = -1;

	/**
	 * A packet with this sequence number came in. Each client world counts from 1 again (BlockStatePredictionHandler
	 * is per ClientLevel), so after a portal every new change was "older" than the last answer from the old world and
	 * got forgotten at once. Then a block the client placed and the server refused counted as surely gone, and
	 * clicking it flagged Air Place.
	 */
	public void sequence(int sequence) {
		if (sequence < lastSeq) {
			ackSequence = -1;
			acks.clear();
			putBacks.clear();
		}
		lastSeq = sequence;
	}

	/** The client changed blocks around here itself, with this sequence number. */
	public void predicting(BlockPos center, int sequence, int radius) {
		sequence(sequence);
		for (int dx = -radius; dx <= radius; dx++)
			for (int dy = -radius; dy <= radius; dy++)
				for (int dz = -radius; dz <= radius; dz++) predicted.put(BlockPos.asLong(center.getX() + dx, center.getY() + dy, center.getZ() + dz), sequence);
	}

	public void confirmed(int confirmed) {
		ac.border.confirmed();
		if (!settled.isEmpty()) settled.values().removeIf(t -> ac.clientTicks - t > SETTLED_TICKS);
		pending.confirmed(ac.lag, k -> settled.put(k, ac.clientTicks));
		// sent with the next broadcast (then it's in pending); anything older was folded into a chunk or never sent
		if (!unsent.isEmpty()) {
			long now = dev.wardenworks.anticheat.core.AntiCheat.serverTicks;
			unsent.values().removeIf(t -> now - t > 20);
		}
		if (!acks.isEmpty()) {
			acks.confirmed(ac.lag, seq -> ackSequence = Math.max(ackSequence, (int) seq));
			int seq = ackSequence;
			if (seq >= 0 && !predicted.isEmpty()) {
				// with Anti-ESP on the answer gets there a tick or two later than we think, like block changes do
				boolean late = antiEspHolds();
				for (var it = predicted.long2IntEntrySet().fastIterator(); it.hasNext();) {
					var e = it.next();
					if (e.getIntValue() > seq) continue;
					if (late) settled.put(e.getLongKey(), ac.clientTicks);
					it.remove();
				}
			}
			for (PutBack b : putBacks) if (b.gotTick < 0 && b.nanos != 0 && b.sequence <= seq) b.gotTick = ac.clientTicks;
		}
		forgetSent.confirmed(ac.lag, maybeKept::remove);
		chunkSent.confirmed(ac.lag, chunks::add);
		for (Shown g : espGone) if (g.gotTick < 0 && g.stamp >= 0 && ac.lag.has(g.stamp)) g.gotTick = ac.clientTicks;
		while (!espGone.isEmpty() && espGone.peek().over(ac.clientTicks)) espGone.poll();
	}

	/** Might the client see something else here than the server has? */
	public boolean unsure(BlockPos pos) {
		long k = pos.asLong();
		return pending.containsKey(k) || predicted.containsKey(k) || unsent.containsKey(k) || antiEspDiffers(ac.player(), pos)
				|| dev.wardenworks.anticheat.platform.ChunkChanges.unsentIn(ac.player().level(), pos.getX(), pos.getY(), pos.getZ(), pos.getX(), pos.getY(), pos.getZ());
	}

	/**
	 * Might the client see something else in this box, apart from Anti-ESP's fake stone? The movement copy sees that
	 * stone itself (see {@link #seen}), so for it only blocks still on their way count.
	 */
	public boolean unsureForSim(AABB box) {
		return unsureIn(box, false);
	}

	/**
	 * Is a block touching this box one the server just changed, so the client may still have the old one? Not the ones
	 * the client changed itself: it could say that about any spot.
	 */
	public boolean changingIn(AABB box) {
		int x0 = (int) Math.floor(box.minX), y0 = (int) Math.floor(box.minY), z0 = (int) Math.floor(box.minZ);
		int x1 = (int) Math.floor(box.maxX), y1 = (int) Math.floor(box.maxY), z1 = (int) Math.floor(box.maxZ);
		if (dev.wardenworks.anticheat.platform.ChunkChanges.unsentIn(ac.player().level(), x0, y0, z0, x1, y1, z1)) return true;
		if (pending.isEmpty() && unsent.isEmpty()) return false;
		if ((long) (x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1) > 4096) return true;
		for (int x = x0; x <= x1; x++)
			for (int y = y0; y <= y1; y++)
				for (int z = z0; z <= z1; z++) {
					long k = BlockPos.asLong(x, y, z);
					if (pending.containsKey(k) || unsent.containsKey(k)) return true;
				}
		return false;
	}

	/** Is any block touching this box unsure? */
	public boolean unsureIn(AABB box) {
		return unsureIn(box, true);
	}

	private boolean unsureIn(AABB box, boolean antiEsp) {
		int x0 = (int) Math.floor(box.minX), y0 = (int) Math.floor(box.minY), z0 = (int) Math.floor(box.minZ);
		int x1 = (int) Math.floor(box.maxX), y1 = (int) Math.floor(box.maxY), z1 = (int) Math.floor(box.maxZ);
		// changed on the server, update not sent yet
		if (dev.wardenworks.anticheat.platform.ChunkChanges.unsentIn(ac.player().level(), x0, y0, z0, x1, y1, z1)) return true;
		if (pending.isEmpty() && predicted.isEmpty() && unsent.isEmpty() && (ANTI_ESP == null || !antiEsp)) return false;
		if ((long) (x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1) > 4096) return true;
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		ServerPlayer p = ac.player();
		for (int x = x0; x <= x1; x++)
			for (int y = y0; y <= y1; y++)
				for (int z = z0; z <= z1; z++) {
					long k = BlockPos.asLong(x, y, z);
					if (pending.containsKey(k) || predicted.containsKey(k) || unsent.containsKey(k)) return true;
					if (antiEsp && ANTI_ESP != null && antiEspDiffers(p, m.set(x, y, z))) return true;
				}
		return false;
	}

	/** Did this block change so lately that the client may only just have got it? */
	public boolean settled(BlockPos pos) {
		long k = pos.asLong();
		return settled.containsKey(k) && ac.clientTicks - settled.get(k) <= SETTLED_TICKS;
	}

	/** Did a block touching this box change so lately that the client may only just have got it? */
	public boolean settledIn(AABB box) {
		return settledIn(box, SETTLED_TICKS);
	}

	/** The same, for at most this many client ticks ago. */
	public boolean settledIn(AABB box, int ticks) {
		if (settled.isEmpty()) return false;
		int x0 = (int) Math.floor(box.minX), y0 = (int) Math.floor(box.minY), z0 = (int) Math.floor(box.minZ);
		int x1 = (int) Math.floor(box.maxX), y1 = (int) Math.floor(box.maxY), z1 = (int) Math.floor(box.maxZ);
		for (int x = x0; x <= x1; x++)
			for (int y = y0; y <= y1; y++)
				for (int z = z0; z <= z1; z++) {
					long k = BlockPos.asLong(x, y, z);
					if (settled.containsKey(k) && ac.clientTicks - settled.get(k) <= ticks) return true;
				}
		return false;
	}

	/** Has the client surely got the chunk at this block? */
	public boolean hasChunk(int blockX, int blockZ) {
		return chunks.contains(ChunkPos.asLong(blockX >> 4, blockZ >> 4));
	}

	/** Has the client surely got every chunk this box touches? */
	public boolean hasChunks(AABB box) {
		int x0 = ((int) Math.floor(box.minX)) >> 4, z0 = ((int) Math.floor(box.minZ)) >> 4;
		int x1 = ((int) Math.floor(box.maxX)) >> 4, z1 = ((int) Math.floor(box.maxZ)) >> 4;
		for (int x = x0; x <= x1; x++)
			for (int z = z0; z <= z1; z++) if (!chunks.contains(ChunkPos.asLong(x, z))) return false;
		return true;
	}

	public int unsureCount() {
		return pending.size() + predicted.size() + unsent.size();
	}

	// ------------------------------------------------------------ Anti-ESP compat (read only)

	/** Anti-ESP's hidden blocks (the plugin doesn't share them yet, so this stays off). */
	private static final @Nullable MethodHandle ANTI_ESP = null;

	private static final BlockState FAKE = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();

	/**
	 * Anti-ESP sent fake stone here, and the real block isn't one that feels the same (a hidden cave, water, an ore
	 * is fine). Dirt under grass, stone around a tunnel: the client walks on those the same either way.
	 */
	static boolean antiEspDiffers(ServerPlayer p, BlockPos pos) {
		if (ANTI_ESP == null) return false;
		BlockState real = p.level().getBlockState(pos);
		return !dev.wardenworks.anticheat.core.AntiCheat.sameForMoving(p.level(), pos, real, FAKE) && antiEspCovered(p, pos);
	}

	/**
	 * The block a player's client has here, as far as moving goes: the real one, or the fake stone Anti-ESP sent in
	 * its place. Blocks still on their way count as unsure elsewhere.
	 */
	public static BlockState seen(dev.wardenworks.anticheat.sim.SimPlayer s, BlockPos pos, BlockState real) {
		ServerPlayer v = s.viewer;
		if (ANTI_ESP == null || v == null || real == FAKE) return real;
		// only blocks that move you differently from stone need the lookup
		if (real.isCollisionShapeFullBlock(s.level(), pos) && real.getFluidState().isEmpty()
				&& dev.wardenworks.anticheat.core.AntiCheat.sameForMoving(s.level(), pos, real, FAKE)) return real;
		return antiEspCovered(v, pos) ? FAKE : real;
	}

	/** Did Anti-ESP send fake stone here (the server has a hidden cave)? */
	static boolean antiEspCovered(ServerPlayer p, BlockPos pos) {
		if (ANTI_ESP == null) return false;
		try {
			return (boolean) ANTI_ESP.invokeExact(p, pos);
		} catch (Throwable t) {
			return false;
		}
	}

	// ------------------------------------------------------------ Anti-ESP's fake fill, for clicks only

	private static Object espLock;
	private static java.lang.reflect.Method espExisting;
	private static java.lang.reflect.Field espCaves, espCovered, espPending;
	private static boolean espTried, espBroken, espWarned;
	/** Server tick to try reading it again after it went wrong once. */
	private static long espRetryAt = Long.MIN_VALUE;

	private static boolean espOff() {
		return espBroken || dev.wardenworks.anticheat.core.AntiCheat.serverTicks < espRetryAt;
	}

	/** Reading it went wrong. That used to turn it off until the next restart, without a word in the log. */
	private static void espFailed(Throwable t) {
		espRetryAt = dev.wardenworks.anticheat.core.AntiCheat.serverTicks + 200;
		if (espWarned) return;
		espWarned = true;
		dev.wardenworks.anticheat.core.AntiCheat.LOG.warn("Couldn't read Anti-ESP's hidden blocks, trying again in 10 seconds: {}", (t.getCause() != null ? t.getCause() : t).toString());
	}

	/**
	 * Anti-ESP sends hidden cave blocks as stone (deepslate, netherrack, end stone) until the player can see them, and
	 * it shows them a moment after they come into view. A click on that stone is a click on air or water on the
	 * server, which flagged Air Place and Liquid Interact. True while Anti-ESP still has fill there for this player,
	 * or has the real block queued but not sent. Read from Anti-ESP's own state; with another version that doesn't
	 * have it, this stays off.
	 */
	public static boolean antiEspFakes(ServerPlayer p, BlockPos pos) {
		if (espOff() || !antiEspHolds() || !espInit()) return false;
		try {
			long key = espChunk(pos.getX() >> 4, pos.getZ() >> 4);
			int s = (pos.getY() >> 4) - (p.level().getMinY() >> 4);
			int i = espIndex(pos.getX(), pos.getY(), pos.getZ());
			synchronized (espLock) {
				Object v = espExisting.invoke(null, p.getUUID());
				if (v == null) return false;
				Object view = espCaves.get(v);
				if (espBit(espCovered.get(view), key, s, i) || espBit(espPending.get(view), key, s, i)) return true;
			}
			// shown for real a moment ago: the client still has the stone until that gets there
			if (p.connection == null) return false;
			ClientWorld w = dev.wardenworks.anticheat.core.AntiCheat.of(p.connection).world;
			// (shown earlier in this very tick: we only look at what went at the end of it, and digging down onto the floor
			// of a cave in between flagged Air Place)
			return espHas(w.espNear.get(key), (pos.getY() >> 4) - w.espMinSection, i) || w.espGoneAt(key, pos.getY() >> 4, i);
		} catch (Throwable t) {
			espFailed(t);
			return false;
		}
	}

	/** Links up with Anti-ESP right after the server started, so the log says at once if it worked. */
	public static void linkAntiEsp() {
		try {
			// (asked the way the checks ask, so the line in the log means they really use it)
			if (antiEspHolds()) espInit();
		} catch (Throwable t) {
			// nothing to link
		}
	}

	private static boolean espInit() {
		if (espTried) return espExisting != null;
		espTried = true;
		try {
			ClassLoader cl = org.bukkit.Bukkit.getPluginManager().getPlugin("WardenWorksAntiESP").getClass().getClassLoader();
			Class<?> ae = Class.forName("dev.wardenworks.antiesp.core.AntiEsp", false, cl);
			Object lock = ae.getField("LOCK").get(null);
			java.lang.reflect.Method existing = ae.getMethod("existing", java.util.UUID.class);
			java.lang.reflect.Field caves = Class.forName("dev.wardenworks.antiesp.core.Viewer", false, cl).getDeclaredField("caves");
			caves.setAccessible(true);
			Class<?> view = Class.forName("dev.wardenworks.antiesp.core.CaveView", false, cl);
			java.lang.reflect.Field covered = view.getDeclaredField("covered"), pending = view.getDeclaredField("pending");
			covered.setAccessible(true);
			pending.setAccessible(true);
			espLock = lock;
			espCaves = caves;
			espCovered = covered;
			espPending = pending;
			espExisting = existing;
			dev.wardenworks.anticheat.core.AntiCheat.LOG.info("Anti-ESP found: its fake stone counts for clicks and movement.");
			return true;
		} catch (Throwable t) {
			espBroken = true;
			dev.wardenworks.anticheat.core.AntiCheat.LOG.info("Anti-ESP found, but this version doesn't share its hidden blocks ({}).", t.toString());
			return false;
		}
	}

	/** Anti-ESP's Keys.chunk. */
	private static long espChunk(int cx, int cz) {
		return (cx & 0xFFFFFFFFL) | ((long) cz & 0xFFFFFFFFL) << 32;
	}

	/** Anti-ESP's Bits.index. */
	private static int espIndex(int x, int y, int z) {
		return (y & 15) << 8 | (z & 15) << 4 | (x & 15);
	}

	/** Self test only: stands in for Anti-ESP, player id to its {covered, pending} maps. */
	public static java.util.function.@Nullable Function<java.util.UUID, Object[]> espTest;

	/** This player's fake fill around them (covered or queued), per chunk, per section; taken at the end of each server tick. */
	private it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<long[][]> espNear = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
	private int espMinSection;

	/**
	 * Is any block touching this box one Anti-ESP still shows this player as fake stone (or is about to show for
	 * real)? The client stands on that stone and bumps into it while the server has air there: knocked into a cave,
	 * or a crystal blowing the ground open over one, flagged No Fall and Air Stop. Such blocks count as unsure.
	 */
	public boolean antiEspFakeIn(AABB box) {
		if (espNear.isEmpty() && espGone.isEmpty()) return false;
		int x0 = (int) Math.floor(box.minX), y0 = (int) Math.floor(box.minY), z0 = (int) Math.floor(box.minZ);
		int x1 = (int) Math.floor(box.maxX), y1 = (int) Math.floor(box.maxY), z1 = (int) Math.floor(box.maxZ);
		if ((long) (x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1) > 4096) return false;
		for (int x = x0; x <= x1; x++)
			for (int z = z0; z <= z1; z++) {
				long key = espChunk(x >> 4, z >> 4);
				long[][] c = espNear.get(key);
				for (int y = y0; y <= y1; y++) {
					int s = (y >> 4) - espMinSection, i = espIndex(x, y, z);
					if ((espHas(c, s, i) || espGoneAt(key, y >> 4, i)) && notLikeStone(ac.player(), new BlockPos(x, y, z))) return true;
				}
			}
		return false;
	}

	/**
	 * Anti-ESP counts every buried block as hidden, plain stone and dirt too, and those are the same to walk on as its
	 * fake stone. Only the ones that aren't matter (air, water, lava, a chest). Without this nearly every tunnel had a
	 * hidden block at its corners, which gave a whole block of room all the time.
	 */
	private static boolean notLikeStone(ServerPlayer p, BlockPos pos) {
		var level = p.level();
		return level.isLoaded(pos) && !dev.wardenworks.anticheat.core.AntiCheat.sameForMoving(level, pos, level.getBlockState(pos), FAKE);
	}

	/** Does the client have fake stone here where the real block has another shape or feel? */
	public static boolean antiEspFakesShape(ServerPlayer p, BlockPos pos) {
		return antiEspHolds() && notLikeStone(p, pos) && antiEspFakes(p, pos);
	}

	/** Did Anti-ESP show the real block here so lately that the client may not have it yet? */
	private boolean espGoneAt(long key, int sectionY, int i) {
		for (Shown g : espGone) if (!g.over(ac.clientTicks) && espHas(g.bits.get(key), sectionY - espMinSection, i)) return true;
		return false;
	}

	private static boolean espHas(long[][] c, int s, int i) {
		return c != null && s >= 0 && s < c.length && c[s] != null && (c[s][i >>> 6] & 1L << i) != 0;
	}

	/** Fake blocks Anti-ESP showed for real during one server tick, and the number of the ping after that (-1: not out yet). */
	private static final class Shown {
		final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<long[][]> bits;
		int stamp = -1;
		/** Client tick it counted as received (-1: not yet). */
		long gotTick = -1;

		Shown(it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<long[][]> bits) {
			this.bits = bits;
		}

		/**
		 * Surely real on the client by now. It still landed on the stone in the very tick that counted as gone (No Fall
		 * digging down into a cave), so this waits 2 ticks more, the same as for a normal block change.
		 */
		boolean over(long tick) {
			return gotTick >= 0 && tick - gotTick > 2;
		}
	}

	/**
	 * Fake blocks Anti-ESP showed for real that the client may not have yet, oldest first. It keeps the stone until the
	 * real block gets there, and stands on it and bumps into it till then: landing in a cave as it opened up, or
	 * someone digging out the ground under you, flagged Glide, No Fall, Air Speed and Movement.
	 */
	private final java.util.ArrayDeque<Shown> espGone = new java.util.ArrayDeque<>();
	/** The most ticks of those we keep for a client that doesn't answer its pings. */
	private static final int ESP_GONE_MAX = 100;

	/** Looks at Anti-ESP's fake fill around the player every tick, so nothing it shows for real gets missed. True if it showed some. */
	private boolean espTick() {
		if (espTest == null && (espOff() || !antiEspHolds() || !espInit())) {
			if (!espNear.isEmpty()) espNear.clear();
			return false;
		}
		var before = espNear;
		espNear = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
		int minBefore = espMinSection;
		espSnapshot();
		if (before.isEmpty() || minBefore != espMinSection) return false;
		ServerPlayer p = ac.player();
		int cx = net.minecraft.util.Mth.floor(p.getX()) >> 4, cz = net.minecraft.util.Mth.floor(p.getZ()) >> 4;
		it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<long[][]> shown = null;
		for (var e : before.long2ObjectEntrySet()) {
			long k = e.getLongKey();
			// a chunk that just left the area we look at wasn't shown, the player only moved
			if (Math.abs((int) k - cx) > 1 || Math.abs((int) (k >>> 32) - cz) > 1) continue;
			long[][] was = e.getValue(), is = espNear.get(k), g = null;
			for (int s = 0; s < was.length; s++) {
				long[] a = was[s], b = is != null && s < is.length ? is[s] : null;
				if (a == null || a == b) continue;
				for (int j = 0; j < a.length; j++) {
					long gone = a[j] & ~(b != null && j < b.length ? b[j] : 0L);
					if (gone == 0) continue;
					if (g == null) g = new long[was.length][];
					if (g[s] == null) g[s] = new long[a.length];
					g[s][j] = gone;
				}
			}
			if (g == null) continue;
			if (shown == null) shown = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
			shown.put(k, g);
		}
		if (shown == null) return false;
		espGone.add(new Shown(shown));
		if (espGone.size() > ESP_GONE_MAX) espGone.poll();
		return true;
	}

	private void espSnapshot() {
		ServerPlayer p = ac.player();
		espMinSection = p.level().getMinY() >> 4;
		int cx = net.minecraft.util.Mth.floor(p.getX()) >> 4, cz = net.minecraft.util.Mth.floor(p.getZ()) >> 4;
		var test = espTest;
		try {
			synchronized (test != null ? test : espLock) {
				Object v = test != null ? test.apply(p.getUUID()) : espExisting.invoke(null, p.getUUID());
				if (v == null) return;
				Object view = test != null ? null : espCaves.get(v);
				if (!((test != null ? ((Object[]) v)[0] : espCovered.get(view)) instanceof it.unimi.dsi.fastutil.longs.Long2ObjectMap<?> cov)) return;
				Object pen = test != null ? ((Object[]) v)[1] : espPending.get(view);
				it.unimi.dsi.fastutil.longs.Long2ObjectMap<?> queued = pen instanceof it.unimi.dsi.fastutil.longs.Long2ObjectMap<?> q ? q : null;
				if (cov.isEmpty() && (queued == null || queued.isEmpty())) return;
				for (int dx = -1; dx <= 1; dx++)
					for (int dz = -1; dz <= 1; dz++) {
						long k = espChunk(cx + dx, cz + dz);
						long[][] a = cov.get(k) instanceof long[][] x ? x : null, b = queued != null && queued.get(k) instanceof long[][] y ? y : null;
						if (a == null && b == null) continue;
						int n = Math.max(a == null ? 0 : a.length, b == null ? 0 : b.length);
						long[][] out = new long[n][];
						for (int s = 0; s < n; s++) {
							// covered sections are never changed in place; queued ones are, so those get copied
							long[] u = a != null && s < a.length ? a[s] : null, w = b != null && s < b.length ? b[s] : null;
							if (w == null) out[s] = u;
							else {
								long[] m = w.clone();
								if (u != null) for (int j = 0; j < m.length && j < u.length; j++) m[j] |= u[j];
								out[s] = m;
							}
						}
						espNear.put(k, out);
					}
			}
		} catch (Throwable t) {
			espFailed(t);
			espNear.clear();
		}
	}

	private static boolean espBit(Object map, long key, int s, int i) {
		if (!(map instanceof it.unimi.dsi.fastutil.longs.Long2ObjectMap<?> m) || !(m.get(key) instanceof long[][] c)) return false;
		if (s < 0 || s >= c.length || c[s] == null) return false;
		return (c[s][i >>> 6] & 1L << i) != 0;
	}
}
