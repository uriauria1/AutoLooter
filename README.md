# AutoLooter v7.1 (End ship looter) - Fabric mod, Minecraft 1.21.11

## Build the jar with GitHub
1. Create a new GitHub repo and push this folder to it (`git init && git add . && git commit -m init && git branch -M main && git remote add origin <your repo url> && git push -u origin main`).
2. Open the repo's **Actions** tab -> the "Build jar" run -> download the **AutoLooter-jar** artifact (unzip it for `autolooter-7.1.0.jar`).
3. Optional release: `git tag v7.1.0 && git push --tags` and the jar is attached to a GitHub Release automatically.
4. Put the jar in `.minecraft/mods` with Fabric Loader 0.18.1+ and Fabric API for 1.21.11. Keys: `]` toggle, `[` settings GUI (rebind under Controls > Miscellaneous).
If the build says a dependency version doesn't exist, update `gradle.properties` from https://fabricmc.net/develop/. Local build: `gradle build` (Java 21).

## End-ship scout + auto-fly (new)
Everything below is also in the GUI: press `[`, open the **Scout** tab (seed field, scan radius, ships-only / mode toggles, Scan now, Start/Stop auto-fly, Visit all targets, Reset visited, live nearest-targets list). Starting auto-fly closes the screen.
Seed-based finder for End Cities that have an End Ship (the one with the elytra), ported from End City Waypoints 1.5.1 (MIT).
Singleplayer reads the seed automatically; on a server run `/looter seed <seed>` first.
`/looter scan [radius]` find ships around you (HUD shows the nearest) | `/looter scanall` every city | `/looter list` nearest unvisited
`/looter go [once]` auto-fly there (elytra on, fireworks in a hand; stops when you are not gliding) | `/looter stop`
`/looter radius <n>` | `/looter mode highlands|midlands` | `/looter reset` clears visited flags. Ships within 60 blocks are marked visited.
**Xaero waypoints:** every scan adds the ships to Xaero's Minimap/World Map (End dimension, set `EndCities`; visited ones turn a different colour). Xaero isn't required - it's reached by reflection, and if it can't be reached live the waypoints are written to Xaero's file instead (rejoin the world to load them). GUI: Scout tab toggle / Add / Remove; commands: `/looter xaero on|off`, `/looter clearwp`.
After arriving, land; the looter takes over once you stop gliding (it pauses while gliding).

(The sections below describe the module; "drop the files in" no longer applies - `AutoLooterMod` already wires everything up.)


Drop **AutoLooter.java and AutoLooterScreen.java** into your modules package (fix the `package` line in both), call `tick()` every
client tick (END_CLIENT_TICK is fine), call `loadConfig()` once at startup, optionally `renderHud(ctx)` from your HUD callback,
bind `toggle()` to a key, and bind `openGui()` to a key (or to right-click on the module in your menu).

## What's new in v7 - smarter + GUI
**GUI** (`openGui()`): tabs for Loot / Move / Safety / Mend / Stats with toggles and sliders for every setting, a live status +
current-target line, an Enable/Disable button, and session stats. Changes apply instantly, are clamped to sane ranges, and are
auto-saved to `config/autolooter.properties` when the screen closes. The module pauses while any screen is open (as before).

**Smarter**
- `smartTargeting` (default on): targets are scored by value minus travel cost (distance + height difference, so it doesn't
  run up and down ship levels for a chest while a head is one deck away). Off = the old fixed order (drops > frames > heads > chests).
- `partialPaths` (default on): when the A* budget can't reach a far target it walks the best-effort hop toward it and replans from
  there, so `approachRange` can now go up to 64. Truly unreachable targets are retried after 15 s instead of being ignored for a minute.
- `avoidHostiles` / `hostileRadius` (default on, 6 blocks): pauses while a shulker or other monster is close. Endermen, endermites and
  the dragon are ignored. If something stays close for ~5 s it ignores hostiles for 30 s so it can't deadlock.
- Chest looting takes the most valuable item first (elytra/head > netherite > enchanted > diamond > the rest) and tells you if it had to
  leave valuables behind because your inventory was full.
- `checkMending` (default on): won't waste bottles on an elytra that has no Mending.
- Fixed: disabling the module while the GUI is open (or mid-mend) now puts your original offhand item back once the screen closes.
- Fixed: HUD/GUI text uses an opaque ARGB colour (newer versions don't draw alpha-0 text).
- HUD and GUI show the current target and distance (`targetInfo`).
- **Void auto-log** (`logOnVoid`, default on, multiplayer only, works even while the module is off): if you're falling fast with nothing solid or liquid under any corner of your hitbox down to the world bottom (or you're already below it), it disconnects instantly. Ignored while gliding, swimming, climbing or creative-flying, and if the chunk below isn't loaded.
New settings: logOnVoid, smartTargeting, partialPaths, avoidHostiles, hostileRadius, checkMending (all saved by save()/load()).

## What was new in v6 - auto-mend
- `autoMend` (default on): while idle (no loot target), if your WORN elytra's remaining durability is below
  `mendStartBelow` (default 0.75), it moves XP bottles to your offhand, looks straight down, and throws them at
  your feet until the elytra reaches `mendStopAt` (default 1.0 = full). Needs Mending on the elytra.
- Your original offhand item is always swapped back when it finishes, is interrupted by loot, or you disable the module.
- It never swaps out a totem of undying. It only mends standing on solid ground, and loot always takes priority.
- If the elytra stops repairing (no Mending, or the XP is going to other mending gear) it stops after ~10 bottles
  and tells you, then waits a few minutes before trying again. No bottles -> it tells you and waits.
- Notes: XP orbs repair a random damaged Mending item you're wearing/holding, so other Mending gear can soak some XP.
  Settings: autoMend, mendStartBelow, mendStopAt, mendThrowDelay (all saved by save()/load()). `bottlesUsed` is a stat.

## What was new in v5
- Pauses while levitating (shulker hits) so it never tries to walk/mine mid-air, resumes when it wears off.
- Settings persistence: `save(Path)` / `load(Path)` write/read a plain .properties file
  (e.g. `FabricLoader.getInstance().getConfigDir().resolve("autolooter.properties")`). Bad or unknown values are
  ignored and everything is clamped to sane ranges. `enabled` and the stat counters are never saved.
  Call `load()` once at startup and `save()` whenever you change a setting.

## What was new in v4
- Fixed: idle module no longer cancels your own W / space key (it only releases keys it pressed itself).
- Fixed: a lingering block entity can't make it re-target a head it already mined (live block state is checked,
  and mined spots are blacklisted).
- Enchant detection now uses data components (stable across 1.21.x) instead of a method that may differ.
- Empty-hitbox guard when computing the aim point.
- Stuck detection while walking: replans, then gives up on that target after 3 stalls.
- Won't walk for dropped items if your inventory is full.
- `stopWhenDone`: auto-disables once the head and/or elytra (whichever are enabled) are collected.
- Counters reset each time you enable it; a summary prints when you disable it.

## Features
Dragon head mining (aims at the real hitbox, line-of-sight checked), elytra frame punching, dropped-item pickup,
short-range A* pathing (walk / step up 1 / drop up to 2, never over void, lava, fire, cobweb, magma),
chest looting (valuables or everything), optional elytra auto-equip, per-target timeout + blacklist,
smooth rotation, aim-then-act next tick, random delays, safety pauses (low health, falling, gliding,
full inventory, wrong dimension), crash guard, HUD line.

## Settings (public fields)
lootHead, lootElytra, lootChests, pickupDrops, approach, autoEquipElytra, takeEverything, rotate, onlyInEnd,
notify, stopWhenDone, range, approachRange, maxTurnPerTick, minDelay, maxDelay, minHealth,
targetTimeoutTicks, blacklistTicks.

## How it was checked
v7 was only syntax-checked with javac here (no Minecraft jars available), so the new Yarn 1.21.11 names are NOT verified. The ones
most likely to need a tweak: `Enchantments.MENDING` / `RegistryEntry.matchesKey` / `ItemEnchantmentsComponent.getEnchantments()` (mending check),
`Monster` + `EntityType.ENDER_DRAGON/ENDERMAN/ENDERMITE` (hostile check), and in the screen `SliderWidget`, `ButtonWidget.builder`,
`clearAndInit()`, `drawCenteredTextWithShadow`. If anything fails to resolve, send me the compiler error. The v6 logic was simulated
against a stub API in v6; v7's changes were not re-simulated.

## Limits
- Pathing is still walk-only A* (hops with partialPaths). It won't bridge void gaps or break blocks; use Baritone for long trips.
- Mojang-mapping equivalents are at the bottom of the Java file.
