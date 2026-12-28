package com.forgeward.routes;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * Names a finished recording, or renames a route. Closing it any other way than Save loses nothing: a recording waits until the record
 * key is pressed again, and a rename just stays as it was.
 */
public final class NameScreen extends Screen {
    private final String renaming, oldName;
    private EditBox box;
    private Button save;
    public static boolean wide;

    static Component modeLabel() { return Component.translatable(Routes.MOD_ID + (wide ? ".mode.wide" : ".mode.trail")); }

    public NameScreen() { this(null, ""); }

    public NameScreen(String routeId, String oldName) {
        super(Component.translatable(Routes.MOD_ID + (routeId == null ? ".name.title" : ".name.rename")));
        renaming = routeId;
        this.oldName = oldName;
        if (routeId == null && !Recorder.hasPending()) wide = false;
    }

    @Override public boolean isPauseScreen() { return false; }

    @Override protected void init() {
        int w = Math.min(width - 32, 220), x = (width - w) / 2, y = height / 2 - 20;
        box = addRenderableWidget(new EditBox(font, x, y, w, 20, title));
        box.setMaxLength(Routes.MAX_NAME);
        box.setValue(oldName);
        box.setResponder(s -> { if (save != null) save.active = !s.isBlank(); });
        int bw = (w - 4) / 2;
        save = addRenderableWidget(Button.builder(Component.translatable(Routes.MOD_ID + ".name.save"), b -> submit()).bounds(x, y + 26, bw, 20).build());
        addRenderableWidget(Button.builder(Component.translatable(Routes.MOD_ID + (renaming == null ? ".name.later" : ".detail.back")), b -> onClose()).bounds(x + bw + 4, y + 26, bw, 20).build());
        save.active = !box.getValue().isBlank();
        // Picked at save, changeable later in the route's own screen. New routes start as Trail.
        if (renaming == null) addRenderableWidget(Button.builder(modeLabel(), b -> { wide = !wide; b.setMessage(modeLabel()); }).bounds(x, y + 48, w, 20).build());
        setInitialFocus(box);
    }

    @Override public boolean keyPressed(int key, int scan, int mods) {
        if ((key == 257 || key == 335) && save.active) { submit(); return true; }   // Enter, keypad Enter
        return super.keyPressed(key, scan, mods);
    }

    private void submit() {
        String name = box.getValue().strip();
        if (name.isEmpty()) return;
        if (renaming != null) {
            PacketDistributor.sendToServer(new Net.Op("rename", renaming, name));
            minecraft.setScreen(new RouteDetailScreen(renaming));
            return;
        }
        byte[] data = Recorder.pendingBytes();
        if (data == null) return;
        PacketDistributor.sendToServer(new Net.Save(name, data, wide ? Net.WIDE : Net.TRAIL, Recorder.pendingTicks()));
        wide = false;
        minecraft.setScreen(null);
    }

    @Override public void onClose() {
        if (renaming != null) { minecraft.setScreen(new RouteDetailScreen(renaming)); return; }
        minecraft.setScreen(null);
        RoutesClient.say(Component.translatable(Routes.MOD_ID + ".record.not_saved", RoutesClient.RECORD.getTranslatedKeyMessage()));
    }

    @Override public void render(GuiGraphics g, int mx, int my, float pt) {
        super.render(g, mx, my, pt);
        g.drawCenteredString(font, title, width / 2, height / 2 - 48, 0xFFFFFF);
        if (renaming == null) g.drawCenteredString(font, Component.translatable(Routes.MOD_ID + ".name.info", Math.round(Recorder.pendingLength())), width / 2, height / 2 - 34, 0xAAAAAA);
    }
}
