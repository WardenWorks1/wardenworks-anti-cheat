package dev.wardenworks.anticheat.core;

import dev.wardenworks.anticheat.core.Smart.Group;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;

/**
 * What every flag means, for staff who know the game but not how it talks to the server: what the player did, and why
 * nobody does that by hand. The numbers come out of the text the check wrote. That text can have coordinates in it, or an
 * item name some player typed, so only numbers and words we know get through (a bot flag is plain words already).
 */
final class Explain {
	/** did goes after "They". */
	record About(Group group, String did, String why) {
	}

	/** Says what they did. most: the biggest number of its kind lately. often: "", or ", 5 times in 12 seconds". */
	interface Line {
		String did(double most, String often);
	}

	/** One flag, read. unit: what the number is, two different ones can't be compared. tiny: only just too much. */
	record Fact(double value, String unit, boolean tiny, String why, Line line) {
	}

	private static final Map<String, About> ABOUT = new HashMap<>();

	private static void a(Group g, String name, String did, String why) {
		ABOUT.put(name, new About(g, did, why));
	}

	static {
		// ------------------------------------------------------------ moving
		a(Group.MOVE, "Fly", "stayed up in the air when they should have been falling", "You fall when there's nothing under you. They didn't, and potion effects are already counted in.");
		a(Group.MOVE, "Hover", "stopped in mid-air and hung there", "You can't stop in mid-air. As soon as there's nothing under your feet you start falling.");
		a(Group.MOVE, "Glide", "came down slower than anyone falls", "You fall faster and faster. They sank slowly, and Slow Falling is already counted in.");
		a(Group.MOVE, "Air Jump", "jumped again in mid-air", "You need something under your feet to jump. Jumping again in mid-air gets them as high as they want.");
		a(Group.MOVE, "High Jump", "jumped higher than you can", "A normal jump gets you about 1.25 blocks up. Jump Boost is already counted in, this was still too much.");
		a(Group.MOVE, "Long Jump", "jumped further than you can", "The longest normal jump clears a gap of about 4 blocks. Long Jump throws you way past that.");
		a(Group.MOVE, "Air Stop", "stopped dead in mid-air", "Once you jump you keep drifting until you land. Nobody can just stop halfway.");
		a(Group.MOVE, "Lag Fly", "froze their game in mid-air to fall slower", "Your game doesn't freeze every time you fall. Lag Fly does that on purpose, so they come down in slow motion.");
		a(Group.MOVE, "Fast Fall", "fell faster than you can", "Everyone falls at the same speed. Falling faster gets them out of a fight or down a hole in no time.");
		a(Group.MOVE, "Elytra Fly", "flew an elytra in a way it can't go", "An elytra slowly sinks unless you dive first or use a rocket. Both are counted in, theirs still stayed up.");
		a(Group.MOVE, "Elytra Speed", "flew an elytra faster than it goes", "Rockets get you to about 33 blocks a second, and only a steep dive is faster. Both are counted in.");
		a(Group.MOVE, "Fly Speed", "flew faster than they're allowed to", "They're allowed to fly, but only as fast as the server lets them. They went faster than that.");
		a(Group.MOVE, "Jesus", "walked on water or lava", "You sink in water and lava unless you swim. Jesus lets them walk on top like it's solid ground.");
		a(Group.MOVE, "Fast Swim", "went through water or lava too fast", "Swimming gets you to about 4 blocks a second. Depth Strider and Dolphin's Grace are counted in.");
		a(Group.MOVE, "Fast Climb", "went up a ladder or vine too fast", "Ladders and vines have one climbing speed for everyone. They went up faster than that.");
		a(Group.MOVE, "Spider", "climbed straight up a wall", "You can only climb things like ladders and vines. Spider lets them go straight up any wall.");
		a(Group.MOVE, "Step", "went up a block without jumping", "You have to jump to get up a full block. Step lets them walk right up like it's a stair.");
		a(Group.MOVE, "Reverse Step", "dropped off a block way too fast", "When you walk off a block you fall slowly at first. Reverse Step snaps them down right away.");
		a(Group.MOVE, "Safe Walk", "stopped right at an edge without sneaking", "You walk off an edge unless you're sneaking. Safe Walk stops them right there, mostly for bridging.");
		a(Group.MOVE, "Phase", "went through a block", "Nobody can walk into a solid block. Phase takes them through walls and into other people's bases.");
		a(Group.MOVE, "Click TP", "jumped to another spot in one go", "You have to walk the whole way. They skipped it, and the server didn't teleport them.");
		a(Group.MOVE, "Teleport", "jumped into a place their game hadn't loaded yet", "You have to walk the whole way, and the place has to load first. The server didn't teleport them.");
		a(Group.MOVE, "Movement", "ended up somewhere you can't get to like that", "Walking and jumping only get you to certain spots. Where they ended up isn't one of them.");
		a(Group.MOVE, "Speed", "went faster than you can", "Sprinting is about 5.6 blocks a second and sprint jumping about 7. Speed effects and ice are counted in.");
		a(Group.MOVE, "Air Speed", "sped up in mid-air", "You can barely speed up in the air. They got faster up there than any jump gives you.");
		a(Group.MOVE, "Bhop", "hopped along faster than you can run", "Sprint jumping gets you about 7 blocks a second. Bhop does tiny quick hops that are faster than that.");
		a(Group.MOVE, "No Slow", "didn't slow down when they had to", "Eating slows you down a lot, and so do cobwebs. No Slow lets them keep going at normal speed.");
		a(Group.MOVE, "Keep Sprint", "kept sprinting when you have to stop", "You can't sprint with 3 drumsticks or less, or while you're blind. They kept going at sprint speed.");
		a(Group.MOVE, "Omni Sprint", "sprinted sideways or backwards", "You can only sprint forwards. Sprinting sideways or backwards makes them harder to hit in a fight.");
		a(Group.MOVE, "Blind Sprint", "started sprinting while they were blind", "The game doesn't let you start a sprint while you're blind. Theirs did it anyway.");
		a(Group.MOVE, "Hungry Sprint", "started sprinting with almost no food left", "With 3 drumsticks or less the game doesn't let you start a sprint. Theirs did it anyway.");
		a(Group.MOVE, "Anti Slowness", "didn't slow down with Slowness on them", "The Slowness effect makes everyone slower. They moved like they didn't have it.");
		a(Group.MOVE, "Anti Levitation", "didn't go up with Levitation on them", "Levitation lifts you up and you can't stop it. They stayed down like they didn't have it.");
		a(Group.MOVE, "Anti Water Push", "didn't get moved by flowing water", "Flowing water pushes everyone along. They were in it and didn't move the way you have to.");
		a(Group.MOVE, "No Push", "didn't get shoved by someone right next to them", "Players and mobs shove you when you're too close to them. They didn't budge.");
		a(Group.MOVE, "Anti-Knockback", "got hit and didn't fly back", "A hit throws you back. Without that nobody can combo them or knock them off something.");
		a(Group.MOVE, "Velocity", "got hit and didn't fly back", "A hit throws you back. Without that nobody can combo them or knock them off something.");
		a(Group.MOVE, "No Fall", "faked a landing to skip fall damage", "Falling more than 3 blocks hurts. No Fall tells the server they already landed, so they take no damage.");
		a(Group.MOVE, "Trident Boost", "went faster with Riptide than it throws you", "Each level of Riptide throws you at a set speed. Theirs was faster than their trident can do.");
		a(Group.MOVE, "Boat Fly", "flew with a boat", "A boat falls when there's nothing under it. Nothing in the game makes one fly.");
		a(Group.MOVE, "Boat Speed", "drove a boat faster than it goes", "A boat does about 8 blocks a second on water. Ice makes it way faster, and that's counted in.");
		a(Group.MOVE, "Vehicle Fly", "stayed in the air with what they ride", "What they were riding can't fly. It stayed up there with nothing under it.");
		a(Group.MOVE, "Vehicle Speed", "rode faster than what they ride can go", "Everything you can ride has a top speed, and boosts are counted in. Theirs went past it.");
		a(Group.MOVE, "Entity Control", "steered something they can't steer", "You need a saddle to steer a horse, or a carrot on a stick for a pig. They steered without it.");
		a(Group.MOVE, "Timer", "ran their game faster than normal", "Minecraft runs at one speed for everyone. Timer speeds up their whole game, so they do everything faster.");
		a(Group.MOVE, "Blink", "froze for a moment and then did everything at once", "Blink holds back what they do and lets it all out at once. For others they seem to teleport.");
		a(Group.MOVE, "Anti Hunger", "hid that they were sprinting", "Sprinting makes you hungry. Anti Hunger hides it from the server so their food bar stays full.");
		a(Group.MOVE, "Sprint Spam", "started sprinting twice in a row without stopping", "You have to stop sprinting before you can start again. The normal game never says start twice.");
		a(Group.MOVE, "Fake Flying", "started flying without being allowed to", "Their game said they're flying now, but nobody gave them fly. A normal game never does that.");

		// ------------------------------------------------------------ fighting
		a(Group.FIGHT, "Reach", "hit someone from too far away", "You can only hit what's within 3 blocks. With more reach they hit people who can't hit them back.");
		a(Group.FIGHT, "Hitboxes", "hit someone while aiming just past them", "Your crosshair has to be on someone to hit them. This makes everyone wider, so near misses still hit.");
		a(Group.FIGHT, "Kill Aura", "hit in a way you can't by hand", "You have to look at what you hit. Kill Aura hits whoever is close, no matter where they look.");
		a(Group.FIGHT, "Multi Aura", "hit more than one target in the same moment", "You only have one crosshair, so you hit one thing at a time. Sweeping edge doesn't count here.");
		a(Group.FIGHT, "Hit Through Wall", "hit someone through a wall", "A wall stops your hits. Theirs went right through like it wasn't there.");
		a(Group.FIGHT, "No Swing", "hit without their arm moving", "Every hit swings your arm. No Swing hides that, so nobody sees the hits coming.");
		a(Group.FIGHT, "Hit While Using", "hit while they were using an item", "You can't hit while you're eating or drawing a bow. Your game makes you stop first.");
		a(Group.FIGHT, "Auto Block", "hit with their shield still up", "You have to lower your shield to hit. Auto Block hits with it still up, so they're never open.");
		a(Group.FIGHT, "Criticals", "faked a tiny hop right when they hit", "You only get a crit while you're falling. This fakes a tiny hop so every hit is one.");
		a(Group.FIGHT, "Mace Damage", "faked a fall right before a mace hit", "A mace hits harder the further you fall. They fake the fall, so they get the damage for free.");
		a(Group.FIGHT, "Arrow Damage", "faked a run-up before they shot", "Arrows hit harder the faster they fly. They fake a run-up, so a normal bow hits way too hard.");
		a(Group.FIGHT, "Attribute Swap", "hit and switched items in the same moment", "They switch items in the middle of a hit, so it gets the best of both. No hand is that quick.");
		a(Group.FIGHT, "Fast Bow", "started to draw again the very moment they let go", "After a shot it takes a moment before you can draw again. Fast Bow skips that and shoots way faster.");
		a(Group.FIGHT, "Auto Crystal", "used crystals faster than you can by hand", "Placing and hitting crystals takes aim and a moment each. Auto Crystal does both for them.");
		a(Group.FIGHT, "Anchor Macro", "used an anchor faster than you can by hand", "An anchor needs glowstone and then a click with something else. A macro does both in one moment.");

		// ------------------------------------------------------------ blocks
		a(Group.BLOCK, "Scaffold", "placed a block they weren't looking at", "You can only place a block on something you're looking at. Scaffold places them behind your back while you keep running.");
		a(Group.BLOCK, "Tower", "went straight up on blocks they placed under themselves", "Going straight up means jumping and placing under you each time. Tower does it for them, way faster.");
		a(Group.BLOCK, "Auto Build", "placed blocks without aiming at them", "A mod places the blocks for them, mostly from a plan. By hand you look at every spot you place on.");
		a(Group.BLOCK, "Surround", "put blocks all around themselves in one go", "Surround puts obsidian around them in one go so crystals can't hurt them. By hand you turn to each side.");
		a(Group.BLOCK, "Auto Trap", "boxed someone in with blocks in one go", "Auto Trap boxes other players in by itself. By hand you'd have to aim at every single block.");
		a(Group.BLOCK, "Auto Web", "put cobwebs on someone without aiming", "Auto Web puts cobwebs on people near them by itself. By hand you'd have to aim each time.");
		a(Group.BLOCK, "Chest Aura", "clicked a chest they weren't looking at", "You have to look at a chest to open it. Chest Aura opens every one near them by itself.");
		a(Group.BLOCK, "Auto Interact", "clicked a block they weren't looking at", "You can only use the block you're looking at. A mod clicked other ones for them.");
		a(Group.BLOCK, "Fast Break", "broke a block too fast", "Every block takes a set time to break. Efficiency and Haste are counted in and they were still faster.");
		a(Group.BLOCK, "Instant Rebreak", "broke a block again right away", "A block that comes back has to be mined from the start again. Theirs broke right away.");
		a(Group.BLOCK, "Haste", "dug like they have more Haste than they do", "The server didn't give them that Haste. Some cheats turn it on just for themselves.");
		a(Group.BLOCK, "Anti Fatigue", "dug at normal speed with Mining Fatigue on them", "Mining Fatigue makes digging really slow. They dug like they didn't have it.");
		a(Group.BLOCK, "Nuker", "dug a block they weren't looking at", "You can only break the block you're looking at. Nuker breaks everything around them by itself.");
		a(Group.BLOCK, "Ghost Hand", "clicked a block through a wall", "You can't reach a block behind another one. Ghost Hand goes right through, like into a chest behind a wall.");
		a(Group.BLOCK, "Block Reach", "clicked a block that's too far away", "You can reach blocks up to 4.5 blocks away. They got to one further out.");
		a(Group.BLOCK, "No Entity Trace", "clicked a block right through someone in the way", "When someone stands in the way, your click hits them. Theirs went through to the block behind.");
		a(Group.BLOCK, "No Mining Trace", "dug a block right through someone in the way", "When someone stands in front of a block you hit them first. Theirs went right through to the block.");
		a(Group.BLOCK, "Air Place", "placed a block against thin air", "You can only place a block against another block. They put one where there was nothing to put it on.");
		a(Group.BLOCK, "Liquid Interact", "placed a block against water or lava", "You can't place a block against water or lava, your click goes right through it. Theirs didn't.");
		a(Group.BLOCK, "Wrong Side", "clicked a side of a block that faces away from them", "You can only click the sides of a block that you can see. They clicked one on the back.");
		a(Group.BLOCK, "Multi Place", "clicked two different spots in the same moment", "You can only aim at one spot at a time. They clicked two at once, and no mouse does that.");
		a(Group.BLOCK, "Multitask", "did two things at once", "You can only aim at one thing at a time. They did two things in the same moment.");

		// ------------------------------------------------------------ items
		a(Group.ITEMS, "Auto Totem", "moved a totem with no inventory open", "To move a totem you open your inventory, and then you can't hit or turn. They did both at once.");
		a(Group.ITEMS, "Offhand", "put something in their other hand with no inventory open", "With your inventory open you can't hit or turn. They moved an item to their other hand while doing that.");
		a(Group.ITEMS, "Auto Armor", "changed armor with no inventory open", "With your inventory open you can't hit or turn. They changed armor right in the middle of that.");
		a(Group.ITEMS, "Chest Swap", "swapped elytra and chestplate with no inventory open", "With your inventory open you can't hit or turn. Their elytra and chestplate got swapped during that.");
		a(Group.ITEMS, "Chest Stealer", "took items out of a chest that wasn't open on their screen", "With a chest open you can't hit or turn. They did, so a mod took the items out for them.");
		a(Group.ITEMS, "Inventory Cleaner", "threw items out with no inventory open", "You have to open your inventory to throw things out of it. Theirs was closed.");
		a(Group.ITEMS, "Inventory Click", "moved items with no inventory open", "You have to open your inventory to move things in it. Theirs was closed.");
		a(Group.ITEMS, "Fast Use", "used an item again the very moment they let go of one", "After you let go of an item there's a short wait before you can use it again. They skipped it.");

		// ------------------------------------------------------------ what their game says to the server
		a(Group.PACKET, "Packet Order", "did things in an order the game never does", "Your game always does things in the same order. A lot of cheats mix that up, so something on their side is changed.");
		a(Group.PACKET, "Extra Move", "moved twice in the same moment", "Your game moves you once at a time. Moving twice in one moment is how cheats fake a jump or a fall.");
		a(Group.PACKET, "Slot Spam", "switched hotbar slots like a macro", "Nobody presses that many number keys in one moment. A mod that switches items for them does.");
		a(Group.PACKET, "Bad Slot", "picked a hotbar slot that doesn't exist", "The hotbar has 9 slots. Their game asked for one that isn't there, and no key does that.");
		a(Group.PACKET, "Bad Rotation", "looked further up or down than you can", "You can't look further than straight up or straight down. Their head went past that.");
		a(Group.PACKET, "Action In Menu", "did something in the world with a menu open", "With a menu open your mouse only works in that menu. They did something in the world anyway.");
		a(Group.PACKET, "No Teleport", "got teleported and never went there", "When the server moves you, your game goes there. Theirs was told to and never did.");
		a(Group.PACKET, "No Rotate", "kept looking the same way when a teleport should have turned them", "That teleport should have turned their head too. Some cheats skip that so their aim isn't messed up.");
		a(Group.PACKET, "Ping Spoof", "didn't answer the server but kept playing", "They stopped answering the server but played on. It makes them look laggy so their cheats get through.");
		a(Group.PACKET, "Packet Spam", "sent the server way too much at once", "No normal game sends that much. People do this to make a server lag or crash.");

		// ------------------------------------------------------------ bots
		a(Group.BOT, "Baritone", "moved and dug like a bot", "Baritone is a bot that walks and mines by itself. They can be AFK and it just keeps going.");
		a(Group.BOT, "Area Miner", "dug out an area block by block like a machine", "A mod digs out a whole area for them, block after block. Nobody aims that evenly by hand.");
		a(Group.BOT, "Dig Out", "cleared out a spot like a machine", "A mod clears out the whole spot for them. By hand you'd miss a block or look around now and then.");
		a(Group.BOT, "Auto Mine", "mined one block after the other like a machine", "A mod aims and holds the mouse button for them, so they mine without doing anything.");
	}

	/** These say what was wrong, but no cheat is called that. */
	static final Set<String> VAGUE = Set.of("Movement", "Packet Order", "Extra Move", "Slot Spam", "Action In Menu", "Wrong Side", "Multi Place", "Inventory Click",
			"Auto Interact", "Bad Slot", "Bad Rotation", "Sprint Spam");

	private static final String UNLOADED = "Until a place has loaded there's nothing to stand on, you just fall. They moved around in it anyway.";
	private static final String NEVER_LANDED = "Fall damage comes when your game tells the server you landed. Theirs just never did.";
	private static final String BEFORE = "You have to see something before you can hit it. A cheat hits it the instant the server sends it.";
	private static final String NO_KEY = "Your game only reads your keys and mouse at certain moments. This came in between, so a mod did it.";

	private Explain() {
	}

	static boolean known(String name) {
		return ABOUT.containsKey(name);
	}

	static Set<String> names() {
		return ABOUT.keySet();
	}

	/** The name in "Pretty sure it's ...", where the plain one sounds like something else. */
	static String called(String name) {
		return switch (name) {
			case "Jesus" -> "Jesus (walking on water)";
			case "Haste" -> "fake Haste";
			case "Teleport" -> "a teleport cheat";
			case "No Teleport" -> "a cheat that ignores teleports";
			case "Fake Flying" -> "a fly cheat";
			case "Blind Sprint", "Hungry Sprint", "Keep Sprint" -> "a sprint cheat";
			case "Offhand" -> "an offhand cheat";
			case "Hit While Using" -> "a cheat to hit while using items";
			case "Hit Through Wall" -> "a cheat that hits through walls";
			case "Mace Damage" -> "a mace damage cheat";
			case "Arrow Damage" -> "an arrow damage cheat";
			case "Packet Spam" -> "a cheat that spams the server";
			default -> name;
		};
	}

	/** What else could have done it, "" if nothing we know of. */
	static String caveat(String name, String d) {
		return switch (name) {
			case "Auto Totem", "Offhand", "Inventory Click", "Inventory Cleaner" -> d.contains("inventory was open") || d.contains("popped") ? "An auto refill mod can do this too." : "";
			case "Chest Swap" -> "An elytra swap mod can do this too.";
			case "Auto Armor" -> "Some inventory mods can do this too.";
			case "Air Place", "Multi Place", "Wrong Side", "Auto Interact" -> "A building mod like Litematica can do this too.";
			case "Scaffold" -> d.contains("isn't where it looked") ? "A building mod like Litematica can do this too." : "";
			case "Packet Order", "Slot Spam" -> "Some normal mods do this too.";
			case "Lag Fly" -> "A really slow PC can look like this too.";
			case "Blink" -> shaky(name, d) ? "A really bad connection can look like this too." : "";
			default -> "";
		};
	}

	/** A connection that's really bad gets the same flag, so this one alone never makes it sure. */
	static boolean shaky(String name, String d) {
		return name.equals("Blink") && d.contains("twice in a minute");
	}

	static About about(Check c, String type) {
		About a = ABOUT.get(type);
		if (a == null && c == Check.BOT) return new About(Group.BOT, "played like a machine", "A mod does this for them. Nobody plays that evenly by hand.");
		if (a == null) return new About(group(c), "did something the normal game doesn't do", "The normal game doesn't let you do this. Something on their side changes how it works.");
		if (c != Check.BOT || a.group == Group.BOT) return a;
		return new About(Group.BOT, a.did, type.equals("Auto Build") ? "A mod places the blocks for them, mostly from a plan. Nobody aims that evenly by hand." : a.why);
	}

	private static Group group(Check c) {
		return switch (c) {
			case MOVEMENT, FLY, SPEED, VELOCITY, GROUND, TIMER, SPRINT, VEHICLE -> Group.MOVE;
			case REACH, AIM, MULTI, SWING, GHOST, BUSY -> Group.FIGHT;
			case WALL, PLACE, BREAK, NUKER -> Group.BLOCK;
			case INVENTORY -> Group.ITEMS;
			case BOT -> Group.BOT;
			default -> Group.PACKET;
		};
	}

	// ------------------------------------------------------------ reading a flag

	/**
	 * @param doing what they were busy with, "eating" or "blocking with a shield", if anything
	 * @param click their last click on a block, null if there was none just now
	 */
	static Fact read(Check c, String type, String d, @Nullable String doing, Smart.@Nullable Act click) {
		About a = about(c, type);
		if (c == Check.BOT) return words(bot(d, a.did), a.why);
		double[] n = numbers(d);
		String did = a.did, why = a.why;
		boolean tiny = false;
		if (d.startsWith("said it was in the air") && !type.equals("No Fall")) return words("told the server they were in the air while they stood on the ground", why);
		if (d.contains("chunk it was never sent") && !type.equals("Teleport")) {
			return words(switch (type) {
				case "No Fall" -> "stood on nothing in a place their game hadn't loaded yet";
				case "Fly" -> "stayed up in a place their game hadn't loaded yet";
				default -> "moved around in a place their game hadn't loaded yet";
			}, UNLOADED);
		}
		// one step of moving, how far off it was
		if (c == Check.FLY && d.startsWith("went ") || c == Check.SPEED && d.startsWith("moved ") || c == Check.MOVEMENT) tiny = n.length > 0 && n[0] < 0.03;
		switch (type) {
			// ------------------------------------------------------------ moving
			case "Speed", "Air Speed", "Bhop", "Long Jump" -> {
				if (c == Check.SPEED && d.startsWith("moved ") && d.contains("blocks farther than it could") && n.length > 0) {
					double by = (d.contains(" a tick, ") && n.length > 1 ? n[1] : n[0]) * 20;
					String how = switch (type) {
						case "Air Speed" -> " blocks a second too fast in mid-air";
						case "Long Jump" -> " blocks a second too fast in one jump";
						default -> " blocks a second faster than you can be";
					};
					if (by >= 1) return new Fact(by, "too fast", false, why, (m, o) -> "were " + (o.isEmpty() ? "about " : "") + upTo(num(m), o) + how + o);
					did = "were a tiny bit faster than you can be";
					tiny = true;
				}
			}
			case "Lag Fly" -> {
				if (n.length > 0) {
					return new Fact(n[0], "frozen", false, why, (m, o) -> o.isEmpty() ? "froze their game in mid-air for " + secs(m * 20) : "kept freezing their game in mid-air, " + upTo(secs(m * 20), o) + " each time");
				}
			}
			case "Hover" -> {
				if (d.startsWith("hung in the air for") && n.length > 0) return new Fact(n[0], "ticks", false, why, (m, o) -> "hung in mid-air" + (o.isEmpty() ? " for " + secs(m) : o));
			}
			case "Elytra Fly" -> {
				if (d.contains("higher than an elytra can") && n.length > 1) {
					return new Fact(n[0], "too high", false, why, (m, o) -> "got " + upTo(num(m), o) + " blocks higher than an elytra can" + o);
				}
				if (d.startsWith("stopped in mid-air") && n.length > 0) return new Fact(n[0], "ticks", false, why, (m, o) -> "hung in mid-air with an elytra" + (o.isEmpty() ? " for " + secs(m) : o));
				if (d.contains("without sinking")) did = "glided on without sinking and without a rocket";
				else if (c == Check.FLY && d.startsWith("went ")) did = "flew an elytra higher than it can go";
			}
			case "Elytra Speed" -> {
				if (d.contains("blocks a tick") && n.length > 0) return speed(n[0] * 20, why, "flew an elytra at");
			}
			case "Fast Fall" -> {
				if (d.startsWith("fell ") && n.length > 1) return speed(n[0] * 20, why, "fell at");
			}
			case "Fast Swim" -> {
				if (d.contains("blocks a tick through") && n.length > 0) return speed(n[0] * 20, why, "went through water or lava at");
			}
			case "No Slow" -> {
				if (d.startsWith("moved ") && d.contains("while eating")) did = "kept going at normal speed while eating or drinking";
				else if (doing != null) did = "didn't slow down while " + doing;
				if (doing != null) why = "You get really slow while you're " + doing + ". No Slow lets them keep going at normal speed.";
			}
			case "Keep Sprint" -> {
				if (doing != null) did = "kept sprinting " + doing;
			}
			case "Omni Sprint" -> {
				if (c == Check.SPRINT) did = "sprinted without going forward";
			}
			case "Trident Boost" -> {
				if (n.length > 1) {
					double max = n[1] * 20;
					return new Fact(n[0] * 20, "blocks a second", false, why, (m, o) -> "shot off at " + upTo(num(m), o) + " blocks a second with Riptide" + (o.isEmpty() ? " (" + num(max) + " is the most)" : o));
				}
			}
			case "Boat Speed", "Vehicle Speed" -> {
				String ride = ride(d);
				if (ride.equals("a horse")) why = "The fastest horse does about 14.5 blocks a second, and potions are counted in. Theirs went past that.";
				if (n.length > 0 && d.contains("went ")) return speed(n[0] * 20, why, (type.startsWith("Boat") ? "drove " : "rode ") + ride + " at");
			}
			case "Boat Fly", "Vehicle Fly" -> {
				String ride = ride(d);
				if (d.contains(" ticks") && n.length > 0) return new Fact(n[0], "ticks", false, why, (m, o) -> "stayed in the air with " + ride + (o.isEmpty() ? " for " + secs(m) : o));
				did = "went up in the air with " + ride;
			}
			case "Entity Control" -> did = "steered " + ride(d.replace("kept steering a ", "")) + " without anything to steer it with";
			case "Click TP", "Teleport" -> {
				if (d.startsWith("stopped ") || d.startsWith("moved ") && !d.contains("farther")) {
					did = "ended up more than 3 blocks away from where they had to be";
					why = ABOUT.get("Movement").why;
				} else if (n.length > 0 && n[0] > 2) {
					String to = type.equals("Teleport") ? " blocks into a place their game hadn't loaded yet" : " blocks in one go";
					return new Fact(n[0], "blocks", false, why, (m, o) -> "jumped " + upTo(num(m), o) + to + o);
				}
			}
			case "Step" -> {
				if (d.contains("blocks up in one tick") && n.length > 0 && n[0] > 1.05) return new Fact(n[0], "up", false, why, (m, o) -> "went up " + (o.isEmpty() ? "" : "as much as ") + num(m) + " blocks without a real jump" + o);
			}
			case "High Jump" -> {
				if (d.contains("blocks up in one tick") && n.length > 0 && n[0] > 1.05) return new Fact(n[0], "up", false, why, (m, o) -> "went up " + (o.isEmpty() ? "" : "as much as ") + num(m) + " blocks in one go" + o);
			}
			case "Anti-Knockback" -> {
				if (d.startsWith("only went ") && n.length > 0) did = "barely moved when something hit them";
			}
			case "No Fall" -> {
				if (n.length > 0 && (d.contains("into a fall") || d.contains("kept falling") || d.startsWith("landed after"))) {
					boolean quiet = d.startsWith("landed after");
					return new Fact(n[0], "fell", false, quiet ? NEVER_LANDED : why,
							(m, o) -> quiet ? "fell " + num(m) + " blocks and never told the server they landed" + o : "told the server they had landed " + num(m) + " blocks into a fall, still in mid-air" + o);
				}
				if (d.startsWith("said it was on the ground") || c == Check.BADPACKETS) did = "told the server they had landed while they were still in mid-air";
				else if (d.startsWith("said it was in the air")) {
					did = "told the server they were still in the air after they had landed";
					why = NEVER_LANDED;
				}
			}
			case "Anti Hunger" -> {
				if (c == Check.SPEED || c == Check.MOVEMENT) did = "sprinted without telling the server";
			}
			case "Timer" -> {
				if (d.startsWith("ran ") && n.length > 0) return new Fact(n[0], "ms", false, why, (m, o) -> "got " + upTo(secs(m / 50), o) + " ahead of real time" + o);
			}
			case "Blink" -> {
				if (shaky(type, d)) return new Fact(0, "", false, why, (m, o) -> o.isEmpty() ? "froze for seconds, twice in a minute" : "froze for seconds each time" + o);
				did = d.startsWith("stopped sending moves") ? "froze in the middle of moving" : "froze for a moment and then did everything at once";
			}

			// ------------------------------------------------------------ fighting
			case "Reach" -> {
				if (d.contains("blocks, max") && n.length > 1 && n[0] > n[1]) {
					double max = n[1];
					String who = who(d);
					return new Fact(n[0], "away of " + max, n[0] - max < 0.1, "You can only hit what's within " + num(max) + " blocks. With more reach they hit people who can't hit them back.",
							(m, o) -> (o.isEmpty() ? "hit " + who : "hit") + " from " + upTo(over(m, max), o) + " blocks away (" + num(max) + " is the most)" + o);
				}
			}
			case "Hitboxes" -> {
				String who = who(d);
				return new Fact(0, "", false, why, (m, o) -> o.isEmpty() ? "hit " + who + " while aiming just past them" : "hit while aiming just past the target" + o);
			}
			case "Kill Aura" -> {
				String who = who(d);
				if (c == Check.AIM) {
					String off = degrees(d, n) > 0 ? " while looking " + degrees(d, n) + " degrees away from " + (who.equals("a player") ? "them" : "it") : " without looking at " + (who.equals("a player") ? "them" : "it");
					return new Fact(0, "", false, why, (m, o) -> o.isEmpty() ? "hit " + who + off : "hit without looking at the target" + o);
				}
				if (c == Check.GHOST) {
					String hit = d.startsWith("clicked") ? "clicked " : "hit ";
					if (d.contains("never sent")) {
						why = "You can't hit something your game isn't showing you. A cheat finds it and hits it anyway.";
						did = hit + who + " their game wasn't even showing them";
					} else if (d.contains("already gone")) {
						why = "You can't hit someone who's already gone from your screen. A cheat keeps going on its own.";
						did = hit + who + (who.equals("a player") ? " who" : " that") + " was already gone";
					} else {
						why = BEFORE;
						did = hit + who + " before " + (who.equals("a player") ? "they were" : "it was") + " even on their screen";
					}
				} else if (c == Check.ORDER) {
					why = "A normal game does your hit first and moves you after. Kill Aura often does it the other way round.";
					did = "hit right after moving instead of before it";
				}
			}
			case "Multi Aura" -> {
				double many = d.contains("two targets") ? 2 : n.length > 0 && d.startsWith("hit ") ? n[0] : 2;
				return new Fact(many, "targets", false, why, (m, o) -> "hit " + (m <= 2 ? "2" : upTo(num(m), o)) + " targets in the same moment" + o);
			}
			case "Hit Through Wall" -> {
				String who = who(d), wall = block(d);
				return new Fact(0, "", false, why, (m, o) -> (o.isEmpty() ? "hit " + who + " through " : "hit through ") + (wall == null ? o.isEmpty() ? "a wall" : "walls" : o.isEmpty() ? "a wall (" + wall + ")" : "walls") + o);
			}
			case "No Swing" -> {
				if (d.startsWith("stabbed")) did = "stabbed without their arm moving";
			}
			case "Hit While Using" -> {
				if (doing != null) did = "hit while " + doing;
			}
			case "Auto Block" -> {
				if (c == Check.ORDER) did = d.contains("letting go") ? "let go of their shield and hit in the same moment" : "used their shield and hit in the same moment";
			}
			case "Mace Damage" -> {
				if (d.startsWith("two movements")) did = "moved twice in the same moment with a mace in their hand";
			}
			case "Arrow Damage" -> {
				if (d.startsWith("two movements")) did = "moved twice in the same moment while they were aiming a shot";
				else if (d.contains("twice in a row")) did = "started sprinting twice in a row while they were aiming a shot";
				else if (d.contains("sprinting")) did = "sprinted without going forward while they were aiming a shot";
			}
			case "Criticals" -> {
				if (c == Check.ORDER || c == Check.BADPACKETS) did = "moved twice in the same moment to fake a tiny hop";
				else if (d.startsWith("keeps doing")) did = "kept doing tiny fake hops right before they hit";
			}
			case "Attribute Swap" -> {
				String first = verb(after(d, "right after "));
				if (first != null) did = first + " and switched items in the same moment";
			}
			case "Auto Crystal" -> {
				if (d.contains("isn't where it looked")) {
					did = "placed a crystal where they weren't looking";
					why = "You have to look at the block you put a crystal on. Auto Crystal does it without looking.";
				} else if (d.contains("answered a ping right after")) {
					did = "hit".equals(verb(after(d, "right after "))) ? "hit a crystal without clicking" : "used a crystal without clicking";
					why = NO_KEY;
				} else if (d.contains("before the client could have it") || d.contains("still reading")) {
					did = (d.startsWith("clicked") ? "clicked" : "hit") + " a crystal before it was even on their screen";
					why = BEFORE;
				} else if (d.contains("never sent")) {
					did = "hit a crystal their game wasn't even showing them";
					why = "You can't hit something your game isn't showing you. A cheat finds it and hits it anyway.";
				} else if (d.contains("already gone")) did = "hit a crystal that was already gone";
				else if (d.contains("changed hotbar slot")) did = both(d) + " and switched slots in the same moment while using a crystal";
				else if (d.startsWith("hit right after")) did = "hit a crystal and used an item in the same moment";
				else if (d.contains("two spots on the same")) did = "used a crystal and clicked two spots of a block in the same moment";
				else if (d.contains("right after") || d.contains("two different blocks")) did = "used a crystal and clicked something else in the same moment";
			}
			case "Anchor Macro" -> {
				if (d.contains("isn't where it looked")) {
					did = "clicked an anchor they weren't looking at";
					why = "You have to look at an anchor to fill it or set it off. A macro does it without looking.";
				} else if (d.contains("answered a ping")) {
					did = "used an anchor without clicking";
					why = NO_KEY;
				} else if (d.contains("changed hotbar slot")) did = both(d) + " and switched slots in the same moment while using an anchor";
				else if (d.contains("two spots on the same")) did = "used an anchor and clicked two spots of a block in the same moment";
				else if (d.contains("right after") || d.contains("two different blocks")) did = "used an anchor and clicked something else in the same moment";
			}

			// ------------------------------------------------------------ blocks
			case "Scaffold" -> {
				String verb = click == null || click.kind == Smart.Kind.PLACE ? "placed a block" : "clicked a block";
				double off = 0;
				if (degrees(d, n) > 0) did = verb + " while looking " + degrees(d, n) + " degrees away from it";
				else if (d.contains("off its look") && n.length > 0) {
					off = n[0];
					did = verb + (off >= 1 ? " " + num(off) + " blocks away from" : " a bit off from") + " where they were looking";
				} else if (d.endsWith("isn't where it looked")) did = verb + " behind their back";
				String one = did;
				return new Fact(off, "", off > 0 && off < 0.1, why, (m, o) -> o.isEmpty() ? one : verb.replace("a block", "blocks") + " they weren't looking at" + o);
			}
			case "Auto Interact", "Chest Aura" -> {
				String what = type.equals("Chest Aura") && click != null ? click.what : "block";
				return new Fact(0, "", false, why, (m, o) -> (o.isEmpty() ? "clicked a " + what + " they weren't looking at" : "clicked " + many(what) + " they weren't looking at") + o);
			}
			case "Nuker" -> {
				if (d.contains("in one tick")) {
					double many = d.contains("two blocks") || n.length == 0 ? 2 : n[0];
					return new Fact(many, "blocks", false, "You can only dig one block at a time. Nuker starts on several in the same moment.",
							(m, o) -> "started digging " + (m <= 2 ? "2" : upTo(num(m), o)) + " blocks in the same moment" + o);
				}
				if (degrees(d, n) > 0) did = "dug a block while looking " + degrees(d, n) + " degrees away from it";
				String one = did;
				return new Fact(0, "", false, why, (m, o) -> o.isEmpty() ? one : "dug blocks they weren't looking at" + o);
			}
			case "Block Reach" -> {
				if (d.contains("blocks away") && d.contains("max") && n.length > 1 && n[0] > n[1]) {
					double max = n[1];
					String verb = c == Check.BREAK ? "dug" : "clicked";
					return new Fact(n[0], "away of " + max, n[0] - max < 0.1, "You can reach blocks up to " + num(max) + " blocks away. They got to one further out.",
							(m, o) -> verb + (o.isEmpty() ? " a block " : " blocks ") + upTo(over(m, max), o) + " blocks away (" + num(max) + " is the most)" + o);
				}
			}
			case "Ghost Hand" -> {
				boolean dug = d.startsWith("started breaking"), closed = d.contains("all around it");
				String verb = dug ? "dug " : "clicked ", what = !dug && click != null && click.kind == Smart.Kind.OPEN ? click.what : "block";
				return new Fact(0, "", false, why, (m, o) -> verb + (o.isEmpty() ? "a " + what + (closed ? " that was closed in on every side" : " through a wall")
						: many(what) + (closed ? " that were closed in on every side" : " through walls")) + o);
			}
			case "No Entity Trace", "No Mining Trace" -> {
				String who = who(d);
				did = (type.equals("No Entity Trace") ? "clicked" : "dug") + " a block right through " + who + (who.equals("a player") ? " who" : " that") + " was in the way";
			}
			case "Liquid Interact" -> {
				if (d.toLowerCase(Locale.ROOT).contains("lava")) did = "placed a block against lava";
				else if (d.toLowerCase(Locale.ROOT).contains("water")) did = "placed a block against water";
			}
			case "Fast Break" -> {
				if (d.contains("% of the time") && n.length > 1 && n[1] < 100) {
					did = "broke their last " + num(n[0]) + " blocks in " + Math.round(n[1]) + "% of the time that takes";
				} else if (d.contains("skipped the wait")) {
					why = "After a block breaks there's a short wait before you can dig the next one. They skipped it.";
					did = "dug the next block with no wait after the last one";
				} else if (d.contains("a tick too fast")) {
					did = "kept breaking blocks a tiny bit too fast";
					tiny = true;
				} else if (d.contains("in the same tick") || d.contains("in one tick")) {
					why = "You break one block at a time. They finished one and went on to the next in the same moment.";
					did = d.startsWith("finished two") ? "finished two blocks in the same moment" : "finished a block and started the next in the same moment";
				} else if (n.length > 1 && d.contains("needs")) return dug(n, why, "broke a block #", "broke blocks too fast");
			}
			case "Instant Rebreak" -> {
				if (d.contains("never started")) {
					did = "broke a block without ever digging it";
					why = "You have to dig a block before it breaks. Theirs broke without them ever starting on it.";
				} else if (n.length > 1 && d.contains("needs")) return dug(n, why, "broke a block again #", "broke the same blocks again too fast");
			}
			case "Haste" -> {
				Matcher m = HASTE.matcher(d);
				if (m.find()) did = "dug as fast as with " + m.group(1) + " but " + (m.group(2) == null ? "don't have Haste" : "only have " + m.group(2));
			}
			case "Anti Fatigue" -> {
				if (n.length > 1 && d.contains("needs")) return dug(n, why, "broke a block # with Mining Fatigue on them", "broke blocks too fast with Mining Fatigue on them");
			}
			case "Multitask" -> {
				if (c == Check.BUSY) {
					String what = verb(d);
					did = (what == null ? "did something" : what) + " while " + (doing == null ? "using an item" : doing);
					why = "You can't dig or place while you're eating or drawing a bow. The game makes you finish first.";
				} else if (d.startsWith("hit right after ")) {
					String first = verb(after(d, "right after "));
					if (first != null) did = first + " and hit in the same moment";
				} else did = "clicked two different things in the same moment";
			}

			// ------------------------------------------------------------ items
			case "Fast Use" -> {
				String what = verb(d);
				if (what != null && !what.equals("used an item")) {
					did = what + " the very moment they let go of an item";
					why = "After you let go of an item there's a short wait before you can click again. They skipped it.";
				}
			}
			case "Auto Totem", "Offhand", "Auto Armor", "Chest Swap", "Inventory Click", "Inventory Cleaner", "Chest Stealer" -> {
				String thing = switch (type) {
					case "Auto Totem" -> "moved a totem";
					case "Offhand" -> "moved an item to their other hand";
					case "Auto Armor" -> "changed armor";
					case "Chest Swap" -> "swapped elytra and chestplate";
					case "Inventory Cleaner" -> "threw items out";
					case "Chest Stealer" -> "took items out of a chest";
					default -> "moved items";
				};
				if (c == Check.INVENTORY && d.contains("popped") && n.length > 0) {
					did = "grabbed a new totem " + (n[0] < 100 ? "right when" : num(n[0] / 1000) + " seconds after") + " the last one popped";
					why = "It takes a moment to see that your totem popped and grab the next one. Theirs was there right away.";
				} else if (c == Check.INVENTORY && d.contains("turned right through")) did = "kept looking around while they " + thing;
				else if (c == Check.INVENTORY) {
					String first = verb(d.startsWith("moved items") ? after(d, "right after ") : d);
					if (first != null) did = first + " and " + thing + " in the same moment";
				} else if (type.equals("Offhand")) {
					String first = verb(after(d, "right after "));
					did = (first == null ? "did something" : first) + " and swapped hands in the same moment";
					why = "You can't swap hands in the middle of something else. A mod did that for them.";
				} else if (d.contains("answered a ping")) {
					did = "got a new totem in their hand without pressing a key";
					why = NO_KEY;
				}
			}

			// ------------------------------------------------------------ what their game says to the server
			case "Packet Order" -> {
				String what = verb(d.startsWith("answered") ? after(d, "right after ") : d);
				if (d.startsWith("answered")) {
					did = (what == null ? "did something" : what) + " at a moment when the game doesn't read any keys";
					why = "Your game only reads your keys at certain moments. This came in between, so it came from a mod.";
				} else if (what != null && d.contains("after movement")) did = what + " right after moving instead of before it";
				else if (what != null && d.contains("after finishing a block")) did = what + " in the same moment they finished breaking a block";
				else if (what != null && verb(after(d, "right after ")) != null) did = both(d) + " and " + what + " in the same moment";
			}
			case "Slot Spam" -> {
				if (d.startsWith("same hotbar slot")) {
					did = "picked the hotbar slot they already had";
					why = "Your game only tells the server when you change your slot. Theirs picked the one it already had.";
				} else if (n.length > 0 && n[0] > 1) {
					return new Fact(n[0], "slots", false, why, (m, o) -> "switched hotbar slots " + (o.isEmpty() ? num(m) + " times" : "several times") + " in the same moment" + o);
				}
			}
			case "Bad Rotation" -> {
				if (n.length > 0 && n[0] > 90) did = "looked " + num(Math.ceil(n[0])) + " degrees up or down (90 is the most)";
			}
			case "Action In Menu" -> {
				String what = verb(d);
				if (what != null) did = (what.equals("hit") ? "hit something" : what) + " while they had a menu open";
			}
			case "Ping Spoof" -> {
				if (d.contains("never sent")) {
					did = "answered a question the server never asked";
					why = "The server asks every game now and then if it's still there. Theirs answered without being asked.";
				} else if (d.startsWith("no answer") && n.length > 0) did = "didn't answer the server for " + num(n[0]) + " seconds but kept playing";
			}
			case "Packet Spam" -> {
				if (n.length > 1) return new Fact(n[n.length - 1], "a second", false, why, (m, o) -> "sent the server " + upTo(num(m), o) + " things in one second" + o);
			}
			default -> {
			}
		}
		String said = did;
		return new Fact(0, "", tiny, why, (m, o) -> said + o);
	}

	/** "... while looking 70 degrees away from it", 0 when it doesn't say. */
	private static int degrees(String d, double[] n) {
		double v = d.contains("degrees away") && n.length > 0 ? n[n.length - 1] : 0;
		return v <= 180 ? (int) Math.round(v) : 0;
	}

	private static Fact words(String did, String why) {
		return new Fact(0, "", false, why, (m, o) -> did + o);
	}

	private static Fact speed(double v, String why, String how) {
		return new Fact(v, "blocks a second", false, why, (m, o) -> how + ' ' + upTo(num(Math.rint(m)), o) + " blocks a second" + o);
	}

	/** The biggest one of several is "up to 4.6". */
	private static String upTo(String n, String often) {
		return often.isEmpty() || n.startsWith("just") || n.startsWith("over") ? n : "up to " + n;
	}

	/** "in N ticks, needs M": this one's own numbers, a list of others would be slower or faster. one: "broke a block #" */
	private static Fact dug(double[] n, String why, String one, String more) {
		String took = secs(n[0]), needs = secs(n[1]);
		boolean now = n[0] <= 1;
		return new Fact(0, "", false, why, (m, o) -> o.isEmpty() ? one.replace("#", now ? "right away" : "in " + took) + ", it needs " + needs
				: more + o + ". The last one " + (now ? "broke right away and needs " : "took " + took + " and needs ") + needs);
	}

	/** Bot flags come in words that fit after "They", (what's in brackets is for admins). With anything odd in them it's the usual sentence. */
	private static String bot(String d, String usual) {
		String s = BRACKETS.matcher(d).replaceAll("").strip();
		if (s.startsWith("They ")) s = s.substring(5);
		while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
		return s.length() < 8 || s.length() > 110 || !SENTENCE.matcher(s).find() || ODD.matcher(s).find() ? usual : Character.toLowerCase(s.charAt(0)) + s.substring(1);
	}

	/** Coordinates, words nobody outside knows, or anything that isn't a plain sentence. */
	private static final Pattern ODD = Pattern.compile("[^ -~]|\\d[\\d.]*[, ]+[-+]?\\d[\\d.]*[, ]+[-+]?\\d|\\d{5}|(?<!\\w)[-+]\\d|(?<!\\d)%| [ ,.]|[(){}\\[\\]<>!_#]|\\b(?i:ticks?|packets?|clients?|yaw|pitch|rotations?|null|nan|infinity)\\b");
	private static final Pattern BRACKETS = Pattern.compile("\\s*\\([^()]*\\)");
	/** Starts with what they did. */
	private static final Pattern SENTENCE = Pattern.compile("^(?!(?i:it|its|the|an?|is|was|no|not|they|their)\\b)[A-Za-z]{2,}(?<!ing) ");
	private static final Pattern NUMBER = Pattern.compile("(?<![\\w.])[-+]?\\d{1,300}(?:\\.\\d{1,20})?(?![\\w])");
	private static final Pattern THING = Pattern.compile("Boat|Raft|Minecart|Armor Stand|Item Frame|Painting|Leash Knot|Interaction|entity \\d");
	private static final Pattern HASTE = Pattern.compile("as fast as (Haste [IVX]{1,5}), it (?:has no Haste|only has (Haste [IVX]{1,5}))");
	private static final Pattern IN_WALL = Pattern.compile("\\(([A-Z][A-Za-z' -]{1,28}) at -?\\d");
	private static final Pattern RIDE = Pattern.compile("^([a-z][a-z' -]{1,24}?)(?: went| stayed| hung| it doesn't control|$)");

	/** The numbers in it, in order, without a minus. */
	static double[] numbers(String s) {
		Matcher m = NUMBER.matcher(s);
		double[] out = new double[4];
		int n = 0;
		while (n < out.length && m.find()) out[n++] = Math.abs(Double.parseDouble(m.group()));
		return java.util.Arrays.copyOf(out, n);
	}

	/** Who it was about, without a name. */
	private static String who(String d) {
		return d.contains("Player ") ? "a player" : d.contains("End Crystal") ? "a crystal" : THING.matcher(d).find() ? "something" : "a mob";
	}

	/** The block that was in the way, "stone", or null. */
	private static @Nullable String block(String d) {
		Matcher m = IN_WALL.matcher(d);
		return m.find() ? m.group(1).toLowerCase(Locale.ROOT) : null;
	}

	/** "an oak boat", "a horse". */
	private static String ride(String d) {
		Matcher m = RIDE.matcher(d);
		if (!m.find() || ODD.matcher(m.group(1)).find()) return "what they ride";
		String s = m.group(1).strip();
		return ("aeiou".indexOf(s.charAt(0)) >= 0 ? "an " : "a ") + s;
	}

	/** "chests", "shulker boxes" */
	static String many(String thing) {
		return thing + (thing.endsWith("x") ? "es" : "s");
	}

	/** What came first in "changed hotbar slot right after hitting in the same tick". */
	private static String both(String d) {
		String first = verb(after(d, "right after "));
		return first == null ? "did something" : first;
	}

	private static String after(String d, String mark) {
		int i = d.indexOf(mark);
		return i < 0 ? "" : d.substring(i + mark.length());
	}

	/** What a check calls something they did, the way you'd say it after "They". Null when it's none of those. */
	static @Nullable String verb(String d) {
		for (String[] v : VERBS) if (d.startsWith(v[0])) return v[1];
		return null;
	}

	/** Longer ones first where one starts like another. */
	private static final String[][] VERBS = {
			{"hitting", "hit"}, {"hit", "hit"}, {"a hit", "hit"}, {"stabb", "stabbed"}, {"a stab", "stabbed"}, {"spear stab", "stabbed"}, {"swing", "swung their arm"}, {"swung", "swung their arm"},
			{"started breaking", "dug"}, {"start breaking", "started digging"}, {"stop breaking", "stopped digging"}, {"finish breaking", "finished a block"}, {"breaking a block", "dug"},
			{"broke a block", "dug"}, {"digging", "dug"}, {"letting go of an item", "let go of an item"}, {"let go of an item", "let go of an item"}, {"changing hotbar slot", "switched slots"},
			{"changed hotbar slot", "switched slots"}, {"a hotbar change", "switched slots"}, {"hotbar change", "switched slots"}, {"swapping hands", "swapped hands"}, {"swapped hands", "swapped hands"},
			{"dropping an item", "dropped an item"}, {"dropped an item", "dropped an item"}, {"item action", "dropped or swapped an item"}, {"clicking an entity", "clicked something"},
			{"clicked an entity", "clicked something"}, {"an entity click", "clicked something"}, {"entity click", "clicked something"}, {"clicking a block", "clicked a block"},
			{"clicked a block", "clicked a block"}, {"a block click", "clicked a block"}, {"place or use a block", "clicked a block"}, {"using an item", "used an item"}, {"used an item", "used an item"},
			{"use an item", "used an item"}, {"an item use", "used an item"}, {"picking a block", "picked a block"}, {"pick block", "picked a block"}, {"picked a block", "picked a block"}};

	// ------------------------------------------------------------ numbers the way you'd say them

	/** 4.62 is "4.6", 12.3 is "12", 0.04 is "0.04". */
	static String num(double v) {
		if (!Double.isFinite(v)) return "too many";
		double a = Math.abs(v);
		if (a >= 10_000) return "over 9999";
		String s = String.format(Locale.ROOT, a >= 10 ? "%.0f" : a >= 0.1 ? "%.1f" : "%.2f", v);
		return s.contains(".") ? s.replaceAll("\\.?0+$", "") : s;
	}

	/** A number that's over a limit, so it also reads that way: 3.04 of 3 isn't "3 blocks". */
	static String over(double v, double max) {
		String s = num(v), m = num(max);
		if (!s.equals(m)) return s;
		s = String.format(Locale.ROOT, "%.2f", v).replaceAll("\\.?0+$", "");
		return s.equals(m) || !Double.isFinite(v) ? "just over " + m : s;
	}

	/** Ticks as seconds, exact enough to compare two: "0.3 seconds". */
	static String secs(double ticks) {
		double s = Math.max(0, ticks) / 20;
		return s > 0.95 && s < 1.05 ? "a second" : s >= 90 ? num(s / 60) + " minutes" : num(s) + " seconds";
	}
}
