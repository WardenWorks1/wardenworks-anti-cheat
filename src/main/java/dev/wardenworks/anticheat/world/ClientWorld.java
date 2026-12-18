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
	private int ackSequence = -1, ackStamp = -1;
	/** Chunks sent (with stamp) and forgotten. */
	private final StampMap chunkSent = new StampMap();
	private final LongOpenHashSet chunks = new LongOpenHashSet();
	/** Chunks we told it to drop, until it surely did. */
	private final StampMap forgetSent = new StampMap();
	/** Chunks it had before a respawn: it keeps them when it stays in the same world, so maybe it still has them. */
	private final LongOpenHashSet maybeKept = new LongOpenHashSet();

	public ClientWorld(AcPlayer ac) {
		this.ac = ac;
		predicted.defaultReturnValue(Integer.MIN_VALUE);
	}

	public void clear() {
		pending.clear();
		predicted.clear();
		unsent.clear();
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
		pending.put(k, stamp());
	}

	/**
	 * Stamp for a block, chunk or "changes confirmed" packet we just saw go out. Anti-ESP's Paper plugin takes those
	 * after us and holds them until its next tick, so the client gets them after our next ping. Without the late
	 * stamp, a broken block counted as gone on the client while it still had it, and clicking it flagged Air Place.
	 */
	private int stamp() {
		return antiEspHolds() ? ac.lag.stampLate() : ac.lag.stamp();
	}

	private static boolean antiEspHolds;
	private static long antiEspCheckedAt = Long.MIN_VALUE;

	/** Is Anti-ESP's Paper plugin on? Looked up once a second. */
	private static boolean antiEspHolds() {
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
		chunkSent.put(k, stamp());
		chunks.remove(k);
		forgetSent.remove(k);
		maybeKept.remove(k);
	}

	public void forget(int x, int z) {
		long k = ChunkPos.asLong(x, z);
		chunkSent.remove(k);
		chunks.remove(k);
		forgetSent.put(k, stamp());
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
		ackSequence = Math.max(ackSequence, sequence);
		ackStamp = stamp();
	}

	/** The client changed blocks around here itself, with this sequence number. */
	public void predicting(BlockPos center, int sequence, int radius) {
		for (int dx = -radius; dx <= radius; dx++)
			for (int dy = -radius; dy <= radius; dy++)
				for (int dz = -radius; dz <= radius; dz++) predicted.put(BlockPos.asLong(center.getX() + dx, center.getY() + dy, center.getZ() + dz), sequence);
	}

	public void confirmed(int confirmed) {
		pending.confirmed(ac.lag, null);
		// sent with the next broadcast (then it's in pending); anything older was folded into a chunk or never sent
		if (!unsent.isEmpty()) {
			long now = dev.wardenworks.anticheat.core.AntiCheat.serverTicks;
			unsent.values().removeIf(t -> now - t > 20);
		}
		if (!predicted.isEmpty() && ackStamp >= 0 && ac.lag.has(ackStamp)) {
			int seq = ackSequence;
			predicted.values().removeIf(s -> s <= seq);
		}
		forgetSent.confirmed(ac.lag, maybeKept::remove);
		chunkSent.confirmed(ac.lag, chunks::add);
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
}
