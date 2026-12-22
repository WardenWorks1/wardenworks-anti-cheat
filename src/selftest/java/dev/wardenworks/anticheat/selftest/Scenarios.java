package dev.wardenworks.anticheat.selftest;

import dev.wardenworks.anticheat.sim.SimPlayer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
//#if MC >= 1.21.11
import net.minecraft.world.entity.animal.cow.Cow;
//#else
import net.minecraft.world.entity.animal.Cow;
//#endif
import net.minecraft.world.entity.item.PrimedTnt;
//#if MC >= 1.21.11
import net.minecraft.world.entity.vehicle.boat.Boat;
//#else
import net.minecraft.world.entity.vehicle.Boat;
//#endif
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BubbleColumnBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/** Every test. Legit bots must never be flagged; each cheating bot must be caught by the check it names. */
final class Scenarios {
	private Scenarios() {
	}

	static List<Scenario> all() {
		List<Scenario> l = new ArrayList<>();
		legit(l);
		cheats(l);
		Meteor.add(l);
		Others.add(l);
		CpvpScenarios.add(l);
		Load.add(l);
		l.add(new Scenario("rod", 300, r -> {
			// pulled by a fishing rod: the client does that push itself, no velocity packet tells us
			Bot a = r.bot("a", 0.5, 0, 0.5, 0, 90, 25), b = r.bot("b", 0.5, 0, 6.5, 180, 50, 10);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.FISHING_ROD));
			Bot.Script w = wander(r, 31);
			a.script = (bb, t) -> {
				if (t > 150) w.tick(bb, t);
			};
			b.script = (bb, t) -> {
				Vec3 at = bb.seenAt(a.player);
				if (at == null) return;
				double d = bb.body.p.position().distanceTo(at);
				bb.press(d > 7, d < 4, t % 60 < 30, t % 60 >= 30, false, false, false);
				bb.lookAt(at.add(0, 1.2, 0));
				if (t > 20 && (t % 24 == 0 || t % 24 == 14)) {
					bb.useItem(false);
					bb.swing();
				}
			};
			r.check(() -> a.selfPushes < 2 ? "only got pulled " + a.selfPushes + " times" : null);
		}));
		//#if MC >= 1.21.6
		l.add(new Scenario("roar", 260, r -> {
			// a ravager's roar throws the player on its own client only
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 90, 25);
			b.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.RESISTANCE, 20 * 60, 4));
			var ravager = r.dummy(EntityType.RAVAGER, 3.5, 0, 0.5);
			Bot.Script w = wander(r, 32);
			b.script = (bb, t) -> {
				w.tick(bb, t);
				Vec3 p = bb.player.position();
				if (t % 40 == 30) ravager.snapTo(p.x + (t % 80 < 40 ? 3 : -2), p.y, p.z + 1.5, 0, 0);
				if (t % 40 == 38) r.level.broadcastEntityEvent(ravager, (byte) 69);
			};
			r.check(() -> b.selfPushes < 3 ? "only got thrown " + b.selfPushes + " times" : null);
		}));
		//#endif
		l.add(new Scenario("current", 300, r -> {
			// water flowing around walls: standing in it, walking against and across it
			r.fill(-7, 0, -7, 7, 1, 7, Blocks.STONE);
			r.fill(-6, 0, -6, 6, 1, 6, Blocks.AIR);
			for (int[] c : new int[][] {{-6, -6}, {6, -6}, {-6, 6}, {0, 6}}) r.level.setBlock(r.at(c[0], 0, c[1]), Blocks.WATER.defaultBlockState(), 3);
			Bot a = r.bot("a", 0.5, 0, 0.5, 0, 80, 20), b = r.bot("b", 2.5, 0, -2.5, 0, 140, 40);
			a.script = (bb, t) -> {
			};
			Bot.Script w = wander(r, 33);
			b.script = (bb, t) -> {
				if (t > 60) w.tick(bb, t);
			};
		}));
		l.add(new Scenario("floor_swap", 400, r -> {
			// the floor changes under running players: other heights, slower and slippery ones, and holes from crystals
			var floors = new net.minecraft.world.level.block.Block[] {Blocks.STONE, Blocks.SOUL_SAND, Blocks.HONEY_BLOCK, Blocks.BLUE_ICE, Blocks.DIRT_PATH, Blocks.ICE, Blocks.MUD, Blocks.STONE};
			for (int i = 0; i < 3; i++) {
				Bot b = r.bot("" + (char) ('a' + i), -4.5 + i * 4, 0, 0.5, 0, 40 + i * 60, 10 + i * 15);
				Bot.Script w = wander(r, 40 + i);
				boolean first = i == 0;
				b.script = (bb, t) -> {
					w.tick(bb, t);
					if (first && t > 20 && t % 13 == 0) r.fill(-7, -1, -7, 7, -1, 7, floors[t / 13 % floors.length]);
				};
			}
		}));
		l.add(new Scenario("flags_off", 60, r -> {
			// /anticheat flags off is only for the one who typed it, and comes back on
			Bot a = r.bot("a", 0.5, 0, 0.5, 0, 60, 15), b = r.bot("b", 2.5, 0, 0.5, 0, 60, 15);
			String[] bad = {null};
			for (Bot x : new Bot[] {a, b}) x.player.getBukkitEntity().setOp(true);
			a.script = (bb, t) -> {
				if (t != 20) return;
				var pa = a.player.getBukkitEntity();
				boolean before = dev.wardenworks.anticheat.core.Flags.showsFlags(pa.getUniqueId());
				dev.wardenworks.anticheat.cmd.AntiCheatCommand.run(pa, new String[] {"flags", "off"});
				boolean off = dev.wardenworks.anticheat.core.Flags.showsFlags(pa.getUniqueId()), other = dev.wardenworks.anticheat.core.Flags.showsFlags(b.player.getUUID());
				dev.wardenworks.anticheat.cmd.AntiCheatCommand.run(pa, new String[] {"flags", "on"});
				boolean on = dev.wardenworks.anticheat.core.Flags.showsFlags(pa.getUniqueId());
				bad[0] = before && !off && other && on ? "ok" : "before " + before + ", off " + off + ", the other player " + other + ", on again " + on;
			};
			r.check(() -> "ok".equals(bad[0]) ? null : "flags on and off: " + bad[0]);
		}));
		// last: it puts the world border right through its own patch, with all the others inside
		l.add(new Scenario("border", 260, Scenarios::border));
		return l;
	}

	/** Players at the world border, some with another border on their screen than the server's (flagged Speed on a live server). */
	private static void border(Run r) {
		int wall = r.at(6, 0, 0).getX();
		var wb = r.level.getWorldBorder();
		wb.setCenter(wall - 1_000_000.0, 0.0);
		wb.setSize(2_000_000.0);
		Bot.Script run = (b, t) -> {
			boolean to = t % 90 < 55;
			b.yaw = to ? -90 + (t / 90) * 12 : 90;
			b.press(true, false, false, false, to && t % 180 < 90, false, to);
		};
		// a plugin showed it a huge one
		Bot hidden = r.bot("hidden", 0.5, 0, 0.5, -90, 130, 20);
		hidden.script = (b, t) -> {
			if (t == 5) b.player.connection.send(new net.minecraft.network.protocol.game.ClientboundInitializeBorderPacket(new net.minecraft.world.level.border.WorldBorder()));
			run.tick(b, t);
		};
		// the same, but we never saw that packet
		Bot unseen = r.bot("unseen", 0.5, 0, 5.5, -90, 130, 20);
		unseen.noBorder = true;
		unseen.script = run;
		Bot normal = r.bot("normal", 0.5, 0, -4.5, -90, 60, 15);
		normal.script = run;
		// a small one around just this player, the server has nothing there
		Bot own = r.bot("own", -9.5, 0, 0.5, -90, 60, 15);
		own.script = (b, t) -> {
			if (t == 5 || t == 130) {
				var small = new net.minecraft.world.level.border.WorldBorder();
				small.setCenter(r.at(-10, 0, 0).getX() + 0.5, r.at(0, 0, 0).getZ() + 0.5);
				small.setSize(t == 5 ? 6 : 9);
				b.player.connection.send(new net.minecraft.network.protocol.game.ClientboundInitializeBorderPacket(small));
			}
			b.yaw = t % 90 < 45 ? -70 : 60;
			b.press(true, false, false, false, t % 180 < 90, false, true);
		};
		// no free pass for a cheat right next to the wall
		Bot cheat = r.bot("cheat", 5.6, 0, 11.5, 0, 60, 15);
		cheat.expect = "Speed";
		cheat.noBorder = true;
		cheat.script = (b, t) -> b.press(true, false, false, false, false, false, true);
		speed(cheat, 1.35, 10);
		for (Bot b : new Bot[] {hidden, unseen, normal, cheat}) r.check(() -> b.player.getX() > wall - 0.29 ? b.name + " got through the border" : null);
	}

	// ------------------------------------------------------------ legit players

	private static void legit(List<Scenario> l) {
		l.add(new Scenario("walk", 300, r -> r.bot("", 0.5, 0, 0.5, 0, 0, 0).script = wander(r, 1)));
		l.add(new Scenario("walk_lag", 300, r -> r.bot("", 0.5, 0, 0.5, 0, 150, 40).script = wander(r, 2)));
		l.add(new Scenario("walk_badlag", 300, r -> r.bot("", 0.5, 0, 0.5, 0, 300, 120).script = wander(r, 3)));
		l.add(new Scenario("sprint_jump", 240, r -> r.bot("", 0.5, 0, 0.5, 0, 80, 20).script = (b, t) -> {
			b.press(true, false, false, false, true, false, true);
			b.yaw += 2.5F;
		}));
		l.add(new Scenario("jump_restart", 260, r -> r.bot("", 0.5, 0, 0.5, 0, 80, 20).script = (b, t) -> {
			// holding jump the whole time while the check has to start over a few times (game mode changes), at odd
			// points in the 10 tick jump timer
			b.press(true, false, false, false, true, false, true);
			b.yaw += 2.5F;
			if (t == 47 || t == 113 || t == 171) b.player.setGameMode(net.minecraft.world.level.GameType.ADVENTURE);
			if (t == 52 || t == 119 || t == 178) b.player.setGameMode(net.minecraft.world.level.GameType.SURVIVAL);
		}));
		l.add(new Scenario("sneak_edge", 220, r -> {
			r.fill(-3, 0, -3, 3, 2, 3, Blocks.STONE);
			r.bot("", 0.5, 3, 0.5, 0, 50, 10).script = (b, t) -> {
				if (t < 60) b.press(true, false, false, false, false, true, false);
				else if (t < 90) b.press(false, false, true, false, false, true, false);
				else if (t < 110) b.press(true, false, false, false, false, false, false);
				else wander(r, 4).tick(b, t);
			};
		}));
		l.add(new Scenario("step_up", 240, r -> {
			// slabs going up: each step is half a block, walked up without jumping
			for (int i = 0; i < 8; i++) {
				int z = 2 + i;
				if (i > 0) r.fill(-2, 0, z, 2, (i - 1) / 2, z, Blocks.STONE);
				if (i % 2 == 0) r.fill(-2, i / 2, z, 2, i / 2, z, Blocks.STONE_SLAB);
				else r.fill(-2, i / 2, z, 2, i / 2, z, Blocks.STONE);
			}
			// stairs on the other side
			BlockState st = Blocks.STONE_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.NORTH);
			for (int i = 0; i < 5; i++) {
				int z = -2 - i;
				if (i > 0) r.fill(-2, 0, z, 2, i - 1, z, Blocks.STONE);
				r.fill(-2, i, z, 2, i, z, st);
			}
			r.bot("", 0.5, 0, 0.5, 0, 60, 15).script = (b, t) -> {
				if (t < 70) {
					b.yaw = 0;
					b.press(true, false, false, false, false, false, t > 30);
				} else if (t < 110) {
					b.yaw = 180;
					b.press(true, false, false, false, false, false, false);
				} else if (t < 160) {
					b.yaw = 180;
					b.press(true, false, false, false, t % 9 == 0, false, true);
				} else {
					b.yaw = 0;
					b.press(true, false, false, false, false, false, true);
				}
			};
		}));
		l.add(new Scenario("fall", 160, r -> {
			r.fill(-1, 0, -1, 1, 19, 1, Blocks.STONE);
			r.bot("", 0.5, 20, 0.5, 0, 100, 25).script = (b, t) -> {
				if (t < 10) b.stop();
				else if (t < 60) b.press(true, false, false, false, false, false, false);
				else wander(r, 5).tick(b, t);
			};
		}));
		l.add(new Scenario("water", 320, r -> {
			pool(r, Blocks.WATER.defaultBlockState());
			r.bot("", 0.5, 4, -5.5, 0, 60, 15).script = (b, t) -> {
				if (t < 40) b.press(true, false, false, false, false, false, true);
				else if (t < 120) {
					b.pitch = 25;
					b.press(true, false, t % 30 < 10, false, false, false, true);
				} else if (t < 160) {
					b.pitch = -20;
					b.press(true, false, false, false, true, false, false);
				} else {
					b.pitch = 0;
					wander(r, 6).tick(b, t);
				}
			};
		}));
		l.add(new Scenario("lava", 240, r -> {
			pool(r, Blocks.LAVA.defaultBlockState());
			Bot b = r.bot("", 0.5, 4, -5.5, 0, 60, 15);
			b.player.addEffect(new MobEffectInstance(MobEffects.FIRE_RESISTANCE, 20 * 60, 0));
			b.script = (bb, t) -> {
				if (t < 60) bb.press(true, false, false, false, false, false, false);
				else wander(r, 7).tick(bb, t);
			};
		}));
		l.add(new Scenario("ladder", 220, r -> {
			r.fill(-1, 0, 2, 1, 10, 2, Blocks.STONE);
			r.fill(0, 0, 1, 0, 10, 1, Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.NORTH));
			r.bot("", 0.5, 0, 0.5, 0, 40, 10).script = (b, t) -> {
				b.yaw = 0;
				if (t < 60) b.press(true, false, false, false, false, false, false);
				else if (t < 80) b.stop();
				else if (t < 120) b.press(false, false, false, false, false, true, false);
				else if (t < 150) b.press(false, false, false, false, true, false, false);
				else b.press(false, true, false, false, false, false, false);
			};
		}));
		l.add(new Scenario("ladder_restart", 220, r -> {
			// the check starts over (game mode change) while the player is halfway up a ladder
			r.fill(-1, 0, 2, 1, 10, 2, Blocks.STONE);
			r.fill(0, 0, 1, 0, 10, 1, Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.NORTH));
			r.bot("", 0.5, 0, 0.5, 0, 40, 10).script = (b, t) -> {
				b.yaw = 0;
				if (t < 60) b.press(true, false, false, false, false, false, false);
				else if (t < 80) b.stop();
				else if (t < 120) b.press(false, false, false, false, false, true, false);
				else if (t < 150) b.press(false, false, false, false, true, false, false);
				else b.press(false, true, false, false, false, false, false);
				if (t == 25 || t == 95 || t == 135) b.player.setGameMode(net.minecraft.world.level.GameType.ADVENTURE);
				if (t == 30 || t == 100 || t == 140) b.player.setGameMode(net.minecraft.world.level.GameType.SURVIVAL);
			};
		}));
		l.add(new Scenario("cobweb", 200, r -> {
			r.fill(-2, 0, 2, 2, 1, 6, Blocks.COBWEB);
			r.bot("", 0.5, 0, 0.5, 0, 50, 10).script = (b, t) -> b.press(true, false, false, false, t % 20 < 5, false, true);
		}));
		l.add(new Scenario("soul_sand", 200, r -> {
			r.fill(-3, -1, -3, 3, -1, 12, Blocks.SOUL_SAND);
			r.bot("", 0.5, 0, 0.5, 0, 50, 10).script = (b, t) -> {
				b.yaw = t < 100 ? 0 : 180;
				b.press(true, false, false, false, t % 30 > 20, false, t % 50 > 10);
			};
		}));
		l.add(new Scenario("ice", 200, r -> {
			r.fill(-6, -1, -6, 6, -1, 6, Blocks.BLUE_ICE);
			r.bot("", 0.5, 0, 0.5, 0, 70, 20).script = (b, t) -> {
				b.press(t % 40 < 30, false, false, t % 60 > 40, true, false, true);
				b.yaw += 4;
			};
		}));
		l.add(new Scenario("slime", 200, r -> {
			r.fill(-3, -1, -3, 3, -1, 3, Blocks.SLIME_BLOCK);
			r.bot("", 0.5, 12, 0.5, 0, 70, 20).script = (b, t) -> {
				if (t > 120) b.press(true, false, false, false, false, t > 160, false);
				else b.stop();
			};
		}));
		l.add(new Scenario("slime_phase", 240, r -> {
			// On slime a player is on the ground one tick and in the air the next. Knock it into the other half of
			// that now and then (a real client can be in either one), standing and walking: still no flags.
			r.fill(-4, -1, -4, 4, -1, 12, Blocks.SLIME_BLOCK);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			double[] prev = {Double.NaN, 0}, last = {Double.NaN, 0};
			b.cheats.afterTick = bb -> {
				prev[0] = last[0];
				prev[1] = last[1];
				last[0] = bb.body.p.getDeltaMovement().y;
				last[1] = bb.body.p.onGround() ? 1 : 0;
			};
			b.cheats.beforeTick = bb -> {
				int t = bb.ticks;
				if (t != 40 && t != 61 && t != 90 && t != 121 && t != 150 && t != 181) return;
				if (Double.isNaN(prev[0]) || prev[1] == last[1]) return;
				var p = bb.body.p;
				p.setDeltaMovement(p.getDeltaMovement().x, prev[0], p.getDeltaMovement().z);
				p.setOnGround(prev[1] == 1);
			};
			b.script = (bb, t) -> {
				if (t < 80) bb.stop();
				else bb.press(true, false, t > 140 && t < 170, false, false, false, t > 110);
				if (t > 140) bb.yaw = 20;
			};
		}));
		l.add(new Scenario("honey", 200, r -> {
			r.fill(-3, -1, -3, 3, -1, 8, Blocks.HONEY_BLOCK);
			r.fill(-1, 0, 9, 1, 6, 9, Blocks.HONEY_BLOCK);
			r.bot("", 0.5, 0, 0.5, 0, 50, 10).script = (b, t) -> b.press(true, false, false, false, t % 15 == 0, false, true);
		}));
		l.add(new Scenario("powder_snow", 200, r -> {
			r.fill(-2, 0, 2, 2, 1, 5, Blocks.POWDER_SNOW);
			r.bot("", 0.5, 0, 0.5, 0, 50, 10).script = (b, t) -> b.press(t < 140, t >= 140, false, false, t % 25 == 0, false, false);
		}));
		l.add(new Scenario("berries", 160, r -> {
			r.fill(-2, 0, 2, 2, 0, 6, Blocks.SWEET_BERRY_BUSH.defaultBlockState().setValue(SweetBerryBushBlock.AGE, 3));
			r.bot("", 0.5, 0, 0.5, 0, 50, 10).script = (b, t) -> b.press(true, false, false, false, false, false, t > 40);
		}));
		l.add(new Scenario("bubble_up", 200, r -> bubbles(r, false)));
		l.add(new Scenario("bubble_down", 200, r -> bubbles(r, true)));
		l.add(new Scenario("pvp", 320, r -> pvp(r, false, false)));
		l.add(new Scenario("pvp_sprint", 320, r -> pvp(r, true, false)));
		// both players fighting back: sprint hits, crits off jumps, w-taps, strafing
		l.add(new Scenario("pvp_duel", 400, r -> duel(r, 80, 20, 50, 10)));
		l.add(new Scenario("pvp_duel_lag", 400, r -> duel(r, 160, 40, 110, 30)));
		// crystal pvp: obsidian and crystals placed by aiming at them, crystals popped next to both, sword hits
		l.add(new Scenario("cpvp", 400, r -> cpvp(r, 70, 20, 40, 10)));
		l.add(new Scenario("cpvp_lag", 400, r -> cpvp(r, 150, 40, 100, 25)));
		l.add(new Scenario("explosion", 240, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 80, 20);
			b.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.RESISTANCE, 20 * 60, 4));
			Bot.Script w = wander(r, 8);
			b.script = (bb, t) -> {
				if (t == 20 || t == 120) {
					Vec3 p = bb.player.position();
					PrimedTnt tnt = new PrimedTnt(r.level, p.x + 1.5, p.y, p.z + 1.5, null);
					tnt.setFuse(30);
					r.level.addFreshEntity(tnt);
				}
				w.tick(bb, t);
			};
		}));
		l.add(new Scenario("explosion_under", 260, r -> {
			// TNT right under a walking player: the ground goes away on the server first, the client hears later
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 80, 20);
			b.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.RESISTANCE, 20 * 60, 4));
			Bot.Script w = wander(r, 21);
			b.script = (bb, t) -> {
				if (t == 30 || t == 110 || t == 190) {
					Vec3 p = bb.player.position();
					PrimedTnt tnt = new PrimedTnt(r.level, p.x + 0.3, p.y - 0.9, p.z + 0.2, null);
					tnt.setNoGravity(true);
					tnt.setFuse(t == 110 ? 1 : 12);
					r.level.addFreshEntity(tnt);
				}
				w.tick(bb, t);
			};
		}));
		// the ground goes away under a player over and over (a pickaxe plugin that takes several blocks, a friend
		// digging): the client keeps the old blocks until it hears about it, with and without Anti-ESP holding that back
		l.add(new Scenario("dug_out", 260, r -> dugOut(r, 160, 40, -1, false)));
		l.add(new Scenario("dug_out_esp", 260, r -> dugOut(r, 120, 30, 0, false)));
		l.add(new Scenario("dug_out_esp_hide", 260, r -> dugOut(r, 100, 25, 1, false)));
		l.add(new Scenario("dug_out_esp_crystals", 260, r -> dugOut(r, 150, 40, 2, true)));
		// crystals going off next to a player between pillars, one or two at a time: the push throws them into blocks
		// that are gone on the server but not on their client yet
		l.add(new Scenario("crater", 300, r -> crater(r, 150, 40, -1, 3)));
		l.add(new Scenario("crater_far", 300, r -> crater(r, 260, 60, -1, 4)));
		l.add(new Scenario("crater_esp", 300, r -> crater(r, 120, 30, 1, 5)));
		l.add(new Scenario("teleports", 300, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 100, 30);
			Bot.Script w = wander(r, 9);
			b.script = (bb, t) -> {
				if (t > 0 && t % 50 == 0) {
					Vec3 to = r.v(0.5 + (t % 100 == 0 ? 4 : -4), 0, 0.5 + (t % 150 == 0 ? 3 : -2));
					bb.player.connection.teleport(to.x, to.y, to.z, bb.player.getYRot(), bb.player.getXRot());
				}
				w.tick(bb, t);
			};
		}));
		l.add(new Scenario("effects", 300, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 90, 20);
			Bot.Script w = wander(r, 10);
			b.script = (bb, t) -> {
				if (t == 20) bb.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.SPEED, 200, 1));
				if (t == 60) bb.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.JUMP_BOOST, 100, 1));
				if (t == 100) bb.player.addEffect(new MobEffectInstance(MobEffects.SLOW_FALLING, 60, 0));
				if (t == 170) bb.player.addEffect(new MobEffectInstance(MobEffects.LEVITATION, 20, 0));
				if (t == 220) bb.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.SLOWNESS, 60, 2));
				w.tick(bb, t);
				if (t >= 100 && t < 160) bb.press(true, false, false, false, true, false, true);
			};
		}));
		l.add(new Scenario("eat_walk", 300, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 70, 20);
			b.player.getFoodData().setFoodLevel(10);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BREAD, 16));
			b.script = (bb, t) -> {
				bb.press(true, false, t % 80 > 50, false, t % 23 == 0, false, true);
				bb.yaw += 1.5F;
				if (t % 60 == 10 && !bb.using) bb.useItem(true);
				if (t == 250 && bb.using) bb.release();
			};
		}));
		l.add(new Scenario("use_refused", 260, r -> {
			// eats and blocks where a plugin doesn't allow it (a protected spawn): the client starts anyway, slows down and
			// only stops when it hears about it
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 140, 30);
			b.player.getFoodData().setFoodLevel(10);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BREAD, 16));
			java.util.UUID id = b.uuid;
			org.bukkit.Bukkit.getPluginManager().registerEvent(org.bukkit.event.player.PlayerInteractEvent.class, new org.bukkit.event.Listener() {
			}, org.bukkit.event.EventPriority.LOW, (x, e) -> {
				if (e instanceof org.bukkit.event.player.PlayerInteractEvent i && i.getPlayer().getUniqueId().equals(id)) i.setCancelled(true);
			}, org.bukkit.Bukkit.getPluginManager().getPlugins()[0]);
			Bot.Script w = wander(r, 71);
			int[] slowed = {0};
			b.script = (bb, t) -> {
				w.tick(bb, t);
				if (t == 130) b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.SHIELD));
				if (bb.using) slowed[0]++;
				if (t > 20 && t % 60 < 45) {
					if (!bb.using && t % 4 == 0) bb.useItem(true);
				} else if (bb.using) {
					bb.release();
				}
			};
			r.check(() -> slowed[0] < 40 ? "used for only " + slowed[0] + " ticks" : null);
		}));
		l.add(new Scenario("shield", 240, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.SHIELD));
			b.script = (bb, t) -> {
				bb.press(true, false, false, t % 50 > 30, false, false, true);
				bb.yaw -= 2;
				if (t % 60 == 5 && !bb.using) bb.useItem(true);
				if (t % 60 == 40 && bb.using) bb.release();
			};
		}));
		l.add(new Scenario("elytra", 220, r -> {
			r.fill(-1, 0, -1, 1, 39, 1, Blocks.STONE);
			Bot b = r.bot("", 0.5, 40, 0.5, 0, 60, 15);
			b.player.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.ELYTRA));
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.FIREWORK_ROCKET, 64));
			b.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.RESISTANCE, 20 * 60, 4));
			b.script = (bb, t) -> {
				bb.pitch = t < 60 ? -5 : 15;
				if (t < 20) bb.stop();
				else if (t < 30) bb.press(true, false, false, false, false, false, false);
				else bb.press(false, false, false, false, t == 36 || t == 37, false, false);
				if (t == 45 || t == 90) bb.useItem(false);
				bb.yaw += t > 60 ? 1 : 0;
			};
		}));
		l.add(new Scenario("fly_allowed", 220, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.player.getAbilities().mayfly = true;
			b.player.onUpdateAbilities();
			b.script = (bb, t) -> {
				boolean jump = t == 10 || t == 12 || t > 12 && t < 30;
				if (t < 30) bb.press(false, false, false, false, jump, false, false);
				else if (t < 100) bb.press(true, false, t % 40 > 25, false, false, false, t > 60);
				else bb.press(false, false, false, false, false, true, false);
				bb.yaw += t > 30 && t < 100 ? 2 : 0;
			};
		}));
		l.add(new Scenario("respawn", 240, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 80, 20);
			Bot.Script w = wander(r, 11);
			b.script = (bb, t) -> {
				if (t == 60) bb.player.kill(r.level);
				w.tick(bb, t);
			};
		}));
		l.add(new Scenario("net_stall", 260, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			Bot.Script w = wander(r, 12);
			b.script = (bb, t) -> {
				if (t == 100) bb.stallUntil = System.nanoTime() + 1_200_000_000L;
				w.tick(bb, t);
			};
		}));
		l.add(new Scenario("net_lossy", 300, r -> {
			// loses packets one by one: a pong comes in alone in the middle of a lag spike (flagged Blink on a live server)
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 150, 40);
			Bot.Script w = wander(r, 13);
			b.script = (bb, t) -> {
				if (t == 80 || t == 180) {
					bb.stallUntil = System.nanoTime() + 600_000_000L;
					bb.lonePong = 1;
				}
				w.tick(bb, t);
			};
		}));
		l.add(new Scenario("net_spike_still", 300, r -> {
			// stands around through a 5 second lag spike, then walks on
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 150, 40);
			Bot.Script w = wander(r, 14);
			b.script = (bb, t) -> {
				if (t == 80) bb.stallUntil = System.nanoTime() + 5_000_000_000L;
				if (t < 60 || t > 200) w.tick(bb, t);
				else bb.stop();
			};
		}));
		l.add(new Scenario("mine", 240, r -> {
			r.fill(-1, 0, 2, 1, 2, 4, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_PICKAXE));
			b.script = miner(r, 1);
		}));
		// fast digging that's fine: deepslate with an efficiency V netherite pickaxe takes 3 ticks and the 5 tick wait
		l.add(new Scenario("dig_hold", 300, r -> {
			r.fill(-1, 0, 2, 1, 2, 4, Blocks.DEEPSLATE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 120, 40);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, fast(r, Items.NETHERITE_PICKAXE));
			b.script = digger(r, true, false);
			r.check(() -> broken(r, -1, 0, 2, 1, 2, 4) < 20 ? "only " + broken(r, -1, 0, 2, 1, 2, 4) + " of 27 broken" : null);
		}));
		l.add(new Scenario("dig_click", 300, r -> {
			// clicks the next block right away, still in the wait
			r.fill(-1, 0, 2, 1, 2, 4, Blocks.DEEPSLATE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 120, 40);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, fast(r, Items.NETHERITE_PICKAXE));
			b.script = digger(r, false, true);
			r.check(() -> broken(r, -1, 0, 2, 1, 2, 4) < 20 ? "only " + broken(r, -1, 0, 2, 1, 2, 4) + " of 27 broken" : null);
		}));
		l.add(new Scenario("dig_swap", 300, r -> {
			// swaps to a plain pickaxe between blocks: with high ping it still digs with the old one's efficiency
			r.fill(-1, 0, 2, 1, 2, 4, Blocks.DEEPSLATE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 300, 40);
			b.player.getInventory().setItem(0, fast(r, Items.NETHERITE_PICKAXE));
			b.player.getInventory().setItem(1, new ItemStack(Items.NETHERITE_PICKAXE));
			Bot.Script dig = digger(r, true, false);
			int[] slot = {0};
			b.script = (bb, t) -> {
				if (t >= 20 && t % 24 == 0 && !bb.midDig()) bb.slot(slot[0] = 1 - slot[0]);
				dig.tick(bb, t);
			};
		}));
		l.add(new Scenario("dig_effects", 300, r -> {
			// Haste running out and Mining Fatigue starting while it digs, with high ping
			r.fill(-1, 0, 2, 1, 2, 4, Blocks.DEEPSLATE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 300, 40);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.NETHERITE_PICKAXE));
			Bot.Script dig = digger(r, true, false);
			b.script = (bb, t) -> {
				if (t % 60 == 5) bb.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.HASTE, 400, 1));
				if (t % 60 == 31) bb.player.removeEffect(dev.wardenworks.anticheat.platform.Fx.HASTE);
				if (t % 60 == 43) bb.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.MINING_FATIGUE, 12, 0));
				dig.tick(bb, t);
			};
		}));
		l.add(new Scenario("dig_resume", 160, r -> {
			// looks away halfway through a block, then back with the button held: vanilla finishes the spot it
			// remembers with no new start, once it dug it again from 0
			r.set(0, 0, 2, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_PICKAXE));
			b.script = (bb, t) -> {
				bb.lookAt(r.v(0.5, 0.5, 2));
				if (t == 10) bb.startDig(r.at(0, 0, 2), Direction.NORTH);
				if (t == 14) bb.abortDig();
				if (t == 30) bb.resumeDig();
			};
			r.check(() -> !r.level.getBlockState(r.at(0, 0, 2)).isAir() ? "the stone never got broken" : null);
		}));
		l.add(new Scenario("dig_resume_insta", 160, r -> {
			// stops halfway through an iron block, insta mines a few stones (haste), then holds the button on the
			// iron block again: insta mined blocks don't change the client's dig spot, so it finishes with no start
			r.set(0, 0, 2, Blocks.IRON_BLOCK);
			r.set(1, 0, 2, Blocks.STONE);
			r.set(-1, 0, 2, Blocks.STONE);
			r.set(1, 1, 2, Blocks.STONE);
			r.set(-1, 1, 2, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.NETHERITE_PICKAXE));
			b.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.HASTE, 20 * 60, 19));
			int[][] stones = {{1, 0}, {-1, 0}, {1, 1}, {-1, 1}};
			b.script = (bb, t) -> {
				int k = (t - 20) / 4;
				if (t >= 20 && t < 36 && (t - 20) % 4 == 0) {
					bb.lookAt(r.v(stones[k][0] + 0.5, stones[k][1] + 0.5, 2));
					bb.startDig(r.at(stones[k][0], stones[k][1], 2), Direction.NORTH);
					return;
				}
				if (t < 20 || t >= 40) bb.lookAt(r.v(0.5, 0.5, 2));
				if (t == 10) bb.startDig(r.at(0, 0, 2), Direction.NORTH);
				if (t == 11) bb.abortDig();
				if (t == 44) bb.resumeDig();
			};
			r.check(() -> !r.level.getBlockState(r.at(0, 0, 2)).isAir() ? "the iron block never got broken"
					: !r.level.getBlockState(r.at(1, 0, 2)).isAir() ? "the stones never got insta mined" : null);
		}));
		l.add(new Scenario("dig_gravel", 260, r -> {
			// digs a gravel column by hand: each piece falls into the same spot and gets finished with no new start
			r.fill(0, 0, 2, 0, 4, 2, Blocks.GRAVEL);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.script = (bb, t) -> {
				bb.lookAt(r.v(0.5, 0.5, 2));
				if (t == 10) bb.startDig(r.at(0, 0, 2), Direction.NORTH);
				if (t > 12 && !bb.digging() && r.level.getBlockState(r.at(0, 0, 2)).is(Blocks.GRAVEL)) bb.resumeDig();
			};
			r.check(() -> {
				int left = 0;
				for (int y = 0; y <= 4; y++) if (r.level.getBlockState(r.at(0, y, 2)).is(Blocks.GRAVEL)) left++;
				return left > 2 ? left + " of 5 gravel still there" : null;
			});
		}));
		l.add(new Scenario("place", 200, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.STONE, 64));
			b.script = (bb, t) -> {
				if (t < 10 || t % 6 != 0) return;
				int k = (t - 10) / 6;
				if (k >= 10) return;
				int x = k % 5 - 2, layer = k / 5;
				BlockPos clicked = r.at(x, layer - 1, 2);
				Vec3 at = r.v(x + 0.5, layer, 2.5);
				bb.lookAt(at);
				bb.useOn(clicked, Direction.UP, at);
			};
		}));
		l.add(new Scenario("boat_fall", 160, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			boat(r, b, 8, false);
		}));
		l.add(new Scenario("hit_mob", 260, r -> {
			Cow cow = r.dummy(EntityType.COW, 0.5, 0, 3.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 100, 25);
			b.script = (bb, t) -> {
				bb.lookAt(cow);
				bb.press(bb.eye().distanceTo(cow.position()) > 2.6, false, t % 40 < 20, t % 40 >= 20, false, false, true);
				if (t > 10 && bb.ticksSinceAttack() >= 12 && bb.eye().distanceTo(cow.position().add(0, 0.7, 0)) < 2.8) bb.attack(cow);
			};
		}));
		l.add(new Scenario("hungry_sprint", 200, r -> {
			// too hungry to sprint: holding the sprint key does nothing
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 60, 15);
			b.player.getFoodData().setFoodLevel(5);
			b.script = (bb, t) -> bb.press(t % 50 < 40, false, false, false, t % 31 == 0, false, true);
		}));
		l.add(new Scenario("hungry_worldchange", 300, r -> {
			// too hungry to sprint, then to the Nether and back: the new client player has full food (and sprints)
			// until the server sends the real food again
			net.minecraft.server.level.ServerLevel nether = r.level.getServer().getLevel(net.minecraft.world.level.Level.NETHER);
			org.bukkit.World overBw = bukkitWorld(r.level), netherBw = nether == null ? null : bukkitWorld(nether);
			boolean[] went = new boolean[1];
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 60, 15);
			b.player.getFoodData().setFoodLevel(5);
			b.player.getFoodData().setSaturation(0);
			if (nether != null) {
				// a closed stone tunnel at y 100 (no lava or mobs getting in)
				int x = r.o.getX(), z = r.o.getZ();
				for (int dx = -4; dx <= 4; dx++) {
					for (int dy = 99; dy <= 104; dy++) {
						for (int dz = -22; dz <= 22; dz++) {
							boolean inside = Math.abs(dx) <= 3 && dy >= 101 && dy <= 103 && Math.abs(dz) <= 21;
							nether.setBlock(new BlockPos(x + dx, dy, z + dz), inside ? Blocks.AIR.defaultBlockState() : Blocks.STONE.defaultBlockState(), 2);
						}
					}
				}
			}
			b.script = (bb, t) -> {
				bb.press(true, false, false, false, false, false, true);
				if (bb.player.level() == nether) went[0] = true;
				if (overBw == null || netherBw == null) return;
				org.bukkit.entity.Player me = org.bukkit.Bukkit.getPlayer(bb.player.getUUID());
				if (me == null) return;
				if (t == 40 || t == 170) me.teleport(new org.bukkit.Location(netherBw, r.o.getX() + 0.5, 101, r.o.getZ() - 18.5, 0, 0));
				if (t == 110 || t == 240) {
					Vec3 back = r.v(0.5, 0, -15.5);
					me.teleport(new org.bukkit.Location(overBw, back.x, back.y, back.z, 0, 0));
				}
			};
			r.check(() -> nether == null || overBw == null || netherBw == null ? "no Nether world to go to" : !went[0] ? "never got to the Nether" : null);
		}));
		l.add(new Scenario("blind_sprint", 200, r -> {
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 60, 15);
			b.player.addEffect(new MobEffectInstance(MobEffects.BLINDNESS, 20 * 60, 0));
			b.script = (bb, t) -> bb.press(t % 50 < 40, false, false, false, t % 29 == 0, false, true);
		}));
		l.add(new Scenario("shallow_water", 240, r -> {
			// sprinting through ankle deep water stops the sprint every tick
			r.fill(-2, -1, -12, 2, -1, 12, Blocks.WATER);
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 60, 15);
			b.script = (bb, t) -> {
				bb.press(true, false, false, false, t % 37 == 0, false, true);
				bb.yaw = t % 140 < 70 ? 0 : 180;
			};
		}));
		l.add(new Scenario("shallow_shove", 400, r -> {
			// three players shoving each other around in a tiny shallow pool: running into its wall lifts you 0.3, and a
			// shove decides if you ran into it
			r.fill(-1, -1, -1, 3, 1, 3, Blocks.STONE);
			r.fill(0, 0, 0, 2, 1, 2, Blocks.AIR);
			r.fill(0, -1, 0, 2, -1, 2, Blocks.STONE_SLAB.defaultBlockState().setValue(net.minecraft.world.level.block.SlabBlock.WATERLOGGED, true));
			Bot[] all = {r.bot("a", 0.5, -0.5, 0.5, 0, 50, 10), r.bot("b", 2.5, -0.5, 0.5, 90, 90, 20), r.bot("c", 1.5, -0.5, 2.5, 180, 140, 30)};
			for (int i = 0; i < 3; i++) {
				Bot.Script w = wander(r, 60 + i);
				all[i].script = (bb, t) -> {
					w.tick(bb, t);
					for (Bot o : all) if (o != bb) shovedBy(bb, o);
				};
			}
		}));
		l.add(new Scenario("wall_sprint", 200, r -> {
			// sprinting into a wall stops the sprint
			r.fill(-3, 0, 4, 3, 2, 4, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.script = (bb, t) -> {
				bb.press(t % 60 < 40, t % 60 >= 45, false, false, false, false, true);
				bb.yaw = (t / 60) % 2 == 0 ? 0 : 20;
			};
		}));
		l.add(new Scenario("chest", 260, r -> {
			// walks to a chest, opens it, moves items, closes it and walks off
			r.set(0, 0, 3, Blocks.CHEST);
			if (r.level.getBlockEntity(r.at(0, 0, 3)) instanceof net.minecraft.world.level.block.entity.ChestBlockEntity c) {
				for (int i = 0; i < 6; i++) c.setItem(i, new ItemStack(Items.DIAMOND));
			}
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 70, 20);
			Bot.Script w = wander(r, 31);
			b.script = (bb, t) -> {
				if (t < 20) {
					bb.press(t < 12, false, false, false, false, false, false);
					return;
				}
				if (t == 20) {
					bb.stop();
					Vec3 at = r.v(0.5, 0.875, 3);
					bb.lookAt(at);
					bb.useOn(r.at(0, 0, 3), Direction.NORTH, at);
				}
				if (t > 30 && t < 70 && bb.menuId >= 0 && t % 4 == 0) bb.click((t - 30) / 4 % 6);
				if (t == 75) bb.closeMenu();
				if (t > 80) w.tick(bb, t);
			};
		}));
		l.add(new Scenario("hands", 260, r -> {
			// key orders a vanilla client really sends that look odd: a hotbar key then a hit, F and Q then a hit,
			// starting to dig then the slot going out, clicks in the inventory then closing it and hitting in the same
			// tick, a chest the same way, a bow drawn again the tick after letting go
			Cow cow = r.dummy(EntityType.COW, 0.5, 0, 2.5);
			r.set(2, 0, 2, Blocks.STONE);
			r.set(-2, 0, 2, Blocks.CHEST);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			var inv = b.player.getInventory();
			inv.setItem(0, new ItemStack(Items.IRON_PICKAXE));
			inv.setItem(1, new ItemStack(Items.IRON_SWORD));
			inv.setItem(3, new ItemStack(Items.BOW));
			inv.setItem(4, new ItemStack(Items.TOTEM_OF_UNDYING));
			inv.setItem(9, new ItemStack(Items.ARROW, 16));
			b.script = (bb, t) -> {
				switch (t) {
					case 10 -> {
						bb.slot(1);
						bb.lookAt(cow);
						bb.attack(cow);
					}
					case 30 -> {
						bb.swapHands();
						bb.drop();
						bb.lookAt(cow);
						bb.attack(cow);
					}
					case 50 -> {
						bb.lookAt(r.v(2.5, 0.5, 2));
						bb.startDig(r.at(2, 0, 2), Direction.NORTH);
						bb.slot(0);
					}
					case 80 -> {
						bb.invClick(0, 40, 0, net.minecraft.world.inventory.ClickType.PICKUP);
						bb.invClick(0, 40, 0, net.minecraft.world.inventory.ClickType.PICKUP);
						bb.closeInventory();
						bb.lookAt(cow);
						bb.attack(cow);
					}
					case 100 -> bb.slot(3);
					case 102 -> bb.useItem(true);
					case 120 -> bb.release();
					case 121 -> bb.useItem(true);
					case 140 -> bb.release();
					case 160 -> {
						Vec3 at = r.v(-1.5, 0.5, 2);
						bb.lookAt(at);
						bb.useOn(r.at(-2, 0, 2), Direction.NORTH, at);
					}
					case 175 -> bb.click(0);
					case 180 -> {
						bb.click(0);
						bb.closeMenu();
						bb.lookAt(cow);
						bb.attack(cow);
					}
					default -> {
					}
				}
			};
		}));
		l.add(new Scenario("drops", 160, r -> {
			// dropping items every way a vanilla client does: throwing from the inventory swings the arm first and then
			// sends the click, Q in the world, a carried stack clicked outside, and throwing out of a chest
			r.set(-2, 0, 2, Blocks.CHEST);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			var inv = b.player.getInventory();
			inv.setItem(0, new ItemStack(Items.DIRT, 16));
			inv.setItem(9, new ItemStack(Items.COBBLESTONE, 16));
			inv.setItem(10, new ItemStack(Items.STONE, 16));
			inv.setItem(11, new ItemStack(Items.SAND, 16));
			b.script = (bb, t) -> {
				switch (t) {
					case 10 -> {
						bb.swing();
						bb.invClick(0, 9, 0, net.minecraft.world.inventory.ClickType.THROW);
						bb.swing();
						bb.invClick(0, 9, 1, net.minecraft.world.inventory.ClickType.THROW);
					}
					case 14 -> bb.closeInventory();
					case 20 -> bb.drop();
					case 30 -> bb.invClick(0, 10, 0, net.minecraft.world.inventory.ClickType.PICKUP);
					case 31 -> {
						bb.swing();
						bb.invClick(0, -999, 0, net.minecraft.world.inventory.ClickType.PICKUP);
					}
					case 33 -> {
						bb.swing();
						bb.invClick(0, 11, 0, net.minecraft.world.inventory.ClickType.THROW);
						bb.closeInventory();
					}
					case 50 -> {
						Vec3 at = r.v(-1.5, 0.5, 2);
						bb.lookAt(at);
						bb.useOn(r.at(-2, 0, 2), Direction.NORTH, at);
					}
					case 65 -> {
						// slot 54 + 27 = the hotbar's first slot in a single chest's menu
						bb.swing();
						bb.invClick(bb.menuId, 54, 0, net.minecraft.world.inventory.ClickType.THROW);
					}
					case 70 -> bb.closeMenu();
					default -> {
					}
				}
			};
			r.check(() -> {
				var i = b.player.getInventory();
				if (!i.getItem(9).isEmpty()) return "the cobblestone throws were undone";
				if (!i.getItem(10).isEmpty()) return "the stone clicked outside was undone";
				if (i.getItem(11).getCount() != 15) return "the sand throw was undone";
				if (i.getItem(0).getCount() > 14) return "Q or the chest throw was undone (" + i.getItem(0).getCount() + " dirt left)";
				return null;
			});
		}));
		l.add(new Scenario("nofall_restart", 140, r -> {
			// a real fall while the check starts over (game mode changes): the server must still hurt it on landing
			r.fill(-1, 0, -1, 1, 19, 1, Blocks.STONE);
			Bot b = r.bot("", 0.5, 20, 0.5, 0, 60, 15);
			b.script = (bb, t) -> {
				bb.press(t > 10 && t < 40, false, false, false, false, false, false);
				if (t == 24 || t == 30) bb.player.setGameMode(net.minecraft.world.level.GameType.ADVENTURE);
				if (t == 25 || t == 31) bb.player.setGameMode(net.minecraft.world.level.GameType.SURVIVAL);
			};
			r.check(() -> b.player.getHealth() >= b.player.getMaxHealth() && !b.dead ? "fell 20 blocks and took no damage" : null);
		}));

	}

	// ------------------------------------------------------------ cheaters

	private static void cheats(List<Scenario> l) {
		// flies straight up fast, for a long time: every move must get put back, no matter how many
		l.add(new Scenario("x_flyup", 200, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Fly";
			b.maxRise = 2.0;
			b.script = (bb, t) -> bb.press(t % 40 < 20, false, false, false, false, false, false);
			b.cheats.afterTick = bb -> {
				if (bb.ticks < 10) return;
				SimPlayer s = bb.body.p;
				s.setPos(s.getX(), s.getY() + 1.5, s.getZ());
				s.setDeltaMovement(s.getDeltaMovement().multiply(1, 0, 1));
			};
		}));
		l.add(new Scenario("x_fly", 160, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Fly";
			double[] hold = {Double.NaN};
			b.script = (bb, t) -> bb.press(true, false, false, false, t == 10, false, false);
			b.cheats.afterTick = bb -> {
				if (bb.ticks < 14) return;
				SimPlayer s = bb.body.p;
				if (Double.isNaN(hold[0])) hold[0] = s.getY();
				s.setPos(s.getX(), hold[0], s.getZ());
				s.setDeltaMovement(s.getDeltaMovement().multiply(1, 0, 1));
			};
			b.maxRise = 1.3;
			r.check(() -> b.highTicks > 30 ? "the server let it stay up in the air for " + b.highTicks + " ticks" : null);
		}));
		l.add(new Scenario("x_speed", 160, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Speed";
			b.script = (bb, t) -> {
				bb.press(true, false, false, false, true, false, true);
				bb.yaw += 2;
			};
			b.cheats.afterTick = bb -> {
				if (bb.ticks < 20) return;
				SimPlayer s = bb.body.p;
				s.setPos(s.xo + (s.getX() - s.xo) * 1.35, s.getY(), s.zo + (s.getZ() - s.zo) * 1.35);
			};
		}));
		l.add(new Scenario("x_nofall", 120, r -> {
			r.fill(-1, 0, -1, 1, 19, 1, Blocks.STONE);
			Bot b = r.bot("", 0.5, 20, 0.5, 0, 60, 15);
			b.expect = "Ground";
			b.script = (bb, t) -> bb.press(t > 10 && t < 40, false, false, false, false, false, false);
			b.cheats.groundSpoof = bb -> !bb.body.p.onGround() && bb.body.p.getDeltaMovement().y < -0.2;
			r.check(() -> b.player.getHealth() >= b.player.getMaxHealth() && !b.dead ? "fell 20 blocks and took no damage" : null);
		}));
		l.add(new Scenario("x_highjump", 160, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Fly";
			b.script = (bb, t) -> bb.press(true, false, false, false, t % 20 == 0, false, false);
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (Math.abs(s.getDeltaMovement().y - 0.3332) < 0.01) s.setDeltaMovement(s.getDeltaMovement().x, 0.6, s.getDeltaMovement().z);
			};
			b.maxRise = 1.3;
		}));
		l.add(new Scenario("x_step", 160, r -> {
			for (int i = 0; i < 6; i++) r.fill(-3, 0, 3 + i * 3, 3, 0, 3 + i * 3, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Fly|Speed";
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, false);
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.horizontalCollision && s.onGround()) s.setPos(s.getX(), s.getY() + 1.0, s.getZ() + 0.2);
			};
			b.maxRise = 0.6;
		}));
		l.add(new Scenario("x_spider", 160, r -> {
			r.fill(-2, 0, 2, 2, 12, 2, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Fly";
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, false);
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.horizontalCollision) s.setDeltaMovement(s.getDeltaMovement().x, 0.2, s.getDeltaMovement().z);
			};
			b.maxRise = 1.3;
		}));
		l.add(new Scenario("x_jesus", 200, r -> {
			pool(r, Blocks.WATER.defaultBlockState());
			Bot b = r.bot("", 0.5, 4, -5.5, 0, 60, 15);
			b.expect = "Fly|Movement";
			b.script = (bb, t) -> {
				bb.press(true, false, false, false, false, false, false);
				bb.yaw = t % 120 < 60 ? 0 : 180;
			};
			double top = r.o.getY() + 4;
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.isInWater() && s.getY() < top) {
					s.setPos(s.getX(), top, s.getZ());
					s.setDeltaMovement(s.getDeltaMovement().multiply(1, 0, 1));
				}
			};
			r.check(far(b, 8));
		}));
		l.add(new Scenario("x_jesus_wall", 200, r -> {
			// walks on the water right along a wall, brushing it
			pool(r, Blocks.WATER.defaultBlockState());
			r.fill(6, 4, -6, 6, 6, 6, Blocks.STONE);
			Bot b = r.bot("", 5.7, 4, -5.5, 0, 60, 15);
			b.expect = "Fly|Movement";
			b.script = (bb, t) -> {
				bb.press(true, false, false, false, false, false, false);
				bb.yaw = t % 120 < 60 ? -10 : 190;
			};
			double top = r.o.getY() + 4;
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.isInWater() && s.getY() < top) {
					s.setPos(s.getX(), top, s.getZ());
					s.setDeltaMovement(s.getDeltaMovement().multiply(1, 0, 1));
				}
			};
			r.check(far(b, 8));
		}));
		l.add(new Scenario("x_noslow", 240, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Speed|Sprint";
			b.player.getFoodData().setFoodLevel(10);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BREAD, 16));
			b.cheats.noSlow = true;
			b.script = (bb, t) -> {
				bb.press(true, false, false, false, false, false, true);
				bb.yaw += 1.5F;
				if (t % 50 == 10 && !bb.using) bb.useItem(true);
			};
		}));
		l.add(new Scenario("x_timer", 200, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Timer";
			b.cheats.timerEvery = 4;
			b.script = wander(r, 20);
		}));
		l.add(new Scenario("x_antikb", 260, r -> {
			Bot victim = r.bot("a", 0.5, 0, 0.5, 0, 60, 15);
			victim.expect = "Velocity|Movement|Speed|Fly";
			victim.cheats.antiKb = true;
			Bot hitter = r.bot("b", 0.5, 0, 3.0, 180, 40, 10);
			int[] hurt = {0, 0};
			victim.script = (bb, t) -> {
				bb.lookAt(hitter.player);
				bb.stop();
				if (bb.player.hurtTime > 0 && hurt[1] == 0) hurt[0]++;
				hurt[1] = bb.player.hurtTime;
			};
			hitter.script = hitterScript(victim, false);
			r.check(() -> {
				return hitter.attacksSent == 0 ? "the hitter never hit" : null;
			});
		}));
		l.add(new Scenario("x_antikb_mobs", 260, r -> {
			// ignoring knockback right next to a pile of mobs: their pushes are sideways only
			for (int i = 0; i < 12; i++) r.dummy(EntityType.COW, 1.2, 0, 0.5);
			Bot victim = r.bot("a", 0.5, 0, 0.5, 0, 60, 15);
			victim.expect = "Velocity|Movement|Speed|Fly";
			victim.cheats.antiKb = true;
			Bot hitter = r.bot("b", 0.5, 0, 3.0, 180, 40, 10);
			victim.script = (bb, t) -> {
				bb.lookAt(hitter.player);
				bb.stop();
			};
			hitter.script = hitterScript(victim, false);
		}));
		l.add(new Scenario("cow_crowd", 300, r -> {
			// walking around in a pen full of cows that push you, plus a pile of cows that can't move
			r.fill(-5, 0, -5, 5, 0, -5, Blocks.OAK_FENCE);
			r.fill(-5, 0, 5, 5, 0, 5, Blocks.OAK_FENCE);
			r.fill(-5, 0, -5, -5, 0, 5, Blocks.OAK_FENCE);
			r.fill(5, 0, -5, 5, 0, 5, Blocks.OAK_FENCE);
			r.fill(2, 0, 2, 2, 0, 2, Blocks.OAK_SLAB);
			for (int i = 0; i < 10; i++) {
				var cow = EntityType.COW.create(r.level, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
				Vec3 at = r.v(-3.5 + (i % 4) * 2, 0, -3.5 + (i / 4) * 2.5);
				cow.snapTo(at.x, at.y, at.z, i * 36, 0);
				r.level.addFreshEntity(cow);
			}
			for (int i = 0; i < 8; i++) r.dummy(EntityType.COW, -2.5, 0, 2.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.script = wander(r, 77);
		}));
		l.add(new Scenario("x_omnisprint", 160, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Sprint";
			b.cheats.omniSprint = true;
			b.script = (bb, t) -> {
				bb.press(false, true, t % 40 > 20, false, false, false, true);
			};
			r.check(walkPace(b));
		}));
		l.add(new Scenario("x_antihunger", 200, r -> {
			// sprints and sprint-jumps without ever telling the server, letting go of W now and then (that sends the stop)
			Bot b = r.bot("", 0.5, 0, -25.5, 0, 50, 10);
			b.expect = "Speed|Movement|BadPackets";
			b.cheats.hideSprint = true;
			b.script = (bb, t) -> {
				boolean w = t % 50 < 44;
				bb.press(w, false, false, false, w && t % 12 == 0, false, w);
			};
			r.check(walkPace(b));
		}));
		l.add(new Scenario("x_elytrafly", 240, r -> {
			// glides off a tower, then stops losing height (elytra fly). A legit twin glides next to it.
			Bot legit = glider(r, "l", 10);
			Bot b = glider(r, "", -10);
			b.expect = "Fly|Speed|Movement";
			double[] hold = {Double.NaN};
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (!s.isFallFlying() || bb.ticks < 45) return;
				if (Double.isNaN(hold[0]) || bb.ticks - bb.lastTeleportTick < 3) hold[0] = s.getY();
				s.setPos(s.getX(), hold[0], s.getZ());
				s.setDeltaMovement(s.getDeltaMovement().x, 0, s.getDeltaMovement().z);
			};
			// where the server has each one: distance flown and height, every tick
			java.util.List<double[]> real = path(legit), cheat = path(b);
			r.check(() -> {
				double maxD = real.stream().mapToDouble(a -> a[0]).max().orElse(0);
				for (double[] c : cheat) {
					if (c[0] > maxD + 3) return String.format(java.util.Locale.ROOT, "%s flew %.1f blocks, gliding for real only gets %.1f", b.name, c[0], maxD);
					double y = Double.NaN;
					for (double[] a : real) if (a[0] >= c[0]) {
						y = a[1];
						break;
					}
					if (!Double.isNaN(y) && c[1] > y + 1.5)
						return String.format(java.util.Locale.ROOT, "%s was at y %.1f %.0f blocks out, gliding for real is at %.1f there", b.name, c[1], c[0], y);
				}
				return null;
			});
		}));
		l.add(new Scenario("x_elytraboost", 240, r -> {
			// glides and pushes itself forward with no rockets (elytra boost). A legit twin glides next to it.
			Bot legit = glider(r, "l", 10);
			Bot b = glider(r, "", -10);
			b.expect = "Fly|Speed|Movement";
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (!s.isFallFlying() || bb.ticks < 45) return;
				float yr = bb.yaw * Mth.DEG_TO_RAD;
				s.setDeltaMovement(s.getDeltaMovement().add(-Mth.sin(yr) * 0.1, 0, Mth.cos(yr) * 0.1));
			};
			r.check(() -> b.farthest <= legit.farthest + 6 ? null
					: String.format(java.util.Locale.ROOT, "%s got %.1f blocks away, gliding for real got %.1f", b.name, b.farthest, legit.farthest));
		}));
		l.add(new Scenario("x_entitycontrol", 160, r -> {
			// rides a pig with no saddle and steers it anyway
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Vehicle";
			//#if MC >= 1.21.11
			net.minecraft.world.entity.animal.pig.Pig[] pig = {null};
			//#else
			net.minecraft.world.entity.animal.Pig[] pig = {null};
			//#endif
			b.script = (bb, t) -> {
				if (t == 5) {
					pig[0] = EntityType.PIG.create(r.level, EntitySpawnReason.COMMAND);
					pig[0].snapTo(r.o.getX() + 0.5, r.o.getY(), r.o.getZ() + 0.5, 0, 0);
					pig[0].setNoAi(true);
					r.level.addFreshEntity(pig[0]);
					//#if MC >= 1.21.9
					bb.player.startRiding(pig[0], true, true);
					//#else
					bb.player.startRiding(pig[0], true);
					//#endif
				}
			};
			double[] z = {Double.NaN};
			b.cheats.vehicle = bb -> {
				var v = bb.level().getEntity(bb.vehicleId);
				if (v == null) return null;
				if (Double.isNaN(z[0])) z[0] = v.getZ();
				z[0] += 0.4;
				return new Vec3(v.getX(), v.getY(), z[0]);
			};
			r.check(() -> pig[0] == null ? "no pig" : Math.abs(pig[0].getZ() - (r.o.getZ() + 0.5)) < 2 ? null
					: String.format(java.util.Locale.ROOT, "the pig went %.1f blocks", Math.abs(pig[0].getZ() - (r.o.getZ() + 0.5))));
		}));
		l.add(new Scenario("x_boatfly", 160, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Vehicle";
			boat(r, b, 6, true);
		}));
		l.add(new Scenario("x_reach", 160, r -> {
			Cow cow = r.target(EntityType.COW, 0.5, 0, 5.4);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Reach";
			b.script = (bb, t) -> {
				bb.lookAt(cow);
				if (t > 10 && bb.ticksSinceAttack() >= 12) bb.attack(cow);
			};
			r.check(hits(cow, 0));
		}));
		l.add(new Scenario("x_aim", 160, r -> {
			Cow cow = r.dummy(EntityType.COW, 0.5, 0, 2.6);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Aim";
			b.script = (bb, t) -> {
				bb.yaw = 100;
				bb.pitch = 0;
				if (t > 10 && bb.ticksSinceAttack() >= 12) bb.attack(cow);
			};
		}));
		l.add(new Scenario("x_multi", 160, r -> {
			Cow a = r.target(EntityType.COW, -0.7, 0, 2.3);
			Cow c = r.target(EntityType.COW, 1.7, 0, 2.3);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Multi";
			b.script = (bb, t) -> {
				bb.lookAt(a);
				if (t > 10 && bb.ticksSinceAttack() >= 12) {
					bb.attack(a);
					bb.attack(c);
				}
			};
			r.check(hits(c, 0));
		}));
		l.add(new Scenario("x_noswing", 160, r -> {
			Cow cow = r.dummy(EntityType.COW, 0.5, 0, 2.6);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Swing";
			b.cheats.noSwing = true;
			b.script = (bb, t) -> {
				bb.lookAt(cow);
				if (t > 10 && bb.ticksSinceAttack() >= 12) bb.attack(cow);
			};
		}));
		l.add(new Scenario("x_wallhit", 160, r -> {
			Cow cow = r.target(EntityType.COW, 0.5, 0, 2.9);
			r.fill(-1, 0, 1, 1, 2, 1, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.3, 0, 50, 10);
			b.expect = "Wall";
			b.script = (bb, t) -> {
				bb.lookAt(cow);
				if (t > 10 && bb.ticksSinceAttack() >= 12) bb.attack(cow);
			};
			r.check(hits(cow, 0));
		}));
		l.add(new Scenario("x_ghost", 160, r -> {
			BlockPos far = r.at(0, 0, 300);
			r.level.setChunkForced(far.getX() >> 4, far.getZ() >> 4, true);
			Cow cow = r.target(EntityType.COW, 0.5, 0, 300.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Ghost";
			b.script = (bb, t) -> {
				if (t > 10 && bb.ticksSinceAttack() >= 12) bb.attack(cow);
			};
			r.check(hits(cow, 0));
		}));
		l.add(new Scenario("x_order", 160, r -> {
			Cow cow = r.target(EntityType.COW, 0.5, 0, 2.6);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Order";
			b.script = (bb, t) -> {
				// strafe so there's a move packet every tick for the late hit to follow
				bb.press(false, false, t % 20 < 10, t % 20 >= 10, false, false, false);
				bb.lookAt(cow);
			};
			b.cheats.afterMove = bb -> {
				if (bb.ticks > 10 && bb.ticksSinceAttack() >= 12) bb.attack(cow);
			};
			r.check(hits(cow, 0));
		}));
		l.add(new Scenario("x_fastbreak", 200, r -> {
			r.fill(-1, 0, 2, 1, 2, 4, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Break";
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_PICKAXE));
			b.cheats.breakSpeed = 3;
			Bot.Script mine = miner(r, 1);
			int[] byHalf = {-1};
			b.script = (bb, t) -> {
				mine.tick(bb, t);
				if (t == 100) byHalf[0] = broken(r, -1, 0, 2, 1, 2, 4);
			};
			// an iron pickaxe takes 8 ticks a stone: 90 ticks of digging is 11 at most
			r.check(() -> byHalf[0] > 12 ? "the server let it break " + byHalf[0] + " stone in 90 ticks (legit 11)" : null);
		}));
		// the "donut-speed-mine" Meteor addon: Haste VII on its own screen and no wait between blocks, then each alone
		l.add(new Scenario("x_speedmine", 200, r -> speedMine(r, Blocks.DEEPSLATE, true, 7, true, 10)));
		l.add(new Scenario("x_speedmine_slow", 200, r -> speedMine(r, Blocks.DEEPSLATE, false, 7, true, 6)));
		l.add(new Scenario("x_speedmine_nowait", 200, r -> speedMine(r, Blocks.DEEPSLATE, true, 0, true, 10)));
		l.add(new Scenario("x_speedmine_haste", 200, r -> speedMine(r, Blocks.DEEPSLATE, false, 7, false, 6)));
		l.add(new Scenario("x_speedmine_haste_quick", 200, r -> speedMine(r, Blocks.DEEPSLATE, true, 7, false, 10)));
		l.add(new Scenario("x_nuker", 160, r -> {
			r.fill(-1, 0, 2, 1, 2, 2, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Nuker";
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_PICKAXE));
			b.script = (bb, t) -> {
				if (t % 20 != 10) return;
				bb.lookAt(r.v(0.5, 1.5, 2));
				bb.startDig(r.at(0, 1, 2), Direction.NORTH);
				bb.startDig(r.at(-1, 1, 2), Direction.NORTH);
			};
		}));
		l.add(new Scenario("x_airplace", 160, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Place";
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.STONE, 64));
			b.script = (bb, t) -> {
				if (t % 20 != 10) return;
				Vec3 at = r.v(0.5, 1.5, 2);
				bb.lookAt(at);
				bb.useOn(r.at(0, 1, 2), Direction.NORTH, at);
			};
			r.check(() -> r.level.getBlockState(r.at(0, 1, 2)).isAir() ? null : "the server let it place a block against nothing");
		}));
		l.add(new Scenario("x_badpitch", 120, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "BadPackets";
			b.script = (bb, t) -> {
				bb.press(true, false, false, false, false, false, false);
				if (t > 20) bb.cheats.sendPitch = 95F;
			};
		}));
		l.add(new Scenario("x_doublesprint", 120, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "BadPackets";
			b.cheats.doubleSprint = true;
			b.script = (bb, t) -> bb.press(t % 40 < 30, false, false, false, false, false, true);
		}));
		// ---- cheats that keep going: the server must never let them gain anything
		l.add(new Scenario("x_flyfwd", 160, r -> {
			// creative-style flying forward, a block a tick
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 60, 15);
			b.expect = "Fly|Speed";
			b.maxRise = 1.5;
			fly(b, 1.0, 0, 0);
			r.check(far(b, 5));
		}));
		l.add(new Scenario("x_flyfwd_pause", 160, r -> {
			// the same, but it stops for a moment after every setback like most cheats do
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 0, 0);
			b.expect = "Fly|Speed";
			b.maxRise = 1.5;
			b.cheats.pauseAfterSetback = 8;
			fly(b, 1.0, 0, 0);
			r.check(far(b, 5));
		}));
		l.add(new Scenario("x_hover_pause", 200, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 0, 0);
			b.expect = "Fly";
			b.maxRise = 1.3;
			b.cheats.pauseAfterSetback = 8;
			b.script = (bb, t) -> bb.press(false, false, false, false, t % 30 == 10, false, false);
			fly(b, 0, 0.05, 12);
		}));
		l.add(new Scenario("x_flyabil", 160, r -> {
			// says it's flying every tick and flies like creative
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 50, 10);
			b.expect = "BadPackets|Fly";
			b.maxRise = 1.5;
			b.cheats.sayFlying = true;
			fly(b, 0.6, 0.1, 0);
			r.check(far(b, 5));
		}));
		l.add(new Scenario("x_speed_small", 110, r -> {
			// 10% faster: small, but every bit of it gets taken back
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 60, 15);
			b.expect = "Speed";
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, true);
			speed(b, 1.1, 10);
			r.check(far(b, 10));
		}));
		l.add(new Scenario("x_speed_pulse", 110, r -> {
			// 60% faster, stops after each setback and starts again (like the cheat tried on the test server)
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 0, 0);
			b.expect = "Speed";
			b.cheats.pauseAfterSetback = 8;
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, true);
			speed(b, 1.6, 10);
			r.check(far(b, 10));
		}));
		l.add(new Scenario("x_speed_jump", 110, r -> {
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 50, 10);
			b.expect = "Speed|Fly";
			b.script = (bb, t) -> bb.press(true, false, false, false, true, false, true);
			speed(b, 1.3, 10);
			r.check(far(b, 10));
		}));
		l.add(new Scenario("x_timer_far", 160, r -> {
			// 1.5x timer sprinting forward: the extra ticks must get it nowhere (sprinting legit gets ~45 blocks)
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 50, 10);
			b.expect = "Timer";
			b.cheats.timerEvery = 2;
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, true);
			r.check(far(b, 10));
		}));
		l.add(new Scenario("x_timer_small", 160, r -> {
			// 1.1x timer: slow to show up, but once it does it must not keep the gain
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 50, 10);
			b.expect = "Timer";
			b.cheats.timerEvery = 10;
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, true);
			r.check(pace(b, 0.2806 * 0.6));
		}));
		l.add(new Scenario("x_timer_speed", 160, r -> {
			// timer and speed together, jumping, like the cheat on the test server
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 50, 10);
			b.expect = "Timer|Speed|Fly|Movement";
			b.cheats.timerEvery = 2;
			b.script = (bb, t) -> bb.press(true, false, false, false, true, false, true);
			speed(b, 1.2, 10);
			r.check(far(b, 10));
		}));
		l.add(new Scenario("x_spider_high", 200, r -> {
			// climbs a tall wall like a ladder: must never get higher than a jump
			r.fill(-2, 0, 2, 2, 20, 2, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Fly";
			b.maxRise = 1.3;
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, false);
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.horizontalCollision) s.setDeltaMovement(s.getDeltaMovement().x, 0.2, s.getDeltaMovement().z);
			};
		}));
		l.add(new Scenario("x_spider_pause", 200, r -> {
			// the same, but it waits a bit after every setback
			r.fill(-2, 0, 2, 2, 20, 2, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 0, 0);
			b.expect = "Fly";
			b.maxRise = 1.3;
			b.cheats.pauseAfterSetback = 8;
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, false);
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.horizontalCollision) s.setDeltaMovement(s.getDeltaMovement().x, 0.2, s.getDeltaMovement().z);
			};
		}));
		l.add(new Scenario("x_spider_jump", 200, r -> {
			// jumps again off the wall each time it starts falling, saying it's on the ground
			r.fill(-2, 0, 2, 2, 20, 2, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Fly|Ground";
			b.maxRise = 1.3;
			b.script = (bb, t) -> bb.press(true, false, false, false, t == 5, false, false);
			b.cheats.groundSpoof = bb -> bb.body.p.horizontalCollision;
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.horizontalCollision && s.getDeltaMovement().y < 0) s.setDeltaMovement(s.getDeltaMovement().x, 0.42, s.getDeltaMovement().z);
			};
		}));
		l.add(new Scenario("hidden_cave", 240, r -> {
			// walks around on the roof of a sealed room: Anti-ESP sends the air inside as fake stone
			r.fill(-6, 0, -6, 6, 4, 6, Blocks.STONE);
			r.fill(-5, 1, -5, 5, 3, 5, Blocks.AIR);
			Bot b = r.bot("", 0.5, 5, 0.5, 0, 60, 15);
			Bot.Script w = wander(r, 31);
			b.script = (bb, t) -> {
				w.tick(bb, t);
				// stays on the roof
				if (Math.abs(bb.player.getX() - r.o.getX()) > 4 || Math.abs(bb.player.getZ() - r.o.getZ()) > 4) bb.yaw += 180;
			};
		}));
		l.add(new Scenario("x_spider_cave", 200, r -> {
			// climbs a wall that has a hidden pocket of air inside it, one block behind the face
			r.fill(-2, 0, 2, 2, 20, 4, Blocks.STONE);
			r.fill(-1, 1, 3, 1, 19, 3, Blocks.AIR);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Fly|Movement";
			b.maxRise = 1.3;
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, false);
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.horizontalCollision) s.setDeltaMovement(s.getDeltaMovement().x, 0.2, s.getDeltaMovement().z);
			};
		}));
		l.add(new Scenario("x_spider_slow", 200, r -> {
			// creeps up the wall slowly, a little each tick
			r.fill(-2, 0, 2, 2, 20, 2, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Fly|Movement";
			b.maxRise = 1.3;
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, false);
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.horizontalCollision) s.setDeltaMovement(s.getDeltaMovement().x, 0.0, s.getDeltaMovement().z);
				if (s.horizontalCollision) s.setPos(s.getX(), s.getY() + 0.04, s.getZ());
			};
		}));
		l.add(new Scenario("x_noslow_far", 160, r -> {
			// walks at full speed holding a shield up: using an item is 0.2x walking
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 50, 10);
			b.expect = "Speed|Sprint";
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.SHIELD));
			b.cheats.noSlow = true;
			b.script = (bb, t) -> {
				bb.press(true, false, false, false, false, false, false);
				if (t == 5) bb.useItem(true);
			};
			r.check(pace(b, 0.09));
		}));
		l.add(new Scenario("x_noslow_eat", 200, r -> {
			// eats bread over and over while walking at full speed
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 50, 10);
			b.expect = "Speed|Sprint";
			b.player.getFoodData().setFoodLevel(2);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BREAD, 64));
			b.cheats.noSlow = true;
			b.script = (bb, t) -> {
				bb.press(true, false, false, false, false, false, false);
				if (t > 5 && !bb.using) bb.useItem(true);
			};
			r.check(pace(b, 0.11));
		}));
		l.add(new Scenario("x_noslow_sneak", 160, r -> {
			// sneaks at walking speed (sneaking is 0.3x)
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 50, 10);
			b.expect = "Speed|Sprint|Movement";
			b.script = (bb, t) -> bb.press(true, false, false, false, false, true, false);
			speed(b, 3.0, 10);
			r.check(pace(b, 0.1));
		}));
		l.add(new Scenario("x_blink", 340, r -> {
			// holds every packet for 5 s while sprinting, then lets them all go at once, twice (once could be a connection
			// that dropped: undone, but no flag)
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 30, 0);
			b.expect = "Timer";
			b.script = (bb, t) -> {
				bb.press(true, false, false, false, false, false, true);
				if (t == 40 || t == 180) bb.stallUntil = System.nanoTime() + 5_000_000_000L;
			};
			// 3 s can't be told from lag; past that the held moves get undone (it gets put back)
			r.check(() -> b.teleports == 0 ? "the server took all of its held moves" : null);
		}));
		l.add(new Scenario("x_blink_pong", 220, r -> {
			// holds its moves for 2.5 s but keeps answering pings, so that was no lag
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 30, 0);
			b.expect = "Timer";
			b.pongsPass = true;
			b.script = (bb, t) -> {
				bb.press(true, false, false, false, false, false, true);
				if (t == 40) bb.stallUntil = System.nanoTime() + 2_500_000_000L;
			};
		}));
		l.add(new Scenario("x_airjump", 200, r -> {
			// jumps again in mid-air every time it starts falling
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Fly";
			b.maxRise = 1.3;
			b.script = (bb, t) -> bb.press(false, false, false, false, t == 10, false, false);
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (bb.ticks > 12 && !s.onGround() && s.getDeltaMovement().y < 0) s.setDeltaMovement(s.getDeltaMovement().x, 0.42, s.getDeltaMovement().z);
			};
		}));
		l.add(new Scenario("x_glide", 200, r -> {
			// falls slowly from high up, like a feather (it starts in the air, so there's no safe spot up there)
			Bot b = r.bot("", 0.5, 15, 0.5, 0, 50, 10);
			b.expect = "Fly";
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (!s.onGround() && s.getDeltaMovement().y < -0.05) s.setDeltaMovement(s.getDeltaMovement().x, -0.05, s.getDeltaMovement().z);
			};
			// a real fall takes about 30 ticks to land
			r.check(() -> b.sunk > -12 ? String.format(java.util.Locale.ROOT, "the server let it float: only %.1f down", -b.sunk) : null);
		}));
		l.add(new Scenario("x_safewalk", 160, r -> {
			// walks to the edge of a tower and stops there without sneaking
			r.fill(-1, 0, -1, 1, 5, 1, Blocks.STONE);
			Bot b = r.bot("", 0.5, 6, 0.5, 0, 50, 10);
			b.expect = "Movement";
			b.script = (bb, t) -> bb.press(t > 10, false, false, false, false, false, false);
			double edge = r.o.getZ() + 2.0 + 0.3 - 0.001;
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.getZ() > edge && s.getY() > r.o.getY() + 5.9) {
					s.setPos(s.getX(), s.getY(), edge);
					s.setDeltaMovement(s.getDeltaMovement().x, s.getDeltaMovement().y, 0);
				}
			};
			r.check(() -> b.sunk > -3 ? "the server let it stand at the edge" : null);
		}));
		l.add(new Scenario("x_nuker_insta", 160, r -> {
			// mines instantly (haste and efficiency), breaking every block around instead of the one it looks at
			r.fill(-1, 0, 2, 1, 2, 2, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Nuker|Break";
			ItemStack pick = new ItemStack(Items.NETHERITE_PICKAXE);
			pick.enchant(r.level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT)
					.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.EFFICIENCY), 5);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, pick);
			b.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.HASTE, 20 * 60, 1));
			int[][] around = {{-1, 0}, {1, 0}, {-1, 1}, {1, 1}, {-1, 2}, {0, 2}, {1, 2}, {0, 0}};
			b.script = (bb, t) -> {
				if (t < 10 || t % 4 != 0) return;
				bb.lookAt(r.v(0.5, 1.5, 2));
				for (int[] a : around) bb.startDig(r.at(a[0], a[1], 2), Direction.NORTH);
			};
			r.check(() -> {
				int gone = 0;
				for (int[] a : around) if (r.level.getBlockState(r.at(a[0], a[1], 2)).isAir()) gone++;
				return gone > 0 ? "the server let it break " + gone + " blocks it wasn't looking at" : null;
			});
		}));
		l.add(new Scenario("x_nochunks", 260, r -> {
			// never says it got its chunks, so the server stops sending them, then keeps walking where it has none (a
			// real client sees nothing to stand on there) and speeds off, where the movement check can't follow the blocks
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			// Paper sends chunks without batches and never waits for an ack, so there's nothing to hold back there
			if (SelfTest.PAPER_CHUNKS) {
				b.script = (bb, t) -> bb.press(true, false, false, false, false, false, true);
				return;
			}
			b.expect = "Ground|Speed|Movement";
			b.cheats.noChunkAck = true;
			b.cheats.noChunkFreeze = true;
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, true);
			double[] maxZ = {-1e9};
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				maxZ[0] = Math.max(maxZ[0], bb.player.getZ());
				if (bb.chunksGot.contains(net.minecraft.world.level.ChunkPos.asLong(s.getBlockX() >> 4, s.getBlockZ() >> 4))) return;
				s.setPos(s.getX(), s.getY(), s.getZ() + 0.8);
			};
			r.check(() -> {
				int cx = b.player.getBlockX() >> 4;
				int edge = Integer.MIN_VALUE;
				for (long k : b.chunksGot) if (net.minecraft.world.level.ChunkPos.getX(k) == cx) edge = Math.max(edge, (net.minecraft.world.level.ChunkPos.getZ(k) + 1) * 16);
				if (edge == Integer.MIN_VALUE) return b.name + " never got a chunk";
				return maxZ[0] <= edge + 2.5 ? null
						: String.format(java.util.Locale.ROOT, "%s got to z %.1f, its chunks end at %d", b.name, maxZ[0], edge);
			});
		}));
		l.add(new Scenario("x_clicktp", 160, r -> {
			// jumps 6 blocks forward in one move every so often
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 50, 10);
			b.expect = "Speed|Fly|Movement";
			b.cheats.afterTick = bb -> {
				if (bb.ticks % 20 != 0 || bb.ticks < 20) return;
				SimPlayer s = bb.body.p;
				s.setPos(s.getX(), s.getY(), s.getZ() + 6);
			};
			r.check(far(b, 3));
		}));
		// ---- more cheats, each must get nothing
		l.add(new Scenario("x_fastclimb", 200, r -> {
			// climbs a ladder at 0.3 a tick (legit is about 0.12)
			r.fill(-1, 0, 2, 1, 30, 2, Blocks.STONE);
			r.fill(0, 0, 1, 0, 30, 1, Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.NORTH));
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Fly";
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, false);
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (s.onClimbable() && s.horizontalCollision) s.setDeltaMovement(s.getDeltaMovement().x, 0.3, s.getDeltaMovement().z);
			};
			r.check(() -> b.rose > b.clientTicks * 0.13 + 1.5 ? String.format(java.util.Locale.ROOT, "the server let it climb %.1f in %d ticks", b.rose, b.clientTicks) : null);
		}));
		l.add(new Scenario("x_fastswim", 200, r -> {
			// swims 1.8x as fast under water
			r.fill(-4, -1, -16, 4, 3, 16, Blocks.STONE);
			r.fill(-3, 0, -15, 3, 3, 15, Blocks.WATER);
			Bot b = r.bot("", 0.5, 0, -14.5, 0, 50, 10);
			b.expect = "Speed|Fly|Movement";
			b.player.addEffect(new MobEffectInstance(MobEffects.WATER_BREATHING, 20 * 60, 0));
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, false);
			speed(b, 1.8, 10);
			r.check(pace(b, 0.12));
		}));
		l.add(new Scenario("x_antilevitation", 200, r -> {
			// levitation, but it won't go up
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Fly|Movement";
			b.script = (bb, t) -> {
				if (t == 10) bb.player.addEffect(new MobEffectInstance(MobEffects.LEVITATION, 20 * 30, 0));
			};
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (bb.ticks > 14 && s.getDeltaMovement().y > 0) {
					s.setPos(s.getX(), s.yo, s.getZ());
					s.setDeltaMovement(s.getDeltaMovement().x, 0, s.getDeltaMovement().z);
				}
			};
			r.check(() -> b.rose < 3 ? String.format(java.util.Locale.ROOT, "levitation only got it %.1f up", b.rose) : null);
		}));
		l.add(new Scenario("x_antislowness", 160, r -> {
			// slowness II, walking as if it had none
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 50, 10);
			b.expect = "Speed";
			b.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.SLOWNESS, 20 * 60, 1));
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, false);
			speed(b, 1.43, 10);
			r.check(pace(b, 0.17));
		}));
		l.add(new Scenario("x_reversestep", 160, r -> {
			// walks off a 3 high ledge and snaps straight down
			r.fill(-2, 0, -2, 2, 2, 1, Blocks.STONE);
			Bot b = r.bot("", 0.5, 3, 0.5, 0, 50, 10);
			b.expect = "Movement|Fly";
			b.script = (bb, t) -> bb.press(t > 10, false, false, false, false, false, false);
			double ground = r.o.getY();
			b.cheats.afterTick = bb -> {
				SimPlayer s = bb.body.p;
				if (!s.onGround() && s.getY() > ground + 0.01 && s.getZ() > r.o.getZ() + 2.31) s.setPos(s.getX(), ground, s.getZ());
			};
		}));
		l.add(new Scenario("x_blockreach", 160, r -> {
			// breaks a block 7 blocks away with an instant pickaxe
			r.set(0, 1, 8, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Break";
			instaPick(r, b);
			b.script = (bb, t) -> {
				if (t < 10 || t % 10 != 0) return;
				bb.lookAt(r.v(0.5, 1.5, 8));
				bb.startDig(r.at(0, 1, 8), Direction.NORTH);
			};
			r.check(() -> r.level.getBlockState(r.at(0, 1, 8)).isAir() ? "the server let it break a block 7 away" : null);
		}));
		l.add(new Scenario("x_blockreach_angle", 160, r -> {
			// Reach set to 5: its nearest corner is 4.3 away, but it aims at the far end of the side facing it, 4.9
			// along the look. The client never picks a block farther along its look than its reach.
			r.set(4, 1, 3, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Break";
			instaPick(r, b);
			b.script = (bb, t) -> {
				if (t < 10 || t % 10 != 0) return;
				bb.lookAt(r.v(4.02, 1.9, 3.95));
				bb.startDig(r.at(4, 1, 3), Direction.WEST);
			};
			r.check(() -> r.level.getBlockState(r.at(4, 1, 3)).isAir() ? "the server let it break a block 4.9 away along its look" : null);
		}));
		l.add(new Scenario("x_notrace", 160, r -> {
			// breaks a block through a cow standing in front of it
			r.set(0, 0, 3, Blocks.STONE);
			Cow cow = r.dummy(EntityType.COW, 0.5, 0, 2.0);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Wall";
			instaPick(r, b);
			int[] brokeAt = {-1}, digs = {0}, seen = {-1};
			b.script = (bb, t) -> {
				if (brokeAt[0] < 0 && r.level.getBlockState(r.at(0, 0, 3)).isAir()) brokeAt[0] = t;
				if (seen[0] < 0 && bb.seenAt(cow) != null) seen[0] = t;
				// only a second after it was sent the cow: right when it comes in, the server can't be sure the
				// client sees it there yet (unsure is allowed), and a busy server sends it late
				if (seen[0] < 0 || t - seen[0] < 20 || t % 10 != 0) return;
				bb.lookAt(r.v(0.5, 0.5, 3));
				bb.startDig(r.at(0, 0, 3), Direction.NORTH);
				digs[0]++;
			};
			r.check(() -> r.level.getBlockState(r.at(0, 0, 3)).isAir() ? String.format(java.util.Locale.ROOT,
					"the server let it break a block through a cow (gone by tick %d, %d digs, cow at %s, alive %s)", brokeAt[0], digs[0], cow.position(), cow.isAlive()) : null);
		}));
		l.add(new Scenario("x_hitboxes", 200, r -> {
			// looks just past the cow's side and still hits it
			Cow cow = r.target(EntityType.COW, 0.5, 0, 2.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Aim";
			b.script = (bb, t) -> {
				bb.lookAt(r.v(0.5 + 0.45 + 0.4, 0.7, 2.5));
				if (t > 10 && bb.ticksSinceAttack() >= 12) bb.attack(cow);
			};
			r.check(hits(cow, 1));
		}));
		l.add(new Scenario("x_autoarmor", 160, r -> {
			// hits, then shift clicks a chestplate on in the same tick with no inventory open
			Cow cow = r.dummy(EntityType.COW, 0.5, 0, 2.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Inventory";
			b.player.getInventory().setItem(9, new ItemStack(Items.IRON_CHESTPLATE));
			b.script = (bb, t) -> {
				if (t % 20 != 10) return;
				bb.lookAt(cow);
				bb.attack(cow);
				bb.invClick(0, 9, 0, net.minecraft.world.inventory.ClickType.QUICK_MOVE);
			};
			r.check(() -> b.player.getItemBySlot(EquipmentSlot.CHEST).isEmpty() ? null : "the chestplate got put on");
		}));
		l.add(new Scenario("x_chestswap", 160, r -> {
			// the same with an elytra
			Cow cow = r.dummy(EntityType.COW, 0.5, 0, 2.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Inventory";
			b.player.getInventory().setItem(9, new ItemStack(Items.ELYTRA));
			b.script = (bb, t) -> {
				if (t % 20 != 10) return;
				bb.lookAt(cow);
				bb.attack(cow);
				bb.invClick(0, 9, 0, net.minecraft.world.inventory.ClickType.QUICK_MOVE);
			};
			r.check(() -> b.player.getItemBySlot(EquipmentSlot.CHEST).isEmpty() ? null : "the elytra got put on");
		}));
		l.add(new Scenario("x_offhand", 160, r -> {
			// hits, then puts a golden apple in the offhand in the same tick
			Cow cow = r.dummy(EntityType.COW, 0.5, 0, 2.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Inventory";
			b.player.getInventory().setItem(4, new ItemStack(Items.GOLDEN_APPLE, 4));
			b.script = (bb, t) -> {
				if (t % 20 != 10) return;
				bb.lookAt(cow);
				bb.attack(cow);
				bb.invClick(0, 40, 40, net.minecraft.world.inventory.ClickType.SWAP);
			};
			r.check(() -> b.player.getOffhandItem().isEmpty() ? null : "the apple got into the offhand");
		}));
		l.add(new Scenario("x_badslot", 100, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "BadPackets";
			b.script = (bb, t) -> {
				if (t % 20 == 10) bb.send(new net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket(12));
			};
		}));
		l.add(new Scenario("x_slotspam", 100, r -> {
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "BadPackets";
			b.script = (bb, t) -> {
				if (t > 10) for (int i = 0; i < 4; i++) bb.slot(i % 2 + 1);
			};
		}));
		l.add(new Scenario("x_extramove", 100, r -> {
			// a second movement packet in the same tick
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "BadPackets";
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, false);
			b.cheats.afterMove = bb -> {
				if (bb.ticks > 10 && bb.ticks % 10 == 0)
					bb.send(Bot.pos(bb.body.p.position(), true, false));
			};
		}));
		l.add(new Scenario("x_pingspoof", 100, r -> {
			// answers our pings before they're even sent, to look like it has no lag
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Pong";
			b.script = (bb, t) -> {
				if (t > 10 && t % 20 == 0) bb.send(new net.minecraft.network.protocol.common.ServerboundPongPacket(('W' << 24 | 'W' << 16) | 0xFFF0 + t % 15));
			};
		}));
		l.add(new Scenario("x_packetspam", 100, r -> {
			// floods swings: must get kicked
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 0, 0);
			b.expect = "Flood";
			b.script = (bb, t) -> {
				if (t == 20) for (int i = 0; i < 3000; i++) bb.swing();
			};
			// the self test turns kicks off; a real server kicks for this by default
			r.check(() -> new dev.wardenworks.anticheat.Config().punish.stream().anyMatch(p -> p.check.equals("Flood") && p.violations <= 1 && p.command.startsWith("kick"))
					? null : "a flood doesn't get a kick by default");
		}));
		l.add(new Scenario("x_hungrysprint", 110, r -> {
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 50, 10);
			b.expect = "Speed|Sprint";
			b.player.getFoodData().setFoodLevel(4);
			b.cheats.keepSprint = true;
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, true);
			r.check(walkPace(b));
		}));
		l.add(new Scenario("x_blindsprint", 110, r -> {
			Bot b = r.bot("", 0.5, 0, -15.5, 0, 50, 10);
			b.expect = "Speed|Sprint";
			b.player.addEffect(new MobEffectInstance(MobEffects.BLINDNESS, 20 * 60, 0));
			b.cheats.keepSprint = true;
			b.script = (bb, t) -> bb.press(true, false, false, false, false, false, true);
			r.check(walkPace(b));
		}));
		l.add(new Scenario("x_wallaura", 260, r -> {
			Cow cow = r.target(EntityType.COW, 0.5, 0, 2.9);
			r.fill(-1, 0, 1, 1, 2, 1, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.3, 0, 50, 10);
			b.expect = "Wall";
			b.script = (bb, t) -> {
				bb.lookAt(cow);
				if (t > 10 && bb.ticksSinceAttack() >= 12) bb.attack(cow);
			};
			r.check(hits(cow, 1));
		}));
		l.add(new Scenario("x_aimaura", 260, r -> {
			Cow cow = r.target(EntityType.COW, 0.5, 0, 2.6);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Aim";
			b.script = (bb, t) -> {
				bb.yaw = 100;
				bb.pitch = 0;
				if (t > 10 && bb.ticksSinceAttack() >= 12) bb.attack(cow);
			};
			r.check(hits(cow, 1));
		}));
		l.add(new Scenario("x_noswingaura", 260, r -> {
			Cow cow = r.target(EntityType.COW, 0.5, 0, 2.6);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Swing";
			b.cheats.noSwing = true;
			b.script = (bb, t) -> {
				bb.lookAt(cow);
				if (t > 10 && bb.ticksSinceAttack() >= 12) bb.attack(cow);
			};
			r.check(hits(cow, 1));
		}));
		l.add(new Scenario("x_chestaura", 200, r -> {
			// hits with a chest open, which the vanilla client can't
			Cow cow = r.target(EntityType.COW, 0.5, 0, 2.6);
			r.set(2, 0, 0, Blocks.CHEST);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "BadPackets";
			b.script = (bb, t) -> {
				if (t == 10 && r.level.getBlockEntity(r.at(2, 0, 0)) instanceof net.minecraft.world.level.block.entity.ChestBlockEntity c) bb.player.openMenu(c);
				bb.lookAt(cow);
				if (t > 30 && bb.ticksSinceAttack() >= 12) bb.attack(cow);
			};
			r.check(hits(cow, 0));
		}));
		l.add(new Scenario("x_scaffoldaim", 200, r -> {
			// places blocks while looking the other way
			r.fill(-4, 0, 2, 4, 0, 2, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Place";
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.STONE, 64));
			b.script = (bb, t) -> {
				bb.yaw = 180;
				bb.pitch = 0;
				if (t < 10 || t % 10 != 0 || t > 70) return;
				int x = (t - 10) / 10 - 3;
				bb.useOn(r.at(x, 0, 2), Direction.UP, r.v(x + 0.5, 1.0, 2.5));
			};
			r.check(() -> {
				int placed = 0;
				for (int x = -4; x <= 4; x++) if (!r.level.getBlockState(r.at(x, 1, 2)).isAir()) placed++;
				return placed > 1 ? "placed " + placed + " blocks without looking at them" : null;
			});
		}));
		l.add(new Scenario("x_nofall_restart", 140, r -> {
			// no fall while the check starts over: the ground claims must still be thrown out, and the landing hurt
			r.fill(-1, 0, -1, 1, 19, 1, Blocks.STONE);
			Bot b = r.bot("", 0.5, 20, 0.5, 0, 60, 15);
			b.expect = "Ground";
			b.script = (bb, t) -> {
				bb.press(t > 10 && t < 40, false, false, false, false, false, false);
				if (t == 24 || t == 30) bb.player.setGameMode(net.minecraft.world.level.GameType.ADVENTURE);
				if (t == 25 || t == 31) bb.player.setGameMode(net.minecraft.world.level.GameType.SURVIVAL);
			};
			b.cheats.groundSpoof = bb -> !bb.body.p.onGround() && bb.body.p.getDeltaMovement().y < -0.1;
			r.check(() -> b.player.getHealth() >= b.player.getMaxHealth() && !b.dead ? "no fall worked: fell 20 blocks and took no damage" : null);
		}));
		l.add(new Scenario("x_autototem", 200, r -> {
			// hits, then puts a totem in the offhand in the same tick with no inventory open
			Cow cow = r.dummy(EntityType.COW, 0.5, 0, 2.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Inventory";
			b.player.getInventory().setItem(4, new ItemStack(Items.TOTEM_OF_UNDYING));
			b.script = (bb, t) -> {
				if (t % 20 != 10) return;
				bb.lookAt(cow);
				bb.attack(cow);
				bb.invClick(0, 40, 40, net.minecraft.world.inventory.ClickType.SWAP);
			};
			r.check(() -> b.player.getOffhandItem().is(Items.TOTEM_OF_UNDYING) ? "the totem got into the offhand" : null);
		}));
		l.add(new Scenario("x_autototem_first", 200, r -> {
			// puts a totem in the offhand, then hits in the same tick: the swap has to be undone
			Cow cow = r.dummy(EntityType.COW, 0.5, 0, 2.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Inventory";
			b.player.getInventory().setItem(4, new ItemStack(Items.TOTEM_OF_UNDYING));
			b.script = (bb, t) -> {
				if (t % 20 != 10) return;
				bb.invClick(0, 40, 40, net.minecraft.world.inventory.ClickType.SWAP);
				bb.lookAt(cow);
				bb.attack(cow);
			};
			r.check(() -> b.player.getOffhandItem().is(Items.TOTEM_OF_UNDYING) ? "the totem got into the offhand" : null);
			r.check(() -> b.player.getInventory().countItem(Items.TOTEM_OF_UNDYING) != 1 ? "the totem count changed" : null);
		}));
		l.add(new Scenario("x_attrswap", 200, r -> {
			// slot to the sword, hit, slot back, all in one tick
			Cow cow = r.target(EntityType.COW, 0.5, 0, 2.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Order";
			b.player.getInventory().setItem(1, new ItemStack(Items.IRON_SWORD));
			b.script = (bb, t) -> {
				if (t % 20 != 10) return;
				bb.slot(1);
				bb.lookAt(cow);
				bb.attack(cow);
				bb.slot(0);
			};
			r.check(() -> Run.landed(cow) > 1 ? "kept landing hits after swapping (" + Run.landed(cow) + ")" : null);
		}));
		l.add(new Scenario("x_rebreak", 140, r -> {
			// breaks a block, then "finishes" the same spot again after a new block got there
			r.set(0, 0, 2, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Break";
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_PICKAXE));
			b.script = (bb, t) -> {
				bb.lookAt(r.v(0.5, 0.5, 2));
				if (t == 10) bb.startDig(r.at(0, 0, 2), Direction.NORTH);
				if (t == 40 || t == 70 || t == 100) r.set(0, 0, 2, Blocks.OBSIDIAN);
				if (t == 45 || t == 75 || t == 105) bb.stopDig(r.at(0, 0, 2), Direction.NORTH);
			};
			r.check(() -> !r.level.getBlockState(r.at(0, 0, 2)).is(Blocks.OBSIDIAN) ? "the obsidian got broken instantly" : null);
		}));
		l.add(new Scenario("x_rebreak_abort", 140, r -> {
			// starts on obsidian, stops, and "finishes" the remembered spot right away
			r.set(0, 0, 2, Blocks.OBSIDIAN);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Break";
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_PICKAXE));
			b.script = (bb, t) -> {
				bb.lookAt(r.v(0.5, 0.5, 2));
				if (t == 10) bb.startDig(r.at(0, 0, 2), Direction.NORTH);
				if (t == 12) bb.abortDig();
				if (t == 14 || t == 40 || t == 70) bb.stopDig(r.at(0, 0, 2), Direction.NORTH);
			};
			r.check(() -> !r.level.getBlockState(r.at(0, 0, 2)).is(Blocks.OBSIDIAN) ? "the obsidian got broken instantly" : null);
		}));
		l.add(new Scenario("x_fastbow", 160, r -> {
			// lets go of the bow and draws again in the same tick
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Order";
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BOW));
			b.player.getInventory().setItem(9, new ItemStack(Items.ARROW, 64));
			b.script = (bb, t) -> {
				if (t == 10) bb.useItem(true);
				if (t > 10 && t % 6 == 0) {
					bb.release();
					bb.useItem(true);
				}
			};
			r.check(() -> { int n = r.level.getEntities(EntityType.ARROW, new net.minecraft.world.phys.AABB(r.o).inflate(60), e -> true).size(); return n > 2 ? "the server shot " + n + " arrows for it" : null; });
		}));
		l.add(new Scenario("x_multitask", 160, r -> {
			// breaks blocks while eating
			r.fill(-1, 0, 2, 1, 1, 2, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Busy";
			b.player.getFoodData().setFoodLevel(6);
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BREAD, 16));
			b.script = (bb, t) -> {
				bb.lookAt(r.v(0.5, 0.5, 2));
				if (t % 40 == 10) bb.useItem(true);
				if (t % 40 == 16) bb.startDig(r.at(0, 0, 2), Direction.NORTH);
			};
		}));
		l.add(new Scenario("x_autoblock", 160, r -> {
			// raises the shield, then hits in the same tick
			Cow cow = r.target(EntityType.COW, 0.5, 0, 2.5);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Order";
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_SWORD));
			b.player.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.SHIELD));
			b.script = (bb, t) -> {
				if (t % 20 != 10) return;
				bb.lookAt(cow);
				bb.useItem(false);
				bb.attack(cow);
			};
			r.check(hits(cow, 0));
		}));
		l.add(new Scenario("x_ghosthand", 140, r -> {
			// opens a chest through a wall
			r.set(0, 0, 4, Blocks.CHEST);
			r.fill(-1, 0, 3, 1, 2, 3, Blocks.STONE);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Wall";
			b.script = (bb, t) -> {
				if (t % 20 != 10) return;
				Vec3 at = r.v(0.5, 0.5, 4 + 1 / 16.0);
				bb.lookAt(at);
				bb.useOn(r.at(0, 0, 4), Direction.NORTH, at);
			};
			r.check(() -> b.menuId >= 0 ? "the server opened the chest through the wall" : null);
		}));
		l.add(new Scenario("x_liquid", 120, r -> {
			// places a block against water
			r.set(0, 0, 2, Blocks.WATER);
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "Place";
			b.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.STONE, 64));
			b.script = (bb, t) -> {
				if (t % 20 != 10) return;
				Vec3 at = r.v(0.5, 1.0, 2.5);
				bb.lookAt(at);
				bb.useOn(r.at(0, 0, 2), Direction.UP, at);
			};
			r.check(() -> r.level.getBlockState(r.at(0, 1, 2)).isAir() ? null : "the server let it place a block on water");
		}));
		l.add(new Scenario("x_norotate", 120, r -> {
			// a teleport turns it, it keeps its own rotation
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 60, 15);
			b.expect = "BadPackets";
			b.cheats.noRotate = true;
			b.script = (bb, t) -> {
				if (t == 20 || t == 60) {
					bb.player.connection.teleport(new net.minecraft.world.entity.PositionMoveRotation(bb.player.position(), Vec3.ZERO, 90F, 20F),
							java.util.Set.of());
				}
			};
		}));
		l.add(new Scenario("x_boatspeed", 160, r -> {
			// a boat on land going 0.8 blocks a tick
			Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
			b.expect = "Vehicle";
			boat(r, b, 0, true);
			double[] x = {Double.NaN};
			b.cheats.vehicle = bb -> {
				var v = bb.level().getEntity(bb.vehicleId);
				if (v == null) return null;
				if (Double.isNaN(x[0])) x[0] = v.getX();
				if (bb.vehicleSetTo != null) {
					x[0] = bb.vehicleSetTo.x;
					bb.vehicleSetTo = null;
				}
				x[0] += 0.8;
				return new Vec3(x[0], v.getY(), v.getZ());
			};
			r.check(far(b, 12));
		}));
	}

	/** Records where the server has this bot every tick once it leaves its tower: distance from the start, height. */
	static java.util.List<double[]> path(Bot b) {
		java.util.List<double[]> out = new java.util.ArrayList<>();
		Bot.Script inner = b.script;
		double[] start = {Double.NaN, 0};
		b.script = (bb, t) -> {
			inner.tick(bb, t);
			if (Double.isNaN(start[0])) {
				start[0] = bb.player.getX();
				start[1] = bb.player.getZ();
			}
			double d = Math.sqrt(Mth.square(bb.player.getX() - start[0]) + Mth.square(bb.player.getZ() - start[1]));
			if (t > 30) out.add(new double[] {d, bb.player.getY()});
		};
		return out;
	}

	/** A bot on its own 40 high tower that walks off and glides south with an elytra, no rockets. */
	static Bot glider(Run r, String suffix, int x) {
		r.fill(x - 1, 0, -1, x + 1, 39, 1, Blocks.STONE);
		Bot b = r.bot(suffix, x + 0.5, 40, 0.5, 0, 60, 15);
		b.player.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.ELYTRA));
		b.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.RESISTANCE, 20 * 60, 4));
		b.script = (bb, t) -> {
			bb.pitch = t < 60 ? -5 : 10;
			if (t < 20) bb.stop();
			else if (t < 30) bb.press(true, false, false, false, false, false, false);
			else bb.press(false, false, false, false, t == 36 || t == 37, false, false);
		};
		return b;
	}

	/** After tick 10: flies, moving this much forward and up a tick (sideways along its yaw), never falling. */
	static void fly(Bot b, double forward, double up, int from) {
		double[] hold = {Double.NaN};
		b.cheats.afterTick = bb -> {
			if (bb.ticks < Math.max(10, from)) return;
			SimPlayer s = bb.body.p;
			if (Double.isNaN(hold[0]) || bb.ticks - bb.lastTeleportTick < 3) hold[0] = s.getY();
			hold[0] += up;
			float yr = bb.yaw * Mth.DEG_TO_RAD;
			s.setPos(s.xo - Mth.sin(yr) * forward + (forward == 0 ? s.getX() - s.xo : 0), hold[0], s.zo + Mth.cos(yr) * forward + (forward == 0 ? s.getZ() - s.zo : 0));
			s.setDeltaMovement(0, 0, 0);
		};
	}

	/** After this tick: every move goes this many times as far sideways. */
	static void speed(Bot b, double times, int from) {
		b.cheats.afterTick = bb -> {
			if (bb.ticks < from) return;
			SimPlayer s = bb.body.p;
			s.setPos(s.xo + (s.getX() - s.xo) * times, s.getY(), s.zo + (s.getZ() - s.zo) * times);
		};
	}

	/** The server must never have let it get farther than this from where it joined. */
	static java.util.function.Supplier<String> far(Bot b, double max) {
		return () -> b.farthest > max ? String.format(java.util.Locale.ROOT, "%s got away with it: the server let it get %.1f blocks away (max %.1f)", b.name, b.farthest, max) : null;
	}

	/** A netherite pickaxe with Efficiency V and Haste II: stone breaks the moment it's hit. */
	static void instaPick(Run r, Bot b) {
		ItemStack pick = new ItemStack(Items.NETHERITE_PICKAXE);
		pick.enchant(r.level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT)
				.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.EFFICIENCY), 5);
		b.player.setItemSlot(EquipmentSlot.MAINHAND, pick);
		b.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.HASTE, 20 * 60, 1));
	}

	/** How many of the blocks in this box are air now. */
	static int broken(Run r, int x1, int y1, int z1, int x2, int y2, int z2) {
		int n = 0;
		for (int x = x1; x <= x2; x++)
			for (int y = y1; y <= y2; y++)
				for (int z = z1; z <= z2; z++) if (r.level.getBlockState(r.at(x, y, z)).isAir()) n++;
		return n;
	}

	/** Never farther than this much a tick of real time (20 ticks a second) since it joined: timer gains nothing. */
	static java.util.function.Supplier<String> pace(Bot b, double perTick) {
		return () -> {
			double max = b.clientTicks * perTick + 1.5;
			return b.farthest > max ? String.format(java.util.Locale.ROOT, "%s got away with it: went %.1f blocks in %d real ticks, legit gets %.1f", b.name, b.farthest, b.clientTicks, max) : null;
		};
	}

	/**
	 * Never faster than walking: 0.216 blocks a tick on flat ground, sprinting is 0.281. A sprint cheat either gets
	 * set back or gets its sprint taken away by the server; both end up at walking pace or slower.
	 */
	static java.util.function.Supplier<String> walkPace(Bot b) {
		return () -> {
			double max = b.ticks * 0.22 + 1;
			return b.farthest > max ? String.format(java.util.Locale.ROOT, "%s got away with it: went %.1f blocks in %d ticks, walking gets %.1f", b.name, b.farthest, b.ticks, max) : null;
		};
	}

	static java.util.function.Supplier<String> hits(net.minecraft.world.entity.Mob m, int max) {
		return () -> Run.landed(m) > max ? Run.landed(m) + " hits landed (max " + max + ")" : null;
	}

	// ------------------------------------------------------------ building blocks for scenarios

	/** Entity.push from another player where this client sees it: once from its tick, once from ours. */
	private static void shovedBy(Bot b, Bot other) {
		Vec3 at = b.seenAt(other.player);
		SimPlayer s = b.body.p;
		if (at == null || !other.player.getBoundingBox().move(at.subtract(other.player.position())).intersects(s.getBoundingBox())) return;
		double x = s.getX() - at.x, z = s.getZ() - at.z, f = Math.max(Math.abs(x), Math.abs(z));
		if (f < 0.01) return;
		f = Math.sqrt(f);
		double k = 2 * 0.05 * Math.min(1, 1 / f) / f;
		s.setDeltaMovement(s.getDeltaMovement().add(x * k, 0, z * k));
	}

	/** Crystals going off next to a player who walks between dirt pillars, up to 3 at once. hide: see dugOut. */
	private static void crater(Run r, int ping, int jitter, int hide, long seed) {
		Random rnd = new Random(seed);
		for (int x = -12; x <= 12; x++)
			for (int z = -12; z <= 12; z++)
				if (rnd.nextFloat() < 0.3 && Math.abs(x) + Math.abs(z) > 1) r.fill(x, 0, z, x, rnd.nextInt(3), z, Blocks.DIRT);
		Bot b = r.bot("", 0.5, 0, 0.5, 0, ping, jitter);
		b.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.RESISTANCE, 20 * 60, 4));
		if (hide >= 0) {
			b.esp = new Bot.AntiEsp();
			b.esp.hideTicks = hide;
		}
		Bot.Script w = wander(r, seed);
		b.script = (bb, t) -> {
			w.tick(bb, t);
			if (t < 30 || t % 11 != 0 || t > 270) return;
			for (int n = rnd.nextInt(3); n >= 0; n--) {
				Vec3 at = bb.player.position().add(rnd.nextDouble() * 6 - 3, 0.5 + rnd.nextDouble(), rnd.nextDouble() * 6 - 3);
				BlockPos p = BlockPos.containing(at);
				bb.changes(p.offset(-8, -8, -8), p.offset(8, 8, 8), () -> r.level.explode(null, at.x, at.y, at.z, 6.0F, net.minecraft.world.level.Level.ExplosionInteraction.BLOCK));
			}
		};
	}

	/** Walks around on a stone tower that gets dug out from under it. hide: ticks Anti-ESP hides new holes, -1 for no Anti-ESP. */
	private static void dugOut(Run r, int ping, int jitter, int hide, boolean crystals) {
		r.fill(-12, 0, -12, 12, 30, 12, Blocks.STONE);
		Bot b = r.bot("", 0.5, 31, 0.5, 0, ping, jitter);
		if (hide >= 0) {
			b.esp = new Bot.AntiEsp();
			b.esp.hideTicks = hide;
		}
		Bot.Script w = wander(r, 40 + ping);
		int[] dug = {0};
		b.script = (bb, t) -> {
			w.tick(bb, t);
			if (crystals && t % 3 == 0) {
				// every crystal comes with two more pings
				var c = new net.minecraft.world.entity.boss.enderdragon.EndCrystal(r.level, r.o.getX() + 14.5, r.o.getY() + 1, r.o.getZ() + 14.5);
				r.level.addFreshEntity(c);
				if (t % 6 == 0) r.level.getEntitiesOfClass(net.minecraft.world.entity.boss.enderdragon.EndCrystal.class, c.getBoundingBox().inflate(1), e -> e != c).forEach(net.minecraft.world.entity.Entity::discard);
			}
			if (t < 30 || t % 13 != 0) return;
			BlockPos p = bb.player.blockPosition();
			for (BlockPos q : BlockPos.betweenClosed(p.offset(-1, -2, -1), p.offset(1, -1, 1))) {
				if (q.getY() < r.o.getY() || r.level.getBlockState(q).isAir()) continue;
				bb.change(q, Blocks.AIR.defaultBlockState());
				dug[0]++;
			}
		};
		r.check(() -> dug[0] < 60 ? "only " + dug[0] + " blocks dug" : b.sunk > -10 ? "only fell " + -b.sunk : null);
	}

	/** Walks around like a person: keys change every so often, turns, jumps, sprints, and stays near the middle. */
	static Bot.Script wander(Run r, long seed) {
		Random rnd = new Random(seed);
		int[] next = {0};
		float[] turn = {0};
		boolean[] keys = new boolean[7];
		return (b, t) -> {
			if (t >= next[0]) {
				next[0] = t + 8 + rnd.nextInt(20);
				turn[0] = (rnd.nextFloat() - 0.5F) * 14;
				keys[0] = rnd.nextFloat() < 0.8;
				keys[1] = rnd.nextFloat() < 0.1;
				keys[2] = rnd.nextFloat() < 0.25;
				keys[3] = rnd.nextFloat() < 0.25;
				keys[4] = rnd.nextFloat() < 0.35;
				keys[5] = rnd.nextFloat() < 0.08;
				keys[6] = rnd.nextFloat() < 0.5;
			}
			SimPlayer s = b.body.p;
			Vec3 c = r.v(0.5, 0, 0.5);
			double dx = c.x - s.getX(), dz = c.z - s.getZ();
			boolean home = dx * dx + dz * dz > 100;
			if (home) {
				float want = (float) (Mth.atan2(dz, dx) * Mth.RAD_TO_DEG) - 90.0F;
				b.yaw = Mth.approachDegrees(b.yaw, want, 20);
			} else {
				b.yaw += turn[0];
			}
			b.pitch = Mth.clamp(b.pitch + (rnd.nextFloat() - 0.5F) * 4, -30, 30);
			b.press(keys[0] || home, keys[1] && !home, keys[2], keys[3], keys[4], keys[5], keys[6]);
		};
	}

	/** A pool 11x11 and 4 deep with a stone rim, its top one block above the ground. */
	static void pool(Run r, BlockState fluid) {
		r.fill(-6, 0, -6, 6, 3, 6, Blocks.STONE);
		r.fill(-5, 0, -5, 5, 3, 5, fluid);
	}

	/** A glass tube with a bubble column inside: up over soul sand, down over magma. */
	static void bubbles(Run r, boolean down) {
		r.fill(-1, 0, 1, 1, 8, 3, Blocks.GLASS);
		r.set(0, 0, 2, down ? Blocks.MAGMA_BLOCK : Blocks.SOUL_SAND);
		r.fill(0, 1, 2, 0, 8, 2, Blocks.BUBBLE_COLUMN.defaultBlockState().setValue(BubbleColumnBlock.DRAG_DOWN, down));
		Bot b = r.bot("", 0.5, down ? 9 : 1, 2.5, 0, 60, 15);
		b.player.addEffect(new MobEffectInstance(MobEffects.WATER_BREATHING, 20 * 60, 0));
		b.script = (bb, t) -> {
			if (t > 150) bb.press(false, false, false, false, true, false, false);
			else bb.stop();
		};
	}

	/** Two players fighting. The hitter hits every 12 ticks; the one being hit strafes. */
	static void pvp(Run r, boolean sprintHits, boolean antiKb) {
		Bot a = r.bot("a", 0.5, 0, 0.5, 0, 120, 30);
		Bot b = r.bot("b", 0.5, 0, 3.0, 180, 40, 10);
		a.player.addEffect(new MobEffectInstance(MobEffects.REGENERATION, 20 * 60, 1));
		a.script = (bb, t) -> {
			bb.lookAt(b.player);
			int phase = (t / 25) % 4;
			bb.press(phase == 3, phase == 1, phase == 0, phase == 2, t % 37 == 0, false, false);
		};
		b.script = hitterScript(a, sprintHits);
	}

	/** Two bots that can't be hurt (knockback still lands) fighting each other. */
	static void duel(Run r, int pingA, int jitA, int pingB, int jitB) {
		Bot a = r.bot("a", 0.5, 0, 0.5, 0, pingA, jitA);
		Bot b = r.bot("b", 0.5, 0, 4.5, 180, pingB, jitB);
		for (Bot x : new Bot[] {a, b}) {
			x.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.RESISTANCE, 20 * 60, 4));
			x.player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.DIAMOND_SWORD));
		}
		a.script = duelist(b, 11);
		b.script = duelist(a, 12);
	}

	static Bot.Script duelist(Bot opp, long seed) {
		Random rnd = new Random(seed);
		int[] tap = {0};
		boolean[] left = {rnd.nextBoolean()};
		return (bb, t) -> {
			bb.lookAt(opp.player);
			Vec3 seen = bb.seenAt(opp.player);
			double d = seen == null ? 9 : bb.body.p.position().distanceTo(seen);
			if (t % 23 == 0) left[0] = rnd.nextBoolean();
			boolean ground = bb.body.p.onGround();
			boolean fwd = d > 2.3 && tap[0]-- <= 0, back = d < 1.3;
			boolean jump = ground && d < 4.5 && rnd.nextInt(4) == 0;
			bb.press(fwd, back, left[0], !left[0], jump, false, fwd);
			// crits: hits on the way down, or from the ground
			boolean falling = !ground && bb.body.p.getDeltaMovement().y < 0;
			if (t > 15 && seen != null && d < 3.0 && bb.ticksSinceAttack() >= 11 && (falling || ground)) {
				bb.attack(opp.player);
				tap[0] = 2;
			}
		};
	}

	/** Two bots crystal pvp-ing: obsidian next to the other, a crystal on it, popped, sword hits between. */
	static void cpvp(Run r, int pingA, int jitA, int pingB, int jitB) {
		Bot a = r.bot("a", 0.5, 0, 0.5, 0, pingA, jitA);
		Bot b = r.bot("b", 0.5, 0, 5.5, 180, pingB, jitB);
		for (Bot x : new Bot[] {a, b}) {
			x.player.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.RESISTANCE, 20 * 60, 4));
			x.player.getInventory().setItem(0, new ItemStack(Items.DIAMOND_SWORD));
			x.player.getInventory().setItem(1, new ItemStack(Items.OBSIDIAN, 64));
			x.player.getInventory().setItem(2, new ItemStack(Items.END_CRYSTAL, 64));
		}
		a.script = crystaller(b, 21);
		b.script = crystaller(a, 22);
	}

	static Bot.Script crystaller(Bot opp, long seed) {
		Random rnd = new Random(seed);
		boolean[] left = {false};
		return (bb, t) -> {
			if (t % 100 == 50) {
				bb.player.getInventory().setItem(1, new ItemStack(Items.OBSIDIAN, 64));
				bb.player.getInventory().setItem(2, new ItemStack(Items.END_CRYSTAL, 64));
			}
			Vec3 op = bb.seenAt(opp.player);
			if (op == null) op = opp.player.position();
			double d = bb.body.p.position().distanceTo(op);
			if (t % 19 == 0) left[0] = rnd.nextBoolean();
			boolean ground = bb.body.p.onGround();
			boolean fwd = d > 4.0, back = d < 2.0;
			bb.press(fwd, back, left[0], !left[0], ground && rnd.nextInt(7) == 0, t % 60 > 52, fwd);
			bb.lookAt(opp.player);
			if (t < 15) return;
			var level = bb.level();
			BlockPos feet = BlockPos.containing(op);
			switch (t % 5) {
				case 0 -> {
					// obsidian on the ground next to them
					BlockPos g = feet.offset(rnd.nextInt(3) - 1, -1, rnd.nextInt(3) - 1);
					while (level.getBlockState(g).isAir() && g.getY() > feet.getY() - 4) g = g.below();
					bb.lookAt(new Vec3(g.getX() + 0.5, g.getY() + 1.0, g.getZ() + 0.5));
					var hit = bb.pickBlock();
					if (hit != null && hit.getDirection() == Direction.UP) {
						bb.hold(1);
						bb.useOn(hit);
					}
				}
				case 1, 2 -> {
					// a crystal on obsidian near them
					for (BlockPos p : BlockPos.betweenClosed(feet.offset(-2, -3, -2), feet.offset(2, 1, 2))) {
						if (!level.getBlockState(p).is(Blocks.OBSIDIAN) || !level.getBlockState(p.above()).isAir()) continue;
						if (bb.eye().distanceTo(Vec3.atCenterOf(p)) > 4.0) continue;
						bb.lookAt(new Vec3(p.getX() + 0.5, p.getY() + 1.0, p.getZ() + 0.5));
						var hit = bb.pickBlock();
						if (hit != null && hit.getBlockPos().equals(p) && hit.getDirection() == Direction.UP) {
							bb.hold(2);
							bb.useOn(hit);
							break;
						}
					}
				}
				case 3 -> {
					// pop a crystal it has, when nothing is in front of it
					for (var e : level.getEntities((net.minecraft.world.entity.Entity) null, bb.player.getBoundingBox().inflate(5), e -> e.getType() == EntityType.END_CRYSTAL)) {
						if (bb.seenAt(e) == null) continue;
						bb.lookAt(e);
						Vec3 eye = bb.eye(), end = eye.add(bb.look().scale(3.0));
						var in = e.getBoundingBox().clip(eye, end);
						if (in.isEmpty()) continue;
						var wall = level.clip(new net.minecraft.world.level.ClipContext(eye, in.get(), net.minecraft.world.level.ClipContext.Block.OUTLINE,
								net.minecraft.world.level.ClipContext.Fluid.NONE, bb.body.p));
						if (wall.getType() != net.minecraft.world.phys.HitResult.Type.MISS) continue;
						bb.hold(0);
						bb.attack(e);
						break;
					}
				}
				default -> {
					if (d < 3.0 && bb.ticksSinceAttack() >= 10) {
						bb.hold(0);
						bb.attack(opp.player);
					}
				}
			}
		};
	}

	static Bot.Script hitterScript(Bot target, boolean sprintHits) {
		return (bb, t) -> {
			bb.lookAt(target.player);
			Vec3 seen = bb.seenAt(target.player);
			double d = seen == null ? 9 : bb.body.p.position().distanceTo(seen);
			bb.press(d > 2.4, d < 1.6, false, false, false, false, sprintHits);
			if (t > 10 && bb.ticksSinceAttack() >= 12 && seen != null && d < 3.0) bb.attack(target.player);
		};
	}

	/** Mines the stone in front, block by block, looking at each one. */
	static Bot.Script miner(Run r, int unused) {
		return (bb, t) -> {
			if (t < 10) return;
			for (int z = 2; z <= 4; z++) {
				for (int y = 2; y >= 0; y--) {
					for (int x = -1; x <= 1; x++) {
						BlockPos p = r.at(x, y, z);
						if (r.level.getBlockState(p).isAir()) continue;
						Vec3 face = r.v(x + 0.5, y + 0.5, z);
						if (bb.eye().distanceTo(face) > 4.0) {
							bb.press(true, false, false, false, false, false, false);
							return;
						}
						bb.stop();
						bb.lookAt(face);
						if (!bb.digging()) bb.startDig(p, Direction.NORTH);
						return;
					}
				}
			}
			bb.stop();
		};
	}

	static ItemStack fast(Run r, net.minecraft.world.item.Item tool) {
		ItemStack st = new ItemStack(tool);
		st.enchant(r.level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT)
				.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.EFFICIENCY), 5);
		return st;
	}

	/** Digs through the 3x3x3 in front. {@code hold}: keeps the button down. {@code early}: clicks in the wait too. */
	static Bot.Script digger(Run r, boolean hold, boolean early) {
		return (bb, t) -> {
			bb.stop();
			if (t < 10) return;
			for (int z = 2; z <= 4; z++) {
				for (int y = 2; y >= 0; y--) {
					for (int x = -1; x <= 1; x++) {
						BlockPos p = r.at(x, y, z);
						if (r.level.getBlockState(p).isAir() || bb.brokeLately(p)) continue;
						Vec3 face = r.v(x + 0.5, y + 0.5, z);
						if (bb.eye().distanceTo(face) > 4.0) {
							if (!bb.midDig()) bb.press(true, false, false, false, false, false, false);
							return;
						}
						bb.lookAt(face);
						if (early ? !bb.midDig() : !bb.digging()) {
							if (hold) bb.holdDig(p, Direction.NORTH);
							else bb.startDig(p, Direction.NORTH);
						}
						return;
					}
				}
			}
		};
	}

	/** Speed mining the way the cheat does it: must be flagged, and break no more than {@code most} blocks. */
	static void speedMine(Run r, net.minecraft.world.level.block.Block what, boolean eff, int haste, boolean noWait, int most) {
		r.fill(-1, 0, 2, 1, 2, 4, what);
		Bot b = r.bot("", 0.5, 0, 0.5, 0, 50, 10);
		b.expect = "Break";
		b.player.setItemSlot(EquipmentSlot.MAINHAND, eff ? fast(r, Items.NETHERITE_PICKAXE) : new ItemStack(Items.NETHERITE_PICKAXE));
		b.cheats.selfHaste = haste;
		b.cheats.noDigWait = noWait;
		Bot.Script dig = digger(r, true, false);
		int[] byHalf = {-1};
		b.script = (bb, t) -> {
			dig.tick(bb, t);
			if (t == 100) byHalf[0] = broken(r, -1, 0, 2, 1, 2, 4);
		};
		r.check(() -> byHalf[0] > most ? "the server let it break " + byHalf[0] + " blocks in 90 ticks (legit " + most + ")" : null);
	}

	/** Puts the bot in a boat up in the air. Legit: it falls like a boat does. Cheat: it hangs there. */
	static void boat(Run r, Bot b, int height, boolean fly) {
		double[] st = {Double.NaN, 0, 0, 0};
		double ground = r.o.getY();
		b.script = (bb, t) -> {
			if (t == 5) {
				Boat boat = EntityType.OAK_BOAT.create(r.level, EntitySpawnReason.COMMAND);
				boat.snapTo(r.o.getX() + 0.5, ground + height, r.o.getZ() + 0.5, 0, 0);
				r.level.addFreshEntity(boat);
				//#if MC >= 1.21.9
				bb.player.startRiding(boat, true, true);
				//#else
				bb.player.startRiding(boat, true);
				//#endif
			}
		};
		b.cheats.vehicle = bb -> {
			var v = bb.level().getEntity(bb.vehicleId);
			if (v == null) return null;
			if (Double.isNaN(st[0])) {
				st[0] = v.getX();
				st[1] = v.getY();
				st[2] = v.getZ();
				st[3] = 0;
			}
			if (bb.vehicleSetTo != null) {
				// the client puts its vehicle where the server says and keeps going from there
				st[0] = bb.vehicleSetTo.x;
				st[1] = bb.vehicleSetTo.y;
				st[2] = bb.vehicleSetTo.z;
				bb.vehicleSetTo = null;
			}
			if (fly) {
				st[0] += 0.1;
			} else {
				st[3] -= 0.04;
				st[1] = Math.max(ground, st[1] + st[3]);
				if (st[1] == ground) st[3] = 0;
			}
			return new Vec3(st[0], st[1], st[2]);
		};
	}

	/** The Bukkit world behind a level (CraftWorld.getHandle by reflection: Spigot puts CraftBukkit in a versioned package). */
	static @org.jetbrains.annotations.Nullable org.bukkit.World bukkitWorld(net.minecraft.server.level.ServerLevel level) {
		for (org.bukkit.World w : org.bukkit.Bukkit.getWorlds()) {
			try {
				if (w.getClass().getMethod("getHandle").invoke(w) == level) return w;
			} catch (ReflectiveOperationException ignored) {
			}
		}
		return null;
	}
}
