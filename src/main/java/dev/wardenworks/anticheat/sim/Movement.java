package dev.wardenworks.anticheat.sim;

import dev.wardenworks.anticheat.world.ClientBorder;
import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Check;
import dev.wardenworks.anticheat.core.Known;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundPlayerAbilitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveMobEffectPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateMobEffectPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Movement checks. Each client tick we step a copy of the player ({@link SimPlayer}) with vanilla's movement code
 * and the keys the client says it pressed, and compare with where it says it went. Things we can't know exactly
 * (when a knockback arrived, item use, rockets, a hit slowing you) are tried both ways and the closest wins. Only a
 * client that ends up somewhere no legit tick could take it gets set back.
 */
public final class Movement {
	/** A real match is exact (same code, same numbers). This is just float noise. */
	static final double MATCH = 1e-4;
	/** The vanilla client doesn't send a position until it moved this far. */
	static final double UNSENT = 2.0E-4;
	/** Blocks of movement past what's possible before a setback. */
	static final double SETBACK_AT = 0.045;
	/** Caught again within this many client ticks: back to the same spot as last time, not just one tick back. */
	static final int REPEAT_TICKS = 60;
	/** How old and how far a saved spot can be and still be used for a setback. */
	static final int SAFE_AGE = 200;
	static final double SAFE_DIST = 10;
	/** Advantage forgiven per tick, so tiny leftovers never add up. */
	static final double DECAY = 0.002;
	/** How far past the allowance one tick may go without adding up (a cheat worth having goes way past it). */
	static final double TICK_SLACK = 0.004;
	static final int MAX_GUESSES = 48;
	/** Other states we keep when we can't tell yet which packets the client had (they all matched it exactly). */
	static final int MAX_ALTS = 3;
	/** Ticks after starting fresh, while we learn the client's speed. */
	static final int WARMUP = 5;
	/**
	 * After those, until the client answers the ping sent when we started fresh, misses still get some slack, but only
	 * this many blocks of it in all. A client that holds its answer back (or lags a lot) can't use the wait to fly off.
	 */
	static final double WARM_WAIT_SLACK = 1.0;

	/** A packet that changes how the client moves. push: how hard it pushes, null if it's no push. */
	private record Event(int seq, int stamp, @Nullable Vec3 push, Consumer<SimPlayer> apply, String what, double room) {
	}

	private final AcPlayer ac;
	private @Nullable SimPlayer sim;
	private final SimPlayer.State base = new SimPlayer.State();
	private final SimPlayer.Plan plan = new SimPlayer.Plan();
	private final ArrayDeque<Event> events = new ArrayDeque<>();
	/** Packets at the front of the queue that are already in our copy (only while an alternative still lacks them). */
	private int used;
	private SimPlayer.State[] alts = new SimPlayer.State[MAX_ALTS + 1], nextAlts = new SimPlayer.State[MAX_ALTS + 1];
	private int[] altUsed = new int[MAX_ALTS + 1], nextK = new int[MAX_ALTS + 1], nextH = new int[MAX_ALTS + 1];
	/** How each exact state of this tick was run, to run it again from the other slime phase. */
	private final int[] nextB = new int[MAX_ALTS + 1], nextJd = new int[MAX_ALTS + 1];
	private final boolean[] nextAtk = new boolean[MAX_ALTS + 1], nextUse = new boolean[MAX_ALTS + 1];
	private final SimPlayer.Fly[] nextFly = new SimPlayer.Fly[MAX_ALTS + 1];
	private final boolean[] nextEarly = new boolean[MAX_ALTS + 1];
	/** This guess: the sprint was on before the client's tick started (see run). */
	private boolean early;
	private final SimPlayer.State phaseTmp = new SimPlayer.State(), borderTmp = new SimPlayer.State();
	private long phaseFlipTick = -1000;
	/** Client tick it last stopped dead for a tick (see tickInner). */
	private long deadStopTick = -1000;
	private static final int DEAD_STOP_EVERY = 20;
	/** How the state we went on with this tick was run. */
	private int pFrom, pB, pJd;
	private boolean pAtk, pUse;
	private SimPlayer.Fly pFly = SimPlayer.Fly.NONE;
	private int altCount;
	private int seq;
	private final Int2IntOpenHashMap teleportSeq = new Int2IntOpenHashMap();
	private final Known<Integer> food;
	private final VehicleCheck vehicles;

	private Input input = Input.EMPTY, prevInput = Input.EMPTY;
	private float yaw, pitch;
	/** Where the client last said it was, and where its own "last sent position" is (not moved by teleports). */
	private Vec3 lastSent;
	private @Nullable Vec3 clientLast;
	/** This tick's packet said it's on the ground. Stayed put: it had no position in it. */
	private boolean saysGround, saysAir, stayedPut;
	/** The client's last packet said it ran into a wall. */
	private boolean saysWall;
	private long groundSeenTick;
	private double airFromY;
	private boolean predicting, needsReset = true, fresh = true;
	/** We lost track of the client's jump timer (it isn't on the server's copy, and a setback can put us out of step). */
	private boolean jumpUnsure = true;
	/** Ticks in a row it said it was in the air while surely standing on the ground. */
	private int airLies;
	private static final int[] JUMP_KEEP = {-1}, JUMP_EITHER = {0, 2};
	private String followWhy = "starting";
	private int warmup;
	private double warmWaitSpent;
	/** Stamp when we last started fresh: packets sent before it may still be on the way, so we stay lenient. */
	private int resetStamp;
	private double advantage;
	private int rideStamp = -1, riddenVehicle = -1;
	/** Where the last "gets on" or "gets off" was among the packets we sent. */
	private int rideSeq = -1;
	private long riptideUntil = -1;
	/** Rockets pulling this player: id to {added stamp, removed stamp or -1}. */
	private final Int2ObjectOpenHashMap<int[]> rockets = new Int2ObjectOpenHashMap<>();
	/** Pongs we had at the end of the last client tick. A rocket pulls at the end of the tick the client got it in. */
	private int prevConfirmed;
	/** Item use: client tick it started, how long it lasts. */
	private long useStart = -1;
	private int useLength;
	private long lastUsing = -100;
	/**
	 * Client tick it stopped using the item in its main hand without a word (-1: no such tick open). A hotbar number key
	 * does that: the client drops the use and walks at full speed in that same tick, and only sends the new slot as the
	 * next tick starts (Minecraft.tick: gameMode.tick comes before the keys). That flagged No Slow.
	 */
	private long useDropped = -1;
	/** Client tick the last slot packet we were owed for that didn't come. */
	private long slotUnpaid = -1000;
	private static final int SLOT_UNPAID_EVERY = 100;
	/** The last "not using an item" we sent about the player itself, and the first "using" since this use started. */
	private int notUsingStamp = -1, usingStamp = -1;
	/** The newest hand item sent (see handItemSent), its stamp while on its way, and the client tick it surely got there. */
	private final ItemStack[] handSent = {ItemStack.EMPTY, ItemStack.EMPTY};
	private final int[] handStamp = {-1, -1};
	private final long[] handGotTick = {Long.MIN_VALUE, Long.MIN_VALUE};
	private boolean staleNotUsing;
	/**
	 * A use the server turned down (a plugin cancelled it, a protected spawn): the client started eating or blocking
	 * anyway and walks slowly until it hears about it. The item, its hand, how long it can last (client ticks), and the
	 * first "not using" sent since.
	 */
	private ItemStack refused = ItemStack.EMPTY;
	private net.minecraft.world.InteractionHand refusedHand = net.minecraft.world.InteractionHand.MAIN_HAND;
	private long refusedUntil = -1;
	private int refusedStamp = -1;
	private ItemStack useStack = ItemStack.EMPTY;
	/** The server's own stack {@link #useStack} was copied from. */
	private @Nullable ItemStack useLive;

	/**
	 * Remembers what it's using. A copy: the server's stack is empty the moment it finishes the last one (every potion),
	 * while the client still walks at eating speed until it hears about that. Without it that flagged Air Stop.
	 */
	private void using(ItemStack live) {
		if (live == useLive && !useStack.isEmpty() || live.isEmpty()) return;
		useLive = live;
		useStack = live.copy();
	}

	private final ArrayDeque<Vec3> history = new ArrayDeque<>();
	private boolean sprintFlagged;
	/** The last spot with nothing unexplained, and the last such spot standing on something. Setbacks go there. */
	private @Nullable Vec3 safePos, groundPos, anchorPos;
	private Vec3 safeDelta = Vec3.ZERO, groundDelta = Vec3.ZERO, anchorDelta = Vec3.ZERO;
	private long safeTick, groundTick, anchorUntil;
	private @Nullable Vec3 setbackTo;
	/** Last tick matched exactly with nothing allowed for, so its wall bump is the client's too. */
	private boolean trustCollision;
	/** For the tests: the most a check got past the allowance without a flag, and on how many ticks. */
	public double maxExcess;
	public long excessTicks;
	/** For the tests: nanoseconds spent in the movement check. */
	public long nanos;
	/** For the tests: ticks spent following (not checked), and why last. */
	public long followTicks;
	public String followNote = "";
	/** Only the self test turns this on. */
	public static boolean testNotes;
	/** For the tests: why some ticks that didn't match got let through. */
	public final java.util.List<String> allowNotes = new java.util.ArrayList<>();

	// this client tick
	private boolean gAttackSprint, gGlide, gSprintStart, gRelease, gSlot;
	private @Nullable Boolean gFly;

	/** Client ticks we compared, and how many matched exactly. */
	public long checkedTicks, exactTicks;

	// for /anticheat info
	private double lastOffset;
	private int lastGuesses;
	private String lastNote = "";
	private @Nullable Guess lastGuess;
	private double lastAllow;

	private record Guess(Input keys, boolean sprinting, int k, int total, int must, int can, int alts, int rockets, int boostMin, int boostMax,
			double fromY, double fromVy, boolean fromGround, double y, double vy, boolean ground, double speed,
			Map<net.minecraft.core.Holder<net.minecraft.world.effect.MobEffect>, net.minecraft.world.effect.MobEffectInstance> effects) {
		String text() {
			StringBuilder e = new StringBuilder();
			for (var m : effects.values()) e.append(e.isEmpty() ? "" : ", ").append(m.getEffect().unwrapKey().map(dev.wardenworks.anticheat.platform.V::path).orElse("?")).append(' ').append(m.getAmplifier() + 1);
			return String.format(Locale.ROOT,
					"keys %s%s, packets %d of %d (sure %d, maybe %d), %d other guesses, rockets %d (%d-%d), y %.4f vy %.4f%s to y %.4f vy %.4f%s, speed %.4f, effects %s",
					Movement.keys(keys), sprinting ? " sprinting" : "", k, total, must, can, alts, rockets, boostMin, boostMax, fromY, fromVy,
					fromGround ? " (ground)" : "", y, vy, ground ? " (ground)" : "", speed, e.isEmpty() ? "none" : e);
		}
	}

	public Movement(AcPlayer ac) {
		this.ac = ac;
		ServerPlayer p = ac.player();
		yaw = p.getYRot();
		pitch = p.getXRot();
		lastSent = p.position();
		food = new Known<>(p.getFoodData().getFoodLevel());
		vehicles = new VehicleCheck(ac);
	}

	// ------------------------------------------------------------ client packets

	/** A movement packet. Returns true to drop it (a setback was sent instead). */
	public boolean move(ServerboundMovePlayerPacket p, boolean echo) {
		if (echo) {
			// the answer to a teleport or turn: no tick, just where it is now
			yaw = p.getYRot(yaw);
			pitch = p.getXRot(pitch);
			if (p.hasRotation()) {
				echoYaw = yaw;
				echoPitch = pitch;
				echoKnown = true;
			}
			if (p.hasPosition()) {
				lastSent = new Vec3(p.getX(0), p.getY(0), p.getZ(0));
				// the client is at the teleport now; a riptide follow measures from here, not from before it
				clientLast = lastSent;
				ripMax = -1;
				if (sim != null && !needsReset) sim.setPos(lastSent);
			}
			if (sim != null) {
				sim.setYRot(yaw);
				sim.setXRot(pitch);
			}
			return false;
		}
		// No rotation in a tick's packet means it's the same as the last one a tick sent (LocalPlayer.yRotLast).
		// A teleport answer doesn't count: the client sends its rotation then but doesn't remember it as sent, so
		// turning back to where it was before the teleport sends nothing.
		if (!p.hasRotation() && sentKnown) {
			yaw = sentYaw;
			pitch = sentPitch;
		}
		yaw = p.getYRot(yaw);
		pitch = p.getXRot(pitch);
		if (p.hasRotation()) {
			echoKnown = false;
			if (!sentKnown || !sameSpot(p)) priorKnown = false;
			else if (yaw != sentYaw) {
				priorYaw = sentYaw;
				priorPitch = sentPitch;
				priorKnown = true;
			}
			sentYaw = yaw;
			sentPitch = pitch;
			sentKnown = true;
		}
		// The head yaw the client picked with: Player.aiStep copies the yaw to the head every tick, and the pick
		// (Minecraft.tick, before the player ticks) uses the head with a spear (AttackRange.getClosesetHit).
		float head = tickYawKnown ? tickYaw : yaw;
		tickYaw = yaw;
		tickYawKnown = true;
		ac.combat.rotation(yaw, pitch, head);
		ac.blocks.rotation(yaw, pitch, head);
		Vec3 claimed = p.hasPosition() ? new Vec3(p.getX(0), p.getY(0), p.getZ(0)) : null;
		return tick(claimed, p);
	}

	/** Does this packet leave the player right where the last one had it? */
	public boolean sameSpot(ServerboundMovePlayerPacket p) {
		return !p.hasPosition() || lastSent != null && lastSent.distanceToSqr(p.getX(0), p.getY(0), p.getZ(0)) < 1.0E-12;
	}

	public void afterMove(ServerboundMovePlayerPacket p) {
		// what vanilla took from the packet (or its own correction), before the server tick runs the player's own
		// physics, which can't see the blocks the client doesn't have yet
		groundAfterMove = ac.player().onGround();
		groundKnown = true;
	}

	private boolean groundAfterMove, groundKnown;

	/**
	 * Puts back the ground state the client's last movement packet left, for digging. The server ticks the player's
	 * physics too, and right after it breaks a block the client hasn't heard about yet it has the player falling into
	 * that hole, while the client still stands. Digging speed is 5 times slower in the air, so the server would then
	 * disagree on a block the client broke right away.
	 */
	public void restoreGround() {
		if (groundKnown && !riding()) ac.player().setOnGround(groundAfterMove);
	}

	/** A client tick ended without a movement packet: it moved less than {@link #UNSENT} and didn't turn. */
	public void tickWithoutMove() {
		if (sentKnown) {
			yaw = sentYaw;
			pitch = sentPitch;
		}
		tick(null, null);
	}

	public void input(Input in) {
		input = told = in;
		untoldForward = false;
	}

	/** The keys in the client's last key packet. {@link #input} is what we go by: those, and W with untoldForward. */
	private Input told = Input.EMPTY;
	private boolean untoldForward;
	/** The rotation in its last teleport answer, while no tick has sent a newer one. */
	private float echoYaw, echoPitch;
	private boolean echoKnown;
	/** What it had sent before its last turn, when that turn came while it stood still (a building mod aiming a block). */
	private float priorYaw, priorPitch;
	private boolean priorKnown;

	private static boolean anyDirection(Input in) {
		return in.forward() || in.backward() || in.left() || in.right();
	}

	/**
	 * Some clients leave out a packet (seen on a live server): they walk with W held and never say so, or go on with the
	 * rotation a teleport gave them while the last one they sent is older. Their moves are normal ones, a step of
	 * walking, but not for the keys and rotation we had, which flagged Speed and Omni Sprint. So when a move goes off some
	 * other way than what we have, try W, and the rotations it did tell us. Only taken when the move fits exactly, so it
	 * never lets anything go faster or another way than a real player could.
	 */
	private void untold(SimPlayer s, Vec3 claimed, boolean turned, int must, int can, int boosts, boolean[] uses) {
		if (warmup > 0) return;
		Vec3 v = s.getDeltaMovement();
		double ax = claimed.x - s.getX() - v.x, az = claimed.z - s.getZ() - v.z, a = Math.sqrt(ax * ax + az * az);
		s.save(base);
		if (untoldForward) {
			if (fits(s, claimed, must, can, boosts, uses)) return;
			// let go of it again
			Input w = input;
			input = told;
			// neither fits (a wall, a block it sees differently): go by which way it went
			if (!fits(s, claimed, must, can, boosts, uses) && a >= 0.003 && along(w, yaw, ax, az) > 0.5 * a) input = w;
			else untoldForward = false;
			return;
		}
		if (a < 0.003) return;
		if (!anyDirection(told)) {
			Input w = new Input(true, false, false, false, told.jump(), told.shift(), told.sprint());
			if (along(w, yaw, ax, az) < 0.99 * a) return;
			input = w;
			if (fits(s, claimed, must, can, boosts, uses)) {
				untoldForward = true;
				ac.note("movement: walks forward without having said so");
			} else input = told;
			return;
		}
		if (turned || along(input, yaw, ax, az) > 0.999 * a) return;
		if (echoKnown && turnsOut(s, claimed, echoYaw, echoPitch, ax, az, a, must, can, boosts, uses)) return;
		if (priorKnown) turnsOut(s, claimed, priorYaw, priorPitch, ax, az, a, must, can, boosts, uses);
	}

	/** Goes on with this rotation if the move fits it exactly. */
	private boolean turnsOut(SimPlayer s, Vec3 claimed, float y, float x, double ax, double az, double a, int must, int can, int boosts, boolean[] uses) {
		if (y == yaw || along(input, y, ax, az) < 0.99 * a) return false;
		float wasYaw = yaw, wasPitch = pitch;
		yaw = y;
		pitch = x;
		if (!fits(s, claimed, must, can, boosts, uses)) {
			yaw = wasYaw;
			pitch = wasPitch;
			return false;
		}
		sentYaw = tickYaw = y;
		sentPitch = x;
		echoKnown = priorKnown = false;
		ac.note(String.format(Locale.ROOT, "movement: still turned to %.1f, not %.1f", y, wasYaw));
		return true;
	}

	/** How far a sideways push goes the way these keys walk with this yaw. */
	private static double along(Input in, float yaw, double x, double z) {
		double f = (in.forward() ? 1 : 0) - (in.backward() ? 1 : 0), l = (in.left() ? 1 : 0) - (in.right() ? 1 : 0), len = Math.sqrt(f * f + l * l);
		if (len == 0) return 0;
		double r = Math.toRadians(yaw), sin = Math.sin(r), cos = Math.cos(r);
		return (x * (l * cos - f * sin) + z * (f * cos + l * sin)) / len;
	}

	/** Does this move fit the keys and rotation we go by now? Leaves the copy how it was. */
	private boolean fits(SimPlayer s, Vec3 claimed, int must, int can, int boosts, boolean[] uses) {
		boolean fit = false;
		for (int k = can; k >= Math.max(must, used) && !fit; k--) {
			for (int u = 0; u < uses.length && !fit; u++) {
				s.load(base);
				run(s, used, k, boosts, false, uses[u], SimPlayer.Fly.NONE, ac.clientSprinting, -1);
				fit = offset(s, claimed) <= MATCH;
			}
		}
		s.load(base);
		return fit;
	}

	public Input input() {
		return input;
	}

	/** The client toggled flying (double jump) or landed. Returns true to drop. */
	public boolean flyingPacket(boolean flying) {
		gFly = flying;
		if (flying && !ac.abilities.maybe(a -> a.mayfly()) && !ac.mightBeSpectator()) {
			ac.flag(Check.BADPACKETS, "Fake Flying", 1, "said it started flying but isn't allowed to fly");
		}
		return false;
	}

	public boolean startFallFlying() {
		gGlide = true;
		return false;
	}

	/**
	 * Returns true to drop it. A sprint start the vanilla client can't make (blind, too hungry) never reaches the
	 * server, so the server never gives the sprint speed; our copy then moves at walking speed and the extra speed
	 * gets put back.
	 */
	public boolean sprintCommand(boolean start) {
		if (!start) return false;
		gSprintStart = true;
		String why = cantSprint();
		return why != null && ac.flag(Check.SPRINT, why.equals("blind") ? "Blind Sprint" : "Hungry Sprint", 1, "started sprinting while " + why);
	}

	/** Client tick since when the client has surely been too hungry to sprint, or -1. */
	private long hungrySince = -1;

	/**
	 * Too hungry to sprint for a few ticks already. Right when the food drops to 6 the client still has a tick of
	 * sprint speed (its speed is from the tick before), so the first ticks get some slack. A client that keeps
	 * sprinting while hungry still gets caught right after.
	 */
	private boolean hungryForSure() {
		if (!food.surely(f -> f <= 6)) {
			hungrySince = -1;
			return false;
		}
		if (hungrySince < 0) hungrySince = ac.clientTicks;
		return ac.clientTicks - hungrySince >= 3;
	}

	private @Nullable String cantSprint() {
		if (riding() || ac.mightBeSpectator()) return null;
		if (food.surely(f -> f <= 6) && !ac.abilities.maybe(a -> a.mayfly())) return "too hungry";
		if (predicting && sim != null && warmup == 0 && sim.hasEffect(MobEffects.BLINDNESS) && !hasPending()) return "blind";
		return null;
	}

	public boolean vehicleMove(ServerboundMoveVehiclePacket p) {
		return vehicles.move(p);
	}

	/** End of a client tick. */
	public void vehicleTick() {
		vehicles.tickEnd();
	}

	/** The server pushed some entity. If it's the one the player steers, that's how fast it goes from then on. */
	public void entityPushed(int id, Vec3 v) {
		vehicles.pushed(id, v);
	}

	/** The server put what the player rides somewhere else. */
	public void vehicleCorrected(int id, Vec3 to) {
		vehicles.corrected(id, to);
	}

	/** Let go of the jump key on an animal. */
	public void rideJump(int power) {
		vehicles.dash(power);
	}

	/**
	 * A hit this tick. A hit with knockback (sprinting, or a Knockback sword) on something the client thinks it hurt
	 * (Player.causeExtraKnockback) slows it and stops its sprint: a crystal hit with a Knockback sword slows you even
	 * walking. It only ever slows, so it's allowed whenever it could happen.
	 */
	public void attacked(boolean canSlow) {
		if (canSlow) gAttackSprint = true;
		attackTick = ac.clientTicks;
	}

	/**
	 * Riptide: the farthest this tick's move can go (-1 when we can't tell), the strength of a throw this tick, and
	 * pushes we sent since last tick. A throw adds its strength (and 1.2 up from the ground); after that only gravity
	 * and swimming can add a little.
	 */
	private double ripMax = -1, ripThrow, ripKnock, lastMoveLength;

	/** Checks a riptide move against what the throw allows. True if it went too far (set back). */
	private boolean riptideBound(@Nullable Vec3 claimed) {
		ServerPlayer pl = ac.player();
		double thrown = ripThrow, knock = ripKnock;
		ripThrow = 0;
		ripKnock = 0;
		if (claimed == null || clientLast == null) return false;
		double d = claimed.distanceTo(clientLast);
		if (pl.isFallFlying() || !rockets.isEmpty() || pl.hasEffect(MobEffects.LEVITATION) || ac.awaitingTeleport()
				|| pl.level().getBlockStates(pl.getBoundingBox().inflate(1.0)).anyMatch(st -> st.is(Blocks.BUBBLE_COLUMN))) {
			ripMax = -1;
			return false;
		}
		double max = thrown > 0 ? lastMoveLength + thrown + 1.4 : ripMax;
		if (max < 0) {
			ripMax = d + 0.15;
			return false;
		}
		max += knock;
		if (d > max + 0.02 && ac.flag(Check.SPEED, "Trident Boost", Math.min(5, 1 + d - max),
				String.format(Locale.ROOT, "riptide went %.2f blocks in a tick, max %.2f", d, max)) && AntiCheat.config.setbacks) {
			// standing still after this: room for a sprint jump from a standstill, but not for another boost
			ripMax = 0.7;
			setback(clientLast, Vec3.ZERO, "trident boost");
			return true;
		}
		ripMax = Math.min(d, max) + 0.15;
		return false;
	}

	/** Client tick of the last hit, to name little fake hops around it (Criticals). */
	private long attackTick = -100;

	public void slotChanged() {
		gSlot = true;
		if (refusedHand == net.minecraft.world.InteractionHand.MAIN_HAND) refusedUntil = Math.min(refusedUntil, ac.clientTicks + 1);
	}

	/** The client let go of an item (bow, food, trident...). */
	public void released() {
		gRelease = true;
		refusedUntil = Math.min(refusedUntil, ac.clientTicks + 1);
		ServerPlayer p = ac.player();
		// Riptide: the client throws itself, but only out of water or rain and only after holding the trident back. We follow
		// until it lands, and it can't go faster than the throw allows.
		// (we go by the ticks of its own game, a lag spike squeezes ours together)
		long held = Math.max(p.getTicksUsingItem(), useStart < 0 ? 0 : ac.clientTicks - useStart);
		if (ac.bed == null && held >= 8 && ac.guard.threw(p, pitch)) {
			riptideUntil = ac.clientTicks + 60;
			ripThrow = EnchantmentHelper.getTridentSpinAttackStrength(p.getUseItem(), p);
		}
	}

	/**
	 * It wants to use an item and nothing came of that here: the server turned it down, or one of our checks did. Its own game
	 * may still go ahead with it, and eating slows it down. (After a crystal flag we didn't let someone eat a golden apple, and
	 * then they were too slow for us: Movement, Air Stop, Safe Walk.) Only the server ends a use, so that can go on until they
	 * let go of the key.
	 */
	public void useTurnedDown(net.minecraft.world.InteractionHand hand) {
		ServerPlayer p = ac.player();
		if (p.isUsingItem()) return;
		ItemStack held = p.getItemInHand(hand);
		int length = held.isEmpty() ? 0 : held.getUseDuration(p);
		if (length <= 0) return;
		refused = held.copy();
		refusedHand = hand;
		refusedUntil = ac.clientTicks + Math.max(length, 200);
		refusedStamp = -1;
	}

	/** Vanilla handled an item use: note when the server (and so the client) started using. */
	public void afterUse(net.minecraft.world.InteractionHand hand) {
		ServerPlayer p = ac.player();
		useTurnedDown(hand);
		if (p.isUsingItem() && p.getTicksUsingItem() == 0) {
			// the client may still get the "not using" from the last use after it started this one
			staleNotUsing = notUsingStamp >= 0 && ac.lag.confirmed() - notUsingStamp <= 0;
			usingStamp = -1;
			useStart = ac.clientTicks;
			useLength = p.getUseItem().getUseDuration(p);
			useLive = null;
			using(p.getUseItem());
		}
	}

	// ------------------------------------------------------------ what we send

	public void teleportSent(AcPlayer.Teleport t) {
		teleportSeq.put(t.id(), seq++);
	}

	public void teleportAccepted(AcPlayer.Teleport t) {
		ghostOn = false;
		ncTick = Long.MIN_VALUE;
		int tseq = teleportSeq.containsKey(t.id()) ? teleportSeq.remove(t.id()) : Integer.MAX_VALUE;
		// It got off before this teleport went out, so its client knows that too. Waiting for the answer to our ping let
		// someone who holds that back fly around as if they were still riding.
		if (tseq > rideSeq && tseq != Integer.MAX_VALUE && !ac.player().isPassenger()) {
			rideStamp = -1;
			riddenVehicle = -1;
		}
		advantage = 0;
		altCount = 0;
		if (sim == null || needsReset) {
			clearEvents();
			return;
		}
		// everything sent before the teleport is on the client now, in order
		int skip = used;
		while (!events.isEmpty() && events.peek().seq < tseq) {
			Event e = events.poll();
			if (skip > 0) skip--;
			else e.apply.accept(sim);
		}
		used = skip;
		PositionMoveRotation now = new PositionMoveRotation(sim.position(), sim.getDeltaMovement(), sim.getYRot(), sim.getXRot());
		PositionMoveRotation r = PositionMoveRotation.calculateAbsolute(now, t.change(), t.relatives());
		sim.setPos(r.position());
		sim.setDeltaMovement(r.deltaMovement());
		sim.setYRot(r.yRot());
		sim.setXRot(r.xRot());
		sim.setOldPosAndRot();
		yaw = sim.getYRot();
		pitch = sim.getXRot();
		lastSent = r.position();
		if (setbackTo == null || setbackTo.distanceToSqr(r.position()) > 1e-8) forgetSafe();
	}

	/** Old spots mean nothing after a teleport, respawn or world change. */
	private void forgetSafe() {
		safePos = groundPos = anchorPos = lastFallPos = null;
		anchorUntil = 0;
	}

	public void velocitySent(Vec3 v, boolean explosion) {
		// Any damage sends the player its speed again, fall damage too, and that's no push at all (0 sideways, 0.08
		// down). Counting it as knockback took the room for a sudden stop away for 2 seconds: Movement after a fall.
		double side = v.x * v.x + v.z * v.z;
		if (explosion ? v.lengthSqr() > 1e-6 : v.y > 0 || side > 1e-4) pushSentTick = ac.clientTicks;
		// Burning right after a sprint jump sends a bit of that jump's speed (0.05 sideways). A real hit is 0.16 or more
		// even in full netherite.
		if (explosion ? v.lengthSqr() > 1e-6 : v.y > 0 || side > 0.01) knockSentTick = ac.clientTicks;
		// a riptide throw can't go faster than it was going, plus any push like this one
		ripKnock += v.length();
		add(v, s -> {
			if (explosion) s.addDeltaMovement(v);
			//#if MC >= 1.21.9
			else s.lerpMotion(v);
			//#else
			else s.lerpMotion(v.x, v.y, v.z);
			//#endif
		}, String.format(Locale.ROOT, "%s %.3f %.3f %.3f", explosion ? "push" : "motion", v.x, v.y, v.z));
	}

	/**
	 * Pushes the client gives itself when an entity event gets there, with no velocity packet: being pulled by a
	 * fishing rod (FishingHook.handleEntityEvent) and a ravager's roar (Ravager.applyRoarKnockbackClient). They depend
	 * on where the client shows the other one, so there's some room.
	 */
	public void entityEvent(int id, byte event) {
		if (event == 31) {
			if (!ac.entities.hookedIn(id, ac.player().getId())) return;
			int owner = ac.entities.hookOwner(id);
			double[] b = owner < 0 ? null : ac.entities.spotNow(owner);
			if (b == null) return;
			double x = (b[0] + b[3]) / 2, y = (b[1] + b[4]) / 2, z = (b[2] + b[5]) / 2;
			// the hook hangs on the player, 0.8 of the way up, where it was a tick or so ago
			double room = 0.03 + 0.1 * (half(b) + Math.min(4, lastMoveLength) * 2);
			ServerPlayer p = ac.player();
			Vec3 about = new Vec3(x - p.getX(), y - p.getY(0.8), z - p.getZ()).scale(0.1);
			selfPush(about, s -> s.setDeltaMovement(s.getDeltaMovement().add((x - s.getX()) * 0.1, (y - s.getY(0.8)) * 0.1, (z - s.getZ()) * 0.1)), "fishing rod pull", room);
			return;
		}
		//#if MC >= 1.21.6
		if (event != 69 || !ac.entities.ravager(id)) return;
		Entity e = ac.player().level().getEntity(id);
		double[] b = ac.entities.spotNow(id);
		if (e == null || b == null) return;
		double x = (b[0] + b[3]) / 2, z = (b[2] + b[5]) / 2, off = half(b) + 0.05, w = e.getBbWidth() / 2 + 4;
		AABB box = new AABB(x - w, b[1] - 4, z - w, x + w, b[4] + e.getBbHeight() + 4, z + w);
		Vec3 at = clientLast != null ? clientLast : ac.player().position();
		AABB me = ac.player().getDimensions(ac.player().getPose()).makeBoundingBox(at);
		double far = 1 + off + Math.min(4, lastMoveLength) * 3;
		if (!box.inflate(far).intersects(me)) return;
		double d = Math.max(0.1, Math.hypot(at.x - x, at.z - z));
		// 4 blocks a tick from a block away, 1 from four: a small step makes a big difference up close
		double near = Math.max(0.1, d - off - Math.min(4, lastMoveLength));
		double room = 0.05 + Math.min(4 / near, 4 / (near * near) * (off + lastMoveLength));
		// around the edge of its reach the client may or may not be in it
		if (!box.deflate(Math.min(3, far)).intersects(me)) room = Math.max(room, 4 / d + 0.2);
		// (right on top of it a real push could be anything up to 40, that much room is a gift for cheats)
		room = Math.min(room, 4);
		selfPush(new Vec3((at.x - x) / d * 4 / d, 0.2, (at.z - z) / d * 4 / d), s -> {
			if (!box.intersects(s.getBoundingBox())) return;
			double dx = s.getX() - x, dz = s.getZ() - z, f = Math.max(dx * dx + dz * dz, 0.001);
			s.push(dx / f * 4.0, 0.2, dz / f * 4.0);
		}, "ravager roar", room);
		//#endif
	}

	/** Shulker boxes whose lid is on its way up or down: where, the packet's stamp, the client tick it's done (-1: not there yet). */
	private final java.util.ArrayList<long[]> lids = new java.util.ArrayList<>();
	/** A lid goes half a block in 10 ticks. */
	private static final int LID_TICKS = 13;
	/** What a lid moves anyone a tick (0.06), or lets them fall when it's lower on one side than the other. */
	private static final double LID_ROOM = 0.35;

	/**
	 * A shulker box opens or closes: on the client its lid lifts or shoves whoever is on or next to it, with no packet
	 * for the push, and it's at another height there than here while it moves.
	 */
	public void lidMoving(BlockPos pos) {
		long at = pos.asLong();
		lids.removeIf(l -> l[0] == at);
		if (lids.size() < 64) lids.add(new long[] {at, ac.lag.stamp(), -1});
	}

	/** The only room this tick is for a lid: that moves the player without giving it any speed. */
	private boolean lidOnly;

	private boolean lidNear(AABB box) {
		if (lids.isEmpty()) return false;
		boolean near = false;
		for (var it = lids.iterator(); it.hasNext();) {
			long[] l = it.next();
			if (l[2] < 0 && ac.lag.has((int) l[1])) l[2] = ac.clientTicks + LID_TICKS;
			if (l[2] >= 0 && ac.clientTicks > l[2]) {
				it.remove();
				continue;
			}
			int x = BlockPos.getX(l[0]), y = BlockPos.getY(l[0]), z = BlockPos.getZ(l[0]);
			// what shoves goes a whole block out, twice as far as the lid looks (ShulkerBoxBlockEntity.moveCollidedEntities)
			near |= box.intersects(x - 1.15, y - 1.15, z - 1.15, x + 2.15, y + 2.15, z + 2.15);
		}
		return near;
	}

	/**
	 * Is it right on top of a shulker box whose lid is moving? The lid is at another height there than here, but it does stand
	 * on it. (Ours was closed already, so our copy fell, and the jump they did off theirs was an Air Jump.)
	 */
	private boolean onLid(Vec3 at, double w) {
		for (long[] l : lids) {
			int x = BlockPos.getX(l[0]), y = BlockPos.getY(l[0]), z = BlockPos.getZ(l[0]);
			if (at.y > y + 0.99 && at.y < y + 1.52 && at.x + w > x && at.x - w < x + 1 && at.z + w > z && at.z - w < z + 1) return true;
		}
		return false;
	}

	/** How far an opening lid shoves whoever it touches each tick: a tenth of a block and a bit. */
	private static final double LID_PUSH = 0.11;

	/**
	 * Adds where the client may be by now because of a lid opening under or next to it. The shove comes after that
	 * tick's move went out, so its next click or hit looks from there and we only hear about it later: opening a
	 * shulker box you stand on flagged Scaffold.
	 */
	public void lidSpots(Vec3 at, List<Vec3> out) {
		if (lids.isEmpty()) return;
		ServerPlayer p = ac.player();
		var level = dev.wardenworks.anticheat.platform.V.level(p);
		double w = p.getBbWidth() / 2;
		AABB box = new AABB(at.x - w, at.y, at.z - w, at.x + w, at.y + p.getBbHeight(), at.z + w);
		if (!lidNear(box)) return;
		int dirs = 0;
		for (long[] l : lids) {
			BlockPos pos = BlockPos.of(l[0]);
			if (!box.intersects(new AABB(pos).inflate(1.15)) || !level.isLoaded(pos)) continue;
			var st = level.getBlockState(pos);
			if (!(st.getBlock() instanceof net.minecraft.world.level.block.ShulkerBoxBlock)) continue;
			var d = st.getValue(net.minecraft.world.level.block.ShulkerBoxBlock.FACING);
			if ((dirs & 1 << d.ordinal()) != 0) continue;
			dirs |= 1 << d.ordinal();
			out.add(at.add(d.getStepX() * LID_PUSH, d.getStepY() * LID_PUSH, d.getStepZ() * LID_PUSH));
		}
	}

	/** Half the way across a box of {min x, y, z, max x, y, z}. */
	private static double half(double[] b) {
		return Math.sqrt(Mth.square(b[3] - b[0]) + Mth.square(b[4] - b[1]) + Mth.square(b[5] - b[2])) / 2;
	}

	private void selfPush(Vec3 v, Consumer<SimPlayer> apply, String what, double room) {
		pushSentTick = knockSentTick = ac.clientTicks;
		ripKnock += v.length() + room;
		add(v, apply, what, room);
	}

	public void abilitiesSent(ClientboundPlayerAbilitiesPacket a) {
		add(null, s -> {
			Abilities ab = s.getAbilities();
			ab.flying = a.isFlying();
			ab.instabuild = a.canInstabuild();
			ab.invulnerable = a.isInvulnerable();
			ab.mayfly = a.canFly();
			ab.setFlyingSpeed(a.getFlyingSpeed());
			ab.setWalkingSpeed(a.getWalkingSpeed());
		}, "abilities");
	}

	public void attributesSent(ClientboundUpdateAttributesPacket u) {
		List<ClientboundUpdateAttributesPacket.AttributeSnapshot> list = List.copyOf(u.getValues());
		String what = "attributes";
		for (var a : list) {
			if (a.attribute().equals(net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED))
				what = "speed attribute, " + a.modifiers().size() + " modifiers" + (a.modifiers().stream().anyMatch(m -> m.id().getPath().contains("sprint")) ? " (sprint)" : "");
		}
		add(null, s -> {
			for (var a : list) s.applyAttribute(a.attribute(), a.base(), a.modifiers());
		}, what);
		ac.combat.attributesSent();
	}

	public void effectSent(ClientboundUpdateMobEffectPacket e) {
		MobEffectInstance m = new MobEffectInstance(e.getEffect(), e.getEffectDurationTicks(), e.getEffectAmplifier());
		add(null, s -> s.effects.put(m.getEffect(), m), "effect");
	}

	public void effectRemoved(ClientboundRemoveMobEffectPacket e) {
		add(null, s -> s.effects.remove(e.effect()), "effect gone");
	}

	/** Our own entity data: only the flags, pose and item use matter for movement. */
	public void dataSent(ClientboundSetEntityDataPacket d) {
		ArrayList<SynchedEntityData.DataValue<?>> keep = new ArrayList<>(2);
		for (SynchedEntityData.DataValue<?> v : d.packedItems()) {
			if (v.id() == SimPlayer.FLAGS_ID || v.id() == SimPlayer.POSE_ID || v.id() == SimPlayer.LIVING_FLAGS_ID) keep.add(v);
			if (v.id() == SimPlayer.LIVING_FLAGS_ID && v.value() instanceof Byte b) {
				if ((b & 1) == 0) {
					notUsingStamp = ac.lag.stamp();
					if (refusedStamp < 0) refusedStamp = notUsingStamp;
				} else if (usingStamp < 0) usingStamp = ac.lag.stamp();
			}
		}
		if (keep.isEmpty()) return;
		String what = "data";
		for (var v : keep) if (v.id() == SimPlayer.FLAGS_ID && v.value() instanceof Byte b) {
			boolean on = (b & 8) != 0;
			what = on ? "sprint flag on" : "sprint flag off";
			if (on) {
				sprintOnSent = true;
				sprintOnStamp = ac.lag.stamp();
			}
		}
		add(null, s -> s.getEntityData().assignValues(keep), what);
	}

	private void add(@Nullable Vec3 push, Consumer<SimPlayer> apply, String what) {
		add(push, apply, what, 0);
	}

	/** room: how far off the push may be, for ones the client works out itself. */
	private void add(@Nullable Vec3 push, Consumer<SimPlayer> apply, String what, double room) {
		motionStamp = ac.lag.stamp();
		events.add(new Event(seq++, ac.lag.stamp(), push, apply, what, room));
		if (events.size() > 256) {
			// the client stopped answering pings; start over when it does
			clearEvents();
			needsReset = true;
		}
	}

	/** Forgets the packets the client surely has, for when we start fresh from the server's state. */
	private void dropReceived() {
		int confirmed = ac.lag.confirmed();
		while (!events.isEmpty() && confirmed - events.peek().stamp > 0) events.poll();
		used = 0;
		altCount = 0;
	}

	private void clearEvents() {
		events.clear();
		used = 0;
		altCount = 0;
	}

	public void passengersSent(ClientboundSetPassengersPacket p) {
		int self = ac.player().getId();
		boolean riding = false;
		for (int id : p.getPassengers()) riding |= id == self;
		if (riding) {
			riddenVehicle = p.getVehicle();
			rideStamp = ac.lag.stamp();
			rideSeq = seq++;
		} else if (p.getVehicle() == riddenVehicle) {
			riddenVehicle = -1;
			rideStamp = ac.lag.stamp();
			rideSeq = seq++;
		}
	}

	public void rocketSent(int id) {
		ServerPlayer p = ac.player();
		if (p.level().getEntity(id) instanceof FireworkRocketEntity r && dev.wardenworks.anticheat.platform.Priv.attachedTo(r) == p) {
			rockets.put(id, new int[] {ac.lag.stamp(), -1});
		}
	}

	public void removed(IntList ids) {
		if (riddenVehicle >= 0 && ids.contains(riddenVehicle)) {
			// what it rode is gone (someone broke the boat)
			riddenVehicle = -1;
			rideStamp = ac.lag.stamp();
			rideSeq = seq++;
		}
		if (rockets.isEmpty()) return;
		for (int i = 0; i < ids.size(); i++) {
			int[] r = rockets.get(ids.getInt(i));
			if (r != null && r[1] < 0) r[1] = ac.lag.stamp();
		}
	}

	public void healthSent(int foodLevel) {
		food.sent(foodLevel, ac.lag.stamp());
	}

	public void weatherSent() {
	}

	/** The timer check caught extra ticks: put the player back where it was a bit ago. */
	/**
	 * Too many ticks: undo this one. Back to where the last tick started (or the spot from the last setback if it
	 * keeps going), standing still. While our setback is on its way its moves are ignored anyway.
	 */
	public void timerFailed() {
		if (!predicting || !AntiCheat.config.setbacks || sim == null || ac.awaitingTeleport()) return;
		Vec3 back = tickStart != null ? tickStart : sim.position();
		punish(back, Vec3.ZERO, sim.position(), "too many ticks", true);
	}

	/**
	 * Back to that spot, standing still, as often as it takes: something walks for it (see Bots). False when it can't be done
	 * from here right now.
	 */
	public boolean hold(Vec3 to) {
		long now = ac.clientTicks;
		if (!predicting || sim == null || ac.awaitingTeleport() || !usable(to, now, now, sim.position(), SAFE_DIST * 2)) return false;
		jumpUnsure = true;
		anchorPos = lastFallPos = setbackTo = to;
		anchorDelta = lastFallDelta = Vec3.ZERO;
		anchorTick = lastFallTick = now;
		anchorUntil = now + REPEAT_TICKS;
		setback(to, Vec3.ZERO, "bot");
		sim.setPos(to);
		sim.setDeltaMovement(Vec3.ZERO);
		return true;
	}

	/** Where the last checked tick started. */
	private @Nullable Vec3 tickStart;

	public void loaded() {
	}

	public void respawned() {
		needsReset = true;
		fresh = true;
		clearEvents();
		rockets.clear();
		clientLast = null;
		history.clear();
		forgetSafe();
	}

	public void left() {
		sim = null;
		needsReset = true;
		fresh = true;
		clearEvents();
	}

	public void confirmed(int confirmed) {
		food.settle(confirmed);
		if (rideStamp >= 0 && ac.lag.has(rideStamp)) rideStamp = -1;
		for (int h = 0; h < 2; h++) {
			if (handStamp[h] >= 0 && ac.lag.has(handStamp[h])) {
				handStamp[h] = -1;
				handGotTick[h] = ac.clientTicks;
			}
		}
	}

	/**
	 * An item for a hand the client holds went out (a slot packet). If it isn't the item being used, the client drops
	 * the use when it gets there (LivingEntity.updatingUsingItem), and sends nothing about it.
	 */
	public void handItemSent(net.minecraft.world.InteractionHand hand, ItemStack item) {
		int h = hand.ordinal();
		// with more than one on its way, keep one that differs: the client may drop the use on any of them
		if (handStamp[h] < 0 || ItemStack.isSameItem(handSent[h], useStack)) handSent[h] = item;
		handStamp[h] = ac.lag.stamp();
		handGotTick[h] = Long.MAX_VALUE;
	}

	/** The client may have dropped this use: a different item got (or is getting) to that hand since it started. */
	public boolean useMaybeDropped() {
		int h = ac.player().getUsedItemHand().ordinal();
		return (handStamp[h] >= 0 || handGotTick[h] >= useStart) && !ItemStack.isSameItem(handSent[h], useStack);
	}

	public void endServerTick() {
	}

	// ------------------------------------------------------------ state for other checks

	public boolean riding() {
		return ac.player().isPassenger() || rideStamp >= 0 || riddenVehicle >= 0;
	}

	/** The client surely knows whether it's riding. */
	public boolean rideSettled() {
		return rideStamp < 0;
	}

	/** It steers something that's up in the air with nothing under it. */
	public boolean rideInAir() {
		return vehicles.inAir();
	}

	/** Puts what it rides down on the ground. */
	public void rideDown() {
		vehicles.down();
	}

	/** Nothing holds it up, as far as its last packet and the server know. */
	public boolean airborne() {
		ServerPlayer p = ac.player();
		return !p.onGround() && !p.onClimbable() && !p.isInWater() && !p.isInLava() && !p.isFallFlying() && !p.getAbilities().flying && !riding();
	}

	/** The other check put it back somewhere: this one starts over from there. */
	public void startOver() {
		needsReset = true;
		ncTick = Long.MIN_VALUE;
	}

	/** True while we can't vouch for the player's position (reach checks wait then). */
	public boolean following() {
		return ac.awaitingTeleport() || riding() || !ac.clientLoaded;
	}

	/** The rotation the client's last tick packet sent (LocalPlayer.yRotLast), once we know it. */
	private float sentYaw, sentPitch;
	/** The yaw at the end of the client's last tick (a teleport turns the body, not the head, until it ticks). */
	private float tickYaw;
	private boolean tickYawKnown;
	private boolean sentKnown;

	/** A new client player (join, respawn, other world): we don't know what it last sent. */
	public void newClientPlayer() {
		sentKnown = echoKnown = priorKnown = false;
		groundKnown = false;
		// The new client player starts with full food (and can sprint) until the server sends the real food again.
		// Without this, a hungry player who sprinted right after changing worlds got flagged for Keep Sprint.
		food.sent(20, ac.lag.stamp());
	}

	/** Does it say it's on the ground? Without a packet that's still what it said last. */
	public boolean saysGround() {
		return saysGround || !saysAir && ac.player().onGround();
	}

	/** The spot of the client's last movement packet, whether the server took it or not. */
	public Vec3 lastSpot() {
		return lastSent;
	}

	/** The rotation the client has now, as far as we know. */
	public float lastYaw() {
		return yaw;
	}

	public float lastPitch() {
		return pitch;
	}

	public String describe() {
		String s = predicting ? "predicting" : "following (" + followWhy + ")";
		s += String.format(Locale.ROOT, ", last offset %.5f, advantage %.3f, guesses %d", lastOffset, advantage, lastGuesses);
		if (warmup > 0) s += ", warming up";
		if (!lastNote.isEmpty()) s += ", " + lastNote;
		else if (lastAllow > 0) s += String.format(Locale.ROOT, ", allowing %.2f", lastAllow);
		if (lastGuess != null) s += ", " + lastGuess.text();
		return s + mobsNear() + trailText();
	}

	private final double[][] trail = new double[6][14];
	private final String[] trailEvents = new String[6];
	private String queueNow = "";
	private int trailAt;

	private String trailText() {
		StringBuilder b = new StringBuilder(", before:");
		for (int i = 0; i < trail.length; i++) {
			double[] t = trail[(trailAt + i) % trail.length];
			if (t[0] == 0) continue;
			String q = trailEvents[(trailAt + i) % trail.length];
			b.append(String.format(Locale.ROOT, " [t%d off %.4f went %.4f %.4f guessed %.4f %.4f yaw %.1f speed %.3f%s packets %d/%d sure %d maybe %d alts %d%s]", (long) t[0], t[1],
					t[9], t[10], t[11], t[12], t[13], t[2], t[3] > 0 ? " spr" : "", (int) t[4], (int) t[5], (int) t[6], (int) t[7], (int) t[8], q == null ? "" : q));
		}
		return b.toString();
	}

	/** Mobs close enough to push: how far the box we have and the box the client may see are from the player. */
	private String mobsNear() {
		ServerPlayer pl = ac.player();
		AABB me = sim != null ? sim.getBoundingBox() : pl.getBoundingBox();
		StringBuilder b = new StringBuilder();
		for (Entity e : pl.level().getEntities(pl, me.inflate(2.0), e -> e instanceof LivingEntity && !e.isSpectator())) {
			AABB seen = ac.entities.possibleBox(e.getId(), e.getBbWidth(), e.getBbHeight());
			b.append(b.isEmpty() ? ", mobs near: " : ", ").append(e.getType().toShortString())
					.append(String.format(Locale.ROOT, " %.2f", gap(me, e.getBoundingBox())))
					.append(seen == null ? " (untracked)" : String.format(Locale.ROOT, " (client %.2f)", gap(me, seen)));
		}
		if (pushNoteTick == ac.clientTicks) b.append(pushNote);
		return b.toString();
	}

	private static double gap(AABB a, AABB b) {
		double dx = Math.max(0, Math.max(b.minX - a.maxX, a.minX - b.maxX));
		double dz = Math.max(0, Math.max(b.minZ - a.maxZ, a.minZ - b.maxZ));
		return Math.sqrt(dx * dx + dz * dz);
	}

	// ------------------------------------------------------------ the tick

	private boolean tick(@Nullable Vec3 claimed, @Nullable ServerboundMovePlayerPacket p) {
		long t0 = System.nanoTime();
		try {
			return tickInner(claimed, p);
		} finally {
			nanos += System.nanoTime() - t0;
			if (claimed != null) {
				lastMoveLength = clientLast == null ? 0 : claimed.distanceTo(clientLast);
				lastSent = claimed;
				clientLast = claimed;
			}
			prevInput = input;
			prevConfirmed = ac.lag.confirmed();
			if (useDropped >= 0 && ac.clientTicks > useDropped) {
				if (!gSlot) slotUnpaid = ac.clientTicks;
				useDropped = -1;
			}
			if (!rockets.isEmpty()) rockets.values().removeIf(r -> r[1] >= 0 && prevConfirmed - r[1] > 0);
			gAttackSprint = gGlide = gSprintStart = gRelease = gSlot = false;
			gFly = null;
			ServerPlayer pl = ac.player();
			if (pl.isUsingItem()) lastUsing = ac.clientTicks;
			else useStart = -1;
		}
	}

	private boolean tickInner(@Nullable Vec3 claimed, @Nullable ServerboundMovePlayerPacket p) {
		ServerPlayer pl = ac.player();
		saysGround = p != null && p.isOnGround();
		saysAir = p != null && !p.isOnGround();
		if (p != null) saysWall = p.horizontalCollision();
		stayedPut = p != null && !p.hasPosition();
		Vec3 target = claimed != null ? claimed : lastSent;
		// how long it has been up in the air, and from what height (for naming a flag Fly or Speed)
		if (saysGround || pl.onClimbable() || pl.isInWater() || pl.isInLava() || pl.isFallFlying() || pl.getAbilities().flying || target == null) {
			groundSeenTick = ac.clientTicks;
			airFromY = target != null ? target.y : pl.getY();
		}
		// The client hasn't got our teleport yet and the server ignores these moves. We still step our copy, so
		// timers (jump delay, on ground...) stay in sync, but never flag. The accept puts us at the teleport.
		boolean shadow = ac.awaitingTeleport();
		String why = followReason(pl, target);
		if (!shadow && claimed != null && noChunk(pl, claimed, p, why)) return true;
		if (!shadow && ac.bed == null) {
			// when this check has to wait or starts over, the other one looks
			boolean watch = why == null ? sim == null || needsReset || warmup > 0 : watched(why);
			if (ac.guard.tick(claimed, watch, why == null, yaw, pitch)) return true;
		}
		if ("riptide".equals(why)) {
			if (riptideBound(claimed)) return true;
		} else {
			ripMax = -1;
			ripKnock = 0;
		}
		if (why != null) {
			// While a game mode change or a chunk is on its way, or a trident throws it, it can still fall and get hurt. So a
			// ground claim in mid-air doesn't end the fall (no flag, we don't follow it closely enough here for that).
			if (saysGround && watched(why) && !ac.mightBeCreative() && target != null && clientLast != null
					&& nothingUnder(pl, target) && nothingUnder(pl, clientLast)) dev.wardenworks.anticheat.platform.Priv.setOnGround(p, false);
			follow(pl, why);
			return false;
		}
		if (sim == null) {
			sim = new SimPlayer(pl.level(), pl.getGameProfile());
			needsReset = true;
		}
		sim.viewer = pl;
		if (needsReset) {
			sim.copyFrom(pl, fresh);
			// start where the client started this tick, so the first tick shows how fast it's going (starting at
			// the end and moving again made it look like it stood still, and the jump right after got flagged)
			sim.setPos(clientLast != null && target != null && clientLast.distanceToSqr(target) < 16 ? clientLast : target);
			sim.setYRot(yaw);
			sim.setXRot(pitch);
			fresh = false;
			needsReset = false;
			// The server's state has every packet we sent. Ones the client surely has are done; the rest may
			// still arrive and set it back a bit (an older speed update), so they stay queued.
			dropReceived();
			resetStamp = ac.lag.stamp();
			warmup = WARMUP;
			warmWaitSpent = 0;
			jumpUnsure = true;
			advantage = 0;
			history.clear();
			forgetSafe();
		}
		if (!predicting) {
			predicting = true;
			followWhy = "";
		}
		SimPlayer s = sim;
		s.moveLevel(dev.wardenworks.anticheat.platform.V.level(pl));
		s.copyEquipment(pl);
		s.fitEpoch++;
		s.border = ac.border.walls();

		// what the client may have received by now
		int confirmed = ac.lag.confirmed();
		if (events.isEmpty()) queueNow = "";
		else {
			StringBuilder q = new StringBuilder(" queue:");
			int qi = 0;
			for (Event ev : events) {
				if (qi++ >= 6) break;
				q.append(qi == 1 ? " " : ", ").append(ev.what()).append(confirmed - ev.stamp() > 0 ? " (sure)" : confirmed >= ev.stamp() ? " (maybe)" : "");
			}
			queueNow = q.toString();
		}
		int must = 0, can = 0, i = 0;
		boolean pushForced = false;
		// before the teleport arrives, nothing sent after it can have arrived
		int limitSeq = shadow ? firstTeleportSeq() : Integer.MAX_VALUE;
		for (Event e : events) {
			if (e.seq >= limitSeq) break;
			if (confirmed - e.stamp > 0) {
				must = i + 1;
				pushForced |= e.push != null;
			}
			if (confirmed >= e.stamp) can = i + 1;
			i++;
		}
		can = Math.max(Math.min(can, must + 4), used);
		int boostMin = 0, boostMax = 0;
		// A rocket the client got last tick (or before) pulled it at the end of that tick, which is the start of this
		// one for us. One it got only this tick pulls next tick.
		for (int[] r : rockets.values()) {
			boolean removedSurely = r[1] >= 0 && prevConfirmed - r[1] > 0;
			boolean removedMaybe = r[1] >= 0 && confirmed >= r[1];
			if (!removedSurely && confirmed >= r[0]) boostMax++;
			if (!removedMaybe && prevConfirmed - r[0] > 0) boostMin++;
		}
		boostMax = Math.min(boostMax, 3);
		boostMin = Math.min(boostMin, boostMax);
		boolean[] uses = useOptions(pl);
		boolean[] attacks = gAttackSprint ? new boolean[] {false, true} : new boolean[] {false};
		SimPlayer.Fly[] flies = gFly == null ? new SimPlayer.Fly[] {SimPlayer.Fly.NONE}
				: gFly ? new SimPlayer.Fly[] {SimPlayer.Fly.ON} : new SimPlayer.Fly[] {SimPlayer.Fly.OFF, SimPlayer.Fly.NONE};
		plan.hungry = hungryForSure();
		plan.trustCollision = trustCollision;
		early = false;
		if (claimed == null && untoldForward) {
			// it stands still
			input = told;
			untoldForward = false;
		}
		if (!shadow && claimed != null) untold(s, claimed, p != null && p.hasRotation(), must, can, boostMin, uses);
		boolean sprint = sprintFor(s);
		// A sprint the client starts in water: a mod can have turned it on right after its last tick, and then it's
		// swimming already this tick (so not slowed by sneaking either). The key only does that a tick later.
		boolean[] earlies = gSprintStart && sprint && s.isInWater() ? new boolean[] {false, true} : new boolean[] {false};
		boolean be = false;
		double allow = allowance(pl, s, can);
		if (warmup > 0) {
			allow += warmup == WARMUP ? 4.0 : 0.5;
			blockRoom = lidOnly = false;
		}

		s.save(base);
		keptFaces = keptFaces(claimed != null ? claimed : clientLast);
		// Start from our copy, and from the other states that matched exactly last tick. Each one tries every
		// number of packets the client may have handled by now, and the other unknowns, until one matches.
		int starts = 1 + altCount;
		double bestOff = Double.MAX_VALUE, bestBy = Double.MAX_VALUE;
		int bh = 0, bk = Math.max(must, used), bb = boostMin;
		boolean ba = false, bu = false;
		SimPlayer.Fly bf = SimPlayer.Fly.NONE;
		// After starting over or a setback we don't know the client's jump timer (10 ticks between jumps while
		// holding jump). Until we see it again, a held jump on the ground may or may not go off this tick.
		int[] jumpDelays = jumpUnsure && input.jump() ? JUMP_EITHER : JUMP_KEEP;
		int bj = -1;
		int tried = 0, exacts = 0;
		boolean lastWasBest = false, dropTry = false;
		outer:
		for (int h = 0; h < starts; h++) {
			SimPlayer.State from = h == 0 ? base : alts[h - 1];
			int fromUsed = h == 0 ? used : altUsed[h - 1];
			for (int k = can; k >= Math.max(must, fromUsed); k--) {
				thisK:
				for (int b = boostMax; b >= boostMin; b--) {
					for (boolean atk : attacks) {
						for (boolean use : uses) {
							for (SimPlayer.Fly fly : flies) {
							for (int jd : jumpDelays) {
							for (boolean ea : earlies) {
								early = ea;
								if (tried > 0) s.load(from);
								run(s, fromUsed, k, b, atk, use, fly, sprint, jd);
								tried++;
								double off = offset(s, claimed);
								// judged without what a block it still has explains, or a push into that block looks wrong
								double by = keptFaces == 0 || off <= MATCH ? off : unkept(s.position(), new Vec3(from.x, from.y, from.z), claimed != null ? claimed : clientLast).length();
								lastWasBest = by < bestBy - 1e-7 || by <= bestBy && off < bestOff;
								if (lastWasBest) {
									bestOff = off;
									bestBy = by;
									bh = h;
									bk = k;
									bb = b;
									ba = atk;
									bu = use;
									bf = fly;
									bj = jd;
									be = ea;
								}
								if (off <= MATCH) {
									exacts = keepExact(s, h, k, exacts, b, atk, use, fly, jd);
									break thisK;
								}
								if (tried >= MAX_GUESSES) break outer;
							}
							}
							}
						}
					}
				}
			}
		}
		// Nothing fits while it's surely using an item: it may have pressed a hotbar number just now (see useDropped).
		// Only if that fits exactly, and the slot packet has to come right at the start of its next tick.
		if (exacts == 0 && !shadow && claimed != null && uses.length == 1 && uses[0] && useDropped < 0
				&& pl.getUsedItemHand() == net.minecraft.world.InteractionHand.MAIN_HAND && ac.clientTicks - slotUnpaid >= SLOT_UNPAID_EVERY) {
			lastWasBest = false;
			early = be = false;
			dropTry:
			for (int h = 0; h < starts; h++) {
				SimPlayer.State from = h == 0 ? base : alts[h - 1];
				int fromUsed = h == 0 ? used : altUsed[h - 1];
				for (int k = can; k >= Math.max(must, fromUsed); k--) {
					for (boolean atk : attacks) {
						for (int jd : jumpDelays) {
							s.load(from);
							run(s, fromUsed, k, boostMin, atk, false, flies[0], sprint, jd);
							tried++;
							double off = offset(s, claimed);
							if (off > MATCH) continue;
							exacts = keepExact(s, h, k, exacts, boostMin, atk, false, flies[0], jd);
							bestOff = off;
							bh = h;
							bk = k;
							dropTry = true;
							break dropTry;
						}
					}
				}
			}
			if (dropTry) {
				useDropped = ac.clientTicks;
				ac.note("movement: stopped using its item, the new hotbar slot has to come next");
			}
		}
		SimPlayer.State bestFrom = bh == 0 ? base : alts[bh - 1];
		int primaryK = bk;
		int newAlts = 0;
		if (exacts > 0) {
			// several states fit: go on with the one that says ground like the client did (a packet that may or may not
			// have arrived, like a zero motion, can leave the spot the same and only change that), then the one with
			// the most packets. The others stay for later ticks.
			int pi = 0;
			boolean saidGround = p != null && p.isOnGround();
			for (int j = 1; j < exacts; j++) {
				boolean jg = p != null && nextAlts[j].onGround == saidGround, pg = p != null && nextAlts[pi].onGround == saidGround;
				if (jg != pg ? jg : nextK[j] > nextK[pi]) pi = j;
			}
			s.load(nextAlts[pi]);
			primaryK = nextK[pi];
			bestFrom = nextH[pi] == 0 ? base : alts[nextH[pi] - 1];
			pFrom = nextH[pi] == 0 ? used : altUsed[nextH[pi] - 1];
			pB = nextB[pi];
			pAtk = nextAtk[pi];
			pUse = nextUse[pi];
			pFly = nextFly[pi];
			pJd = nextJd[pi];
			early = nextEarly[pi];
			SimPlayer.State[] order = new SimPlayer.State[nextAlts.length];
			int[] ks = new int[nextAlts.length];
			int n = 0;
			for (int j = 0; j < exacts && n < MAX_ALTS; j++) {
				if (j == pi) continue;
				order[n] = nextAlts[j];
				ks[n] = nextK[j];
				n++;
			}
			newAlts = n;
			// the rest stay in the array to be reused
			for (SimPlayer.State st : nextAlts) {
				boolean placed = false;
				for (int q = 0; q < newAlts; q++) placed |= order[q] == st;
				if (!placed) order[n++] = st;
			}
			nextAlts = order;
			nextK = ks;
		} else {
			pFrom = bh == 0 ? used : altUsed[bh - 1];
			pB = bb;
			pAtk = ba;
			pUse = bu;
			pFly = bf;
			pJd = bj;
			early = be;
			if (!lastWasBest) {
				s.load(bestFrom);
				run(s, pFrom, bk, bb, ba, bu, bf, sprint, bj);
			}
		}
		// On slime a player standing or walking is on the ground one tick and in the air the next, at the same
		// height, and which of the two it's in can't be seen from where it is (walking, only the friction differs a
		// little). When it says the other one, try that (start this tick how we ended it) before calling it a lie or
		// a miss. Only taken if it lands on the spot it said and says the same, so it never lets anything move
		// differently than a real player could. At most once a while: a real client is back in step after one, while
		// one that says ground every tick would get to pick the slipperier half every tick (no slow on slime).
		if (p != null && !shadow && p.isOnGround() != s.onGround() && s.getY() == bestFrom.y && !s.isInWater() && !s.isInLava()
				&& !s.onClimbable() && !s.getAbilities().flying && ac.clientTicks - phaseFlipTick >= 20) {
			s.save(phaseTmp);
			boolean endGround = s.onGround();
			double endVy = s.getDeltaMovement().y;
			s.load(bestFrom);
			Vec3 d = s.getDeltaMovement();
			boolean taken = false;
			if (endGround != bestFrom.onGround && endVy != d.y) {
				s.setDeltaMovement(d.x, endVy, d.z);
				s.setOnGround(endGround);
				run(s, pFrom, primaryK, pB, pAtk, pUse, pFly, sprint, pJd);
				double off = offset(s, claimed);
				if (off <= MATCH && s.onGround() == p.isOnGround()) {
					taken = true;
					bestOff = Math.min(bestOff, off);
					phaseFlipTick = ac.clientTicks;
				}
			}
			if (!taken) s.load(phaseTmp);
		}
		// Right at a world border: the client may have another one than we think, or none. Same keys and packets, so the
		// rest of the move still has to be a real one.
		Vec3 borderBack = null;
		if (!shadow && claimed != null && bestOff > MATCH && ac.border.near(s.getBoundingBox().minmax(s.getBoundingBox().move(claimed.subtract(s.position()))).inflate(0.1))) {
			double[] mine = s.border;
			Vec3 stopped = s.position();
			s.save(phaseTmp);
			SimPlayer.State found = null;
			for (double[] w : ac.border.maybe()) {
				s.load(bestFrom);
				s.border = w;
				run(s, pFrom, primaryK, pB, pAtk, pUse, pFly, sprint, pJd);
				double off = offset(s, claimed);
				if (off < bestOff - 1.0E-7) {
					bestOff = off;
					found = borderTmp;
					s.save(found);
				}
				if (off <= MATCH) break;
			}
			s.border = mine;
			s.load(found != null ? found : phaseTmp);
			// Through the wall of the border we think it has: back to the wall, that's what vanilla does. No flag, a plugin
			// may have shown it another one without us seeing.
			if (found != null && ClientBorder.crosses(mine != null ? mine : ClientBorder.of(s.level()), s.getBoundingBox().deflate(1.0E-4))) borderBack = stopped;
		}
		// It broke a block and dropped into the hole, but the server wasn't done with that block yet (a slow connection) or
		// said no: the block comes back into the player, and the game jumps to where it stood when it broke it. It tells
		// nobody and goes on from there with the speed it had, so digging down flagged High Jump. Only to a spot it really
		// stood on, only with that block in its body, and once for each block.
		Vec3 jumpedTo = null;
		if (!shadow && claimed != null && bestOff > MATCH && ac.world.changedBlocks()) {
			s.save(phaseTmp);
			s.load(bestFrom);
			Vec3 last = null;
			for (Vec3 at : ac.world.jumpBackSpots(s.getBoundingBox())) {
				s.load(bestFrom);
				s.setPos(at);
				run(s, pFrom, primaryK, pB, pAtk, pUse, pFly, sprint, pJd);
				last = at;
				double off = offset(s, claimed);
				// (a bit off: it may still have that block under it while the server has air there by now)
				if (off < bestOff && off <= 0.1) {
					bestOff = off;
					jumpedTo = at;
					if (off <= MATCH) break;
				}
			}
			if (jumpedTo == null) s.load(phaseTmp);
			else {
				if (last != jumpedTo) {
					s.load(bestFrom);
					s.setPos(jumpedTo);
					run(s, pFrom, primaryK, pB, pAtk, pUse, pFly, sprint, pJd);
				}
				ac.world.jumpedBack(jumpedTo);
				ac.note("movement: a block came back into it, jumped back to where it broke it");
			}
		}
		// Some client loses all its speed for one tick now and then with no packet from us (seen on a live server, mostly
		// right as a screen opens): it stays where it is, then falls or walks on from a standstill. Fine now and then:
		// it only ever stops. Not after a push (that would be no knockback) or a hit.
		// Another loses only its side speed, in the air a few ticks after letting go of the keys, and falls on like normal.
		boolean sideStop = claimed != null && !bestFrom.onGround && !input.forward() && !input.backward() && !input.left() && !input.right();
		if (!shadow && (claimed == null || sideStop) && bestOff > MATCH && ac.clientTicks - deadStopTick >= DEAD_STOP_EVERY && ac.clientTicks - knockSentTick > 40
				&& ac.clientTicks - attackTick > 2 && !s.isInWater() && !s.isInLava() && !s.onClimbable() && !s.getAbilities().flying && !s.isFallFlying()) {
			s.save(phaseTmp);
			s.load(bestFrom);
			Vec3 had = s.getDeltaMovement();
			s.setDeltaMovement(0, sideStop ? had.y : 0, 0);
			run(s, pFrom, primaryK, pB, pAtk, pUse, pFly, sprint, pJd);
			double off = offset(s, claimed);
			if (off <= MATCH) {
				bestOff = off;
				deadStopTick = ac.clientTicks;
				if (sideStop) {
					// it may only have held still and go on with the speed it had
					if (nextAlts[0] == null) nextAlts[0] = new SimPlayer.State();
					s.save(nextAlts[0]);
					nextAlts[0].delta = new Vec3(had.x * 0.91, nextAlts[0].delta.y, had.z * 0.91);
					nextK[0] = primaryK;
					newAlts = 1;
				}
				ac.note(sideStop ? "movement: lost its side speed" : "movement: stopped dead for a tick");
			} else {
				s.load(phaseTmp);
			}
		}
		if (ghostOn && !shadow) {
			// the legit copy goes on its own way, with the same keys and packets
			s.save(ghostTmp);
			s.load(ghost);
			run(s, bestFrom == base ? used : altUsed[Math.max(0, java.util.Arrays.asList(alts).indexOf(bestFrom))], primaryK, bb, ba, bu, bf, sprint, bj);
			s.save(ghost);
			s.load(ghostTmp);
		}
		early = false;
		Vec3 before = jumpedTo != null ? jumpedTo : new Vec3(bestFrom.x, bestFrom.y, bestFrom.z);
		if (!shadow) tickStart = before;
		double fromVy = bestFrom.delta.y;
		boolean fromGround = bestFrom.onGround;
		// drop the packets every state has now
		// A push the client may have had this tick that our best guess left out, while the guess missed next to blocks or
		// mobs it may see differently: the client may have taken it now (something on its way made the guess with it look
		// worse), and our copy takes it again a tick later when it's sure. Room for part of it, once for each push.
		if (!shadow && bestOff > MATCH && allow > 0) {
			int j = 0;
			double left = 0;
			for (Event e : events) {
				if (j >= can) break;
				if (j++ >= primaryK && e.push != null && e.seq > latePushSeq) {
					left += horizontal(e.push);
					latePushSeq = e.seq;
				}
			}
			if (left > 0) {
				latePushTick = ac.clientTicks;
				latePushLeft = Math.min(LATE_PUSH_MAX, left * 0.6);
			}
		}
		int done = primaryK;
		for (int j = 0; j < newAlts; j++) done = Math.min(done, nextK[j]);
		for (int j = 0; j < done; j++) events.poll();
		used = primaryK - done;
		SimPlayer.State[] t = alts;
		alts = nextAlts;
		nextAlts = t;
		for (int j = 0; j < newAlts; j++) altUsed[j] = nextK[j] - done;
		altCount = newAlts;

		Vec3 pred = s.position();
		if (gFly != null) s.getAbilities().flying = gFly && (s.getAbilities().mayfly || s.isSpectator());
		lastOffset = bestOff;
		lastGuesses = tried;
		// only turned into text when someone asks (/anticheat info, a flag's details): formatting it every tick cost more
		// than some of the physics
		lastNote = "";
		lastAllow = allow;
		lastGuess = new Guess(input, s.isSprinting(), primaryK, events.size() + done, must, can, altCount, bb, boostMin, boostMax, before.y, fromVy,
				fromGround, pred.y, s.getDeltaMovement().y, s.onGround(),
				s.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED), Map.copyOf(s.effects));

		// the last few ticks, for a flag's details (cheap: numbers only, text only when asked)
		trail[trailAt][0] = ac.clientTicks;
		trail[trailAt][1] = bestOff;
		trail[trailAt][2] = lastGuess.speed();
		trail[trailAt][3] = lastGuess.sprinting() ? 1 : 0;
		trail[trailAt][4] = primaryK;
		trail[trailAt][5] = events.size() + done;
		trail[trailAt][6] = must;
		trail[trailAt][7] = can;
		trail[trailAt][8] = altCount;
		Vec3 went = (claimed != null ? claimed : clientLast != null ? clientLast : pred).subtract(before);
		trail[trailAt][9] = went.x;
		trail[trailAt][10] = went.z;
		trail[trailAt][11] = pred.x - before.x;
		trail[trailAt][12] = pred.z - before.z;
		trail[trailAt][13] = yaw;
		trailEvents[trailAt] = queueNow;
		trailAt = (trailAt + 1) % trail.length;
		if (shadow) {
			// waiting for the teleport: just follow
			boolean landed = claimed != null && saysGround && !s.onGround() && claimed.y > pred.y + MATCH;
			if (bestOff > MATCH) resync(claimed != null ? claimed : clientLast, pred, before, true, fromGround);
			// It landed on something we don't have there. We only know Anti-ESP's fake floors around where the server has
			// it, and that's the new spot already. The floor took its fall, and the teleport lets it keep the speed it has.
			if (landed && s.getDeltaMovement().y < s.restSpeed()) s.setDeltaMovement(s.getDeltaMovement().x, s.restSpeed(), s.getDeltaMovement().z);
			lastNote = "waiting for teleport";
			return false;
		}
		if (borderBack != null) {
			ac.note("movement: through a world border");
			jumpUnsure = true;
			setback(borderBack, Vec3.ZERO, "world border");
			s.setPos(borderBack);
			s.setDeltaMovement(Vec3.ZERO);
			return true;
		}
		// Chunks near it still on their way, but its own move only touched ones it surely has (see followReason). If
		// the legit move would have reached one, a miss may be the client seeing air there: go along with it.
		if (chunksNear && bestOff > MATCH && claimed != null && !ac.world.hasChunks(moveArea(pl, before, pred).minmax(moveArea(pl, before, claimed)))) {
			if (ac.bed == null && ac.guard.again(claimed)) return true;
			follow(pl, "chunks loading");
			return false;
		}
		if (fromGround) standTick = ac.clientTicks;
		boolean exact = bestOff <= MATCH;
		// letting go of jump zeroes the timer, and a jump sets it to 10: either way we're in step again
		if (jumpUnsure && exact && (!input.jump() || s.jumpDelay() == 10)) jumpUnsure = false;
		// going into or out of water or lava (feet or eyes): where it was, where we think, or where it says differ
		if (claimed != null) {
			int fp = fluidAt(s, s.position());
			if (fluidAt(s, before) != fp || fluidAt(s, claimed) != fp) fluidEdgeTick = ac.clientTicks;
		}
		if (exact && unsureAt != ac.clientTicks) columnOff = false;
		knocked = pushForced && primaryK >= 1;
		tickFromVy = fromVy;
		double excess = exact ? 0 : excess(claimed, pred, before, bestOff, allow, 0);
		if (!exact && excess <= 0 && ghostSides != 0 && claimed != null && unsureAt != ac.clientTicks) ghostWalls(s, claimed, pred);
		if (excess > 0 && latePushLeft > 0 && ac.clientTicks - latePushTick <= 3) {
			double with = excess(claimed, pred, before, bestOff, allow, latePushLeft);
			latePushLeft -= Math.min(latePushLeft, excess - with);
			excess = with;
		}
		excess = Math.max(excess, tooOften(claimed, pred, before, exact));
		checkedTicks++;
		if (exact) exactTicks++;
		boolean drop = false;
		boolean waiting = warmup == 1 && !ac.lag.has(resetStamp);
		if (!exact && waiting && (warmWaitSpent += bestOff) > WARM_WAIT_SLACK) warmup = 0;
		if (!exact) {
			if (testNotes && (excess > 0 || allowNotes.size() < 8)) allowNotes.add(String.format(java.util.Locale.ROOT, "t%d off %.4f allow %.2f (side only %.2f) warm %d%s%s", ac.clientTicks, bestOff, allow, allowSide, warmup, excess > 0 ? " OVER" : "", excess > 0 ? ", " + lastGuess.text() : ""));
			if (allowNotes.size() > 40) allowNotes.remove(8);
			if (excess > 0) {
				// a hair each tick doesn't add up: tiny misses from things we don't model added up to small Speed and Fast Fall flags
				advantage += Math.max(0, excess - TICK_SLACK);
				excessTicks++;
				maxExcess = Math.max(maxExcess, excess);
			}
			// Going along with the client from here: keep a copy of where it would be if it moved legit, for when
			// this adds up to a flag. Otherwise a cheat that stays just under the limit for a tick or two (holding
			// still under levitation, gliding without dropping) gets put back where it held, not where it should be.
			if (excess > 0 && !ghostOn) {
				s.save(ghost);
				ghostOn = true;
			}
			if (advantage > SETBACK_AT) {
				drop = violation(claimed != null ? claimed : clientLast, pred, before, bestOff, pushForced && primaryK >= 1, fromGround);
			}
			if (drop) ghostOn = false;
			else resync(claimed != null ? claimed : clientLast, pred, before, !waiting && !(lidOnly && excess <= 0), fromGround);
		} else if (allow == 0 && warmup == 0) {
			history.add(pred);
			if (history.size() > 10) history.poll();
		}
		if (!drop) fluidBump(s, before);
		if (!drop && p != null) s.climbFrom(saysWall);
		advantage = Math.max(0, advantage - DECAY);
		if (advantage == 0) ghostOn = false;
		if (warmup > 1 || warmup == 1 && ac.lag.has(resetStamp)) warmup--;
		trustCollision = exact && allow == 0;
		if (!drop && warmup == 0 && advantage == 0 && excess <= 0) {
			safePos = s.position();
			safeDelta = s.getDeltaMovement();
			safeTick = ac.clientTicks;
			if (s.onGround() || s.isInWater() || s.onClimbable()) {
				groundPos = safePos;
				groundDelta = safeDelta;
				groundTick = safeTick;
				if (s.onGround()) ac.guard.stands(safePos);
			}
		}

		// The fall damage the server works out comes from this flag. A ground claim resets the fall without damage,
		// and never claiming ground keeps the fall from ever landing.
		if (s.fallDistance >= 3) bigFallTick = ac.clientTicks;
		if (p != null && !drop) {
			boolean said = p.isOnGround();
			boolean sure = exact && allow == 0 && warmup == 0;
			if (sure && said != s.onGround()) {
				if (said) ac.flag(Check.GROUND, "No Fall", 1, "said it was on the ground in mid-air");
				// right after a long fall it skips the landing (No Fall); just walking around it skips jump hunger
				else if (++airLies >= 3) ac.flag(Check.GROUND, ac.extraMoves() && !"Extra Move".equals(ac.extraMoveName()) ? ac.extraMoveName()
						: ac.clientTicks - attackTick <= 2 ? "Criticals" : ac.clientTicks - bigFallTick <= 40 ? "No Fall" : "Anti Hunger", 1,
						"said it was in the air while standing on the ground");
				dev.wardenworks.anticheat.platform.Priv.setOnGround(p, s.onGround());
			} else if (said && !s.onGround() && target != null && nothingUnder(pl, target) && nothingUnder(pl, before)) {
				// doesn't need the guess to match, so moving oddly at the same time doesn't get a free landing. Where it
				// started counts too: vanilla moves down before sideways, so the tick it walks off a ledge it still lands
				// on the ledge (our copy can miss that right after starting over, when it doesn't know the fall speed yet)
				ac.flag(Check.GROUND, "No Fall", 1, "said it was on the ground with nothing under it");
				dev.wardenworks.anticheat.platform.Priv.setOnGround(p, false);
			}
			if (!sure || said || !s.onGround()) airLies = 0;
		}
		if (gSprintStart && exact && allow == 0 && warmup == 0) checkSprintStart(s);
		// The server's sprint is what gives the sprint speed (it sends it back in the attributes). A client that
		// can't sprint lost it on its own end already; one that keeps it is cheating, so the server drops it.
		// Same for sprinting backwards or sideways: left on, the server would send the sprint speed back to it.
		if (pl.isSprinting() && (cantSprint() != null || sprintFlagged)) pl.setSprinting(false);
		return drop;
	}

	private void run(SimPlayer s, int from, int to, int boosts, boolean attack, boolean using, SimPlayer.Fly fly, boolean sprint, int jumpDelay) {
		if (jumpDelay >= 0) s.setJumpDelay(jumpDelay);
		// rockets pull at the end of the client's previous tick, with the rotation it had then
		for (int j = 0; j < boosts; j++) s.fireworkBoost();
		// packets the client handled before this tick (this state already has the first "from")
		int n = 0;
		for (Event e : this.events) {
			if (n >= to) break;
			if (n++ >= from) e.apply.accept(s);
		}
		if (early) s.setSprinting(true);
		s.setYRot(yaw);
		s.setXRot(pitch);
		plan.keys = input;
		plan.prevKeys = prevInput;
		plan.sprint = sprint;
		plan.glide = gGlide;
		plan.attackSlow = attack;
		plan.using = using;
		plan.fly = fly;
		s.useItem = using ? useStack : ItemStack.EMPTY;
		s.clientTick(plan);
	}

	/**
	 * How far past what we allow. Mobs pushing you only push sideways (Entity.push), so that part of the allowance
	 * never covers going up or down: someone who ignores knockback next to a mob farm still misses the lift.
	 */
	private static final double PUSH_SLACK = 0.03;
	/** How much slower than we think the client may fall each tick, mid-air, without it counting. */
	private static final double FALL_SHORT_SLACK = 0.01;
	/**
	 * How far up or down the client may be off each tick right as it goes into or out of water or lava. Swimming up,
	 * jumping out and falling in flagged small Glide. Floating on top the whole time (Jesus) gets none.
	 */
	private static final double FLUID_EDGE_SLACK = 0.09;
	/**
	 * How far up or down the client may be off each tick after water changed around it, until our copy is in step again.
	 * Kelp placed or broken over soul sand stops or starts a bubble column, on the server first. A column pushes once per
	 * block it touches, up to a top speed, so taking over the client's speed isn't exact for a few ticks.
	 */
	private static final double COLUMN_SLACK = 0.12;
	private static final int COLUMN_TICKS = 10;
	/** The most a bubble column speeds a player up in one tick: 0.1 in its top block and 0.06 in two more, and a bit. */
	private static final double COLUMN_PUSH = 0.3;
	/** The most a current speeds anyone up each tick (water 0.014, lava less), and a bit. */
	private static final double CURRENT_PUSH = 0.016;
	/** How much faster than we think it may sink in water or lava each tick. */
	private static final double SINK_SLACK = 0.045;
	/** This tick has knockback in it that the client surely got. */
	private boolean knocked;

	/** Which way the water or lava it's in flows (length 1, sideways only), or null when it stands still. */
	private static @Nullable Vec3 currentAt(SimPlayer s, Vec3 at) {
		var level = s.level();
		AABB box = s.getBoundingBox().move(at.subtract(s.position())).deflate(0.001);
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		double fx = 0, fz = 0;
		for (int x = Mth.floor(box.minX); x < Mth.ceil(box.maxX); x++)
			for (int y = Mth.floor(box.minY); y < Mth.ceil(box.maxY); y++)
				for (int z = Mth.floor(box.minZ); z < Mth.ceil(box.maxZ); z++) {
					var f = level.getFluidState(m.set(x, y, z));
					if (f.isEmpty() || y + f.getHeight(level, m) < box.minY) continue;
					Vec3 v = f.getFlow(level, m);
					fx += v.x;
					fz += v.z;
				}
		double len = Math.sqrt(fx * fx + fz * fz);
		return len < 1e-3 ? null : new Vec3(fx / len, 0, fz / len);
	}

	/** Its side is right against the edge of a block: it got stopped there. */
	private static boolean atBlockFace(double side) {
		return Math.abs(side - Math.rint(side)) < 1e-4;
	}

	/** Client tick it last went into or out of water or lava. */
	private long fluidEdgeTick = -100;

	/** Bit 1: its box touches water or lava there, bit 2: its eyes are in it. Worked out the way Entity does. */
	private static int fluidAt(SimPlayer s, Vec3 at) {
		var level = s.level();
		AABB box = s.getBoundingBox().move(at.subtract(s.position())).deflate(0.001);
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		int r = 0;
		outer:
		for (int x = Mth.floor(box.minX); x < Mth.ceil(box.maxX); x++)
			for (int y = Mth.floor(box.minY); y < Mth.ceil(box.maxY); y++)
				for (int z = Mth.floor(box.minZ); z < Mth.ceil(box.maxZ); z++) {
					var f = level.getFluidState(m.set(x, y, z));
					if (!f.isEmpty() && y + f.getHeight(level, m) >= box.minY) {
						r = 1;
						break outer;
					}
				}
		double eye = at.y + s.getEyeHeight() - 0.11111111;
		var f = level.getFluidState(m.set(Mth.floor(at.x), Mth.floor(eye), Mth.floor(at.z)));
		if (!f.isEmpty() && m.getY() + f.getHeight(level, m) > eye) r |= 2;
		return r;
	}

	/**
	 * In water or lava, running into a wall with room above sets the up speed to 0.3 (LivingEntity.jumpOutOfFluid).
	 * Someone pushing you a hair closer to the wall or away from it than our copy thinks decides that, and then the
	 * next tick is 0.3 off (flagged Jesus). The client says if it ran into one, so our copy goes with that: only next to
	 * a real wall, and from there it's vanilla's own climb.
	 */
	private void fluidBump(SimPlayer s, Vec3 before) {
		if (s.horizontalCollision == saysWall || !s.swam || s.getAbilities().flying || s.isFallFlying()) return;
		Vec3 v = s.getDeltaMovement();
		AABB box = s.getBoundingBox();
		if (saysWall) {
			AABB side = new AABB(box.minX - 0.02, box.minY + 0.01, box.minZ - 0.02, box.maxX + 0.02, box.maxY - 0.01, box.maxZ + 0.02);
			if (s.level().noCollision(s, side)) return;
			// the wall stopped it dead that way on the client, so that speed doesn't count for the room above
			double x = v.x != 0 && !s.level().noCollision(s, box.deflate(0.01).move(Math.signum(v.x) * 0.03, 0, 0)) ? 0 : v.x;
			double z = v.z != 0 && !s.level().noCollision(s, box.deflate(0.01).move(0, 0, Math.signum(v.z) * 0.03)) ? 0 : v.z;
			AABB up = box.move(x, v.y + 0.6F - s.getY() + before.y, z);
			if (s.level().noCollision(s, up) && !s.level().containsAnyLiquid(up)) s.setDeltaMovement(x, 0.3F, z);
		} else if (v.y == 0.3F && s.isInWater()) {
			double y = s.verticalCollision ? 0 : s.wanted.y * 0.8F;
			s.setDeltaMovement(s.getFluidFallingAdjustedMovement(s.gravity(), s.wanted.y <= 0, new Vec3(v.x, y, v.z)));
		}
	}

	/** How much less far than we think the client may walk each tick, on the ground with nothing pushing it. */
	private static final double WALK_SHORT_SLACK = 0.04;
	/** The same with no knockback for 2 seconds: going slower than that gets a cheat nothing. */
	private static final double WALK_SHORT_SLACK_CALM = 0.1;
	/** How much farther than we think the client may go sideways each tick in the air. */
	private static final double AIR_FAST_SLACK = 0.01;
	/** Client tick we last sent it knockback or an explosion push. */
	private long pushSentTick = -1000;
	/** The same, but only for one big enough to be knockback. */
	private long knockSentTick = -1000;
	/** Client tick a push it may have had was left out of our best guess (see where it's set), and the newest such push. */
	private long latePushTick = -1000;
	private int latePushSeq = -1;
	/** Sideways room left for that, for 3 ticks. */
	private double latePushLeft;
	private static final double LATE_PUSH_MAX = 0.2;

	/**
	 * Sides where the client may still have a block that's gone or changed on the server, right against the spot it says
	 * it's at: 1 west, 2 east, 4 north, 8 south (only when it says it ran into a wall), 16 under it (only when it says
	 * it stands on something).
	 */
	private int keptFaces;
	/**
	 * The sides of those (1 to 8) that are right at the edge of a block, with nothing pushing it lately. It may have a
	 * block there the server knows nothing about: floating up into one in a water elevator flagged Air Speed.
	 */
	private int ghostSides;

	private int keptFaces(@Nullable Vec3 at) {
		ghostSides = 0;
		if (at == null || !saysWall && !saysGround) return 0;
		boolean unsure = unsureAt == ac.clientTicks, calm = saysWall && ac.clientTicks - pushSentTick > 40;
		if (!unsure && !calm) return 0;
		AABB b = sim.getBoundingBox().move(at.subtract(sim.position()));
		if (calm) {
			if (atBlockFace(b.minX)) ghostSides |= 1;
			if (atBlockFace(b.maxX)) ghostSides |= 2;
			if (atBlockFace(b.minZ)) ghostSides |= 4;
			if (atBlockFace(b.maxZ)) ghostSides |= 8;
		}
		if (!unsure) return ghostSides;
		double y0 = b.minY + 0.01, y1 = b.maxY - 0.01, x0 = b.minX + 0.01, x1 = b.maxX - 0.01, z0 = b.minZ + 0.01, z1 = b.maxZ - 0.01;
		int r = ghostSides;
		if (saysWall) {
			if (mayKeep(new AABB(b.minX - 0.02, y0, z0, b.minX - 0.01, y1, z1))) r |= 1;
			if (mayKeep(new AABB(b.maxX + 0.01, y0, z0, b.maxX + 0.02, y1, z1))) r |= 2;
			if (mayKeep(new AABB(x0, y0, b.minZ - 0.02, x1, y1, b.minZ - 0.01))) r |= 4;
			if (mayKeep(new AABB(x0, y0, b.maxZ + 0.01, x1, y1, b.maxZ + 0.02))) r |= 8;
		}
		if (saysGround && mayKeep(new AABB(x0, b.minY - 0.02, z0, x1, b.minY - 0.01, z1))) r |= 16;
		return r;
	}

	/** It got stopped right at the edge of a block that isn't there: remembers which ones those can be, for its clicks. */
	private void ghostWalls(SimPlayer s, Vec3 at, Vec3 pred) {
		AABB b = s.getBoundingBox().move(at.subtract(s.position()));
		Vec3 d = at.subtract(pred);
		double y0 = b.minY + 0.01, y1 = b.maxY - 0.01, x0 = b.minX + 0.01, x1 = b.maxX - 0.01, z0 = b.minZ + 0.01, z1 = b.maxZ - 0.01;
		if ((ghostSides & 1) != 0 && d.x > 1e-3) ghostWall(s, new AABB(b.minX - 0.02, y0, z0, b.minX - 0.01, y1, z1));
		if ((ghostSides & 2) != 0 && d.x < -1e-3) ghostWall(s, new AABB(b.maxX + 0.01, y0, z0, b.maxX + 0.02, y1, z1));
		if ((ghostSides & 4) != 0 && d.z > 1e-3) ghostWall(s, new AABB(x0, y0, b.minZ - 0.02, x1, y1, b.minZ - 0.01));
		if ((ghostSides & 8) != 0 && d.z < -1e-3) ghostWall(s, new AABB(x0, y0, b.maxZ + 0.01, x1, y1, b.maxZ + 0.02));
	}

	private void ghostWall(SimPlayer s, AABB box) {
		var level = s.level();
		for (BlockPos p : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ))) {
			if (level.isLoaded(p) && level.getBlockState(p).getCollisionShape(level, p).isEmpty()) ac.world.ghost(p);
		}
	}

	/** May the client have something else in here than the server? */
	private boolean mayKeep(AABB box) {
		return ac.world.unsureForSim(box) || ac.world.antiEspFakeIn(box);
	}

	/**
	 * How far the client is from our guess, without the parts where it went the same way but was stopped by a block it
	 * may still have. It only ever went less far there, so there's nothing in it for a cheat.
	 */
	private Vec3 unkept(Vec3 pred, Vec3 before, Vec3 at) {
		Vec3 d = at.subtract(pred);
		int f = keptFaces;
		if (f == 0) return d;
		boolean x = (f & 1) != 0 && d.x > 0 && at.x <= before.x + UNSENT || (f & 2) != 0 && d.x < 0 && at.x >= before.x - UNSENT;
		boolean z = (f & 4) != 0 && d.z > 0 && at.z <= before.z + UNSENT || (f & 8) != 0 && d.z < 0 && at.z >= before.z - UNSENT;
		boolean y = (f & 16) != 0 && d.y > 0 && at.y <= before.y + UNSENT;
		return new Vec3(x ? 0 : d.x, y ? 0 : d.y, z ? 0 : d.z);
	}

	/**
	 * The room this tick is only for blocks the client may see differently. Those can hold it up or let it step or jump
	 * where our copy can't, but never lift it farther than that: the room of a whole block let a step cheat through.
	 */
	private boolean blockRoom;
	/** Any mob (not a player) within about 4 blocks, and the last client tick one we don't see touching it may have pushed it. */
	private boolean mobClose;
	private long mobPushTick = -1000;
	private static final int MOB_PUSH_EVERY = 20;
	private static final double MOB_PUSH = 0.06;
	/** The most a push it may have by now throws it up, and how fast it went up or down when the tick started. */
	private double blockPushUp, tickFromVy;

	/** How far up and how much farther than it should have gone lately, with only that room to explain it. */
	private double blocksUp, blocksFar;
	private static final double BLOCKS_UP = 4, BLOCKS_FAR = 8;

	/**
	 * That room is for a step or two on blocks that just changed. Someone who keeps clicking blocks next to them has it
	 * every tick, and could climb and run on that alone. Not while something throws them around (crystals, TNT).
	 */
	private double tooOften(@Nullable Vec3 claimed, Vec3 pred, Vec3 before, boolean exact) {
		blocksUp = Math.max(0, blocksUp - 0.075);
		blocksFar = Math.max(0, blocksFar - 0.2);
		if (exact || !blockRoom || claimed == null || ac.clientTicks - pushSentTick <= 40) return 0;
		double up = Math.min(claimed.y - pred.y, claimed.y - before.y), far = horizontal(claimed.subtract(before)) - horizontal(pred.subtract(before));
		if (up > 0.05) blocksUp += up;
		if (far > 0.05) blocksFar += far;
		return Math.max(up > 0.05 && blocksUp > BLOCKS_UP ? up : 0, far > 0.05 && blocksFar > BLOCKS_FAR ? far : 0);
	}

	private double excess(@Nullable Vec3 claimed, Vec3 pred, Vec3 before, double off, double allow, double latePush) {
		double r = excessOf(claimed, pred, before, off, allow, latePush);
		// (falling fast it may have bounced off slime or a bed that's gone here)
		if (!blockRoom || claimed == null || sim == null || tickFromVy < -0.5) return r;
		double most = Math.max(Math.max(sim.maxUpStep(), sim.jumpRise()), Math.max(pred.y - before.y, Math.max(0, tickFromVy) + blockPushUp)) + 0.05;
		return Math.max(r, claimed.y - before.y - most);
	}

	private double excessOf(@Nullable Vec3 claimed, Vec3 pred, Vec3 before, double off, double allow, double latePush) {
		// no position in the packet: it says it stayed where it was last
		Vec3 at = claimed != null ? claimed : clientLast;
		if (at == null) return off - allow;
		Vec3 d = at.subtract(pred);
		if (keptFaces != 0) {
			d = unkept(pred, before, at);
			off = d.length();
		}
		// Falling a hair slower than we think, mid-air: a little room each tick, so small misses don't flag Glide. A
		// glide cheat falls way slower than vanilla and misses by far more than this.
		if (claimed != null && d.y > 0 && sim != null && !sim.onGround() && sim.getDeltaMovement().y < 0) {
			d = new Vec3(d.x, Math.max(0, d.y - FALL_SHORT_SLACK), d.z);
			off = d.length();
		}
		// right as it goes into or out of water: a little room up or down
		if (claimed != null && sim != null && !sim.isFallFlying() && ac.clientTicks - fluidEdgeTick <= 2 && d.y != 0) {
			d = new Vec3(d.x, Math.signum(d.y) * Math.max(0, Math.abs(d.y) - FLUID_EDGE_SLACK), d.z);
			off = d.length();
		}
		if (claimed != null && columnOff && ac.clientTicks - columnAt <= COLUMN_TICKS && sim != null && !sim.isFallFlying() && d.y != 0) {
			d = new Vec3(d.x, Math.signum(d.y) * Math.max(0, Math.abs(d.y) - COLUMN_SLACK), d.z);
			off = d.length();
		}
		// a push the client took a tick before our copy did: our copy got it twice
		if (claimed != null && latePush > 0) {
			double h = Math.sqrt(d.x * d.x + d.z * d.z);
			double cut = Math.min(h, latePush);
			if (h > 0) {
				d = new Vec3(d.x * (h - cut) / h, d.y, d.z * (h - cut) / h);
				off = d.length();
			}
		}
		// Less far than we think in water or lava: it ran into something we don't know about, or a block it still has
		// pushed it out. Being slower gets a cheat nothing there, the only thing that counts is not going along with a
		// current, and that's never more than what a current adds in one tick. Knockback still has to be taken in full.
		if (claimed != null && !knocked && sim != null && !sim.isFallFlying() && (sim.swam || sim.isInWater() || sim.isInLava())
				&& horizontal(at.subtract(before)) <= horizontal(pred.subtract(before)) + 1e-3) {
			Vec3 flow = currentAt(sim, before);
			double x = 0, z = 0;
			if (flow != null) {
				double held = Math.clamp(-(d.x * flow.x + d.z * flow.z), 0, CURRENT_PUSH);
				double half = sim.getBbWidth() / 2;
				x = atBlockFace(at.x - Math.signum(d.x) * half) ? 0 : -flow.x * held;
				z = atBlockFace(at.z - Math.signum(d.z) * half) ? 0 : -flow.z * held;
			}
			// sinking a hair faster (the sneak key in water is 0.04) isn't worth anything either
			d = new Vec3(x, d.y < 0 ? Math.min(0, d.y + SINK_SLACK) : d.y, z);
			off = d.length();
		}
		// Walking a hair less far than we think, on the ground with nothing pushing: a little room each tick. Going
		// slower gets a cheat nothing, and stopping at an edge (safe walk) gets no room. Misses of 0.04 flagged Movement.
		if (claimed != null && allowSide <= 0 && sim != null && sim.onGround() && !sim.isInWater() && !sim.isInLava() && !sim.isFallFlying()) {
			double px = pred.x - before.x, pz = pred.z - before.z, len = Math.sqrt(px * px + pz * pz);
			if (len > 1e-4) {
				double ux = px / len, uz = pz / len, behind = -(d.x * ux + d.z * uz);
				if (behind > 0 && !atEdge(sim, at, pred)) {
					double cut = Math.min(behind, ac.clientTicks - pushSentTick <= 40 ? WALK_SHORT_SLACK : WALK_SHORT_SLACK_CALM);
					d = new Vec3(d.x + ux * cut, d.y, d.z + uz * cut);
					off = d.length();
				}
			}
		}
		// A hair farther than we think in the air: a little room each tick, so small misses don't flag Air Speed. Air
		// speed cheats go way past it.
		if (claimed != null && sim != null && !sim.onGround() && !sim.isFallFlying() && !sim.getAbilities().flying && !sim.isInWater() && !sim.isInLava()
				&& horizontal(at.subtract(before)) > horizontal(pred.subtract(before))) {
			double h = Math.sqrt(d.x * d.x + d.z * d.z);
			if (h > 0) {
				double k = Math.max(0, h - AIR_FAST_SLACK) / h;
				d = new Vec3(d.x * k, d.y, d.z * k);
				off = d.length();
			}
		}
		// Less far than we think in the air, with mobs close by but none we know to be touching it: one the client still
		// had there pushed it (0.05 at most each way). Once a second, and not with only players around: that would be
		// taking less knockback. The same for a miss that's no more than one such push, any way and on the ground too (a
		// piglin walking into someone flagged Speed).
		if (claimed != null && mobClose && !knocked && allowSide <= 0 && sim != null && !sim.isFallFlying() && !sim.getAbilities().flying
				&& !sim.isInWater() && !sim.isInLava() && (mobPushTick == ac.clientTicks || ac.clientTicks - mobPushTick >= MOB_PUSH_EVERY)
				&& (d.x * d.x + d.z * d.z <= MOB_PUSH * MOB_PUSH || !sim.onGround() && horizontal(at.subtract(before)) < horizontal(pred.subtract(before)))) {
			double h = Math.sqrt(d.x * d.x + d.z * d.z);
			if (h > TICK_SLACK) {
				mobPushTick = ac.clientTicks;
				double k = Math.max(0, h - MOB_PUSH) / h;
				d = new Vec3(d.x * k, d.y, d.z * k);
				off = d.length();
			}
		}
		if (allowSide <= 0) return off - allow;
		// A little room any way while something pushes: the client sees mobs a bit off from where we think, and the
		// speed a push left carries into the next ticks. Misses of about 0.01 next to mobs flagged No Push.
		double side = pushers.isEmpty() ? Math.max(0, Math.sqrt(d.x * d.x + d.z * d.z) - allow) : pushExcess(d.x, d.z, allow - allowSide + PUSH_SLACK);
		double up = Math.max(0, Math.abs(d.y) - (allow - allowSide));
		// pushed onto a slab or a stair: a step up, but only onto something it stands on
		if (up > 0 && d.y > 0 && d.y <= 0.6 + allow - allowSide && sim != null
				&& !sim.level().noCollision(sim, sim.getBoundingBox().move(d.x, d.y - 0.05, d.z))) up = 0;
		// the other way round: pushed up onto one here but not on the client (it sees the mobs a bit off, so it got
		// pushed a hair less and didn't reach it). Staying down where it stands is fine. Flagged No Push "-0.500 up".
		if (up > 0 && d.y < 0 && -d.y <= 0.6 + allow - allowSide && sim != null && pred.y > before.y + 1e-3 && at.y >= before.y - 1e-3
				&& !sim.level().noCollision(sim, sim.getBoundingBox().move(d.x, d.y - 0.05, d.z))) up = 0;
		if (side == 0 && up == 0) return Math.min(0, off - allow);
		return Math.sqrt(side * side + up * up);
	}

	/** How far off the client is from this guess. Without a position, it's fine anywhere near its last one. */
	private double offset(SimPlayer s, @Nullable Vec3 claimed) {
		if (claimed != null) return s.position().distanceTo(claimed);
		if (clientLast == null) return 0;
		return Math.max(0, s.position().distanceTo(clientLast) - UNSENT);
	}

	/** Our copy was off but within what we allow: move it to the client and fix its speed to match. */
	/** Goes along with where the client says it is. learn: also take on the speed that miss implies. */
	private void resync(@Nullable Vec3 target, Vec3 pred, Vec3 before, boolean learn, boolean fromGround) {
		if (target == null || sim == null) return;
		Vec3 dv = target.subtract(pred);
		Vec3 moved = pred.subtract(before), went = target.subtract(before), want = sim.wanted, open = unkept(pred, before, target);
		Vec3 v = sim.getDeltaMovement();
		double ry = sim.isInWater() ? 0.8 : sim.isInLava() ? 0.5 : 0.98;
		// climbing set the up speed outright, so a miss in how fast it was going doesn't carry into the next tick
		// (adding it swung the guess up and down every tick after starting over halfway up a ladder)
		if (sim.climbSpeedSet()) ry = 0;
		sim.setPos(target);
		if (learn) {
			double fr = sim.isInWater() ? 0.8 : sim.isInLava() ? 0.5 : fromGround ? sim.groundFriction(before) : 0.91;
			// it ran into a block it still has: that stops it dead on that axis
			double x = open.x != dv.x ? 0 : learned(v.x, moved.x, want.x, went.x, fr), z = open.z != dv.z ? 0 : learned(v.z, moved.z, want.z, went.z, fr);
			sim.setDeltaMovement(x, v.y + dv.y * ry, z);
			// up in the air on the client, over a block that changed: air friction for it from here
			if (saysAir && sim.onGround() && unsureAt == ac.clientTicks && Math.abs(dv.y) > UNSENT) sim.setOnGround(false);
		}
		// It says it's on the ground and there is something under it, or a block there it may still have (blown up
		// or broken on the server, the update not there yet). Our copy goes on from the ground too, or the next tick
		// it would get air speed and air friction and be off (after starting over, or a block vanishing under it).
		boolean under = saysGround && (!sim.level().noCollision(sim, sim.getBoundingBox().move(0, -0.01, 0))
				|| ac.world.unsureForSim(sim.getBoundingBox().move(0, -0.5, 0)) || ac.world.antiEspFakeIn(sim.getBoundingBox().move(0, -0.5, 0))
				// (a 3x3 pickaxe takes the block below a few ticks later, right as it lands there: it fell on as if it never had)
				|| onJustGone(target, sim.getBbWidth() / 2 + 0.01) || onLid(target, sim.getBbWidth() / 2));
		if (under && !sim.onGround()) {
			sim.setOnGround(true);
			Vec3 w = sim.getDeltaMovement();
			if (w.y < 0) sim.setDeltaMovement(w.x, sim.restSpeed(), w.z);
		}
		// Standing on something it can't be going up (only a bounce off slime or a bed does that). A move that came
		// in under the allowance, like a block-high step, mustn't turn into upward speed for the next ticks.
		// (Running into a wall in water or lava does that too, see fluidBump.)
		boolean bump = saysWall && sim.horizontalCollision && sim.getDeltaMovement().y == 0.3F && (sim.isInWater() || sim.isInLava());
		// Nor falling faster than one tick of gravity: the floor stopped it (one that got lower under it, like soul sand
		// where grass was, looked like a fall that goes on).
		double vy = sim.getDeltaMovement().y;
		if (under && (vy > 0 || vy < sim.restSpeed() - 1e-6) && !bump && !bouncy(sim)) {
			Vec3 w = sim.getDeltaMovement();
			sim.setDeltaMovement(w.x, sim.restSpeed(), w.z);
		}
	}

	private static boolean bouncy(SimPlayer s) {
		BlockPos below = BlockPos.containing(s.getX(), s.getY() - 0.2, s.getZ());
		var b = s.level().getBlockState(below).getBlock();
		return b instanceof net.minecraft.world.level.block.SlimeBlock || b instanceof net.minecraft.world.level.block.BedBlock;
	}

	private static double ratio(double velocity, double moved, double friction) {
		if (Math.abs(moved) < 1e-3) return friction;
		return Mth.clamp(velocity / moved, 0.0, 1.0);
	}

	/**
	 * The speed the client goes on with on one axis. v: our copy's after the tick, moved: how far it got, want: how far
	 * it meant to go, went: how far the client got.
	 */
	private double learned(double v, double moved, double want, double went, double friction) {
		if (Math.abs(want) > Math.abs(moved) + 1e-7) {
			// Sneaking at an edge cuts the move short but not the speed. On the client the ground may still be there, so it
			// went on: measured from the whole move, or every such tick would add the same speed on top again.
			if (v != 0) return v + (went - want) * ratio(v, want, friction);
			// our copy ran into a block the client may not have yet: it goes on with the speed it had
			if (unsureAt == ac.clientTicks) return Mth.clamp(went, -Math.abs(want), Math.abs(want)) * friction;
		}
		return v + (went - moved) * ratio(v, moved, friction);
	}

	/** Where it would be if it had moved legit, while we go along with small misses that haven't added up yet. */
	private final SimPlayer.State ghost = new SimPlayer.State(), ghostTmp = new SimPlayer.State();
	private boolean ghostOn;

	/** Client tick the player last started a tick on the ground. */
	private long standTick = -100;
	/** The last movement flag's kind of cheat and when, to name what the same cheat does next. */
	private String lastType = "";
	private long lastTypeTick = -100;

	/** A flag that only shows the side effect (stopped short after a setback): named after the cheat just caught. */
	private String recentType(String fallback) {
		return ac.clientTicks - lastTypeTick <= 20 && !lastType.isEmpty() ? lastType : fallback;
	}

	/** The client went somewhere no legit tick could take it. Returns true if the packet should be dropped. */
	private boolean violation(@Nullable Vec3 target, Vec3 pred, Vec3 before, double off, boolean ignoredPush, boolean fromGround) {
		advantage = 0;
		Vec3 dv = target == null ? Vec3.ZERO : target.subtract(pred);
		double side = Math.sqrt(dv.x * dv.x + dv.z * dv.z);
		Check c;
		String type;
		String detail;
		boolean fellShort = false;
		if (target == null) {
			c = Check.MOVEMENT;
			type = "Blink";
			detail = String.format(Locale.ROOT, "stopped sending moves %.3f blocks short of where it should be", off);
		} else if (ignoredPush) {
			c = Check.VELOCITY;
			type = "Anti-Knockback";
			detail = String.format(Locale.ROOT, "didn't take knockback (%.3f blocks off)", off);
		} else if (dv.y > 0.01 && dv.y >= side * 0.5) {
			c = Check.FLY;
			type = flyType(target, before, fromGround);
			detail = String.format(Locale.ROOT, "went %.3f blocks higher than it could", dv.y) + (side >= 0.01 ? String.format(Locale.ROOT, " and %.3f sideways", side) : "");
		} else if (side >= 0.01 && horizontal(target.subtract(before)) < horizontal(pred.subtract(before)) - 0.01) {
			// went less far than it had to: stopping at an edge without sneaking, or something else holding it back
			c = Check.MOVEMENT;
			SimPlayer s = sim;
			fellShort = true;
			// (a jump leaves the ground too, so that alone isn't an edge)
			type = fromGround && s != null && !input.shift() && (atEdge(s, target, pred) || !s.onGround() && !input.jump() && s.getDeltaMovement().y <= 0)
					? "Safe Walk" : shortType(s);
			detail = String.format(Locale.ROOT, "stopped %.3f blocks short of where it had to go", side) + (Math.abs(dv.y) >= 0.01 ? String.format(Locale.ROOT, " (%+.3f up)", dv.y) : "");
		} else if (side >= 0.01) {
			c = Check.SPEED;
			boolean airborne = !fromGround && sim != null && !sim.isFallFlying() && !sim.isInWater() && !sim.isInLava() && !sim.onClimbable() && !sim.getAbilities().flying;
			// in the air and not falling when it had to: hovering while it moves
			boolean hover = airborne && !saysGround && lastGuess != null && lastGuess.fromVy() < -0.1 && target != null && target.y >= before.y - 0.01;
			// a burst right after leaving the ground
			boolean longJump = airborne && lastGuess != null && lastGuess.fromVy() > 0.25 && side > 0.3;
			// up in the air well past what a jump lasts (12 ticks) and not lower than where it left the ground: flying around
			boolean flying = airborne && target != null && ac.clientTicks - groundSeenTick >= 20 && target.y >= airFromY - 0.5;
			// a bit higher too, but it left the ground less than a jump ago: a speed hop, not flying
			boolean inJump = ac.clientTicks - groundSeenTick <= 12;
			type = airborne && (dv.y > 0.01 && !inJump || hover || flying) ? "Fly" : longJump ? "Long Jump"
					: airborne && dv.y > 0.01 && !input.jump() ? "Bhop" : speedType(target, fromGround);
			detail = String.format(Locale.ROOT, "moved %.3f blocks farther than it could", side) + (Math.abs(dv.y) >= 0.01 ? String.format(Locale.ROOT, " (%+.3f up)", dv.y) : "");
		} else {
			c = Check.MOVEMENT;
			SimPlayer s = sim;
			type = dv.y < -0.001 ? (s != null && s.hasEffect(MobEffects.LEVITATION) ? "Anti Levitation" : target != null && atSurface(target) ? "Jesus" : fromGround ? "Reverse Step" : "Fast Fall") : recentType("Movement");
			detail = String.format(Locale.ROOT, "moved %.3f blocks off (%+.3f up)", off, dv.y);
		}
		// went up less (or fell less) than it had to without rising: glide, hover, jesus, a slow fall
		if (c == Check.FLY && target != null && target.y <= before.y + 1e-6) fellShort = true;
		// didn't go up when it had to (levitation, a bounce, a push up)
		if (c == Check.MOVEMENT && target != null && dv.y < -0.001 && pred.y > before.y + 1e-6) fellShort = true;
		// it was caught sprinting in secret lately, and it's faster than walking now: the same thing again
		// (or holds the sprint key going forward, never said it sprints, and is faster by about what sprinting gives)
		if ((c == Check.SPEED || c == Check.MOVEMENT && !fellShort) && (ac.clientTicks - ac.hidSprintTick < 600 || input.sprint() && side <= 0.235)
				&& sim != null && !sim.isSprinting() && !ac.clientSprinting
				&& forward(input) && (type.equals("Speed") || type.equals("Air Speed") || type.equals("Movement")))
			type = "Anti Hunger";
		// right after a flag, a plain Speed/Movement one is the same cheat fighting the setback
		if (ac.clientTicks - lastTypeTick <= 3 && (type.equals("Speed") || type.equals("Air Speed") || type.equals("Movement") || type.equals("Air Stop")))
			type = recentType(type);
		if (target != null && !ignoredPush && phased(dv)) type = "Phase";
		else if (target != null && off > 3) type = "Click TP";
		else if (c == Check.FLY && dv.y < 0.6 && side < 0.3 && ac.clientTicks - attackTick <= 2) type = "Criticals";
		// one of several movements in one tick: named by what they're for
		if (ac.extraMoves() && !"Extra Move".equals(ac.extraMoveName())) type = ac.extraMoveName();
		// a tiny hop in place off the ground, nothing in the way: what packet criticals send before the hit
		else if (c == Check.FLY && "Step".equals(type) && dv.y <= 0.2 && horizontal(target.subtract(before)) < 0.01) type = "Criticals";
		if (!"Movement".equals(type)) {
			lastType = type;
			lastTypeTick = ac.clientTicks;
		}
		boolean act = ac.flag(c, type, Math.min(5, 1 + off), detail);
		if (!act || !AntiCheat.config.setbacks) return false;
		// Every time, no limit: a limit is a window for cheats.
		Vec3 legit = pred.distanceTo(before) < 10 ? pred : before;
		Vec3 legitDelta = sim != null ? sim.getDeltaMovement() : Vec3.ZERO;
		if ((fellShort || ignoredPush) && !"Phase".equals(type) && !"Click TP".equals(type) && sim != null) {
			// It went less far than it had to: stopped at an edge without sneaking, didn't take the knockback, or
			// didn't fall. Going back to a safe spot would hand it what it wanted (a safe spot up in the air keeps
			// it floating), so it goes where it had to go instead.
			jumpUnsure = true;
			if (ghostOn && new Vec3(ghost.x, ghost.y, ghost.z).distanceTo(before) < 10) {
				// where it would be if it had moved legit since it started holding back
				sim.load(ghost);
				legit = sim.position();
				legitDelta = sim.getDeltaMovement();
			}
			// caught holding itself up again soon after: from where it was put last time, it had all the ticks since
			// to fall (it only gets caught every other tick, so one tick of falling per catch would be half speed)
			if (lastFallPos != null && ac.clientTicks - lastFallTick <= 20) {
				Vec3[] fell = fallFor(lastFallPos, lastFallDelta, ac.clientTicks - lastFallTick);
				if (fell != null && fell[0].y < legit.y - 1e-3 && fell[0].distanceTo(legit) < SAFE_DIST) {
					legit = fell[0];
					legitDelta = fell[1];
				}
			}
			lastFallPos = legit;
			lastFallDelta = legitDelta;
			lastFallTick = ac.clientTicks;
			setbackTo = legit;
			setback(legit, legitDelta, c.name().toLowerCase(Locale.ROOT));
			sim.setPos(legit);
			sim.setDeltaMovement(legitDelta);
			return true;
		}
		punish(legit, legitDelta, pred, c.name().toLowerCase(Locale.ROOT), false);
		return true;
	}

	// ------------------------------------------------------------ what kind of cheat it looks like
	// Only names the flag. Whether it's a flag at all was decided by the prediction, so these can't false flag.

	/** Too-high rises from the ground in a row, and when the last one was. */
	private int riseStreak;
	private long riseTick = -100;

	private String flyType(Vec3 target, Vec3 before, boolean fromGround) {
		SimPlayer s = sim;
		if (s == null) return "Fly";
		double rise = target.y - before.y;
		if (s.isFallFlying()) return "Elytra Fly";
		if (onLiquid(target) || atSurface(target)) return "Jesus";
		if (s.isInWater() || s.isInLava()) return "Fast Swim";
		if (s.onClimbable() && rise > 0) return "Fast Climb";
		if (fromGround && saysGround && rise > 0 && !nothingUnder(ac.player(), target)) return "Step";
		if ((s.horizontalCollision || !fromGround && againstWall(target)) && rise > 0) return "Spider";
		if (fromGround) {
			// put back on the ground and going straight up again every few ticks: that's flying, not jumping
			riseStreak = ac.clientTicks - riseTick <= 4 ? riseStreak + 1 : 1;
			riseTick = ac.clientTicks;
			if (riseStreak >= 3) return "Fly";
			// off the ground fast without the jump key, lower than a jump: a speed hop (bhop, strafe)
			if (!input.jump() && rise > 0.2 && rise < 0.41 && horizontal(target.subtract(before)) >= 0.2) return "Bhop";
			return "High Jump";
		}
		// a fresh jump in mid-air rises exactly a jump's worth that tick; anything else going up is flying
		if (rise > 0.2 && lastGuess != null && lastGuess.fromVy() <= 0.1) return Math.abs(rise - jumpPower(s)) < 0.03 ? "Air Jump" : "Fly";
		// a jump's worth again while still going up from the last one (Wurst Jetpack: a jump every tick)
		if (rise > 0.2 && Math.abs(rise - jumpPower(s)) < 0.03) return "Air Jump";
		// "on the ground, haven't moved" in the middle of a fall (Wurst NoFall sends that besides its real move)
		if (Math.abs(rise) < 0.03 && stayedPut && saysGround && s.fallDistance > 1) return "No Fall";
		if (Math.abs(rise) < 0.03) return "Hover";
		if (rise < 0) return "Glide";
		// still going up from a jump it took a moment ago: jumping higher than it can
		if (lastGuess != null && lastGuess.fromVy() > 0 && ac.clientTicks - standTick <= 8) return "High Jump";
		return "Fly";
	}

	/** Stopped right where one more step the way it was going would leave the ground, like sneaking does. */
	private static boolean atEdge(SimPlayer s, Vec3 target, Vec3 pred) {
		Vec3 rest = new Vec3(pred.x - target.x, 0, pred.z - target.z);
		if (rest.lengthSqr() < 1e-6) return false;
		rest = rest.normalize().scale(0.06);
		AABB at = s.getBoundingBox().move(target.subtract(pred));
		return s.level().noCollision(s, at.move(rest.x, -s.maxUpStep(), rest.z));
	}

	/** Went less far sideways than it had to, and it wasn't safe walk. */
	private String shortType(@Nullable SimPlayer s) {
		if (s != null && s.isFallFlying()) return "Elytra Fly";
		boolean liquid = s != null && (s.isInWater() || s.isInLava());
		if (liquid && currentAt(s, s.position()) != null) return "Anti Water Push";
		if (allowSide > 0) return "No Push";
		if (s != null && s.hasEffect(MobEffects.LEVITATION)) return "Anti Levitation";
		return recentType(s != null && !s.onGround() && !liquid ? "Air Stop" : "Movement");
	}

	private String speedType(Vec3 target, boolean fromGround) {
		SimPlayer s = sim;
		if (s == null) return "Speed";
		if (s.isFallFlying()) return "Elytra Speed";
		if (onLiquid(target) || atSurface(target)) return "Jesus";
		if (s.isInWater() || s.isInLava()) return "Fast Swim";
		if (!s.useItem.isEmpty() || ac.player().isUsingItem() || input.shift() && !s.getAbilities().flying || s.slowedByBlock()
				|| ac.player().level().getBlockState(BlockPos.containing(target.x, target.y - 0.2, target.z)).is(net.minecraft.world.level.block.Blocks.SLIME_BLOCK)) return "No Slow";
		if (cantSprint() != null) return "Keep Sprint";
		if (ac.clientSprinting && !forward(input)) return "Omni Sprint";
		if (s.getAbilities().flying) return "Fly Speed";
		if (s.hasEffect(dev.wardenworks.anticheat.platform.Fx.SLOWNESS)) return "Anti Slowness";
		return fromGround ? "Speed" : "Air Speed";
	}

	private static double horizontal(Vec3 v) {
		return Math.sqrt(v.x * v.x + v.z * v.z);
	}

	/** A block right beside it (not under or over): climbing a wall looks like this. */
	private boolean againstWall(Vec3 at) {
		SimPlayer s = sim;
		if (s == null) return false;
		AABB box = s.getDimensions(s.getPose()).makeBoundingBox(at);
		box = new AABB(box.minX - 0.05, box.minY + 0.1, box.minZ - 0.05, box.maxX + 0.05, box.maxY - 0.1, box.maxZ + 0.05);
		return !s.level().noCollision(s, box);
	}

	/** In water or lava with the head out: at the top, where Jesus floats up to. */
	private boolean atSurface(Vec3 at) {
		var level = ac.player().level();
		return !level.getFluidState(BlockPos.containing(at.x, at.y + 0.1, at.z)).isEmpty()
				&& level.getFluidState(BlockPos.containing(at.x, at.y + 1.0, at.z)).isEmpty();
	}

	private static double jumpPower(SimPlayer s) {
		double j = s.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.JUMP_STRENGTH);
		if (s.hasEffect(dev.wardenworks.anticheat.platform.Fx.JUMP_BOOST)) j += 0.1 * (s.getEffect(dev.wardenworks.anticheat.platform.Fx.JUMP_BOOST).getAmplifier() + 1);
		return j;
	}

	/** Standing on the top of water or lava, the feet just above it. */
	private boolean onLiquid(Vec3 at) {
		var level = ac.player().level();
		return !level.getFluidState(BlockPos.containing(at.x, at.y - 0.1, at.z)).isEmpty()
				&& level.getFluidState(BlockPos.containing(at.x, at.y + 0.3, at.z)).isEmpty();
	}

	/** Its claimed spot is inside blocks where ours isn't. */
	private boolean phased(Vec3 dv) {
		SimPlayer s = sim;
		if (s == null) return false;
		var box = s.getBoundingBox().deflate(0.05);
		return s.level().noCollision(s, box) && !s.level().noCollision(s, box.move(dv));
	}

	/**
	 * Puts the player back. The first time to the last spot with nothing unexplained (a real player we got wrong
	 * barely notices). Caught again soon after: back to where it last stood before the first one, every time, until
	 * it plays legit for REPEAT_TICKS. So a cheat that keeps going, or pauses after each setback like most do, gets
	 * nowhere.
	 */
	private void punish(Vec3 fallback, Vec3 fallbackDelta, Vec3 near, String why, boolean preferFallback) {
		jumpUnsure = true;
		long now = ac.clientTicks;
		Vec3 to, vel;
		if (anchorPos != null && now < anchorUntil && usable(anchorPos, now - 1, now, near, SAFE_DIST * 2)) {
			fallAnchor(now);
			to = anchorPos;
			vel = anchorDelta;
		} else {
			if (!preferFallback && usable(safePos, safeTick, now, near, SAFE_DIST)) {
				to = safePos;
				vel = safeDelta;
				// a spot up in the air from a while ago: where a player who stopped there would be by now
				Vec3[] fell = fallFor(to, vel, now - safeTick);
				if (fell != null) {
					to = fell[0];
					vel = fell[1];
				}
			} else {
				to = fallback;
				vel = fallbackDelta;
			}
			// (not for a glide: back on the tower it took off from, it starts the glide over higher than it was)
			if (usable(groundPos, groundTick, now, near, SAFE_DIST) && (sim == null || !sim.isFallFlying())) {
				anchorPos = groundPos;
				anchorDelta = groundDelta;
			} else {
				anchorPos = to;
				anchorDelta = vel;
			}
		}
		anchorUntil = now + REPEAT_TICKS;
		anchorTick = now;
		lastFallPos = to;
		lastFallDelta = vel;
		lastFallTick = now;
		setbackTo = to;
		setback(to, vel, why);
		if (sim != null) {
			sim.setPos(to);
			sim.setDeltaMovement(vel);
		}
	}

	private final SimPlayer.Plan fallPlan = new SimPlayer.Plan();
	private long anchorTick;

	/**
	 * An anchor up in the air falls the way a player who let go of every key would, for the ticks since the last
	 * setback. Otherwise a cheat caught over and over (hover, elytra fly) gets held up in the air by its own setbacks.
	 */
	private void fallAnchor(long now) {
		if (anchorPos == null) return;
		Vec3[] fell = fallFor(anchorPos, anchorDelta, now - anchorTick);
		if (fell == null) return;
		anchorPos = fell[0];
		anchorDelta = fell[1];
	}

	private long bigFallTick = -1000;
	private @Nullable Vec3 lastFallPos;
	private Vec3 lastFallDelta = Vec3.ZERO;
	private long lastFallTick = -1000;

	/**
	 * Where a player at pos (moving vel) is after n ticks with no keys, in the air or in water or lava (where it sinks
	 * slowly), or null when it's standing, allowed to fly or riding, or that spot can't be used. In a liquid too, or a
	 * float cheat (Jesus) caught over and over gets held at the top by its own setbacks.
	 */
	private @Nullable Vec3[] fallFor(Vec3 pos, Vec3 vel, long ticks) {
		SimPlayer s = sim;
		ServerPlayer pl = ac.player();
		int n = (int) Math.min(60, ticks);
		if (s == null || n <= 0 || pl.getAbilities().mayfly || pl.isPassenger()) return null;
		AABB box = s.getDimensions(s.getPose()).makeBoundingBox(pos);
		if (!pl.level().noCollision(s, box.move(0, -0.05, 0))) return null;
		s.setPos(pos);
		s.setDeltaMovement(vel);
		// facing the way it moves: a glide goes on straight instead of turning to wherever it looks now
		if (vel.horizontalDistanceSqr() > 1.0E-4) s.setYRot((float) (Mth.atan2(vel.z, vel.x) * Mth.RAD_TO_DEG) - 90.0F);
		for (int i = 0; i < n; i++) s.clientTick(fallPlan);
		Vec3 at = s.position();
		if (!pl.level().noCollision(s, s.getDimensions(s.getPose()).makeBoundingBox(at))) return null;
		return new Vec3[] {at, s.getDeltaMovement()};
	}

	private boolean usable(@Nullable Vec3 pos, long tick, long now, Vec3 near, double dist) {
		if (pos == null || now - tick > SAFE_AGE || pos.distanceTo(near) > dist || sim == null) return false;
		// a block placed there since would trap the player
		return ac.player().level().noCollision(sim, sim.getDimensions(sim.getPose()).makeBoundingBox(pos));
	}

	private void setback(Vec3 pos, Vec3 velocity, String why) {
		countFall(pos);
		ac.setback(pos, velocity, why);
	}

	/**
	 * A setback down through open air is still a fall. Vanilla only counts falls from moves, never from teleports, so
	 * without this a cheat caught all the way down (No Fall sending "on the ground" mid-air) lands with no fall damage.
	 * Not for a setback onto the ground (back where it stood) or into water, where nobody would have fallen.
	 */
	private void countFall(Vec3 to) {
		ServerPlayer pl = ac.player();
		SimPlayer s = sim;
		double drop = pl.getY() - to.y;
		if (drop <= 0 || s == null || pl.getAbilities().mayfly || pl.isPassenger() || pl.isInWater() || pl.isFallFlying()) return;
		AABB box = s.getDimensions(s.getPose()).makeBoundingBox(to);
		if (!pl.level().noCollision(s, box.move(0, -0.05, 0)) || pl.level().containsAnyLiquid(box.inflate(0.05))) return;
		pl.fallDistance += drop;
	}

	// ------------------------------------------------------------ the guesses

	/**
	 * The client is surely using an item right now: well inside a use the server started, nothing that stops it this
	 * tick (letting go, a new hotbar slot), the same item still in that hand. Then its keys can't hit, use or dig.
	 */
	public boolean surelyUsing() {
		ServerPlayer pl = ac.player();
		if (!pl.isUsingItem() || useStart < 0) return false;
		// The "not using" from the last use may land after the client started this one (it finished a bite and went
		// straight on to the next). It stops the client's use until our "using" for this one gets there too.
		if (staleNotUsing && (usingStamp < 0 || ac.lag.confirmed() - usingStamp <= 0)) return false;
		if (useMaybeDropped()) return false;
		long since = ac.clientTicks - useStart;
		return since >= 2 && since < useLength - 3 && !gRelease && !gSlot && ItemStack.isSameItem(pl.getItemInHand(pl.getUsedItemHand()), useStack);
	}

	/** Can the client be using an item right now? Sure only well inside a long use with nothing in the way. */
	private boolean[] useOptions(ServerPlayer pl) {
		boolean server = pl.isUsingItem();
		if (server) using(pl.getUseItem());
		if (surelyUsing()) return new boolean[] {true};
		// the client may think it's using what the server turned down (it only makes it slower)
		if (!server && ac.clientTicks <= refusedUntil && !(refusedStamp >= 0 && ac.lag.has(refusedStamp))) {
			useStack = refused;
			useLive = null;
			return new boolean[] {false, true};
		}
		// it goes on using it, slowly, until our "not using" gets there: 7 seconds later on a very bad connection
		boolean unheard = notUsingStamp >= 0 && !ac.lag.has(notUsingStamp);
		if (server || unheard || ac.clientTicks - lastUsing < 40) return useStack.isEmpty() ? new boolean[] {false} : new boolean[] {false, true};
		return new boolean[] {false};
	}

	/**
	 * Sprint for this tick: what the client said, unless vanilla would surely have stopped it (no forward key on
	 * land).
	 */
	private boolean sprintFor(SimPlayer s) {
		boolean sprint = ac.clientSprinting;
		if (sprint && ac.sprintKnown && !forward(input) && !s.isSwimming() && !s.isInWater() && warmup == 0) {
			if (!sprintFlagged) ac.flag(Check.SPRINT, AcPlayer.shootsArrows(ac.player()) ? "Arrow Damage" : "Omni Sprint", 1, "kept sprinting without moving forward");
			sprintFlagged = true;
			return false;
		}
		sprintFlagged = false;
		return sprint;
	}

	/** The last time we told the client that it's sprinting (its own sprint coming back to it). */
	private boolean sprintOnSent;
	private int sprintOnStamp;

	/**
	 * Our "you're sprinting" may have reached the client since its last tick. Swimming with its feet on the ground (or
	 * sneaking) the game keeps a sprint with no forward key (LocalPlayer.shouldStopSwimSprinting), so that turns the
	 * sprint back on after W was let go, and the client reports it as a start. On land it stops in the same tick.
	 */
	private boolean sprintCameBack(SimPlayer s) {
		return sprintOnSent && s.isInWater() && prevConfirmed - sprintOnStamp <= 0;
	}

	private void checkSprintStart(SimPlayer s) {
		if (!ac.sprintKnown || sprintCameBack(s)) return;
		String bad = null;
		if (!forward(input)) bad = "started sprinting without moving forward";
		if (bad != null && ac.flag(Check.SPRINT, AcPlayer.shootsArrows(ac.player()) ? "Arrow Damage" : "Omni Sprint", 1, bad)) sprintFlagged = true;
	}

	private boolean hasPending() {
		return events.size() > used || altCount > 0;
	}

	/** Saves an exact match, unless an equal state is saved already. Returns the new count. */
	private int keepExact(SimPlayer s, int h, int k, int count, int b, boolean atk, boolean use, SimPlayer.Fly fly, int jd) {
		if (count >= nextAlts.length) return count;
		if (nextAlts[count] == null) nextAlts[count] = new SimPlayer.State();
		SimPlayer.State st = nextAlts[count];
		s.save(st);
		// Only a state with the same packets is the same guess. With fewer packets it can look the same now and
		// still differ later (a speed update before or after the client restarts its sprint).
		for (int j = 0; j < count; j++) if (nextK[j] == k && nextAlts[j].sameAs(st)) return count;
		nextK[count] = k;
		nextH[count] = h;
		nextB[count] = b;
		nextAtk[count] = atk;
		nextUse[count] = use;
		nextFly[count] = fly;
		nextJd[count] = jd;
		nextEarly[count] = early;
		return count + 1;
	}

	/** Our oldest teleport the client hasn't accepted yet (its place among the packets). */
	private int firstTeleportSeq() {
		int min = Integer.MAX_VALUE;
		for (int v : teleportSeq.values()) min = Math.min(min, v);
		return min;
	}

	/** Keys held, like "W A Jump". */
	public static String keys(Input in) {
		StringBuilder b = new StringBuilder();
		if (in.forward()) b.append("W ");
		if (in.left()) b.append("A ");
		if (in.backward()) b.append("S ");
		if (in.right()) b.append("D ");
		if (in.jump()) b.append("Jump ");
		if (in.shift()) b.append("Sneak ");
		if (in.sprint()) b.append("Sprint ");
		return b.isEmpty() ? "none" : b.toString().trim();
	}

	private static boolean forward(Input in) {
		return in.forward() && !in.backward();
	}

	/** Extra room this tick for things the client sees a bit differently than us. */
	/** The part of the last allowance that only covers sideways movement (mobs pushing). */
	private double allowSide;

	/** Client tick blocks around the player were last unsure. */
	private long unsureAt = -10;
	/** Client tick there last was water that may be a bubble column on one side only, and whether we've been off since. */
	private long columnAt = -1000;
	private boolean columnOff;

	/** Is there a full block of water in this box? Only those turn into bubble columns and back (kelp counts as one). */
	private static boolean sourceWaterIn(net.minecraft.world.level.Level level, AABB box) {
		if (box.getXsize() * box.getYsize() * box.getZsize() > 512) return true;
		for (BlockPos p : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ))) {
			var f = level.isLoaded(p) ? level.getFluidState(p) : null;
			if (f != null && f.isSource() && f.is(net.minecraft.tags.FluidTags.WATER)) return true;
		}
		return false;
	}

	private double allowance(ServerPlayer pl, SimPlayer s, int can) {
		double allow = 0;
		allowSide = 0;
		mobClose = false;
		pushers.clear();
		pushIds.clear();
		pushFrom = s.position();
		AABB box = s.getBoundingBox();
		AABB reach = box.expandTowards(s.getDeltaMovement());
		// and where a push it may have by now can throw it
		int n0 = 0;
		blockPushUp = 0;
		for (Event e : events) {
			if (n0++ >= can) break;
			if (e.push != null) {
				reach = reach.expandTowards(e.push);
				blockPushUp += Math.max(0, e.push.y) + e.room;
			}
			allow += e.room;
		}
		AABB area = reach.inflate(1.0);
		// Blocks the client may see differently. The tick after too: a block that came late (water put down right
		// as it got teleported in) changes the speed it carries into this tick, while the spot looked the same.
		// Anti-ESP's fake stone only where the client could bump into it this tick, so a hidden pocket behind a wall
		// gives nothing
		// And 2 ticks longer than we think: with Anti-ESP on a live server the client still landed on, and jumped off,
		// blocks that counted as gone there for 1 or 2 ticks (Glide digging down, Spider)
		if (ac.world.unsureForSim(area) || ac.world.antiEspFakeIn(reach.inflate(0.8)) || ac.world.settledIn(reach.inflate(0.8), 2)) {
			unsureAt = ac.clientTicks;
			allow += 1.0;
			if (sourceWaterIn(pl.level(), reach)) {
				columnAt = ac.clientTicks;
				columnOff = true;
			}
		} else if (ac.entities.solidLeft(reach.inflate(0.3, 0.1, 0.3))) {
			// a boat it stands on or bumps into that's gone here already (reach has no room for the step its keys add)
			unsureAt = ac.clientTicks;
			allow += 0.6;
		} else if (ac.clientTicks - unsureAt <= 1) {
			allow += 1.0;
		} else if (ac.clientTicks - unsureAt == 2 && lastOffset > MATCH) {
			// That tick missed too, so the speed we took over from it may be off by what the wrong floor kept or slowed:
			// soul sand and honey leave 40%, ice nearly all. One tick later it's right again.
			allow += Math.min(0.5, 0.04 + lastMoveLength * 0.6);
		}
		// a column the client still has (or already has) pushes it up more than our copy
		if (ac.clientTicks - columnAt <= 2) blockPushUp += COLUMN_PUSH;
		double forBlocks = allow;
		if (AntiCheat.pistonNear(pl.level(), box.inflate(2.0))) allow += 1.5;
		lidOnly = false;
		if (lidNear(reach.inflate(0.1))) {
			lidOnly = allow == 0;
			allow += LID_ROOM;
		}
		for (Entity e : pl.level().getEntities(pl, area.inflate(3.0), e -> !e.isSpectator())) {
			// how far it really moved last tick (its velocity can be big while it stands still, like a mob with no AI)
			double moved = Math.min(2.0, Math.sqrt(e.distanceToSqr(e.xo, e.yo, e.zo)));
			if (e instanceof LivingEntity && !(e instanceof ArmorStand) && !(e instanceof net.minecraft.world.entity.player.Player)) mobClose = true;
			if (dev.wardenworks.anticheat.platform.V.collides(e, s)) {
				// boats, shulkers, minecarts, happy ghasts: the client sees them where they were a moment ago
				if (e.getBoundingBox().intersects(area.inflate(1.0))) allow += 0.6 + moved * 3;
			} else if ((e.isPushable() || e instanceof LivingEntity && !(e instanceof ArmorStand)) && pushBox(e, moved).intersects(box)) {
				// pushing each other: up to 0.05 per axis per entity, sideways only, away from it. On the client every
				// mob still ticking pushes, dying ones too (the server says those can't be pushed, but they still push).
				// Other players push twice: from their tick and from ours.
				int n = e instanceof net.minecraft.world.entity.player.Player ? 2 : 1;
				allow += 0.075 * n;
				allowSide += 0.075 * n;
				pushers.add(pushCenters(e, moved, n));
				pushIds.add(e.getId());
			}
		}
		// Mobs the client may still have next to it that the server already has far off (knocked away by a hit while
		// the client lags behind), and dead ones the server took away: they still push on the client.
		double sideBefore = allowSide;
		ac.entities.clientPushers(box.inflate(0.1), pushIds, m -> {
			pushers.add(m);
			allowSide += 0.075 * m[5];
		});
		allow += allowSide - sideBefore;
		// (mobs pushing only push sideways)
		blockRoom = forBlocks > 0 && allow - allowSide - forBlocks < 1e-9;
		return allow;
	}

	/**
	 * Mobs that may push the client this tick: {min x, min z, max x, max z of where its middle may be, its width,
	 * pushes a tick}. Where the client was when pushed is {@link #pushFrom} (the start of the tick: a mob ticking
	 * before the player pushes it before it moves, one ticking after pushed it at the end of the last tick).
	 */
	private final java.util.ArrayList<double[]> pushers = new java.util.ArrayList<>();
	private final it.unimi.dsi.fastutil.ints.IntOpenHashSet pushIds = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
	private Vec3 pushFrom = Vec3.ZERO;

	private double[] pushCenters(Entity e, double moved, int n) {
		double r = 0.05 + moved * 3;
		double x0 = e.getX() - r, x1 = e.getX() + r, z0 = e.getZ() - r, z1 = e.getZ() + r;
		double[] seen = ac.entities.centerRange(e.getId());
		if (seen != null) {
			x0 = Math.min(x0, seen[0] - 0.05);
			z0 = Math.min(z0, seen[1] - 0.05);
			x1 = Math.max(x1, seen[2] + 0.05);
			z1 = Math.max(z1, seen[3] + 0.05);
		}
		double w = Math.max(e.getBbWidth(), ac.entities.widest(e.getId(), e.getBbWidth()));
		return new double[] {x0, z0, x1, z1, w, n};
	}

	/** The 16 directions pushes are checked in. */
	private static final double[] DIR_X = new double[16], DIR_Z = new double[16];
	static {
		for (int k = 0; k < 16; k++) {
			DIR_X[k] = Math.cos(k * Math.PI / 8);
			DIR_Z[k] = Math.sin(k * Math.PI / 8);
		}
	}

	/**
	 * The farthest the pushes from one mob this tick can move the client along each of the 16 directions: vanilla's
	 * Entity.push, from every spot it may be at that touches the client (a fine grid over just that part, it changes
	 * smoothly). Never less than 0 (no push at all).
	 */
	private void pushReach(double[] m, double[] out) {
		java.util.Arrays.fill(out, 0);
		double pw = sim != null ? sim.getBbWidth() : 0.6;
		double touch = (pw + m[4]) / 2;
		// where its middle can be and still touch: the rest can't push
		double x0 = Math.max(m[0], pushFrom.x - touch), x1 = Math.min(m[2], pushFrom.x + touch);
		double z0 = Math.max(m[1], pushFrom.z - touch), z1 = Math.min(m[3], pushFrom.z + touch);
		if (x0 > x1 || z0 > z1) return;
		final int n = 12;
		for (int i = 0; i <= n; i++) {
			double sx = x0 + (x1 - x0) * i / n - pushFrom.x;
			for (int j = 0; j <= n; j++) {
				double sz = z0 + (z1 - z0) * j / n - pushFrom.z;
				double f = Math.max(Math.abs(sx), Math.abs(sz));
				if (f < 0.01) continue;
				f = Math.sqrt(f);
				double g = Math.min(1.0, 1.0 / f);
				double px = -sx / f * g * 0.05, pz = -sz / f * g * 0.05;
				for (int k = 0; k < 16; k++) out[k] = Math.max(out[k], px * DIR_X[k] + pz * DIR_Z[k]);
			}
		}
		// a little over, for the grid and float rounding
		for (int k = 0; k < 16; k++) out[k] = out[k] * m[5] * 1.1 + 0.002;
	}

	private final double[] reachTmp = new double[16], reachSum = new double[16];

	/**
	 * How far a sideways miss (dx, dz) goes past what the mobs around could have pushed, plus the room the other
	 * allowances give in every direction. Checked in 16 directions: a push only goes away from the mob, so speed the
	 * way you face while walking into one (GrimCollide speed) is no push.
	 */
	private double pushExcess(double dx, double dz, double other) {
		java.util.Arrays.fill(reachSum, other);
		for (double[] m : pushers) {
			pushReach(m, reachTmp);
			for (int k = 0; k < 16; k++) reachSum[k] += reachTmp[k];
		}
		double worst = 0;
		int wk = -1;
		for (int k = 0; k < 16; k++) {
			double e = dx * DIR_X[k] + dz * DIR_Z[k] - reachSum[k];
			if (e > worst) {
				worst = e;
				wk = k;
			}
		}
		if (wk >= 0) {
			StringBuilder b = new StringBuilder(String.format(Locale.ROOT, ", push miss %.4f %.4f from %.3f %.3f, dir %d, other %.4f", dx, dz, pushFrom.x, pushFrom.z, wk, other));
			for (double[] m : pushers) {
				pushReach(m, reachTmp);
				b.append(String.format(Locale.ROOT, "; x %.3f..%.3f z %.3f..%.3f w %.2f n %.0f reach %.4f", m[0], m[2], m[1], m[3], m[4], m[5], reachTmp[wk]));
			}
			pushNote = b.toString();
			pushNoteTick = ac.clientTicks;
		}
		return worst;
	}

	private String pushNote = "";
	private long pushNoteTick = -1;

	/**
	 * Where a mob could be when it pushes the client: where it is here, and every spot we sent that the client may
	 * still show it at or between (a mob knocked back slides there over a few ticks on the client).
	 */
	private AABB pushBox(Entity e, double moved) {
		AABB b = e.getBoundingBox().inflate(0.3 + moved * 3);
		AABB seen = ac.entities.possibleBox(e.getId(), e.getBbWidth(), e.getBbHeight());
		return seen == null ? b : b.minmax(seen.inflate(0.1));
	}

	/**
	 * Nothing the client could stand on within 0.6 blocks under its feet, in the world it surely has. Blocks it may
	 * see differently, pistons and solid mobs (boats, shulkers) nearby count as something.
	 */
	private boolean nothingUnder(ServerPlayer pl, Vec3 at) {
		if (ac.mightBeSpectator() || pl.isPassenger()) return false;
		double w = pl.getBbWidth() / 2 + 0.01;
		AABB feet = new AABB(at.x - w, at.y - 0.6, at.z - w, at.x + w, at.y + 0.01, at.z + w);
		if (ac.world.unsureForSim(feet.inflate(0.5)) || ac.world.antiEspFakeIn(feet.inflate(0.1)) || AntiCheat.pistonNear(pl.level(), feet.inflate(2.0)) || lidNear(feet)) return false;
		if (!pl.level().getEntities(pl, feet.inflate(2.0), e -> !e.isSpectator() && dev.wardenworks.anticheat.platform.V.collides(e, pl)).isEmpty()) return false;
		if (ac.entities.solidLeft(feet.inflate(0.1))) return false;
		// Right on top of a block that just went away: it still stood on it. A block the server broke a few ticks after
		// the client did (it finished it while falling, which is slower) came back on the client in between, and it
		// landed on that. Falling past one never stops exactly there.
		if (onJustGone(at, w)) return false;
		// through our copy, so it counts the blocks the client was sent (fake stone from Anti-ESP is solid to it)
		return sim != null ? pl.level().noCollision(sim, feet) : pl.level().noCollision(pl, feet);
	}

	/** Is this right on top of a block that changed so lately that the client may still have had it? w: half its width. */
	private boolean onJustGone(Vec3 at, double w) {
		double top = at.y * 16;
		return Math.abs(top - Math.rint(top)) < 1e-3 && ac.world.settledIn(new AABB(at.x - w, at.y - 0.1, at.z - w, at.x + w, at.y - 0.01, at.z + w));
	}

	/** The last spot it was at in a chunk its client had (or may have had). */
	private @Nullable Vec3 lastLoadedPos;
	/** Ticks {@link #noChunk} checked, and the ones where it checked the falling too (for the tests). */
	public long noChunkTicks, noChunkSinkTicks;
	/** The last move, for {@link #noChunk}: its client tick, sideways length, and what held for it. */
	private long ncTick = Long.MIN_VALUE;
	private int ncStamp = -1;
	private double ncH;
	private double ncDy;
	private boolean ncEligible, ncSettled, ncGround, ncPath;
	/** When we last sent something that changes how the client moves (a push, effect, ability...). */
	private int motionStamp = -1;

	/**
	 * A vanilla client keeps ticking in a chunk it doesn't have, but to it the world there is empty air: nothing to
	 * stand on or bump into (on 1.21.11 ClientLevel.hasChunk is always true, so it just falls with normal gravity). So
	 * when nothing it could touch this tick was ever sent, it keeps at most 91% of last tick's sideways move plus air
	 * steering, can't land, and falls exactly like in mid-air. This runs while the normal check waits for chunks, so
	 * outrunning chunk sending, or a cheat that stops taking chunks, gains nothing. True to drop the move.
	 */
	private boolean noChunk(ServerPlayer pl, Vec3 claimed, @Nullable ServerboundMovePlayerPacket p, @Nullable String follow) {
		ChunkPos here = pl.chunkPosition();
		if (!ac.world.surelyMissing(dev.wardenworks.anticheat.platform.V.x(here), dev.wardenworks.anticheat.platform.V.z(here))) lastLoadedPos = pl.position();
		Vec3 from = clientLast;
		boolean ground = p != null && p.isOnGround();
		boolean consec = from != null && ac.clientTicks - ncTick == 1;
		boolean settled = motionStamp < 0 || ac.lag.has(motionStamp);
		boolean watch = (follow == null || "chunks loading".equals(follow)) && !pl.isPassenger() && !ac.exempt() && ac.clientLoaded;
		AABB box = from == null ? null : pl.getBoundingBox().move(from.subtract(pl.position()));
		boolean eligible = watch && box != null && !pl.isFallFlying() && !pl.getAbilities().mayfly && !pl.isAutoSpinAttack() && rockets.isEmpty()
				&& !pl.hasEffect(MobEffects.LEVITATION) && !pl.hasEffect(MobEffects.DOLPHINS_GRACE)
				&& pl.level().getEntities(pl, box.inflate(5.0), e -> !e.isSpectator() && (e.isPushable() || dev.wardenworks.anticheat.platform.V.collides(e, pl))).isEmpty();
		double dx = from == null ? 0 : claimed.x - from.x, dy = from == null ? 0 : claimed.y - from.y, dz = from == null ? 0 : claimed.z - from.z;
		double h = Math.sqrt(dx * dx + dz * dz);
		double maxH = ncH * 0.91 + 0.026 + 0.002;
		// Only the chunks under its own box matter: landing needs a block under where it ended up, and bumping into
		// things only ever takes speed away. For the falling rule the way it went last tick (water at the start,
		// bubble columns, anything to land on) has to have been empty too.
		AABB end = eligible ? box.move(dx, dy, dz) : null;
		boolean landNone = eligible && ac.world.surelyMissing(end.inflate(0.05, 0, 0.05));
		boolean startNone = eligible && ac.world.surelyMissing(box.inflate(0.05, 0, 0.05));
		// how it falls when nothing is in the way (LivingEntity.travelInAir: gravity, then 2% drag)
		double g = pl.getAttributeValue(Attributes.GRAVITY);
		if (ncDy <= 0 && pl.hasEffect(MobEffects.SLOW_FALLING)) g = Math.min(g, 0.01);
		double want = (ncDy - g) * 0.98;
		boolean pathNone = eligible && ac.world.surelyMissing(box.expandTowards(dx, Math.min(dy, want) - 0.1, dz).inflate(0.05, 0, 0.05));
		// last tick was a normal tick right before this one, with nothing new sent to the client since
		boolean prevOk = consec && ncEligible && ncSettled && motionStamp == ncStamp;
		if (landNone && consec || startNone && prevOk && !ncGround) noChunkTicks++;
		String type = null, why = null;
		Check c = Check.MOVEMENT;
		if (landNone && consec && ground) {
			// standing on nothing is the lie; going faster than even a sprint on real ground names it Speed
			double fastest = 2.2 * Math.max(0.1, pl.getAttributeValue(Attributes.MOVEMENT_SPEED)) * 1.3 + 0.25;
			c = h > fastest ? Check.SPEED : Check.GROUND;
			type = h > fastest ? "Speed" : "No Fall";
			why = h > fastest ? String.format(Locale.ROOT, "walked %.3f a tick on nothing in a chunk it was never sent", h)
					: "said it was on the ground in a chunk it was never sent (there's nothing to stand on there)";
		} else if (startNone && prevOk && !ncGround && h > maxH) {
			c = Check.SPEED;
			type = "Speed";
			why = String.format(Locale.ROOT, "moved %.3f sideways in a chunk it was never sent (%.3f at most there)", h, maxH);
		} else if (pathNone && prevOk && !ncGround && ncPath) {
			noChunkSinkTicks++;
			if (Math.abs(dy - want) > 1.0E-3) {
				c = dy > want ? Check.FLY : Check.MOVEMENT;
				type = dy > want ? "Fly" : "Fast Fall";
				why = String.format(Locale.ROOT, "%s %.3f in a chunk it was never sent, where a real client just falls (%.3f)", dy >= 0 ? "went up" : "dropped",
						Math.abs(dy), want);
			}
		}
		double d = from == null ? 0 : claimed.distanceTo(from);
		if (why == null && watch && d > 10 && ac.world.surelyMissing(SectionPos.blockToSectionCoord(claimed.x), SectionPos.blockToSectionCoord(claimed.z))) {
			type = "Teleport";
			why = String.format(Locale.ROOT, "jumped %.1f blocks into a chunk it was never sent", d);
		}
		ncDy = dy;
		ncTick = ac.clientTicks;
		ncH = h;
		ncEligible = eligible;
		ncSettled = settled;
		ncStamp = motionStamp;
		ncGround = ground;
		ncPath = eligible && ac.world.surelyMissing(box.expandTowards(dx, dy, dz).inflate(0.05, 0, 0.05));
		if (why == null) return false;
		if (!ac.flag(c, type, Math.min(5, 1 + d), why) || !AntiCheat.config.setbacks) return false;
		Vec3 to = lastLoadedPos != null && from != null && lastLoadedPos.distanceTo(from) < 64 ? lastLoadedPos : from != null ? from : pl.position();
		setback(to, Vec3.ZERO, "movement");
		needsReset = true;
		ncTick = Long.MIN_VALUE;
		return true;
	}

	private void follow(ServerPlayer pl, String why) {
		followTicks++;
		if (!followNote.contains(why)) followNote += (followNote.isEmpty() ? "" : ",") + why;
		if (predicting || !why.equals(followWhy)) ac.note("movement: following (" + why + ")");
		predicting = false;
		followWhy = why;
		needsReset = true;
		advantage = 0;
		dropReceived();
	}

	/** Some chunk within 3 blocks isn't surely on the client yet (set by {@link #followReason}). */
	private boolean chunksNear;

	/**
	 * Where a move from one spot to another can feel the blocks: the box swept along it. Water and lava flow by the
	 * blocks next to them, so near those it reaches a block further.
	 */
	private AABB moveArea(ServerPlayer pl, Vec3 from, Vec3 to) {
		AABB a = pl.getBoundingBox().move(from.subtract(pl.position())).expandTowards(to.subtract(from));
		return a.inflate(pl.isInWater() || pl.isInLava() || pl.level().containsAnyLiquid(a.inflate(1.0)) ? 1.0 : 0.05);
	}

	/** The exact check has to wait then, but that's no free pass. */
	private static boolean watched(String why) {
		return why.equals("riptide") || why.equals("chunks loading") || why.equals("game mode");
	}

	/** Reasons we can't predict right now and just accept what the client says. */
	private @Nullable String followReason(ServerPlayer pl, @Nullable Vec3 target) {
		if (!AntiCheat.config.enabled || !ac.on(Check.MOVEMENT)) return "check off";
		if (ac.exempt()) return "exempt";
		if (!ac.clientLoaded) return "loading in";
		if (riding()) return "riding";
		if (pl.isDeadOrDying() || pl.isSleeping()) return "dead or asleep";
		if (!ac.gameMode.settled() || ac.mightBeSpectator()) return "game mode";
		if (ac.mightBeCreative() && !AntiCheat.config.checkCreative) return "creative";
		if (pl.isAutoSpinAttack() || ac.clientTicks < riptideUntil) return "riptide";
		// A client sees air where it hasn't got the chunk yet. Only the chunks this move touches can change how it
		// moved, so standing next to a chunk that's still coming isn't a free pass to fly. If the legit move would
		// have touched one, the check goes along after all (see tickInner).
		chunksNear = !ac.world.hasChunks(pl.getBoundingBox().inflate(3.0));
		if (chunksNear && (clientLast == null || target == null || clientLast.distanceToSqr(target) > 100
				|| !ac.world.hasChunks(moveArea(pl, clientLast, target)))) return "chunks loading";
		return null;
	}
}
