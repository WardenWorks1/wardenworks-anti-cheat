package dev.wardenworks.anticheat.core;

import dev.wardenworks.anticheat.Config;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.jetbrains.annotations.Nullable;

/** The plugin's global state. Everything here runs on the server thread unless it says otherwise. */
public final class AntiCheat {
	public static final Log LOG = new Log();
	public static volatile Config config = new Config();
	public static @Nullable MinecraftServer server;
	/** Server ticks since start. */
	public static long serverTicks;

	private AntiCheat() {
	}

	/** The plugin's folder (plugins/WardenWorksAntiCheat), set when the plugin starts. */
	public static java.nio.file.Path dataFolder = java.nio.file.Path.of("plugins", "WardenWorksAntiCheat");
	/** The plugin's version, set when the plugin starts. */
	public static String version = "?";

	public static void reload() {
		try {
			config = Config.load(dataFolder.resolve("config.json"));
		} catch (Exception e) {
			LOG.error("Couldn't read plugins/WardenWorksAntiCheat/config.json, using the defaults: {}", e.toString());
			config = new Config();
		}
	}

	public static void start(MinecraftServer s) {
		server = s;
		serverTicks = 0;
		LogFile.start(s.getServerDirectory());
		FlagHistory.start();
		Replay.clear();
		dev.wardenworks.anticheat.cmd.SusWatch.load();
		LogFile.write("Server started. Anti-Cheat " + version() + (config.silent ? " in silent mode" : ""));
		try {
			// looks up the game's private fields now, so one that's missing shows at start and not when someone joins
			Class.forName("dev.wardenworks.anticheat.platform.Priv");
		} catch (Throwable e) {
			LOG.error("WardenWorks Anti-Cheat can't read what it needs on this server, it won't work here", e);
		}
	}

	public static void stop() {
		PISTONS.clear();
		dev.wardenworks.anticheat.cmd.ReplayShow.stopAll();
		dev.wardenworks.anticheat.cmd.SusWatch.stopAll();
		Replay.clear();
		PLAYERS.clear();
		LogFile.stop();
		server = null;
	}

	public static String version() {
		return version;
	}

	/** Server thread only: every player's state, by connection. */
	private static final java.util.Map<ServerGamePacketListenerImpl, AcPlayer> PLAYERS = new java.util.IdentityHashMap<>();

	/** Per-player state (server thread). Made on first use, lives as long as the connection. */
	public static AcPlayer of(ServerGamePacketListenerImpl conn) {
		AcPlayer ac = PLAYERS.get(conn);
		if (ac == null) {
			var h = dev.wardenworks.anticheat.platform.NetHandler.of(dev.wardenworks.anticheat.platform.Priv.connection(conn));
			ac = new AcPlayer(conn, h);
			PLAYERS.put(conn, ac);
			if (h != null) h.ac = ac;
		}
		return ac;
	}

	/** Everyone who's online. */
	static java.util.Collection<AcPlayer> all() {
		return PLAYERS.values();
	}

	public static @Nullable AcPlayer of(ServerPlayer p) {
		return p.connection == null ? null : of(p.connection);
	}

	public static void join(ServerGamePacketListenerImpl conn) {
		of(conn).joined();
	}

	public static void leave(ServerGamePacketListenerImpl conn) {
		AcPlayer ac = PLAYERS.remove(conn);
		if (ac != null) ac.left();
	}

	private static long lastTickNanos, frozeTick = -1000;

	/**
	 * Is a good part of the other players gone right now too, or were they just now? Then it's the server's connection, not
	 * theirs. Ones on the same address don't count: a cheat could pull the plug on a second account.
	 */
	public static boolean othersGone(AcPlayer ac) {
		long now = System.nanoTime();
		Object mine = ac.address();
		int all = 0, gone = 0;
		for (AcPlayer o : PLAYERS.values()) {
			// (for older versions ViaVersion makes the ends of ticks up)
			if (o == ac || o.fake || !o.net.ticks() || o.bed != null && !o.bed.ticksItself() || mine != null && mine.equals(o.address())) continue;
			all++;
			if (o.net.gone(now)) gone++;
		}
		return gone > 0 && gone * 3 >= all;
	}

	/** The server stood still for a moment in the last 2 seconds, or did just now. */
	static boolean froze() {
		return serverTicks - frozeTick <= 40 || lastTickNanos != 0 && System.nanoTime() - lastTickNanos > 300_000_000L;
	}

	public static void endTick(MinecraftServer s) {
		serverTicks++;
		long nanos = System.nanoTime();
		if (lastTickNanos != 0 && nanos - lastTickNanos > 300_000_000L) frozeTick = serverTicks;
		lastTickNanos = nanos;
		for (ServerPlayer p : s.getPlayerList().getPlayers()) {
			if (p.connection == null) continue;
			try {
				AcPlayer ac = of(p.connection);
				// what went out this tick (no waiting: the next packet from the client waits if it must)
				if (ac.handler != null) ac.handler.drain();
				ac.endServerTick();
			} catch (Throwable t) {
				bug("end of tick for " + p.getScoreboardName(), t);
			}
		}
		Flags.tick(s);
		FlagHistory.tick();
		dev.wardenworks.anticheat.cmd.StaffMenu.tick();
		dev.wardenworks.anticheat.cmd.ReplayShow.tick();
		dev.wardenworks.anticheat.cmd.SusWatch.tick();
		if ((serverTicks & 15) == 0) prunePistons();
		if ((serverTicks & 3) == 0) pruneHarmless();
		if ((serverTicks & 255) == 0) PLAYERS.keySet().removeIf(c -> !c.isAcceptingMessages() && c.player.isRemoved());
	}

	/**
	 * Block changes that can't change how anyone moves, like grass turning to dirt under a block: position to the
	 * server tick, per world. A change that does matter at the same spot shortly before keeps it out.
	 */
	private static final java.util.Map<net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>, it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap> HARMLESS = new java.util.HashMap<>();
	/** Ticks a change counts: it goes out with the next chunk broadcast, this tick or the next. */
	private static final int HARMLESS_TICKS = 3;

	public static void blockUpdated(net.minecraft.server.level.ServerLevel level, net.minecraft.core.BlockPos pos,
			net.minecraft.world.level.block.state.BlockState before, net.minecraft.world.level.block.state.BlockState after) {
		if (!config.enabled || server == null || !server.isSameThread()) return;
		var map = HARMLESS.computeIfAbsent(level.dimension(), k -> new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap());
		long k = pos.asLong();
		if (!sameForMoving(level, pos, before, after)) {
			map.put(k, -serverTicks - 1);
		} else if (!map.containsKey(k) || map.get(k) >= 0 || serverTicks + map.get(k) + 1 > HARMLESS_TICKS) {
			map.put(k, serverTicks);
		}
	}

	/** True if the last change at this spot, this tick or just before, can't change how anyone moves. */
	public static boolean harmlessChange(net.minecraft.world.level.Level level, long pos) {
		var map = HARMLESS.get(level.dimension());
		if (map == null || !map.containsKey(pos)) return false;
		long t = map.get(pos);
		return t >= 0 && serverTicks - t <= HARMLESS_TICKS;
	}

	/** Both full solid cubes that feel the same to walk on (grass and dirt, stone and ore). */
	public static boolean sameForMoving(net.minecraft.world.level.BlockGetter level, net.minecraft.core.BlockPos pos,
			net.minecraft.world.level.block.state.BlockState a, net.minecraft.world.level.block.state.BlockState b) {
		if (a == b) return true;
		if (!a.getFluidState().isEmpty() || !b.getFluidState().isEmpty()) return false;
		if (!a.isCollisionShapeFullBlock(level, pos) || !b.isCollisionShapeFullBlock(level, pos)) return false;
		var x = a.getBlock();
		var y = b.getBlock();
		if (x instanceof net.minecraft.world.level.block.SlimeBlock || y instanceof net.minecraft.world.level.block.SlimeBlock
				|| x instanceof net.minecraft.world.level.block.PowderSnowBlock || y instanceof net.minecraft.world.level.block.PowderSnowBlock
				|| x instanceof net.minecraft.world.level.block.MagmaBlock || y instanceof net.minecraft.world.level.block.MagmaBlock) return false;
		if (a.is(net.minecraft.tags.BlockTags.SOUL_SPEED_BLOCKS) != b.is(net.minecraft.tags.BlockTags.SOUL_SPEED_BLOCKS)) return false;
		return x.getFriction() == y.getFriction() && x.getSpeedFactor() == y.getSpeedFactor() && x.getJumpFactor() == y.getJumpFactor();
	}

	private static void pruneHarmless() {
		for (var map : HARMLESS.values()) {
			if (map.isEmpty()) continue;
			map.values().removeIf(t -> serverTicks - (t >= 0 ? t : -t - 1) > HARMLESS_TICKS);
		}
	}

	/** A block is changing on the server: players near it still have the old one until the update is sent. */
	public static void blockChanging(net.minecraft.server.level.ServerLevel level, net.minecraft.core.BlockPos pos) {
		if (!config.enabled || server == null || !server.isSameThread()) return;
		if (harmlessChange(level, pos.asLong())) return;
		for (ServerPlayer p : level.players()) {
			if (p.connection == null || p.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > 48 * 48) continue;
			of(p.connection).world.changing(pos);
		}
	}

	/** Where blocks are moving because of a piston, per world: position to the server tick it last moved. */
	private static final java.util.Map<net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>, it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap> PISTONS = new java.util.HashMap<>();
	/** How long after the server's last piston tick the client may still see the block moving. */
	public static final int PISTON_TICKS = 10;

	public static void pistonMoving(net.minecraft.world.level.Level level, net.minecraft.core.BlockPos pos) {
		pistonMoving(level, pos, 0);
	}

	/** A piston starts moving a block here; it keeps moving for this many more ticks. */
	public static void pistonMoving(net.minecraft.world.level.Level level, net.minecraft.core.BlockPos pos, int moreTicks) {
		if (server == null || !server.isSameThread()) return;
		PISTONS.computeIfAbsent(level.dimension(), k -> new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap()).put(pos.asLong(), serverTicks + moreTicks);
	}

	/** Did a piston move a block inside this box lately? Cheap when no piston is moving anywhere. */
	public static boolean pistonNear(net.minecraft.world.level.Level level, net.minecraft.world.phys.AABB box) {
		var m = PISTONS.get(level.dimension());
		if (m == null || m.isEmpty()) return false;
		int x0 = net.minecraft.util.Mth.floor(box.minX), y0 = net.minecraft.util.Mth.floor(box.minY), z0 = net.minecraft.util.Mth.floor(box.minZ);
		int x1 = net.minecraft.util.Mth.floor(box.maxX), y1 = net.minecraft.util.Mth.floor(box.maxY), z1 = net.minecraft.util.Mth.floor(box.maxZ);
		for (var it = m.long2LongEntrySet().fastIterator(); it.hasNext();) {
			var e = it.next();
			if (serverTicks - e.getLongValue() > PISTON_TICKS) continue;
			long p = e.getLongKey();
			int x = net.minecraft.core.BlockPos.getX(p), y = net.minecraft.core.BlockPos.getY(p), z = net.minecraft.core.BlockPos.getZ(p);
			if (x >= x0 && x <= x1 && y >= y0 && y <= y1 && z >= z0 && z <= z1) return true;
		}
		return false;
	}

	private static void prunePistons() {
		for (var m : PISTONS.values()) if (!m.isEmpty()) m.values().removeIf(t -> serverTicks - t > PISTON_TICKS);
	}

	private static long lastBug;

	/** Our own bug. Logged, never takes the server down, and the player gets the benefit of the doubt. */
	public static void bug(String where, Throwable t) {
		long now = System.currentTimeMillis();
		if (now - lastBug > 10_000) {
			lastBug = now;
			LOG.error("Bug in {} (please report it):", where, t);
		}
		// The same one every tick for every player made the log too big to open: once a minute each, with how many there were.
		String what = "BUG in " + where + ": " + t.getClass().getSimpleName();
		synchronized (BUGS) {
			if (BUGS.size() > 200) BUGS.clear();
			long[] seen = BUGS.computeIfAbsent(what, k -> new long[2]);
			seen[1]++;
			if (seen[0] != 0 && now - seen[0] < 60_000) return;
			LogFile.write("BUG in " + where + ": " + t + (seen[1] > 1 ? " (" + seen[1] + " times)" : ""));
			seen[0] = now;
			seen[1] = 0;
		}
	}

	/** Our own bugs lately: what, when it was last logged, and how many since. */
	private static final java.util.Map<String, long[]> BUGS = new java.util.HashMap<>();
}
