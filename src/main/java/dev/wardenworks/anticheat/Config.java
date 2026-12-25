package dev.wardenworks.anticheat;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.stream.JsonReader;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** config/wardenworks-anti-cheat.json. Comments are allowed. Missing settings get their default. */
public final class Config {
	/** Runs a command when a player's violations for a check reach a number. */
	public static final class Punish {
		public String check = "";
		public int violations = 10;
		public String command = "";

		Punish() {
		}

		Punish(String check, int violations, String command) {
			this.check = check;
			this.violations = violations;
			this.command = command;
		}
	}

	public boolean enabled = true;
	public boolean silent = false;
	public boolean alerts = true;
	public boolean smart = true;
	public boolean setbacks = true;
	public boolean cancelBadHits = true;
	public boolean checkCreative = false;
	public boolean bedrock = true;
	public boolean otherVersions = true;
	public int maxPing = 1000;
	public int maxPacketsPerSecond = 1500;
	public int tabCompletesPerSecond = 10;
	public int susRadius = 100;
	public List<String> susCommands = defaultSusCommands();
	public List<String> disabledChecks = new ArrayList<>();
	public List<String> silentChecks = new ArrayList<>();
	public List<Punish> punish = defaultPunish();
	public List<String> disabledWorlds = new ArrayList<>();
	public boolean stats = true;
	public String statsUrl = "";
	public String statsServerId = "";

	static List<Punish> defaultPunish() {
		List<Punish> l = new ArrayList<>();
		l.add(new Punish("BadPackets", 3, "kick {player} Sent packets a normal client can't send"));
		l.add(new Punish("Pong", 1, "kick {player} Timed out"));
		l.add(new Punish("Flood", 1, "kick {player} Too many packets"));
		return l;
	}

	/** Chat, looking people up and punishing them. Nothing that saves a place or teleports. */
	static List<String> defaultSusCommands() {
		return new ArrayList<>(List.of("msg", "tell", "w", "m", "whisper", "r", "reply", "me", "sc", "staffchat", "help", "rules", "list", "anticheat", "report", "reports",
				"ban", "tempban", "banip", "unban", "kick", "mute", "tempmute", "unmute", "silence", "unsilence", "warn", "unwarn", "warnings", "jail", "unjail", "freeze", "unfreeze",
				"offend", "unoffend", "history", "alts", "seen", "whois", "staffcheck", "invsee", "esee", "ecsee", "enderchest", "vanish", "v"));
	}

	private static final Gson GSON = new GsonBuilder().create();

	public static Config load(Path file) throws IOException {
		Config c = new Config();
		if (Files.exists(file)) {
			try (Reader r = new StringReader(Files.readString(file, StandardCharsets.UTF_8))) {
				JsonReader jr = new JsonReader(r);
				jr.setLenient(true); // allows // comments
				Config read = GSON.fromJson(jr, Config.class);
				if (read != null) c = read;
			}
		}
		c.fix();
		Files.createDirectories(file.getParent());
		Files.writeString(file, c.toCommentedJson(), StandardCharsets.UTF_8);
		return c;
	}

	private void fix() {
		if (disabledChecks == null) disabledChecks = new ArrayList<>();
		if (silentChecks == null) silentChecks = new ArrayList<>();
		if (punish == null) punish = defaultPunish();
		punish.removeIf(p -> p == null || p.check == null || p.command == null || p.command.isBlank());
		if (disabledWorlds == null) disabledWorlds = new ArrayList<>();
		if (statsUrl == null) statsUrl = "";
		// Made once and kept, so one server counts as one server. Random: it says nothing about the server.
		if (statsServerId == null || !statsServerId.matches("[A-Za-z0-9-]{8,64}")) statsServerId = UUID.randomUUID().toString();
		maxPing = Math.max(200, Math.min(5000, maxPing));
		maxPacketsPerSecond = Math.max(300, maxPacketsPerSecond);
		tabCompletesPerSecond = Math.max(2, tabCompletesPerSecond);
		susRadius = Math.max(10, Math.min(1000, susRadius));
		if (susCommands == null) susCommands = defaultSusCommands();
		susCommands.replaceAll(c -> c == null ? "" : c.trim().toLowerCase(java.util.Locale.ROOT).replaceFirst("^/", ""));
		susCommands.removeIf(String::isEmpty);
	}

	public boolean on(String check) {
		return !disabledChecks.contains(check);
	}

	public boolean quiet(String check) {
		return silent || silentChecks.contains(check);
	}

	private static String strings(List<String> items) {
		if (items.isEmpty()) return "[]";
		StringBuilder b = new StringBuilder("[");
		for (int i = 0; i < items.size(); i++) {
			if (i > 0) b.append(", ");
			b.append(GSON.toJson(items.get(i)));
		}
		return b.append(']').toString();
	}

	private String punishJson() {
		if (punish.isEmpty()) return "[]";
		StringBuilder b = new StringBuilder("[\n");
		for (int i = 0; i < punish.size(); i++) {
			Punish p = punish.get(i);
			b.append("    { \"check\": ").append(GSON.toJson(p.check))
					.append(", \"violations\": ").append(p.violations)
					.append(", \"command\": ").append(GSON.toJson(p.command)).append(" }");
			if (i < punish.size() - 1) b.append(',');
			b.append('\n');
		}
		return b.append("  ]").toString();
	}

	public String toCommentedJson() {
		return """
				// WardenWorks Anti-Cheat settings. Run /anticheat reload after you change something.
				// Players get checked against vanilla movement and combat. A check only fails when a normal
				// client couldn't have done it.
				{
				  // Turn the whole plugin on or off.
				  "enabled": %s,

				  // Silent mode: everything gets written to logs/wardenworks-anti-cheat/, nothing else happens.
				  // No alerts, no setbacks, no cancelled hits, no kicks. Good for trying it out first.
				  "silent": %s,

				  // Staff alerts in chat. Needs op or the wardenworks.anticheat.alerts permission.
				  // Everyone can turn them off for themselves with /anticheat flags off.
				  "alerts": %s,

				  // Says in plain words what a flag looks like, going by what the player was doing. Like "Pretty sure
				  // it's Scaffold. They placed 19 blocks under themselves in 3 seconds and didn't look at 18 of them."
				  // Point at it in chat and it says why you can't do that by hand. Only changes what you read, the same
				  // things get caught with it off.
				  "smart": %s,

				  // Bad movement gets put back to where a normal client would be.
				  "setbacks": %s,

				  // Hits a normal client couldn't make (too far, through walls...) don't count.
				  "cancelBadHits": %s,

				  // Check movement in creative mode too (creative players can fly, so it's off by default).
				  "checkCreative": %s,

				  // Check Bedrock players (phones, consoles) who join through Geyser too.
				  "bedrock": %s,

				  // Check Java players on another Minecraft version (ViaVersion) too.
				  "otherVersions": %s,

				  // Hits on where a target was longer ago than this (ms) don't count. Stops backtrack and blink.
				  "maxPing": %d,

				  // More packets than this in a second gets you kicked. Normal play is far below it.
				  "maxPacketsPerSecond": %d,

				  // Tab-complete requests per second. Extra ones are quietly ignored.
				  "tabCompletesPerSecond": %d,

				  // /sus: how many blocks away from a player staff can get while they watch them. Farther
				  // away they get teleported back to the player.
				  "susRadius": %d,

				  // Commands staff can use while they watch someone with /sus. No teleports or homes in here,
				  // or they'd know where that player lives. /gms always works and puts them back where they
				  // were. Doesn't count for people with the wardenworks.anticheat.admin permission.
				  "susCommands": %s,

				  // Checks to turn off, like ["Inventory", "Timer"]. Names are in /anticheat checks.
				  "disabledChecks": %s,

				  // Checks that only write to the log, like ["Aim"].
				  "silentChecks": %s,

				  // Commands to run when a player gets this many violations of a check.
				  // {player} is the player's name. Violations slowly go back down over time.
				  // Movement and combat have no punishment by default: they get set back or cancelled instead.
				  "punish": %s,

				  // Worlds where nothing gets checked, like ["minecraft:the_end"].
				  "disabledWorlds": %s,

				  // Anonymous usage stats: just a random server id, the plugin and Minecraft version and the
				  // player count, every 30 minutes, so WardenWorks knows how many servers use it.
				  // No IPs, names or chat. Set to false to turn it off.
				  "stats": %s,
				  // Leave empty. Only for testing a stats receiver.
				  "statsUrl": %s,
				  // Random id for this server, made automatically. Don't share it.
				  "statsServerId": %s
				}
				""".formatted(enabled, silent, alerts, smart, setbacks, cancelBadHits, checkCreative, bedrock, otherVersions, maxPing, maxPacketsPerSecond,
				tabCompletesPerSecond, susRadius, strings(susCommands), strings(disabledChecks), strings(silentChecks), punishJson(), strings(disabledWorlds),
				stats, GSON.toJson(statsUrl), GSON.toJson(statsServerId));
	}
}
