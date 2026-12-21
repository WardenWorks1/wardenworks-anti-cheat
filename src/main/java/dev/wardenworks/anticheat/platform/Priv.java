package dev.wardenworks.anticheat.platform;

import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import org.jspecify.annotations.Nullable;

/**
 * Private game fields and methods the checks read (on Fabric these were mixin accessors). Names are the Mojang ones;
 * the Spigot build carries a file with Spigot's names for them.
 */
@SuppressWarnings("unchecked")
public final class Priv {
	private static final Properties NAMES = new Properties();

	static {
		try (InputStream in = Priv.class.getResourceAsStream("/wardenworks-anticheat-names.properties")) {
			if (in != null) NAMES.load(in);
		} catch (Exception ignored) {
		}
	}

	private Priv() {
	}

	/** The name of a field or method on this server: "owner.name" in Mojang names, looked up in the Spigot list. */
	public static String name(Class<?> owner, String mojang) {
		return NAMES.getProperty(owner.getSimpleName() + "." + mojang, mojang);
	}

	static Field field(Class<?> owner, String mojang) {
		try {
			Field f = owner.getDeclaredField(name(owner, mojang));
			f.setAccessible(true);
			return f;
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Can't find " + owner.getSimpleName() + "." + mojang, e);
		}
	}

	static VarHandle var(Class<?> owner, String mojang) {
		try {
			return MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).unreflectVarHandle(field(owner, mojang));
		} catch (IllegalAccessException e) {
			throw new IllegalStateException(e);
		}
	}

	static MethodHandle method(Class<?> owner, String mojang, Class<?> ret, Class<?>... args) {
		try {
			return MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findVirtual(owner, name(owner, mojang), MethodType.methodType(ret, args));
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Can't find " + owner.getSimpleName() + "." + mojang, e);
		}
	}

	private static final VarHandle IN_BLOCK_STATE = var(Entity.class, "inBlockState");
	private static final VarHandle ON_GROUND_NO_BLOCKS = var(Entity.class, "onGroundNoBlocks");
	//#if MC >= 26.1
	// 26.1 keeps water and lava in one object with a tracker per fluid
	private static final VarHandle FLUID_INTERACTION = var(Entity.class, "fluidInteraction");
	private static final VarHandle FLUID_TRACKERS = var(net.minecraft.world.entity.EntityFluidInteraction.class, "trackerByFluid");
	private static final Class<?> TRACKER = nested(net.minecraft.world.entity.EntityFluidInteraction.class, "Tracker");
	private static final VarHandle TRACKER_HEIGHT = var(TRACKER, "height");
	private static final VarHandle TRACKER_EYES = var(TRACKER, "eyesInside");
	//#else
	private static final VarHandle FLUID_ON_EYES = var(Entity.class, "fluidOnEyes");
	private static final MethodHandle UPDATE_FLUID_ON_EYES = method(Entity.class, "updateFluidOnEyes", void.class);
	private static final MethodHandle UPDATE_WATER = method(Entity.class, "updateInWaterStateAndDoWaterCurrentPushing", void.class);
	//#endif
	private static final VarHandle NO_JUMP_DELAY = var(LivingEntity.class, "noJumpDelay");
	private static final VarHandle ATTACHED_TO = var(FireworkRocketEntity.class, "attachedToEntity");
	private static final VarHandle INTERACT_ID = var(ServerboundInteractPacket.class, "entityId");
	private static final VarHandle EVENT_ENTITY_ID = var(net.minecraft.network.protocol.game.ClientboundEntityEventPacket.class, "entityId");
	private static final VarHandle MOVE_ENTITY_ID = var(ClientboundMoveEntityPacket.class, "entityId");
	private static final Field MOVE_ON_GROUND = field(ServerboundMovePlayerPacket.class, "onGround");
	private static final VarHandle CONNECTION = var(ServerCommonPacketListenerImpl.class, "connection");
	private static final VarHandle CHANNEL = var(Connection.class, "channel");
	private static final VarHandle SENT_PACKETS = var(Connection.class, "sentPackets");

	public static @Nullable BlockState inBlockState(Entity e) {
		return (BlockState) IN_BLOCK_STATE.get(e);
	}

	public static void setInBlockState(Entity e, @Nullable BlockState s) {
		IN_BLOCK_STATE.set(e, s);
	}

	public static boolean onGroundNoBlocks(Entity e) {
		return (boolean) ON_GROUND_NO_BLOCKS.get(e);
	}

	public static void setOnGroundNoBlocks(Entity e, boolean b) {
		ON_GROUND_NO_BLOCKS.set(e, b);
	}

	//#if MC >= 26.1
	private static Class<?> nested(Class<?> outer, String name) {
		for (Class<?> c : outer.getDeclaredClasses()) {
			if (c.getSimpleName().equals(name)) return c;
		}
		throw new IllegalStateException("Can't find " + outer.getSimpleName() + "." + name);
	}

	private static java.util.Map<TagKey<Fluid>, Object> trackers(Entity e) {
		return (java.util.Map<TagKey<Fluid>, Object>) FLUID_TRACKERS.get(FLUID_INTERACTION.get(e));
	}

	/** Each fluid's height and whether the eyes are in it, in the order of fluids given. */
	public static void saveFluids(Entity e, List<TagKey<Fluid>> fluids, double[] height, boolean[] eyes) {
		var map = trackers(e);
		for (int i = 0; i < fluids.size(); i++) {
			Object t = map.get(fluids.get(i));
			height[i] = t == null ? 0.0 : (double) TRACKER_HEIGHT.get(t);
			eyes[i] = t != null && (boolean) TRACKER_EYES.get(t);
		}
	}

	public static void loadFluids(Entity e, List<TagKey<Fluid>> fluids, double[] height, boolean[] eyes) {
		var map = trackers(e);
		for (int i = 0; i < fluids.size(); i++) {
			Object t = map.get(fluids.get(i));
			if (t == null) continue;
			TRACKER_HEIGHT.set(t, height[i]);
			TRACKER_EYES.set(t, eyes[i]);
		}
	}
	//#else
	public static Set<TagKey<Fluid>> fluidOnEyes(Entity e) {
		return (Set<TagKey<Fluid>>) FLUID_ON_EYES.get(e);
	}

	public static void updateFluidOnEyes(Entity e) {
		try {
			UPDATE_FLUID_ON_EYES.invoke(e);
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	public static void updateWater(Entity e) {
		try {
			UPDATE_WATER.invoke(e);
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}
	//#endif

	public static int noJumpDelay(LivingEntity e) {
		return (int) NO_JUMP_DELAY.get(e);
	}

	public static void setNoJumpDelay(LivingEntity e, int ticks) {
		NO_JUMP_DELAY.set(e, ticks);
	}

	public static @Nullable LivingEntity attachedTo(FireworkRocketEntity r) {
		return (LivingEntity) ATTACHED_TO.get(r);
	}

	public static int entityId(ServerboundInteractPacket p) {
		return (int) INTERACT_ID.get(p);
	}

	public static int entityId(net.minecraft.network.protocol.game.ClientboundEntityEventPacket p) {
		return (int) EVENT_ENTITY_ID.get(p);
	}

	public static int entityId(ClientboundMoveEntityPacket p) {
		return (int) MOVE_ENTITY_ID.get(p);
	}

	/** Fixes a lying on-ground flag before vanilla uses it (fall damage, crits). */
	public static void setOnGround(ServerboundMovePlayerPacket p, boolean onGround) {
		try {
			MOVE_ON_GROUND.setBoolean(p, onGround);
		} catch (IllegalAccessException e) {
			throw new IllegalStateException(e);
		}
	}

	public static Connection connection(ServerCommonPacketListenerImpl l) {
		return (Connection) CONNECTION.get(l);
	}

	public static io.netty.channel.Channel channel(Connection c) {
		return (io.netty.channel.Channel) CHANNEL.get(c);
	}

	/** Counted on the thread that sends, before the packet is handed to the network thread. */
	public static int sentPackets(Connection c) {
		return (int) SENT_PACKETS.get(c);
	}

	//#if MC >= 1.21.5
	// Entity.Movement is a package-private record: read it by its parts, in order (from, to, and since 1.21.6 how
	// the move was asked: the move itself from 1.21.9, before that whether it went one axis at a time)
	private static final VarHandle FINAL_MOVEMENTS = var(Entity.class, "finalMovementsThisTick");
	//#if MC >= 1.21.9
	private static final MethodHandle[] MOVEMENT_PARTS = recordParts(Entity.class, 3, java.util.Optional.class);
	//#elif MC >= 1.21.6
	private static final MethodHandle[] MOVEMENT_PARTS = recordParts(Entity.class, 3, boolean.class);
	//#else
	private static final MethodHandle[] MOVEMENT_PARTS = recordParts(Entity.class, 2, net.minecraft.world.phys.Vec3.class);
	//#endif

	private static MethodHandle[] recordParts(Class<?> outer, int parts, Class<?> last) {
		for (Class<?> c : outer.getDeclaredClasses()) {
			if (!c.isRecord() || c.getRecordComponents().length != parts) continue;
			var rc = c.getRecordComponents();
			if (rc[0].getType() != net.minecraft.world.phys.Vec3.class || rc[parts - 1].getType() != last) continue;
			MethodHandle[] out = new MethodHandle[parts];
			try {
				var lookup = MethodHandles.privateLookupIn(c, MethodHandles.lookup());
				for (int i = 0; i < parts; i++) out[i] = lookup.unreflect(rc[i].getAccessor()).asType(MethodType.methodType(Object.class, Object.class));
			} catch (IllegalAccessException e) {
				throw new IllegalStateException(e);
			}
			return out;
		}
		throw new IllegalStateException("Can't find Entity.Movement");
	}

	/** This tick's moves, as vanilla collected them for the block effects. */
	public static java.util.List<?> movementsThisTick(Entity e) {
		return (java.util.List<?>) FINAL_MOVEMENTS.get(e);
	}

	private static Object part(Object movement, int i) {
		try {
			return MOVEMENT_PARTS[i].invokeExact(movement);
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	public static net.minecraft.world.phys.Vec3 movementFrom(Object m) {
		return (net.minecraft.world.phys.Vec3) part(m, 0);
	}

	public static net.minecraft.world.phys.Vec3 movementTo(Object m) {
		return (net.minecraft.world.phys.Vec3) part(m, 1);
	}

	//#if MC >= 1.21.9
	@SuppressWarnings("unchecked")
	public static java.util.Optional<net.minecraft.world.phys.Vec3> movementAxis(Object m) {
		return (java.util.Optional<net.minecraft.world.phys.Vec3>) part(m, 2);
	}
	//#elif MC >= 1.21.6
	public static boolean movementAxisIndependent(Object m) {
		return (Boolean) part(m, 2);
	}
	//#endif
	//#endif
}
