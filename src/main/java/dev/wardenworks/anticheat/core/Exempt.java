package dev.wardenworks.anticheat.core;

import java.lang.reflect.Method;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

/** Who gets checked in another way or not at all: fake players, Bedrock players, other client versions. */
final class Exempt {
	private Exempt() {
	}

	/** Not a real client at all: nothing to check. */
	static @Nullable String whyNotChecked(ServerPlayer p) {
		return p.getClass() == ServerPlayer.class ? null : "fake player (" + p.getClass().getSimpleName() + ")";
	}

	/** 0 for a Bedrock player, the protocol number for Java on another version than the server, -1 for everyone else. */
	static int otherClient(ServerPlayer p) {
		UUID id = p.getUUID();
		if (bedrock(id)) return 0;
		int v = protocol(id);
		return v > 0 && v != SharedConstants.getProtocolVersion() ? v : -1;
	}

	static String clientInfo(AcPlayer ac) {
		int v = protocol(ac.uuid());
		return v > 0 ? "(protocol " + v + ")" : "";
	}

	private static boolean bedrock(UUID id) {
		try {
			if (org.bukkit.Bukkit.getPluginManager().getPlugin("floodgate") != null) {
				Class<?> c = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
				Object api = c.getMethod("getInstance").invoke(null);
				if ((boolean) c.getMethod("isFloodgatePlayer", UUID.class).invoke(api, id)) return true;
			}
			if (org.bukkit.Bukkit.getPluginManager().getPlugin("Geyser-Spigot") != null) {
				Class<?> c = Class.forName("org.geysermc.geyser.api.GeyserApi");
				Object api = c.getMethod("api").invoke(null);
				if ((boolean) c.getMethod("isBedrockPlayer", UUID.class).invoke(api, id)) return true;
			}
		} catch (Throwable ignored) {
		}
		return false;
	}

	/** The player's protocol version through ViaVersion/ViaFabric, or -1 without it. */
	private static int protocol(UUID id) {
		if (org.bukkit.Bukkit.getPluginManager().getPlugin("ViaVersion") == null) return -1;
		try {
			Class<?> via = Class.forName("com.viaversion.viaversion.api.Via");
			Object api = via.getMethod("getAPI").invoke(null);
			Method m = api.getClass().getMethod("getPlayerVersion", UUID.class);
			m.setAccessible(true);
			return (int) m.invoke(api, id);
		} catch (Throwable ignored) {
			return -1;
		}
	}
}
