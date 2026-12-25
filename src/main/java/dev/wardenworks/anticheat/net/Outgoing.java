package dev.wardenworks.anticheat.net;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerAbilitiesPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerRotationPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveMobEffectPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.ClientboundTickingStatePacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateMobEffectPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.EntityEvent;
import net.minecraft.world.level.GameType;

/**
 * Every packet going to a client, at the last step before the network (after Anti-ESP or any other mod changed or
 * held it back). We note what matters, and the next ping tells us when the client has it.
 */
public final class Outgoing {
	
	private Outgoing() {
	}

	/** A packet that went out to this player (server thread, in the order they went out). */
	public static void sent(AcPlayer ac, Packet<?> packet) {
		if (!AntiCheat.config.enabled) return;
		try {
			handle(ac, packet);
		} catch (Throwable t) {
			AntiCheat.bug("tracking " + packet.type().id() + " to " + ac.name(), t);
		}
	}

	private static boolean matters(Packet<?> p) {
		return !(p instanceof net.minecraft.network.protocol.common.ClientboundKeepAlivePacket)
				&& !(p instanceof net.minecraft.network.protocol.game.ClientboundSystemChatPacket)
				&& !(p instanceof net.minecraft.network.protocol.game.ClientboundPlayerChatPacket);
	}

	private static void handle(AcPlayer ac, Packet<?> packet) {
		int self = ac.player().getId();
		switch (packet) {
			case ClientboundBundlePacket b -> {
				for (Packet<?> sub : b.subPackets()) handle(ac, sub);
			}
			case ClientboundPlayerPositionPacket t -> {
				AcPlayer.Teleport tp = new AcPlayer.Teleport(t.id(), t.change(), t.relatives(), ac.lag.stamp());
				ac.teleportSent(tp);
			}
			case ClientboundPlayerRotationPacket r -> {
				ac.rotationEchoes++;
				ac.lag.stamp();
			}
			case ClientboundGameEventPacket g -> {
				if (g.getEvent() == ClientboundGameEventPacket.WIN_GAME || g.getEvent() == ClientboundGameEventPacket.DEMO_EVENT) ac.screenSent();
				if (g.getEvent() == ClientboundGameEventPacket.CHANGE_GAME_MODE) {
					ac.gameMode.sent(GameType.byId((int) g.getParam()), ac.lag.stamp());
				} else if (g.getEvent() == ClientboundGameEventPacket.START_RAINING || g.getEvent() == ClientboundGameEventPacket.STOP_RAINING
						|| g.getEvent() == ClientboundGameEventPacket.RAIN_LEVEL_CHANGE) {
					ac.movement.weatherSent();
				}
			}
			case ClientboundLoginPacket p -> {
				ac.reducedInfo = p.reducedDebugInfo();
				ac.gameMode.sent(p.commonPlayerSpawnInfo().gameType(), ac.lag.stamp());
				ac.respawnSent();
			}
			case ClientboundRespawnPacket p -> {
				ac.gameMode.sent(p.commonPlayerSpawnInfo().gameType(), ac.lag.stamp());
				ac.respawnSent();
				ac.border.clear();
				ac.entities.clear();
				ac.world.clear();
			}
			case ClientboundPlayerAbilitiesPacket a -> {
				ac.abilities.sent(new AcPlayer.Abilities(a.isFlying(), a.canFly(), a.canInstabuild(), a.getFlyingSpeed(), a.getWalkingSpeed()), ac.lag.stamp());
				ac.movement.abilitiesSent(a);
			}
			case ClientboundSetEntityMotionPacket m -> {
				if (dev.wardenworks.anticheat.platform.V.motionId(m) == self) {
					// NetHandler sent a ping right before, so we know the client can't have it before that pong
					ac.movement.velocitySent(dev.wardenworks.anticheat.platform.V.motion(m), false);
					if (ac.bed != null) ac.bed.pushed(dev.wardenworks.anticheat.platform.V.motion(m), false);
					else ac.guard.pushed(dev.wardenworks.anticheat.platform.V.motion(m), false);
				} else {
					ac.movement.entityPushed(dev.wardenworks.anticheat.platform.V.motionId(m), dev.wardenworks.anticheat.platform.V.motion(m));
				}
			}
			case ClientboundExplodePacket e -> e.playerKnockback().ifPresent(v -> {
				ac.movement.velocitySent(v, true);
				if (ac.bed != null) ac.bed.pushed(v, true);
				else ac.guard.pushed(v, true);
			});
			case ClientboundAddEntityPacket a -> {
				ac.entities.add(a);
				if (a.getType() == net.minecraft.world.entity.EntityType.FIREWORK_ROCKET) ac.movement.rocketSent(a.getId());
			}
			case net.minecraft.network.protocol.game.ClientboundBlockEventPacket e -> {
				if (e.getBlock() instanceof net.minecraft.world.level.block.ShulkerBoxBlock) ac.movement.lidMoving(e.getPos());
			}
			case net.minecraft.network.protocol.game.ClientboundEntityEventPacket e -> {
				int id = dev.wardenworks.anticheat.platform.Priv.entityId(e);
				if (id == self && (e.getEventId() == EntityEvent.REDUCED_DEBUG_INFO || e.getEventId() == EntityEvent.FULL_DEBUG_INFO)) ac.reducedInfo = e.getEventId() == EntityEvent.REDUCED_DEBUG_INFO;
				ac.movement.entityEvent(id, e.getEventId());
				if (ac.bed != null) ac.bed.entityEvent(id, e.getEventId());
				else ac.guard.entityEvent(id, e.getEventId());
			}
			case ClientboundRemoveEntitiesPacket r -> {
				ac.entities.remove(r.getEntityIds());
				ac.movement.removed(r.getEntityIds());
			}
			case ClientboundMoveEntityPacket m -> ac.entities.move(m);
			case ClientboundTeleportEntityPacket t -> {
				// the client applies it to its own player too, rotation and all (ClientPacketListener.handleTeleportEntity)
				if (t.id() == self) ac.invMove.turnSent();
				else if (t.id() == ac.player().getRootVehicle().getId()) {
					// what it rides goes there too, with this speed
					ac.movement.vehicleCorrected(t.id(), ac.player().getRootVehicle().position());
					ac.movement.entityPushed(t.id(), t.change().deltaMovement());
				}
				ac.entities.teleport(t);
			}
			case net.minecraft.network.protocol.game.ClientboundPlayerLookAtPacket l -> ac.invMove.turnSent();
			case ClientboundEntityPositionSyncPacket p -> ac.entities.sync(p);
			case ClientboundSetPassengersPacket p -> {
				// getting on turns the player to face where the vehicle faces
				for (int id : p.getPassengers()) if (id == self) ac.invMove.turnSent();
				ac.entities.passengers(p);
				ac.movement.passengersSent(p);
			}
			case ClientboundSetEntityDataPacket d -> {
				if (d.id() == self) ac.movement.dataSent(d);
				else ac.entities.data(d);
			}
			case ClientboundUpdateAttributesPacket u -> {
				if (u.getEntityId() == self) {
					ac.movement.attributesSent(u);
					ac.blocks.attributesSent(u);
				} else {
					ac.entities.attributes(u);
				}
			}
			case ClientboundUpdateMobEffectPacket e -> {
				if (e.getEntityId() == self) {
					ac.movement.effectSent(e);
					ac.blocks.effectSent(e.getEffect(), e.getEffectAmplifier() + 1);
				}
			}
			case ClientboundRemoveMobEffectPacket e -> {
				if (e.entityId() == self) {
					ac.movement.effectRemoved(e);
					ac.blocks.effectSent(e.effect(), 0);
				}
			}
			case ClientboundSetHealthPacket h -> ac.movement.healthSent(h.getFood());
			case net.minecraft.network.protocol.game.ClientboundOpenScreenPacket o -> {
				ac.note("> server opened menu #" + o.getContainerId());
				ac.menuOpened(o.getContainerId());
			}
			case net.minecraft.network.protocol.game.ClientboundContainerClosePacket c -> {
				ac.note("> server closed the screen");
				ac.screenSent();
			}
			case net.minecraft.network.protocol.game.ClientboundOpenBookPacket b -> ac.screenSent();
			case net.minecraft.network.protocol.game.ClientboundOpenSignEditorPacket b -> ac.screenSent();
			//#if MC >= 1.21.6
			case net.minecraft.network.protocol.common.ClientboundShowDialogPacket d -> ac.screenSent();
			case net.minecraft.network.protocol.common.ClientboundClearDialogPacket d -> ac.screenSent();
			//#endif
			case net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket k -> ac.screenSent();
			case net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket h -> {
				//#if MC >= 1.21.4
				int slot = h.slot();
				//#else
				int slot = h.getSlot();
				//#endif
				ac.heldSlotSent(slot);
				ac.movement.handItemSent(net.minecraft.world.InteractionHand.MAIN_HAND, ac.player().getInventory().getItem(slot));
			}
			case net.minecraft.network.protocol.game.ClientboundSetPlayerInventoryPacket i -> {
				if (i.slot() == ac.player().getInventory().getSelectedSlot()) ac.movement.handItemSent(net.minecraft.world.InteractionHand.MAIN_HAND, i.contents());
				else if (i.slot() == net.minecraft.world.entity.player.Inventory.SLOT_OFFHAND) ac.movement.handItemSent(net.minecraft.world.InteractionHand.OFF_HAND, i.contents());
			}
			case net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket i -> {
				// the inventory menu: hotbar at 36-44, off hand at 45
				if (i.getContainerId() == 0 && i.getSlot() == 36 + ac.player().getInventory().getSelectedSlot()) ac.movement.handItemSent(net.minecraft.world.InteractionHand.MAIN_HAND, i.getItem());
				else if (i.getContainerId() == 0 && i.getSlot() == 45) ac.movement.handItemSent(net.minecraft.world.InteractionHand.OFF_HAND, i.getItem());
			}
			case net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket i -> {
				if (i.containerId() == 0 && i.items().size() > 45) {
					ac.movement.handItemSent(net.minecraft.world.InteractionHand.MAIN_HAND, i.items().get(36 + ac.player().getInventory().getSelectedSlot()));
					ac.movement.handItemSent(net.minecraft.world.InteractionHand.OFF_HAND, i.items().get(45));
				}
			}
			//#if MC >= 1.21.11
			case net.minecraft.network.protocol.game.ClientboundMountScreenOpenPacket o -> ac.menuOpened(o.getContainerId());
			//#else
			case net.minecraft.network.protocol.game.ClientboundHorseScreenOpenPacket o -> ac.menuOpened(o.getContainerId());
			//#endif
			//#if MC >= 1.21.4
			case net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket v -> ac.movement.vehicleCorrected(ac.player().getRootVehicle().getId(), v.position());
			//#else
			case net.minecraft.network.protocol.game.ClientboundMoveVehiclePacket v -> ac.movement.vehicleCorrected(ac.player().getRootVehicle().getId(), new net.minecraft.world.phys.Vec3(v.getX(), v.getY(), v.getZ()));
			//#endif
			case ClientboundTickingStatePacket t -> ac.timer.tickRateSent(t.tickRate(), t.isFrozen());
			case ClientboundBlockUpdatePacket b -> {
				ac.world.block(b.getPos(), b.getBlockState());
				ac.blocks.blockSent(b.getPos(), b.getBlockState());
			}
			case ClientboundSectionBlocksUpdatePacket b -> b.runUpdates((pos, state) -> {
				ac.world.block(pos, state);
				ac.blocks.blockSent(pos, state);
			});
			case ClientboundLevelChunkWithLightPacket ch -> ac.world.chunk(ch.getX(), ch.getZ());
			case ClientboundForgetLevelChunkPacket f -> ac.world.forget(dev.wardenworks.anticheat.platform.V.x(f.pos()), dev.wardenworks.anticheat.platform.V.z(f.pos()));
			case ClientboundBlockChangedAckPacket a -> ac.world.ack(a.sequence());
			case net.minecraft.network.protocol.game.ClientboundInitializeBorderPacket b -> ac.border.sent(b);
			case net.minecraft.network.protocol.game.ClientboundSetBorderCenterPacket b -> ac.border.sent(b);
			case net.minecraft.network.protocol.game.ClientboundSetBorderSizePacket b -> ac.border.sent(b);
			case net.minecraft.network.protocol.game.ClientboundSetBorderLerpSizePacket b -> ac.border.sent(b);
			default -> {
			}
		}
	}
}
