package dev.wardenworks.anticheat.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import org.jetbrains.annotations.Nullable;

/**
 * Who got flagged, for what and when. Feeds /anticheat flagged. Kept for a week in
 * logs/wardenworks-anti-cheat/flagged.json so a restart doesn't wipe it. Server thread only.
 */
public final class FlagHistory {
	static final long KEEP_MS = 7L * 24 * 60 * 60 * 1000;
	static final int PER_PLAYER = 200;
	private static final Gson GSON = new GsonBuilder().create();

	public static final class Event {
		public long t;
		public String c;
		/** The kind of cheat (Hover, No Slow...). Older files don't have it. */
		public @Nullable String k;
		public String d;

		Event(long t, String c, String k, String d) {
			this.t = t;
			this.c = c;
			this.k = k;
			this.d = d;
		}

		/** What to show: the kind, or the check for older entries. */
		public String kind() {
			return k != null && !k.isEmpty() ? k : c;
		}
	}

	public static final class Entry {
		public String uuid;
		public String name;
		/** Oldest first. */
		public List<Event> events = new ArrayList<>();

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
	private static @Nullable Path file;
	private static boolean dirty;
	private static long savedTick;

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
		dirty = true;
	}

	static void start(Path serverDir) {
		ENTRIES.clear();
		dirty = false;
		file = serverDir.resolve("logs").resolve("wardenworks-anti-cheat").resolve("flagged.json");
		if (!Files.exists(file)) return;
		try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
			List<Entry> list = GSON.fromJson(r, new TypeToken<List<Entry>>() {}.getType());
			if (list == null) return;
			for (Entry e : list) {
				if (e == null || e.uuid == null || e.events == null) continue;
				ENTRIES.put(e.id(), e);
			}
			prune();
		} catch (Exception ex) {
			AntiCheat.LOG.warn("Couldn't read {}, starting a new one: {}", file, ex.toString());
		}
	}

	static void tick() {
		if (dirty && AntiCheat.serverTicks - savedTick >= 20 * 60) save();
	}

	static void save() {
		savedTick = AntiCheat.serverTicks;
		if (!dirty || file == null) return;
		dirty = false;
		prune();
		try {
			Files.createDirectories(file.getParent());
			Path tmp = file.resolveSibling("flagged.json.tmp");
			try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
				GSON.toJson(new ArrayList<>(ENTRIES.values()), w);
			}
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (Exception ex) {
			AntiCheat.LOG.warn("Couldn't save {}: {}", file, ex.toString());
		}
	}

	private static void prune() {
		long old = System.currentTimeMillis() - KEEP_MS;
		ENTRIES.values().removeIf(e -> {
			e.events.removeIf(ev -> ev == null || ev.t < old || ev.c == null);
			return e.events.isEmpty();
		});
	}
}
