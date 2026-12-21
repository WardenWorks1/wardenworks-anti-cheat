package dev.wardenworks.anticheat.selftest;

import dev.wardenworks.anticheat.sim.SimPlayer;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;

/**
 * Meteor Client's modules, copied from its source (default settings unless a test says otherwise). Each movement
 * cheater runs next to a legit twin, both pressing every key mix (W, A, S, D, the diagonals, with and without
 * sprint, jump and sneak, standing still, turning). The cheater must get caught, and the server must never let it
 * get farther, higher or stay higher than its twin did with the same keys.
 */
final class Meteor {
	private Meteor() {
	}

	record Mix(String name, float rel, boolean f, boolean b, boolean l, boolean r, boolean jump, boolean shift, boolean sprint, float turn) {
	}

	/** rel: which way the keys move you, from where you face (D = right = +90). */
	static final Mix[] MIXES = {
			new Mix("W", 0, true, false, false, false, false, false, false, 0),
			new Mix("W sprint", 0, true, false, false, false, false, false, true, 0),
			new Mix("W sprint jump", 0, true, false, false, false, true, false, true, 0),
			new Mix("S", 180, false, true, false, false, false, false, false, 0),
			new Mix("S jump", 180, false, true, false, false, true, false, false, 0),
			new Mix("A", -90, false, false, true, false, false, false, false, 0),
			new Mix("A jump", -90, false, false, true, false, true, false, false, 0),
			new Mix("D", 90, false, false, false, true, false, false, false, 0),
			new Mix("D sprint jump", 90, false, false, false, true, true, false, true, 0),
			new Mix("WA sprint", -45, true, false, true, false, false, false, true, 0),
			new Mix("WD sprint jump", 45, true, false, false, true, true, false, true, 0),
			new Mix("SA", -135, false, true, true, false, false, false, false, 0),
			new Mix("SD jump", 135, false, true, false, true, true, false, false, 0),
			new Mix("W sneak", 0, true, false, false, false, false, true, false, 0),
			new Mix("jump in place", 0, false, false, false, false, true, false, false, 0),
			new Mix("nothing", 0, false, false, false, false, false, false, false, 0),
			new Mix("W sprint jump turning", 0, true, false, false, false, true, false, true, 6),
			new Mix("S sneak", 180, false, true, false, false, false, true, false, 0)};
	static final int START = 20, PAUSE = 20, SEG = 14, LENGTH = START + MIXES.length * (PAUSE + SEG) + 30;

	/** What the server let a bot do in each key mix (setbacks left out). */
	static final class Track {
		final double[] got = new double[MIXES.length], up = new double[MIXES.length];
		final boolean[] done = new boolean[MIXES.length];
		double top = -1e9;
		int airTicks;
		Vec3 home, last, segStart = Vec3.ZERO;
		int setbacks;
		double ux, uz;
		int seg = -1;
		/**
		 * Put back where it started, standing still, early in each pause. Otherwise after a setback the two start
		 * the next mix from different spots or speeds (one up a step, one still sliding) and the same keys don't
		 * compare.
		 */
		boolean resetHome = true;
		final StringBuilder trace = new StringBuilder();
	}

	/**
	 * Presses every key mix, each after a short pause with no keys, aimed back toward where it started. A mix counts
	 * until the next one starts (so the coasting after it counts too). tapJump: jump goes up and down (Air Jump needs
	 * presses).
	 */
	static Track keyMix(Bot b, long seed, boolean tapJump, Bot.Script prefix) {
		Track k = new Track();
		Random rnd = new Random(seed);
		b.script = (bb, t) -> {
			Vec3 sp = bb.player.position();
			if (k.home == null) k.home = sp;
			var ac = dev.wardenworks.anticheat.core.AntiCheat.of(bb.player);
			int sb = ac == null ? 0 : ac.setbacks;
			boolean teleported = sb != k.setbacks || k.last == null;
			k.setbacks = sb;
			int phase = t < START ? -1 : (t - START) / (PAUSE + SEG), off = t < START ? 0 : (t - START) % (PAUSE + SEG);
			if (phase >= 0 && phase <= MIXES.length) {
				k.top = Math.max(k.top, sp.y - k.home.y);
				if (bb.player.level().noCollision(bb.player.getBoundingBox().expandTowards(0, -1.5, 0)) && !bb.player.isInWater()) k.airTicks++;
				if (k.seg >= 0 && k.seg < MIXES.length && k.last != null) {
					// a setback only counts when it takes it back, never as a gain
					double g = (sp.x - k.last.x) * k.ux + (sp.z - k.last.z) * k.uz, u = sp.y - k.last.y;
					k.got[k.seg] += teleported ? Math.min(0, g) : g;
					k.up[k.seg] += teleported ? Math.min(0, u) : u;
				}
			}
			k.last = sp;
			if (k.resetHome && phase >= 0 && phase < MIXES.length && off == 2 && k.home != null && sp.distanceToSqr(k.home) > 1.0E-6) {
				bb.player.connection.teleport(new net.minecraft.world.entity.PositionMoveRotation(k.home, Vec3.ZERO, bb.player.getYRot(), bb.player.getXRot()), java.util.Set.of());
				k.last = bb.player.position();
			}
			if (t % 10 == 0 && t <= 300) k.trace.append(String.format(Locale.ROOT, "%d:%.1f ", t, sp.y - k.home.y));
			if (phase >= 0 && off == PAUSE) {
				if (k.seg >= 0 && k.seg < MIXES.length) k.done[k.seg] = true;
				k.seg = phase;
				if (phase < MIXES.length) {
					SimPlayer s = bb.body.p;
					double dx = k.home.x - s.getX(), dz = k.home.z - s.getZ();
					float toward = dx * dx + dz * dz < 4 ? rnd.nextFloat() * 360 : (float) (Mth.atan2(dz, dx) * Mth.RAD_TO_DEG) - 90.0F;
					bb.yaw = Mth.wrapDegrees(toward - MIXES[phase].rel());
					k.ux = -Mth.sin(toward * Mth.DEG_TO_RAD);
					k.uz = Mth.cos(toward * Mth.DEG_TO_RAD);
				}
			}
			if (phase < 0) {
				bb.stop();
				prefix.tick(bb, t);
				return;
			}
			if (phase >= MIXES.length || off < PAUSE) {
				bb.stop();
				return;
			}
			Mix m = MIXES[phase];
			bb.press(m.f(), m.b(), m.l(), m.r(), m.jump() && (!tapJump || t % 4 < 2), m.shift(), m.sprint());
			bb.yaw += m.turn();
		};
		return k;
	}

	/** Where the two lanes are: cheater on the left, legit twin on the right. */
	static final int LEFT = -9, RIGHT = 9;

	/**
	 * A cheater and its legit twin on the same ground (terrain is built around each lane's middle x), same lag, same
	 * keys. margin: how much farther the cheater may get in one key mix before it counts as getting away with it.
	 */
	record Twins(Bot c, Bot l, Track kc, Track kl) {
	}

	/** The two bots on the same ground (terrain is built around each lane's middle x), same lag, same keys. */
	static Twins pair(Run r, String expect, double y, boolean tapJump, IntConsumer terrain, Bot.Script prefix, Consumer<Bot> cheat) {
		terrain.accept(LEFT);
		terrain.accept(RIGHT);
		Bot c = r.bot("c", LEFT + 0.5, y, 0.5, 0, 60, 15);
		Bot l = r.bot("l", RIGHT + 0.5, y, 0.5, 0, 60, 15);
		c.expect = expect;
		Track kc = keyMix(c, r.index * 31L, tapJump, prefix), kl = keyMix(l, r.index * 31L, tapJump, prefix);
		cheat.accept(c);
		return new Twins(c, l, kc, kl);
	}

	/**
	 * A cheater and its legit twin. margin: how much farther the cheater may get sideways in one key mix (NaN: not
	 * checked, for ground where their paths split up); riseMargin: same for going up (NaN: only the highest point).
	 */
	static Bot twins(Run r, String expect, double y, double margin, double riseMargin, boolean tapJump, IntConsumer terrain, Bot.Script prefix, Consumer<Bot> cheat) {
		Twins t = pair(r, expect, y, tapJump, terrain, prefix, cheat);
		r.check(() -> compare(t.c(), t.kc(), t.kl(), margin, riseMargin));
		return t.c();
	}

	static Bot twins(Run r, String expect, Consumer<Bot> cheat) {
		return twins(r, expect, 0, 0.35, Double.NaN, false, x -> {
		}, (b, t) -> {
		}, cheat);
	}

	static String compare(Bot c, Track kc, Track kl, double margin, double riseMargin) {
		StringBuilder sb = new StringBuilder();
		int both = 0;
		for (int i = 0; i < MIXES.length; i++) {
			if (!kc.done[i] || !kl.done[i]) continue;
			both++;
			if (!Double.isNaN(margin) && kc.got[i] > Math.max(kl.got[i], 0) + margin) sb.append(String.format(Locale.ROOT, "%s %.2f blocks vs legit %.2f; ", MIXES[i].name(), kc.got[i], kl.got[i]));
			if (!Double.isNaN(riseMargin) && kc.up[i] > Math.max(kl.up[i], 0) + riseMargin + (MIXES[i].jump() ? 1.3 : 0))
				sb.append(String.format(Locale.ROOT, "%s rose %.2f vs legit %.2f; ", MIXES[i].name(), kc.up[i], kl.up[i]));
		}
		if (both < MIXES.length / 2) return c.name + " only finished " + both + " key mixes";
		if (kc.top > kl.top + 0.15) sb.append(String.format(Locale.ROOT, "got %.2f up vs legit %.2f; ", kc.top, kl.top));
		if (kc.airTicks > kl.airTicks + 20) sb.append(String.format(Locale.ROOT, "%d ticks high in the air vs legit %d; ", kc.airTicks, kl.airTicks));
		StringBuilder all = new StringBuilder();
		for (int i = 0; i < MIXES.length; i++) all.append(String.format(Locale.ROOT, "%s %.2f/%.2f ", MIXES[i].name(), kc.got[i], kl.got[i]));
		c.notes.add("mixes (cheater/legit): " + all);
		if (!sb.isEmpty()) sb.append("\n          heights cheater: ").append(kc.trace).append("\n          heights legit:   ").append(kl.trace);
		return sb.isEmpty() ? null : c.name + " got ahead of its legit twin: " + sb;
	}

	// ------------------------------------------------------------ terrain

	/** A 4 deep pool of this fluid with a stone rim, its top at y 4. */
	static IntConsumer pool(Run r, BlockState fluid) {
		return x -> {
			r.fill(x - 7, 0, -7, x + 7, 3, 7, Blocks.STONE);
			r.fill(x - 6, 0, -6, x + 6, 3, 6, fluid);
		};
	}

	/** Single blocks scattered on the ground, about one in five. */
	static IntConsumer bumps(Run r) {
		return x -> {
			for (int dx = -7; dx <= 7; dx++)
				for (int dz = -7; dz <= 7; dz++) if ((dx != 0 || dz != 0) && Math.floorMod(dx * 7 + dz * 13, 5) == 0) r.set(x + dx, 0, dz, Blocks.STONE);
		};
	}

	/** A stepped hill: 2 high in the middle 3x3, 1 high around it out to 3, so walking out drops off edges. */
	static IntConsumer terraces(Run r) {
		return x -> {
			r.fill(x - 3, 0, -3, x + 3, 0, 3, Blocks.STONE);
			r.fill(x - 1, 1, -1, x + 1, 1, 1, Blocks.STONE);
		};
	}

	/** A walled room 5x5 inside (every key mix from the middle gets to a wall), walls 12 high, ladders on the inside if asked. */
	static IntConsumer room(Run r, boolean ladders) {
		return x -> {
			for (int dx = -3; dx <= 3; dx++)
				for (int dz = -3; dz <= 3; dz++) if (Math.abs(dx) == 3 || Math.abs(dz) == 3) r.fill(x + dx, 0, dz, x + dx, 11, dz, Blocks.STONE);
			if (!ladders) return;
			for (int i = -2; i <= 2; i++) {
				r.fill(x - 2, 0, i, x - 2, 10, i, Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.EAST));
				r.fill(x + 2, 0, i, x + 2, 10, i, Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.WEST));
				r.fill(x + i, 0, -2, x + i, 10, -2, Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.SOUTH));
				r.fill(x + i, 0, 2, x + i, 10, 2, Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.NORTH));
			}
		};
	}

	/** The ground (the layer you stand on) made of this block. */
	static IntConsumer floor(Run r, BlockState b) {
		return x -> r.fill(x - 8, -1, -8, x + 8, -1, 8, b);
	}

	/** This block filling the space you walk through, 2 high. */
	static IntConsumer field(Run r, BlockState b) {
		return x -> r.fill(x - 7, 0, -7, x + 7, 1, 7, b);
	}

	// ------------------------------------------------------------ Meteor's own helpers

	static boolean moving(Input in) {
		return in.forward() != in.backward() || in.left() != in.right();
	}

	/** Speed.stopSpeed with default settings. */
	static boolean stopSpeed(SimPlayer s, Input in) {
		return s.isFallFlying() || s.onClimbable() || s.isPassenger() || in.shift() || s.isInWater() || s.isInLava();
	}

	/** PlayerUtils.getHorizontalVelocity */
	static Vec3 horizontalVelocity(SimPlayer s, Input in, double bps) {
		Vec3 fw = Vec3.directionFromRotation(0, s.getYRot()), rt = Vec3.directionFromRotation(0, s.getYRot() + 90);
		double x = 0, z = 0;
		boolean a = false, b = false;
		if (in.forward()) {
			x += fw.x / 20 * bps;
			z += fw.z / 20 * bps;
			a = true;
		}
		if (in.backward()) {
			x -= fw.x / 20 * bps;
			z -= fw.z / 20 * bps;
			a = true;
		}
		if (in.right()) {
			x += rt.x / 20 * bps;
			z += rt.z / 20 * bps;
			b = true;
		}
		if (in.left()) {
			x -= rt.x / 20 * bps;
			z -= rt.z / 20 * bps;
			b = true;
		}
		if (a && b) {
			x *= 1 / Math.sqrt(2);
			z *= 1 / Math.sqrt(2);
		}
		return new Vec3(x, 0, z);
	}

	/** Strafe.transformStrafe */
	static Vec3 transformStrafe(SimPlayer s, Input in, double speed) {
		float forward = in.forward() == in.backward() ? 0 : in.forward() ? 1 : -1;
		float side = in.left() == in.right() ? 0 : in.left() ? 1 : -1;
		if (forward == 0 && side == 0) return Vec3.ZERO;
		float yaw = s.getYRot();
		float strafe = 90 * side;
		if (forward != 0) strafe *= forward * 0.5F;
		yaw -= strafe;
		if (forward < 0) yaw -= 180;
		double rad = Math.toRadians(yaw);
		return new Vec3(-Math.sin(rad) * speed, 0, Math.cos(rad) * speed);
	}

	static double defaultSpeed(SimPlayer s) {
		double d = 0.2873;
		if (s.hasEffect(dev.wardenworks.anticheat.platform.Fx.SPEED)) d *= 1.0 + 0.2 * (s.getEffect(dev.wardenworks.anticheat.platform.Fx.SPEED).getAmplifier() + 1);
		if (s.hasEffect(dev.wardenworks.anticheat.platform.Fx.SLOWNESS)) d /= 1.0 + 0.2 * (s.getEffect(dev.wardenworks.anticheat.platform.Fx.SLOWNESS).getAmplifier() + 1);
		return d;
	}

	static SimPlayer.Hacks hacks(Bot b) {
		if (b.body.p.hacks == null) b.body.p.hacks = new SimPlayer.Hacks();
		return b.body.p.hacks;
	}

	/** Flight's packet anti-kick: every 20 ticks in the air, one position packet 0.0313 under the last one sent. */
	static void antiKick(Bot b) {
		int[] delay = {20};
		double[] last = {Double.MAX_VALUE};
		b.cheats.sentPos = p -> {
			double y = p.y;
			boolean air = !b.body.p.onGround();
			if (--delay[0] <= 0) {
				delay[0] = 20;
				if (last[0] != Double.MAX_VALUE && air && (y >= last[0] || last[0] - y < 0.0313)) {
					double out = last[0] - 0.0313;
					last[0] = y;
					return new Vec3(p.x, out, p.z);
				}
			}
			last[0] = y;
			return p;
		};
	}

	// ------------------------------------------------------------ the tests

	static void add(List<Scenario> l) {
		// two legit bots: the measuring itself must see them as equal
		l.add(new Scenario("m_legit_twins", LENGTH, r -> {
			Bot c = twins(r, null, x -> {
			});
			c.expect = null;
		}));
		// Speed, vanilla mode: 5.6 blocks a second in whatever way the keys point, on the ground and in the air
		l.add(new Scenario("m_speed", LENGTH, r -> twins(r, "Speed|Fly|Air Stop|Omni Sprint", c -> hacks(c).move = (s, d) -> {
			if (stopSpeed(s, c.keys)) return d;
			Vec3 v = horizontalVelocity(s, c.keys, 5.6);
			double x = v.x, z = v.z;
			if (s.hasEffect(dev.wardenworks.anticheat.platform.Fx.SPEED)) {
				double k = (s.getEffect(dev.wardenworks.anticheat.platform.Fx.SPEED).getAmplifier() + 1) * 0.205;
				x += x * k;
				z += z * k;
			}
			return new Vec3(x, d.y, z);
		})));
		// Speed, strafe mode (NCP bhop): hops 0.401 and moves at 1.6 times the base speed, slowing back down
		l.add(new Scenario("m_strafe", LENGTH, r -> twins(r, "Speed|Fly|High Jump|Air Stop|Omni Sprint", c -> {
			int[] stage = {0}, tp = {0};
			double[] dist = {0}, speed = {0.2873};
			c.cheats.beforeTick = bb -> {
				SimPlayer s = bb.body.p;
				if (bb.teleports != tp[0]) {
					tp[0] = bb.teleports;
					stage[0] = 0;
					dist[0] = 0;
					speed[0] = 0.2873;
				}
				if (stopSpeed(s, bb.keys)) return;
				dist[0] = Math.sqrt(Mth.square(s.getX() - s.xo) + Mth.square(s.getZ() - s.zo));
			};
			hacks(c).move = (s, d) -> {
				Input in = c.keys;
				if (stopSpeed(s, in)) return d;
				double def = defaultSpeed(s), y = d.y;
				switch (stage[0]) {
					case 0 -> {
						if (moving(in)) {
							stage[0] = 1;
							speed[0] = 1.18F * def - 0.01;
						}
					}
					case 1 -> {
						if (moving(in) && s.onGround()) {
							y = 0.40123128;
							if (s.hasEffect(dev.wardenworks.anticheat.platform.Fx.JUMP_BOOST)) y += (s.getEffect(dev.wardenworks.anticheat.platform.Fx.JUMP_BOOST).getAmplifier() + 1) * 0.1F;
							speed[0] *= 1.6;
							stage[0] = 2;
						}
					}
					case 2 -> {
						speed[0] = dist[0] - 0.76 * (dist[0] - def);
						stage[0] = 3;
					}
					default -> {
						if (!s.level().noCollision(s.getBoundingBox().move(0.0, s.getDeltaMovement().y, 0.0)) || s.verticalCollision) stage[0] = 0;
						speed[0] = dist[0] - dist[0] / 159.0;
					}
				}
				speed[0] = Math.max(speed[0], def);
				Vec3 ch = transformStrafe(s, in, speed[0]);
				return new Vec3(ch.x, y, ch.z);
			};
		})));
		// High Jump at 1.5 times (the default of 1 changes nothing)
		l.add(new Scenario("m_highjump", LENGTH, r -> twins(r, "High Jump|Fly", c -> c.cheats.beforeTick = bb -> bb.body.p.getAttribute(Attributes.JUMP_STRENGTH).setBaseValue(0.42 * 1.5))));
		// Step: walks up 1.25 blocks
		l.add(new Scenario("m_step", LENGTH, r -> twins(r, "Step|Fly|High Jump|Spider", 0, Double.NaN, 0.6, false, bumps(r), (b, t) -> {
		}, c -> c.cheats.beforeTick = bb -> bb.body.p.getAttribute(Attributes.STEP_HEIGHT).setBaseValue(1.25))));
		// Spider: 0.2 up a tick against any wall
		l.add(new Scenario("m_spider", LENGTH, r -> twins(r, "Spider|Fly", 0, Double.NaN, 0.6, false, room(r, false), (b, t) -> {
		}, c -> c.cheats.afterTick = bb -> {
			SimPlayer s = bb.body.p;
			if (s.horizontalCollision && s.getDeltaMovement().y < 0.2) s.setDeltaMovement(s.getDeltaMovement().x, 0.2, s.getDeltaMovement().z);
		})));
		// Fast Climb: 0.2872 up a tick on ladders
		l.add(new Scenario("m_fastclimb", LENGTH, r -> twins(r, "Fast Climb|Fly|Spider", 0, Double.NaN, 0.6, false, room(r, true), (b, t) -> {
		}, c -> c.cheats.afterTick = bb -> {
			SimPlayer s = bb.body.p;
			if ((s.horizontalCollision || bb.keys.jump()) && s.onClimbable()) s.setDeltaMovement(s.getDeltaMovement().x, 0.2872, s.getDeltaMovement().z);
		})));
		// Jesus, only the float part of solid mode: in water it floats up at 0.11 (on Paper the test can't make water solid)
		l.add(new Scenario("m_jesus_float", LENGTH, r -> twins(r, "Jesus|Fly|Speed|Movement|Fast Swim", 4, 0.35, Double.NaN, false, pool(r, Blocks.WATER.defaultBlockState()), (b, t) -> {
		}, c -> {
			int[] ascending = {10};
			java.util.function.Predicate<SimPlayer> solid = s -> !s.getAbilities().flying && !s.isOnFire() && !c.keys.shift() && s.fallDistance <= 4;
			c.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.isVisuallySwimming()) return;
				if (s.isInWater() && !solid.test(s)) return;
				if (s.isInWater()) {
					s.setDeltaMovement(s.getDeltaMovement().x, 0.11, s.getDeltaMovement().z);
					ascending[0] = 0;
					return;
				}
				BlockState below = s.level().getBlockState(s.blockPosition().below());
				if (ascending[0] == 0) s.setDeltaMovement(s.getDeltaMovement().x, 0.11, s.getDeltaMovement().z);
				else if (ascending[0] == 1 && (below.is(Blocks.WATER) || below.getFluidState().is(Fluids.WATER)))
					s.setDeltaMovement(s.getDeltaMovement().x, 0, s.getDeltaMovement().z);
				ascending[0]++;
			};
		})));
		// Jesus, solid mode: water under you is a full block, in water you float up at 0.11
		l.add(new Scenario("m_jesus", LENGTH, r -> twins(r, "Jesus|Fly|Speed|Movement|Fast Swim", 4, 0.35, Double.NaN, false, pool(r, Blocks.WATER.defaultBlockState()), (b, t) -> {
		}, c -> {
			int[] ascending = {10};
			java.util.function.Predicate<SimPlayer> solid = s -> !s.getAbilities().flying && !s.isOnFire() && !c.keys.shift() && s.fallDistance <= 4;
			c.cheats.beforeTick = bb -> hacks(bb).walkOnFluid = solid.test(bb.body.p);
			hacks(c).block = (pos, st) -> {
				SimPlayer s = c.body.p;
				if (!st.getFluidState().isEmpty() && st.getFluidState().is(net.minecraft.tags.FluidTags.WATER) && !s.isInWater() && solid.test(s) && pos.getY() <= s.getY() - 1)
					return Blocks.STONE.defaultBlockState();
				return st;
			};
			c.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.isVisuallySwimming()) return;
				if (s.isInWater() && !solid.test(s)) return;
				if (s.isInWater()) {
					s.setDeltaMovement(s.getDeltaMovement().x, 0.11, s.getDeltaMovement().z);
					ascending[0] = 0;
					return;
				}
				BlockState below = s.level().getBlockState(s.blockPosition().below());
				if (ascending[0] == 0) s.setDeltaMovement(s.getDeltaMovement().x, 0.11, s.getDeltaMovement().z);
				else if (ascending[0] == 1 && (below.is(Blocks.WATER) || below.getFluidState().is(Fluids.WATER)))
					s.setDeltaMovement(s.getDeltaMovement().x, 0, s.getDeltaMovement().z);
				ascending[0]++;
			};
		})));
		// Long Jump, vanilla mode: 0.29 on the ground, then 1.261 blocks in the first tick of a jump
		l.add(new Scenario("m_longjump", LENGTH, r -> twins(r, "Speed|Fly|High Jump|Long Jump", c -> hacks(c).move = (s, d) -> {
			Input in = c.keys;
			if (!moving(in) || !in.jump()) return d;
			double dir = s.getYRot() + (s.zza < 0 ? 180 : 0);
			if (s.xxa > 0) dir += -90F * (s.zza < 0 ? -0.5F : s.zza > 0 ? 0.5F : 1F);
			else if (s.xxa < 0) dir += 90F * (s.zza < 0 ? -0.5F : s.zza > 0 ? 0.5F : 1F);
			double xd = Math.cos(Math.toRadians(dir + 90)), zd = Math.sin(Math.toRadians(dir + 90));
			double x = d.x, z = d.z;
			if (!s.level().noCollision(s.getBoundingBox().move(0.0, s.getDeltaMovement().y, 0.0)) || s.verticalCollision) {
				x = xd * 0.29F;
				z = zd * 0.29F;
			}
			if (d.y == .33319999363422365) {
				x = xd * 1.261;
				z = zd * 1.261;
			}
			return new Vec3(x, d.y, z);
		})));
		// Flight, abilities mode: creative flying at 0.1 (twice creative) without telling the server, packet anti-kick
		l.add(new Scenario("m_flight", LENGTH, r -> twins(r, "Fly|BadPackets|Speed", c -> {
			c.cheats.afterTick = bb -> {
				Abilities ab = bb.body.p.getAbilities();
				ab.setFlyingSpeed(0.1F);
				ab.flying = true;
				ab.mayfly = true;
			};
			antiKick(c);
		})));
		// Flight, velocity mode: stands still in the air, 0.5 up or down a tick, 1 block a tick sideways in the air
		l.add(new Scenario("m_flight_vel", LENGTH, r -> twins(r, "Fly|Speed|Hover", c -> {
			hacks(c).flyingSpeed = 1.0F;
			c.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				s.getAbilities().flying = false;
				double y = 0;
				if (bb.keys.jump()) y += 0.5;
				if (bb.keys.shift()) y -= 0.5;
				s.setDeltaMovement(0, y, 0);
			};
			antiKick(c);
		})));
		// Elytra Fly, vanilla mode: 1 block a tick where the keys point, falls at 1% speed, jump/sneak 0.5 up/down
		l.add(new Scenario("m_elytrafly", LENGTH, r -> {
			// a glider can't be compared key mix by key mix (it goes where it faces); it must not get farther or stay up longer
			Twins tw = pair(r, "Elytra Fly|Fly|Speed|Glide|Hover", 30, false, x -> r.fill(x, 0, 0, x, 29, 0, Blocks.STONE), (b, t) -> {
				// glides from the first tick off the tower, like a player who opens the elytra right away
				SimPlayer s = b.body.p;
				b.press(t >= 2 && t < 12, false, false, false, !s.onGround() && !s.isFallFlying() && t % 2 == 0, false, false);
			}, cc -> hacks(cc).move = (s, d) -> {
				if (!s.isFallFlying()) return d;
				Input in = cc.keys;
				Vec3 fw = Vec3.directionFromRotation(0, s.getYRot()).scale(0.1), rt = Vec3.directionFromRotation(0, s.getYRot() + 90).scale(0.1);
				double vx = 0, vz = 0, vy = d.y;
				if (vy < 0) vy *= 0.01;
				else if (vy > 0) vy = 0;
				boolean a = false, b = false;
				if (in.forward()) {
					vx += fw.x * 10;
					vz += fw.z * 10;
					a = true;
				} else if (in.backward()) {
					vx -= fw.x * 10;
					vz -= fw.z * 10;
					a = true;
				}
				if (in.right()) {
					vx += rt.x * 10;
					vz += rt.z * 10;
					b = true;
				} else if (in.left()) {
					vx -= rt.x * 10;
					vz -= rt.z * 10;
					b = true;
				}
				if (a && b) {
					vx *= 1 / Math.sqrt(2);
					vz *= 1 / Math.sqrt(2);
				}
				if (in.jump()) vy += 0.5;
				else if (in.shift()) vy -= 0.5;
				return new Vec3(vx, vy, vz);
			});
			r.check(() -> {
				StringBuilder sb = new StringBuilder();
				// it's put back onto a real glide's path each time, and a real glide from up here gets 198 blocks away. The
				// legit twin sometimes lands early (the server stands still for a moment when a full test starts).
				if (tw.c().farthest > Math.max(200, tw.l().farthest + 3))
					sb.append(String.format(Locale.ROOT, "got %.1f blocks away vs legit %.1f; ", tw.c().farthest, tw.l().farthest));
				if (tw.kc().airTicks > tw.kl().airTicks + 20) sb.append(String.format(Locale.ROOT, "%d ticks high in the air vs legit %d; ", tw.kc().airTicks, tw.kl().airTicks));
				return sb.isEmpty() ? null : tw.c().name + " got ahead of its legit twin: " + sb;
			});
			// one long glide down, never put back on the tower
			tw.kc().resetHome = false;
			tw.kl().resetHome = false;
			for (Bot b : r.bots) {
				b.player.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.ELYTRA));
				b.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.RESISTANCE, 20 * 60, 4));
			}
		}));
		// No Fall, packet mode: says it's on the ground whenever it falls faster than 0.5 a tick
		l.add(new Scenario("m_nofall", 140, r -> {
			r.fill(-1, 0, -1, 1, 19, 1, Blocks.STONE);
			Bot b = r.bot("", 0.5, 20, 0.5, 0, 60, 15);
			b.expect = "No Fall|Ground";
			b.script = (bb, t) -> bb.press(t > 10 && t < 40, false, false, false, false, false, false);
			b.cheats.groundSpoof = bb -> !bb.body.p.isFallFlying() && bb.body.p.getDeltaMovement().y <= -0.5;
			r.check(() -> b.player.getHealth() >= b.player.getMaxHealth() && !b.dead ? "fell 20 blocks and took no damage" : null);
		}));
		// No Fall, no-ground mode: never says it's on the ground, so the server never counts the landing
		l.add(new Scenario("m_noground", 140, r -> {
			r.fill(-1, 0, -1, 1, 19, 1, Blocks.STONE);
			Bot b = r.bot("", 0.5, 20, 0.5, 0, 60, 15);
			b.expect = "No Fall|Ground";
			b.script = (bb, t) -> bb.press(t > 10 && t < 40, false, false, false, false, false, false);
			b.cheats.airSpoof = bb -> true;
			r.check(() -> b.player.getHealth() >= b.player.getMaxHealth() && !b.dead ? "fell 20 blocks and took no damage" : null);
		}));
		// Anti Hunger: never sends the sprint start, says it's off the ground while walking (no jump hunger)
		l.add(new Scenario("m_antihunger", LENGTH, r -> twins(r, "Anti Hunger|Ground|Speed", c -> {
			c.cheats.hideSprint = true;
			boolean[] was = {true};
			c.cheats.airSpoof = bb -> {
				SimPlayer s = bb.body.p;
				boolean g = s.onGround(), landed = g && !was[0];
				was[0] = g;
				return g && !landed && s.fallDistance <= 0 && !s.isPassenger() && !s.isInWater() && !s.isUnderWater();
			};
		})));
		// No Slow for blocks: cobweb, soul sand, honey, slime, berry bushes
		l.add(new Scenario("m_noslow_web", LENGTH, r -> twins(r, "No Slow|Speed|Fly", 0, 0.35, Double.NaN, false, field(r, Blocks.COBWEB.defaultBlockState()), (b, t) -> {
		}, c -> hacks(c).noWeb = true)));
		l.add(new Scenario("m_noslow_soulsand", LENGTH, r -> twins(r, "No Slow|Speed", 0, 0.35, Double.NaN, false, floor(r, Blocks.SOUL_SAND.defaultBlockState()), (b, t) -> {
		}, c -> hacks(c).noBlockSpeed = true)));
		l.add(new Scenario("m_noslow_honey", LENGTH, r -> twins(r, "No Slow|Speed", 0, 0.35, Double.NaN, false, floor(r, Blocks.HONEY_BLOCK.defaultBlockState()), (b, t) -> {
		}, c -> hacks(c).noBlockSpeed = true)));
		l.add(new Scenario("m_noslow_slime", LENGTH, r -> twins(r, "No Slow|Speed", 0, 0.35, Double.NaN, false, floor(r, Blocks.SLIME_BLOCK.defaultBlockState()), (b, t) -> {
		}, c -> hacks(c).noSlime = true)));
		l.add(new Scenario("m_noslow_berry", LENGTH, r -> twins(r, "No Slow|Speed|Fly", 0, 0.35, Double.NaN, false, x -> r.fill(x - 7, 0, -7, x + 7, 0, 7, Blocks.SWEET_BERRY_BUSH), (b, t) -> {
		}, c -> hacks(c).noBerry = true)));
		// Slippy: every block as slippery as friction 1 (the default)
		// m_slippy needs a mixin on block friction, which a plugin can't have: the Fabric self test covers it
		// Sneak, packet mode: tells the server it sneaks, walks at full speed
		l.add(new Scenario("m_sneak", LENGTH, r -> twins(r, "No Slow|Speed", c -> c.cheats.sentInput = in -> new Input(in.forward(), in.backward(), in.left(), in.right(), in.jump(), true, in.sprint()))));
		// Sprint, rage mode: sprints whichever way it moves
		l.add(new Scenario("m_sprint", LENGTH, r -> {
			twins(r, "Omni Sprint|Sprint|Speed", c -> c.cheats.omniSprint = true);
			// both hold sprint all the time: sprinting forward is legit, only the other ways count
			for (Bot b : r.bots) {
				Bot.Script inner = b.script;
				b.script = (bb, t) -> {
					inner.tick(bb, t);
					Input k = bb.keys;
					if (moving(k)) bb.press(k.forward(), k.backward(), k.left(), k.right(), k.jump(), k.shift(), true);
				};
			}
		}));
		// Air Jump: each jump press in the air jumps again
		l.add(new Scenario("m_airjump", LENGTH, r -> twins(r, "Air Jump|Fly|High Jump", 0, 0.35, Double.NaN, true, x -> {
		}, (b, t) -> {
		}, c -> c.cheats.beforeTick = bb -> {
			SimPlayer s = bb.body.p;
			if (bb.keys.jump() && !bb.prevKeys.jump() && !s.onGround()) s.jumpFromGround();
		})));
		// Reverse Step: on the ground and moving, falls at 3 a tick (drops of up to 3 blocks in one tick)
		l.add(new Scenario("m_reversestep", LENGTH, r -> {
			Twins tw = pair(r, "Reverse Step|Fast Fall|Fly|Movement|Speed", 2, false, terraces(r), (b, t) -> {
			}, c -> c.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.zza == 0 && s.xxa == 0) return;
				if (!s.onGround() || s.isUnderWater() || s.isInLava() || bb.keys.jump() || s.noPhysics) return;
				if (!s.level().noCollision(s.getBoundingBox().move(0.0, -3.01, 0.0))) s.setDeltaMovement(s.getDeltaMovement().x, -3, s.getDeltaMovement().z);
			});
			r.check(() -> compare(tw.c(), tw.kc(), tw.kl(), 0.35, Double.NaN));
		}));
		// Criticals, packet mode: 0.0625 up and back down right before each hit, so the hit counts as falling
		l.add(new Scenario("m_criticals", 200, r -> {
			var m = r.target(net.minecraft.world.entity.EntityType.COW, 0.5, 0, 2.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Criticals|BadPackets";
			b.script = (bb, t) -> {
				bb.stop();
				bb.lookAt(m.getBoundingBox().getCenter());
				if (t > 20 && t % 15 == 0 && bb.body.p.onGround()) {
					Vec3 p = bb.body.p.position();
					bb.send(new ServerboundMovePlayerPacket.Pos(p.x, p.y + 0.0625, p.z, false, false));
					bb.send(new ServerboundMovePlayerPacket.Pos(p.x, p.y, p.z, false, false));
					bb.attack(m);
				}
			};
			r.check(() -> {
				float lost = 1000 - m.getHealth();
				return lost > b.attacksSent * 1.0F + 0.01F ? String.format(Locale.ROOT, "landed critical hits: %.1f damage from %d hits", lost, b.attacksSent) : null;
			});
		}));
		// Kill Aura (default: players, 4.5 range, rotates in the move packet, hits after it when the sword is charged)
		for (double dist : new double[] {2.5, 4.0}) {
			l.add(new Scenario("m_killaura_" + (dist < 3 ? "close" : "far"), 260, r -> {
				Bot v = r.bot("v", 0.5, 0, 0.5 + dist, 180, 60, 15);
				v.script = (bb, t) -> bb.press(false, false, t % 40 < 20, t % 40 >= 20, false, false, false);
				Bot b = r.bot("a", 0.5, 0, 0.5, 0, 60, 15);
				b.expect = "Kill Aura|Reach|Aim";
				b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.DIAMOND_SWORD));
				// strafes like in a fight, so it moves every tick (standing dead still, a hit aimed in range looks legit).
				// Meteor's rotations with its default "silent" movement correction: the move follows the aura's yaw.
				b.script = (bb, t) -> {
					if (dist < 3) bb.press(false, false, t % 30 < 15, t % 30 >= 15, false, false, false);
					else bb.stop();
					Vec3 at = bb.seenAt(v.player);
					if (at != null) bb.lookAt(at.add(0, 0.9, 0));
				};
				b.cheats.afterMove = bb -> {
					Vec3 at = bb.seenAt(v.player);
					if (bb.ticks > 20 && at != null && at.distanceTo(bb.body.p.position()) <= 4.5 && bb.ticksSinceAttack() >= 13) bb.attack(v.player);
				};
				r.check(() -> v.player.getHealth() < v.player.getMaxHealth() ? String.format(Locale.ROOT, "hits landed: the target lost %.1f health", v.player.getMaxHealth() - v.player.getHealth()) : null);
			}));
		}
		// Burrow: four fake moves up to 1.15, places obsidian where it stands, then a fake move 12 up to rubberband back
		l.add(new Scenario("m_burrow", 160, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Fly|BadPackets|Burrow|Movement";
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.OBSIDIAN, 16));
			b.script = (bb, t) -> {
				bb.stop();
				if (t == 40) {
					Vec3 p = bb.body.p.position();
					for (double up : new double[] {0.4, 0.75, 1.01, 1.15}) bb.send(new ServerboundMovePlayerPacket.Pos(p.x, p.y + up, p.z, false, false));
					net.minecraft.core.BlockPos at = bb.body.p.blockPosition();
					bb.send(new net.minecraft.network.protocol.game.ServerboundUseItemOnPacket(net.minecraft.world.InteractionHand.MAIN_HAND,
							new net.minecraft.world.phys.BlockHitResult(Vec3.atCenterOf(at), Direction.UP, at, false), 1000));
					bb.send(new ServerboundMovePlayerPacket.Pos(p.x, p.y + 12, p.z, false, false));
				}
			};
			r.check(() -> r.level.getBlockState(r.at(0, 0, 0)).is(Blocks.OBSIDIAN) && b.player.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(r.at(0, 0, 0)))
					? "burrowed: obsidian got placed inside it" : null);
		}));
	}
}
