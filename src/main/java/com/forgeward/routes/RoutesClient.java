package com.forgeward.routes;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.chat.Component;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.MovementInputUpdateEvent;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import net.neoforged.neoforge.client.settings.KeyModifier;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.network.PacketDistributor;

/**
 * The rider's half: keys, the recorder, the follower. Input goes on at MovementInputUpdateEvent, LOWEST, which LocalPlayer fires after
 * KeyboardInput.tick (Icy's gait mixin sits at its TAIL) and after Shoulder Surfing's handler, so this writes last with no input mixin.
 */
@Mod(value = Routes.MOD_ID, dist = Dist.CLIENT)
public final class RoutesClient {
    public static final KeyMapping RECORD = new KeyMapping("key." + Routes.MOD_ID + ".record", KeyConflictContext.IN_GAME, KeyModifier.ALT,
            InputConstants.Type.KEYSYM, 82, "key.categories." + Routes.MOD_ID);
    public static final KeyMapping LIST = new KeyMapping("key." + Routes.MOD_ID + ".list", KeyConflictContext.IN_GAME, KeyModifier.ALT,
            InputConstants.Type.KEYSYM, 84, "key.categories." + Routes.MOD_ID);

    public static final KeyMapping HOME = new KeyMapping("key." + Routes.MOD_ID + ".home", KeyConflictContext.IN_GAME, KeyModifier.ALT,
            InputConstants.Type.KEYSYM, 72, "key.categories." + Routes.MOD_ID);   // GLFW H
    /** Version 2: gallop wherever the ground allows. */
    public static final KeyMapping FULL = new KeyMapping("key." + Routes.MOD_ID + ".full_speed", KeyConflictContext.IN_GAME, KeyModifier.ALT,
            InputConstants.Type.KEYSYM, 71, "key.categories." + Routes.MOD_ID);   // GLFW G
    /**
     * Alt+C: nothing in the full-pack key list holds it, vanilla hardcodes no Alt chord (javap KeyboardHandler), and NeoForge
     * keeps plain C (ParCool crawl) off while Alt is held.
     */
    public static final KeyMapping AUTO = new KeyMapping("key." + Routes.MOD_ID + ".auto_ride", KeyConflictContext.IN_GAME, KeyModifier.ALT,
            InputConstants.Type.KEYSYM, 67, "key.categories." + Routes.MOD_ID);   // GLFW C

    private static final ModConfigSpec.Builder CFG = new ModConfigSpec.Builder();
    /** A client can't read what's generated, so this is a plain radius. */
    public static final ModConfigSpec.IntValue PREGEN_RADIUS = CFG.translation("forgeward_routes.config.pregen_radius")
            .defineInRange("pregen_radius", 30000000, 0, 30000000);
    public static final ModConfigSpec.DoubleValue HOSTILE_BERTH;
    public static final ModConfigSpec.BooleanValue STOP_ANY_HURT, STRAY_PAST_WIDTH, FREE_CUTS;
    static {
        CFG.push("riding");
        HOSTILE_BERTH = CFG.comment("How wide a berth it gives a hostile mob, in blocks past its body (it passes closer if that is the only way round)").translation("forgeward_routes.config.hostile_berth").defineInRange("hostile_berth", 2.0, 0.0, 4.0);
        // 1.3.0: straying ships ON. The option stays, so a player can turn it off.
        STRAY_PAST_WIDTH = CFG.comment("A learning route may plan up to 2 blocks past its width, to find a better way").translation("forgeward_routes.config.stray_past_width").define("stray_past_width", true);
        // 1.4.12 free cuts: ships ON; the option is there so a player can ride their saved lines as they are.
        FREE_CUTS = CFG.comment("A Wide route's ride takes a quicker way to its far end when the server finds one, however far from the saved line; a quicker ride is learned, and the route screen can undo it").translation("forgeward_routes.config.free_cuts").define("free_cuts", true);
        STOP_ANY_HURT = CFG.comment("Stop when hurt by anything, attacks included (routes and auto-ride; by default they ride on through attacks, a thorn bush, a fall or the cold)").translation("forgeward_routes.config.stop_any_hurt").define("stop_when_hurt_by_anything", false);
        CFG.pop();
    }
    public static final ModConfigSpec.IntValue AUTO_MIN_GEAR, AUTO_LANE, AUTO_AHEAD, AUTO_MAX_SWIM, AUTO_MOB_WAIT;
    public static final ModConfigSpec.DoubleValue AUTO_STEER_RATE, AUTO_MAX_DROP;
    public static final ModConfigSpec.BooleanValue AUTO_MOUSE, AUTO_SEA, AUTO_HUD;
    static {
        CFG.push("auto_ride");
        AUTO_MIN_GEAR = CFG.comment("Lowest Icy's gear auto-ride starts in (1 walk, 2 trot, 3 canter, 4 gallop)").translation("forgeward_routes.config.auto_min_gear").defineInRange("min_gear", 2, 1, 4);
        AUTO_LANE = CFG.comment("How far either side of your heading it looks for a way round, in blocks").translation("forgeward_routes.config.auto_lane").defineInRange("lane_half", 4, 2, 8);
        AUTO_AHEAD = CFG.comment("How far ahead it plans its footing, in blocks").translation("forgeward_routes.config.auto_ahead").defineInRange("plan_ahead", 20, 12, 28);
        AUTO_STEER_RATE = CFG.comment("How fast A/D turn the heading, degrees per tick").translation("forgeward_routes.config.auto_steer_rate").defineInRange("steer_rate", 4.0, 1.0, 15.0);
        AUTO_MOUSE = CFG.comment("The mouse turns the heading (where it turns you; Shoulder Surfing's decoupled camera and Icy's free look only look around)").translation("forgeward_routes.config.auto_mouse").define("mouse_steers", true);
        AUTO_MAX_SWIM = CFG.comment("Widest water it swims across, in blocks; wider, or a far shore not loaded, and it stops at the edge").translation("forgeward_routes.config.auto_max_swim").defineInRange("max_swim", 48, 4, 128);
        AUTO_MAX_DROP = CFG.comment("Deepest drop it steps off, in blocks (never more than the horse's own safe fall); deeper is a cliff it halts at").translation("forgeward_routes.config.auto_max_drop").defineInRange("max_drop", 5.0, 1.0, 6.0);
        AUTO_SEA = CFG.comment("Swim out to sea (ocean biomes) too").translation("forgeward_routes.config.auto_sea").define("swim_sea", false);
        AUTO_MOB_WAIT = CFG.comment("Ticks it waits for an animal or player standing in the only way through before stopping").translation("forgeward_routes.config.auto_mob_wait").defineInRange("mob_wait_ticks", 40, 0, 400);
        AUTO_HUD = CFG.comment("Show the Auto-ride tag on the HUD").translation("forgeward_routes.config.auto_hud").define("hud_tag", true);
        CFG.pop();
    }
    private static final ModConfigSpec SPEC = CFG.build();

    public static final boolean ICY = ModList.get().isLoaded("icys_better_horses");
    public static final boolean SS = ModList.get().isLoaded("shouldersurfing");
    /** Test hooks answer only under this flag. */
    public static final boolean TEST = false;

    private static boolean reported, asked;

    public RoutesClient(IEventBus modBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.CLIENT, SPEC);
        container.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
        modBus.addListener(RegisterKeyMappingsEvent.class, e -> {
            e.register(RECORD);
            e.register(LIST);
            e.register(HOME);
            e.register(FULL);
            e.register(AUTO);
            for (int i = 0; i < RouteKeys.SLOTS; i++) e.register(RouteKeys.key(i));
        });
        modBus.addListener(RegisterGuiLayersEvent.class, AutoRideHud::register);
        NeoForge.EVENT_BUS.addListener(ClientTickEvent.Pre.class, e -> { Minecraft mc = Minecraft.getInstance(); Replay.pre(mc); AutoRide.pre(mc); RideTo.tick(); FreeCut.tick(); HitchArrive.tick(); });
        NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, e -> post());
        // Only one of the two is ever active (each start ends the other), so the order here doesn't matter.
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, MovementInputUpdateEvent.class, e -> { Replay.input(e.getInput()); AutoRide.input(e.getInput()); });
        NeoForge.EVENT_BUS.addListener(ClientPlayerNetworkEvent.LoggingOut.class, e -> { Replay.end("left", false); AutoRide.end("left", true); Recorder.reset(); ClientRoutes.clear(); asked = false; });
    }

    private static boolean copyChecked;

    private static void post() {
        Minecraft mc = Minecraft.getInstance();
        // 1.3.0: once in a world, the planner thread's block copy read against the live level round the player (SnapshotProbe.check).
        if (!copyChecked && mc.level != null && mc.player != null && mc.player.tickCount > 40) {
            copyChecked = true;
            Routes.LOG.info("[forgeward_routes] block copy check (the planner thread's view against the live level): {}", ClientProbe.copyCheck(mc.level, mc.player.blockPosition()));
        }
        if (!reported) {
            reported = true;
            String check = Follower.selfCheck(), homeCheck = HomePlan.selfCheck(), footCheck = Footing.selfCheck();
            Routes.LOG.info("[forgeward_routes] {} ready: keys {} ({}), {} ({}), {} ({}), full speed {} ({}), {} route keys unbound by default; Icy gait API {}, Shoulder Surfing {}, geometry check {}, home check {}, footing check {}, corridors Trail (locked) {} / Wide (learns) {}, pre-generated radius {}, water exits within {} of the surface, a swim keeps {} clear of a bank it can't climb (margin {}), jump carry check {}, never ends swimming {}, plans out from under a branch where it stands {} ({} round, trunks stay walls {}), stuck marks leave the horse's own columns open {}, a late face eased off for {}, a swim looks {} ahead, block changes seen at the next plan {}, the full jump charge held {} ({} key ticks, scale {}), a learning route strays {} past its width ({}, config stray_past_width {}), plans on the planner thread {}, off until pressed",
                    Routes.VERSION, RECORD.saveString(), RECORD.getKeyModifier(), LIST.saveString(), LIST.getKeyModifier(), HOME.saveString(), HOME.getKeyModifier(), FULL.saveString(), FULL.getKeyModifier(), RouteKeys.SLOTS,
                    ICY ? "linked" : "absent", SS ? "linked" : "absent", check == null ? "ok" : "FAILED: " + check, homeCheck == null ? "ok" : "FAILED: " + homeCheck,
                    footCheck == null ? "ok" : "FAILED: " + footCheck, Replay.halfFor(false), Replay.halfFor(true), PREGEN_RADIUS.get(), Footing.EXIT_RISE, Footing.SWIM_MARGIN, Footing.testOldSwimMargin ? "off" : "on", Footing.testOldJumpCarry ? "off" : "on", Replay.testOldSwimEnd ? "off" : "on", Footing.testOldStartCell ? "off" : "on", Footing.START_ESCAPE, Footing.testOldTrunkRoom ? "off" : "on", Footing.testOldMarkUnder ? "off" : "on", Replay.testOldLateJump ? "off" : "on", Footing.testOldSwimReach ? "24 (old rule)" : String.valueOf((int) Footing.SWIM_AHEAD), Footing.testOldCache ? "off" : "on", Replay.testOldEarlyRelease ? "off" : "on", Replay.CHARGE_KEY_TICKS, Footing.chargeScale(Replay.CHARGE_KEY_TICKS), Footing.STRAY, Footing.testOldStray ? "off" : "on", STRAY_PAST_WIDTH.get() ? "on" : "off", Replay.testOldSyncPlan ? "off" : "on");
            String autoCheck = AutoRide.selfCheck();
            Routes.LOG.info("[forgeward_routes] {} auto-ride ready: key {} ({}), others on that key {}; planner Footing v2 shared with routes (1 planner), lane check {} (lane cases and taking the side asked for); config min gear {}, lane {} either side, plans {} ahead, steer {} deg/tick, mouse steers {}, max swim {}, max drop {}, sea {}, mob wait {} ticks, attacks ridden through, hostile berth {}, mobs ridden through only on Icy's ready charge (players always gone round), stop when hurt by anything {}, HUD tag {} (layer {}); plan API HorsePlan v{}, {} listeners; off until pressed",
                    Routes.VERSION, AUTO.saveString(), AUTO.getKeyModifier(), othersOn(mc, AUTO), autoCheck == null ? "ok" : "FAILED: " + autoCheck, AUTO_MIN_GEAR.get(), AUTO_LANE.get(), AUTO_AHEAD.get(), AUTO_STEER_RATE.get(), AUTO_MOUSE.get(),
                    AUTO_MAX_SWIM.get(), AUTO_MAX_DROP.get(), AUTO_SEA.get(), AUTO_MOB_WAIT.get(), HOSTILE_BERTH.get(), STOP_ANY_HURT.get(), AUTO_HUD.get(), AutoRideHud.LAYER, HorsePlan.API_VERSION, HorsePlan.listenerCount());
        }
        if (mc.player == null) return;
        if (!asked && serverSaves(mc)) {
            asked = true;
            PacketDistributor.sendToServer(new Net.Op("list", "", ""));
        }
        while (RECORD.consumeClick()) Recorder.pressed(mc);
        while (LIST.consumeClick()) mc.setScreen(new RouteScreen());
        while (HOME.consumeClick()) HomeKey.pressed(mc);
        while (FULL.consumeClick()) Replay.toggleFullSpeed();
        while (AUTO.consumeClick()) AutoRide.pressed(mc);
        RouteKeys.tick(mc);
        Recorder.tick(mc);
    }

    /** Other in-game mappings on this key and modifier, by name, or "none". */
    public static String othersOn(Minecraft mc, KeyMapping k) {
        StringBuilder b = new StringBuilder();
        for (KeyMapping o : mc.options.keyMappings)
            if (o != k && !o.isUnbound() && o.getKeyModifier() == k.getKeyModifier() && o.getKey().equals(k.getKey())) b.append(b.length() == 0 ? "" : ", ").append(o.getName());
        return b.length() == 0 ? "none" : b.toString();
    }

    public static boolean serverSaves(Minecraft mc) {
        ClientPacketListener c = mc.getConnection();
        return c != null && c.hasChannel(Net.Save.TYPE);
    }

    static void say(Component c) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.displayClientMessage(c, true);
    }

    static void onSaved(Net.Saved m) {
        if (m.ok() && "saved".equals(m.key())) Recorder.savedOk();
        if (m.ok() && ("improved".equals(m.key()) || "improved_quicker".equals(m.key()))) {
            String[] a = m.arg().split("\\|", 3);
            if (a.length == 3) {
                say(Component.translatable(Routes.MOD_ID + ".save." + m.key(), a[0], a[1]).append(" ").append(Component.translatable(Routes.MOD_ID + ".save.improved_undo")
                        .withStyle(st -> st.withUnderlined(true).withClickEvent(new net.minecraft.network.chat.ClickEvent(net.minecraft.network.chat.ClickEvent.Action.RUN_COMMAND, "/forgeward_routes undo " + a[2])))));
                return;
            }
        }
        if (m.ok() && "undone".equals(m.key()) && m.arg().contains("|")) {    // 1.4.11: how many more steps back are kept
            String[] a = m.arg().split("\\|", 2);
            say(Component.translatable(Routes.MOD_ID + ".save.undone_left", a[0], a[1]));
            return;
        }
        say(Component.translatable(Routes.MOD_ID + ".save." + m.key(), m.arg()));
    }
}
