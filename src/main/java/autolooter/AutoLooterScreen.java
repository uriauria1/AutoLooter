package autolooter;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.MathHelper;

import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;

/**
 * Settings screen for AutoLooter. Seven tabs (Loot / Move / Safety / Mend / Scout / Waypts / Stats), vanilla buttons and sliders only.
 * Every change is applied immediately and clamped via sanitizeSettings(); everything is saved when the screen closes.
 *
 * Open it with: autoLooter.openGui()
 * Note: the module doesn't act while any screen is open (it never works under a GUI it didn't open), so it pauses
 * while you're in here and carries on when you close it.
 */
public class AutoLooterScreen extends Screen {

    private static final String[] TABS = {"Loot", "Move", "Safety", "Mend", "Scout", "Waypts", "Stats"};
    private static final int COL_W = 150, ROW_H = 24;

    private final AutoLooter l;
    private final Screen parent;
    private int tab = 0;
    private int left, right, top;
    private TextFieldWidget seedField, coordField;

    public AutoLooterScreen(AutoLooter looter, Screen parent) {
        super(Text.literal("AutoLooter"));
        this.l = looter;
        this.parent = parent;
    }

    // ------------------------------------------------------------ layout
    @Override
    protected void init() {
        left = width / 2 - COL_W - 5;
        right = width / 2 + 5;
        top = 62;

        // tabs
        int tw = 54, tx = width / 2 - (TABS.length * tw) / 2;
        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            ButtonWidget b = ButtonWidget.builder(
                    Text.literal(TABS[i]).formatted(i == tab ? Formatting.YELLOW : Formatting.WHITE),
                    btn -> { tab = idx; clearAndInit(); })
                    .dimensions(tx + i * tw, 34, tw - 2, 20).build();
            addDrawableChild(b);
        }

        // settings of the active tab (two columns, filled row by row)
        int[] n = {0};
        switch (tab) {
            case 0 -> {
                tog(n, "Dragon head", () -> l.lootHead, v -> l.lootHead = v);
                tog(n, "Elytra frames", () -> l.lootElytra, v -> l.lootElytra = v);
                tog(n, "Chests", () -> l.lootChests, v -> l.lootChests = v);
                tog(n, "Pick up drops", () -> l.pickupDrops, v -> l.pickupDrops = v);
                tog(n, "Take everything", () -> l.takeEverything, v -> l.takeEverything = v);
                tog(n, "Stop when done", () -> l.stopWhenDone, v -> l.stopWhenDone = v);
                tog(n, "Smart targeting", () -> l.smartTargeting, v -> l.smartTargeting = v);
            }
            case 1 -> {
                tog(n, "Walk to targets", () -> l.approach, v -> l.approach = v);
                tog(n, "Hop long paths", () -> l.partialPaths, v -> l.partialPaths = v);
                tog(n, "Rotate", () -> l.rotate, v -> l.rotate = v);
                tog(n, "Only in End", () -> l.onlyInEnd, v -> l.onlyInEnd = v);
                tog(n, "Auto-equip elytra", () -> l.autoEquipElytra, v -> l.autoEquipElytra = v);
                sld(n, "Reach", 1, 6, 0.1, 1, 1, " b", l.range, v -> l.range = v);
                sld(n, "Walk range", 0, 64, 1, 1, 0, " b", l.approachRange, v -> l.approachRange = v);
                sld(n, "Turn speed", 1, 180, 1, 1, 0, "\u00B0/t", l.maxTurnPerTick, v -> l.maxTurnPerTick = (float) v);
            }
            case 2 -> {
                tog(n, "Avoid hostiles", () -> l.avoidHostiles, v -> l.avoidHostiles = v);
                tog(n, "Chat messages", () -> l.notify, v -> l.notify = v);
                tog(n, "Log out on void fall", () -> l.logOnVoid, v -> l.logOnVoid = v);
                sld(n, "Hostile radius", 1, 24, 1, 1, 0, " b", l.hostileRadius, v -> l.hostileRadius = v);
                sld(n, "Min health", 0, 20, 1, 1, 0, "", l.minHealth, v -> l.minHealth = (float) v);
                sld(n, "Min delay", 0, 40, 1, 1, 0, " t", l.minDelay, v -> l.minDelay = (int) v);
                sld(n, "Max delay", 0, 80, 1, 1, 0, " t", l.maxDelay, v -> l.maxDelay = (int) v);
                sld(n, "Target timeout", 20, 1200, 20, 0.05, 0, " s", l.targetTimeoutTicks, v -> l.targetTimeoutTicks = (int) v);
                sld(n, "Ignore failed for", 20, 6000, 20, 0.05, 0, " s", l.blacklistTicks, v -> l.blacklistTicks = (int) v);
            }
            case 3 -> {
                tog(n, "Auto-mend", () -> l.autoMend, v -> l.autoMend = v);
                tog(n, "Require Mending", () -> l.checkMending, v -> l.checkMending = v);
                sld(n, "Start below", 0, 1, 0.05, 100, 0, "%", l.mendStartBelow, v -> l.mendStartBelow = v);
                sld(n, "Stop at", 0.05, 1, 0.05, 100, 0, "%", l.mendStopAt, v -> l.mendStopAt = v);
                sld(n, "Throw delay", 1, 40, 1, 1, 0, " t", l.mendThrowDelay, v -> l.mendThrowDelay = (int) v);
            }
            case 4 -> {
                // --- End-ship scout + auto-fly (ShipScout) ---
                seedField = new TextFieldWidget(textRenderer, nextX(n), nextY(n), COL_W, 20, Text.literal("Seed"));
                seedField.setMaxLength(40);
                seedField.setPlaceholder(Text.literal("World seed (servers)"));
                addDrawableChild(seedField);
                n[0]++;
                btn(n, Text.literal("Save seed"), b -> ShipScout.guiSetSeed(seedField.getText()));
                tog(n, "Ships only", ShipScout::isShipOnly, ShipScout::setShipOnly);
                ButtonWidget mode = ButtonWidget.builder(modeText(), b -> { ShipScout.setMidlands(!ShipScout.isMidlands()); b.setMessage(modeText()); })
                        .dimensions(nextX(n), nextY(n), COL_W, 20).build();
                addDrawableChild(mode);
                n[0]++;
                sldRaw(n, "Scan radius", 1000, 200000, 1000, 1, 0, " b", ShipScout.getRadius(), v -> ShipScout.setRadius((int) v));
                btn(n, Text.literal("Scan now").formatted(Formatting.AQUA), b -> ShipScout.guiScan());
                ButtonWidget fly = ButtonWidget.builder(flyText(), b -> {
                    boolean wasFlying = ShipScout.isFlying();
                    ShipScout.guiToggleFly();
                    if (!wasFlying && ShipScout.isFlying()) close();     // leave the screen so the flight isn't running under a GUI
                    else b.setMessage(flyText());
                }).dimensions(nextX(n), nextY(n), COL_W, 20).build();
                addDrawableChild(fly);
                n[0]++;
                tog(n, "Visit all targets", ShipScout::isLoopAll, ShipScout::setLoopAll);
                btn(n, Text.literal("Reset visited"), b -> ShipScout.guiResetVisited());
            }
            case 5 -> {
                // --- your own waypoints + Xaero ---
                coordField = new TextFieldWidget(textRenderer, nextX(n), nextY(n), COL_W, 20, Text.literal("Coordinates"));
                coordField.setMaxLength(60);
                coordField.setPlaceholder(Text.literal("x z   (e.g. 1200 -340)"));
                addDrawableChild(coordField);
                n[0]++;
                btn(n, Text.literal("Add as target"), b -> ShipScout.guiAddCoords(coordField.getText()));
                btn(n, Text.literal("Import coords file"), b -> ShipScout.guiImportFile());
                btn(n, Text.literal("Import my Xaero waypoints"), b -> ShipScout.guiImportXaero());
                tog(n, "Xaero waypoints", ShipScout::isXaero, ShipScout::setXaero);
                btn(n, Text.literal("Add targets to Xaero now"), b -> ShipScout.guiSyncWaypoints());
                btn(n, Text.literal("Remove Xaero waypoints"), b -> ShipScout.guiClearWaypoints());
                btn(n, Text.literal("Clear imported targets").formatted(Formatting.RED), b -> ShipScout.guiClearImported());
            }
            default -> addDrawableChild(ButtonWidget.builder(Text.literal("Reset stats"), b -> l.resetStats())
                    .dimensions(width / 2 - 75, top + 8 * 12 + 8, 150, 20).build());
        }

        // footer
        int fy = height - 28;
        addDrawableChild(ButtonWidget.builder(enableLabel(), b -> { l.toggle(); b.setMessage(enableLabel()); })
                .dimensions(left, fy, COL_W, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Done"), b -> close())
                .dimensions(right, fy, COL_W, 20).build());
    }

    private Text enableLabel() {
        return l.enabled ? Text.literal("Disable AutoLooter").formatted(Formatting.RED)
                         : Text.literal("Enable AutoLooter").formatted(Formatting.GREEN);
    }


    private void btn(int[] n, Text label, ButtonWidget.PressAction action) {
        addDrawableChild(ButtonWidget.builder(label, action).dimensions(nextX(n), nextY(n), COL_W, 20).build());
        n[0]++;
    }

    private static Text modeText() {
        return Text.literal("Mode: " + (ShipScout.isMidlands() ? "Highlands + midlands" : "Highlands only"));
    }

    private static Text flyText() {
        return ShipScout.isFlying() ? Text.literal("Stop auto-fly").formatted(Formatting.RED)
                                    : Text.literal("Start auto-fly").formatted(Formatting.GREEN);
    }

    /** Like sld() but writes straight to a setter that needs no looter sanitising (used for the scout tab). */
    private void sldRaw(int[] n, String label, double min, double max, double step, double disp, int decimals,
                        String unit, double cur, DoubleConsumer set) {
        addDrawableChild(new Slider(nextX(n), nextY(n), COL_W, label, min, max, step, disp, decimals, unit, cur, set));
        n[0]++;
    }

    private int nextX(int[] n) { return (n[0] % 2 == 0) ? left : right; }
    private int nextY(int[] n) { return top + (n[0] / 2) * ROW_H; }

    private void tog(int[] n, String label, BooleanSupplier get, Consumer<Boolean> set) {
        ButtonWidget b = ButtonWidget.builder(toggleText(label, get.getAsBoolean()), btn -> {
            set.accept(!get.getAsBoolean());
            l.sanitizeSettings();
            btn.setMessage(toggleText(label, get.getAsBoolean()));
        }).dimensions(nextX(n), nextY(n), COL_W, 20).build();
        addDrawableChild(b);
        n[0]++;
    }

    private static Text toggleText(String label, boolean on) {
        return Text.literal(label + ": ").append(Text.literal(on ? "ON" : "OFF").formatted(on ? Formatting.GREEN : Formatting.RED));
    }

    private void sld(int[] n, String label, double min, double max, double step, double disp, int decimals,
                     String unit, double cur, DoubleConsumer set) {
        addDrawableChild(new Slider(nextX(n), nextY(n), COL_W, label, min, max, step, disp, decimals, unit, cur,
                v -> { set.accept(v); l.sanitizeSettings(); }));
        n[0]++;
    }

    /** Vanilla slider with a real min/max/step and a display scale (e.g. ticks shown as seconds). */
    private static final class Slider extends SliderWidget {
        private final String label, unit;
        private final double min, max, step, disp;
        private final int decimals;
        private final DoubleConsumer set;

        Slider(int x, int y, int w, String label, double min, double max, double step, double disp, int decimals,
               String unit, double cur, DoubleConsumer set) {
            super(x, y, w, 20, Text.empty(), MathHelper.clamp((cur - min) / (max - min), 0.0, 1.0));
            this.label = label; this.unit = unit; this.min = min; this.max = max;
            this.step = step; this.disp = disp; this.decimals = decimals; this.set = set;
            updateMessage();
        }

        private double real() {
            double v = min + value * (max - min);
            if (step > 0) v = Math.round(v / step) * step;
            return Math.max(min, Math.min(max, v));
        }

        @Override protected void updateMessage() {
            setMessage(Text.literal(label + ": " + String.format(Locale.ROOT, "%." + decimals + "f", real() * disp) + unit));
        }

        @Override protected void applyValue() { set.accept(real()); }
    }

    // ------------------------------------------------------------ drawing
    @Override
    public void render(DrawContext ctx, int mouseX, int mouseY, float delta) {
        super.render(ctx, mouseX, mouseY, delta);          // background + widgets (don't call renderBackground yourself: newer versions blur once per frame)

        ctx.drawCenteredTextWithShadow(textRenderer, Text.literal("AutoLooter").formatted(Formatting.BOLD), width / 2, 8, 0xFFFFFFFF);
        ctx.drawCenteredTextWithShadow(textRenderer,
                Text.literal((l.enabled ? "ON" : "OFF") + "  |  " + l.status + "  |  target: " + l.targetInfo),
                width / 2, 21, l.enabled ? 0xFF55FF55 : 0xFFAAAAAA);

        if (tab == 4) {
            int y = top + 5 * ROW_H + 2, limit = height - 34;
            if (y < limit) ctx.drawTextWithShadow(textRenderer, ShipScout.seedStatus(), left, y, 0xFFFFFFFF);
            y += 11;
            for (String line : ShipScout.nearestLines(3)) { if (y >= limit) break; ctx.drawTextWithShadow(textRenderer, line, left, y, 0xFFFFFFFF); y += 10; }
            String msg = ShipScout.lastMessage;
            if (msg != null && !msg.isEmpty()) {
                y += 3;
                int shown = 0;
                for (String line : msg.split("\n")) {
                    if (shown++ >= 3 || y >= limit) break;
                    ctx.drawTextWithShadow(textRenderer, line, left, y, 0xFFAAAAAA);
                    y += 10;
                }
            }
        }

        if (tab == 5) {
            int y = top + 4 * ROW_H + 2, limit = height - 34;
            String[] info = {
                    "Imported targets: " + ShipScout.customCount() + "   (file: config/autolooter-import.txt)",
                    "File format: one per line, 'x z' or 'x y z'. Press Import coords file once to create it.",
            };
            for (String line : info) { if (y >= limit) break; ctx.drawTextWithShadow(textRenderer, line, left, y, 0xFFFFFFFF); y += 10; }
            String msg = ShipScout.lastMessage;
            if (msg != null && !msg.isEmpty()) {
                y += 3;
                int shown = 0;
                for (String line : msg.split("\n")) {
                    if (shown++ >= 3 || y >= limit) break;
                    ctx.drawTextWithShadow(textRenderer, line, left, y, 0xFFAAAAAA);
                    y += 10;
                }
            }
        }

        if (tab == 6) {
            long secs = l.sessionTicks / 20;
            String[] lines = {
                    "Dragon heads mined:  " + l.headsLooted,
                    "Elytra taken from frames:  " + l.elytraLooted,
                    "Items taken from chests:  " + l.itemsTaken,
                    "Chests emptied:  " + l.chestsEmptied,
                    "XP bottles used:  " + l.bottlesUsed,
                    "Session time:  " + String.format(Locale.ROOT, "%d:%02d", secs / 60, secs % 60),
                    "Settings are saved automatically when you close this screen.",
            };
            for (int i = 0; i < lines.length; i++)
                ctx.drawTextWithShadow(textRenderer, lines[i], left, top + i * 12, i == lines.length - 1 ? 0xFFAAAAAA : 0xFFFFFFFF);
        }
    }

    // ------------------------------------------------------------ lifecycle
    @Override public boolean shouldPause() { return false; }

    @Override public void close() {
        if (client != null) client.setScreen(parent);
    }

    @Override public void removed() { l.sanitizeSettings(); l.saveConfig(); ShipScout.saveSettings(); }
}
