package dev.wardenworks.anticheat.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import org.jetbrains.annotations.Nullable;

/**
 * Who got flagged since the server started, for what and when. Feeds /sus and /anticheat flagged. Only in memory: a
 * restart empties it (every flag is in the daily log anyway). Server thread only.
 */
public final class FlagHistory {
	static final long KEEP_MS = 7L * 24 * 60 * 60 * 1000;
	public static final int PER_PLAYER = 200;

	public static final class Event {
		public long t;
		public String c;
		/** The kind of cheat (Hover, No Slow...), or null if it's just the check. */
		public @Nullable String k;
		public String d;
		/** What it looked like at that moment, in plain words. */
		public Says says = Says.NOTHING;

		Event(long t, String c, String k, String d) {
			this.t = t;
			this.c = c;
			this.k = k;
			this.d = d;
		}

		/** What to show: the kind, or the check. */
		public String kind() {
			return k != null && !k.isEmpty() ? k : c;
		}
	}

	public static final class Entry {
		public String uuid;
		public String name;
		/** Oldest first. */
		public List<Event> events = new ArrayList<>();
		/** What it all looks like in plain words. */
		public Says says = Says.NOTHING;

		public UUID id() {
			return UUID.fromString(uuid);
		}

		public @Nullable Event last(Predicate<Event> filter) {
			for (int i = events.size() - 1; i >= 0; i--) if (filter.test(events.get(i))) return events.get(i);
			return null;
		}

		/** The one Smart was surest about since this time (ms), the newest of those. */
		public @Nullable Event surest(long since, Predicate<Event> filter) {
			Event best = null;
			for (int i = events.size() - 1; i >= 0; i--) {
				Event e = events.get(i);
				if (e.t < since) break;
				if (filter.test(e) && (best == null || e.says.sure() > best.says.sure())) best = e;
			}
			return best;
		}

		/** Flags since this time (ms) that pass the filter, per kind, most first. */
		public LinkedHashMap<String, Integer> counts(long since, Predicate<Event> filter) {
			Map<String, Integer> m = new LinkedHashMap<>();
			for (int i = events.size() - 1; i >= 0; i--) {
				Event e = events.get(i);
				if (e.t < since) break;
				if (filter.test(e)) m.merge(e.kind(), 1, Integer::sum);
			}
			LinkedHashMap<String, Integer> sorted = new LinkedHashMap<>();
			m.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).forEach(e -> sorted.put(e.getKey(), e.getValue()));
			return sorted;
		}
	}

	private static final Map<UUID, Entry> ENTRIES = new LinkedHashMap<>();

	private FlagHistory() {
	}

	public static Collection<Entry> entries() {
		return ENTRIES.values();
	}

	public static @Nullable Entry get(UUID id) {
		return ENTRIES.get(id);
	}

	static void record(UUID id, String name, Check c, String type, String detail) {
		Entry e = ENTRIES.computeIfAbsent(id, k -> {
			Entry n = new Entry();
			n.uuid = k.toString();
			return n;
		});
		e.name = name;
		e.events.add(new Event(System.currentTimeMillis(), c.id, type.equals(c.id) ? null : type, detail.length() > 120 ? detail.substring(0, 117) + "..." : detail));
		if (e.events.size() > PER_PLAYER) e.events.subList(0, e.events.size() - PER_PLAYER).clear();
	}

	/** What Smart says about the flag that was just recorded. */
	static void says(UUID id, Says s) {
		Entry e = ENTRIES.get(id);
		if (e == null || s.empty() || e.events.isEmpty()) return;
		e.says = s;
		e.events.get(e.events.size() - 1).says = s;
	}

	/** Staff had a look and it's fine: forgets someone's flags and everything they add up to. How many there were. */
	public static int clear(AcPlayer ac) {
		Entry e = ENTRIES.remove(ac.uuid());
		for (Check c : Check.values()) ac.setVl(c, 0);
		ac.smart.forget();
		ac.bots.forget();
		return e == null ? 0 : e.events.size();
	}

	/** A fresh start: nobody is in it until they get flagged. */
	static void start() {
		ENTRIES.clear();
	}

	static void tick() {
		if (AntiCheat.serverTicks % 72_000 == 0) prune();
	}

	private static void prune() {
		long old = System.currentTimeMillis() - KEEP_MS;
		ENTRIES.values().removeIf(e -> {
			e.events.removeIf(ev -> ev == null || ev.t < old || ev.c == null);
			return e.events.isEmpty();
		});
	}
}
