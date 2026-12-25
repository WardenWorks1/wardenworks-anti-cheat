package dev.wardenworks.anticheat.cmd;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.FlagHistory;
import dev.wardenworks.anticheat.core.LogFile;
import dev.wardenworks.anticheat.platform.Perms;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.ChatFormatting;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityEvent;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.jetbrains.annotations.Nullable;

/**
 * Watching someone from /sus: spectator mode right behind them, never farther away than susRadius, and back to where
 * they came from after. It's for staff who aren't op, so F3 doesn't show them the coordinates, only a few commands work
 * meanwhile, and however it ends they never stand there in survival. Nobody else's tab list shows that they went into
 * spectator mode. Server thread only, except {@link #tabList}.
 */
public final class SusWatch {
	/** Ticks after the last hit (given or taken) until someone is out of the fight. */
	private static final int FIGHT = 300;
	/** This many ticks in a row another plugin stopped us from getting them back to the player: it's over. */
	private static final int GIVE_UP = 60;
	private static final Map<UUID, SusWatch> ALL = new LinkedHashMap<>();
	/** Who still has to be put back: they left in the middle and that didn't work, or the server crashed. As in watching.txt. */
	private static final Map<UUID, String> LEFT = new LinkedHashMap<>();
	/** What everyone else's tab list keeps saying about the ones watching. Read on the network threads. */
	private static final Map<UUID, Packet<?>> HIDDEN = new ConcurrentHashMap<>();
	/** The server tick of everyone's last fight. */
	private static final Map<UUID, Long> FIGHTS = new HashMap<>();

	/** Where someone was, and how. */
	private record Back(Location at, GameMode mode, boolean mayFly, boolean flying, float fall) {
		static Back of(Player b) {
			return new Back(b.getLocation(), b.getGameMode(), b.getAllowFlight(), b.isFlying(), b.getFallDistance());
		}

		/** For watching.txt. The world comes last, its name can have spaces in it. */
		String line() {
			return mode.name() + " " + mayFly + " " + flying + " " + fall + " " + at.getX() + " " + at.getY() + " " + at.getZ() + " " + at.getYaw() + " " + at.getPitch()
					+ " " + (at.isWorldLoaded() ? at.getWorld().getName() : "?");
		}

		static Back read(String line) {
			String[] p = line.split(" ", 10);
			World w = Bukkit.getWorld(p[9]);
			Location at = w == null ? spawn() : new Location(w, Double.parseDouble(p[4]), Double.parseDouble(p[5]), Double.parseDouble(p[6]), Float.parseFloat(p[7]), Float.parseFloat(p[8]));
			return new Back(at, GameMode.valueOf(p[0]), Boolean.parseBoolean(p[1]), Boolean.parseBoolean(p[2]), Float.parseFloat(p[3]));
		}

		/** The world they were in can be gone by now. */
		Location spot() {
			return at.isWorldLoaded() ? at : spawn();
		}

		private static Location spawn() {
			return Bukkit.getWorlds().get(0).getSpawnLocation();
		}

		/** Their old game mode, unless someone gave them another one meanwhile. Only once they're back in their place. */
		void restore(Player b) {
			if (mode != GameMode.SPECTATOR && b.getGameMode() == GameMode.SPECTATOR) {
				b.setGameMode(mode);
				if (mayFly) b.setAllowFlight(true);
				if (mayFly && flying) b.setFlying(true);
			}
			b.setFallDistance(fall);
		}
	}

	private final Back back;
	private UUID target;
	private String name = "";
	/** F3 showed them the coordinates before. */
	private boolean coords;
	/** We're the ones teleporting right now. */
	private boolean moving;
	/** It's over, but another plugin stopped the way back so far. */
	private boolean ending;
	private int ticks, stuck, tooFar;

	private SusWatch(Back back) {
		this.back = back;
	}

	// ------------------------------------------------------------ start and end

	/** Starts it, or moves over to someone else. Null when that worked, or what to tell them. */
	static @Nullable String start(Player b, UUID who) {
		Player t = Bukkit.getPlayer(who);
		if (t == null) return "They just left.";
		if (t.equals(b)) return "That's you.";
		if (t.getGameMode() == GameMode.SPECTATOR) return t.getName() + " is in spectator mode.";
		if (b.isDead()) return "Respawn first.";
		SusWatch w = ALL.get(b.getUniqueId());
		boolean fresh = w == null;
		if (fresh) {
			if (LEFT.containsKey(b.getUniqueId())) return "Try again in a second.";
			Long fight = FIGHTS.get(b.getUniqueId());
			if (fight != null && AntiCheat.serverTicks - fight < FIGHT) return "You're in a fight. Try again in a few seconds.";
			ReplayShow.stop(b);
			b.leaveVehicle();
			w = new SusWatch(Back.of(b));
			ALL.put(b.getUniqueId(), w);
			save();
			if (w.back.mode != GameMode.SPECTATOR) {
				HIDDEN.put(b.getUniqueId(), mode(b.getUniqueId(), w.back.mode));
				b.setGameMode(GameMode.SPECTATOR);
				if (b.getGameMode() != GameMode.SPECTATOR) {
					w.over(b);
					return "Couldn't put you in spectator mode, another plugin stopped it.";
				}
			}
		} else if (w.ending) {
			return "Try again in a second.";
		}
		if (!w.follow(b, t)) {
			if (fresh) {
				w.over(b);
				w.back.restore(b);
			}
			return "Couldn't teleport you there, another plugin stopped it.";
		}
		w.target = who;
		w.name = t.getName();
		w.stuck = w.tooFar = 0;
		if (fresh) {
			AcPlayer ac = AntiCheat.of(Perms.handle(b));
			w.coords = ac == null || !ac.reducedInfo;
			w.f3(b, false);
		}
		LogFile.write(b.getName() + " is watching " + t.getName() + " (/sus)");
		return null;
	}

	static boolean on(Player b) {
		return ALL.containsKey(b.getUniqueId());
	}

	/** Who this player is watching, or null. */
	static @Nullable UUID watched(UUID viewer) {
		SusWatch w = ALL.get(viewer);
		return w == null || w.ending ? null : w.target;
	}

	/** Ends it and puts them back. False if they weren't watching anyone. */
	static boolean stop(Player b, String why) {
		SusWatch w = ALL.get(b.getUniqueId());
		if (w == null) return false;
		if (!w.ending) LogFile.write(b.getName() + " stopped watching " + w.name + " (/sus)");
		w.ending = true;
		boolean done = w.end(b);
		tell(b, (why.isEmpty() ? "" : why + " ") + (done ? "You're back where you were." : "Another plugin won't let you back yet, trying again."));
		return true;
	}

	/** The place first and then the game mode. False when the teleport got stopped, then the next tick tries again. */
	private boolean end(Player b) {
		if (!teleport(b, back.spot())) return false;
		over(b);
		f3(b, coords);
		back.restore(b);
		return true;
	}

	private void over(Player b) {
		ALL.remove(b.getUniqueId());
		HIDDEN.remove(b.getUniqueId());
		save();
	}

	/** They're leaving: back to where they were before their data gets saved. */
	public static void quit(Player b) {
		FIGHTS.remove(b.getUniqueId());
		SusWatch w = ALL.get(b.getUniqueId());
		if (w == null) return;
		try {
			LogFile.write(b.getName() + " left while watching " + w.name + " (/sus)");
			Location to = w.back.spot();
			boolean there = w.teleport(b, to);
			if (!there && b.getWorld().equals(to.getWorld())) {
				// a leaving player can't always be teleported anymore: move them by hand
				Perms.handle(b).snapTo(to.getX(), to.getY(), to.getZ(), to.getYaw(), to.getPitch());
				there = true;
			}
			if (there) w.back.restore(b);
			else LEFT.put(b.getUniqueId(), w.back.line());
		} catch (Throwable x) {
			LEFT.put(b.getUniqueId(), w.back.line());
			AntiCheat.bug("ending /sus for someone who left", x);
		}
		w.over(b);
	}

	/** The server or the plugin stops. */
	public static void stopAll() {
		for (var e : new ArrayList<>(ALL.entrySet())) {
			Player b = Bukkit.getPlayer(e.getKey());
			try {
				if (b != null && e.getValue().end(b)) continue;
			} catch (Throwable x) {
				AntiCheat.bug("ending /sus", x);
			}
			LEFT.put(e.getKey(), e.getValue().back.line());
			ALL.remove(e.getKey());
		}
		save();
		ALL.clear();
		HIDDEN.clear();
		FIGHTS.clear();
	}

	// ------------------------------------------------------------ while it runs

	public static void tick() {
		if (!LEFT.isEmpty()) comeBack();
		if (ALL.isEmpty()) return;
		for (var e : new ArrayList<>(ALL.entrySet())) {
			Player b = Bukkit.getPlayer(e.getKey());
			if (b == null) {
				// left without a quit event, it can't get lost
				LEFT.put(e.getKey(), e.getValue().back.line());
				ALL.remove(e.getKey());
				HIDDEN.remove(e.getKey());
				continue;
			}
			try {
				e.getValue().step(b);
			} catch (Throwable x) {
				AntiCheat.bug("watching someone (/sus)", x);
				e.getValue().ending = true;
			}
		}
	}

	private void step(Player b) {
		ticks++;
		// in the void it can still happen
		if (b.isDead()) return;
		if (ending) {
			if (end(b)) tell(b, "You're back where you were.");
			return;
		}
		Player t = Bukkit.getPlayer(target);
		String over = null;
		if (t == null) over = name + " left.";
		else if (t.getGameMode() == GameMode.SPECTATOR) over = name + " went into spectator mode.";
		// /gms from somewhere else, or their rank is gone
		else if (b.getGameMode() != GameMode.SPECTATOR || ticks % 20 == 0 && !b.hasPermission(SusMenu.PERMISSION)) over = "";
		if (over != null) {
			stop(b, over);
			return;
		}
		if (!t.isDead() && !near(b.getLocation(), t.getLocation()) || b.getLocation().getY() < b.getWorld().getMinHeight() - 30) {
			if (follow(b, t)) {
				stuck = 0;
				tooFar = 40;
			} else if (++stuck > GIVE_UP) {
				stop(b, "Couldn't keep you near " + name + ", another plugin stopped it.");
				return;
			}
		}
		if (ticks % 20 == 0) {
			// another plugin turned it back on
			AcPlayer ac = AntiCheat.of(Perms.handle(b));
			if (ac != null && !ac.reducedInfo) {
				coords = true;
				f3(b, false);
			}
		}
		if (tooFar > 0) tooFar--;
		if (ticks % 10 == 0 || tooFar == 39) bar(b);
	}

	private static boolean near(Location a, Location b) {
		double r = AntiCheat.config.susRadius;
		return a.getWorld().equals(b.getWorld()) && a.distanceSquared(b) <= r * r;
	}

	/** Right behind them. Not down into the void with them, that kills in spectator mode too. */
	private boolean follow(Player b, Player t) {
		Location l = t.getLocation();
		Location to = ReplayShow.behind(t.getWorld(), Perms.handle(b), new Vec3(l.getX(), l.getY(), l.getZ()), l.getYaw());
		to.setY(Math.max(to.getY(), t.getWorld().getMinHeight()));
		return teleport(b, to);
	}

	private boolean teleport(Player b, Location to) {
		ServerPlayer v = Perms.handle(b);
		moving = true;
		try {
			// looking through someone's eyes would take them right back there
			if (v.getCamera() != v) v.setCamera(v);
			return b.teleport(to);
		} finally {
			moving = false;
		}
	}

	/** The name and the last flag, never where that is. */
	private void bar(Player b) {
		MutableComponent msg = StaffMenu.gray("Watching ").append(StaffMenu.text(name, ChatFormatting.WHITE));
		if (tooFar > 0) {
			msg.append(StaffMenu.text("  " + AntiCheat.config.susRadius + " blocks is the limit", ChatFormatting.RED));
		} else {
			FlagHistory.Entry e = FlagHistory.get(target);
			FlagHistory.Event last = e == null ? null : e.last(x -> true);
			if (last != null) msg.append(StaffMenu.text("  " + last.kind(), StaffMenu.color(last.says))).append(StaffMenu.gray(" " + StaffMenu.ago(System.currentTimeMillis() - last.t)));
			msg.append(StaffMenu.text("  /gms to go back", ChatFormatting.DARK_GRAY));
		}
		Perms.handle(b).sendSystemMessage(msg, true);
	}

	/** Coordinates in F3 on or off. */
	private void f3(Player b, boolean on) {
		ServerPlayer v = Perms.handle(b);
		v.connection.send(new ClientboundEntityEventPacket(v, on ? EntityEvent.FULL_DEBUG_INFO : EntityEvent.REDUCED_DEBUG_INFO));
	}

	private static void tell(Player b, String msg) {
		Perms.handle(b).sendSystemMessage(StaffMenu.prefix().append(StaffMenu.gray(msg)));
	}

	// ------------------------------------------------------------ the tab list

	/** Network threads: a tab list packet on its way to this player. Null to leave it alone, or what goes out in its place. */
	public static Packet<?> @Nullable [] tabList(UUID to, ClientboundPlayerInfoUpdatePacket p) {
		if (HIDDEN.isEmpty() || !p.actions().contains(ClientboundPlayerInfoUpdatePacket.Action.UPDATE_GAME_MODE)) return null;
		List<Packet<?>> out = null;
		for (ClientboundPlayerInfoUpdatePacket.Entry e : p.entries()) {
			// their own game has to know
			Packet<?> before = e.profileId().equals(to) ? null : HIDDEN.get(e.profileId());
			if (before == null) continue;
			if (out == null) {
				out = new ArrayList<>(2);
				if (p.actions().size() > 1 || p.entries().size() > 1) out.add(p);
			}
			out.add(before);
		}
		return out == null ? null : out.toArray(new Packet<?>[0]);
	}

	/** Says someone is in this game mode and nothing else. Written by hand: the game only makes it from what they're really in. */
	private static Packet<?> mode(UUID id, GameMode mode) {
		RegistryFriendlyByteBuf b = new RegistryFriendlyByteBuf(Unpooled.buffer(), AntiCheat.server.registryAccess());
		b.writeEnumSet(EnumSet.of(ClientboundPlayerInfoUpdatePacket.Action.UPDATE_GAME_MODE), ClientboundPlayerInfoUpdatePacket.Action.class);
		b.writeVarInt(1);
		b.writeUUID(id);
		b.writeVarInt(mode.getValue());
		return ClientboundPlayerInfoUpdatePacket.STREAM_CODEC.decode(b);
	}

	// ------------------------------------------------------------ watching.txt

	private static Path file() {
		return AntiCheat.dataFolder.resolve("watching.txt");
	}

	/** Who was still watching when the server went down. They'd be left in spectator mode out there. */
	public static void load() {
		LEFT.clear();
		try {
			if (!Files.exists(file())) return;
			for (String line : Files.readAllLines(file())) {
				int cut = line.indexOf(' ');
				try {
					if (cut > 0) LEFT.put(UUID.fromString(line.substring(0, cut)), line.substring(cut + 1));
				} catch (IllegalArgumentException e) {
					AntiCheat.LOG.warn("watching.txt has a line I can't read: {}", line);
				}
			}
		} catch (IOException e) {
			AntiCheat.LOG.warn("Couldn't read watching.txt: {}", e.toString());
		}
	}

	private static void save() {
		List<String> lines = new ArrayList<>();
		for (var e : ALL.entrySet()) lines.add(e.getKey() + " " + e.getValue().back.line());
		for (var e : LEFT.entrySet()) if (!ALL.containsKey(e.getKey())) lines.add(e.getKey() + " " + e.getValue());
		try {
			if (lines.isEmpty()) {
				Files.deleteIfExists(file());
				return;
			}
			Files.createDirectories(AntiCheat.dataFolder);
			Files.write(file(), lines);
		} catch (IOException e) {
			AntiCheat.LOG.warn("Couldn't save watching.txt: {}", e.toString());
		}
	}

	/** Someone who left in the middle is online again. */
	private static void comeBack() {
		boolean changed = false;
		for (var it = LEFT.entrySet().iterator(); it.hasNext();) {
			var e = it.next();
			Player b = Bukkit.getPlayer(e.getKey());
			if (b == null || b.isDead()) continue;
			try {
				Back back = Back.read(e.getValue());
				if (!b.teleport(back.spot())) continue;
				back.restore(b);
			} catch (RuntimeException x) {
				AntiCheat.LOG.warn("Couldn't read where {} was before /sus: {}", b.getName(), e.getValue());
			}
			it.remove();
			changed = true;
		}
		if (changed) save();
	}

	// ------------------------------------------------------------ events

	public static final class Events implements Listener {
		@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
		public void onCommand(PlayerCommandPreprocessEvent e) {
			if (ALL.isEmpty()) return;
			Player b = e.getPlayer();
			SusWatch w = ALL.get(b.getUniqueId());
			if (w == null) return;
			String[] words = e.getMessage().toLowerCase(Locale.ROOT).replaceFirst("^/", "").trim().split(" +");
			String cmd = words[0].substring(words[0].lastIndexOf(':') + 1);
			if (survival(cmd, words.length == 2 ? words[1] : "")) {
				e.setCancelled(true);
				stop(b, "");
			} else if (!cmd.equals("sus") && !AntiCheat.config.susCommands.contains(cmd) && !b.hasPermission(AntiCheatCommand.ADMIN)) {
				// a /sethome or /tpa at someone's base would tell them where it is
				e.setCancelled(true);
				tell(b, "/" + cmd + " doesn't work while you're watching someone. /gms puts you back first.");
			}
		}

		/** /gms, /gm s, /gamemode survival and so on. */
		private static boolean survival(String cmd, String arg) {
			return switch (cmd) {
				case "gms", "gm0", "survival" -> true;
				case "gm", "gamemode" -> arg.equals("s") || arg.equals("0") || arg.equals("survival") || arg.equals("minecraft:survival");
				default -> false;
			};
		}

		/** The spectator menu (keys 1 to 9) and clicking someone take you to anyone. Only to who's around here. */
		@EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
		public void onTeleport(PlayerTeleportEvent e) {
			if (ALL.isEmpty() || e.getCause() != PlayerTeleportEvent.TeleportCause.SPECTATE) return;
			SusWatch w = ALL.get(e.getPlayer().getUniqueId());
			if (w == null || w.moving || w.target == null) return;
			Player t = Bukkit.getPlayer(w.target);
			if (t == null || e.getTo() == null || !near(e.getTo(), t.getLocation())) e.setCancelled(true);
		}

		/** Spectator mode isn't a way out of a fight. */
		@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
		public void onDamage(EntityDamageEvent e) {
			if (!(e.getEntity() instanceof Player p)) return;
			if (e.getDamageSource().getCausingEntity() instanceof Player by && !by.equals(p)) FIGHTS.put(by.getUniqueId(), AntiCheat.serverTicks);
			// anchors and beds don't say who it was
			else if (e.getCause() != EntityDamageEvent.DamageCause.BLOCK_EXPLOSION) return;
			FIGHTS.put(p.getUniqueId(), AntiCheat.serverTicks);
		}
	}
}
