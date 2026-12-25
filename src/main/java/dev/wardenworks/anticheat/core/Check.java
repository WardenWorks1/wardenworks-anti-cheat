package dev.wardenworks.anticheat.core;

import java.util.Locale;
import org.jetbrains.annotations.Nullable;

/** Every check. The name is what shows in alerts, logs and the config. */
public enum Check {
	MOVEMENT("Movement", Tier.CERTAIN, 0.5),
	FLY("Fly", Tier.CERTAIN, 0.5),
	SPEED("Speed", Tier.CERTAIN, 0.5),
	VELOCITY("Velocity", Tier.CERTAIN, 0.5),
	GROUND("Ground", Tier.CERTAIN, 0.5),
	TIMER("Timer", Tier.STRONG, 0.2),
	SPRINT("Sprint", Tier.STRONG, 0.5),
	REACH("Reach", Tier.CERTAIN, 0.2),
	AIM("Aim", Tier.CERTAIN, 0.2),
	WALL("Wall", Tier.CERTAIN, 0.2),
	MULTI("Multi", Tier.CERTAIN, 0.2),
	SWING("Swing", Tier.CERTAIN, 0.2),
	ORDER("Order", Tier.CERTAIN, 0.2),
	GHOST("Ghost", Tier.CERTAIN, 0.2),
	BUSY("Busy", Tier.STRONG, 0.2),
	PLACE("Place", Tier.CERTAIN, 0.2),
	BREAK("Break", Tier.CERTAIN, 0.2),
	NUKER("Nuker", Tier.CERTAIN, 0.2),
	/** Something else plays for them: Baritone, printers, area miners (checks/Bots). */
	BOT("Bot", Tier.STRONG, 0.02),
	BADPACKETS("BadPackets", Tier.CERTAIN, 0.02),
	PONG("Pong", Tier.CERTAIN, 0.02),
	FLOOD("Flood", Tier.CERTAIN, 0.02),
	VEHICLE("Vehicle", Tier.STRONG, 0.5),
	INVENTORY("Inventory", Tier.CERTAIN, 0.2);

	public enum Tier {
		/** A vanilla client can never do it. */
		CERTAIN,
		/** A vanilla client almost never does it. */
		STRONG,
		/** Only a hint. */
		WEAK
	}

	public final String id;
	public final Tier tier;
	/** How many violations go away per second without new ones. */
	public final double decayPerSecond;

	Check(String id, Tier tier, double decayPerSecond) {
		this.id = id;
		this.tier = tier;
		this.decayPerSecond = decayPerSecond;
	}

	public static @Nullable Check byId(String id) {
		for (Check c : values()) if (c.id.equalsIgnoreCase(id) || c.name().equals(id.toUpperCase(Locale.ROOT))) return c;
		return null;
	}
}
