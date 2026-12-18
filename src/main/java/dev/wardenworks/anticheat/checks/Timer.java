package dev.wardenworks.anticheat.checks;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.Check;

/**
 * Timer: a client that runs more ticks than real time allows. Every tick end adds one tick length to the client's
 * clock. If the clock gets ahead of the arrival time, the client is running fast.
 * <p>
 * Lag can't be saved up much: a vanilla client that freezes drops the missed ticks. But when the network stalls,
 * the ticks pile up and arrive together, and that's fine: the client did tick in real time. We tell those apart by
 * pongs: a stalled network holds them back too, a client that just stops sending ticks keeps answering them.
 */
public final class Timer {
	/** How far ahead the client's clock may get before it fails. */
	static final long DRIFT = 150_000_000L;
	/** How much lag can be made up for when everything stalled (network), and when only ticks stopped. */
	static final long BANK_STALL = 3_000_000_000L;
	static final long BANK_IDLE = 250_000_000L;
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
	/**
	 * A pong has to come well inside a gap in the ticks to show the client kept answering while it held its ticks.
	 * When the network stalls, the packets sent just before it still come in right after the last tick, and the ones
	 * just before the stall ends come in with the pile: those say nothing.
	 */
	static final long GAP_EDGE = 150_000_000L;
	/** The first pong that came in more than GAP_EDGE after the last tick end, or 0. */
	private long midPong;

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

	public void pongArrived(long nanos) {
		if (midPong == 0 && nanos > lastArrival + GAP_EDGE) midPong = nanos;
	}

	public void tickEnd(long arrival) {
		if (!started || rateStamp >= 0 || !ac.on(Check.TIMER)) {
			started = true;
			clock = arrival;
			lastArrival = arrival;
			midPong = 0;
			learn = LEARN;
			return;
		}
		long gap = arrival - lastArrival;
		sinceGap = gap > 500_000_000L ? 0 : sinceGap + 1;
		boolean pongDuringGap = midPong != 0 && midPong < arrival - GAP_EDGE;
		midPong = 0;
		lastArrival = arrival;
		clock += tickNanos;
		if (gap > 100_000_000L) clock = Math.max(clock, arrival - (pongDuringGap ? BANK_IDLE : BANK_STALL));
		long ahead = clock - arrival;
		if (learn > 0) {
			learn--;
			if (ahead > 0) clock = arrival;
			return;
		}
		if (ahead > DRIFT) {
			// The extra ticks get undone every time. The clock isn't wiped: it stays ahead, so the next extra
			// tick fails too instead of getting another 150 ms for free.
			clock = arrival + KEEP;
			boolean burst = gap > 500_000_000L || sinceGap < 20;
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
