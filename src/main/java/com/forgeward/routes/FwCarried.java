package com.forgeward.routes;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.capabilities.EntityCapability;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** The belt and other vanilla slots are still read the usual way; this is only what they miss. */
final class FwCarried {
    private FwCarried() {}

    static final EntityCapability<IItemHandler, Void> CAP = EntityCapability.createVoid(
            ResourceLocation.fromNamespaceAndPath("forgeward_inventory", "carried"), IItemHandler.class);

    static IItemHandler of(Player p) {
        return p == null || p.level().isClientSide ? null : p.getCapability(CAP);
    }

    /** Copies of what the pockets hold, one per entry (a count may exceed a stack). Read only. */
    static List<ItemStack> stacks(Player p) {
        List<ItemStack> out = new ArrayList<>();
        IItemHandler h = of(p);
        if (h != null) for (int i = 0; i < h.getSlots(); i++) { ItemStack s = h.getStackInSlot(i); if (!s.isEmpty()) out.add(s); }
        return out;
    }

    static int count(Player p, Predicate<ItemStack> m) {
        int n = 0;
        for (ItemStack s : stacks(p)) if (m.test(s)) n += s.getCount();
        return n;
    }

    /** Takes up to n matching items out of the pockets; returns what it took (each stack at most a full stack). */
    static List<ItemStack> take(Player p, Predicate<ItemStack> m, int n) {
        List<ItemStack> out = new ArrayList<>();
        IItemHandler h = of(p);
        if (h == null) return out;
        int left = n;
        for (int i = 0; i < h.getSlots() && left > 0; i++) {
            while (left > 0) {
                ItemStack s = h.getStackInSlot(i);
                if (s.isEmpty() || !m.test(s)) break;
                ItemStack got = h.extractItem(i, left, false);
                if (got.isEmpty()) break;
                out.add(got);
                left -= got.getCount();
            }
        }
        return out;
    }

    static int taken(List<ItemStack> l) { int n = 0; for (ItemStack s : l) n += s.getCount(); return n; }

    /** Returns how many entries fn ran on. */
    static int edit(Player p, Predicate<ItemStack> m, java.util.function.Consumer<ItemStack> fn) {
        IItemHandler h = of(p);
        if (!(h instanceof net.neoforged.neoforge.items.IItemHandlerModifiable w)) return 0;
        int n = 0;
        for (int i = 0; i < w.getSlots(); i++) {
            ItemStack s = w.getStackInSlot(i);
            if (s.isEmpty() || !m.test(s)) continue;
            fn.accept(s);
            w.setStackInSlot(i, s);
            n++;
        }
        return n;
    }
}
