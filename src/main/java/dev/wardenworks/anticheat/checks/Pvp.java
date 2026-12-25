package dev.wardenworks.anticheat.checks;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Check;
import java.util.ArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
//#if MC >= 1.21.11
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
//#else
import net.minecraft.world.entity.boss.EnderDragonPart;
//#endif
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Crystal pvp, anchor and other fight cheats that do what a vanilla client can't.
 * <p>
 * One target a tick: the client picks what it looks at once at the start of each tick (GameRenderer.pick in
 * Minecraft.tick), and every hit and right click in that tick goes to that one pick. So in one tick it never clicks
 * two different blocks, a block and an entity, or two different entities (a hit and a click on the same one is fine).
 * One way around that is legit: Crystal Optimizer and the like take a crystal away the moment they hit it and look
 * again, so the next click in that tick can be on whatever is right behind the crystal.
 * Auto crystal (break and place at once), anchor macros (place and charge at once) and multi place mods do.
 * <p>
 * Hit before spawn: the client only hits entities it has. Every entity has a ping sent right before its spawn, and the
 * client answers that ping before it reads the spawn. A hit that comes before that answer was on an entity the client
 * didn't have yet (ID predict: guessing the id of the crystal it just placed). The hit is cancelled right away, and
 * flagged once the answer shows the ping wasn't just lost.
 * <p>
 * Answer after an action: the client reads packets, and answers pings, only between ticks. Hits, uses, digging, hand
 * swaps and hotbar changes only come from inside a tick. So a ping answered after one of those in the same tick means
 * the action came from a packet handler: a cheat that reacts the moment a crystal spawns or a totem pops. Crystal
 * spawns and totem pops get a ping right after them (see NetHandler), so that answer comes right away.
 * <p>
 * Java before 1.21.2 doesn't say when a tick is over. There it goes by what gets here at the same moment, and only what
 * happens a few times counts (see Bursts).
 * <p>
 * The bad packet itself always gets refused when we know in time. Doing it again (or the first time, when it already
 * went through) also refuses the player's hits, entity and block clicks, item uses and hand swaps for a while.
 */
public final class Pvp {
	private record Suspect(int ping, boolean crystal, String detail) {
	}

	private final AcPlayer ac;
	/** This tick: the first entity hit or clicked (a dragon's part counts as the dragon). */
	private int entity = -1;
	private String entityName = "";
	/** This tick: the box of that first entity when it was an end crystal and got hit. */
	private @Nullable AABB crystalBox;
	/** This tick: the first block clicked. */
	private @Nullable BlockHitResult block;
	private boolean blockAnchor;
	/** This tick: the first action that only comes from inside a tick, and what cheat it would be. */
	private @Nullable String act;
	private String actKind = "";
	private boolean pongChecked, pongBefore;
	/**
	 * Pings answered right after an action, less a quarter for every action where the answer came before it like in
	 * vanilla. Some client mods answer from the network thread, so now and then one lands in the middle of a tick (3 of
	 * about 40 digs for one player on a live server). What really comes from a packet handler has one after it nearly
	 * every time.
	 */
	private double oddPongs;
	/** It had one of those and then went on like vanilla: a mod like that, so one alone means nothing. */
	private boolean strayPongs;
	/** Refuses hits, clicks, uses and hand swaps. */
	private final Lock lock = new Lock();
	/** Hits on entities whose spawn ping wasn't answered yet: flagged once it is, unless it got lost. */
	private final ArrayList<Suspect> suspects = new ArrayList<>(2);
	/** Java before 1.21.2 hit a crystal between the answers to the pings around its spawn: the second ping, and when the first answer came. */
	private int insidePing = -1;
	private long insideFrom;

	public Pvp(AcPlayer ac) {
		this.ac = ac;
	}

	private boolean locked() {
		return lock.on(ac.clientTicks) && !ac.mightBeSpectator();
	}

	private void lock(int first) {
		lock.add(ac.clientTicks, first);
		ac.combat.lock(first);
	}

	/** Would a flag on this check be acted on (not off, silent or exempt)? */
	private boolean acts(Check c) {
		return AntiCheat.config.enabled && AntiCheat.config.on(c.id) && ac.counts(c, c.id) && !AntiCheat.config.quiet(c.id) && AntiCheat.config.cancelBadHits;
	}

	// ------------------------------------------------------------ every packet

	/** Every incoming packet, before the checks that handle it. */
	public void seen(Packet<?> p) {
		if (ac.bed != null && !ac.bed.tells()) return;
		if (p instanceof ServerboundPongPacket) {
			if (act == null) pongBefore = true;
			if (act == null || pongChecked) return;
			pongChecked = true;
			// Still joining or loading the next world: the client sends its hotbar slot along with the first packets it reads.
			// (ViaVersion says 1.21.3 has loaded before it has)
			if (!ac.clientLoaded || ac.clientTicks < 20 || ac.bed != null && ac.bed.newWorld()) return;
			oddPongs = Math.min(3, oddPongs + 1);
			if (oddPongs < 2 && (strayPongs || actKind.equals("Packet Order"))) return;
			// A crystal hit, a totem or an anchor from a packet handler is a macro. Anything else might be some client mod.
			if (!ac.mightBeSpectator() && ac.flag(Check.ORDER, actKind, 1, "answered a ping right after " + act + " in the same tick, so that came from a packet handler, not the keys")) {
				lock(actKind.equals("Packet Order") ? Lock.SHORT : Lock.FULL);
			}
			return;
		}
		ServerPlayer pl = ac.player();
		if (p instanceof ServerboundInteractPacket || Combat.isAttack(p)) {
			acted(Combat.isAttack(p) ? "a hit" : "an entity click", ac.entities.crystalBox(Combat.targetId(p)) != null ? "Auto Crystal" : null);
		} else if (p instanceof ServerboundUseItemOnPacket u) {
			acted("a block click", kind(pl.getItemInHand(u.getHand()), u.getHitResult().getBlockPos()));
		} else if (p instanceof ServerboundUseItemPacket u) {
			acted("an item use", null);
		} else if (p instanceof ServerboundPlayerActionPacket a) {
			switch (a.getAction()) {
				// the client drops items from screens too (creative inventory)
				case DROP_ITEM, DROP_ALL_ITEMS -> {
				}
				case SWAP_ITEM_WITH_OFFHAND -> acted("swapping hands", pl.getMainHandItem().is(Items.TOTEM_OF_UNDYING) || pl.getOffhandItem().is(Items.TOTEM_OF_UNDYING) ? "Auto Totem" : null);
				// (26.4 lets go of it between ticks too, when it pauses)
				case RELEASE_USE_ITEM -> {
					if (!ac.plays(778)) acted("letting go of an item", null);
				}
				case START_DESTROY_BLOCK, STOP_DESTROY_BLOCK -> acted("digging", null);
				// Stopping a dig gets a cheat nothing, and some client mods stop it between ticks (seen on a live server).
				case ABORT_DESTROY_BLOCK -> {
				}
				// a spear stab (1.21.11)
				default -> acted("a stab", null);
			}
		} else if (p instanceof ServerboundSetCarriedItemPacket s) {
			int slot = s.getSlot();
			boolean totem = slot >= 0 && slot < 9 && pl.getInventory().getItem(slot).is(Items.TOTEM_OF_UNDYING);
			acted("a hotbar change", totem ? "Auto Totem" : null);
		}
	}

	private ServerLevel level() {
		return dev.wardenworks.anticheat.platform.V.level(ac.player());
	}

	private void acted(String what, @Nullable String kind) {
		if (act == null) {
			act = what;
			actKind = kind != null ? kind : "Packet Order";
		} else if (kind != null && actKind.equals("Packet Order")) {
			actKind = kind;
		}
	}

	/** What a block click with this item on this block looks like it's for, or null if nothing special. */
	private @Nullable String kind(ItemStack held, BlockPos pos) {
		if (held.is(Items.END_CRYSTAL)) return "Auto Crystal";
		if (held.is(Items.RESPAWN_ANCHOR) || held.is(Items.GLOWSTONE) || anchorAt(pos)) return "Anchor Macro";
		return null;
	}

	private boolean anchorAt(BlockPos pos) {
		ServerLevel level = level();
		return level.isLoaded(pos) && level.getBlockState(pos).getBlock() instanceof RespawnAnchorBlock;
	}

	// ------------------------------------------------------------ hits and entity clicks

	/** An entity hit or click (after Combat looked at it). Returns true to drop it. */
	public boolean entity(Packet<?> p) {
		if (ac.mightBeSpectator()) return false;
		boolean attack = Combat.isAttack(p);
		int id = Combat.targetId(p);
		Entity target = level().getEntityOrPart(id);
		int tracked = target instanceof EnderDragonPart part ? part.parentMob.getId() : id;
		// one the server just took away still counts: the client may not know yet
		AABB crystal = ac.entities.crystalBox(id);
		if (crystal == null && target instanceof EndCrystal) crystal = target.getBoundingBox();
		String name = target != null ? Combat.name(target) : crystal != null ? "End Crystal" : "entity " + id;
		boolean drop = false;
		// Hits after a click (on a block or another entity) are Combat's (hits come before uses), and so are two hits.
		if (!attack) {
			String bad = null;
			if (block != null) bad = "clicked " + name + " right after clicking a block in the same tick";
			else if (entity != -1 && entity != tracked && !behindCrystal(target)) bad = "clicked " + name + " right after " + entityName + " in the same tick";
			if (bad != null) {
				String kind = crystal != null || crystalBox != null ? "Auto Crystal" : blockAnchor ? "Anchor Macro" : "Multitask";
				if (ac.wrongOrder(kind, bad + ", but a tick only ever aims at one thing")) {
					lock(0);
					drop = true;
				}
			}
		}
		if (entity == -1) {
			entity = tracked;
			entityName = name;
			// only a hit takes it away on the client
			crystalBox = attack ? crystal : null;
		}
		if (attack && crystal != null) ac.entities.crystalHit(id);

		// The client didn't have it yet. Unknown ones are left to vanilla (it ignores them; plugins' fake NPCs use those).
		int q = target == null ? -1 : ac.entities.spawnPing(tracked);
		if (q >= 0 && !ac.lag.has(q)) {
			if (suspects.size() < 8 && suspects.stream().noneMatch(s -> s.ping == q)) {
				suspects.add(new Suspect(q, crystal != null, (attack ? "hit " : "clicked ") + name + " before the client could have it (it hadn't answered the ping sent right before it)"));
			}
			drop |= acts(Check.GHOST);
		} else if (q >= 0 && attack && crystal != null && ac.bed != null && !ac.bed.tells() && ac.bed.answers() && ac.lag.confirmed() == q + 1) {
			insidePing = q + 1;
			insideFrom = ac.lag.lastPong();
		}
		if (locked() && AntiCheat.config.cancelBadHits) drop = true;
		return drop;
	}

	/** Pongs confirmed more pings: a suspect whose spawn ping got its own answer was a hit on an entity not there yet. */
	public void confirmed() {
		if (insidePing >= 0 && ac.lag.has(insidePing)) {
			boolean sure = !ac.lag.skipped(insidePing) && ac.bed.inside(ac.lag.lastPong() - insideFrom);
			insidePing = -1;
			if (sure && !ac.mightBeSpectator() && ac.flag(Check.ORDER, "Auto Crystal", 1, "keeps hitting crystals while it's still reading the packets they came with, so that came from a packet handler, not the keys")) {
				lock(Lock.FULL);
			}
		}
		if (suspects.isEmpty()) return;
		for (int i = 0; i < suspects.size(); i++) {
			Suspect s = suspects.get(i);
			if (!ac.lag.has(s.ping)) continue;
			suspects.remove(i--);
			// a later answer went past it: it got lost or held back, so we can't tell when the client got the spawn
			if (ac.lag.skipped(s.ping) || ac.mightBeSpectator()) continue;
			if (ac.flag(Check.GHOST, s.crystal ? "Auto Crystal" : "Kill Aura", 1, s.detail)) lock(Lock.SHORT);
		}
	}

	// ------------------------------------------------------------ block clicks, uses, hand swaps

	/** A block click. {@code dropped}: an earlier check already refused it. Returns true to drop it. */
	public boolean useItemOn(ServerboundUseItemOnPacket p, boolean dropped) {
		if (ac.mightBeSpectator()) return false;
		BlockHitResult hit = p.getHitResult();
		ItemStack held = ac.player().getItemInHand(p.getHand());
		String kind = kind(held, hit.getBlockPos());
		String bad = null;
		if (entity != -1 && behindCrystal(hit)) {
			// Crystal Optimizer and the like take the crystal away on the client the moment it's hit, and look again
			// right away: the click lands on the block the crystal was in front of. Fine, as long as it's right behind it.
		} else if (entity != -1) {
			bad = "clicked a block right after " + entityName + " in the same tick";
			if (kind == null) kind = crystalBox != null ? "Auto Crystal" : "Multitask";
		} else if (block != null && !same(block, hit)) {
			bad = block.getBlockPos().equals(hit.getBlockPos()) ? "clicked two spots on the same block in one tick (" + hit.getBlockPos().toShortString() + ")"
					: "clicked two different blocks in one tick (" + block.getBlockPos().toShortString() + ", " + hit.getBlockPos().toShortString() + ")";
			if (kind == null) kind = blockAnchor ? "Anchor Macro" : "Multi Place";
		}
		if (block == null) {
			block = hit;
			blockAnchor = "Anchor Macro".equals(kind);
		}
		if (bad != null && ac.wrongOrder(kind, bad + ", but a tick only ever aims at one thing")) {
			lock(0);
			return dropped || refuse(p);
		}
		if (locked()) return dropped || refuse(p);
		return false;
	}

	/** This tick's first hit was on an end crystal, and the line from the eye to the clicked spot goes through it. */
	private boolean behindCrystal(BlockHitResult hit) {
		if (crystalBox == null) return false;
		AABB box = crystalBox.inflate(0.1);
		return behind(box, hit.getLocation(), ac.combat.eyes(ac.player()));
	}

	/**
	 * The same for an entity: some part of it is right behind the crystal this tick's first hit took away (a fast
	 * clicker hits the crystal and the player behind it in one tick). The look still has to go through both.
	 */
	boolean behindCrystal(@Nullable Entity e) {
		if (crystalBox == null || e == null) return false;
		AABB box = crystalBox.inflate(0.1), b = ac.entities.possibleBox(e);
		if (b == null) b = e.getBoundingBox();
		if (b.intersects(box)) return true;
		Vec3[] eyes = ac.combat.eyes(ac.player());
		for (int i = 0; i <= 4; i++)
			for (int j = 0; j <= 4; j++)
				for (int k = 0; k <= 4; k++) {
					if (behind(box, new Vec3(Mth.lerp(i / 4.0, b.minX, b.maxX), Mth.lerp(j / 4.0, b.minY, b.maxY), Mth.lerp(k / 4.0, b.minZ, b.maxZ)), eyes)) return true;
				}
		return false;
	}

	private static boolean behind(AABB box, Vec3 to, Vec3[] eyes) {
		if (box.contains(to)) return true;
		for (Vec3 eye : eyes) if (box.contains(eye) || box.clip(eye, to).isPresent()) return true;
		return false;
	}

	/** Same spot the client's one pick per tick gives (the packet keeps the spot as floats). */
	private static boolean same(BlockHitResult a, BlockHitResult b) {
		return a.getBlockPos().equals(b.getBlockPos()) && a.getDirection() == b.getDirection() && a.getLocation().distanceToSqr(b.getLocation()) < 1e-10;
	}

	/** Gives the client the real blocks and items back. */
	private boolean refuse(ServerboundUseItemOnPacket p) {
		ServerPlayer pl = ac.player();
		ServerLevel level = level();
		BlockHitResult hit = p.getHitResult();
		ac.conn.ackBlockChangesUpTo(p.getSequence());
		BlockPos pos = hit.getBlockPos();
		for (BlockPos q : new BlockPos[] {pos, pos.relative(hit.getDirection())}) {
			if (level.isLoaded(q)) ac.conn.send(new ClientboundBlockUpdatePacket(level, q));
		}
		pl.containerMenu.sendAllDataToRemote();
		return true;
	}

	/** An item use (right click with no target). Returns true to drop it. */
	public boolean useItem(ServerboundUseItemPacket p) {
		if (!locked()) return false;
		ac.conn.ackBlockChangesUpTo(p.getSequence());
		ac.player().containerMenu.sendAllDataToRemote();
		return true;
	}

	/** Digging, letting go, swapping hands, dropping. Returns true to drop it. */
	public boolean action(ServerboundPlayerActionPacket p) {
		if (p.getAction() != ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND || !locked()) return false;
		ac.player().containerMenu.sendAllDataToRemote();
		return true;
	}

	public void tickEnd() {
		entity = -1;
		entityName = "";
		crystalBox = null;
		block = null;
		blockAnchor = false;
		if (act != null && pongBefore && !pongChecked && oddPongs > 0) {
			oddPongs = Math.max(0, oddPongs - 0.25);
			if (oddPongs == 0) strayPongs = true;
		}
		act = null;
		actKind = "";
		pongChecked = pongBefore = false;
	}
}
