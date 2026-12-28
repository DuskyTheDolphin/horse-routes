package com.forgeward.routes;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.List;

/**
 * The bits to do with one route (its key, sharing, renaming, deleting) are behind its "..." button, so a row stays two buttons
 * and a stray click can't delete anything.
 */
public final class RouteScreen extends Screen {
    private static final int ROW = 26, BUTTON = 52, MORE = 20, TOP = 32, BOTTOM = 28;

    /** What a line of the list is. */
    public enum Kind { JUST, HOME, PLACE, ROUTE, CLIP }

    /** One line of the list: Just ride, Home, a waypoint, an own route, or a clipboard's with its slot. */
    public static final class Row {
        public final Kind kind;
        public final ClientRoutes.Item item;
        public final String name, by;
        public final String slot;   // a clipboard row's "add" argument: an inventory slot, or "pack:<key>" for one in a pack pocket
        public final double away, x, y, z;
        Row(ClientRoutes.Item item, double away) { kind = Kind.ROUTE; this.item = item; name = item.name; by = item.by; slot = null; this.away = away; x = y = z = 0; }
        Row(String slot, String name, String by) { kind = Kind.CLIP; item = null; this.name = name; this.by = by; this.slot = slot; away = 0; x = y = z = 0; }
        Row(Kind kind, String name, double x, double y, double z, double away) { this.kind = kind; item = null; this.name = name; by = ""; slot = null; this.away = away; this.x = x; this.y = y; this.z = z; }
        public boolean usable() { return kind == Kind.ROUTE ? item != null && away <= Replay.NEAR : kind != Kind.CLIP; }
    }

    private final List<Row> rows = new ArrayList<>();
    private int page;

    public RouteScreen() { super(Component.translatable(Routes.MOD_ID + ".list.title")); }

    @Override public boolean isPauseScreen() { return false; }

    public List<Row> rows() { return rows; }

    private void read() {
        rows.clear();
        LocalPlayer p = minecraft.player;
        rows.add(new Row(Kind.JUST, Component.translatable(Routes.MOD_ID + ".ride.just").getString(), 0, 0, 0, 0));
        Net.HomeAt h = ClientRoutes.home();
        rows.add(new Row(Kind.HOME, Component.translatable(Routes.MOD_ID + ".ride.home").getString(), h == null ? 0 : h.x(), h == null ? 0 : h.y(), h == null ? 0 : h.z(),
                h == null ? -1 : Math.hypot(h.x() - p.getX(), h.z() - p.getZ())));
        List<Row> places = new ArrayList<>();
        for (XaeroWaypoints.Point w : XaeroWaypoints.list()) places.add(new Row(Kind.PLACE, w.name(), w.x(), w.y(), w.z(), Math.hypot(w.x() - p.getX(), w.z() - p.getZ())));
        places.sort((a, b) -> Double.compare(a.away, b.away));
        rows.addAll(places);
        // Towns (Millénaire and MCA) go here, in a later 1.3.x.
        List<Row> routes = new ArrayList<>();
        for (ClientRoutes.Item i : ClientRoutes.all()) routes.add(new Row(i, ClientRoutes.away(i, p)));
        routes.sort((a, b) -> Double.compare(a.away, b.away));
        rows.addAll(routes);
        for (Object[] c : ClientRoutes.onClipboards(p)) rows.add(new Row((String) c[0], (String) c[1], (String) c[2]));
    }

    /** A route arrived or went while this was open. */
    void refresh() { read(); build(); }

    private int panelW() { return Math.min(width - 32, 400); }
    private int perPage() { return Math.max(1, (height - TOP - BOTTOM) / ROW); }
    public int rowsPerPage() { return perPage(); }
    /** The text beside the buttons. */
    public int textWidth() { return panelW() - BUTTON * 2 - MORE - 16; }

    @Override protected void init() {
        if (RoutesClient.serverSaves(Minecraft.getInstance())) PacketDistributor.sendToServer(new Net.Op("packclips", "", ""));
        refresh();
    }

    private void build() {
        clearWidgets();
        int w = panelW(), x = (width - w) / 2, per = perPage();
        int pages = Math.max(1, (rows.size() + per - 1) / per);
        page = Math.min(page, pages - 1);
        boolean riding = minecraft.player.getControlledVehicle() instanceof AbstractHorse;
        for (int i = page * per, y = TOP; i < rows.size() && i < (page + 1) * per; i++, y += ROW) {
            Row r = rows.get(i);
            if (r.kind == Kind.JUST || r.kind == Kind.HOME || r.kind == Kind.PLACE) {
                Button ride = Button.builder(Component.translatable(Routes.MOD_ID + ".list.ride"), b -> ride(r)).bounds(x + w - MORE - BUTTON - 4, y, BUTTON, 20).build();
                ride.active = riding;
                addRenderableWidget(ride);
                continue;
            }
            if (r.kind == Kind.CLIP) {
                addRenderableWidget(Button.builder(Component.translatable(Routes.MOD_ID + ".list.add"),
                        b -> PacketDistributor.sendToServer(new Net.Op("add", "", r.slot))).bounds(x + w - BUTTON, y, BUTTON, 20).build());
                continue;
            }
            Button toEnd = Button.builder(Component.translatable(Routes.MOD_ID + ".list.to_end"), b -> go(r, false)).bounds(x + w - MORE - BUTTON * 2 - 8, y, BUTTON, 20).build();
            Button toStart = Button.builder(Component.translatable(Routes.MOD_ID + ".list.to_start"), b -> go(r, true)).bounds(x + w - MORE - BUTTON - 4, y, BUTTON, 20).build();
            toEnd.active = toStart.active = riding && r.usable();
            addRenderableWidget(toEnd);
            addRenderableWidget(toStart);
            addRenderableWidget(Button.builder(Component.literal("..."), b -> minecraft.setScreen(new RouteDetailScreen(r.item.id))).bounds(x + w - MORE, y, MORE, 20).build());
        }
        int by = height - 24;
        if (pages > 1) {
            Button prev = Button.builder(Component.literal("<"), b -> { page--; build(); }).bounds(x, by, 20, 20).build();
            Button next = Button.builder(Component.literal(">"), b -> { page++; build(); }).bounds(x + 24, by, 20, 20).build();
            prev.active = page > 0;
            next.active = page < pages - 1;
            addRenderableWidget(prev);
            addRenderableWidget(next);
        }
        addRenderableWidget(Button.builder(Component.translatable(Routes.MOD_ID + ".list.set_home"), b -> PacketDistributor.sendToServer(new Net.Op("sethome", "", ""))).bounds(x + 48, by, 84, 20).build());
        addRenderableWidget(Button.builder(Component.translatable(Routes.MOD_ID + ".list.close"), b -> onClose()).bounds(x + w - 60, by, 60, 20).build());
        if (Replay.active()) {
            addRenderableWidget(Button.builder(Component.translatable(Routes.MOD_ID + ".list.stop"), b -> { Replay.end("user", false); onClose(); })
                    .bounds(x + w - 60 - 4 - 100, by, 100, 20).build());
        }
    }

    /** Just ride, Home (over routes, else over open land), or ride to a place over open land (RideTo). */
    public void ride(Row r) {
        Minecraft mc = minecraft;
        mc.setScreen(null);
        switch (r.kind) {
            case JUST -> AutoRide.start(mc);
            case HOME -> HomeKey.pressed(mc);
            case PLACE -> RideTo.go(mc, r.name, r.x, r.y, r.z, false);
            default -> { }
        }
    }

    private void go(Row r, boolean toStart) {
        Minecraft mc = minecraft;
        mc.setScreen(null);
        FreeCut.ride(mc, r.item, toStart);   // 1.4.12: a Wide route asks for a free cut first
    }

    public String clipped(String s) { return font.plainSubstrByWidth(s, textWidth()); }

    @Override public void render(GuiGraphics g, int mx, int my, float pt) {
        super.render(g, mx, my, pt);
        int w = panelW(), x = (width - w) / 2, per = perPage();
        g.drawCenteredString(font, title, width / 2, 8, 0xFFFFFF);
        if (rows.stream().noneMatch(r -> r.kind == Kind.ROUTE || r.kind == Kind.CLIP)) {
            g.drawCenteredString(font, Component.translatable(Routes.MOD_ID + ".list.none", RoutesClient.RECORD.getTranslatedKeyMessage()), width / 2, height / 2 - 12, 0xAAAAAA);
            g.drawCenteredString(font, Component.translatable(Routes.MOD_ID + ".list.none2"), width / 2, height / 2, 0xAAAAAA);
        }
        for (int i = page * per, y = TOP; i < rows.size() && i < (page + 1) * per; i++, y += ROW) {
            Row r = rows.get(i);
            g.drawString(font, clipped(r.name), x, y + 1, r.usable() || r.kind == Kind.CLIP ? 0xFFFFFF : 0x999999);
            g.drawString(font, clipped(detail(r)), x, y + 11, 0xAAAAAA);
        }
        if (!(minecraft.player.getControlledVehicle() instanceof AbstractHorse))
            g.drawCenteredString(font, Component.translatable(Routes.MOD_ID + ".list.ride_first"), width / 2, 19, 0xFFCC66);
    }

    public static String detail(Row r) {
        switch (r.kind) {
            case JUST: return Component.translatable(Routes.MOD_ID + ".ride.just_detail").getString();
            case HOME: return r.away < 0 ? Component.translatable(Routes.MOD_ID + ".ride.home_server").getString() : Component.translatable(Routes.MOD_ID + ".ride.place", Math.round(r.away)).getString();
            case PLACE: return Component.translatable(Routes.MOD_ID + ".ride.place", Math.round(r.away)).getString();
            case CLIP: return Component.translatable(Routes.MOD_ID + ".list.row_clipboard", r.by).getString();
            default: break;
        }
        long len = Math.round(r.item.route.length);
        if (r.away == Double.MAX_VALUE) return Component.translatable(Routes.MOD_ID + ".list.row_dim", len).getString();
        long away = Math.round(r.away);
        if (r.away > Replay.NEAR) return Component.translatable(Routes.MOD_ID + ".list.row_far", len, away).getString();
        return Component.translatable(Routes.MOD_ID + ".list.row", len, away, r.by).getString();
    }
}
