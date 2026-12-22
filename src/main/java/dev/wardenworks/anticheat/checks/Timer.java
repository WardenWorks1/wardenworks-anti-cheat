package dev.wardenworks.anticheat.checks;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.Check;

/**
 * Timer: a client that runs more ticks than real time allows. Every tick end adds one tick length to the client's
 * clock. If the clock gets ahead of the arrival time, the client is running fast.
 * <p>
 * Lag can't be saved up much: a vanilla client that freezes drops the missed ticks. But when the network stalls,
 * the ticks pile up and arrive together, and that's fine: the client did tick in real time. We tell those apart by
 * pongs: everything after a pong happened after we sent that ping, so the ticks behind it can't have been held for
 * longer than that. A client that stops sending ticks but keeps answering pings has nothing to make up for.
 */
public final class Timer {
	/** How far ahead the client's clock may get before it fails. */
	static final long DRIFT = 150_000_000L;
	/** How much lag can be made up for at most, and always. */
	static final long BANK_STALL = 3_000_000_000L;
	static final long BANK_IDLE = 250_000_000L;
	/** After its game froze, a vanilla client runs up to this many of the missed ticks at once (it answers our pings first). */
	static final int CATCH_UP = 10;
	/**
	 * Ticks after starting where we only learn. The first tick end may come in late (a lag spike while joining),
	 * and every tick after it would then look early. So for a while the clock follows the earliest arrivals.
	 */
	static final int LEARN = 20;
	/** After a fail the clock stays this far ahead, so a client that keeps it up fails again within a few ticks. */
	static final long KEEP = 100_000_000L;
	/** Taken off a clock that's ahead each tick, so someone who stopped isn't held to it forever (half a percent). */
	static final long BLEED = 250_000L;

	private final AcPlayer ac;
	private boolean started;
	private int learn;
	private long clock, lastArrival;
	private long tickNanos = 50_000_000L;
	private int rateStamp = -1;
	private float pendingRate = 20;
	private boolean pendingFrozen;
	/** Ticks since a gap of half a second or more (packets held back, then let go: blink or a lag spike). */
	private int sinceGap = 1000;
	/** It did nothing at all in every tick since that gap. */
	private boolean idleSinceGap;
	/** Ticks in a row it did nothing. */
	private int idleTicks;
	/**
	 * One more tick of room right after a lag spike: when it was stuck and when it wasn't is off by about that much on a
	 * bad connection. Not more than once in 10 seconds, so it's no free ticks for a blink.
	 */
	private static final long SPIKE_ROOM = 50_000_000L;
	private static final int SPIKE_EVERY = 200;
	private long room;
	private int ticks, roomTick = -SPIKE_EVERY;
	/**
	 * When we sent the newest ping it answered, or 0. A pong in the middle of a gap used to count as proof that only the
	 * ticks were held. But a bad connection loses packets one by one, and then a pong can come in all alone in the middle
	 * of a lag spike: that flagged Blink on players who stood still.
	 */
	private long answered;
	/**
	 * Lag past what can be made up for: only ticks it did nothing in may use it. Standing around in a long lag spike gets
	 * a cheat nothing. Never more than the time that really passed.
	 */
	private long spare, spareUntil;
	/** The bank at the last gap: how far behind the clock may be. */
	private long bank = BANK_STALL;
	static final long SPARE_MAX = 30_000_000_000L, SPARE_FOR = 2_000_000_000L;

	public Timer(AcPlayer ac) {
		this.ac = ac;
	}

	/** We sent a new tick rate. The client's tick length is max(50 ms, server tick) unless frozen. */
	public void tickRateSent(float rate, boolean frozen) {
		rateStamp = ac.lag.stamp();
		pendingRate = rate;
		pendingFrozen = frozen;
	}

	public void confirmed(int confirmed) {
		if (rateStamp >= 0 && ac.lag.has(rateStamp)) {
			rateStamp = -1;
			tickNanos = pendingFrozen ? 50_000_000L : Math.max(50_000_000L, (long) (1e9 / Math.max(1, pendingRate)));
			started = false;
		}
	}

	/** It answered the ping we sent at this time. */
	public void answered(long sentNanos) {
		answered = sentNanos;
	}

	/** Undone ticks this far apart are from two connection drops (one is at least {@link #BANK_STALL} long). */
	private static final long DROP_APART = 2_000_000_000L, DROP_AGAIN = 60_000_000_000L;
	private boolean dropped;
	private long droppedAt;

	/** idle: it stayed where it was this tick and didn't dig, hit, use or click anything. */
	public void tickEnd(long arrival, boolean idle) {
		if (!started || rateStamp >= 0 || !ac.on(Check.TIMER)) {
			started = true;
			clock = arrival;
			lastArrival = arrival;
			spare = 0;
			learn = LEARN;
			return;
		}
		long gap = arrival - lastArrival;
		sinceGap = gap > 500_000_000L ? 0 : sinceGap + 1;
		idleSinceGap = idle && (sinceGap == 0 || idleSinceGap);
		idleTicks = idle ? idleTicks + 1 : 0;
		lastArrival = arrival;
		clock += tickNanos;
		ticks++;
		if (sinceGap == 0 && ticks - roomTick >= SPIKE_EVERY) {
			roomTick = ticks;
			room = SPIKE_ROOM;
		} else if (sinceGap >= 20 && room > 0) {
			room = 0;
			clock = Math.min(clock, arrival + DRIFT);
		}
		if (gap > 100_000_000L) {
			long behind = arrival - clock, held = answered == 0 ? behind : Math.min(behind, arrival - answered);
			bank = Math.clamp(answered == 0 ? BANK_STALL : arrival - answered + Math.min(gap, CATCH_UP * tickNanos), BANK_IDLE, BANK_STALL);
			if (behind > bank) {
				clock = arrival - bank;
				spare = Math.min(SPARE_MAX, spare + Math.max(0, held - bank));
				spareUntil = arrival + SPARE_FOR;
			}
		}
		if (spare > 0) {
			if (arrival > spareUntil) {
				spare = 0;
			} else if (idle) {
				long take = Math.min(Math.min(spare, tickNanos), Math.max(0, clock - (arrival - bank)));
				clock -= take;
				spare -= take;
			}
		}
		long ahead = clock - arrival;
		if (learn > 0) {
			learn--;
			if (ahead > 0) clock = arrival;
			return;
		}
		if (ahead > DRIFT + room) {
			boolean burst = gap > 500_000_000L || sinceGap < 20;
			// Standing still and doing nothing for a second, or all through a lag spike: there's nothing in those ticks to
			// gain, and on a bad connection we can't tell well how long it was stuck.
			if (idleTicks >= 20 || burst && idleSinceGap) {
				clock = arrival;
				return;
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
				boolean again = since > DROP_APART && since < DROP_AGAIN;
				if (again ? ac.flag(Check.TIMER, "Blink", 1, "held its packets for seconds, twice in a minute") : !dev.wardenworks.anticheat.core.AntiCheat.config.quiet(Check.TIMER.id))
					ac.movement.timerFailed();
				return;
			}
			// The extra ticks get undone every time. The clock isn't wiped: it stays ahead, so the next extra
			// tick fails too instead of getting another 150 ms for free.
			clock = arrival + KEEP;
			if (ac.flag(Check.TIMER, burst ? "Blink" : "Timer", 1, "ran " + (ahead / 1_000_000L) + " ms ahead" + (burst ? " after holding its packets" : "")))
				ac.movement.timerFailed();
		} else if (ahead > 0) {
			clock -= Math.min(ahead, BLEED);
		}
	}

	/** How far ahead (positive) or behind the client's clock is, in ms. For /anticheat info. */
	public long aheadMs() {
		return started ? (clock - System.nanoTime()) / 1_000_000L : 0;
	}
}
