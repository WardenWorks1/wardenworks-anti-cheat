package dev.wardenworks.anticheat.platform;

import net.minecraft.core.Holder;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffects;

/** The effects that got new names in 1.21.5. */
public final class Fx {
	private Fx() {
	}

	//#if MC >= 1.21.5
	public static final Holder<MobEffect> SPEED = MobEffects.SPEED;
	public static final Holder<MobEffect> SLOWNESS = MobEffects.SLOWNESS;
	public static final Holder<MobEffect> HASTE = MobEffects.HASTE;
	public static final Holder<MobEffect> MINING_FATIGUE = MobEffects.MINING_FATIGUE;
	public static final Holder<MobEffect> JUMP_BOOST = MobEffects.JUMP_BOOST;
	public static final Holder<MobEffect> RESISTANCE = MobEffects.RESISTANCE;
	//#else
	public static final Holder<MobEffect> SPEED = MobEffects.MOVEMENT_SPEED;
	public static final Holder<MobEffect> SLOWNESS = MobEffects.MOVEMENT_SLOWDOWN;
	public static final Holder<MobEffect> HASTE = MobEffects.DIG_SPEED;
	public static final Holder<MobEffect> MINING_FATIGUE = MobEffects.DIG_SLOWDOWN;
	public static final Holder<MobEffect> JUMP_BOOST = MobEffects.JUMP;
	public static final Holder<MobEffect> RESISTANCE = MobEffects.DAMAGE_RESISTANCE;
	//#endif
}
