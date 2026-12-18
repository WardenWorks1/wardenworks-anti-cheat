package dev.wardenworks.anticheat.selftest;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** One scenario running in its own patch of the world. Coordinates are relative to the patch's middle, on the ground. */
final class Run {
	static final int HALF = 20, HEIGHT = 46;

	final Scenario sc;
	final int index;
	final MinecraftServer server;
	final ServerLevel level;
	final BlockPos o;
	final List<Bot> bots = new ArrayList<>();
	int tick;
	boolean done;
	String setupError;
	/** Checked at the end: each returns a problem, or null if fine. */
	final List<java.util.function.Supplier<String>> checks = new ArrayList<>();

	Run(Scenario sc, int index, MinecraftServer server, ServerLevel level, BlockPos o) {
		this.sc = sc;
		this.index = index;
		this.server = server;
		this.level = level;
		this.o = o;
	}

	/** Empties the patch: air above the ground, nothing left from older runs. */
	void clear() {
		BlockState air = Blocks.AIR.defaultBlockState();
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int x = -HALF; x <= HALF; x++) {
			for (int z = -HALF; z <= HALF; z++) {
				for (int y = 0; y < HEIGHT; y++) {
					m.set(o.getX() + x, o.getY() + y, o.getZ() + z);
					if (!level.getBlockState(m).isAir()) level.setBlock(m, air, 2);
				}
				Block[] floor = {Blocks.GRASS_BLOCK, Blocks.DIRT, Blocks.DIRT, Blocks.BEDROCK};
				for (int d = 0; d < floor.length; d++) {
					m.set(o.getX() + x, o.getY() - 1 - d, o.getZ() + z);
					if (!level.getBlockState(m).is(floor[d])) level.setBlock(m, floor[d].defaultBlockState(), 2);
				}
			}
		}
		AABB box = new AABB(o.getX() - HALF, o.getY() - 2, o.getZ() - HALF, o.getX() + HALF + 1, o.getY() + HEIGHT, o.getZ() + HALF + 1);
		for (Entity e : level.getEntities((Entity) null, box, e -> !(e instanceof net.minecraft.world.entity.player.Player))) e.discard();
	}

	BlockPos at(int x, int y, int z) {
		return o.offset(x, y, z);
	}

	Vec3 v(double x, double y, double z) {
		return new Vec3(o.getX() + x, o.getY() + y, o.getZ() + z);
	}

	void set(int x, int y, int z, BlockState s) {
		level.setBlock(at(x, y, z), s, 2);
	}

	void set(int x, int y, int z, Block b) {
		set(x, y, z, b.defaultBlockState());
	}

	void fill(int x1, int y1, int z1, int x2, int y2, int z2, BlockState s) {
		for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x++)
			for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++)
				for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z++) set(x, y, z, s);
	}

	void fill(int x1, int y1, int z1, int x2, int y2, int z2, Block b) {
		fill(x1, y1, z1, x2, y2, z2, b.defaultBlockState());
	}

	/** A bot standing at (x, y, z), facing yaw. Names stay short (16 letters max). */
	Bot bot(String suffix, double x, double y, double z, float yaw, int ping, int jitter) {
		Bot b = new Bot(server, String.format("t%02d%s", index, suffix), ping, jitter);
		b.join(level, v(x, y, z), yaw, 0);
		bots.add(b);
		SelfTest.bots.put(b.uuid, b);
		return b;
	}

	void check(java.util.function.Supplier<String> c) {
		checks.add(c);
	}

	/** A mob that stands still and has 1000 health, so every hit that lands shows up as lost health. */
	<T extends Mob> T target(EntityType<T> type, double x, double y, double z) {
		T m = dummy(type, x, y, z);
		m.setInvulnerable(false);
		m.getAttribute(net.minecraft.world.entity.ai.attributes.Attributes.MAX_HEALTH).setBaseValue(1000);
		m.setHealth(1000);
		return m;
	}

	/** Hits that landed on a target (each hit with a fist takes 1). */
	static int landed(Mob m) {
		return Math.round(1000 - m.getHealth());
	}

	/** A mob that stands still and can't be hurt (a target for hits). */
	<T extends Mob> T dummy(EntityType<T> type, double x, double y, double z) {
		T m = type.create(level, EntitySpawnReason.COMMAND);
		m.setNoAi(true);
		m.setInvulnerable(true);
		m.snapTo(o.getX() + x, o.getY() + y, o.getZ() + z, 0, 0);
		level.addFreshEntity(m);
		return m;
	}
}
