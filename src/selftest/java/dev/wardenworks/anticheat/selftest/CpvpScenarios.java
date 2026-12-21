package dev.wardenworks.anticheat.selftest;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundSwingPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** Crystal pvp, anchors and totems: legit players doing it fast, and the macros that do what a vanilla client can't. */
final class CpvpScenarios {
	private CpvpScenarios() {
	}

	/** Obsidian under the fight: crystals go on it, and explosions leave the ground alone. */
	static void arena(Run r) {
		r.fill(-10, -1, -10, 10, -1, 10, Blocks.OBSIDIAN);
	}

	/** No damage, burning or knockback from the explosions. */
	static void tough(Bot b) {
		b.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.RESISTANCE, 20 * 60, 4));
		b.player.addEffect(new MobEffectInstance(MobEffects.FIRE_RESISTANCE, 20 * 60, 0));
		b.player.getAttribute(Attributes.EXPLOSION_KNOCKBACK_RESISTANCE).setBaseValue(1.0);
	}

	static @Nullable EndCrystal crystalAt(Run r, BlockPos base) {
		List<EndCrystal> l = r.level.getEntitiesOfClass(EndCrystal.class, new AABB(base.above()), Entity::isAlive);
		return l.isEmpty() ? null : l.get(0);
	}

	/** Blown up (not just unloaded when the test ends). */
	static boolean broken(Entity e) {
		return e.getRemovalReason() == Entity.RemovalReason.KILLED;
	}

	static int crystals(Run r) {
		return r.level.getEntitiesOfClass(EndCrystal.class, new AABB(r.o).inflate(Run.HALF), Entity::isAlive).size();
	}

	/** A right click on an entity: the click at a spot on it, then the plain click (Minecraft.startUseItem). */
	static void interact(Bot b, Entity e) {
		//#if MC >= 26.1
		b.send(new ServerboundInteractPacket(e.getId(), InteractionHand.MAIN_HAND, new Vec3(0, 1, 0), false));
		//#else
		b.send(ServerboundInteractPacket.createInteractionPacket(e, false, InteractionHand.MAIN_HAND, new Vec3(0, 1, 0)));
		b.send(ServerboundInteractPacket.createInteractionPacket(e, false, InteractionHand.MAIN_HAND));
		//#endif
	}

	/** Places with the offhand. */
	static void useOff(Bot b, BlockPos pos, Direction face, Vec3 at) {
		b.send(new ServerboundUseItemOnPacket(InteractionHand.OFF_HAND, new BlockHitResult(at, face, pos, false), b.nextSeq()));
		b.send(new ServerboundSwingPacket(InteractionHand.OFF_HAND));
	}

	/** Places a crystal, waits until it shows up, hits it and right clicks it in a later tick, then the next spot. */
	static void crystalPvp(Run r, int ping, int jitter) {
		arena(r);
		Bot b = r.bot("", 0.5, 0, 0.5, 0, ping, jitter);
		tough(b);
		b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.END_CRYSTAL, 64));
		int[] s = {0, -100};
		b.script = (bb, t) -> {
			BlockPos base = r.at(s[0], -1, 2);
			Vec3 top = r.v(s[0] + 0.5, 0, 2.5);
			EndCrystal c = crystalAt(r, base);
			if (c != null && t > s[1] && bb.seenAt(c) != null) {
				// a hit and a right click on the same crystal both come from the tick's one pick
				bb.lookAt(c);
				bb.attack(c);
				interact(bb, c);
				s[0] = s[0] == 2 ? -2 : s[0] + 1;
			} else if (c == null && t >= 10 && t - s[1] >= 6) {
				// two clicks in one tick on the same spot (the second does nothing)
				bb.lookAt(top);
				bb.useOn(base, Direction.UP, top);
				bb.useOn(base, Direction.UP, top);
				s[1] = t;
			}
		};
		r.check(() -> b.attacksSent < 4 ? "only got to break " + b.attacksSent + " crystals" : null);
	}

	/**
	 * Crystal Optimizer: hits the crystal, which is gone on its own screen right then, looks again and places the next
	 * one on the obsidian under it, all in one tick. With a pig behind it, it sometimes hits that instead (a double
	 * click).
	 */
	static void optimizer(Run r, int ping, int jitter, boolean sneak, boolean offhand) {
		arena(r);
		Bot b = r.bot("", 0.5, 0, 0.5, 0, ping, jitter);
		tough(b);
		b.player.setItemSlot(offhand ? EquipmentSlot.OFFHAND : EquipmentSlot.MAINHAND, new ItemStack(Items.END_CRYSTAL, 64));
		var pig = r.target(EntityType.PIG, 0.5, 0, 3.6);
		pig.getAttribute(Attributes.EXPLOSION_KNOCKBACK_RESISTANCE).setBaseValue(1.0);
		BlockPos base = r.at(0, -1, 2);
		int[] both = {0, 0};
		b.script = (bb, t) -> {
			if (sneak) bb.press(false, false, false, false, false, t % 30 < 15, false);
			if (t < 20) return;
			EndCrystal c = crystalAt(r, base);
			Vec3 top = r.v(0.5, 0, 2.5);
			if (c != null && bb.seenAt(c) != null) {
				boolean second = ++both[0] % 4 == 0;
				bb.lookAt(second ? r.v(0.5, 0.5, 3.6) : top);
				bb.attack(c);
				if (second) {
					bb.attack(pig);
					both[1]++;
				} else place(bb, base, top, offhand);
			} else if (c == null && t % 5 == 0) {
				bb.lookAt(top);
				place(bb, base, top, offhand);
			}
		};
		r.check(() -> both[0] < 8 ? "only got to break " + both[0] + " crystals" : null);
	}

	private static void place(Bot b, BlockPos base, Vec3 top, boolean offhand) {
		if (offhand) useOff(b, base, Direction.UP, top);
		else b.useOn(base, Direction.UP, top);
	}

	/**
	 * Hits a player all over its hitbox, just as the client shows it: the other one strafes, stops, turns, jumps and
	 * sneaks the whole time and gets knocked around by the hits.
	 */
	static void hitbox(Run r, int ping, int jitter) {
		Bot b = r.bot("", 0.5, 0, 0.5, 0, ping, jitter);
		Bot o = r.bot("o", 0.5, 0, 3.0, 180, ping / 2, jitter);
		o.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.RESISTANCE, 20 * 60, 4));
		Random rnd = new Random(5);
		o.script = (oo, t) -> {
			oo.lookAt(b.player.getEyePosition().add(rnd.nextDouble() - 0.5, 0, rnd.nextDouble() - 0.5));
			double d = oo.body.p.position().distanceTo(b.body.p.position());
			int k = t % 40;
			oo.press(d > 2.8, d < 1.6, k < 9, k >= 20 && k < 29, rnd.nextInt(12) == 0, t % 14 > 6, d > 3.5);
		};
		Shown sees = new Shown(b, o.player);
		int[] hits = {0};
		b.script = (bb, t) -> {
			AABB box = sees.box();
			if (t > 20 && box != null && Shown.aim(bb, box, rnd, 3.0)) {
				bb.attack(o.player);
				hits[0]++;
			}
			sees.tick();
		};
		r.check(() -> hits[0] < 80 ? "only got " + hits[0] + " hits in" : null);
	}

	static void add(List<Scenario> l) {
		// ---------------------------------------------------------------- legit
		l.add(new Scenario("hitbox", 500, r -> hitbox(r, 40, 10)));
		l.add(new Scenario("hitbox_lag", 500, r -> hitbox(r, 180, 30)));
		l.add(new Scenario("hitbox_badlag", 500, r -> hitbox(r, 300, 80)));
		l.add(new Scenario("hit_rider", 200, r -> {
			// hits a zombie on a horse that walks past: only the horse's spots get sent
			var horse = r.dummy(EntityType.HORSE, -3.5, 0, 3.0);
			var rider = r.target(EntityType.ZOMBIE, -3.5, 1.2, 3.0);
			rider.startRiding(horse);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 120, 30);
			Shown sees = new Shown(b, horse);
			Random rnd = new Random(6);
			int[] hits = {0};
			b.script = (bb, t) -> {
				double x = Math.sin(t / 15.0) * 3;
				horse.setPos(r.v(0.5 + x, 0, 3.0));
				// gets off near the end, onto its own feet
				if (t == 150) rider.stopRiding();
				if (t > 30 && t % 5 == 0 && sees.at != null && rider.getVehicle() == horse) {
					AABB box = rider.getBoundingBox().move(sees.at.subtract(horse.position()));
					if (Shown.aim(bb, box, rnd, 3.0)) {
						bb.attack(rider);
						hits[0]++;
					}
				}
				sees.tick();
			};
			r.check(() -> hits[0] < 8 ? "only got " + hits[0] + " hits in" : Run.landed(rider) == 0 ? "no hit landed" : null);
		}));
		l.add(new Scenario("optimizer", 240, r -> optimizer(r, 60, 15, false, false)));
		l.add(new Scenario("optimizer_lag", 240, r -> optimizer(r, 250, 60, true, true)));
		l.add(new Scenario("optimizer_gone", 260, r -> {
			// two players on one crystal: the other one blows it up first, so this one's hit is for a crystal the server
			// already took away, and the click behind it comes in the same tick
			arena(r);
			BlockPos base = r.at(0, -1, 2);
			Vec3 top = r.v(0.5, 0, 2.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 200, 40);
			tough(b);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.END_CRYSTAL, 64));
			EndCrystal[] c = {null};
			int[] gone = {0};
			b.script = (bb, t) -> {
				if (t < 20) return;
				int k = t % 20;
				if (k == 0) {
					c[0] = new EndCrystal(r.level, top.x, top.y, top.z);
					c[0].setShowBottom(false);
					r.level.addFreshEntity(c[0]);
				}
				if (c[0] == null) return;
				if (k == 11) c[0].discard();
				if (k == 12 && bb.seenAt(c[0]) != null) {
					bb.lookAt(top);
					bb.attack(c[0]);
					bb.useOn(base, Direction.UP, top);
					gone[0]++;
				}
				if (k == 18) for (EndCrystal e : r.level.getEntitiesOfClass(EndCrystal.class, new AABB(r.o).inflate(4))) e.discard();
			};
			r.check(() -> gone[0] < 4 ? "the crystal was only gone early " + gone[0] + " times" : null);
		}));
		l.add(new Scenario("cpvp", 240, r -> crystalPvp(r, 120, 30)));
		l.add(new Scenario("cpvp_lag", 240, r -> crystalPvp(r, 300, 80)));
		l.add(new Scenario("totem_inv", 200, r -> {
			// turns, stops, puts a totem in the offhand from the inventory, closes it, turns again; and the hotbar key to a
			// totem then F in one tick
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 80, 20);
			var inv = b.player.getInventory();
			inv.setItem(0, new ItemStack(Items.IRON_SWORD));
			inv.setItem(1, new ItemStack(Items.TOTEM_OF_UNDYING));
			inv.setItem(9, new ItemStack(Items.TOTEM_OF_UNDYING));
			b.script = (bb, t) -> {
				int c = t % 50;
				if (c < 20) bb.yaw += 4;
				if (c == 22) bb.invClick(0, 9, 40, net.minecraft.world.inventory.ClickType.SWAP);
				if (c == 26) bb.closeInventory();
				if (c == 40) {
					bb.slot(1);
					bb.swapHands();
				}
				if (c == 44) bb.slot(0);
			};
		}));
		l.add(new Scenario("anchor", 160, r -> {
			// places an anchor, changes to glowstone and charges it a few ticks later, next spot
			arena(r);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 80, 20);
			tough(b);
			var inv = b.player.getInventory();
			inv.setItem(0, new ItemStack(Items.RESPAWN_ANCHOR, 8));
			inv.setItem(1, new ItemStack(Items.GLOWSTONE, 16));
			b.script = (bb, t) -> {
				if (t < 10 || t > 130) return;
				int c = (t - 10) % 40, x = (t - 10) / 40 - 1;
				BlockPos base = r.at(x, -1, 2);
				if (c == 0) {
					Vec3 top = r.v(x + 0.5, 0, 2.5);
					bb.lookAt(top);
					bb.useOn(base, Direction.UP, top);
				}
				if (c == 6) bb.slot(1);
				if (c == 10) {
					Vec3 top = r.v(x + 0.5, 1, 2.5);
					bb.lookAt(top);
					bb.useOn(base.above(), Direction.UP, top);
				}
				if (c == 14) bb.slot(0);
			};
			r.check(() -> {
				int charged = 0;
				for (int x = -1; x <= 1; x++) {
					var st = r.level.getBlockState(r.at(x, 0, 2));
					if (st.getBlock() instanceof RespawnAnchorBlock && st.getValue(RespawnAnchorBlock.CHARGE) > 0) charged++;
				}
				return charged == 0 ? "no anchor got charged" : null;
			});
		}));

		// ---------------------------------------------------------------- cheats
		l.add(new Scenario("x_autocrystal", 100, r -> {
			// breaks a crystal and places the next one beside it in the same tick: nothing a single look can do
			arena(r);
			BlockPos base = r.at(1, -1, 2), other = r.at(-2, -1, 2);
			EndCrystal first = new EndCrystal(r.level, base.getX() + 0.5, base.getY() + 1, base.getZ() + 0.5);
			first.setShowBottom(false);
			r.level.addFreshEntity(first);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Order";
			tough(b);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.END_CRYSTAL, 64));
			b.script = (bb, t) -> {
				if (t < 10 || t % 10 != 0) return;
				EndCrystal c = crystalAt(r, base);
				if (c == null) c = crystalAt(r, other);
				if (c == null || bb.seenAt(c) == null) return;
				BlockPos next = c.blockPosition().below().equals(base) ? other : base;
				bb.lookAt(c);
				bb.attack(c);
				bb.useOn(next, Direction.UP, Vec3.atBottomCenterOf(next.above()));
			};
			r.check(() -> crystals(r) > 0 ? "a crystal got placed in the same tick as the hit" : null);
		}));
		l.add(new Scenario("x_idpredict", 140, r -> {
			// hits the crystal it just placed before its client could have it (like guessing the next entity id)
			arena(r);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 300, 0);
			b.expect = "Ghost";
			tough(b);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.END_CRYSTAL, 64));
			List<EndCrystal> hit = new ArrayList<>();
			// spots two apart, so no crystal is in the way of the next one
			int[] spot = {-4};
			b.script = (bb, t) -> {
				if (t < 10 || t > 65) return;
				BlockPos base = r.at(spot[0], -1, 2);
				if (t % 20 == 10) {
					spot[0] += 2;
					base = r.at(spot[0], -1, 2);
					Vec3 top = r.v(spot[0] + 0.5, 0, 2.5);
					bb.lookAt(top);
					bb.useOn(base, Direction.UP, top);
					return;
				}
				EndCrystal c = crystalAt(r, base);
				if (c != null && bb.seenAt(c) == null && !hit.contains(c)) {
					hit.add(c);
					bb.lookAt(c.position().add(0, 1, 0));
					bb.attack(c);
				}
			};
			r.check(() -> {
				if (hit.isEmpty()) return "never got to hit a crystal early";
				for (int i = 0; i < hit.size(); i++) {
					EndCrystal c = hit.get(i);
					if (broken(c)) return "a hit before the spawn broke a crystal (hit " + (i + 1) + " of " + hit.size() + ")";
				}
				return null;
			});
		}));
		l.add(new Scenario("x_instantbreak", 140, r -> {
			// breaks each crystal the moment its spawn packet arrives
			arena(r);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 80, 0);
			b.expect = "Order";
			tough(b);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.END_CRYSTAL, 64));
			List<Entity> hit = new ArrayList<>();
			b.cheats.onPacket = (bb, p) -> {
				if (p instanceof ClientboundAddEntityPacket a && bb.level().getEntity(a.getId()) instanceof EndCrystal c) {
					hit.add(c);
					bb.lookAt(c);
					bb.attack(c);
				}
			};
			b.script = (bb, t) -> {
				if (t < 10 || t > 90 || t % 20 != 10) return;
				int x = (t - 10) / 20 - 2;
				Vec3 top = r.v(x + 0.5, 0, 2.5);
				bb.lookAt(top);
				bb.useOn(r.at(x, -1, 2), Direction.UP, top);
			};
			r.check(() -> {
				long broken = hit.stream().filter(CpvpScenarios::broken).count();
				return broken > 1 ? "kept breaking crystals the moment they showed up (" + broken + ")" : null;
			});
		}));
		l.add(new Scenario("x_totemswap", 160, r -> {
			// the moment a totem pops: hotbar key to a totem, F, hotbar key back, all from the packet
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 0);
			b.expect = "Order";
			var inv = b.player.getInventory();
			inv.setItem(0, new ItemStack(Items.IRON_SWORD));
			inv.setItem(1, new ItemStack(Items.TOTEM_OF_UNDYING));
			b.player.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.TOTEM_OF_UNDYING));
			b.cheats.onPacket = (bb, p) -> {
				if (p instanceof ClientboundEntityEventPacket e && e.getEventId() == 35 && e.getEntity(bb.level()) == bb.player) {
					bb.slot(1);
					bb.swapHands();
					bb.slot(0);
				}
			};
			b.script = (bb, t) -> {
				if (t == 20 || t == 80) bb.player.hurtServer(r.level, r.level.damageSources().generic(), 1000f);
				if (t == 70) bb.player.getInventory().setItem(1, new ItemStack(Items.TOTEM_OF_UNDYING));
			};
			r.check(() -> b.player.getOffhandItem().is(Items.TOTEM_OF_UNDYING) ? "the swap after the second pop went through" : null);
		}));
		l.add(new Scenario("x_autototem_rot", 100, r -> {
			// keeps turning and puts a totem in the offhand with no inventory open
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Inventory";
			b.player.getInventory().setItem(9, new ItemStack(Items.TOTEM_OF_UNDYING));
			b.script = (bb, t) -> {
				bb.yaw += 5;
				if (t % 20 == 10) bb.invClick(0, 9, 40, net.minecraft.world.inventory.ClickType.SWAP);
			};
			r.check(() -> b.player.getOffhandItem().is(Items.TOTEM_OF_UNDYING) ? "the totem got into the offhand" : null);
		}));
		l.add(new Scenario("x_anchor", 100, r -> {
			// places an anchor and charges it with the offhand in the same tick
			arena(r);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Order";
			tough(b);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.RESPAWN_ANCHOR, 8));
			b.player.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.GLOWSTONE, 16));
			b.script = (bb, t) -> {
				if (t < 10 || t % 20 != 10) return;
				int x = (t - 10) / 20 - 2;
				BlockPos base = r.at(x, -1, 2);
				Vec3 top = r.v(x + 0.5, 0, 2.5);
				bb.lookAt(top);
				bb.useOn(base, Direction.UP, top);
				useOff(bb, base.above(), Direction.UP, r.v(x + 0.5, 1, 2.5));
			};
			r.check(() -> {
				for (int x = -2; x <= 2; x++) {
					var st = r.level.getBlockState(r.at(x, 0, 2));
					if (st.getBlock() instanceof RespawnAnchorBlock && st.getValue(RespawnAnchorBlock.CHARGE) > 0) return "an anchor got charged in the tick it was placed";
				}
				return null;
			});
		}));
	}
}
