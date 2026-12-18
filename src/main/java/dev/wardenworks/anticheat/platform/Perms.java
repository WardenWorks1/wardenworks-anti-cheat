package dev.wardenworks.anticheat.platform;

import net.minecraft.server.level.ServerPlayer;

/** Bukkit permissions (LuckPerms and the like hook in there). Defaults are in plugin.yml. */
public final class Perms {
	private Perms() {
	}

	public static boolean has(ServerPlayer p, String node) {
		org.bukkit.entity.Player b = org.bukkit.Bukkit.getPlayer(p.getUUID());
		return b != null && b.hasPermission(node);
	}

	/** The game's player behind a Bukkit one (CraftPlayer.getHandle, found by reflection so it works on every server). */
	public static ServerPlayer handle(org.bukkit.entity.Player p) {
		try {
			return (ServerPlayer) p.getClass().getMethod("getHandle").invoke(p);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}
}
