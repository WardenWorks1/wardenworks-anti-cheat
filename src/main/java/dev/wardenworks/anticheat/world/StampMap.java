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

	void put(long k, int stamp) {
		map.put(k, stamp);
		keys.enqueue(k);
		stamps.enqueue(stamp);
		// a client that holds its pongs back: keep the line no longer than what's really waiting
		if (keys.size() > limit) rebuild();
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
		long[] ks = map.keySet().toLongArray();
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
