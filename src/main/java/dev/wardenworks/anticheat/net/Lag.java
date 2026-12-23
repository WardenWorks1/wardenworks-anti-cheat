package dev.wardenworks.anticheat.net;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.Check;
import dev.wardenworks.anticheat.core.LogFile;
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
	private long lastPingNanos;
	/** Smoothed round trip time in ms, from our own pings. */
	private double rttMs = -1;
	private long lastRttMs;
	/** When the last answer that counted got here. */
	private long lastPong;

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

	/** End-of-tick pings sent, and the ones that really went out by now. */
	private int tickPings, tickPingsOut;

	/** Makes sure this tick ends with a ping. Returns which one that is (see ClientWorld.tickPing). */
	public int wantTickPing() {
		dirty = true;
		return tickPings + 1;
	}

	/** Has the client surely got the change with this stamp? */
	public boolean has(int stamp) {
		return confirmed - stamp > 0;
	}

	public int confirmed() {
		return confirmed;
	}

	/** Pings the last pong went past without an answer of their own (lost or held back): [from, to). */
	private int skippedFrom, skippedTo;

	/**
	 * Did the last pong go past this ping without an answer for it? Then we can't tell when the client got it. Only
	 * meant for pings that pong just confirmed.
	 */
	public boolean skipped(int index) {
		return index - skippedFrom >= 0 && index - skippedTo < 0;
	}

	public int sent() {
		return sent;
	}

	/** Sends a ping now, so a change sent right after it can be told apart from older ones. */
	public void pingNow() {
		long now = System.nanoTime();
		dirty = false;
		lastPingNanos = now;
		tickPings++;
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
	public void pingOut(int index, long nanos, boolean endOfTick) {
		pending.add(new long[] {index, nanos});
		sent = index + 1;
		if (endOfTick) ac.world.tickPing(index, ++tickPingsOut);
	}

	/** End of a server tick: ping if something changed, and at least once a second. */
	public void endServerTick() {
		if (dirty || System.nanoTime() - lastPingNanos > 1_000_000_000L) pingNow();
	}

	/**
	 * A pong arrived (main thread, in order with everything else). Returns false if it isn't ours.
	 */
	public boolean pong(int id, long arrivedNanos) {
		if ((id & ID_MASK) != ID_BASE) return false;
		// Pongs come back in order. One for a later ping means the client never got the ones before it (another
		// plugin dropped or held them back), but it got everything sent before this one. Flagging that as Ping Spoof
		// kicked legit players: one lost ping made every pong after it "out of order".
		int skip = 0;
		boolean found = false;
		for (long[] q : pending) {
			if ((id & 0xFFFF) == (q[0] & 0xFFFF)) {
				found = true;
				break;
			}
			skip++;
		}
		if (!found) {
			// one we haven't sent yet: a real client can't answer that (it's guessing the next number to fake no lag)
			int i = id & 0xFFFF, back = (sent - i) & 0xFFFF;
			boolean past = sent < 0x10000 ? i < sent : back != 0 && back <= 0x8000;
			if (!past) ac.flag(Check.PONG, "Ping Spoof", 1, "pong for a ping we never sent");
			// otherwise one we already passed (held back and sent late): nothing new in it
			return true;
		}
		long[] p = null;
		heldSince = 0;
		skippedFrom = confirmed;
		skippedTo = confirmed + skip;
		for (int i = 0; i <= skip; i++) {
			p = pending.poll();
			confirmed++;
		}
		long ms = Math.max(0, (arrivedNanos - p[1]) / 1_000_000L);
		lastPong = arrivedNanos;
		lastRttMs = ms;
		rttMs = rttMs < 0 ? ms : rttMs * 0.8 + ms * 0.2;
		ac.timer.answered(p[1]);
		if (ac.bed != null) ac.bed.answered(p[1]);
		else ac.guard.answered(p[1]);
		ac.confirmedUpTo(confirmed);
		return true;
	}

	/** Since when we go on without its answers (System.nanoTime), 0 when it gives them. */
	private long heldSince;

	/**
	 * It surely handled this many of our pings a while ago (see ConnState), and a real client answers each one right then.
	 * One that keeps the answers to itself wants us to think that nothing we sent got there yet: no knockback, not off the
	 * boat, no new game mode. It got there, so it counts.
	 */
	public void handled(int pings) {
		long[] p = pending.peek();
		long now = System.nanoTime();
		// (a single one can get lost on the way there)
		if (pings - confirmed < 3 || p == null || now - p[1] < 3_000_000_000L) return;
		if (heldSince == 0) {
			heldSince = now;
			LogFile.write(ac.name() + " doesn't answer our pings (it has them): going on without the answers");
		}
		skippedFrom = confirmed;
		while (p != null && p[0] < pings) {
			pending.poll();
			confirmed++;
			ac.timer.answered(p[1]);
			p = pending.peek();
		}
		skippedTo = confirmed;
		ac.confirmedUpTo(confirmed);
	}

	/** How long the oldest unanswered ping has been waiting, in ms. 0 if none. */
	public long oldestWaitingMs() {
		if (heldSince != 0) return (System.nanoTime() - heldSince) / 1_000_000L + 3000;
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

	/** When its last answer got here (System.nanoTime). */
	public long lastPong() {
		return lastPong;
	}

	public long lastPingMs() {
		return lastRttMs;
	}
}
