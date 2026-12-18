package dev.wardenworks.anticheat.selftest;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;

/** The bots' "netty" thread: hands each bot's packets to the server when their lag is up. */
final class BotNet {
	private static final CopyOnWriteArrayList<Bot> bots = new CopyOnWriteArrayList<>();
	private static Thread thread;

	private BotNet() {
	}

	static synchronized void add(Bot b) {
		bots.add(b);
		if (thread == null) {
			thread = new Thread(BotNet::run, "Bot network");
			thread.setDaemon(true);
			thread.start();
		}
	}

	static void remove(Bot b) {
		bots.remove(b);
	}

	private static void run() {
		while (true) {
			long now = System.nanoTime();
			for (Bot b : bots) b.deliver(now);
			LockSupport.parkNanos(200_000L);
		}
	}
}
