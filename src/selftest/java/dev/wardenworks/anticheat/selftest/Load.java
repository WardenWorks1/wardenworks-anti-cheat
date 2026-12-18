package dev.wardenworks.anticheat.selftest;

import java.util.List;
import java.util.Random;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
//#if MC >= 1.21.11
import net.minecraft.world.entity.animal.cow.Cow;
//#else
import net.minecraft.world.entity.animal.Cow;
//#endif
import net.minecraft.world.level.block.Blocks;

/**
 * Lots of legit players at once, walking around at random with different pings, to see what the anti-cheat costs.
 * Only runs when asked for: {@code ./gradlew --no-daemon runSelftest -Ponly=load} (100 players, or
 * {@code -Pplayers=200}). The bots' own bodies run on the server thread too, so the movement check's own time is
 * what to look at (in the report), not the server's tick time.
 */
final class Load {
	private Load() {
	}

	static final int TICKS = 1200;

	static void add(List<Scenario> l) {
		l.add(new Scenario("load", TICKS, r -> {
			Random rnd = new Random(42);
			// things to bump into and climb: blocks, slabs, a pool
			for (int i = 0; i < 60; i++) {
				int x = rnd.nextInt(35) - 17, z = rnd.nextInt(35) - 17;
				if (Math.abs(x) < 3 && Math.abs(z) < 3) continue;
				r.set(x, 0, z, i % 3 == 0 ? Blocks.OAK_SLAB : Blocks.STONE);
			}
			r.fill(-2, -1, -2, 2, -1, 2, Blocks.WATER);
			// cows that walk around and push people
			for (int i = 0; i < 20; i++) {
				Cow c = EntityType.COW.create(r.level, EntitySpawnReason.COMMAND);
				c.snapTo(r.o.getX() + rnd.nextInt(33) - 16 + 0.5, r.o.getY(), r.o.getZ() + rnd.nextInt(33) - 16 + 0.5, rnd.nextFloat() * 360, 0);
				r.level.addFreshEntity(c);
			}
			int n = Integer.getInteger("wardenworks.selftest.players", 100);
			int side = (int) Math.ceil(Math.sqrt(n));
			double gap = 34.0 / side;
			for (int i = 0; i < n; i++) {
				double x = -17 + (i % side + 0.5) * gap, z = -17 + (i / side + 0.5) * gap;
				int ping = 20 + rnd.nextInt(230), jitter = rnd.nextInt(40);
				Bot b = r.bot(String.format("L%03d", i), x, 1, z, rnd.nextFloat() * 360 - 180, ping, jitter);
				Random br = new Random(i);
				int phase = i % 20;
				b.script = (bb, t) -> {
					if (t % 20 == phase) {
						boolean fwd = br.nextInt(10) < 7, back = !fwd && br.nextInt(3) == 0;
						boolean left = br.nextInt(4) == 0, right = !left && br.nextInt(3) == 0;
						bb.press(fwd, back, left, right, br.nextInt(5) == 0, br.nextInt(20) == 0, fwd && br.nextBoolean());
					}
					// wander, and turn back toward the middle near the edge
					double dx = bb.body.p.getX() - (r.o.getX() + 0.5), dz = bb.body.p.getZ() - (r.o.getZ() + 0.5);
					if (dx * dx + dz * dz > 15 * 15) {
						float home = (float) (Mth.atan2(-dz, -dx) * Mth.RAD_TO_DEG) - 90.0F;
						bb.yaw += Mth.wrapDegrees(home - bb.yaw) * 0.2F;
					} else {
						bb.yaw += (float) br.nextGaussian() * 6;
					}
					bb.pitch = Mth.clamp(bb.pitch + (float) br.nextGaussian() * 2, -30, 40);
				};
			}
			r.check(() -> {
				long nanos = 0, ticks = 0;
				for (Bot b : r.bots) {
					nanos += b.checkNanos;
					ticks += b.checkTicks;
				}
				SelfTest.LOG.info("[selftest] load: {} players, movement check {} us a player tick, {} ms a server tick", r.bots.size(),
						ticks == 0 ? 0 : String.format(java.util.Locale.ROOT, "%.1f", nanos / 1000.0 / ticks),
						String.format(java.util.Locale.ROOT, "%.2f", nanos / 1e6 / TICKS));
				return null;
			});
		}));
	}
}
