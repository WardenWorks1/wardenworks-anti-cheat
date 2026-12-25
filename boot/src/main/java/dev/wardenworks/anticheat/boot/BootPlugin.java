package dev.wardenworks.anticheat.boot;

import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * The checks run on the game's own code, which changes with every Minecraft version, so the jar holds one build per
 * version (and Spigot's names for 1.21.x). This picks the one for this server and starts it.
 */
public final class BootPlugin extends JavaPlugin {
	private Entry impl;
	private URLClassLoader loader;

	static String group(String mc) {
		return switch (mc) {
			case "1.21.2", "1.21.3" -> "1.21.3";
			case "1.21.4" -> "1.21.4";
			case "1.21.5" -> "1.21.5";
			case "1.21.6", "1.21.7", "1.21.8" -> "1.21.8";
			case "1.21.9", "1.21.10" -> "1.21.10";
			case "1.21.11" -> "1.21.11";
			case "26.1", "26.1.1", "26.1.2" -> "26.1";
			case "26.2" -> "26.2";
			default -> null;
		};
	}

	static String minecraftVersion() {
		Matcher m = Pattern.compile("^(\\d+\\.\\d+(?:\\.\\d+)?)").matcher(Bukkit.getBukkitVersion());
		return m.find() ? m.group(1) : Bukkit.getBukkitVersion();
	}

	private static boolean exists(String cls) {
		try {
			Class.forName(cls, false, BootPlugin.class.getClassLoader());
			return true;
		} catch (Throwable t) {
			return false;
		}
	}

	@Override
	public void onEnable() {
		String mc = minecraftVersion();
		String group = group(mc);
		if (group == null) {
			getLogger().severe("This version only runs on Minecraft 1.21.2 to 26.2, this server is " + mc + ". Turning off.");
			getServer().getPluginManager().disablePlugin(this);
			return;
		}
		// Paper (and Spigot 26.x) use Mojang's names for the game's code. Spigot 1.21.x has its own, different in
		// every release, so it gets a build per version.
		boolean mojang = exists("net.minecraft.server.level.ServerPlayer");
		String build = mojang ? group : mc + "-spigot";
		String name = "impl/" + build + ".jar";
		try (InputStream in = getResource(name)) {
			if (in == null) {
				getLogger().severe("No build for " + Bukkit.getName() + " " + mc + " in this jar. Spigot works on 1.21.3, 1.21.4, 1.21.5, 1.21.6, 1.21.8, 1.21.10, 1.21.11, 26.1 and 26.2. Turning off.");
				getServer().getPluginManager().disablePlugin(this);
				return;
			}
			Path dir = getDataFolder().toPath().resolve("lib");
			Files.createDirectories(dir);
			Path jar = dir.resolve("anticheat-" + getDescription().getVersion() + "-" + build + ".jar");
			Files.copy(in, jar, StandardCopyOption.REPLACE_EXISTING);
			try (var old = Files.list(dir)) {
				old.filter(p -> !p.equals(jar) && p.getFileName().toString().startsWith("anticheat-")).forEach(p -> p.toFile().delete());
			}
			loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, getClassLoader());
			impl = (Entry) loader.loadClass("dev.wardenworks.anticheat.platform.Impl").getConstructor().newInstance();
			impl.enable(this);
		} catch (Throwable t) {
			getLogger().severe("Couldn't start on " + Bukkit.getName() + " " + mc + ": " + t);
			t.printStackTrace();
			impl = null;
			getServer().getPluginManager().disablePlugin(this);
		}
	}

	@Override
	public void onDisable() {
		if (impl != null) {
			try {
				impl.disable();
			} catch (Throwable t) {
				getLogger().warning("Error while stopping: " + t);
			}
			impl = null;
		}
		if (loader != null) {
			try {
				loader.close();
			} catch (Exception ignored) {
			}
			loader = null;
		}
	}

	@Override
	public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
		if (impl == null) {
			sender.sendMessage("WardenWorks Anti-Cheat isn't running (see the server log).");
			return true;
		}
		return impl.command(sender, command.getName(), args);
	}

	@Override
	public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
		return impl == null ? List.of() : impl.complete(sender, command.getName(), args);
	}
}
