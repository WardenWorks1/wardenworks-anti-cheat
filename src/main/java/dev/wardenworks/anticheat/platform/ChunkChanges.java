package dev.wardenworks.anticheat.platform;

import it.unimi.dsi.fastutil.shorts.ShortIterator;
import it.unimi.dsi.fastutil.shorts.ShortSet;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

/**
 * Blocks changed on the server whose update hasn't gone out yet: vanilla keeps them per chunk until the next
 * broadcast. Until then the client surely still has the old block (on Fabric a mixin told us about each change).
 */
public final class ChunkChanges {
	private static final MethodHandle VISIBLE = Priv.method(ServerChunkCache.class, "getVisibleChunkIfPresent", ChunkHolder.class, long.class);
	private static final VarHandle HAS_CHANGED = Priv.var(ChunkHolder.class, "hasChangedSections");
	private static final VarHandle CHANGED = Priv.var(ChunkHolder.class, "changedBlocksPerSection");

	private ChunkChanges() {
	}

	private static ShortSet[] changed(ServerLevel level, int chunkX, int chunkZ) {
		try {
			ChunkHolder h = (ChunkHolder) VISIBLE.invoke(level.getChunkSource(), ChunkPos.asLong(chunkX, chunkZ));
			if (h == null || !(boolean) HAS_CHANGED.get(h)) return null;
			return (ShortSet[]) CHANGED.get(h);
		} catch (Throwable t) {
			return null;
		}
	}

	/** Did a block in this box (inclusive block coordinates) change without its update going out yet? */
	public static boolean unsentIn(Level level, int x0, int y0, int z0, int x1, int y1, int z1) {
		if (!(level instanceof ServerLevel sl)) return false;
		for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) {
			for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) {
				ShortSet[] sets = changed(sl, cx, cz);
				if (sets == null) continue;
				int s0 = Math.max(0, sl.getSectionIndex(y0)), s1 = Math.min(sets.length - 1, sl.getSectionIndex(y1));
				for (int s = s0; s <= s1; s++) {
					ShortSet set = sets[s];
					if (set == null || set.isEmpty()) continue;
					int baseY = sl.getSectionYFromSectionIndex(s) << 4;
					for (ShortIterator it = set.iterator(); it.hasNext();) {
						short p = it.nextShort();
						// SectionPos.sectionRelativePos: x << 8 | z << 4 | y
						int x = (cx << 4) + ((p >>> 8) & 15), z = (cz << 4) + ((p >>> 4) & 15), y = baseY + (p & 15);
						if (x >= x0 && x <= x1 && y >= y0 && y <= y1 && z >= z0 && z <= z1) return true;
					}
				}
			}
		}
		return false;
	}
}
