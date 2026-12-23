package dev.wardenworks.anticheat.sim;

/**
 * Lag fly: up in the air a cheat holds back the ticks of its game over and over, so it falls in slow motion or hangs there.
 * A bad connection brings those ticks later, all at once. A game that froze loses most of them, but it can't answer our
 * pings while it's frozen, and it doesn't freeze again and again all the way down.
 */
public final class AirClock {
	private static final long TICK = 50_000_000L, SECOND = 1_000_000_000L;
	/** This many round trips in a row without a tick: its game runs, so it's holding those back. */
	private static final int AWAKE = 4;
	/** This time in the air: when it began, how long it took, how many ticks, and how many it waited long for. */
	private long from, time;
	private int ticks, waits;
	/** The two longest waits its game may have been frozen for. */
	private long longest, second;
	/** For how many ticks in a row too much is missing, and since when. */
	private int over;
	private long overFrom;
	/** When its last tick came in. */
	private long last;
	/** The usual time between its ticks on the ground: some phones just run slow. */
	private double pace = TICK;
	/** When we sent the newest ping it answered. */
	private long sent;
	/** Round trips since its last tick, one after the other, and when the last one was back. */
	private int trips;
	private long back;

	/** It answered the ping we sent at that time. */
	public void answered(long sent, long now) {
		this.sent = sent;
		if (sent < back) return;
		trips++;
		back = now;
	}

	/**
	 * One of its ticks came in. air: it's up in the air with nothing to hold on to. answers: it answers our pings itself.
	 * tells: and the ends of its ticks are its own too. Returns how much of its time in the air it left out (ns), or 0 when
	 * that's fine.
	 */
	public long tick(long arrival, boolean air, boolean answers, boolean tells) {
		long gap = last == 0 ? 0 : arrival - last;
		boolean awake = tells && trips >= AWAKE;
		if (!air || gap == 0) {
			seen(arrival);
			if (gap != 0) pace += (Math.min(gap, SECOND / 2) - pace) / 100;
			return 0;
		}
		last = back = arrival;
		trips = 0;
		time = Math.max(time + gap, TICK * ticks);
		ticks++;
		if (gap > 90_000_000L) waits++;
		if (!awake) {
			long wait = gap - TICK;
			second = Math.max(second, Math.min(longest, wait));
			longest = Math.max(longest, wait);
		}
		// Whoever answers our pings can't blame the connection: all its ticks from before an answer came in before that.
		long took = answers ? Math.min(time, sent - from) : time;
		long lost = took - took / 8 - (long) (ticks * (answers ? TICK : Math.max(TICK, Math.min(pace, 2 * TICK)) * 1.3));
		if (lost <= 2 * SECOND || lost - longest - second <= 3 * SECOND / 2 || waits < 2) {
			over = 0;
			return 0;
		}
		if (over++ == 0) overFrom = arrival;
		if (over < 2 || arrival - overFrom < SECOND) return 0;
		seen(arrival);
		return lost;
	}

	/** How long it has been answering our pings without a tick of its game (ns), or 0 when that's fine. */
	public long silence() {
		long quiet = sent - last;
		return last == 0 || trips < AWAKE || quiet < 3 * SECOND ? 0 : quiet;
	}

	/** That silence got dealt with: counts from here. */
	public void heard() {
		seen(sent);
	}

	/** A tick that says nothing: on the ground, or nobody checks it. */
	public void seen(long arrival) {
		last = from = back = arrival;
		trips = 0;
		landed();
	}

	/** On the ground, or put back. */
	public void landed() {
		time = longest = second = 0;
		ticks = waits = over = 0;
	}
}
