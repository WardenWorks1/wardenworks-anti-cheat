package dev.wardenworks.anticheat.net;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPaddleBoatPacket;
//#if MC >= 1.21.4
import net.minecraft.network.protocol.game.ServerboundPickItemFromBlockPacket;
import net.minecraft.network.protocol.game.ServerboundPickItemFromEntityPacket;
//#endif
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
import net.minecraft.server.network.ServerGamePacketListenerImpl;

/**
 * Every game packet from a client, on the server thread, in the order it arrived, right before vanilla handles it.
 * Returning true drops the packet.
 */
public final class Incoming {
	private Incoming() {
	}

	public static boolean before(ServerGamePacketListenerImpl l, Packet<?> packet) {
		AcPlayer ac = AntiCheat.of(l);
		try {
			// clicks in our menus from a spectator, which vanilla would drop
			if (packet instanceof ServerboundContainerClickPacket c && dev.wardenworks.anticheat.cmd.StaffMenu.spectatorClick(l.player, c)) return true;
			if (!AntiCheat.config.enabled) {
				// keep the ping bookkeeping right so turning it back on works
				if (packet instanceof ServerboundPongPacket p) ac.pong(p);
				return false;
			}
			ac.seen(packet);
			ac.pvp.seen(packet);
			boolean refused = ac.bed != null && ac.bed.before(packet);
			if (refused && (ac.bed.geyser() || packet instanceof ServerboundMovePlayerPacket)) {
				ac.invMove.missed();
				return true;
			}
			// (what the looser checks turn down, the exact ones still have to know about)
			return refused | switch (packet) {
				case ServerboundPongPacket p -> {
					ac.pong(p);
					yield false;
				}
				case ServerboundClientTickEndPacket p -> {
					ac.tickEnd(ac.net.pollTickEnd());
					yield false;
				}
				case ServerboundMovePlayerPacket p -> ac.move(p);
				case ServerboundPlayerInputPacket p -> {
					ac.lateStage();
					ac.movement.input(p.input());
					yield false;
				}
				case ServerboundPlayerCommandPacket p -> ac.command(p);
				case ServerboundPlayerAbilitiesPacket p -> {
					ac.lateStage();
					yield ac.movement.flyingPacket(p.isFlying());
				}
				// Combat first, and both always run (Combat keeps track of every hit)
				case ServerboundInteractPacket p -> ac.combat.interact(p) | ac.pvp.entity(p);
				//#if MC >= 26.1
				case net.minecraft.network.protocol.game.ServerboundAttackPacket p -> ac.combat.interact(p) | ac.pvp.entity(p);
				//#endif
				case ServerboundSwingPacket p -> {
					ac.blocks.swung(p.getHand());
					yield ac.combat.swing(p.getHand());
				}
				case ServerboundPlayerActionPacket p -> ac.blocks.action(p, refused) | ac.pvp.action(p);
				case ServerboundUseItemOnPacket p -> {
					boolean dropped = ac.blocks.useItemOn(p) || refused;
					yield ac.pvp.useItemOn(p, dropped) || dropped;
				}
				case ServerboundUseItemPacket p -> {
					boolean dropped = ac.blocks.useItem(p) || ac.pvp.useItem(p);
					if (dropped) ac.movement.useTurnedDown(p.getHand());
					yield dropped;
				}
				case ServerboundSetCarriedItemPacket p -> ac.carriedItem(p.getSlot());
				case ServerboundContainerClickPacket p -> ac.invMove.click(p);
				case net.minecraft.network.protocol.game.ServerboundContainerClosePacket p -> {
					ac.group.clickOpen = false;
					ac.invMove.closed();
					yield false;
				}
				case ServerboundAcceptTeleportationPacket p -> {
					ac.acceptTeleport(p.getId());
					yield false;
				}
				//#if MC >= 1.21.4
				case ServerboundPlayerLoadedPacket p -> {
					ac.loaded();
					yield false;
				}
				//#endif
				case ServerboundMoveVehiclePacket p -> {
					ac.lateStage();
					yield ac.movement.vehicleMove(p);
				}
				case ServerboundPaddleBoatPacket p -> {
					ac.lateStage();
					yield false;
				}
				//#if MC >= 1.21.4
				case ServerboundPickItemFromBlockPacket p -> ac.pick() || ac.outOfOrder("pick block") || ac.inMenu("picked a block");
				case ServerboundPickItemFromEntityPacket p -> ac.pick() || ac.outOfOrder("pick block") || ac.inMenu("picked a block");
				//#else
				case net.minecraft.network.protocol.game.ServerboundPickItemPacket p -> ac.pick() || ac.outOfOrder("pick block") || ac.inMenu("picked a block");
				//#endif
				default -> false;
			};
		} catch (Throwable t) {
			AntiCheat.bug("handling " + packet.type().id() + " from " + ac.name(), t);
			return false;
		}
	}

	/** Right after vanilla handled the packet (not called for dropped ones). */
	public static void after(ServerGamePacketListenerImpl l, Packet<?> packet) {
		if (!AntiCheat.config.enabled) return;
		AcPlayer ac = AntiCheat.of(l);
		try {
			if (packet instanceof ServerboundMovePlayerPacket p) ac.movement.afterMove(p);
			else if (packet instanceof ServerboundInteractPacket || dev.wardenworks.anticheat.checks.Combat.isAttack(packet)) ac.combat.afterInteract(packet);
			else if (packet instanceof ServerboundUseItemPacket || packet instanceof ServerboundUseItemOnPacket) {
				ac.movement.afterUse(packet instanceof ServerboundUseItemPacket u ? u.getHand() : ((ServerboundUseItemOnPacket) packet).getHand());
			}
		} catch (Throwable t) {
			AntiCheat.bug("after " + packet.type().id() + " from " + ac.name(), t);
		}
	}
}
