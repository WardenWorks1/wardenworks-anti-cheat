package dev.wardenworks.anticheat.cmd;

import com.mojang.authlib.properties.PropertyMap;
import com.mojang.datafixers.util.Pair;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.Replay;
import dev.wardenworks.anticheat.platform.Impl;
import dev.wardenworks.anticheat.platform.Perms;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

/**
 * /anticheat replay: plays a kept 20 seconds for one viewer. They go into spectator mode next to where it happened and
 * are put back after. The players in it only exist in the packets that viewer gets, nothing is added to the world.
 * Server thread only.
 */
public final class ReplayShow {
	/** Ticks before it starts (the chunks have to get there first) and after it ends. */
	private static final int WAIT = 40, END = 30;
	/** A viewer farther away than this gets moved along. */
	private static final double FOLLOW = 40;
	private static final Map<UUID, ReplayShow> SHOWS = new LinkedHashMap<>();
	/** Where to put someone who left in the middle, if that didn't work as they left. */
	private static final Map<UUID, Location> BACK = new HashMap<>();
	/** Far above any id the server gives out. */
	private static int nextId = 2_000_000_000;

	private static final class Part {
		final Replay.Actor actor;
		final int id = nextId++;
		final UUID uuid = UUID.randomUUID();
		boolean listed;
		@Nullable Replay.Look shown;

		Part(Replay.Actor actor) {
			this.actor = actor;
		}
	}

	private final Replay.Clip clip;
	private final World world;
	private final Location back;
	private final GameMode mode;
	private final boolean mayFly, flying;
	private final List<Part> parts = new ArrayList<>();
	private int t = -WAIT, nextBlock;

	private ReplayShow(Replay.Clip clip, World world, Player b) {
		this.clip = clip;
		this.world = world;
		this.back = b.getLocation();
		this.mode = b.getGameMode();
		this.mayFly = b.getAllowFlight();
		this.flying = b.isFlying();
		if (nextId > 2_100_000_000) nextId = 2_000_000_000;
		for (Replay.Actor a : clip.actors()) parts.add(new Part(a));
	}

	/** Starts it. Null when that worked, or what to tell them. */
	static @Nullable String play(Player b, Replay.Clip clip) {
		if (b.isDead()) return "Respawn first.";
		ServerLevel level = AntiCheat.server == null ? null : AntiCheat.server.getLevel(clip.world());
		World w = null;
		for (World x : Bukkit.getWorlds()) if (level != null && Impl.level(x) == level) w = x;
		if (w == null) return "The world that was in isn't loaded.";
		stop(b);
		SusWatch.stop(b, "");
		if (SusWatch.on(b)) return "Try again in a second.";
		ReplayShow s = new ReplayShow(clip, w, b);
		b.leaveVehicle();
		b.closeInventory();
		if (s.mode != GameMode.SPECTATOR) {
			b.setGameMode(GameMode.SPECTATOR);
			if (b.getGameMode() != GameMode.SPECTATOR) return "Couldn't put you in spectator mode, another plugin stopped it.";
		}
		if (!b.teleport(s.behind(b, clip.actors().get(0).looks()[0]))) {
			s.restoreMode(b);
			return "Couldn't teleport you there, another plugin stopped it.";
		}
		SHOWS.put(b.getUniqueId(), s);
		return null;
	}

	/** Ends the one they're watching and puts them back. False if there was none. */
	static boolean stop(Player b) {
		ReplayShow s = SHOWS.get(b.getUniqueId());
		if (s == null) return false;
		s.end(b, true, false);
		return true;
	}

	/** They're leaving: back to where they were before their data gets saved. */
	public static void quit(Player b) {
		ReplayShow s = SHOWS.get(b.getUniqueId());
		if (s == null) return;
		try {
			s.end(b, true, true);
		} catch (Throwable x) {
			AntiCheat.bug("ending a replay", x);
		}
	}

	public static void stopAll() {
		for (UUID id : new ArrayList<>(SHOWS.keySet())) {
			Player b = Bukkit.getPlayer(id);
			if (b != null) stop(b);
		}
		SHOWS.clear();
	}

	public static void tick() {
		if (!BACK.isEmpty()) {
			BACK.entrySet().removeIf(e -> {
				Player b = Bukkit.getPlayer(e.getKey());
				return b != null && b.teleport(e.getValue());
			});
		}
		if (SHOWS.isEmpty()) return;
		for (var e : new ArrayList<>(SHOWS.entrySet())) {
			Player b = Bukkit.getPlayer(e.getKey());
			if (b == null) {
				SHOWS.remove(e.getKey());
				continue;
			}
			try {
				e.getValue().step(b);
			} catch (Throwable x) {
				AntiCheat.bug("playing a replay", x);
				e.getValue().end(b, true, false);
			}
		}
	}

	private void step(Player b) {
		// went somewhere else or changed game mode on their own
		if (b.getGameMode() != GameMode.SPECTATOR || !b.getWorld().equals(world)) {
			end(b, false, false);
			return;
		}
		ServerPlayer v = Perms.handle(b);
		int n = clip.ticks();
		if (t < 0) {
			if (t == -WAIT) bar(v, "starting");
			// the blocks as they were, the oldest last so that one stays
			if (t == -5) for (int i = clip.blocks().size() - 1; i >= 0; i--) block(b, clip.blocks().get(i), true);
			t++;
			return;
		}
		if (t >= n) {
			if (t == n) bar(v, "end");
			if (t++ >= n + END) end(b, true, false);
			return;
		}
		while (nextBlock < clip.blocks().size() && clip.blocks().get(nextBlock).tick() <= t) block(b, clip.blocks().get(nextBlock++), false);
		for (Part p : parts) show(v, p, p.actor.looks()[t]);
		Replay.Look main = parts.get(0).shown;
		if (main != null && main.at().distanceToSqr(v.position()) > FOLLOW * FOLLOW) b.teleport(behind(b, main));
		if (t % 2 == 0) bar(v, String.format(Locale.ROOT, "-%.1fs", (n - t) / 20.0));
		t++;
	}

	private void block(Player b, Replay.Change c, boolean before) {
		b.sendBlockChange(new Location(world, c.x(), c.y(), c.z()), before ? c.before() : c.after());
	}

	/** The time left and what they got flagged for in the last 2 seconds. */
	private void bar(ServerPlayer v, String time) {
		MutableComponent msg = Component.literal(clip.name() + "  ").withStyle(ChatFormatting.WHITE).append(Component.literal(time).withStyle(ChatFormatting.AQUA));
		Map<String, Integer> flags = new LinkedHashMap<>();
		for (Replay.Note f : clip.flags()) if (f.tick() <= t && f.tick() > t - 40) flags.merge(f.what(), 1, Integer::sum);
		for (var f : flags.entrySet()) {
			msg.append(Component.literal("  " + f.getKey() + (f.getValue() > 1 ? " x" + f.getValue() : "")).withStyle(ChatFormatting.RED));
		}
		v.sendSystemMessage(msg, true);
	}

	private Location behind(Player b, Replay.Look l) {
		return behind(world, Perms.handle(b), l.at(), l.yaw());
	}

	/** A few blocks behind and above someone standing there, or closer when there's a wall. */
	static Location behind(World world, ServerPlayer v, Vec3 feet, float facing) {
		double yaw = Math.toRadians(facing);
		Vec3 eye = feet.add(0, 1.6, 0), at = eye.add(Math.sin(yaw) * 4, 1.5, -Math.cos(yaw) * 4);
		BlockHitResult hit = Impl.level(world).clip(new ClipContext(eye, at, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, v));
		if (hit.getType() != HitResult.Type.MISS) at = eye.add(hit.getLocation().subtract(eye).scale(0.85));
		return new Location(world, at.x, at.y - 1.62, at.z, Mth.wrapDegrees(facing), 15);
	}

	private void show(ServerPlayer v, Part p, @Nullable Replay.Look l) {
		Replay.Look was = p.shown;
		// a dead one that's back needs a new body, the old one stays lying there
		if (was != null && (l == null || was.dead() && !l.dead())) {
			v.connection.send(new ClientboundRemoveEntitiesPacket(p.id));
			p.shown = was = null;
		}
		if (l == null) return;
		if (was == null) {
			if (!p.listed) v.connection.send(info(v.level().registryAccess(), p.uuid, p.actor.name(), p.actor.skin()));
			p.listed = true;
			v.connection.send(new ClientboundAddEntityPacket(p.id, p.uuid, l.at().x, l.at().y, l.at().z, l.pitch(), Mth.wrapDegrees(l.yaw()), EntityType.PLAYER, 0,
					Vec3.ZERO, Mth.wrapDegrees(l.yaw())));
		} else if (!l.at().equals(was.at()) || l.yaw() != was.yaw() || l.pitch() != was.pitch() || l.ground() != was.ground()) {
			v.connection.send(new ClientboundEntityPositionSyncPacket(p.id, new PositionMoveRotation(l.at(), Vec3.ZERO, Mth.wrapDegrees(l.yaw()), l.pitch()), l.ground()));
		}
		if (was == null || l.yaw() != was.yaw()) v.connection.send(head(p.id, l.yaw()));
		if (was == null || l.data() != was.data()) {
			List<SynchedEntityData.DataValue<?>> d = data(was == null ? List.of() : was.data(), l.data());
			if (!d.isEmpty()) v.connection.send(new ClientboundSetEntityDataPacket(p.id, d));
		}
		if (was == null || l.gear() != was.gear()) {
			List<Pair<EquipmentSlot, ItemStack>> gear = new ArrayList<>();
			for (int i = 0; i < Replay.SLOTS.length; i++) gear.add(Pair.of(Replay.SLOTS[i], l.gear()[i]));
			v.connection.send(new ClientboundSetEquipmentPacket(p.id, gear));
		}
		if (l.swing() != 0) v.connection.send(swing(p.id, l.swing() == 2));
		if (l.hurt()) v.connection.send(new ClientboundHurtAnimationPacket(p.id, 0));
		p.shown = l;
	}

	private void end(Player b, boolean putBack, boolean leaving) {
		SHOWS.remove(b.getUniqueId());
		ServerPlayer v = Perms.handle(b);
		int[] ids = new int[parts.size()];
		List<UUID> listed = new ArrayList<>();
		for (int i = 0; i < ids.length; i++) {
			ids[i] = parts.get(i).id;
			if (parts.get(i).listed) listed.add(parts.get(i).uuid);
		}
		if (!leaving) {
			v.connection.send(new ClientboundRemoveEntitiesPacket(ids));
			if (!listed.isEmpty()) v.connection.send(new ClientboundPlayerInfoRemovePacket(listed));
			realBlocks(b, v);
		}
		if (putBack && !b.teleport(back)) {
			// a leaving player can't always be teleported anymore: move them by hand, their data gets saved after this
			if (leaving && back.getWorld() != null && back.getWorld().equals(b.getWorld())) v.snapTo(back.getX(), back.getY(), back.getZ(), back.getYaw(), back.getPitch());
			else BACK.put(b.getUniqueId(), back);
		}
		restoreMode(b);
	}

	private void restoreMode(Player b) {
		if (mode == GameMode.SPECTATOR || b.getGameMode() != GameMode.SPECTATOR) return;
		b.setFallDistance(0);
		b.setGameMode(mode);
		if (mayFly) b.setAllowFlight(true);
		if (mayFly && flying) b.setFlying(true);
	}

	/** Shows them the real blocks again wherever the replay changed one. */
	private void realBlocks(Player b, ServerPlayer v) {
		if (t < -5 || !b.getWorld().equals(world)) return;
		Set<BlockPos> done = new HashSet<>();
		for (Replay.Change c : clip.blocks()) {
			BlockPos pos = new BlockPos(c.x(), c.y(), c.z());
			if (!done.add(pos) || !world.isChunkLoaded(c.x() >> 4, c.z() >> 4)) continue;
			b.sendBlockChange(new Location(world, c.x(), c.y(), c.z()), world.getBlockAt(c.x(), c.y(), c.z()).getBlockData());
			// the text on a sign and the like
			var be = Impl.level(world).getBlockEntity(pos);
			Packet<?> more = be == null ? null : be.getUpdatePacket();
			if (more != null) v.connection.send(more);
		}
	}

	// ------------------------------------------------------------ packets for players that don't exist

	/** Name and skin, without putting them in the tab list. Written by hand: the game only makes it from a real player. */
	static Packet<?> info(RegistryAccess registries, UUID id, String name, PropertyMap skin) {
		RegistryFriendlyByteBuf b = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
		b.writeEnumSet(EnumSet.of(ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER), ClientboundPlayerInfoUpdatePacket.Action.class);
		b.writeVarInt(1);
		b.writeUUID(id);
		b.writeUtf(name.length() > 16 ? name.substring(0, 16) : name, 16);
		ByteBufCodecs.GAME_PROFILE_PROPERTIES.encode(b, skin);
		return ClientboundPlayerInfoUpdatePacket.STREAM_CODEC.decode(b);
	}

	static Packet<?> head(int id, float yaw) {
		FriendlyByteBuf b = new FriendlyByteBuf(Unpooled.buffer());
		b.writeVarInt(id);
		b.writeByte((byte) Mth.floor(Mth.wrapDegrees(yaw) * 256.0F / 360.0F));
		return ClientboundRotateHeadPacket.STREAM_CODEC.decode(b);
	}

	static Packet<?> swing(int id, boolean offHand) {
		FriendlyByteBuf b = new FriendlyByteBuf(Unpooled.buffer());
		b.writeVarInt(id);
		b.writeByte(offHand ? ClientboundAnimatePacket.SWING_OFF_HAND : ClientboundAnimatePacket.SWING_MAIN_HAND);
		return ClientboundAnimatePacket.STREAM_CODEC.decode(b);
	}

	/** What to send so someone who looked like was looks like now. Only values that aren't the default are kept, so ones that are gone go back to it. */
	static List<SynchedEntityData.DataValue<?>> data(List<SynchedEntityData.DataValue<?>> was, List<SynchedEntityData.DataValue<?>> now) {
		List<SynchedEntityData.DataValue<?>> out = new ArrayList<>(now);
		for (SynchedEntityData.DataValue<?> o : was) {
			boolean still = false;
			for (SynchedEntityData.DataValue<?> n : now) still |= n.id() == o.id();
			SynchedEntityData.DataValue<?> r = still ? null : reset(o);
			if (r != null) out.add(r);
		}
		return out;
	}

	@SuppressWarnings("unchecked")
	private static <T> SynchedEntityData.@Nullable DataValue<T> reset(SynchedEntityData.DataValue<T> o) {
		Object v = o.value(), z;
		if (v instanceof Byte) z = (byte) 0;
		else if (v instanceof Boolean) z = false;
		else if (v instanceof Pose) z = Pose.STANDING;
		else if (v instanceof Optional) z = Optional.empty();
		else if (v instanceof List) z = List.of();
		else return null;
		return new SynchedEntityData.DataValue<>(o.id(), o.serializer(), (T) z);
	}
}
