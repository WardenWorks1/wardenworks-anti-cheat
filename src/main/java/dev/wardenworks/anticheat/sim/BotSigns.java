package dev.wardenworks.anticheat.sim;

import java.util.Arrays;

/**
 * Tells a bot that digs, builds or walks for someone from a hand on a mouse, only by where the player looks. There's no
 * Minecraft in here, so it's tested without a server (tools/anticheat/bots.sh). {@link
 * dev.wardenworks.anticheat.checks.Bots} feeds it.
 * <p>
 * Every sign is a score. It goes up by how much likelier a bot is to do that than a very careful person, down when a person
 * is likelier, never under 0, and one look can only add so much. People sit near 0. A bot gets to {@link #LIMIT} in seconds.
 * <ul>
 * <li>{@link #AIM}: each time it digs or clicks somewhere new it looks right at an exact spot: the middle of the block or of
 * a side, or one on a grid of tenths. People are degrees off.</li>
 * <li>{@link #WOBBLE}: Baritone adds something random to the yaw every tick. The view jumps left and right the whole time
 * and doesn't go up or down with it.</li>
 * <li>{@link #PATH}: walking, it keeps looking right at the middle of the next block while the way there turns.</li>
 * <li>{@link #ALL}: a good bit of each. Baritone does all three at once.</li>
 * </ul>
 */
public final class BotSigns {
	/** e^32: a person gets here by luck about once in 10^13 tries. */
	public static final double LIMIT = 32;
	/** How much of the score is left once it's let go. */
	private static final double LEFT = 0.88;
	/** The scores together have to get higher: there are more ways to get there. */
	public static final double TOGETHER = 38;
	public static final int NONE = 0, AIM = 1, WOBBLE = 2, PATH = 3, ALL = 4;

	// ---- the last looks and spots

	private boolean known, spotKnown;
	private float yaw, pitch;
	/** The spot it last sent and the one before that. */
	private double x, y, z, bx, by, bz;
	/** The look the server gave it: that one isn't aimed. */
	private float givenYaw = Float.NaN, givenPitch = Float.NaN;
	private double lastDp;
	/** The smallest turn lately: a mouse step or a few. */
	private double step = 1;
	/** Java before 1.21.2 says nothing in a tick without a move or a turn, so the looks that stayed the same are missing. */
	public boolean older;
	/** Only what it aims at counts: a stick or a finger turns the view in its own way (Bedrock). */
	public boolean aimOnly;

	/** Forgets all of it. */
	public void forget() {
		Arrays.fill(aim, 0);
		Arrays.fill(hits, 0);
		for (double[] l : likes) Arrays.fill(l, 0);
		Arrays.fill(path, 0);
		Arrays.fill(steps, 0);
		wobble = own = any = 0;
		wobbles = 0;
		side.clear();
		up.clear();
		caught = over = NONE;
		lost();
	}

	/** It's somewhere else now (a teleport, another world, off a horse). */
	public void moved() {
		spotKnown = false;
		waiting = 0;
		Arrays.fill(after, false);
	}

	/** Same, and the next look has nothing to do with the last one either. */
	public void lost() {
		moved();
		known = landed = false;
		turn = 0;
		side.rest();
		up.rest();
		lastDp = 0;
	}

	/** The server set the look. */
	public void given(float yaw, float pitch) {
		lost();
		givenYaw = yaw;
		givenPitch = pitch;
	}

	/**
	 * A tick of its game: the spot and the look the client has after it.
	 * @param busy walking, digging or building
	 */
	public void tick(double nx, double ny, double nz, float nyaw, float npitch, boolean busy) {
		if (!spotKnown || !known) {
			waiting = 0;
			bx = x = nx;
			by = y = ny;
			bz = z = nz;
			spotKnown = true;
		}
		if (!known) {
			known = true;
			yaw = nyaw;
			pitch = npitch;
			Arrays.fill(beforeYaw, yaw);
			Arrays.fill(beforePitch, pitch);
			return;
		}
		for (int i = 0; i < waiting; i++) judge(acts[i], nyaw, npitch);
		waiting = 0;
		double dy = wrap(nyaw - yaw), dp = npitch - pitch;
		if (dy != 0) givenYaw = Float.NaN;
		if (dp != 0) givenPitch = Float.NaN;
		step = Math.min(1, step * 1.01);
		if (Math.abs(dy) > 0.004) step = Math.min(step, Math.abs(dy));
		if (Math.abs(dp) > 0.004) step = Math.min(step, Math.abs(dp));
		double walked = Math.hypot(nx - x, nz - z);
		int at = ON.length - 1, wasX = tx[at], wasZ = tz[at];
		boolean had = after[at], walking = busy && walked > 0.03 && walked < 4;
		if (walking && !aimOnly) for (int i = 0; i < path.length; i++) path(i, nyaw, i < ON.length ? x : nx, i < ON.length ? z : nz, Math.abs(dy) > 10);
		// (one it only just turned to is always near)
		boolean same = walking && had && after[at] && wasX == tx[at] && wasZ == tz[at];
		double off = Double.NaN;
		if (same) off = wrap(nyaw - yawTo(tx[at] + 0.5 - x, tz[at] + 0.5 - z));
		else if (ticks - digTick < 40 && Math.hypot(last[0].px + 0.5 - x, last[0].pz + 0.5 - z) > 0.3) off = wrap(nyaw - yawTo(last[0].px + 0.5 - x, last[0].pz + 0.5 - z));
		// (straight up or down turning sideways is nothing, and the mouse can't go on down)
		if (!aimOnly) wobble(dy, dp, off, busy && Math.abs(npitch) < 75);
		beforeYaw[ticks & 3] = nyaw;
		beforePitch[ticks & 3] = npitch;
		ticks++;
		lastDp = dp;
		bx = x;
		by = y;
		bz = z;
		x = nx;
		y = ny;
		z = nz;
		yaw = nyaw;
		pitch = npitch;
	}

	// ---- where it looks when it digs or clicks

	/**
	 * How close together people's looks are around the middle, per degree. This is someone very careful who always goes for
	 * it. In real logs it's 5 times less, and that for both ways.
	 */
	private static final double HAND = 0.25, HAND_WIDE = 0.18;
	/** How far off an exact look can be: bots turn in whole mouse steps, and those depend on the sensitivity. */
	private static final double[] OFF = {0.02, 0.085, 0.17, 0.32};
	/** Baritone's own yaw noise goes a degree to each side. With more noise than that in both ways it's roughly there. */
	private static final double NOISE = 1.05, WIDE = 1.25;
	/** The most one block can add, and how often a bot digs without aiming at an exact spot. */
	private static final double MOST = 3.5, ELSE = 0.12;
	/** Looks closer than this to the last one are the same look. */
	private static final double NEW = 2.5;
	/** How much of a turn can end up as being off. */
	private static final double FRESH = 0.7;
	/** A look it had before says less the next time: it may stand the same way in front of the next block. */
	private static final double AGAIN = 12, HALF_AGAIN = 4;
	/** Which look and which eyes belong together: see {@link #judge}. Then the same for the end of a dig. */
	private static final int WAYS = 3, SPOTS = 16, OLD = 16;
	/** For every {@link #OFF}: the yaw as exact as the pitch, with Baritone's noise, and anywhere. Then roughly there, and the grid. */
	private static final int COLS = 3 * 4 + 1 + 3, ROUGH = 12, GRID = 13;
	/** The kind of aim that's only a pitch, and that one. */
	private static final int FIXED = 5;
	private static final double FIXED_PITCH = 26;

	private final double[] aim = new double[2 * WAYS * COLS], sum = new double[COLS];
	private final int[] hits = new int[aim.length];
	private final Act[] acts = {new Act(), new Act(), new Act(), new Act()};
	private int waiting;
	private final float[][] oldYaw = new float[2 * WAYS][OLD], oldPitch = new float[2 * WAYS][OLD];
	private final int[] olds = new int[2 * WAYS];
	/** The kinds of spots it aimed at lately, for digging, for clicking tops and for clicking sides. It'll do that again. */
	private static final int KINDS = 6;
	private final double[][] likes = new double[2 * WAYS * 3][KINDS];
	private final Act[] last = {new Act(), new Act()};
	/** When it went on to another block. */
	private int digTick = -100;

	/** One dig or click, until the look that belongs to it is here. */
	private static final class Act {
		private boolean end;
		private int px, py, pz, face = -9;
		private float yaw, pitch;
		private double bx, by, bz, x, y, z, eye, eye2;
		private double wide, high;
		private int n;
		private final int[] kind = new int[SPOTS];
		private final double[] prior = new double[KINDS];
		private final double[] sx = new double[SPOTS], sy = new double[SPOTS], sz = new double[SPOTS], w = new double[SPOTS];

		private void spot(int kind, double x, double y, double z, double weight) {
			if (n == SPOTS) return;
			this.kind[n] = kind;
			prior[kind] += weight;
			sx[n] = x;
			sy[n] = y;
			sz[n] = z;
			w[n++] = weight;
		}
	}

	/**
	 * Starts to dig a block, or is done with one ({@code end}): some start as soon as they look at any bit of it and are still
	 * turning to the middle. The box is its outline in the block, 0 to 1. {@code eye2} is 0 when there's only one height its
	 * eyes can be at.
	 */
	public void dig(boolean end, int px, int py, int pz, double x0, double y0, double z0, double x1, double y1, double z1, double eye, double eye2) {
		Act a = act(end, px, py, pz, -1, x0, y0, z0, x1, y1, z1, eye, eye2);
		if (a == null) return;
		boolean full = x1 - x0 > 0.99 && y1 - y0 > 0.99 && z1 - z0 > 0.99;
		middles(a, 0, x0, y0, z0, x1, y1, z1, full ? 0.94 : 0.64);
		// some go for the middle of the whole block whatever is in it
		if (!full) middles(a, 2, 0, 0, 0, 1, 1, 1, 0.3);
		// Baritone digs its way ahead looking down by just that much until it's right in front of the block
		a.spot(FIXED, px + 0.5, 0, pz + 0.5, 0.06);
	}

	/**
	 * Clicks a block to place one. {@code face} is 0 to 5 like in the game (down, up, north, south, west, east), {@code hx} and
	 * so on is the spot on it, 0 to 1.
	 */
	public void place(int px, int py, int pz, int face, double hx, double hy, double hz, double x0, double y0, double z0, double x1, double y1, double z1, double eye, double eye2) {
		Act a = act(false, px, py, pz, face, x0, y0, z0, x1, y1, z1, eye, eye2);
		if (a == null) return;
		int side = (face & 1) == 1 ? 1 : -1;
		double nx = face >= 4 ? side : 0, ny = face < 2 ? side : 0, nz = face == 2 || face == 3 ? side : 0;
		double mx = px + (nx > 0 ? x1 : nx < 0 ? x0 : (x0 + x1) / 2), my = py + (ny > 0 ? y1 : ny < 0 ? y0 : (y0 + y1) / 2), mz = pz + (nz > 0 ? z1 : nz < 0 ? z0 : (z0 + z1) / 2);
		// The spot it says it clicked, if it's a round one. That alone is nothing: Litematica's easy place sends round spots
		// for people who aim by hand. But they don't look right at it.
		if (round20(hx) && round20(hy) && round20(hz)) a.spot(0, px + hx, py + hy, pz + hz, 0.2);
		a.spot(1, mx, my, mz, 0.36);
		a.spot(2, px + 0.5, py + 0.5, pz + 0.5, 0.08);
		a.spot(3, px + 0.5 + nx, py + 0.5 + ny, pz + 0.5 + nz, 0.08);
		// Baritone: a quarter up or down the side, or near an edge of the top
		if (ny == 0) {
			a.spot(4, mx, py + y0 + (y1 - y0) * 0.25, mz, 0.14);
			a.spot(4, mx, py + y0 + (y1 - y0) * 0.75, mz, 0.14);
		} else {
			a.spot(4, mx, my - ny * 0.25, mz, 0.08);
			a.spot(4, px + 0.1, my, mz, 0.05);
			a.spot(4, px + 0.9, my, mz, 0.05);
			a.spot(4, mx, my, pz + 0.1, 0.05);
			a.spot(4, mx, my, pz + 0.9, 0.05);
		}
	}

	private Act act(boolean end, int px, int py, int pz, int face, double x0, double y0, double z0, double x1, double y1, double z1, double eye, double eye2) {
		Act l = last[end ? 1 : 0];
		if (!known || !spotKnown || waiting == acts.length || px == l.px && py == l.py && pz == l.pz && face == l.face) return null;
		if (!end) digTick = ticks;
		l.px = px;
		l.py = py;
		l.pz = pz;
		l.face = face;
		Act a = acts[waiting++];
		a.end = end;
		a.face = face;
		a.px = px;
		a.py = py;
		a.pz = pz;
		a.yaw = yaw;
		a.pitch = pitch;
		a.bx = bx;
		a.by = by;
		a.bz = bz;
		a.x = x;
		a.y = y;
		a.z = z;
		a.eye = eye;
		a.eye2 = Math.abs(eye2 - eye) > 0.01 ? eye2 : 0;
		a.wide = Math.min(x1 - x0, z1 - z0);
		a.high = y1 - y0;
		a.n = 0;
		Arrays.fill(a.prior, 0);
		return a;
	}

	/** The middle of the box and of the sides that face the eyes. */
	private static void middles(Act a, int kind, double x0, double y0, double z0, double x1, double y1, double z1, double weight) {
		double mx = a.px + (x0 + x1) / 2, my = a.py + (y0 + y1) / 2, mz = a.pz + (z0 + z1) / 2;
		double ey = a.y + a.eye;
		int fx = a.x > a.px + x1 ? 1 : a.x < a.px + x0 ? -1 : 0, fy = ey > a.py + y1 ? 1 : ey < a.py + y0 ? -1 : 0, fz = a.z > a.pz + z1 ? 1 : a.z < a.pz + z0 ? -1 : 0;
		int sides = Math.abs(fx) + Math.abs(fy) + Math.abs(fz);
		a.spot(kind, mx, my, mz, sides == 0 ? weight : 0.5 * weight);
		if (sides == 0) return;
		double each = 0.5 * weight / sides;
		if (fx != 0) a.spot(kind + 1, a.px + (fx > 0 ? x1 : x0), my, mz, each);
		if (fy != 0) a.spot(kind + 1, mx, a.py + (fy > 0 ? y1 : y0), mz, each);
		if (fz != 0) a.spot(kind + 1, mx, my, a.pz + (fz > 0 ? z1 : z0), each);
	}

	/**
	 * Which look goes with which eyes: most bots send the look and click a tick later, worked out from the spot before that
	 * tick's move or after it. The game itself, and some bots, click first and send the look right after.
	 */
	private void judge(Act a, float nyaw, float npitch) {
		int first = a.end ? WAYS : 0;
		judge(first, a, a.yaw, a.pitch, a.bx, a.by, a.bz);
		judge(first + 1, a, a.yaw, a.pitch, a.x, a.y, a.z);
		judge(first + 2, a, nyaw, npitch, a.x, a.y, a.z);
	}

	private void judge(int way, Act a, float yaw, float pitch, double ex, double ey, double ez) {
		float[] ys = oldYaw[way], ps = oldPitch[way];
		int n = olds[way];
		// The less it turned since the last one, the less it says: whatever was off by that much still is.
		int l = (n + OLD - 1) % OLD;
		double turnedYaw = n == 0 ? 90 : Math.abs(wrap(yaw - ys[l])), turnedPitch = n == 0 ? 90 : Math.abs(pitch - ps[l]), dy = turnedYaw * Math.cos(Math.toRadians(pitch));
		if (Math.max(dy, turnedPitch) < NEW || turnedPitch < 0.004 && dy < 2 * NEW) return;
		boolean sameYaw = false, samePitch = false;
		for (int i = 0; i < Math.min(n, OLD); i++) {
			sameYaw |= Math.abs(wrap(yaw - ys[i])) < 0.004;
			samePitch |= Math.abs(pitch - ps[i]) < 0.004;
		}
		ys[n % OLD] = yaw;
		ps[n % OLD] = pitch;
		olds[way] = n + 1 == 2 * OLD ? OLD : n + 1;
		// (all the way down the mouse can't go on, so that's no aim either)
		boolean anyYaw = yaw == givenYaw, anyPitch = pitch == givenPitch || Math.abs(pitch) > 89.9;
		if (anyYaw && anyPitch) return;
		Arrays.fill(sum, 0);
		double[] like = likes[way * 3 + (a.face < 0 ? 0 : a.face < 2 ? 1 : 2)];
		// (a mod that snaps the view to round numbers gets back to the same look every time)
		double again = quarter(yaw) && quarter(pitch) ? 1 : AGAIN;
		// (that look isn't in there yet when it's the one after the dig)
		int ago = ticks - (way % WAYS == 2 ? 3 : 4) & 3;
		quick = !a.end && Math.max(Math.abs(wrap(yaw - beforeYaw[ago])) * Math.cos(Math.toRadians(pitch)), Math.abs(pitch - beforePitch[ago])) > 5;
		freshYaw = 1 / (FRESH * turnedYaw + 0.02);
		freshPitch = 1 / (FRESH * turnedPitch + 0.02);
		best = -1;
		spots(a, like, yaw, pitch, ex, ey + a.eye, ez, a.eye2 > 0 ? 0.7 : 1, anyYaw, anyPitch, sameYaw, samePitch, again);
		if (a.eye2 > 0) spots(a, like, yaw, pitch, ex, ey + a.eye2, ez, 0.3, anyYaw, anyPitch, sameYaw, samePitch, again);
		if (best >= 0) {
			for (int i = 0; i < KINDS; i++) like[i] *= 0.8;
			like[best]++;
		}
		for (int i = 0; i < COLS; i++) {
			int at = way * COLS + i;
			double up = Math.min(MOST, Math.log(ELSE + (1 - ELSE) * sum[i]));
			aim[at] = Math.clamp(aim[at] + up, 0, LIMIT);
			if (aim[at] == 0) hits[at] = 0;
			else if (up > 0) {
				hits[at]++;
				if (aim[at] == LIMIT) over = AIM;
			}
		}
		together();
	}

	/** The kind of spot this look fits. */
	private int best;
	/** How close together the looks of someone who only turned that much since the last one are, per degree. */
	private double freshYaw, freshPitch;
	/** It turned there within the last 3 ticks. */
	private boolean quick;
	/** The looks of the last ticks. */
	private final float[] beforeYaw = new float[4], beforePitch = new float[4];
	private int ticks;

	/** Adds up how well the look fits the exact spots. */
	private void spots(Act a, double[] like, float yaw, float pitch, double ex, double ey, double ez, double weight, boolean anyYaw, boolean anyPitch, boolean sameYaw, boolean samePitch, double again) {
		double nearest = 9, priors = 0, liked = 0;
		for (int i = 0; i < KINDS; i++) if (a.prior[i] > 0) {
			priors += a.prior[i];
			liked += like[i];
		}
		for (int c = 0; c < a.n; c++) {
			double dx = a.sx[c] - ex, dy = a.sy[c] - ey, dz = a.sz[c] - ez, h = Math.sqrt(dx * dx + dz * dz);
			double offPitch = Math.abs(a.kind[c] == FIXED ? pitch - FIXED_PITCH : pitch + Math.toDegrees(Math.atan2(dy, h)));
			if (offPitch > WIDE) continue;
			double want = yawTo(dx, dz), offYaw = h < 0.05 ? 0 : Math.abs(wrap(yaw - want));
			if (offYaw > 8) continue;
			double own = a.prior[a.kind[c]], w = weight * a.w[c] / own * (own + 3 * like[a.kind[c]]) / (priors + 3 * liked) * priors;
			// People do look straight down a tunnel, so a straight yaw says nothing. Neither does one right above the block.
			boolean straight = anyYaw || h < 0.25 || Math.abs(want - 90 * Math.rint(want / 90)) < 2 || Math.abs(want - 45 * Math.rint(want / 45)) < 1;
			// the smaller it is, the closer to its middle everyone looks
			if (a.kind[c] == FIXED) dy = 0;
			double far = Math.sqrt(h * h + dy * dy) + 0.01;
			double small = 2 / (Math.toDegrees(a.wide / (h + 0.01)) + 1.0E-3), low = 2 / (Math.toDegrees(Math.max(a.high * h, a.wide * Math.abs(dy)) / (far * far)) + 1.0E-3);
			double handYaw = Math.max(Math.max(HAND, small), freshYaw), handPitch = Math.max(Math.max(HAND, low), freshPitch);
			for (int o = 0; o < OFF.length; o++) {
				double off = OFF[o];
				if (offPitch > off) continue;
				double p = anyPitch ? 1 : Math.max(1, 1 / (2 * off * handPitch));
				if (offYaw <= off) {
					double y = straight ? 1 : Math.max(1, 1 / (2 * off * handYaw));
					sum[o] += w * (sameYaw && samePitch ? Math.min(p * y, again) : (samePitch ? Math.min(p, HALF_AGAIN) : p) * (sameYaw ? Math.min(y, HALF_AGAIN) : y));
				}
				if (samePitch) p = Math.min(p, Math.min(HALF_AGAIN, again));
				if (offYaw <= NOISE + off) sum[4 + o] += w * p * (straight ? 1 : Math.max(1, 1 / (2 * (NOISE + off) * handYaw)));
				sum[8 + o] += w * p;
			}
			if (offYaw <= WIDE) {
				// Someone who takes their time can do that too. Nobody turns there in a moment.
				sum[ROUGH] += w * (straight || !quick ? 1 : Math.max(1, 1 / (2 * WIDE * Math.max(Math.max(HAND_WIDE, small), freshYaw)))) * (anyPitch || !quick ? 1 : Math.max(1, 1 / (2 * WIDE * Math.max(Math.max(HAND_WIDE, low), freshPitch))));
				if (offPitch < 0.4 && Math.max(offPitch, offYaw / 3) < nearest) {
					nearest = Math.max(offPitch, offYaw / 3);
					best = a.kind[c];
				}
			}
		}
		grid(a, yaw, pitch, ex, ey, ez, weight, anyYaw || anyPitch, sameYaw && samePitch ? again : 1.0E9);
	}

	/**
	 * Others try spots a tenth of a block apart until they see one. The look goes right through one of those then. For anyone
	 * else that's luck, and how much of it takes the distance.
	 */
	private void grid(Act a, float yaw, float pitch, double ex, double ey, double ez, double weight, boolean any, double most) {
		double p = Math.toRadians(pitch), q = Math.toRadians(yaw), lx = -Math.sin(q) * Math.cos(p), ly = -Math.sin(p), lz = Math.cos(q) * Math.cos(p);
		double ax = Math.abs(lx), ay = Math.abs(ly), az = Math.abs(lz);
		// (straight along the blocks one of the numbers stays the same all the way)
		boolean skip = any || Math.min(ax, az) < 0.03;
		double ox = ex - a.px, oy = ey - a.py, oz = ez - a.pz, nearest = 9, chance = 0;
		if (!skip) for (int i = 0; i <= 10; i++) {
			double t = ay >= ax && ay >= az ? (i / 10.0 - oy) / ly : ax >= az ? (i / 10.0 - ox) / lx : (i / 10.0 - oz) / lz;
			if (t < 0.2 || t > 7) continue;
			double gx = ox + lx * t, gy = oy + ly * t, gz = oz + lz * t;
			if (gx < -0.02 || gx > 1.02 || gy < -0.02 || gy > 1.02 || gz < -0.02 || gz > 1.02) continue;
			double rx = gx - Math.rint(gx * 10) / 10, ry = gy - Math.rint(gy * 10) / 10, rz = gz - Math.rint(gz * 10) / 10;
			// Not the very middle: careful people go for that one too. And not the edges: that's where a hand gets to a block.
			double fx = Math.abs(gx - rx - 0.5), fy = Math.abs(gy - ry - 0.5), fz = Math.abs(gz - rz - 0.5);
			if ((fx < 0.01 ? 1 : 0) + (fy < 0.01 ? 1 : 0) + (fz < 0.01 ? 1 : 0) >= 2 || (fx > 0.49 ? 1 : 0) + (fy > 0.49 ? 1 : 0) + (fz > 0.49 ? 1 : 0) >= 2) continue;
			// how far that spot is from the line of sight, in degrees
			double along = rx * lx + ry * ly + rz * lz, off2 = rx * rx + ry * ry + rz * rz - along * along;
			nearest = Math.min(nearest, Math.toDegrees(Math.sqrt(Math.max(0, off2)) / t));
			chance += 100 * Math.toRadians(1) * Math.toRadians(1) * t * t / Math.max(ay, Math.max(ax, az));
		}
		for (int o = 0; o < 3; o++) {
			// (Both ways together it can be off by a bit more than one of them. And people get there a bit more often than by luck.)
			double off = OFF[o] * 1.42, luck = off * off * (Math.PI * chance + 1.2);
			double up = skip || chance == 0 || luck > 0.4 ? 1 : nearest <= off ? 1 / luck : 0;
			sum[GRID + o] += weight * Math.min(up, most);
		}
	}

	// ---- shaking views

	/** Noise smaller than this is nothing: a steady hand does that too, and what it digs it looks right at then. */
	private static final double SMALL = 0.45;
	/** The higher one of the two: with Baritone's own noise (up to a degree), and with any noise. */
	private double wobble, own, any;
	private int wobbles;
	private final Noise side = new Noise(), up = new Noise();
	/** How likely the noise is on the way to the next block (or the one it digs) right now, and not on the last look. */
	private double walks = 0.5;
	/** Same for Baritone's own: on the last look, on the way to the block, or around some other spot that stays the same. */
	private double onLast = 1 / 3.0, onWay = 1 / 3.0, onSpot = 1 / 3.0;
	/** Where that spot can be, seen from the first look at it, how likely each of them is, and how far it turned since. */
	private final double[] spots = new double[22];
	private double sinceSpot;
	/** It got to where it looks now in one tick, and how the last tick was: 0 is quiet, 1 a turn, 2 a turn out of nowhere. */
	private boolean landed;
	private int turn;
	private int still;

	/**
	 * One way the view can move (sideways, or up and down), and how well the last tick fits a hand and a random number.
	 * <p>
	 * A hand gets pushed around too, and some tremble a lot. But what it does next follows from the last few ticks, and when it
	 * doesn't there's no sharp edge to it: small moves are common, big ones rare. A bot's noise is a new number every tick,
	 * all of them as likely up to the edge and none past it.
	 */
	private static final class Noise {
		/** How far off a guess for the hand can be: a 20th of a degree or so, and then always a bit more than twice as much. */
		private static final int WIDTHS = 7;
		private static final double NARROW = 0.033, WIDER = 2.3;
		/** No bot's noise is bigger than that, it would miss everything. */
		private static final double MOST = 3;
		private static final double FORGET = 0.98;
		/**
		 * How much each way of guessing was right lately: "stays about there" with every width, "goes on like that" and "swings
		 * back" with the middle ones, and from the last ticks, as wide as that was off lately (or a bit more or less). Then
		 * "doesn't move" and "one mouse step" (a worn mouse flips back and forth by that).
		 */
		private static final int GOES = WIDTHS, BACK = GOES + 4, LEARNED = BACK + 4, STAYS = LEARNED + 3, FLIPS = STAYS + 1;
		/** How much of that can change from one tick to the next, and to what: most of the time a hand comes to rest. */
		private static final double SHARE = 0.05;
		private static final double[] REST = new double[FLIPS + 1];

		static {
			Arrays.fill(REST, 0.02);
			REST[STAYS] = 0.2;
			REST[FLIPS] = 0.1;
			for (int i = 0; i < 4; i++) REST[i] = 0.075;
			for (int i = 0; i < 3; i++) REST[LEARNED + i] = 0.06;
		}

		private final double[] right = new double[FLIPS + 1], fits = new double[FLIPS + 1];
		/** What the last ticks say about the next one: by how far it is from where it mostly looks, and by the last turn. */
		private double k0, k1, c00, c01, c11;
		private double away, d1;
		/** How far off that was lately (squared, and how many ticks that's from), and since when it looks about there. */
		private double missed, ticks;
		private int since;
		/** The most the noise did so far, and in how many ticks. */
		private double edge;
		private int n;

		private Noise() {
			clear();
		}

		private void clear() {
			System.arraycopy(REST, 0, right, 0, right.length);
			k0 = k1 = c01 = 0;
			c00 = c11 = 10;
			missed = ticks = 1;
			restart();
			rest();
		}

		private void restart() {
			edge = 0;
			n = 0;
		}

		/** The next tick has nothing to do with the last ones. */
		private void rest() {
			away = d1 = 0;
			since = 1;
		}

		/** Somewhere else: far turns are rare for both. */
		private static double far(double d) {
			return 0.5 / ((1 + Math.abs(d)) * (1 + Math.abs(d)));
		}

		/** How likely a hand does that turn next (per degree). Learns from it. */
		private double hand(double d, double step) {
			double guess = k0 * away + k1 * d1, sum = 0, half = Math.max(step, 0.01) / 2, w = NARROW;
			for (int i = 0; i < WIDTHS; i++, w *= WIDER) {
				sum += fits[i] = right[i] * cell(d, half, w);
				if (i < 2 || i > 5) continue;
				sum += fits[GOES + i - 2] = right[GOES + i - 2] * cell(d - d1, half, w);
				sum += fits[BACK + i - 2] = right[BACK + i - 2] * cell(d + away, half, w);
			}
			// least squares, one tick after the other, and it slowly forgets (a big turn counts as much as a small one)
			double size = 1 / Math.sqrt(0.01 + away * away + d1 * d1), a0 = away * size, a1 = d1 * size;
			double z0 = c00 * a0 + c01 * a1, z1 = c01 * a0 + c11 * a1, sure = a0 * z0 + a1 * z1, off = d - guess, typical = Math.sqrt(missed / ticks);
			w = 0.55 * typical * Math.sqrt(1 + Math.min(sure, 3)) + 0.01;
			sum += fits[LEARNED] = right[LEARNED] * cell(off, half, w);
			sum += fits[LEARNED + 1] = right[LEARNED + 1] * cell(off, half, 0.6 * w);
			sum += fits[LEARNED + 2] = right[LEARNED + 2] * cell(off, half, 2 * w);
			sum += fits[STAYS] = Math.abs(d) < 0.004 ? right[STAYS] / (2 * half) : 0;
			sum += fits[FLIPS] = Math.abs(Math.abs(d) - step) < 0.004 ? right[FLIPS] / (4 * half) : 0;
			double p = 0.1 * far(d) + 0.9 * sum;
			if (sum > 1.0E-9) for (int i = 0; i < right.length; i++) right[i] = (1 - SHARE) * fits[i] / sum + SHARE * REST[i];
			double g = FORGET + sure, e = off * size / g;
			k0 += z0 * e;
			k1 += z1 * e;
			double keep = c00 + c11 > 70 ? 1 : 1 / FORGET;
			c00 = (c00 - z0 * z0 / g) * keep;
			c01 = (c01 - z0 * z1 / g) * keep;
			c11 = (c11 - z1 * z1 / g) * keep;
			missed = 0.95 * missed + off * off;
			ticks = 0.95 * ticks + 1;
			// (after a big turn it looks somewhere else from now on)
			since = Math.abs(d) > 3 && Math.abs(d) > 3 * typical ? 2 : Math.min(since + 1, 25);
			away = (away + d) * (1 - 1.0 / since);
			d1 = d;
			return p;
		}

		/** The chance to land in that mouse step, per degree. */
		private static double cell(double off, double half, double w) {
			off = Math.abs(off);
			return (1 / (1 + Math.exp((off - half) / w)) - 1 / (1 + Math.exp((off + half) / w))) / (2 * half);
		}

		/** How likely the noise is that far off (per degree) when it goes up to {@code edge}. */
		private static double noise(double off, double half, double edge) {
			off = Math.abs(off);
			return (upTo((off + half) / edge) - (off > half ? upTo((off - half) / edge) : -upTo((half - off) / edge))) / (2 * half);
		}

		/** Any number up to 1 is as likely, but Baritone has few near 0. */
		private static double upTo(double q) {
			return q >= 1 ? 0.5 : q > 0.8 ? 0.4 + 0.5 * (q - 0.8) : q > 0.2 ? 0.0625 + 0.5625 * (q - 0.2) : 0.3125 * q;
		}

		/** Same for Baritone's own noise, exactly like it makes it. */
		private static double own(double off, double half) {
			off = Math.abs(off);
			return (ownUpTo(off + half) - (off > half ? ownUpTo(off - half) : -ownUpTo(half - off))) / (2 * half);
		}

		private static double ownUpTo(double q) {
			return q >= 1 ? 0.5 : q > 0.8 ? 0.4 + 0.5 * (q - 0.8) : q > 0.2 ? 0.025 + 0.625 * (q - 0.2) : 0.125 * q;
		}

		/**
		 * It's this far off this time. Gives how much everything until now gets less likely when the edge has to be further out
		 * for that, or 0 when it's fine or was just a turn to somewhere else.
		 */
		private double reach(double off) {
			off = Math.abs(off);
			if (off <= edge || off > MOST) return 0;
			double cost = n * Math.log(off / Math.max(edge, 0.01));
			if (n > 0 && cost > 4) return 0;
			edge = off;
			return n == 0 ? 0 : cost;
		}
	}

	/** {@code off}: how far it is from the way to the next block or the one it digs, NaN when there's none. */
	private void wobble(double dy, double dp, double off, boolean busy) {
		if (!busy) {
			side.rest();
			up.rest();
			return;
		}
		still = dy == 0 && dp == 0 ? still + 1 : 0;
		if (still > 10) {
			wobble(-0.3, -0.3);
			return;
		}
		double half = Math.max(step, 0.01) / 2, hand = Math.log(side.hand(dy, step)), h = Math.log(up.hand(dp, step)), far = 0.08 * Noise.far(dy);
		boolean path = !Double.isNaN(off), degree = Math.abs(Math.abs(dp) - 1) < half + 0.011;
		// Bots are there in one tick. A hand takes a few, and then it can shake around that spot as it likes.
		boolean quiet = Math.abs(dy) < 2.1 + step && Math.abs(dp) < 1.5;
		if (quiet) landed |= turn == 2;
		else if (turn > 0) landed = false;
		turn = quiet ? 0 : turn == 0 && Math.max(Math.abs(dy), Math.abs(dp)) > 4 ? 2 : 1;
		double ours = 0, gain = 0, cost;
		if (Math.abs(dp) > 1.5) {
			// That's to another block, for both. But a bot is there in one tick, a hand takes a few.
			ours = gain = Math.abs(lastDp) < 1.02 + half ? -0.2 : Math.min(-0.2, Math.log(far * 0.08 * Noise.far(dp)) - hand - h);
			spot(1.0E9, half);
		} else {
			// the yaw: noise on the last look, on the way to the block, or around a spot (it can be anywhere they're all near)
			double spot = spot(dy, half);
			if (!landed) spot = 0;
			if (path || onWay < 0.7) {
				double last = (0.94 * onLast + 0.02) * Noise.own(dy, half), way = path ? (0.94 * onWay + 0.02) * Noise.own(off, half) : 0, all;
				spot *= 0.94 * onSpot + 0.02;
				all = last + way + spot;
				if (!path) all /= 1 - (0.94 * onWay + 0.02);
				ours = Math.log(0.92 * all + far) - hand;
				if (all > 1.0E-9) {
					double each = (path ? 1 : 1 - onWay) / (last + way + spot);
					onLast = last * each;
					onSpot = spot * each;
					if (path) onWay = way * each;
				} else onLast = onWay = onSpot = 1 / 3.0;
			} else {
				onWay *= 0.88;
				onLast = onSpot = (1 - onWay) / 2;
			}
			if (path || walks < 0.7) {
				cost = side.reach(path && walks > 0.5 ? off : dy);
				double edge = Math.max(side.edge, 0.25), on = Noise.noise(dy, half, edge), way = path ? Noise.noise(off, half, edge) : 0;
				double w = path ? 0.94 * walks + 0.03 : 0, both = w * way + (1 - w) * on;
				if (path) walks = both > 0 ? Math.clamp(w * way / both, 0.01, 0.99) : 0.5;
				gain = Math.log(0.92 * both + far) - hand - cost;
				side.n++;
			} else walks *= 0.88;
			// (two mouse steps back and forth is nothing, a worn mouse does that)
			if (side.edge < SMALL || side.edge < 2.5 * step) gain = Math.min(gain, 0);
		}
		// The pitch: Baritone's stays where it is, or goes back up by a degree a tick. A hand that shakes that much sideways
		// shakes up and down too, and so does a mouse that sees things.
		if (Math.abs(dp) > 0.0102 && Math.abs(dp) <= 1.5 && !degree) {
			ours = Math.min(ours, 0) - 2;
			gain = Math.min(gain, 0) - 2;
		}
		wobble(ours, gain);
	}

	/** How likely that turn is when it shakes around a spot that hardly moves. It can be anywhere all the looks at it are near. */
	private double spot(double dy, double half) {
		double each = 2 * (1 + half) / spots.length, sum = 0, was = 0, before = 0;
		sinceSpot += dy;
		if (Math.abs(sinceSpot) < 3) for (int i = 0; i < spots.length; i++) {
			// (it may move a bit)
			double here = spots[i], next = i + 1 < spots.length ? spots[i + 1] : 0;
			was += here;
			spots[i] = (0.9 * here + 0.05 * (before + next)) * Noise.own(sinceSpot - (i + 0.5 - spots.length / 2.0) * each, half);
			before = here;
			sum += spots[i];
		}
		if (sum > 1.0E-3 * was) {
			for (int i = 0; i < spots.length; i++) spots[i] /= sum;
			return sum / was;
		}
		sinceSpot = 0;
		for (int i = 0; i < spots.length; i++) spots[i] = Noise.own((i + 0.5 - spots.length / 2.0) * each, half);
		return 0;
	}

	private void wobble(double ours, double gain) {
		// (some hands do look a bit like it, so this one has to say more than the others)
		double was = wobble, less = older ? 0.7 : 0.8;
		own = Math.clamp(own + (ours > 0 ? less : 1) * Math.clamp(ours, -4, 1), 0, LIMIT);
		any = Math.clamp(any + 0.85 * (gain > 0 ? less : 1) * Math.clamp(gain, -4, 1), 0, LIMIT);
		if (any == 0) side.restart();
		wobble = Math.max(own, any);
		if (wobble == 0) wobbles = 0;
		else if (wobble > was || wobble == LIMIT) {
			wobbles++;
			if (wobble == LIMIT) over = WOBBLE;
			together();
		}
	}

	// ---- walking a path: from the spot before the move (Baritone) or after it (mineflayer)

	/** How far off it may be: without any noise, and up to a degree more with Baritone's. */
	private static final double[] ON = {0.02, 0.085, 0.32, NOISE + 0.32};
	private final double[] path = new double[2 * ON.length], counted = new double[path.length];
	private final int[] tx = new int[path.length], tz = new int[path.length], steps = new int[path.length];
	private final boolean[] after = new boolean[path.length];

	/**
	 * It says something when it turns right to one of the next blocks in one tick, and when the way to that one turns and it
	 * still looks there. The more it had to turn for that the less likely it is for a hand.
	 */
	private void path(int i, float yaw, double ex, double ez, boolean jumped) {
		double on = ON[i % ON.length], hand = 0;
		boolean had = after[i];
		if (had) {
			double want = yawTo(tx[i] + 0.5 - ex, tz[i] + 0.5 - ez);
			if (Math.abs(wrap(yaw - want)) <= on && Math.hypot(tx[i] + 0.5 - ex, tz[i] + 0.5 - ez) > 0.2) {
				double turned = Math.abs(wrap(want - counted[i]));
				if (turned < Math.max(6 * on, 0.5)) return;
				counted[i] = want;
				hand = 2 * on / (0.6 * turned);
			}
		}
		if (hand == 0) {
			after[i] = false;
			int fx = (int) Math.floor(ex), fz = (int) Math.floor(ez);
			double near = on;
			for (int k = 0; k < NEXT.length; k += 2) {
				double want = yawTo(fx + NEXT[k] + 0.5 - ex, fz + NEXT[k + 1] + 0.5 - ez), off = Math.abs(wrap(yaw - want));
				if (off > near) continue;
				near = off;
				after[i] = true;
				tx[i] = fx + NEXT[k];
				tz[i] = fz + NEXT[k + 1];
				counted[i] = want;
			}
			// (views that snap to round numbers do that all the time)
			if (after[i]) {
				if (!jumped || quarter(yaw)) return;
				hand = 2 * on * 0.12;
			} else if (had || jumped) hand = 1;
			else return;
		}
		if (hand < 1) {
			path[i] = Math.min(LIMIT, path[i] + Math.clamp(Math.log(0.95 / hand), 0, 3));
			steps[i]++;
			if (path[i] == LIMIT) over = PATH;
			together();
		} else {
			path[i] = Math.max(0, path[i] - 1.6);
			if (path[i] == 0) steps[i] = 0;
		}
	}

	/** The blocks around, and two ahead: that's where Baritone looks when it goes down. */
	private static final int[] NEXT = {1, 0, -1, 0, 0, 1, 0, -1, 1, 1, 1, -1, -1, 1, -1, -1, 2, 0, -2, 0, 0, 2, 0, -2};

	// ---- what to do about it

	private int over = NONE, caught = NONE;

	/** The sign that just got to the limit (again), or {@link #NONE}. */
	public int sign() {
		int s = over;
		over = NONE;
		return s;
	}

	/** How many times it did that. */
	public int times(int sign) {
		if (sign == ALL) return wobbles + hits[top(aim)] + steps[top(path)];
		return sign == WOBBLE ? wobbles : sign == PATH ? steps[top(path)] : hits[top(aim)];
	}

	private static int top(double[] of) {
		int best = 0;
		for (int i = 1; i < of.length; i++) if (of[i] > of[best]) best = i;
		return best;
	}

	/** It aimed with Baritone's noise. */
	public boolean noisy() {
		int i = top(aim) % COLS;
		return i >= 4 && i < ROUGH;
	}

	/** Baritone's random turns gave it away, not looks that are too exact. */
	public boolean random(int sign) {
		return sign == WOBBLE || sign == AIM && noisy() || sign == ALL && shaky() > exact() || sign == PATH && top(path) % ON.length == ON.length - 1;
	}

	/** It aims at round spots on the block, not at a middle. */
	public boolean grid() {
		return top(aim) % COLS > ROUGH;
	}

	public double score(int sign) {
		if (sign == ALL) return all();
		return sign == WOBBLE ? wobble : sign == PATH ? path[top(path)] : aim[top(aim)];
	}

	private void together() {
		if (over == NONE && all() >= TOGETHER) over = ALL;
	}

	/** What it did with Baritone's noise on the yaw, or what it did without any. Both at once isn't a thing. */
	private double all() {
		return Math.max(exact(), shaky());
	}

	private double exact() {
		double a = 0, on = 0;
		for (int i = 0; i < aim.length; i++) if (i % COLS < OFF.length) a = Math.max(a, aim[i]);
		for (int i = 0; i < path.length; i++) if (i % ON.length < ON.length - 1) on = Math.max(on, path[i]);
		return a + on;
	}

	private double shaky() {
		double a = 0, near = 0;
		for (int i = 0; i < aim.length; i++) if (i % COLS >= OFF.length && i % COLS <= ROUGH) a = Math.max(a, aim[i]);
		for (int i = ON.length - 1; i < path.length; i += ON.length) near = Math.max(near, path[i]);
		return a + near + wobble;
	}

	/** The scores it had when it was caught. */
	private final double[] aimThen = new double[aim.length], pathThen = new double[path.length];
	private double ownThen, anyThen, edgeThen;

	/** Caught doing this, and held from now on. */
	public void caught(int sign) {
		caught = sign;
		System.arraycopy(aim, 0, aimThen, 0, aim.length);
		System.arraycopy(path, 0, pathThen, 0, path.length);
		ownThen = own;
		anyThen = any;
		edgeThen = side.edge;
	}

	/** The sign it's held for, or {@link #NONE}. */
	public int caught() {
		return caught;
	}

	/**
	 * It isn't held anymore. Whatever it did meanwhile (being put back all the time looks odd for anyone), a good part of what
	 * got it caught is back now. So a bot that goes on is caught again in a moment, and a person takes it down by playing.
	 */
	public void letGo() {
		if (caught == NONE) return;
		caught = over = NONE;
		for (int i = 0; i < aim.length; i++) aim[i] = LEFT * Math.max(aim[i], aimThen[i]);
		for (int i = 0; i < path.length; i++) path[i] = LEFT * Math.max(path[i], pathThen[i]);
		own = LEFT * Math.max(own, ownThen);
		any = LEFT * Math.max(any, anyThen);
		side.edge = Math.max(side.edge, edgeThen);
		wobble = Math.max(own, any);
	}

	// ---- maths

	static double wrap(double a) {
		a %= 360;
		return a >= 180 ? a - 360 : a < -180 ? a + 360 : a;
	}

	static double yawTo(double dx, double dz) {
		return Math.toDegrees(Math.atan2(-dx, dz));
	}

	/** A quarter of a degree, or a few of them. */
	private static boolean quarter(double a) {
		return Math.abs(a * 4 - Math.rint(a * 4)) < 4.0E-3;
	}

	/** A 20th of a block. */
	private static boolean round20(double a) {
		return Math.abs(a * 20 - Math.rint(a * 20)) < 2.0E-3;
	}
}
