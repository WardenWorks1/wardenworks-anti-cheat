package dev.wardenworks.anticheat.cmd;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Check;
import dev.wardenworks.anticheat.core.Flags;
import dev.wardenworks.anticheat.core.LogFile;
import dev.wardenworks.anticheat.core.Replay;
import dev.wardenworks.anticheat.platform.Perms;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** /anticheat flags on|off | flagged | replay <player> | info <player> | debug <player> | checks | reload */
public final class AntiCheatCommand {
	public static final String ADMIN = "wardenworks.anticheat.admin";
	private static final List<String> SUBS = List.of("flags", "alerts", "flagged", "replay", "info", "debug", "checks", "reload");

	private AntiCheatCommand() {
	}

	public static boolean run(CommandSender sender, String[] args) {
		boolean admin = sender.hasPermission(ADMIN);
		if (!admin && !sender.hasPermission(Flags.ALERTS_PERMISSION)) {
			sender.sendMessage("You don't have permission to use this.");
			return true;
		}
		String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
		switch (sub) {
			// "alerts" is the old name
			case "flags", "alerts" -> {
				if (!(sender instanceof Player p)) return player(sender);
				String want = args.length < 2 ? "" : args[1].toLowerCase(Locale.ROOT);
				if (!want.isEmpty() && !want.equals("on") && !want.equals("off")) {
					send(sender, header("Use /anticheat flags on or /anticheat flags off."));
					return true;
				}
				boolean on = want.isEmpty() ? !Flags.showsFlags(p.getUniqueId()) : want.equals("on");
				Flags.showFlags(p.getUniqueId(), on);
				send(sender, header(on ? "Flags on, you see them in chat again." : "Flags off, only for you. /anticheat flags on brings them back."));
			}
			case "flagged" -> {
				if (!(sender instanceof Player p)) return player(sender);
				FlaggedMenu.open(Perms.handle(p));
			}
			case "replay" -> {
				if (!admin) return noAdmin(sender);
				if (!(sender instanceof Player p)) return player(sender);
				replay(p, args);
			}
			case "info" -> {
				ServerPlayer t = target(sender, args);
				if (t != null) info(sender, t);
			}
			case "debug" -> {
				if (!admin) return noAdmin(sender);
				if (!(sender instanceof Player p)) return player(sender);
				ServerPlayer t = target(sender, args);
				if (t != null) debug(sender, Perms.handle(p), t);
			}
			case "checks" -> checks(sender);
			case "reload" -> {
				if (!admin) return noAdmin(sender);
				AntiCheat.reload();
				send(sender, header("Config reloaded."));
			}
			default -> send(sender, header("WardenWorks Anti-Cheat " + AntiCheat.version()
					+ (AntiCheat.config.silent ? " (silent mode)" : "")
					+ "\n/anticheat flags on, flags off, flagged, replay <player>, info <player>, debug <player>, checks, reload"));
		}
		return true;
	}

	public static List<String> complete(CommandSender sender, String[] args) {
		List<String> out = new ArrayList<>();
		if (args.length == 1) {
			for (String s : SUBS) if (s.startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(s);
		} else if (args.length == 2 && (args[0].equalsIgnoreCase("flags") || args[0].equalsIgnoreCase("alerts"))) {
			for (String s : List.of("on", "off")) if (s.startsWith(args[1].toLowerCase(Locale.ROOT))) out.add(s);
		} else if (args.length == 2 && args[0].equalsIgnoreCase("replay")) {
			String start = args[1].toLowerCase(Locale.ROOT);
			java.util.Set<String> names = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
			for (Replay.Clip c : Replay.all()) names.add(c.name());
			for (Player p : Bukkit.getOnlinePlayers()) names.add(p.getName());
			names.add("stop");
			for (String s : names) if (s.toLowerCase(Locale.ROOT).startsWith(start)) out.add(s);
		} else if (args.length == 2 && (args[0].equalsIgnoreCase("info") || args[0].equalsIgnoreCase("debug"))) {
			for (Player p : Bukkit.getOnlinePlayers()) if (p.getName().toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))) out.add(p.getName());
		}
		return out;
	}

	private static boolean player(CommandSender sender) {
		sender.sendMessage("Only players can do that.");
		return true;
	}

	private static boolean noAdmin(CommandSender sender) {
		sender.sendMessage("You need " + ADMIN + " for that.");
		return true;
	}

	private static ServerPlayer target(CommandSender sender, String[] args) {
		if (args.length < 2) {
			sender.sendMessage("Which player? /anticheat " + args[0] + " <player>");
			return null;
		}
		Player p = Bukkit.getPlayerExact(args[1]);
		if (p == null) {
			sender.sendMessage(args[1] + " isn't online.");
			return null;
		}
		return Perms.handle(p);
	}

	private static void send(CommandSender sender, Component msg) {
		if (sender instanceof Player p) Perms.handle(p).sendSystemMessage(msg);
		else sender.sendMessage(msg.getString());
	}

	private static MutableComponent header(String title) {
		return Component.literal("[Anti-Cheat] ").withStyle(ChatFormatting.AQUA).append(Component.literal(title).withStyle(ChatFormatting.GRAY));
	}

	private static void send(CommandSender sender, String title, Map<String, String> lines) {
		MutableComponent msg = header(title);
		for (Map.Entry<String, String> e : lines.entrySet()) {
			msg.append(Component.literal("\n" + e.getKey() + ": ").withStyle(ChatFormatting.DARK_AQUA))
					.append(Component.literal(e.getValue()).withStyle(ChatFormatting.WHITE));
		}
		send(sender, msg);
	}

	private static void info(CommandSender sender, ServerPlayer p) {
		AcPlayer ac = AntiCheat.of(p);
		if (ac == null) return;
		Map<String, String> l = new LinkedHashMap<>();
		l.put("checked", ac.skipReason != null ? "no, " + ac.skipReason : ac.bed != null && !ac.bed.wanted() ? "no, a " + ac.bed.who() + ", and those are off in the config" : ac.spared() ? "no (bypass or disabled world)" : ac.bed != null ? "yes, as a " + ac.bed.who() : "yes");
		l.put("ping", ac.pingMs() + " ms");
		l.put("online", ac.onlineMillis() / 60000 + " min, " + ac.clientTicks + " client ticks");
		StringBuilder v = new StringBuilder();
		for (Check ch : Check.values()) {
			double x = ac.vl(ch);
			if (x >= 0.01) v.append(v.isEmpty() ? "" : ", ").append(ch.id).append(' ').append(Flags.fmt(x));
		}
		l.put("violations", v.isEmpty() ? "none" : v.toString());
		var kept = dev.wardenworks.anticheat.core.FlagHistory.get(p.getUUID());
		if (AntiCheat.config.smart && kept != null && !kept.says.empty()) l.put("guess", kept.says.text());
		String m = ac.bed != null ? ac.bed.describe() : ac.movement.describe();
		if (!m.isEmpty()) l.put("movement", m.replaceFirst("^, ", ""));
		l.put("log", LogFile.folder());
		send(sender, p.getScoreboardName(), l);
	}

	/** The kept one, or the last 20 seconds up to now for someone online who has none. */
	private static void replay(Player p, String[] args) {
		if (args.length < 2) {
			send(p, header("Which player? /anticheat replay <player>"));
			return;
		}
		if (args[1].equalsIgnoreCase("stop")) {
			send(p, header(ReplayShow.stop(p) ? "Replay stopped." : "You aren't watching one."));
			return;
		}
		Replay.Clip c = Replay.get(args[1]);
		boolean live = false;
		if (c == null) {
			Player t = Bukkit.getPlayerExact(args[1]);
			AcPlayer ac = t == null ? null : AntiCheat.of(Perms.handle(t));
			c = ac == null ? null : Replay.live(ac);
			live = true;
		}
		if (c == null) {
			send(p, header("Nothing kept for " + args[1] + ". It keeps one when someone gets kicked by the anti-cheat or gets a lot of flags, until the next restart."));
			return;
		}
		String problem = ReplayShow.play(p, c);
		String when = live ? "" : ", " + FlaggedMenu.ago(System.currentTimeMillis() - c.savedMs());
		send(p, header(problem != null ? problem : c.name() + " " + c.why() + when + ". You get put back after, /anticheat replay stop ends it early." + (c.looks().isEmpty() ? "" : "\nGuess: " + c.looks())));
	}

	private static void debug(CommandSender sender, ServerPlayer me, ServerPlayer target) {
		AcPlayer ac = AntiCheat.of(target);
		if (ac == null) return;
		boolean on;
		if (ac.debugWatchers.remove(me.getUUID())) on = false;
		else {
			ac.debugWatchers.add(me.getUUID());
			on = true;
		}
		send(sender, header(on ? "Showing " + target.getScoreboardName() + "'s checks in your action bar." : "Debug off."));
	}

	private static void checks(CommandSender sender) {
		Map<String, String> l = new LinkedHashMap<>();
		for (Check ch : Check.values()) {
			String state = !AntiCheat.config.on(ch.id) ? "off" : AntiCheat.config.quiet(ch.id) ? "log only" : "on";
			l.put(ch.id, state);
		}
		send(sender, "checks", l);
	}
}
