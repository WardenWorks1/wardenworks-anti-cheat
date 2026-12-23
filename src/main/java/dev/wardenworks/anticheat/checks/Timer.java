package dev.wardenworks.anticheat.checks;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Check;
import dev.wardenworks.anticheat.sim.TickClock;

/**
 * Timer: a client that runs more ticks than real time allows, or holds its packets back and lets them go all at once. The
 * clock is in {@link TickClock}. For everyone whose own game tells us when a tick is over and answers our pings: Java on our
 * version, and on others from 1.21.2 on. The rest have their own (see Bedrock.timer).
 */
public final class Timer {
	private final AcPlayer ac;
	/** It may get 150 ms ahead, and make up for 3 seconds of lag at most. The first second it only learns. */
	private final TickClock clock = new TickClock(150_000_000L, 3_000_000_000L, 20, true, System.nanoTime());
	private int rateStamp = -1;
	private float pendingRate = 20;
	private boolean pendingFrozen;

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
			clock.restart(pendingFrozen ? 50_000_000L : Math.max(50_000_000L, (long) (1e9 / Math.max(1, pendingRate))));
		}
	}

	/** It answered the ping we sent at this time. */
	public void answered(long sentNanos) {
		clock.answered(sentNanos);
	}

	/** idle: it stayed where it was this tick and didn't dig, hit, use or click anything. */
	public void tickEnd(long arrival, boolean idle) {
		if (rateStamp >= 0 || !AntiCheat.config.enabled || !AntiCheat.config.on(Check.TIMER.id) || !ac.counts(Check.TIMER, "Timer")) clock.restart();
		boolean undo = switch (clock.tick(arrival, idle, () -> AntiCheat.othersGone(ac))) {
			case FINE -> false;
			case DROPPED, MORE -> !AntiCheat.config.quiet(Check.TIMER.id);
			case DROPPED_AGAIN -> ac.flag(Check.TIMER, "Blink", 1, "held its packets for seconds, twice in a minute");
			case FAST -> ac.flag(Check.TIMER, clock.afterGap() ? "Blink" : "Timer", 1, "ran " + clock.failedBy() / 1_000_000L + " ms ahead" + (clock.afterGap() ? " after holding its packets" : ""));
		};
		if (!undo) return;
		if (ac.bed != null) ac.bed.timerFailed();
		else ac.movement.timerFailed();
	}
}
