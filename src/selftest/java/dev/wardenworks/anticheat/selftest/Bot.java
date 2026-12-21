package dev.wardenworks.anticheat.selftest;

import com.mojang.authlib.GameProfile;
import dev.wardenworks.anticheat.sim.ClientBody;
import dev.wardenworks.anticheat.sim.SimPlayer;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerAbilitiesPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerRotationPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveMobEffectPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateMobEffectPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundChunkBatchReceivedPacket;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerAbilitiesPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
//#if MC >= 1.21.4
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
//#endif
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundSwingPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * A fake player that acts like the vanilla client: same packets, same order inside a tick, same answers to
 * teleports, knockback and pings, with network lag both ways. Its body is moved by the same vanilla code the
 * movement check runs. Scripts press keys and click; cheats change what it does or sends.
 */
final class Bot {
	static final ClientInformation CLIENT = ClientInformation.createDefault();

	record Timed(long at, Packet<?> packet) {
	}

	interface Script {
		void tick(Bot b, int t);
	}

	/** Ways to cheat. All off for a legit bot. */
	static final class Cheats {
		/** Changes the body right after its tick, before anything is sent (fly, speed, step...). */
		@Nullable Consumer<Bot> afterTick;
		/** Claims to be on the ground when this says so. */
		@Nullable Predicate<Bot> groundSpoof;
		/** Claims to be off the ground when this says so (NoFall NoGround, Anti Hunger). */
		@Nullable Predicate<Bot> airSpoof;
		/** Runs before the body's tick (Meteor's TickEvent.Pre and key presses). */
		@Nullable Consumer<Bot> beforeTick;
		/** Changes the position it tells the server (Flight's anti-kick). */
		@Nullable java.util.function.UnaryOperator<Vec3> sentPos;
		/** Changes the keys it tells the server (Sneak packet mode). */
		@Nullable Function<Input, Input> sentInput;
		/** Sends extra packets after the movement packet (out of order clicks). */
		@Nullable Consumer<Bot> afterMove;
		/** Steers the bot's vehicle: where it says the vehicle is this tick. */
		@Nullable Function<Bot, Vec3> vehicle;
		boolean antiKb, noSlow, omniSprint, noSwing, doubleSprint;
		/** Never tells the server it starts sprinting (anti hunger), but still sends the stop. */
		boolean hideSprint;
		/** One extra client tick every this many server ticks (timer). 0 = off. */
		int timerEvery;
		float breakSpeed = 1;
		/** Gives itself this much Haste on its own screen only (a speed mine addon for Meteor does VII). */
		int selfHaste;
		/** Doesn't wait 5 ticks after each block. */
		boolean noDigWait;
		/** Sends this pitch instead of the real one (past straight up or down). */
		@Nullable Float sendPitch;
		/** Keeps sprinting when hungry or blind. */
		boolean keepSprint;
		/** Says it's flying every tick, allowed or not. */
		boolean sayFlying;
		/** Never says it got a chunk batch, so the server stops sending chunks. */
		boolean noChunkAck;
		/** Keeps walking on the real ground in chunks it doesn't have (a real client sees empty air there and falls). */
		boolean noChunkFreeze;
		/** Walks and clicks with a menu open. */
		boolean invWalk;
		/** Like most cheats: afterTick stops for this many ticks after each setback, then starts again. */
		int pauseAfterSetback;
		/** Keeps its own rotation when a teleport sets one. */
		boolean noRotate;
		/** Sees every packet from the server as it's read, before the bot handles it (cheats that react to packets). */
		@Nullable java.util.function.BiConsumer<Bot, Packet<?>> onPacket;
	}

	final String name;
	final MinecraftServer server;
	final BotConnection conn;
	final UUID uuid;
	ServerPlayer player;
	ClientBody body;
	final Cheats cheats = new Cheats();
	Script script = (b, t) -> {
	};
	/** Null: must never be flagged. Otherwise the check that must catch it. */
	@Nullable String expect;
	/** If set: how far above where it joined the server may ever let it get (a cheat must not get through). */
	double maxRise = Double.NaN;
	private double startY;
	/** Highest the server had it, above where it joined. */
	double rose;
	/** Lowest the server had it, below where it joined (negative), and ticks it had it more than 0.6 up. */
	double sunk;
	int highTicks;
	/** Farthest the server had it, sideways from where it joined. */
	double farthest;
	private Vec3 startPos = Vec3.ZERO;
	/** Movement check numbers, read when it leaves. */
	String acStats = "";
	int lastTeleportTick = -1000;
	/** The menu the server opened for us, or -1. */
	int menuId = -1;
	private int menuState;
	final List<String> flags = Collections.synchronizedList(new ArrayList<>());
	/** Chunks it has, like the client's chunk cache. */
	final java.util.Set<Long> chunksGot = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private net.minecraft.resources.@Nullable ResourceKey<net.minecraft.world.level.Level> dimension;
	int frozenTicks;
	final List<String> notes = Collections.synchronizedList(new ArrayList<>());

	// ------------------------------------------------------------ network
	int pingMs;
	int jitterMs;
	private final Random rng;
	private final ConcurrentLinkedQueue<Timed> in = new ConcurrentLinkedQueue<>();
	private final ConcurrentLinkedQueue<Timed> out = new ConcurrentLinkedQueue<>();
	private long inLast, outLast;
	/** Nothing from the bot reaches the server before this (a network stall). */
	volatile long stallUntil;
	/** A connection that loses packets one by one: in the next stall a pong comes in all alone, then nothing for 1.2 s. */
	volatile int lonePong;
	/** Cheat: pongs still go out while it holds the rest. */
	volatile boolean pongsPass;

	// ------------------------------------------------------------ client state
	boolean gotPosition, loaded, dead, kicked, left;
	@Nullable String kickReason;
	int batches, deadTicks, teleports;
	boolean autoRespawn = true;
	Input keys = Input.EMPTY, prevKeys = Input.EMPTY;
	private Input lastSentInput = Input.EMPTY;
	float yaw, pitch;
	private boolean wasSprinting;
	private int sprintTriggerTime, jumpTriggerTime;
	private double xLast, yLast, zLast;
	private float yRotLast, xRotLast;
	private int positionReminder;
	private boolean lastOnGround, lastHc;
	int food = 20;
	private int seq;
	boolean using;
	private ItemStack useStack = ItemStack.EMPTY;
	/** Client ticks since it loaded in. */
	int ticks;
	/** Client ticks run at all, and when the next one is due (System.nanoTime, 0 = not started). */
	long clientTicks, nextTick;
	/** The server moved our vehicle (ClientboundMoveVehiclePacket): the vehicle script takes it from here. */
	@Nullable Vec3 vehicleSetTo;
	private int lastAttack = -100;
	private final IntOpenHashSet rockets = new IntOpenHashSet();
	int vehicleId = -1;
	// this tick
	private boolean flyToggled, flyTo, glideStarted;
	// digging (MultiPlayerGameMode)
	private @Nullable BlockPos digPos;
	private Direction digFace = Direction.UP;
	private float digProgress;
	private int digDelay;
	/** Where entities are on this bot's screen (from the packets it got). */
	private final Int2ObjectOpenHashMap<VecDeltaCodec> seen = new Int2ObjectOpenHashMap<>();

	Bot(MinecraftServer server, String name, int pingMs, int jitterMs) {
		this.server = server;
		this.name = name;
		this.pingMs = pingMs;
		this.jitterMs = jitterMs;
		this.uuid = UUID.nameUUIDFromBytes(("wwbot:" + name).getBytes());
		this.rng = new Random(name.hashCode());
		this.conn = new BotConnection(this);
	}

	// ------------------------------------------------------------ joining and leaving

	void join(ServerLevel level, Vec3 pos, float yaw, float pitch) {
		GameProfile profile = new GameProfile(uuid, name);
		ServerPlayer p = new ServerPlayer(server, level, profile, CLIENT);
		p.snapTo(pos.x, pos.y, pos.z, yaw, pitch);
		SpawnFix.want(uuid, level, pos, yaw, pitch);
		server.getPlayerList().placeNewPlayer(conn, p, CommonListenerCookie.createInitial(profile, false));
		player = server.getPlayerList().getPlayer(uuid);
		dimension = level.dimension();
		server.getConnection().getConnections().add(conn);
		body = new ClientBody(player);
		startY = pos.y;
		startPos = pos;
		this.yaw = yaw;
		this.pitch = pitch;
		BotNet.add(this);
	}

	/** The movement check's time on this bot, and the ticks it checked (set when it leaves). */
	long checkNanos, checkTicks;

	/** Blocks this client still has though the server changed them: the update isn't here yet. */
	private final java.util.HashMap<BlockPos, BlockState> stale = new java.util.HashMap<>();

	/** The server changes a block, and the client keeps the old one until the packet about it gets here. */
	void change(BlockPos pos, BlockState to) {
		BlockState old = level().getBlockState(pos);
		if (old == to) return;
		stale.putIfAbsent(pos.immutable(), old);
		level().setBlock(pos, to, 3);
	}

	/** The same for something that changes a lot of blocks at once, like an explosion. */
	void changes(BlockPos from, BlockPos to, Runnable what) {
		java.util.HashMap<BlockPos, BlockState> before = new java.util.HashMap<>();
		for (BlockPos p : BlockPos.betweenClosed(from, to)) before.put(p.immutable(), level().getBlockState(p));
		what.run();
		before.forEach((p, s) -> {
			if (level().getBlockState(p) != s) stale.putIfAbsent(p, s);
		});
	}

	private void gotBlock(BlockPos pos, BlockState s) {
		if (level().getBlockState(pos) == s) stale.remove(pos);
		else stale.put(pos.immutable(), s);
	}

	/** Swaps the client's old blocks into the world, and back. The bots' ticks run on the server thread, nobody else sees it. */
	private void swapStale() {
		for (var e : stale.entrySet()) {
			BlockPos p = e.getKey();
			var chunk = level().getChunk(p.getX() >> 4, p.getZ() >> 4);
			var section = chunk.getSection(chunk.getSectionIndex(p.getY()));
			e.setValue(section.setBlockState(p.getX() & 15, p.getY() & 15, p.getZ() & 15, e.getValue(), false));
		}
	}

	/** Stands in for Anti-ESP's Paper plugin: it holds block packets until its next tick, and the anti-cheat reads its covered blocks. */
	static final class AntiEsp {
		final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<long[][]> covered = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
		/** Opened up blocks stay covered for this many ticks, until the player got a look at them. */
		int hideTicks;
		private final java.util.ArrayDeque<Packet<?>> held = new java.util.ArrayDeque<>();
		private final java.util.LinkedHashMap<BlockPos, Integer> hidden = new java.util.LinkedHashMap<>();
	}

	@Nullable AntiEsp esp;

	/** Main thread: a packet past the anti-cheat's hook, on its way through Anti-ESP. */
	void passAntiEsp(Packet<?> p) {
		if (esp != null && (p instanceof net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket
				|| p instanceof net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket
				|| p instanceof net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket
				|| p instanceof net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket)) {
			synchronized (esp.held) {
				esp.held.add(p);
			}
			return;
		}
		fromServer(p);
	}

	/** Anti-ESP's own tick: lets the held packets go (new holes still as stone), then shows what the player sees by now. */
	void antiEspTick() {
		if (esp == null || left) return;
		var it = esp.hidden.entrySet().iterator();
		while (it.hasNext()) {
			var e = it.next();
			if (e.getValue() > 0) {
				e.setValue(e.getValue() - 1);
				continue;
			}
			it.remove();
			cover(e.getKey(), false);
			fromServer(new net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket(e.getKey(), level().getBlockState(e.getKey())));
		}
		synchronized (esp.held) {
			Packet<?> p;
			while ((p = esp.held.poll()) != null) {
				if (esp.hideTicks <= 0) {
					fromServer(p);
				} else if (p instanceof net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket b) {
					hideOrSend(b.getPos(), b.getBlockState());
				} else if (p instanceof net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket s) {
					s.runUpdates((pos, st) -> hideOrSend(pos.immutable(), st));
				} else {
					fromServer(p);
				}
			}
		}
	}

	private void hideOrSend(BlockPos pos, BlockState s) {
		if (s.isAir()) {
			cover(pos, true);
			esp.hidden.put(pos, esp.hideTicks - 1);
		} else {
			fromServer(new net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket(pos, s));
		}
	}

	private void cover(BlockPos p, boolean on) {
		long key = (p.getX() >> 4) & 0xFFFFFFFFL | ((long) (p.getZ() >> 4) & 0xFFFFFFFFL) << 32;
		long[][] c = esp.covered.get(key);
		c = c == null ? new long[level().getSectionsCount()][] : c.clone();
		int s = (p.getY() >> 4) - (level().getMinY() >> 4), i = (p.getY() & 15) << 8 | (p.getZ() & 15) << 4 | (p.getX() & 15);
		// sections are never changed in place, like Anti-ESP's
		c[s] = c[s] == null ? new long[64] : c[s].clone();
		if (on) c[s][i >>> 6] |= 1L << i;
		else c[s][i >>> 6] &= ~(1L << i);
		esp.covered.put(key, c);
	}

	void leave() {
		if (left) return;
		left = true;
		var ac = dev.wardenworks.anticheat.core.AntiCheat.of(player);
		if (ac != null) {
			var m = ac.movement;
			checkNanos = m.nanos;
			checkTicks = m.checkedTicks;
			acStats = String.format(java.util.Locale.ROOT, "movement check %.1f us/tick, %d of %d ticks exact, %d over by up to %.4f", m.checkedTicks == 0 ? 0 : m.nanos / 1000.0 / m.checkedTicks,
					m.exactTicks, m.checkedTicks, m.excessTicks, m.maxExcess) + (m.followTicks > 0 ? ", followed " + m.followTicks + " ticks (" + m.followNote + ")" : "") + (frozenTicks > 0 ? ", waited for chunks " + frozenTicks + " ticks at " + body.p.blockPosition().toShortString() + " (" + chunksGot.size() + " chunks)" : "") + (m.allowNotes.isEmpty() ? "" : "\n      allowed: " + String.join("\n      allowed: ", m.allowNotes));
		}
		conn.disconnect(Component.literal("test done"));
		BotNet.remove(this);
	}

	ServerLevel level() {
		return dev.wardenworks.anticheat.platform.V.level(player);
	}

	// ------------------------------------------------------------ network

	private long oneWay() {
		long ms = pingMs / 2 + (jitterMs > 0 ? rng.nextInt(jitterMs + 1) : 0);
		return ms * 1_000_000L;
	}

	/** Any thread: the server sent a packet to this bot. */
	int received;

	synchronized void fromServer(Packet<?> p) {
		received++;
		long at = Math.max(inLast, System.nanoTime() + oneWay());
		inLast = at;
		in.add(new Timed(at, p));
	}

	/** Bot sends a packet; it reaches the server after the lag. */
	void send(Packet<?> p) {
		long at;
		synchronized (this) {
			at = Math.max(outLast, System.nanoTime() + oneWay());
			outLast = at;
		}
		out.add(new Timed(at, p));
	}

	/** Bot network thread: hands over what has arrived. */
	void deliver(long now) {
		if (now < stallUntil) {
			if (!pongsPass) return;
			for (var it = out.iterator(); it.hasNext();) {
				Timed t = it.next();
				if (t.at > now) break;
				if (!(t.packet instanceof net.minecraft.network.protocol.common.ServerboundPongPacket)) continue;
				it.remove();
				conn.arrive(t.packet);
			}
			return;
		}
		Timed t;
		while ((t = out.peek()) != null && t.at <= now) {
			if (lonePong == 1 && t.packet instanceof net.minecraft.network.protocol.common.ServerboundPongPacket) {
				lonePong = 2;
				stallUntil = now + 400_000_000L;
				return;
			}
			out.poll();
			if (lonePong == 2) {
				lonePong = 0;
				stallUntil = now + 1_200_000_000L;
				conn.arrive(t.packet);
				return;
			}
			try {
				conn.arrive(t.packet);
			} catch (Throwable e) {
				notes.add("error delivering " + t.packet.type().id() + ": " + e);
			}
		}
	}

	// ------------------------------------------------------------ the client tick

	/**
	 * Runs the client ticks that are due by the wall clock, 20 a second like a real client (not tied to server
	 * ticks). After a stall it catches up at most 10 at once and drops the rest, like vanilla.
	 */
	void runDueTicks(long now) {
		if (nextTick == 0) nextTick = now;
		if (now < nextTick) return;
		// DeltaTracker counts every tick that was due, Minecraft.runTick runs 10 of them and the rest never happen
		int due = (int) Math.min(Integer.MAX_VALUE, (now - nextTick) / 50_000_000L + 1);
		nextTick += due * 50_000_000L;
		for (int n = 0; n < Math.min(10, due); n++) {
			clientTick();
			clientTicks++;
			if (cheats.timerEvery > 0 && clientTicks % cheats.timerEvery == 0) clientTick();
		}
	}

	/** One client tick (Minecraft.tick): packets, keys and clicks, the player tick, then the tick end. */
	void clientTick() {
		if (left || kicked) return;
		if (player != null && !dead) {
			if (!Double.isNaN(maxRise) && player.getY() - startY > maxRise && rose <= maxRise)
				notes.add(0, String.format(java.util.Locale.ROOT, "tick %d: server has it %.3f up at %.3f %.3f %.3f, %s", ticks, player.getY() - startY,
						player.getX(), player.getY(), player.getZ(), dev.wardenworks.anticheat.core.AntiCheat.of(player.connection).describe()));
			rose = Math.max(rose, player.getY() - startY);
			sunk = Math.min(sunk, player.getY() - startY);
			if (player.getY() - startY > 0.6) highTicks++;
			farthest = Math.max(farthest, Math.sqrt(Mth.square(player.getX() - startPos.x) + Mth.square(player.getZ() - startPos.z)));
		}
		long now = System.nanoTime();
		Timed t;
		while ((t = in.peek()) != null && t.at <= now) {
			in.poll();
			try {
				handle(t.packet);
			} catch (Throwable e) {
				notes.add("error handling " + t.packet.type().id() + ": " + e);
			}
			if (kicked) return;
		}
		// Paper sends chunks without batch packets, so the chunk under the player counts too
		if (!loaded && gotPosition && (batches > 0 || body != null && chunksGot.contains(net.minecraft.world.level.ChunkPos.asLong(body.p.getBlockX() >> 4, body.p.getBlockZ() >> 4))) && !dead) {
			//#if MC >= 1.21.4
			send(new ServerboundPlayerLoadedPacket());
			//#endif
			loaded = true;
		}
		if (dead) {
			if (++deadTicks == 20 && autoRespawn) send(new ServerboundClientCommandPacket(ServerboundClientCommandPacket.Action.PERFORM_RESPAWN));
		} else if (loaded) {
			playTick();
		}
		send(ServerboundClientTickEndPacket.INSTANCE);
	}

	private void playTick() {
		prevKeys = keys;
		flyToggled = glideStarted = false;
		// Minecraft.handleKeybinds: the script presses keys and clicks here
		script.tick(this, ticks);
		// with a screen open the vanilla client reads no keys
		if (menuId >= 0 && !cheats.invWalk) keys = Input.EMPTY;
		continueDigging();
		SimPlayer s = body.p;
		s.setYRot(yaw);
		s.setXRot(pitch);
		// A real client keeps ticking in a chunk it wasn't sent, falling through the empty air it sees there. Our
		// body only knows the real world, so a legit bot waits for the chunk instead (the client test covers the rest).
		boolean frozen = !cheats.noChunkFreeze && !chunksGot.contains(net.minecraft.world.level.ChunkPos.asLong(s.getBlockX() >> 4, s.getBlockZ() >> 4));
		if (frozen) {
			frozenTicks++;
		} else if (vehicleId >= 0) {
			rideTick();
		} else {
			moveTick(s);
		}
		ticks++;
	}

	/** The world border it was sent (size 0: none yet, then it has the world's). */
	private double borderX, borderZ, borderSize;
	/** It has no border at all, and the server doesn't know. */
	boolean noBorder;

	private void moveTick(SimPlayer s) {
		body.equipment(player);
		body.using(using && !cheats.noSlow, useStack);
		SimPlayer.Plan plan = body.plan;
		plan.keys = keys;
		plan.prevKeys = prevKeys;
		plan.attackSlow = false;
		plan.sprintRule = this::sprintRule;
		plan.flyRule = this::flyRule;
		plan.glideRule = this::glideRule;
		boolean flyingBefore = s.getAbilities().flying;
		Vec3 posBefore = s.position();
		double vyBefore = s.getDeltaMovement().y;
		boolean groundBefore = s.onGround();
		if (cheats.beforeTick != null && ticks - lastTeleportTick > cheats.pauseAfterSetback) cheats.beforeTick.accept(this);
		swapStale();
		s.border = noBorder ? dev.wardenworks.anticheat.world.ClientBorder.NONE : borderSize <= 0 ? null : new double[] {Math.floor(borderX - borderSize / 2),
				Math.floor(borderZ - borderSize / 2), Math.ceil(borderX + borderSize / 2), Math.ceil(borderZ + borderSize / 2)};
		if (java.util.Arrays.equals(s.border, dev.wardenworks.anticheat.world.ClientBorder.of(s.level()))) s.border = null;
		try {
			body.tick();
		} finally {
			swapStale();
		}
		boolean landedStop = flyingBefore && !s.getAbilities().flying && !flyToggled;
		if (cheats.afterTick != null && ticks - lastTeleportTick > cheats.pauseAfterSetback) cheats.afterTick.accept(this);
		remember(s, posBefore, vyBefore, groundBefore);
		// sent from inside aiStep
		if (flyToggled) sendAbilities(flyTo);
		if (glideStarted) send(new ServerboundPlayerCommandPacket(player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
		if (landedStop) sendAbilities(false);
		if (cheats.sayFlying) sendAbilities(true);
		// LocalPlayer.tick after super.tick()
		Input sentKeys = cheats.sentInput != null ? cheats.sentInput.apply(keys) : keys;
		if (!sentKeys.equals(lastSentInput)) {
			send(new ServerboundPlayerInputPacket(sentKeys));
			lastSentInput = sentKeys;
		}
		sendPosition(s);
		if (cheats.afterMove != null) cheats.afterMove.accept(this);
		// firework rockets tick after the player and pull it
		for (int i = 0; i < rockets.size(); i++) body.boost();
	}

	private void rideTick() {
		if (!keys.equals(lastSentInput)) {
			send(new ServerboundPlayerInputPacket(keys));
			lastSentInput = keys;
		}
		send(new ServerboundMovePlayerPacket.Rot(yaw, pitch, false, false));
		if (cheats.vehicle != null) {
			Vec3 v = cheats.vehicle.apply(this);
			//#if MC >= 1.21.4
			if (v != null) send(new ServerboundMoveVehiclePacket(v, yaw, pitch, false));
			//#else
			if (v != null) {
				// 1.21.3 only builds this packet from an entity: read it from the bytes it would send
				net.minecraft.network.FriendlyByteBuf buf = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
				buf.writeDouble(v.x).writeDouble(v.y).writeDouble(v.z).writeFloat(yaw).writeFloat(pitch);
				send(ServerboundMoveVehiclePacket.STREAM_CODEC.decode(buf));
			}
			//#endif
		}
		sendSprint(false);
	}

	private void sendAbilities(boolean flying) {
		Abilities a = new Abilities();
		a.flying = flying;
		send(new ServerboundPlayerAbilitiesPacket(a));
	}

	private void sendSprint(boolean sprint) {
		if (sprint != wasSprinting) {
			if (!(cheats.hideSprint && sprint)) send(new ServerboundPlayerCommandPacket(player,
					sprint ? ServerboundPlayerCommandPacket.Action.START_SPRINTING : ServerboundPlayerCommandPacket.Action.STOP_SPRINTING));
			if (cheats.doubleSprint && sprint) send(new ServerboundPlayerCommandPacket(player, ServerboundPlayerCommandPacket.Action.START_SPRINTING));
			wasSprinting = sprint;
		}
	}

	/** LocalPlayer.sendPosition */
	private void sendPosition(SimPlayer s) {
		sendSprint(s.isSprinting());
		boolean ground = s.onGround();
		if (cheats.groundSpoof != null && cheats.groundSpoof.test(this)) ground = true;
		if (cheats.airSpoof != null && cheats.airSpoof.test(this)) ground = false;
		boolean hc = s.horizontalCollision;
		float sentPitch = cheats.sendPitch != null ? cheats.sendPitch : s.getXRot();
		double dx = s.getX() - xLast, dy = s.getY() - yLast, dz = s.getZ() - zLast;
		double dyaw = s.getYRot() - yRotLast, dpitch = sentPitch - xRotLast;
		positionReminder++;
		boolean pos = Mth.lengthSquared(dx, dy, dz) > Mth.square(2.0E-4) || positionReminder >= 20;
		boolean rot = dyaw != 0.0 || dpitch != 0.0;
		Vec3 at = cheats.sentPos != null && pos ? cheats.sentPos.apply(s.position()) : s.position();
		if (pos && rot) send(posRot(at, s.getYRot(), sentPitch, ground, hc));
		else if (pos) send(pos(at, ground, hc));
		else if (rot) send(new ServerboundMovePlayerPacket.Rot(s.getYRot(), sentPitch, ground, hc));
		else if (lastOnGround != ground || lastHc != hc) send(new ServerboundMovePlayerPacket.StatusOnly(ground, hc));
		if (pos) {
			xLast = s.getX();
			yLast = s.getY();
			zLast = s.getZ();
			positionReminder = 0;
		}
		if (rot) {
			yRotLast = s.getYRot();
			xRotLast = sentPitch;
		}
		lastOnGround = ground;
		lastHc = hc;
	}

	// ------------------------------------------------------------ vanilla client rules (LocalPlayer.aiStep)

	private static boolean forward(Input in) {
		return in.forward() && !in.backward();
	}

	private boolean sprintPossible(SimPlayer s, boolean ignoreShallowWater) {
		if (cheats.keepSprint) return !s.isPassenger();
		return !s.hasEffect(MobEffects.BLINDNESS) && !s.isPassenger() && (food > 6 || s.getAbilities().mayfly)
				&& (ignoreShallowWater || !(s.isInWater() && !s.isUnderWater()));
	}

	private boolean sprintRule(SimPlayer s) {
		if (cheats.omniSprint) return keys.forward() || keys.backward() || keys.left() || keys.right();
		if (sprintTriggerTime > 0) sprintTriggerTime--;
		boolean wasForward = forward(prevKeys);
		if (keys.shift() || body.useBlocksSprint() && !s.isPassenger() || keys.backward()) sprintTriggerTime = 0;
		boolean sprinting = s.isSprinting();
		boolean canStart = !sprinting && forward(keys) && sprintPossible(s, s.getAbilities().flying) && !body.useBlocksSprint()
				&& (!s.isFallFlying() || s.isUnderWater()) && (!(s.isCrouching() || s.isVisuallyCrawling()) || s.isUnderWater());
		if (canStart) {
			if (!wasForward) {
				if (sprintTriggerTime > 0) sprinting = true;
				else sprintTriggerTime = 7;
			}
			if (keys.sprint()) sprinting = true;
		}
		if (sprinting) {
			if (s.isSwimming()) {
				if (!sprintPossible(s, true) || !s.isInWater() || !forward(keys) && !s.onGround() && !keys.shift()) sprinting = false;
			} else if (!sprintPossible(s, s.getAbilities().flying) || !forward(keys) || s.horizontalCollision && !s.minorHorizontalCollision) {
				sprinting = false;
			}
		}
		return sprinting;
	}

	private SimPlayer.Fly flyRule(SimPlayer s) {
		SimPlayer.Fly r = SimPlayer.Fly.NONE;
		Abilities ab = s.getAbilities();
		if (ab.mayfly && !s.isSpectator() && !prevKeys.jump() && keys.jump()) {
			if (jumpTriggerTime == 0) {
				jumpTriggerTime = 7;
			} else if (!s.isSwimming() && vehicleId < 0) {
				flyToggled = true;
				flyTo = !ab.flying;
				r = flyTo ? SimPlayer.Fly.ON : SimPlayer.Fly.OFF;
				jumpTriggerTime = 0;
			}
		}
		if (jumpTriggerTime > 0) jumpTriggerTime--;
		return r;
	}

	private boolean glideRule(SimPlayer s) {
		if (keys.jump() && !flyToggled && !prevKeys.jump() && !s.onClimbable() && s.tryToStartFallFlying()) {
			glideStarted = true;
			return true;
		}
		return false;
	}

	// ------------------------------------------------------------ packets from the server

	private boolean self(int id) {
		return player != null && id == player.getId();
	}

	private void handle(Packet<?> packet) {
		if (cheats.onPacket != null && !(packet instanceof ClientboundBundlePacket)) cheats.onPacket.accept(this, packet);
		switch (packet) {
			case ClientboundBundlePacket b -> {
				for (Packet<?> sub : b.subPackets()) handle(sub);
			}
			case ClientboundPingPacket p -> send(new ServerboundPongPacket(p.getId()));
			case ClientboundKeepAlivePacket k -> send(new ServerboundKeepAlivePacket(k.getId()));
			case ClientboundChunkBatchFinishedPacket c -> {
				batches++;
				if (!cheats.noChunkAck) send(new ServerboundChunkBatchReceivedPacket(20.0F));
			}
			case net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket ch -> chunksGot.add(net.minecraft.world.level.ChunkPos.asLong(ch.getX(), ch.getZ()));
			case net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket fc -> chunksGot.remove(net.minecraft.world.level.ChunkPos.asLong(dev.wardenworks.anticheat.platform.V.x(fc.pos()), dev.wardenworks.anticheat.platform.V.z(fc.pos())));
			case net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket b -> gotBlock(b.getPos(), b.getBlockState());
			case net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket s -> s.runUpdates(this::gotBlock);
			case ClientboundPlayerPositionPacket t -> teleport(t);
			case ClientboundPlayerRotationPacket r -> {
				SimPlayer s = body.p;
				//#if MC >= 1.21.9
				PositionMoveRotation now = PositionMoveRotation.of(s);
				PositionMoveRotation to = PositionMoveRotation.calculateAbsolute(now, now.withRotation(r.yRot(), r.xRot()),
						net.minecraft.world.entity.Relative.rotation(r.relativeY(), r.relativeX()));
				yaw = to.yRot();
				pitch = to.xRot();
				//#else
				yaw = r.yRot();
				pitch = r.xRot();
				//#endif
				s.setYRot(yaw);
				s.setXRot(pitch);
				send(new ServerboundMovePlayerPacket.Rot(yaw, pitch, false, false));
			}
			case ClientboundSetEntityMotionPacket m -> {
				if (self(dev.wardenworks.anticheat.platform.V.motionId(m)) && !cheats.antiKb) {
					Vec3 mv = dev.wardenworks.anticheat.platform.V.motion(m);
					body.p.setDeltaMovement(mv);
				}
			}
			case ClientboundExplodePacket e -> e.playerKnockback().ifPresent(v -> {
				if (!cheats.antiKb) body.p.addDeltaMovement(v);
			});
			case ClientboundUpdateAttributesPacket u -> {
				if (self(u.getEntityId())) {
					body.attributes(u);
					got.append(String.format(java.util.Locale.ROOT, " [got attributes, speed now %.4f]",
							body.p.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED)));
				}
			}
			case ClientboundPlayerAbilitiesPacket a -> body.abilities(a);
			case ClientboundUpdateMobEffectPacket e -> {
				if (self(e.getEntityId())) body.effect(e);
			}
			case ClientboundRemoveMobEffectPacket e -> {
				if (self(e.entityId())) body.effectRemoved(e.effect());
			}
			case net.minecraft.network.protocol.game.ClientboundEntityEventPacket e -> entityEvent(dev.wardenworks.anticheat.platform.Priv.entityId(e), e.getEventId());
			case ClientboundSetEntityDataPacket d -> {
				int[] hook = hooks.get(d.id());
				if (hook != null) for (var v : d.packedItems()) if (v.id() >= 8 && v.value() instanceof Integer i) hook[1] = i - 1;
				if (self(d.id())) {
					body.data(d.packedItems());
					got.append(" [got data, sprint flag now " + body.p.isSprinting() + "]");
					for (var v : d.packedItems()) {
						if (v.id() == ClientBody.livingFlagsId() && v.value() instanceof Byte f && (f & 1) == 0 && using) {
							// the server finished or stopped the item use
							using = false;
							useStack = ItemStack.EMPTY;
						} else if (v.id() == ClientBody.livingFlagsId() && v.value() instanceof Byte f && (f & 1) != 0 && !using) {
							// LocalPlayer.onSyncedDataUpdated: the server says using, so the client starts again (a late
							// "not using" from the last use can stop it for a tick when the server lags)
							using = true;
							useStack = player.getItemInHand((f & 2) != 0 ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND).copy();
						}
					}
				}
			}
			case ClientboundGameEventPacket g -> {
				if (g.getEvent() == ClientboundGameEventPacket.CHANGE_GAME_MODE) body.gameMode(GameType.byId((int) g.getParam()));
			}
			case ClientboundSetHealthPacket h -> {
				food = h.getFood();
				if (h.getHealth() <= 0 && !dead) {
					dead = true;
					deadTicks = 0;
				}
			}
			case net.minecraft.network.protocol.game.ClientboundInitializeBorderPacket w -> {
				borderX = w.getNewCenterX();
				borderZ = w.getNewCenterZ();
				borderSize = w.getNewSize();
			}
			case net.minecraft.network.protocol.game.ClientboundSetBorderCenterPacket w -> {
				borderX = w.getNewCenterX();
				borderZ = w.getNewCenterZ();
			}
			case net.minecraft.network.protocol.game.ClientboundSetBorderSizePacket w -> borderSize = w.getSize();
			case ClientboundRespawnPacket r -> {
				// a new world only when the dimension changes; otherwise the client keeps its chunks
				if (dimension != null && r.commonPlayerSpawnInfo().dimension() != dimension) chunksGot.clear();
				dimension = r.commonPlayerSpawnInfo().dimension();
				respawned();
			}
			case net.minecraft.network.protocol.game.ClientboundOpenScreenPacket o -> {
				menuId = o.getContainerId();
				// Minecraft.setScreen lets go of every key
				keys = Input.EMPTY;
			}
			case net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket c -> menuState = c.stateId();
			case net.minecraft.network.protocol.game.ClientboundContainerClosePacket c -> menuId = -1;
			case ClientboundAddEntityPacket a -> {
				VecDeltaCodec c = new VecDeltaCodec();
				c.setBase(new Vec3(a.getX(), a.getY(), a.getZ()));
				seen.put(a.getId(), c);
				if (a.getType() == EntityType.FISHING_BOBBER) hooks.put(a.getId(), new int[] {a.getData(), -1});
				if (a.getType() == EntityType.FIREWORK_ROCKET && level().getEntity(a.getId()) instanceof FireworkRocketEntity r
						&& dev.wardenworks.anticheat.platform.Priv.attachedTo(r) == player) {
					rockets.add(a.getId());
				}
			}
			case ClientboundRemoveEntitiesPacket r -> {
				for (int id : r.getEntityIds()) {
					rockets.remove(id);
					seen.remove(id);
					hooks.remove(id);
				}
			}
			case ClientboundMoveEntityPacket m -> {
				VecDeltaCodec c = seen.get(dev.wardenworks.anticheat.platform.Priv.entityId(m));
				if (c != null && m.hasPosition()) c.setBase(c.decode(m.getXa(), m.getYa(), m.getZa()));
			}
			case ClientboundTeleportEntityPacket tp -> {
				VecDeltaCodec c = seen.get(tp.id());
				if (c != null) {
					Vec3 base = c.getBase();
					c.setBase(PositionMoveRotation.calculateAbsolute(new PositionMoveRotation(base, Vec3.ZERO, 0, 0), tp.change(), tp.relatives()).position());
				}
			}
			case ClientboundEntityPositionSyncPacket ps -> {
				VecDeltaCodec c = seen.get(ps.id());
				if (c != null) c.setBase(ps.values().position());
			}
			case ClientboundSetPassengersPacket p -> {
				boolean on = false;
				for (int id : p.getPassengers()) on |= self(id);
				if (on) vehicleId = p.getVehicle();
				else if (p.getVehicle() == vehicleId) vehicleId = -1;
			}
			case ClientboundMoveVehiclePacket v -> {
				//#if MC >= 1.21.4
				Vec3 to = v.position();
				//#else
				Vec3 to = new Vec3(v.getX(), v.getY(), v.getZ());
				//#endif
				notes.add("vehicle put back to " + to);
				vehicleSetTo = to;
			}
			case ClientboundDisconnectPacket d -> {
				kicked = true;
				kickReason = d.reason().getString();
			}
			default -> {
			}
		}
	}

	/** Fishing hooks on this client: who threw it, and what it's stuck in. */
	private final Int2ObjectOpenHashMap<int[]> hooks = new Int2ObjectOpenHashMap<>();
	/** Times it got pulled by a rod or thrown by a roar. */
	int selfPushes;

	/** What the client does to itself on an entity event: FishingHook.pullEntity and Ravager.applyRoarKnockbackClient. */
	private void entityEvent(int id, byte event) {
		SimPlayer s = body.p;
		VecDeltaCodec c = seen.get(id);
		if (event == 31 && hooks.containsKey(id) && self(hooks.get(id)[1])) {
			VecDeltaCodec o = seen.get(hooks.get(id)[0]);
			if (o == null || cheats.antiKb) return;
			Vec3 at = o.getBase();
			s.setDeltaMovement(s.getDeltaMovement().add((at.x - s.getX()) * 0.1, (at.y - s.getY(0.8)) * 0.1, (at.z - s.getZ()) * 0.1));
			selfPushes++;
		}
		//#if MC >= 1.21.6
		if (event == 69 && c != null && level().getEntity(id) instanceof net.minecraft.world.entity.monster.Ravager r && !cheats.antiKb) {
			Vec3 at = c.getBase();
			if (!r.getDimensions(r.getPose()).makeBoundingBox(at).inflate(4).intersects(s.getBoundingBox())) return;
			double dx = s.getX() - at.x, dz = s.getZ() - at.z, f = Math.max(dx * dx + dz * dz, 0.001);
			s.push(dx / f * 4.0, 0.2, dz / f * 4.0);
			selfPushes++;
		}
		//#endif
	}

	/** ClientPacketListener.handleMovePlayer */
	private void teleport(ClientboundPlayerPositionPacket t) {
		SimPlayer s = body.p;
		if (vehicleId < 0) {
			PositionMoveRotation now = PositionMoveRotation.of(s);
			PositionMoveRotation r = PositionMoveRotation.calculateAbsolute(now, t.change(), t.relatives());
			s.setPos(r.position());
			s.setDeltaMovement(r.deltaMovement());
			if (!cheats.noRotate) {
				s.setYRot(r.yRot());
				s.setXRot(r.xRot());
			}
			PositionMoveRotation old = PositionMoveRotation.calculateAbsolute(new PositionMoveRotation(s.oldPosition(), Vec3.ZERO, s.yRotO, s.xRotO),
					t.change(), t.relatives());
			s.setOldPosAndRot(old.position(), cheats.noRotate ? s.yRotO : old.yRot(), cheats.noRotate ? s.xRotO : old.xRot());
			yaw = s.getYRot();
			pitch = s.getXRot();
		}
		if (gotPosition) {
			teleports++;
			lastTeleportTick = ticks;
		}
		gotPosition = true;
		send(new ServerboundAcceptTeleportationPacket(t.id()));
		send(new ServerboundMovePlayerPacket.PosRot(s.getX(), s.getY(), s.getZ(), s.getYRot(), s.getXRot(), false, false));
	}

	/** The client makes a new player object after a respawn. */
	private void respawned() {
		player = server.getPlayerList().getPlayer(uuid);
		if (player == null) return;
		body = new ClientBody(player);
		// a new LocalPlayer has full food until the server sends the real food again
		food = 20;
		loaded = false;
		gotPosition = false;
		dead = false;
		wasSprinting = false;
		lastSentInput = Input.EMPTY;
		xLast = yLast = zLast = 0;
		yRotLast = xRotLast = 0;
		positionReminder = 0;
		lastOnGround = lastHc = false;
		using = false;
		useStack = ItemStack.EMPTY;
		rockets.clear();
		digPos = null;
		vehicleId = -1;
	}

	// ------------------------------------------------------------ what scripts use

	void press(boolean forward, boolean back, boolean left, boolean right, boolean jump, boolean shift, boolean sprint) {
		keys = new Input(forward, back, left, right, jump, shift, sprint);
	}

	void stop() {
		keys = Input.EMPTY;
	}

	Vec3 eye() {
		return body.p.getEyePosition();
	}

	/** Where the bot's client has this entity (last position it was sent). */
	@Nullable Vec3 seenAt(Entity e) {
		VecDeltaCodec c = seen.get(e.getId());
		return c == null ? null : c.getBase();
	}

	void lookAt(Vec3 target) {
		Vec3 d = target.subtract(eye());
		double h = Math.sqrt(d.x * d.x + d.z * d.z);
		yaw = Mth.wrapDegrees((float) (Mth.atan2(d.z, d.x) * Mth.RAD_TO_DEG) - 90.0F);
		pitch = Mth.clamp((float) (-(Mth.atan2(d.y, h) * Mth.RAD_TO_DEG)), -90.0F, 90.0F);
	}

	/** Looks at the middle of an entity where this client sees it. */
	void lookAt(Entity e) {
		Vec3 at = seenAt(e);
		if (at == null) at = e.position();
		lookAt(at.add(0, e.getBbHeight() / 2, 0));
	}

	void swing() {
		send(new ServerboundSwingPacket(InteractionHand.MAIN_HAND));
	}

	/** Left click on an entity: the hit, then the swing (Minecraft.startAttack). */
	void attack(Entity target) {
		//#if MC >= 26.1
		send(new net.minecraft.network.protocol.game.ServerboundAttackPacket(target.getId()));
		//#else
		send(ServerboundInteractPacket.createAttackPacket(target, body.p.isShiftKeyDown()));
		//#endif
		if (!cheats.noSwing) swing();
		lastAttack = ticks;
		attacksSent++;
	}

	int attacksSent;

	int ticksSinceAttack() {
		return ticks - lastAttack;
	}

	/** Right click with an item. If it's something you hold down (food, bow, shield), the bot starts using it. */
	void useItem(boolean holds) {
		send(new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, ++seq, yaw, pitch));
		// Consumable.canConsume: food only when hungry (or always-edible food)
		var foodProps = player.getMainHandItem().get(net.minecraft.core.component.DataComponents.FOOD);
		if (foodProps != null && food >= 20 && !foodProps.canAlwaysEat() && !player.getAbilities().invulnerable) return;
		if (holds) {
			using = true;
			useStack = player.getMainHandItem().copy();
		}
	}

	void release() {
		send(new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM, BlockPos.ZERO, Direction.DOWN));
		using = false;
		useStack = ItemStack.EMPTY;
	}

	/** Right click on a block face at a spot on it, then the swing. */
	void useOn(BlockPos pos, Direction face, Vec3 at) {
		send(new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND, new BlockHitResult(at, face, pos, false), ++seq));
		swing();
	}

	/** Right click on what the crosshair is on, as the client picked it. */
	void useOn(BlockHitResult hit) {
		send(new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND, hit, ++seq));
		swing();
	}

	/** The look direction for this yaw and pitch, with vanilla's own math (Entity.calculateViewVector). */
	Vec3 look() {
		float h = pitch * (float) (Math.PI / 180.0), i = -yaw * (float) (Math.PI / 180.0);
		float j = Mth.cos(i), k = Mth.sin(i), l = Mth.cos(h), m = Mth.sin(h);
		return new Vec3(k * l, -m, j * l);
	}

	/**
	 * The block the crosshair is on (Minecraft.tick picks before the keys, from where the player is now, with the
	 * rotation it will send this tick). Null if nothing is in reach or an entity is in front of it.
	 */
	@Nullable BlockHitResult pickBlock() {
		SimPlayer s = body.p;
		Vec3 eye = s.getEyePosition(), dir = look();
		double range = player.blockInteractionRange();
		BlockHitResult hit = level().clip(new net.minecraft.world.level.ClipContext(eye, eye.add(dir.scale(range)),
				net.minecraft.world.level.ClipContext.Block.OUTLINE, net.minecraft.world.level.ClipContext.Fluid.NONE, s));
		if (hit.getType() != net.minecraft.world.phys.HitResult.Type.BLOCK) return null;
		double far = eye.distanceTo(hit.getLocation());
		net.minecraft.world.phys.AABB around = new net.minecraft.world.phys.AABB(eye, eye.add(dir.scale(far))).inflate(1);
		for (net.minecraft.world.entity.Entity e : level().getEntities(player, around, e -> !e.isSpectator() && e.isPickable())) {
			var in = e.getBoundingBox().inflate(e.getPickRadius()).clip(eye, eye.add(dir.scale(far)));
			if (in.isPresent()) return null;
		}
		return hit;
	}

	private int held;

	/** A hotbar key: the slot packet goes out with the next click, and only when it changed. */
	void hold(int slot) {
		if (slot == held) return;
		held = slot;
		slot(slot);
	}

	/** A left click on a slot of the open menu. */
	void click(int slot) {
		if (menuId < 0) return;
		send(clickPacket(menuId, menuState, slot, 0, net.minecraft.world.inventory.ClickType.PICKUP));
	}

	/** A click in a container, the player's own inventory (0) too, whether or not a screen could be open. */
	void invClick(int containerId, int slot, int button, net.minecraft.world.inventory.ClickType type) {
		send(clickPacket(containerId, menuState, slot, button, type));
	}

	/** A container click with nothing claimed about the items. */
	static net.minecraft.network.protocol.game.ServerboundContainerClickPacket clickPacket(int containerId, int state, int slot, int button,
			net.minecraft.world.inventory.ClickType type) {
		//#if MC >= 1.21.5
		return new net.minecraft.network.protocol.game.ServerboundContainerClickPacket(containerId, state, (short) slot, (byte) button, type,
				new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>(), net.minecraft.network.HashedStack.EMPTY);
		//#else
		return new net.minecraft.network.protocol.game.ServerboundContainerClickPacket(containerId, state, slot, button, type,
				net.minecraft.world.item.ItemStack.EMPTY, new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>());
		//#endif
	}

	static ServerboundMovePlayerPacket pos(Vec3 at, boolean ground, boolean hc) {
		//#if MC >= 1.21.5
		return new ServerboundMovePlayerPacket.Pos(at, ground, hc);
		//#else
		return new ServerboundMovePlayerPacket.Pos(at.x, at.y, at.z, ground, hc);
		//#endif
	}

	static ServerboundMovePlayerPacket posRot(Vec3 at, float yaw, float pitch, boolean ground, boolean hc) {
		//#if MC >= 1.21.5
		return new ServerboundMovePlayerPacket.PosRot(at, yaw, pitch, ground, hc);
		//#else
		return new ServerboundMovePlayerPacket.PosRot(at.x, at.y, at.z, yaw, pitch, ground, hc);
		//#endif
	}

	/** Closing the inventory screen (the client says so for its own inventory too). */
	void closeInventory() {
		send(new net.minecraft.network.protocol.game.ServerboundContainerClosePacket(0));
	}

	/** The F key. */
	void swapHands() {
		send(new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN));
	}

	/** The Q key: drops one, then the swing (Minecraft.handleKeybinds). */
	void drop() {
		send(new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.DROP_ITEM, BlockPos.ZERO, Direction.DOWN));
		swing();
	}

	/** Just the "finished breaking" packet for a spot, with no start. */
	void stopDig(BlockPos pos, Direction face) {
		send(new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, pos, face, ++seq));
	}

	void closeMenu() {
		if (menuId < 0) return;
		send(new net.minecraft.network.protocol.game.ServerboundContainerClosePacket(menuId));
		menuId = -1;
	}

	/** The next block change sequence number, for packets a script builds itself. */
	int nextSeq() {
		return ++seq;
	}

	void slot(int slot) {
		send(new ServerboundSetCarriedItemPacket(slot));
	}

	/** Left click on a block (MultiPlayerGameMode.startDestroyBlock). Keeps digging every tick until it breaks. */
	void startDig(BlockPos pos, Direction face) {
		send(new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, pos, face, ++seq));
		BlockState st = level().getBlockState(pos);
		if (digSpeed(st, pos) < 1.0F) {
			digPos = pos;
			digFace = face;
			digProgress = 0;
		}
		swing();
	}

	/** The next block with the button still held (continueDestroyBlock starts it): no progress yet that tick. */
	void holdDig(BlockPos pos, Direction face) {
		startDig(pos, face);
		heldStart = true;
	}

	private boolean heldStart;

	/** Dig progress a tick, with the effects and tool efficiency this client knows of (the server may be ahead). */
	private float digSpeed(BlockState st, BlockPos pos) {
		float tool = player.getMainHandItem().getDestroySpeed(st);
		return (float) (st.getDestroyProgress(player, level(), pos) * digFactor(body.p, tool, cheats.selfHaste) / digFactor(player, tool, 0)) * cheats.breakSpeed;
	}

	private static double digFactor(net.minecraft.world.entity.player.Player p, float tool, int haste) {
		double f = tool > 1 ? tool + p.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.MINING_EFFICIENCY) : tool;
		if (net.minecraft.world.effect.MobEffectUtil.hasDigSpeed(p)) haste = Math.max(haste, net.minecraft.world.effect.MobEffectUtil.getDigSpeedAmplification(p) + 1);
		f *= 1 + 0.2 * haste;
		var tired = p.getEffect(dev.wardenworks.anticheat.platform.Fx.MINING_FATIGUE);
		if (tired != null) f *= tired.getAmplifier() == 0 ? 0.3 : tired.getAmplifier() == 1 ? 0.09 : 0.0027;
		return f;
	}

	/** Progressing on a block right now, or started one in the wait after the last. */
	boolean midDig() {
		return digPos != null;
	}

	private int brokeTick = -1000;

	/** Our client took this block away already, the server just doesn't know yet. */
	boolean brokeLately(BlockPos p) {
		return p.equals(memPos) && digPos == null && ticks - brokeTick <= 2 + pingMs / 50;
	}

	boolean digging() {
		return digPos != null || digDelay > 0;
	}

	/** The spot the client remembers digging (MultiPlayerGameMode.destroyBlockPos) after it stopped or finished. */
	private @Nullable BlockPos memPos;
	private Direction memFace = Direction.NORTH;

	/** Looks away mid-dig (MultiPlayerGameMode.stopDestroyBlock): sends the abort and keeps the spot. */
	void abortDig() {
		if (digPos == null) return;
		send(new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK, digPos, Direction.DOWN));
		memPos = digPos;
		memFace = digFace;
		digPos = null;
	}

	/** Points at the remembered spot again with the button held: digs it from 0 and finishes with no new start. */
	void resumeDig() {
		if (memPos == null) return;
		digPos = memPos;
		digFace = memFace;
		digProgress = 0;
	}

	/** MultiPlayerGameMode.continueDestroyBlock, run each tick while the button is held. */
	private void continueDigging() {
		boolean justStarted = heldStart;
		heldStart = false;
		if (digDelay > 0) {
			digDelay--;
			if (digPos != null) swing();
			return;
		}
		if (digPos == null || justStarted) return;
		BlockState st = level().getBlockState(digPos);
		if (st.isAir()) {
			digPos = null;
			return;
		}
		digProgress += digSpeed(st, digPos);
		if (digProgress >= 1.0F) {
			send(new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, digPos, digFace, ++seq));
			memPos = digPos;
			memFace = digFace;
			digPos = null;
			digDelay = cheats.noDigWait ? 0 : 5;
			brokeTick = ticks;
		}
		swing();
	}

	void flagged(String text, long clientTick) {
		flags.add("tick " + ticks + ": " + text);
		if (!text.startsWith("Movement") && !text.startsWith("Velocity") && !text.startsWith("Fly") && !text.startsWith("Speed")) return;
		// what this client really did around then
		synchronized (history) {
			for (long k = clientTick - 6; k <= clientTick; k++) {
				String h = history.get(k);
				if (h != null) notes.add("client tick " + k + ": " + h);
			}
		}
	}

	/** The body after each client tick, for flag notes. */
	private final StringBuilder got = new StringBuilder();
	private final it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<String> history = new it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<>();

	private void remember(SimPlayer s, Vec3 before, double vyBefore, boolean groundBefore) {
		String h = String.format(java.util.Locale.ROOT, "keys %s, from y %.4f vy %.4f%s to y %.4f vy %.4f%s, effects %s, sprint %b, speed %.4f, vx %.4f vz %.4f",
				keyString(keys), before.y, vyBefore, groundBefore ? " on ground" : "", s.getY(), s.getDeltaMovement().y,
				s.onGround() ? " on ground" : "", ClientBody.effects(s), s.isSprinting(),
				s.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED), s.getDeltaMovement().x, s.getDeltaMovement().z);
		h += got;
		got.setLength(0);
		synchronized (history) {
			history.put(clientTicks, h);
			while (history.size() > 64) history.removeFirst();
		}
	}

	private static String keyString(Input k) {
		StringBuilder b = new StringBuilder();
		if (k.forward()) b.append('W');
		if (k.left()) b.append('A');
		if (k.backward()) b.append('S');
		if (k.right()) b.append('D');
		if (k.jump()) b.append('J');
		if (k.shift()) b.append('C');
		if (k.sprint()) b.append('R');
		return b.isEmpty() ? "-" : b.toString();
	}

	boolean flaggedWith(String check) {
		synchronized (flags) {
			for (String f : flags) if (f.contains(": " + check + ": ")) return true;
		}
		return false;
	}
}
