package dev.wardenworks.anticheat.platform;

import dev.wardenworks.anticheat.checks.Flood;
import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.net.ConnState;
import dev.wardenworks.anticheat.net.Incoming;
import dev.wardenworks.anticheat.net.Lag;
import dev.wardenworks.anticheat.net.Outgoing;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.concurrent.Future;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.jspecify.annotations.Nullable;

/**
 * Sits in a player's network pipeline, next to vanilla's packet handler (on Fabric this was a mixin on Connection).
 * <p>
 * Packets from the client: arrival times and the flood limit here on the network thread, then the ones the checks
 * read get wrapped so they reach the server thread through vanilla's own queue, in arrival order, and the checks run
 * right before vanilla handles them.
 * <p>
 * Packets to the client: noted here in the order they really go out, and read on the server thread (see
 * {@link #drain}). Our pings get their number here too, so the numbers follow that order.
 */
public final class NetHandler extends ChannelDuplexHandler {
	public static final String NAME = "wardenworks_anticheat";
	private static final Map<Connection, NetHandler> BY_CONNECTION = new ConcurrentHashMap<>();

	/** Packets the checks read, all handled on the server thread by vanilla too. */
	private static final Set<Class<?>> WRAPPED = Set.of(ServerboundPongPacket.class, ServerboundClientTickEndPacket.class,
			ServerboundMovePlayerPacket.Pos.class, ServerboundMovePlayerPacket.PosRot.class, ServerboundMovePlayerPacket.Rot.class,
			ServerboundMovePlayerPacket.StatusOnly.class, ServerboundPlayerInputPacket.class, ServerboundPlayerCommandPacket.class,
			ServerboundPlayerAbilitiesPacket.class, ServerboundInteractPacket.class, ServerboundSwingPacket.class,
			ServerboundPlayerActionPacket.class, ServerboundUseItemOnPacket.class, ServerboundUseItemPacket.class,
			ServerboundSetCarriedItemPacket.class, ServerboundContainerClickPacket.class, ServerboundContainerClosePacket.class,
			ServerboundAcceptTeleportationPacket.class, ServerboundMoveVehiclePacket.class, ServerboundPaddleBoatPacket.class
			//#if MC >= 1.21.4
			, ServerboundPlayerLoadedPacket.class, ServerboundPickItemFromBlockPacket.class, ServerboundPickItemFromEntityPacket.class
			//#else
			, net.minecraft.network.protocol.game.ServerboundPickItemPacket.class
			//#endif
			//#if MC >= 26.1
			, net.minecraft.network.protocol.game.ServerboundAttackPacket.class
			//#endif
	);

	/** Main-thread ping, numbered here when it goes out. */
	public static final int PLACEHOLDER = Lag.ID_BASE | 0xFFFF;

	/** A ping of ours that went out; endOfTick for the one at the end of a server tick. */
	private record PingOut(int index, long nanos, boolean endOfTick) {
	}

	public final Connection conn;
	public final Channel channel;
	public final ConnState state = new ConnState();
	/** What went out, in order: packets and our pings. Read on the server thread. */
	private final ConcurrentLinkedQueue<Object> out = new ConcurrentLinkedQueue<>();
	/** Our pings that went out so far (written by the network thread only). */
	private volatile int pingsOut;
	public volatile @Nullable AcPlayer ac;
	/** Server thread: the sent counter when we last made sure the network thread caught up. */
	private int syncedSent = Integer.MIN_VALUE;
	private boolean draining;

	private NetHandler(Connection conn, Channel channel) {
		this.conn = conn;
		this.channel = channel;
	}

	public static @Nullable NetHandler of(Connection c) {
		return BY_CONNECTION.get(c);
	}

	/** Adds the handler to a connection's pipeline (any thread). Does nothing if it's there already. */
	public static void inject(Connection c) {
		if (BY_CONNECTION.containsKey(c)) return;
		Channel ch = Priv.channel(c);
		if (ch == null || !ch.isOpen()) return;
		NetHandler h = new NetHandler(c, ch);
		if (BY_CONNECTION.putIfAbsent(c, h) != null) return;
		ch.eventLoop().execute(() -> {
			try {
				if (ch.pipeline().get(NAME) == null && ch.pipeline().get("packet_handler") != null) ch.pipeline().addBefore("packet_handler", NAME, h);
			} catch (Throwable t) {
				AntiCheat.LOG.warn("Couldn't hook a connection: {}", t.toString());
			}
		});
		ch.closeFuture().addListener(f -> BY_CONNECTION.remove(c));
	}

	public static void uninjectAll() {
		for (NetHandler h : BY_CONNECTION.values()) {
			h.channel.eventLoop().execute(() -> {
				try {
					if (h.channel.pipeline().get(NAME) != null) h.channel.pipeline().remove(NAME);
				} catch (Throwable ignored) {
				}
			});
		}
		BY_CONNECTION.clear();
	}

	private @Nullable ServerGamePacketListenerImpl game() {
		return conn.getPacketListener() instanceof ServerGamePacketListenerImpl l ? l : null;
	}

	// ------------------------------------------------------------ from the client (network thread)

	@Override
	public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
		Object m = fromClient(msg);
		if (m != null) super.channelRead(ctx, m);
	}

	/** Network thread: something from the client. Returns what to hand on to vanilla (maybe wrapped), or null to drop it. */
	public @Nullable Object fromClient(Object msg) {
		if (msg instanceof Packet<?> packet && AntiCheat.server != null) {
			ServerGamePacketListenerImpl l = game();
			if (l != null) {
				long now = System.nanoTime();
				if (state.count(now, AntiCheat.config.maxPacketsPerSecond) && Flood.tooMany(l, state)) return null;
				if (packet instanceof ServerboundClientTickEndPacket) state.tickEnd(now);
				else if (packet instanceof ServerboundPongPacket) state.pongs.add(now);
				else if (packet instanceof ServerboundKeepAlivePacket k) state.keepAliveAnswered(k.getId());
				else if (packet instanceof ServerboundCommandSuggestionPacket) {
					// Paper handles these on the network thread: the limit is checked here for every server
					AcPlayer a = ac;
					if (a != null && AntiCheat.config.enabled && a.tabComplete()) return null;
				}
				if (WRAPPED.contains(packet.getClass())) {
					@SuppressWarnings("unchecked")
					Packet<ServerGamePacketListener> p = (Packet<ServerGamePacketListener>) packet;
					boolean hung = itsOwn(packet) && state.hung(now, packet instanceof ServerboundMovePlayerPacket || packet instanceof ServerboundMoveVehiclePacket);
					return new Wrapped(p, this, now, hung);
				}
			}
		}
		return msg;
	}

	/** From its own game on every version. ViaVersion makes up the others for older ones, so those say nothing about its connection. */
	private boolean itsOwn(Packet<?> p) {
		return !(p instanceof ServerboundClientTickEndPacket) && !(p instanceof ServerboundPlayerInputPacket) && (state.answers || !(p instanceof ServerboundPongPacket));
	}

	/** Goes through vanilla's queue to the server thread, where the checks look at it right before vanilla does. */
	static final class Wrapped implements Packet<ServerGamePacketListener> {
		final Packet<ServerGamePacketListener> inner;
		final NetHandler h;
		final long at;
		final boolean hung;

		Wrapped(Packet<ServerGamePacketListener> inner, NetHandler h, long at, boolean hung) {
			this.inner = inner;
			this.h = h;
			this.at = at;
			this.hung = hung;
		}

		@Override
		public PacketType<? extends Packet<ServerGamePacketListener>> type() {
			return inner.type();
		}

		@Override
		public void handle(ServerGamePacketListener listener) {
			ServerGamePacketListenerImpl l = (ServerGamePacketListenerImpl) listener;
			//#if MC >= 1.21.6
			PacketUtils.ensureRunningOnSameThread(this, listener, l.player.level());
			//#else
			PacketUtils.ensureRunningOnSameThread(this, listener, l.player.serverLevel());
			//#endif
			h.state.at = at;
			h.state.hung = hung;
			h.onMain(l, inner);
		}

		@Override
		public boolean isSkippable() {
			return inner.isSkippable();
		}

		@Override
		public boolean isTerminal() {
			return inner.isTerminal();
		}

		@Override
		public String toString() {
			return inner.toString();
		}
	}

	private void onMain(ServerGamePacketListenerImpl l, Packet<ServerGamePacketListener> p) {
		if (l.isAcceptingMessages() && AntiCheat.server != null) {
			catchUp();
			if (Incoming.before(l, p)) return;
		}
		p.handle(l);
		if (l.isAcceptingMessages() && AntiCheat.server != null) Incoming.after(l, p);
	}

	// ------------------------------------------------------------ to the client (network thread)

	@Override
	public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
		if (msg instanceof Packet<?> packet && game() != null) {
			Packet<?>[] send = toClient(packet);
			for (int i = 0; i < send.length - 1; i++) ctx.write(send[i], ctx.voidPromise());
			super.write(ctx, send[send.length - 1], promise);
			return;
		}
		super.write(ctx, msg, promise);
	}

	/** Network thread: a packet going to the client. Returns what really goes out, in order. */
	public Packet<?>[] toClient(Packet<?> packet) {
		if (packet instanceof ClientboundPingPacket ping && ping.getId() == PLACEHOLDER) {
			return new Packet<?>[] {new ClientboundPingPacket(nextPing(true))};
		}
		if (packet instanceof ClientboundKeepAlivePacket k) state.keepAliveSent(k.getId(), pingsOut);
		// staff watching someone from /sus don't turn gray in the tab list, that would warn every cheater
		if (packet instanceof ClientboundPlayerInfoUpdatePacket u) {
			ServerGamePacketListenerImpl l = game();
			Packet<?>[] as = l == null ? null : dev.wardenworks.anticheat.cmd.SusWatch.tabList(l.player.getUUID(), u);
			if (as != null) return as;
		}
		// An end crystal gets a ping right before and right after it. The one before tells a hit on it that came before
		// the client could have it (ID predict); the one after usually gets read with it, so a cheat that breaks it the
		// moment it shows up answers that ping after the hit (see checks/Pvp). A totem pop gets one after it too, for auto
		// totems that swap the moment it pops.
		boolean crystal = spawnsCrystal(packet);
		// a ping right before a push, so we know the client can't have the push before that pong
		Packet<?> before = crystal || pushesSelf(packet) ? new ClientboundPingPacket(nextPing(false)) : null;
		out.add(packet);
		Packet<?> after = crystal || popsTotem(packet) ? new ClientboundPingPacket(nextPing(false)) : null;
		if (before == null && after == null) return new Packet<?>[] {packet};
		if (after == null) return new Packet<?>[] {before, packet};
		return before == null ? new Packet<?>[] {packet, after} : new Packet<?>[] {before, packet, after};
	}

	/** For a connection with no real network (the self test's bots): our handler without a pipeline. */
	public static NetHandler attach(Connection c, Channel ch) {
		NetHandler h = new NetHandler(c, ch);
		BY_CONNECTION.put(c, h);
		return h;
	}

	private int nextPing(boolean endOfTick) {
		int index = pingsOut;
		out.add(new PingOut(index, System.nanoTime(), endOfTick));
		pingsOut = index + 1;
		return Lag.ID_BASE | (index & 0xFFFF);
	}

	private static boolean spawnsCrystal(Packet<?> p) {
		if (p instanceof ClientboundAddEntityPacket a) return a.getType() == net.minecraft.world.entity.EntityType.END_CRYSTAL;
		if (p instanceof ClientboundBundlePacket b) {
			for (Packet<?> sub : b.subPackets()) if (spawnsCrystal(sub)) return true;
		}
		return false;
	}

	private static boolean popsTotem(Packet<?> p) {
		if (p instanceof net.minecraft.network.protocol.game.ClientboundEntityEventPacket e) return e.getEventId() == net.minecraft.world.entity.EntityEvent.PROTECTED_FROM_DEATH;
		if (p instanceof ClientboundBundlePacket b) {
			for (Packet<?> sub : b.subPackets()) if (popsTotem(sub)) return true;
		}
		return false;
	}

	private boolean pushesSelf(Packet<?> p) {
		ServerGamePacketListenerImpl l = game();
		if (l == null) return false;
		if (p instanceof ClientboundSetEntityMotionPacket m) return V.motionId(m) == l.player.getId();
		if (p instanceof ClientboundExplodePacket e) return e.playerKnockback().isPresent();
		// pushes the client works out itself (see Movement.entityEvent)
		if (p instanceof net.minecraft.network.protocol.game.ClientboundEntityEventPacket e) return e.getEventId() == 31 || e.getEventId() == 69;
		if (p instanceof ClientboundBundlePacket b) {
			for (Packet<?> sub : b.subPackets()) if (pushesSelf(sub)) return true;
		}
		return false;
	}

	// ------------------------------------------------------------ server thread

	/**
	 * Makes sure the network thread has handled every packet this thread sent so far, then reads them. Vanilla
	 * counts a packet on the sending thread before it hands it to the network thread, so we only wait when
	 * something went out since last time.
	 */
	public void catchUp() {
		waitForNetwork();
		drain();
	}

	/** Waits until the network thread has seen everything sent so far, without reading it yet. */
	public void waitForNetwork() {
		int sent = Priv.sentPackets(conn);
		if (sent == syncedSent) return;
		syncedSent = sent;
		if (!channel.isActive() || channel.eventLoop().inEventLoop()) return;
		try {
			Future<?> f = channel.eventLoop().submit(() -> {
			});
			f.awaitUninterruptibly(20, TimeUnit.MILLISECONDS);
		} catch (Throwable ignored) {
			// the loop is shutting down
		}
	}

	/** Our pings that went out so far, once {@link #waitForNetwork} returned: the stamp of a change made now. */
	public int pingsOut() {
		return pingsOut;
	}

	public boolean draining() {
		return draining;
	}

	/** Reads what went out, in order (server thread). */
	public void drain() {
		if (draining || out.isEmpty()) return;
		ServerGamePacketListenerImpl l = game();
		if (l == null) return;
		AcPlayer a = AntiCheat.of(l);
		draining = true;
		try {
			Object o;
			while ((o = out.poll()) != null) {
				if (o instanceof PingOut p) {
					a.lag.pingOut(p.index(), p.nanos(), p.endOfTick());
				} else {
					Outgoing.sent(a, (Packet<?>) o);
				}
			}
		} finally {
			draining = false;
		}
	}
}
