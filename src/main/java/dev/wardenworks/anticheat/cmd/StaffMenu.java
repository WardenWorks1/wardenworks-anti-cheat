package dev.wardenworks.anticheat.cmd;

import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.FlagHistory;
import dev.wardenworks.anticheat.core.Says;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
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

/**
 * A big chest staff click around in (/sus and /anticheat flagged). Nothing in it can be taken; vanilla puts the
 * client's view back after every click. It gets drawn again once a second while it's open.
 */
public abstract class StaffMenu extends ChestMenu {
	static final int ROWS = 6, SLOTS = ROWS * 9;
	private static final Set<StaffMenu> OPEN = new HashSet<>();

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
		ALL("everything", Set.of()),
		MOVEMENT("movement", Set.of("Movement", "Fly", "Speed", "Velocity", "Ground", "Timer", "Sprint", "Vehicle")),
		COMBAT("combat", Set.of("Reach", "Aim", "Wall", "Multi", "Swing", "Ghost", "Busy")),
		BOTS("Baritone and other bots", Set.of("Bot")),
		BLOCKS("blocks", Set.of("Place", "Break", "Nuker")),
		PACKETS("packets and inventory", Set.of("Order", "BadPackets", "Pong", "Flood", "Inventory"));

		/** What the bots are called. A printer can get caught by the block checks too, it still belongs with them. */
		private static final Set<String> BOT_NAMES = Set.of("Baritone", "Auto Build", "Area Miner", "Dig Out", "Auto Mine");

		final String label;
		private final Set<String> checks;

		Kind(String label, Set<String> checks) {
			this.label = label;
			this.checks = checks;
		}

		boolean has(FlagHistory.Event e) {
			return this == ALL || checks.contains(e.c) || this == BOTS && BOT_NAMES.contains(e.says.name());
		}

		/** The one this flag belongs to. */
		static Kind of(FlagHistory.Event e) {
			for (Kind k : List.of(BOTS, MOVEMENT, COMBAT, BLOCKS)) if (k.has(e)) return k;
			return PACKETS;
		}
	}

	protected final ServerPlayer viewer;
	protected final SimpleContainer box;

	protected StaffMenu(int id, Inventory inv, ServerPlayer viewer, SimpleContainer box) {
		super(MenuType.GENERIC_9x6, id, inv, box, ROWS);
		this.viewer = viewer;
		this.box = box;
		OPEN.add(this);
	}

	/** Puts the items in. */
	protected abstract void render();

	protected abstract void click(int slot, boolean right, boolean shift);

	/** Once a second: the "12s ago" parts and new flags show up while it's open. */
	public static void tick() {
		if (OPEN.isEmpty() || AntiCheat.serverTicks % 20 != 0) return;
		for (StaffMenu m : new ArrayList<>(OPEN)) {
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
	 * Vanilla drops every menu click from a spectator before the menu sees it, so nothing in here worked in spectator
	 * mode. We take clicks in these menus ourselves then. True if it was one (drop the packet).
	 */
	public static boolean spectatorClick(ServerPlayer pl, net.minecraft.network.protocol.game.ServerboundContainerClickPacket p) {
		if (!pl.isSpectator() || !(pl.containerMenu instanceof StaffMenu m) || m.containerId != p.containerId()) return false;
		m.clicked(p.slotNum(), p.buttonNum(), p.clickType(), pl);
		// the client moved the item in its view: put it back
		if (pl.containerMenu == m) m.sendAllDataToRemote();
		return true;
	}

	@Override
	public final void clicked(int slot, int button, ClickType type, Player player) {
		// never call super: nothing moves, the client gets the real view back
		if (slot < 0 || slot >= SLOTS || type != ClickType.PICKUP && type != ClickType.QUICK_MOVE) return;
		click(slot, button == 1, type == ClickType.QUICK_MOVE);
	}

	static <T> T cycle(T[] all, T now, boolean back) {
		int i = 0;
		while (all[i] != now) i++;
		return all[(i + (back ? all.length - 1 : 1)) % all.length];
	}

	// ------------------------------------------------------------ items

	static ItemStack head(ServerPlayer of) {
		ItemStack head = new ItemStack(Items.PLAYER_HEAD);
		//#if MC >= 1.21.9
		head.set(DataComponents.PROFILE, ResolvableProfile.createResolved(of.getGameProfile()));
		//#else
		head.set(DataComponents.PROFILE, new ResolvableProfile(of.getGameProfile()));
		//#endif
		return head;
	}

	static <T> ItemStack choice(Item icon, String name, T[] all, T now, Function<T, String> label) {
		List<Component> lore = new ArrayList<>();
		for (T t : all) {
			boolean on = t == now;
			lore.add(text((on ? "> " : "  ") + label.apply(t), on ? ChatFormatting.WHITE : ChatFormatting.GRAY));
		}
		lore.add(Component.empty());
		lore.add(hint("Click", "next one"));
		lore.add(hint("Right-click", "go back"));
		return item(icon, title(name + ": " + label.apply(now)), lore);
	}

	/** What a click on it does. */
	static Component hint(String click, String does) {
		return text(click, ChatFormatting.AQUA).append(gray(": " + does));
	}

	static ItemStack item(Item icon, Component name, List<Component> lore) {
		return item(new ItemStack(icon), name, lore);
	}

	static ItemStack item(ItemStack st, Component name, List<Component> lore) {
		// (or a sword says how much damage it does)
		st.remove(DataComponents.ATTRIBUTE_MODIFIERS);
		st.set(DataComponents.CUSTOM_NAME, name);
		st.set(DataComponents.LORE, new ItemLore(lore));
		return st;
	}

	static ItemStack filler() {
		return filler(Items.GRAY_STAINED_GLASS_PANE);
	}

	/** A pane with nothing to read on it. */
	static ItemStack filler(Item pane) {
		ItemStack st = new ItemStack(pane);
		//#if MC >= 1.21.5
		st.set(DataComponents.TOOLTIP_DISPLAY, new TooltipDisplay(true, new java.util.LinkedHashSet<>()));
		//#else
		st.set(DataComponents.HIDE_TOOLTIP, net.minecraft.util.Unit.INSTANCE);
		//#endif
		return st;
	}

	static Style plain(ChatFormatting color) {
		return Style.EMPTY.withItalic(false).withColor(color);
	}

	static MutableComponent text(String s, ChatFormatting color) {
		return Component.literal(s).withStyle(plain(color));
	}

	static MutableComponent title(String s) {
		return text(s, ChatFormatting.AQUA);
	}

	static MutableComponent gray(String s) {
		return text(s, ChatFormatting.GRAY);
	}

	static MutableComponent prefix() {
		return Component.literal("[Anti-Cheat] ").withStyle(ChatFormatting.AQUA);
	}

	static String ago(long ms) {
		return span(ms) + " ago";
	}

	/** "12s", "5m", "3h", "2d". */
	static String span(long ms) {
		long s = Math.max(0, ms / 1000);
		if (s < 60) return s + "s";
		if (s < 3600) return s / 60 + "m";
		if (s < 86400) return s / 3600 + "h";
		return s / 86400 + "d";
	}

	/** Splits on spaces so long lines don't run off the screen. */
	static List<String> wrap(String text, int width, int max) {
		List<String> out = new ArrayList<>(max);
		String rest = text;
		while (!rest.isEmpty() && out.size() < max) {
			if (rest.length() <= width) {
				out.add(rest);
				break;
			}
			int cut = rest.lastIndexOf(' ', width);
			if (cut <= 0) cut = width;
			String line = rest.substring(0, cut);
			rest = rest.substring(cut).trim();
			if (out.size() == max - 1 && !rest.isEmpty()) line = line + "...";
			out.add(line);
		}
		return out;
	}

	static void wrap(List<Component> lore, String text, int max, ChatFormatting color) {
		for (String line : wrap(text, 40, max)) lore.add(text(line, color));
	}

	/** Red when it's pretty sure, gray when it has no idea. */
	static ChatFormatting color(Says s) {
		return switch (s.sure()) {
			case Says.SURE -> ChatFormatting.RED;
			case Says.MIGHT -> ChatFormatting.GOLD;
			case Says.MAYBE -> ChatFormatting.YELLOW;
			default -> ChatFormatting.GRAY;
		};
	}

	/** What Smart makes of it: what it looks like, what they did, why that isn't normal and what speaks against it. */
	static void says(List<Component> lore, Says s) {
		if (!AntiCheat.config.smart || s.empty()) return;
		wrap(lore, s.head(), 2, color(s));
		wrap(lore, s.did(), 5, ChatFormatting.WHITE);
		wrap(lore, s.why(), 5, ChatFormatting.GRAY);
		wrap(lore, s.but(), 4, ChatFormatting.DARK_AQUA);
	}

	/** "Hover 12, Speed 6, ..." */
	static String top(Map<String, Integer> counts, int max) {
		StringBuilder b = new StringBuilder();
		int n = 0;
		for (Map.Entry<String, Integer> c : counts.entrySet()) {
			if (n++ == max) return b.append(", ...").toString();
			b.append(b.isEmpty() ? "" : ", ").append(c.getKey()).append(' ').append(c.getValue());
		}
		return b.toString();
	}
}
