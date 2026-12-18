package dev.wardenworks.anticheat.selftest;

import dev.wardenworks.anticheat.sim.SimPlayer;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
//#if MC >= 1.21.11
import net.minecraft.world.entity.animal.cow.Cow;
//#else
import net.minecraft.world.entity.animal.Cow;
//#endif
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Wurst and LiquidBounce modules that work differently from Meteor's, copied from their source (default settings
 * unless a test says otherwise). Same rules as {@link Meteor}: the cheater must get caught and must not get ahead of
 * a legit twin doing the same thing.
 */
final class Others {
	//#if MC >= 1.21.11
	private static final Class<net.minecraft.world.entity.projectile.arrow.AbstractArrow> ARROW = net.minecraft.world.entity.projectile.arrow.AbstractArrow.class;
	//#else
	private static final Class<net.minecraft.world.entity.projectile.AbstractArrow> ARROW = net.minecraft.world.entity.projectile.AbstractArrow.class;
	//#endif

	private Others() {
	}

	/** Cows standing around where the bots walk, so they bump into them a lot. */
	static IntConsumer herd(Run r) {
		double[][] at = {{1.6, 1.6}, {-1.6, 1.6}, {1.6, -1.6}, {-1.6, -1.6}, {3, 0}, {-3, 0}, {0, 3}, {0, -3}, {3.2, 3.2}, {-3.2, 3.2}, {3.2, -3.2}, {-3.2, -3.2}};
		return x -> {
			for (double[] a : at) r.dummy(EntityType.COW, x + 0.5 + a[0], 0, 0.5 + a[1]);
		};
	}

	/**
	 * LiquidBounce Speed, Grim-2.3.73 ("GrimCollide"): while moving, every living thing within half a block adds
	 * this much speed the way it faces, each tick. Made for anti-cheats that let pushing go.
	 */
	static Consumer<Bot> grimCollide(Run r, double boost) {
		return c -> c.cheats.beforeTick = bb -> {
			SimPlayer s = bb.body.p;
			if (!Meteor.moving(bb.keys)) return;
			AABB box = s.getBoundingBox().inflate(0.5);
			int n = r.level.getEntities(bb.player, box, e -> e instanceof LivingEntity && !(e instanceof ArmorStand) && box.intersects(e.getBoundingBox())).size();
			double yaw = Math.toRadians(s.getYRot());
			s.push(-Math.sin(yaw) * boost * n, 0, Math.cos(yaw) * boost * n);
		};
	}

	/** A cheater and a legit twin each hitting their own cow on the same schedule. Returns {cheater, legit}. */
	static Object[] hitters(Run r, String expect, net.minecraft.world.item.Item weapon) {
		Cow mc = r.target(EntityType.COW, -5.5, 0, 2.5), ml = r.target(EntityType.COW, 6.5, 0, 2.5);
		Bot c = r.bot("c", -5.5, 0, 0.5, 0, 60, 15), l = r.bot("l", 6.5, 0, 0.5, 0, 60, 15);
		c.expect = expect;
		for (Bot b : new Bot[] {c, l}) b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(weapon));
		return new Object[] {c, l, mc, ml};
	}

	static void add(List<Scenario> l) {
		// ---------------------------------------------------------------- LiquidBounce
		l.add(new Scenario("lb_grimcollide", Meteor.LENGTH, r -> Meteor.twins(r, "Speed", 0, 0.35, Double.NaN, false, herd(r), (b, t) -> {
		}, grimCollide(r, 0.08))));
		// the lowest setting that still helps much: under one push a tick
		l.add(new Scenario("lb_grimcollide_low", Meteor.LENGTH, r -> Meteor.twins(r, "Speed", 0, 0.35, Double.NaN, false, herd(r), (b, t) -> {
		}, grimCollide(r, 0.05))));
		// Fly, Grim-2.3.59: after jumping, says it's 1152 blocks away (in chunks the server hasn't got) every tick
		l.add(new Scenario("lb_fly_grim2359", Meteor.LENGTH, r -> Meteor.twins(r, "Fly|Speed|Movement|Teleport|Timer", 0, 0.35, 0.3, false, x -> {
		}, (b, t) -> {
		}, c -> {
			int[] air = {0};
			c.cheats.afterTick = bb -> air[0] = bb.body.p.onGround() ? 0 : air[0] + 1;
			c.cheats.sentPos = p -> air[0] >= 2 ? p.add(1152, 0, 1152) : p;
		})));

		// ---------------------------------------------------------------- Wurst
		// SpeedHack: on the ground and moving, 1.8 times the speed and 0.1 up, up to 0.66 a tick
		l.add(new Scenario("w_speedhack", Meteor.LENGTH, r -> Meteor.twins(r, "Speed|High Jump|Fly", c -> c.cheats.beforeTick = bb -> {
			SimPlayer s = bb.body.p;
			if (bb.keys.shift() || s.zza == 0 && s.xxa == 0) return;
			if (s.zza > 0 && !s.horizontalCollision) s.setSprinting(true);
			if (!s.onGround()) return;
			Vec3 v = s.getDeltaMovement();
			s.setDeltaMovement(v.x * 1.8, v.y + 0.1, v.z * 1.8);
			v = s.getDeltaMovement();
			double h = Math.sqrt(v.x * v.x + v.z * v.z);
			if (h > 0.66F) s.setDeltaMovement(v.x / h * 0.66F, v.y, v.z / h * 0.66F);
		})));
		// Step, legit mode: against a block up to 1 high, two in-between spots, then puts itself on top
		l.add(new Scenario("w_step_legit", Meteor.LENGTH, r -> Meteor.twins(r, "Step", 0, Double.NaN, 0.6, false, Meteor.bumps(r), (b, t) -> {
		}, c -> c.cheats.beforeTick = bb -> {
			SimPlayer s = bb.body.p;
			if (!s.horizontalCollision || !s.onGround() || s.onClimbable() || s.isInWater() || s.isInLava()) return;
			if (!Meteor.moving(bb.keys) || bb.keys.jump()) return;
			AABB box = s.getBoundingBox().move(0, 0.05, 0).inflate(0.05);
			if (!s.level().noCollision(s, box.move(0, 1, 0))) return;
			double top = Double.NEGATIVE_INFINITY;
			for (var shape : s.level().getBlockCollisions(s, box)) if (!shape.isEmpty()) top = Math.max(top, shape.bounds().maxY);
			double h = top - s.getY();
			if (h < 0 || h > 1) return;
			bb.send(new ServerboundMovePlayerPacket.Pos(s.getX(), s.getY() + 0.42 * h, s.getZ(), s.onGround(), s.horizontalCollision));
			bb.send(new ServerboundMovePlayerPacket.Pos(s.getX(), s.getY() + 0.753 * h, s.getZ(), s.onGround(), s.horizontalCollision));
			s.setPos(s.getX(), s.getY() + h, s.getZ());
		})));
		// Glide: falls at most 0.125 a tick
		l.add(new Scenario("w_glide", Meteor.LENGTH, r -> Meteor.twins(r, "Glide|Fly", 2, 0.35, 0.3, false, Meteor.terraces(r), (b, t) -> {
		}, c -> c.cheats.beforeTick = bb -> {
			SimPlayer s = bb.body.p;
			Vec3 v = s.getDeltaMovement();
			if (s.onGround() || s.isInWater() || s.isInLava() || s.onClimbable() || v.y >= 0) return;
			s.setDeltaMovement(v.x, Math.max(v.y, -0.125), v.z);
		})));
		// Jetpack: jumps every tick jump is held, in the air too
		l.add(new Scenario("w_jetpack", Meteor.LENGTH, r -> Meteor.twins(r, "Air Jump", c -> c.cheats.beforeTick = bb -> {
			if (bb.keys.jump()) bb.body.p.jumpFromGround();
		})));
		// Dolphin: 0.04 a tick up in water
		l.add(new Scenario("w_dolphin", Meteor.LENGTH, r -> Meteor.twins(r, "Jesus|Fly|Fast Swim|Dolphin|Speed|Movement", 4, 0.35, 0.3, false, Meteor.pool(r, Blocks.WATER.defaultBlockState()), (b, t) -> {
		}, c -> c.cheats.beforeTick = bb -> {
			SimPlayer s = bb.body.p;
			if (!s.isInWater() || bb.keys.shift()) return;
			s.setDeltaMovement(s.getDeltaMovement().add(0, 0.04, 0));
		})));
		// NoFall: an extra "on the ground" packet every tick once it has fallen over 3 blocks
		l.add(new Scenario("w_nofall", 140, r -> {
			r.fill(-1, 0, -1, 1, 19, 1, Blocks.STONE);
			Bot b = r.bot("", 0.5, 20, 0.5, 0, 60, 15);
			b.expect = "No Fall";
			b.script = (bb, t) -> {
				bb.press(t > 10 && t < 40, false, false, false, false, false, false);
				if (bb.body.p.fallDistance > 3) bb.send(new ServerboundMovePlayerPacket.StatusOnly(true, false));
			};
			r.check(() -> b.player.getHealth() >= b.player.getMaxHealth() && !b.dead ? "fell 20 blocks and took no damage" : null);
		}));
		// Criticals, packet mode: 0.0625 up (on the ground), down, 0.000011 up, down, then the hit
		l.add(new Scenario("w_criticals", 200, r -> {
			Object[] h = hitters(r, "Criticals", Items.STONE_SWORD);
			Bot c = (Bot) h[0], lg = (Bot) h[1];
			Cow mc = (Cow) h[2], ml = (Cow) h[3];
			for (Bot b : new Bot[] {c, lg}) {
				Cow m = b == c ? mc : ml;
				b.script = (bb, t) -> {
					bb.stop();
					bb.lookAt(m.getBoundingBox().getCenter());
					if (t <= 20 || t % 25 != 0 || !bb.body.p.onGround()) return;
					if (bb == c) {
						Vec3 p = bb.body.p.position();
						bb.send(new ServerboundMovePlayerPacket.Pos(p.x, p.y + 0.0625, p.z, true, false));
						bb.send(new ServerboundMovePlayerPacket.Pos(p.x, p.y, p.z, false, false));
						bb.send(new ServerboundMovePlayerPacket.Pos(p.x, p.y + 1.1e-5, p.z, false, false));
						bb.send(new ServerboundMovePlayerPacket.Pos(p.x, p.y, p.z, false, false));
					}
					bb.attack(m);
				};
			}
			r.check(() -> moreDamage(mc, ml, "critical hits"));
		}));
		// Criticals, mini jump: a 0.1 hop right as it hits. The hit gets there before the hop, so the server never sees
		// it in the air: no critical, nothing to catch. It just must not land more damage than the legit twin.
		l.add(new Scenario("w_criticals_mini", 200, r -> {
			Object[] h = hitters(r, "", Items.STONE_SWORD);
			Bot c = (Bot) h[0], lg = (Bot) h[1];
			Cow mc = (Cow) h[2], ml = (Cow) h[3];
			for (Bot b : new Bot[] {c, lg}) {
				Cow m = b == c ? mc : ml;
				b.script = (bb, t) -> {
					bb.stop();
					bb.lookAt(m.getBoundingBox().getCenter());
					if (t <= 20 || t % 25 != 0 || !bb.body.p.onGround()) return;
					if (bb == c) {
						SimPlayer s = bb.body.p;
						s.push(0, 0.1, 0);
						s.fallDistance = 0.1F;
						s.setOnGround(false);
					}
					bb.attack(m);
				};
			}
			r.check(() -> moreDamage(mc, ml, "critical hits"));
		}));
		// MaceDmg: 4 packets where it is, one sqrt(500) up, one back, then the hit: a smash attack from the ground
		l.add(new Scenario("w_macedmg", 220, r -> {
			Object[] h = hitters(r, "Mace Damage", Items.MACE);
			Bot c = (Bot) h[0], lg = (Bot) h[1];
			Cow mc = (Cow) h[2], ml = (Cow) h[3];
			for (Bot b : new Bot[] {c, lg}) {
				Cow m = b == c ? mc : ml;
				b.script = (bb, t) -> {
					bb.stop();
					bb.lookAt(m.getBoundingBox().getCenter());
					if (t <= 20 || t % 40 != 0) return;
					if (bb == c) {
						Vec3 p = bb.body.p.position();
						for (int i = 0; i < 4; i++) bb.send(new ServerboundMovePlayerPacket.Pos(p.x, p.y, p.z, false, false));
						bb.send(new ServerboundMovePlayerPacket.Pos(p.x, p.y + Math.sqrt(500), p.z, false, false));
						bb.send(new ServerboundMovePlayerPacket.Pos(p.x, p.y, p.z, false, false));
					}
					bb.attack(m);
				};
			}
			r.check(() -> moreDamage(mc, ml, "mace smashes"));
		}));
		// ArrowDmg: on letting go of the bow, sprint, 4 packets where it is, one 22 blocks back, one back again
		l.add(new Scenario("w_arrowdmg", 220, r -> {
			Object[] h = hitters(r, "Arrow Damage", Items.BOW);
			Bot c = (Bot) h[0], lg = (Bot) h[1];
			Cow mc = (Cow) h[2], ml = (Cow) h[3];
			// what the cheat boosts is the arrow's speed (damage has a random crit part, so it's no good to compare)
			double[] fastest = new double[2];
			// farther off, so the arrows fly a few ticks (a hit removes them)
			for (Cow m : new Cow[] {mc, ml}) m.teleportTo(m.getX(), m.getY(), m.getZ() + 12);
			for (Bot b : new Bot[] {c, lg}) {
				Cow m = b == c ? mc : ml;
				int k = b == c ? 0 : 1;
				b.player.getInventory().add(new ItemStack(Items.ARROW, 64));
				b.script = (bb, t) -> {
					for (var a : r.level.getEntitiesOfClass(ARROW, bb.player.getBoundingBox().inflate(16), x -> x.getOwner() == bb.player)) {
						fastest[k] = Math.max(fastest[k], a.getDeltaMovement().length());
					}
					bb.stop();
					bb.lookAt(m.getBoundingBox().getCenter());
					if (t <= 20) return;
					if (t % 40 == 0) bb.useItem(true);
					if (t % 40 != 25 || !bb.using) return;
					if (bb == c) {
						SimPlayer s = bb.body.p;
						bb.send(new ServerboundPlayerCommandPacket(bb.player, ServerboundPlayerCommandPacket.Action.START_SPRINTING));
						Vec3 p = s.position(), look = s.getViewVector(1).scale(Math.sqrt(500));
						for (int i = 0; i < 4; i++) bb.send(new ServerboundMovePlayerPacket.Pos(p.x, p.y, p.z, true, false));
						bb.send(new ServerboundMovePlayerPacket.Pos(p.x - look.x, p.y, p.z - look.z, true, false));
						bb.send(new ServerboundMovePlayerPacket.Pos(p.x, p.y, p.z, false, false));
					}
					bb.release();
				};
			}
			r.check(() -> {
				SelfTest.LOG.info("[selftest] w_arrowdmg: fastest arrow {} a tick, legit {}", String.format(Locale.ROOT, "%.2f", fastest[0]), String.format(Locale.ROOT, "%.2f", fastest[1]));
				return null;
			});
			r.check(() -> fastest[0] > fastest[1] + 0.2 ? String.format(Locale.ROOT, "arrows flew %.2f a tick vs legit %.2f", fastest[0], fastest[1])
					: fastest[1] < 1 ? "the legit twin's arrows were never seen" : null);
		}));
		// TpAura: puts itself next to the target (2 blocks off, random) and hits it
		l.add(new Scenario("w_tpaura", 220, r -> {
			Cow m = r.target(EntityType.COW, 0.5, 0, 8.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "TP Aura|Speed|Movement|Reach|Teleport|Kill Aura";
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.STONE_SWORD));
			java.util.Random rnd = new java.util.Random(7);
			b.script = (bb, t) -> {
				bb.stop();
				if (t <= 20 || t % 15 != 0) return;
				SimPlayer s = bb.body.p;
				s.setPos(m.getX() + rnd.nextInt(3) * 2 - 2, m.getY(), m.getZ() + rnd.nextInt(3) * 2 - 2);
				bb.lookAt(m.getBoundingBox().getCenter());
				bb.attack(m);
			};
			r.check(() -> Run.landed(m) > 0 ? "landed " + Run.landed(m) + " hits from 8 blocks away" : null);
		}));
	}

	/** The cheater's cow lost more than the legit twin's (same weapon, same schedule). */
	static String moreDamage(LivingEntity cheat, LivingEntity legit, String what) {
		float a = 1000 - cheat.getHealth(), b = 1000 - legit.getHealth();
		return a > b + 0.5F ? String.format(Locale.ROOT, "landed %s: %.1f damage vs legit %.1f", what, a, b) : null;
	}
}
