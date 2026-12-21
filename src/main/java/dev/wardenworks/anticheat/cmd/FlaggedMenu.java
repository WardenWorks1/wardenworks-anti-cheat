package dev.wardenworks.anticheat.cmd;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.FlagHistory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.ResolvableProfile;
//#if MC >= 1.21.5
import net.minecraft.world.item.component.TooltipDisplay;
//#endif
import org.jetbrains.annotations.Nullable;

/**
 * /anticheat flagged: a chest with a head for everyone who got flagged, newest first. The bottom row has the
 * filters. Nothing in it can be taken; vanilla puts the client's view back after every click.
 */
public final class FlaggedMenu extends ChestMenu {
	private static final int ROWS = 6, HEADS = 45;
	private static final Set<FlaggedMenu> OPEN = new HashSet<>();

	enum Time {
		TEN_MINUTES("last 10 minutes", 10 * 60_000L),
		HOUR("last hour", 60 * 60_000L),
		DAY("last 24 hours", 24 * 60 * 60_000L),
		WEEK("last 7 days", 7 * 24 * 60 * 60_000L);

		final String label;
		final long ms;

		Time(String label, long ms) {
			this.label = label;
			this.ms = ms;
		}
	}

	enum Kind {
		ALL("all checks", Set.of()),
		MOVEMENT("movement", Set.of("Movement", "Fly", "Speed", "Velocity", "Ground", "Timer", "Sprint", "Vehicle")),
		COMBAT("combat", Set.of("Reach", "Aim", "Wall", "Multi", "Swing", "Ghost", "Busy")),
		BLOCKS("blocks", Set.of("Place", "Break", "Nuker")),
		PACKETS("packets and inventory", Set.of("Order", "BadPackets", "Pong", "Flood", "Inventory", "InvMove"));

		final String label;
		final Set<String> checks;

		Kind(String label, Set<String> checks) {
			this.label = label;
			this.checks = checks;
		}

		boolean has(String check) {
			return this == ALL || checks.contains(check);
		}
	}

	enum Sort {
		NEWEST("newest first"),
		MOST("most flags"),
		NAME("name");

		final String label;

		Sort(String label) {
			this.label = label;
		}
	}

	private record Row(FlagHistory.Entry e, FlagHistory.Event last, Map<String, Integer> counts, int total, @Nullable ServerPlayer online) {
	}

	private final ServerPlayer viewer;
	private final SimpleContainer box;
	private Time time = Time.HOUR;
	private Kind kind = Kind.ALL;
	private Sort sort = Sort.NEWEST;
	private boolean onlineOnly;
	private int page, pages = 1;
	/** Who is in each head slot right now. */
	private final UUID[] shown = new UUID[HEADS];

	public static void open(ServerPlayer p) {
		p.openMenu(new SimpleMenuProvider((id, inv, pl) -> new FlaggedMenu(id, inv, p, new SimpleContainer(ROWS * 9)),
				Component.literal("Flagged players")));
	}

	private FlaggedMenu(int id, Inventory inv, ServerPlayer viewer, SimpleContainer box) {
		super(MenuType.GENERIC_9x6, id, inv, box, ROWS);
		this.viewer = viewer;
		this.box = box;
		render();
		OPEN.add(this);
	}

	/** Once a second: the "12s ago" parts and new flags show up while it's open. */
	public static void tick() {
		if (OPEN.isEmpty() || AntiCheat.serverTicks % 20 != 0) return;
		for (FlaggedMenu m : new ArrayList<>(OPEN)) {
			if (m.viewer.containerMenu != m || m.viewer.hasDisconnected()) OPEN.remove(m);
			else m.render();
		}
	}

	@Override
	public boolean stillValid(Player player) {
		return true;
	}

	@Override
	public ItemStack quickMoveStack(Player player, int slot) {
		return ItemStack.EMPTY;
	}

	@Override
	public void removed(Player player) {
		super.removed(player);
		OPEN.remove(this);
	}

	/**
	 * Vanilla drops every menu click from a spectator before the menu sees it, so shift-click teleport did nothing
	 * in spectator mode. We take clicks in this menu ourselves then. True if it was one (drop the packet).
	 */
	public static boolean spectatorClick(ServerPlayer pl, net.minecraft.network.protocol.game.ServerboundContainerClickPacket p) {
		if (!pl.isSpectator() || !(pl.containerMenu instanceof FlaggedMenu m) || m.containerId != p.containerId()) return false;
		m.clicked(p.slotNum(), p.buttonNum(), p.clickType(), pl);
		// the client moved the item in its view: put it back
		if (pl.containerMenu == m) m.sendAllDataToRemote();
		return true;
	}

	@Override
	public void clicked(int slot, int button, ClickType type, Player player) {
		// never call super: nothing moves, the client gets the real view back
		if (slot < 0 || slot >= ROWS * 9 || type != ClickType.PICKUP && type != ClickType.QUICK_MOVE) return;
		boolean back = button == 1;
		switch (slot) {
			case 45 -> page = Math.max(0, page - 1);
			case 53 -> page = Math.min(pages - 1, page + 1);
			case 47 -> time = cycle(Time.values(), time, back);
			case 48 -> kind = cycle(Kind.values(), kind, back);
			case 50 -> onlineOnly = !onlineOnly;
			case 51 -> sort = cycle(Sort.values(), sort, back);
			default -> {
				if (slot < HEADS && shown[slot] != null) clickHead(shown[slot], button, type);
				return;
			}
		}
		if (slot != 45 && slot != 53) page = 0;
		render();
	}

	private static <T> T cycle(T[] all, T now, boolean back) {
		int i = 0;
		while (all[i] != now) i++;
		return all[(i + (back ? all.length - 1 : 1)) % all.length];
	}

	private void clickHead(UUID id, int button, ClickType type) {
		FlagHistory.Entry e = FlagHistory.get(id);
		if (e == null) return;
		MinecraftServer s = viewer.level().getServer();
		ServerPlayer target = s.getPlayerList().getPlayer(id);
		viewer.closeContainer();
		if (type == ClickType.QUICK_MOVE) {
			if (target == null) viewer.sendSystemMessage(prefix().append(gray(e.name + " isn't online.")));
			else teleport(viewer, target);
		} else if (button == 1) {
			if (target == null) viewer.sendSystemMessage(prefix().append(gray(e.name + " isn't online.")));
			else s.getCommands().performPrefixedCommand(viewer.createCommandSourceStack(), "anticheat info " + target.getScoreboardName());
		} else {
			recent(e);
		}
	}

	/**
	 * Straight through Bukkit, not /tp: another plugin may own /tp (Essentials won't take @s), and staff with only
	 * the alerts permission couldn't use it.
	 */
	private static void teleport(ServerPlayer viewer, ServerPlayer target) {
		org.bukkit.entity.Player me = org.bukkit.Bukkit.getPlayer(viewer.getUUID()), them = org.bukkit.Bukkit.getPlayer(target.getUUID());
		if (me != null && them != null) me.teleport(them, org.bukkit.event.player.PlayerTeleportEvent.TeleportCause.COMMAND);
	}

	/** The last few flags in chat. */
	private void recent(FlagHistory.Entry e) {
		MutableComponent msg = prefix().append(Component.literal(e.name).withStyle(ChatFormatting.WHITE)).append(gray(", last flags:"));
		long now = System.currentTimeMillis();
		int n = 0;
		for (int i = e.events.size() - 1; i >= 0 && n < 10; i--) {
			FlagHistory.Event ev = e.events.get(i);
			if (!kind.has(ev.c)) continue;
			n++;
			msg.append(Component.literal("\n" + ago(now - ev.t) + "  ").withStyle(ChatFormatting.DARK_GRAY))
					.append(Component.literal(ev.kind()).withStyle(ChatFormatting.RED))
					.append(Component.literal(ev.kind().equals(ev.c) ? "" : " (" + ev.c + ")").withStyle(ChatFormatting.DARK_GRAY))
					.append(Component.literal(" " + ev.d).withStyle(ChatFormatting.GRAY));
		}
		if (n == 0) msg.append(gray(" none for " + kind.label));
		viewer.sendSystemMessage(msg);
	}

	// ------------------------------------------------------------ drawing

	private void render() {
		long now = System.currentTimeMillis();
		long since = now - time.ms;
		Predicate<String> filter = kind::has;
		MinecraftServer s = viewer.level().getServer();
		List<Row> rows = new ArrayList<>();
		int onlineCount = 0;
		for (FlagHistory.Entry e : FlagHistory.entries()) {
			Map<String, Integer> counts = e.counts(since, filter);
			if (counts.isEmpty()) continue;
			ServerPlayer online = s.getPlayerList().getPlayer(e.id());
			if (onlineOnly && online == null) continue;
			if (online != null) onlineCount++;
			int total = counts.values().stream().mapToInt(Integer::intValue).sum();
			rows.add(new Row(e, e.last(filter), counts, total, online));
		}
		switch (sort) {
			case NEWEST -> rows.sort(Comparator.comparingLong((Row r) -> r.last.t).reversed());
			case MOST -> rows.sort(Comparator.comparingInt((Row r) -> r.total).reversed().thenComparing(r -> -r.last.t));
			case NAME -> rows.sort(Comparator.comparing((Row r) -> r.e.name.toLowerCase(Locale.ROOT)));
		}
		pages = Math.max(1, (rows.size() + HEADS - 1) / HEADS);
		page = Math.min(page, pages - 1);

		for (int i = 0; i < HEADS; i++) {
			int at = page * HEADS + i;
			if (at < rows.size()) {
				Row r = rows.get(at);
				shown[i] = r.e.id();
				box.setItem(i, head(r, now));
			} else {
				shown[i] = null;
				box.setItem(i, ItemStack.EMPTY);
			}
		}
		if (rows.isEmpty()) {
			box.setItem(22, item(Items.LIME_DYE, Component.literal("Nobody got flagged").withStyle(plain(ChatFormatting.GREEN)),
					List.of(gray("for " + kind.label + " in the " + time.label + (onlineOnly ? ", online" : "") + "."))));
		}

		for (int i = HEADS; i < ROWS * 9; i++) box.setItem(i, filler());
		if (page > 0) box.setItem(45, item(Items.ARROW, title("Previous page"), List.of(gray("Page " + page + " of " + pages))));
		if (page < pages - 1) box.setItem(53, item(Items.ARROW, title("Next page"), List.of(gray("Page " + (page + 2) + " of " + pages))));
		box.setItem(47, choice(Items.CLOCK, "Time", Time.values(), time, t -> t.label));
		box.setItem(48, choice(Items.COMPASS, "Checks", Kind.values(), kind, k -> k.label));
		box.setItem(49, item(Items.BOOK, title(rows.size() == 1 ? "1 player" : rows.size() + " players"),
				List.of(gray(onlineCount + " online, " + time.label), gray(kind == Kind.ALL ? "all checks" : kind.label + " checks only"))));
		box.setItem(50, item(onlineOnly ? Items.LIME_DYE : Items.GRAY_DYE, title("Online only: " + (onlineOnly ? "on" : "off")),
				List.of(gray("Click to turn " + (onlineOnly ? "off" : "on")))));
		box.setItem(51, choice(Items.HOPPER, "Sort", Sort.values(), sort, o -> o.label));
	}

	private ItemStack head(Row r, long now) {
		ItemStack head = new ItemStack(Items.PLAYER_HEAD);
		//#if MC >= 1.21.9
		head.set(DataComponents.PROFILE, r.online != null ? ResolvableProfile.createResolved(r.online.getGameProfile()) : ResolvableProfile.createUnresolved(r.e.id()));
		//#else
		head.set(DataComponents.PROFILE, r.online != null ? new ResolvableProfile(r.online.getGameProfile())
				: new ResolvableProfile(java.util.Optional.empty(), java.util.Optional.of(r.e.id()), new com.mojang.authlib.properties.PropertyMap()));
		//#endif
		long ago = now - r.last.t;
		ChatFormatting nameColor = r.online == null ? ChatFormatting.GRAY : ago < 60_000 ? ChatFormatting.RED : ago < 600_000 ? ChatFormatting.GOLD : ChatFormatting.WHITE;
		head.set(DataComponents.CUSTOM_NAME, Component.literal(r.e.name).withStyle(plain(nameColor)));

		List<Component> lore = new ArrayList<>();
		lore.add(gray("Last flag: ").append(Component.literal(r.last.kind()).withStyle(plain(ChatFormatting.RED)))
				.append(gray((r.last.kind().equals(r.last.c) ? "" : " (" + r.last.c + ")") + ", " + ago(ago))));
		for (String line : wrap(r.last.d, 38)) lore.add(Component.literal(line).withStyle(plain(ChatFormatting.DARK_GRAY)));
		lore.add(Component.empty());
		lore.add(gray("Flags: ").append(Component.literal(String.valueOf(r.total)).withStyle(ChatFormatting.WHITE)).append(gray(" in the " + time.label)));
		StringBuilder top = new StringBuilder();
		int n = 0;
		for (Map.Entry<String, Integer> c : r.counts.entrySet()) {
			if (n++ == 4) {
				top.append(", ...");
				break;
			}
			top.append(top.isEmpty() ? "" : ", ").append(c.getKey()).append(' ').append(c.getValue());
		}
		lore.add(Component.literal(top.toString()).withStyle(plain(ChatFormatting.DARK_AQUA)));
		if (r.online != null) {
			AcPlayer ac = AntiCheat.of(r.online);
			lore.add(Component.literal("Online" + (ac != null ? ", " + ac.lag.pingMs() + " ms" : "")).withStyle(plain(ChatFormatting.GREEN)));
		} else {
			lore.add(Component.literal("Offline").withStyle(plain(ChatFormatting.DARK_GRAY)));
		}
		lore.add(Component.empty());
		lore.add(Component.literal("Click: recent flags").withStyle(plain(ChatFormatting.DARK_GRAY)));
		if (r.online != null) {
			lore.add(Component.literal("Right-click: live info").withStyle(plain(ChatFormatting.DARK_GRAY)));
			lore.add(Component.literal("Shift-click: teleport").withStyle(plain(ChatFormatting.DARK_GRAY)));
		}
		head.set(DataComponents.LORE, new ItemLore(lore));
		return head;
	}

	private static <T> ItemStack choice(Item icon, String name, T[] all, T now, java.util.function.Function<T, String> label) {
		List<Component> lore = new ArrayList<>();
		for (T t : all) {
			boolean on = t == now;
			lore.add(Component.literal((on ? "> " : "  ") + label.apply(t)).withStyle(plain(on ? ChatFormatting.WHITE : ChatFormatting.DARK_GRAY)));
		}
		lore.add(Component.empty());
		lore.add(gray("Click for next, right-click to go back"));
		return item(icon, title(name + ": " + label.apply(now)), lore);
	}

	private static ItemStack item(Item icon, Component name, List<Component> lore) {
		ItemStack st = new ItemStack(icon);
		st.set(DataComponents.CUSTOM_NAME, name);
		st.set(DataComponents.LORE, new ItemLore(lore));
		return st;
	}

	private static ItemStack filler() {
		ItemStack st = new ItemStack(Items.GRAY_STAINED_GLASS_PANE);
		//#if MC >= 1.21.5
		st.set(DataComponents.TOOLTIP_DISPLAY, new TooltipDisplay(true, new java.util.LinkedHashSet<>()));
		//#else
		st.set(DataComponents.HIDE_TOOLTIP, net.minecraft.util.Unit.INSTANCE);
		//#endif
		return st;
	}

	private static Style plain(ChatFormatting color) {
		return Style.EMPTY.withItalic(false).withColor(color);
	}

	private static MutableComponent title(String s) {
		return Component.literal(s).withStyle(plain(ChatFormatting.AQUA));
	}

	private static MutableComponent gray(String s) {
		return Component.literal(s).withStyle(plain(ChatFormatting.GRAY));
	}

	private static MutableComponent prefix() {
		return Component.literal("[Anti-Cheat] ").withStyle(ChatFormatting.AQUA);
	}

	static String ago(long ms) {
		long s = Math.max(0, ms / 1000);
		if (s < 60) return s + "s ago";
		if (s < 3600) return s / 60 + "m ago";
		if (s < 86400) return s / 3600 + "h ago";
		return s / 86400 + "d ago";
	}

	/** Splits on spaces so long details don't run off the screen. At most two lines. */
	static List<String> wrap(String text, int width) {
		List<String> out = new ArrayList<>(2);
		String rest = text;
		while (!rest.isEmpty() && out.size() < 2) {
			if (rest.length() <= width) {
				out.add(rest);
				break;
			}
			int cut = rest.lastIndexOf(' ', width);
			if (cut <= 0) cut = width;
			String line = rest.substring(0, cut);
			rest = rest.substring(cut).trim();
			if (out.size() == 1 && !rest.isEmpty()) line = line + "...";
			out.add(line);
		}
		return out;
	}
}
