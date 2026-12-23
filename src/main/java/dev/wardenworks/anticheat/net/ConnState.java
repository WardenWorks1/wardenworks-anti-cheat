package dev.wardenworks.anticheat.net;

import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Per connection, written on the network thread. Arrival times of tick end and pong packets (the main thread
 * reads them in the same order) and the packet counter for the flood check.
 */
public final class ConnState {
	/** For each tick end packet, oldest first: arrival time (System.nanoTime), and how many of our pings it surely handled before it. */
	private final ConcurrentLinkedQueue<long[]> tickEnds = new ConcurrentLinkedQueue<>();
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

	/** Main thread: the arrival time of the tick end being handled now. */
	public long pollTickEnd() {
		long[] t = tickEnds.poll();
		if (t == null) return System.nanoTime();
		handled = (int) t[1];
		return t[0];
	}

	public long pollPong() {
		Long t = pongs.poll();
		return t == null ? System.nanoTime() : t;
	}

	// A client answers a keepalive the moment it reads it. Everything we sent before that waits in line by then, and gets
	// handled before its next ticks. So some ticks after that answer it's done with every ping from before the keepalive.

	/** Ticks until that's sure: a game that froze runs up to 10 of them in one go. */
	private static final int SURE_TICKS = 20;
	/** Keepalives on their way: its id, and how many of our pings went out before it. */
	private final ArrayDeque<long[]> keepAlives = new ArrayDeque<>();
	/** The pings it had in line at an answer and its ticks since then, and the ones it surely handled. */
	private long inLine, sure;
	private int ticksSince;
	/** Main thread: the same as of the last tick end we handled. */
	private int handled;

	/** Main thread: how many of our pings it surely handled before the tick end we're at. */
	public int handled() {
		return handled;
	}

	public void tickEnd(long now) {
		if (inLine > sure && ++ticksSince >= SURE_TICKS) sure = inLine;
		tickEnds.add(new long[] {now, sure});
	}

	public void keepAliveSent(long id, int pings) {
		keepAlives.add(new long[] {id, pings});
		while (keepAlives.size() > 100) keepAlives.poll();
	}

	public void keepAliveAnswered(long id) {
		boolean ours = false;
		for (long[] k : keepAlives) ours |= k[0] == id;
		if (!ours) return;
		long[] k = keepAlives.poll();
		while (k[0] != id) k = keepAlives.poll();
		// (one at a time: the next answer may come before enough ticks did)
		if (inLine > sure || k[1] <= sure) return;
		inLine = k[1];
		ticksSince = 0;
	}
}
