package dev.wardenworks.anticheat.checks;

/**
 * Refuses a player's hits or clicks for a while after a bad one.
 * <p>
 * The first one in a while costs little (the caller says how much, mostly {@link #SHORT}), so if it was a false flag a
 * real player loses a second of a fight and not the fight. A cheat keeps going: its next one comes within
 * {@link #AGAIN} ticks and costs {@link #FULL}, and so does every one after that.
 */
final class Lock {
	/** In client ticks. */
	static final int FULL = 100, SHORT = 20, AGAIN = 200;

	private long until = Long.MIN_VALUE, last = Long.MIN_VALUE / 2;

	boolean on(long tick) {
		return tick < until;
	}

	/** A bad one at this client tick. {@code first}: how many ticks it costs when there was none lately. */
	void add(long tick, int first) {
		// two flags in one tick are the same thing
		boolean again = tick != last && tick - last <= AGAIN;
		until = Math.max(until, tick + (again ? FULL : first));
		last = tick;
	}
}
