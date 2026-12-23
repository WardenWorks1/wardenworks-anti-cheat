package dev.wardenworks.anticheat.core;

import dev.wardenworks.anticheat.Config;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Violations, staff alerts, the log and punish commands. Server thread only. */
public final class Flags {
	public static final String ALERTS_PERMISSION = "wardenworks.anticheat.alerts";

	/** Staff who turned their flags off with /anticheat flags off (kept in flags-off.txt). */
	static final Set<UUID> ALERTS_OFF = new HashSet<>();
	private static boolean offLoaded;

	private static final class Alert {
		final String player;
		final UUID uuid;
		final Check check;
		final String type;
		int count;
		String detail;
		/** What it looks like, when staff should hear that now. */
		String looks;
		double vl;
		long firstTick;

		Alert(String player, UUID uuid, Check check, String type) {
			this.player = player;
			this.uuid = uuid;
			this.check = check;
			this.type = type;
		}

		/** "Hover (Fly)", or just "Reach" when the kind is the check itself. */
		String name() {
			return label(check, type);
		}
	}

	/** Alerts waiting to go out, grouped per player and check so repeats become one line. */
	private static final Map<String, Alert> PENDING = new LinkedHashMap<>();
	private static final int GROUP_TICKS = 4;

	/** The self test listens here to see every flag. Null on real servers. */
	public static volatile java.util.function.BiConsumer<AcPlayer, String> testHook;

	private Flags() {
	}

	/**
	 * Records a failed check. Returns true when the caller should act on it (set back, cancel); false in silent mode
	 * or when the check is off.
	 */
	public static String label(Check c, @org.jetbrains.annotations.Nullable String type) {
		return type == null || type.equals(c.id) ? c.id : type + " (" + c.id + ")";
	}

	public static boolean flag(AcPlayer ac, Check c, String type, double weight, String detail) {
		Config cfg = AntiCheat.config;
		if (!cfg.enabled || !cfg.on(c.id) || (c == Check.FLOOD ? ac.fake : ac.bed != null && ac.bed.flagging() ? !ac.bed.on() : ac.exempt())) return false;
		double before = ac.vl(c);
		double after = before + weight;
		ac.setVl(c, after);
		var hook = testHook;
		if (hook != null) hook.accept(ac, c.id + (type.equals(c.id) ? "" : ": " + type) + ": " + detail);
		FlagHistory.record(ac.uuid(), ac.name(), c, type, detail);
		Replay.flagged(ac, type);
		boolean quiet = cfg.quiet(c.id);
		String name = ac.name();
		LogFile.write((quiet ? "[silent] " : "") + name + " failed " + label(c, type) + " (vl " + fmt(after) + "): " + detail + " | " + ac.describe());
		boolean punish = false;
		if (!quiet) for (Config.Punish p : cfg.punish) punish |= reached(p, c, before, after);
		String looks = ac.smart.flagged(ac, c, type, punish);
		if (looks != null) LogFile.write("  " + name + ": " + looks);
		FlagHistory.looks(ac.uuid(), ac.smart.text());
		if (ac.shouldLogContext(c)) LogFile.write(ac.recentPackets());
		ac.debugLine(label(c, type) + ": " + detail);
		if (quiet) return false;

		// each kind of cheat gets its own line, so Hover and Spider don't get lumped together as Fly
		String key = name + "\u0000" + c.id + "\u0000" + type;
		Alert a = PENDING.get(key);
		if (a == null) {
			a = new Alert(name, ac.uuid(), c, type);
			a.firstTick = AntiCheat.serverTicks;
			PENDING.put(key, a);
		}
		a.count++;
		a.detail = detail;
		a.vl = after;
		if (looks != null) a.looks = looks;

		for (Config.Punish p : cfg.punish) {
			if (!reached(p, c, before, after)) continue;
			String cmd = p.command.replace("{player}", name);
			// the kick takes them away, so what they did is kept first
			Replay.punished(ac, cmd.startsWith("/") ? cmd.substring(1) : cmd);
			runCommand(cmd, name, c);
		}
		return true;
	}

	private static boolean reached(Config.Punish p, Check c, double before, double after) {
		return p.check.equalsIgnoreCase(c.id) && before < p.violations && after >= p.violations;
	}

	private static void runCommand(String command, String player, Check c) {
		MinecraftServer s = AntiCheat.server;
		if (s == null) return;
		String cmd = command.startsWith("/") ? command.substring(1) : command;
		LogFile.write("Running punish command for " + player + " (" + c.id + "): /" + cmd);
		try {
			s.getCommands().performPrefixedCommand(s.createCommandSourceStack().withSuppressedOutput(), cmd);
		} catch (Throwable t) {
			AntiCheat.LOG.warn("Punish command /{} failed: {}", cmd, t.toString());
		}
	}

	/** Sends grouped alerts. Called every server tick. */
	static void tick(MinecraftServer s) {
		if (PENDING.isEmpty()) return;
		Iterator<Alert> it = PENDING.values().iterator();
		while (it.hasNext()) {
			Alert a = it.next();
			if (AntiCheat.serverTicks - a.firstTick < GROUP_TICKS && a.count < 50) {
				// first one of a group goes out right away, the rest wait so they come as one line
				if (a.count != 1 || a.firstTick != AntiCheat.serverTicks) continue;
			}
			it.remove();
			send(s, a);
		}
	}

	private static void send(MinecraftServer s, Alert a) {
		String text = a.player + " failed " + a.name() + (a.count > 1 ? " x" + a.count : "") + " (" + a.detail + ") vl " + fmt(a.vl) + (a.looks == null ? "" : " | " + a.looks);
		AntiCheat.LOG.info("{}", text);
		if (!AntiCheat.config.alerts) return;
		MutableComponent msg = Component.literal("[Anti-Cheat] ").withStyle(ChatFormatting.AQUA)
				.append(Component.literal(a.player).withStyle(ChatFormatting.WHITE))
				.append(Component.literal(" failed ").withStyle(ChatFormatting.GRAY))
				.append(Component.literal(a.type).withStyle(ChatFormatting.RED))
				.append(Component.literal(a.type.equals(a.check.id) ? "" : " (" + a.check.id + ")").withStyle(ChatFormatting.GRAY))
				.append(Component.literal(a.count > 1 ? " x" + a.count : "").withStyle(ChatFormatting.GRAY))
				.append(Component.literal(" (" + a.detail + ")").withStyle(ChatFormatting.DARK_GRAY))
				.append(Component.literal(a.looks == null ? "" : "\n  " + a.looks).withStyle(ChatFormatting.YELLOW))
				//#if MC >= 1.21.5
				.withStyle(st -> st.withClickEvent(new ClickEvent.RunCommand("/anticheat info " + a.player))
						.withHoverEvent(new HoverEvent.ShowText(Component.literal("vl " + fmt(a.vl) + "\nClick for /anticheat info " + a.player))));
				//#else
				.withStyle(st -> st.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/anticheat info " + a.player))
						.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("vl " + fmt(a.vl) + "\nClick for /anticheat info " + a.player))));
				//#endif
		for (ServerPlayer p : s.getPlayerList().getPlayers()) {
			if (!showsFlags(p.getUUID()) || !dev.wardenworks.anticheat.platform.Perms.has(p, ALERTS_PERMISSION)) continue;
			p.sendSystemMessage(msg);
		}
	}

	/** Does this player see flags in chat? Only about their own switch, not the permission. */
	public static boolean showsFlags(UUID who) {
		loadOff();
		return !ALERTS_OFF.contains(who);
	}

	public static void showFlags(UUID who, boolean on) {
		loadOff();
		if (on ? !ALERTS_OFF.remove(who) : !ALERTS_OFF.add(who)) return;
		try {
			java.nio.file.Files.createDirectories(AntiCheat.dataFolder);
			java.nio.file.Files.write(offFile(), ALERTS_OFF.stream().map(UUID::toString).sorted().toList());
		} catch (java.io.IOException e) {
			AntiCheat.LOG.warn("Couldn't save who turned their flags off: {}", e.toString());
		}
	}

	private static java.nio.file.Path offFile() {
		return AntiCheat.dataFolder.resolve("flags-off.txt");
	}

	private static void loadOff() {
		if (offLoaded) return;
		offLoaded = true;
		try {
			if (!java.nio.file.Files.exists(offFile())) return;
			for (String line : java.nio.file.Files.readAllLines(offFile())) {
				try {
					if (!line.isBlank()) ALERTS_OFF.add(UUID.fromString(line.trim()));
				} catch (IllegalArgumentException e) {
					AntiCheat.LOG.warn("flags-off.txt has a line that isn't a player id: {}", line);
				}
			}
		} catch (java.io.IOException e) {
			AntiCheat.LOG.warn("Couldn't read who turned their flags off: {}", e.toString());
		}
	}

	public static String fmt(double d) {
		return String.format(Locale.ROOT, d == Math.rint(d) ? "%.0f" : "%.2f", d);
	}
}
