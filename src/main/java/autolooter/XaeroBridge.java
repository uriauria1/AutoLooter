package autolooter;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.RegistryKey;
import net.minecraft.world.World;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Adds the scouted ships as Xaero's Minimap / World Map waypoints (set "EndCities", End dimension).
 * Ported from "End City Waypoints" 1.5.1 (MIT License). Xaero is NOT a compile-time dependency: it is reached by
 * reflection, so the mod works with or without Xaero installed. If the live route fails (Xaero missing, no End
 * waypoint world yet) the waypoints are written to Xaero's waypoint file instead; rejoin the world to load them.
 */
public final class XaeroBridge {
    public static final String SET_NAME = "EndCities";
    public static final int VISITED_COLOR = 10;
    private static final String HEADER = "#\n#waypoint:name:initials:x:y:z:color:disabled:type:set:rotate_on_tp:tp_yaw:visibility_type:destination\n#\n";

    private XaeroBridge() {}

    // ------------------------------------------------------------------ reflection helpers
    private static Object call(Object target, String name, Object... args) throws Exception {
        for (Method m : target.getClass().getMethods()) {
            if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
            Class<?>[] pt = m.getParameterTypes();
            boolean ok = true;
            for (int i = 0; i < pt.length; i++) {
                if (args[i] == null || wrap(pt[i]).isInstance(args[i])) continue;
                ok = false;
                break;
            }
            if (!ok) continue;
            m.setAccessible(true);
            return m.invoke(target, args);
        }
        throw new NoSuchMethodException(target.getClass().getName() + "#" + name);
    }

    private static Class<?> wrap(Class<?> c) {
        if (!c.isPrimitive()) return c;
        if (c == Integer.TYPE) return Integer.class;
        if (c == Boolean.TYPE) return Boolean.class;
        if (c == Long.TYPE) return Long.class;
        if (c == Float.TYPE) return Float.class;
        if (c == Double.TYPE) return Double.class;
        return c;
    }

    private static Object session() throws Exception {
        Class<?> hud = Class.forName("xaero.hud.minimap.BuiltInHudModules");
        Field f = hud.getField("MINIMAP");
        return call(f.get(null), "getCurrentSession");
    }

    private static Object endWorld(Object session) throws Exception {
        RegistryKey<World> end = World.END;
        Object manager = call(session, "getWorldManager");
        ClientWorld cur = MinecraftClient.getInstance().world;
        if (cur != null && cur.getRegistryKey().equals(end)) {
            Object auto = call(manager, "getAutoWorld");
            if (auto != null && end.equals(call(auto, "getDimId"))) return auto;
        }
        String dimId = (String) call(call(session, "getDimensionHelper"), "getDimensionDirectoryName", end);
        Object root = call(call(manager, "getAutoRootContainer"), "getPath");
        String node = (String) call(call(session, "getWorldStateUpdater"), "getPotentialWorldNode", end, false);
        Object fullPath = call(call(root, "resolve", dimId), "resolve", node);
        return call(manager, "getWorld", fullPath);
    }

    // ------------------------------------------------------------------ live add / remove
    /** @return null on success, otherwise a short reason why the live route failed. */
    public static String add(List<ShipScout.City> cities, int y, int colorIndex, String label, Set<Long> visited) {
        try {
            Object session = session();
            if (session == null) return "Xaero's Minimap session not active";
            Object world = endWorld(session);
            if (world == null) return "Xaero has no End waypoint world yet";
            call(world, "removeWaypointSet", SET_NAME);
            Class<?> builderCls = Class.forName("xaero.hud.minimap.waypoint.set.WaypointSet$Builder");
            Object b = call(builderCls.getMethod("begin").invoke(null), "setName", SET_NAME);
            Object waypointSet = call(b, "build");
            call(world, "addWaypointSet", waypointSet);
            Class<?> wpCls = Class.forName("xaero.common.minimap.waypoints.Waypoint");
            Class<?> colorCls = Class.forName("xaero.hud.minimap.waypoint.WaypointColor");
            Class<?> purposeCls = Class.forName("xaero.hud.minimap.waypoint.WaypointPurpose");
            Object color = colorCls.getMethod("fromIndex", Integer.TYPE).invoke(null, colorIndex);
            Object visitedColor = colorCls.getMethod("fromIndex", Integer.TYPE).invoke(null, VISITED_COLOR);
            Object purpose = purposeCls.getField("NORMAL").get(null);
            Constructor<?> ctor = wpCls.getConstructor(Integer.TYPE, Integer.TYPE, Integer.TYPE, String.class, String.class,
                    colorCls, purposeCls, Boolean.TYPE, Boolean.TYPE);
            String initials = String.valueOf(label.charAt(0));
            int n = 1;
            for (ShipScout.City c : cities) {
                boolean v = visited.contains(ShipScout.key(c.x(), c.z()));
                Object wp = ctor.newInstance(c.x(), y, c.z(), (v ? "Visited " : "") + label + " " + n++, v ? "V" : initials,
                        v ? visitedColor : color, purpose, false, true);
                call(waypointSet, "add", wp);
            }
            try { call(call(session, "getWorldManagerIO"), "saveWorld", world); } catch (Throwable ignored) {}
            return null;
        } catch (Throwable t) {
            return t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    /** @return 0 if removed live, -1 if the live route is unavailable. */
    public static int remove() {
        try {
            Object session = session();
            if (session == null) return -1;
            Object world = endWorld(session);
            if (world == null) return -1;
            call(world, "removeWaypointSet", SET_NAME);
            try { call(call(session, "getWorldManagerIO"), "saveWorld", world); } catch (Throwable ignored) {}
            return 0;
        } catch (Throwable t) {
            return -1;
        }
    }

    // ------------------------------------------------------------------ file fallback
    public static Path fileFor(Path gameDir, String container) {
        return gameDir.resolve("XaeroWaypoints").resolve(container).resolve("dim%1").resolve("mw$default_1.txt");
    }

    public static void write(Path file, List<ShipScout.City> cities, int y, int color, String label, Set<Long> visited) throws IOException {
        Files.createDirectories(file.getParent());
        List<String> existing = Files.exists(file) ? Files.readAllLines(file, StandardCharsets.UTF_8) : new ArrayList<>();
        List<String> out = new ArrayList<>();
        boolean sawSets = false;
        for (String line : existing) {
            if (line.startsWith("sets:")) {
                sawSets = true;
                List<String> sets = new ArrayList<>(List.of(line.substring(5).split(":")));
                if (!sets.contains(SET_NAME)) sets.add(SET_NAME);
                out.add("sets:" + String.join(":", sets));
                continue;
            }
            if (isOurWaypoint(line)) continue;
            out.add(line);
        }
        if (!sawSets) {
            List<String> fresh = new ArrayList<>(List.of(HEADER.split("\n")));
            fresh.add("sets:gui.xaero_default:" + SET_NAME);
            fresh.add("#");
            fresh.addAll(out);
            out = fresh;
        }
        int n = 1;
        for (ShipScout.City c : cities) {
            boolean v = visited.contains(ShipScout.key(c.x(), c.z()));
            out.add("waypoint:" + (v ? "Visited " : "") + label + " " + n++ + ":" + (v ? 'V' : label.charAt(0)) + ":" + c.x() + ":" + y + ":" + c.z()
                    + ":" + (v ? VISITED_COLOR : color) + ":false:0:" + SET_NAME + ":false:0:0:false");
        }
        Files.write(file, out, StandardCharsets.UTF_8);
    }

    public static int removeFromFile(Path file) throws IOException {
        if (!Files.exists(file)) return 0;
        List<String> out = new ArrayList<>();
        int removed = 0;
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (isOurWaypoint(line)) { removed++; continue; }
            if (line.startsWith("sets:")) {
                List<String> sets = new ArrayList<>(List.of(line.substring(5).split(":")));
                sets.remove(SET_NAME);
                out.add("sets:" + String.join(":", sets));
                continue;
            }
            out.add(line);
        }
        Files.write(file, out, StandardCharsets.UTF_8);
        return removed;
    }

    private static boolean isOurWaypoint(String line) {
        if (!line.startsWith("waypoint:")) return false;
        String[] p = line.split(":", -1);
        return p.length > 9 && SET_NAME.equals(p[9]);
    }
}
