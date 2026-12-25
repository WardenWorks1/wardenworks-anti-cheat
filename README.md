# WardenWorks Anti-Cheat

Server-side anti-cheat plugin for Paper, Purpur and Spigot, Minecraft 1.21.2 to 26.2. Players don't install anything.

## Setup

Grab the jar from [Releases](https://github.com/WardenWorks1/wardenworks-anti-cheat/releases), put it in your `plugins` folder and restart. The same jar works on every version. The config gets made at `plugins/WardenWorksAntiCheat/config.json`. Run `/anticheat reload` after you change it.

Want to see what it does before it touches anyone? Set `"silent": true`. Then it only writes to `logs/wardenworks-anti-cheat/`.

It's still a beta. If it flags someone who wasn't cheating, open an issue and send the log lines.

On Spigot 1.21.x it works on the versions Spigot put out: 1.21.3, 1.21.4, 1.21.5, 1.21.6, 1.21.8, 1.21.10 and 1.21.11.

## How it works

Every tick it runs the player through a copy of vanilla's own movement code and checks they ended up where the game says they should. It uses ping packets to know what the client had already received, so lag doesn't cause flags. A check only fails when a normal client couldn't have done it. If it isn't sure, it lets it go. Running ahead of chunk loading doesn't help. Where the client wasn't sent the chunks yet it sees empty air, so it can only fall like in mid-air, and that gets checked too.

It catches fly, speed, step, spider, jesus, no fall, high jump, air jump, hover, glide, fast fall, reverse step, fast climb, fast swim, anti levitation, anti slowness, anti hunger, elytra fly, elytra speed, timer, blink, ping spoof, anti knockback, no push, no slow, omni sprint, keep sprint (too hungry or blind), safe walk, click tp, trident boost, auto totem, auto armor, chest swap, reach, aim, hitboxes, criticals, hitting through walls, multi aura, no swing, ghost hits, auto block, multitask, fast bow, attribute swap, fast break, speed mine, instant rebreak, nuker, ghost hand, air place, scaffold, Baritone, auto build, auto mine, area miner, dig out, liquid interact, boat fly, boat speed, horse and pig fly, horse and pig speed, lag fly, entity control, no rotate, no teleport, mace damage, arrow damage, slot spam, sprint spam and packets a real client can't send (like saying it's flying when it isn't allowed to, or hitting with a chest open). Each flag says which one it was.

Every flag does something, every time. Bad movement gets put back to the last spot where the player was legit, and if they keep at it they go back further. No fall gets its fall damage back, even when it gets put back all the way down. Bad hits, breaks and clicks get cancelled, and totems or armor swapped with no inventory open get put back. After an aim, wall or no swing flag their hits get cancelled for a second, and for 5 seconds if it happens again soon after. Staff get an alert in chat right away.

Bots that aim get caught by how they look around. Baritone shakes the view at random every tick, area miners and printers look right at the middle of every block. No hand keeps that up. It needs a few seconds of it, building takes longer. After that nothing they break or place goes through and a walking bot gets put back, for 5 seconds the first time and up to 2 minutes if it keeps going. Leaving and joining again doesn't change that. If you allow Baritone on your server, put `"Bot"` in `disabledChecks`.

Bedrock players (Geyser/Floodgate) and Java players on another version (ViaVersion) get checked too. Their game doesn't move exactly like the server's version does, so they get a bit more room. Fly, speed, jesus, no fall, boat fly, lag fly, reach, kill aura, nuker, scaffold and fast break still get stopped. Both can be turned off in the config. NPCs from other plugins aren't checked.

Java players on another version also get the PvP checks that go by the order of packets, like auto crystal, anchor macros, attribute swap and instant rebreak. On 1.9 to 1.21.1 it has to see most of them a few times before it flags, because those versions don't say when a tick is over. Bedrock doesn't get these, Geyser makes up the packets there. From the bot check it only gets the aiming part, so a builder or a miner gets caught but not one that only walks. A few small ones don't run on either, like omni sprint and sprint spam.

## What it can't catch

Some cheats only change what the player sees, or do things a normal player could do too, so the server can't tell. ESP, fullbright, name protect, auto respawn, auto fish, auto eat, auto tool, anti afk and auto clicker are like that. Fast place looks the same as clicking fast. Inventory move, chest stealer and inventory cleaner aren't checked anymore, too many normal client mods do the same thing.

A kill aura that stands still, aims right at its target and sends everything in the right order looks like a good player. It gets caught when it slips up (reach, aim, walls, hitting before it moved). Auto totem only gets caught if the player does something else in the same tick. Fast use looks the same as clicking fast.

A bot that somebody changed to look around like a person can get away with it. So can one that digs a straight tunnel and never moves the view, strip miners do the same.

Blink that lasts less than about 3 seconds looks the same as a lag spike, so only longer ones get caught. The moves still get checked either way, so they can't end up anywhere they couldn't walk. Standing still through a longer lag spike is fine too. Ping spoof gets caught once a player stops answering pings for about 35 seconds.

Mods that swap totems or armor with no inventory open will get flagged. Put `"Inventory"` in `silentChecks` if your players use those.

## Commands

- `/sus`: the flags for staff who aren't op. A menu with everyone online who got flagged, their last flags and what it looks like they're using. Click a head for all their flags, right click to watch that player. That puts you in spectator mode right behind them, more than 100 blocks away it pulls you back, and `/gms` puts you back where you were. You can also clear someone's flags in there, other staff see who did it. It never shows coordinates, F3 doesn't either while you watch. `/sus <player>` goes straight to their flags.
- `/anticheat flags off`: stop seeing flags in chat, only for you. `/anticheat flags on` brings them back
- `/anticheat flagged`: menu with everyone online who got flagged lately and when. Players who left show up again once they join back, and it starts empty after a restart. Filter by time and type of check. Click a head for their last flags, right click for info, shift click to teleport to them. Older flags are in the daily files in `logs/wardenworks-anti-cheat`.
- `/anticheat replay <player>`: watch the last 20 seconds before the anti-cheat kicked someone or they got a lot of flags. Puts you in spectator mode there and back after. `/anticheat replay stop` ends it early. They're gone after a restart.
- `/anticheat info <player>`: ping, violations, what the movement check sees
- `/anticheat debug <player>`: shows that player's checks in your action bar
- `/anticheat checks`: every check and if it's on
- `/anticheat reload`: reload the config

## Permissions

Works with LuckPerms or any other permissions plugin. Without one, ops get alerts and admin.

- `wardenworks.anticheat.sus`: /sus, give this one to your mods
- `wardenworks.anticheat.alerts`: alerts and /anticheat
- `wardenworks.anticheat.admin`: replay, debug and reload
- `wardenworks.anticheat.bypass`: never checked (nobody has it by default)

## Config

The file has a comment on every setting. The ones you'll probably touch:

- `smart`: flags say what they look like in plain words, like "Pretty sure it's Scaffold. They placed 19 blocks under themselves in 3 seconds and didn't look at 18 of them." Point at it in chat and it says why you can't do that by hand. It's on, and it only changes what you read.
- `setbacks`: put bad movement back (on)
- `cancelBadHits`: cancel hits that couldn't happen (on)
- `checkCreative`: creative players are skipped unless this is on
- `bedrock` and `otherVersions`: check Bedrock players and Java players on another version (on)
- `susRadius`: how far staff can get from the player they watch with /sus (100 blocks)
- `susCommands`: commands that still work while they watch someone. No homes or teleports, those would give away where the player lives
- `disabledChecks` and `silentChecks`: check names like `"Timer"`, off completely or log only
- `punish`: commands to run when someone hits a number of violations. By default it kicks for broken packets, not answering pings and packet floods.
- `disabledWorlds`: worlds it leaves alone

## Stats

Every 30 minutes it sends a small ping to our Discord bot so we can count servers running our stuff. It has a random server id, the plugin and Minecraft version and the player count. No IPs or names. Set `"stats": false` to turn it off.

## Building

Needs Java 21. The game's code is different in every version, so `versions/` has one build per group of versions, all from the same `src/`.

`./gradlew --no-daemon pluginJar` makes the jar for Paper, Purpur and Spigot 26.x in `build/libs/`.

Spigot 1.21.x renames the game's code differently in every release. To put those builds in the jar too, run BuildTools with `--remapped` for each Spigot version above, then `tools/build.sh`.

## Tests

`tools/selftest.sh <server jar> <folder>` starts that server with the test build (`./gradlew --no-daemon selftestPluginJar`) and fake players that send real packets over a laggy fake network. Legit ones must never get flagged, cheating ones must always get caught. Takes about a minute. Add a third argument like `x_fly,walk` to run only those.

There's also a bot for each Meteor Client movement module, copied from Meteor's source code, plus the Wurst and LiquidBounce ones that work differently. Each one plays next to a legit twin pressing the same keys (every WASD mix, with sprint, jump and sneak). The cheater has to get caught and can never end up farther or higher than its twin.

MIT license.
