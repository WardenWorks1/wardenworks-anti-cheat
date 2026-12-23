package dev.wardenworks.anticheat.sim;

import java.util.function.BooleanSupplier;

/**
 * The clock of a client's game. Every tick that comes in adds one tick length to it, and if it gets ahead of the time they
 * come in, the game runs too fast.
 * <p>
 * Lag can't be saved up much: a vanilla client that freezes drops the missed ticks. But when the network stalls, the ticks
 * pile up and arrive together, and that's fine: the client did tick in real time. We tell those apart by pongs: everything
 * after a pong happened after we sent that ping, so the ticks behind it can't have been held for longer than that. A client
 * that stops sending ticks but keeps answering pings has nothing to make up for.
 * <p>
 * Knows nothing about the server, so it can be tried out without one.
 */
public final class TickClock {
	/** What a tick says. */
	public enum Result {
		FINE,
		/** Its connection was gone for longer than it can make up for: the extra ticks get undone, but that's no flag. */
		DROPPED,
		/** The same thing again within a minute. */
		DROPPED_AGAIN,
		/** It ran more ticks than time went by. */
		FAST,
		/** Still the same pile of ticks as the last one of those: undo it, one flag is enough. */
		MORE
	}

	private static final long MS = 1_000_000L, SECOND = 1000 * MS;
	/** How much lag can always be made up for. */
	private static final long BANK_IDLE = 250 * MS;
	/** After its game froze, a vanilla client runs up to this many of the missed ticks at once (it answers our pings first). */
	private static final int CATCH_UP = 10;
	/** Taken off a clock that's ahead each tick, so someone who stopped isn't held to it forever (half a percent). */
	private static final long BLEED = 250_000L;
	/**
	 * One more tick of room right after a lag spike: when it was stuck and when it wasn't is off by about that much on a
	 * bad connection. Not more than once in 10 seconds, so it's no free ticks for a blink.
	 */
	private static final long SPIKE_ROOM = 50 * MS;
	private static final int SPIKE_EVERY = 200;
	private static final long SPARE_MAX = 30 * SECOND, SPARE_FOR = 2 * SECOND;
	/** Undone ticks this far apart are from two connection drops (one is at least {@link #stall} long). */
	private static final long DROP_APART = 2 * SECOND, DROP_AGAIN = 60 * SECOND;
	/** Ticks past the limit this close together came in with the same pile. */
	private static final long SAME_PILE = 250 * MS;
	/**
	 * A clock that isn't sure has to run ahead for this long before it counts, with no longer break in between than that. Or
	 * by this much in all, and a sixtieth of the time is taken off that again.
	 */
	private static final long LASTS = SECOND, BREAK = 10 * SECOND, FREE = SECOND;

	/** How far ahead the clock may get before it fails, and how much lag can be made up for at most. */
	private final long drift, stall;
	/**
	 * Ticks after starting where we only learn. The first tick may come in late (a lag spike while joining), and every tick
	 * after it would then look early. So for a while the clock follows the earliest arrivals.
	 */
	private final int learnFor;
	/** Its own game tells us about its ticks and answers our pings. Without that a hiccup can look like more ticks than it ran. */
	private final boolean sure;
	/** Its game can't have run a tick before this. */
	private final long joined;

	private long tick = 50 * MS;
	private boolean started;
	private int learn;
	private long learnFrom;
	private long clock, lastArrival;
	/** Ticks since a gap of half a second or more (packets held back, then let go: blink or a lag spike). */
	private int sinceGap = 1000;
	/** It did nothing at all in every tick since that gap. */
	private boolean idleSinceGap;
	/** Ticks in a row it did nothing. */
	private int idleTicks;
	private long room;
	private int ticks, roomTick = -SPIKE_EVERY;
	/**
	 * When we sent the newest ping it answered, or 0. A pong in the middle of a gap used to count as proof that only the
	 * ticks were held. But a bad connection loses packets one by one, and then a pong can come in all alone in the middle
	 * of a lag spike: that flagged Blink on players who stood still.
	 */
	private long answered;
	/** The same as of the last tick: that one ran after we sent it. */
	private long answeredThen;
	/**
	 * Lag past what can be made up for: only ticks it did nothing in may use it. Standing around in a long lag spike gets
	 * a cheat nothing. Never more than the time that really passed.
	 */
	private long spare, spareUntil;
	/** The bank at the last gap: how far behind the clock may be. */
	private long bank;
	private boolean dropped;
	private long droppedAt, flaggedAt;
	/** Since when it keeps running ahead, the last time it did, and by how much in all lately. */
	private long aheadFrom, aheadAt, extra;

	/** For the flag: how far ahead it was, and if that came right after a gap. */
	private long ahead;
	private boolean burst;

	/**
	 * drift: how far ahead it may get. stall: how much lag it can make up for at most. learnFor: how many ticks it only
	 * learns. sure: see {@link #sure}. joined: when it got into the game (all times in ns, System.nanoTime).
	 */
	public TickClock(long drift, long stall, int learnFor, boolean sure, long joined) {
		this.drift = drift;
		this.stall = bank = stall;
		this.learnFor = learnFor;
		this.sure = sure;
		this.joined = joined;
	}

	/** Starts over with the next tick, with this length for a tick. */
	public void restart(long tick) {
		this.tick = tick;
		started = false;
	}

	/** Nobody checks it right now: starts over with the next tick. */
	public void restart() {
		started = false;
	}

	/** It answered the ping we sent at this time. */
	public void answered(long sent) {
		answered = sent;
	}

	/** How far ahead it was at the last tick (ns). */
	public long failedBy() {
		return ahead;
	}

	/** Its extra ticks came in right after a gap: it held them back. */
	public boolean afterGap() {
		return burst;
	}

	/**
	 * One of its ticks came in. idle: it stayed where it was this tick and didn't dig, hit, use or click anything. others:
	 * is the connection of other players bad right now too? Then it's the server's, and all of that lag is real.
	 */
	public Result tick(long arrival, boolean idle, BooleanSupplier others) {
		ticks++;
		long then = answeredThen;
		answeredThen = answered;
		if (!started) {
			started = true;
			clock = lastArrival = learnFrom = arrival;
			spare = 0;
			learn = learnFor;
			return Result.FINE;
		}
		long gap = arrival - lastArrival;
		sinceGap = gap > SECOND / 2 ? 0 : sinceGap + 1;
		idleSinceGap = idle && (sinceGap == 0 || idleSinceGap);
		idleTicks = idle ? idleTicks + 1 : 0;
		lastArrival = arrival;
		clock += tick;
		if (sinceGap == 0 && ticks - roomTick >= SPIKE_EVERY) {
			roomTick = ticks;
			room = SPIKE_ROOM;
		} else if (sinceGap >= 20 && room > 0) {
			room = 0;
			clock = Math.min(clock, arrival + drift);
		}
		if (gap > 100 * MS) {
			long behind = arrival - clock, held = answered == 0 ? behind : Math.min(behind, arrival - answered);
			long most = behind > stall && others.getAsBoolean() ? SPARE_MAX : stall;
			// How long its game froze: not just since the last tick got here (that one may have been stuck on the way), but
			// since the last ping it had answered by then.
			bank = answered == 0 ? most : Math.clamp(arrival - answered + Math.min(arrival - then, CATCH_UP * tick), BANK_IDLE, most);
			if (behind > bank) {
				clock = arrival - bank;
				spare = Math.min(SPARE_MAX, spare + Math.max(0, held - bank));
				spareUntil = arrival + SPARE_FOR;
			}
		}
		// Nothing says how much of that lag was real, so what it doesn't make up for soon is gone. (Going by the time, not
		// by the ticks: they may all come in at once.)
		if (!sure && arrival - clock > 100 * MS) clock += (arrival - clock) / 200 * Math.min(gap, tick) / tick;
		if (spare > 0) {
			if (arrival > spareUntil) {
				spare = 0;
			} else if (idle) {
				long take = Math.min(Math.min(spare, tick), Math.max(0, clock - (arrival - bank)));
				clock -= take;
				spare -= take;
			}
		}
		ahead = clock - arrival;
		if (learn > 0) {
			if (ahead > 0) clock = arrival;
			if (--learn == 0 && stuckSinceJoin(arrival)) {
				learn = learnFor;
				learnFrom = arrival;
			}
			return Result.FINE;
		}
		if (ahead <= drift + room) {
			if (ahead > 0) clock -= Math.min(ahead, BLEED);
			return Result.FINE;
		}
		burst = gap > SECOND / 2 || sinceGap < 20;
		// Standing still and doing nothing for a second, or all through a lag spike: there's nothing in those ticks to
		// gain, and on a bad connection we can't tell well how long it was stuck.
		if (idleTicks >= 20 || burst && idleSinceGap) {
			clock = arrival;
			return Result.FINE;
		}
		// Stuck for longer than what can be made up for, and its answers to our pings were stuck just as long: the
		// connection dropped for seconds and now lets it all go at once. The extra ticks are undone, so holding
		// packets back that long gets a cheat nothing, but once is no flag. Again within a minute is, once per drop.
		if (spare > 0) {
			spare = Math.max(0, spare - ahead);
			clock = arrival;
			long since = dropped ? arrival - droppedAt : Long.MAX_VALUE;
			dropped = true;
			droppedAt = arrival;
			return sure && since > DROP_APART && since < DROP_AGAIN && !others.getAsBoolean() ? Result.DROPPED_AGAIN : Result.DROPPED;
		}
		// The extra ticks get undone every time. The clock isn't wiped: it stays ahead, so the next extra tick fails too
		// instead of getting all that room for free again.
		clock = arrival + drift - tick;
		if (!sure) {
			extra = Math.max(0, extra - (arrival - aheadAt) / 60) + ahead - drift + tick;
			if (aheadAt == 0 || arrival - aheadAt > BREAK) aheadFrom = arrival;
			aheadAt = arrival;
			// once can be anything, as long as it isn't much
			if (arrival - aheadFrom < LASTS && extra < FREE || others.getAsBoolean()) return Result.FINE;
		}
		boolean same = flaggedAt != 0 && arrival - flaggedAt < SAME_PILE;
		if (!same) flaggedAt = arrival;
		return same ? Result.MORE : Result.FAST;
	}

	/**
	 * It joined and nothing came in until now, then all of it at once: there was nothing to learn from yet. As long as it can
	 * have run that many ticks since it joined.
	 */
	private boolean stuckSinceJoin(long arrival) {
		long since = arrival - joined;
		return since < 60 * SECOND && ticks * tick <= since && arrival - learnFrom < learnFor * tick * 3 / 4;
	}
}
