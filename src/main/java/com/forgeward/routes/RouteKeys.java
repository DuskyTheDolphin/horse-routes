package com.forgeward.routes;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.animal.horse.AbstractHorse;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import net.neoforged.neoforge.client.settings.KeyModifier;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Two keys per route, one per direction. Controls lists KeyMappings fixed at start-up, so these are 24 slots, all unbound by
 * default so no default ever lands on anyone's key (memory never-touch-player-keybinds). The route menu fills a slot and only
 * ever writes these; they show in Controls too, and a key saved there is honoured. Which route and direction each slot holds is
 * this client's own, in a small file by route id.
 */
public final class RouteKeys {
    private RouteKeys() {}

    public static final int SLOTS = 24;
    static final KeyMapping[] KEYS = new KeyMapping[SLOTS];
    private static final String[] HOLDS = new String[SLOTS];   // "<route id>:end" or "<route id>:start"
    private static boolean loaded;

    static {
        for (int i = 0; i < SLOTS; i++)
            KEYS[i] = new KeyMapping("key." + Routes.MOD_ID + ".slot" + (i + 1), KeyConflictContext.IN_GAME, KeyModifier.NONE,
                    InputConstants.UNKNOWN.getType(), InputConstants.UNKNOWN.getValue(), "key.categories." + Routes.MOD_ID);
    }

    public static KeyMapping key(int slot) { return KEYS[slot]; }

    private static String tag(String id, boolean toStart) { return id + (toStart ? ":start" : ":end"); }

    private static Path file() { return Minecraft.getInstance().gameDirectory.toPath().resolve("config").resolve("forgeward_routes-keys.properties"); }

    private static void load() {
        if (loaded) return;
        loaded = true;
        Path f = file();
        if (!Files.exists(f)) return;
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) { p.load(r); }
        catch (IOException x) { Routes.LOG.warn("[forgeward_routes] couldn't read route keys: {}", x.toString()); return; }
        for (int i = 0; i < SLOTS; i++) HOLDS[i] = p.getProperty("slot" + (i + 1));
    }

    private static void write() {
        Properties p = new Properties();
        for (int i = 0; i < SLOTS; i++) if (HOLDS[i] != null) p.setProperty("slot" + (i + 1), HOLDS[i]);
        try (Writer w = Files.newBufferedWriter(file(), StandardCharsets.UTF_8)) { p.store(w, "forgeward_routes: which route and direction each route key follows"); }
        catch (IOException x) { Routes.LOG.warn("[forgeward_routes] couldn't save route keys: {}", x.toString()); }
    }

    /** The slot holding this route and direction with a key on it, or -1. A slot unbound in Controls has no key, so it counts as free. */
    public static int slotOf(String id, boolean toStart) {
        load();
        String t = tag(id, toStart);
        for (int i = 0; i < SLOTS; i++) if (t.equals(HOLDS[i]) && !KEYS[i].isUnbound()) return i;
        return -1;
    }

    public static Component keyName(String id, boolean toStart) {
        int s = slotOf(id, toStart);
        return s < 0 ? Component.translatable(Routes.MOD_ID + ".detail.no_key") : KEYS[s].getTranslatedKeyMessage();
    }

    /** What already holds this chord in play, or null. This direction's own slot doesn't count. */
    public static KeyMapping holder(String id, boolean toStart, InputConstants.Key key, KeyModifier mod) {
        int own = slotOf(id, toStart);
        for (KeyMapping k : Minecraft.getInstance().options.keyMappings) {
            if (own >= 0 && k == KEYS[own]) continue;
            if (!k.isUnbound() && k.getKey().equals(key) && k.getKeyModifier() == mod) return k;
        }
        return null;
    }

    /** False when all the slots are taken. */
    public static boolean assign(String id, boolean toStart, InputConstants.Key key, KeyModifier mod) {
        load();
        int s = slotOf(id, toStart);
        for (int i = 0; i < SLOTS && s < 0; i++) if (KEYS[i].isUnbound()) s = i;
        if (s < 0) return false;
        KEYS[s].setKeyModifierAndCode(mod, key);
        HOLDS[s] = tag(id, toStart);
        save();
        return true;
    }

    /** Both directions. Also what a deleted route gets, so its slots come free. */
    public static void clear(String id) {
        boolean any = false;
        for (boolean toStart : new boolean[] {false, true}) {
            int s = slotOf(id, toStart);
            if (s < 0) continue;
            KEYS[s].setKeyModifierAndCode(KeyModifier.NONE, InputConstants.UNKNOWN);
            HOLDS[s] = null;
            any = true;
        }
        if (any) save();
    }

    static void forget(String id) { clear(id); }

    private static void save() {
        KeyMapping.resetMapping();
        Minecraft.getInstance().options.save();
        write();
    }

    static void tick(Minecraft mc) {
        load();
        for (int i = 0; i < SLOTS; i++) {
            while (KEYS[i].consumeClick()) pressed(mc, HOLDS[i]);
        }
    }

    /** Follow it this way. Already following it this way, stop; following it the other way, turn round. */
    private static void pressed(Minecraft mc, String held) {
        if (held == null) return;
        int colon = held.lastIndexOf(':');
        if (colon < 0) return;
        String id = held.substring(0, colon);
        boolean toStart = held.endsWith(":start");
        ClientRoutes.Item it = ClientRoutes.byId(id);
        if (it == null) { RoutesClient.say(Component.translatable(Routes.MOD_ID + ".key.not_here")); return; }
        if (Replay.active() && id.equals(Replay.routeId()) && Replay.reversed() == toStart) { Replay.end("user", false); return; }
        if (!ClientRoutes.here(it, mc.player)) { RoutesClient.say(Component.translatable(Routes.MOD_ID + ".key.other_dim", it.name)); return; }
        double away = ClientRoutes.away(it, mc.player);
        if (away > Replay.NEAR) { RoutesClient.say(Component.translatable(Routes.MOD_ID + ".key.too_far", it.name, Math.round(away))); return; }
        if (!(mc.player.getControlledVehicle() instanceof AbstractHorse)) { RoutesClient.say(Component.translatable(Routes.MOD_ID + ".list.ride_first")); return; }
        FreeCut.ride(mc, it, toStart);   // 1.4.12: a Wide route asks for a free cut first
    }
}
