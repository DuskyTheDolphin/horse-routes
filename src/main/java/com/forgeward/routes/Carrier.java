package com.forgeward.routes;

import com.simibubi.create.AllBlocks;
import com.simibubi.create.AllDataComponents;
import com.simibubi.create.content.equipment.clipboard.ClipboardEntry;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;

/**
 * No new item or registry, so clients without the mod still join and see an ordinary clipboard. Create's item_copying recipe
 * uses copyWithCount, so a copy keeps the tag and carries the whole route.
 */
public final class Carrier {
    private Carrier() {}

    public static final String TAG = "fw_route";

    /** A clipboard nobody has written on: not a route, not a build list or plan, no pages. */
    public static boolean blank(ItemStack s) {
        if (s.isEmpty() || !s.is(AllBlocks.CLIPBOARD.asItem())) return false;
        CustomData d = s.get(DataComponents.CUSTOM_DATA);
        if (d != null && (d.contains(TAG) || d.contains("fw_buildlist"))) return false;
        if (!s.has(AllDataComponents.CLIPBOARD_CONTENT)) return true;
        for (var page : ClipboardEntry.readAll(s)) if (!page.isEmpty()) return false;
        return true;
    }

    /** {name, by, dim, data} or null. */
    public static CompoundTag read(ItemStack s) {
        if (s.isEmpty() || !s.is(AllBlocks.CLIPBOARD.asItem())) return null;
        CustomData d = s.get(DataComponents.CUSTOM_DATA);
        if (d == null || !d.contains(TAG)) return null;
        CompoundTag t = d.copyTag().getCompound(TAG);
        return t.contains("data") ? t : null;
    }
}
