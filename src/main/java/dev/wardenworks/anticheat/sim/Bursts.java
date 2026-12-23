package dev.wardenworks.anticheat.sim;

/**
 * Which clicks came from one tick, for Java before 1.21.2: that never says when a tick of its game is over.
 * <p>
 * Clicks from one tick get here at the very same moment. From two ticks they're 50 ms apart, with a move or an answer to one
 * of our pings in between. Only when its connection or its game hung do two ticks get here together, and then nothing came
 * for a while before that, so those don't count. A few times can still be bad luck, five in a short time can't. (Worked out
 * with BurstCheck in tools: 119 hours of fast clicking on all kinds of connections never got past 2.)
 */
public final class Bursts {
	/** This far apart (ns) is still the same moment. */
	private static final long SAME = 2_000_000L;
	/** Two answers this close (ns) came right after each other, with no time for a tick in between. */
	private static final long AT_ONCE = 1_500_000L;
	private static final double SURE = 5, NORMAL = 0.1;

	private boolean open, hung, counted;
	private long last;
	private double odd, inside;

	/**
	 * A hit, a click or a new hotbar slot got here at that time. hung: two ticks may have come in at once around then. True
	 * when this is the first one of a tick.
	 */
	public boolean act(long at, boolean hung) {
		boolean first = !open || at - last > SAME;
		if (first) {
			over();
			open = true;
			counted = false;
			this.hung = false;
		}
		this.hung |= hung;
		last = at;
		return first;
	}

	/** It moved or answered a ping: whatever comes now is from another tick. */
	public void over() {
		if (open && !counted && !hung) odd = Math.max(0, odd - NORMAL);
		open = false;
	}

	/** This tick has two things in it that no tick has. True when that was no bad luck. */
	public boolean odd() {
		if (!open || counted || hung) return false;
		counted = true;
		if (++odd < SURE) return false;
		odd = SURE - 1;
		return true;
	}

	/**
	 * It hit a crystal after it answered the ping right before that crystal, and before it answered the one right behind it.
	 * It reads all three in one go, long before its next tick. apart: the time between those two answers (ns). True when that
	 * was no bad luck.
	 */
	public boolean inside(long apart) {
		if (apart > AT_ONCE) {
			inside = Math.max(0, inside - NORMAL);
			return false;
		}
		if (++inside < 3) return false;
		inside = 2;
		return true;
	}
}
