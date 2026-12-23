package dev.wardenworks.anticheat.checks;

import dev.wardenworks.anticheat.core.AcPlayer;
import dev.wardenworks.anticheat.core.Check;
import java.util.ArrayList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.equipment.Equippable;

/**
 * Inventory clicks a vanilla client can't send.
 * <p>
 * Only clicks that matter in a fight get flagged (Auto Totem, Offhand, Chest Swap, Auto Armor). Plain clicks
 * (Inventory Click, Inventory Cleaner, Chest Stealer) and walking with a screen open (Inventory Move) were taken out
 * on purpose: too many client mods do those.
 * <p>
 * Auto Totem, Offhand, Chest Swap, Auto Armor and the like: the client reads its keys (hit, use, dig, swing, drop,
 * hotbar) only with no screen open, and only inside a tick, while clicks come between ticks. So a click after one of
 * those in the same tick, or one of those after a click with no close in between, means the click came with no
 * screen. A click after is refused; a click before gets undone (player inventory only) and the key action dropped.
 * <p>
 * Turning: with a screen open the mouse is let go and doesn't turn the player (MouseHandler only turns it while
 * the mouse is grabbed, and Minecraft.setScreen lets go of it). The rotation the client sends in the tick it opened
 * the screen is its last one until the screen closes, and the close packet comes before any turn. So turning right
 * through a click (a turn at most a tick before it and two after it, with no close) means no screen was open: nobody
 * opens, clicks and closes a screen that fast. Same tick: the clicks get undone. Later: the player's clicks get
 * refused for a while (see Lock).
 * <p>
 * A slower turn after clicks with no close isn't flagged: some client mods never send the close (seen on a live
 * server: 92 clicks, 0 closes, menus closed on screen all the same). It just counts as the close.
 */
public final class InvMove {
	private final AcPlayer ac;
	/** The player's inventory before this tick's first click, to undo it. Not kept when an item left the inventory. */
	private final ArrayList<ItemStack> before = new ArrayList<>(46);
	private ItemStack beforeCarried = ItemStack.EMPTY;
	private boolean canUndo;

	public InvMove(AcPlayer ac) {
		this.ac = ac;
	}

	/** Click kinds that aren't flagged (see the class comment). */
	private static boolean unflagged(String type) {
		return type.equals("Inventory Click") || type.equals("Inventory Cleaner") || type.equals("Chest Stealer");
	}

	/** A container click. Returns true to drop it. */
	public boolean click(ServerboundContainerClickPacket p) {
		AcPlayer.Group g = ac.group;
		ServerPlayer pl = ac.player();
		String type = clickType(p);
		// the client says a screen is open from here until it closes it
		if (!open || !openSafe || openSeq != ac.screenSeq()) {
			open = true;
			// A client stops ticking its player in a chunk it doesn't have, so a turn from before the screen opened can
			// still be on its way: only once its chunk got there a tick ago is its last rotation surely sent.
			// A menu the server opens shows up between ticks, and a turn from just before goes out with the next tick:
			// only once a tick ran with the menu up is its last rotation surely sent.
			openSafe = ac.screensSettled() && settled() >= 1 && chunkOk && hasChunk() && ac.clientLoaded && !ac.awaitingTeleport();
			openSeq = ac.screenSeq();
			openType = type;
		} else if (openType.equals("Inventory Click")) {
			openType = type;
		}
		openTick = ac.clientTicks;
		if (ac.clientTicks - lastTurnTick <= 1) turningClickTick = ac.clientTicks;
		if (g.acted != null && !ac.mightBeSpectator() && !unflagged(type)
				&& ac.flag(Check.INVENTORY, type, 1, "moved items right after " + g.acted + " in the same tick, so no inventory was open")) {
			pl.containerMenu.sendAllDataToRemote();
			return true;
		}
		if (!g.clickOpen) {
			g.clickOpen = true;
			g.clickSafe = ac.screensSettled() && settled() >= 1;
			g.clickSeq = ac.screenSeq();
			g.clickType = type;
			remember(p.containerId());
		} else if (unflagged(g.clickType)) {
			g.clickType = type;
		}
		if (p.clickType() == ClickType.THROW || p.slotNum() == AbstractContainerMenu.SLOT_CLICKED_OUTSIDE || p.clickType() == ClickType.CLONE) canUndo = false;

		g.clicked = true;
		if (lock.on(ac.clientTicks) && !ac.mightBeSpectator()) {
			pl.containerMenu.sendAllDataToRemote();
			return true;
		}
		return false;
	}

	/** A key action came after this tick's click with no close: the click had no screen. True to drop the action. */
	public boolean keysWithScreen(String what) {
		AcPlayer.Group g = ac.group;
		if (unflagged(g.clickType) || !ac.flag(Check.INVENTORY, g.clickType, 1, what + " right after moving items, so no inventory was open")) return false;
		g.clickOpen = false;
		undo();
		return true;
	}

	private void remember(int containerId) {
		ServerPlayer pl = ac.player();
		before.clear();
		canUndo = containerId == 0 && pl.containerMenu == pl.inventoryMenu;
		if (!canUndo) return;
		for (var slot : pl.inventoryMenu.slots) before.add(slot.getItem().copy());
		beforeCarried = pl.inventoryMenu.getCarried().copy();
	}

	/** Puts the inventory back how it was before this tick's clicks, and shows the client. */
	private void undo() {
		ServerPlayer pl = ac.player();
		AbstractContainerMenu m = pl.containerMenu;
		if (canUndo && m == pl.inventoryMenu && before.size() == m.slots.size()) {
			for (int i = 0; i < before.size(); i++) m.getSlot(i).set(before.get(i).copy());
			m.setCarried(beforeCarried.copy());
		}
		canUndo = false;
		m.sendAllDataToRemote();
	}

	/** What the click looks like it's for, from the slot and the items in it. */
	private String clickType(ServerboundContainerClickPacket p) {
		ServerPlayer pl = ac.player();
		AbstractContainerMenu m = pl.containerMenu;
		int slot = p.slotNum();
		ItemStack in = slot >= 0 && slot < m.slots.size() ? m.getSlot(slot).getItem() : ItemStack.EMPTY;
		ItemStack carried = m.getCarried();
		ItemStack swapped = p.clickType() == ClickType.SWAP && p.buttonNum() >= 0 && p.buttonNum() < 9 ? pl.getInventory().getItem(p.buttonNum())
				: p.clickType() == ClickType.SWAP && p.buttonNum() == 40 ? pl.getOffhandItem() : ItemStack.EMPTY;
		if (p.containerId() != 0) return p.clickType() == ClickType.QUICK_MOVE ? "Chest Stealer" : "Inventory Click";
		if (p.clickType() == ClickType.THROW) return "Inventory Cleaner";
		// Only a totem on its way to a hand (hotbar or offhand). One that gets swapped out of the hotbar makes room for
		// something else: building mods do that when they pick a block.
		boolean toHand = slot >= 36 && slot <= 45;
		boolean totem = switch (p.clickType()) {
			case SWAP -> in.is(Items.TOTEM_OF_UNDYING) || slot == 45 && swapped.is(Items.TOTEM_OF_UNDYING);
			case QUICK_MOVE -> !toHand && in.is(Items.TOTEM_OF_UNDYING);
			default -> carried.is(Items.TOTEM_OF_UNDYING) ? toHand : !toHand && in.is(Items.TOTEM_OF_UNDYING);
		};
		boolean offhand = slot == 45 || p.clickType() == ClickType.SWAP && p.buttonNum() == 40;
		if (totem) return "Auto Totem";
		if (offhand) return "Offhand";
		EquipmentSlot wear = wornIn(in);
		if (wear == null) wear = wornIn(carried);
		if (slot == 6 || wear == EquipmentSlot.CHEST) {
			if (in.is(Items.ELYTRA) || carried.is(Items.ELYTRA) || slot == 6) return "Chest Swap";
		}
		if (slot >= 5 && slot <= 8 || wear != null && wear.getType() == EquipmentSlot.Type.HUMANOID_ARMOR) return "Auto Armor";
		return "Inventory Click";
	}

	private static EquipmentSlot wornIn(ItemStack s) {
		Equippable e = s.get(DataComponents.EQUIPPABLE);
		return e == null ? null : e.slot();
	}

	// ------------------------------------------------------------ turning with a screen open

	/** A click came and no close since: the client claims a screen is open. */
	private boolean open;
	/** Every screen change we sent had reached the client before that click. */
	private boolean openSafe;
	private int openSeq;
	private long openTick;
	private String openType = "";
	/** The rotation the client last sent. */
	private float yaw, pitch;
	private boolean rotationKnown;
	/** We sent something that turns the player on the client (look at, riding, a teleport of its own entity). */
	private int turnStamp = -1;
	private long turnWaitUntil;
	/** No turn counts until this client tick (just rode something or got teleported). */
	private long quietUntil;
	/** Refuses clicks. */
	private final Lock lock = new Lock();
	/** The client tick of the last real turn, and of the last click that came right after one. */
	private long lastTurnTick = Long.MIN_VALUE / 2, turningClickTick = Long.MIN_VALUE / 2;

	/** At the last tick end the client surely had the chunk it stands in (so it was ticking its player). */
	private boolean chunkOk;

	private boolean hasChunk() {
		ServerPlayer pl = ac.player();
		return ac.world.hasChunk(pl.getBlockX(), pl.getBlockZ());
	}

	/** The client closed a screen. */
	public void closed() {
		open = false;
	}

	/** We sent a packet that turns the player on the client without a mouse. */
	public void turnSent() {
		turnStamp = ac.lag.stamp();
	}

	/** A movement packet got turned down: from here we don't know which way it looked. */
	public void missed() {
		rotationKnown = false;
	}

	/** A movement packet (echo: the answer to a teleport or rotation we sent). */
	public void moved(net.minecraft.network.protocol.game.ServerboundMovePlayerPacket p, boolean echo) {
		if (!p.hasRotation()) return;
		float y = p.getYRot(0), x = p.getXRot(0);
		boolean turned = rotationKnown && (Math.abs(y - yaw) > 0.01 || Math.abs(x - pitch) > 0.01);
		yaw = y;
		pitch = x;
		rotationKnown = true;
		if (turnStamp >= 0 && ac.lag.has(turnStamp)) {
			// it turns when it reads that, and sends it with its next tick
			turnStamp = -1;
			turnWaitUntil = ac.clientTicks + 2;
		}
		// riding turns the player (a boat keeps turning a moment after the keys let go), and a teleport can too
		if (echo || ac.player().isPassenger() || ac.movement.riding()) quietUntil = ac.clientTicks + (echo ? 3 : 20);
		if (!turned || echo) return;
		lastTurnTick = ac.clientTicks;
		if (!open || !openSafe || openSeq != ac.screenSeq() || ac.mightBeSpectator() || ac.clientTicks <= quietUntil) return;
		// not turning right through a click: the screen got closed without a close packet (some mods never send it)
		if (ac.clientTicks - turningClickTick > 2) {
			open = false;
			return;
		}
		// the server turns the player in these, and a vehicle can turn its rider
		if (turnStamp >= 0 || ac.clientTicks <= turnWaitUntil || ac.awaitingTeleport() || ac.rotationEchoes > 0 || ac.player().isPassenger() || ac.movement.riding()
				|| !ac.clientLoaded) return;
		open = false;
		if (unflagged(openType) || !ac.flag(Check.INVENTORY, openType, 1, "turned right through moving items with no close in between, so no inventory was open")) return;
		lock.add(ac.clientTicks, Lock.SHORT);
		// the snapshot is from this tick's first click: only good while it's still this tick
		if (openTick == ac.clientTicks && ac.group.clickOpen) undo();
		else ac.player().containerMenu.sendAllDataToRemote();
	}

	/** Client ticks that ended since the client had every screen change we sent, counted from the change at settledSeq. */
	private int settledTicks;
	private int settledSeq = -1;

	/**
	 * Whole client ticks since the client surely had every screen change we sent. A change sent since the last tick
	 * end starts it over, even if the client answered before any tick end came (low ping).
	 */
	private int settled() {
		return settledSeq == ac.screenSeq() ? settledTicks : 0;
	}

	public void tickEnd() {
		chunkOk = hasChunk();
		if (settledSeq != ac.screenSeq()) {
			settledSeq = ac.screenSeq();
			settledTicks = 0;
		}
		settledTicks = ac.screensSettled() ? settledTicks + 1 : 0;
	}
}
