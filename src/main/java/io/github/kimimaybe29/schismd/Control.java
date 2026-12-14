package io.github.kimimaybe29.schismd;

import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import com.mojang.blaze3d.platform.InputConstants;

/** Owns the display and input routing; selection does not alter either network connection. */
public final class Control {
    private static boolean selected, debugHeld;
    static int switches;
    static String lastHud = "";
    static int lastHudSwitch = -1;

    private Control() { }

    public static boolean active() { return selected && PlanD.worker != null; }

    static Entity projection(Minecraft mc) {
        return mc.level == null || PlanD.worker == null ? null : mc.level.getEntity(PlanD.worker.entityId());
    }

    static boolean select(Minecraft mc, boolean next) {
        Entity newCamera = next ? projection(mc) : mc.player;
        if (newCamera == null || (next && !PlanD.requireWorker().ready())) return false;
        if (next == selected) return true;
        if (!next && PlanD.worker != null) PlanD.worker.releaseControls();
        selected = next;
        switches++;
        mc.setCameraEntity(newCamera);
        return true;
    }

    static void restore(Minecraft mc) {
        if (selected && mc.player != null) mc.setCameraEntity(mc.player);
        selected = debugHeld = false;
        if (mc.gui.screen() instanceof Selection || mc.gui.screen() instanceof InventoryView) mc.gui.setScreen(null);
    }

    static void tick(Minecraft mc) {
        if (!selected) return;
        Entity projection = projection(mc);
        if (projection == null) {
            if (mc.player != null) select(mc, false);
            return;
        }
        if (mc.getCameraEntity() != projection) mc.setCameraEntity(projection);
        PlanD.requireWorker().orientProjection(projection);
    }

    public static boolean key(Minecraft mc, int action, KeyEvent event) {
        int key = event.key();
        if (key == InputConstants.KEY_F3) {
            if (action == InputConstants.PRESS) debugHeld = true;
            if (action == InputConstants.RELEASE) {
                debugHeld = false;
                if (mc.gui.screen() instanceof Selection screen && screen.debug) {
                    mc.options.keyDebugModifier.setDown(false);
                    screen.accept();
                    return true;
                }
            }
        }
        if (action != InputConstants.PRESS || mc.gui.screen() != null || mc.player == null) return false;
        if (key == InputConstants.KEY_Z && PlanD.worker != null) return select(mc, !selected);
        if (key == InputConstants.KEY_F6) {
            boolean manager = mc.hasControlDown();
            boolean debug = debugHeld || mc.options.keyDebugModifier.isDown();
            mc.gui.setScreen(new Selection(manager, debug && !manager));
            return true;
        }
        return false;
    }

    public static void turn(double dx, double dy) {
        if (active()) {
            PlanD.requireWorker().turn(dx, dy);
            Entity e = projection(Minecraft.getInstance());
            if (e != null) PlanD.requireWorker().orientProjection(e);
        }
    }

    public static boolean scroll(double dy) {
        if (!active() || dy == 0 || Minecraft.getInstance().gui.screen() != null) return false;
        Worker worker = PlanD.requireWorker();
        worker.selectSlot(Math.floorMod(worker.selectedSlot() - (int) Math.signum(dy), 9));
        return true;
    }

    /** Called in place of the host game bindings when the worker is selected. */
    public static void bindings(Minecraft mc) {
        Worker worker = PlanD.requireWorker();
        var opt = mc.options;
        for (int i = 0; i < 9; i++) if (opt.keyHotbarSlots[i].consumeClick()) worker.selectSlot(i);
        if (opt.keyInventory.consumeClick()) mc.gui.setScreen(new InventoryView());
        while (opt.keyAttack.consumeClick()) { }
        while (opt.keyUse.consumeClick()) { }
        while (opt.keyPickItem.consumeClick()) { }
        while (opt.keyDrop.consumeClick()) { }
        while (opt.keySwapOffhand.consumeClick()) { }
    }

    public static void renderHud(GuiGraphicsExtractor out) {
        if (!active()) return;
        Worker worker = PlanD.requireWorker();
        var font = Minecraft.getInstance().font;
        int x = (out.guiWidth() - 180) / 2, y = out.guiHeight() - 24;
        lastHud = worker.name();
        lastHudSwitch = switches;
        for (int i = 0; i < 9; i++) drawItem(out, worker.item(i), x + i * 20, y, worker.selectedSlot() == i);
        out.text(font, String.format(java.util.Locale.ROOT, "%s  HP %.1f  Food %d", worker.name(), worker.health(), worker.food()), x, y - 13, 0xffe2f6fb);
        if (worker.progress() > 0) out.fill(x, y - 3, x + (int) (180 * worker.progress()), y - 1, 0xffffff90);
    }

    public static void markHostHud() {
        var client = Minecraft.getInstance();
        if (client.player != null) {
            lastHud = client.player.getName().getString();
            lastHudSwitch = switches;
        }
    }

    private static void drawItem(GuiGraphicsExtractor out, ItemStack stack, int x, int y, boolean highlight) {
        out.fill(x, y, x + 19, y + 19, highlight ? 0xffa3dbe9 : 0xc0181a1c);
        out.fill(x + 1, y + 1, x + 18, y + 18, 0xd0272c30);
        if (!stack.isEmpty()) {
            out.fakeItem(stack, x + 2, y + 2);
            out.itemDecorations(Minecraft.getInstance().font, stack, x + 2, y + 2);
        }
    }

    static final class InventoryView extends Screen {
        InventoryView() { super(Component.literal("Schism D · worker inventory")); }
        @Override public boolean isPauseScreen() { return false; }
        @Override public void extractRenderState(GuiGraphicsExtractor out, int px, int py, float partial) {
            int x = (width - 180) / 2, y = (height - 100) / 2;
            out.fill(x - 8, y - 27, x + 187, y + 88, 0xe0232830);
            out.centeredText(font, getTitle(), width / 2, y - 20, 0xffe2f6fb);
            out.centeredText(font, "Read only", width / 2, y - 8, 0xffbec8d1);
            if (PlanD.worker == null) return;
            Worker worker = PlanD.requireWorker();
            for (int i = 0; i < 36; i++) {
                int row = i < 9 ? 3 : (i - 9) / 9;
                drawItem(out, worker.item(i), x + (i % 9) * 20, y + row * 20 + (i < 9 ? 4 : 0), i == worker.selectedSlot());
            }
        }
    }

    static final class Selection extends Screen {
        private final boolean manager, debug;
        private boolean target = !selected;
        Selection(boolean manager, boolean debug) {
            super(Component.literal(manager ? "Schism D · local worker" : "Schism D · player selector"));
            this.manager = manager;
            this.debug = debug;
        }
        @Override public boolean isPauseScreen() { return false; }
        void accept() {
            Minecraft mc = Minecraft.getInstance();
            if (manager) {
                if (PlanD.worker == null) {
                    try { PlanD.start(mc); }
                    catch (RuntimeException ex) { PlanD.LOG.warn("Worker start refused: {}", ex.getMessage()); }
                } else PlanD.stop("stopped");
            } else select(mc, target);
            mc.gui.setScreen(null);
        }
        @Override public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            if (event.button() != InputConstants.MOUSE_BUTTON_LEFT
                    || Math.abs(event.x() - width / 2.0) > 116
                    || Math.abs(event.y() - height / 2.0) > 18) return super.mouseClicked(event, doubleClick);
            target = event.x() >= width / 2.0;
            accept();
            return true;
        }
        @Override public boolean keyPressed(KeyEvent event) {
            return switch (event.key()) {
                case InputConstants.KEY_F6, InputConstants.KEY_LEFT, InputConstants.KEY_RIGHT -> { target = !target; yield true; }
                case InputConstants.KEY_RETURN, InputConstants.KEY_NUMPADENTER -> { accept(); yield true; }
                default -> super.keyPressed(event);
            };
        }
        @Override public void extractRenderState(GuiGraphicsExtractor out, int px, int py, float partial) {
            int x = width / 2, y = height / 2;
            out.fill(x - 120, y - 33, x + 120, y + 34, 0xe0232830);
            out.centeredText(font, getTitle(), x, y - 24, 0xffe2f6fb);
            if (manager) {
                out.centeredText(font, PlanD.worker == null ? "Enter: start offline worker" : "Enter: disconnect worker", x, y - 3, 0xffdfdfdf);
            } else {
                var p = Minecraft.getInstance().player;
                String host = p == null ? "Host" : p.getName().getString();
                out.centeredText(font, host, x - 58, y - 3, !target ? 0xff91e6ff : 0xff909090);
                out.centeredText(font, PlanD.worker == null ? "Headless worker" : PlanD.worker.name(), x + 58, y - 3, target ? 0xff91e6ff : 0xff909090);
                out.centeredText(font, debug ? "Release F3 to select" : "F6/arrows: choose   Enter: select", x, y + 14, 0xffdfdfdf);
            }
        }
    }
}
