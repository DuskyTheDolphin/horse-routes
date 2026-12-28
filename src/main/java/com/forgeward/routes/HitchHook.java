package com.forgeward.routes;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

/**
 * Without that jar the hook stays null, every ask is answered with no posts, and a ride stops mounted as before. Server side
 * only.
 */
public interface HitchHook {
    /** free()'s answer when the only free posts in range have no room for the horse beside them. Don't write to it. */
    double[] NO_ROOM = {Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN};

    /**
     * The free posts within range (horizontal) of (x, y, z) for the horse p rides, nearest that point first, at most
     * max posts: six numbers a stand point, the post's main block x, y, z and the point by it where the horse stands, x, y, z.
     * A tie rail gives one for each free ring, one after the other (the rider's client takes the one nearest the horse).
     * NO_ROOM (one NaN entry) when the only free posts in range have no room for the horse beside them; the NaN entry first when some of
     * them have none.
     */
    double[] free(ServerPlayer p, double x, double y, double z, double range, int max);

    /**
     * Tie the horse p rides at the post whose main block is post, as p's own click there would (p gets off). click is
     * the stand point free() gave (on a tie rail it picks the ring). Returns "tied", or a word for why not.
     */
    String tie(ServerPlayer p, BlockPos post, double x, double y, double z);

    /** Why this is not a free post for the horse p rides ("taken", "full", "no_post", "not_riding"), or null: it is one. Ties nothing. */
    String held(ServerPlayer p, BlockPos post);

    /** For the self-report: what the hook does, in a few words. */
    String describe();
}
