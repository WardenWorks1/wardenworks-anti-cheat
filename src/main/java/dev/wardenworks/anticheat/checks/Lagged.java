package dev.wardenworks.anticheat.checks;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;

/**
 * Something the server tells the client that makes it dig faster (Haste, the efficiency of the tool in hand). The
 * server uses a lower one right away, but the client digs with the old one until the packet gets there.
 */
final class Lagged {
	private final AcPlayer ac;
	/** The last one that went out, and the one the client had before it last dropped. */
	private double now, old;
	private int stamp = -1;
	/** The client tick the client got the drop at, -1 until then. */
	private long got = -1;
	/** The server tick we first saw the server with a lower one than it told the client, -1 when it told it. */
	private long untold = -1;
	/** Attribute changes go out a tick after the server has them, so it can be this many ticks (one to spare). */
	private static final int TELL_TICKS = 2;

	Lagged(AcPlayer ac, double start) {
		this.ac = ac;
		now = start;
	}

	/** This one goes out to the client now. */
	void sent(double v) {
		double before = now;
		now = v;
		untold = -1;
		if (v >= before) return;
		// dropped again before the client got the last drop: it may still have the higher one
		old = stamp >= 0 && got < 0 ? Math.max(old, before) : before;
		stamp = ac.lag.stamp();
		got = -1;
	}

	/** The best the client may still have had at some point since that tick: the server's own, or one from before. */
	double best(long since, double server) {
		tick();
		// Not even told yet. When the server hangs, a whole block of digging can come in between.
		if (now > server) {
			if (untold < 0) untold = AntiCheat.serverTicks;
			if (AntiCheat.serverTicks - untold <= TELL_TICKS) server = now;
		}
		// it digs with the old one until the tick after it got the drop
		return stamp >= 0 && (got < 0 || got + 1 >= since) ? Math.max(old, server) : server;
	}

	void tick() {
		if (stamp >= 0 && got < 0 && ac.lag.has(stamp)) got = ac.clientTicks;
	}
}
