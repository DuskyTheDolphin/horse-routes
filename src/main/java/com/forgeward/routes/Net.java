package com.forgeward.routes;

import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * All optional: a client without this mod still joins and is never sent anything, because the server only answers a client that asked
 * (every send is still hasChannel-guarded: memory optional-payload-still-needs-haschannel).
 */
public final class Net {
    private Net() {}

    private static ResourceLocation id(String p) { return ResourceLocation.fromNamespaceAndPath(Routes.MOD_ID, p); }

    public static final String TRAIL = "trail", WIDE = "wide";
    /**
     * 1.4.9: what a saved route does when it arrives. POST is today's: a free hitching post near the end, else stay mounted.
     * Saved in the route's meta as "arrival"; absent = POST. The route screen's button cycles them in this order.
     */
    public static final String ARRIVE_POST = "post", ARRIVE_MOUNTED = "mounted", ARRIVE_OFF = "off", ARRIVE_STAY = "off_stay", ARRIVE_BACK = "back";
    public static final java.util.List<String> ARRIVALS = java.util.List.of(ARRIVE_POST, ARRIVE_MOUNTED, ARRIVE_OFF, ARRIVE_STAY, ARRIVE_BACK);
    /** An older server refuses it as "no time". */
    public static final int DETOUR = -1;

    /** C2S: a finished recording, its corridor mode and how many ticks the ride took. */
    public record Save(String name, byte[] data, String mode, int ticks) implements CustomPacketPayload {
        public static final Type<Save> TYPE = new Type<>(Net.id("save"));
        public static final StreamCodec<ByteBuf, Save> CODEC = StreamCodec.composite(
                ByteBufCodecs.stringUtf8(Routes.MAX_NAME * 4), Save::name,
                ByteBufCodecs.byteArray(Route.MAX_BYTES), Save::data,
                ByteBufCodecs.stringUtf8(8), Save::mode,
                ByteBufCodecs.VAR_INT, Save::ticks,
                Save::new);
        @Override public Type<Save> type() { return TYPE; }
    }

    /** C2S: a Wide route rode clean and quicker: this is the line the horse actually took, in the route's own forward direction. */
    public record Learn(String id, byte[] data, int ticks, boolean reverse) implements CustomPacketPayload {
        public static final Type<Learn> TYPE = new Type<>(Net.id("learn"));
        public static final StreamCodec<ByteBuf, Learn> CODEC = StreamCodec.composite(
                ByteBufCodecs.stringUtf8(32), Learn::id,
                ByteBufCodecs.byteArray(Route.MAX_BYTES), Learn::data,
                ByteBufCodecs.VAR_INT, Learn::ticks,
                ByteBufCodecs.BOOL, Learn::reverse,
                Learn::new);
        @Override public Type<Learn> type() { return TYPE; }
    }

    /** C2S: list (all my routes and my Home), rename (id, name), delete (id), share (id: write it on an empty clipboard), add (arg = inventory slot of a route clipboard, or "pack:<key>" for one in a pack pocket), sethome (where I am),
     *  mode (id, arg trail|wide), reset (id: back to my recording). */
    public record Op(String op, String id, String arg) implements CustomPacketPayload {
        public static final Type<Op> TYPE = new Type<>(Net.id("op"));
        public static final StreamCodec<ByteBuf, Op> CODEC = StreamCodec.composite(
                ByteBufCodecs.stringUtf8(16), Op::op,
                ByteBufCodecs.stringUtf8(32), Op::id,
                ByteBufCodecs.stringUtf8(Routes.MAX_NAME * 4), Op::arg,
                Op::new);
        @Override public Type<Op> type() { return TYPE; }
    }

    /**
     * S2C: one of my routes, new or changed. first = this starts a full list, so forget what you had. An empty id with first = I have none.
     * data = the line to ride (a Wide route's learned one); orig = the recording, empty when it's the same; mode trail|wide; the recording's
     * ticks and the best ride each way (0 = none yet).
     */
    public record Entry(boolean first, String id, String name, String by, String dim, byte[] data, byte[] orig, String mode, int recTicks, int bestF, int bestR)
            implements CustomPacketPayload {
        public Entry(boolean first, String id, String name, String by, String dim, byte[] data) { this(first, id, name, by, dim, data, new byte[0], TRAIL, 0, 0, 0); }
        public static final Type<Entry> TYPE = new Type<>(Net.id("entry"));
        private static final StreamCodec<ByteBuf, String> S32 = ByteBufCodecs.stringUtf8(32), SN = ByteBufCodecs.stringUtf8(Routes.MAX_NAME * 4),
                S64 = ByteBufCodecs.stringUtf8(64), S256 = ByteBufCodecs.stringUtf8(256), S8 = ByteBufCodecs.stringUtf8(8);
        private static final StreamCodec<ByteBuf, byte[]> B = ByteBufCodecs.byteArray(Route.MAX_BYTES);
        public static final StreamCodec<ByteBuf, Entry> CODEC = StreamCodec.of((buf, e) -> {
            ByteBufCodecs.BOOL.encode(buf, e.first); S32.encode(buf, e.id); SN.encode(buf, e.name); S64.encode(buf, e.by); S256.encode(buf, e.dim);
            B.encode(buf, e.data); B.encode(buf, e.orig); S8.encode(buf, e.mode);
            ByteBufCodecs.VAR_INT.encode(buf, e.recTicks); ByteBufCodecs.VAR_INT.encode(buf, e.bestF); ByteBufCodecs.VAR_INT.encode(buf, e.bestR);
        }, buf -> new Entry(ByteBufCodecs.BOOL.decode(buf), S32.decode(buf), SN.decode(buf), S64.decode(buf), S256.decode(buf),
                B.decode(buf), B.decode(buf), S8.decode(buf), ByteBufCodecs.VAR_INT.decode(buf), ByteBufCodecs.VAR_INT.decode(buf), ByteBufCodecs.VAR_INT.decode(buf)));
        @Override public Type<Entry> type() { return TYPE; }
    }

    /** S2C: one route's meta (stretches, stops, colour, hide, marks; never its history), as Edit.Meta's tag. */
    public record RouteMeta(String id, net.minecraft.nbt.CompoundTag meta) implements CustomPacketPayload {
        public static final Type<RouteMeta> TYPE = new Type<>(Net.id("route_meta"));
        public static final StreamCodec<ByteBuf, RouteMeta> CODEC = StreamCodec.composite(ByteBufCodecs.stringUtf8(32), RouteMeta::id, ByteBufCodecs.COMPOUND_TAG, RouteMeta::meta, RouteMeta::new);
        @Override public Type<RouteMeta> type() { return TYPE; }
    }

    /** S2C: every no-go area of mine ("areas": a list of Edit.Area tags), the whole set each time. */
    public record NoGo(net.minecraft.nbt.CompoundTag areas) implements CustomPacketPayload {
        public static final Type<NoGo> TYPE = new Type<>(Net.id("nogo"));
        public static final StreamCodec<ByteBuf, NoGo> CODEC = StreamCodec.composite(ByteBufCodecs.COMPOUND_TAG, NoGo::areas, NoGo::new);
        @Override public Type<NoGo> type() { return TYPE; }
    }

    /**
     * S2C: the route clipboards in my pack's pockets I haven't got yet ("rows": key "pack:<hash>", name, by), the whole set each
     * time.
     */
    public record PackClips(net.minecraft.nbt.CompoundTag rows) implements CustomPacketPayload {
        public static final Type<PackClips> TYPE = new Type<>(Net.id("pack_clips"));
        public static final StreamCodec<ByteBuf, PackClips> CODEC = StreamCodec.composite(ByteBufCodecs.COMPOUND_TAG, PackClips::rows, PackClips::new);
        @Override public Type<PackClips> type() { return TYPE; }
    }

    /** S2C: one of my routes is gone. */
    public record Gone(String id) implements CustomPacketPayload {
        public static final Type<Gone> TYPE = new Type<>(Net.id("gone"));
        public static final StreamCodec<ByteBuf, Gone> CODEC = StreamCodec.composite(ByteBufCodecs.stringUtf8(32), Gone::id, Gone::new);
        @Override public Type<Gone> type() { return TYPE; }
    }

    /** S2C: where my Home is. set = false: I have none. */
    public record HomeAt(boolean set, double x, double y, double z, String dim) implements CustomPacketPayload {
        public static final Type<HomeAt> TYPE = new Type<>(Net.id("home_at"));
        public static final StreamCodec<ByteBuf, HomeAt> CODEC = StreamCodec.composite(
                ByteBufCodecs.BOOL, HomeAt::set, ByteBufCodecs.DOUBLE, HomeAt::x, ByteBufCodecs.DOUBLE, HomeAt::y, ByteBufCodecs.DOUBLE, HomeAt::z,
                ByteBufCodecs.stringUtf8(256), HomeAt::dim, HomeAt::new);
        @Override public Type<HomeAt> type() { return TYPE; }
    }

    /** C2S (1.3.0 2E): ride to a place over open land. home = the server's own Home for me (my respawn point, else the world spawn). */
    /** 1.3.2 PS: avoid = circles {x, z, r, ...} a re-ask after a stuck spot keeps out of (that request only; never saved). */
    public record RideTo(int id, String label, double x, double y, double z, boolean home, double[] avoid) implements CustomPacketPayload {
        public RideTo(int id, String label, double x, double y, double z, boolean home) { this(id, label, x, y, z, home, new double[0]); }
        public static final Type<RideTo> TYPE = new Type<>(Net.id("ride_to"));
        public static final StreamCodec<ByteBuf, RideTo> CODEC = StreamCodec.of((buf, m) -> {
            ByteBufCodecs.VAR_INT.encode(buf, m.id()); ByteBufCodecs.stringUtf8(Routes.MAX_NAME * 4).encode(buf, m.label());
            buf.writeDouble(m.x()); buf.writeDouble(m.y()); buf.writeDouble(m.z()); buf.writeBoolean(m.home());
            int n = Math.min(m.avoid().length / 3, 16);
            ByteBufCodecs.VAR_INT.encode(buf, n);
            for (int i = 0; i < n * 3; i++) buf.writeDouble(m.avoid()[i]);
        }, buf -> {
            int id = ByteBufCodecs.VAR_INT.decode(buf); String label = ByteBufCodecs.stringUtf8(Routes.MAX_NAME * 4).decode(buf);
            double x = buf.readDouble(), y = buf.readDouble(), z = buf.readDouble(); boolean home = buf.readBoolean();
            int n = Math.min(ByteBufCodecs.VAR_INT.decode(buf), 16);
            double[] a = new double[n * 3];
            for (int i = 0; i < n * 3; i++) a[i] = buf.readDouble();
            return new RideTo(id, label, x, y, z, home, a);
        });
        @Override public Type<RideTo> type() { return TYPE; }
    }

    /**
     * C2S: is there a quicker way to this saved Wide route's far end than its line? toStart = riding it to its start. id = this
     * ask's own id; the answer is a RoughLine with that id (ok = a cut worth riding).
     */
    public record CutAsk(int id, String routeId, boolean toStart) implements CustomPacketPayload {
        public static final Type<CutAsk> TYPE = new Type<>(Net.id("cut_ask"));
        public static final StreamCodec<ByteBuf, CutAsk> CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, CutAsk::id, ByteBufCodecs.stringUtf8(64), CutAsk::routeId, ByteBufCodecs.BOOL, CutAsk::toStart, CutAsk::new);
        @Override public Type<CutAsk> type() { return TYPE; }
    }

    /**
     * S2C (1.3.0 2E): the rough way there (a route's encoding), or why not. nearest = the target couldn't be reached; this ends
     * at the nearest point. id = the request's own id.
     */
    public record RoughLine(int id, boolean ok, String label, String why, byte[] data, boolean nearest) implements CustomPacketPayload {
        public static final Type<RoughLine> TYPE = new Type<>(Net.id("rough_line"));
        public static final StreamCodec<ByteBuf, RoughLine> CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, RoughLine::id, ByteBufCodecs.BOOL, RoughLine::ok, ByteBufCodecs.stringUtf8(Routes.MAX_NAME * 4), RoughLine::label, ByteBufCodecs.stringUtf8(64), RoughLine::why,
                ByteBufCodecs.byteArray(Route.MAX_BYTES), RoughLine::data, ByteBufCodecs.BOOL, RoughLine::nearest, RoughLine::new);
        @Override public Type<RoughLine> type() { return TYPE; }
    }

    /** C2S: a ride arrived at (x, y, z); which hitching posts near it are free? id = this ask's own id. */
    public record HitchAsk(int id, double x, double y, double z) implements CustomPacketPayload {
        public static final Type<HitchAsk> TYPE = new Type<>(Net.id("hitch_ask"));
        public static final StreamCodec<ByteBuf, HitchAsk> CODEC = StreamCodec.of((buf, m) -> {
            ByteBufCodecs.VAR_INT.encode(buf, m.id()); buf.writeDouble(m.x()); buf.writeDouble(m.y()); buf.writeDouble(m.z());
        }, buf -> new HitchAsk(ByteBufCodecs.VAR_INT.decode(buf), buf.readDouble(), buf.readDouble(), buf.readDouble()));
        @Override public Type<HitchAsk> type() { return TYPE; }
    }

    /**
     * S2C: the free posts, nearest first: post x, y, z and stand point x, y, z each (HitchHook.free). At most MAX posts, each
     * with at most MAX_STANDS, and one no-room entry.
     */
    public record HitchSpots(int id, double[] spots) implements CustomPacketPayload {
        public static final int MAX = 8, MAX_STANDS = 2, MAX_ROWS = MAX * MAX_STANDS + 1;
        public static final Type<HitchSpots> TYPE = new Type<>(Net.id("hitch_spots"));
        public static final StreamCodec<ByteBuf, HitchSpots> CODEC = StreamCodec.of((buf, m) -> {
            ByteBufCodecs.VAR_INT.encode(buf, m.id());
            int n = Math.min(m.spots().length / 6, MAX_ROWS);
            ByteBufCodecs.VAR_INT.encode(buf, n);
            for (int i = 0; i < n * 6; i++) buf.writeDouble(m.spots()[i]);
        }, buf -> {
            int id = ByteBufCodecs.VAR_INT.decode(buf);
            int n = Math.min(ByteBufCodecs.VAR_INT.decode(buf), MAX_ROWS);
            double[] s = new double[n * 6];
            for (int i = 0; i < n * 6; i++) s[i] = buf.readDouble();
            return new HitchSpots(id, s);
        });
        @Override public Type<HitchSpots> type() { return TYPE; }
    }

    /**
     * C2S: the horse stands by the post: tie it there (post = its main block; x, y, z = the stand point). Not there: it couldn't
     * get to it, tie nothing, say only whether the post is still free.
     */
    public record HitchTie(int id, int px, int py, int pz, double x, double y, double z, boolean there) implements CustomPacketPayload {
        public static final Type<HitchTie> TYPE = new Type<>(Net.id("hitch_tie"));
        public static final StreamCodec<ByteBuf, HitchTie> CODEC = StreamCodec.of((buf, m) -> {
            ByteBufCodecs.VAR_INT.encode(buf, m.id()); buf.writeInt(m.px()); buf.writeInt(m.py()); buf.writeInt(m.pz());
            buf.writeDouble(m.x()); buf.writeDouble(m.y()); buf.writeDouble(m.z()); buf.writeBoolean(m.there());
        }, buf -> new HitchTie(ByteBufCodecs.VAR_INT.decode(buf), buf.readInt(), buf.readInt(), buf.readInt(), buf.readDouble(), buf.readDouble(), buf.readDouble(), buf.readBoolean()));
        @Override public Type<HitchTie> type() { return TYPE; }
    }

    /** S2C: how the tie went: "tied", or a word for why not (HitchHook.tie). */
    public record HitchTied(int id, String result) implements CustomPacketPayload {
        public static final Type<HitchTied> TYPE = new Type<>(Net.id("hitch_tied"));
        public static final StreamCodec<ByteBuf, HitchTied> CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, HitchTied::id, ByteBufCodecs.stringUtf8(64), HitchTied::result, HitchTied::new);
        @Override public Type<HitchTied> type() { return TYPE; }
    }

    /** S2C: how an operation went, as a lang key under forgeward_routes.save. and its argument. */
    public record Saved(boolean ok, String key, String arg) implements CustomPacketPayload {
        public static final Type<Saved> TYPE = new Type<>(Net.id("saved"));
        public static final StreamCodec<ByteBuf, Saved> CODEC = StreamCodec.composite(
                ByteBufCodecs.BOOL, Saved::ok,
                ByteBufCodecs.stringUtf8(128), Saved::key,
                ByteBufCodecs.stringUtf8(256), Saved::arg,
                Saved::new);
        @Override public Type<Saved> type() { return TYPE; }
    }
}
