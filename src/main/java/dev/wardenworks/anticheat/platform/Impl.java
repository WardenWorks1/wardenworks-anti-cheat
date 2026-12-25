package dev.wardenworks.anticheat.platform;

import dev.wardenworks.anticheat.Stats;
import dev.wardenworks.anticheat.boot.Entry;
import dev.wardenworks.anticheat.cmd.AntiCheatCommand;
import dev.wardenworks.anticheat.cmd.SusMenu;
import dev.wardenworks.anticheat.cmd.SusWatch;
import dev.wardenworks.anticheat.core.AntiCheat;
import java.lang.reflect.Method;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.command.CommandSender;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Starts the anti-cheat on a Bukkit server: hooks, events, the end of each tick. */
public final class Impl implements Entry, Listener {
	private JavaPlugin plugin;
	private MinecraftServer server;
	/** The self test's tick, run after ours (null outside the self test). */
	public static java.util.function.@org.jspecify.annotations.Nullable Consumer<MinecraftServer> afterTick;

	@Override
	public void enable(JavaPlugin plugin) {
		this.plugin = plugin;
		dev.wardenworks.anticheat.core.Log.logger = plugin.getLogger();
		server = MinecraftServer.getServer();
		AntiCheat.dataFolder = plugin.getDataFolder().toPath();
		AntiCheat.version = plugin.getDescription().getVersion();
		AntiCheat.reload();
		AntiCheat.start(server);
		Stats.start(server);
		Bukkit.getPluginManager().registerEvents(this, plugin);
		Bukkit.getPluginManager().registerEvents(new SusWatch.Events(), plugin);
		// the end of each server tick: Paper has an event for it, on Spigot the start of the next tick is close
		boolean tickEvent;
		try {
			Class.forName("com.destroystokyo.paper.event.server.ServerTickEndEvent");
			Bukkit.getPluginManager().registerEvents(new PaperTick(this), plugin);
			tickEvent = true;
		} catch (Throwable t) {
			tickEvent = false;
		}
		boolean endOfTick = tickEvent;
		Bukkit.getScheduler().runTaskTimer(plugin, () -> {
			hookNewConnections();
			if (!endOfTick) endTick();
		}, 1L, 1L);
		hookNewConnections();
		if (Boolean.getBoolean("wardenworks.selftest")) {
			try {
				Class.forName("dev.wardenworks.anticheat.selftest.SelfTest").getMethod("init").invoke(null);
			} catch (ClassNotFoundException e) {
				// the normal jar has no self test
			} catch (ReflectiveOperationException e) {
				AntiCheat.LOG.error("Self test didn't start", e);
			}
		}
		AntiCheat.LOG.info("Loaded on {} {}. Players are checked against vanilla movement and combat.", Bukkit.getName(), server.getServerVersion());
		// after every plugin is on
		Bukkit.getScheduler().runTask(plugin, dev.wardenworks.anticheat.world.ClientWorld::linkAntiEsp);
	}

	void endTick() {
		try {
			AntiCheat.endTick(server);
		} catch (Throwable t) {
			AntiCheat.bug("end of tick", t);
		}
		var after = afterTick;
		if (after != null) after.accept(server);
	}

	@Override
	public void disable() {
		Stats.stop();
		AntiCheat.stop();
		NetHandler.uninjectAll();
	}

	@Override
	public boolean command(CommandSender sender, String name, String[] args) {
		return name.equals("sus") ? SusMenu.run(sender, args) : AntiCheatCommand.run(sender, args);
	}

	@Override
	public List<String> complete(CommandSender sender, String name, String[] args) {
		return name.equals("sus") ? SusMenu.complete(sender, args) : AntiCheatCommand.complete(sender, args);
	}

	/** Puts our hook into every connection that doesn't have it yet (cheap when they all do). */
	private void hookNewConnections() {
		var listener = server.getConnection();
		if (listener == null) return;
		List<Connection> list = listener.getConnections();
		synchronized (list) {
			for (Connection c : list) {
				try {
					NetHandler.inject(c);
				} catch (Throwable t) {
					AntiCheat.bug("hooking a connection", t);
				}
			}
		}
	}

	/** Before a player gets past login, so our hook sees the very first game packet. */
	@EventHandler(priority = EventPriority.MONITOR)
	public void onPreLogin(AsyncPlayerPreLoginEvent e) {
		hookNewConnections();
	}

	@EventHandler(priority = EventPriority.LOWEST)
	public void onJoin(PlayerJoinEvent e) {
		ServerPlayer p = Perms.handle(e.getPlayer());
		if (p.connection == null) return;
		NetHandler.inject(Priv.connection(p.connection));
		AntiCheat.join(p.connection);
	}

	@EventHandler(priority = EventPriority.MONITOR)
	public void onQuit(PlayerQuitEvent e) {
		dev.wardenworks.anticheat.cmd.ReplayShow.quit(e.getPlayer());
		SusWatch.quit(e.getPlayer());
		SusMenu.quit(e.getPlayer());
		ServerPlayer p = Perms.handle(e.getPlayer());
		if (p.connection != null) AntiCheat.leave(p.connection);
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
	public void onPistonExtend(BlockPistonExtendEvent e) {
		pistons(e.getBlock(), e.getDirection(), e.getBlocks());
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
	public void onPistonRetract(BlockPistonRetractEvent e) {
		pistons(e.getBlock(), e.getDirection(), e.getBlocks());
	}

	/** Blocks players break and place, for /anticheat replay. */
	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
	public void onBreak(BlockBreakEvent e) {
		changed(e.getPlayer(), e.getBlock(), e.getBlock().getBlockData(), AIR);
	}

	@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
	public void onPlace(BlockPlaceEvent e) {
		changed(e.getPlayer(), e.getBlock(), e.getBlockReplacedState().getBlockData(), e.getBlock().getBlockData());
	}

	private static final org.bukkit.block.data.BlockData AIR = org.bukkit.Material.AIR.createBlockData();

	private static void changed(org.bukkit.entity.Player who, Block b, org.bukkit.block.data.BlockData before, org.bukkit.block.data.BlockData after) {
		ServerPlayer p = Perms.handle(who);
		if (p.connection != null) AntiCheat.of(p.connection).replay.block(b.getX(), b.getY(), b.getZ(), before, after);
	}

	/** Blocks a piston moves (and its head): they move for 2 ticks, the client may show it a bit longer. */
	private static void pistons(Block piston, BlockFace dir, List<Block> moved) {
		ServerLevel level = level(piston.getWorld());
		if (level == null) return;
		int dx = dir.getModX(), dy = dir.getModY(), dz = dir.getModZ();
		mark(level, piston.getX() + dx, piston.getY() + dy, piston.getZ() + dz);
		for (Block b : moved) {
			mark(level, b.getX(), b.getY(), b.getZ());
			mark(level, b.getX() + dx, b.getY() + dy, b.getZ() + dz);
			mark(level, b.getX() - dx, b.getY() - dy, b.getZ() - dz);
		}
	}

	private static void mark(ServerLevel level, int x, int y, int z) {
		AntiCheat.pistonMoving(level, new BlockPos(x, y, z), 3);
	}

	private static Method worldHandle;

	public static ServerLevel level(World w) {
		try {
			if (worldHandle == null || worldHandle.getDeclaringClass() != w.getClass()) worldHandle = w.getClass().getMethod("getHandle");
			return (ServerLevel) worldHandle.invoke(w);
		} catch (ReflectiveOperationException e) {
			return null;
		}
	}

	/** Paper and Purpur: the real end of the tick. */
	public static final class PaperTick implements Listener {
		private final Impl impl;

		PaperTick(Impl impl) {
			this.impl = impl;
		}

		@EventHandler
		public void onTickEnd(com.destroystokyo.paper.event.server.ServerTickEndEvent e) {
			impl.endTick();
		}
	}
}
