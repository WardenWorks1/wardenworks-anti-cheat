package dev.wardenworks.anticheat.cmd;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.FlagHistory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * /anticheat flagged: a chest with a head for everyone online who got flagged since the server started, newest first.
 * Someone who leaves drops out of it and is back with all their flags once they join again. The bottom row has the
 * filters.
 */
public final class FlaggedMenu extends StaffMenu {
	private static final int HEADS = 45;

	enum Sort {
		NEWEST("newest first"),
		MOST("most flags"),
		NAME("name");

		final String label;

		Sort(String label) {
			this.label = label;
		}
	}

	private record Row(FlagHistory.Entry e, FlagHistory.Event last, Map<String, Integer> counts, int total, ServerPlayer online) {
	}

	private Time time = Time.HOUR;
	private Kind kind = Kind.ALL;
	private Sort sort = Sort.NEWEST;
	private int page, pages = 1;
	/** Who is in each head slot right now. */
	private final UUID[] shown = new UUID[HEADS];

	public static void open(ServerPlayer p) {
		p.openMenu(new SimpleMenuProvider((id, inv, pl) -> new FlaggedMenu(id, inv, p, new SimpleContainer(SLOTS)), Component.literal("Flagged players")));
	}

	private FlaggedMenu(int id, Inventory inv, ServerPlayer viewer, SimpleContainer box) {
		super(id, inv, viewer, box);
		render();
	}

	@Override
	protected void click(int slot, boolean right, boolean shift) {
		switch (slot) {
			case 45 -> page = Math.max(0, page - 1);
			case 53 -> page = Math.min(pages - 1, page + 1);
			case 47 -> time = cycle(Time.values(), time, right);
			case 48 -> kind = cycle(Kind.values(), kind, right);
			case 50 -> sort = cycle(Sort.values(), sort, right);
			default -> {
				if (slot < HEADS && shown[slot] != null) clickHead(shown[slot], right, shift);
				return;
			}
		}
		if (slot != 45 && slot != 53) page = 0;
		render();
	}

	private void clickHead(UUID id, boolean right, boolean shift) {
		FlagHistory.Entry e = FlagHistory.get(id);
		if (e == null) return;
		MinecraftServer s = viewer.level().getServer();
		ServerPlayer target = s.getPlayerList().getPlayer(id);
		viewer.closeContainer();
		if (shift) {
			if (target == null) viewer.sendSystemMessage(prefix().append(gray(e.name + " isn't online.")));
			else teleport(viewer, target);
		} else if (right) {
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
			if (!kind.has(ev)) continue;
			n++;
			msg.append(Component.literal("\n" + ago(now - ev.t) + "  ").withStyle(ChatFormatting.DARK_GRAY))
					.append(Component.literal(ev.kind()).withStyle(ChatFormatting.RED))
					.append(Component.literal(ev.kind().equals(ev.c) ? "" : " (" + ev.c + ")").withStyle(ChatFormatting.DARK_GRAY))
					.append(Component.literal(" " + ev.d).withStyle(ChatFormatting.GRAY));
		}
		if (AntiCheat.config.smart && !e.says.empty()) msg.append(Component.literal("\n" + e.says.text()).withStyle(ChatFormatting.YELLOW));
		if (n == 0) msg.append(gray(" none for " + kind.label));
		viewer.sendSystemMessage(msg);
	}

	// ------------------------------------------------------------ drawing

	@Override
	protected void render() {
		long now = System.currentTimeMillis();
		long since = now - time.ms;
		Predicate<FlagHistory.Event> filter = kind::has;
		MinecraftServer s = viewer.level().getServer();
		List<Row> rows = new ArrayList<>();
		for (FlagHistory.Entry e : FlagHistory.entries()) {
			ServerPlayer online = s.getPlayerList().getPlayer(e.id());
			if (online == null) continue;
			Map<String, Integer> counts = e.counts(since, filter);
			if (counts.isEmpty()) continue;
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
			box.setItem(22, item(Items.LIME_DYE, text("Nobody online got flagged", ChatFormatting.GREEN), List.of(gray("for " + kind.label + " in the " + time.label + "."))));
		}

		for (int i = HEADS; i < SLOTS; i++) box.setItem(i, filler());
		if (page > 0) box.setItem(45, item(Items.ARROW, title("Previous page"), List.of(gray("Page " + page + " of " + pages))));
		if (page < pages - 1) box.setItem(53, item(Items.ARROW, title("Next page"), List.of(gray("Page " + (page + 2) + " of " + pages))));
		box.setItem(47, choice(Items.CLOCK, "Time", Time.values(), time, t -> t.label));
		box.setItem(48, choice(Items.COMPASS, "Checks", Kind.values(), kind, k -> k.label));
		box.setItem(49, item(Items.BOOK, title(rows.size() == 1 ? "1 player" : rows.size() + " players"),
				List.of(gray("online, " + time.label), gray(kind == Kind.ALL ? "all checks" : "only " + kind.label))));
		box.setItem(50, choice(Items.HOPPER, "Sort", Sort.values(), sort, o -> o.label));
	}

	private ItemStack head(Row r, long now) {
		long ago = now - r.last.t;
		ChatFormatting nameColor = ago < 60_000 ? ChatFormatting.RED : ago < 600_000 ? ChatFormatting.GOLD : ChatFormatting.WHITE;
		List<Component> lore = new ArrayList<>();
		lore.add(gray("Last flag: ").append(text(r.last.kind(), ChatFormatting.RED)).append(gray((r.last.kind().equals(r.last.c) ? "" : " (" + r.last.c + ")") + ", " + ago(ago))));
		wrap(lore, r.last.d, 2, ChatFormatting.DARK_GRAY);
		says(lore, r.last.says);
		lore.add(Component.empty());
		lore.add(gray("Flags: ").append(Component.literal(String.valueOf(r.total)).withStyle(ChatFormatting.WHITE)).append(gray(" in the " + time.label)));
		lore.add(text(top(r.counts, 4), ChatFormatting.DARK_AQUA));
		AcPlayer ac = AntiCheat.of(r.online);
		if (ac != null) lore.add(gray("Ping: " + ac.pingMs() + " ms"));
		lore.add(Component.empty());
		lore.add(hint("Click", "recent flags"));
		lore.add(hint("Right-click", "live info"));
		lore.add(hint("Shift-click", "teleport"));
		return item(head(r.online), text(r.e.name, nameColor), lore);
	}
}
