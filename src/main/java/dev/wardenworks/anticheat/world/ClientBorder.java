package dev.wardenworks.anticheat.world;

import dev.wardenworks.anticheat.core.AcPlayer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.protocol.game.ClientboundInitializeBorderPacket;
import net.minecraft.network.protocol.game.ClientboundSetBorderCenterPacket;
import net.minecraft.network.protocol.game.ClientboundSetBorderLerpSizePacket;
import net.minecraft.network.protocol.game.ClientboundSetBorderSizePacket;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

/**
 * The world border the client has. Plugins can show one player another border than the world's (a small one around an
 * island, or a huge one for the red screen edges), and the client runs into that one, not into the server's. Our copy
 * ran into the server's: walking past a border the client didn't have flagged Speed.
 */
public final class ClientBorder {
	/** Walls no one ever runs into. */
	public static final double[] NONE = {Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};

	/** One border it was sent: the middle, and the size going from one to the other from start on. */
	private record Told(double x, double z, double from, double to, long start, long nanos, int stamp) {
		double size(long now) {
			return nanos <= 0 ? to : from + (to - from) * Math.clamp((now - start) / (double) nanos, 0, 1);
		}

		double[] walls(long now) {
			double r = size(now) / 2;
			return new double[] {Math.floor(cap(x - r)), Math.floor(cap(z - r)), Math.ceil(cap(x + r)), Math.ceil(cap(z + r))};
		}

		/** A border never goes past this (WorldBorder.absoluteMaxSize). */
		private static double cap(double v) {
			return Math.clamp(v, -29999984.0, 29999984.0);
		}
	}

	private final AcPlayer ac;
	/** The one it surely has, null before we saw any. */
	private @Nullable Told has;
	/** Sent, not confirmed yet. */
	private final ArrayDeque<Told> coming = new ArrayDeque<>();

	public ClientBorder(AcPlayer ac) {
		this.ac = ac;
	}

	/** A new world: the server sends its border right after. */
	public void clear() {
		has = null;
		coming.clear();
	}

	public void sent(ClientboundInitializeBorderPacket p) {
		put(p.getNewCenterX(), p.getNewCenterZ(), p.getOldSize(), p.getNewSize(), p.getLerpTime());
	}

	public void sent(ClientboundSetBorderCenterPacket p) {
		Told t = newest();
		coming.add(new Told(p.getNewCenterX(), p.getNewCenterZ(), t.from, t.to, t.start, t.nanos, ac.lag.stamp()));
	}

	public void sent(ClientboundSetBorderSizePacket p) {
		Told t = newest();
		put(t.x, t.z, p.getSize(), p.getSize(), 0);
	}

	public void sent(ClientboundSetBorderLerpSizePacket p) {
		Told t = newest();
		put(t.x, t.z, p.getOldSize(), p.getNewSize(), p.getLerpTime());
	}

	private void put(double x, double z, double from, double to, long time) {
		//#if MC >= 1.21.11
		long nanos = time * 50_000_000L;
		//#else
		long nanos = time * 1_000_000L;
		//#endif
		coming.add(new Told(x, z, from, to, System.nanoTime(), nanos, ac.lag.stamp()));
		if (coming.size() > 32) has = coming.poll();
	}

	private Told newest() {
		if (!coming.isEmpty()) return coming.peekLast();
		if (has != null) return has;
		WorldBorder b = ac.player().level().getWorldBorder();
		return new Told(b.getCenterX(), b.getCenterZ(), b.getSize(), b.getSize(), 0, 0, 0);
	}

	public void confirmed() {
		while (!coming.isEmpty() && ac.lag.has(coming.peek().stamp)) has = coming.poll();
	}

	public static double[] of(Level level) {
		WorldBorder b = level.getWorldBorder();
		return new double[] {Math.floor(b.getMinX()), Math.floor(b.getMinZ()), Math.ceil(b.getMaxX()), Math.ceil(b.getMaxZ())};
	}

	/** The walls the client has, or null when they're the world's own. */
	public double @Nullable [] walls() {
		if (has == null) return null;
		double[] w = has.walls(System.nanoTime());
		return java.util.Arrays.equals(w, of(ac.player().level())) ? null : w;
	}

	/** Every border it may have had just now. The last one is none at all. */
	public List<double[]> maybe() {
		List<double[]> l = new ArrayList<>(3);
		long now = System.nanoTime();
		if (has != null) l.add(has.walls(now));
		for (Told t : coming) l.add(t.walls(now));
		l.add(of(ac.player().level()));
		l.add(NONE);
		return l;
	}

	/** Is a wall of the world's border, or of one the client may have, in this box? */
	public boolean near(AABB box) {
		if (crosses(of(ac.player().level()), box)) return true;
		if (has == null && coming.isEmpty()) return false;
		long now = System.nanoTime();
		if (has != null && crosses(has.walls(now), box)) return true;
		for (Told t : coming) if (crosses(t.walls(now), box)) return true;
		return false;
	}

	public static boolean crosses(double[] w, AABB b) {
		return b.minX <= w[0] && b.maxX >= w[0] || b.minX <= w[2] && b.maxX >= w[2] || b.minZ <= w[1] && b.maxZ >= w[1] || b.minZ <= w[3] && b.maxZ >= w[3];
	}
}
