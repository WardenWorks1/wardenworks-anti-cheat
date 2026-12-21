package dev.wardenworks.anticheat.selftest;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Flags;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Helps a real Minecraft client play a course on this server ({@code -Dwardenworks.realclient=<port>}). The course
 * sends one line at a time: a console command ({@code $p} is the player), or one of ours, starting with a dot. A line
 * starting with a question mark gets an answer, ending with a line that is just a dot.
 */
final class RealServer {
	private RealServer() {
	}

	private static final ConcurrentLinkedQueue<Runnable> todo = new ConcurrentLinkedQueue<>();
	private static final List<String> flags = new ArrayList<>();
	private static final Map<String, Bot> bots = new LinkedHashMap<>();
	private static MinecraftServer server;
	private static int botCount;

	static @Nullable Integer port() {
		return Integer.getInteger("wardenworks.realclient");
	}

	static void start(MinecraftServer s) {
		server = s;
		Flags.testHook = (ac, text) -> {
			Bot b = SelfTest.bots.get(ac.uuid());
			if (b != null) b.flagged(text, ac.clientTicks);
			synchronized (flags) {
				flags.add((b != null ? "BOT " + b.name + " " : "") + "tick " + ac.clientTicks + ": " + text);
			}
		};
		Thread t = new Thread(RealServer::listen, "real client helper");
		t.setDaemon(true);
		t.start();
	}

	private static void listen() {
		try (ServerSocket ss = new ServerSocket(port(), 1, InetAddress.getLoopbackAddress())) {
			while (true) {
				try (Socket c = ss.accept()) {
					BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
					PrintWriter out = new PrintWriter(c.getOutputStream(), true, StandardCharsets.UTF_8);
					for (String line; (line = in.readLine()) != null;) {
						String l = line;
						todo.add(() -> {
							try {
								List<String> answer = run(l);
								if (l.startsWith("?")) {
									answer.forEach(out::println);
									out.println(".");
								}
							} catch (Throwable e) {
								SelfTest.LOG.error("[real] {} failed", l, e);
								if (l.startsWith("?")) out.println(".");
							}
						});
					}
				} catch (java.io.IOException e) {
					SelfTest.LOG.info("[real] the course went away: {}", e.toString());
				}
			}
		} catch (java.io.IOException e) {
			SelfTest.LOG.error("[real] can't listen", e);
		}
	}

	static void tick() {
		for (Runnable r; (r = todo.poll()) != null;) r.run();
		long now = System.nanoTime();
		for (Bot b : new ArrayList<>(bots.values())) {
			try {
				b.runDueTicks(now);
			} catch (Throwable e) {
				SelfTest.LOG.error("[real] bot {} crashed", b.name, e);
				bots.remove(b.name);
				b.leave();
			}
		}
	}

	static @Nullable ServerPlayer player() {
		for (ServerPlayer p : server.getPlayerList().getPlayers()) if (!SelfTest.bots.containsKey(p.getUUID())) return p;
		return null;
	}

	private static List<String> run(String line) {
		ServerPlayer p = player();
		if (line.equals("?here")) return List.of(p == null ? "no" : "yes");
		if (line.equals("?flags")) {
			synchronized (flags) {
				List<String> l = new ArrayList<>(flags);
				flags.clear();
				return l;
			}
		}
		if (p == null) return List.of("no player");
		AcPlayer ac = AntiCheat.of(p.connection);
		if (line.equals("?stats")) {
			var m = ac.movement;
			List<String> l = new ArrayList<>();
			l.add(m.checkedTicks + " " + m.exactTicks + " " + m.excessTicks + " " + m.maxExcess);
			l.addAll(m.allowNotes);
			m.allowNotes.clear();
			m.checkedTicks = m.exactTicks = m.excessTicks = 0;
			m.maxExcess = 0;
			return l;
		}
		if (line.equals("?pos")) return List.of(p.getX() + " " + p.getY() + " " + p.getZ() + " " + p.level().dimension() + " hp " + p.getHealth());
		String[] a = line.split(" ");
		switch (a[0]) {
			case ".food" -> p.getFoodData().setFoodLevel(Integer.parseInt(a[1]));
			case ".mayfly" -> {
				p.getAbilities().mayfly = a[1].equals("on");
				if (!p.getAbilities().mayfly) p.getAbilities().flying = false;
				p.onUpdateAbilities();
			}
			// what a plugin's jump pad or knockback does
			case ".vel" -> p.getBukkitEntity().setVelocity(new org.bukkit.util.Vector(Double.parseDouble(a[1]), Double.parseDouble(a[2]), Double.parseDouble(a[3])));
			// a plugin that keeps teleporting you up by a bit (elevators), rotation kept
			case ".tprel" -> p.getBukkitEntity().teleport(p.getBukkitEntity().getLocation().add(Double.parseDouble(a[1]), Double.parseDouble(a[2]), Double.parseDouble(a[3])));
			case ".event" -> {
				// an entity event from the nearest mob of a type, like a ravager's roar
				Entity e = nearest(p, a[1]);
				if (e != null) p.level().broadcastEntityEvent(e, (byte) Integer.parseInt(a[2]));
			}
			case ".velnear" -> {
				Entity e = nearest(p, a[1]);
				if (e != null) {
					e.setDeltaMovement(Double.parseDouble(a[2]), Double.parseDouble(a[3]), Double.parseDouble(a[4]));
					e.hurtMarked = true;
				}
			}
			case ".wake" -> p.stopSleepInBed(true, true);
			case ".spin" -> p.startAutoSpinAttack(20, 8.0F, p.getMainHandItem());
			case ".reset" -> reset(p);
			case ".bot" -> bot(p, a[1], Double.parseDouble(a[2]), Double.parseDouble(a[3]), Double.parseDouble(a[4]));
			case ".nobots" -> {
				for (Bot b : bots.values()) {
					SelfTest.bots.remove(b.uuid);
					b.leave();
				}
				bots.clear();
			}
			default -> server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(),
					(line.startsWith("?") ? line.substring(1) : line).replace("$p", p.getScoreboardName()));
		}
		return List.of("ok");
	}

	private static @Nullable Entity nearest(ServerPlayer p, String type) {
		Entity best = null;
		for (Entity e : p.level().getEntities(p, p.getBoundingBox().inflate(30))) {
			if (!net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().equals(type)) continue;
			if (best == null || e.distanceToSqr(p) < best.distanceToSqr(p)) best = e;
		}
		return best;
	}

	private static void reset(ServerPlayer p) {
		if (p.gameMode() != GameType.SURVIVAL) p.setGameMode(GameType.SURVIVAL);
		if (p.isPassenger()) p.stopRiding();
		if (p.containerMenu != p.inventoryMenu) p.closeContainer();
		p.removeAllEffects();
		p.getInventory().clearContent();
		p.setHealth(p.getMaxHealth());
		p.getFoodData().setFoodLevel(20);
		p.getFoodData().setSaturation(5);
		p.clearFire();
		p.setTicksFrozen(0);
		p.getAbilities().mayfly = false;
		p.getAbilities().flying = false;
		p.onUpdateAbilities();
		p.inventoryMenu.broadcastChanges();
		if (p.level() != server.overworld()) return;
		List<Entity> old = new ArrayList<>();
		for (Entity e : server.overworld().getAllEntities()) if (!(e instanceof net.minecraft.world.entity.player.Player)) old.add(e);
		old.forEach(Entity::discard);
	}

	// ------------------------------------------------------------ someone to fight

	private static void bot(ServerPlayer target, String what, double x, double y, double z) {
		Bot b = new Bot(server, "w" + botCount++ + what, 60, 15);
		b.join((ServerLevel) target.level(), new Vec3(x, y, z), 180, 0);
		SelfTest.bots.put(b.uuid, b);
		bots.put(b.name, b);
		ServerPlayer p = b.player;
		p.addEffect(new MobEffectInstance(dev.wardenworks.anticheat.platform.Fx.RESISTANCE, 20 * 600, 4));
		switch (what) {
			case "sword", "still" -> give(p, new ItemStack(Items.DIAMOND_SWORD));
			case "axe" -> give(p, new ItemStack(Items.DIAMOND_AXE));
			case "kb" -> give(p, enchanted(Items.DIAMOND_SWORD, "knockback", 2));
			case "rod" -> give(p, new ItemStack(Items.FISHING_ROD));
			case "bow" -> {
				give(p, enchanted(Items.BOW, "punch", 2));
				p.getInventory().setItem(9, new ItemStack(Items.ARROW, 64));
			}
			case "crystal" -> {
				p.getInventory().setItem(0, new ItemStack(Items.DIAMOND_SWORD));
				p.getInventory().setItem(1, new ItemStack(Items.OBSIDIAN, 64));
				p.getInventory().setItem(2, new ItemStack(Items.END_CRYSTAL, 64));
			}
			default -> {
			}
		}
		Random rnd = new Random(botCount);
		boolean[] left = {false};
		b.script = switch (what) {
			case "rod" -> (bb, t) -> {
				Vec3 at = near(bb, target, rnd, left, t, 4, 7);
				bb.lookAt(at.add(0, 1.2, 0));
				// cast, let it hook, pull
				if (t > 20 && t % 24 == 0 || t > 20 && t % 24 == 14) {
					bb.useItem(false);
					bb.swing();
				}
			};
			case "bow" -> (bb, t) -> {
				Vec3 at = near(bb, target, rnd, left, t, 5, 9);
				bb.lookAt(at.add(0, 1.3, 0));
				if (t % 26 == 2) bb.useItem(true);
				if (t % 26 == 24 && t > 26) bb.release();
			};
			case "still" -> (bb, t) -> {
				Vec3 at = bb.seenAt(target);
				if (at != null) bb.lookAt(at.add(0, 1.5, 0));
			};
			default -> (bb, t) -> {
				if (what.equals("crystal")) return;
				Vec3 at = near(bb, target, rnd, left, t, 1.4, 2.4);
				bb.lookAt(at.add(0, 1.2, 0));
				double d = bb.body.p.position().distanceTo(at);
				if (t > 15 && d < 2.8 && bb.ticksSinceAttack() >= (what.equals("axe") ? 21 : 12)) bb.attack(target);
			};
		};
		if (what.equals("crystal")) {
			b.script = crystals(target, rnd, left);
		}
	}

	/** Walks up to the target and strafes around it. Where it sees the target. */
	private static Vec3 near(Bot bb, ServerPlayer target, Random rnd, boolean[] left, int t, double min, double max) {
		Vec3 at = bb.seenAt(target);
		if (at == null) at = target.position();
		double d = bb.body.p.position().distanceTo(at);
		if (t % 23 == 0) left[0] = rnd.nextBoolean();
		boolean ground = bb.body.p.onGround(), fwd = d > max, back = d < min;
		bb.press(fwd, back, left[0], !left[0], ground && rnd.nextInt(8) == 0, false, fwd);
		return at;
	}

	private static Bot.Script crystals(ServerPlayer target, Random rnd, boolean[] left) {
		return (bb, t) -> {
			if (t % 100 == 50) {
				bb.player.getInventory().setItem(1, new ItemStack(Items.OBSIDIAN, 64));
				bb.player.getInventory().setItem(2, new ItemStack(Items.END_CRYSTAL, 64));
			}
			Vec3 op = near(bb, target, rnd, left, t, 2, 4);
			bb.lookAt(op.add(0, 1.2, 0));
			if (t < 15) return;
			var level = bb.level();
			BlockPos feet = BlockPos.containing(op);
			switch (t % 6) {
				case 0, 2 -> {
					BlockPos g = feet.offset(rnd.nextInt(3) - 1, -1, rnd.nextInt(3) - 1);
					while (level.getBlockState(g).isAir() && g.getY() > feet.getY() - 4) g = g.below();
					bb.lookAt(new Vec3(g.getX() + 0.5, g.getY() + 1.0, g.getZ() + 0.5));
					var hit = bb.pickBlock();
					if (hit == null || hit.getDirection() != net.minecraft.core.Direction.UP) return;
					boolean obsidian = level.getBlockState(hit.getBlockPos()).is(net.minecraft.world.level.block.Blocks.OBSIDIAN);
					bb.hold(obsidian ? 2 : 1);
					bb.useOn(hit);
				}
				case 4 -> {
					Entity c = null;
					for (Entity e : level.getEntities(bb.player, bb.player.getBoundingBox().inflate(4))) {
						if (e instanceof net.minecraft.world.entity.boss.enderdragon.EndCrystal && bb.seenAt(e) != null) c = e;
					}
					if (c == null) return;
					bb.lookAt(c);
					if (bb.eye().distanceTo(c.position().add(0, 1, 0)) > 2.9) return;
					var hit = bb.pickBlock();
					if (hit != null) return;
					bb.attack(c);
				}
				default -> {
				}
			}
		};
	}

	private static void give(ServerPlayer p, ItemStack s) {
		p.setItemSlot(EquipmentSlot.MAINHAND, s);
	}

	private static ItemStack enchanted(net.minecraft.world.item.Item item, String ench, int level) {
		ItemStack s = new ItemStack(item);
		var reg = server.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT);
		//#if MC >= 1.21.11
		var key = net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.ENCHANTMENT, net.minecraft.resources.Identifier.withDefaultNamespace(ench));
		//#else
		var key = net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.ENCHANTMENT, net.minecraft.resources.ResourceLocation.withDefaultNamespace(ench));
		//#endif
		s.enchant(reg.getOrThrow(key), level);
		return s;
	}
}
