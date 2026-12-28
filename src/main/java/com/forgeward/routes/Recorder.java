package com.forgeward.routes;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.horse.AbstractHorse;

import java.util.Arrays;

/** Writes down where the horse actually went: a point a block, plus every jump and landing, then simplifies when it stops. */
public final class Recorder {
    private Recorder() {}

    private static final int MAX_RAW = 24000;
    private static final double MIN_LENGTH = 8;
    private static final double[] TOLERANCES = {0.35, 0.7, 1.5, 3};

    private static boolean active;
    private static String dim;
    private static double[] x = new double[1024], y = new double[1024], z = new double[1024];
    private static byte[] f = new byte[1024];
    private static int n;
    private static double run;
    private static boolean wasJumping, inAir;
    private static float peakScale;
    private static int pendingFlags;

    private static byte[] pending;
    private static double pendingLength;
    private static int ticks, pendingTicks;
    private static Footing.Horse rider = new Footing.Horse();

    public static boolean recording() { return active; }
    public static boolean hasPending() { return pending != null; }
    public static byte[] pendingBytes() { return pending; }
    public static double pendingLength() { return pendingLength; }
    public static int pendingTicks() { return pendingTicks; }

    static void reset() { active = false; n = 0; pending = null; }
    static void savedOk() { pending = null; }

    static void pressed(Minecraft mc) {
        if (active) { finish(mc); return; }
        if (pending != null) { mc.setScreen(new NameScreen()); return; }
        LocalPlayer p = mc.player;
        if (!(p.getControlledVehicle() instanceof AbstractHorse h) || !h.isSaddled()) { RoutesClient.say(text("ride_first")); return; }
        if (!RoutesClient.serverSaves(mc)) { RoutesClient.say(text("no_server")); return; }
        active = true;
        dim = p.level().dimension().location().toString();
        n = 0; run = 0; ticks = 0;
        rider = ClientProbe.horse(h);
        wasJumping = false; inAir = false; peakScale = 0; pendingFlags = 0;
        add(h, 0);
        RoutesClient.say(Component.translatable(Routes.MOD_ID + ".record.started", RoutesClient.RECORD.getTranslatedKeyMessage()));
        Routes.LOG.info("[forgeward_routes] recording started in {}", dim);
    }

    static void tick(Minecraft mc) {
        if (!active) return;
        LocalPlayer p = mc.player;
        if (!dim.equals(p.level().dimension().location().toString())) {
            active = false; n = 0;
            RoutesClient.say(text("changed_world"));
            Routes.LOG.info("[forgeward_routes] recording dropped: dimension changed");
            return;
        }
        Entity v = p.getControlledVehicle();
        if (!(v instanceof AbstractHorse h)) { finish(mc); return; }
        ticks++;

        // A ridden jump: the scale builds while the key is held, the horse takes off on release (LocalPlayer.aiStep, tickRidden).
        peakScale = Math.max(peakScale, p.getJumpRidingScale());
        boolean jumping = h.isJumping();
        if (jumping && !wasJumping) {
            pendingFlags = Route.withScale(pendingFlags | Route.F_JUMP, Math.round(Math.max(peakScale, 0.4F) * 10)) & 255;
            peakScale = 0;
            inAir = true;
        }
        wasJumping = jumping;
        if (inAir && h.onGround() && !jumping) { pendingFlags |= Route.F_LAND; inAir = false; }

        double step = Math.hypot(h.getX() - x[n - 1], h.getZ() - z[n - 1]);
        if (step >= 1 || pendingFlags != 0) {
            run += step;
            add(h, pendingFlags);
            pendingFlags = 0;
        }
        if (n >= MAX_RAW) { RoutesClient.say(text("full")); finish(mc); return; }
        if (mc.level.getGameTime() % 40 == 0) RoutesClient.say(Component.translatable(Routes.MOD_ID + ".record.status", Math.round(run)));
    }

    private static void add(AbstractHorse h, int flags) {
        if (n == x.length) {
            x = Arrays.copyOf(x, n * 2); y = Arrays.copyOf(y, n * 2); z = Arrays.copyOf(z, n * 2); f = Arrays.copyOf(f, n * 2);
        }
        x[n] = h.getX(); y[n] = h.getY(); z[n] = h.getZ();
        f[n] = (byte) (flags | (h.isInWater() ? Route.F_WATER : 0));
        n++;
    }

    private static void finish(Minecraft mc) {
        active = false;
        Route raw = new Route(Arrays.copyOf(x, n), Arrays.copyOf(y, n), Arrays.copyOf(z, n), Arrays.copyOf(f, n));
        if (raw.size() < 2 || raw.length < MIN_LENGTH) {
            RoutesClient.say(text("too_short"));
            Routes.LOG.info("[forgeward_routes] recording too short to keep: {} blocks", Math.round(raw.length));
            return;
        }
        Route kept = raw;
        byte[] bytes = null;
        for (double t : TOLERANCES) {
            kept = raw.simplified(t);
            bytes = kept.encode();
            if (bytes.length <= Route.MAX_BYTES) break;
        }
        if (bytes == null || bytes.length > Route.MAX_BYTES) { RoutesClient.say(text("full")); return; }
        // Small wobbles straightened, only where the straighter line is clear against the real blocks: never through what it went round.
        long t0 = System.nanoTime();
        int before = kept.size();
        Route straight = Footing.smooth(new ClientProbe(mc.level), rider, kept, 1.5);
        byte[] sb = straight.encode();
        if (sb.length <= Route.MAX_BYTES) { kept = straight; bytes = sb; }
        Routes.LOG.info("[forgeward_routes] smoothing: {} -> {} points, {} blocks -> {}, {} ms", before, kept.size(), Math.round(raw.length), Math.round(kept.length), (System.nanoTime() - t0) / 1_000_000);
        for (int i = 0; i < kept.size(); i++) if ((kept.flags[i] & Route.F_JUMP) != 0) {
            int land = i;
            for (int k = i + 1; k < kept.size(); k++) if ((kept.flags[k] & Route.F_LAND) != 0) { land = k; break; }
            Routes.LOG.info("[forgeward_routes] recorded jump: {} along, down at {}, strength {}, rise {}", Math.round(kept.s[i]), Math.round(kept.s[land]), Route.jumpScale(kept.flags[i]), String.format("%.1f", kept.y[land] - kept.y[i]));
        }
        pending = bytes;
        pendingLength = kept.length;
        pendingTicks = ticks;
        Routes.LOG.info("[forgeward_routes] recorded: {} raw points -> {} points, {} bytes, {} blocks", raw.size(), kept.size(), bytes.length, Math.round(kept.length));
        mc.setScreen(new NameScreen());
    }

    private static Component text(String key) { return Component.translatable(Routes.MOD_ID + ".record." + key); }
}
