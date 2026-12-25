package dev.wardenworks.anticheat.checks;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Check;
import java.util.ArrayList;
import java.util.Locale;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.Attributes;
//#if MC >= 1.21.11
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.item.component.AttackRange;
//#else
import net.minecraft.world.entity.boss.EnderDragonPart;
//#endif
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

/**
 * Hits. Reach, ghost, multi, order, busy and a second hit without a swing are known the moment the hit arrives and
 * get cancelled. Aim, wall and a hit with no swing at all are only known at the end of the tick, after the hit
 * landed, so they lock that player's hits for a while (see Lock). Hits during the lock still get checked, so a cheat
 * that keeps going never lands another hit.
 */
public final class Combat {
	/** Where the client's eye could be: its position is known to 0.0002 when it didn't send one. */
	static final double POS_SLACK = 2.5e-4;
	static final double EPS = 1e-3;

	private record Hit(int target, AABB box, double range, Vec3[] eyes, String name, boolean walled, boolean acted) {
	}

	private final AcPlayer ac;
	private final ArrayList<Hit> hits = new ArrayList<>(2);
	private final Lock lock = new Lock();
	/** Entity reach before the last attribute change, kept until the client has the new one. */
	private double oldRange = 3;
	private int rangeStamp = -1;
	private double lastEye;

	public Combat(AcPlayer ac) {
		this.ac = ac;
	}

	/** A hit (26.1 has its own packet for those) rather than a right click on an entity. */
	public static boolean isAttack(net.minecraft.network.protocol.Packet<?> packet) {
		//#if MC >= 26.1
		return packet instanceof net.minecraft.network.protocol.game.ServerboundAttackPacket;
		//#else
		if (!(packet instanceof ServerboundInteractPacket p)) return false;
		boolean[] a = {false};
		p.dispatch(new ServerboundInteractPacket.Handler() {
			@Override
			public void onInteraction(InteractionHand hand) {
			}

			@Override
			public void onInteraction(InteractionHand hand, Vec3 at) {
			}

			@Override
			public void onAttack() {
				a[0] = true;
			}
		});
		return a[0];
		//#endif
	}

	/** The entity a hit or entity click is for. */
	public static int targetId(net.minecraft.network.protocol.Packet<?> p) {
		//#if MC >= 26.1
		if (p instanceof net.minecraft.network.protocol.game.ServerboundAttackPacket a) return a.entityId();
		return ((ServerboundInteractPacket) p).entityId();
		//#else
		return dev.wardenworks.anticheat.platform.Priv.entityId((ServerboundInteractPacket) p);
		//#endif
	}

	/**
	 * Can a sprint hit on this slow the client down? Only when the client's own copy says it got hurt
	 * (Entity.hurtClient): mobs never do there, other players, vehicles, frames, crystals and the like do. Unknown
	 * entities might be anything.
	 */
	private static boolean slowsOnClient(@org.jetbrains.annotations.Nullable Entity e) {
		return e == null || e instanceof net.minecraft.world.entity.player.Player || e instanceof net.minecraft.world.entity.vehicle.VehicleEntity
				|| e instanceof net.minecraft.world.entity.decoration.BlockAttachedEntity || e instanceof net.minecraft.world.entity.boss.enderdragon.EndCrystal
				|| e instanceof net.minecraft.world.entity.projectile.ShulkerBullet || e instanceof net.minecraft.world.entity.item.ItemEntity
				|| e instanceof net.minecraft.world.entity.ExperienceOrb;
	}

	/**
	 * How far a piston may have pushed the client since it last sent where it is: half a block a tick, and only after
	 * that tick's movement went out. Its next click or hit already looks from there.
	 */
	double pistonPush() {
		ServerPlayer p = ac.player();
		return AntiCheat.pistonNear(p.level(), p.getBoundingBox().inflate(2.0)) ? 0.55 : 0;
	}

	/**
	 * Things the client moves on by itself: fireballs, wind charges, arrows, lit TNT, falling blocks. The server only
	 * sends where they are every 10 or 20 ticks, so between those the client has them somewhere else than we sent.
	 */
	static boolean movesItself(Entity e) {
		return e instanceof net.minecraft.world.entity.projectile.Projectile || e instanceof net.minecraft.world.entity.item.PrimedTnt
				|| e instanceof net.minecraft.world.entity.item.FallingBlockEntity;
	}

	/** Returns true to drop the packet. */
	public boolean interact(net.minecraft.network.protocol.Packet<?> p) {
		boolean attack = isAttack(p);
		AcPlayer.Group g = ac.group;
		ac.acts();
		if (!attack) return ac.blocks.useOrder("clicking an entity") || ac.outOfOrder("entity click") || ac.inMenu("clicked an entity");
		// moves before a hit in the same tick: a fake little hop to make the server think it's falling (crits)
		if (ac.keyAction("hitting") || ac.outOfOrder(g.moves >= 2 ? ("Extra Move".equals(ac.extraMoveName()) ? "Criticals" : ac.extraMoveName()) : g.moves == 1 ? "Kill Aura" : "Packet Order", "hit") || ac.inMenu("hit something")) return true;
		// hits come first in the key part, then uses; a tick that lets go of an item has no hits; finishing a block is last
		boolean order = false;
		boolean shield = ac.player().getOffhandItem().is(net.minecraft.world.item.Items.SHIELD) || ac.player().getMainHandItem().is(net.minecraft.world.item.Items.SHIELD);
		if (g.used != null) {
			// placing a crystal and breaking it in one tick: the hit can't have come from the same pick
			boolean crystal = dev.wardenworks.anticheat.platform.V.level(ac.player()).getEntityOrPart(targetId(p)) instanceof net.minecraft.world.entity.boss.enderdragon.EndCrystal;
			order = ac.wrongOrder(shield ? "Auto Block" : crystal ? "Auto Crystal" : "Multitask", "hit right after " + g.used + " in the same tick");
		} else if (g.released) {
			order = ac.wrongOrder(shield ? "Auto Block" : "Multitask", "hit right after letting go of an item in the same tick");
		} else if (g.stoppedDigging) {
			order = ac.wrongOrder("Packet Order", "hit after finishing a block in the same tick");
		}
		g.slotFixed = g.pastDrop = "hitting";
		if (order && AntiCheat.config.cancelBadHits) return true;
		ServerPlayer player = ac.player();
		int id = targetId(p);
		ac.movement.attacked(slowsOnClient(dev.wardenworks.anticheat.platform.V.level(player).getEntityOrPart(id)));

		boolean drop = false;
		if (ac.group.swingOwed && !ac.mightBeSpectator()) drop = cancel(Check.SWING, "No Swing", 1, "hit again without swinging");
		ac.group.swingOwed = true;

		if (ac.group.attackTarget != -1 && ac.group.attackTarget != id && !ac.pvp.behindCrystal(dev.wardenworks.anticheat.platform.V.level(player).getEntityOrPart(id))) {
			int first = ac.group.attackTarget;
			drop |= cancel(Check.MULTI, "Multi Aura", 1, "hit two targets in one tick (" + first + ", " + id + ")");
		}
		ac.group.attackTarget = id;

		ServerLevel level = dev.wardenworks.anticheat.platform.V.level(player);
		Entity target = level.getEntityOrPart(id);
		if (target == null) return drop; // vanilla ignores it
		int tracked = target instanceof EnderDragonPart part ? part.parentMob.getId() : id;
		if (ac.entities.complete && !ac.entities.known(tracked)) {
			String what = ac.entities.surelyGone(tracked) ? "an entity that was already gone" : "an entity the client was never sent";
			drop |= cancel(Check.GHOST, target instanceof net.minecraft.world.entity.boss.enderdragon.EndCrystal ? "Auto Crystal" : "Kill Aura", 1, "hit " + what + " (" + name(target) + ")");
		}
		if (ac.mightBeSpectator()) return drop;
		drop |= locked();
		if (target instanceof EnderDragonPart) return drop;

		if (ac.movement.surelyUsing()) drop |= cancel(Check.BUSY, player.getUseItem().is(net.minecraft.world.item.Items.SHIELD) ? "Auto Block" : "Hit While Using", 1, "hit while using " + player.getUseItem().getHoverName().getString());

		if (ac.awaitingTeleport() || ac.movement.following()) return drop;
		AABB box = ac.entities.possibleBox(target);
		if (box == null) return drop;
		// somewhere on the way from there to where the server has it now (hitting a ghast's fireball back flagged Reach)
		if (movesItself(target)) box = box.minmax(target.getBoundingBox().expandTowards(target.getDeltaMovement())).inflate(0.3);

		double margin = target.getPickRadius();
		double range;
		//#if MC >= 1.21.11
		AttackRange ar = player.getMainHandItem().get(DataComponents.ATTACK_RANGE);
		if (ar != null) {
			range = (ac.mightBeCreative() ? Math.max(ar.maxRange(), ar.maxCreativeRange()) : ar.maxRange()) + ar.hitboxMargin();
			margin = Math.max(margin, ar.hitboxMargin());
		} else {
			range = entityRange(player);
		}
		//#else
		range = entityRange(player);
		//#endif
		box = box.inflate(margin);
		// one that's seconds behind hits what it still sees there: no cheat, but too late to count
		AABB late = ac.entities.lateBox(target);
		if (late != null) late = late.inflate(margin).minmax(box);
		Vec3[] eyes = eyes(player);
		double push = pistonPush();
		double slack = POS_SLACK + EPS + push + (player.isPassenger() ? 1.0 : 0);
		double best = nearest(eyes, box);
		if (best > range + slack) {
			if (late != null && nearest(eyes, late) <= range + slack) {
				drop |= AntiCheat.config.cancelBadHits && ac.on(Check.REACH) && !AntiCheat.config.quiet(Check.REACH.id);
			} else {
				String d = String.format(Locale.ROOT, "%.3f blocks, max %.2f, %s", best, range, name(target));
				drop |= cancel(Check.REACH, "Reach", best - range > 0.5 ? 2 : 1, d);
			}
		}
		if (late != null) box = late;
		// Behind walls from every eye, whichever way it looks: that needs no rotation, so it's stopped right away.
		boolean walled = !player.isPassenger() && push == 0 && hidden(eyes, box, range + slack);
		boolean acted = walled && ac.flag(Check.WALL, "Hit Through Wall", 1, "hit " + name(target) + " behind a wall" + hitBlock(level));
		drop |= acted && AntiCheat.config.cancelBadHits;
		// checked at the end of the tick even when it's dropped, so a lock keeps going while the cheat does
		if (!player.isPassenger()) hits.add(new Hit(id, box, range, eyes, name(target), walled, acted));
		return drop;
	}

	/** Flags a hit that can be stopped now. True to drop it. */
	private boolean cancel(Check c, String type, double weight, String detail) {
		return ac.flag(c, type, weight, detail) && AntiCheat.config.cancelBadHits;
	}

	/** Flags a hit that already landed: the next ones get cancelled. */
	private void late(Check c, String type, double weight, String detail) {
		if (ac.flag(c, type, weight, detail)) lock(Lock.SHORT);
	}

	private boolean locked() {
		return (lock.on(ac.clientTicks) || ac.skipsTeleport()) && AntiCheat.config.cancelBadHits;
	}

	/** A hit already went through that no vanilla client could do: the next ones get cancelled. */
	public void lock() {
		lock(Lock.FULL);
	}

	void lock(int first) {
		lock.add(ac.clientTicks, first);
	}

	/** A hit or stab this tick had no swing after it. */
	public void noSwing() {
		late(Check.SWING, "No Swing", 1, "hit without swinging");
	}

	public void afterInteract(net.minecraft.network.protocol.Packet<?> p) {
	}

	/** Returns true to drop the packet. */
	public boolean swing(InteractionHand hand) {
		// Not a key action: throwing an item out of any screen (Q on a slot, or clicking outside) swings the arm
		// first and then sends the click, chest open or not (LivingEntity.drop on the client).
		if (ac.outOfOrder("swing")) return false; // a swing does nothing; flag only
		if (hand == InteractionHand.MAIN_HAND) ac.group.swingOwed = false;
		return false;
	}

	/** A spear stab: the client swings right after it like after a hit (since 26.3 it doesn't say so). */
	public boolean stab() {
		boolean drop = ac.group.swingOwed && !ac.mightBeSpectator() && cancel(Check.SWING, "No Swing", 1, "stabbed again without swinging");
		ac.group.swingOwed = !ac.plays(777);
		return drop || !ac.mightBeSpectator() && locked();
	}

	private double entityRange(ServerPlayer p) {
		double now = p.getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE);
		if (rangeStamp >= 0) {
			if (ac.lag.has(rangeStamp)) rangeStamp = -1;
			else return Math.max(now, oldRange);
		}
		return now;
	}

	/** Our attributes were sent: the client may still have the old reach for a while. */
	public void attributesSent() {
		if (rangeStamp < 0) oldRange = ac.player().getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE);
		oldRange = Math.max(oldRange, lastRange);
		rangeStamp = ac.lag.stamp();
	}

	private double lastRange = 3;

	/** Where the client has itself: the last spot it sent, or the server's. */
	Vec3 clientSpot() {
		Vec3 own = ac.movement.lastSpot();
		return own != null ? own : ac.player().position();
	}

	/**
	 * Where it may hit, click and dig from.
	 * <ul>
	 * <li>The server's spot, and the spot the client last sent when that's somewhere else. Waiting for a teleport, the
	 * server keeps the old spot and ignores the moves, but the client goes on from where it is until the teleport gets
	 * there. And after any teleport, Spigot and Paper throw away one later move without saying so (CraftBukkit's
	 * justTeleported), so the server has the player a tick behind until the next one: a block placed in that tick
	 * flagged Scaffold.</li>
	 * <li>Where it may have jumped back to when the server put a block back (see {@link
	 * dev.wardenworks.anticheat.world.ClientWorld#changedFrom}).</li>
	 * <li>Where a shulker box opening under or next to it shoved it.</li>
	 * </ul>
	 * The client picks with the pose it has, and the server works its own out a tick or so later. Standing and
	 * crouching are always there; swimming, crawling and gliding (eyes at 0.4) only when it could be in one.
	 */
	Vec3[] eyes(ServerPlayer p) {
		return eyes(p, mayBeLow(p));
	}

	/**
	 * The same for clicking and digging blocks. A block that comes back into the client's body (one it dug that the
	 * server hadn't finished) leaves no room to stand or crouch, so it crawls, and the server may have air there. That
	 * flagged Nuker.
	 */
	Vec3[] blockEyes(ServerPlayer p) {
		Vec3 at = clientSpot();
		double w = p.getBbWidth() / 2;
		AABB body = new AABB(at.x - w, at.y + 0.61, at.z - w, at.x + w, at.y + 1.49, at.z + w);
		return eyes(p, mayBeLow(p) || ac.world.unsureIn(body) || ac.world.settledIn(body) || ac.world.hasGhostIn(body) || ac.world.antiEspFakeIn(body));
	}

	/**
	 * This click says its eyes are in the block. Are they? Then the spot it clicked is in there too, a thousandth of the way from
	 * them. Printers say so about any block. (With some room: we may have it a bit off, and a few shapes stick out.)
	 */
	boolean eyesIn(ServerPlayer p, BlockHitResult hit) {
		Vec3 spot = hit.getLocation();
		if (!new AABB(hit.getBlockPos()).inflate(0.3).contains(spot)) return false;
		for (Vec3 e : blockEyes(p)) if (e.distanceToSqr(spot) < 1) return true;
		return false;
	}

	private Vec3[] eyes(ServerPlayer p, boolean low) {
		double[] h = {p.getEyeHeight(Pose.STANDING), p.getEyeHeight(Pose.CROUCHING), p.getEyeHeight(), lastEye, low ? p.getEyeHeight(Pose.SWIMMING) : 0};
		ArrayList<Vec3> spots = new ArrayList<>(3);
		spots.add(p.position());
		spots.add(clientSpot());
		ac.world.putBackSpots(clientSpot(), spots);
		ac.movement.lidSpots(clientSpot(), spots);
		ArrayList<Vec3> eyes = new ArrayList<>(8);
		for (int i = 0; i < spots.size(); i++) {
			Vec3 at = spots.get(i);
			boolean twice = false;
			for (int j = 0; j < i; j++) twice |= at.distanceToSqr(spots.get(j)) < 1.0E-6;
			if (twice) continue;
			for (int k = 0; k < h.length; k++) {
				boolean same = h[k] == 0;
				for (int j = 0; j < k; j++) same |= h[j] == h[k];
				if (!same) eyes.add(at.add(0, h[k], 0));
			}
		}
		return eyes.toArray(new Vec3[0]);
	}

	/** Last time the server let go of a low pose (stopped gliding...): the client keeps it until it hears about that. */
	private int lowStamp = -1;
	private long lowTick = Long.MIN_VALUE / 2;
	private boolean wasLow;

	private static boolean low(ServerPlayer p) {
		Pose pose = p.getPose();
		return pose != Pose.STANDING && pose != Pose.CROUCHING;
	}

	/** Could the client be swimming, crawling or gliding while the server doesn't know yet? */
	private boolean mayBeLow(ServerPlayer p) {
		if (wasLow || lowStamp >= 0 && !ac.lag.has(lowStamp) || ac.clientTicks - lowTick < 2 || low(p)) return true;
		if (p.isInWater() || p.isFallFlying() || p.isAutoSpinAttack()) return true;
		if (p.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.CHEST).has(DataComponents.GLIDER)) return true;
		// a crawl space: no room to crouch
		AABB b = p.getBoundingBox();
		return !p.level().noCollision(p, new AABB(b.minX, b.minY, b.minZ, b.maxX, b.minY + 1.5, b.maxZ).deflate(1.0E-3));
	}

	/** From the eye that's closest to it. */
	static double nearest(Vec3[] eyes, AABB box) {
		double best = Double.MAX_VALUE;
		for (Vec3 eye : eyes) best = Math.min(best, distance(eye, box));
		return best;
	}

	static double distance(Vec3 eye, AABB box) {
		double dx = Math.max(0, Math.max(box.minX - eye.x, eye.x - box.maxX));
		double dy = Math.max(0, Math.max(box.minY - eye.y, eye.y - box.maxY));
		double dz = Math.max(0, Math.max(box.minZ - eye.z, eye.z - box.maxZ));
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}

	static String name(Entity e) {
		return e.getType().getDescription().getString() + (e instanceof ServerPlayer sp ? " " + sp.getScoreboardName() : "");
	}

	/**
	 * The rotation the client used for this tick's hits (from its movement packet, or the last one). Every hit
	 * this tick came from a ray along it.
	 */
	public void rotation(float yaw, float pitch, float headYaw) {
		if (hits.isEmpty()) return;
		ArrayList<Hit> list = new ArrayList<>(hits);
		hits.clear();
		if (ac.movement.riding()) return;
		Vec3 dir = view(pitch, yaw);
		// a spear picks along the head, which still has last tick's yaw (see Blocks.rotation)
		Vec3[] dirs = holdsSpear(ac.player()) && headYaw != yaw ? new Vec3[] {dir, view(pitch, headYaw)} : new Vec3[] {dir};
		double push = pistonPush();
		for (Hit h : list) {
			double bestEntry = Double.MAX_VALUE;
			boolean clear = false;
			boolean aimed = false;
			hitBlock = null;
			look: for (Vec3 d : dirs) for (Vec3 eye : h.eyes) {
				double t = entry(eye, d, h.box.inflate(POS_SLACK + EPS + push), h.range + POS_SLACK + 2 * EPS + push);
				if (t < 0) continue;
				aimed = true;
				bestEntry = Math.min(bestEntry, t);
				// (well into a block, like everywhere else: only grazing the edge of one isn't a hit through it)
				if (push > 0 || !blocked(eye, d, t - EPS, null, 0.05)) {
					clear = true;
					break look;
				}
			}
			if (!aimed) {
				// a near miss looks like a bigger hitbox, a wide one like an aura
				boolean near = false;
				for (Vec3 d : dirs) for (Vec3 eye : h.eyes) near |= entry(eye, d, h.box.inflate(0.6), h.range + 0.6) >= 0;
				late(Check.AIM, near ? "Hitboxes" : "Kill Aura", 1, String.format(Locale.ROOT, "hit %s but looked away from it (yaw %.1f, pitch %.1f)", h.name, yaw, pitch));
			} else if (!clear) {
				if (h.acted) lock(Lock.SHORT);
				else if (!h.walled) late(Check.WALL, "Hit Through Wall", 1, "hit " + h.name + " through a block" + hitBlock(dev.wardenworks.anticheat.platform.V.level(ac.player())));
			}
		}
	}

	public void tickEnd() {
		if (!hits.isEmpty()) rotation(ac.movement.lastYaw(), ac.movement.lastPitch(), ac.movement.lastYaw());
		ServerPlayer p = ac.player();
		lastEye = p.getEyeHeight();
		boolean low = low(p);
		if (wasLow && !low) lowStamp = ac.lag.stamp();
		wasLow = low;
		if (lowStamp >= 0 && ac.lag.has(lowStamp)) {
			lowStamp = -1;
			lowTick = ac.clientTicks;
		}
		lastRange = p.getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE);
	}

	/** Same as Entity.calculateViewVector. */
	/**
	 * The attack range the client picks with, if it holds one (a spear): LocalPlayer.raycastHitResult reads it off
	 * the active item, the one in use or else the main hand.
	 */
	//#if MC >= 1.21.11
	static AttackRange reachItem(ServerPlayer p) {
		AttackRange ar = p.getMainHandItem().get(DataComponents.ATTACK_RANGE);
		if (ar == null && p.isUsingItem()) ar = p.getUseItem().get(DataComponents.ATTACK_RANGE);
		return ar;
	}
	//#endif

	/** Holds something with an attack range (spears came in 1.21.11). */
	static boolean holdsSpear(ServerPlayer p) {
		//#if MC >= 1.21.11
		return reachItem(p) != null;
		//#else
		return false;
		//#endif
	}

	/** The spear's min reach: the client's pick skips mobs nearer than this. 0 without one. */
	static double spearMinRange(ServerPlayer p) {
		//#if MC >= 1.21.11
		AttackRange ar = reachItem(p);
		return ar == null ? 0 : Math.max(ar.minRange(), ar.minCreativeRange());
		//#else
		return 0;
		//#endif
	}

	public static Vec3 view(float pitch, float yaw) {
		float h = pitch * (float) (Math.PI / 180.0);
		float i = -yaw * (float) (Math.PI / 180.0);
		float j = Mth.cos(i);
		float k = Mth.sin(i);
		float l = Mth.cos(h);
		float m = Mth.sin(h);
		return new Vec3(k * l, -m, j * l);
	}

	/** Distance along the ray where it enters the box (0 if it starts inside), or -1 if it misses within maxT. */
	static double entry(Vec3 o, Vec3 d, AABB b, double maxT) {
		if (b.contains(o)) return 0;
		double t0 = 0, t1 = maxT;
		double[] os = {o.x, o.y, o.z}, ds = {d.x, d.y, d.z};
		double[] mins = {b.minX, b.minY, b.minZ}, maxs = {b.maxX, b.maxY, b.maxZ};
		for (int i = 0; i < 3; i++) {
			if (Math.abs(ds[i]) < 1e-12) {
				if (os[i] < mins[i] || os[i] > maxs[i]) return -1;
				continue;
			}
			double a = (mins[i] - os[i]) / ds[i], c = (maxs[i] - os[i]) / ds[i];
			if (a > c) {
				double s = a;
				a = c;
				c = s;
			}
			t0 = Math.max(t0, a);
			t1 = Math.min(t1, c);
			if (t0 > t1) return -1;
		}
		return t0;
	}

	/**
	 * No straight line from any eye reaches the box within range without going well into a solid block the client
	 * surely has. Lines go toward the nearest spot of the box and a 4x4x4 grid of points through it, so a gap has to
	 * be smaller than a quarter of the mob to be missed. Like the client's pick, a line only has to get to where it
	 * enters the box: blocks inside the hitbox don't count (a crystal's box reaches half a block into its
	 * neighbours), and a line that gets in within reach counts even when the point it aims at is past reach (a hit at
	 * max reach had every inner point too far and was flagged behind a wall with no wall at all). A corner only counts
	 * as in the way when the line goes 0.05 into it.
	 */
	private boolean hidden(Vec3[] eyes, AABB box, double range) {
		hitBlock = null;
		Vec3 c = box.getCenter();
		for (Vec3 eye : eyes) {
			if (box.contains(eye)) return false;
			Vec3 near = new Vec3(Mth.clamp(eye.x, box.minX, box.maxX), Mth.clamp(eye.y, box.minY, box.maxY), Mth.clamp(eye.z, box.minZ, box.maxZ));
			if (reaches(eye, near.add(c.subtract(near).scale(0.01)), box, range)) return false;
			for (int i = 0; i < 4; i++)
				for (int j = 0; j < 4; j++)
					for (int k = 0; k < 4; k++) {
						Vec3 pt = new Vec3(Mth.lerp((i + 0.5) / 4, box.minX, box.maxX), Mth.lerp((j + 0.5) / 4, box.minY, box.maxY),
								Mth.lerp((k + 0.5) / 4, box.minZ, box.maxZ));
						if (reaches(eye, pt, box, range)) return false;
					}
		}
		// (with none in the way it's only too far)
		return hitBlock != null;
	}

	/** The line from the eye toward a point in the box gets into the box within range, with no block in the way. */
	private boolean reaches(Vec3 eye, Vec3 pt, AABB box, double range) {
		Vec3 to = pt.subtract(eye);
		double d = to.length();
		if (d < 1e-3) return true;
		Vec3 dir = to.scale(1 / d);
		double t = entry(eye, dir, box, d + 1e-6);
		if (t < 0) t = d;
		if (t > range) return false;
		return !blocked(eye, dir, t - EPS, null, 0.05);
	}

	/**
	 * Is there a block in the way before distance maxT? Only blocks you collide with count (so grass, flowers and
	 * cobwebs never do), and the ray has to hit their outline like the client's own pick does. Never counts the block
	 * at {@code skip}, and only when the ray goes well into a block (by {@code margin}), so grazing a corner doesn't.
	 */
	boolean blocked(Vec3 eye, Vec3 dir, double maxT, @Nullable BlockPos skip, double margin) {
		if (maxT <= 0) return false;
		ServerPlayer p = ac.player();
		ServerLevel level = dev.wardenworks.anticheat.platform.V.level(p);
		Vec3 end = eye.add(dir.scale(maxT));
		BlockPos eyePos = BlockPos.containing(eye);
		CollisionContext ctx = CollisionContext.of(p);
		// walk the blocks along the ray
		int x = Mth.floor(eye.x), y = Mth.floor(eye.y), z = Mth.floor(eye.z);
		int ex = Mth.floor(end.x), ey = Mth.floor(end.y), ez = Mth.floor(end.z);
		int sx = (int) Math.signum(dir.x), sy = (int) Math.signum(dir.y), sz = (int) Math.signum(dir.z);
		double tdx = sx == 0 ? Double.MAX_VALUE : Math.abs(1 / dir.x), tdy = sy == 0 ? Double.MAX_VALUE : Math.abs(1 / dir.y), tdz = sz == 0 ? Double.MAX_VALUE : Math.abs(1 / dir.z);
		double tmx = sx == 0 ? Double.MAX_VALUE : ((sx > 0 ? x + 1 - eye.x : eye.x - x) * tdx);
		double tmy = sy == 0 ? Double.MAX_VALUE : ((sy > 0 ? y + 1 - eye.y : eye.y - y) * tdy);
		double tmz = sz == 0 ? Double.MAX_VALUE : ((sz > 0 ? z + 1 - eye.z : eye.z - z) * tdz);
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int steps = 0; steps < 64; steps++) {
			m.set(x, y, z);
			if (!m.equals(eyePos) && !m.equals(skip) && solidHit(level, m, ctx, eye, end, margin)) {
				hitBlock = m.immutable();
				return true;
			}
			if (x == ex && y == ey && z == ez) break;
			if (tmx < tmy && tmx < tmz) {
				x += sx;
				tmx += tdx;
			} else if (tmy < tmz) {
				y += sy;
				tmy += tdy;
			} else {
				z += sz;
				tmz += tdz;
			}
		}
		return false;
	}

	/** The last block {@link #blocked} found in the way. */
	private @Nullable BlockPos hitBlock;

	/** For the flag's text: which block was in the way. */
	private String hitBlock(ServerLevel level) {
		return hitBlock == null ? "" : " (" + level.getBlockState(hitBlock).getBlock().getName().getString() + " at " + hitBlock.toShortString() + ")";
	}

	private boolean solidHit(ServerLevel level, BlockPos pos, CollisionContext ctx, Vec3 from, Vec3 to, double margin) {
		// (one that only just changed can still be the old one on their screen, same as for clicks)
		if (!level.isLoaded(pos) || ac.world.unsure(pos) || ac.world.settled(pos)) return false;
		BlockState s = level.getBlockState(pos);
		if (s.isAir() || s.getCollisionShape(level, pos, ctx).isEmpty()) return false;
		// their outline depends on what the player holds, which can change this tick
		if (s.getBlock() instanceof net.minecraft.world.level.block.ScaffoldingBlock || s.getBlock() instanceof net.minecraft.world.level.block.LightBlock) return false;
		VoxelShape outline = Blocks.outline(s, level, pos, ctx);
		if (outline.isEmpty()) return false;
		if (margin > 0) {
			for (AABB b : outline.toAabbs()) {
				AABB small = Blocks.core(b.move(pos), margin);
				if (small != null && small.clip(from, to).isPresent()) return true;
			}
			return false;
		}
		BlockHitResult hit = outline.clip(from, to, pos);
		return hit != null;
	}

	public @Nullable String describe() {
		return null;
	}
}
