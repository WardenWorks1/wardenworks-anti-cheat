package dev.wardenworks.anticheat.sim;

import com.mojang.authlib.GameProfile;
import it.unimi.dsi.fastutil.objects.Object2DoubleArrayMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.stats.Stat;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.attributes.DefaultAttributes;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
//#if MC >= 1.21.11
import net.minecraft.world.item.component.UseEffects;
//#endif
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * A copy of the player that is never added to the world. Each client tick it is stepped the way the vanilla client
 * steps its own player (LocalPlayer in 1.21.11), with vanilla's own movement code, so we know where a legit client
 * can be. Everything that would touch the world (sounds, damage, game events, block effects) is switched off.
 */
public final class SimPlayer extends Player {
	public enum Fly {
		NONE, ON, OFF
	}

	/** What we know about one client tick. */
	public static final class Plan {
		public Input keys = Input.EMPTY, prevKeys = Input.EMPTY;
		public boolean sprint, glide, attackSlow, using;
		/** The client surely has 6 food or less. */
		public boolean hungry;
		/** Last tick matched exactly, so the wall bump from it is the client's too. */
		public boolean trustCollision;
		public Fly fly = Fly.NONE;
		public int boosts;
		/**
		 * Test bots only (null for the checks): decide sprint, flying and gliding at the point in the tick where the
		 * vanilla client does, from the state it has right then.
		 */
		public java.util.function.@Nullable Predicate<SimPlayer> sprintRule, glideRule;
		public java.util.function.@Nullable Function<SimPlayer, Fly> flyRule;
	}

	static final int FLAGS_ID = DATA_SHARED_FLAGS_ID.id();
	static final int POSE_ID = DATA_POSE.id();
	static final int LIVING_FLAGS_ID = DATA_LIVING_ENTITY_FLAGS.id();

	Input keys = Input.EMPTY;
	boolean crouching, usingItem;
	ItemStack useItem = ItemStack.EMPTY;
	GameType mode = GameType.SURVIVAL;
	final HashMap<Holder<MobEffect>, MobEffectInstance> effects = new HashMap<>();

	/** The real player whose client this copy plays: its blocks are the ones that client was sent (see ClientWorld.seen). */
	public @Nullable net.minecraft.server.level.ServerPlayer viewer;

	/** Test bots only (always null for the checks): what a hacked client changes in its own physics. */
	public static final class Hacks {
		/** Like Meteor's PlayerMoveEvent: changes the move before it's done (the velocity too, it's the same object there). */
		public java.util.function.@Nullable BiFunction<SimPlayer, Vec3, Vec3> move;
		/** What the body bumps into instead of the block it was sent (Jesus, Collisions). */
		public java.util.function.@Nullable BiFunction<BlockPos, BlockState, BlockState> block;
		/** Every block's friction (Slippy). NaN = off. */
		public float friction = Float.NaN;
		/** NoSlow: no cobweb, berry bush, slime, soul sand or honey slowdown. Jesus: stands on fluids. */
		public boolean noWeb, noBerry, noSlime, noBlockSpeed, walkOnFluid;
		/** Air speed in place of vanilla's (Meteor Flight velocity mode), sprinting gets 1.5 times it. NaN = off. */
		public float flyingSpeed = Float.NaN;
	}

	public @Nullable Hacks hacks;

	SimPlayer(Level level, GameProfile profile) {
		//#if MC >= 1.21.6
		super(level, profile);
		//#else
		super(level, BlockPos.ZERO, 0.0F, profile);
		//#endif
		setSilent(true);
		// make every attribute exist now, so saving and restoring always covers all of them
		BuiltInRegistries.ATTRIBUTE.listElements().forEach(h -> getAttributes().getInstance(h));
	}

	// ------------------------------------------------------------ syncing with the real player

	/** Starts over from what the server knows about the player. */
	void copyFrom(ServerPlayer p, boolean fresh) {
		if (level() != p.level()) setLevel(p.level());
		mode = p.gameMode();
		Abilities a = getAbilities(), b = p.getAbilities();
		a.flying = b.flying;
		a.mayfly = b.mayfly;
		a.instabuild = b.instabuild;
		a.invulnerable = b.invulnerable;
		a.setFlyingSpeed(b.getFlyingSpeed());
		a.setWalkingSpeed(b.getWalkingSpeed());
		getAttributes().assignAllValues(p.getAttributes());
		getAttributes().getAttributesToUpdate().clear();
		effects.clear();
		for (MobEffectInstance e : p.getActiveEffects()) effects.put(e.getEffect(), new MobEffectInstance(e));
		entityData.set(DATA_SHARED_FLAGS_ID, p.getEntityData().get(DATA_SHARED_FLAGS_ID));
		entityData.set(DATA_LIVING_ENTITY_FLAGS, (byte) 0);
		setPose(p.getPose());
		refreshDimensions();
		copyEquipment(p);
		setPos(p.position());
		setOldPosAndRot();
		setYRot(p.getYRot());
		setXRot(p.getXRot());
		setDeltaMovement(Vec3.ZERO);
		setOnGround(p.onGround());
		fallDistance = p.fallDistance;
		setSpeed((float) getAttributeValue(Attributes.MOVEMENT_SPEED));
		stuckSpeedMultiplier = Vec3.ZERO;
		dev.wardenworks.anticheat.platform.Priv.setNoJumpDelay(this, 0);
		jumpTriggerTime = 0;
		crouching = p.isCrouching();
		usingItem = false;
		useItem = ItemStack.EMPTY;
		firstTick = fresh;
	}

	void copyEquipment(Player p) {
		for (EquipmentSlot s : EquipmentSlot.VALUES) {
			//#if MC >= 1.21.5
			if (s.getType() == EquipmentSlot.Type.HUMANOID_ARMOR) equipment.set(s, p.getItemBySlot(s));
			//#else
			if (s.getType() == EquipmentSlot.Type.HUMANOID_ARMOR) getInventory().armor.set(s.getIndex(), p.getItemBySlot(s));
			//#endif
		}
	}

	void moveLevel(ServerLevel l) {
		if (level() != l) setLevel(l);
	}

	// ------------------------------------------------------------ one client tick

	/** One client tick of the local player, in vanilla order. Packet effects and boosts are applied before this. */
	void clientTick(Plan t) {
		// Minecraft.tick: handleKeybinds runs before entities tick; a sprint hit slows you there
		if (t.attackSlow) {
			setDeltaMovement(getDeltaMovement().multiply(0.6, 1.0, 0.6));
			setSprinting(false);
		}
		usingItem = t.using;
		// ClientLevel.tickNonPassenger
		setOldPosAndRot();
		tickCount++;
		// Player.tick
		noPhysics = isSpectator();
		if (isSpectator() || isPassenger()) setOnGround(false);
		updateIsUnderwater();
		// Entity.baseTick, the parts that matter on the client
		dev.wardenworks.anticheat.platform.Priv.setInBlockState(this, null);
		wasInPowderSnow = isInPowderSnow;
		isInPowderSnow = false;
		//#if MC >= 26.1
		wasEyeInWater = isEyeInFluid(FluidTags.WATER);
		updateFluidInteraction();
		//#else
		updateInWaterStateAndDoFluidPushing();
		dev.wardenworks.anticheat.platform.Priv.updateFluidOnEyes(this);
		//#endif
		updateSwimming();
		if (isInLava()) fallDistance *= 0.5;
		firstTick = false;
		// LivingEntity.tick -> LocalPlayer.aiStep
		clientAiStep(t);
		// LivingEntity.tick end: attribute changes take effect (scale changes the size here)
		if (getAttributes().getAttributesToUpdate().stream().anyMatch(a -> a.getAttribute().is(Attributes.SCALE))) refreshDimensions();
		getAttributes().getAttributesToUpdate().clear();
		// Player.tick end
		double x = Mth.clamp(getX(), -2.9999999E7, 2.9999999E7);
		double z = Mth.clamp(getZ(), -2.9999999E7, 2.9999999E7);
		if (x != getX() || z != getZ()) setPos(x, getY(), z);
		updatePlayerPose();
	}

	private void clientAiStep(Plan t) {
		Abilities ab = getAbilities();
		// crouching is decided before the new keys are read, so it uses last tick's shift key
		keys = t.prevKeys;
		// same answer as vanilla's order, but the crouching box sits inside the standing one, so when it fits standing
		// (nearly always) there's no need to test crouching too
		boolean can = !ab.flying && !isSwimming() && !isPassenger();
		if (!can) crouching = false;
		else if (isShiftKeyDown()) crouching = canPlayerFitWithinBlocksAndEntitiesWhen(Pose.CROUCHING);
		else crouching = !isSleeping() && !canPlayerFitWithinBlocksAndEntitiesWhen(Pose.STANDING) && canPlayerFitWithinBlocksAndEntitiesWhen(Pose.CROUCHING);
		keys = t.keys;
		//#if MC >= 1.21.5
		Vec2 move = new Vec2(impulse(keys.left(), keys.right()), impulse(keys.forward(), keys.backward())).normalized();
		//#else
		Vec2 move = new Vec2(impulse(keys.left(), keys.right()), impulse(keys.forward(), keys.backward()));
		//#endif
		if (!noPhysics && suffocatesNear()) {
			moveTowardsClosestSpace(getX() - getBbWidth() * 0.35, getZ() + getBbWidth() * 0.35);
			moveTowardsClosestSpace(getX() - getBbWidth() * 0.35, getZ() - getBbWidth() * 0.35);
			moveTowardsClosestSpace(getX() + getBbWidth() * 0.35, getZ() - getBbWidth() * 0.35);
			moveTowardsClosestSpace(getX() + getBbWidth() * 0.35, getZ() + getBbWidth() * 0.35);
		}
		// sprint: the client tells us the result right after this (sprint commands)
		boolean sprint = t.sprintRule != null ? t.sprintRule.test(this) : t.sprint && !mustStopSprint(t);
		if (isSprinting() != sprint) setSprinting(sprint);
		// flying toggled by double jump, which only works when allowed to fly
		Fly fly = t.flyRule != null ? t.flyRule.apply(this) : t.fly;
		if (fly == Fly.ON && !ab.flying && (ab.mayfly || isSpectator())) {
			ab.flying = true;
			if (onGround()) jumpFromGround();
		} else if (fly == Fly.OFF) {
			ab.flying = false;
		}
		if (t.glideRule != null) t.glideRule.test(this);
		else if (t.glide && !isFallFlying()) setSharedFlag(7, true);
		if (isInWater() && keys.shift() && isAffectedByFluids()) goDownInWater();
		if (ab.flying) {
			int i = 0;
			if (keys.shift()) i--;
			if (keys.jump()) i++;
			if (i != 0) setDeltaMovement(getDeltaMovement().add(0.0, i * ab.getFlyingSpeed() * 3.0F, 0.0));
		}
		// Player.aiStep
		if (jumpTriggerTime > 0) jumpTriggerTime--;
		if (ab.flying && !isPassenger()) resetFallDistance();
		// LivingEntity.aiStep
		int noJump = dev.wardenworks.anticheat.platform.Priv.noJumpDelay(this);
		if (noJump > 0) dev.wardenworks.anticheat.platform.Priv.setNoJumpDelay(this, --noJump);
		Vec3 v = getDeltaMovement();
		double d = v.x, e = v.y, f = v.z;
		//#if MC >= 1.21.5
		if (v.horizontalDistanceSqr() < 9.0E-6) {
			d = 0.0;
			f = 0.0;
		}
		//#else
		if (Math.abs(v.x) < 0.003) d = 0.0;
		if (Math.abs(v.z) < 0.003) f = 0.0;
		//#endif
		if (Math.abs(v.y) < 0.003) e = 0.0;
		setDeltaMovement(d, e, f);
		Vec2 in = modifyInput(move);
		xxa = in.x;
		zza = in.y;
		jumping = keys.jump();
		if (isImmobile()) {
			jumping = false;
			xxa = 0.0F;
			zza = 0.0F;
		}
		if (jumping && isAffectedByFluids()) {
			double g = isInLava() ? getFluidHeight(FluidTags.LAVA) : getFluidHeight(FluidTags.WATER);
			boolean bl = isInWater() && g > 0.0;
			double h = getFluidJumpThreshold();
			if (!bl || onGround() && !(g > h)) {
				if (!isInLava() || onGround() && !(g > h)) {
					if ((onGround() || bl && g <= h) && dev.wardenworks.anticheat.platform.Priv.noJumpDelay(this) == 0) {
						jumpFromGround();
						dev.wardenworks.anticheat.platform.Priv.setNoJumpDelay(this, 10);
					}
				} else {
					jumpInLiquid(FluidTags.LAVA);
				}
			} else {
				jumpInLiquid(FluidTags.WATER);
			}
		} else {
			dev.wardenworks.anticheat.platform.Priv.setNoJumpDelay(this, 0);
		}
		if (hasEffect(MobEffects.SLOW_FALLING) || hasEffect(MobEffects.LEVITATION)) resetFallDistance();
		travel(new Vec3(xxa, yya, zza));
		applyEffectsFromBlocks();
		// Player.aiStep after the move
		setSpeed((float) getAttributeValue(Attributes.MOVEMENT_SPEED));
		// LocalPlayer.aiStep end: landing stops creative flight
		if (onGround() && ab.flying && !isSpectator()) ab.flying = false;
	}

	/**
	 * LocalPlayer.aiStep stops a sprint every tick when one of these is true, whatever the client says. Only the
	 * parts we surely know.
	 */
	private boolean mustStopSprint(Plan t) {
		Abilities ab = getAbilities();
		boolean possible = !hasEffect(MobEffects.BLINDNESS) && !isPassenger() && !(t.hungry && !ab.mayfly);
		boolean forward = keys.forward() && !keys.backward();
		if (isSwimming()) return !possible || !isInWater() || !forward && !onGround() && !keys.shift();
		return !possible || !ab.flying && isInWater() && !isUnderWater() || !forward
				|| t.trustCollision && horizontalCollision && !minorHorizontalCollision;
	}

	/**
	 * LocalPlayer.isHorizontalCollisionMinor: a wall hit at under 8 degrees from where the keys point doesn't stop a
	 * sprint. Entity's version always says no, which stopped our sprint every time the client brushed a wall.
	 */
	@Override
	protected boolean isHorizontalCollisionMinor(Vec3 v) {
		float f = getYRot() * 0.017453292F;
		double sin = Mth.sin(f), cos = Mth.cos(f);
		double x = xxa * cos - zza * sin;
		double z = zza * cos + xxa * sin;
		double in = Mth.square(x) + Mth.square(z);
		double mv = Mth.square(v.x) + Mth.square(v.z);
		if (in < 1.0E-5F || mv < 1.0E-5F) return false;
		return Math.acos((x * v.x + z * v.z) / Math.sqrt(in * mv)) < 0.13962634F;
	}

	private static float impulse(boolean a, boolean b) {
		return a == b ? 0.0F : a ? 1.0F : -1.0F;
	}

	/** LocalPlayer.modifyInput */
	private Vec2 modifyInput(Vec2 v) {
		//#if MC < 1.21.5
		// before 1.21.5: no square movement fix, and LivingEntity.aiStep does the 0.98 after the jump
		float x = v.x, y = v.y;
		//#if MC >= 1.21.4
		if (isUsingItem() && !isPassenger()) {
			x *= 0.2F;
			y *= 0.2F;
		}
		if (isCrouching() || isVisuallyCrawling()) {
			float s = (float) getAttributeValue(Attributes.SNEAKING_SPEED);
			x *= s;
			y *= s;
		}
		//#else
		// 1.21.3: KeyboardInput.tick slows sneaking first, then aiStep slows item use
		if (isCrouching() || isVisuallyCrawling()) {
			float s = (float) getAttributeValue(Attributes.SNEAKING_SPEED);
			x *= s;
			y *= s;
		}
		if (isUsingItem() && !isPassenger()) {
			x *= 0.2F;
			y *= 0.2F;
		}
		//#endif
		x *= 0.98F;
		y *= 0.98F;
		return new Vec2(x, y);
		//#else
		if (v.lengthSquared() == 0.0F) return v;
		Vec2 r = v.scale(0.98F);
		if (isUsingItem() && !isPassenger()) r = r.scale(useSpeed());
		if (isCrouching() || isVisuallyCrawling()) r = r.scale((float) getAttributeValue(Attributes.SNEAKING_SPEED));
		float len = r.length();
		if (len <= 0.0F) return r;
		Vec2 unit = r.scale(1.0F / len);
		float ax = Math.abs(unit.x), ay = Math.abs(unit.y);
		float k = ay > ax ? ax / ay : ay / ax;
		float g = Mth.sqrt(1.0F + Mth.square(k));
		return unit.scale(Math.min(len * g, 1.0F));
		//#endif
	}

	/** How much using the item slows you. Before 1.21.11 every item was 0.2. */
	float useSpeed() {
		//#if MC >= 1.21.11
		return useItem.getOrDefault(DataComponents.USE_EFFECTS, UseEffects.DEFAULT).speedMultiplier();
		//#else
		return 0.2F;
		//#endif
	}

	boolean useBlocksSprint() {
		//#if MC >= 1.21.11
		return usingItem && !useItem.getOrDefault(DataComponents.USE_EFFECTS, UseEffects.DEFAULT).canSprint();
		//#else
		return usingItem;
		//#endif
	}

	/** LocalPlayer.moveTowardsClosestSpace: pushes you out of a block you are stuck in. */
	private void moveTowardsClosestSpace(double x, double z) {
		BlockPos pos = BlockPos.containing(x, getY(), z);
		if (!suffocatesAt(pos)) return;
		double fx = x - pos.getX();
		double fz = z - pos.getZ();
		Direction best = null;
		double bestDist = Double.MAX_VALUE;
		for (Direction dir : new Direction[] {Direction.WEST, Direction.EAST, Direction.NORTH, Direction.SOUTH}) {
			double i = dir.getAxis().choose(fx, 0.0, fz);
			double j = dir.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 1.0 - i : i;
			if (j < bestDist && !suffocatesAt(pos.relative(dir))) {
				bestDist = j;
				best = dir;
			}
		}
		if (best != null) {
			Vec3 v = getDeltaMovement();
			if (best.getAxis() == Direction.Axis.X) setDeltaMovement(0.1 * best.getStepX(), v.y, v.z);
			else setDeltaMovement(v.x, v.y, 0.1 * best.getStepZ());
		}
	}

	/**
	 * Cheap first look for the four moveTowardsClosestSpace calls: one query over the block columns all four look at.
	 * Nothing suffocating in there means none of them would do anything.
	 */
	private boolean suffocatesNear() {
		AABB b = getBoundingBox();
		double r = getBbWidth() * 0.35;
		double x0 = Math.floor(getX() - r), x1 = Math.floor(getX() + r) + 1, z0 = Math.floor(getZ() - r), z1 = Math.floor(getZ() + r) + 1;
		return level().collidesWithSuffocatingBlock(this, new AABB(x0, b.minY, z0, x1, b.maxY, z1).deflate(1.0E-7));
	}

	private boolean suffocatesAt(BlockPos pos) {
		AABB b = getBoundingBox();
		AABB c = new AABB(pos.getX(), b.minY, pos.getZ(), pos.getX() + 1.0, b.maxY, pos.getZ() + 1.0).deflate(1.0E-7);
		return level().collidesWithSuffocatingBlock(this, c);
	}

	/** A firework rocket pulling a gliding player (FireworkRocketEntity.tick). */
	void fireworkBoost() {
		if (!isFallFlying()) return;
		Vec3 look = getLookAngle();
		Vec3 v = getDeltaMovement();
		setDeltaMovement(v.add(look.x * 0.1 + (look.x * 1.5 - v.x) * 0.5, look.y * 0.1 + (look.y * 1.5 - v.y) * 0.5, look.z * 0.1 + (look.z * 1.5 - v.z) * 0.5));
	}

	/** What the client does with an attribute packet for itself. */
	void applyAttribute(Holder<net.minecraft.world.entity.ai.attributes.Attribute> attribute, double base,
			Iterable<net.minecraft.world.entity.ai.attributes.AttributeModifier> modifiers) {
		AttributeInstance a = getAttributes().getInstance(attribute);
		if (a == null) return;
		a.setBaseValue(base);
		a.removeModifiers();
		for (var m : modifiers) a.addTransientModifier(m);
	}

	/**
	 * Vanilla's jump. Paper gives a player the sprint boost at most once every 250 ms of real time, and the copy jumps
	 * many times a tick while it tries guesses. (Player.jumpFromGround only adds stats and hunger, both off here.)
	 */
	@Override
	public void jumpFromGround() {
		float power = getJumpPower();
		if (power <= 1.0E-5F) return;
		Vec3 v = getDeltaMovement();
		setDeltaMovement(v.x, Math.max(power, v.y), v.z);
		if (isSprinting()) {
			float f = getYRot() * (float) (Math.PI / 180.0);
			addDeltaMovement(new Vec3(-Mth.sin(f) * 0.2, 0.0, Mth.cos(f) * 0.2));
		}
	}

	//#if MC >= 1.21.6
	/** Not a real player, so not on anyone's locator bar (every move would ask the waypoint manager otherwise). */
	@Override
	public boolean isTransmittingWaypoint() {
		return false;
	}
	//#endif

	//#if MC >= 1.21.6
	/** The client can stand on a happy ghast that's moving, the server's rule says it can't. */
	@Override
	public boolean canCollideWith(net.minecraft.world.entity.Entity e) {
		return dev.wardenworks.anticheat.platform.V.ghastTop(e, this, 0) && !isPassengerOfSameVehicle(e) || super.canCollideWith(e);
	}
	//#endif

	/** Vanilla's rule. Paper also counts a player that isn't in a world as frozen, and the copy never is in one. */
	@Override
	protected boolean isImmobile() {
		return isDeadOrDying() || isSleeping();
	}

	/**
	 * LivingEntity.handleRelativeFrictionAndCalculateMovement: pushing into a wall or holding jump on a ladder (or on
	 * powder snow it can walk on) sets the climb speed outright, whatever it was going before. True if the last move
	 * did that.
	 */
	public boolean climbSpeedSet() {
		return !getAbilities().flying && !isFallFlying() && !isInWater() && !isInLava() && (horizontalCollision || jumping)
				&& (onClimbable() || wasInPowderSnow && net.minecraft.world.level.block.PowderSnowBlock.canEntityWalkOnPowderSnow(this));
	}

	/**
	 * On a ladder or a vine, pushing into a wall or holding jump climbs. That goes by the spot the tick ends at, so a
	 * mob or a player pushing you a hair further, into the ladder's block or against the wall, starts a climb our copy
	 * didn't see coming (flagged Fast Climb, standing still with a shop open). So once our copy is where the client
	 * says it is, this works the climb out again from there. wall: the client says it ran into one, which only counts
	 * next to a real one.
	 */
	void climbFrom(boolean wall) {
		if (swam || isInWater() || isInLava() || getAbilities().flying || isFallFlying() || wasInPowderSnow
				|| hasEffect(net.minecraft.world.effect.MobEffects.LEVITATION)) return;
		double up = verticalCollision ? 0 : wanted.y, g = getGravity();
		if (up <= 0 && hasEffect(net.minecraft.world.effect.MobEffects.SLOW_FALLING)) g = Math.min(g, 0.01);
		double climb = (0.2 - g) * 0.98F;
		Vec3 v = getDeltaMovement();
		if (onClimbable() && (jumping || wall && (horizontalCollision || besideWall()))) setDeltaMovement(v.x, climb, v.z);
		else if (Math.abs(v.y - climb) < 1e-6) setDeltaMovement(v.x, (up - g) * 0.98F, v.z);
	}

	private boolean besideWall() {
		AABB b = getBoundingBox();
		return !level().noCollision(this, new AABB(b.minX - 0.02, b.minY + 0.01, b.minZ - 0.02, b.maxX + 0.02, b.maxY - 0.01, b.maxZ + 0.02));
	}

	/** How far the last tick's move wanted to go, before walls and edges cut it short. */
	Vec3 wanted = Vec3.ZERO;
	/** The last tick's move was a swim, in water or lava. Falling into it from above isn't, that tick still moves like in air. */
	boolean swam;

	/** What standing on the block under this spot leaves of the sideways speed each tick. */
	double groundFriction(Vec3 at) {
		return level().getBlockState(BlockPos.containing(at.x, at.y - 0.500001, at.z)).getBlock().getFriction() * 0.91F;
	}

	@Override
	public void move(net.minecraft.world.entity.MoverType type, Vec3 delta) {
		if (hacks != null && hacks.move != null && type == net.minecraft.world.entity.MoverType.SELF) {
			boolean same = delta == getDeltaMovement();
			delta = hacks.move.apply(this, delta);
			if (same) setDeltaMovement(delta);
		}
		if (type == net.minecraft.world.entity.MoverType.SELF) {
			wanted = stuckSpeedMultiplier.lengthSqr() > 1.0E-7 ? delta.multiply(stuckSpeedMultiplier) : delta;
			swam = isInWater() || isInLava();
		}
		if (border == null) super.move(type, delta);
		else moveOwnBorder(type, delta);
	}

	/** The world border walls it runs into instead of the level's: min x, min z, max x, max z. Null for the level's. */
	public double @Nullable [] border;

	/** A move that goes on past the level's border, and stops at our own. */
	private void moveOwnBorder(net.minecraft.world.entity.MoverType type, Vec3 delta) {
		boolean stuck = stuckSpeedMultiplier.lengthSqr() > 1.0E-7;
		Vec3 from = position(), v = stuck ? Vec3.ZERO : getDeltaMovement(), want = stuck ? delta.multiply(stuckSpeedMultiplier) : delta;
		AABB was = getBoundingBox();
		super.move(type, delta);
		Vec3 now = getDeltaMovement();
		double[] w = border, lv = dev.wardenworks.anticheat.world.ClientBorder.of(level());
		double vx = now.x, vz = now.z;
		boolean changed = false;
		double x = pastWall(want.x - (getX() - from.x), getBoundingBox().minX, getBoundingBox().maxX, lv[0], lv[2]);
		if (x != 0 && noBlocks(getBoundingBox().expandTowards(x, 0, 0))) {
			setPos(getX() + x, getY(), getZ());
			vx = v.x;
			changed = true;
		}
		double z = pastWall(want.z - (getZ() - from.z), getBoundingBox().minZ, getBoundingBox().maxZ, lv[1], lv[3]);
		if (z != 0 && noBlocks(getBoundingBox().expandTowards(0, 0, z))) {
			setPos(getX(), getY(), getZ() + z);
			vz = v.z;
			changed = true;
		}
		// a border only stops what's inside of it
		boolean in = was.minX >= w[0] - 1.0E-6 && was.maxX <= w[2] + 1.0E-6 && was.minZ >= w[1] - 1.0E-6 && was.maxZ <= w[3] + 1.0E-6;
		AABB b = getBoundingBox();
		if (in) {
			double dx = b.minX < w[0] ? w[0] - b.minX : b.maxX > w[2] ? w[2] - b.maxX : 0;
			double dz = b.minZ < w[1] ? w[1] - b.minZ : b.maxZ > w[3] ? w[3] - b.maxZ : 0;
			if (dx != 0 || dz != 0) setPos(getX() + dx, getY(), getZ() + dz);
			if (dx != 0) vx = 0;
			if (dz != 0) vz = 0;
			changed |= dx != 0 || dz != 0;
		}
		if (!changed) return;
		setDeltaMovement(vx, now.y, vz);
		horizontalCollision = Math.abs(want.x - (getX() - from.x)) > 1.0E-5 || Math.abs(want.z - (getZ() - from.z)) > 1.0E-5;
		if (!horizontalCollision) minorHorizontalCollision = false;
	}

	/** What's left of a move that ended right at a border wall, 0 if it didn't. */
	private static double pastWall(double left, double min, double max, double low, double high) {
		return left < -1.0E-7 && Math.abs(min - low) < 1.0E-5 || left > 1.0E-7 && Math.abs(max - high) < 1.0E-5 ? left : 0;
	}

	private boolean noBlocks(AABB box) {
		return !level().getBlockCollisions(this, box.deflate(1.0E-6)).iterator().hasNext();
	}

	/**
	 * Vanilla's block effects for an entity would touch the world (pressure plates, turtle eggs, redstone ore, dripleaf,
	 * plugin events). Off for the copy; {@link #applyEffectsFromBlocks()} runs just the movement part instead.
	 */
	@Override
	public boolean isAffectedByBlocks() {
		return false;
	}

	@Override
	public boolean canUsePortal(boolean allowPassengers) {
		return false;
	}

	/** Same as vanilla's, with SimBlocks in place of each block's stepOn and entityInside. */
	//#if MC >= 1.21.5
	@Override
	protected void applyEffectsFromBlocks() {
		// collects this tick's moves into the list vanilla walks (its own effects do nothing, see isAffectedByBlocks)
		super.applyEffectsFromBlocks();
		//#else
	@Override
	public void applyEffectsFromBlocks() {
		//#endif
		if (isRemoved() || noPhysics) return;
		if (onGround()) SimBlocks.stepOn(level().getBlockState(getOnPosLegacy()).getBlock(), this);
		it.unimi.dsi.fastutil.longs.LongOpenHashSet visited = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
		//#if MC >= 1.21.9
		for (Object o : dev.wardenworks.anticheat.platform.Priv.movementsThisTick(this)) {
			Vec3 from = dev.wardenworks.anticheat.platform.Priv.movementFrom(o);
			Vec3 to = dev.wardenworks.anticheat.platform.Priv.movementTo(o);
			java.util.Optional<Vec3> axisMove = dev.wardenworks.anticheat.platform.Priv.movementAxis(o);
			Vec3 d = to.subtract(from);
			int i = 16;
			if (axisMove.isPresent() && d.lengthSqr() > 0.0) {
				Vec3 at = from;
				for (net.minecraft.core.Direction.Axis axis : net.minecraft.core.Direction.axisStepOrder(axisMove.get())) {
					double v = d.get(axis);
					if (v != 0.0) {
						Vec3 next = at.relative(axis.getPositive(), v);
						i -= insideSteps(at, next, visited, i);
						at = next;
					}
				}
			} else {
				i -= insideSteps(from, to, visited, 16);
			}
			if (i <= 0) insideSteps(to, to, visited, 1);
		}
		//#elif MC >= 1.21.6
		// 1.21.6 to 1.21.8: no 16 step limit, and the step order comes from the move itself
		for (Object o : dev.wardenworks.anticheat.platform.Priv.movementsThisTick(this)) {
			Vec3 from = dev.wardenworks.anticheat.platform.Priv.movementFrom(o);
			Vec3 to = dev.wardenworks.anticheat.platform.Priv.movementTo(o);
			Vec3 d = to.subtract(from);
			if (dev.wardenworks.anticheat.platform.Priv.movementAxisIndependent(o) && d.lengthSqr() > 0.0) {
				Vec3 at = from;
				for (net.minecraft.core.Direction.Axis axis : Math.abs(d.x) < Math.abs(d.z) ? AXES_YZX : AXES_YXZ) {
					double v = d.get(axis);
					if (v != 0.0) {
						Vec3 next = at.relative(axis.getPositive(), v);
						insideSteps(at, next, visited);
						at = next;
					}
				}
			} else {
				insideSteps(from, to, visited);
			}
		}
		//#elif MC >= 1.21.5
		for (Object o : dev.wardenworks.anticheat.platform.Priv.movementsThisTick(this)) {
			Vec3 from = dev.wardenworks.anticheat.platform.Priv.movementFrom(o);
			Vec3 to = dev.wardenworks.anticheat.platform.Priv.movementTo(o);
			net.minecraft.world.phys.AABB box = makeBoundingBox(to).deflate(1.0E-5F);
			net.minecraft.world.level.BlockGetter.forEachBlockIntersectedBetween(from, to, box, (pos, index) -> {
				if (!isAlive()) return;
				BlockState state = level().getBlockState(pos);
				if (state.isAir() || !visited.add(pos.asLong())) return;
				net.minecraft.world.phys.shapes.VoxelShape shape = state.getEntityInsideCollisionShape(level(), pos, this);
				if (shape == net.minecraft.world.phys.shapes.Shapes.block() || movedInto(from, to, shape.move(new Vec3(pos)).toAabbs())) {
					SimBlocks.inside(state, level(), pos, this, true);
				}
			});
		}
		//#else
		// before 1.21.5 a player's tick is one straight move from where it was to where it is
		Vec3 from = oldPosition(), to = position();
		net.minecraft.world.phys.AABB box = getBoundingBox().deflate(1.0E-5F);
		for (BlockPos pos : net.minecraft.world.level.BlockGetter.boxTraverseBlocks(from, to, box)) {
			if (!isAlive()) return;
			BlockState state = level().getBlockState(pos);
			if (state.isAir() || !visited.add(pos.asLong())) continue;
			net.minecraft.world.phys.shapes.VoxelShape shape = state.getEntityInsideCollisionShape(level(), pos);
			if (shape != net.minecraft.world.phys.shapes.Shapes.block() && !movedInto(from, to, shape.move(new Vec3(pos)).toAabbs())) continue;
			SimBlocks.inside(state, level(), pos, this, true);
		}
		//#endif
	}

	//#if MC >= 1.21.9
	private int insideSteps(Vec3 from, Vec3 to, it.unimi.dsi.fastutil.longs.LongSet visited, int maxSteps) {
		net.minecraft.world.phys.AABB box = makeBoundingBox(to).deflate(1.0E-5F);
		boolean far = from.distanceToSqr(to) > Mth.square(0.9999900000002526);
		int[] last = {0};
		net.minecraft.world.level.BlockGetter.forEachBlockIntersectedBetween(from, to, box, (pos, index) -> {
			if (!isAlive() || index >= maxSteps) return false;
			last[0] = index;
			BlockState state = level().getBlockState(pos);
			if (state.isAir()) return true;
			net.minecraft.world.phys.shapes.VoxelShape shape = state.getEntityInsideCollisionShape(level(), pos, this);
			boolean inBlock = shape == net.minecraft.world.phys.shapes.Shapes.block() || collidedWithShapeMovingFrom(from, to, shape.move(new Vec3(pos)).toAabbs());
			boolean inFluid = collidedWithFluid(state.getFluidState(), pos, from, to);
			if ((inBlock || inFluid) && visited.add(pos.asLong()) && inBlock) {
				SimBlocks.inside(state, level(), pos, this, far || box.intersects(pos));
			}
			return true;
		});
		return last[0] + 1;
	}
	//#elif MC >= 1.21.6
	private static final List<net.minecraft.core.Direction.Axis> AXES_YXZ = List.of(net.minecraft.core.Direction.Axis.Y, net.minecraft.core.Direction.Axis.X, net.minecraft.core.Direction.Axis.Z);
	private static final List<net.minecraft.core.Direction.Axis> AXES_YZX = List.of(net.minecraft.core.Direction.Axis.Y, net.minecraft.core.Direction.Axis.Z, net.minecraft.core.Direction.Axis.X);

	private void insideSteps(Vec3 from, Vec3 to, it.unimi.dsi.fastutil.longs.LongSet visited) {
		net.minecraft.world.phys.AABB box = makeBoundingBox(to).deflate(1.0E-5F);
		net.minecraft.world.level.BlockGetter.forEachBlockIntersectedBetween(from, to, box, (pos, index) -> {
			if (!isAlive()) return false;
			BlockState state = level().getBlockState(pos);
			if (state.isAir() || !visited.add(pos.asLong())) return true;
			net.minecraft.world.phys.shapes.VoxelShape shape = state.getEntityInsideCollisionShape(level(), pos, this);
			if (shape == net.minecraft.world.phys.shapes.Shapes.block() || collidedWithShapeMovingFrom(from, to, shape.move(new Vec3(pos)).toAabbs())) {
				SimBlocks.inside(state, level(), pos, this, true);
			}
			return true;
		});
	}
	//#else
	/** Entity.collidedWithShapeMovingFrom, private before 1.21.6. */
	private boolean movedInto(Vec3 from, Vec3 to, List<net.minecraft.world.phys.AABB> boxes) {
		//#if MC >= 1.21.4
		return makeBoundingBox(from).collidedAlongVector(to.subtract(from), boxes);
		//#else
		// 1.21.3's version, odd as it is: the box centred on where it ended up, swept back by half its height
		net.minecraft.world.phys.AABB bb = getBoundingBox();
		net.minecraft.world.phys.AABB a = bb.move(bb.getCenter().scale(-1.0)).move(to);
		return bb.collidedAlongVector(from.subtract(a.getBottomCenter()), boxes);
		//#endif
	}
	//#endif

	@Override
	protected float getFlyingSpeed() {
		if (hacks != null && !Float.isNaN(hacks.flyingSpeed)) return isSprinting() ? hacks.flyingSpeed * 1.5F : hacks.flyingSpeed;
		return super.getFlyingSpeed();
	}

	@Override
	protected float getBlockSpeedFactor() {
		return hacks != null && hacks.noBlockSpeed ? 1.0F : super.getBlockSpeedFactor();
	}

	@Override
	public boolean canStandOnFluid(net.minecraft.world.level.material.FluidState fluid) {
		return hacks != null && hacks.walkOnFluid && !isSwimming() || super.canStandOnFluid(fluid);
	}

	/** In cobweb, berry bushes, powder snow, or on soul sand or honey. */
	boolean slowedByBlock() {
		return stuckSpeedMultiplier.lengthSqr() > 1.0E-7 || getBlockSpeedFactor() < 1.0F || isInPowderSnow || wasInPowderSnow;
	}

	/** How far up a jump goes in its first tick, on any block. */
	double jumpRise() {
		return Math.max(getJumpPower(), getAttributeValue(Attributes.JUMP_STRENGTH) + getJumpBoostPower());
	}

	double gravity() {
		return getEffectiveGravity();
	}

	/**
	 * How fast it goes down at the end of a tick in which a floor stopped it. In lava and water that's a lot slower
	 * than in the air: with the air speed there, a teleport right after landing on a floor under lava flagged Hover.
	 */
	double restSpeed() {
		double g = getEffectiveGravity();
		double sink = isSprinting() ? 0 : g / 16;
		if (isInWater()) return -sink;
		if (isInLava()) return -g / 4 - (getFluidHeight(FluidTags.LAVA) <= getFluidJumpThreshold() ? sink : 0);
		return -g * 0.98;
	}

	void setJumpDelay(int d) {
		dev.wardenworks.anticheat.platform.Priv.setNoJumpDelay(this, d);
	}

	int jumpDelay() {
		return dev.wardenworks.anticheat.platform.Priv.noJumpDelay(this);
	}

	boolean canPlayerFit(Pose pose) {
		fitEpoch++;
		return canPlayerFitWithinBlocksAndEntitiesWhen(pose);
	}

	// ------------------------------------------------------------ save and restore, to try several guesses

	/** Short effect list for logs, like "speed 2, levitation 1". */
	static String effectNames(SimPlayer s) {
		if (s.effects.isEmpty()) return "none";
		StringBuilder b = new StringBuilder();
		for (MobEffectInstance m : s.effects.values()) {
			if (!b.isEmpty()) b.append(", ");
			b.append(m.getEffect().unwrapKey().map(dev.wardenworks.anticheat.platform.V::path).orElse("?")).append(' ').append(m.getAmplifier() + 1);
		}
		return b.toString();
	}

	public static final class State {
		double x, y, z, xo, yo, zo, xOld, yOld, zOld, fallDistance;
		float yRot, xRot, yRotO, xRotO, speed, xxa, yya, zza, flyingSpeed, walkingSpeed;
		Vec3 delta = Vec3.ZERO, stuck = Vec3.ZERO, wanted = Vec3.ZERO;
		boolean swam;
		boolean onGround, hc, vc, vcBelow, minorHc, wasTouchingWater, wasEyeInWater, firstTick, inPowderSnow, wasInPowderSnow, wasUnderwater,
				noPhysics, jumping, crouching, usingItem, flying, mayfly, instabuild, invulnerable, onGroundNoBlocks;
		//#if MC >= 26.1
		final double[] fluidHeight = new double[2];
		final boolean[] fluidOnEyes = new boolean[2];
		//#else
		final Object2DoubleArrayMap<TagKey<Fluid>> fluidHeight = new Object2DoubleArrayMap<>(2);
		final HashSet<TagKey<Fluid>> fluidOnEyes = new HashSet<>();
		//#endif
		@Nullable BlockState inBlockState;
		Optional<BlockPos> support = Optional.empty();
		int noJumpDelay, jumpTriggerTime, autoSpin, tickCount;
		Input keys = Input.EMPTY;
		ItemStack useItem = ItemStack.EMPTY;
		GameType mode = GameType.SURVIVAL;
		byte flags, livingFlags;
		Pose pose = Pose.STANDING;
		final AttributeMap attributes = new AttributeMap(DefaultAttributes.getSupplier(EntityType.PLAYER));
		final HashMap<Holder<MobEffect>, MobEffectInstance> effects = new HashMap<>();

		/** Same in everything the server's packets can change and that moves the player. */
		boolean sameAs(State o) {
			if (x != o.x || y != o.y || z != o.z || !delta.equals(o.delta) || onGround != o.onGround || flags != o.flags
					|| livingFlags != o.livingFlags || pose != o.pose || noJumpDelay != o.noJumpDelay || jumpTriggerTime != o.jumpTriggerTime
					|| fallDistance != o.fallDistance || flying != o.flying || mayfly != o.mayfly || instabuild != o.instabuild
					|| invulnerable != o.invulnerable || flyingSpeed != o.flyingSpeed || walkingSpeed != o.walkingSpeed || mode != o.mode
					|| crouching != o.crouching || usingItem != o.usingItem || effects.size() != o.effects.size()) {
				return false;
			}
			for (var e : effects.entrySet()) {
				MobEffectInstance m = o.effects.get(e.getKey());
				if (m == null || m.getAmplifier() != e.getValue().getAmplifier()) return false;
			}
			for (Holder<Attribute> a : MOVE_ATTRIBUTES) {
				if (attributes.hasAttribute(a) != o.attributes.hasAttribute(a)) return false;
				if (attributes.hasAttribute(a) && attributes.getValue(a) != o.attributes.getValue(a)) return false;
			}
			return true;
		}
	}

	//#if MC >= 26.1
	private static final List<TagKey<Fluid>> FLUIDS = List.of(FluidTags.WATER, FluidTags.LAVA);
	//#endif

	/** Attributes that change how the player moves. */
	static final List<Holder<Attribute>> MOVE_ATTRIBUTES = List.of(Attributes.MOVEMENT_SPEED, Attributes.JUMP_STRENGTH, Attributes.GRAVITY,
			Attributes.STEP_HEIGHT, Attributes.SCALE, Attributes.MOVEMENT_EFFICIENCY, Attributes.WATER_MOVEMENT_EFFICIENCY,
			Attributes.SNEAKING_SPEED, Attributes.SAFE_FALL_DISTANCE, Attributes.FALL_DAMAGE_MULTIPLIER);

	/**
	 * Only what moves the player gets saved and loaded for each guess. The rest (attack damage, luck...) can't change
	 * where it ends up, and copying all of them was a big part of the check's time.
	 */
	private static void copyMoveAttributes(net.minecraft.world.entity.ai.attributes.AttributeMap from, net.minecraft.world.entity.ai.attributes.AttributeMap to) {
		for (Holder<Attribute> a : MOVE_ATTRIBUTES) {
			AttributeInstance f = from.getInstance(a), t = to.getInstance(a);
			if (f != null && t != null) t.replaceFrom(f);
		}
	}

	/** Bumped by the check each tick: the world doesn't change while it tries its guesses, so fit checks can be reused. */
	int fitEpoch;
	private int fitSeen = -1, fitN, fitNext;
	private final double[] fitX = new double[8], fitY = new double[8], fitZ = new double[8];
	private final float[] fitScale = new float[8];
	private final Pose[] fitPose = new Pose[8];
	private final boolean[] fitOk = new boolean[8];

	@Override
	protected boolean canPlayerFitWithinBlocksAndEntitiesWhen(Pose pose) {
		if (fitSeen != fitEpoch) {
			fitSeen = fitEpoch;
			fitN = 0;
		}
		double x = getX(), y = getY(), z = getZ();
		float sc = getScale();
		for (int i = 0; i < fitN; i++) {
			if (fitPose[i] == pose && fitX[i] == x && fitY[i] == y && fitZ[i] == z && fitScale[i] == sc) return fitOk[i];
		}
		boolean ok = super.canPlayerFitWithinBlocksAndEntitiesWhen(pose);
		int i = fitN < 8 ? fitN++ : (fitNext++ & 7);
		fitPose[i] = pose;
		fitX[i] = x;
		fitY[i] = y;
		fitZ[i] = z;
		fitScale[i] = sc;
		fitOk[i] = ok;
		return ok;
	}

	void save(State s) {
		s.x = getX();
		s.y = getY();
		s.z = getZ();
		s.xo = xo;
		s.yo = yo;
		s.zo = zo;
		s.xOld = xOld;
		s.yOld = yOld;
		s.zOld = zOld;
		s.yRot = getYRot();
		s.xRot = getXRot();
		s.yRotO = yRotO;
		s.xRotO = xRotO;
		s.delta = getDeltaMovement();
		s.onGround = onGround();
		s.hc = horizontalCollision;
		s.vc = verticalCollision;
		s.vcBelow = verticalCollisionBelow;
		s.minorHc = minorHorizontalCollision;
		s.wasTouchingWater = wasTouchingWater;
		s.wasEyeInWater = wasEyeInWater;
		s.firstTick = firstTick;
		s.inPowderSnow = isInPowderSnow;
		s.wasInPowderSnow = wasInPowderSnow;
		s.wasUnderwater = wasUnderwater;
		s.noPhysics = noPhysics;
		s.jumping = jumping;
		s.crouching = crouching;
		s.usingItem = usingItem;
		s.useItem = useItem;
		Abilities a = getAbilities();
		s.flying = a.flying;
		s.mayfly = a.mayfly;
		s.instabuild = a.instabuild;
		s.invulnerable = a.invulnerable;
		s.flyingSpeed = a.getFlyingSpeed();
		s.walkingSpeed = a.getWalkingSpeed();
		s.onGroundNoBlocks = dev.wardenworks.anticheat.platform.Priv.onGroundNoBlocks(this);
		//#if MC >= 26.1
		dev.wardenworks.anticheat.platform.Priv.saveFluids(this, FLUIDS, s.fluidHeight, s.fluidOnEyes);
		//#else
		s.fluidHeight.clear();
		s.fluidHeight.putAll(fluidHeight);
		s.fluidOnEyes.clear();
		s.fluidOnEyes.addAll(dev.wardenworks.anticheat.platform.Priv.fluidOnEyes(this));
		//#endif
		s.inBlockState = dev.wardenworks.anticheat.platform.Priv.inBlockState(this);
		s.stuck = stuckSpeedMultiplier;
		s.wanted = wanted;
		s.swam = swam;
		s.support = mainSupportingBlockPos;
		s.fallDistance = fallDistance;
		s.speed = getSpeed();
		s.xxa = xxa;
		s.yya = yya;
		s.zza = zza;
		s.noJumpDelay = dev.wardenworks.anticheat.platform.Priv.noJumpDelay(this);
		s.jumpTriggerTime = jumpTriggerTime;
		s.autoSpin = autoSpinAttackTicks;
		s.tickCount = tickCount;
		s.keys = keys;
		s.mode = mode;
		s.flags = entityData.get(DATA_SHARED_FLAGS_ID);
		s.livingFlags = entityData.get(DATA_LIVING_ENTITY_FLAGS);
		s.pose = getPose();
		copyMoveAttributes(getAttributes(), s.attributes);
		s.effects.clear();
		s.effects.putAll(effects);
	}

	void load(State s) {
		entityData.set(DATA_SHARED_FLAGS_ID, s.flags);
		entityData.set(DATA_LIVING_ENTITY_FLAGS, s.livingFlags);
		boolean dims = getPose() != s.pose;
		setPose(s.pose);
		double scale = getAttributeValue(Attributes.SCALE);
		copyMoveAttributes(s.attributes, getAttributes());
		mode = s.mode;
		if (dims || scale != getAttributeValue(Attributes.SCALE)) refreshDimensions();
		getAttributes().getAttributesToUpdate().clear();
		setPos(s.x, s.y, s.z);
		xo = s.xo;
		yo = s.yo;
		zo = s.zo;
		xOld = s.xOld;
		yOld = s.yOld;
		zOld = s.zOld;
		setYRot(s.yRot);
		setXRot(s.xRot);
		yRotO = s.yRotO;
		xRotO = s.xRotO;
		setDeltaMovement(s.delta);
		setOnGround(s.onGround);
		horizontalCollision = s.hc;
		verticalCollision = s.vc;
		verticalCollisionBelow = s.vcBelow;
		minorHorizontalCollision = s.minorHc;
		wasTouchingWater = s.wasTouchingWater;
		wasEyeInWater = s.wasEyeInWater;
		firstTick = s.firstTick;
		isInPowderSnow = s.inPowderSnow;
		wasInPowderSnow = s.wasInPowderSnow;
		wasUnderwater = s.wasUnderwater;
		noPhysics = s.noPhysics;
		jumping = s.jumping;
		crouching = s.crouching;
		usingItem = s.usingItem;
		useItem = s.useItem;
		Abilities a = getAbilities();
		a.flying = s.flying;
		a.mayfly = s.mayfly;
		a.instabuild = s.instabuild;
		a.invulnerable = s.invulnerable;
		a.setFlyingSpeed(s.flyingSpeed);
		a.setWalkingSpeed(s.walkingSpeed);
		dev.wardenworks.anticheat.platform.Priv.setOnGroundNoBlocks(this, s.onGroundNoBlocks);
		//#if MC >= 26.1
		dev.wardenworks.anticheat.platform.Priv.loadFluids(this, FLUIDS, s.fluidHeight, s.fluidOnEyes);
		//#else
		fluidHeight.clear();
		fluidHeight.putAll(s.fluidHeight);
		dev.wardenworks.anticheat.platform.Priv.fluidOnEyes(this).clear();
		dev.wardenworks.anticheat.platform.Priv.fluidOnEyes(this).addAll(s.fluidOnEyes);
		//#endif
		dev.wardenworks.anticheat.platform.Priv.setInBlockState(this, s.inBlockState);
		stuckSpeedMultiplier = s.stuck;
		wanted = s.wanted;
		swam = s.swam;
		mainSupportingBlockPos = s.support;
		//#if MC >= 1.21.5
		fallDistance = s.fallDistance;
		//#else
		fallDistance = (float) s.fallDistance;
		//#endif
		setSpeed(s.speed);
		xxa = s.xxa;
		yya = s.yya;
		zza = s.zza;
		dev.wardenworks.anticheat.platform.Priv.setNoJumpDelay(this, s.noJumpDelay);
		jumpTriggerTime = s.jumpTriggerTime;
		autoSpinAttackTicks = s.autoSpin;
		tickCount = s.tickCount;
		keys = s.keys;
		effects.clear();
		effects.putAll(s.effects);
	}

	// ------------------------------------------------------------ vanilla hooks switched to our state

	//#if MC >= 1.21.5
	@Override
	//#endif
	public @Nullable GameType gameMode() {
		return mode;
	}

	@Override
	public boolean isSpectator() {
		return mode == GameType.SPECTATOR;
	}

	@Override
	public boolean isCreative() {
		return mode == GameType.CREATIVE;
	}

	@Override
	public boolean isShiftKeyDown() {
		return keys.shift();
	}

	@Override
	public boolean isCrouching() {
		return crouching;
	}

	@Override
	public boolean isUsingItem() {
		return usingItem;
	}

	@Override
	public ItemStack getUseItem() {
		return useItem;
	}

	@Override
	public boolean hasEffect(Holder<MobEffect> effect) {
		return effects.containsKey(effect);
	}

	@Override
	public @Nullable MobEffectInstance getEffect(Holder<MobEffect> effect) {
		return effects.get(effect);
	}

	//#if MC >= 1.21.5
	/** Makes isLocalInstanceAuthoritative() true on the server, like the client's own player. */
	@Override
	public boolean isClientAuthoritative() {
		return false;
	}

	@Override
	public boolean canSimulateMovement() {
		return true;
	}
	//#else
	/**
	 * Before 1.21.5 the client never counted its own fall (Player.isControlledByClient kept move from calling
	 * checkFallDamage). The checks still want the number, so the copy counts it; see maybeBackOffFromEdge.
	 */
	@Override
	public boolean isControlledByClient() {
		return false;
	}

	/** The only place the old client's movement reads fall distance, and there it was always 0. */
	@Override
	protected Vec3 maybeBackOffFromEdge(Vec3 v, net.minecraft.world.entity.MoverType type) {
		float fd = fallDistance;
		fallDistance = 0.0F;
		try {
			return super.maybeBackOffFromEdge(v, type);
		} finally {
			fallDistance = fd;
		}
	}
	//#endif

	@Override
	public boolean isEffectiveAi() {
		return true;
	}

	@Override
	protected void checkFallDamage(double dy, boolean ground, BlockState state, BlockPos pos) {
		// LivingEntity + Entity.checkFallDamage without fallOn (farmland, turtle eggs, damage) and particles
		//#if MC >= 26.1
		if (!isInWater()) updateFluidInteraction();
		//#elif MC >= 1.21.5
		if (!isInWater()) dev.wardenworks.anticheat.platform.Priv.updateWater(this);
		//#endif
		if (!isInWater() && dy < 0.0) fallDistance -= (float) dy;
		if (ground) resetFallDistance();
	}

	@Override
	protected void updateFallFlying() {
		// the client only counts fall distance here; stopping is the server's job and reaches us as data
	}

	@Override
	public boolean hurtServer(ServerLevel level, DamageSource source, float amount) {
		return false;
	}

	@Override
	protected Entity.MovementEmission getMovementEmission() {
		return Entity.MovementEmission.NONE;
	}

	@Override
	public void playSound(SoundEvent sound, float volume, float pitch) {
	}

	@Override
	protected void doWaterSplashEffect() {
	}

	@Override
	protected void playEntityOnFireExtinguishedSound() {
	}

	@Override
	public void gameEvent(Holder<GameEvent> event, @Nullable Entity entity) {
	}

	@Override
	public void gameEvent(Holder<GameEvent> event) {
	}

	@Override
	public void awardStat(Stat<?> stat, int amount) {
	}

	@Override
	public void causeFoodExhaustion(float amount) {
	}

	@Override
	protected void pushEntities() {
	}
}
