package dev.wardenworks.anticheat.checks;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.Check;
import java.util.ArrayList;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Placing and breaking. Reach, wrong face, airplace, nuker and fast break are known when the packet arrives and get
 * cancelled (the client gets the real blocks back). Whether the look ray really hits the block needs this tick's
 * rotation, so it's only known after the click went through. Then every break and click gets refused for a while (see
 * Lock), and they still get checked in the meantime.
 */
public final class Blocks {
	/** A click to check against the tick's rotation, with the walls that stood between the eyes and the block then. */
	private record Aimed(BlockPos pos, Vec3 at, boolean exact, Vec3[] eyes, double range, String what, java.util.List<AABB> walls, boolean walled, AABB box) {
	}

	/** A block that breaks the moment it's started, held until this tick's rotation shows it was looked at. */
	private record Pending(BlockPos pos, Direction face, int seq, Aimed aim) {
	}

	private final AcPlayer ac;
	private final ArrayList<Aimed> aimed = new ArrayList<>(2);
	private @org.jetbrains.annotations.Nullable Pending pending;

	/** The block being broken (survival), when it started (client tick), and the fastest break speed seen. */
	private BlockPos digPos;
	private long digStart;
	private float digRate;
	/** Ticks the client waits after finishing a block before it digs on (MultiPlayerGameMode.destroyDelay). */
	private static final int DIG_WAIT = 5;
	/** The client tick it last finished a block at. */
	private long finished = Long.MIN_VALUE / 2;
	/** Main hand swings since it last started a block. */
	private int swings;
	/** Goes up with every block that broke a tick too fast, down with every normal one. */
	private double quick;
	/** Refuses breaking and clicking blocks. */
	private final Lock lock = new Lock();
	/** The block the client last started breaking and hasn't finished or stopped. */
	private BlockPos startPos;
	/**
	 * Spots the client may still remember breaking (MultiPlayerGameMode.destroyBlockPos), newest first, and the client
	 * tick it counts up from 0 there. It keeps that spot after stopping or finishing, and when it points at it again
	 * (it fell into its own hole, gravel dropped in) it finishes it without a new start, once it dug it again.
	 */
	// The client keeps its dig spot until it starts a block it doesn't break right away: insta mined blocks in
	// between leave it alone, so it can come back and finish an old spot with no new start. With only 2 spots, a few
	// insta mined stones (haste) pushed it out and that flagged Instant Rebreak. Finishing one still takes a full dig.
	private static final int MEM = 16;
	private final BlockPos[] memPos = new BlockPos[MEM];
	private final long[] memFrom = new long[MEM];
	/** It finished this one, so the client has air there until we send it something else. */
	private final boolean[] memDone = new boolean[MEM];
	/** The dig it stopped last, when, and since when it had been digging that. */
	private BlockPos abortPos;
	private long abortTick = -1, abortFrom;

	public Blocks(AcPlayer ac) {
		this.ac = ac;
		haste = new Lagged(ac, 0);
		fatigue = new Lagged(ac, 1);
		efficiency = new Lagged(ac, 0);
		breakSpeed = new Lagged(ac, 1);
	}

	/** How long this client waits then. Since 26.4 it doesn't when it clicks another block. */
	private int digWait() {
		return ac.plays(778) ? 0 : DIG_WAIT;
	}

	/** {@code refused}: another check already turned it down. Returns true to drop the packet. */
	public boolean action(ServerboundPlayerActionPacket p, boolean refused) {
		switch (p.getAction()) {
			case START_DESTROY_BLOCK, STOP_DESTROY_BLOCK, ABORT_DESTROY_BLOCK -> ac.movement.restoreGround();
			default -> {
			}
		}
		if (p.getAction() == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK) {
			ac.acts();
			ac.bots.dig(p.getPos(), false);
		} else if (p.getAction() == ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK) ac.bots.dig(p.getPos(), true);
		boolean drop = actionChecks(p, refused);
		// the client changes these blocks itself; marked after the checks, so they don't skip this very click
		if (p.getAction() == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK
				|| p.getAction() == ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK) {
			ac.world.predicting(p.getPos(), p.getSequence(), 1);
			ac.world.changedFrom(p.getPos(), p.getSequence(), ac.combat.clientSpot());
		}
		return drop;
	}

	private boolean actionChecks(ServerboundPlayerActionPacket p, boolean refused) {
		BlockPos pos = p.getPos();
		AcPlayer.Group g = ac.group;
		switch (p.getAction()) {
			case START_DESTROY_BLOCK -> {
				BlockPos was = startPos;
				startPos = pos;
				swings = 0;
				g.pastDrop = "breaking a block";
				if (ac.keyAction("breaking a block") || ac.outOfOrder("start breaking") || ac.inMenu("started breaking a block")) return refuse(pos, p.getSequence(), null);
				// finishing a block is the last thing the keys do in a tick: the next one starts next tick at the soonest
				if (g.stoppedDigging && ac.wrongOrder("Fast Break", "started breaking a block right after finishing one in the same tick")) {
					return refuse(pos, p.getSequence(), null);
				}
				if (ac.movement.surelyUsing() && ac.flag(Check.BUSY, "Multitask", 1, "started breaking a block while using " + ac.player().getUseItem().getHoverName().getString())) {
					return refuse(pos, p.getSequence(), null);
				}
				ac.group.startDigs++;
				if (ac.group.startDigs == 1) ac.group.firstDig = pos.asLong();
				else if (ac.group.firstDig != pos.asLong() && ac.flag(Check.NUKER, 1, "started breaking two blocks in one tick")) {
					return refuse(pos, p.getSequence(), null);
				}
				String bad = reachAndFace(pos, p.getDirection(), null);
				if (bad != null && ac.flag(Check.BREAK, blockType(bad), 1, bad)) return refuse(pos, p.getSequence(), null);
				ServerPlayer pl = ac.player();
				// nothing there to break, vanilla turns it down without loading the chunk
				if (!pl.level().isLoaded(pos)) return false;
				if (!ac.mightBeCreative() && !pl.getAbilities().instabuild) {
					digPos = refused ? null : pos;
					digStart = ac.clientTicks;
					digRate = rate(pos);
					// A block that breaks right away leaves the client's remembered spot alone, and the progress on it too:
					// it only says it stopped (MultiPlayerGameMode.startDestroyBlock). Digging debris and slipping onto
					// netherrack for a moment flagged Instant Rebreak.
					if (abortPos != null && abortTick == ac.clientTicks && digRate >= 1) remember(abortPos, abortFrom);
					if (airRate(pos) < 1) remember(pos, ac.clientTicks);
				}
				if (refused) return true;
				Vec3[] eyes = ac.combat.blockEyes(pl);
				Aimed aim = new Aimed(pos, Vec3.atCenterOf(pos), false, eyes, pl.blockInteractionRange(), "started breaking", walls(eyes, pos), false, digBox(dev.wardenworks.anticheat.platform.V.level(pl), pos));
				aimed.add(aim);
				if (locked()) return refuse(pos, p.getSequence(), null);
				// A block that breaks right away would be gone before this tick's rotation comes (it's sent after the
				// keys). So it waits for it: a few ms, the same tick. Others only break on the finish, checked by then.
				BlockState st = pl.level().getBlockState(pos);
				if (!st.isAir() && (pl.getAbilities().instabuild || st.getDestroyProgress(pl, pl.level(), pos) >= 1.0F)) {
					if (pending != null) refuse(pending.pos, pending.seq, null);
					pending = new Pending(pos, p.getDirection(), p.getSequence(), aim);
					return true;
				}
				return false;
			}
			case STOP_DESTROY_BLOCK -> {
				BlockPos started = startPos;
				startPos = null;
				boolean again = g.stoppedDigging;
				g.stoppedDigging = true;
				// After a finished block the client waits 5 ticks before it digs again, no matter if the button is held
				// or clicked again: it can start the next block, but the progress only moves after that. So this is the
				// most ticks it can have dug. Counted even when we refuse the block, the client waits all the same.
				long room = ac.clientTicks - finished - digWait();
				if (!ac.mightBeCreative()) finished = ac.clientTicks;
				g.pastDrop = "breaking a block";
				if (ac.keyAction("breaking a block") || ac.outOfOrder("finish breaking") || ac.inMenu("broke a block") || locked()) {
					return refuse(pos, p.getSequence(), null);
				}
				if (refused) {
					remember(pos, ac.clientTicks + digWait());
					memDone[0] = true;
					return true;
				}
				// The client only finishes the block it started, or a spot it remembers once it dug it again from 0.
				// The server breaks a "finish" for the last block it was breaking right away, so finishing an old spot
				// again too soon breaks whatever got placed there since.
				if ((started == null || !started.equals(pos)) && !ac.mightBeCreative() && !ac.mightBeSpectator()) {
					int i = mem(pos);
					String bad = null;
					double more = ac.bed == null ? 1 : ac.bed.digRoom(dev.wardenworks.anticheat.platform.V.level(ac.player()).getBlockState(pos));
					if (more <= 0) {
						// its version may have some other block there
					} else if (i < 0) {
						bad = "finished breaking a block it never started";
					} else {
						double r = rate(pos) * boost(pos, memFrom[i]) * more;
						long ticks = Math.min(ac.clientTicks - memFrom[i] + 1, room);
						if ((ticks + 1) * (double) r < 1 - 1e-4) {
							bad = "finished a block it came back to in " + Math.max(ticks, 0) + " ticks, needs " + (int) Math.ceil(1 / Math.max(r, 1e-6));
						}
					}
					if (bad != null && ac.flag(Check.BREAK, "Instant Rebreak", 1, bad)) {
						// it starts over from 0 after any finish, also one we turn down
						if (i >= 0) {
							remember(pos, ac.clientTicks + digWait());
							memDone[0] = true;
						}
						return refuse(pos, p.getSequence(), null);
					}
				}
				// finishing waits 5 ticks before it digs the same spot again
				remember(pos, ac.clientTicks + digWait());
				memDone[0] = true;
				if (again && ac.wrongOrder("Fast Break", "finished two blocks in one tick")) return refuse(pos, p.getSequence(), null);
				if (ac.movement.surelyUsing() && ac.flag(Check.BUSY, "Multitask", 1, "broke a block while using " + ac.player().getUseItem().getHoverName().getString())) {
					return refuse(pos, p.getSequence(), null);
				}
				if (digPos == null || !digPos.equals(pos) || ac.mightBeCreative()) return false;
				double best = Math.max(digRate, rate(pos)) * boost(pos, digStart);
				long held = ac.clientTicks - digStart + 1, ticks = Math.min(held, room);
				BlockPos was = digPos;
				digPos = null;
				int need = (int) Math.ceil((1 - 1e-4) / Math.max(best, 1e-6));
				// the client adds its break speed once per tick and finishes at 100%; one tick of slack for lag in effects
				if ((ticks + 1) * best < 1 - 1e-4) {
					String type = "Fast Break", detail;
					if ((held + 1) * best < 1 - 1e-4) {
						detail = "broke a block in " + held + " ticks, needs " + need;
						// as fast as Haste it doesn't have: a cheat that gives itself Haste on its own screen (the server never
						// sees that, only the digging). Haste from a beacon or a conduit is on the server, so it's in the speed.
						int has = (int) haste.best(digStart, hasteNow());
						int h = hasteFits(held, best, has);
						if (ac.player().hasEffect(dev.wardenworks.anticheat.platform.Fx.MINING_FATIGUE)) {
							type = "Anti Fatigue";
						} else if (h > 0) {
							type = "Haste";
							detail += " (as fast as Haste " + ROMAN[h] + ", it " + (has > 0 ? "only has Haste " + ROMAN[Math.min(has, MAX_HASTE)] : "has no Haste") + ")";
						}
					} else {
						detail = "broke the next block " + (room + digWait()) + " ticks after the last one, needs " + (need + digWait()) + " (skipped the wait between blocks)";
					}
					if (ac.flag(Check.BREAK, type, 1, detail)) return refuse(was, p.getSequence(), null);
					return false;
				}
				// That slack is a lot on a block that only takes a few ticks, so only a block or two get it. Starting a
				// block with the button held doesn't dig yet that tick, a new click does. Every tick it digs swings the
				// arm once, and a new click once more, so the swings tell which it was.
				long dug = swings > 0 ? Math.min(ticks, Math.max(swings, ticks - 1)) : ticks;
				if (dug >= need) {
					quick = Math.max(0, quick - 0.5);
				} else if (++quick >= 3) {
					quick = 2;
					if (ac.flag(Check.BREAK, "Fast Break", 1, "keeps breaking blocks a tick too fast, this one in " + dug + ", needs " + need)) return refuse(was, p.getSequence(), null);
				}
				return false;
			}
			case ABORT_DESTROY_BLOCK -> {
				// (nothing goes on this one: newer versions and some mods stop a dig between ticks, like when a screen opens)
				ac.outOfOrder("stop breaking");
				if (digPos != null && digPos.equals(pos)) digPos = null;
				if (startPos != null && startPos.equals(pos)) startPos = null;
				// it stops at 0 and keeps the spot (unless it went on to one that breaks right away, see above)
				if (!ac.mightBeCreative()) {
					int i = mem(pos);
					abortPos = pos.immutable();
					abortTick = ac.clientTicks;
					abortFrom = i >= 0 ? memFrom[i] : ac.clientTicks;
					remember(pos, ac.clientTicks);
				}
				return false;
			}
			case RELEASE_USE_ITEM -> {
				ac.movement.released();
				ac.outOfOrder("let go of an item");
				boolean drop = ac.keyAction("letting go of an item");
				g.released = true;
				g.slotFixed = g.pastDrop = "letting go of an item";
				return drop;
			}
			//#if MC >= 1.21.11
			case STAB -> {
				boolean drop = ac.combat.stab();
				drop = ac.keyAction("stabbing") || ac.outOfOrder("spear stab") || ac.inMenu("stabbed") || drop;
				g.slotFixed = g.pastDrop = "stabbing";
				return drop;
			}
			//#endif
			default -> {
				// dropping and swapping hands: only from the keys, never with a screen open, and before any hit, use
				// or digging in the same tick (Minecraft.handleKeybinds)
				boolean swap = p.getAction() == ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND;
				String what = swap ? "swapping hands" : "dropping an item";
				boolean drop = ac.keyAction(what) || ac.outOfOrder("item action") || ac.inMenu(swap ? "swapped hands" : "dropped an item");
				if (!drop && g.pastDrop != null) drop = ac.wrongOrder(swap ? "Offhand" : "Packet Order", what + " right after " + g.pastDrop + " in the same tick");
				if (!drop && swap && g.dropped) drop = ac.wrongOrder("Offhand", "swapped hands right after dropping an item in the same tick");
				if (!swap) g.dropped = true;
				if (drop) ac.player().containerMenu.sendAllDataToRemote();
				return drop;
			}
		}
	}

	/** Returns true to drop the packet. */
	public boolean useItemOn(ServerboundUseItemOnPacket p) {
		BlockHitResult hit = p.getHitResult();
		ac.acts();
		if (ac.player().getItemInHand(p.getHand()).getItem() instanceof net.minecraft.world.item.BlockItem) ac.bots.place(hit);
		boolean drop = useItemOnChecks(p);
		ac.world.predicting(hit.getBlockPos().relative(hit.getDirection()), p.getSequence(), 1);
		ac.world.predicting(hit.getBlockPos(), p.getSequence(), 0);
		ac.world.changedFrom(hit.getBlockPos(), p.getSequence(), ac.combat.clientSpot());
		return drop;
	}

	private boolean useItemOnChecks(ServerboundUseItemOnPacket p) {
		BlockHitResult hit = p.getHitResult();
		BlockPos pos = hit.getBlockPos();
		if (useOrder("clicking a block") || ac.outOfOrder("place or use a block") || ac.inMenu("clicked a block")) return refuse(pos, p.getSequence(), hit.getDirection());
		ServerPlayer pl = ac.player();
		ServerLevel level = dev.wardenworks.anticheat.platform.V.level(pl);
		String bad = reachAndFace(pos, hit.getDirection(), hit);
		// it ran into a block here a moment ago that the server doesn't have: it gets told again that there's none, that's all
		if (bad == null && ac.world.hasGhost(pos) && level.isLoaded(pos) && level.getBlockState(pos).isAir()) return refuse(pos, p.getSequence(), hit.getDirection());
		// (a block that only just went, like one of the nine a big pickaxe takes, can still be there on their screen)
		if (bad == null && !ac.world.unsure(pos) && !ac.world.settled(pos) && level.isLoaded(pos)) {
			BlockState s = level.getBlockState(pos);
			if (s.getShape(level, pos, CollisionContext.of(pl)).isEmpty() && !dev.wardenworks.anticheat.world.ClientWorld.antiEspFakes(pl, pos)) {
				// the look ray goes through water and lava like air
				bad = !s.getFluidState().isEmpty() && s.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock
						? "clicked " + s.getBlock().getName().getString() + " (liquid interact)"
						: "clicked " + (s.isAir() ? "air" : s.getBlock().getName().getString()) + " (airplace)";
			}
		}
		if (bad != null && ac.flag(Check.PLACE, blockType(bad), 1, bad)) return refuse(pos, p.getSequence(), hit.getDirection());
		Vec3[] eyes = ac.combat.blockEyes(pl);
		java.util.List<AABB> walls = walls(eyes, pos);
		// The clicked spot is where the look ray hit, whatever the rotation: a wall on the line from every eye to it
		// is known right now, so the click is stopped before it opens or places anything.
		boolean walled = !pl.isPassenger() && ac.combat.pistonPush() == 0 && behindWall(eyes, hit.getLocation(), walls);
		aimed.add(new Aimed(pos, hit.getLocation(), true, eyes, pl.blockInteractionRange(), "clicked a block", walls, walled, new AABB(pos)));
		if (walled && ac.flag(Check.WALL, "Ghost Hand", 1, "clicked a block through a wall")) {
			lock();
			return refuse(pos, p.getSequence(), hit.getDirection());
		}
		return locked() && refuse(pos, p.getSequence(), hit.getDirection());
	}

	/** Is it in the middle of breaking a block? */
	public boolean digging() {
		return startPos != null || digPos != null;
	}

	private boolean locked() {
		return lock.on(ac.clientTicks) || ac.bots.holds() || ac.skipsTeleport();
	}

	private void lock() {
		lock.add(ac.clientTicks, Lock.SHORT);
	}

	/** Returns true to drop the packet. */
	public boolean useItem(ServerboundUseItemPacket p) {
		ac.world.sequence(p.getSequence());
		if (useOrder("using an item") || ac.outOfOrder("use an item") || ac.inMenu("used an item")) {
			ac.conn.ackBlockChangesUpTo(p.getSequence());
			ac.player().containerMenu.sendAllDataToRemote();
			return true;
		}
		return false;
	}

	/**
	 * The order rules for a use (item, block or entity click): the key part skips uses in a tick it let go of an
	 * item, does nothing after finishing a block, and reads no use key while an item is in use. True to drop it.
	 */
	public boolean useOrder(String what) {
		AcPlayer.Group g = ac.group;
		boolean drop = ac.keyAction(what);
		if (!drop && g.released) {
			var item = ac.player().getMainHandItem();
			boolean bow = item.is(net.minecraft.world.item.Items.BOW) || item.is(net.minecraft.world.item.Items.CROSSBOW) || item.is(net.minecraft.world.item.Items.TRIDENT)
					|| ac.player().getOffhandItem().is(net.minecraft.world.item.Items.BOW);
			drop = ac.wrongOrder(bow ? "Fast Bow" : "Fast Use", what + " right after letting go of an item in the same tick");
		}
		if (!drop && g.stoppedDigging) drop = ac.wrongOrder("Packet Order", what + " after finishing a block in the same tick");
		if (!drop && ac.movement.surelyUsing()) {
			drop = ac.flag(Check.BUSY, "Multitask", 1, what + " while using " + ac.player().getUseItem().getHoverName().getString());
		}
		if (g.used == null) g.used = what;
		g.slotFixed = g.pastDrop = what;
		return drop;
	}

	/**
	 * Reach and face checks. The client only clicks what its look ray hits first, inside its block reach. Null if
	 * fine.
	 */
	private String reachAndFace(BlockPos pos, Direction face, BlockHitResult hit) {
		if (ac.awaitingTeleport() || ac.movement.following()) return null;
		ServerPlayer pl = ac.player();
		ServerLevel level = dev.wardenworks.anticheat.platform.V.level(pl);
		double push = ac.combat.pistonPush();
		double range = pl.blockInteractionRange() + Combat.POS_SLACK + Combat.EPS + push + (pl.isPassenger() ? 1 : 0);
		Vec3[] eyes = ac.combat.blockEyes(pl);
		AABB box = hit != null ? new AABB(pos) : digBox(level, pos);
		double best = Double.MAX_VALUE;
		for (Vec3 e : eyes) best = Math.min(best, hit != null ? e.distanceTo(hit.getLocation()) : Combat.distance(e, box));
		if (best > range) return String.format(Locale.ROOT, "%.2f blocks away, max %.2f", best, pl.blockInteractionRange());
		// (then any side is fine)
		if (hit != null && hit.isInside() && ac.combat.eyesIn(pl, hit)) return null;
		// (a block only it has, or Anti-ESP's fake stone: it may be crawling under that while the server has it standing in it)
		if (ac.world.unsure(pos) || ac.world.hasGhost(pos) || dev.wardenworks.anticheat.world.ClientWorld.antiEspFakesShape(pl, pos)) return null;
		// The face the ray went into points toward the eye. With the outline's own bounds, so odd shapes are fine.
		VoxelShape shape = level.getBlockState(pos).getShape(level, pos, CollisionContext.of(pl));
		AABB b = shape.isEmpty() ? box : shape.bounds().move(pos);
		double slack = Combat.POS_SLACK + Combat.EPS + push;
		boolean ok = false;
		for (Vec3 e : eyes) {
			ok |= switch (face) {
				case UP -> e.y >= (hit != null ? hit.getLocation().y : b.minY) - slack;
				case DOWN -> e.y <= (hit != null ? hit.getLocation().y : b.maxY) + slack;
				case EAST -> e.x >= (hit != null ? hit.getLocation().x : b.minX) - slack;
				case WEST -> e.x <= (hit != null ? hit.getLocation().x : b.maxX) + slack;
				case SOUTH -> e.z >= (hit != null ? hit.getLocation().z : b.minZ) - slack;
				case NORTH -> e.z <= (hit != null ? hit.getLocation().z : b.maxZ) + slack;
			};
		}
		return ok ? null : "clicked the " + face.getName() + " side, which faces away";
	}

	private static String blockType(String bad) {
		return bad.contains("liquid interact") ? "Liquid Interact" : bad.contains("airplace") ? "Air Place" : bad.contains("blocks away") ? "Block Reach" : "Wrong Side";
	}

	private int mem(BlockPos pos) {
		for (int i = 0; i < memPos.length; i++) if (pos.equals(memPos[i])) return i;
		return -1;
	}

	private void remember(BlockPos pos, long from) {
		int i = mem(pos);
		if (i < 0) i = MEM - 1;
		// newest first
		for (int j = i; j > 0; j--) {
			memPos[j] = memPos[j - 1];
			memFrom[j] = memFrom[j - 1];
			memDone[j] = memDone[j - 1];
		}
		memPos[0] = pos.immutable();
		memFrom[0] = from;
		memDone[0] = false;
	}

	/**
	 * A block update for this spot went out. If it finished that one the client had air there, and it can only dig what
	 * it has, so it counts from the first one that puts a block there. One it's still digging keeps its progress: every
	 * right click gets the clicked block sent again, and mining while right clicking flagged Instant Rebreak.
	 */
	public void blockSent(BlockPos pos, BlockState state) {
		int i = mem(pos);
		if (i < 0) return;
		if (state.isAir() || state.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock) {
			memDone[i] = true;
		} else if (memDone[i]) {
			memDone[i] = false;
			memFrom[i] = Math.max(memFrom[i], ac.clientTicks - 1);
		}
	}

	/** The client's break speed per tick in the air, its slowest (besides water). */
	private float airRate(BlockPos pos) {
		ServerPlayer pl = ac.player();
		ServerLevel level = dev.wardenworks.anticheat.platform.V.level(pl);
		BlockState s = level.getBlockState(pos);
		if (s.isAir()) return 1;
		boolean ground = pl.onGround();
		pl.setOnGround(false);
		float a = s.getDestroyProgress(pl, level, pos);
		pl.setOnGround(ground);
		return a;
	}

	private static final String[] ROMAN = {"", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X"};
	private static final int MAX_HASTE = 10;

	/** Haste and Conduit Power levels we last told the client (0 for none). */
	private int sentHaste, sentConduit;
	/** What the client digs with that the server may have taken away already: see {@link #boost}. */
	private final Lagged haste, fatigue, efficiency, breakSpeed;

	/** An effect packet for this player; level 0 when it's removed. */
	public void effectSent(net.minecraft.core.Holder<net.minecraft.world.effect.MobEffect> e, int level) {
		if (e.equals(dev.wardenworks.anticheat.platform.Fx.MINING_FATIGUE)) {
			fatigue.sent(fatigued(level));
			return;
		}
		if (e.equals(dev.wardenworks.anticheat.platform.Fx.HASTE)) sentHaste = level;
		else if (e.equals(net.minecraft.world.effect.MobEffects.CONDUIT_POWER)) sentConduit = level;
		else return;
		haste.sent(Math.max(sentHaste, sentConduit));
	}

	/** Attributes for this player went out. The client gets the efficiency of the tool in hand this way too. */
	public void attributesSent(net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket u) {
		for (var a : u.getValues()) {
			if (a.attribute().equals(Attributes.MINING_EFFICIENCY)) efficiency.sent(ac.player().getAttributeValue(Attributes.MINING_EFFICIENCY));
			else if (a.attribute().equals(Attributes.BLOCK_BREAK_SPEED)) breakSpeed.sent(ac.player().getAttributeValue(Attributes.BLOCK_BREAK_SPEED));
		}
	}

	/** An arm swing. */
	public void swung(net.minecraft.world.InteractionHand hand) {
		if (hand == net.minecraft.world.InteractionHand.MAIN_HAND) swings++;
	}

	/** What Mining Fatigue leaves of the break speed (Player.getDestroySpeed). */
	private static double fatigued(int level) {
		return switch (level) {
			case 0 -> 1;
			case 1 -> 0.3;
			case 2 -> 0.09;
			case 3 -> 0.0027;
			default -> 8.1E-4;
		};
	}

	/**
	 * How much faster than the server thinks the client may have dug at some point since that tick, because it didn't
	 * know yet that the server took Haste away, gave it Mining Fatigue, or that the tool it swapped to has a lower
	 * efficiency. 1 when it knows it all.
	 */
	double boost(BlockPos pos, long since) {
		ServerPlayer pl = ac.player();
		double has = hasteNow(), b = (1 + 0.2 * haste.best(since, has)) / (1 + 0.2 * has);
		var f = pl.getEffect(dev.wardenworks.anticheat.platform.Fx.MINING_FATIGUE);
		double tired = fatigued(f == null ? 0 : f.getAmplifier() + 1);
		b *= fatigue.best(since, tired) / tired;
		double speed = pl.getAttributeValue(Attributes.BLOCK_BREAK_SPEED);
		if (speed > 0) b *= breakSpeed.best(since, speed) / speed;
		double eff = pl.getAttributeValue(Attributes.MINING_EFFICIENCY), had = efficiency.best(since, eff);
		if (had > eff) {
			// only counts with a tool that's good for the block
			double tool = pl.getMainHandItem().getDestroySpeed(dev.wardenworks.anticheat.platform.V.level(pl).getBlockState(pos));
			if (tool > 1) b *= (tool + had) / (tool + eff);
		}
		return b;
	}

	/** The Haste level the server gave the player (beacon, conduit, commands), 0 for none. */
	private int hasteNow() {
		ServerPlayer pl = ac.player();
		return net.minecraft.world.effect.MobEffectUtil.hasDigSpeed(pl) ? net.minecraft.world.effect.MobEffectUtil.getDigSpeedAmplification(pl) + 1 : 0;
	}

	/**
	 * The lowest Haste level (up to X) that would let the client break it in that many ticks, or 0 if Haste can't
	 * explain it. Haste multiplies the break speed by 1 + 0.2 per level (Player.getDestroySpeed).
	 */
	private static int hasteFits(long ticks, double rate, int cur) {
		double base = 1 + 0.2 * cur;
		for (int h = cur + 1; h <= MAX_HASTE; h++) {
			if ((ticks + 1) * rate * (1 + 0.2 * h) / base >= 1 - 1e-4) return h;
		}
		return 0;
	}

	/** The client's break speed per tick, at its best (on the ground). */
	float rate(BlockPos pos) {
		ServerPlayer pl = ac.player();
		ServerLevel level = dev.wardenworks.anticheat.platform.V.level(pl);
		BlockState s = level.getBlockState(pos);
		if (s.isAir()) return 1;
		// With Anti-ESP on, a block the player can't see yet is fake stone on the client (deepslate below y 0,
		// netherrack, end stone), and it digs at that speed until the real block gets there. Ore under fake stone
		// breaks twice as fast as the real ore, which flagged Fast Break. Only where this player has (or may still have)
		// that stone, or obsidian could be dug at the speed of stone anywhere.
		BlockState fake = dev.wardenworks.anticheat.world.ClientWorld.antiEspFakes(pl, pos) ? antiEspFill(level, pos) : null;
		boolean ground = pl.onGround();
		float a = s.getDestroyProgress(pl, level, pos);
		pl.setOnGround(true);
		float b = s.getDestroyProgress(pl, level, pos);
		if (fake != null) {
			b = Math.max(b, fake.getDestroyProgress(pl, level, pos));
			pl.setOnGround(false);
			b = Math.max(b, fake.getDestroyProgress(pl, level, pos));
		}
		pl.setOnGround(ground);
		return Math.max(a, b) * dry();
	}

	/** The last client tick its eyes may have been out of the water. */
	private long dryAt = -10;

	/**
	 * Digging with your eyes in water is 5 times slower. The server has water that just flowed over them (you broke the
	 * block holding it back) before the client does, and until it gets there the client digs at full speed. That
	 * flagged Haste. So the slow speed only counts once the client surely has the water over its eyes.
	 */
	private void checkEyes() {
		if (dryAt == ac.clientTicks) return;
		ServerPlayer pl = ac.player();
		if (pl.isEyeInFluid(net.minecraft.tags.FluidTags.WATER) && surelyWet(pl)) return;
		dryAt = ac.clientTicks;
	}

	private boolean surelyWet(ServerPlayer pl) {
		ServerLevel level = dev.wardenworks.anticheat.platform.V.level(pl);
		for (Vec3 eye : ac.combat.eyes(pl)) {
			BlockPos at = BlockPos.containing(eye);
			// the block above decides if the water goes all the way up
			if (!level.isLoaded(at) || ac.world.unsure(at) || ac.world.unsure(at.above())) return false;
			var f = level.getFluidState(at);
			if (!f.is(net.minecraft.tags.FluidTags.WATER) || at.getY() + f.getHeight(level, at) <= eye.y) return false;
		}
		return true;
	}

	/** How much faster it may dig because its eyes were out of the water a moment ago, 1 if they weren't. */
	private float dry() {
		ServerPlayer pl = ac.player();
		checkEyes();
		if (!pl.isEyeInFluid(net.minecraft.tags.FluidTags.WATER) || ac.clientTicks - dryAt > 2) return 1;
		double under = pl.getAttributeValue(Attributes.SUBMERGED_MINING_SPEED);
		return under > 0 && under < 1 ? (float) (1 / under) : 1;
	}

	private static java.lang.reflect.Method getWorld;

	/** The block Anti-ESP sends in place of hidden ones here (its Caves.fill): by the world's environment and y. */
	private static @org.jetbrains.annotations.Nullable BlockState antiEspFill(ServerLevel level, BlockPos pos) {
		org.bukkit.World.Environment env = org.bukkit.World.Environment.NORMAL;
		try {
			// CraftWorld sits in a versioned package on Spigot, so it's reached through reflection
			if (getWorld == null) getWorld = level.getClass().getMethod("getWorld");
			if (getWorld.invoke(level) instanceof org.bukkit.World w) env = w.getEnvironment();
		} catch (ReflectiveOperationException | RuntimeException e) {
			return null;
		}
		if (env == org.bukkit.World.Environment.NETHER) return net.minecraft.world.level.block.Blocks.NETHERRACK.defaultBlockState();
		if (env == org.bukkit.World.Environment.THE_END) return net.minecraft.world.level.block.Blocks.END_STONE.defaultBlockState();
		return pos.getY() < 0 ? net.minecraft.world.level.block.Blocks.DEEPSLATE.defaultBlockState() : net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
	}

	/** Gives the client the real blocks back and confirms its action, so nothing is left half done. */
	boolean refuse(BlockPos pos, int sequence, Direction face) {
		ServerPlayer pl = ac.player();
		ServerLevel level = dev.wardenworks.anticheat.platform.V.level(pl);
		ac.note("refused " + pos.toShortString() + " #" + sequence + " (" + StackWalker.getInstance().walk(f -> f.skip(1).findFirst().map(x -> "line " + x.getLineNumber()).orElse("?")) + ")");
		ac.conn.ackBlockChangesUpTo(sequence);
		for (BlockPos q : BlockPos.betweenClosed(pos.offset(-1, -1, -1), pos.offset(1, 1, 1))) {
			// (its own copy of the spot: this one moves on to the next block before the packet is written)
			if (level.isLoaded(q)) ac.conn.send(new ClientboundBlockUpdatePacket(level, q.immutable()));
		}
		if (face != null) ac.conn.send(new ClientboundBlockUpdatePacket(level, pos.relative(face)));
		if (digPos != null && digPos.equals(pos)) digPos = null;
		return true;
	}

	/**
	 * The rotation the client picked with this tick: what it clicked must be on its look ray, and be the first thing
	 * that ray hits. The client's pick stops at the first block outline, and at any mob or frame in front of the block
	 * (then it hits that, or nothing if it's past hitting range).
	 */
	public void rotation(float yaw, float pitch, float headYaw) {
		if (aimed.isEmpty()) return;
		Vec3 dir = Combat.view(pitch, yaw);
		// With a spear the client looks along its head (last tick's yaw), and its ray skips mobs nearer than the
		// spear's min reach; if that finds nothing in reach it picks the normal way. Either look counts.
		boolean spear = Combat.holdsSpear(ac.player());
		Vec3[] dirs = spear && headYaw != yaw ? new Vec3[] {dir, Combat.view(pitch, headYaw)} : new Vec3[] {dir};
		double nearMobs = Combat.spearMinRange(ac.player());
		Pending held = pending;
		pending = null;
		boolean heldOk = true;
		// pushed by a piston it looks from a bit further on: roughly at it is enough then, and no walls or mobs
		double push = ac.combat.pistonPush();
		for (Aimed a : aimed) {
			boolean bad = false;
			// only geometry: the clicked spot (or block) has to be on the look ray, whatever block the client sees
			boolean ok = false;
			// for every eye the ray works from: is a wall or a mob in front of the block?
			boolean anyClear = false, anyWall = false, anyMob = false;
			String mob = null;
			// a break: how far along the look the ray first gets into the block (the client picks no farther than its reach)
			double nearest = Double.MAX_VALUE, missed = Double.MAX_VALUE;
			for (Vec3 look : dirs) for (Vec3 eye : a.eyes) {
				double t;
				if (a.exact) {
					// the clicked spot is where the ray hit
					Vec3 to = a.at.subtract(eye);
					double along = to.dot(look);
					if (along < -0.01) continue;
					double off = to.subtract(look.scale(along)).length();
					missed = Math.min(missed, off);
					// a hair of slack for float and position rounding; a scaffold that doesn't aim misses by blocks
					if (off > 0.03 + Combat.POS_SLACK + push) continue;
					t = along;
				} else {
					t = Combat.entry(eye, look, a.box.inflate(Combat.POS_SLACK + Combat.EPS + push), a.range + 1);
					if (t < 0) continue;
					nearest = Math.min(nearest, t);
				}
				ok = true;
				if (t <= 0.1 || push > 0) {
					anyClear = true;
					continue;
				}
				Vec3 end = eye.add(look.scale(t - 0.05));
				boolean wall = false;
				for (AABB w : a.walls) {
					if (w.clip(eye, end).isPresent()) {
						wall = true;
						break;
					}
				}
				String inFront = wall ? null : mobInFront(eye, look, t - 0.1, nearMobs);
				if (wall) anyWall = true;
				else if (inFront != null) {
					anyMob = true;
					mob = inFront;
				} else anyClear = true;
			}
			// creative reaches 5; right after a game mode change the client may not know yet
			double reach = ac.mightBeCreative() ? Math.max(a.range, 5.0) : a.range;
			if (!ok) {
				String by = a.exact && missed < Double.MAX_VALUE ? String.format(Locale.ROOT, " (%.2f off its look)", missed) : "";
				bad = ac.flag(a.exact ? Check.PLACE : Check.BREAK, a.exact ? "Scaffold" : "Nuker", 1, a.what + " that isn't where it looked" + by);
			} else if (!a.exact && nearest > reach + Combat.POS_SLACK + Combat.EPS) {
				bad = ac.flag(Check.BREAK, "Block Reach", 1, String.format(Locale.ROOT, "%s %.2f blocks away along its look, max %.2f", a.what, nearest, reach));
			} else if (!anyClear && anyWall && !anyMob) {
				// a walled one was flagged and refused when it came
				bad = !a.walled && ac.flag(Check.WALL, "Ghost Hand", 1, a.what + " through a wall");
			} else if (!anyClear && anyMob) {
				bad = ac.flag(Check.WALL, a.exact ? "No Entity Trace" : "No Mining Trace", 1, a.what + " through " + mob + " in front of it");
			}
			if (bad) lock();
			if (bad && held != null && a == held.aim) heldOk = false;
		}
		aimed.clear();
		if (held != null) {
			if (heldOk && !locked()) breakNow(held);
			else refuse(held.pos, held.seq, null);
		}
	}

	/**
	 * The box without its outer {@code margin}, or null for a very thin one like a carpet or the edge under a hopper's
	 * bowl. (deflate turns a box thinner than twice that inside out, so a thin one came out bigger than it was: looking
	 * along under a row of hoppers counted as a wall and flagged Ghost Hand.)
	 */
	static @org.jetbrains.annotations.Nullable AABB core(AABB b, double margin) {
		double x = b.getXsize(), y = b.getYsize(), z = b.getZsize();
		if (Math.min(x, Math.min(y, z)) < 0.1) return null;
		return b.inflate(-Math.min(margin, x * 0.4), -Math.min(margin, y * 0.4), -Math.min(margin, z * 0.4));
	}

	/** Every eye's straight line to the clicked spot goes through one of these walls. */
	private static boolean behindWall(Vec3[] eyes, Vec3 at, java.util.List<AABB> walls) {
		if (walls.isEmpty()) return false;
		for (Vec3 eye : eyes) {
			Vec3 to = at.subtract(eye);
			double d = to.length();
			if (d < 0.1) return false;
			Vec3 end = eye.add(to.scale((d - 0.05) / d));
			boolean blocked = false;
			for (AABB w : walls) {
				if (w.clip(eye, end).isPresent()) {
					blocked = true;
					break;
				}
			}
			if (!blocked) return false;
		}
		return true;
	}

	/**
	 * Where a dig on this block can be aimed at: the block, and the lid of a shulker box, which sticks half a block out
	 * while it's open or still closing. (Closing a kit and breaking the box right after, looking at the lid.)
	 */
	private static AABB digBox(ServerLevel level, BlockPos pos) {
		AABB b = new AABB(pos);
		// (asked before the reach is checked: a dig far away mustn't load the chunk there)
		if (!level.isLoaded(pos)) return b;
		BlockState st = level.getBlockState(pos);
		if (!(st.getBlock() instanceof net.minecraft.world.level.block.ShulkerBoxBlock)) return b;
		Direction d = st.getValue(net.minecraft.world.level.block.ShulkerBoxBlock.FACING);
		return b.expandTowards(d.getStepX() * 0.5, d.getStepY() * 0.5, d.getStepZ() * 0.5);
	}

	/** What the client's look can hit of a block. A shulker box without its lid, that's somewhere else on the client while it moves. */
	static VoxelShape outline(BlockState st, ServerLevel level, BlockPos pos, CollisionContext ctx) {
		// a block a piston is moving is a bit farther or less far on the client
		if (st.getBlock() instanceof net.minecraft.world.level.block.piston.MovingPistonBlock) return net.minecraft.world.phys.shapes.Shapes.empty();
		return st.getBlock() instanceof net.minecraft.world.level.block.ShulkerBoxBlock ? net.minecraft.world.phys.shapes.Shapes.block() : st.getShape(level, pos, ctx);
	}

	/** Lets the held one go on when there's no look to check it with. */
	private void release() {
		if (pending == null) return;
		Pending h = pending;
		pending = null;
		if (locked()) refuse(h.pos, h.seq, null);
		else breakNow(h);
	}

	/** Does what vanilla does with a start packet, now that the look checked out. */
	private void breakNow(Pending h) {
		ServerPlayer pl = ac.player();
		ac.movement.restoreGround();
		pl.gameMode.handleBlockBreakAction(h.pos, ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, h.face, pl.level().getMaxY(), h.seq);
		ac.conn.ackBlockChangesUpTo(h.seq);
	}

	/**
	 * Blocks between the eyes and a clicked block, as they are before this click changes anything (the click marks
	 * the blocks around it as unsure, and a refused one sends them again). Only solid blocks the client surely has,
	 * a bit smaller than they are, so grazing a corner never counts.
	 */
	private java.util.List<AABB> walls(Vec3[] eyes, BlockPos target) {
		java.util.ArrayList<AABB> out = new java.util.ArrayList<>(4);
		// riding: the client's spot comes from the vehicle and can be a bit off from ours
		if (ac.awaitingTeleport() || ac.movement.following() || ac.player().isPassenger()) return out;
		ServerPlayer pl = ac.player();
		ServerLevel level = dev.wardenworks.anticheat.platform.V.level(pl);
		AABB area = new AABB(target);
		for (Vec3 e : eyes) area = area.minmax(new AABB(e, e));
		if (area.getXsize() * area.getYsize() * area.getZsize() > 600) return out;
		CollisionContext ctx = CollisionContext.of(pl);
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int x = net.minecraft.util.Mth.floor(area.minX); x <= net.minecraft.util.Mth.floor(area.maxX); x++)
			for (int y = net.minecraft.util.Mth.floor(area.minY); y <= net.minecraft.util.Mth.floor(area.maxY); y++)
				for (int z = net.minecraft.util.Mth.floor(area.minZ); z <= net.minecraft.util.Mth.floor(area.maxZ); z++) {
					m.set(x, y, z);
					if (m.equals(target) || !level.isLoaded(m) || ac.world.unsure(m) || ac.world.settled(m)) continue;
					boolean eyeIn = false;
					for (Vec3 e : eyes) eyeIn |= BlockPos.containing(e).equals(m);
					if (eyeIn) continue;
					BlockState st = level.getBlockState(m);
					if (st.isAir() || st.getCollisionShape(level, m, ctx).isEmpty()) continue;
					if (st.getBlock() instanceof net.minecraft.world.level.block.ScaffoldingBlock || st.getBlock() instanceof net.minecraft.world.level.block.LightBlock) continue;
					for (AABB b : outline(st, level, m, ctx).toAabbs()) {
						// The look ray has to go well into a wall to count. Just clipping a corner or an edge (0.02 did)
						// flagged legit clicks: the client's eye can be a hair off from ours. Ghost hand goes right through.
						AABB small = core(b.move(m), 0.08);
						if (small != null) out.add(small);
					}
				}
		return out;
	}

	/**
	 * A mob, frame or other entity the client's pick would hit before distance maxT, that has surely stood still
	 * where we think for a while (moving ones the client may see a bit elsewhere). Its name, or null.
	 */
	private String mobInFront(Vec3 eye, Vec3 dir, double maxT, double minT) {
		if (maxT <= 0) return null;
		ServerPlayer pl = ac.player();
		Vec3 end = eye.add(dir.scale(maxT));
		AABB around = new AABB(eye, end).inflate(1.0);
		for (var e : pl.level().getEntities(pl, around, e -> !e.isSpectator() && e.isPickable())) {
			// a rider's spot is never sent, so we don't have a sure one
			if (e.isPassenger() || e.getRootVehicle() == pl.getRootVehicle()) continue;
			// frames and paintings are flat on the wall, nothing to hide behind
			if (e instanceof net.minecraft.world.entity.decoration.BlockAttachedEntity) continue;
			// not where we last sent it
			if (Combat.movesItself(e)) continue;
			AABB box = ac.entities.settledBox(e.getId(), e.getBbWidth(), e.getBbHeight());
			if (box == null) continue;
			// a little smaller than it is, so being off by a hair never counts
			box = box.inflate(e.getPickRadius() - 0.1);
			if (box.getSize() <= 0 || box.contains(eye)) continue;
			if (Combat.entry(eye, dir, box, maxT) >= minT) return Combat.name(e);
		}
		return null;
	}

	public void tickEnd() {
		if (!aimed.isEmpty()) {
			// No move this tick. That's a client that didn't turn, or one that sends none at all: still loading in, or
			// watching through something else's eyes in spectator. Then we don't know where it looks.
			if (ac.movement.riding() || !ac.clientLoaded || ac.mightBeSpectator()) {
				aimed.clear();
				release();
			} else rotation(ac.movement.lastYaw(), ac.movement.lastPitch(), ac.movement.lastYaw());
		} else release();
		checkEyes();
		haste.tick();
		fatigue.tick();
		efficiency.tick();
		breakSpeed.tick();
		if (digPos != null) {
			if (ac.clientTicks - digStart > 20 * 60) digPos = null;
			else digRate = Math.max(digRate, rate(digPos));
		}
	}
}
