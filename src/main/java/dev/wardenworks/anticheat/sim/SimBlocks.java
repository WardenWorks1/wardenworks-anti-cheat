package dev.wardenworks.anticheat.sim;

import net.minecraft.core.BlockPos;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.BubbleColumnBlock;
import net.minecraft.world.level.block.HoneyBlock;
import net.minecraft.world.level.block.PowderSnowBlock;
import net.minecraft.world.level.block.SlimeBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.WebBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * The movement part of blocks a player walks into or onto, copied from vanilla 1.21.11 without the parts that
 * touch the world (damage, particles, sounds, block changes).
 */
public final class SimBlocks {
	private SimBlocks() {
	}

	/** Same as {@code Block.entityInside} for the blocks that change how a player moves. */
	public static void inside(BlockState state, Level level, BlockPos pos, SimPlayer sim, boolean intersects) {
		Block b = state.getBlock();
		if (b instanceof WebBlock) {
			if (sim.hacks != null && sim.hacks.noWeb) return;
			sim.makeStuckInBlock(state, sim.hasEffect(MobEffects.WEAVING) ? new Vec3(0.5, 0.25, 0.5) : new Vec3(0.25, 0.05F, 0.25));
		} else if (b instanceof SweetBerryBushBlock) {
			if (sim.hacks != null && sim.hacks.noBerry) return;
			sim.makeStuckInBlock(state, new Vec3(0.8F, 0.75, 0.8F));
		} else if (b instanceof PowderSnowBlock) {
			if (sim.getInBlockState().is(b)) sim.makeStuckInBlock(state, new Vec3(0.9F, 1.5, 0.9F));
			// the FREEZE effect it queues
			sim.setIsInPowderSnow(true);
		} else if (b instanceof HoneyBlock) {
			if (slidingDown(pos, sim)) {
				Vec3 v = sim.getDeltaMovement();
				if (oldDeltaY(v.y) < -0.13) {
					double d = -0.05 / oldDeltaY(v.y);
					sim.setDeltaMovement(new Vec3(v.x * d, newDeltaY(-0.05), v.z * d));
				} else {
					sim.setDeltaMovement(new Vec3(v.x, newDeltaY(-0.05), v.z));
				}
				sim.resetFallDistance();
			}
		} else if (b instanceof BubbleColumnBlock) {
			if (!intersects || sim.getAbilities().flying) return;
			boolean down = state.getValue(BubbleColumnBlock.DRAG_DOWN);
			BlockState above = level.getBlockState(pos.above());
			//#if MC >= 1.21.5
			boolean open = above.getCollisionShape(level, pos).isEmpty() && above.getFluidState().isEmpty();
			//#else
			boolean open = above.isAir();
			//#endif
			Vec3 v = sim.getDeltaMovement();
			if (open) {
				sim.setDeltaMovement(v.x, down ? Math.max(-0.9, v.y - 0.03) : Math.min(1.8, v.y + 0.1), v.z);
			} else {
				sim.setDeltaMovement(v.x, down ? Math.max(-0.3, v.y - 0.03) : Math.min(0.7, v.y + 0.06), v.z);
				sim.resetFallDistance();
			}
		}
	}

	/** Same as {@code Block.stepOn}: only slime slows you down. */
	public static void stepOn(Block block, SimPlayer sim) {
		if (block instanceof SlimeBlock && (sim.hacks == null || !sim.hacks.noSlime)) {
			double d = Math.abs(sim.getDeltaMovement().y);
			if (d < 0.1 && !sim.isSteppingCarefully()) {
				double e = 0.4 + d * 0.2;
				sim.setDeltaMovement(sim.getDeltaMovement().multiply(e, 1.0, e));
			}
		}
	}

	private static boolean slidingDown(BlockPos pos, SimPlayer e) {
		if (e.onGround()) return false;
		if (e.getY() > pos.getY() + 0.9375 - 1.0E-7) return false;
		if (oldDeltaY(e.getDeltaMovement().y) >= -0.08) return false;
		double d = Math.abs(pos.getX() + 0.5 - e.getX());
		double f = Math.abs(pos.getZ() + 0.5 - e.getZ());
		double g = 0.4375 + e.getBbWidth() / 2.0F;
		return d + 1.0E-7 > g || f + 1.0E-7 > g;
	}

	private static double oldDeltaY(double d) {
		return d / 0.98F + 0.08;
	}

	private static double newDeltaY(double d) {
		return (d - 0.08) * 0.98F;
	}
}
