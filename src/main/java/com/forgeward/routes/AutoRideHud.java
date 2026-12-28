package com.forgeward.routes;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;

/**
 * Its own GUI layer, forgeward_routes:auto_ride_tag, below chat, so forgeward_hud's editor lists it as an element the player can
 * move or hide; the colours are copied here so this mod needs nothing else. Home: left of the hotbar, past the off-hand slot.
 * Nothing under F1.
 */
final class AutoRideHud {
    private AutoRideHud() {}

    static final ResourceLocation LAYER = ResourceLocation.fromNamespaceAndPath(Routes.MOD_ID, "auto_ride_tag");
    private static final int IRON0 = 0xFF191A21, IRON1 = 0xFF2C2F39, BRASS = 0xFFCDAA47, BONE = 0xFFEDE0C2, MUTED = 0xFFA2AAB2;
    static long drawn;

    static void register(RegisterGuiLayersEvent e) { e.registerBelow(VanillaGuiLayers.CHAT, LAYER, AutoRideHud::render); }

    private static void render(GuiGraphics g, DeltaTracker dt) {
        Minecraft mc = Minecraft.getInstance();
        if (!AutoRide.active() || mc.options.hideGui || !RoutesClient.AUTO_HUD.get()) return;
        Font f = mc.font;
        Component tag = Component.translatable(Routes.MOD_ID + ".auto.tag");
        String st = AutoRide.state();
        int tw = f.width(tag), sw = Math.round(f.width(st) * 0.75f);
        int w = 4 + tw + 4 + sw + 4, h = 13;
        int x = g.guiWidth() / 2 - 91 - 29 - 6 - w, y = g.guiHeight() - 19;
        g.fill(x, y, x + w, y + h, IRON0);
        g.fill(x + 1, y + 1, x + w - 1, y + h - 1, IRON1);
        g.fill(x + 1, y + 1, x + w - 1, y + 2, BRASS);
        g.drawString(f, tag, x + 4, y + 3, BONE, true);
        g.pose().pushPose();
        g.pose().translate(x + 4 + tw + 4, y + 5, 0);
        g.pose().scale(0.75f, 0.75f, 1f);
        g.drawString(f, st, 0, 0, MUTED, true);
        g.pose().popPose();
        drawn++;
    }
}
