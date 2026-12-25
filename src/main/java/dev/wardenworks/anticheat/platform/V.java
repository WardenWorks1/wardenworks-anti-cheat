package dev.wardenworks.anticheat.platform;

import net.minecraft.resources.ResourceKey;

/** Small things whose names changed between Minecraft versions. */
public final class V {
	private V() {
	}

	/** The client says when it's done loading the world (1.21.4+). */
	//#if MC >= 1.21.4
	public static final boolean LOADED_PACKET = true;
	//#else
	public static final boolean LOADED_PACKET = false;
	//#endif

	/** The server lets it play: its client said it has loaded, or 3 seconds are over. */
	public static boolean loaded(net.minecraft.server.level.ServerPlayer p) {
		//#if MC >= 1.21.11
		return p.connection.hasClientLoaded();
		//#elif MC >= 1.21.4
		return p.hasClientLoaded();
		//#else
		return true;
		//#endif
	}

	/** Like "minecraft:overworld". */
	public static String id(ResourceKey<?> k) {
		//#if MC >= 1.21.11
		return k.identifier().toString();
		//#else
		return k.location().toString();
		//#endif
	}

	/** The speed in a velocity packet, as the client gets it. */
	public static net.minecraft.world.phys.Vec3 motion(net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket m) {
		//#if MC >= 26.1
		return lossy(m.movement());
		//#elif MC >= 1.21.9
		return lossy(m.getMovement());
		//#else
		return new net.minecraft.world.phys.Vec3(m.getXa(), m.getYa(), m.getZa());
		//#endif
	}

	//#if MC >= 1.21.9
	/**
	 * Since 1.21.9 the packet holds the exact speed but sends it squeezed (LpVec3, 15 bits a direction), so the client
	 * gets it a little off. Knockback of 0.4 lands up to 0.00003 off each way, more for bigger ones; the prediction
	 * used the exact one and drifted after every hit.
	 */
	private static net.minecraft.world.phys.Vec3 lossy(net.minecraft.world.phys.Vec3 v) {
		io.netty.buffer.ByteBuf buf = io.netty.buffer.Unpooled.buffer(16);
		try {
			net.minecraft.network.LpVec3.write(buf, v);
			return net.minecraft.network.LpVec3.read(buf);
		} catch (RuntimeException e) {
			return v;
		} finally {
			buf.release();
		}
	}
	//#endif

	/** The player's world (ServerPlayer.level() only says ServerLevel since 1.21.6). */
	public static net.minecraft.server.level.ServerLevel level(net.minecraft.server.level.ServerPlayer p) {
		//#if MC >= 1.21.6
		return p.level();
		//#else
		return p.serverLevel();
		//#endif
	}

	/** Entity.canBeCollidedWith: since 1.21.6 it asks who bumps into it. */
	public static boolean collides(net.minecraft.world.entity.Entity e, net.minecraft.world.entity.Entity by) {
		//#if MC >= 1.21.6
		if (ghastTop(e, by, 0.5)) return true;
		return e.canBeCollidedWith(by);
		//#else
		return e.canBeCollidedWith();
		//#endif
	}

	//#if MC >= 1.21.6
	/**
	 * A happy ghast is solid for a player above it on the client, always. The server only says so while it holds still
	 * (HappyGhast.canBeCollidedWith asks which side it's on). room: how far below its top still counts.
	 */
	public static boolean ghastTop(net.minecraft.world.entity.Entity e, net.minecraft.world.entity.Entity by, double room) {
		return e instanceof net.minecraft.world.entity.animal.happyghast.HappyGhast g && by instanceof net.minecraft.world.entity.player.Player && !g.isBaby() && g.isAlive()
				&& by.getY() >= g.getBoundingBox().maxY - room;
	}
	//#endif

	public static int motionId(net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket m) {
		//#if MC >= 26.1
		return m.id();
		//#else
		return m.getId();
		//#endif
	}

	public static int x(net.minecraft.world.level.ChunkPos c) {
		//#if MC >= 26.1
		return c.x();
		//#else
		return c.x;
		//#endif
	}

	public static int z(net.minecraft.world.level.ChunkPos c) {
		//#if MC >= 26.1
		return c.z();
		//#else
		return c.z;
		//#endif
	}

	/** Like "overworld". */
	public static String path(ResourceKey<?> k) {
		//#if MC >= 1.21.11
		return k.identifier().getPath();
		//#else
		return k.location().getPath();
		//#endif
	}
}
