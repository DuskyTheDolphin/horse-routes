package com.forgeward.routes;

import net.neoforged.fml.ModList;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** No Xaero, or anything unexpected: an empty list. */
public final class XaeroWaypoints {
    private XaeroWaypoints() {}

    public record Point(String name, double x, double y, double z) {}

    public static String lastProblem = "";

    public static List<Point> list() {
        List<Point> out = new ArrayList<>();
        if (!ModList.get().isLoaded("xaerominimap")) { lastProblem = "Xaero's Minimap absent"; return out; }
        try {
            Object module = Class.forName("xaero.hud.minimap.BuiltInHudModules").getField("MINIMAP").get(null);
            Object session = call(module, "getCurrentSession");
            Object world = session == null ? null : call(call(session, "getWorldManager"), "getCurrentWorld");
            if (world == null) { lastProblem = "no Xaero world yet"; return out; }
            for (Object set : (Iterable<?>) call(world, "getIterableWaypointSets"))
                for (Object w : (Iterable<?>) call(set, "getWaypoints")) {
                    if ((Boolean) call(w, "isDisabled") || (Boolean) call(w, "isTemporary")) continue;
                    Object purpose = call(w, "getPurpose");
                    if (purpose != null && (Boolean) call(purpose, "isDeath")) continue;
                    out.add(new Point(String.valueOf(call(w, "getName")), ((Number) call(w, "getX")).intValue() + 0.5, ((Number) call(w, "getY")).intValue(), ((Number) call(w, "getZ")).intValue() + 0.5));
                }
            lastProblem = "";
        } catch (Throwable t) {
            lastProblem = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        return out;
    }

    private static Object call(Object o, String name) throws Exception {
        if (o == null) return null;
        Method m = o.getClass().getMethod(name);
        m.setAccessible(true);
        return m.invoke(o);
    }
}
