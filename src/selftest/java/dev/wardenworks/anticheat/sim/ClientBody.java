package dev.wardenworks.anticheat.sim;

import com.mojang.authlib.GameProfile;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.Holder;
import net.minecraft.network.protocol.game.ClientboundPlayerAbilitiesPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateMobEffectPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;

/**
 * Test bots only: the bot's own player on its "client", stepped like the vanilla LocalPlayer. It's the same code the
 * movement check uses, so these tests check the lag, packet and timing side; the real client test checks the
 * physics against the real game.
 */
public final class ClientBody {
	public final SimPlayer p;
	public final SimPlayer.Plan plan = new SimPlayer.Plan();

	public ClientBody(ServerPlayer from) {
		p = new SimPlayer(from.level(), new GameProfile(UUID.nameUUIDFromBytes(("body:" + from.getScoreboardName()).getBytes()),
				from.getScoreboardName()));
		p.copyFrom(from, true);
		// a real client bumps into what it was sent (Anti-ESP's fake stone too)
		p.viewer = from;
	}

	public void tick() {
		p.fitEpoch++; // blocks may have changed
		p.clientTick(plan);
	}

	public void using(boolean using, ItemStack stack) {
		plan.using = using;
		p.useItem = using ? stack : ItemStack.EMPTY;
	}

	public boolean useBlocksSprint() {
		return p.useBlocksSprint();
	}

	public void moveLevel(ServerLevel l) {
		p.moveLevel(l);
	}

	public void abilities(ClientboundPlayerAbilitiesPacket a) {
		Abilities ab = p.getAbilities();
		ab.flying = a.isFlying();
		ab.instabuild = a.canInstabuild();
		ab.invulnerable = a.isInvulnerable();
		ab.mayfly = a.canFly();
		ab.setFlyingSpeed(a.getFlyingSpeed());
		ab.setWalkingSpeed(a.getWalkingSpeed());
	}

	public void attributes(ClientboundUpdateAttributesPacket u) {
		for (var a : u.getValues()) p.applyAttribute(a.attribute(), a.base(), a.modifiers());
	}

	public void effect(ClientboundUpdateMobEffectPacket e) {
		MobEffectInstance m = new MobEffectInstance(e.getEffect(), e.getEffectDurationTicks(), e.getEffectAmplifier());
		p.effects.put(m.getEffect(), m);
	}

	public void effectRemoved(Holder<MobEffect> e) {
		p.effects.remove(e);
	}

	/** Our own entity data: the same parts the check applies (flags, pose, item use flags). */
	public void data(List<SynchedEntityData.DataValue<?>> values) {
		ArrayList<SynchedEntityData.DataValue<?>> keep = new ArrayList<>(2);
		for (var v : values) {
			if (v.id() == SimPlayer.FLAGS_ID || v.id() == SimPlayer.POSE_ID || v.id() == SimPlayer.LIVING_FLAGS_ID) keep.add(v);
		}
		if (!keep.isEmpty()) p.getEntityData().assignValues(keep);
	}

	public static int livingFlagsId() {
		return SimPlayer.LIVING_FLAGS_ID;
	}

	public static String effects(SimPlayer s) {
		return SimPlayer.effectNames(s);
	}

	public void gameMode(GameType g) {
		p.mode = g;
	}

	public void boost() {
		p.fireworkBoost();
	}

	public void equipment(ServerPlayer from) {
		p.copyEquipment(from);
	}
}
