package autolooter;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.noise.SimplexNoiseSampler;
import net.minecraft.util.math.random.CheckedRandom;
import net.minecraft.world.World;

import java.nio.charset.StandardCharsets;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/**
 * End City / elytra-ship scout + elytra auto-fly.
 *
 * Ported from "End City Waypoints" 1.5.1 (MIT License). Cities are predicted from the world seed, so you must know
 * the seed (singleplayer: automatic; multiplayer: /looter seed <seed>). No Xaero integration - results are kept in
 * memory, shown on the HUD, and persisted (visited flags) to config/autolooter-visited-*.txt.
 *
 * Commands (client side):
 *   /looter seed <seed>        save the seed for this world/server
 *   /looter scan [radius]      find End Cities that have an End Ship (elytra) around you
 *   /looter scanall [radius]   same, but list every End City (ship or not)
 *   /looter list               print the nearest unvisited targets
 *   /looter go [once]          auto-fly (elytra + fireworks in hand) to the nearest unvisited target; "once" = one only
 *   /looter stop               cancel auto-fly
 *   /looter radius <blocks>    default scan radius       /looter mode highlands|midlands   (midlands = more, less accurate)
 *   /looter reset              clear the visited flags
 */
public final class ShipScout {
    // ------------------------------------------------------------------ results / settings
    public record City(int x, int z, double distance) {}

    private static final MinecraftClient mc = MinecraftClient.getInstance();
    private static volatile List<City> cities = new ArrayList<>();
    private static final Set<Long> visited = new HashSet<>();
    private static final Set<Long> custom = new HashSet<>();      // targets you imported/added yourself (survive re-scans)
    private static final Set<Long> fromXaero = new HashSet<>();   // ...of which came from an existing Xaero waypoint (not re-added to Xaero)
    private static String label = "Elytra Ship";
    private static String loadedFor = null;
    private static int radius = 50000;
    private static int maxResults = 5000;
    private static boolean midlands = false;
    private static boolean shipOnlyPref = true;   // GUI: scan only cities that have an elytra ship
    private static boolean loopPref = true;
    private static boolean xaeroPref = true;      // add/refresh Xaero waypoints after every scan
    private static final int WP_Y = 75, WP_COLOR = 5;       // GUI: after arriving, keep flying to the next target
    private static int tickCounter = 0;

    private ShipScout() {}

    static long key(int x, int z) { return ((long) x << 32) ^ (z & 0xFFFFFFFFL); }

    // ------------------------------------------------------------------ registration
    public static void register(CommandDispatcher<FabricClientCommandSource> d) {
        var root = ClientCommandManager.literal("looter");
        root.then(ClientCommandManager.literal("seed").then(ClientCommandManager.argument("seed", StringArgumentType.greedyString())
                .executes(ctx -> {
                    long seed = parseSeed(StringArgumentType.getString(ctx, "seed"));
                    saveSeed(container(), seed);
                    msg(ctx.getSource(), "Seed saved: " + seed + ". Now run /looter scan");
                    return 1;
                })));
        root.then(ClientCommandManager.literal("scan")
                .executes(ctx -> scan(feedback(ctx), radius, true))
                .then(ClientCommandManager.argument("radius", IntegerArgumentType.integer(100, 200000))
                        .executes(ctx -> scan(feedback(ctx), IntegerArgumentType.getInteger(ctx, "radius"), true))));
        root.then(ClientCommandManager.literal("scanall")
                .executes(ctx -> scan(feedback(ctx), radius, false))
                .then(ClientCommandManager.argument("radius", IntegerArgumentType.integer(100, 200000))
                        .executes(ctx -> scan(feedback(ctx), IntegerArgumentType.getInteger(ctx, "radius"), false))));
        root.then(ClientCommandManager.literal("list").executes(ctx -> {
            ensureLoaded(container());
            if (mc.player == null) return 0;
            double px = mc.player.getX(), pz = mc.player.getZ();
            List<City> list = new ArrayList<>(cities);
            list.removeIf(c -> visited.contains(key(c.x(), c.z())));
            list.sort((a, b) -> Double.compare(dist2(a, px, pz), dist2(b, px, pz)));
            StringBuilder sb = new StringBuilder(label + ": " + visitedCount() + "/" + cities.size() + " visited. Nearest unvisited:");
            for (int i = 0; i < Math.min(8, list.size()); i++) {
                City c = list.get(i);
                sb.append("\n  ").append(c.x()).append(", ").append(c.z()).append("  (").append((int) Math.sqrt(dist2(c, px, pz))).append(" blocks)");
            }
            if (list.isEmpty()) sb.append("\n  none - run /looter scan");
            msg(ctx.getSource(), sb.toString());
            return 1;
        }));
        root.then(ClientCommandManager.literal("reset").executes(ctx -> {
            ensureLoaded(container());
            visited.clear();
            saveVisited(container());
            syncWaypoints();
            msg(ctx.getSource(), "Visited list cleared.");
            return 1;
        }));
        root.then(ClientCommandManager.literal("radius")
                .executes(ctx -> { msg(ctx.getSource(), "Scan radius: " + radius + " blocks (max " + maxResults + " results)."); return 1; })
                .then(ClientCommandManager.argument("blocks", IntegerArgumentType.integer(100, 1000000)).executes(ctx -> {
                    radius = IntegerArgumentType.getInteger(ctx, "blocks");
                    saveSettings();
                    msg(ctx.getSource(), "Scan radius set to " + radius + " blocks.");
                    return 1;
                })));
        root.then(ClientCommandManager.literal("mode")
                .then(ClientCommandManager.literal("highlands").executes(ctx -> setMode(ctx, false)))
                .then(ClientCommandManager.literal("midlands").executes(ctx -> setMode(ctx, true))));
        root.then(ClientCommandManager.literal("go")
                .executes(ctx -> startFly(feedback(ctx), true))
                .then(ClientCommandManager.literal("once").executes(ctx -> startFly(feedback(ctx), false))));
        root.then(ClientCommandManager.literal("xaero")
                .executes(ctx -> { msg(ctx.getSource(), "Xaero waypoints are " + (xaeroPref ? "ON" : "OFF") + ". Use /looter xaero on|off"); return 1; })
                .then(ClientCommandManager.literal("on").executes(ctx -> { xaeroPref = true; saveSettings(); String r = syncWaypoints(); msg(ctx.getSource(), "Xaero waypoints ON." + (r == null ? "" : " " + r)); return 1; }))
                .then(ClientCommandManager.literal("off").executes(ctx -> { xaeroPref = false; saveSettings(); msg(ctx.getSource(), "Xaero waypoints OFF (existing ones stay; /looter clearwp removes them)."); return 1; })));
        root.then(ClientCommandManager.literal("add")
                .then(ClientCommandManager.argument("x", IntegerArgumentType.integer())
                        .then(ClientCommandManager.argument("z", IntegerArgumentType.integer()).executes(ctx -> {
                            msg(ctx.getSource(), addCoords(IntegerArgumentType.getInteger(ctx, "x"), IntegerArgumentType.getInteger(ctx, "z")));
                            return 1;
                        }))));
        root.then(ClientCommandManager.literal("import")
                .executes(ctx -> { msg(ctx.getSource(), importCoordsFile()); return 1; })
                .then(ClientCommandManager.literal("xaero").executes(ctx -> { msg(ctx.getSource(), importFromXaero()); return 1; })));
        root.then(ClientCommandManager.literal("clearimported").executes(ctx -> { msg(ctx.getSource(), clearCustom()); return 1; }));
        root.then(ClientCommandManager.literal("clearwp").executes(ctx -> { msg(ctx.getSource(), clearWaypoints()); return 1; }));
        root.then(ClientCommandManager.literal("stop").executes(ctx -> { stopFly("Auto-fly stopped."); return 1; }));
        d.register(root);
        loadSettings();
    }

    private static int setMode(CommandContext<FabricClientCommandSource> ctx, boolean mid) {
        midlands = mid;
        saveSettings();
        msg(ctx.getSource(), mid ? "Mode: highlands + midlands (more results, some may be false). Re-run /looter scan."
                : "Mode: highlands only (accurate). Re-run /looter scan.");
        return 1;
    }

    /** Call every client tick (from AutoLooterMod). */
    public static void tick(MinecraftClient client) {
        flyTick(client);
        if (++tickCounter < 20) return;
        tickCounter = 0;
        if (client.player == null || client.world == null || client.world.getRegistryKey() != World.END) return;
        if (cities.isEmpty()) return;
        List<City> fresh = checkVisited(container(), client.player.getX(), client.player.getZ());
        if (!fresh.isEmpty()) {
            City c = fresh.get(0);
            client.player.sendMessage(Text.literal("[AutoLooter] Reached " + label + " at " + c.x() + ", " + c.z()
                    + "  (" + visitedCount() + "/" + cities.size() + " visited)"), false);
            syncWaypoints();
        }
    }

    // ------------------------------------------------------------------ HUD
    public static void renderHud(DrawContext ctx) {
        if (mc.player == null || cities.isEmpty()) return;
        City n = nearest(mc.player.getX(), mc.player.getZ());
        String s;
        if (n == null) s = label + ": all " + cities.size() + " visited";
        else {
            int d = (int) Math.sqrt(dist2(n, mc.player.getX(), mc.player.getZ()));
            s = label + ": nearest " + n.x() + ", " + n.z() + "  (" + d + "m)  " + visitedCount() + "/" + cities.size()
                    + (flying ? "  [auto-fly]" : "");
        }
        ctx.drawTextWithShadow(mc.textRenderer, s, 4, 16, 0xFFFFFFFF);
    }

    // ------------------------------------------------------------------ scanning
    static int scan(Consumer<String> out, int rad, boolean shipOnly) {
        if (mc.player == null) return 0;
        Long seed = resolveSeed();
        if (seed == null) { out.accept("No seed known. Run: /looter seed <seed>"); return 0; }
        double px = mc.player.getX(), pz = mc.player.getZ();
        String container = container();
        boolean mid = midlands;
        int max = maxResults;
        out.accept("Scanning " + rad + " blocks around you (seed " + seed + ")...");
        CompletableFuture.runAsync(() -> {
            try {
                List<City> all = new CityFinder(seed, mid).find(px, pz, rad, shipOnly);
                List<City> use = all.size() > max ? all.subList(0, max) : all;
                String lbl = shipOnly ? "Elytra Ship" : "End City";
                mc.execute(() -> {
                    setScan(container, lbl, use);
                    StringBuilder sb = new StringBuilder("Found " + all.size() + (shipOnly ? " End Cities with an End Ship (elytra)" : " End Cities")
                            + ", keeping " + use.size() + ".");
                    for (int i = 0; i < Math.min(5, use.size()); i++) {
                        City c = use.get(i);
                        sb.append("\n  nearest #").append(i + 1).append(": ").append(c.x()).append(", ").append(c.z())
                                .append("  (").append((int) c.distance()).append(" blocks)");
                    }
                    String wp = syncWaypoints();
                    if (wp != null) sb.append("\n").append(wp);
                    sb.append("\nUse /looter go to auto-fly there (elytra on, fireworks in hand).");
                    out.accept(sb.toString());
                });
            } catch (Throwable t) {
                mc.execute(() -> out.accept("Scan failed: " + t));
            }
        });
        return 1;
    }

    /** Seed-based End City locator (ported from End City Waypoints, MIT). */
    private static final class CityFinder {
        private static final int SPACING = 20;
        private static final long SALT = 10387313L;
        private final long seed;
        private final boolean midlands;
        private final SimplexNoiseSampler islandNoise;

        CityFinder(long seed, boolean midlands) {
            this.seed = seed;
            this.midlands = midlands;
            CheckedRandom r = new CheckedRandom(seed);
            for (int i = 0; i < 17292; i++) r.nextInt();
            this.islandNoise = new SimplexNoiseSampler(r);
        }

        private static float clamp(float v, float lo, float hi) { return v < lo ? lo : Math.min(v, hi); }

        private float islandHeight(int n, int n2) {
            int n3 = n / 2, n4 = n2 / 2, n5 = n % 2, n6 = n2 % 2;
            float f = clamp(100.0f - (float) Math.sqrt((long) n * n + (long) n2 * n2) * 8.0f, -100.0f, 80.0f);
            for (int i = -12; i <= 12; i++) {
                for (int j = -12; j <= 12; j++) {
                    long l = n3 + i, l2 = n4 + j;
                    if (l * l + l2 * l2 <= 4096L || !(islandNoise.sample((double) l, (double) l2) < (double) -0.9f)) continue;
                    float f2 = (Math.abs((float) l) * 3439.0f + Math.abs((float) l2) * 147.0f) % 13.0f + 9.0f;
                    float f3 = n5 - i * 2, f4 = n6 - j * 2;
                    float f5 = clamp(100.0f - (float) Math.sqrt(f3 * f3 + f4 * f4) * f2, -100.0f, 80.0f);
                    f = Math.max(f, f5);
                }
            }
            return f;
        }

        private boolean isCityBiome(int n, int n2) {
            if ((long) n * n + (long) n2 * n2 <= 4096L) return false;
            double d = (double) (islandHeight(n * 2 + 1, n2 * 2 + 1) - 8.0f) / 128.0;
            return d >= (midlands ? -0.0625 : 0.25);
        }

        private int[] potentialChunk(int n, int n2) {
            long l = (long) n * 341873128712L + (long) n2 * 132897987541L + seed + SALT;
            Random random = new Random(l);
            int a = random.nextInt(9), b = random.nextInt(9);
            return new int[]{n * SPACING + a, n2 * SPACING + b};
        }

        List<City> find(double px, double pz, int rad, boolean shipOnly) {
            int cx0 = (int) Math.floor((px - rad) / 16.0), cx1 = (int) Math.floor((px + rad) / 16.0);
            int cz0 = (int) Math.floor((pz - rad) / 16.0), cz1 = (int) Math.floor((pz + rad) / 16.0);
            int rx0 = Math.floorDiv(cx0, SPACING) - 1, rx1 = Math.floorDiv(cx1, SPACING) + 1;
            int rz0 = Math.floorDiv(cz0, SPACING) - 1, rz1 = Math.floorDiv(cz1, SPACING) + 1;
            ConcurrentLinkedQueue<City> out = new ConcurrentLinkedQueue<>();
            double r2 = (double) rad * rad;
            IntStream.rangeClosed(rx0, rx1).parallel().forEach(rx -> {
                for (int rz = rz0; rz <= rz1; rz++) {
                    int[] ch = potentialChunk(rx, rz);
                    int x = ch[0] * 16 + 7, z = ch[1] * 16 + 7;
                    double dx = x - px, dz = z - pz, d2 = dx * dx + dz * dz;
                    if (d2 > r2 || !isCityBiome(ch[0], ch[1])) continue;
                    if (shipOnly) {
                        int[] sp = ShipFinder.shipPosition(seed, ch[0], ch[1]);
                        if (sp == null) continue;
                        double sx = sp[0] - px, sz = sp[1] - pz;
                        out.add(new City(sp[0], sp[1], Math.sqrt(sx * sx + sz * sz)));
                    } else {
                        out.add(new City(x, z, Math.sqrt(d2)));
                    }
                }
            });
            List<City> list = new ArrayList<>(out);
            list.sort((a, b) -> Double.compare(a.distance(), b.distance()));
            return list;
        }
    }

    // ------------------------------------------------------------------ visited tracking
    private static Path visitedFile(String container) {
        return FabricLoader.getInstance().getConfigDir().resolve("autolooter-visited-" + container.replaceAll("[^A-Za-z0-9._-]", "_") + ".txt");
    }

    private static synchronized void ensureLoaded(String container) {
        if (container.equals(loadedFor)) return;
        loadedFor = container;
        cities = new ArrayList<>();
        visited.clear();
        custom.clear();
        fromXaero.clear();
        label = "Elytra Ship";
        try {
            Path f = visitedFile(container);
            if (!Files.exists(f)) return;
            List<String> lines = Files.readAllLines(f);
            if (!lines.isEmpty()) label = lines.get(0);
            List<City> list = new ArrayList<>();
            for (int i = 1; i < lines.size(); i++) {
                String[] p = lines.get(i).trim().split(" ");
                if (p.length < 3) continue;
                int x = Integer.parseInt(p[0]), z = Integer.parseInt(p[1]);
                list.add(new City(x, z, 0.0));
                if (p[2].equals("1")) visited.add(key(x, z));
                if (p.length > 3 && (p[3].equals("c") || p[3].equals("x"))) {
                    custom.add(key(x, z));
                    if (p[3].equals("x")) fromXaero.add(key(x, z));
                }
            }
            cities = list;
        } catch (Exception ignored) {}
    }

    private static synchronized void setScan(String container, String newLabel, List<City> found) {
        ensureLoaded(container);
        List<City> merged = new ArrayList<>(found);
        Set<Long> have = new HashSet<>();
        for (City c : found) have.add(key(c.x(), c.z()));
        for (City c : cities) if (custom.contains(key(c.x(), c.z())) && !have.contains(key(c.x(), c.z()))) merged.add(c);
        Set<Long> keep = new HashSet<>();
        for (City c : merged) if (visited.contains(key(c.x(), c.z()))) keep.add(key(c.x(), c.z()));
        cities = merged;
        visited.clear();
        visited.addAll(keep);
        label = newLabel;
        saveVisited(container);
    }

    private static synchronized List<City> checkVisited(String container, double px, double pz) {
        ensureLoaded(container);
        List<City> fresh = new ArrayList<>();
        for (City c : cities) {
            long k = key(c.x(), c.z());
            double dx = c.x() - px, dz = c.z() - pz;
            if (visited.contains(k) || dx * dx + dz * dz > 3600.0) continue;
            visited.add(k);
            fresh.add(c);
        }
        if (!fresh.isEmpty()) saveVisited(container);
        return fresh;
    }

    private static synchronized int visitedCount() { return visited.size(); }

    private static synchronized void saveVisited(String container) {
        try {
            List<String> out = new ArrayList<>();
            out.add(label);
            for (City c : cities) {
                long k = key(c.x(), c.z());
                out.add(c.x() + " " + c.z() + " " + (visited.contains(k) ? "1" : "0") + (fromXaero.contains(k) ? " x" : custom.contains(k) ? " c" : ""));
            }
            Files.write(visitedFile(container), out);
        } catch (Exception ignored) {}
    }

    private static double dist2(City c, double px, double pz) { double dx = c.x() - px, dz = c.z() - pz; return dx * dx + dz * dz; }

    private static synchronized City nearest(double px, double pz) {
        City best = null;
        double bd = Double.MAX_VALUE;
        for (City c : cities) {
            if (visited.contains(key(c.x(), c.z()))) continue;
            double d = dist2(c, px, pz);
            if (d < bd) { bd = d; best = c; }
        }
        return best;
    }




    // ------------------------------------------------------------------ importing your own waypoints
    private static final Pattern NUM = Pattern.compile("-?\\d+(?:\\.\\d+)?");

    /** config/autolooter-import.txt - one waypoint per line: "x z" or "x y z" (also Xaero "waypoint:..." lines). */
    private static Path importFile() { return FabricLoader.getInstance().getConfigDir().resolve("autolooter-import.txt"); }

    /** Parses coordinates from text lines. Lines starting with # are ignored. Don't put numbers in names. */
    static List<City> parseWaypoints(List<String> lines) {
        List<City> out = new ArrayList<>();
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            try {
                if (line.startsWith("waypoint:")) {                       // Xaero file line: waypoint:name:initials:x:y:z:color:disabled:type:set:...
                    String[] p = line.split(":", -1);
                    if (p.length > 9 && XaeroBridge.SET_NAME.equals(p[9])) continue;     // our own waypoints
                    out.add(new City(Integer.parseInt(p[3].trim()), Integer.parseInt(p[5].trim()), 0.0));
                    continue;
                }
                List<Double> nums = new ArrayList<>();
                Matcher m = NUM.matcher(line);
                while (m.find()) nums.add(Double.parseDouble(m.group()));
                if (nums.size() == 2) out.add(new City((int) Math.floor(nums.get(0)), (int) Math.floor(nums.get(1)), 0.0));
                else if (nums.size() >= 3) {                                // x y z (last three numbers)
                    int n = nums.size();
                    out.add(new City((int) Math.floor(nums.get(n - 3)), (int) Math.floor(nums.get(n - 1)), 0.0));
                }
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static synchronized int importCities(List<City> list, boolean xaeroSource) {
        String container = container();
        ensureLoaded(container);
        Set<Long> have = new HashSet<>();
        for (City c : cities) have.add(key(c.x(), c.z()));
        List<City> next = new ArrayList<>(cities);
        int added = 0;
        for (City c : list) {
            long k = key(c.x(), c.z());
            if (!have.add(k)) continue;
            next.add(c);
            custom.add(k);
            if (xaeroSource) fromXaero.add(k);
            added++;
        }
        if (cities.isEmpty() && added > 0) label = "Waypoint";
        cities = next;
        if (added > 0) saveVisited(container);
        return added;
    }

    private static String importResult(int found, int added, String source) {
        if (found == 0) return "No coordinates found in " + source + ".";
        String s = "Imported " + added + " new target" + (added == 1 ? "" : "s") + " from " + source
                + (found > added ? " (" + (found - added) + " already known)." : ".");
        return s + " They work with the HUD, /looter go and visited tracking.";
    }

    static String addCoords(int x, int z) {
        int added = importCities(List.of(new City(x, z, 0.0)), false);
        String wp = added > 0 ? syncWaypoints() : null;
        return (added > 0 ? "Added target " + x + ", " + z + "." : "Already a target: " + x + ", " + z + ".") + (wp == null ? "" : " " + wp);
    }

    static String importCoordsFile() {
        Path f = importFile();
        try {
            if (!Files.exists(f)) {
                Files.createDirectories(f.getParent());
                Files.write(f, List.of("# AutoLooter import - one waypoint per line, then press Import again.",
                        "# Formats:  x z     or     x y z     (optionally with a name before the numbers - but no digits in the name)",
                        "# Xaero 'waypoint:...' lines also work. Lines starting with # are ignored.",
                        "# Example:",
                        "# 1200 -340",
                        "# ship 1200 72 -340"));
                return "Created " + f + " - paste your coordinates into it (one per line), then import again.";
            }
            List<City> list = parseWaypoints(Files.readAllLines(f, StandardCharsets.UTF_8));
            int added = importCities(list, false);
            String wp = added > 0 ? syncWaypoints() : null;
            return importResult(list.size(), added, f.getFileName().toString()) + (wp == null ? "" : "\n" + wp);
        } catch (Exception e) {
            return "Import failed: " + e;
        }
    }

    static String importFromXaero() {
        try {
            Path f = XaeroBridge.fileFor(FabricLoader.getInstance().getGameDir(), xaeroContainer());
            if (!Files.exists(f)) return "No Xaero End waypoint file found for this world yet (" + f + "). Add a waypoint in the End first, or use the coordinates file.";
            List<City> list = parseWaypoints(Files.readAllLines(f, StandardCharsets.UTF_8));
            int added = importCities(list, true);
            return importResult(list.size(), added, "Xaero's End waypoints") + " (Xaero already shows them, so they aren't added again.)";
        } catch (Exception e) {
            return "Xaero import failed: " + e;
        }
    }

    private static synchronized String clearCustom() {
        String container = container();
        ensureLoaded(container);
        int n = custom.size();
        if (n == 0) return "No imported targets.";
        List<City> keepList = new ArrayList<>();
        for (City c : cities) if (!custom.contains(key(c.x(), c.z()))) keepList.add(c);
        for (long k : custom) visited.remove(k);
        cities = keepList;
        custom.clear();
        fromXaero.clear();
        saveVisited(container);
        return "Removed " + n + " imported targets (your Xaero waypoints are untouched).";
    }

    public static synchronized int customCount() { return custom.size(); }
    public static String importFilePath() { return importFile().toString(); }
    public static void guiAddCoords(String text) {
        List<City> list = parseWaypoints(List.of(text == null ? "" : text));
        if (list.isEmpty()) { lastMessage = "Type coordinates like:  1200 -340   (x z)  or  1200 72 -340  (x y z)"; return; }
        lastMessage = addCoords(list.get(0).x(), list.get(0).z());
    }
    public static void guiImportFile() { lastMessage = importCoordsFile(); }
    public static void guiImportXaero() { lastMessage = importFromXaero(); }
    public static void guiClearImported() { lastMessage = clearCustom(); }

    // ------------------------------------------------------------------ Xaero waypoints
    private static String xaeroContainer() {
        IntegratedServer server = mc.getServer();
        if (server != null) return server.getSavePath(WorldSavePath.ROOT).toAbsolutePath().normalize().getFileName().toString();
        var sd = mc.getCurrentServerEntry();
        String ip = sd != null ? sd.address : "unknown";
        return "Multiplayer_" + ip.replace(":", "\u00a7");     // Xaero's folder naming for servers
    }

    /** Must run on the main thread. @return a one-line status for the user, or null when Xaero sync is off / nothing to do. */
    private static String syncWaypoints() {
        if (!xaeroPref || cities.isEmpty()) return null;
        List<City> all = new ArrayList<>(cities);
        all.removeIf(c -> fromXaero.contains(key(c.x(), c.z())));
        if (all.isEmpty()) return null;
        Set<Long> v = new HashSet<>(visited);
        String err = XaeroBridge.add(all, WP_Y, WP_COLOR, label, v);
        if (err == null) return "Added " + all.size() + " waypoints to Xaero's Minimap/World Map (End dimension, set \"" + XaeroBridge.SET_NAME + "\").";
        try {
            Path file = XaeroBridge.fileFor(FabricLoader.getInstance().getGameDir(), xaeroContainer());
            XaeroBridge.write(file, all, WP_Y, WP_COLOR, label, v);
            return "Xaero not live (" + err + "). Saved the waypoints to Xaero's file instead - rejoin the world to load them.";
        } catch (Exception e) {
            return "Couldn't add Xaero waypoints (" + err + "; file: " + e + ").";
        }
    }

    private static String clearWaypoints() {
        int live = XaeroBridge.remove();
        try {
            Path file = XaeroBridge.fileFor(FabricLoader.getInstance().getGameDir(), xaeroContainer());
            int n = XaeroBridge.removeFromFile(file);
            return live >= 0 ? "Removed the " + XaeroBridge.SET_NAME + " waypoint set." : "Removed " + n + " waypoints from Xaero's file. Rejoin the world to reload them.";
        } catch (Exception e) {
            return "Failed to remove waypoints: " + e;
        }
    }

    public static boolean isXaero() { return xaeroPref; }
    public static void setXaero(boolean v) { xaeroPref = v; }
    public static void guiSyncWaypoints() { String r = syncWaypoints(); lastMessage = r == null ? (xaeroPref ? "No targets to add - scan first." : "Xaero waypoints are off.") : r; }
    public static void guiClearWaypoints() { lastMessage = clearWaypoints(); }

    // ------------------------------------------------------------------ GUI API (used by AutoLooterScreen's Scout tab)
    /** Last status / result text, shown in the GUI. */
    public static volatile String lastMessage = "";

    public static int getRadius() { return radius; }
    public static void setRadius(int r) { radius = Math.max(100, Math.min(1000000, r)); }
    public static boolean isMidlands() { return midlands; }
    public static void setMidlands(boolean m) { midlands = m; }
    public static boolean isShipOnly() { return shipOnlyPref; }
    public static void setShipOnly(boolean v) { shipOnlyPref = v; }
    public static boolean isLoopAll() { return loopPref; }
    public static void setLoopAll(boolean v) { loopPref = v; }
    public static boolean isFlying() { return flying; }

    public static void guiScan() { scan(t -> lastMessage = t, radius, shipOnlyPref); }

    public static void guiToggleFly() {
        if (flying) stopFly("Auto-fly stopped.");
        else startFly(t -> lastMessage = t, loopPref);
    }

    public static void guiResetVisited() {
        ensureLoaded(container());
        visited.clear();
        saveVisited(container());
        syncWaypoints();
        lastMessage = "Visited list cleared.";
    }

    /** Saves the seed typed into the GUI. Accepts a number or any text (hashed like Minecraft does). */
    public static void guiSetSeed(String text) {
        if (text == null || text.isBlank()) { lastMessage = "Type a seed first."; return; }
        long seed = parseSeed(text);
        saveSeed(container(), seed);
        lastMessage = "Seed saved: " + seed;
    }

    /** One line: where the seed comes from (or that it is missing). */
    public static String seedStatus() {
        try {
            if (mc.getServer() != null) return "Seed: " + mc.getServer().getOverworld().getSeed() + " (singleplayer, automatic)";
            Long s = loadSeed(container());
            return s == null ? "Seed: not set - type it above and press Save seed" : "Seed: " + s + " (saved for this server)";
        } catch (Throwable t) { return "Seed: unknown"; }
    }

    /** The nearest unvisited targets as display lines. */
    public static List<String> nearestLines(int n) {
        List<String> out = new ArrayList<>();
        if (mc.player == null) return out;
        ensureLoaded(container());
        double px = mc.player.getX(), pz = mc.player.getZ();
        List<City> list = new ArrayList<>(cities);
        list.removeIf(c -> visited.contains(key(c.x(), c.z())));
        list.sort((a, b) -> Double.compare(dist2(a, px, pz), dist2(b, px, pz)));
        out.add(label + ": " + visitedCount() + "/" + cities.size() + " visited" + (flying ? "  [auto-fly ON]" : ""));
        for (int i = 0; i < Math.min(n, list.size()); i++) {
            City c = list.get(i);
            out.add((i + 1) + ".  " + c.x() + ", " + c.z() + "   (" + (int) Math.sqrt(dist2(c, px, pz)) + " blocks)");
        }
        if (list.isEmpty()) out.add("No targets yet - press Scan.");
        return out;
    }

    // ------------------------------------------------------------------ seed / container / settings
    private static long parseSeed(String s) {
        s = s.trim();
        try { return Long.parseLong(s); } catch (NumberFormatException e) { return s.hashCode(); }
    }

    private static Long resolveSeed() {
        IntegratedServer server = mc.getServer();
        if (server != null) return server.getOverworld().getSeed();
        return loadSeed(container());
    }

    private static String container() {
        IntegratedServer server = mc.getServer();
        if (server != null) return server.getSavePath(WorldSavePath.ROOT).toAbsolutePath().normalize().getFileName().toString();
        var sd = mc.getCurrentServerEntry();
        String ip = sd != null ? sd.address : "unknown";
        return "Multiplayer_" + ip.replace(":", "_");
    }

    private static Path seedFile() { return FabricLoader.getInstance().getConfigDir().resolve("autolooter-seeds.properties"); }

    private static void saveSeed(String container, long seed) {
        try {
            Properties p = new Properties();
            Path f = seedFile();
            if (Files.exists(f)) try (InputStream in = Files.newInputStream(f)) { p.load(in); }
            p.setProperty(container, Long.toString(seed));
            try (OutputStream out = Files.newOutputStream(f)) { p.store(out, "AutoLooter: seeds per world/server"); }
        } catch (Exception ignored) {}
    }

    private static Long loadSeed(String container) {
        try {
            Path f = seedFile();
            if (!Files.exists(f)) return null;
            Properties p = new Properties();
            try (InputStream in = Files.newInputStream(f)) { p.load(in); }
            String v = p.getProperty(container);
            return v == null ? null : Long.valueOf(Long.parseLong(v));
        } catch (Exception e) { return null; }
    }

    private static Path settingsFile() { return FabricLoader.getInstance().getConfigDir().resolve("autolooter-scout.properties"); }

    private static void loadSettings() {
        try {
            Path f = settingsFile();
            if (!Files.exists(f)) return;
            Properties p = new Properties();
            try (InputStream in = Files.newInputStream(f)) { p.load(in); }
            radius = Math.max(100, Math.min(1000000, Integer.parseInt(p.getProperty("radius", "50000").trim())));
            maxResults = Math.max(1, Math.min(100000, Integer.parseInt(p.getProperty("max", "5000").trim())));
            midlands = "midlands".equals(p.getProperty("mode", "highlands").trim());
            shipOnlyPref = !"false".equals(p.getProperty("shipOnly", "true").trim());
            loopPref = !"false".equals(p.getProperty("loopAll", "true").trim());
            xaeroPref = !"false".equals(p.getProperty("xaero", "true").trim());
        } catch (Exception ignored) {}
    }

    public static void saveSettings() {
        try {
            Properties p = new Properties();
            p.setProperty("radius", String.valueOf(radius));
            p.setProperty("max", String.valueOf(maxResults));
            p.setProperty("mode", midlands ? "midlands" : "highlands");
            p.setProperty("shipOnly", String.valueOf(shipOnlyPref));
            p.setProperty("loopAll", String.valueOf(loopPref));
            p.setProperty("xaero", String.valueOf(xaeroPref));
            try (OutputStream out = Files.newOutputStream(settingsFile())) { p.store(out, "AutoLooter scout settings"); }
        } catch (Exception ignored) {}
    }

    private static void msg(FabricClientCommandSource src, String text) { src.sendFeedback(Text.literal(text)); }

    private static Consumer<String> feedback(CommandContext<FabricClientCommandSource> ctx) {
        FabricClientCommandSource src = ctx.getSource();
        return t -> msg(src, t);
    }

    private static void say(String s) {
        lastMessage = s;
        try { if (mc.player != null) mc.player.sendMessage(Text.literal("[AutoLooter] " + s), false); } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------------ auto-fly (ported from End City Waypoints AutoFly)
    private static volatile boolean flying = false;
    private static boolean loop = true;
    private static City target;
    private static double lastX, lastZ;
    private static boolean haveLast, warnedNoFirework, warnedLow, haveAim;
    private static int sinceBoost = 100, retarget = 0, grounded = 0, flyTicks = 0;
    private static float curYaw, curPitch;

    static int startFly(Consumer<String> out, boolean loopAll) {
        if (mc.player == null) return 0;
        ensureLoaded(container());
        City c = nearest(mc.player.getX(), mc.player.getZ());
        if (c == null) { out.accept("No unvisited targets known. Run /looter scan first."); return 0; }
        loop = loopAll;
        target = c;
        flying = true;
        haveLast = false; sinceBoost = 100; retarget = 0; warnedNoFirework = false; warnedLow = false;
        haveAim = false; grounded = 0; flyTicks = 0;
        out.accept("Auto-fly to " + c.x() + ", " + c.z() + (loop ? ". Keeps going to the nearest unvisited target." : ". One target only.")
                + " Start gliding with your elytra and hold fireworks in a hand. /looter stop cancels.");
        return 1;
    }

    private static void stopFly(String message) {
        boolean was = flying;
        flying = false;
        target = null;
        haveLast = false;
        if (message != null) lastMessage = message;
        if (was && message != null) say(message);
    }

    private static float approach(float cur, float want, float maxStep) {
        float d = want - cur;
        while (d > 180.0f) d -= 360.0f;
        while (d < -180.0f) d += 360.0f;
        if (d > maxStep) d = maxStep;
        if (d < -maxStep) d = -maxStep;
        return cur + d;
    }

    private static void flyTick(MinecraftClient client) {
        if (!flying) return;
        try {
            ClientPlayerEntity p = client.player;
            if (p == null) { stopFly(null); return; }
            double x = p.getX(), y = p.getY(), z = p.getZ();
            double moved = haveLast ? Math.hypot(x - lastX, z - lastZ) : 0.0;
            lastX = x; lastZ = z; haveLast = true;
            sinceBoost++;
            if (++retarget >= 40) {
                retarget = 0;
                City c = nearest(x, z);
                if (c == null) { stopFly("All known targets visited."); return; }
                target = c;
            }
            double dx = target.x() - x, dz = target.z() - z;
            double dist = Math.hypot(dx, dz);
            if (dist < 40.0) {
                if (!loop) { stopFly("Arrived. Land and let the looter take over."); return; }
                say("Arrived. Heading to the next target...");
                City c = nearest(x, z);
                if (c == null || (c.x() == target.x() && c.z() == target.z())) { stopFly("All known targets visited."); return; }
                target = c;
                retarget = 0;
                return;
            }
            if (!p.isGliding()) {
                if (++grounded > 200) stopFly("Not gliding - auto-fly stopped.");
                return;
            }
            grounded = 0;
            flyTicks++;
            float wantYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            double cruise = 110.0;
            double wantY = dist > 250.0 ? Math.max(cruise, y - 5.0) : 85.0;
            float wantPitch = (float) (-Math.toDegrees(Math.atan2(wantY - y, Math.max(dist, 1.0))));
            if (y < cruise - 15.0 && dist > 250.0) wantPitch = -30.0f;
            wantPitch = Math.max(-40.0f, Math.min(30.0f, wantPitch));
            if (!haveAim) { curYaw = wantYaw; curPitch = 0.0f; haveAim = true; }
            curYaw = approach(curYaw, wantYaw, 10.0f);
            curPitch = approach(curPitch, wantPitch, 4.0f);
            p.setYaw(curYaw);
            p.setPitch(curPitch);
            if (flyTicks % 100 == 0) p.sendMessage(Text.literal("Auto-fly: " + (int) dist + " blocks to " + target.x() + ", " + target.z()), true);
            boolean climbing = curPitch < -10.0f;
            double minSpeed = climbing ? 1.1 : 0.8;
            if (moved < minSpeed && sinceBoost > 20) {
                Hand hand = null;
                ItemStack stack = null;
                if (p.getMainHandStack().isOf(Items.FIREWORK_ROCKET)) { hand = Hand.MAIN_HAND; stack = p.getMainHandStack(); }
                else if (p.getOffHandStack().isOf(Items.FIREWORK_ROCKET)) { hand = Hand.OFF_HAND; stack = p.getOffHandStack(); }
                if (hand == null) {
                    if (!warnedNoFirework) { warnedNoFirework = true; say("Hold fireworks in your main or off hand."); }
                } else {
                    int left = stack.getCount() - 1;
                    client.interactionManager.interactItem(p, hand);
                    sinceBoost = 0;
                    if (left <= 3 && !warnedLow) { warnedLow = true; say("Low on fireworks (" + Math.max(left, 0) + " left in this stack)."); }
                }
            }
        } catch (Throwable t) {
            stopFly("Auto-fly failed (" + t + ").");
        }
    }
}
