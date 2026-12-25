package dev.wardenworks.anticheat.checks;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Check;
import dev.wardenworks.anticheat.core.LogFile;
import dev.wardenworks.anticheat.platform.Fx;
import dev.wardenworks.anticheat.platform.Priv;
import dev.wardenworks.anticheat.platform.V;
import dev.wardenworks.anticheat.sim.AirClock;
import dev.wardenworks.anticheat.sim.BedrockMoves;
import java.util.ArrayDeque;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

/**
 * For players whose moves can't be worked out to the last digit: what's around them, and the most a real client could do
 * there. Used for Bedrock, for Java on another version, and for everyone else while the exact check has to wait.
 */
abstract class Loose {
	protected final AcPlayer ac;
	protected final BedrockMoves moves = new BedrockMoves();
	protected final BedrockMoves.Step step = new BedrockMoves.Step();
	/** Client ticks seen. */
	protected long ticks;
	protected @Nullable Vec3 pos;
	/** Its version has some of our blocks as other ones, so an odd shape says little. */
	protected boolean otherBlocks;
	/** How far behind its ticks are right now (ns). */
	protected long behind;

	Loose(AcPlayer ac) {
		this.ac = ac;
	}

	/** How long until it surely has something we sent, in ms. */
	protected abstract int delay();

	/** It answers our pings itself, so we know when it got something. */
	protected abstract boolean answers();

	/** The ends of its ticks come from its own game too. */
	protected abstract boolean tells();

	protected abstract boolean flag(Check c, String type, double weight, String detail);

	/** Puts it there, standing still. */
	protected abstract void put(Vec3 to, String why);

	/** How fast swimming takes it up at most. */
	protected double swimsUp() {
		return 0.45;
	}

	/** How many times as fast as the server says it may run on the ground. */
	protected double runs() {
		return 1;
	}

	protected final int delayTicks() {
		return delay() / 50 + 1;
	}

	static String f(String s, Object... a) {
		return String.format(Locale.ROOT, s, a);
	}

	// ------------------------------------------------------------ what's around it

	/** What's around the player on the way from one spot to the next. */
	protected static final class Around {
		boolean ground, odd, fluid, ceiling, wall;
		/** Something that takes it up: a ladder or vine, bubbles, slime or a bed, a piston or shulker box. */
		boolean climb, column, bounce, piston;
		/** Nothing but air near it, and we know for sure what the client has there. */
		boolean clean, sure;
		/** It doesn't have all of the world here yet, and falls slowly until it does. */
		boolean missing;
		double slipMax, slipMin, surface;
		int pushers;
		boolean fastGround;
		/** Only blocks it may see differently than the server hold it up here. */
		boolean soft;
		/** Anti-ESP shows it stone there, so it surely sees that. */
		boolean shown;
		/** It's partly in a block already: one got put there, or closed on it. */
		boolean inside;
	}

	/** The water (or lava) it was in last: how high that went, where, and when. */
	private double waterTop;
	private @Nullable Vec3 waterAt;
	private long waterTick = -1000;

	/**
	 * Water that's gone here is still there on its screen for a moment, and it swims on in that. (Climbing out of some that was
	 * just taken away was Fast Climb.) Only while something there did change, and no higher than it was.
	 */
	private void water(Around s, Vec3 at, double low, double high, boolean changed) {
		boolean late = waterAt != null && ticks - waterTick <= delayTicks() + 10 && Math.hypot(at.x - waterAt.x, at.z - waterAt.z) < 1.5;
		if (s.fluid && (!late || s.surface >= waterTop)) {
			waterTop = s.surface;
			waterAt = at;
			waterTick = ticks;
		} else if (late && changed && waterTop > low - 0.55 && waterTop < high + 3) {
			s.fluid = s.odd = true;
			s.surface = waterTop;
		}
	}

	private final Around around = new Around();
	private final it.unimi.dsi.fastutil.ints.IntOpenHashSet pushIds = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();

	/** Blocks where up and down work differently, or where Bedrock and Java don't agree on the shape. */
	private static boolean odd(BlockState st, Around s) {
		Block b = st.getBlock();
		if (st.is(BlockTags.CLIMBABLE) || b instanceof net.minecraft.world.level.block.PowderSnowBlock || b instanceof net.minecraft.world.level.block.ScaffoldingBlock) {
			s.climb = true;
			return true;
		}
		if (b instanceof net.minecraft.world.level.block.SlimeBlock || b instanceof net.minecraft.world.level.block.BedBlock) {
			s.bounce = true;
			return true;
		}
		if (b instanceof net.minecraft.world.level.block.BubbleColumnBlock) {
			s.column = true;
			return true;
		}
		if (b instanceof net.minecraft.world.level.block.piston.MovingPistonBlock || b instanceof net.minecraft.world.level.block.ShulkerBoxBlock) {
			s.piston = true;
			return true;
		}
		return b instanceof net.minecraft.world.level.block.WebBlock || b instanceof net.minecraft.world.level.block.SweetBerryBushBlock
				|| b instanceof net.minecraft.world.level.block.HoneyBlock || b instanceof net.minecraft.world.level.block.BigDripleafBlock
				|| b instanceof net.minecraft.world.level.block.BambooStalkBlock || b instanceof net.minecraft.world.level.block.PointedDripstoneBlock
				|| b instanceof net.minecraft.world.level.block.SnowLayerBlock;
	}

	/** Grass and flowers: every version walks right through those. */
	private static boolean plant(Block b) {
		return b instanceof net.minecraft.world.level.block.TallGrassBlock || b instanceof net.minecraft.world.level.block.FlowerBlock
				|| b instanceof net.minecraft.world.level.block.DoublePlantBlock;
	}

	protected final Around look(ServerPlayer pl, Vec3 a, Vec3 b) {
		return look(pl, a, b, 0);
	}

	/** dip: how much lower than both it may have been in between (0 or less). It can land and jump again in a tick we never got. */
	protected final Around look(ServerPlayer pl, Vec3 a, Vec3 b, double dip) {
		Around s = around;
		s.ground = s.odd = s.fluid = s.ceiling = s.wall = s.fastGround = s.climb = s.column = s.bounce = s.piston = s.missing = s.soft = s.shown = s.inside = false;
		s.clean = s.sure = true;
		s.slipMax = 0.6;
		s.slipMin = 1;
		s.surface = Double.NEGATIVE_INFINITY;
		s.pushers = 0;
		// a jump across half the world is a cheat wherever it ends
		if (a.distanceToSqr(b) > 100) b = a;
		ServerLevel level = V.level(pl);
		double low = Math.min(a.y + Math.max(dip, -20), Math.min(a.y, b.y)), high = Math.max(a.y, b.y);
		// half the player and as much room again (its size can change)
		double size = Mth.clamp(sizes.of(pl.getScale()), 0.0625, 16), wide = 0.3 * size + 0.3, tall = 1.8 * size;
		double x0 = Math.min(a.x, b.x) - wide, x1 = Math.max(a.x, b.x) + wide, z0 = Math.min(a.z, b.z) - wide, z1 = Math.max(a.z, b.z) + wide;
		double head = Math.min(tall, pl.getBbHeight());
		AABB was = body(a, size, head), is = body(b, size, head);
		CollisionContext ctx = CollisionContext.of(pl);
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos(), over = new BlockPos.MutableBlockPos();
		for (int x = Mth.floor(x0); x <= Mth.floor(x1); x++)
			for (int z = Mth.floor(z0); z <= Mth.floor(z1); z++)
				for (int y = Mth.floor(low - 1.6); y <= Mth.floor(high + tall + 0.65); y++) {
					m.set(x, y, z);
					if (!level.isLoaded(m)) {
						s.odd = true;
						s.clean = s.sure = false;
						continue;
					}
					BlockState st = level.getBlockState(m);
					if (st.isAir()) continue;
					if (y + 1.5 > low - 0.8 && y < high + tall + 0.1) s.clean = false;
					var fluid = st.getFluidState();
					if (!fluid.isEmpty()) {
						double top = y + fluid.getHeight(level, m);
						if (top > low - 0.55 && y < high + tall) {
							s.fluid = s.odd = true;
							s.surface = Math.max(s.surface, top);
						}
					}
					VoxelShape shape = st.getCollisionShape(level, m, ctx);
					boolean full = Block.isShapeFullBlock(shape);
					if (y + 1.5 > low - 0.6 && y < high + tall + 0.1 && (odd(st, s) || otherBlocks && !full && !plant(st.getBlock()))) s.odd = true;
					if (shape.isEmpty()) continue;
					for (AABB box : shape.toAabbs()) {
						AABB q = box.move(m);
						if (q.maxX <= x0 || q.minX >= x1 || q.maxZ <= z0 || q.minZ >= z1) continue;
						if (q.intersects(was)) s.inside = true;
						if (full && q.maxY > low + 0.7 && q.minY < high + tall) s.wall = true;
						if (q.minY >= low + tall - 0.4 && q.minY <= high + tall + 0.6) s.ceiling = true;
						if (q.maxY < low - 0.3 || q.maxY > high + 0.65) continue;
						// The side of a wall is nothing to stand on: something else sits right on top of this one. (Unless it stands in
						// that wall a bit. A pearl can put it there, and then the block below holds it up.)
						over.set(x, Mth.floor(q.maxY + 0.05), z);
						if (over.getY() != y && level.isLoaded(over) && level.getBlockState(over).isCollisionShapeFullBlock(level, over)) {
							AABB top = new AABB(over);
							if (!top.intersects(was) && !top.intersects(is)) continue;
						}
						s.ground = true;
						double slip = st.getBlock().getFriction();
						s.slipMax = Math.max(s.slipMax, slip);
						s.slipMin = Math.min(s.slipMin, slip);
						if (st.is(Blocks.SOUL_SAND) || st.is(Blocks.SOUL_SOIL)) s.fastGround = true;
					}
				}
		if (s.slipMin > 0.6) s.slipMin = s.slipMin == 1 ? 0.6 : s.slipMin;
		AABB feet = new AABB(x0, low - 0.8, z0, x1, high + 0.8, z1), body = new AABB(x0, low - 0.8, z0, x1, high + tall + 0.6, z1);
		boolean firm = s.ground || s.odd;
		// blocks that are still on their way there, or that only just changed
		boolean changed = ac.world.changingIn(body) || ac.world.settledIn(body, 5);
		water(s, b, low, high, changed);
		if (changed) {
			s.odd = s.bounce = true;
			s.clean = s.sure = false;
			s.slipMax = Math.max(s.slipMax, 0.98);
		}
		// it can stand on the stone Anti-ESP shows it there
		if (ac.world.antiEspFakeIn(feet)) {
			s.ground = s.shown = true;
			s.clean = s.sure = false;
		}
		if (placedNear(level, low, high, x0, x1, z0, z1) || ownBlocks(feet) || onGhost(b)) {
			s.ground = s.odd = true;
			s.clean = s.sure = false;
		}
		if (!ac.world.hasChunks(body.inflate(1.0))) {
			s.missing = true;
			s.sure = false;
		}
		if (AntiCheat.pistonNear(level, body.inflate(1.5))) {
			s.odd = s.piston = firm = true;
			s.clean = s.sure = false;
		}
		for (Entity e : level.getEntities(pl, body.inflate(0.7), e -> !e.isSpectator())) {
			if (V.collides(e, pl)) {
				s.ground = firm = true;
				s.clean = false;
			} else if (e.isPushable()) {
				s.pushers++;
				pushIds.add(e.getId());
			}
		}
		// and the ones it still has next to it that are somewhere else here already, or dead: a mob it just hit
		ac.entities.clientPushers(body.inflate(0.1), pushIds, mob -> s.pushers++);
		pushIds.clear();
		s.soft = !firm && (s.ground || s.odd);
		return s;
	}

	/** Its body at this spot, a bit smaller than it is: standing right next to a block isn't being in it. */
	private static AABB body(Vec3 at, double size, double high) {
		double w = 0.3 * size - 0.02;
		return new AABB(at.x - w, at.y + 0.02, at.z - w, at.x + w, at.y + Math.max(0.1, high - 0.1), at.z + w);
	}

	/** How far up blocks it may see differently took it since it last stood on something real, and for how many ticks they held it. */
	private double climbed;
	private int held;
	/** That's what it stood on last. */
	private boolean onSoft;

	/** Those are good for a moment, not for a way up into the sky. rise: how far up it went in these n ticks. */
	protected final void hold(Around s, double rise, int n) {
		if (!s.soft && (s.ground || s.odd)) {
			forgetHold();
			return;
		}
		onSoft |= s.soft;
		// (a jump off one of them counts, being thrown up doesn't)
		if (rise < 0 || onSoft && !pushing) climbed = Math.max(0, climbed + rise);
		// (what Anti-ESP shows it holds it up for as long as that does)
		if (!s.soft) held = Math.max(0, held - n);
		else if (!s.shown) held += n;
		if (s.soft && rise >= -0.05 * n && (climbed > 4 || held > 80)) s.ground = s.odd = s.bounce = false;
	}

	protected final void forgetHold() {
		climbed = 0;
		held = 0;
		onSoft = false;
	}

	/** When it last got told what's under it, and where that was. */
	private long toldTick = -1000;
	private @Nullable Vec3 ghost;

	/**
	 * It stands up there like on a block, or stopped falling like on one, and we have none. It may still see one that's gone for
	 * us, something can take a block away without a word to it. So before that counts it gets told once what's there: then a real
	 * client falls. says: it says it's on the ground.
	 */
	protected final boolean told(ServerPlayer pl, String type, Vec3 at, Vec3 d, boolean says) {
		return says && (type.equals("Hover") && Math.abs(d.y) < 0.002 || type.equals("Glide") && d.y < 0) && tell(pl, at);
	}

	/** Tells it what's there. False when it knows already, or when no block ends at that height. */
	protected final boolean tell(ServerPlayer pl, Vec3 at) {
		if (ticks - toldTick < 200) return false;
		double sixteenths = at.y * 16;
		if (Math.abs(sixteenths - Math.rint(sixteenths)) > 0.005) return false;
		toldTick = ticks;
		ghost = at;
		ServerLevel level = V.level(pl);
		for (BlockPos b : BlockPos.betweenClosed(BlockPos.containing(at.x - 0.3, at.y - 0.6, at.z - 0.3), BlockPos.containing(at.x + 0.3, at.y - 0.01, at.z + 0.3)))
			if (level.isLoaded(b)) ac.conn.send(new ClientboundBlockUpdatePacket(level, b.immutable()));
		LogFile.write(ac.name() + " stands on a block we don't have (" + f("%.1f %.1f %.1f", at.x, at.y, at.z) + "): told it what's there");
		moves.forgive();
		forgetHold();
		return true;
	}

	/** It takes a moment until it hears that there's no block, and walks around on it until then. */
	private boolean onGhost(Vec3 at) {
		return ghost != null && ticks - toldTick <= delayTicks() + 5 && at.y > ghost.y - 0.1 && at.y < ghost.y + 1.3 && Math.hypot(at.x - ghost.x, at.z - ghost.z) < 3;
	}

	/** Blocks there that it only just changed itself, or that the server turned down. */
	protected boolean ownBlocks(AABB feet) {
		return false;
	}

	/** Blocks it placed that the server doesn't have (not allowed there, or out of blocks): it stands on those until it's told. */
	protected record Placed(BlockPos pos, long tick) {
	}

	protected final ArrayDeque<Placed> placed = new ArrayDeque<>();

	private boolean placedNear(ServerLevel level, double low, double high, double x0, double x1, double z0, double z1) {
		int keep = delayTicks() + 40;
		while (!placed.isEmpty() && ticks - placed.peek().tick > keep) placed.poll();
		for (Placed p : placed) {
			BlockPos b = p.pos;
			if (b.getX() + 1 < x0 || b.getX() > x1 || b.getZ() + 1 < z0 || b.getZ() > z1 || b.getY() + 1 < low - 0.4 || b.getY() > high + 0.5) continue;
			if (level.isLoaded(b) && level.getBlockState(b).getCollisionShape(level, b).isEmpty()) return true;
		}
		return false;
	}

	// ------------------------------------------------------------ pushes

	protected final ArrayDeque<BedrockMoves.Push> pushes = new ArrayDeque<>();
	/** Some push is on its way, or was a moment ago. */
	protected boolean pushing;

	/** We sent it this. It takes that some time in the next moment. */
	protected final void push(double y, double side, boolean adds) {
		BedrockMoves.Push p = new BedrockMoves.Push(y, side, adds, System.nanoTime() + (delay() + 500) * 1_000_000L);
		if (answers()) p.stamp = ac.lag.stamp();
		add(p);
	}

	/** It pushed itself, right now (a riptide trident). */
	protected final void ownPush(double y, double side) {
		BedrockMoves.Push p = new BedrockMoves.Push(y, side, true, System.nanoTime() + 500_000_000L);
		p.got = ticks;
		add(p);
	}

	/** Entity events that push the player: a fishing rod pulling it in (31), and a ravager roaring at it (69). */
	protected final void pulled(int id, byte event) {
		ServerPlayer pl = ac.player();
		if (event == 31 && ac.entities.hookedIn(id, pl.getId())) {
			// a tenth of the way to whoever holds the rod, that's 33 blocks at most
			Entity hook = pl.level().getEntity(id);
			Entity owner = hook instanceof net.minecraft.world.entity.projectile.FishingHook h ? h.getPlayerOwner() : null;
			Vec3 way = owner == null ? new Vec3(2, 2, 2) : owner.position().subtract(pl.position()).scale(0.1);
			push(Math.max(0, way.y) + 0.3, Math.hypot(way.x, way.z) + 0.3, true);
		} else if (event == 69 && ac.entities.ravager(id)) {
			Entity e = pl.level().getEntity(id);
			if (e != null && e.distanceToSqr(pl) < 100) push(0.25, 4.2, true);
		}
	}

	private void add(BedrockMoves.Push p) {
		pushes.add(p);
		while (pushes.size() > 60) pushes.poll();
	}

	/** Is any push still on its way (or was a moment ago)? */
	protected final boolean livePushes() {
		if (pushes.isEmpty()) return false;
		long now = System.nanoTime();
		pushes.removeIf(p -> {
			if (p.used()) return true;
			if (p.stamp < 0) return now > p.until + behind && (p.got < 0 || ticks - p.got > 8);
			if (!ac.lag.has(p.stamp)) return false;
			if (p.got < 0) p.got = ticks;
			return ticks - p.got > 6;
		});
		return !pushes.isEmpty();
	}

	/** It let go of a trident. With Riptide that throws it, but only in water or rain. */
	protected final boolean riptide(ServerPlayer pl, float pitch) {
		if (!pl.isUsingItem()) return false;
		float strength = net.minecraft.world.item.enchantment.EnchantmentHelper.getTridentSpinAttackStrength(pl.getUseItem(), pl);
		if (strength <= 0 || !wet(pl)) return false;
		double up = Math.max(0, -Math.sin(Math.toRadians(pitch))), side = Math.cos(Math.toRadians(pitch));
		// (it may have turned since the last time it said where it looks)
		ownPush(strength * Math.min(1, up + 0.35) + 1.25, strength * Math.min(1, side + 0.35));
		return true;
	}

	/** In water or rain, now or a moment ago. */
	public static boolean wet(ServerPlayer pl) {
		if (pl.isInWaterOrRain()) return true;
		AABB box = pl.getBoundingBox().inflate(1.5);
		ServerLevel level = V.level(pl);
		for (BlockPos b : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ)))
			if (level.isLoaded(b) && !level.getFluidState(b).isEmpty()) return true;
		if (!level.isRaining()) return false;
		for (BlockPos b : BlockPos.betweenClosed(pl.blockPosition().offset(-1, 0, -1), pl.blockPosition().offset(1, 2, 1))) if (level.isRainingAt(b)) return true;
		return false;
	}

	// ------------------------------------------------------------ what it can do right now, with what it had a moment ago

	/** The best of something lately: the server takes speed away before the player hears about it. */
	protected final class Lately {
		private double best;
		private long until = -1;

		double of(double now) {
			long t = ticks;
			if (now >= best || t > until) {
				best = now;
				until = t + delayTicks() + 10;
			}
			return best;
		}
	}

	private final Lately speed = new Lately(), jump = new Lately(), climb = new Lately(), light = new Lately(), heavy = new Lately(), slowFall = new Lately(), lift = new Lately(),
			grace = new Lately(), stride = new Lately(), sizes = new Lately();

	/** How many ticks of Dolphin's Grace it may still have. */
	protected boolean dolphin;
	/** The most a sprint adds in a tick, going by the server. */
	protected double sprint;

	protected final void fill(ServerPlayer pl, Around s, Vec3 d, int n) {
		BedrockMoves.Step t = step;
		t.ticks = n;
		t.x = d.x;
		t.y = d.y;
		t.z = d.z;
		t.ground = t.landed = s.ground;
		t.odd = s.odd;
		t.fluid = s.fluid;
		t.ceiling = s.ceiling;
		t.column = s.column;
		t.bounce = s.bounce;
		t.slipMax = s.slipMax;
		t.slipMin = s.slipMin;
		double walk = pl.getAttributeValue(Attributes.MOVEMENT_SPEED);
		double fast = speed.of(pl.isSprinting() ? walk : walk * 1.3);
		sprint = fast * (s.fastGround ? 1.7 : 1);
		t.speed = sprint * runs();
		var hop = pl.getEffect(Fx.JUMP_BOOST);
		t.jump = jump.of(pl.getAttributeValue(Attributes.JUMP_STRENGTH) + (hop == null ? 0 : 0.1 * (hop.getAmplifier() + 1)));
		t.climb = climb.of(Math.max(0.6, pl.getAttributeValue(Attributes.STEP_HEIGHT)));
		// the lowest and the highest gravity lately
		double g = pl.isNoGravity() ? 0 : pl.getAttributeValue(Attributes.GRAVITY);
		t.gravity = -light.of(-g);
		t.pull = heavy.of(g);
		t.sink = slowFall.of(pl.hasEffect(MobEffects.SLOW_FALLING) ? 1 : 0) > 0 ? Math.min(0.01, t.gravity) : t.gravity;
		var up = pl.getEffect(MobEffects.LEVITATION);
		double lifted = lift.of(up == null ? 0 : up.getAmplifier() + 1);
		t.lift = BedrockMoves.NOTHING;
		if (lifted > 0) t.lift = 0.05 * lifted + 0.05;
		if (s.fluid) t.lift = Math.max(t.lift, swimsUp());
		if (s.climb) t.lift = Math.max(t.lift, 0.3);
		if (s.piston) t.lift = Math.max(t.lift, 1.15);
		// with no world around it a client goes down a tenth of a block every tick, no faster, and under the world not at all
		if (s.missing) t.lift = Math.max(t.lift, pos.y < pl.level().getMinY() + 1 ? 0 : -0.0975);
		dolphin = grace.of(pl.hasEffect(MobEffects.DOLPHINS_GRACE) ? 1 : 0) > 0;
		t.swim = 0.05 + stride.of(pl.getAttributeValue(Attributes.WATER_MOVEMENT_EFFICIENCY)) * fast;
		t.drag = dolphin ? 0.97 : 0.91;
		// Bedrock keeps its spot as a float: far out that's a few thousandths of a block
		t.room = 2 * Math.ulp((float) Math.max(Math.abs(pos.x), Math.abs(pos.z))) + 0.06 * Math.min(4, s.pushers);
		t.slack = 0.15;
		t.pushes = pushes;
		t.gaps = t.hung = false;
		pushing = livePushes();
	}

	/** Why its movement can't be checked right now, or null. */
	protected @Nullable String unchecked(ServerPlayer pl) {
		if (pl.isDeadOrDying() || pl.isSleeping()) return "dead or asleep";
		if (ac.movement.riding()) return "riding";
		if (ac.mightBeSpectator()) return "spectator";
		if (ac.mightBeCreative() && !AntiCheat.config.checkCreative) return "creative";
		if (pl.getAbilities().mayfly || pl.getAbilities().flying || ac.abilities.maybe(a -> a.mayfly() || a.flying())) return "may fly";
		return pl.isFallFlying() ? "gliding" : null;
	}

	/** Nobody checked how it got there. Keeps up with how fast it goes, as far as that's believable. */
	protected final void trust(Vec3 d, int n, boolean gliding) {
		forgetHold();
		moves.reset(Math.min(d.y / n, gliding ? 3 : 1.2), Math.min(Math.hypot(d.x, d.z) / n * (gliding ? 0.99 : 0.91), gliding ? 4.5 : 2));
	}

	// ------------------------------------------------------------ elytra

	protected float yaw, pitch;
	/** When the server last had it glide, and how long a riptide throw may still carry it. */
	protected long glideTick = -1000, spinUntil;
	/** Where a real client would be by now, how fast it would go, and how far each of them flew since we started counting. */
	private @Nullable Vec3 flies, fliesAt;
	private int fliesTicks;
	private double fliesFar, wentFar;
	private double flown, flownOver;
	private int flownTicks, level;
	private double levelUp, levelSide, lastFast;
	private long rocketTick = -1000;

	protected final void forgetGlide() {
		flies = null;
		level = 0;
		lastFast = 0;
		flownOver = 0;
	}

	/** One tick of gliding: what the client does with this speed while it looks there (LivingEntity.updateFallFlyingMovement). */
	private static Vec3 glide(Vec3 v, float yaw, float pitch, double gravity) {
		double p = Math.toRadians(pitch), cos = Math.cos(p), lx = -Math.sin(Math.toRadians(yaw)), lz = Math.cos(Math.toRadians(yaw)), side = Math.hypot(v.x, v.z);
		double x = v.x, y = v.y + gravity * (-1 + cos * cos * 0.75), z = v.z;
		if (y < 0 && cos > 0) {
			double up = y * -0.1 * cos * cos;
			x += lx * up;
			y += up;
			z += lz * up;
		}
		if (p < 0 && cos > 0) {
			double lift = side * -Math.sin(p) * 0.04;
			x -= lx * lift;
			y += lift * 3.2;
			z -= lz * lift;
		}
		if (cos > 0) {
			x += (lx * side - x) * 0.1;
			z += (lz * side - z) * 0.1;
		}
		return new Vec3(x * 0.99, y * 0.98, z * 0.99);
	}

	/** Is a rocket pulling it, or was one a moment ago? */
	private boolean rocket(ServerPlayer pl) {
		for (var r : pl.level().getEntitiesOfClass(net.minecraft.world.entity.projectile.FireworkRocketEntity.class, pl.getBoundingBox().inflate(8)))
			if (Priv.attachedTo(r) == pl) rocketTick = ticks;
		return ticks - rocketTick < delayTicks() + 10;
	}

	/**
	 * It glides, says the server (or it may just have started or stopped). from and to: this step, n ticks long. exact: it
	 * glides just like our own version. Returns true if it got put back.
	 */
	protected final boolean glides(ServerPlayer pl, Vec3 from, Vec3 to, int n, boolean exact) {
		if (pl.isFallFlying()) glideTick = ticks;
		Vec3 d = to.subtract(from);
		double u = d.y / n, s = Math.hypot(d.x, d.z) / n, fast = d.length() / n;
		pushing = livePushes();
		boolean rocket = rocket(pl), free = pushing || ticks < spinUntil || pl.isInWater();
		// nothing real goes this fast for a whole second (straight down is another story)
		flown += s * n;
		if ((flownTicks += n) >= 20) {
			double avg = flown / flownTicks;
			flown = flownTicks = 0;
			if (avg > 3.8 && !free && flag(Check.SPEED, "Elytra Speed", 1, f("flew an elytra at %.1f blocks a tick", avg))) return dropElytra(pl);
		}
		// A rocket pulls it to 1.7 blocks a tick, whichever way it looks. With none, going up only ever costs it speed.
		double most = rocket ? Math.max(lastFast, exact ? 1.95 : 2.6) : Math.max(lastFast, 0.4) + (u > 0 ? 0.08 : 0.3);
		if (free || lastFast == 0) flownOver = 0;
		else flownOver = Math.max(0, flownOver + Math.min(3, fast - most) + (fast > most ? 0 : -0.05));
		lastFast = free || lastFast == 0 ? fast : Math.min(fast, most);
		if (flownOver > 1.5) {
			double by = flownOver;
			flownOver = 0;
			return flag(Check.SPEED, "Elytra Speed", 1, f("sped up to %.2f blocks a tick with an elytra, %.2f too much lately", fast, by)) && dropElytra(pl);
		}
		Around a = look(pl, from, to);
		boolean open = a.clean && a.sure && !free && !rocket;
		String off = follows(pl, to, d, open && n == 1, exact ? 1 : 2);
		if (off != null) return flag(Check.FLY, "Elytra Fly", 1, off) && dropElytra(pl);
		boolean same = Math.abs(u - levelUp) < 0.004 && Math.abs(s - levelSide) < 0.004 && u > -0.01;
		levelUp = u;
		levelSide = s;
		if (!same || !open) {
			level = Math.max(0, level - 2);
			return false;
		}
		if ((level += n) < 30) return false;
		level = 0;
		return flag(Check.FLY, "Elytra Fly", 1, f("glided on without sinking (%.2f a tick) and no rockets", s)) && dropElytra(pl);
	}

	/**
	 * An elytra glides the same everywhere, and where it looks decides the rest. So fly along with it for 2 seconds and see
	 * where it should have ended up. Null while it's about there, or somewhere worse (it closed its elytra).
	 */
	private @Nullable String follows(ServerPlayer pl, Vec3 to, Vec3 d, boolean open, double room) {
		if (!open || flies == null || fliesTicks >= 40) {
			flies = open ? d : null;
			fliesAt = to;
			fliesTicks = 0;
			fliesFar = wentFar = 0;
			return null;
		}
		fliesTicks++;
		double g = pl.isNoGravity() ? 0 : pl.getAttributeValue(Attributes.GRAVITY);
		if (flies.y <= 0 && pl.hasEffect(MobEffects.SLOW_FALLING)) g = Math.min(g, 0.01);
		flies = glide(flies, yaw, pitch, g);
		fliesAt = fliesAt.add(flies);
		fliesFar += Math.hypot(flies.x, flies.z);
		wentFar += Math.hypot(d.x, d.z);
		double up = to.y - fliesAt.y, off = Math.hypot(to.x - fliesAt.x, to.z - fliesAt.z);
		boolean high = up > (0.5 + 0.03 * fliesTicks) * room, far = off > (1 + 0.06 * fliesTicks) * room && wentFar > fliesFar * 0.92;
		if (!high && !far) return null;
		flies = null;
		return high ? f("flew %.2f blocks higher than an elytra can, in %d ticks", up, fliesTicks) : f("flew %.2f blocks away from where an elytra goes, in %d ticks", off, fliesTicks);
	}

	/** Always true. */
	protected boolean dropElytra(ServerPlayer pl) {
		pl.stopFallFlying();
		glideTick = -1000;
		forgetGlide();
		if (AntiCheat.config.setbacks && pos != null) put(fallsTo(pl, pos), "elytra");
		return true;
	}

	// ------------------------------------------------------------ holding back its ticks

	private final AirClock airClock = new AirClock();
	/** Ticks of falling it held back. It gets those when it's put down. */
	private int owed;

	/** It answered the ping we sent at this time. */
	public void answered(long sent) {
		airClock.answered(sent, System.nanoTime());
	}

	protected final void landed() {
		airClock.landed();
		owed = 0;
	}

	/** One of its ticks came in while nobody checks it. */
	protected final void tickSeen(long arrival) {
		airClock.seen(arrival);
	}

	/** How fast the ones next to it may have pushed it by now. */
	private double pushed;

	/**
	 * Its game waits for the world: it stands still, but whoever is in the same spot goes on pushing it, and all of that comes
	 * out in its first tick. (0.6 blocks in one go, after a second in the same spot as someone else at spawn.)
	 */
	protected final void waits(ServerPlayer pl, double least) {
		pushed = Math.min(2.5, pushed + 0.055 * look(pl, pos, pos).pushers);
		moves.reset(0, Math.max(least, pushed));
	}

	/** It moves on its own again. */
	protected final void moving() {
		pushed = 0;
	}

	/** The world runs at its normal speed. */
	protected static boolean normalRate(ServerPlayer pl) {
		return Math.abs(V.level(pl).tickRateManager().tickrate() - 20) < 0.1F && !V.level(pl).tickRateManager().isFrozen();
	}

	/** One of its ticks came in, air: with nothing under it. Returns true if it left out so many that it has to go down. */
	protected final boolean holdsBack(ServerPlayer pl, long arrival, boolean air) {
		long lost = airClock.tick(arrival, air, answers(), tells());
		return lost > 0 && lagFly(pl, lost, f("held back %.1f seconds of its fall", lost / 1e9));
	}

	/** Called every server tick. Returns true if it answers our pings but stopped its game up there, so it has to go down. */
	protected final boolean silent(ServerPlayer pl, boolean air) {
		long quiet = air ? airClock.silence() : 0;
		if (quiet == 0) return false;
		airClock.heard();
		return lagFly(pl, quiet, f("hung in the air for %.1f seconds without a tick of its game", quiet / 1e9));
	}

	private boolean lagFly(ServerPlayer pl, long lost, String detail) {
		Vec3 at = pl.isPassenger() || pos == null ? pl.position() : pos;
		// (right above the ground slow motion is only a slow jump)
		if (!pl.level().noCollision(pl, new AABB(at.x - 0.3, at.y - 2.5, at.z - 0.3, at.x + 0.3, at.y + 1.8, at.z + 0.3))) return false;
		if (!flag(Check.FLY, "Lag Fly", 1, detail)) return false;
		owed = (int) Math.min(60, lost / 50_000_000L);
		return true;
	}

	/** What a flag about how it moves is called, and what it did. */
	protected final String[] name(String type, Around s, Vec3 d) {
		double side = Math.hypot(d.x, d.z);
		return switch (type) {
			case "Teleport" -> new String[] {"Click TP", f("jumped %.2f blocks in one go", side)};
			case "Speed" -> new String[] {type, f("moved %.3f a tick, %.3f blocks farther than it could lately", side, moves.by)};
			case "Fast Fall" -> new String[] {type, f("fell %.3f blocks in one tick, %.3f too many", -d.y, moves.by)};
			case "Step" -> new String[] {s.wall || s.ground && d.y <= 1.3 ? "Step" : "High Jump", f("went %.3f blocks up in one tick, %.3f too many", d.y, moves.by)};
			case "Swim", "Climb" -> new String[] {type.equals("Swim") ? "Fast Swim" : "Fast Climb", f("went up %.3f blocks in one tick, %.3f too many", d.y, moves.by)};
			default -> new String[] {d.y > 0.35 && d.y < 0.6 && !s.wall ? "Air Jump" : d.y > 0.02 && s.wall ? "Spider" : type, f("went %.3f blocks higher than it could, with nothing under it", moves.by)};
		};
	}

	/** Its speed sideways is off, not up or down. */
	protected static boolean sideways(String type) {
		return type.equals("Speed") || type.equals("Teleport");
	}

	// ------------------------------------------------------------ putting it back

	/** Where it got put back in the air, how fast it fell since, and when. */
	private @Nullable Vec3 anchor;
	private double anchorUp;
	private long anchorTick;

	protected final void forgetAnchor() {
		anchor = null;
	}

	/** With no ground near: where it would have fallen to by now, so getting set back over and over doesn't hold it up in the air. */
	protected final Vec3 fallsTo(ServerPlayer pl, Vec3 from) {
		boolean again = anchor != null && ticks - anchorTick < 60 && anchor.distanceTo(from) < 24;
		if (!again) anchorUp = 0;
		Vec3 to = fall(pl, again ? anchor : from, (again ? (int) (ticks - anchorTick) : 0) + 2 + owed);
		owed = 0;
		anchor = to;
		anchorTick = ticks;
		if (to.y < pl.getY() && !pl.isInWater() && free(pl, to.subtract(0, 0.05, 0))) pl.fallDistance += pl.getY() - to.y;
		return to;
	}

	protected static boolean free(ServerPlayer pl, Vec3 at) {
		double w = Math.max(0.05, pl.getBbWidth() / 2 - 0.01), h = Math.max(0.1, pl.getBbHeight() - 0.01);
		return pl.level().noCollision(pl, new AABB(at.x - w, at.y, at.z - w, at.x + w, at.y + h, at.z + w));
	}

	/** Where someone who just drops from there is after n ticks. */
	private Vec3 fall(ServerPlayer pl, Vec3 from, int n) {
		Vec3 at = from;
		for (int i = 0; i < Math.min(n, 60); i++) {
			anchorUp = (anchorUp - 0.08) * 0.98;
			double left = -anchorUp;
			while (left > 1e-6) {
				double part = Math.min(left, 0.25);
				Vec3 next = at.subtract(0, part, 0);
				if (!free(pl, next)) {
					// down to the block it lands on, not into it
					Vec3 floor = new Vec3(at.x, Math.floor(at.y), at.z);
					anchorUp = 0;
					return floor.y < at.y && free(pl, floor) ? floor : at;
				}
				at = next;
				left -= part;
			}
		}
		return at;
	}
}
