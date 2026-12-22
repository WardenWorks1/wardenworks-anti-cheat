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
 * Who got flagged since the server started, for what and when. Feeds /anticheat flagged. Only in memory: a restart
 * empties it (every flag is in the daily log anyway). Server thread only.
 */
public final class FlagHistory {
	static final long KEEP_MS = 7L * 24 * 60 * 60 * 1000;
	static final int PER_PLAYER = 200;

	public static final class Event {
		public long t;
		public String c;
		/** The kind of cheat (Hover, No Slow...), or null if it's just the check. */
		public @Nullable String k;
		public String d;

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
		/** What it all looks like in plain words, "" if there's nothing to say. */
		public String looks = "";

		public UUID id() {
			return UUID.fromString(uuid);
		}

		public @Nullable Event last(Predicate<String> check) {
			for (int i = events.size() - 1; i >= 0; i--) if (check.test(events.get(i).c)) return events.get(i);
			return null;
		}

		/** Flags since this time (ms) that pass the filter, per check, most first. */
		public LinkedHashMap<String, Integer> counts(long since, Predicate<String> check) {
			Map<String, Integer> m = new LinkedHashMap<>();
			for (int i = events.size() - 1; i >= 0; i--) {
				Event e = events.get(i);
				if (e.t < since) break;
				if (check.test(e.c)) m.merge(e.kind(), 1, Integer::sum);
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

	static void looks(UUID id, String text) {
		Entry e = ENTRIES.get(id);
		if (e != null && !text.isEmpty()) e.looks = text;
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
