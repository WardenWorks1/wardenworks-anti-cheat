package dev.wardenworks.anticheat.cmd;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.AntiCheat;
import dev.wardenworks.anticheat.core.FlagHistory;
import dev.wardenworks.anticheat.core.Flags;
import dev.wardenworks.anticheat.core.LogFile;
import dev.wardenworks.anticheat.core.Says;
import dev.wardenworks.anticheat.platform.Perms;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.metadata.MetadataValue;
import org.jetbrains.annotations.Nullable;

/**
 * /sus: the flags for staff who aren't op. A head for everyone online who got flagged, a page with the last flags of
 * one of them, and from there watching them (SusWatch) or clearing their flags. Names, flags and what they look like in
 * plain words, never where someone is.
 */
public final class SusMenu extends StaffMenu {
	public static final String PERMISSION = "wardenworks.anticheat.sus";
	/** The slots inside the frame, 4 rows of 7. */
	private static final int[] INSIDE = new int[28];
	/** Flags of the same kind this close together (ms) show up as one. */
	private static final long TOGETHER = 60_000;
	/** Clearing takes a second click within this time (ms). */
	private static final long CONFIRM = 5_000;

	static {
		for (int i = 0; i < INSIDE.length; i++) INSIDE[i] = 10 + i / 7 * 9 + i % 7;
	}

	enum Sure {
		ANY("all of them", Says.NO_IDEA),
		MIGHT("might be it or surer", Says.MIGHT),
		SURE("only pretty sure", Says.SURE);

		final String label;
		final int least;

		Sure(String label, int least) {
			this.label = label;
			this.least = least;
		}
	}

	enum Sort {
		NEWEST("newest first"),
		SUREST("surest first"),
		MOST("most flags"),
		NAME("name");

		final String label;

		Sort(String label) {
			this.label = label;
		}
	}

	/** What someone picked at the bottom, kept until they leave the server. */
	private static final class Filters {
		Time time = Time.DAY;
		Kind kind = Kind.ALL;
		Sure sure = Sure.ANY;
		Sort sort = Sort.NEWEST;

		boolean shows(FlagHistory.Event e) {
			return kind.has(e) && (e.says.sure() >= sure.least || !AntiCheat.config.smart);
		}
	}

	private static final Map<UUID, Filters> PICKED = new HashMap<>();

	private record Row(FlagHistory.Entry e, ServerPlayer p, FlagHistory.Event last, FlagHistory.Event surest, Map<String, Integer> counts, int total) {
	}

	/** Flags of one kind shortly after each other: the newest one, how many, and when it began. */
	private record Run(FlagHistory.Event last, int count, long first) {
	}

	private final Filters f;
	/** Whose page this is, null for the list of players. */
	private @Nullable UUID who;
	private int page, pages = 1, listPage;
	/** Who is in each spot of the list right now. */
	private final UUID[] shown = new UUID[INSIDE.length];
	/** Until when the next click on "clear" does it. */
	private long clearUntil;

	// ------------------------------------------------------------ the command

	public static boolean run(CommandSender sender, String[] args) {
		if (!(sender instanceof Player b)) {
			sender.sendMessage("Only players can do that.");
			return true;
		}
		if (!b.hasPermission(PERMISSION)) {
			b.sendMessage("You don't have permission to use this.");
			return true;
		}
		ServerPlayer v = Perms.handle(b);
		UUID who = null;
		if (args.length > 0 && !args[0].isBlank()) {
			Player t = Bukkit.getPlayerExact(args[0]);
			if (t == null || vanished(t) && !b.hasPermission(AntiCheatCommand.ADMIN)) {
				tell(v, args[0] + " isn't online.");
				return true;
			}
			if (FlagHistory.get(t.getUniqueId()) == null) {
				tell(v, t.getName() + " has no flags.");
				return true;
			}
			who = t.getUniqueId();
		}
		open(v, who);
		return true;
	}

	public static List<String> complete(CommandSender sender, String[] args) {
		List<String> out = new ArrayList<>();
		if (args.length != 1 || !sender.hasPermission(PERMISSION)) return out;
		for (FlagHistory.Entry e : FlagHistory.entries()) {
			Player t = Bukkit.getPlayer(e.id());
			if (t != null && !vanished(t) && t.getName().toLowerCase(Locale.ROOT).startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(t.getName());
		}
		return out;
	}

	public static void quit(Player b) {
		PICKED.remove(b.getUniqueId());
	}

	private static void open(ServerPlayer v, @Nullable UUID who) {
		v.openMenu(new SimpleMenuProvider((id, inv, pl) -> new SusMenu(id, inv, v, new SimpleContainer(SLOTS), who), Component.literal("Sus players")));
	}

	private SusMenu(int id, Inventory inv, ServerPlayer viewer, SimpleContainer box, @Nullable UUID who) {
		super(id, inv, viewer, box);
		this.f = PICKED.computeIfAbsent(viewer.getUUID(), k -> new Filters());
		this.who = who;
		render();
	}

	private static void tell(ServerPlayer to, String msg) {
		to.sendSystemMessage(prefix().append(gray(msg)));
	}

	/** Staff in vanish (the vanish plugins all mark it like this) aren't shown to anyone who isn't admin. */
	private static boolean vanished(Player p) {
		for (MetadataValue v : p.getMetadata("vanished")) if (v.asBoolean()) return true;
		return false;
	}

	/** Online, and this viewer may know about it. */
	private @Nullable ServerPlayer online(UUID id) {
		Player b = Bukkit.getPlayer(id);
		return b == null || vanished(b) && !Perms.has(viewer, AntiCheatCommand.ADMIN) ? null : Perms.handle(b);
	}

	// ------------------------------------------------------------ clicks

	@Override
	protected void click(int slot, boolean right, boolean shift) {
		boolean clearing = false;
		switch (slot) {
			case 47 -> {
				f.time = cycle(Time.values(), f.time, right);
				page = 0;
			}
			case 48 -> {
				f.kind = cycle(Kind.values(), f.kind, right);
				page = 0;
			}
			case 50 -> {
				if (!AntiCheat.config.smart) return;
				f.sure = cycle(Sure.values(), f.sure, right);
				page = 0;
			}
			case 51 -> {
				if (who != null) return;
				f.sort = cycle(Sort.values(), f.sort, right);
				page = 0;
			}
			case 49 -> {
				UUID now = SusWatch.watched(viewer.getUUID());
				if (now != null) watch(now);
				return;
			}
			case 45 -> {
				if (who != null) {
					who = null;
					page = listPage;
				} else {
					page = Math.max(0, page - 1);
				}
			}
			case 46 -> {
				if (who == null) return;
				page = Math.max(0, page - 1);
			}
			case 53 -> page = Math.min(pages - 1, page + 1);
			case 2 -> {
				if (who != null) watch(who);
				return;
			}
			case 6 -> {
				if (who == null) return;
				if (System.currentTimeMillis() > clearUntil) clearing = true;
				else clear(who);
			}
			default -> {
				int i = inside(slot);
				if (who != null || i < 0 || shown[i] == null) return;
				if (right) {
					watch(shown[i]);
					return;
				}
				who = shown[i];
				listPage = page;
				page = 0;
			}
		}
		clearUntil = clearing ? System.currentTimeMillis() + CONFIRM : 0;
		Player b = Bukkit.getPlayer(viewer.getUUID());
		if (b != null) b.playSound(b.getLocation(), Sound.UI_BUTTON_CLICK, 0.3f, 1);
		render();
	}

	private static int inside(int slot) {
		int row = slot / 9 - 1, col = slot % 9 - 1;
		return row < 0 || row > 3 || col < 0 || col > 6 ? -1 : row * 7 + col;
	}

	/** Goes watching them, or stops when that's who they're watching already. */
	private void watch(UUID id) {
		Player b = Bukkit.getPlayer(viewer.getUUID());
		FlagHistory.Entry e = FlagHistory.get(id);
		if (b == null) return;
		viewer.closeContainer();
		if (id.equals(SusWatch.watched(b.getUniqueId()))) {
			SusWatch.stop(b, "");
			return;
		}
		String problem = e == null ? "They have no flags anymore." : SusWatch.start(b, id);
		tell(viewer, problem != null ? problem : "Watching " + e.name + ". You can go " + AntiCheat.config.susRadius + " blocks away from them. /gms puts you back where you were.");
	}

	private void clear(UUID id) {
		ServerPlayer p = online(id);
		AcPlayer ac = p == null ? null : AntiCheat.of(p);
		if (ac == null) return;
		if (id.equals(viewer.getUUID()) && !Perms.has(viewer, AntiCheatCommand.ADMIN)) {
			tell(viewer, "You can't clear your own flags.");
			return;
		}
		int n = FlagHistory.clear(ac);
		String by = viewer.getScoreboardName(), whose = ac.name() + "'s flags (" + n + ")";
		LogFile.write(by + " cleared " + whose + " with /sus");
		AntiCheat.LOG.info("{} cleared {} with /sus", by, whose);
		tell(viewer, "Cleared " + whose + ".");
		// so nobody can do it quietly
		for (ServerPlayer o : AntiCheat.server.getPlayerList().getPlayers()) {
			if (o != viewer && Flags.showsFlags(o.getUUID()) && (Perms.has(o, Flags.ALERTS_PERMISSION) || Perms.has(o, PERMISSION))) tell(o, by + " cleared " + whose + ".");
		}
		who = null;
		page = listPage;
	}

	// ------------------------------------------------------------ drawing

	@Override
	protected void render() {
		long now = System.currentTimeMillis();
		ServerPlayer p = who == null ? null : online(who);
		FlagHistory.Entry e = who == null ? null : FlagHistory.get(who);
		// they left, or someone cleared them
		if (who != null && (p == null || e == null)) {
			who = null;
			page = listPage;
		}
		for (int i = 0; i < SLOTS; i++) {
			int col = i % 9;
			box.setItem(i, inside(i) >= 0 ? ItemStack.EMPTY : filler((i < 9 || i >= 45) && (col == 0 || col == 8) ? Items.CYAN_STAINED_GLASS_PANE : Items.BLACK_STAINED_GLASS_PANE));
		}
		if (who == null) players(now);
		else player(e, p, now);
		box.setItem(47, choice(Items.CLOCK, "Time", Time.values(), f.time, t -> t.label));
		box.setItem(48, choice(Items.COMPASS, "Show", Kind.values(), f.kind, k -> k.label));
		if (AntiCheat.config.smart) box.setItem(50, choice(Items.COMPARATOR, "How sure", Sure.values(), f.sure, s -> s.label));
		UUID watching = SusWatch.watched(viewer.getUUID());
		if (watching != null) {
			FlagHistory.Entry w = FlagHistory.get(watching);
			box.setItem(49, item(Items.ENDER_EYE, title("Stop watching" + (w == null ? "" : " " + w.name)), List.of(gray("Puts you back where you were."))));
		}
	}

	private void players(long now) {
		long since = now - f.time.ms;
		List<Row> rows = new ArrayList<>();
		for (FlagHistory.Entry e : FlagHistory.entries()) {
			ServerPlayer p = online(e.id());
			Map<String, Integer> counts = p == null ? Map.of() : e.counts(since, f::shows);
			if (counts.isEmpty()) continue;
			rows.add(new Row(e, p, e.last(f::shows), e.surest(since, f::shows), counts, counts.values().stream().mapToInt(Integer::intValue).sum()));
		}
		Comparator<Row> newest = Comparator.comparingLong(r -> -r.last.t);
		rows.sort(switch (f.sort) {
			case NEWEST -> newest;
			case SUREST -> Comparator.comparingInt((Row r) -> -r.surest.says.sure()).thenComparing(newest);
			case MOST -> Comparator.comparingInt((Row r) -> -r.total).thenComparing(newest);
			case NAME -> Comparator.comparing(r -> r.e.name.toLowerCase(Locale.ROOT));
		});
		turn(rows.size());
		for (int i = 0; i < INSIDE.length; i++) {
			int at = page * INSIDE.length + i;
			shown[i] = at < rows.size() ? rows.get(at).e.id() : null;
			if (shown[i] != null) box.setItem(INSIDE[i], head(rows.get(at), now));
		}
		if (rows.isEmpty()) box.setItem(22, nothing("Nobody here"));
		List<Component> lore = new ArrayList<>();
		lore.add(gray("online with flags in the " + f.time.label));
		if (f.kind != Kind.ALL) lore.add(gray("only " + f.kind.label));
		if (AntiCheat.config.smart) {
			lore.add(Component.empty());
			lore.add(text("Red: pretty sure", ChatFormatting.RED));
			lore.add(text("Orange: might be it", ChatFormatting.GOLD));
			lore.add(text("Yellow: maybe", ChatFormatting.YELLOW));
			lore.add(text("Gray: not sure what it is", ChatFormatting.GRAY));
		}
		box.setItem(4, item(Items.SHIELD, title(rows.size() == 1 ? "1 player" : rows.size() + " players"), lore));
		box.setItem(51, choice(Items.HOPPER, "Sort", Sort.values(), f.sort, s -> s.label));
		if (page > 0) box.setItem(45, item(Items.ARROW, title("Previous page"), List.of(gray("Page " + page + " of " + pages))));
	}

	private void player(FlagHistory.Entry e, ServerPlayer p, long now) {
		List<Run> runs = runs(e, now - f.time.ms);
		turn(runs.size());
		for (int i = 0; i < INSIDE.length; i++) {
			int at = page * INSIDE.length + i;
			if (at < runs.size()) box.setItem(INSIDE[i], flag(runs.get(at), now));
		}
		if (runs.isEmpty()) box.setItem(22, nothing("No flags here"));
		box.setItem(4, about(e, p));
		List<Component> lore = new ArrayList<>();
		if (e.id().equals(SusWatch.watched(viewer.getUUID()))) {
			wrap(lore, "Click to stop. It puts you back where you were, same as /gms.", 4, ChatFormatting.GRAY);
			box.setItem(2, item(Items.ENDER_EYE, title("You're watching " + e.name), lore));
		} else {
			wrap(lore, "Puts you in spectator mode right behind them. You can go up to " + AntiCheat.config.susRadius + " blocks away. /gms puts you back where you are now.", 6, ChatFormatting.GRAY);
			box.setItem(2, item(Items.SPYGLASS, title("Watch " + e.name), lore));
		}
		lore = new ArrayList<>();
		boolean sure = now <= clearUntil;
		wrap(lore, sure ? "They start over with no flags." : "For when it was a false alarm. Other staff can see you did it.", 4, ChatFormatting.GRAY);
		box.setItem(6, item(Items.MILK_BUCKET, sure ? text("Click again to clear them", ChatFormatting.RED) : title("Clear their flags"), lore));
		box.setItem(45, item(Items.ARROW, title("Back"), List.of(gray("Everyone who got flagged"))));
		if (page > 0) box.setItem(46, item(Items.PAPER, title("Newer flags"), List.of(gray("Page " + page + " of " + pages))));
	}

	/** The page we're on and the button to the next one. */
	private void turn(int things) {
		pages = Math.max(1, (things + INSIDE.length - 1) / INSIDE.length);
		page = Math.max(0, Math.min(page, pages - 1));
		if (page < pages - 1) box.setItem(53, item(who == null ? Items.ARROW : Items.PAPER, title(who == null ? "Next page" : "Older flags"), List.of(gray("Page " + (page + 2) + " of " + pages))));
	}

	private ItemStack nothing(String title) {
		List<Component> lore = new ArrayList<>();
		wrap(lore, "No flags in the " + f.time.label + (f.kind == Kind.ALL && f.sure == Sure.ANY ? "." : " with these filters."), 3, ChatFormatting.GRAY);
		return item(Items.LIME_DYE, text(title, ChatFormatting.GREEN), lore);
	}

	private ItemStack head(Row r, long now) {
		List<Component> lore = new ArrayList<>();
		lore.add(gray("Last flag: ").append(text(r.last.kind(), flagColor(r.last))).append(gray(", " + ago(now - r.last.t))));
		if (AntiCheat.config.smart) {
			if (!r.last.says.empty()) lore.add(Component.empty());
			says(lore, r.last.says);
			if (r.surest.says.sure() > r.last.says.sure()) {
				lore.add(Component.empty());
				lore.add(gray(ago(now - r.surest.t) + ": ").append(text(r.surest.says.head(), color(r.surest.says))));
			}
		}
		lore.add(Component.empty());
		lore.add(gray(flags(r.total) + " in the " + f.time.label));
		wrap(lore, top(r.counts, 4), 3, ChatFormatting.DARK_AQUA);
		lore.add(Component.empty());
		lore.add(hint("Click", "all their flags"));
		lore.add(hint("Right-click", "watch them"));
		return item(head(r.p), text(r.e.name, AntiCheat.config.smart ? color(r.surest.says) : ChatFormatting.WHITE), lore);
	}

	/** Who this is, and everything they got flagged for whatever the filters say. */
	private ItemStack about(FlagHistory.Entry e, ServerPlayer p) {
		List<Component> lore = new ArrayList<>();
		AcPlayer ac = AntiCheat.of(p);
		if (ac != null) {
			int ping = ac.pingMs();
			lore.add(gray("Online for " + span(ac.onlineMillis()) + (ping < 0 ? "" : ", ping " + ping + " ms")));
			if (ac.bed != null) lore.add(gray(ac.bed.who()));
		}
		lore.add(Component.empty());
		lore.add(gray((e.events.size() >= FlagHistory.PER_PLAYER ? "More than " : "") + flags(e.events.size()) + " since the last restart"));
		int n = 0;
		Map<String, Integer> counts = e.counts(0, x -> true);
		for (Map.Entry<String, Integer> c : counts.entrySet()) {
			if (n++ == 10) {
				lore.add(text("and " + (counts.size() - 10) + " more", ChatFormatting.DARK_GRAY));
				break;
			}
			lore.add(text(c.getKey() + " ", ChatFormatting.DARK_AQUA).append(text(String.valueOf(c.getValue()), ChatFormatting.WHITE)));
		}
		return item(head(p), text(e.name, ChatFormatting.WHITE), lore);
	}

	private ItemStack flag(Run r, long now) {
		FlagHistory.Event e = r.last;
		List<Component> lore = new ArrayList<>();
		lore.add(gray(r.count == 1 ? ago(now - e.t) : r.count + " times in " + span(Math.max(1000, e.t - r.first))));
		if (r.count > 1) lore.add(gray("Last one " + ago(now - e.t)));
		if (AntiCheat.config.smart && !e.says.empty()) lore.add(Component.empty());
		says(lore, e.says);
		ItemStack st = item(icon(e), text(e.kind() + (r.count > 1 ? " x" + r.count : ""), flagColor(e)), lore);
		st.setCount(Math.min(r.count, st.getMaxStackSize()));
		return st;
	}

	private static ChatFormatting flagColor(FlagHistory.Event e) {
		return AntiCheat.config.smart ? color(e.says) : ChatFormatting.RED;
	}

	private static String flags(int n) {
		return n == 1 ? "1 flag" : n + " flags";
	}

	/** Newest first. A cheat flags the same thing over and over, that's one of these and not a page full. */
	private List<Run> runs(FlagHistory.Entry e, long since) {
		List<Run> out = new ArrayList<>();
		Map<String, Integer> open = new HashMap<>();
		for (int i = e.events.size() - 1; i >= 0; i--) {
			FlagHistory.Event ev = e.events.get(i);
			if (ev.t < since) break;
			if (!f.shows(ev)) continue;
			Integer at = open.get(ev.kind());
			if (at != null && out.get(at).first - ev.t <= TOGETHER) {
				Run r = out.get(at);
				out.set(at, new Run(r.last, r.count + 1, ev.t));
			} else {
				open.put(ev.kind(), out.size());
				out.add(new Run(ev, 1, ev.t));
			}
		}
		return out;
	}

	// ------------------------------------------------------------ icons

	/** Something that fits the cheat, so a page full of flags is quick to read. */
	private static final Map<String, Item> ICONS = Map.ofEntries(
			Map.entry("Baritone", Items.COMPASS), Map.entry("Auto Build", Items.BRICKS), Map.entry("Area Miner", Items.DIAMOND_PICKAXE),
			Map.entry("Dig Out", Items.DIAMOND_SHOVEL), Map.entry("Auto Mine", Items.IRON_PICKAXE),
			Map.entry("Elytra Fly", Items.ELYTRA), Map.entry("Elytra Speed", Items.ELYTRA), Map.entry("Trident Boost", Items.TRIDENT),
			Map.entry("Boat Fly", Items.OAK_BOAT), Map.entry("Boat Speed", Items.OAK_BOAT), Map.entry("Vehicle Fly", Items.SADDLE),
			Map.entry("Vehicle Speed", Items.SADDLE), Map.entry("Entity Control", Items.SADDLE),
			Map.entry("Speed", Items.SUGAR), Map.entry("Bhop", Items.SUGAR), Map.entry("Omni Sprint", Items.SUGAR), Map.entry("No Slow", Items.HONEY_BOTTLE),
			Map.entry("Anti Slowness", Items.HONEY_BOTTLE), Map.entry("Spider", Items.LADDER), Map.entry("Climb", Items.LADDER), Map.entry("Fast Climb", Items.LADDER),
			Map.entry("Step", Items.STONE_STAIRS), Map.entry("Reverse Step", Items.STONE_STAIRS), Map.entry("Jesus", Items.WATER_BUCKET),
			Map.entry("Swim", Items.WATER_BUCKET), Map.entry("Fast Swim", Items.WATER_BUCKET), Map.entry("Anti Water Push", Items.WATER_BUCKET),
			Map.entry("Liquid Interact", Items.WATER_BUCKET), Map.entry("No Fall", Items.HAY_BLOCK), Map.entry("Anti-Knockback", Items.PISTON),
			Map.entry("No Push", Items.PISTON), Map.entry("Phase", Items.ENDER_PEARL), Map.entry("Click TP", Items.ENDER_PEARL), Map.entry("Teleport", Items.ENDER_PEARL),
			Map.entry("Timer", Items.CLOCK), Map.entry("Blink", Items.CLOCK), Map.entry("Lag Fly", Items.CLOCK), Map.entry("Ping Spoof", Items.CLOCK),
			Map.entry("Auto Totem", Items.TOTEM_OF_UNDYING), Map.entry("Offhand", Items.TOTEM_OF_UNDYING), Map.entry("Auto Crystal", Items.END_CRYSTAL),
			Map.entry("End Crystal", Items.END_CRYSTAL), Map.entry("Anchor Macro", Items.RESPAWN_ANCHOR), Map.entry("Surround", Items.OBSIDIAN),
			Map.entry("Auto Trap", Items.OBSIDIAN), Map.entry("Auto Web", Items.COBWEB), Map.entry("Auto Armor", Items.DIAMOND_CHESTPLATE),
			Map.entry("Chest Swap", Items.DIAMOND_CHESTPLATE), Map.entry("Fast Bow", Items.BOW), Map.entry("Arrow Damage", Items.BOW), Map.entry("Mace Damage", Items.MACE),
			Map.entry("Auto Block", Items.SHIELD), Map.entry("Scaffold", Items.SCAFFOLDING), Map.entry("Tower", Items.SCAFFOLDING), Map.entry("Safe Walk", Items.SCAFFOLDING),
			Map.entry("Fast Break", Items.GOLDEN_PICKAXE), Map.entry("Instant Rebreak", Items.GOLDEN_PICKAXE), Map.entry("Nuker", Items.TNT),
			Map.entry("Haste", Items.BEACON), Map.entry("Anti Hunger", Items.ROTTEN_FLESH));

	private static Item icon(FlagHistory.Event e) {
		Item i = ICONS.get(e.kind());
		if (i != null) return i;
		return switch (Kind.of(e)) {
			case BOTS -> Items.COMPASS;
			case MOVEMENT -> Items.FEATHER;
			case COMBAT -> Items.IRON_SWORD;
			case BLOCKS -> Items.BRICKS;
			default -> Items.PAPER;
		};
	}
}
