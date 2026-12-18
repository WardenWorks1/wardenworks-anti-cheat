package dev.wardenworks.anticheat.net;

import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Per connection, written on the network thread. Arrival times of tick end and pong packets (the main thread
 * reads them in the same order) and the packet counter for the flood check.
 */
public final class ConnState {
	/** Arrival time (System.nanoTime) of each tick end packet, oldest first. */
	public final ConcurrentLinkedQueue<Long> tickEnds = new ConcurrentLinkedQueue<>();
	public final ConcurrentLinkedQueue<Long> pongs = new ConcurrentLinkedQueue<>();

	private long windowStart;
	private int inWindow;
	public volatile boolean flooding;

	/** Counts a packet. True when this second has had too many. */
	public boolean count(long now, int limit) {
		if (now - windowStart >= 1_000_000_000L) {
			windowStart = now;
			inWindow = 0;
		}
		return ++inWindow > limit;
	}

	public int lastSecond() {
		return inWindow;
	}

	static long poll(ConcurrentLinkedQueue<Long> q) {
		Long t = q.poll();
		return t == null ? System.nanoTime() : t;
	}

	public long pollTickEnd() {
		return poll(tickEnds);
	}

	public long pollPong() {
		return poll(pongs);
	}
}
