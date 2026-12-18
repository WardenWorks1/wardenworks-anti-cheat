package dev.wardenworks.anticheat.checks;

import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Check;
import dev.wardenworks.anticheat.net.ConnState;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

/** Flood: far more packets per second than any client sends. Network thread. */
public final class Flood {
	private Flood() {
	}

	/** Over the limit this second. Returns true to drop the packet. */
	public static boolean tooMany(ServerGamePacketListenerImpl l, ConnState st) {
		var cfg = AntiCheat.config;
		if (!cfg.enabled || !cfg.on(Check.FLOOD.id)) return false;
		if (!st.flooding) {
			st.flooding = true;
			MinecraftServer s = AntiCheat.server;
			int n = st.lastSecond();
			if (s != null) s.execute(() -> {
				st.flooding = false;
				AntiCheat.of(l).flag(Check.FLOOD, "Packet Spam", 1, "more than " + AntiCheat.config.maxPacketsPerSecond + " packets in a second (" + n + ")");
			});
		}
		return !cfg.quiet(Check.FLOOD.id);
	}
}
