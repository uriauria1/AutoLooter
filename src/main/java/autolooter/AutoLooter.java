package autolooter;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.ChestBlockEntity;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.ItemEnchantmentsComponent;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.decoration.ItemFrameEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.World;
import net.minecraft.world.chunk.WorldChunk;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * AutoLooter v7 - End ship looter (smarter targeting, partial-path walking, hostile awareness, void auto-log, in-game GUI).
 *
 * What it does:
 *  - DRAGON HEAD : finds the placed head block, aims, mines it until it's gone.
 *  - ELYTRA      : finds item frames holding an elytra and punches them.
 *  - DROPS       : walks to dropped elytra / dragon head items.
 *  - PATHING     : built-in short-range A* (walk, step up 1, drop up to 2, never over void/lava/fire).
 *  - CHESTS      : opens ship chests and shift-click-takes valuables (enchanted gear + a configurable list).
 *  - AUTO-EQUIP  : optionally swaps the elytra into your chest slot once you have one.
 *  - AUTO-MEND   : when idle and your worn elytra is worn down, throws XP bottles at your feet (offhand) until it's repaired.
 *
 * How it works:
 *  - Targets come from loaded chunks' block entities + a nearby entity query (cheap, no block scanning).
 *  - A small state machine with per-target timeouts and a blacklist, so it never gets stuck on one thing.
 *  - Line-of-sight raycasts, so it won't mine/hit through walls.
 *  - Smooth, capped rotation + randomized action delays.
 *  - Safety pauses: low health, falling, gliding, wrong dimension, no inventory space, void edges.
 *
 * Hook:  call tick() every client tick, bind toggle() to a key/command.
 * Pathing is short-range only (default 8 blocks, hard cap ~40). For long trips use Baritone/your own pathing.
 * Written against Yarn mappings (1.21.x). Mojang-mapping notes at the bottom.
 */
public class AutoLooter {

    // ------------------------------------------------------------ settings
    public boolean enabled = false;

    public boolean lootHead = true;
    public boolean lootElytra = true;
    public boolean lootChests = true;
    public boolean pickupDrops = true;       // walk to dropped elytra / dragon head items (needs approach)
    public boolean approach = true;          // walk toward targets that are out of reach
    public boolean autoEquipElytra = false;  // swaps elytra into the chest slot (takes your chestplate off!)
    public boolean takeEverything = false;   // chests: take every item instead of only valuables
    public boolean rotate = true;
    public boolean onlyInEnd = true;
    public boolean notify = true;
    public boolean autoMend = true;          // repair the worn elytra with XP bottles while idle (needs Mending on the elytra)
    public double mendStartBelow = 0.75;     // start mending when remaining durability is below this fraction
    public double mendStopAt = 1.0;          // stop at this fraction (1.0 = fully repaired)
    public int mendThrowDelay = 4;           // ticks between bottle throws
    public boolean checkMending = true;      // only mend if the worn elytra actually has Mending
    public boolean smartTargeting = true;    // pick targets by value vs. distance (and height) instead of fixed kind order
    public boolean partialPaths = true;      // walk toward far targets in hops instead of giving up when no full path fits the search
    public boolean avoidHostiles = true;     // pause while a hostile mob (shulker etc.) is close; ignores endermen/endermites/dragon
    public boolean logOnVoid = true;         // disconnect from the server if you start falling into the void (works even while the module is off)
    public double hostileRadius = 6.0;       // how close a hostile has to be to pause
    public boolean stopWhenDone = false;     // auto-disable once the head and/or elytra (whichever are enabled) are collected

    public double range = 4.5;               // clamped to vanilla reach
    public double approachRange = 8.0;       // how far away we'll start walking to a target (up to 64 with partialPaths)
    public float maxTurnPerTick = 45f;       // degrees per tick, smoother = higher stealth, slower
    public int minDelay = 1, maxDelay = 3;   // random ticks between actions
    public float minHealth = 8f;             // pause below this
    public int targetTimeoutTicks = 160;     // give up on a target after this long
    public int blacklistTicks = 1200;        // how long a failed/finished target is ignored

    // ------------------------------------------------------------ stats
    public int headsLooted, elytraLooted, itemsTaken, chestsEmptied, bottlesUsed;
    public String status = "off";
    public String targetInfo = "none";           // e.g. "HEAD 12.3m" (shown in the GUI / HUD)
    public long sessionTicks;                   // ticks since last enable

    // ------------------------------------------------------------ internals
    private enum Kind { ITEM, FRAME, HEAD, CHEST }
    private enum Phase { WORK, CHEST_OPEN, CHEST_LOOT }
    private record Target(Kind kind, BlockPos pos, net.minecraft.entity.Entity entity) {
        String key() { return entity != null ? "E" + entity.getId() : "B" + pos.asLong(); }
    }

    private final MinecraftClient mc = MinecraftClient.getInstance();
    private final Map<String, Long> blacklist = new HashMap<>();
    private Phase phase = Phase.WORK;
    private Target target;
    private long tick, nextActionTick;
    private int targetAge, openTicks, searchCooldown, hits;
    private boolean mining;
    private BlockPos openedChest;
    private List<BlockPos> path;
    private int pathIdx;
    private long pathTick;
    private String pathKey = "";
    private boolean mending;
    private int mendSwapSlot = -1, mendNoProgress, mendLastDamage;
    private long mendBlockedUntil;
    private boolean hostileCache, warnedNoMending, loggedOut;
    private int hostilePaused;
    private long hostileScanTick, hostileIgnoreUntil;
    private static final long NO_PATH_BAN_TICKS = 300;   // retry unreachable targets sooner than finished ones
    private boolean keysHeld;                // true only while WE are holding forward/jump
    private Vec3d lastPos = Vec3d.ZERO;
    private int stuckTicks, stuckCount;

    public void toggle() {
        enabled = !enabled;
        reset();
        if (enabled) { resetStats(); blacklist.clear(); hostileIgnoreUntil = 0; warnedNoMending = false; sessionTicks = 0; }
        status = enabled ? "idle" : "off";
        msg(enabled ? "Enabled" : "Disabled (heads " + headsLooted + ", elytra " + elytraLooted
                + ", items " + itemsTaken + ", chests " + chestsEmptied + ")", false);
    }

    public void resetStats() { headsLooted = elytraLooted = itemsTaken = chestsEmptied = bottlesUsed = 0; }

    private void reset() {
        stopMoving();
        target = null; targetInfo = "none"; phase = Phase.WORK; targetAge = 0; hits = 0; mining = false; path = null; stuckTicks = stuckCount = 0;
        mending = false;
        if (mc.player != null && mc.currentScreen == null) restoreOffhand(mc.player);
        if (mc.interactionManager != null) mc.interactionManager.cancelBlockBreaking();
    }

    // ------------------------------------------------------------ main loop
    public void tick() {
        try { voidGuard(); } catch (RuntimeException e) { e.printStackTrace(); }
        if (!enabled) {
            // disabled while the GUI was open (or mid-mend): put the offhand item back as soon as we can
            if (mendSwapSlot != -1 && mc.player != null && mc.currentScreen == null) restoreOffhand(mc.player);
            return;
        }
        try { tickInner(); }
        catch (RuntimeException e) {                 // never crash the game from a module
            enabled = false; reset(); status = "error";
            msg("Disabled after error: " + e, false);
            e.printStackTrace();
        }
    }

    private void tickInner() {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null || mc.interactionManager == null) return;
        tick++; sessionTicks++;

        if (onlyInEnd && mc.world.getRegistryKey() != World.END) { stopMoving(); status = "not in End"; return; }
        if (!safe(p)) { stopMoving(); return; }
        if (tick < nextActionTick) return;

        switch (phase) {
            case WORK -> {
                if (mc.currentScreen != null) return;            // don't act under a GUI we didn't open
                if (!mending && mendSwapSlot != -1) restoreOffhand(p);
                if (autoEquipElytra && tick % 20 == 0) equipElytra(p);
                work(p);
            }
            case CHEST_OPEN -> chestOpen(p);
            case CHEST_LOOT -> chestLoot(p);
        }
    }

    private boolean safe(ClientPlayerEntity p) {
        if (p.getHealth() + p.getAbsorptionAmount() < minHealth) { status = "paused: low health"; return false; }
        if (p.isGliding()) { status = "paused: gliding"; return false; }
        if (p.hasStatusEffect(StatusEffects.LEVITATION)) { status = "paused: levitating (shulker?)"; return false; }
        if (p.fallDistance > 3f) { status = "paused: falling"; return false; }
        if (hostileNear(p)) { status = "paused: hostile nearby"; return false; }
        return true;
    }

    /**
     * Shulkers (levitation) and other monsters make walking/mining/mending risky. Pauses while one is within
     * hostileRadius, but never deadlocks: after ~5 s of pausing it ignores hostiles for 30 s (kill it yourself, or move).
     * Endermen/endermites/the dragon are ignored on purpose (always around in the End; harmless unless provoked).
     */
    private boolean hostileNear(ClientPlayerEntity p) {
        if (!avoidHostiles || tick < hostileIgnoreUntil) { hostilePaused = 0; return false; }
        if (tick - hostileScanTick >= 5) {
            hostileScanTick = tick;
            Box b = p.getBoundingBox().expand(hostileRadius);
            hostileCache = !mc.world.getEntitiesByClass(LivingEntity.class, b,
                    e -> e.isAlive() && e instanceof Monster
                            && e.getType() != EntityType.ENDER_DRAGON
                            && e.getType() != EntityType.ENDERMAN
                            && e.getType() != EntityType.ENDERMITE).isEmpty();
        }
        if (!hostileCache) { hostilePaused = 0; return false; }
        if (++hostilePaused > 100) {
            hostilePaused = 0; hostileIgnoreUntil = tick + 600;
            msg("Hostile still nearby - ignoring hostiles for 30s", true);
            return false;
        }
        return true;
    }

    // ------------------------------------------------------------ void guard
    /**
     * Auto-log: if you're falling (fast, not gliding/swimming/climbing/creative-flying) and there is NO solid block or
     * fluid anywhere below you down to the world bottom (checked under the centre and all four corners of your hitbox),
     * or you're already under the world, it disconnects immediately. Multiplayer only. Runs even when the module is off.
     */
    private void voidGuard() {
        ClientPlayerEntity p = mc.player;
        if (!logOnVoid || p == null || mc.world == null || mc.getNetworkHandler() == null) { loggedOut = false; return; }
        if (mc.isInSingleplayer() || loggedOut) return;

        int bottom = mc.world.getBottomY();
        boolean danger = p.getY() < bottom;                                   // already under the world
        if (!danger && !p.isOnGround() && !p.isGliding() && !p.isTouchingWater() && !p.isClimbing()
                && !p.getAbilities().flying && p.getVelocity().y < -0.5) danger = voidBelow(p, bottom);
        if (!danger) return;

        loggedOut = true;
        String why = "AutoLooter: fell toward the void (y=" + (int) p.getY() + ")";
        System.out.println("[AutoLooter] " + why + " - disconnecting");
        enabled = false; stopMoving();
        mc.getNetworkHandler().getConnection().disconnect(Text.literal(why));
    }

    /** true only if every sampled column under the player is empty all the way down (unloaded chunk = not void). */
    private boolean voidBelow(ClientPlayerEntity p, int bottom) {
        double[][] pts = {{0, 0}, {0.3, 0.3}, {-0.3, 0.3}, {0.3, -0.3}, {-0.3, -0.3}};
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (double[] o : pts) {
            int x = MathHelper.floor(p.getX() + o[0]), z = MathHelper.floor(p.getZ() + o[1]);
            if (!mc.world.getChunkManager().isChunkLoaded(x >> 4, z >> 4)) return false;
            for (int y = p.getBlockY() - 1; y >= bottom; y--) {
                m.set(x, y, z);
                BlockState st = mc.world.getBlockState(m);
                if (!st.getCollisionShape(mc.world, m).isEmpty() || !st.getFluidState().isEmpty()) return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------ work phase
    private void work(ClientPlayerEntity p) {
        if (target != null && !valid(target)) { onTargetGone(); target = null; }

        if (target == null) {
            if (searchCooldown-- <= 0) {
                searchCooldown = 4;
                target = findTarget(p);
                targetAge = 0; hits = 0; mining = false; stuckTicks = stuckCount = 0;
                if (target != null) endMend(p);                  // loot comes first
            }
            if (target == null) {
                stopMoving(); targetInfo = "none";
                if (autoMend && mendStep(p)) return;             // idle -> repair the elytra
                status = "searching";
                if (stopWhenDone && done()) { msg("All done", false); toggle(); }
                return;
            }
        }

        if (++targetAge > targetTimeoutTicks) {
            msg("Gave up on " + target.kind().name().toLowerCase(), true);
            ban(target); mc.interactionManager.cancelBlockBreaking(); target = null; stopMoving();
            return;
        }

        Vec3d aim = aimPoint(target);
        double dist = p.getEyePos().distanceTo(aim);
        double reach = target.kind() == Kind.FRAME
                ? Math.min(range, p.getEntityInteractionRange())
                : Math.min(range, p.getBlockInteractionRange());
        boolean inReach = target.kind() != Kind.ITEM && dist <= reach;
        targetInfo = target.kind().name() + " " + String.format(Locale.ROOT, "%.1f", dist) + "m";

        if (!inReach) {
            if (!approach) { target = null; return; }
            status = "walking to " + target.kind().name().toLowerCase();
            if (!followPath(p, aim, target, reach)) {
                msg("No path to " + target.kind().name().toLowerCase() + " (retrying in " + NO_PATH_BAN_TICKS / 20 + "s)", true);
                banFor(target, NO_PATH_BAN_TICKS); target = null; stopMoving();
            }
            return;
        }

        stopMoving();
        if (!canSee(p, aim, target)) { status = "no line of sight"; return; }
        if (rotate && !aimAt(p, aim)) { status = "aiming"; return; }

        switch (target.kind()) {
            case FRAME -> {
                status = "taking elytra";
                mc.interactionManager.attackEntity(p, target.entity());
                p.swingHand(Hand.MAIN_HAND);
                hits++;
                delay();
            }
            case HEAD -> {
                status = "mining head";
                mining = true;
                mc.interactionManager.updateBlockBreakingProgress(target.pos(), facing(p, target.pos()));
                p.swingHand(Hand.MAIN_HAND);
            }
            case CHEST -> {
                if (p.getInventory().getEmptySlot() == -1) { status = "paused: inventory full"; return; }
                status = "opening chest";
                BlockPos bp = target.pos();
                mc.interactionManager.interactBlock(p, Hand.MAIN_HAND,
                        new BlockHitResult(aim, facing(p, bp), bp, false));
                openedChest = bp; openTicks = 0; phase = Phase.CHEST_OPEN;
            }
            default -> {}
        }
    }

    private boolean done() {
        if (!lootHead && !lootElytra) return false;
        return (!lootHead || headsLooted > 0) && (!lootElytra || elytraLooted > 0);
    }

    private void onTargetGone() {
        if (target.kind() == Kind.HEAD && mining) {
            headsLooted++; msg("Dragon head mined", false);
            ban(target);                                      // never re-target this spot
        } else if (target.kind() == Kind.FRAME && hits > 0) {
            elytraLooted++; msg("Elytra popped out of frame", false);
        }
        mc.interactionManager.cancelBlockBreaking();
        mining = false;
        delay();
    }

    private boolean valid(Target t) {
        switch (t.kind()) {
            case HEAD -> {
                BlockState s = mc.world.getBlockState(t.pos());
                return s.isOf(Blocks.DRAGON_HEAD) || s.isOf(Blocks.DRAGON_WALL_HEAD);
            }
            case CHEST -> { return mc.world.getBlockEntity(t.pos()) instanceof ChestBlockEntity && !banned(t); }
            case FRAME -> { return t.entity().isAlive() && ((ItemFrameEntity) t.entity()).getHeldItemStack().isOf(Items.ELYTRA); }
            case ITEM -> { return t.entity().isAlive(); }
        }
        return false;
    }

    // ------------------------------------------------------------ target search
    private Target findTarget(ClientPlayerEntity p) {
        double blockReach = Math.min(range, p.getBlockInteractionRange());
        double maxDist = approach ? Math.max(approachRange, blockReach) : blockReach;
        Vec3d eye = p.getEyePos();

        record Cand(Target t, double d) {}
        List<Cand> c = new ArrayList<>();

        // block entities in nearby loaded chunks (heads + chests) - no block scanning
        int cr = (int) Math.ceil(maxDist / 16.0);
        ChunkPos cp = p.getChunkPos();
        for (int dx = -cr; dx <= cr; dx++) for (int dz = -cr; dz <= cr; dz++) {
            WorldChunk ch = mc.world.getChunkManager().getWorldChunk(cp.x + dx, cp.z + dz);
            if (ch == null) continue;
            for (BlockEntity be : ch.getBlockEntities().values()) {
                BlockState st = mc.world.getBlockState(be.getPos());     // live state, not the possibly-stale cached one
                Kind k = null;
                if (lootHead && (st.isOf(Blocks.DRAGON_HEAD) || st.isOf(Blocks.DRAGON_WALL_HEAD))) k = Kind.HEAD;
                else if (lootChests && be instanceof ChestBlockEntity) k = Kind.CHEST;
                if (k == null) continue;
                Target t = new Target(k, be.getPos().toImmutable(), null);
                if (banned(t)) continue;
                double d = eye.distanceTo(aimPoint(t));
                if (d <= maxDist) c.add(new Cand(t, d));
            }
        }

        // entities: elytra frames + dropped trophies
        Box box = p.getBoundingBox().expand(maxDist);
        if (lootElytra) for (ItemFrameEntity f : mc.world.getEntitiesByClass(ItemFrameEntity.class, box,
                f -> f.getHeldItemStack().isOf(Items.ELYTRA))) {
            Target t = new Target(Kind.FRAME, f.getBlockPos(), f);
            if (!banned(t)) c.add(new Cand(t, eye.distanceTo(aimPoint(t))));
        }
        if (pickupDrops && approach && p.getInventory().getEmptySlot() != -1) for (ItemEntity ie : mc.world.getEntitiesByClass(ItemEntity.class, box,
                ie -> trophy(ie.getStack()))) {
            Target t = new Target(Kind.ITEM, ie.getBlockPos(), ie);
            if (!banned(t)) c.add(new Cand(t, eye.distanceTo(new Vec3d(ie.getX(), ie.getY(), ie.getZ()))));
        }

        if (c.isEmpty()) return null;
        Cand best = c.get(0);
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Cand x : c) {
            double sc = smartTargeting
                    ? score(x.t(), x.d(), Math.abs(aimPoint(x.t()).y - eye.y))
                    : -(x.t().kind().ordinal() * 1000.0 + x.d());     // classic: drops > frames > heads > chests, then nearest
            if (sc > bestScore) { bestScore = sc; best = x; }
        }
        return best.t();
    }

    /** Value of a target minus a travel cost (distance + extra for height difference, since ship levels cost time). */
    private static double score(Target t, double dist, double dy) {
        double value = switch (t.kind()) { case ITEM -> 150; case FRAME -> 100; case HEAD -> 100; case CHEST -> 40; };
        return value - 2.0 * dist - 2.0 * dy;
    }

    private boolean trophy(ItemStack s) {
        return (lootElytra && s.isOf(Items.ELYTRA)) || (lootHead && s.isOf(Items.DRAGON_HEAD));
    }

    // ------------------------------------------------------------ chests
    private void chestOpen(ClientPlayerEntity p) {
        status = "opening chest";
        if (p.currentScreenHandler instanceof GenericContainerScreenHandler && mc.currentScreen != null) {
            phase = Phase.CHEST_LOOT; delay(); return;
        }
        if (++openTicks > 30) {          // server never opened it
            banChest(openedChest); phase = Phase.WORK; target = null;
        }
    }

    private void chestLoot(ClientPlayerEntity p) {
        status = "looting chest";
        if (!(p.currentScreenHandler instanceof GenericContainerScreenHandler h)) { phase = Phase.WORK; return; }
        int slots = h.getRows() * 9;
        boolean full = p.getInventory().getEmptySlot() == -1;
        int bestSlot = -1, bestVal = 0;                       // take the most valuable thing first
        for (int i = 0; i < slots; i++) {
            ItemStack s = h.getSlot(i).getStack();
            if (s.isEmpty() || !wanted(s)) continue;
            int v = value(s);
            if (v > bestVal) { bestVal = v; bestSlot = i; }
        }
        if (bestSlot != -1) {
            if (!full) {
                mc.interactionManager.clickSlot(h.syncId, bestSlot, 0, SlotActionType.QUICK_MOVE, p);
                itemsTaken++;
                delay();
                return;
            }
            msg("Inventory full - left valuables in the chest", false);
        }
        p.closeHandledScreen();           // nothing (more) to take
        chestsEmptied++;
        banChest(openedChest);
        target = null; phase = Phase.WORK; delay();
    }

    private static boolean enchanted(ItemStack s) {
        ItemEnchantmentsComponent c = s.get(DataComponentTypes.ENCHANTMENTS);
        return c != null && !c.isEmpty();
    }

    /** Rough loot value, used to take the best stuff first. */
    private int value(ItemStack s) {
        if (s.isOf(Items.ELYTRA) || s.isOf(Items.DRAGON_HEAD)) return 100;
        if (s.isOf(Items.NETHERITE_INGOT) || s.isOf(Items.NETHERITE_SCRAP)) return 80;
        if (s.isOf(Items.ENCHANTED_BOOK)) return 60;
        if (enchanted(s)) return 55;
        if (s.isOf(Items.DIAMOND) || s.isOf(Items.DIAMOND_HELMET) || s.isOf(Items.DIAMOND_CHESTPLATE)
                || s.isOf(Items.DIAMOND_LEGGINGS) || s.isOf(Items.DIAMOND_BOOTS) || s.isOf(Items.DIAMOND_SWORD)
                || s.isOf(Items.DIAMOND_PICKAXE) || s.isOf(Items.DIAMOND_SHOVEL)) return 40;
        if (s.isOf(Items.ENDER_PEARL) || s.isOf(Items.EMERALD) || s.isOf(Items.GOLD_INGOT)
                || s.isOf(Items.SADDLE) || s.isOf(Items.DIAMOND_HORSE_ARMOR)) return 30;
        return 1;                                             // only reached with takeEverything
    }

    private boolean wanted(ItemStack s) {
        if (takeEverything) return true;
        if (s.isOf(Items.ELYTRA) || s.isOf(Items.DRAGON_HEAD)) return true;
        if (enchanted(s) || s.isOf(Items.ENCHANTED_BOOK)) return true;
        return s.isOf(Items.DIAMOND) || s.isOf(Items.EMERALD) || s.isOf(Items.GOLD_INGOT)
                || s.isOf(Items.NETHERITE_INGOT) || s.isOf(Items.NETHERITE_SCRAP)
                || s.isOf(Items.DIAMOND_HELMET) || s.isOf(Items.DIAMOND_CHESTPLATE)
                || s.isOf(Items.DIAMOND_LEGGINGS) || s.isOf(Items.DIAMOND_BOOTS)
                || s.isOf(Items.DIAMOND_SWORD) || s.isOf(Items.DIAMOND_PICKAXE)
                || s.isOf(Items.DIAMOND_SHOVEL) || s.isOf(Items.DIAMOND_HORSE_ARMOR)
                || s.isOf(Items.ENDER_PEARL) || s.isOf(Items.SADDLE);
    }

    private void banChest(BlockPos pos) {                 // also bans the other half of a double chest
        if (pos == null) return;
        blacklist.put("B" + pos.asLong(), tick + blacklistTicks);
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockPos n = pos.offset(d);
            if (mc.world.getBlockEntity(n) instanceof ChestBlockEntity)
                blacklist.put("B" + n.asLong(), tick + blacklistTicks);
        }
    }

    // ------------------------------------------------------------ elytra mending
    /**
     * Repairs the WORN elytra by throwing XP bottles straight down from the offhand (Mending repairs worn gear
     * from XP orbs). Returns true while it is busy, so the caller does nothing else this tick.
     * Safety: never touches a totem in the offhand, gives up if the elytra isn't actually repairing
     * (no Mending / orbs going to other gear), and always puts your original offhand item back.
     */
    private boolean mendStep(ClientPlayerEntity p) {
        ItemStack elytra = p.getEquippedStack(EquipmentSlot.CHEST);
        if (!elytra.isOf(Items.ELYTRA) || elytra.getMaxDamage() <= 0) { endMend(p); return false; }

        int damage = elytra.getDamage();
        double remaining = 1.0 - (double) damage / elytra.getMaxDamage();

        if (!mending) {
            if (tick < mendBlockedUntil || remaining >= mendStartBelow) return false;
            if (checkMending && !hasMending(elytra)) {
                if (!warnedNoMending) { msg("Worn elytra has no Mending - not mending it", false); warnedNoMending = true; }
                mendBlockedUntil = tick + 1200; return false;
            }
            mending = true; mendNoProgress = 0; mendLastDamage = damage;
        }
        if (remaining >= mendStopAt) {
            msg("Elytra repaired (" + bottlesUsed + " bottles used so far)", false);
            endMend(p); return false;
        }

        if (p.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING)) {          // never swap a totem out
            mendBlockedUntil = tick + 200; endMend(p); return false;
        }
        if (!p.isOnGround() || !solid(p.getBlockPos().down())) return false;   // only mend standing on solid ground

        // find bottles: offhand first, otherwise somewhere in the inventory
        int invSlot = -1;
        if (!p.getOffHandStack().isOf(Items.EXPERIENCE_BOTTLE)) {
            for (int i = 0; i < 36; i++) if (p.getInventory().getStack(i).isOf(Items.EXPERIENCE_BOTTLE)) { invSlot = i; break; }
            if (invSlot == -1) {
                msg("Elytra needs mending but you have no XP bottles", false);
                mendBlockedUntil = tick + 1200; endMend(p); return false;
            }
            int slot = invSlot < 9 ? invSlot + 36 : invSlot;             // inventory index -> screen handler slot
            mc.interactionManager.clickSlot(p.playerScreenHandler.syncId, slot, 40, SlotActionType.SWAP, p);
            mendSwapSlot = slot;
            status = "mending: bottles to offhand";
            delay();
            return true;
        }

        // look straight down first (the click happens on a later tick, after the rotation has been sent)
        if (p.getPitch() < 88f) { smoothTurn(p, p.getYaw(), 90f); status = "mending: aiming down"; return true; }

        // progress check
        if (damage < mendLastDamage) { mendLastDamage = damage; mendNoProgress = 0; }
        if (mendNoProgress >= 10) {
            msg("Elytra isn't repairing (no Mending, or the XP is going to other gear) - stopping", false);
            mendBlockedUntil = tick + 6000; endMend(p); return false;
        }

        status = "mending elytra " + Math.round(remaining * 100) + "%";
        mc.interactionManager.interactItem(p, Hand.OFF_HAND);
        p.swingHand(Hand.OFF_HAND);
        bottlesUsed++; mendNoProgress++;
        nextActionTick = tick + Math.max(1, mendThrowDelay);
        return true;
    }

    private static boolean hasMending(ItemStack s) {
        ItemEnchantmentsComponent c = s.get(DataComponentTypes.ENCHANTMENTS);
        if (c == null) return false;
        for (RegistryEntry<Enchantment> e : c.getEnchantments()) if (e.matchesKey(Enchantments.MENDING)) return true;
        return false;
    }

    private void endMend(ClientPlayerEntity p) {
        mending = false;
        restoreOffhand(p);
    }

    /** Swap the original offhand item back (same slot swap in reverse). */
    private void restoreOffhand(ClientPlayerEntity p) {
        if (mendSwapSlot == -1 || p == null || mc.interactionManager == null || mc.currentScreen != null) return;
        mc.interactionManager.clickSlot(p.playerScreenHandler.syncId, mendSwapSlot, 40, SlotActionType.SWAP, p);
        mendSwapSlot = -1;
    }

    // ------------------------------------------------------------ elytra equip
    private void equipElytra(ClientPlayerEntity p) {
        if (p.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA)) return;
        int inv = -1;
        for (int i = 0; i < 36; i++) if (p.getInventory().getStack(i).isOf(Items.ELYTRA)) { inv = i; break; }
        if (inv == -1) return;
        int slot = inv < 9 ? inv + 36 : inv;              // inventory index -> player screen handler slot
        int sync = p.playerScreenHandler.syncId;
        mc.interactionManager.clickSlot(sync, slot, 0, SlotActionType.PICKUP, p);   // pick up elytra
        mc.interactionManager.clickSlot(sync, 6, 0, SlotActionType.PICKUP, p);      // swap with chest slot
        if (!p.playerScreenHandler.getCursorStack().isEmpty())                      // put the old chestplate back
            mc.interactionManager.clickSlot(sync, slot, 0, SlotActionType.PICKUP, p);
        msg("Elytra equipped", false);
        delay();
    }

    // ------------------------------------------------------------ movement / aiming
    // ---- path following -------------------------------------------------
    /** @return false if no path exists */
    private boolean followPath(ClientPlayerEntity p, Vec3d aim, Target t, double reach) {
        if (path == null || !t.key().equals(pathKey) || pathIdx >= path.size() || tick - pathTick > 80) {
            path = findPath(p, aim, t.kind() == Kind.ITEM, reach);
            pathKey = t.key(); pathTick = tick; pathIdx = 0;
            if (path == null) return false;
            if (path.isEmpty()) { stopMoving(); return true; }   // already at the goal spot
        }

        // stuck detection: not moving while we're supposed to be walking
        Vec3d here = new Vec3d(p.getX(), p.getY(), p.getZ());
        stuckTicks = here.squaredDistanceTo(lastPos) < 0.0025 ? stuckTicks + 1 : 0;
        lastPos = here;
        if (stuckTicks > 30) {
            stuckTicks = 0; path = null;
            if (++stuckCount >= 3) return false;                  // give up on this target
            return true;                                          // replan next tick
        }

        Vec3d c = Vec3d.ofBottomCenter(path.get(pathIdx));
        if (Math.hypot(c.x - p.getX(), c.z - p.getZ()) < 0.35 && Math.abs(c.y - p.getY()) < 1.1) {
            if (++pathIdx >= path.size()) { stopMoving(); path = null; return true; }
            c = Vec3d.ofBottomCenter(path.get(pathIdx));
        }
        if (Math.hypot(c.x - p.getX(), c.z - p.getZ()) > 3.5) { path = null; return true; }   // got knocked off, replan

        float yaw = (float) (Math.toDegrees(Math.atan2(c.z - p.getZ(), c.x - p.getX())) - 90.0);
        smoothTurn(p, yaw, p.getPitch());
        boolean aligned = Math.abs(MathHelper.wrapDegrees(yaw - p.getYaw())) < 40f;
        holdKeys(aligned, (c.y > p.getY() + 0.5 || p.horizontalCollision) && p.isOnGround());
        return true;
    }

    private boolean passable(BlockPos b) {
        BlockState s = mc.world.getBlockState(b);
        return s.getCollisionShape(mc.world, b).isEmpty() && mc.world.getFluidState(b).isEmpty()
                && !s.isOf(Blocks.FIRE) && !s.isOf(Blocks.SOUL_FIRE) && !s.isOf(Blocks.COBWEB)
                && !s.isOf(Blocks.SWEET_BERRY_BUSH) && !s.isOf(Blocks.POWDER_SNOW);
    }

    private boolean solid(BlockPos b) {
        BlockState s = mc.world.getBlockState(b);
        return !s.getCollisionShape(mc.world, b).isEmpty() && !s.isOf(Blocks.MAGMA_BLOCK);
    }

    private boolean standable(BlockPos f) { return passable(f) && passable(f.up()) && solid(f.down()); }

    private boolean atGoal(BlockPos b, Vec3d aim, boolean itemGoal, double reach) {
        Vec3d feet = new Vec3d(b.getX() + .5, b.getY(), b.getZ() + .5);
        if (itemGoal) return feet.distanceTo(aim) < 1.0;
        return new Vec3d(feet.x, feet.y + 1.62, feet.z).distanceTo(aim) <= reach - 0.4;
    }

    private record Node(BlockPos pos, double g, double f, Node parent) {}

    /** A* on a walk grid. null = no path, empty = already at goal. Bounded so it can't lag the game. */
    private List<BlockPos> findPath(ClientPlayerEntity p, Vec3d aim, boolean itemGoal, double reach) {
        BlockPos start = p.getBlockPos();
        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::f));
        Map<Long, Double> best = new HashMap<>();
        open.add(new Node(start, 0, 0, null));
        best.put(start.asLong(), 0.0);

        int expanded = 0;
        Node closest = null;                                  // best-effort node (nearest to the goal) for partial paths
        double closestH = Double.MAX_VALUE;
        double startH = Vec3d.ofBottomCenter(start).distanceTo(aim);
        while (!open.isEmpty() && expanded++ < 3000) {
            Node n = open.poll();
            if (n.g() > best.getOrDefault(n.pos().asLong(), 1e9)) continue;
            double hn = Vec3d.ofBottomCenter(n.pos()).distanceTo(aim);
            if (hn < closestH) { closestH = hn; closest = n; }

            if (atGoal(n.pos(), aim, itemGoal, reach)) {
                LinkedList<BlockPos> out = new LinkedList<>();
                for (Node x = n; x.parent() != null; x = x.parent()) out.addFirst(x.pos());
                return out;
            }

            BlockPos cur = n.pos();
            for (Direction d : Direction.Type.HORIZONTAL) {
                BlockPos side = cur.offset(d);
                if (side.getManhattanDistance(start) > 40) continue;

                BlockPos next = null; double cost = 1;
                if (standable(side)) { next = side; }                                              // flat
                else if (passable(cur.up(2)) && standable(side.up())) { next = side.up(); cost = 1.5; }   // step up
                else if (passable(side) && passable(side.up()) && standable(side.down())) { next = side.down(); cost = 1.2; }          // drop 1
                else if (passable(side) && passable(side.up()) && passable(side.down()) && standable(side.down(2))) { next = side.down(2); cost = 1.6; } // drop 2
                if (next == null) continue;

                double g = n.g() + cost;
                if (g >= best.getOrDefault(next.asLong(), 1e9)) continue;
                best.put(next.asLong(), g);
                double h = Vec3d.ofBottomCenter(next).distanceTo(aim);
                open.add(new Node(next, g, g + h, n));
            }
        }
        // no full path inside the search budget: hop toward the goal, then replan from there
        if (partialPaths && closest != null && closest.parent() != null && closestH < startH - 1.5) {
            LinkedList<BlockPos> out = new LinkedList<>();
            for (Node x = closest; x.parent() != null; x = x.parent()) out.addFirst(x.pos());
            return out;
        }
        return null;
    }

    private void holdKeys(boolean forward, boolean jump) {
        mc.options.forwardKey.setPressed(forward);
        mc.options.jumpKey.setPressed(jump);
        keysHeld = forward || jump;
    }

    /** Only releases keys WE pressed, so your own WASD/space isn't cancelled while the module is idle. */
    private void stopMoving() {
        if (!keysHeld || mc.options == null) return;
        mc.options.forwardKey.setPressed(false);
        mc.options.jumpKey.setPressed(false);
        keysHeld = false;
    }

    /**
     * Returns true only if we were ALREADY aligned at the start of this tick. If not, we turn and the action
     * happens next tick - that way the server has received the new rotation before the click packet.
     */
    private boolean aimAt(ClientPlayerEntity p, Vec3d to) {
        Vec3d eye = p.getEyePos();
        double dx = to.x - eye.x, dy = to.y - eye.y, dz = to.z - eye.z;
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
        boolean aligned = Math.abs(MathHelper.wrapDegrees(yaw - p.getYaw())) < 4f
                       && Math.abs(pitch - p.getPitch()) < 4f;
        if (!aligned) smoothTurn(p, yaw, pitch);
        return aligned;
    }

    private void smoothTurn(ClientPlayerEntity p, float yaw, float pitch) {
        float dy = MathHelper.clamp(MathHelper.wrapDegrees(yaw - p.getYaw()), -maxTurnPerTick, maxTurnPerTick);
        float dp = MathHelper.clamp(pitch - p.getPitch(), -maxTurnPerTick, maxTurnPerTick);
        p.setYaw(p.getYaw() + dy);
        p.setPitch(MathHelper.clamp(p.getPitch() + dp, -90f, 90f));
    }

    // ------------------------------------------------------------ geometry / raycast
    private Vec3d aimPoint(Target t) {
        if (t.entity() != null) return t.entity().getBoundingBox().getCenter();
        BlockState st = mc.world.getBlockState(t.pos());
        VoxelShape shape = st.getOutlineShape(mc.world, t.pos());
        if (st.isAir() || shape.isEmpty()) return Vec3d.ofCenter(t.pos());
        Box b = shape.getBoundingBox();                                    // heads are small - aim at the real shape
        return b.getCenter().add(t.pos().getX(), t.pos().getY(), t.pos().getZ());
    }

    private boolean canSee(ClientPlayerEntity p, Vec3d to, Target t) {
        BlockHitResult r = mc.world.raycast(new RaycastContext(p.getEyePos(), to,
                RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, p));
        if (r.getType() == HitResult.Type.MISS) return true;
        return t.entity() == null && r.getBlockPos().equals(t.pos());
    }

    private Direction facing(ClientPlayerEntity p, BlockPos pos) {
        Vec3d e = p.getEyePos();
        return Direction.getFacing(e.x - (pos.getX() + .5), e.y - (pos.getY() + .5), e.z - (pos.getZ() + .5));
    }

    // ------------------------------------------------------------ settings persistence
    private static final Set<String> NOT_SETTINGS =
            Set.of("enabled", "headsLooted", "elytraLooted", "itemsTaken", "chestsEmptied", "bottlesUsed");

    private List<Field> settingFields() {
        List<Field> out = new ArrayList<>();
        for (Field f : getClass().getDeclaredFields()) {
            int m = f.getModifiers();
            if (!Modifier.isPublic(m) || Modifier.isStatic(m) || Modifier.isFinal(m)) continue;
            Class<?> t = f.getType();
            if (!(t == boolean.class || t == int.class || t == float.class || t == double.class)) continue;
            if (NOT_SETTINGS.contains(f.getName())) continue;
            out.add(f);
        }
        return out;
    }

    /** Default config file: .minecraft/config/autolooter.properties */
    public static Path configPath() { return FabricLoader.getInstance().getConfigDir().resolve("autolooter.properties"); }
    public void loadConfig() { try { load(configPath()); } catch (IOException e) { e.printStackTrace(); } }
    public void saveConfig() { try { save(configPath()); } catch (IOException e) { e.printStackTrace(); } }

    /** Opens the settings screen (bind to a key, or to right-click on the module in your menu). */
    public void openGui() { mc.execute(() -> mc.setScreen(new AutoLooterScreen(this, mc.currentScreen))); }

    /** Writes all settings to a plain key=value file. Pass e.g. FabricLoader.getInstance().getConfigDir().resolve("autolooter.properties"). */
    public void save(Path file) throws IOException {
        Properties pr = new Properties();
        try {
            for (Field f : settingFields()) pr.setProperty(f.getName(), String.valueOf(f.get(this)));
        } catch (IllegalAccessException e) { throw new IOException(e); }
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        try (Writer w = Files.newBufferedWriter(file)) { pr.store(w, "AutoLooter settings"); }
    }

    /** Loads settings if the file exists. Unknown/bad values are ignored; values are clamped to sane ranges. */
    public void load(Path file) throws IOException {
        if (!Files.exists(file)) return;
        Properties pr = new Properties();
        try (Reader r = Files.newBufferedReader(file)) { pr.load(r); }
        for (Field f : settingFields()) {
            String v = pr.getProperty(f.getName());
            if (v == null) continue;
            try {
                Class<?> t = f.getType();
                if (t == boolean.class) {
                    if (!v.equalsIgnoreCase("true") && !v.equalsIgnoreCase("false")) continue;
                    f.setBoolean(this, Boolean.parseBoolean(v));
                } else if (t == int.class) f.setInt(this, Integer.parseInt(v.trim()));
                else if (t == float.class) f.setFloat(this, Float.parseFloat(v.trim()));
                else f.setDouble(this, Double.parseDouble(v.trim()));
            } catch (NumberFormatException | IllegalAccessException ignored) { /* keep default */ }
        }
        sanitize();
    }

    /** Clamp all settings to sane ranges (the GUI calls this after every change). */
    public void sanitizeSettings() { sanitize(); }

    private void sanitize() {
        range = clampD(range, 1.0, 6.0);
        approachRange = clampD(approachRange, 0.0, 64.0);
        hostileRadius = clampD(hostileRadius, 1.0, 24.0);
        maxTurnPerTick = (float) clampD(maxTurnPerTick, 1.0, 180.0);
        minHealth = (float) clampD(minHealth, 0.0, 20.0);
        minDelay = (int) clampD(minDelay, 0, 40);
        maxDelay = (int) clampD(maxDelay, minDelay, 80);
        targetTimeoutTicks = (int) clampD(targetTimeoutTicks, 20, 6000);
        blacklistTicks = (int) clampD(blacklistTicks, 20, 72000);
        mendStartBelow = clampD(mendStartBelow, 0.0, 1.0);
        mendStopAt = clampD(mendStopAt, 0.05, 1.0);
        mendThrowDelay = (int) clampD(mendThrowDelay, 1, 40);
    }

    private static double clampD(double v, double lo, double hi) {
        if (Double.isNaN(v)) return lo;
        return Math.max(lo, Math.min(hi, v));
    }

    // ------------------------------------------------------------ HUD
    /** Call from your HUD render callback to show a one-line status. */
    public void renderHud(DrawContext ctx) {
        if (!enabled) return;
        ctx.drawTextWithShadow(mc.textRenderer,
                "AutoLooter: " + status + "  |  " + targetInfo + "  |  heads " + headsLooted + "  elytra " + elytraLooted
                        + "  items " + itemsTaken + "  chests " + chestsEmptied + "  bottles " + bottlesUsed, 4, 4, 0xFFFFFFFF);
    }

    // ------------------------------------------------------------ misc
    private void delay() { nextActionTick = tick + ThreadLocalRandom.current().nextInt(minDelay, Math.max(minDelay, maxDelay) + 1); }
    private boolean banned(Target t) { Long u = blacklist.get(t.key()); return u != null && u > tick; }
    private void ban(Target t) { blacklist.put(t.key(), tick + blacklistTicks); }
    private void banFor(Target t, long ticks) { blacklist.put(t.key(), tick + ticks); }

    private void msg(String s, boolean overlay) {
        if (!notify || mc.player == null) return;
        mc.player.sendMessage(Text.literal("[AutoLooter] " + s), overlay);
    }

    /*
     * Mojang-mapping equivalents:
     *   MinecraftClient -> Minecraft            ClientPlayerEntity -> LocalPlayer
     *   interactionManager -> gameMode          attackEntity -> attack
     *   updateBlockBreakingProgress -> continueDestroyBlock     cancelBlockBreaking -> stopDestroyBlock
     *   interactBlock -> useItemOn              clickSlot -> handleInventoryMouseClick
     *   ItemFrameEntity -> ItemFrame (getHeldItemStack -> getItem)
     *   GenericContainerScreenHandler -> ChestMenu (getRows -> getRowCount)
     *   getEyePos -> getEyePosition   swingHand -> swing   sendMessage -> displayClientMessage
     *   options.forwardKey/jumpKey -> options.keyUp/keyJump
     *   getOffHandStack -> getOffhandItem   interactItem -> useItem   ItemStack.getDamage -> getDamageValue
     */
}
