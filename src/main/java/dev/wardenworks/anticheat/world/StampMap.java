package dev.wardenworks.anticheat.world;

import dev.wardenworks.anticheat.net.Lag;
import it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import java.util.function.LongConsumer;

/**
 * Key -> stamp of the newest send there, plus every send in the order it went out. Stamps only grow, so a pong only
 * looks at the front of the line (the sends it confirms), not at every key still waiting.
 */
final class StampMap {
	final Long2IntOpenHashMap map = new Long2IntOpenHashMap();
	private final LongArrayFIFOQueue keys = new LongArrayFIFOQueue();
	private final IntArrayFIFOQueue stamps = new IntArrayFIFOQueue();
	private int limit = 4096;
	/**
	 * Keys another plugin holds back right now, in order, numbered from heldFirst: the closed ones went out by now and
	 * wait for the ping after them, the fresh ones were seen this tick.
	 */
	private final LongArrayFIFOQueue held = new LongArrayFIFOQueue();
	private int heldFirst, heldNext, fresh, closed;

	void put(long k, int stamp) {
		map.put(k, stamp);
		keys.enqueue(k);
		stamps.enqueue(stamp);
		// a client that holds its pongs back: keep the line no longer than what's really waiting
		if (keys.size() > limit) rebuild();
	}

	/** Sent, but held back by another plugin until its next tick: no stamp until {@link #stampClosed}. */
	void hold(long k) {
		map.put(k, heldMark(heldNext++));
		held.enqueue(k);
		fresh++;
	}

	/** What the map has for a held key: never a real stamp, those are 0 and up. */
	private static int heldMark(int number) {
		return Integer.MIN_VALUE | number;
	}

	/** End of a tick, before its ping: what was held in an earlier one went out by now. True if anything was. */
	boolean close() {
		closed = held.size() - fresh;
		fresh = 0;
		return closed > 0;
	}

	/** The ping at the end of that tick has this number: the client has the closed ones once it answers. */
	void stampClosed(int ping) {
		for (; closed > 0; closed--) {
			long k = held.dequeueLong();
			int mark = heldMark(heldFirst++);
			// sent again or taken out since
			if (map.containsKey(k) && map.get(k) == mark) put(k, ping);
		}
	}

	void remove(long k) {
		map.remove(k); // its place in line gets skipped
	}

	boolean containsKey(long k) {
		return map.containsKey(k);
	}

	boolean isEmpty() {
		return map.isEmpty();
	}

	int size() {
		return map.size();
	}

	void clear() {
		map.clear();
		keys.clear();
		stamps.clear();
		held.clear();
		heldFirst = heldNext;
		fresh = closed = 0;
	}

	/** Takes out every key whose newest send the client surely has now, and hands it to out (if not null). */
	void confirmed(Lag lag, LongConsumer out) {
		while (!stamps.isEmpty() && lag.has(stamps.firstInt())) {
			long k = keys.dequeueLong();
			int s = stamps.dequeueInt();
			if (map.containsKey(k) && map.get(k) == s) {
				map.remove(k);
				if (out != null) out.accept(k);
			}
		}
		if (map.isEmpty()) {
			keys.clear();
			stamps.clear();
		}
	}

	private void rebuild() {
		// held ones have no stamp yet and aren't in this line
		long[] ks = map.keySet().longStream().filter(k -> map.get(k) >= 0).toArray();
		int[] order = new int[ks.length];
		for (int i = 0; i < ks.length; i++) order[i] = i;
		int[] st = new int[ks.length];
		for (int i = 0; i < ks.length; i++) st[i] = map.get(ks[i]);
		it.unimi.dsi.fastutil.ints.IntArrays.quickSort(order, (a, b) -> Integer.compare(st[a], st[b]));
		keys.clear();
		stamps.clear();
		for (int i : order) {
			keys.enqueue(ks[i]);
			stamps.enqueue(st[i]);
		}
		limit = Math.max(4096, ks.length * 4);
	}
}
