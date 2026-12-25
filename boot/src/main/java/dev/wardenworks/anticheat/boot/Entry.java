package dev.wardenworks.anticheat.boot;

import java.util.List;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;

/** The anti-cheat itself, built once per Minecraft version (see BootPlugin). */
public interface Entry {
	void enable(JavaPlugin plugin);

	void disable();

	/** name: which of our commands it is, as in plugin.yml. */
	boolean command(CommandSender sender, String name, String[] args);

	List<String> complete(CommandSender sender, String name, String[] args);
}
