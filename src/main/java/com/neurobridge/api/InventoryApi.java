package com.neurobridge.api;

import com.neurobridge.script.ScriptEngine;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.NativeArray;
import dev.latvian.mods.rhino.Scriptable;
import dev.latvian.mods.rhino.ScriptableObject;
import dev.latvian.mods.rhino.Undefined;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.StackedContents;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.RecipeBookMenu;
import net.minecraft.world.inventory.ResultSlot;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.ShapelessRecipe;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.GameRules;
import net.minecraft.network.protocol.game.ServerboundPlaceRecipePacket;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Unified inventory, container, slot clicking, transfer, and crafting JS API ("mc.inv").
 *
 * <p>Two distinct slot index spaces exist in {@code mc.inv}:
 * <ul>
 *   <li><b>Player Inventory indices (0..40)</b>: {@code 0..8} hotbar, {@code 9..35} main inventory,
 *       {@code 36..39} armor, {@code 40} offhand. Used by {@link #getItemInSlot}, {@link #getAllItems},
 *       {@link #findSlotIndex}, {@link #findSlotsIndices}, {@link #refillSlot}, {@link #equipOffhand},
 *       {@link #creativeGive}, {@link #creativeClear}, and {@link #toMenuSlot}.</li>
 *   <li><b>Active AbstractContainerMenu indices (0..N)</b>: depend on the currently open container
 *       ({@link #getMenuSize} returns total slots; {@link #getContainerSize} returns only external container slots).
 *       Used by {@link #getContainerItem}, {@link #getContainerAllItems}, {@link #toInventorySlot}, and
 *       menu actions ({@link #clickMenuSlot}, {@link #moveMenuSlot}, {@link #swapSlots}, {@link #quickMove},
 *       {@link #dropSlot}, and legacy aliases {@link #clickSlot}, {@link #moveSlot}, {@link #moveItem}).</li>
 * </ul>
 *
 * <p><b>Ambiguity safety policy:</b> bare numeric slot arguments are rejected in all menu click/move/swap
 * methods because {@code 0..40} overlaps with external container slots and with crafting/armor slots in
 * {@code InventoryMenu}. Pass a slot object returned by {@link #findSlot}/{@link #getContainerItem}, or
 * an explicit {@code {menu: index}} (e.g. {@code {menu: mc.inv.toMenuSlot(invSlot)}}).
 */
@SuppressWarnings("unused")
public final class InventoryApi {
    private static final Minecraft MC = Minecraft.getInstance();

    public static final List<String> FUNCTIONS = Arrays.asList(
            // Screen open/close
            "open", "close", "isOpen",
            "creativeGive", "creativeClear",
            // Hotbar & tools
            "selectHotbar", "getSelectedSlot", "selectBestTool", "refillSlot", "equipOffhand",
            // Player inventory queries (Inventory indices 0..40)
            "getItemInSlot", "getItemInHand", "getItemOffhand", "getAllItems",
            "hasItem", "countItem", "findSlot", "findSlots", "findSlotIndex", "findSlotsIndices", "findBestFood",
            "toMenuSlot", "toInventorySlot",
            // Active container menu (AbstractContainerMenu indices 0..N)
            "getContainerType", "getContainerSize", "getMenuSize", "getContainerItem", "getContainerAllItems",
            "clickMenuSlot", "clickSlot", "clickSlotRight", "quickMove", "quickMoveItem",
            "moveMenuSlot", "moveItem", "moveSlot", "swapSlots", "dropSlot", "dropCarried",
            "depositItem", "withdrawItem", "takeContainerItem", "storeAllExcept", "furnaceLoad", "furnaceTake", "furnaceStatus",
            // Crafting in 2x2 inventory or 3x3 crafting table
            "craft", "craftGrid", "craftRecipe"
    );

    private InventoryApi() {}

    static Scriptable serializeStack(Context cx, Scriptable scope, int slot, ItemStack st) {
        if (st == null || st.isEmpty()) return null;
        Scriptable obj = cx.newObject(scope);
        var key = BuiltInRegistries.ITEM.getKey(st.getItem());
        obj.put(cx, "slot", obj, slot);
        obj.put(cx, "id", obj, key != null ? key.toString() : "minecraft:air");
        obj.put(cx, "name", obj, st.getHoverName().getString());
        obj.put(cx, "count", obj, st.getCount());
        obj.put(cx, "maxStack", obj, st.getMaxStackSize());
        if (st.isDamageableItem()) {
            int damage = st.getDamageValue();
            int maxDamage = st.getMaxDamage();
            obj.put(cx, "damage", obj, damage);
            obj.put(cx, "maxDamage", obj, maxDamage);
            obj.put(cx, "durabilityLeft", obj, maxDamage - damage);
        }
        return obj;
    }

    private static String normalizeItemId(String id) {
        return id.contains(":") ? id : ("minecraft:" + id);
    }

    /**
     * Flexible matcher:
     * - "mod:item" -> exact ID match
     * - "item" -> exact "minecraft:item" OR path-only match (e.g. "sunrise_sword" matches "dungeons_and_combat:sunrise_sword")
     * - "*suffix" / "prefix*" / "*part*" -> wildcard match on full id or path
     */
    public static boolean matchesItem(ItemStack st, String rawQuery) {
        if (st == null || st.isEmpty() || rawQuery == null) return false;
        String q = rawQuery.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return false;
        ResourceLocation key = BuiltInRegistries.ITEM.getKey(st.getItem());
        if (key == null) return false;
        String full = key.toString().toLowerCase(Locale.ROOT);
        String path = key.getPath().toLowerCase(Locale.ROOT);
        if (q.contains("*")) {
            boolean startWild = q.startsWith("*");
            boolean endWild = q.endsWith("*");
            String core = q.replace("*", "");
            if (startWild && endWild) return full.contains(core);
            if (startWild) return full.endsWith(core) || path.endsWith(core);
            if (endWild) return full.startsWith(core) || path.startsWith(core);
        }
        if (q.contains(":")) {
            return full.equals(q);
        }
        return path.equals(q);
    }

    /**
     * Maps 0-based Inventory slot (0..8 hotbar, 9..35 main, 36..39 armor, 40 offhand)
     * to InventoryMenu container slot index.
     */
    static int playerInvSlotToMenuSlot(int invSlot) {
        if (invSlot >= 0 && invSlot <= 8) return 36 + invSlot;
        if (invSlot >= 9 && invSlot <= 35) return invSlot;
        if (invSlot >= 36 && invSlot <= 39) return 5 + (39 - invSlot);
        if (invSlot == 40) return 45;
        return -1;
    }

    /**
     * Maps 0-based Inventory slot (0..40) to the slot index inside the given AbstractContainerMenu.
     */
    static int playerInvSlotToMenuSlot(AbstractContainerMenu menu, int invSlot) {
        if (menu == null || invSlot < 0 || invSlot > 40) return -1;
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            if (slot.container instanceof Inventory && slot.getSlotIndex() == invSlot) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Maps an AbstractContainerMenu slot index back to 0-based Inventory slot (0..40), or -1 if container-only.
     */
    static int menuSlotToPlayerInvSlot(AbstractContainerMenu menu, int menuSlot) {
        if (menu == null || menuSlot < 0 || menuSlot >= menu.slots.size()) return -1;
        Slot slot = menu.getSlot(menuSlot);
        return slot.container instanceof Inventory ? slot.getSlotIndex() : -1;
    }

    /**
     * Converts a 0-based player {@code Inventory} index ({@code 0..40}) to its slot index in the
     * currently active {@code AbstractContainerMenu}, or {@code -1} if not mapped.
     */
    public static int toMenuSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int invSlot = ((Number) args[0]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            return playerInvSlotToMenuSlot(activeMenu(), invSlot);
        });
    }

    /**
     * Converts a slot index in the currently active {@code AbstractContainerMenu} back to a
     * 0-based player {@code Inventory} index ({@code 0..40}), or {@code -1} for non-player container slots.
     */
    public static int toInventorySlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int menuSlot = ((Number) args[0]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            return menuSlotToPlayerInvSlot(activeMenu(), menuSlot);
        });
    }

    // ==================== Open / Close Inventory ====================

    public static boolean open(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        boolean ok = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return false;
            MC.setScreen(new InventoryScreen(MC.player));
            return true;
        });
        if (ok) ScriptEngine.waitTicks(1);
        return ok;
    }

    public static Scriptable close(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        ScriptEngine.submitToGameThread(() -> {
            if (MC.player != null) {
                MC.player.closeContainer();
            }
            MC.setScreen(null);
        });
        for (int tick = 0; tick < 10; tick++) {
            ScriptEngine.waitTicks(1);
            if (ScriptEngine.submitToGameThread(() -> MC.screen == null)) {
                return ActionResult.result(cx, thisObj, ActionResult.OK);
            }
        }
        return ActionResult.result(cx, thisObj, ActionResult.TIMEOUT,
                "detail", "Screen remained open after closing the container");
    }

    public static boolean isOpen(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.screen instanceof AbstractContainerScreen<?>);
    }

    // ==================== Creative Inventory ====================

    private record CreativePlacement(LocalPlayer player, int slot, ItemStack stack, int requestedCount) {}

    public static boolean creativeGive(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (!hasArgument(args, 0)) return false;
        ResourceLocation id = ResourceLocation.tryParse(normalizeItemId(cx.toString(args[0]).trim()));
        if (id == null) return false;
        Object countArg = hasArgument(args, 1) ? args[1] : 1;
        if (!(countArg instanceof Number count) || !Double.isFinite(count.doubleValue())) return false;
        if (count.doubleValue() <= 0 || count.intValue() <= 0) {
            throw new IllegalArgumentException("creativeGive count must be positive, got: " + count.doubleValue());
        }
        int requested = count.intValue();
        boolean explicitSlot = hasArgument(args, 2);
        int requestedSlot = explicitSlot ? creativeSlotArgument(args[2]) : -1;
        if (explicitSlot && requestedSlot < 0) return false;

        CreativePlacement placement = ScriptEngine.submitToGameThread(() -> {
            LocalPlayer player = creativePlayer();
            if (player == null) return null;
            var item = BuiltInRegistries.ITEM.getOptional(id);
            if (item.isEmpty()) return null;
            ItemStack stack = new ItemStack(item.get());
            if (stack.isEmpty() || !stack.isItemEnabled(player.connection.enabledFeatures())) return null;

            int slot = requestedSlot;
            if (slot == -1) {
                slot = findCreativeSlot(player, stack);
                if (slot == -1) return null;
            }
            Slot target = player.inventoryMenu.getSlot(playerInvSlotToMenuSlot(slot));
            // The creative slot packet also has a server-side limit of 64.
            int slotCap = Math.min(64, Math.min(stack.getMaxStackSize(), target.getMaxStackSize(stack)));
            int targetCount = Math.min(requested, slotCap);
            if (targetCount <= 0) return null;
            stack.setCount(targetCount);
            if (!target.mayPlace(stack) || stack.getCount() > target.getMaxStackSize(stack)) return null;
            writeCreativeSlot(target, stack);
            return new CreativePlacement(player, slot, stack, requested);
        });
        if (placement == null) return false;
        ScriptEngine.waitTicks(2);
        return ScriptEngine.submitToGameThread(() -> {
            if (creativePlayer() != placement.player()) return false;
            ItemStack actual = placement.player().getInventory().getItem(placement.slot());
            return ItemStack.matches(placement.stack(), actual) && actual.getCount() >= placement.requestedCount();
        });
    }

    public static boolean creativeClear(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        boolean singleSlot = hasArgument(args, 0);
        int slot = singleSlot ? creativeSlotArgument(args[0]) : 0;
        if (slot < 0) return false;
        int end = singleSlot ? slot + 1 : 41;
        LocalPlayer player = ScriptEngine.submitToGameThread(InventoryApi::creativePlayer);
        if (player == null) return false;
        if (singleSlot) {
            boolean sent = ScriptEngine.submitToGameThread(() -> {
                if (creativePlayer() != player) return false;
                Slot target = player.inventoryMenu.getSlot(playerInvSlotToMenuSlot(slot));
                writeCreativeSlot(target, ItemStack.EMPTY);
                return true;
            });
            if (!sent) return false;
            ScriptEngine.waitTicks(2);
        } else {
            for (int i = slot; i < end; i++) {
                final int idx = i;
                boolean clearedSlot = ScriptEngine.submitToGameThread(() -> {
                    if (creativePlayer() != player) return false;
                    if (player.getInventory().getItem(idx).isEmpty()) return false;
                    Slot target = player.inventoryMenu.getSlot(playerInvSlotToMenuSlot(idx));
                    writeCreativeSlot(target, ItemStack.EMPTY);
                    return true;
                });
                if (clearedSlot) ScriptEngine.waitTicks(1);
            }
            ScriptEngine.waitTicks(1);
        }
        return ScriptEngine.submitToGameThread(() -> {
            if (creativePlayer() != player) return false;
            for (int i = slot; i < end; i++) {
                if (!player.getInventory().getItem(i).isEmpty()) return false;
            }
            return true;
        });
    }

    private static boolean hasArgument(Object[] args, int index) {
        return index < args.length && args[index] != null && args[index] != Undefined.instance;
    }

    private static int creativeSlotArgument(Object value) {
        if (value instanceof Number number) {
            double slot = number.doubleValue();
            if (slot >= 0 && slot <= 40 && slot == number.intValue()) return number.intValue();
        }
        return -1;
    }

    private static LocalPlayer creativePlayer() {
        return MC.player != null && MC.player.getAbilities().instabuild
                && MC.gameMode != null && MC.gameMode.getPlayerMode().isCreative() ? MC.player : null;
    }

    private static int findCreativeSlot(LocalPlayer player, ItemStack stack) {
        Inventory inv = player.getInventory();
        int firstEmpty = -1;
        for (int i = 0; i < 36; i++) {
            ItemStack existing = inv.getItem(i);
            if (existing.isEmpty()) {
                if (firstEmpty == -1) firstEmpty = i;
            } else if (ItemStack.isSameItemSameTags(existing, stack)) {
                return i;
            }
        }
        return firstEmpty;
    }

    private static void writeCreativeSlot(Slot target, ItemStack stack) {
        // Vanilla creative clicks update the local slot too. The picker suppresses
        // incoming updates for main inventory slots while its item grid is visible.
        MC.gameMode.handleCreativeModeItemAdd(stack, target.index);
        target.setByPlayer(stack.copy());
    }

    // ==================== Hotbar ====================

    public static boolean selectHotbar(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (!hasArgument(args, 0)) return false;
        if (args[0] instanceof CharSequence itemId) {
            ResourceLocation id = ResourceLocation.tryParse(BlockIds.normalize(itemId.toString()));
            if (id == null) return false;
            return ScriptEngine.submitToGameThread(() -> {
                if (MC.player == null) return false;
                var inventory = MC.player.getInventory();
                for (int slot = 0; slot < 9; slot++) {
                    ItemStack stack = inventory.getItem(slot);
                    if (!stack.isEmpty() && id.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()))) {
                        inventory.selected = slot;
                        return true;
                    }
                }
                return false;
            });
        }
        if (!(args[0] instanceof Number value)) return false;
        double slotValue = value.doubleValue();
        if (!Double.isFinite(slotValue) || slotValue != Math.rint(slotValue) || slotValue < 0 || slotValue >= 9) {
            return false;
        }
        int slot = (int) slotValue;
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return false;
            MC.player.getInventory().selected = slot;
            return true;
        });
    }

    private static void requirePlayer() {
        if (MC.player == null) {
            throw new ApiFailure("no_world", "No player or world loaded");
        }
    }

    public static int getSelectedSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            return MC.player.getInventory().selected;
        });
    }

    // ==================== Player Inventory Queries (0-based) ====================

    public static Scriptable getItemInSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int slot = ((Number) args[0]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            Inventory inv = MC.player.getInventory();
            if (slot < 0 || slot >= inv.getContainerSize()) return null;
            return serializeStack(cx, thisObj, slot, inv.getItem(slot));
        });
    }

    public static Scriptable getItemInHand(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            return serializeStack(cx, thisObj, MC.player.getInventory().selected, MC.player.getMainHandItem());
        });
    }

    public static Scriptable getItemOffhand(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            return serializeStack(cx, thisObj, 40, MC.player.getOffhandItem());
        });
    }

    public static Scriptable getAllItems(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            NativeArray arr = (NativeArray) cx.newArray(thisObj, 0);
            Inventory inv = MC.player.getInventory();
            int idx = 0;
            for (int i = 0; i < inv.getContainerSize(); i++) {
                Scriptable s = serializeStack(cx, thisObj, i, inv.getItem(i));
                if (s != null) arr.put(cx, idx++, arr, s);
            }
            return arr;
        });
    }

    public static int countItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            Inventory inv = MC.player.getInventory();
            int total = 0;
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack st = inv.getItem(i);
                if (matchesItem(st, query)) {
                    total += st.getCount();
                }
            }
            return total;
        });
    }

    public static boolean hasItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int minCount = args.length > 1 ? ((Number) args[1]).intValue() : 1;
        return countItem(cx, thisObj, args, funObj) >= minCount;
    }

    private static Scriptable serializeFoundSlot(Context cx, Scriptable scope, AbstractContainerMenu menu, int invSlot) {
        Scriptable obj = cx.newObject(scope);
        obj.put(cx, "inv", obj, invSlot);
        obj.put(cx, "menu", obj, playerInvSlotToMenuSlot(menu, invSlot));
        obj.put(cx, "container", obj, "player");
        return obj;
    }

    /**
     * Finds the first player inventory slot matching {@code query} and returns both index spaces:
     * {@code {inv, menu, container: "player"}}, or {@code null} if not found.
     * For the legacy numeric {@code Inventory} index ({@code 0..40} or {@code -1}), use {@link #findSlotIndex}.
     */
    public static Scriptable findSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            Inventory inv = MC.player.getInventory();
            AbstractContainerMenu menu = activeMenu();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                if (matchesItem(inv.getItem(i), query)) {
                    return serializeFoundSlot(cx, thisObj, menu, i);
                }
            }
            return null;
        });
    }

    /**
     * Finds all player inventory slots matching {@code query} as {@code {inv, menu, container: "player"}} objects.
     */
    public static Scriptable findSlots(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            NativeArray arr = (NativeArray) cx.newArray(thisObj, 0);
            Inventory inv = MC.player.getInventory();
            AbstractContainerMenu menu = activeMenu();
            int idx = 0;
            for (int i = 0; i < inv.getContainerSize(); i++) {
                if (matchesItem(inv.getItem(i), query)) {
                    arr.put(cx, idx++, arr, serializeFoundSlot(cx, thisObj, menu, i));
                }
            }
            return arr;
        });
    }

    /**
     * Legacy numeric search returning the first matching 0-based {@code Inventory} slot ({@code 0..40}), or {@code -1}.
     */
    public static int findSlotIndex(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            Inventory inv = MC.player.getInventory();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                if (matchesItem(inv.getItem(i), query)) {
                    return i;
                }
            }
            return -1;
        });
    }

    /**
     * Legacy numeric search returning all matching 0-based {@code Inventory} slot indices ({@code 0..40}).
     */
    public static Scriptable findSlotsIndices(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            NativeArray arr = (NativeArray) cx.newArray(thisObj, 0);
            Inventory inv = MC.player.getInventory();
            int idx = 0;
            for (int i = 0; i < inv.getContainerSize(); i++) {
                if (matchesItem(inv.getItem(i), query)) {
                    arr.put(cx, idx++, arr, i);
                }
            }
            return arr;
        });
    }

    /**
     * Finds the best edible food slot (0..8 first, or 0..35 if allowMainInv=true).
     * Avoids harmful foods (rotten flesh, spider eye, pufferfish, poisonous potato) if safe food exists.
     */
    public static int findBestFoodSlot(boolean includeMainInv) {
        if (MC.player == null) return -1;
        Inventory inv = MC.player.getInventory();
        int maxSlot = includeMainInv ? 36 : 9;
        int bestSlot = -1;
        double bestScore = -1.0;
        for (int i = 0; i < maxSlot; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty() || !st.isEdible()) continue;
            ResourceLocation key = BuiltInRegistries.ITEM.getKey(st.getItem());
            String path = key != null ? key.getPath() : "";
            if (path.equals("rotten_flesh") || path.equals("spider_eye") || path.equals("pufferfish") || path.equals("poisonous_potato")) {
                continue;
            }
            FoodProperties food = st.getItem().getFoodProperties(st, MC.player);
            double score = food != null ? (food.getNutrition() + food.getNutrition() * food.getSaturationModifier() * 2.0) : 1.0;
            if (i < 9) score += 0.25; // slight preference for already-in-hotbar
            if (score > bestScore) {
                bestScore = score;
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    public static Scriptable findBestFood(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        boolean includeMain = args.length == 0 || cx.toBoolean(args[0]);
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            int slot = findBestFoodSlot(includeMain);
            if (slot < 0) return null;
            return serializeStack(cx, thisObj, slot, MC.player.getInventory().getItem(slot));
        });
    }

    public static int selectBestToolInternal(BlockPos pos, int minDurabilityLeft) {
        if (MC.player == null || MC.level == null) return -1;
        BlockState state = MC.level.getBlockState(pos);
        if (state.isAir()) return -1;
        Inventory inv = MC.player.getInventory();
        int current = inv.selected;
        float bestSpeed = 1.0F;
        int bestSlot = -1;

        for (int i = 0; i < 9; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) continue;
            if (st.isDamageableItem() && (st.getMaxDamage() - st.getDamageValue()) <= minDurabilityLeft) {
                continue;
            }
            float speed = st.getDestroySpeed(state);
            boolean correct = st.isCorrectToolForDrops(state);
            float score = speed + (correct ? 5.0F : 0.0F);
            if (score > bestSpeed || (score == bestSpeed && i == current)) {
                bestSpeed = score;
                bestSlot = i;
            }
        }
        if (bestSlot >= 0 && bestSpeed > 1.0F) {
            inv.selected = bestSlot;
            return bestSlot;
        }
        return -1;
    }

    /**
     * selectBestTool(x, y, z, minDurabilityLeft?) - selects fastest hotbar tool for block at (x,y,z).
     */
    public static int selectBestTool(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int x = ((Number) args[0]).intValue();
        int y = ((Number) args[1]).intValue();
        int z = ((Number) args[2]).intValue();
        int minDur = args.length > 3 ? ((Number) args[3]).intValue() : 5;
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.level == null) {
                throw new ApiFailure("no_world", "No world loaded");
            }
            return selectBestToolInternal(new BlockPos(x, y, z), minDur);
        });
    }

    /**
     * Packet-based refill into hotbarSlot (0..8) from main inventory (9..35) without opening GUI.
     */
    public static boolean refillHotbarFromMain(int hotbarSlot, String query) {
        if (MC.player == null || MC.gameMode == null) return false;
        if (hotbarSlot < 0 || hotbarSlot >= 9) return false;
        if (MC.player.containerMenu != MC.player.inventoryMenu) return false;
        Inventory inv = MC.player.getInventory();
        for (int i = 9; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (matchesItem(st, query)) {
                MC.gameMode.handleInventoryMouseClick(MC.player.inventoryMenu.containerId, i, hotbarSlot, ClickType.SWAP, MC.player);
                return true;
            }
        }
        return false;
    }

    private static boolean isUnknownExplicitItemId(String query) {
        if (query == null) return true;
        String q = query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return true;
        if (!q.contains(":") || q.contains("*")) return false;
        ResourceLocation rl = ResourceLocation.tryParse(q);
        return rl == null || BuiltInRegistries.ITEM.getOptional(rl).isEmpty();
    }

    private static Scriptable serializeRefillResult(Context cx, Scriptable scope, boolean ok, String reason,
                                                    int slot, String detail, String itemId, int count) {
        Scriptable res = cx.newObject(scope);
        res.put(cx, "ok", res, ok);
        res.put(cx, "reason", res, reason != null ? reason : "");
        res.put(cx, "slot", res, slot);
        if (detail != null && !detail.isEmpty()) res.put(cx, "detail", res, detail);
        if (itemId != null) res.put(cx, "id", res, itemId);
        if (count >= 0) res.put(cx, "count", res, count);
        return res;
    }

    private record RefillAttempt(boolean dispatched, String reason, String detail, String query, ItemStack beforeStack) {}

    public static Scriptable refillSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length == 0 || !(args[0] instanceof Number slotNum)) {
            return serializeRefillResult(cx, thisObj, false, ActionResult.INVALID_ARGUMENT, -1,
                    "refillSlot requires hotbarSlot (0..8)", null, -1);
        }
        int hotbarSlot = slotNum.intValue();
        if (hotbarSlot < 0 || hotbarSlot >= 9) {
            return serializeRefillResult(cx, thisObj, false, ActionResult.INVALID_ARGUMENT, hotbarSlot,
                    "Hotbar slot must be 0..8", null, -1);
        }
        String explicitQuery = args.length > 1 && args[1] != null && args[1] != Undefined.instance
                ? cx.toString(args[1]).trim() : null;
        if (explicitQuery != null && explicitQuery.isEmpty()) {
            return serializeRefillResult(cx, thisObj, false, ActionResult.INVALID_ARGUMENT, hotbarSlot,
                    "Explicit item query cannot be empty", null, -1);
        }
        if (explicitQuery != null && isUnknownExplicitItemId(explicitQuery)) {
            return serializeRefillResult(cx, thisObj, false, ActionResult.UNKNOWN_ID, hotbarSlot,
                    "Unknown item id: " + explicitQuery, null, -1);
        }

        RefillAttempt attempt = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.gameMode == null) {
                return new RefillAttempt(false, ActionResult.NO_WORLD, "No world loaded", null, ItemStack.EMPTY);
            }
            if (MC.player.containerMenu != MC.player.inventoryMenu) {
                return new RefillAttempt(false, ActionResult.BLOCKED, "Close open container before refilling hotbar", null, ItemStack.EMPTY);
            }
            Inventory inv = MC.player.getInventory();
            ItemStack cur = inv.getItem(hotbarSlot);
            String q = explicitQuery;
            if (q == null) {
                if (cur.isEmpty()) {
                    return new RefillAttempt(false, ActionResult.INVALID_ARGUMENT,
                            "Hotbar slot is empty and no item query was provided", null, ItemStack.EMPTY);
                }
                ResourceLocation key = BuiltInRegistries.ITEM.getKey(cur.getItem());
                if (key == null) {
                    return new RefillAttempt(false, ActionResult.UNKNOWN_ID, "Cannot resolve item in hotbar slot", null, ItemStack.EMPTY);
                }
                q = key.toString();
            }
            for (int i = 9; i < 36; i++) {
                ItemStack st = inv.getItem(i);
                if (matchesItem(st, q)) {
                    ItemStack before = cur.copy();
                    MC.gameMode.handleInventoryMouseClick(
                            MC.player.inventoryMenu.containerId, i, hotbarSlot, ClickType.SWAP, MC.player);
                    return new RefillAttempt(true, "", "", q, before);
                }
            }
            return new RefillAttempt(false, ActionResult.BLOCKED, "No matching item in main inventory (9..35)", q, ItemStack.EMPTY);
        });
        if (!attempt.dispatched()) {
            return serializeRefillResult(cx, thisObj, false, attempt.reason(), hotbarSlot, attempt.detail(), null, -1);
        }

        ScriptEngine.waitTicks(2);
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) {
                return serializeRefillResult(cx, thisObj, false, ActionResult.NO_WORLD, hotbarSlot, "No world loaded", null, -1);
            }
            ItemStack after = MC.player.getInventory().getItem(hotbarSlot);
            boolean updated = !after.isEmpty()
                    && matchesItem(after, attempt.query())
                    && (!ItemStack.matches(attempt.beforeStack(), after) || after.getCount() > attempt.beforeStack().getCount());
            if (!updated) {
                return serializeRefillResult(cx, thisObj, false, ActionResult.NOT_VERIFIED, hotbarSlot,
                        "Hotbar slot did not update after SWAP", null, after.isEmpty() ? 0 : after.getCount());
            }
            return serializeRefillResult(cx, thisObj, true, "", hotbarSlot, "", itemId(after), after.getCount());
        });
    }

    public static boolean equipOffhand(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        int[] sourceSlot = new int[]{-1};
        Boolean alreadyEquipped = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.gameMode == null) return null;
            AbstractContainerMenu m = MC.player.containerMenu;
            if (m != MC.player.inventoryMenu || isCreativePicker(m) || !m.getCarried().isEmpty()) return null;
            Inventory inv = MC.player.getInventory();
            if (matchesItem(inv.getItem(40), query)) return Boolean.TRUE;
            for (int i = 0; i < 36; i++) {
                if (matchesItem(inv.getItem(i), query)) {
                    sourceSlot[0] = playerInvSlotToMenuSlot(i);
                    return sourceSlot[0] >= 0 ? Boolean.FALSE : null;
                }
            }
            return null;
        });
        if (alreadyEquipped == null) return false;
        if (alreadyEquipped) return true;

        AbstractContainerMenu invMenu = ScriptEngine.submitToGameThread(() -> MC.player != null ? MC.player.inventoryMenu : null);
        if (invMenu == null) return false;

        try {
            if (!clickAndWait(invMenu, sourceSlot[0], 0, ClickType.PICKUP)) return false;
            boolean hasCarried = ScriptEngine.submitToGameThread(() -> activeMenu() == invMenu && !invMenu.getCarried().isEmpty());
            if (!hasCarried) return false;

            if (!clickAndWait(invMenu, 45, 0, ClickType.PICKUP)) return false;
            boolean swappedCarried = ScriptEngine.submitToGameThread(() -> activeMenu() == invMenu && !invMenu.getCarried().isEmpty());
            if (swappedCarried) {
                clickAndWait(invMenu, sourceSlot[0], 0, ClickType.PICKUP);
            }
        } finally {
            ensureCursorCleared(invMenu, sourceSlot[0]);
        }

        return ScriptEngine.submitToGameThread(() -> MC.player != null
                && activeMenu() == invMenu
                && invMenu.getCarried().isEmpty()
                && matchesItem(MC.player.getInventory().getItem(40), query));
    }

    // ==================== Container Operations ====================

    private static AbstractContainerMenu activeMenu() {
        if (MC.player == null) return null;
        return MC.player.containerMenu;
    }

    public static String getContainerType(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            AbstractContainerMenu m = activeMenu();
            if (m == null) return "none";
            if (m == MC.player.inventoryMenu) return "player_inventory";
            if (MC.screen instanceof net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen) {
                return "creative_picker";
            }
            try {
                var key = BuiltInRegistries.MENU.getKey(m.getType());
                return key != null ? key.toString() : m.getClass().getSimpleName();
            } catch (UnsupportedOperationException e) {
                return m.getClass().getSimpleName();
            }
        });
    }

    public static int getMenuSize(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            AbstractContainerMenu m = activeMenu();
            return m != null ? m.slots.size() : 0;
        });
    }

    public static int getContainerSize(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            AbstractContainerMenu m = activeMenu();
            if (m == null || m == MC.player.inventoryMenu) return 0;
            int count = 0;
            for (Slot sl : m.slots) {
                if (!(sl.container instanceof Inventory)) count++;
            }
            return count;
        });
    }

    public static Scriptable getContainerItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int slot = ((Number) args[0]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            AbstractContainerMenu m = activeMenu();
            if (m == null || slot < 0 || slot >= m.slots.size()) return null;
            Slot sl = m.getSlot(slot);
            Scriptable obj = serializeStack(cx, thisObj, slot, sl.getItem());
            if (obj != null) {
                boolean isPlayer = sl.container instanceof Inventory;
                obj.put(cx, "menu", obj, slot);
                obj.put(cx, "isPlayerInv", obj, isPlayer);
                if (isPlayer) {
                    obj.put(cx, "inv", obj, sl.getSlotIndex());
                }
            }
            return obj;
        });
    }

    public static Scriptable getContainerAllItems(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            NativeArray arr = (NativeArray) cx.newArray(thisObj, 0);
            AbstractContainerMenu m = activeMenu();
            if (m == null) return arr;
            int idx = 0;
            for (int i = 0; i < m.slots.size(); i++) {
                Slot sl = m.slots.get(i);
                Scriptable o = serializeStack(cx, thisObj, i, sl.getItem());
                if (o != null) {
                    boolean isPlayer = sl.container instanceof Inventory;
                    o.put(cx, "menu", o, i);
                    o.put(cx, "isPlayerInv", o, isPlayer);
                    if (isPlayer) {
                        o.put(cx, "inv", o, sl.getSlotIndex());
                    }
                    arr.put(cx, idx++, arr, o);
                }
            }
            return arr;
        });
    }

    /**
     * Resolves an argument for {@code AbstractContainerMenu}-indexed operations.
     *
     * <p>Bare numbers are rejected because {@code 0..40} is ambiguous between player {@code Inventory}
     * indices and container/crafting menu slots. Callers must pass a slot object from {@link #findSlot},
     * {@link #findSlots}, {@link #getContainerItem}, or {@link #getContainerAllItems}, or an explicit
     * {@code {menu: index}} (for example {@code {menu: mc.inv.toMenuSlot(invSlot)}}).
     */
    private static int resolveMenuSlotArg(Context cx, Object arg, AbstractContainerMenu menu) {
        if (arg instanceof Scriptable obj) {
            Object menuVal = ScriptableObject.getProperty(obj, "menu", cx);
            if (menuVal instanceof Number n) {
                int idx = n.intValue();
                if (idx < 0) {
                    throw new IllegalArgumentException("Slot is not present in the active container menu (menu=" + idx + ")");
                }
                return idx;
            }
            Object invVal = ScriptableObject.getProperty(obj, "inv", cx);
            if (invVal instanceof Number n) {
                throw new IllegalArgumentException(
                        "This is a player inventory index (" + n.intValue()
                                + "); pass {menu: mc.inv.toMenuSlot(" + n.intValue() + ")} instead");
            }
            Object slotVal = ScriptableObject.getProperty(obj, "slot", cx);
            Object isPlayer = ScriptableObject.getProperty(obj, "isPlayerInv", cx);
            if (slotVal instanceof Number n && !(isPlayer instanceof Boolean)) {
                throw new IllegalArgumentException(
                        "This is a player inventory index (" + n.intValue()
                                + "); pass {menu: mc.inv.toMenuSlot(" + n.intValue() + ")} instead");
            }
            if (slotVal instanceof Number n) {
                return n.intValue();
            }
            throw new IllegalArgumentException("Expected slot object with {menu: index} or result from findSlot()/getContainerItem()");
        }
        if (arg instanceof Number num) {
            int slot = num.intValue();
            throw new IllegalArgumentException(
                    "Bare slot numbers are ambiguous for menu actions because 0..40 overlaps the player Inventory; "
                            + "pass a slot object from findSlot()/getContainerItem() or {menu: mc.inv.toMenuSlot("
                            + slot + ")}");
        }
        throw new IllegalArgumentException("Expected slot object with {menu: index} or result from findSlot()/getContainerItem()");
    }

    private static boolean isCreativePicker(AbstractContainerMenu menu) {
        return MC.screen instanceof net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen
                || (menu != null && menu.getClass().getSimpleName().contains("ItemPickerMenu"));
    }

    private static void requireNoCreativePicker(AbstractContainerMenu menu) {
        if (isCreativePicker(menu)) {
            throw new ApiFailure("blocked", "Cannot click slots while creative picker is open; use creativeGive/creativeClear");
        }
    }

    private static boolean clickAndWait(AbstractContainerMenu menu, int slot, int button, ClickType type) {
        return clickAndWait(menu, slot, button, type, source -> true);
    }

    private static boolean clickTransferSource(AbstractContainerMenu menu, int slot, ItemStack expected, ClickType type) {
        return clickAndWait(menu, slot, 0, type, source -> menu.getCarried().isEmpty()
                && source.isActive() && source.mayPickup(MC.player) && ItemStack.matches(expected, source.getItem()));
    }

    private static boolean clickAndWait(AbstractContainerMenu menu, int slot, int button, ClickType type,
                                        Predicate<Slot> canClick) {
        boolean sent = ScriptEngine.submitToGameThread(() -> {
            if (activeMenu() != menu || MC.gameMode == null || MC.player == null || isCreativePicker(menu)) return false;
            if (slot < 0 || slot >= menu.slots.size() || !canClick.test(menu.getSlot(slot))) return false;
            clickMenu(menu, slot, button, type);
            return true;
        });
        if (!sent) return false;
        ScriptEngine.waitTicks(1);
        return true;
    }

    private static boolean returnCarriedToSlot(AbstractContainerMenu menu, int slot) {
        if (ScriptEngine.submitToGameThread(() -> activeMenu() != menu || menu.getCarried().isEmpty())) {
            return ScriptEngine.submitToGameThread(() -> activeMenu() == menu && menu.getCarried().isEmpty());
        }
        clickAndWait(menu, slot, 0, ClickType.PICKUP);
        return ScriptEngine.submitToGameThread(() -> activeMenu() == menu && menu.getCarried().isEmpty());
    }

    private static boolean returnCarriedToStorage(AbstractContainerMenu menu) {
        while (true) {
            int dest = ScriptEngine.submitToGameThread(() -> {
                if (activeMenu() != menu || menu.getCarried().isEmpty()) return -1;
                ItemStack carried = menu.getCarried();
                for (int i = 0; i < menu.slots.size(); i++) {
                    Slot s = menu.slots.get(i);
                    if (isPlayerStorage(s) && roomFor(s, carried) > 0) return i;
                }
                return -2;
            });
            if (dest == -1) return true;
            if (dest == -2) return false;
            if (!clickAndWait(menu, dest, 0, ClickType.PICKUP)) return false;
        }
    }

    /**
     * Best-effort cleanup of any carried stack after a multi-click sequence completes, throws,
     * times out, or is aborted. Falls back to {@code MC.execute} if the script thread can no longer
     * call {@code ScriptEngine.submitToGameThread}.
     */
    private static void ensureCursorCleared(AbstractContainerMenu menu, int preferredSlot) {
        if (menu == null) return;
        try {
            if (!Thread.currentThread().isInterrupted() && !ScriptEngine.get().isAborted()) {
                if (preferredSlot >= 0 && returnCarriedToSlot(menu, preferredSlot)) return;
                if (returnCarriedToStorage(menu)) return;
            }
        } catch (RuntimeException ignored) {
        }
        MC.execute(() -> {
            if (activeMenu() != menu || MC.gameMode == null || MC.player == null || isCreativePicker(menu)) return;
            if (menu.getCarried().isEmpty()) return;
            if (preferredSlot >= 0 && preferredSlot < menu.slots.size()) {
                Slot pref = menu.getSlot(preferredSlot);
                if (roomFor(pref, menu.getCarried()) > 0) {
                    clickMenu(menu, preferredSlot, 0, ClickType.PICKUP);
                }
            }
            for (int i = 0; i < menu.slots.size() && !menu.getCarried().isEmpty(); i++) {
                Slot s = menu.getSlot(i);
                if (isPlayerStorage(s) && roomFor(s, menu.getCarried()) > 0) {
                    clickMenu(menu, i, 0, ClickType.PICKUP);
                }
            }
        });
    }

    private static ClickType parseClickType(String typeStr) {
        if (typeStr == null) return ClickType.PICKUP;
        String upper = typeStr.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "PICKUP" -> ClickType.PICKUP;
            case "QUICK_MOVE", "SHIFT" -> ClickType.QUICK_MOVE;
            case "SWAP" -> ClickType.SWAP;
            case "THROW", "DROP" -> ClickType.THROW;
            case "PICKUP_ALL" -> ClickType.PICKUP_ALL;
            case "CLONE" -> throw new IllegalArgumentException("ClickType CLONE is disabled for safety");
            default -> throw new IllegalArgumentException("Unsupported click type: " + typeStr);
        };
    }

    /**
     * Clicks a slot in the active {@code AbstractContainerMenu}.
     *
     * <p>Requires a slot object from {@link #findSlot}/{@link #getContainerItem} or {@code {menu: index}}.
     * Bare numeric arguments are rejected to prevent accidental cross-space clicks; {@code -999} and
     * {@code CLONE} are rejected (use {@link #dropCarried()} to drop the carried stack).
     */
    public static boolean clickMenuSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Object slotArg = args[0];
        int button = args.length > 1 ? ((Number) args[1]).intValue() : 0;
        ClickType type = args.length > 2 ? parseClickType(cx.toString(args[2])) : ClickType.PICKUP;
        boolean ok = ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            if (m == null || MC.gameMode == null || MC.player == null) return false;
            requireNoCreativePicker(m);
            int slot = resolveMenuSlotArg(cx, slotArg, m);
            if (slot == -999) {
                throw new IllegalArgumentException("slot -999 is disabled in clickMenuSlot; use mc.inv.dropCarried()");
            }
            if (slot < 0 || slot >= m.slots.size()) return false;
            MC.gameMode.handleInventoryMouseClick(m.containerId, slot, button, type, MC.player);
            return true;
        });
        if (ok) ScriptEngine.waitTicks(1);
        return ok;
    }

    public static boolean dropCarried(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        boolean sent = ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            if (m == null || MC.gameMode == null || MC.player == null) return false;
            requireNoCreativePicker(m);
            if (m.getCarried().isEmpty()) return false;
            MC.gameMode.handleInventoryMouseClick(m.containerId, -999, 0, ClickType.PICKUP, MC.player);
            return true;
        });
        if (!sent) return false;
        ScriptEngine.waitTicks(1);
        return ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            return m != null && m.getCarried().isEmpty();
        });
    }

    public static boolean clickSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return clickMenuSlot(cx, thisObj, args, funObj);
    }

    public static boolean clickSlotRight(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return clickMenuSlot(cx, thisObj, new Object[]{args[0], 1, "PICKUP"}, funObj);
    }

    public static boolean quickMove(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return clickMenuSlot(cx, thisObj, new Object[]{args[0], 0, "QUICK_MOVE"}, funObj);
    }

    public static boolean quickMoveItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return quickMove(cx, thisObj, args, funObj);
    }

    public static boolean dropSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        boolean all = args.length > 1 && cx.toBoolean(args[1]);
        return clickMenuSlot(cx, thisObj, new Object[]{args[0], all ? 1 : 0, "THROW"}, funObj);
    }

    private record MovePlan(AbstractContainerMenu menu, int from, int to, ItemStack fromBefore, ItemStack toBefore) {}

    public static boolean moveMenuSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Object fromArg = args[0];
        Object toArg = args[1];
        MovePlan plan = ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            if (m == null || MC.gameMode == null || MC.player == null) return null;
            requireNoCreativePicker(m);
            int from = resolveMenuSlotArg(cx, fromArg, m);
            int to = resolveMenuSlotArg(cx, toArg, m);
            if (from == to || from < 0 || from >= m.slots.size() || to < 0 || to >= m.slots.size()) return null;
            if (!m.getCarried().isEmpty()) return null;
            Slot fromSlot = m.getSlot(from);
            Slot toSlot = m.getSlot(to);
            ItemStack fromStack = fromSlot.getItem();
            if (fromStack.isEmpty() || !fromSlot.isActive() || !fromSlot.mayPickup(MC.player)) return null;
            if (!toSlot.isActive() || !toSlot.mayPlace(fromStack)) return null;
            return new MovePlan(m, from, to, fromStack.copy(), toSlot.getItem().copy());
        });
        if (plan == null) return false;

        try {
            if (!clickAndWait(plan.menu(), plan.from(), 0, ClickType.PICKUP)) return false;
            boolean picked = ScriptEngine.submitToGameThread(() -> activeMenu() == plan.menu() && !plan.menu().getCarried().isEmpty());
            if (!picked) return false;

            if (!clickAndWait(plan.menu(), plan.to(), 0, ClickType.PICKUP)) return false;
            boolean hasCarried = ScriptEngine.submitToGameThread(() -> activeMenu() == plan.menu() && !plan.menu().getCarried().isEmpty());
            if (hasCarried) {
                returnCarriedToSlot(plan.menu(), plan.from());
            }
        } finally {
            ensureCursorCleared(plan.menu(), plan.from());
        }
        return ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            if (m != plan.menu() || !m.getCarried().isEmpty()) return false;
            return !ItemStack.matches(plan.fromBefore(), m.getSlot(plan.from()).getItem())
                    || !ItemStack.matches(plan.toBefore(), m.getSlot(plan.to()).getItem());
        });
    }

    public static boolean moveSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return moveMenuSlot(cx, thisObj, args, funObj);
    }

    public static boolean moveItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return moveMenuSlot(cx, thisObj, args, funObj);
    }

    private record SwapPlan(AbstractContainerMenu menu, int slotA, int slotB, ItemStack beforeA, ItemStack beforeB,
                            int directHotbarSlot, int directOtherMenuSlot,
                            int helperHotbarMenuSlot, int helperHotbarInvSlot, int emptyScratchSlot) {}

    public static boolean swapSlots(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Object aArg = args[0];
        Object bArg = args[1];
        SwapPlan plan = ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            if (m == null || MC.gameMode == null || MC.player == null) return null;
            requireNoCreativePicker(m);
            int a = resolveMenuSlotArg(cx, aArg, m);
            int b = resolveMenuSlotArg(cx, bArg, m);
            if (a == b || a < 0 || a >= m.slots.size() || b < 0 || b >= m.slots.size()) return null;
            if (!m.getCarried().isEmpty()) return null;
            Slot sa = m.getSlot(a);
            Slot sb = m.getSlot(b);
            if (!sa.isActive() || !sb.isActive()) return null;
            ItemStack stA = sa.getItem();
            ItemStack stB = sb.getItem();
            if (stA.isEmpty() && stB.isEmpty()) return null;
            if (!stA.isEmpty() && (!sa.mayPickup(MC.player) || !sb.mayPlace(stA))) return null;
            if (!stB.isEmpty() && (!sb.mayPickup(MC.player) || !sa.mayPlace(stB))) return null;

            int directHotbar = -1;
            int directOther = -1;
            if (sa.container instanceof Inventory && sa.getSlotIndex() >= 0 && sa.getSlotIndex() < 9) {
                directHotbar = sa.getSlotIndex();
                directOther = b;
            } else if (sb.container instanceof Inventory && sb.getSlotIndex() >= 0 && sb.getSlotIndex() < 9) {
                directHotbar = sb.getSlotIndex();
                directOther = a;
            }
            int helperMenu = -1;
            int helperInv = -1;
            int emptySlot = -1;
            for (int i = 0; i < m.slots.size(); i++) {
                Slot s = m.slots.get(i);
                if (helperMenu < 0 && s.container instanceof Inventory && s.getSlotIndex() >= 0 && s.getSlotIndex() < 9
                        && s.isActive() && s.mayPickup(MC.player) && (stA.isEmpty() || s.mayPlace(stA)) && (stB.isEmpty() || s.mayPlace(stB))) {
                    helperMenu = i;
                    helperInv = s.getSlotIndex();
                }
                if (emptySlot < 0 && i != a && i != b && s.isActive() && !s.hasItem()
                        && (stA.isEmpty() || s.mayPlace(stA)) && (stB.isEmpty() || s.mayPlace(stB))) {
                    emptySlot = i;
                }
            }
            return new SwapPlan(m, a, b, stA.copy(), stB.copy(), directHotbar, directOther, helperMenu, helperInv, emptySlot);
        });
        if (plan == null) return false;

        AbstractContainerMenu m = plan.menu();
        try {
            if (plan.beforeA().isEmpty() || plan.beforeB().isEmpty()) {
                int nonEmpty = plan.beforeA().isEmpty() ? plan.slotB() : plan.slotA();
                int empty = plan.beforeA().isEmpty() ? plan.slotA() : plan.slotB();
                if (!clickAndWait(m, nonEmpty, 0, ClickType.PICKUP)) return false;
                if (!clickAndWait(m, empty, 0, ClickType.PICKUP)) return false;
            } else if (plan.directHotbarSlot() >= 0) {
                if (!clickAndWait(m, plan.directOtherMenuSlot(), plan.directHotbarSlot(), ClickType.SWAP)) return false;
            } else if (plan.helperHotbarInvSlot() >= 0) {
                if (!clickAndWait(m, plan.slotA(), plan.helperHotbarInvSlot(), ClickType.SWAP)) return false;
                if (!clickAndWait(m, plan.slotB(), plan.helperHotbarInvSlot(), ClickType.SWAP)) return false;
                if (!clickAndWait(m, plan.slotA(), plan.helperHotbarInvSlot(), ClickType.SWAP)) return false;
            } else if (!ItemStack.isSameItemSameTags(plan.beforeA(), plan.beforeB())) {
                if (!clickAndWait(m, plan.slotA(), 0, ClickType.PICKUP)) return false;
                if (!clickAndWait(m, plan.slotB(), 0, ClickType.PICKUP)) return false;
                if (!clickAndWait(m, plan.slotA(), 0, ClickType.PICKUP)) return false;
            } else if (plan.emptyScratchSlot() >= 0) {
                if (!clickAndWait(m, plan.slotA(), 0, ClickType.PICKUP)) return false;
                if (!clickAndWait(m, plan.emptyScratchSlot(), 0, ClickType.PICKUP)) return false;
                if (!clickAndWait(m, plan.slotB(), 0, ClickType.PICKUP)) return false;
                if (!clickAndWait(m, plan.slotA(), 0, ClickType.PICKUP)) return false;
                if (!clickAndWait(m, plan.emptyScratchSlot(), 0, ClickType.PICKUP)) return false;
                if (!clickAndWait(m, plan.slotB(), 0, ClickType.PICKUP)) return false;
            } else {
                return false;
            }
        } finally {
            ensureCursorCleared(m, plan.slotA());
        }

        return ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu cur = activeMenu();
            if (cur != m || !cur.getCarried().isEmpty()) return false;
            return ItemStack.matches(plan.beforeB(), cur.getSlot(plan.slotA()).getItem())
                    && ItemStack.matches(plan.beforeA(), cur.getSlot(plan.slotB()).getItem());
        });
    }

    public static Scriptable depositItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length == 0 || args[0] == null || args[0] == Undefined.instance) {
            return serializeTransferResult(cx, thisObj, false, 0, ActionResult.INVALID_ARGUMENT, "depositItem requires an item query");
        }
        String query = cx.toString(args[0]).trim();
        if (query.isEmpty()) {
            return serializeTransferResult(cx, thisObj, false, 0, ActionResult.INVALID_ARGUMENT, "Item query cannot be empty");
        }
        if (isUnknownExplicitItemId(query)) {
            return serializeTransferResult(cx, thisObj, false, 0, ActionResult.UNKNOWN_ID, "Unknown item id: " + query);
        }
        int limit = args.length > 1 ? ((Number) args[1]).intValue() : Integer.MAX_VALUE;
        return transferItems(cx, thisObj, stack -> matchesItem(stack, query), true, false, limit);
    }

    public static Scriptable withdrawItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length == 0 || args[0] == null || args[0] == Undefined.instance) {
            return serializeTransferResult(cx, thisObj, false, 0, ActionResult.INVALID_ARGUMENT, "withdrawItem requires an item query");
        }
        String query = cx.toString(args[0]).trim();
        if (query.isEmpty()) {
            return serializeTransferResult(cx, thisObj, false, 0, ActionResult.INVALID_ARGUMENT, "Item query cannot be empty");
        }
        if (isUnknownExplicitItemId(query)) {
            return serializeTransferResult(cx, thisObj, false, 0, ActionResult.UNKNOWN_ID, "Unknown item id: " + query);
        }
        int limit = args.length > 1 ? ((Number) args[1]).intValue() : Integer.MAX_VALUE;
        return transferItems(cx, thisObj, stack -> matchesItem(stack, query), false, false, limit);
    }

    public static int countOpenContainerItem(String itemId) {
        Item item = exactStoredItem(itemId);
        return ScriptEngine.submitToGameThread(() -> {
            var container = requireChestMenu().getContainer();
            int count = 0;
            for (int i = 0; i < container.getContainerSize(); i++) {
                ItemStack stack = container.getItem(i);
                if (stack.is(item)) count += stack.getCount();
            }
            return count;
        });
    }

    public static Scriptable takeContainerItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length < 2 || !(args[0] instanceof CharSequence itemId)
                || !ActionResult.integer(args[1]) || ((Number) args[1]).intValue() <= 0) {
            return serializeTransferResult(cx, thisObj, false, 0, ActionResult.INVALID_ARGUMENT,
                    "Expected an item ID and a positive integer count");
        }
        Item item;
        ChestMenu menu;
        try {
            item = exactStoredItem(itemId.toString());
            menu = ScriptEngine.submitToGameThread(InventoryApi::requireChestMenu);
        } catch (RuntimeException e) {
            ApiFailure failure = ApiFailure.find(e);
            if (failure == null) throw e;
            return serializeTransferResult(cx, thisObj, false, 0, failure.reason(), failure.getMessage());
        }
        return transferItems(cx, thisObj, menu, stack -> stack.is(item), false, false,
                ((Number) args[1]).intValue(), true);
    }

    private static Item exactStoredItem(String itemId) {
        ResourceLocation id = ResourceLocation.tryParse(itemId.strip());
        Item item = id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
        if (item == null || item == Items.AIR) {
            throw new ApiFailure(ActionResult.UNKNOWN_ID, "Unknown item ID: " + itemId);
        }
        return item;
    }

    private static ChestMenu requireChestMenu() {
        requirePlayer();
        if (activeMenu() instanceof ChestMenu menu) return menu;
        throw new ApiFailure(ActionResult.BLOCKED, "Open a chest or barrel first");
    }

    private static Scriptable serializeTransferResult(Context cx, Scriptable scope, boolean ok, int moved, String reason, String detail) {
        Scriptable res = cx.newObject(scope);
        res.put(cx, "ok", res, ok);
        res.put(cx, "moved", res, moved);
        res.put(cx, "reason", res, reason != null ? reason : "");
        if (detail != null && !detail.isEmpty()) {
            res.put(cx, "detail", res, detail);
        }
        return res;
    }

    private record TransferCandidate(int slotIndex, ItemStack stack, boolean isResultSlot, int roomAvailable) {}

    private static Scriptable transferItems(Context cx, Scriptable scope, Predicate<ItemStack> matches,
                                            boolean deposit, boolean skipHotbar, int limit) {
        if (limit <= 0) {
            return serializeTransferResult(cx, scope, false, 0, ActionResult.INVALID_ARGUMENT, "Transfer limit must be positive");
        }
        return transferItems(cx, scope, ScriptEngine.submitToGameThread(InventoryApi::activeMenu),
                matches, deposit, skipHotbar, limit, false);
    }

    private static Scriptable transferItems(Context cx, Scriptable scope, AbstractContainerMenu menu,
                                            Predicate<ItemStack> matches, boolean deposit, boolean skipHotbar,
                                            int limit, boolean splitStacks) {
        String[] initCheck = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.gameMode == null) {
                return new String[]{ActionResult.NO_WORLD, "No world loaded"};
            }
            if (menu == null || activeMenu() != menu || menu == MC.player.inventoryMenu || isCreativePicker(menu)) {
                return new String[]{ActionResult.BLOCKED, "No external container open"};
            }
            if (!menu.getCarried().isEmpty()) {
                return new String[]{ActionResult.BLOCKED, "Cursor is not empty"};
            }
            return null;
        });
        if (initCheck != null) {
            return serializeTransferResult(cx, scope, false, 0, initCheck[0], initCheck[1]);
        }

        int moved = 0;
        boolean sawSpaceShortage = false;
        while (moved < limit) {
            int remaining = limit - moved;
            TransferCandidate candidate = ScriptEngine.submitToGameThread(() -> {
                if (activeMenu() != menu || MC.gameMode == null || MC.player == null || !menu.getCarried().isEmpty()) {
                    return null;
                }
                for (int i = 0; i < menu.slots.size(); i++) {
                    Slot source = menu.getSlot(i);
                    ItemStack stack = source.getItem();
                    if ((source.container instanceof Inventory) != deposit || stack.isEmpty()
                            || !source.isActive() || !source.mayPickup(MC.player) || !matches.test(stack)
                            || (skipHotbar && source.getSlotIndex() < 9)) {
                        continue;
                    }
                    int room = deposit ? containerRoomFor(menu, stack) : playerRoomFor(menu, stack, false);
                    return new TransferCandidate(i, stack.copy(), source instanceof ResultSlot, room);
                }
                return null;
            });

            if (candidate == null) {
                boolean noWorld = ScriptEngine.submitToGameThread(() -> MC.player == null);
                if (noWorld) {
                    return serializeTransferResult(cx, scope, false, moved, ActionResult.NO_WORLD, "Player left world during transfer");
                }
                boolean menuClosed = ScriptEngine.submitToGameThread(() -> activeMenu() != menu);
                if (menuClosed) {
                    return serializeTransferResult(cx, scope, false, moved, ActionResult.BLOCKED, "Container closed during transfer");
                }
                boolean carriedNonEmpty = ScriptEngine.submitToGameThread(() -> activeMenu() == menu && !menu.getCarried().isEmpty());
                if (carriedNonEmpty) {
                    return serializeTransferResult(cx, scope, false, moved, ActionResult.NOT_VERIFIED, "Item remained on cursor");
                }
                if (sawSpaceShortage) {
                    return serializeTransferResult(cx, scope, false, moved, ActionResult.BLOCKED, "No space in destination");
                }
                if (moved == 0 && !skipHotbar) {
                    return serializeTransferResult(cx, scope, false, 0, ActionResult.BLOCKED, "No matching items in source");
                }
                return serializeTransferResult(cx, scope, true, moved, "", "");
            }

            if (candidate.roomAvailable() <= 0 || (candidate.isResultSlot() && candidate.stack().getCount() > Math.min(remaining, candidate.roomAvailable()))) {
                return serializeTransferResult(cx, scope, false, moved, ActionResult.BLOCKED, "No space in destination");
            }

            int before = ScriptEngine.submitToGameThread(() -> countPlayerItems(candidate.stack()));
            if (candidate.isResultSlot()) {
                takeOneResultTicks(menu, candidate.slotIndex());
            } else if (candidate.stack().getCount() <= remaining && candidate.roomAvailable() >= candidate.stack().getCount()) {
                clickTransferSource(menu, candidate.slotIndex(), candidate.stack(), ClickType.QUICK_MOVE);
            } else if (splitStacks && candidate.stack().getCount() <= StackSplit.MAX_SOURCE) {
                withdrawSplitStack(menu, candidate, remaining);
            } else {
                transferPartialTicks(menu, candidate.slotIndex(), candidate.stack(), deposit, remaining);
            }

            boolean carriedStuck = ScriptEngine.submitToGameThread(() -> activeMenu() == menu && !menu.getCarried().isEmpty());
            if (carriedStuck) {
                if (!returnCarriedToSlot(menu, candidate.slotIndex())) {
                    returnCarriedToStorage(menu);
                }
                boolean stillCarried = ScriptEngine.submitToGameThread(() -> activeMenu() == menu && !menu.getCarried().isEmpty());
                if (stillCarried) {
                    int after = ScriptEngine.submitToGameThread(() -> MC.player != null ? countPlayerItems(candidate.stack()) : before);
                    int partial = deposit ? (before - after) : (after - before);
                    if (partial > 0) moved += partial;
                    return serializeTransferResult(cx, scope, false, moved, ActionResult.NOT_VERIFIED, "Item remained on cursor");
                }
            }

            if (ScriptEngine.submitToGameThread(() -> MC.player == null)) {
                return serializeTransferResult(cx, scope, false, moved, ActionResult.NO_WORLD, "Player left world during transfer");
            }
            if (ScriptEngine.submitToGameThread(() -> activeMenu() != menu)) {
                return serializeTransferResult(cx, scope, false, moved, ActionResult.BLOCKED, "Container closed during transfer");
            }

            int after = ScriptEngine.submitToGameThread(() -> countPlayerItems(candidate.stack()));
            int batch = deposit ? (before - after) : (after - before);
            if (batch <= 0) {
                sawSpaceShortage = true;
                return serializeTransferResult(cx, scope, false, moved, ActionResult.BLOCKED, "Destination rejected transfer or has no space");
            }
            moved += batch;
        }
        return serializeTransferResult(cx, scope, true, moved, "", "");
    }

    private record SplitDestination(int index, int count, int room) {}

    private static void withdrawSplitStack(AbstractContainerMenu menu, TransferCandidate candidate, int remaining) {
        int sourceIndex = candidate.slotIndex();
        ItemStack stack = candidate.stack();
        int wanted = Math.min(stack.getCount(), remaining);
        SplitDestination destination = ScriptEngine.submitToGameThread(() -> {
            if (activeMenu() != menu || !menu.getCarried().isEmpty()) return null;
            SplitDestination best = null;
            for (Slot slot : menu.slots) {
                if (!isPlayerStorage(slot)) continue;
                int room = roomFor(slot, stack);
                if (room >= wanted) return new SplitDestination(slot.index, slot.getItem().getCount(), room);
                if (room > 0 && (best == null || room > best.room())) {
                    best = new SplitDestination(slot.index, slot.getItem().getCount(), room);
                }
            }
            return best;
        });
        if (destination == null) return;

        int destinationIndex = destination.index();
        int amount = Math.min(wanted, destination.room());
        List<StackSplit.Step> plan = StackSplit.plan(stack.getCount(), destination.count(), destination.room(), amount);
        try {
            for (StackSplit.Step step : plan) {
                StackSplit.Click click = step.click();
                StackSplit.State before = step.before();
                int index = click.source ? sourceIndex : destinationIndex;
                boolean sent = clickAndWait(menu, index, click.button, ClickType.PICKUP, slot -> {
                    Slot source = menu.getSlot(sourceIndex);
                    Slot target = menu.getSlot(destinationIndex);
                    return source.isActive() && source.mayPickup(MC.player) && source.mayPlace(stack)
                            && source.getMaxStackSize(stack) >= stack.getCount()
                            && matchesCount(source.getItem(), stack, before.source())
                            && matchesCount(target.getItem(), stack, before.destination())
                            && roomFor(target, stack) == destination.room() + destination.count() - before.destination()
                            && matchesCount(menu.getCarried(), stack, before.carried());
                });
                if (!sent) break;
            }
        } finally {
            ensureCursorCleared(menu, sourceIndex);
        }
    }

    private static boolean matchesCount(ItemStack current, ItemStack expected, int count) {
        return count == 0 ? current.isEmpty()
                : current.getCount() == count && ItemStack.isSameItemSameTags(current, expected);
    }

    private static void transferPartialTicks(AbstractContainerMenu menu, int sourceIndex, ItemStack stack,
                                             boolean deposit, int remaining) {
        boolean canStart = ScriptEngine.submitToGameThread(() ->
                activeMenu() == menu && MC.gameMode != null && menu.getCarried().isEmpty()
                        && menu.getSlot(sourceIndex).mayPlace(stack));
        if (!canStart) return;

        boolean pickedUp = false;
        try {
            for (int i = 0; i < menu.slots.size() && remaining > 0; i++) {
                final int destIdx = i;
                int amount = ScriptEngine.submitToGameThread(() -> {
                    if (activeMenu() != menu) return 0;
                    Slot destination = menu.getSlot(destIdx);
                    if ((destination.container instanceof Inventory) == deposit) return 0;
                    return roomFor(destination, stack);
                });
                amount = Math.min(remaining, amount);
                if (amount <= 0) continue;

                if (!pickedUp) {
                    if (!clickTransferSource(menu, sourceIndex, stack, ClickType.PICKUP)) return;
                    pickedUp = ScriptEngine.submitToGameThread(() -> activeMenu() == menu && !menu.getCarried().isEmpty());
                    if (!pickedUp) return;
                }
                for (int n = 0; n < amount; n++) {
                    int carriedBefore = ScriptEngine.submitToGameThread(() ->
                            activeMenu() == menu ? menu.getCarried().getCount() : 0);
                    if (carriedBefore <= 0) break;
                    if (!clickAndWait(menu, destIdx, 1, ClickType.PICKUP)) break;
                    int carriedAfter = ScriptEngine.submitToGameThread(() ->
                            activeMenu() == menu ? menu.getCarried().getCount() : carriedBefore);
                    int placed = carriedBefore - carriedAfter;
                    if (placed <= 0) break;
                    remaining -= placed;
                }
            }
        } finally {
            if (pickedUp) {
                ensureCursorCleared(menu, sourceIndex);
            }
        }
    }

    private static int roomFor(Slot slot, ItemStack stack) {
        if (!slot.isActive() || !slot.mayPlace(stack)) return 0;
        ItemStack existing = slot.getItem();
        if (!existing.isEmpty() && !ItemStack.isSameItemSameTags(existing, stack)) return 0;
        return Math.max(0, Math.min(stack.getMaxStackSize(), slot.getMaxStackSize(stack)) - existing.getCount());
    }

    private static int countPlayerItems(ItemStack stack) {
        Inventory inventory = MC.player.getInventory();
        int count = 0;
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack existing = inventory.getItem(i);
            if (ItemStack.isSameItemSameTags(existing, stack)) count += existing.getCount();
        }
        return count;
    }

    private static int playerRoomFor(AbstractContainerMenu menu, ItemStack stack, boolean skipHotbar) {
        int capacity = 0;
        for (Slot slot : menu.slots) {
            if (isPlayerStorage(slot) && (!skipHotbar || slot.getSlotIndex() >= 9)) {
                capacity += roomFor(slot, stack);
            }
        }
        return capacity;
    }

    private static int containerRoomFor(AbstractContainerMenu menu, ItemStack stack) {
        int capacity = 0;
        for (Slot slot : menu.slots) {
            if (!(slot.container instanceof Inventory)) {
                capacity += roomFor(slot, stack);
            }
        }
        return capacity;
    }

    private static boolean isPlayerStorage(Slot slot) {
        return slot.container instanceof Inventory && slot.getSlotIndex() < 36;
    }

    private static void takeOneResultTicks(AbstractContainerMenu menu, int resultSlot) {
        try {
            if (!clickAndWait(menu, resultSlot, 0, ClickType.PICKUP)) return;
            returnCarriedToStorage(menu);
        } finally {
            ensureCursorCleared(menu, -1);
        }
    }

    private static void clickMenu(AbstractContainerMenu menu, int slot, int button, ClickType type) {
        MC.gameMode.handleInventoryMouseClick(menu.containerId, slot, button, type, MC.player);
    }

    /**
     * storeAllExcept(keepQueriesArray?) - moves all main inventory items from player into open container except hotbar and kept items.
     */
    public static Scriptable storeAllExcept(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Set<String> keeps = new HashSet<>();
        if (args.length > 0 && args[0] instanceof NativeArray arr) {
            for (int i = 0; i < arr.getLength(); i++) {
                Object v = arr.get(cx, i, arr);
                if (v != null && v != dev.latvian.mods.rhino.Undefined.instance) {
                    keeps.add(cx.toString(v).trim());
                }
            }
        }
        return transferItems(cx, thisObj,
                stack -> keeps.stream().noneMatch(query -> matchesItem(stack, query)),
                true, true, Integer.MAX_VALUE);
    }

    private static Scriptable serializeCraftResult(Context cx, Scriptable scope, boolean ok, String reason,
                                                   int crafted, String detail) {
        Scriptable res = cx.newObject(scope);
        res.put(cx, "ok", res, ok);
        res.put(cx, "reason", res, reason != null ? reason : "");
        res.put(cx, "crafted", res, crafted);
        if (detail != null && !detail.isEmpty()) {
            res.put(cx, "detail", res, detail);
        }
        return res;
    }

    private record RecipePlan(int[] sources, String reason, String detail) {}

    /**
     * craftGrid(recipeIdsArray, repeatCount?)
     * recipeIdsArray: 4 entries for 2x2 inventory crafting (slots 1..4) or 9 entries for 3x3 CraftingMenu (slots 1..9).
     * Null or "" marks an empty slot in the crafting grid.
     * Returns {@code {ok, reason, crafted, detail?}}.
     */
    public static Scriptable craftGrid(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length == 0 || !(args[0] instanceof NativeArray arr)) {
            return serializeCraftResult(cx, thisObj, false, ActionResult.INVALID_ARGUMENT, 0,
                    "craftGrid expects an array of 4 or 9 item IDs");
        }
        if (arr.getLength() != 4 && arr.getLength() != 9) {
            return serializeCraftResult(cx, thisObj, false, ActionResult.INVALID_ARGUMENT, 0,
                    "craftGrid expects exactly 4 or 9 slots");
        }
        int repeats = 1;
        if (args.length > 1 && args[1] != null && args[1] != Undefined.instance) {
            if (!(args[1] instanceof Number num) || !Double.isFinite(num.doubleValue()) || num.intValue() <= 0) {
                return serializeCraftResult(cx, thisObj, false, ActionResult.INVALID_ARGUMENT, 0,
                        "repeatCount must be a positive integer");
            }
            repeats = num.intValue();
        }
        int len = (int) arr.getLength();
        String[] recipe = new String[len];
        for (int i = 0; i < len; i++) {
            Object v = arr.get(cx, i, arr);
            String s = (v == null || v == Undefined.instance) ? "" : cx.toString(v).trim();
            if (s.isEmpty()) {
                recipe[i] = "";
            } else {
                String norm = normalizeItemId(s);
                ResourceLocation rl = ResourceLocation.tryParse(norm);
                if (rl == null || BuiltInRegistries.ITEM.getOptional(rl).isEmpty()) {
                    return serializeCraftResult(cx, thisObj, false, ActionResult.UNKNOWN_ID, 0,
                            "Unknown item id in recipe: " + s);
                }
                recipe[i] = norm;
            }
        }

        String[] openCheck = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.gameMode == null) {
                return new String[]{ActionResult.NO_WORLD, "No world loaded"};
            }
            AbstractContainerMenu m = activeMenu();
            if (m == null || isCreativePicker(m) || (len == 4 ? !(m instanceof InventoryMenu) : !(m instanceof CraftingMenu))) {
                return new String[]{ActionResult.BLOCKED,
                        len == 4 ? "Open 2x2 inventory crafting menu first" : "Open 3x3 crafting table menu first"};
            }
            return null;
        });
        if (openCheck != null) {
            return serializeCraftResult(cx, thisObj, false, openCheck[0], 0, openCheck[1]);
        }

        AbstractContainerMenu menu = ScriptEngine.submitToGameThread(InventoryApi::activeMenu);
        return executeCraftGrid(cx, thisObj, menu, recipe, repeats, null);
    }

    private static Scriptable executeCraftGrid(Context cx, Scriptable thisObj, AbstractContainerMenu menu,
                                               String[] recipe, int repeats, String expectedItem) {
        return executeCraftGrid(cx, thisObj, menu, recipe, repeats, expectedItem, null);
    }

    private static Scriptable executeCraftGrid(Context cx, Scriptable thisObj, AbstractContainerMenu menu,
                                               String[] recipe, int repeats, String expectedItem, CraftingRecipe possiblyLocked) {
        int crafted = 0;
        for (int r = 0; r < repeats; r++) {
            RecipePlan prep = prepareRecipeTicks(menu, recipe, expectedItem != null);
            if (!prep.reason().isEmpty()) {
                if (expectedItem == null) clearCraftingGridTicks(menu, recipe.length);
                return serializeCraftResult(cx, thisObj, false, prep.reason(), crafted, prep.detail());
            }
            // The result slot can be populated by a server update after the ingredient clicks.
            int result = 0;
            String failReason = ActionResult.TIMEOUT;
            String failDetail = "Crafting result did not appear within 10 ticks";
            for (int attempt = 0; attempt < 10 && result == 0; attempt++) {
                ScriptEngine.waitTicks(1);
                String status = ScriptEngine.submitToGameThread(() -> {
                    if (MC.player == null || MC.gameMode == null) return ActionResult.NO_WORLD;
                    if (activeMenu() != menu) return "blocked_closed";
                    if (!gridMatches(menu, recipe) || !menu.getCarried().isEmpty()) return "not_verified_grid";
                    ItemStack output = menu.getSlot(0).getItem();
                    if (output.isEmpty()) return "pending";
                    if (expectedItem != null && !expectedItem.equals(itemId(output))) return "wrong_output";
                    if (playerRoomFor(menu, output, false) < output.getCount()) return "blocked_space";
                    return "ready";
                });
                if ("pending".equals(status)) continue;
                if (!"ready".equals(status)) {
                    result = -1;
                    switch (status) {
                        case ActionResult.NO_WORLD -> { failReason = ActionResult.NO_WORLD; failDetail = "No world loaded"; }
                        case "blocked_closed" -> { failReason = ActionResult.BLOCKED; failDetail = "Crafting menu closed"; }
                        case "blocked_space" -> { failReason = ActionResult.BLOCKED; failDetail = "No player inventory space for output"; }
                        case "wrong_output" -> { failReason = ActionResult.NOT_VERIFIED; failDetail = "The grid produced a different item"; }
                        default -> { failReason = ActionResult.NOT_VERIFIED; failDetail = "Crafting grid or cursor changed unexpectedly"; }
                    }
                    break;
                }

                ItemStack readyOutput = ScriptEngine.submitToGameThread(() -> menu.getSlot(0).getItem().copy());
                int before = ScriptEngine.submitToGameThread(() -> countPlayerItems(readyOutput));
                takeOneResultTicks(menu, 0);
                boolean okCarried = ScriptEngine.submitToGameThread(() -> activeMenu() == menu && menu.getCarried().isEmpty());
                if (!okCarried) {
                    result = -1;
                    failReason = ActionResult.NOT_VERIFIED;
                    failDetail = "Crafted item remained on cursor";
                    break;
                }
                int after = ScriptEngine.submitToGameThread(() -> MC.player != null ? countPlayerItems(readyOutput) : before);
                int delta = after - before;
                if (delta <= 0) {
                    result = -1;
                    failReason = ActionResult.NOT_VERIFIED;
                    failDetail = "Crafted output was not added to inventory";
                    break;
                }
                clearCraftingGridTicks(menu, recipe.length);
                result = delta;
            }
            if (result <= 0) {
                boolean locked = result == 0 && possiblyLocked != null && ScriptEngine.submitToGameThread(() ->
                        activeMenu() == menu && MC.player != null && !MC.player.getRecipeBook().contains(possiblyLocked)
                                && gridMatches(menu, recipe) && matchesBookGrid(menu, possiblyLocked));
                clearCraftingGridTicks(menu, recipe.length);
                if (locked) {
                    return serializeCraftResult(cx, thisObj, false, ActionResult.BLOCKED, crafted, LOCKED_RECIPE_DETAIL);
                }
                return serializeCraftResult(cx, thisObj, false, failReason, crafted, failDetail);
            }
            crafted += result;
        }
        return serializeCraftResult(cx, thisObj, true, "", crafted, "");
    }

    private static RecipePlan planRecipeSources(AbstractContainerMenu menu, String[] recipe) {
        if (MC.player == null || MC.gameMode == null) {
            return new RecipePlan(null, ActionResult.NO_WORLD, "No world loaded");
        }
        if (activeMenu() != menu) {
            return new RecipePlan(null, ActionResult.BLOCKED, "Crafting menu closed");
        }
        if (!menu.getCarried().isEmpty()) {
            return new RecipePlan(null, ActionResult.BLOCKED, "Cursor is not empty");
        }
        if (!menu.getSlot(0).getItem().isEmpty()) {
            return new RecipePlan(null, ActionResult.BLOCKED, "Crafting output slot is not empty");
        }
        int[] sources = new int[recipe.length];
        Arrays.fill(sources, -1);
        int[] reserved = new int[menu.slots.size()];
        for (int g = 0; g < recipe.length; g++) {
            Slot target = menu.getSlot(1 + g);
            if (!target.getItem().isEmpty()) {
                return new RecipePlan(null, ActionResult.BLOCKED, "Crafting grid is not empty");
            }
            if (recipe[g].isEmpty()) continue;
            for (int i = 0; i < menu.slots.size(); i++) {
                Slot source = menu.getSlot(i);
                ItemStack stack = source.getItem();
                if (source.container instanceof Inventory && source.isActive() && source.mayPickup(MC.player)
                        && source.mayPlace(stack) && stack.getCount() > reserved[i] && target.mayPlace(stack)
                        && itemId(stack).equals(recipe[g])) {
                    sources[g] = i;
                    reserved[i]++;
                    break;
                }
            }
            if (sources[g] < 0) {
                return new RecipePlan(null, ActionResult.BLOCKED, "Missing ingredient: " + recipe[g]);
            }
        }
        return new RecipePlan(sources, "", "");
    }

    private static RecipePlan prepareRecipeTicks(AbstractContainerMenu menu, String[] recipe, boolean cleanPartialGrid) {
        RecipePlan plan = ScriptEngine.submitToGameThread(() -> planRecipeSources(menu, recipe));
        if (plan.sources() == null) return plan;
        int[] sources = plan.sources();
        int currentSource = -1;
        boolean prepared = false;
        try {
            for (int g = 0; g < sources.length; g++) {
                int source = sources[g];
                if (source < 0) continue;
                currentSource = source;
                final String expectedId = recipe[g];
                if (!clickAndWait(menu, source, 0, ClickType.PICKUP)) {
                    return new RecipePlan(null, ActionResult.BLOCKED, "Failed to pick up ingredient " + expectedId);
                }
                boolean picked = ScriptEngine.submitToGameThread(() ->
                        activeMenu() == menu && !menu.getCarried().isEmpty() && itemId(menu.getCarried()).equals(expectedId));
                if (!picked) {
                    returnCarriedToSlot(menu, source);
                    return new RecipePlan(null, ActionResult.NOT_VERIFIED, "Ingredient did not move to cursor: " + expectedId);
                }
                if (!clickAndWait(menu, 1 + g, 1, ClickType.PICKUP)) {
                    returnCarriedToSlot(menu, source);
                    return new RecipePlan(null, ActionResult.BLOCKED, "Failed to place ingredient into grid slot " + (1 + g));
                }
                boolean hasLeftover = ScriptEngine.submitToGameThread(() -> activeMenu() == menu && !menu.getCarried().isEmpty());
                if (hasLeftover) {
                    if (!returnCarriedToSlot(menu, source) && !returnCarriedToStorage(menu)) {
                        return new RecipePlan(null, ActionResult.NOT_VERIFIED, "Could not return excess ingredient from cursor");
                    }
                }
                currentSource = -1;
            }
            boolean ready = ScriptEngine.submitToGameThread(() -> activeMenu() == menu && menu.getCarried().isEmpty() && gridMatches(menu, recipe));
            if (!ready) {
                return new RecipePlan(null, ActionResult.NOT_VERIFIED, "Crafting grid state did not match recipe after placement");
            }
            prepared = true;
            return new RecipePlan(sources, "", "");
        } finally {
            ensureCursorCleared(menu, currentSource);
            if (cleanPartialGrid && !prepared) clearCraftingGridTicks(menu, recipe.length);
        }
    }

    private static boolean gridMatches(AbstractContainerMenu menu, String[] recipe) {
        for (int i = 0; i < recipe.length; i++) {
            ItemStack stack = menu.getSlot(1 + i).getItem();
            if (recipe[i].isEmpty() ? !stack.isEmpty() : stack.getCount() != 1 || !itemId(stack).equals(recipe[i])) {
                return false;
            }
        }
        return true;
    }

    private static void clearCraftingGridTicks(AbstractContainerMenu menu, int size) {
        for (int i = 1; i <= size; i++) {
            final int slotIdx = i;
            boolean needsClear = ScriptEngine.submitToGameThread(() ->
                    activeMenu() == menu && MC.gameMode != null && menu.getCarried().isEmpty() && menu.getSlot(slotIdx).hasItem());
            if (needsClear) {
                clickAndWait(menu, slotIdx, 0, ClickType.QUICK_MOVE);
            }
        }
    }

    private static String itemId(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    public static Scriptable furnaceStatus(Context cx, Scriptable scope, Object[] args, Function fn) {
        return ApiRead.read(cx, () -> {
            if (MC.player == null || MC.level == null) return ActionResult.result(cx, scope, ActionResult.NO_WORLD, "detail", "No world loaded");
            if (!(activeMenu() instanceof AbstractFurnaceMenu menu)) {
                return ActionResult.result(cx, scope, ActionResult.BLOCKED, "detail", "Open a furnace first");
            }
            Scriptable status = cx.newObject(scope);
            putFurnaceStack(cx, scope, status, menu, "input", AbstractFurnaceMenu.INGREDIENT_SLOT);
            putFurnaceStack(cx, scope, status, menu, "fuel", AbstractFurnaceMenu.FUEL_SLOT);
            putFurnaceStack(cx, scope, status, menu, "output", AbstractFurnaceMenu.RESULT_SLOT);
            status.put(cx, "cookProgress", status, menu.getBurnProgress());
            status.put(cx, "cookProgressMax", status, 24);
            status.put(cx, "lit", status, menu.isLit());
            return status;
        });
    }

    private static void putFurnaceStack(Context cx, Scriptable scope, Scriptable status,
                                       AbstractFurnaceMenu menu, String key, int slot) {
        status.put(cx, key, status, serializeStack(cx, scope, slot, menu.getSlot(slot).getItem()));
    }

    private record FurnaceMove(int source, int destination, int count, ItemStack stack) {}
    private record FurnaceLoad(AbstractFurnaceMenu menu, List<FurnaceMove> moves, String reason, String detail) {
        static FurnaceLoad rejected(String reason, String detail) {
            return new FurnaceLoad(null, List.of(), reason, detail);
        }
    }

    public static Scriptable furnaceLoad(Context cx, Scriptable scope, Object[] args, Function fn) {
        if (args.length == 0 || !(args[0] instanceof CharSequence input) || input.toString().isBlank()) {
            return furnaceLoadResult(cx, scope, ActionResult.INVALID_ARGUMENT, 0, 0, "Expected an input item id");
        }
        String inputId = registryItemId(input);
        if (inputId == null) return furnaceLoadResult(cx, scope, ActionResult.UNKNOWN_ID, 0, 0, "Unknown input item: " + input);
        int count = 1;
        if (args.length > 1 && args[1] != null && !Undefined.isUndefined(args[1])) {
            if (!ActionResult.integer(args[1]) || ((Number) args[1]).intValue() <= 0) {
                return furnaceLoadResult(cx, scope, ActionResult.INVALID_ARGUMENT, 0, 0, "Count must be a positive integer");
            }
            count = ((Number) args[1]).intValue();
        }
        String fuel = null;
        if (args.length > 2 && args[2] != null && !Undefined.isUndefined(args[2])) {
            if (!(args[2] instanceof CharSequence id) || id.toString().isBlank()) {
                return furnaceLoadResult(cx, scope, ActionResult.INVALID_ARGUMENT, 0, 0, "Expected a fuel item id");
            }
            fuel = registryItemId(id);
            if (fuel == null) return furnaceLoadResult(cx, scope, ActionResult.UNKNOWN_ID, 0, 0, "Unknown fuel item: " + id);
        }

        int fuelCount = 1;
        if (args.length > 3 && args[3] != Undefined.instance && args[3] != null) {
            if (!ActionResult.integer(args[3]) || ((Number) args[3]).intValue() <= 0) {
                return furnaceLoadResult(cx, scope, ActionResult.INVALID_ARGUMENT, 0, 0, "Fuel count must be a positive integer");
            }
            fuelCount = ((Number) args[3]).intValue();
        }
        int requested = count;
        int requestedFuel = fuelCount;
        String fuelId = fuel;
        FurnaceLoad load = ScriptEngine.submitToGameThread(() -> planFurnaceLoad(inputId, requested, fuelId, requestedFuel));
        if (!load.reason().isEmpty()) return furnaceLoadResult(cx, scope, load.reason(), 0, 0, load.detail());
        int loaded = 0;
        int fueled = 0;
        for (FurnaceMove move : load.moves()) {
            int moved = executeFurnaceMove(load.menu(), move);
            if (move.destination() == AbstractFurnaceMenu.INGREDIENT_SLOT) loaded += moved;
            else fueled += moved;
            if (moved != move.count() || !ScriptEngine.submitToGameThread(() -> activeMenu() == load.menu() && load.menu().getCarried().isEmpty())) {
                return furnaceLoadResult(cx, scope, ActionResult.NOT_VERIFIED, loaded, fueled, "Furnace or inventory changed during loading");
            }
        }
        return furnaceLoadResult(cx, scope, ActionResult.OK, loaded, fueled, null);
    }

    private static String registryItemId(CharSequence raw) {
        ResourceLocation id = ResourceLocation.tryParse(BlockIds.normalize(raw.toString()));
        return id != null && BuiltInRegistries.ITEM.getOptional(id).isPresent() ? id.toString() : null;
    }

    private static FurnaceLoad planFurnaceLoad(String input, int count, String fuel, int fuelCount) {
        if (MC.player == null || MC.level == null || MC.gameMode == null) {
            return FurnaceLoad.rejected(ActionResult.NO_WORLD, "No world loaded");
        }
        if (!(activeMenu() instanceof AbstractFurnaceMenu menu)) return FurnaceLoad.rejected(ActionResult.BLOCKED, "Open a furnace first");
        if (!menu.getCarried().isEmpty()) return FurnaceLoad.rejected(ActionResult.BLOCKED, "Cursor is not empty");

        var recipeType = switch (menu.getRecipeBookType()) {
            case BLAST_FURNACE -> RecipeType.BLASTING;
            case SMOKER -> RecipeType.SMOKING;
            default -> RecipeType.SMELTING;
        };
        List<FurnaceMove> moves = new ArrayList<>();
        int[] reserved = new int[menu.slots.size()];
        if (!planFurnaceSlot(menu, AbstractFurnaceMenu.INGREDIENT_SLOT, count, input, reserved, moves,
                stack -> MC.level.getRecipeManager().getRecipeFor(recipeType, new SimpleContainer(stack), MC.level).isPresent())) {
            return FurnaceLoad.rejected(ActionResult.BLOCKED, "Need enough smeltable input and space in the input slot");
        }
        if (fuel != null && !planFurnaceSlot(menu, AbstractFurnaceMenu.FUEL_SLOT, fuelCount, fuel, reserved, moves,
                stack -> net.minecraftforge.common.ForgeHooks.getBurnTime(stack, recipeType) > 0)) {
            return FurnaceLoad.rejected(ActionResult.BLOCKED, "Need the requested fuel and space in the fuel slot");
        }
        return new FurnaceLoad(menu, List.copyOf(moves), ActionResult.OK, null);
    }

    private static boolean planFurnaceSlot(AbstractFurnaceMenu menu, int destination, int count, String id, int[] reserved,
                                          List<FurnaceMove> moves, Predicate<ItemStack> allowed) {
        Slot target = menu.getSlot(destination);
        ItemStack expected = target.getItem();
        int remaining = count;
        for (Slot slot : menu.slots) {
            ItemStack stack = slot.getItem();
            if (!isPlayerStorage(slot) || stack.isEmpty() || !itemId(stack).equals(id) || !slot.mayPickup(MC.player)
                    || !allowed.test(stack) || roomFor(target, stack) < count) continue;
            if (!expected.isEmpty() && !ItemStack.isSameItemSameTags(expected, stack)) continue;
            int amount = Math.min(remaining, stack.getCount() - reserved[slot.index]);
            if (amount <= 0) continue;
            expected = stack;
            reserved[slot.index] += amount;
            moves.add(new FurnaceMove(slot.index, destination, amount, stack.copy()));
            remaining -= amount;
            if (remaining == 0) return true;
        }
        return false;
    }

    private static int executeFurnaceMove(AbstractFurnaceMenu menu, FurnaceMove move) {
        boolean picked = ScriptEngine.submitToGameThread(() -> {
            if (activeMenu() != menu || MC.gameMode == null || !menu.getCarried().isEmpty()) return false;
            ItemStack source = menu.getSlot(move.source()).getItem();
            if (!ItemStack.isSameItemSameTags(source, move.stack()) || source.getCount() < move.count()) return false;
            MC.gameMode.handleInventoryMouseClick(menu.containerId, move.source(), 0, ClickType.PICKUP, MC.player);
            return true;
        });
        if (!picked) return 0;
        try {
            ScriptEngine.waitTicks(1);
            int moved = 0;
            while (moved < move.count()) {
                int remaining = move.count() - moved;
                int cleared = ScriptEngine.submitToGameThread(() -> {
                    if (activeMenu() != menu || MC.gameMode == null) return 0;
                    ItemStack carried = menu.getCarried();
                    if (!ItemStack.isSameItemSameTags(carried, move.stack()) || roomFor(menu.getSlot(move.destination()), carried) < remaining) return 0;
                    int before = carried.getCount();
                    MC.gameMode.handleInventoryMouseClick(menu.containerId, move.destination(), before <= remaining ? 0 : 1,
                            ClickType.PICKUP, MC.player);
                    return before - menu.getCarried().getCount();
                });
                if (cleared <= 0) break;
                moved += cleared;
                ScriptEngine.waitTicks(1);
            }
            return moved;
        } finally {
            if (!returnCarriedToSlot(menu, move.source())) ensureCursorCleared(menu, move.source());
        }
    }

    private static Scriptable furnaceLoadResult(Context cx, Scriptable scope, String reason, int loaded, int fueled, String detail) {
        return ActionResult.result(cx, scope, reason, "loaded", loaded, "fueled", fueled, "detail", detail == null ? "" : detail);
    }

    private record FurnaceOutput(AbstractFurnaceMenu menu, ItemStack stack, int before, String reason) {}

    public static Scriptable furnaceTake(Context cx, Scriptable scope, Object[] args, Function fn) {
        FurnaceOutput output = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.level == null || MC.gameMode == null) return new FurnaceOutput(null, ItemStack.EMPTY, 0, ActionResult.NO_WORLD);
            if (!(activeMenu() instanceof AbstractFurnaceMenu menu)) {
                return new FurnaceOutput(null, ItemStack.EMPTY, 0, ActionResult.BLOCKED);
            }
            if (!menu.getCarried().isEmpty()) return new FurnaceOutput(menu, ItemStack.EMPTY, 0, ActionResult.BLOCKED);
            ItemStack stack = menu.getSlot(AbstractFurnaceMenu.RESULT_SLOT).getItem().copy();
            if (stack.isEmpty()) return new FurnaceOutput(menu, stack, 0, ActionResult.OK);
            int before = countPlayerItems(stack);
            if (playerRoomFor(menu, stack, false) == 0) return new FurnaceOutput(menu, stack, before, ActionResult.BLOCKED);
            MC.gameMode.handleInventoryMouseClick(menu.containerId, AbstractFurnaceMenu.RESULT_SLOT, 0, ClickType.QUICK_MOVE, MC.player);
            return new FurnaceOutput(menu, stack, before, ActionResult.OK);
        });
        if (!output.reason().isEmpty() || output.stack().isEmpty()) return ActionResult.result(cx, scope, output.reason(), "taken", 0, "detail", ActionResult.BLOCKED.equals(output.reason()) ? (output.menu() == null ? "Open a furnace first" : "Clear the cursor or make room in inventory") : "");
        ScriptEngine.waitTicks(1);
        int taken = ScriptEngine.submitToGameThread(() -> activeMenu() != output.menu() ? 0 : countPlayerItems(output.stack()) - output.before());
        return ActionResult.result(cx, scope, ActionResult.verified(taken > 0), "taken", Math.max(0, taken), "id", itemId(output.stack()));
    }

    public static Scriptable craft(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return craftGrid(cx, thisObj, args, funObj);
    }

    private static final String RECIPE_BOOK = "recipe_book";
    private static final String CRAFTING_GRID = "grid";
    private static final String LOCKED_RECIPE_DETAIL = "recipe not unlocked";

    private record RecipeMatch(CraftingRecipe recipe, RecipeIngredients.Match grid, List<RecipeIngredients.Missing> missing) {}

    private record RecipeChoice(AbstractContainerMenu menu, RecipeMatch match, String reason, String detail,
                                List<RecipeIngredients.Step> steps) {
        RecipeChoice(AbstractContainerMenu menu, RecipeMatch match, String reason, String detail) {
            this(menu, match, reason, detail, List.of());
        }
    }

    public static Scriptable craftRecipe(Context cx, Scriptable scope, Object[] args, Function fn) {
        if (args.length == 0 || !(args[0] instanceof CharSequence itemId) || itemId.toString().isBlank()) {
            return recipeResult(cx, scope, ActionResult.INVALID_ARGUMENT, 0, List.of(), "Expected an item id");
        }
        ResourceLocation id = ResourceLocation.tryParse(BlockIds.normalize(itemId.toString()));
        if (id == null || BuiltInRegistries.ITEM.getOptional(id).isEmpty()) {
            return recipeResult(cx, scope, ActionResult.UNKNOWN_ID, 0, List.of(), "Unknown item id: " + itemId);
        }
        int count = 1;
        if (args.length > 1 && args[1] != null && !Undefined.isUndefined(args[1])) {
            if (!ActionResult.integer(args[1]) || ((Number) args[1]).intValue() <= 0) {
                return recipeResult(cx, scope, ActionResult.INVALID_ARGUMENT, 0, List.of(), "Count must be a positive integer");
            }
            count = ((Number) args[1]).intValue();
        }
        boolean autoIntermediate = args.length > 2 && Boolean.TRUE.equals(args[2]);
        if (args.length > 2 && args[2] != null && !Undefined.isUndefined(args[2]) && !(args[2] instanceof Boolean)) {
            return recipeResult(cx, scope, ActionResult.INVALID_ARGUMENT, 0, List.of(), "autoIntermediate must be a boolean");
        }
        Boolean limitedCrafting = limitedCrafting();
        long crafted = 0;
        String via = null;
        while (crafted < count) {
            RecipeChoice choice = ScriptEngine.submitToGameThread(() -> chooseRecipe(id.toString(), autoIntermediate, Boolean.TRUE.equals(limitedCrafting)));
            var missing = choice.match() == null ? List.<RecipeIngredients.Missing>of() : choice.match().missing();
            if (!choice.reason().isEmpty()) return recipeResult(cx, scope, choice.reason(), crafted, missing, choice.detail(), via);
            var steps = choice.steps().isEmpty()
                    ? List.of(new RecipeIngredients.Step(choice.match().recipe().getId().toString(), id.toString(), choice.match().grid().grid())) : choice.steps();
            for (int i = 0; i < steps.size(); i++) {
                var step = steps.get(i);
                RecipeAccess access = ScriptEngine.submitToGameThread(() -> recipeAccess(choice.menu(), step.recipeId()));
                if (access == null) {
                    return recipeResult(cx, scope, ActionResult.NOT_VERIFIED, crafted, List.of(), "Crafting menu or recipe changed", via);
                }
                if (Boolean.TRUE.equals(limitedCrafting) && !access.unlocked()) {
                    return recipeResult(cx, scope, ActionResult.BLOCKED, crafted, List.of(), LOCKED_RECIPE_DETAIL, via);
                }
                Scriptable batch = access.unlocked() ? craftFromBook(cx, scope, choice.menu(), access.recipe(), step) : null;
                via = batch == null ? CRAFTING_GRID : RECIPE_BOOK;
                if (batch == null) {
                    boolean inferLocked = limitedCrafting == null && !access.unlocked() && access.outputEnabled();
                    batch = executeCraftGrid(cx, scope, choice.menu(), step.grid(), 1, step.output(), inferLocked ? access.recipe() : null);
                }
                if (i == steps.size() - 1) crafted += ((Number) batch.get(cx, "crafted", batch)).longValue();
                if (!Boolean.TRUE.equals(batch.get(cx, "ok", batch))) {
                    Object detail = batch.get(cx, "detail", batch);
                    return recipeResult(cx, scope, cx.toString(batch.get(cx, "reason", batch)), crafted, List.of(),
                            detail == Scriptable.NOT_FOUND ? null : cx.toString(detail), via);
                }
            }
        }
        return recipeResult(cx, scope, ActionResult.OK, crafted, List.of(), null, via);
    }

    private static Boolean limitedCrafting() {
        var server = ScriptEngine.submitToGameThread(MC::getSingleplayerServer);
        if (server == null) {
            return ScriptEngine.submitToGameThread(() -> MC.level != null
                    && MC.level.getGameRules().getBoolean(GameRules.RULE_LIMITED_CRAFTING) ? Boolean.TRUE : null);
        }
        var query = server.submit(() -> server.getGameRules().getBoolean(GameRules.RULE_LIMITED_CRAFTING));
        for (int i = 0; i < 10 && !query.isDone(); i++) ScriptEngine.waitTicks(1);
        return query.getNow(null);
    }

    private record RecipeAccess(CraftingRecipe recipe, boolean unlocked, boolean outputEnabled) {}

    private static RecipeAccess recipeAccess(AbstractContainerMenu menu, String id) {
        if (MC.level == null || MC.player == null || activeMenu() != menu) return null;
        ResourceLocation key = ResourceLocation.tryParse(id);
        if (key == null || !(MC.level.getRecipeManager().byKey(key).orElse(null) instanceof CraftingRecipe recipe)) return null;
        return new RecipeAccess(recipe, MC.player.getRecipeBook().contains(recipe),
                recipe.getResultItem(MC.level.registryAccess()).isItemEnabled(MC.level.enabledFeatures()));
    }

    private record BookOutput(ItemStack stack, int before, String reason, String detail) {}

    private static Scriptable craftFromBook(Context cx, Scriptable scope, AbstractContainerMenu menu,
                                             CraftingRecipe recipe, RecipeIngredients.Step step) {
        if (!(menu instanceof RecipeBookMenu<?> book) || book.getResultSlotIndex() != 0) return null;
        boolean sent = ScriptEngine.submitToGameThread(() -> {
            if (activeMenu() != menu || MC.getConnection() == null || !MC.player.getRecipeBook().contains(recipe)
                    || craftingGridProblem(menu, step.grid().length) != null) return false;
            // One packet per batch keeps count semantics and avoids leaving a shift-filled grid behind.
            MC.getConnection().send(new ServerboundPlaceRecipePacket(menu.containerId, recipe, false));
            return true;
        });
        if (!sent) return null;
        ScriptEngine.waitTicks(2);
        for (int tick = 0; tick <= 8; tick++) {
            BookOutput output = ScriptEngine.submitToGameThread(() -> takeBookOutput(menu, recipe, step.output()));
            if (output != null) {
                if (!output.reason().isEmpty()) {
                    if (ActionResult.BLOCKED.equals(output.reason()) && output.stack() != null) {
                        clearCraftingGridTicks(menu, step.grid().length);
                    }
                    return serializeCraftResult(cx, scope, false, output.reason(), 0, output.detail());
                }
                ScriptEngine.waitTicks(1);
                int moved = ScriptEngine.submitToGameThread(() -> activeMenu() == menu
                        ? countPlayerItems(output.stack()) - output.before() : 0);
                if (moved <= 0) return serializeCraftResult(cx, scope, false, ActionResult.NOT_VERIFIED, 0, "Recipe book output was not added to inventory");
                clearCraftingGridTicks(menu, step.grid().length);
                return serializeCraftResult(cx, scope, true, ActionResult.OK, moved, null);
            }
            if (tick < 8) ScriptEngine.waitTicks(1);
        }
        // The fallback checks that the grid is still empty before moving anything.
        return null;
    }

    private static BookOutput takeBookOutput(AbstractContainerMenu menu, CraftingRecipe recipe, String expected) {
        if (MC.player == null || MC.gameMode == null) return new BookOutput(null, 0, ActionResult.NO_WORLD, "No world loaded");
        if (activeMenu() != menu) return new BookOutput(null, 0, ActionResult.BLOCKED, "Crafting menu closed");
        if (!menu.getCarried().isEmpty()) return new BookOutput(null, 0, ActionResult.NOT_VERIFIED, "Cursor changed during recipe placement");
        ItemStack output = menu.getSlot(0).getItem().copy();
        if (output.isEmpty()) return null;
        if (!expected.equals(itemId(output)) || !matchesBookGrid(menu, recipe)) {
            return new BookOutput(null, 0, ActionResult.NOT_VERIFIED, "The recipe book grid produced a different recipe");
        }
        if (playerRoomFor(menu, output, false) < output.getCount()) {
            return new BookOutput(output, 0, ActionResult.BLOCKED, "No player inventory space for output");
        }
        int before = countPlayerItems(output);
        MC.gameMode.handleInventoryMouseClick(menu.containerId, 0, 0, ClickType.QUICK_MOVE, MC.player);
        return new BookOutput(output, before, ActionResult.OK, null);
    }

    private static boolean matchesBookGrid(AbstractContainerMenu menu, CraftingRecipe recipe) {
        if (menu instanceof InventoryMenu inventory) return inventory.recipeMatches(recipe);
        return menu instanceof CraftingMenu table && table.recipeMatches(recipe);
    }

    private static RecipeChoice chooseRecipe(String item, boolean autoIntermediate, boolean limitedCrafting) {
        if (MC.player == null || MC.level == null || MC.gameMode == null) {
            return new RecipeChoice(null, null, ActionResult.NO_WORLD, "No world loaded");
        }
        AbstractContainerMenu menu = activeMenu();
        int size = menu instanceof CraftingMenu ? 3 : 2;
        Map<String, Integer> available = recipeSupplies(menu);
        StackedContents contents = new StackedContents();
        MC.player.getInventory().fillStackedContents(contents);
        if (menu instanceof RecipeBookMenu<?> book) book.fillCraftSlotsStackedContents(contents);
        var all = craftingRecipes();
        var recipes = all.stream().filter(recipe -> item.equals(recipeOutput(recipe))).toList();
        if (limitedCrafting) {
            if (!recipes.isEmpty() && recipes.stream().noneMatch(MC.player.getRecipeBook()::contains)) {
                return new RecipeChoice(menu, null, ActionResult.BLOCKED, LOCKED_RECIPE_DETAIL);
            }
            all = all.stream().filter(MC.player.getRecipeBook()::contains).toList();
            recipes = recipes.stream().filter(MC.player.getRecipeBook()::contains).toList();
        }
        RecipeMatch best = bestRecipe(recipes, size, available, contents);
        boolean craftingMenu = (menu instanceof InventoryMenu || menu instanceof CraftingMenu) && !isCreativePicker(menu);
        if (autoIntermediate && craftingMenu && best != null && !best.grid().missing().isEmpty()) {
            String unsafe = craftingGridProblem(menu, size * size);
            if (unsafe != null) return new RecipeChoice(menu, best, ActionResult.BLOCKED, unsafe);
            Map<String, List<RecipeIngredients.Recipe>> sources = new HashMap<>();
            for (CraftingRecipe recipe : all) {
                ItemStack output = recipe.getResultItem(MC.level.registryAccess());
                if (recipe.canCraftInDimensions(size, size) && (output.is(ItemTags.PLANKS) || output.is(Items.STICK))) {
                    var model = describeRecipe(recipe, size);
                    sources.computeIfAbsent(model.output(), key -> new java.util.ArrayList<>()).add(model);
                }
            }
            var targets = recipes.stream().filter(recipe -> recipe.canCraftInDimensions(size, size))
                    .map(recipe -> describeRecipe(recipe, size)).toList();
            var steps = RecipeIngredients.plan(targets, available, sources);
            if (!steps.isEmpty()) return new RecipeChoice(menu, null, ActionResult.OK, null, steps);
        }
        if (size == 2 && (best == null || !best.grid().missing().isEmpty())) {
            var tableOnly = recipes.stream().filter(recipe -> !recipe.canCraftInDimensions(2, 2)).toList();
            var tableRecipe = bestRecipe(tableOnly, 3, available, contents);
            if (tableRecipe != null && (best == null || tableRecipe.grid().missing().isEmpty())) {
                return new RecipeChoice(menu, tableRecipe, ActionResult.BLOCKED, "need 3x3 crafting table");
            }
        }
        if (best == null) return new RecipeChoice(menu, null, ActionResult.BLOCKED, "No supported crafting recipe for " + item);
        if (!craftingMenu) {
            return new RecipeChoice(menu, best, ActionResult.BLOCKED, "Open the player inventory or crafting table");
        }
        String unsafe = craftingGridProblem(menu, size * size);
        if (unsafe != null) return new RecipeChoice(menu, best, ActionResult.BLOCKED, unsafe);
        if (!best.grid().missing().isEmpty()) return new RecipeChoice(menu, best, ActionResult.BLOCKED, "Missing ingredients");
        return new RecipeChoice(menu, best, ActionResult.OK, null);
    }

    private static String craftingGridProblem(AbstractContainerMenu menu, int cells) {
        if (!menu.getCarried().isEmpty()) return "Cursor is not empty";
        for (int i = 0; i <= cells; i++) {
            if (menu.getSlot(i).hasItem()) return "Crafting grid is not empty";
        }
        return null;
    }

    private static Map<String, Integer> recipeSupplies(AbstractContainerMenu menu) {
        Map<String, Integer> supplies = new HashMap<>();
        for (Slot slot : menu.slots) {
            ItemStack stack = slot.getItem();
            if (slot.container instanceof Inventory && slot.isActive() && slot.mayPickup(MC.player)
                    && slot.mayPlace(stack) && !stack.isEmpty()) supplies.merge(itemId(stack), stack.getCount(), Integer::sum);
        }
        return supplies;
    }

    private static List<CraftingRecipe> craftingRecipes() {
        return MC.level.getRecipeManager().getAllRecipesFor(RecipeType.CRAFTING).stream()
                .filter(recipe -> (recipe instanceof ShapedRecipe || recipe instanceof ShapelessRecipe)
                        && recipe.getIngredients().stream().allMatch(Ingredient::isVanilla))
                .sorted(Comparator.comparing(recipe -> recipe.getId().toString())).toList();
    }

    private static String recipeOutput(CraftingRecipe recipe) {
        return itemId(recipe.getResultItem(MC.level.registryAccess()));
    }

    private static RecipeIngredients.Recipe describeRecipe(CraftingRecipe recipe, int size) {
        int width = recipe instanceof ShapedRecipe shaped ? shaped.getWidth() : size;
        var ingredients = recipe.getIngredients();
        var grid = new RecipeIngredients.Ingredient[size * size];
        for (int i = 0; i < ingredients.size(); i++) {
            Ingredient ingredient = ingredients.get(i);
            if (!ingredient.isEmpty()) grid[RecipeIngredients.gridIndex(i, width, size)] = describeIngredient(ingredient);
        }
        var output = recipe.getResultItem(MC.level.registryAccess());
        return new RecipeIngredients.Recipe(recipe.getId().toString(), itemId(output), output.getCount(), grid);
    }

    private static RecipeMatch bestRecipe(List<CraftingRecipe> recipes, int size, Map<String, Integer> supplies, StackedContents contents) {
        RecipeMatch best = null;
        int fewestMissing = Integer.MAX_VALUE;
        var ordered = recipes.stream().sorted(Comparator.comparing(recipe -> !MC.player.getRecipeBook().contains(recipe))).toList();
        for (CraftingRecipe recipe : ordered) {
            if (!recipe.canCraftInDimensions(size, size)) continue;
            var model = describeRecipe(recipe, size);
            var grid = RecipeIngredients.match(model.grid(), supplies);
            var missingEntries = bookMissing(recipe, contents, model.grid(), size);
            var match = new RecipeMatch(recipe, grid, missingEntries);
            if (grid.missing().isEmpty()) return match;
            int missing = missingEntries.stream().mapToInt(entry -> entry.need() - entry.have()).sum();
            if (missing < fewestMissing) {
                best = match;
                fewestMissing = missing;
            }
        }
        return best;
    }

    private static List<RecipeIngredients.Missing> bookMissing(CraftingRecipe recipe, StackedContents contents,
                                                                RecipeIngredients.Ingredient[] grid, int size) {
        if (contents.canCraft(recipe, null)) return List.of();
        // Find a maximal set of jointly craftable cells with the vanilla matcher. Individual counts
        // would spend the same item twice when a tag and an exact ingredient overlap.
        NonNullList<Ingredient> subset = NonNullList.create();
        boolean[] supplied = new boolean[grid.length];
        int width = recipe instanceof ShapedRecipe shaped ? shaped.getWidth() : size;
        for (int i = 0; i < recipe.getIngredients().size(); i++) {
            Ingredient ingredient = recipe.getIngredients().get(i);
            if (ingredient.isEmpty()) continue;
            subset.add(ingredient);
            var partial = new ShapelessRecipe(recipe.getId(), "", CraftingBookCategory.MISC, ItemStack.EMPTY, subset);
            if (contents.canCraft(partial, null)) supplied[RecipeIngredients.gridIndex(i, width, size)] = true;
            else subset.remove(subset.size() - 1);
        }
        return RecipeIngredients.missing(grid, supplied);
    }

    private static RecipeIngredients.Ingredient describeIngredient(Ingredient ingredient) {
        List<String> items = Arrays.stream(ingredient.getItems()).map(InventoryApi::itemId).distinct().sorted().toList();
        var json = ingredient.toJson();
        if (json.isJsonObject() && json.getAsJsonObject().has("tag")) {
            return new RecipeIngredients.Ingredient(json.getAsJsonObject().get("tag").getAsString(), true, items);
        }
        return new RecipeIngredients.Ingredient(items.isEmpty() ? "minecraft:air" : items.get(0), false, items);
    }

    private static Scriptable recipeResult(Context cx, Scriptable scope, String reason, long crafted,
                                           List<RecipeIngredients.Missing> missing, String detail) {
        return recipeResult(cx, scope, reason, crafted, missing, detail, null);
    }

    private static Scriptable recipeResult(Context cx, Scriptable scope, String reason, long crafted,
                                           List<RecipeIngredients.Missing> missing, String detail, String via) {
        NativeArray entries = (NativeArray) cx.newArray(scope, 0);
        for (int i = 0; i < missing.size(); i++) {
            var entry = missing.get(i);
            Scriptable value = cx.newObject(scope);
            value.put(cx, entry.tag() ? "tag" : "id", value, entry.reference());
            value.put(cx, "need", value, entry.need());
            value.put(cx, "have", value, entry.have());
            entries.put(cx, i, entries, value);
        }
        return detail == null ? ActionResult.result(cx, scope, reason, "crafted", crafted, "missing", entries, "via", via)
                : ActionResult.result(cx, scope, reason, "crafted", crafted, "missing", entries, "via", via, "detail", detail);
    }
}
