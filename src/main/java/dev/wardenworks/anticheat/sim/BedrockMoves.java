package dev.wardenworks.anticheat.sim;

import org.jetbrains.annotations.Nullable;

/**
 * How far a player (or an animal it rides) can get in a tick, going by how it moved the tick before.
 * <p>
 * Made for Bedrock: that moves almost like Java, but not to the last digit, and Geyser moves the player a little too.
 * Java players on another version and anyone we lost track of for a moment get checked with it too. It doesn't predict
 * the exact spot. It works out the most a real client could have done, adds up what's past that, and says so once it's
 * too much. Knows nothing about the server: what's around the player comes in with every step.
 */
public final class BedrockMoves {
	/** One step, and what it had to work with. */
	public static final class Step {
		/** Client ticks it took. More than one when Geyser didn't send the ones before. */
		public int ticks = 1;
		public double x, y, z;
		/** Something to stand on where it started, and where it ended. */
		public boolean ground, landed;
		/** Water, ladders, webs, slime...: it doesn't have to fall there. */
		public boolean odd;
		/** Water or lava: it keeps its speed there, and swims. */
		public boolean fluid;
		/** Something right above its head. */
		public boolean ceiling;
		/** The most and least slippery ground around (0.6 is normal, ice is 0.98). */
		public double slipMax = 0.6, slipMin = 0.6;
		/** The most a sprint adds in a tick on normal ground. */
		public double speed = 0.13;
		public double jump = 0.42, climb = 0.6;
		/** What a jump adds sideways, and how high it has to go to count as one. */
		public double leap = 0.2, hop = 0.3;
		/** How fast what's around it takes it up all by itself (water, ladders, levitation). {@link #NOTHING} without any. */
		public double lift = NOTHING;
		/** Bubbles: they speed it up more and more. */
		public boolean column;
		/** Slime or a bed: it comes back up as fast as it fell. */
		public boolean bounce;
		/** The most a tick adds sideways in the air and in water, and how much of its speed it keeps in water. */
		public double air = AIR, swim = 0.05, drag = 0.91;
		/** Gravity going up, and going down (slow falling only works going down). */
		public double gravity = 0.08, sink = 0.08;
		/** The strongest gravity it may have, for falling too fast. */
		public double pull = 0.08;
		/** How much of its speed is left after a tick, going down and going up (all of it for a boat). */
		public double keep = 0.98, keepUp = 0.98;
		/** Room for going up next to the ground, and whether going past that has to add up first. */
		public double slack = 0.15;
		public boolean gentle;
		/** Only up and down count. */
		public boolean onlyUp;
		/** More room: rounding far out, mobs and players pushing. */
		public double room;
		/** We pushed it (knockback, explosions, launch pads) and it may get these any moment. */
		public java.util.Collection<Push> pushes = java.util.List.of();
		/** Took longer than we count. */
		public boolean gaps;
		/** It got put there and hadn't moved since: for some of those ticks it may have hung there, waiting for the world. */
		public boolean hung;
	}

	public static final double NOTHING = -1000;

	/** One push we sent, and what's left of it. */
	public static final class Push {
		/** Explosions go on top of how fast it was going, and several at once add up. Knockback replaces that. */
		public final boolean adds;
		public double y, side;
		/** Nothing left of it after this time. */
		public long until;
		/** The ping after it, for a client that answers those itself, and the tick that answer came in. */
		public int stamp = -1;
		public long got = -1;
		/** How often its moves needed this one (knockback happens once, one more for good measure). */
		int ups, sides;
		/** What was left before the last step. */
		private double keptY, keptSide;
		private int keptUps, keptSides;

		public Push(double y, double side, boolean adds, long until) {
			this.y = y;
			this.side = side;
			this.adds = adds;
			this.until = until;
			keep();
		}

		void keep() {
			keptY = y;
			keptSide = side;
			keptUps = ups;
			keptSides = sides;
		}

		void undo() {
			y = keptY;
			side = keptSide;
			ups = keptUps;
			sides = keptSides;
		}

		/** All of it went into its moves already. */
		public boolean used() {
			return adds ? y < 0.01 && side < 0.01 : ups >= 2 && sides >= 2;
		}
	}

	/** Everything the pushes on their way could do in one go. NaN set: no knockback among them. */
	private double setY, setSide, addY, addSide;

	private void pushes(Step s) {
		setY = setSide = Double.NaN;
		addY = addSide = 0;
		for (Push p : s.pushes) {
			if (p.used()) continue;
			if (p.adds) {
				addY += Math.max(0, p.y);
				addSide += p.side;
			} else {
				if (p.ups < 2) setY = Double.isNaN(setY) ? p.y : Math.max(setY, p.y);
				if (p.sides < 2) setSide = Double.isNaN(setSide) ? p.side : Math.max(setSide, p.side);
			}
		}
	}

	/** The last step went up on one of the pushes. */
	private boolean lifted;

	/** It went this much farther than it could without a push: that part is used up. */
	private void use(Step s, double y, double side) {
		lifted |= y > 0;
		// they get there in the order we sent them
		for (Push p : s.pushes) {
			if (!p.adds) {
				if (y > 0 && p.ups < 2) {
					p.ups++;
					y = 0;
				}
				if (side > 0 && p.sides < 2) {
					p.sides++;
					side = 0;
				}
				continue;
			}
			double a = Math.min(y, Math.max(0, p.y)), b = Math.min(side, p.side);
			p.y -= a;
			p.side -= b;
			y -= a;
			side -= b;
		}
	}

	/** How much more sideways speed a tick in the air gives. */
	static final double AIR = 0.026;
	/**
	 * What a mob or a player running into it adds sideways in a tick at most (0.05, players do it twice). We may not know
	 * about one of those (it's somewhere else on its screen), so then it goes on with that speed. But only this much in all,
	 * and this much of that comes back in a tick.
	 */
	static final double PUSH = 0.1, PUSHES = 0.15, PUSH_BACK = 0.002;
	/** Past what it can fall by this much, added up: that's a cheat. */
	static final double DOWN_MAX = 0.8;

	/** Room every tick for what this client does a little different, and how much past that adds up to a cheat. */
	private final double upRoom, sideRoom, upMax, sideMax;

	/** For Bedrock. */
	public BedrockMoves() {
		this(0.02, 0.012, 0.3, 0.4);
	}

	public BedrockMoves(double upRoom, double sideRoom, double upMax, double sideMax) {
		this.upRoom = upRoom;
		this.sideRoom = sideRoom;
		this.upMax = upMax;
		this.sideMax = sideMax;
	}

	/** The most it may have been going up (or the least down) last tick, and how much sideways speed it kept from it. */
	private double up, side;
	/** The least that "up" may be. Not the same after a few ticks in one step, or next to ground it may have landed on. */
	private double upLeast;
	private double over, fast, down;
	/** What's left of {@link #PUSHES}. */
	private double unseen = PUSHES;
	/**
	 * The last step was right above the ground and went farther than the air lets it. That's a step on the ground, and the
	 * ground slows it down again. Or it was in the air all along and something bumped into it: then this is the speed it
	 * kept, and how much of a push we didn't see that takes. 0 when only one of them fits.
	 */
	private double other, bumpBy;
	/** Just put somewhere, or a few ticks in one step: we don't know exactly how fast it falls. */
	private boolean fresh = true;
	/** How fast it fell lately, that's what slime gives back, and how many ticks ago that was. */
	private double drop;
	private int dropAge;
	/**
	 * It stood on something in the last step. The game checks that before it goes sideways, so one that just went over an
	 * edge can still jump and push itself off for a tick.
	 */
	private boolean stood;
	/** For the flag: how far past it was. */
	public double by;

	/** The same numbers from before the last step, to work that one out again. */
	private final double[] kept = new double[11];
	private boolean keptFresh, keptStood;

	public void keep(java.util.Collection<Push> pushes) {
		for (Push p : pushes) p.keep();
		kept[0] = up;
		kept[1] = side;
		kept[2] = upLeast;
		kept[3] = over;
		kept[4] = fast;
		kept[5] = down;
		kept[6] = drop;
		kept[7] = dropAge;
		kept[8] = unseen;
		kept[9] = other;
		kept[10] = bumpBy;
		keptFresh = fresh;
		keptStood = stood;
	}

	/** Undoes the step since {@link #keep}. */
	public void undo(java.util.Collection<Push> pushes) {
		for (Push p : pushes) p.undo();
		up = kept[0];
		side = kept[1];
		upLeast = kept[2];
		over = kept[3];
		fast = kept[4];
		down = kept[5];
		drop = kept[6];
		dropAge = (int) kept[7];
		unseen = kept[8];
		other = kept[9];
		bumpBy = kept[10];
		fresh = keptFresh;
		stood = keptStood;
	}

	/** Goes on from where that one is. */
	public void take(BedrockMoves m) {
		up = m.up;
		upLeast = m.upLeast;
		side = m.side;
		over = m.over;
		fast = m.fast;
		down = m.down;
		unseen = m.unseen;
		other = m.other;
		bumpBy = m.bumpBy;
		drop = m.drop;
		dropAge = m.dropAge;
		fresh = m.fresh;
		stood = m.stood;
	}

	/** Put somewhere (a teleport): it starts there with this speed. */
	public void reset(double up, double side) {
		this.up = up;
		upLeast = Math.min(up, 0);
		this.side = side;
		other = bumpBy = 0;
		over = fast = down = 0;
		drop = Math.max(0, -up);
		dropAge = 0;
		fresh = true;
		stood = false;
	}

	/** It moved like this and nobody checked that. */
	public void track(double y, double side) {
		over = Math.max(0, over - 0.02);
		fast = Math.max(0, fast - 0.01);
		double o = over, f = fast;
		reset(y, side * 0.91);
		over = o;
		fast = f;
	}

	/** It stands still. */
	public void rest() {
		up = upLeast = side = down = other = bumpBy = 0;
		over = Math.max(0, over - 0.1);
		fast = Math.max(0, fast - 0.01);
		if (++dropAge > 12) drop = 0;
	}

	/** Forgets what added up, after a setback or something we can't work out. */
	public void forgive() {
		over = fast = down = 0;
	}

	/** How far down it may have been in between, n ticks after its last spot (0 or less). */
	public double dip(int n, double sink) {
		return dip(upLeast, n, sink);
	}

	private static double dip(double v, int n, double sink) {
		double y = 0, low = 0;
		for (int i = 1; i < n; i++) {
			v = (v - (v <= 0 ? sink : 0.08)) * 0.98;
			low = Math.min(low, y += v);
		}
		return low;
	}

	/** How fast it was going up at most (or down at least) in the last tick. */
	public double up() {
		return up;
	}

	/** The last step went up on a push we sent. */
	public boolean lifted() {
		return lifted;
	}

	/** Nothing out of place lately, so this is a good spot to go back to. */
	public boolean clean() {
		return over < 0.05 && fast < 0.05;
	}

	/** Works out a step. Null if a real client could have done it, else what it looks like. */
	public @Nullable String step(Step s) {
		lifted = false;
		pushedOff = near(s);
		pushes(s);
		String a = upAndDown(s), b = s.onlyUp ? null : sideways(s);
		stood = (s.ground || s.landed) && s.y < 0.01;
		fresh = s.ticks > 1;
		int n = Math.max(1, s.ticks);
		if (s.y < 0) {
			drop = Math.max(drop, n > 1 ? -upLeast : -s.y);
			dropAge = 0;
		} else if ((dropAge += n) > 12) drop = 0;
		return a != null ? a : b;
	}

	/** The fastest it can go up at the end of {@link #highest}. */
	private double goes;

	private boolean near(Step s) {
		return s.ground || s.landed || stood;
	}

	/** In the last step it could push itself off something. */
	private boolean pushedOff;

	public boolean pushedOff() {
		return pushedOff;
	}

	/** The farthest up it gets in n ticks after one at this speed, with everything around it that helps. */
	private double highest(double v, int n, Step s) {
		if (s.hung && n > 1) {
			double one = highest(v, 1, s, near(s)), go = goes, all = highest(v, n, s, near(s));
			goes = Math.max(goes, go);
			return Math.max(all, one);
		}
		return highest(v, n, s, near(s));
	}

	private double highest(double v, int n, Step s, boolean near) {
		double sum = 0;
		for (int i = 0; i < n; i++) {
			double was = v;
			v = fall(v, s);
			if (s.column) v = Math.max(v, Math.min(1.9, Math.max(was, 0) + 0.15));
			if (i == 0 && near) v = Math.max(v, s.jump);
			if (i == 0 && s.bounce) v = Math.max(v, drop + 0.1);
			sum += v;
		}
		goes = v;
		if (!near) return sum;
		// a step up goes higher than a jump in one tick, but it's no speed. More ticks: up a whole flight of stairs.
		double more = Math.max(0, s.climb - s.jump);
		return Math.max(sum + more + (n > 1 ? Math.sqrt(s.x * s.x + s.z * s.z) : 0), s.climb);
	}

	private @Nullable String upAndDown(Step s) {
		int n = Math.max(1, s.ticks);
		double before = up, least = upLeast;
		boolean near = near(s);
		up = s.y / n;
		upLeast = n > 1 ? up - 0.08 * n : up;
		// a push in the last of those ticks leaves it going faster than that
		if (n > 1 && !s.pushes.isEmpty()) up = Math.max(up, Math.min(s.y - rise(before, n - 1, s), pushedUp(before, 1, s)));
		if (near || s.odd) {
			double most = highest(before, n, s) + (near ? s.slack : Math.min(0.1, s.slack)), go = goes;
			// (a step up can hide a push, but it flies on with that)
			if (!s.pushes.isEmpty()) go = Math.max(go, pushedUp(Math.max(0, before), 1, s));
			if (s.y > most) {
				double p = pushedUp(Math.max(0, before), n, s) + s.slack;
				if (p > most) {
					use(s, (s.y - most) / n, 0);
					most = p;
				}
			}
			// what it goes on with: never more than all that gives it, and it may have landed or been slowed down
			double rest = near ? 0 : Math.min(0.08, s.gravity);
			// (on slime it went down first, so it came back up farther than that)
			if (n > 1) up = Math.max(up, Math.max(near ? s.jump : rest, Math.min(go, s.bounce ? s.y - dip(least, n, s.sink) : s.y)));
			else up = Math.max(Math.min(up, go + 0.02), rest);
			down = 0;
			if (s.y <= most) {
				over = Math.max(0, over - 0.1);
				return null;
			}
			by = s.y - most;
			if (near && !s.gentle) return "Step";
			over += by;
			if (over <= upMax) return null;
			by = over;
			return near ? "Step" : s.fluid ? "Swim" : "Climb";
		}
		double most = s.hung ? Math.max(rise(before, n, s), rise(before, 1, s)) : rise(before, n, s), room = upRoom * n + s.room;
		if (s.y > most + room) {
			double p = pushedUp(before, n, s) + 0.1;
			if (p > most) {
				use(s, (s.y - most - room) / n, 0);
				most = p;
			}
		}
		double past = s.y - most - room;
		over = past > 0 ? over + past : Math.max(0, over - 0.02);
		if (n == 1 && !s.gaps && s.pushes.isEmpty() && !s.ceiling && !fresh) {
			double fast = (least - s.pull) * 0.98 - 0.15 - s.y;
			down = fast > 0 ? down + fast : Math.max(0, down - 0.1);
			if (down > DOWN_MAX) {
				by = down;
				return "Fast Fall";
			}
		}
		if (over <= upMax) return null;
		by = over;
		return s.y > 0.05 ? "Fly" : s.y > -0.02 ? "Hover" : "Glide";
	}

	/** The highest it could get with the pushes on their way, all at once. */
	private double pushedUp(double before, int n, Step s) {
		double p = addY > 0 ? rise2(before + addY, n, s) : -100;
		return Double.isNaN(setY) ? p : Math.max(p, rise2(setY + addY, n, s));
	}

	/** How far up it goes in n ticks after one at this speed: gravity, then 2% drag, every tick. */
	private static double rise(double v, int n, Step s) {
		double sum = 0;
		for (int i = 0; i < n; i++) {
			v = fall(v, s);
			sum += v;
		}
		return sum;
	}

	/** How fast it goes a tick later, with nothing under it. */
	static double fall(double v, Step s) {
		return Math.max(v <= 0 ? (v - s.sink) * s.keep : (v - s.gravity) * s.keepUp, s.lift);
	}

	/** The same, but the first tick goes at this speed. */
	private static double rise2(double v, int n, Step s) {
		return v + (n > 1 ? rise(v, n - 1, s) : 0);
	}

	private @Nullable String sideways(Step s) {
		int n = Math.max(1, s.ticks);
		double m = Math.sqrt(s.x * s.x + s.z * s.z);
		double room = sideRoom + s.room;
		boolean near = near(s);
		// what a step on the ground adds: a lot on normal ground, little on ice
		double push = near || s.odd && !s.fluid ? s.speed * 0.216 / (s.slipMin * s.slipMin * s.slipMin) : 0;
		boolean jumped = n > 1 || s.y > s.hop || s.ceiling && s.y > 0, known = addSide > 0 || !Double.isNaN(setSide);
		// it's still going too fast for one the ground slowed down: so it was in the air, and got bumped
		if (n == 1 && !known && bumpBy > 0 && bumpBy <= unseen && m > Math.max(loose(side, s), push > 0 ? side + push + (jumped ? s.leap : 0) : 0) + room) {
			unseen -= bumpBy;
			side = other;
			bumpBy = 0;
		}
		double v = side, sum = 0, loose = 0, last = 0;
		for (int i = 0; i < n; i++) {
			// (a jump out of shallow water goes sideways too, and then it's the water that slows it down)
			double air = v + s.air, swim = s.fluid ? v + s.swim + (near && jumped ? s.leap : 0) : 0, g = push > 0 ? v + push + (jumped ? s.leap : 0) : 0;
			loose = Math.max(air, swim);
			last = Math.max(loose, g);
			sum += last;
			// on the ground it loses almost half of it again, in the air only 9%, in water a bit more or less than that
			v = Math.max(Math.max(air * 0.91, swim * s.drag), g * 0.91 * s.slipMax);
		}
		double keeps = s.fluid ? Math.max(0.91, s.drag) : 0.91;
		double most = sum;
		boolean byPush = false;
		if (m > most + room * n && known) {
			double p = Math.max(side, Double.isNaN(setSide) ? 0 : setSide) + addSide + push + s.leap, all = p;
			for (int i = 1; i < n; i++) all += p = p * keeps + push;
			if (all > most) {
				byPush = true;
				use(s, 0, (m - most - room * n) / n);
				most = all;
			}
		}
		double past = m - most - room * n;
		unseen = Math.min(PUSHES, unseen + PUSH_BACK * n);
		// With no ground there a little too much is some push we didn't see, and that goes on like any other speed. (A sheep it
		// ran into took it 0.008 farther in one tick of a jump, and then every tick after that looked 0.15 too far.) Once
		// that's used up it goes on with the most it may have had.
		boolean bumped = past > 0 && push == 0 && !byPush && (n > 1 || past <= PUSH);
		double bump = bumped ? Math.min(Math.min(past, PUSH * n), unseen) : 0;
		unseen -= bump;
		// (it may have turned around in between, so the last of those can be longer than all of them together)
		if (n > 1) {
			side = (Math.min(m + (byPush ? side * (n - 1) : sum - last), byPush ? most : last) + bump) * keeps;
			other = bumpBy = 0;
		} else {
			// (a boat on ice slides on longer than one in the air)
			double ground = 0.91 * Math.max(0.6, s.slipMax), slides = near ? Math.max(keeps, ground) : keeps;
			// only a tick on the ground explains more than that: then the ground slowed it down after
			boolean walks = !byPush && !bumped && m > loose + room;
			// (or something bumped it now, or in one of the ticks right before this one)
			double now = m - loose - room, before = bumpBy > 0 ? Math.max(0, m - loose(other, s) - room) : 1;
			double least = Math.min(now <= PUSH ? now : 1, before <= PUSH ? bumpBy + before : 1);
			boolean both = walks && push > 0 && !known && least <= unseen;
			other = both ? m * slides : 0;
			bumpBy = both ? least : 0;
			side = bumped ? (loose + room + bump) * slides : m * (walks ? ground : slides);
		}
		fast = past > 0 ? fast + past : Math.max(0, fast - 0.01);
		if (fast <= sideMax) return null;
		by = fast;
		return past > 1.5 ? "Teleport" : "Speed";
	}

	/** The farthest it gets in a tick in the air or in water, with this much speed left. */
	private static double loose(double v, Step s) {
		return v + Math.max(s.air, s.fluid ? s.swim : 0);
	}
}
