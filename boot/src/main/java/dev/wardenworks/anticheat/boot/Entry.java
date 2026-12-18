package dev.wardenworks.anticheat.boot;

import java.util.List;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

/** The anti-cheat itself, built once per Minecraft version (see BootPlugin). */
public interface Entry {
	void enable(JavaPlugin plugin);

	void disable();

	boolean command(CommandSender sender, String[] args);

	List<String> complete(CommandSender sender, String[] args);
}
