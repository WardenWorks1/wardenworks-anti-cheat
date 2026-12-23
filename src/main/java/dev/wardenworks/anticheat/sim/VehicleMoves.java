package dev.wardenworks.anticheat.sim;

import java.util.Collection;
import org.jetbrains.annotations.Nullable;

/**
 * The most a boat or an animal the player steers can do in a tick. Same idea as {@link BedrockMoves}, with their own
 * numbers. Knows nothing about the server, so it can be tried out without one.
 */
public final class VehicleMoves {
	/** What's around the vehicle on its way from one spot to the next. */
	public static final class Near {
		/** Something solid right under it. */
		public boolean ground;
		public boolean fluid, column, bounce, climb, piston;
		/** Something that can hold it right where it is: a web, honey, a block that's changing, one it's stuck in. */
		public boolean stuck;
		public double slipMax = 0.6, slipMin = 0.6;
		/** How far above where it started the water around it ends. {@link BedrockMoves#NOTHING} without any. */
		public double surface = BedrockMoves.NOTHING;
		/** Mobs, players and boats close enough to push it. */
		public int pushers;

		public void clear() {
			ground = fluid = column = bounce = climb = piston = stuck = false;
			slipMax = slipMin = 0.6;
			surface = BedrockMoves.NOTHING;
			pushers = 0;
		}

		/** Nothing holds it up here. */
		public boolean air() {
			return !(ground || fluid || column || climb || piston || stuck);
		}
	}

	/** What kind of animal it is, in numbers. */
	public static final class Animal {
		/** Its speed attribute with everything that makes it faster, how high it jumps and steps, and what a jump adds sideways. */
		public double speed = 0.25, jump = 0.7, step = 1, leap = 0.4;
		public double gravity = 0.08, sink = 0.08, levitation = BedrockMoves.NOTHING;
		/** In water: how fast it goes up, what a stroke adds and how much speed it keeps. */
		public double lift = 0.45, swim = 0.05, drag = 0.91;
	}

	private final BedrockMoves moves;
	private final BedrockMoves.Step step = new BedrockMoves.Step();
	private final boolean bedrock;
	/** In the air: how fast one that just falls would go by now, and how far above that one this is. */
	private double falls, above, keptFalls, keptAbove;
	/** How far up or down it went a tick in the last step. */
	private double went, keptWent;
	/** For the flag: how far past what it can do it was. */
	public double by;

	public VehicleMoves(boolean bedrock) {
		this.bedrock = bedrock;
		moves = bedrock ? new BedrockMoves(0.015, 0.03, 0.7, 1.5) : new BedrockMoves(0.004, 0.012, 0.3, 0.6);
	}

	public void keep(Collection<BedrockMoves.Push> pushes) {
		moves.keep(pushes);
		keptFalls = falls;
		keptAbove = above;
		keptWent = went;
	}

	/** Undoes the step since {@link #keep}. */
	public void undo(Collection<BedrockMoves.Push> pushes) {
		moves.undo(pushes);
		falls = keptFalls;
		above = keptAbove;
		went = keptWent;
	}

	/** Put somewhere: it starts there with this speed. */
	public void reset(double up, double side) {
		moves.reset(up, side);
		falls = went = up;
		above = 0;
	}

	public void forgive() {
		moves.forgive();
		above = 0;
	}

	public boolean clean() {
		return moves.clean();
	}

	/** How far down it may have been in between, n ticks after its last spot (0 or less). */
	public double dip(int n) {
		return n > 1 ? moves.dip(n, 0.08) : 0;
	}

	@Override
	public String toString() {
		return String.format(java.util.Locale.ROOT, "falls %.4f above %.4f up %.4f", falls, above, moves.up());
	}

	private @Nullable String check(Near a, BedrockMoves.Step s) {
		String type = moves.step(s);
		by = moves.by;
		went = s.y / s.ticks;
		return type != null ? type : hangs(a, s);
	}

	/**
	 * Every tick has a little room, and someone who takes all of it every time falls in slow motion. So this goes along
	 * with the whole fall, from where it left the ground.
	 */
	private @Nullable String hangs(Near a, BedrockMoves.Step s) {
		if (!a.air() || moves.lifted() || moves.pushedOff()) {
			falls = moves.up();
			above = 0;
			return null;
		}
		double v = falls, sum = 0;
		for (int i = 0; i < s.ticks; i++) {
			v = BedrockMoves.fall(v, s);
			sum += v;
		}
		falls = v;
		// a push may still be on its way, and a small one doesn't stand out in a single tick
		double most = BedrockMoves.NOTHING;
		for (BedrockMoves.Push p : s.pushes) if (!p.used()) most = Math.max(most, p.adds ? moves.up() : p.y);
		double now = s.y / s.ticks;
		if (now > v && now <= most + 0.05) {
			falls = now;
			above = 0;
			return null;
		}
		above = Math.max(0, above + s.y - sum);
		if (above <= (bedrock ? 0.6 : 0.2)) return null;
		by = above;
		return s.y > 0.05 ? "Fly" : s.y > -0.02 ? "Hover" : "Glide";
	}

	private BedrockMoves.Step start(Near a, int n, double x, double y, double z, Collection<BedrockMoves.Push> pushes) {
		BedrockMoves.Step s = step;
		s.ticks = n;
		s.x = x;
		s.y = y;
		s.z = z;
		s.odd = a.fluid || a.column || a.bounce || a.climb || a.piston || a.stuck;
		s.fluid = a.fluid;
		s.column = a.column;
		s.bounce = a.bounce;
		s.slipMax = a.slipMax;
		s.slipMin = a.slipMin;
		s.lift = a.stuck ? 0 : BedrockMoves.NOTHING;
		if (a.piston) s.lift = 1.15;
		s.slack = bedrock ? 0.15 : 0.03;
		s.gentle = true;
		// falling too fast gets a vehicle nothing
		s.gaps = true;
		s.pushes = pushes;
		s.room = 0;
		return s;
	}

	/**
	 * A boat speeds up downward by 0.04 a tick and never slows down in the air. It can't jump or step up. Water lifts it
	 * slowly, and when it falls in, it gets put right back on top. Sideways has its own check.
	 */
	public @Nullable String boat(Near a, int n, double x, double y, double z, double gravity, Collection<BedrockMoves.Push> pushes) {
		BedrockMoves.Step s = start(a, n, x, y, z, pushes);
		// (a ladder or a vine does nothing for a boat)
		s.odd = a.fluid || a.column || a.bounce || a.piston || a.stuck;
		boolean splash = a.fluid && went < -0.02;
		s.ground = s.landed = a.ground || splash;
		s.gravity = s.sink = s.pull = gravity;
		// (nobody knows for sure how a Bedrock boat falls, but not slower than this)
		s.keep = bedrock ? 0.98 : 1;
		s.keepUp = 1;
		s.jump = 0;
		// (the game puts its bottom 0.4615 below the surface then)
		s.climb = splash ? a.stuck ? 2.3 - went : Math.max(0, a.surface - (bedrock ? 0.2 : 0.45)) : bedrock && a.ground ? 0.6 : 0;
		if (a.fluid) s.lift = Math.max(s.lift, bedrock ? 0.25 : 0.08);
		s.onlyUp = true;
		return check(a, s);
	}

	/** The fastest that animal gets on average, sideways, for when a single tick says too little. */
	public static double average(Animal k) {
		return (2.3 * Math.max(k.speed, 0.05) + (k.leap > 0 ? 0.35 : 0)) * 1.3 + 0.12;
	}

	/** A horse, camel, pig, strider...: runs, jumps and steps like a player does, only more of it. */
	public @Nullable String animal(Near a, Animal k, int n, double x, double y, double z, Collection<BedrockMoves.Push> pushes) {
		BedrockMoves.Step s = start(a, n, x, y, z, pushes);
		s.ground = s.landed = a.ground;
		s.gravity = k.gravity;
		s.pull = k.gravity;
		s.sink = k.sink;
		s.keep = s.keepUp = 0.98;
		s.jump = k.jump;
		s.climb = k.step;
		s.leap = k.leap;
		s.hop = 0.02;
		s.speed = k.speed;
		s.air = k.speed * 0.1 + 0.006;
		s.swim = k.swim;
		s.drag = k.drag;
		s.lift = Math.max(s.lift, k.levitation);
		if (a.fluid) s.lift = Math.max(s.lift, k.lift);
		if (a.climb) s.lift = Math.max(s.lift, 0.3);
		s.room = 0.06 * Math.min(4, a.pushers);
		s.onlyUp = bedrock;
		return check(a, s);
	}
}
