package dev.wardenworks.anticheat.selftest;

import dev.wardenworks.anticheat.net.Outgoing;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.function.Consumer;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import org.jetbrains.annotations.Nullable;

/**
 * A connection with a bot on the other end. Packets to the bot go into its inbox (with lag); packets from the bot
 * come in through {@link #arrive}, on the bot network thread, the same way netty hands them over.
 */
final class BotConnection extends Connection {
	private final Bot bot;
	private final EmbeddedChannel ch = new EmbeddedChannel();

	private static final java.lang.reflect.Field CHANNEL = field("channel"), LISTENER = field("packetListener");
	private final dev.wardenworks.anticheat.platform.NetHandler net;

	private static java.lang.reflect.Field field(String name) {
		try {
			java.lang.reflect.Field f = Connection.class.getDeclaredField(dev.wardenworks.anticheat.platform.Priv.name(Connection.class, name));
			f.setAccessible(true);
			return f;
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	BotConnection(Bot bot) {
		super(PacketFlow.SERVERBOUND);
		this.bot = bot;
		try {
			CHANNEL.set(this, ch);
			// Paper reads the address when a player leaves
			field("address").set(this, new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 40000 + (bot.name.hashCode() & 0x3fff)));
		} catch (IllegalAccessException e) {
			throw new IllegalStateException(e);
		}
		// the anti-cheat's network hook, minus the pipeline: bot packets go through it by hand below
		net = dev.wardenworks.anticheat.platform.NetHandler.attach(this, ch);
	}

	@Override
	public <T extends PacketListener> void setupInboundProtocol(ProtocolInfo<T> info, T listener) {
		try {
			LISTENER.set(this, listener);
		} catch (IllegalAccessException e) {
			throw new IllegalStateException(e);
		}
	}

	@Override
	public void setupOutboundProtocol(ProtocolInfo<?> info) {
	}

	@Override
	//#if MC >= 1.21.6
	public void send(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush) {
	//#else
	public void send(Packet<?> packet, net.minecraft.network.@Nullable PacketSendListener listener, boolean flush) {
	//#endif
		// what the network hook lets out, in the order it goes out
		if (getPacketListener() instanceof net.minecraft.server.network.ServerGamePacketListenerImpl) {
			for (Packet<?> p : net.toClient(packet)) bot.passAntiEsp(p);
		} else {
			bot.fromServer(packet);
		}
		if (listener != null) {
			//#if MC >= 1.21.6
			try {
				listener.operationComplete(ch.newSucceededFuture());
			} catch (Exception ignored) {
			}
			//#else
			listener.onSuccess();
			//#endif
		}
	}

	@Override
	public void runOnceConnected(Consumer<Connection> consumer) {
		consumer.accept(this);
	}

	/** Network thread: a packet from the bot arrives. */
	void arrive(Packet<?> p) {
		Object m = net.fromClient(p);
		if (m != null) channelRead0(null, (Packet<?>) m);
	}

	void close() {
		ch.close();
	}
}
