package dev.wardenworks.anticheat.core;

import java.lang.reflect.Method;
import java.util.UUID;
import net.minecraft.SharedConstants;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

/** Players we can't check: fake players, Bedrock players, other client versions. */
final class Exempt {
	private Exempt() {
	}

	static @Nullable String whyNotChecked(ServerPlayer p) {
		if (p.getClass() != ServerPlayer.class) return "fake player (" + p.getClass().getSimpleName() + ")";
		UUID id = p.getUUID();
		if (bedrock(id)) return "Bedrock player";
		int v = protocol(id);
		if (v > 0 && v != SharedConstants.getProtocolVersion()) return "other client version (protocol " + v + ")";
		return null;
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
