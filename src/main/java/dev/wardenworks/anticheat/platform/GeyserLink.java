package dev.wardenworks.anticheat.platform;

import java.lang.reflect.Method;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;

/**
 * Asks Geyser about a Bedrock player: the real ping and what it plays with. Geyser answers our own pings by itself, so
 * those say nothing about the phone or console behind it. Only works with Geyser on this server, not on a proxy.
 */
public final class GeyserLink {
	private static @Nullable Method api, find, ping, input;
	private static boolean broken;

	private GeyserLink() {
	}

	private static @Nullable Object connection(UUID id) throws ReflectiveOperationException {
		if (broken) return null;
		if (api == null) {
			var plugin = org.bukkit.Bukkit.getPluginManager().getPlugin("Geyser-Spigot");
			if (plugin == null || !plugin.isEnabled()) return null;
			ClassLoader l = plugin.getClass().getClassLoader();
			Class<?> a = l.loadClass("org.geysermc.geyser.api.GeyserApi"), c = l.loadClass("org.geysermc.geyser.api.connection.GeyserConnection");
			find = a.getMethod("connectionByUuid", UUID.class);
			ping = c.getMethod("ping");
			try {
				input = c.getMethod("inputMode");
			} catch (NoSuchMethodException older) {
				input = null;
			}
			api = a.getMethod("api");
		}
		Object geyser = api.invoke(null);
		return geyser == null ? null : find.invoke(geyser, id);
	}

	/** Its ping in ms, or -1 when we can't tell. */
	public static int ping(UUID id) {
		try {
			Object c = connection(id);
			int ms = c == null ? -1 : (int) ping.invoke(c);
			return ms <= 0 ? -1 : ms;
		} catch (Throwable t) {
			broken = true;
			return -1;
		}
	}

	/** TOUCH, KEYBOARD_MOUSE, CONTROLLER..., or "" when we can't tell. */
	public static String input(UUID id) {
		try {
			Object c = connection(id);
			Object mode = c == null || input == null ? null : input.invoke(c);
			return mode == null ? "" : mode.toString();
		} catch (Throwable t) {
			return "";
		}
	}
}
