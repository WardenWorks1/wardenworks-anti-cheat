package dev.wardenworks.anticheat.core;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Server log through the plugin's own logger, so Paper and Spigot both put [WardenWorksAntiCheat] in front.
 * Messages use {} for each argument; a Throwable as the last argument gets its stack trace printed.
 */
public final class Log {
	public static volatile Logger logger = Logger.getLogger("WardenWorksAntiCheat");

	public void info(String msg, Object... args) {
		log(Level.INFO, msg, args);
	}

	public void warn(String msg, Object... args) {
		log(Level.WARNING, msg, args);
	}

	public void error(String msg, Object... args) {
		log(Level.SEVERE, msg, args);
	}

	private static void log(Level level, String msg, Object[] args) {
		StringBuilder b = new StringBuilder(msg.length() + 32);
		int a = 0, from = 0;
		for (int i; (i = msg.indexOf("{}", from)) >= 0; from = i + 2) {
			b.append(msg, from, i);
			b.append(a < args.length ? String.valueOf(args[a++]) : "{}");
		}
		b.append(msg, from, msg.length());
		Throwable t = a < args.length && args[args.length - 1] instanceof Throwable x ? x : null;
		if (t != null) logger.log(level, b.toString(), t);
		else logger.log(level, b.toString());
	}
}
