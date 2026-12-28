package com.forgeward.routes;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.settings.KeyModifier;
import net.neoforged.neoforge.network.PacketDistributor;

/** One route: its key, a clipboard copy, its name. Deleting takes two clicks and nothing can bring it back, so the second says so. */
public final class RouteDetailScreen extends Screen {
    private final String id;
    private boolean listening, listeningStart, confirmDelete;
    private Component note = Component.empty();

    public RouteDetailScreen(String id) {
        super(Component.empty());
        this.id = id;
    }

    @Override public boolean isPauseScreen() { return false; }

    private int w() { return Math.min(width - 32, 220); }

    @Override protected void init() { build(); }

    /** The route changed on the server (its mode, or back to its recording). */
    void refresh() { if (minecraft != null) build(); }

    private void build() {
        clearWidgets();
        int w = w(), x = (width - w) / 2, y = Math.max(44, height / 2 - 60);
        ClientRoutes.Item it = ClientRoutes.byId(id);
        if (it == null) { minecraft.setScreen(new RouteScreen()); return; }
        int half = (w - 2) / 2;
        addRenderableWidget(keyButton(false, x, y, half));
        addRenderableWidget(keyButton(true, x + w - half, y, half));
        Button clear = Button.builder(Component.translatable(Routes.MOD_ID + ".detail.clear"), b -> { RouteKeys.clear(id); note = Component.empty(); build(); }).bounds(x, y + 22, w, 20).build();
        clear.active = RouteKeys.slotOf(id, false) >= 0 || RouteKeys.slotOf(id, true) >= 0;
        addRenderableWidget(clear);
        Button share = Button.builder(Component.translatable(Routes.MOD_ID + ".detail.share"), b -> PacketDistributor.sendToServer(new Net.Op("share", id, ""))).bounds(x, y + 44, w, 20).build();
        addRenderableWidget(share);
        addRenderableWidget(Button.builder(Component.translatable(Routes.MOD_ID + ".detail.rename"), b -> minecraft.setScreen(new NameScreen(id, it.name))).bounds(x, y + 66, w, 20).build());
        // The corridor: Trail (locked, about 3 either side) or Wide (8 either side, learns). Changeable any time.
        addRenderableWidget(Button.builder(Component.translatable(Routes.MOD_ID + (it.wide() ? ".mode.wide" : ".mode.trail")),
                b -> PacketDistributor.sendToServer(new Net.Op("mode", id, it.wide() ? Net.TRAIL : Net.WIDE))).bounds(x, y + 88, half, 20).build());
        // 1.4.11: undo steps back one kept change per press, all the way to the oldest kept; "Back to recording" is the one step to the
        // original.
        int undos = ClientRoutes.undosOf(id);
        Button undo = Button.builder(Component.translatable(Routes.MOD_ID + ".detail.undo", undos), b -> PacketDistributor.sendToServer(new Net.Op("undo", id, ""))).bounds(x + w - half, y + 88, half, 20).build();
        undo.active = undos > 0;
        addRenderableWidget(undo);
        Button reset = Button.builder(Component.translatable(Routes.MOD_ID + ".detail.reset"), b -> PacketDistributor.sendToServer(new Net.Op("reset", id, ""))).bounds(x, y + 110, w, 20).build();
        reset.active = it.learned();
        addRenderableWidget(reset);
        y += 22;
        // 1.4.9: what the route does when it gets there; one click moves to the next option, saved on the server.
        String arrival = ArriveChoice.of(id);
        addRenderableWidget(Button.builder(Component.translatable(Routes.MOD_ID + ".detail.arrival", Component.translatable(Routes.MOD_ID + ".arrival." + arrival)),
                b -> PacketDistributor.sendToServer(new Net.Op("arrival", id, ArriveChoice.next(arrival)))).bounds(x, y + 110, w, 20).build());
        addRenderableWidget(Button.builder(Component.translatable(Routes.MOD_ID + (confirmDelete ? ".detail.delete_sure" : ".detail.delete")), b -> {
            if (!confirmDelete) { confirmDelete = true; build(); return; }
            PacketDistributor.sendToServer(new Net.Op("delete", id, ""));
            minecraft.setScreen(new RouteScreen());
        }).bounds(x, y + 132, w, 20).build());
        addRenderableWidget(Button.builder(Component.translatable(Routes.MOD_ID + ".detail.back"), b -> onClose()).bounds(x, y + 154, w, 20).build());
    }

    private Button keyButton(boolean toStart, int x, int y, int w) {
        Component label = listening && listeningStart == toStart ? Component.translatable(Routes.MOD_ID + ".detail.press")
                : Component.translatable(Routes.MOD_ID + (toStart ? ".detail.key_start" : ".detail.key_end"), RouteKeys.keyName(id, toStart));
        return Button.builder(label, b -> {
            listening = true;
            listeningStart = toStart;
            note = Component.translatable(Routes.MOD_ID + ".detail.press_hint");
            build();
        }).bounds(x, y, w, 20).build();
    }

    @Override public void onClose() { minecraft.setScreen(new RouteScreen()); }

    @Override public boolean keyPressed(int key, int scan, int mods) {
        if (!listening) return super.keyPressed(key, scan, mods);
        if (key == InputConstants.KEY_ESCAPE) { listening = false; note = Component.empty(); build(); return true; }
        // A modifier alone isn't the key yet: wait for what it's held with.
        if (key == InputConstants.KEY_LSHIFT || key == InputConstants.KEY_RSHIFT || key == InputConstants.KEY_LCONTROL || key == InputConstants.KEY_RCONTROL
                || key == InputConstants.KEY_LALT || key == InputConstants.KEY_RALT) return true;
        InputConstants.Key k = InputConstants.getKey(key, scan);
        KeyModifier m = (mods & 2) != 0 ? KeyModifier.CONTROL : (mods & 4) != 0 ? KeyModifier.ALT : (mods & 1) != 0 ? KeyModifier.SHIFT : KeyModifier.NONE;
        listening = false;
        KeyMapping holder = RouteKeys.holder(id, listeningStart, k, m);
        if (holder != null) note = Component.translatable(Routes.MOD_ID + ".detail.taken", Component.translatable(holder.getName()));
        else if (RouteKeys.assign(id, listeningStart, k, m)) note = Component.empty();
        else note = Component.translatable(Routes.MOD_ID + ".detail.slots_full", RouteKeys.SLOTS);
        build();
        return true;
    }

    public Component note() { return note; }

    @Override public void render(GuiGraphics g, int mx, int my, float pt) {
        super.render(g, mx, my, pt);
        ClientRoutes.Item it = ClientRoutes.byId(id);
        if (it == null) return;
        int y = Math.max(44, height / 2 - 60);
        g.drawCenteredString(font, font.plainSubstrByWidth(it.name, width - 32), width / 2, y - 30, 0xFFFFFF);
        g.drawCenteredString(font, Component.translatable(Routes.MOD_ID + ".detail.info", Math.round(it.route.length), it.by), width / 2, y - 18, 0xAAAAAA);
        g.drawCenteredString(font, note, width / 2, Math.min(height - 12, y + 200), 0xFFCC66);
    }
}
