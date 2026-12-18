package dev.wardenworks.anticheat.net;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.Check;
import java.util.ArrayDeque;
import net.minecraft.network.protocol.common.ClientboundPingPacket;

/**
 * Tracks what the client has received, with ping/pong. After we send something that matters we send a ping.
 * The client answers pings in order, after handling everything sent before them. So when the pong for ping n
 * arrives, the client has everything sent before ping n.
 * <p>
 * A change made now gets {@link #stamp()}. It is surely on the client once {@link #has(int)} is true for that stamp.
 */
public final class Lag {
	/** Our ping ids: "WW" in the top two bytes, a counter below. Other mods' pongs are ignored. */
	public static final int ID_BASE = 0x57570000;
	static final int ID_MASK = 0xFFFF0000;

	private final AcPlayer ac;
	/** Pings sent and pongs received (in order). */
	private int sent, confirmed;
	private final ArrayDeque<long[]> pending = new ArrayDeque<>();
	private boolean dirty;
	/** A late stamp was handed out: ping at the end of the next tick too (see {@link #stampLate()}). */
	private boolean pingNextTick;
	private long lastPingNanos;
	/** Smoothed round trip time in ms, from our own pings. */
	private double rttMs = -1;
	private long lastRttMs;

	public Lag(AcPlayer ac) {
		this.ac = ac;
	}

	/**
	 * Stamp for a change being sent now. While we read the packets that went out it's the pings before the one being
	 * read; otherwise the pings that went out so far, once the network thread caught up.
	 */
	public int stamp() {
		dirty = true;
		var h = ac.handler;
		if (h == null || h.draining()) return sent;
		h.waitForNetwork();
		return Math.max(sent, h.pingsOut());
	}

	/**
	 * Stamp for a packet another plugin holds back until its next tick (Anti-ESP does that with block and chunk
	 * packets). It goes out after the ping at the end of this tick, so only the ping after that one counts, and that
	 * one gets sent at the end of the next tick.
	 */
	public int stampLate() {
		int s = stamp();
		pingNextTick = true;
		return s + 1;
	}

	/** Has the client surely got the change with this stamp? */
	public boolean has(int stamp) {
		return confirmed - stamp > 0;
	}

	public int confirmed() {
		return confirmed;
	}

	public int sent() {
		return sent;
	}

	/** Sends a ping now, so a change sent right after it can be told apart from older ones. */
	public void pingNow() {
		long now = System.nanoTime();
		dirty = false;
		lastPingNanos = now;
		if (ac.handler != null) {
			// numbered when it goes out (see NetHandler), so the numbers follow the real order on the wire
			ac.conn.send(new ClientboundPingPacket(dev.wardenworks.anticheat.platform.NetHandler.PLACEHOLDER));
			return;
		}
		int index = sent++;
		pending.add(new long[] {index, now});
		ac.conn.send(new ClientboundPingPacket(ID_BASE | (index & 0xFFFF)));
	}

	/** One of our pings went out with this number (read in order on the server thread). */
	public void pingOut(int index, long nanos) {
		pending.add(new long[] {index, nanos});
		sent = index + 1;
	}

	/** End of a server tick: ping if something changed, and at least once a second. */
	public void endServerTick() {
		boolean again = pingNextTick;
		pingNextTick = false;
		if (dirty || System.nanoTime() - lastPingNanos > 1_000_000_000L) pingNow();
		if (again) dirty = true;
	}

	/**
	 * A pong arrived (main thread, in order with everything else). Returns false if it isn't ours.
	 */
	public boolean pong(int id, long arrivedNanos) {
		if ((id & ID_MASK) != ID_BASE) return false;
		long[] p = pending.peek();
		if (p == null || (id & 0xFFFF) != (p[0] & 0xFFFF)) {
			ac.flag(Check.PONG, "Ping Spoof", 1, p == null ? "pong for a ping we never sent" : "pong out of order (" + (id & 0xFFFF) + ", expected " + (p[0] & 0xFFFF) + ")");
			return true;
		}
		pending.poll();
		confirmed++;
		long ms = Math.max(0, (arrivedNanos - p[1]) / 1_000_000L);
		lastRttMs = ms;
		rttMs = rttMs < 0 ? ms : rttMs * 0.8 + ms * 0.2;
		ac.confirmedUpTo(confirmed);
		return true;
	}

	/** How long the oldest unanswered ping has been waiting, in ms. 0 if none. */
	public long oldestWaitingMs() {
		long[] p = pending.peek();
		return p == null ? 0 : (System.nanoTime() - p[1]) / 1_000_000L;
	}

	/** Sent time of the ping with this index, if it's still unanswered. */
	public long sentNanos(int index) {
		for (long[] p : pending) if (p[0] == index) return p[1];
		return -1;
	}

	public int pingMs() {
		return rttMs < 0 ? -1 : (int) Math.round(rttMs);
	}

	public long lastPingMs() {
		return lastRttMs;
	}
}
