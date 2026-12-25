package dev.wardenworks.anticheat.core;

import dev.wardenworks.anticheat.checks.Bedrock;
import dev.wardenworks.anticheat.checks.Blocks;
import dev.wardenworks.anticheat.checks.Bots;
import dev.wardenworks.anticheat.checks.Combat;
import dev.wardenworks.anticheat.checks.Guard;
import dev.wardenworks.anticheat.checks.InvMove;
import dev.wardenworks.anticheat.checks.Pvp;
import dev.wardenworks.anticheat.checks.Timer;
import dev.wardenworks.anticheat.net.ConnState;
import dev.wardenworks.anticheat.net.Lag;
import dev.wardenworks.anticheat.sim.Movement;
import dev.wardenworks.anticheat.world.ClientEntities;
import dev.wardenworks.anticheat.world.ClientWorld;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.jetbrains.annotations.Nullable;

/** Everything the anti-cheat knows about one connected player. Server thread only. */
public final class AcPlayer {
	public static final String BYPASS_PERMISSION = "wardenworks.anticheat.bypass";

	public final ServerGamePacketListenerImpl conn;
	public final Lag lag = new Lag(this);
	public final ConnState net;
	public final Timer timer = new Timer(this);
	public final ClientEntities entities = new ClientEntities(this);
	public final ClientWorld world = new ClientWorld(this);
	public final dev.wardenworks.anticheat.world.ClientBorder border = new dev.wardenworks.anticheat.world.ClientBorder(this);
	public final Combat combat = new Combat(this);
	/** Made in the constructor: it reads the player, which field initializers can't see yet. */
	public final Movement movement;
	public final Blocks blocks = new Blocks(this);
	public final InvMove invMove = new InvMove(this);
	public final Pvp pvp = new Pvp(this);
	/** Baritone, area miners, printers: something else plays for them. */
	public final Bots bots = new Bots(this);
	/** Its last 20 seconds, for /anticheat replay. */
	public final Replay.Track replay = new Replay.Track();
	/** What its flags look like, in plain words. */
	public final Smart smart = new Smart();

	private final double[] vl = new double[Check.values().length];
	private final long[] vlTime = new long[Check.values().length];
	private final long[] contextLogged = new long[Check.values().length];

	// ------------------------------------------------------------ what the client knows (with lag)
	public final Known<GameType> gameMode;
	public final Known<Abilities> abilities;

	public record Abilities(boolean flying, boolean mayfly, boolean instabuild, float flyingSpeed, float walkingSpeed) {
		static Abilities of(net.minecraft.world.entity.player.Abilities a) {
			return new Abilities(a.flying, a.mayfly, a.instabuild, a.getFlyingSpeed(), a.getWalkingSpeed());
		}
	}

	/** Teleports sent and not accepted yet, oldest first. */
	public final ArrayDeque<Teleport> teleports = new ArrayDeque<>();

	public record Teleport(int id, PositionMoveRotation change, Set<Relative> relatives, int stamp) {
	}

	/** The last accepted teleport, used to check its echo. */
	public @Nullable Teleport accepted;
	/** The next move should be the echo of a teleport we just got the accept for. */
	public boolean expectEcho;
	/** Rotation packets sent and not echoed yet. */
	public int rotationEchoes;

	/** The client's own sprint state as it last sent it, and whether we know it (unknown right after a respawn). */
	public boolean clientSprinting;
	public boolean sprintKnown = true;
	/**
	 * It got a new player object and sent no sprint packet since. That one takes over whether the old one sprinted, and
	 * our own sprint flag may have turned that back on just before the world change: then it says stop with no start.
	 */
	private boolean sprintCarried;
	/** Client tick it last showed it sprints without telling us (a stop with no start). */
	public long hidSprintTick = -100_000;
	/** The hotbar slot the client last sent. */
	public int clientSlot;
	/** Respawn sent with this stamp: the client gets a new player object then. -1 if none pending. */
	/** The first teleport after a respawn. Once the client accepts it, it has its new player (sprint off). */
	private boolean respawnPending;
	private int respawnTeleport = Integer.MIN_VALUE;
	/** False from a respawn until the client says it has loaded. */
	public boolean clientLoaded;

	// ------------------------------------------------------------ client ticks
	/** Tick end packets received. */
	public long clientTicks;
	public final Group group = new Group();
	private long lastTickEndNanos = System.nanoTime();

	/** What came in during the current client tick. Reset at every tick end. */
	public static final class Group {
		/** Movement, input or sprint packets came: anything after that from the key-action part is out of order. */
		public boolean late;
		public int moves;
		/** Movements this tick: where the player was before the first, how far up and sideways they went from there, and an "on the ground" with no position among them. */
		public @Nullable Vec3 moveStart;
		public double moveRise, moveSide;
		/** The extra movement got flagged and counts for nothing. */
		public boolean extraRefused;
		public boolean groundOnly;
		public int attackTarget = -1;
		public boolean swingOwed;
		public int startDigs;
		/** Hotbar slot packets this tick. A vanilla client sends at most two: one as the tick starts, one before a hit or use after a hotbar key. */
		public int slotPackets;
		public long firstDig;
		public boolean clicked;
		public boolean moved;
		/**
		 * Something only the keys send (hit, use, dig, swing, drop, hotbar) came this tick, and what. The client reads
		 * keys only with no screen open, and inventory clicks come between ticks, so no click can follow it.
		 */
		public @Nullable String acted;
		/** An entity hit, or a use, release or stab: the hotbar slot was sent right before it and can't change after. */
		public @Nullable String slotFixed;
		/** Let go of an item: the key part skips hits and uses this tick (Minecraft.handleKeybinds). */
		public boolean released;
		/** Used an item, a block or an entity this tick: hits all come before uses. */
		public @Nullable String used;
		/** Finished breaking a block: that's the last thing the keys do in a tick. */
		public boolean stoppedDigging;
		/** A hit, use, dig, release, stab or pick: swapping hands and dropping come before all of those. */
		public @Nullable String pastDrop;
		public boolean dropped;
		/** An inventory click came and no close after it: the screen was open, so the keys can't do anything. */
		public boolean clickOpen;
		/** Every screen change we sent had reached the client before that click, and none was sent since. */
		public boolean clickSafe;
		public int clickSeq;
		public String clickType = "";

		void reset() {
			slotPackets = 0;
			late = false;
			moves = 0;
			moveStart = null;
			moveRise = moveSide = 0;
			groundOnly = false;
			attackTarget = -1;
			swingOwed = false;
			startDigs = 0;
			firstDig = 0;
			clicked = false;
			moved = false;
			acted = null;
			slotFixed = null;
			released = false;
			used = null;
			stoppedDigging = false;
			pastDrop = null;
			dropped = false;
			clickOpen = false;
			clickSafe = false;
		}
	}

	// ------------------------------------------------------------ misc
	private final ArrayDeque<String> recent = new ArrayDeque<>();
	public final List<UUID> debugWatchers = new ArrayList<>(1);
	private volatile boolean bypass;
	private long bypassCheckedAt;
	/** Their F3 screen leaves out the coordinates right now (the reducedDebugInfo gamerule, or a plugin). */
	public boolean reducedInfo;
	private final long joinedAt = System.currentTimeMillis();
	/** Why this player isn't checked at all (a fake player), or null. */
	public final @Nullable String skipReason;
	/** The checks for a Bedrock player or Java on another version, null for everyone else. Few of the exact ones count for them (see {@link #counts}). */
	public final @Nullable Bedrock bed;
	/** For everyone else: watches how they move while the exact check has to wait. */
	public final Guard guard = new Guard(this);
	/** A fake player (Carpet bot and such): no real client, nothing to check or ping. */
	public final boolean fake;
	private long pongFlaggedAt;
	/** Server ticks in a row it played on without an answer to a ping from half a minute ago. */
	private int unanswered;

	/** Our hook in this player's network pipeline, or null for a fake player with no real connection. */
	public final @Nullable dev.wardenworks.anticheat.platform.NetHandler handler;

	AcPlayer(ServerGamePacketListenerImpl conn, @Nullable dev.wardenworks.anticheat.platform.NetHandler handler) {
		this.conn = conn;
		this.handler = handler;
		this.net = handler != null ? handler.state : new ConnState();
		ServerPlayer p = conn.player;
		movement = new Movement(this);
		gameMode = new Known<>(p.gameMode());
		abilities = new Known<>(Abilities.of(p.getAbilities()));
		clientSlot = 0;
		// before 1.21.4 there's no "loaded" packet: the client plays as soon as it has the world
		clientLoaded = !dev.wardenworks.anticheat.platform.V.LOADED_PACKET;
		skipReason = Exempt.whyNotChecked(p);
		int other = skipReason != null ? -1 : Exempt.otherClient(p);
		bed = other < 0 ? null : new Bedrock(this, other);
		net.answers = bed == null || bed.answers();
		fake = p.getClass() != ServerPlayer.class;
	}

	public ServerPlayer player() {
		return conn.player;
	}

	public String name() {
		return conn.player.getScoreboardName();
	}

	public UUID uuid() {
		return conn.player.getUUID();
	}

	/** The address it plays from, null when there's none. */
	@Nullable Object address() {
		return handler != null && handler.conn.getRemoteAddress() instanceof java.net.InetSocketAddress a ? a.getAddress() : null;
	}

	void joined() {
		bots.joined();
		LogFile.write(name() + " joined" + (skipReason != null ? " (not checked: " + skipReason + ")" : bed == null ? "" : (bed.wanted() ? " (" : " (not checked: ") + bed.who() + ")") + " " + Exempt.clientInfo(this));
	}

	/** Gone: kicked or quit. Packets still in the pipe after that mean nothing. */
	private boolean gone;

	void left() {
		Replay.left(this);
		bots.left();
		gone = true;
		movement.left();
	}

	/** The exact checks don't all count right now: bypass permission, fake player, Bedrock, other version or a disabled world. */
	public boolean exempt() {
		return skipReason != null || bed != null || spared();
	}

	/** Gone, a bypass permission or a disabled world: no checks of any kind. */
	public boolean spared() {
		if (gone) return true;
		long now = System.currentTimeMillis();
		if (now - bypassCheckedAt > 5000) {
			bypassCheckedAt = now;
			bypass = dev.wardenworks.anticheat.platform.Perms.has(conn.player, BYPASS_PERMISSION);
		}
		if (bypass) return true;
		return !AntiCheat.config.disabledWorlds.isEmpty()
				&& AntiCheat.config.disabledWorlds.contains(dev.wardenworks.anticheat.platform.V.id(conn.player.level().dimension()));
	}

	public boolean on(Check c) {
		return AntiCheat.config.enabled && AntiCheat.config.on(c.id) && !exempt();
	}

	/** Does a flag like this count for this player right now? For Bedrock and other versions only what's as sure there. */
	public boolean counts(Check c, String type) {
		if (skipReason != null) return false;
		return bed == null ? !spared() : (bed.flagging() || bed.exact(c, type)) && bed.on();
	}

	/** Java on another version than the server, this one or newer (protocol number). */
	public boolean plays(int version) {
		return bed != null && bed.plays(version);
	}

	// ------------------------------------------------------------ violations

	public double vl(Check c) {
		int i = c.ordinal();
		long now = System.currentTimeMillis();
		if (vlTime[i] != 0 && vl[i] > 0) vl[i] = Math.max(0, vl[i] - c.decayPerSecond * (now - vlTime[i]) / 1000.0);
		vlTime[i] = now;
		return vl[i];
	}

	void setVl(Check c, double v) {
		vl[c.ordinal()] = v;
		vlTime[c.ordinal()] = System.currentTimeMillis();
	}

	/** See {@link Flags#flag}. */
	public boolean flag(Check c, double weight, String detail) {
		return Flags.flag(this, c, c.id, weight, detail);
	}

	/** With the exact kind of cheat it looks like (Hover, Spider, No Slow...), shown in alerts and the menu. */
	public boolean flag(Check c, String type, double weight, String detail) {
		return Flags.flag(this, c, type, weight, detail);
	}

	boolean shouldLogContext(Check c) {
		long now = System.currentTimeMillis();
		if (now - contextLogged[c.ordinal()] < 3_000) return false;
		contextLogged[c.ordinal()] = now;
		return true;
	}

	// ------------------------------------------------------------ packet log and debug

	public void note(String line) {
		recent.add(clientTicks + " " + line);
		if (recent.size() > 60) recent.poll();
	}

	void notePacket(Packet<?> p) {
		String n = p.type().id().getPath();
		// enough to replay what happened when a flag needs looking into
		String more = switch (p) {
			case ServerboundPlayerCommandPacket c -> " " + c.getAction().name().toLowerCase(Locale.ROOT);
			case net.minecraft.network.protocol.game.ServerboundPlayerActionPacket a ->
					" " + a.getAction().name().toLowerCase(Locale.ROOT) + " " + a.getPos().toShortString() + " #" + a.getSequence();
			case net.minecraft.network.protocol.game.ServerboundUseItemOnPacket u -> {
				var h = u.getHitResult();
				yield (u.getHand() == InteractionHand.OFF_HAND ? " offhand " : " ") + h.getBlockPos().toShortString() + " " + h.getDirection().getName()
						+ String.format(Locale.ROOT, " at %.3f %.3f %.3f #%d", h.getLocation().x, h.getLocation().y, h.getLocation().z, u.getSequence());
			}
			case net.minecraft.network.protocol.game.ServerboundUseItemPacket u -> (u.getHand() == InteractionHand.OFF_HAND ? " offhand" : "") + " #" + u.getSequence();
			case net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket s -> " " + s.getSlot() + " " + (s.getSlot() >= 0 && s.getSlot() < 9 ? conn.player.getInventory().getItem(s.getSlot()).getItem() : "");
			case net.minecraft.network.protocol.game.ServerboundPlayerInputPacket i -> " " + Movement.keys(i.input()).trim();
			case ServerboundMovePlayerPacket m when m.hasPosition() ->
					String.format(Locale.ROOT, " %.4f %.4f %.4f%s%s%s", m.getX(0), m.getY(0), m.getZ(0), m.hasRotation() ? String.format(Locale.ROOT, " yaw %.2f pitch %.2f", m.getYRot(0), m.getXRot(0)) : "",
							m.isOnGround() ? " ground" : "", m.horizontalCollision() ? " wall" : "");
			case ServerboundMovePlayerPacket m when m.hasRotation() -> String.format(Locale.ROOT, " yaw %.2f pitch %.2f", m.getYRot(0), m.getXRot(0));
			case net.minecraft.network.protocol.game.ServerboundContainerClickPacket c ->
					" #" + c.containerId() + " slot " + c.slotNum() + " " + c.clickType().name().toLowerCase(Locale.ROOT) + " " + c.buttonNum();
			case net.minecraft.network.protocol.game.ServerboundContainerClosePacket c -> " #" + c.getContainerId();
			case Packet<?> i when i instanceof net.minecraft.network.protocol.game.ServerboundInteractPacket || Combat.isAttack(i) -> {
				var e = conn.player.level().getEntity(Combat.targetId(i));
				yield (Combat.isAttack(i) ? " attack " : " use ") + (e == null ? "?" : e.getType().toShortString()
						+ String.format(Locale.ROOT, " %.4f %.4f", e.getX(), e.getZ()));
			}
			default -> "";
		};
		if (p instanceof ServerboundMovePlayerPacket m && m.hasPosition()) lastClaim = new Vec3(m.getX(0), m.getY(0), m.getZ(0));
		recent.add(clientTicks + " < " + n + more);
		if (recent.size() > 60) recent.poll();
	}

	private Vec3 lastClaim;

	/** For a vanilla "moved wrongly" teleport: the server's blocks in the way of the spot the client said it moved to. */
	private String inTheWay() {
		if (lastClaim == null) return "";
		var pl = conn.player;
		var box = pl.getDimensions(pl.getPose()).makeBoundingBox(lastClaim).deflate(1.0E-5);
		StringBuilder b = new StringBuilder();
		for (var q : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY - 0.5, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ))) {
			var st = pl.level().getBlockState(q);
			var shape = st.getCollisionShape(pl.level(), q, CollisionContext.of(pl));
			if (shape.isEmpty()) continue;
			for (var a : shape.toAabbs()) {
				if (a.move(q).intersects(box)) {
					b.append(b.isEmpty() ? ", in the way: " : ", ").append(st.getBlock().getName().getString()).append(" at ").append(q.toShortString());
					break;
				}
			}
		}
		return b.toString();
	}

	String recentPackets() {
		StringBuilder b = new StringBuilder("  last packets of ").append(name()).append(" (client tick, what):");
		for (String s : recent) b.append("\n    ").append(s);
		return b.toString();
	}

	public String describe() {
		ServerPlayer p = conn.player;
		return String.format(Locale.ROOT, "ping %dms, pos %.3f %.3f %.3f, %s, tick %d, %s", pingMs(), p.getX(), p.getY(), p.getZ(),
				dev.wardenworks.anticheat.platform.V.id(p.level().dimension()), clientTicks, bed != null ? bed.describe() : movement.describe());
	}

	public void debugLine(String text) {
		if (debugWatchers.isEmpty() || AntiCheat.server == null) return;
		Component c = Component.literal("[AC " + name() + "] " + text);
		for (UUID id : debugWatchers) {
			ServerPlayer w = AntiCheat.server.getPlayerList().getPlayer(id);
			if (w != null) w.sendSystemMessage(c, true);
		}
	}

	/** In ms, -1 when we don't know. Geyser answers our pings itself, so for a Bedrock player it's the one Geyser has. */
	public int pingMs() {
		return bed != null && bed.ping() >= 0 ? bed.ping() : lag.pingMs();
	}

	public long onlineMillis() {
		return System.currentTimeMillis() - joinedAt;
	}

	// ------------------------------------------------------------ lag bookkeeping

	/** Pongs confirmed everything before ping number {@code confirmed}. */
	public void confirmedUpTo(int confirmed) {
		// The client takes a teleport the moment it handles it, before any ping sent after it. One that answers later
		// pings and still hasn't taken it skipped it, and would keep moving where the server can't check anything.
		Teleport first = teleports.peek();
		if (first != null && confirmed - first.stamp() > 1 && first.id() != skippedTeleport) {
			skippedTeleport = first.id();
			skips = flag(Check.BADPACKETS, "No Teleport", 1, "answered pings sent after teleport #" + first.id() + " but never took it");
		}
		gameMode.settle(confirmed);
		abilities.settle(confirmed);
		entities.confirmed(confirmed);
		world.confirmed(confirmed);
		movement.confirmed(confirmed);
		timer.confirmed(confirmed);
		pvp.confirmed();
	}

	/** A respawn or dimension change was sent. */
	public void respawnSent() {
		screenSent();
		respawnPending = true;
		movement.newClientPlayer();
		if (bed != null) bed.respawned();
		else guard.respawned();
		sprintKnown = false;
		clientLoaded = !dev.wardenworks.anticheat.platform.V.LOADED_PACKET;
		movement.respawned();
		bots.respawned();
	}

	/** End of every server tick. */
	void endServerTick() {
		if (fake) return;
		if (bed != null) bed.serverTick();
		else guard.serverTick();
		world.endServerTick();
		lag.endServerTick();
		long waiting = lag.oldestWaitingMs();
		// A client that keeps playing but won't answer pings is holding them back on purpose. (One whose game froze for that
		// long ends the tick it was in first, and all its answers come right after that.)
		long now = System.currentTimeMillis();
		unanswered = waiting > 30_000 && System.nanoTime() - lastTickEndNanos < 2_000_000_000L ? unanswered + 1 : 0;
		if (unanswered >= 100 && now - pongFlaggedAt > 30_000) {
			pongFlaggedAt = now;
			String why = "no answer to a ping for " + waiting / 1000 + " s while still playing";
			if (bed == null || bed.tells()) flag(Check.PONG, "Ping Spoof", 1, why);
		}
		movement.endServerTick();
		Replay.tick(this);
	}

	// ------------------------------------------------------------ incoming packets (called by Incoming)

	/** Every incoming game packet, in order, on the server thread, before vanilla handles it. */
	public void seen(Packet<?> p) {
		notePacket(p);
		replay.seen(conn.player, p);
		smart.seen(this, p);
	}

	/** A tick end packet: the client finished a tick. */
	public void tickEnd(long arrivedNanos) {
		lastTickEndNanos = arrivedNanos;
		if (bed == null || bed.tells()) lag.handled(net.handled());
		smart.tickEnd(this);
		if (group.swingOwed && !mightBeSpectator()) combat.noSwing();
		if (group.moves == 0) movement.tickWithoutMove();
		invMove.tickEnd();
		Vec3 at = movement.lastSpot();
		boolean still = at != null && tickSpot != null && at.distanceToSqr(tickSpot) < 1.0E-8 && !movement.riding();
		tickSpot = at;
		boolean idle = still && group.acted == null && group.used == null && group.attackTarget == -1 && !group.clicked && !blocks.digging();
		timer.tickEnd(arrivedNanos, idle);
		blocks.tickEnd();
		if (bed == null || bed.ticksItself()) bots.tick();
		combat.tickEnd();
		pvp.tickEnd();
		boolean using = conn.player.isUsingItem();
		if (using != notedUsing) {
			notedUsing = using;
			note(using ? "server started using " + conn.player.getUseItem().getItem() + " (" + conn.player.getUseItemRemainingTicks() + " ticks left)" : "server stopped using");
		}
		movement.vehicleTick();
		if (bed != null) bed.tickEnd(arrivedNanos, idle);
		else guard.tickEnd(arrivedNanos);
		clientTicks++;
		group.reset();
	}

	/** Java before 1.21.2 did the first thing of a new tick (the ends of its ticks are made up by ViaVersion, and don't fit). */
	public void newTick() {
		int moves = group.moves;
		group.reset();
		group.moves = moves;
		pvp.tickEnd();
	}

	private boolean notedUsing;
	/** Where the client had itself at the end of its last tick. */
	private @Nullable Vec3 tickSpot;
	private int skippedTeleport = Integer.MIN_VALUE;
	private boolean skips;

	/**
	 * It has a teleport for sure, never took it and got flagged for that. The checks wait while a teleport is on its way, so
	 * until it takes it nothing it hits or digs counts.
	 */
	public boolean skipsTeleport() {
		return skips && !teleports.isEmpty() && teleports.peek().id() == skippedTeleport;
	}

	/** True if the client might be in spectator mode right now. */
	public boolean mightBeSpectator() {
		return gameMode.maybe(g -> g == GameType.SPECTATOR);
	}

	public boolean mightBeCreative() {
		return gameMode.maybe(g -> g == GameType.CREATIVE);
	}

	/** A menu we opened (chest, furnace, horse...) and when we sent it. */
	private int menuId = -1, menuStamp;

	public void menuOpened(int id) {
		menuId = id;
		menuStamp = lag.stamp();
		screenSent();
	}

	/** Packets we sent that open or shut a screen on the client (menus, books, signs, dialogs, death, respawn). */
	private int screenSeq, screenStamp = -1;

	public void screenSent() {
		screenSeq++;
		screenStamp = lag.stamp();
	}

	public int screenSeq() {
		return screenSeq;
	}

	/** The client has every screen change we sent. */
	public boolean screensSettled() {
		return screenStamp < 0 || lag.has(screenStamp);
	}

	/**
	 * A packet only the keys send (Minecraft.handleKeybinds). Keys aren't read with a screen open, so after an
	 * inventory click with no close it can't come, unless we opened or shut a screen in between. Returns true to drop
	 * it.
	 */
	public boolean keyAction(String what) {
		boolean drop = group.clickOpen && group.clickSafe && group.clickSeq == screenSeq && !mightBeSpectator() && invMove.keysWithScreen(what);
		group.acted = what;
		return drop;
	}

	/** Pick block (middle click). True to drop it. */
	public boolean pick() {
		boolean drop = keyAction("picking a block");
		group.pastDrop = "picking a block";
		return drop;
	}

	/**
	 * A packet the vanilla key part can't send at this point of the tick (see Minecraft.handleKeybinds for the
	 * order). True to drop it.
	 */
	public boolean wrongOrder(String type, String what) {
		if (mightBeSpectator() || bed != null && !bed.oneTick()) return false;
		return flag(Check.ORDER, type, 1, what);
	}

	/**
	 * The client surely has one of our menus open. With a screen open the vanilla client never reads its keys or
	 * mouse for the world: no hits, swings, digging, placing, using, dropping or walking.
	 */
	public boolean menuOpen() {
		ServerPlayer p = player();
		return menuId >= 0 && p.containerMenu != p.inventoryMenu && p.containerMenu.containerId == menuId && lag.has(menuStamp);
	}

	/** Flags something a client can't do with a menu open. True to drop it. */
	public boolean inMenu(String what) {
		return menuOpen() && !mightBeSpectator() && flag(Check.BADPACKETS, "Action In Menu", 1, what + " with a menu open");
	}

	/**
	 * A packet from the key-action part of a client tick (attack, use, swing, hotbar, dig). Returns true if it came
	 * after movement in the same tick, which a vanilla client never does.
	 */
	public boolean outOfOrder(String what) {
		return outOfOrder("Packet Order", what);
	}

	public boolean outOfOrder(String type, String what) {
		if (!group.late || bed != null && !bed.tells() || conn.player.isPassenger() || movement.riding()) return false;
		return flag(Check.ORDER, type, 1, what + " after movement in the same tick");
	}

	/** Movement, input, sprint, abilities: everything from here on in this tick is the movement part. */
	public void lateStage() {
		group.late = true;
	}

	/** Sprint start/stop from the client. Returns true if it should be ignored. */
	private boolean sprintCommand(boolean start) {
		lateStage();
		boolean carried = sprintCarried;
		sprintCarried = false;
		if (carried && sprintKnown && !start && !clientSprinting) return movement.sprintCommand(false);
		if (sprintKnown && clientSprinting == start) {
			clientSprinting = start;
			if (bed != null) return false;
			// (Arrow Damage starts a sprint on every shot, standing still)
			if (start) return flag(Check.BADPACKETS, shootsArrows(conn.player) ? "Arrow Damage" : "Sprint Spam", 1, "start sprinting twice in a row");
			// a stop with no start: it sprinted without telling us, like anti hunger does to skip the hunger cost
			hidSprintTick = clientTicks;
			return flag(Check.BADPACKETS, "Anti Hunger", 1, "stopped sprinting without starting first, so it hid its sprint");
		}
		clientSprinting = start;
		// Loaded in with no teleport still on its way: the respawn is behind it, so this is the state of the player the
		// client has now (covers a respawn teleport that went out before we saw the respawn).
		if (!sprintKnown && clientLoaded && teleports.isEmpty() && respawnTeleport == Integer.MIN_VALUE) {
			sprintKnown = true;
			respawnPending = false;
		}
		return movement.sprintCommand(start);
	}

	/** A hotbar slot we set on the client: its next slot packet may just repeat it. */
	private int heldEcho = -1, heldEchoStamp;

	public void heldSlotSent(int slot) {
		heldEcho = slot;
		heldEchoStamp = lag.stamp();
	}

	public boolean carriedItem(int slot) {
		boolean bad = false;
		if (heldEcho >= 0 && slot != heldEcho && lag.has(heldEchoStamp)) heldEcho = -1;
		if (slot < 0 || slot >= 9) bad = flag(Check.BADPACKETS, "Bad Slot", 1, "hotbar slot " + slot);
		else if (slot == heldEcho) {
			// the answer to a slot change we sent: the client sends back what it now holds
			heldEcho = -1;
		} else if (slot == clientSlot) bad = flag(Check.BADPACKETS, "Slot Spam", 1, "same hotbar slot twice in a row (" + slot + ")");
		else if (++group.slotPackets > 2 && flag(Check.BADPACKETS, "Slot Spam", 1, "changed hotbar slot " + group.slotPackets + " times in one tick")) {
			conn.send(new net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket(conn.player.getInventory().getSelectedSlot()));
			return true;
		}
		else if (group.slotFixed != null && wrongOrder(swapName(slot), "changed hotbar slot right after " + group.slotFixed + " in the same tick")) {
			// The hit already used the other item: no more hits for a while, and the client gets its real slot back.
			combat.lock();
			conn.send(new net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket(conn.player.getInventory().getSelectedSlot()));
			movement.slotChanged();
			return true;
		} else if (group.stoppedDigging && wrongOrder("Packet Order", "changed hotbar slot after finishing a block in the same tick")) {
			conn.send(new net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket(conn.player.getInventory().getSelectedSlot()));
			movement.slotChanged();
			return true;
		}
		if (group.acted == null) group.acted = "changing hotbar slot";
		clientSlot = slot;
		movement.slotChanged();
		if (outOfOrder("hotbar change")) return true;
		return bad;
	}

	/** A hotbar change right after a hit or use in the same tick: what it's for, going by the items. */
	private String swapName(int slot) {
		var inv = conn.player.getInventory();
		ItemStack from = conn.player.getMainHandItem(), to = inv.getItem(slot);
		if (from.is(Items.RESPAWN_ANCHOR) || from.is(Items.GLOWSTONE) || to.is(Items.RESPAWN_ANCHOR) || to.is(Items.GLOWSTONE)) return "Anchor Macro";
		if (from.is(Items.END_CRYSTAL) || to.is(Items.END_CRYSTAL)) return "Auto Crystal";
		return "Attribute Swap";
	}

	/** A teleport accept. */
	public void acceptTeleport(int id) {
		Teleport t = null;
		for (Teleport x : teleports) if (x.id == id) t = x;
		if (t == null) return;
		boolean respawned = false;
		while (!teleports.isEmpty()) {
			Teleport x = teleports.poll();
			respawned |= x.id == respawnTeleport;
			if (x == t) break;
		}
		if (respawned) {
			// The client made a new player object: sprint starts off. Its packets after this are about that player.
			// (A pong can't tell us this: the client may handle the respawn and start sprinting a tick before it
			// gets the ping.)
			respawnTeleport = Integer.MIN_VALUE;
			clientSprinting = false;
			sprintKnown = true;
			sprintCarried = true;
		}
		accepted = t;
		expectEcho = true;
		movement.teleportAccepted(t);
		if (bed != null) bed.teleported();
		else guard.teleported();
		bots.teleported();
	}

	public void teleportSent(Teleport tp) {
		String caller = teleportCaller();
		note(String.format(Locale.ROOT, "teleport #%d sent to %.4f %.4f %.4f%s (%s%s)", tp.id(), tp.change().position().x, tp.change().position().y, tp.change().position().z,
				tp.relatives().isEmpty() ? "" : " relative", caller, caller.startsWith("ServerGamePacketListenerImpl.handleMovePlayer") ? inTheWay() : ""));
		teleports.add(tp);
		if (respawnPending) {
			respawnPending = false;
			respawnTeleport = tp.id();
		}
		movement.teleportSent(tp);
		if (bed != null) bed.teleportSent();
	}

	/** Who sent a teleport, for the flag log: the first caller outside the network code. */
	private static String teleportCaller() {
		return StackWalker.getInstance().walk(f -> f
				.map(x -> x.getClassName().substring(x.getClassName().lastIndexOf('.') + 1) + "." + x.getMethodName())
				.filter(n -> !n.startsWith("AcPlayer.") && !n.startsWith("Outgoing.") && !n.startsWith("Connection") && !n.contains("$")
						&& !n.startsWith("ServerGamePacketListenerImpl.teleport") && !n.startsWith("ServerCommonPacketListenerImpl.send"))
				.limit(2).reduce((a, b) -> a + " < " + b).orElse("?"));
	}

	public boolean awaitingTeleport() {
		return !teleports.isEmpty();
	}

	public void pong(ServerboundPongPacket p) {
		long t = net.pollPong();
		if (bed != null) bed.pong(p.getId(), t);
		else lag.pong(p.getId(), t);
	}

	public void loaded() {
		clientLoaded = true;
		movement.loaded();
	}

	/**
	 * It digs, clicks a block or hits something. A real client only does that once it has loaded, so one that never said so has
	 * by now. The server believes it after 3 seconds, and what waits for it (reach, where it looks) would let it do anything.
	 */
	public void acts() {
		if (!clientLoaded && !awaitingTeleport() && !respawnPending && dev.wardenworks.anticheat.platform.V.loaded(conn.player)) loaded();
	}

	/** A movement packet. Returns true to drop it (a setback was sent instead). */
	public boolean move(ServerboundMovePlayerPacket p) {
		boolean echo = false, turned = false;
		if (expectEcho) {
			expectEcho = false;
			echo = p instanceof ServerboundMovePlayerPacket.PosRot && !p.isOnGround() && !p.horizontalCollision();
			turned = echo && accepted != null && setsLook(accepted);
		} else if (rotationEchoes > 0 && p instanceof ServerboundMovePlayerPacket.Rot && !p.isOnGround() && !p.horizontalCollision()) {
			rotationEchoes--;
			echo = turned = true;
		}
		if (echo && accepted != null && !conn.player.isPassenger() && !movement.riding()
				&& !accepted.relatives().contains(Relative.Y_ROT) && !accepted.relatives().contains(Relative.X_ROT)) {
			// a teleport that sets the rotation: the client turns to it and says so in this very packet
			float y = accepted.change().yRot(), x = Math.clamp(accepted.change().xRot() % 360.0F, -90.0F, 90.0F);
			if (Math.abs(p.getYRot(y) - y) > 1e-3 || Math.abs(p.getXRot(x) - x) > 1e-3) {
				flag(Check.BADPACKETS, "No Rotate", 1, String.format(Locale.ROOT, "kept its own rotation (%.1f, %.1f) after a teleport set it to (%.1f, %.1f)", p.getYRot(y), p.getXRot(x), y, x));
			}
		}
		if (p.hasRotation() && Math.abs(p.getXRot(0)) > 90.0F) {
			flag(Check.BADPACKETS, "Bad Rotation", 1, String.format(Locale.ROOT, "looked %.1f degrees up or down (max 90)", p.getXRot(0)));
		}
		if (!echo) {
			// A real client sends no moves of its own before it has loaded. One that never said so still moves around, and
			// the server believes it after 3 seconds.
			if (!clientLoaded && p.hasPosition() && !awaitingTeleport() && !respawnPending) loaded();
			group.moves++;
			if (group.moveStart == null) group.moveStart = conn.player.position();
			if (p.hasPosition()) {
				Vec3 from = group.moveStart;
				group.moveRise = Math.max(group.moveRise, p.getY(from.y) - from.y);
				group.moveSide = Math.max(group.moveSide, Math.sqrt(Mth.square(p.getX(from.x) - from.x) + Mth.square(p.getZ(from.z) - from.z)));
			} else if (p.isOnGround() && !conn.player.onGround()) {
				group.groundOnly = true;
			}
			if (group.moves == 2) group.extraRefused = flag(Check.BADPACKETS, extraMoveName(), 1, "two movements in one tick");
			lateStage();
			// One more that stays on the same spot isn't a tick of moving: a mod turning to where it's about to place, or a
			// ground claim. Worked out as a tick it looked like stopping dead in mid-jump, so the same thing got flagged
			// again as Air Stop and the player pulled back. The turn itself never reaches the server.
			if (group.moves >= 2 && movement.sameSpot(p) && (group.extraRefused || p.isOnGround() == conn.player.onGround())) return group.extraRefused;
		}
		invMove.moved(p, echo);
		boolean drop = movement.move(p, echo);
		if (turned) bots.turned();
		// (before 1.21.2 a move is the only sign of a tick)
		else if (!echo && bed != null && !bed.ticksItself()) bots.tick();
		return drop;
	}

	/** Does this teleport change where they look? */
	private static boolean setsLook(Teleport t) {
		return !t.relatives().contains(Relative.Y_ROT) || !t.relatives().contains(Relative.X_ROT) || t.change().yRot() != 0 || t.change().xRot() != 0;
	}

	/**
	 * What more than one movement in a tick is for (a vanilla client sends one), going by what the player holds and
	 * how the moves went: the cheat's name. A mace with a jump faked before the hit (Mace Damage), a bow let go after
	 * a fake run-up (Arrow Damage), "on the ground" mid-fall (No Fall), a tiny hop in place before a hit (Criticals),
	 * up onto a block in one go (Step).
	 */
	public String extraMoveName() {
		ServerPlayer pl = conn.player;
		if (pl.getMainHandItem().is(Items.MACE)) return "Mace Damage";
		if (shootsArrows(pl)) return "Arrow Damage";
		if (group.groundOnly) return "No Fall";
		if (group.moveRise > 0 && group.moveRise <= 0.2 && group.moveSide < 0.01) return "Criticals";
		if (group.moveRise > 0.2 && group.moveRise < 1.3) return "Step";
		return "Extra Move";
	}

	/** This tick has more than one movement in it so far. */
	public boolean extraMoves() {
		return group.moves >= 2;
	}

	/** Drawing a bow, crossbow or trident. */
	public static boolean shootsArrows(ServerPlayer pl) {
		ItemStack u = pl.getUseItem();
		return pl.isUsingItem() && (u.is(Items.BOW) || u.is(Items.CROSSBOW) || u.is(Items.TRIDENT));
	}

	public boolean command(ServerboundPlayerCommandPacket p) {
		return switch (p.getAction()) {
			case START_SPRINTING -> sprintCommand(true);
			case STOP_SPRINTING -> sprintCommand(false);
			case START_FALL_FLYING -> {
				lateStage();
				yield movement.startFallFlying();
			}
			case START_RIDING_JUMP -> {
				lateStage();
				movement.rideJump(p.getData());
				yield false;
			}
			case STOP_RIDING_JUMP -> {
				lateStage();
				yield false;
			}
			default -> false;
		};
	}

	private double tabTokens = 30;
	private long tabTime = System.nanoTime();

	/** Tab completion: extra requests past the limit are quietly dropped. */
	public boolean tabComplete() {
		int rate = AntiCheat.config.tabCompletesPerSecond;
		long now = System.nanoTime();
		tabTokens = Math.min(rate * 3.0, tabTokens + rate * (now - tabTime) / 1e9);
		tabTime = now;
		if (tabTokens >= 1) {
			tabTokens--;
			return false;
		}
		// This runs on the network thread, so no permission lookups here: whether they can bypass was looked up lately.
		return !AntiCheat.config.silent && skipReason == null && !bypass;
	}

	/** Puts the player back where they should be. Keeps their rotation. */
	/** Setbacks sent so far (the self test skips those moves when it measures how far a cheat got). */
	public int setbacks;

	public void setback(Vec3 pos, Vec3 velocity, String why) {
		setbacks++;
		note("setback (" + why + ") to " + String.format(Locale.ROOT, "%.4f %.4f %.4f", pos.x, pos.y, pos.z));
		conn.teleport(new PositionMoveRotation(pos, velocity, 0, 0), Relative.ROTATION);
		// note the teleport now, like the moment it's sent, so the moves still on their way count as before it
		if (handler != null) handler.catchUp();
	}
}
