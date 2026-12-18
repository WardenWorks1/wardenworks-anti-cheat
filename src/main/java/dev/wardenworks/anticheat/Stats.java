package dev.wardenworks.anticheat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.wardenworks.anticheat.core.AntiCheat;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.server.MinecraftServer;

/**
 * Anonymous usage stats, so WardenWorks can count how many servers use the anti-cheat.
 * Shortly after the server starts and then every 30 minutes, this sends a random server id (made once and kept in
 * the config), this mod's version, the Minecraft version and the number of players online. Nothing else: no IP
 * addresses, player names or chat. Runs on its own thread and never affects the game; "stats": false turns it off.
 */
public final class Stats {
	/** Where stats go: the WardenWorks stats receiver (the Discord bot). */
	public static final String ADDRESS = "http://fi13.bot-hosting.cloud:26025";

	static final String MOD_ID = "wardenworks_anticheat";
	private static final long FIRST_DELAY_SECONDS = 10;
	private static final long EVERY_SECONDS = 30 * 60;

	private static ScheduledExecutorService timer;
	private static HttpClient client;
	private static boolean failing;

	private Stats() {
	}

	public static synchronized void start(MinecraftServer server) {
		stop();
		String override = System.getProperty("wardenworks.stats.url");
		// The self test never sends anything, unless it's told where to.
		if (Boolean.getBoolean("wardenworks.selftest") && override == null) return;
		if (AntiCheat.config.stats && url() != null) {
			AntiCheat.LOG.info("Sending anonymous usage stats (server count only). Turn off with \"stats\": false in the config.");
		}
		timer = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "WardenWorks Anti-Cheat stats");
			t.setDaemon(true);
			return t;
		});
		timer.scheduleAtFixedRate(() -> ping(server), FIRST_DELAY_SECONDS, EVERY_SECONDS, TimeUnit.SECONDS);
	}

	public static synchronized void stop() {
		if (timer != null) {
			timer.shutdownNow();
			timer = null;
		}
	}

	static String url() {
		String u = System.getProperty("wardenworks.stats.url");
		if (u == null) u = AntiCheat.config.statsUrl == null || AntiCheat.config.statsUrl.isBlank() ? ADDRESS : AntiCheat.config.statsUrl;
		u = u.trim();
		while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
		if (u.isEmpty()) return null;
		return u.endsWith("/v1/ping") ? u : u + "/v1/ping";
	}

	private static void ping(MinecraftServer server) {
		try {
			Config c = AntiCheat.config;
			String url = url();
			if (!c.stats || url == null) return;
			int code = send(url, body(c.statsServerId, version(MOD_ID), server.getServerVersion(), server.getPlayerCount()));
			if (code / 100 == 2) {
				if (failing) AntiCheat.LOG.info("Usage stats are being sent again.");
				failing = false;
			} else {
				failed("the stats server answered " + code);
			}
		} catch (Throwable t) {
			failed(t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage()));
		}
	}

	private static void failed(String why) {
		if (!failing) AntiCheat.LOG.info("Couldn't send usage stats ({}). Trying again in 30 minutes.", why);
		failing = true;
	}

	static String version(String modId) {
		return dev.wardenworks.anticheat.core.AntiCheat.version().split("\\+")[0];
	}

	/** paper, purpur or spigot. */
	static String software() {
		String n = org.bukkit.Bukkit.getName().toLowerCase(java.util.Locale.ROOT);
		return n.equals("craftbukkit") ? "spigot" : n;
	}

	static String body(String serverId, String modVersion, String mc, int players) {
		JsonObject mod = new JsonObject();
		mod.addProperty("id", MOD_ID);
		mod.addProperty("version", modVersion);
		JsonArray mods = new JsonArray();
		mods.add(mod);
		JsonObject o = new JsonObject();
		o.addProperty("server", serverId);
		o.add("mods", mods);
		o.addProperty("mc", mc);
		o.addProperty("software", software());
		o.addProperty("players", Math.max(0, players));
		return o.toString();
	}

	static int send(String url, String json) throws Exception {
		if (client == null) client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
		HttpRequest req = HttpRequest.newBuilder(URI.create(url))
				.timeout(Duration.ofSeconds(10))
				.header("Content-Type", "application/json")
				.header("User-Agent", "WardenWorks-AntiCheat")
				.POST(HttpRequest.BodyPublishers.ofString(json))
				.build();
		return client.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
	}
}
