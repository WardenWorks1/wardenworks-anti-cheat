package dev.wardenworks.anticheat.selftest;

import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Flags;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
//#if MC >= 1.21.11
import net.minecraft.world.level.gamerules.GameRules;
//#else
import net.minecraft.world.level.GameRules;
//#endif
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs every scenario at once, each in its own patch of a flat world, with bots that send real packets through the
 * real network code. Writes run-selftest/selftest-report.txt, then stops the server.
 * <p>
 * {@code ./gradlew --no-daemon runSelftest -Ponly=walk,x_fly} runs only scenarios whose names start with those.
 */
public class SelfTest {
	static final Logger LOG = LoggerFactory.getLogger("Anti-Cheat self test");
	static final Map<UUID, Bot> bots = new ConcurrentHashMap<>();
	private static final List<Run> runs = new ArrayList<>();
	private static int ticks;
	private static int finishAt = -1;
	private static long startedAt;

	/** Called by the plugin when it starts with -Dwardenworks.selftest=true: runs after the anti-cheat at the end of each tick. */
	public static void init() {
		dev.wardenworks.anticheat.platform.Impl.afterTick = SelfTest::tick;
	}

	private static void start(MinecraftServer server) {
		startedAt = System.currentTimeMillis();
		// no kicks from punish commands, so every bot plays to the end
		AntiCheat.config.punish = new ArrayList<>();
		dev.wardenworks.anticheat.sim.Movement.testNotes = true;
		Flags.testHook = (ac, text) -> {
			Bot b = bots.get(ac.uuid());
			if (b != null) b.flagged(text, ac.clientTicks);
		};
		dev.wardenworks.anticheat.world.ClientWorld.espTest = id -> {
			Bot b = bots.get(id);
			return b == null || b.esp == null ? null : new Object[] {b.esp.covered, null};
		};
		ServerLevel level = server.overworld();
		GameRules g = level.getGameRules();
		//#if MC >= 1.21.11
		g.set(GameRules.SPAWN_MOBS, false, level);
		g.set(GameRules.ADVANCE_WEATHER, false, level);
		// 190 players in one world: the locator bar updates every pair on every move, which Paper makes slow enough to
		// lag the whole test
		g.set(GameRules.LOCATOR_BAR, false, level);
		//#else
		g.getRule(GameRules.RULE_DOMOBSPAWNING).set(false, level);
		g.getRule(GameRules.RULE_WEATHER_CYCLE).set(false, level);
		//#if MC >= 1.21.6
		g.getRule(GameRules.RULE_LOCATOR_BAR).set(false, level);
		//#endif
		//#endif
		//#if MC >= 26.1
		var weather = level.getWeatherData();
		weather.setClearWeatherTime(20 * 60 * 10);
		weather.setRainTime(0);
		weather.setThunderTime(0);
		weather.setRaining(false);
		weather.setThundering(false);
		//#else
		level.setWeatherParameters(20 * 60 * 10, 0, false, false);
		//#endif

		if (RealServer.port() != null) {
			RealServer.start(server);
			return;
		}
		String only = System.getProperty("wardenworks.selftest.only", "").trim();
		List<Scenario> list = new ArrayList<>();
		for (Scenario sc : Scenarios.all()) {
			if (only.isEmpty()) {
				// the load test only runs when asked for
				if (!sc.name().equals("load")) list.add(sc);
				continue;
			}
			for (String o : only.split(",")) {
				if (!o.isBlank() && sc.name().startsWith(o.trim())) {
					list.add(sc);
					break;
				}
			}
		}
		// the flat world's ground (bedrock, dirt, dirt, grass); each patch rebuilds it, whatever older runs left
		int ground = level.getMinY() + 4;
		int i = 0;
		for (Scenario sc : list) {
			Run r = new Run(sc, i, server, level, new BlockPos(i * 48, ground, 0));
			i++;
			waiting.add(r);
		}
		LOG.info("[selftest] {} scenarios", waiting.size());
		if (waiting.isEmpty()) server.halt(false);
	}

	/** Scenarios that haven't started yet, in order. */
	private static final java.util.ArrayDeque<Run> waiting = new java.util.ArrayDeque<>();
	private static int calm;

	/**
	 * Starts the next few scenarios. All 230 in one tick froze the server for 5 seconds, right as every bot joined, and
	 * that made a handful of them fail for nothing. So: once the server runs smoothly, about half a tick's worth at a time.
	 */
	private static void startSome(long gap) {
		if (waiting.isEmpty()) return;
		calm = gap < 70_000_000L ? calm + 1 : 0;
		if (runs.isEmpty() && calm < 20 && tickCount < 200) return;
		if (calm < 2 && tickCount % 10 != 0) return;
		long t0 = System.nanoTime();
		while (!waiting.isEmpty() && System.nanoTime() - t0 < 25_000_000L) {
			Run r = waiting.poll();
			runs.add(r);
			try {
				r.clear();
				r.sc.setup().accept(r);
			} catch (Throwable t) {
				LOG.error("[selftest] setting up {} failed", r.sc.name(), t);
				r.setupError = t.toString();
			}
		}
		if (waiting.isEmpty()) LOG.info("[selftest] all {} scenarios running after {} ticks", runs.size(), tickCount);
	}

	private static boolean started;

	/** Paper's chunk system (moonrise) sends chunks without batch packets. */
	static final boolean PAPER_CHUNKS = exists("ca.spottedleaf.moonrise.patches.chunk_system.player.RegionizedPlayerChunkLoader");

	private static boolean exists(String cls) {
		try {
			Class.forName(cls, false, SelfTest.class.getClassLoader());
			return true;
		} catch (ClassNotFoundException e) {
			return false;
		}
	}

	private static long lastTickAt, tickGaps, slowTicks, maxGap, tickCount;

	private static void tick(MinecraftServer server) {
		long nowNs = System.nanoTime(), gap = 0;
		if (lastTickAt != 0) {
			gap = nowNs - lastTickAt;
			tickGaps += gap;
			tickCount++;
			maxGap = Math.max(maxGap, gap);
			if (gap > 60_000_000L) slowTicks++;
		}
		lastTickAt = nowNs;
		// set up on the first tick, once every mod (the anti-cheat too) has finished starting
		if (!started) {
			started = true;
			start(server);
			return;
		}
		if (RealServer.port() != null) {
			RealServer.tick();
			return;
		}
		if (finishAt == -2) return;
		startSome(gap);
		if (runs.isEmpty()) return;
		ticks++;
		boolean allDone = waiting.isEmpty();
		for (Run r : runs) {
			if (r.done) continue;
			allDone = false;
			r.tick++;
			long now = System.nanoTime();
			for (Bot b : r.bots) {
				try {
					b.antiEspTick();
					b.runDueTicks(now);
				} catch (Throwable e) {
					b.notes.add("error: bot crashed: " + e);
					LOG.error("[selftest] bot {} crashed", b.name, e);
					b.left = true;
				}
			}
			if (r.tick >= r.sc.ticks() + 60) {
				r.done = true;
				for (Bot b : r.bots) b.leave();
			}
		}
		// a hard stop in case something hangs
		if (ticks > 20 * 180 + Load.TICKS) allDone = true;
		if (allDone && finishAt < 0) finishAt = ticks + 20;
		if (finishAt >= 0 && ticks >= finishAt) {
			finishAt = -2;
			Flags.testHook = null;
			report(server);
			server.halt(false);
		}
	}

	private static void report(MinecraftServer server) {
		StringBuilder out = new StringBuilder();
		StringBuilder details = new StringBuilder();
		int pass = 0, fail = 0;
		for (Run r : runs) {
			List<String> problems = new ArrayList<>();
			if (r.setupError != null) problems.add("setup failed: " + r.setupError);
			for (var c : r.checks) {
				try {
					String p = c.get();
					if (p != null) problems.add(p);
				} catch (Throwable t) {
					problems.add("end check crashed: " + t);
				}
			}
			for (Bot b : r.bots) {
				if (b.expect == null) {
					if (!b.flags.isEmpty()) problems.add(b.name + " (legit) got flagged " + b.flags.size() + " times");
					if (b.kicked) problems.add(b.name + " (legit) got kicked: " + b.kickReason);
				} else if (b.expect.isEmpty()) {
					// a cheat that gets nothing on a vanilla server: flags or not, only the end checks count
				} else {
					boolean caught = false;
					for (String c : b.expect.split("\\|")) caught |= b.flaggedWith(c);
					if (!caught) problems.add(b.name + " cheated (" + b.expect + ") and wasn't caught");
					if (!Double.isNaN(b.maxRise) && b.rose > b.maxRise) {
						problems.add(String.format(Locale.ROOT, "%s got away with it: the server let it get %.1f blocks up", b.name, b.rose));
					}
				}
				if (!b.loaded && !b.dead && b.ticks == 0) problems.add(b.name + " never loaded in (got " + b.received + " packets, position " + b.gotPosition + ", batches " + b.batches + ", kicked " + b.kicked + ", left " + b.left + ")");
				synchronized (b.notes) {
					for (String n : b.notes) if (n.startsWith("error")) problems.add(b.name + ": " + n);
				}
			}
			boolean ok = problems.isEmpty();
			if (ok) pass++;
			else fail++;
			out.append(String.format(Locale.ROOT, "%s  %s%n", ok ? "PASS" : "FAIL", r.sc.name()));
			for (String p : problems) out.append("        ").append(p).append('\n');
			details.append("== ").append(r.sc.name()).append(ok ? " (pass)" : " (FAIL)").append('\n');
			for (Bot b : r.bots) {
				details.append(String.format(Locale.ROOT, "  %s %s, ping %d+%d, %d ticks, %d teleports, rose %.1f, went %.1f away, %s%s%n", b.name,
						b.expect == null ? "legit" : "cheats (" + b.expect + ")", b.pingMs, b.jitterMs, b.ticks, b.teleports, b.rose, b.farthest,
						b.acStats, b.kicked ? ", kicked: " + b.kickReason : ""));
				synchronized (b.flags) {
					int n = 0;
					for (String f : b.flags) {
						if (n++ >= 15) {
							details.append("    ... ").append(b.flags.size() - 15).append(" more\n");
							break;
						}
						details.append("    ").append(f).append('\n');
					}
				}
				synchronized (b.notes) {
					int n = 0;
					for (String s : b.notes) {
						if (n++ >= 30) break;
						details.append("    note: ").append(s).append('\n');
					}
				}
			}
		}
		String head = String.format(Locale.ROOT, "Anti-Cheat self test: %d passed, %d failed (%d s)%nserver ticks: %d, %.1f ms apart on average, longest %d ms, %d over 60 ms%n%n", pass, fail,
				(System.currentTimeMillis() - startedAt) / 1000, tickCount, tickCount == 0 ? 0 : tickGaps / 1e6 / tickCount, maxGap / 1_000_000, slowTicks);
		String text = head + out + "\n" + details;
		try {
			Path file = server.getServerDirectory().resolve("selftest-report.txt");
			Files.writeString(file, text, StandardCharsets.UTF_8);
		} catch (Exception e) {
			LOG.error("[selftest] couldn't write the report", e);
		}
		LOG.info("[selftest] {}", head.trim());
		for (String line : out.toString().split("\n")) if (line.startsWith("FAIL")) LOG.info("[selftest] {}", line);
	}
}
