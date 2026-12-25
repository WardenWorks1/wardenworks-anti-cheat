package dev.wardenworks.anticheat.checks;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Check;
import dev.wardenworks.anticheat.core.LogFile;
import dev.wardenworks.anticheat.platform.V;
import dev.wardenworks.anticheat.sim.BotSigns;
import dev.wardenworks.anticheat.world.ClientWorld;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

/**
 * Something plays for them: Baritone, area miners and dig outs, printers that aim. {@link BotSigns} tells that from a hand by
 * where they look. This gives it the looks, digs and clicks, and stops what it finds.
 * <p>
 * Caught, nothing they dig or place goes through, and a bot that walks goes back to where it got caught, every time. That lasts
 * 5 seconds the first time and longer each time after that, and it doesn't end while their looks still give them away. Trying
 * the same block over and over doesn't, people do that too when it won't break. What got them caught mostly still counts after
 * it: a bot is caught again in a moment, and a person takes it back down by playing. Leaving and joining again changes nothing.
 * <p>
 * On Bedrock only the aim counts: a stick or a finger turns the view in its own way, but nobody hits the exact middle of every
 * block with one. Not for spectators and creative.
 */
public final class Bots {
	/** How long it's held the first time, the second and so on, and at least that much after the last thing only a bot does (client ticks). */
	private static final int[] HOLD = {100, 300, 900, 2400};
	/** After this long without any of it, it starts from the first one again. */
	private static final int CALM = 12000;
	/** How often there's a flag while it goes on (server ticks). */
	private static final int AGAIN = 100;
	/** Caught again this close to where it was before, it goes back to the same spot. */
	private static final double SAME = 16;

	private final AcPlayer ac;
	private BotSigns signs = new BotSigns();
	/** Any of this counts for this player right now. Worked out once a tick. */
	private boolean watched;
	/** What it's caught for right now, until when, and how often that was lately. */
	private int sign = BotSigns.NONE, times;
	private long until, flagTick = -AGAIN;
	/** The last flag told us to do something about it (it doesn't in silent mode). */
	private boolean acts;
	/** So digging and placing gets refused. */
	private boolean held;

	private @Nullable Vec3 last;
	private boolean rode;
	/** When it last started or finished a block or placed one. */
	private long actTick = -1000;

	/** The last blocks it started to dig, and when it dug and placed. */
	private static final int KEEP = 128, COUNT = 32;
	private final BlockPos[] dug = new BlockPos[KEEP];
	private final long[] dugTick = new long[COUNT], placedTick = new long[COUNT];
	private int dugs, digs, places;

	/** How high its eyes are, how high they were before, and when that changed. */
	private double eye = 1.62, eyeWas;
	private long eyeTick = -1000;

	/** The last spot it stood on, and the one a walking bot goes back to. */
	private @Nullable Vec3 stood, anchor;
	private @Nullable ResourceKey<Level> stoodIn, anchorIn;
	private long anchorTick;

	/** What still counts for someone who left. {@code rest} is how much longer it's held, under 0 when that's over. */
	private record Gone(BotSigns signs, int sign, int times, long rest, boolean acts, long tick) {
	}

	private static final Map<UUID, Gone> GONE = new HashMap<>();

	public Bots(AcPlayer ac) {
		this.ac = ac;
		Arrays.fill(dugTick, -1000);
		Arrays.fill(placedTick, -1000);
	}

	/** Back within 10 minutes, it goes on where it was. */
	public void joined() {
		GONE.values().removeIf(g -> AntiCheat.serverTicks - g.tick > CALM);
		Gone g = GONE.remove(ac.uuid());
		if (g == null) return;
		signs = g.signs;
		signs.lost();
		sign = g.sign;
		times = g.times;
		until = ac.clientTicks + g.rest - (AntiCheat.serverTicks - g.tick);
		acts = g.acts;
		held = acts && sign != BotSigns.NONE;
	}

	/** Most people have nothing to keep. */
	public void left() {
		if ((times == 0 || ac.clientTicks - until > CALM) && Math.max(signs.score(BotSigns.AIM), signs.score(BotSigns.ALL)) < 3) return;
		GONE.put(ac.uuid(), new Gone(signs, sign, times, until - ac.clientTicks, acts, AntiCheat.serverTicks));
	}

	// ------------------------------------------------------------ what it does

	/** It starts to dig this block, or is done with it. */
	public void dig(BlockPos pos, boolean done) {
		if (!watched) return;
		ServerPlayer pl = ac.player();
		ServerLevel level = V.level(pl);
		if (!level.isLoaded(pos)) return;
		act('D', pos, null);
		if (!done) {
			dugTick[digs++ % COUNT] = ac.clientTicks;
			// (while it's held it only tries)
			if (!held && (dugs == 0 || !pos.equals(dug[(dugs - 1) % KEEP]))) dug[dugs++ % KEEP] = pos.immutable();
		}
		AABB b = outline(pl, level, pos);
		signs.dig(done, pos.getX(), pos.getY(), pos.getZ(), b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ, eye, otherEye(pl));
	}

	/** It clicks this block with a block in its hand. */
	public void place(BlockHitResult hit) {
		if (!watched) return;
		ServerPlayer pl = ac.player();
		// (with its eyes in the block there's nothing to aim at)
		if (hit.isInside() && ac.combat.eyesIn(pl, hit)) return;
		ServerLevel level = V.level(pl);
		BlockPos pos = hit.getBlockPos();
		if (!level.isLoaded(pos)) return;
		act('P', pos, hit);
		placedTick[places++ % COUNT] = ac.clientTicks;
		AABB b = outline(pl, level, pos);
		Vec3 at = hit.getLocation();
		signs.place(pos.getX(), pos.getY(), pos.getZ(), hit.getDirection().ordinal(), at.x - pos.getX(), at.y - pos.getY(), at.z - pos.getZ(), b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ, eye, otherEye(pl));
	}

	private void act(char what, BlockPos pos, @Nullable BlockHitResult hit) {
		actTick = ac.clientTicks;
		int i = (trail + TRAIL - 1) % TRAIL;
		acted[i] = what;
		on[i] = pos.asLong();
		clicked[i] = hit;
	}

	/** What they see of that block, 0 to 1. */
	private static AABB outline(ServerPlayer pl, ServerLevel level, BlockPos pos) {
		VoxelShape s = level.getBlockState(pos).getShape(level, pos, CollisionContext.of(pl));
		if (s.isEmpty()) return FULL;
		AABB b = s.bounds();
		return b.getSize() > 0.999 || !ClientWorld.antiEspFakes(pl, pos) ? b : FULL;
	}

	private static final AABB FULL = new AABB(0, 0, 0, 1, 1, 1);

	/** Dig or place anything? Not right now. */
	public boolean holds() {
		return held;
	}

	// ------------------------------------------------------------ one tick of its game

	/** A tick of its game is over, so we know where it is and where it looked. */
	public void tick() {
		ServerPlayer pl = ac.player();
		watched = watches(pl);
		boolean rides = ac.movement.riding();
		// (in a boat its own spot is never sent)
		Vec3 at = rides ? pl.position() : ac.movement.lastSpot();
		signs.older = ac.bed != null && !ac.bed.ticksItself();
		signs.aimOnly = ac.bed != null && ac.bed.geyser();
		if (!watched || at == null) {
			// (dead, still loading the world or in creative: nothing gets refused, but the time goes on)
			signs.lost();
			last = null;
			held = false;
			if (ac.clientTicks >= until) letGo();
			return;
		}
		if (rides != rode || rides && last != null && last.distanceToSqr(at) > 1.0E-6) {
			// getting on or off, or on its way in a boat: that's no walking and no aiming
			signs.lost();
			last = at;
			rode = rides;
			if (ac.clientTicks >= until) letGo();
			held = acts && sign != BotSigns.NONE;
			return;
		}
		double walked = last == null || rides ? 0 : Math.hypot(at.x - last.x, at.z - last.z);
		float yaw = ac.movement.lastYaw(), pitch = ac.movement.lastPitch();
		signs.tick(at.x, at.y, at.z, yaw, pitch, walked > 0.03 || ac.clientTicks - actTick < 40);
		last = at;
		remember(at, yaw, pitch);
		eyes(pl);
		int s = signs.sign();
		if (s != BotSigns.NONE) caught(s);
		if (ac.clientTicks >= until) letGo();
		held = acts && sign != BotSigns.NONE;
		if (rides) return;
		if (held) {
			if (sign != BotSigns.AIM && walked > 0.03) putBack(pl, at);
		} else if ((pl.onGround() || pl.isInWater() || pl.onClimbable()) && !ac.awaitingTeleport()) stands(pl);
	}

	private void stands(ServerPlayer pl) {
		stood = pl.position();
		stoodIn = pl.level().dimension();
	}

	private boolean watches(ServerPlayer pl) {
		return ac.skipReason == null && !ac.fake && AntiCheat.config.enabled && AntiCheat.config.on(Check.BOT.id) && !ac.spared()
				&& (ac.bed == null || ac.bed.on()) && ac.clientLoaded && !pl.isDeadOrDying() && !pl.isSleeping()
				&& !ac.mightBeSpectator() && (!ac.mightBeCreative() || AntiCheat.config.checkCreative);
	}

	private void eyes(ServerPlayer pl) {
		double now = height(pl, pl.getPose());
		if (Math.abs(now - eye) < 0.01) return;
		eyeWas = eye;
		eye = now;
		eyeTick = ac.clientTicks;
	}

	private double height(ServerPlayer pl, Pose pose) {
		// (Java before 1.14 only ducks a little)
		return pose == Pose.CROUCHING && ac.bed != null && !ac.bed.geyser() && !ac.bed.plays(477) ? pl.getEyeHeight(Pose.STANDING) - 0.08 : pl.getEyeHeight(pose);
	}

	/** The other height its eyes may be at right now, 0 when it's surely the one we have. */
	private double otherEye(ServerPlayer pl) {
		Pose pose = pl.getPose();
		if (pose == Pose.STANDING && pl.isShiftKeyDown()) return height(pl, Pose.CROUCHING);
		if (pose == Pose.CROUCHING && !pl.isShiftKeyDown()) return height(pl, Pose.STANDING);
		return ac.clientTicks - eyeTick < 40 ? eyeWas : 0;
	}

	// ------------------------------------------------------------ things that happen to it

	/** It took a teleport. */
	public void teleported() {
		signs.moved();
		last = null;
		// (a home or a warp while it's held: back to there from now on)
		ServerPlayer pl = ac.player();
		if (held && (stood == null || stoodIn != pl.level().dimension() || !near(stood, pl.position())) && !ac.awaitingTeleport()) stands(pl);
	}

	/** We set where it looks, so nobody aimed that. */
	public void turned() {
		signs.given(ac.movement.lastYaw(), ac.movement.lastPitch());
	}

	/** Another world, or a new life. */
	public void respawned() {
		signs.lost();
		last = null;
	}

	/** Starts over: staff had a look and it's fine. */
	public void forget() {
		signs.forget();
		sign = BotSigns.NONE;
		held = acts = false;
		times = 0;
		anchor = null;
		dugs = 0;
		Arrays.fill(dugTick, -1000);
		Arrays.fill(placedTick, -1000);
		flagTick = -AGAIN;
	}

	// ------------------------------------------------------------ caught

	private void caught(int found) {
		if (sign == BotSigns.NONE) {
			if (ac.clientTicks - until > CALM) times = 0;
			until = ac.clientTicks + HOLD[Math.min(times++, HOLD.length - 1)];
			signs.caught(found);
			sign = found;
		} else {
			until = Math.max(until, ac.clientTicks + HOLD[0]);
			// (one that walks stays one, also when its aim gives it away next)
			if (sign == BotSigns.AIM) sign = found;
		}
		if (AntiCheat.serverTicks - flagTick < AGAIN) return;
		flagTick = AntiCheat.serverTicks;
		int d = lately(dugTick), p = lately(placedTick);
		boolean builds = p > d && (found == BotSigns.AIM || p >= 8), mines = !builds && (d >= 2 || found == BotSigns.AIM);
		boolean random = signs.random(found);
		int n = found == BotSigns.ALL ? signs.times(BotSigns.AIM) + signs.times(BotSigns.PATH) : signs.times(found);
		acts = ac.flag(Check.BOT, builds ? "Auto Build" : random || !mines ? "Baritone" : shape(), 1, did(found, n, random, signs.grid(), builds, mines)
				+ String.format(Locale.ROOT, " (aim %.0f, shake %.0f, path %.0f)", signs.score(BotSigns.AIM), signs.score(BotSigns.WOBBLE), signs.score(BotSigns.PATH)));
		if (trailTick + 1200 > AntiCheat.serverTicks) return;
		trailTick = AntiCheat.serverTicks;
		LogFile.write(looks());
	}

	private void letGo() {
		signs.letGo();
		sign = BotSigns.NONE;
		held = false;
	}

	/** What it did, for staff. It's read right after "They ". */
	public static String did(int sign, int times, boolean random, boolean grid, boolean builds, boolean mines) {
		String what = builds ? " while building" : mines ? " while mining" : " while walking";
		// (those go up to a degree off to the side, so it's not the exact middle)
		String noise = random ? " with Baritone's small random turns" : "", middle = random ? "the middle of " : "the exact middle of ";
		String on = (!builds && !(grid && sign == BotSigns.AIM) ? middle : random ? "even spots on " : "perfectly even spots on ") + count(times, "block");
		return switch (sign) {
			case BotSigns.WOBBLE -> "shook their view left and right at random for " + count(Math.max(1, Math.round(times / 20.0F)), "second") + what;
			case BotSigns.PATH -> "looked at " + middle + "the next block on " + count(times, "step") + noise + what;
			case BotSigns.ALL -> random ? "aimed at exact spots and shook their view at random" + what : "looked at " + on + what;
			default -> "aimed at " + on + noise + what;
		};
	}

	private static String count(int n, String of) {
		return n + " " + of + (n == 1 ? "" : "s");
	}

	/** How many of those were in the last 10 seconds. */
	private int lately(long[] ticks) {
		int n = 0;
		for (long t : ticks) if (ac.clientTicks - t < 200) n++;
		return n;
	}

	/** What kind of digging it is, by the shape of the last blocks. */
	private String shape() {
		int n = Math.min(dugs, KEEP);
		if (n < 8) return "Auto Mine";
		BlockPos first = dug[(dugs - n) % KEEP], b = first;
		int x0 = b.getX(), x1 = x0, y0 = b.getY(), y1 = y0, z0 = b.getZ(), z1 = z0, ups = 0;
		for (int i = dugs - n + 1; i < dugs; i++) {
			int before = b.getY();
			b = dug[i % KEEP];
			if (b.getY() > before) ups++;
			x0 = Math.min(x0, b.getX());
			x1 = Math.max(x1, b.getX());
			y0 = Math.min(y0, b.getY());
			y1 = Math.max(y1, b.getY());
			z0 = Math.min(z0, b.getZ());
			z1 = Math.max(z1, b.getZ());
		}
		double wide = Math.min(x1 - x0, z1 - z0) + 1, far = Math.max(x1 - x0, z1 - z0) + 1, high = y1 - y0 + 1;
		// (a thin tunnel, a shaft, or ores here and there)
		if (wide < 3 || n < 0.2 * wide * far * high) return "Auto Mine";
		return ups <= n / 16 && b.getY() < first.getY() ? "Dig Out" : "Area Miner";
	}

	/**
	 * It walks, so it goes back. To the same spot when it was caught around here before, or a few steps after every hold would
	 * get it along.
	 */
	private void putBack(ServerPlayer pl, Vec3 at) {
		if (!AntiCheat.config.setbacks || ac.awaitingTeleport()) return;
		ResourceKey<Level> world = pl.level().dimension();
		if (anchor == null || anchorIn != world || ac.clientTicks - anchorTick > CALM || !near(anchor, at) || !Loose.free(pl, anchor)) {
			anchor = stood != null && stoodIn == world && near(stood, at) && Loose.free(pl, stood) ? stood : null;
			anchorIn = world;
		}
		anchorTick = ac.clientTicks;
		// (in the air with nowhere to go back to: one tick back, and it falls from there like anyone would)
		if (ac.bed != null && pl.isFallFlying()) ac.bed.dropElytra(pl);
		else if (anchor == null || pl.isFallFlying()) {
			if (ac.bed != null) ac.bed.timerFailed();
			else ac.movement.timerFailed();
		} else if (ac.bed != null) ac.bed.hold(pl, anchor);
		else if (!ac.movement.hold(anchor)) ac.guard.put(anchor, "bot");
	}

	/** Not far, and not up out of a hole it fell into: it's no way home. */
	private static boolean near(Vec3 spot, Vec3 at) {
		return spot.y - at.y <= 1.3 && spot.distanceToSqr(at) < SAME * SAME;
	}

	// ------------------------------------------------------------ the log

	/** Its last looks, digs and clicks. When a flag is wrong, that's what it takes to find out why. */
	private static final int TRAIL = 120;
	private final double[][] looked = new double[TRAIL][5];
	private final char[] acted = new char[TRAIL];
	private final long[] on = new long[TRAIL];
	private final BlockHitResult[] clicked = new BlockHitResult[TRAIL];
	private int trail;
	private long trailTick = -1200;

	private void remember(Vec3 at, float yaw, float pitch) {
		int i = trail++ % TRAIL;
		double[] l = looked[i];
		l[0] = at.x;
		l[1] = at.y;
		l[2] = at.z;
		l[3] = yaw;
		l[4] = pitch;
		acted[i] = 0;
	}

	private String looks() {
		StringBuilder b = new StringBuilder("  last looks of ").append(ac.name()).append(" (x y z yaw pitch, D digs or P places after it):");
		for (int i = Math.max(0, trail - TRAIL); i < trail; i++) {
			double[] l = looked[i % TRAIL];
			b.append(String.format(Locale.ROOT, "%s%.4f %.4f %.4f %.3f %.3f", (i & 3) == 0 ? "\n    " : "; ", l[0], l[1], l[2], l[3], l[4]));
			if (acted[i % TRAIL] == 0) continue;
			b.append(' ').append(acted[i % TRAIL]).append(' ').append(BlockPos.of(on[i % TRAIL]).toShortString().replace(" ", ""));
			BlockHitResult hit = clicked[i % TRAIL];
			if (hit != null) b.append(' ').append(hit.getDirection().getSerializedName()).append(String.format(Locale.ROOT, " %.3f %.3f %.3f", hit.getLocation().x, hit.getLocation().y, hit.getLocation().z));
		}
		return b.toString();
	}
}
