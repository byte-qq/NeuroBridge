package com.neurobridge.api;

import com.google.gson.JsonObject;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MilkBucketItem;
import net.minecraft.world.item.SolidBucketItem;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Client-thread hand safety classification based on actual Java item types.
 * Separates deliberate fluid-bucket usage from bucket hazards and operation-specific replacements.
 */
public final class HandSafety {
    private static final int HOTBAR_SIZE = 9;
    private static final Pattern ROUTE_SAFE = Pattern.compile("minecraft:(stick|raw_iron|coal|iron_ingot|[a-z]+_pickaxe)");

    private HandSafety() {}

    public enum Kind {
        EMPTY,
        FLUID_BUCKET,
        SOLID_BUCKET,
        MILK_BUCKET,
        OTHER
    }

    public record Entry(Kind kind, String id) {
        static Entry empty() {
            return new Entry(Kind.EMPTY, "minecraft:air");
        }
    }

    public record Decision(boolean allowed, int selectSlot, String reason) {
        static Decision ok() {
            return new Decision(true, -1, null);
        }

        static Decision swap(int slot) {
            return new Decision(true, slot, null);
        }

        static Decision deny(String reason) {
            return new Decision(false, -1, reason);
        }
    }

    public static Kind classifyItem(Item item) {
        if (item == null) return Kind.EMPTY;
        if (item instanceof BucketItem) return Kind.FLUID_BUCKET;
        if (item instanceof SolidBucketItem) return Kind.SOLID_BUCKET;
        if (item instanceof MilkBucketItem) return Kind.MILK_BUCKET;
        return Kind.OTHER;
    }

    public static Kind classify(ItemStack stack) {
        return stack == null || stack.isEmpty() ? Kind.EMPTY : classifyItem(stack.getItem());
    }

    /** True for fluid BucketItem only (used for deliberate bucket interaction paths). */
    public static boolean isFluidBucket(ItemStack stack) {
        return classify(stack) == Kind.FLUID_BUCKET;
    }

    public static boolean isHazard(Kind kind) {
        return kind == Kind.FLUID_BUCKET || kind == Kind.SOLID_BUCKET || kind == Kind.MILK_BUCKET;
    }

    /** True for BucketItem, SolidBucketItem (powder snow) and MilkBucketItem. */
    public static boolean isHazardBucket(ItemStack stack) {
        return isHazard(classify(stack));
    }

    public static boolean isSafeRouteReplacement(Entry entry) {
        return entry != null && entry.kind() == Kind.OTHER && entry.id() != null
                && ROUTE_SAFE.matcher(entry.id()).matches();
    }

    public static boolean isSafeContainerReplacement(Entry entry) {
        if (entry == null) return false;
        return entry.kind() == Kind.EMPTY || isSafeRouteReplacement(entry);
    }

    public static int findRouteReplacement(List<Entry> hotbar) {
        int limit = Math.min(HOTBAR_SIZE, hotbar.size());
        for (int i = 0; i < limit; i++) {
            if (isSafeRouteReplacement(hotbar.get(i))) return i;
        }
        return -1;
    }

    public static int findContainerReplacement(List<Entry> hotbar) {
        int limit = Math.min(HOTBAR_SIZE, hotbar.size());
        for (int i = 0; i < limit; i++) {
            if (isSafeContainerReplacement(hotbar.get(i))) return i;
        }
        return -1;
    }

    public static Decision decideRoute(Entry main, Entry offhand, List<Entry> hotbar) {
        if (isHazard(offhand.kind())) return Decision.deny("unsafe_offhand");
        if (!isHazard(main.kind())) return Decision.ok();
        int slot = findRouteReplacement(hotbar);
        return slot >= 0 ? Decision.swap(slot) : Decision.deny("unsafe_hand");
    }

    public static Decision decideContainer(Entry main, Entry offhand, List<Entry> hotbar, boolean checkOffhand) {
        if (checkOffhand && isHazard(offhand.kind())) return Decision.deny("unsafe_hand");
        if (!isHazard(main.kind())) return Decision.ok();
        if (isHazard(offhand.kind())) return Decision.deny("unsafe_hand");
        int slot = findContainerReplacement(hotbar);
        return slot >= 0 ? Decision.swap(slot) : Decision.deny("unsafe_hand");
    }

    /** Parses the optional 4th boolean flag on mc.player.interactBlock(x, y, z, denyBucket). */
    public static Boolean parseDenyBucket(Object[] args) {
        if (args.length <= 3) return Boolean.FALSE;
        if (args.length > 4 || !(args[3] instanceof Boolean deny)) return null;
        return deny;
    }

    /** Returns "unsafe_hand" when a station interaction is attempted while holding a bucket hazard. */
    public static String checkStationHand(Kind kind, boolean denyBucket) {
        return denyBucket && isHazard(kind) ? "unsafe_hand" : null;
    }

    /** Client-thread only. Enforces route hand rules, selects a whitelisted slot if needed, and revalidates. */
    public static String prepareForRoute(LocalPlayer player) {
        Decision decision = decideRoute(entry(player.getMainHandItem()), entry(player.getOffhandItem()), hotbar(player));
        if (!decision.allowed()) return decision.reason();
        if (decision.selectSlot() >= 0) {
            player.getInventory().selected = decision.selectSlot();
            if (isHazardBucket(player.getOffhandItem())) return "unsafe_offhand";
            if (isHazardBucket(player.getMainHandItem())) return "unsafe_hand";
        }
        return null;
    }

    /** Client-thread only. Enforces container hand rules, selects an empty/safe slot if needed, and revalidates. */
    public static boolean prepareForContainer(LocalPlayer player, boolean checkOffhand) {
        Decision decision = decideContainer(
                entry(player.getMainHandItem()), entry(player.getOffhandItem()), hotbar(player), checkOffhand);
        if (!decision.allowed()) return false;
        if (decision.selectSlot() >= 0) {
            player.getInventory().selected = decision.selectSlot();
            if (isHazardBucket(player.getOffhandItem()) || isHazardBucket(player.getMainHandItem())) return false;
        }
        return true;
    }

    /** Client-thread only. Adds a compact read-only safety signal to existing JS responses. */
    public static void addSignal(JsonObject target, LocalPlayer player, boolean includeRouteSlot) {
        JsonObject hand = new JsonObject();
        boolean mainUnsafe = isHazardBucket(player.getMainHandItem());
        boolean offUnsafe = isHazardBucket(player.getOffhandItem());
        hand.addProperty("mainUnsafe", mainUnsafe);
        hand.addProperty("offUnsafe", offUnsafe);
        if (includeRouteSlot) {
            hand.addProperty("routeSlot", mainUnsafe && !offUnsafe ? findRouteReplacement(hotbar(player)) : -1);
        }
        target.add("hand", hand);
    }

    private static Entry entry(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return Entry.empty();
        var key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return new Entry(classifyItem(stack.getItem()), key == null ? "" : key.toString());
    }

    private static List<Entry> hotbar(LocalPlayer player) {
        Inventory inv = player.getInventory();
        List<Entry> entries = new ArrayList<>(HOTBAR_SIZE);
        for (int i = 0; i < HOTBAR_SIZE; i++) {
            entries.add(entry(inv.getItem(i)));
        }
        return entries;
    }
}
