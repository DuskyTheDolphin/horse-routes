package com.forgeward.routes;

import com.github.exopandora.shouldersurfing.client.ShoulderSurfing;
import com.github.exopandora.shouldersurfing.client.ShoulderSurfingCamera;
import net.minecraft.util.Mth;

/**
 * The pack ships Shoulder Surfing with decoupled_camera = true, where the mouse only moves the camera. Left alone the camera would
 * stay put while the horse turned away from it, so it eases round to the horse's heading, unless the rider moved it in the last 3 s.
 * Only loaded when the mod is there (RoutesClient.SS).
 */
final class SsLink {
    private SsLink() {}

    private static final float EASE = 3;
    private static final int LOOK_HOLD_TICKS = 60;
    private static float lastSet = Float.NaN;
    private static int heldFor;

    /** The mouse only turns the camera: auto-ride takes its heading from A/D then. */
    static boolean decoupled() {
        ShoulderSurfing ss = ShoulderSurfing.getInstance();
        return ss.isShoulderSurfing() && ss.isCameraDecoupled();
    }

    static void ease(float heading) {
        ShoulderSurfing ss = ShoulderSurfing.getInstance();
        if (!ss.isShoulderSurfing() || !ss.isCameraDecoupled()) { lastSet = Float.NaN; return; }
        ShoulderSurfingCamera cam = (ShoulderSurfingCamera) ss.getCamera();
        float now = cam.getYRot();
        if (!Float.isNaN(lastSet) && Math.abs(Mth.wrapDegrees(now - lastSet)) > 0.5F) heldFor = LOOK_HOLD_TICKS;
        if (heldFor > 0) { heldFor--; lastSet = now; return; }
        float next = now + Mth.clamp(Mth.wrapDegrees(heading - now), -EASE, EASE);
        cam.setYRot(next);
        lastSet = next;
    }
}
