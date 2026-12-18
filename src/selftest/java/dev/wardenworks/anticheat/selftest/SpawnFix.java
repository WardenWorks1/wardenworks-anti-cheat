package dev.wardenworks.anticheat.selftest;

import java.util.UUID;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;

/** Before 1.21.9 a player with no saved data joins at the world spawn. This puts each bot on its own patch instead. */
final class SpawnFix
//#if MC < 1.21.9
		implements org.bukkit.event.Listener
//#endif
{
	//#if MC < 1.21.9
	private static final java.util.Map<UUID, org.bukkit.Location> WANT = new java.util.concurrent.ConcurrentHashMap<>();
	private static boolean registered;

	@org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.HIGHEST)
	public void onSpawn(org.spigotmc.event.player.PlayerSpawnLocationEvent e) {
		org.bukkit.Location l = WANT.remove(e.getPlayer().getUniqueId());
		if (l != null) e.setSpawnLocation(l);
	}
	//#endif

	static void want(UUID id, ServerLevel level, Vec3 pos, float yaw, float pitch) {
		//#if MC < 1.21.9
		if (!registered) {
			registered = true;
			org.bukkit.Bukkit.getPluginManager().registerEvents(new SpawnFix(), org.bukkit.Bukkit.getPluginManager().getPlugin("WardenWorksAntiCheat"));
		}
		// the Bukkit world behind this level (CraftWorld.getHandle by reflection: Spigot puts CraftBukkit in a versioned package)
		org.bukkit.World world = null;
		for (org.bukkit.World w : org.bukkit.Bukkit.getWorlds()) {
			try {
				if (w.getClass().getMethod("getHandle").invoke(w) == level) world = w;
			} catch (ReflectiveOperationException ignored) {
			}
		}
		WANT.put(id, new org.bukkit.Location(world, pos.x, pos.y, pos.z, yaw, pitch));
		//#endif
	}
}
