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
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.ResultSlot;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Unified 0-based inventory, container, slot clicking, transfer, and crafting JS API ("mc.inv").
 * Player slots: 0..8 hotbar, 9..35 main inventory, 36..39 armor, 40 offhand.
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
            "hasItem", "countItem", "findSlot", "findSlots", "findBestFood",
            "toMenuSlot", "toInventorySlot",
            // Active container menu (AbstractContainerMenu indices 0..N)
            "getContainerType", "getContainerSize", "getMenuSize", "getContainerItem", "getContainerAllItems",
            "clickMenuSlot", "clickSlot", "clickSlotRight", "quickMove", "quickMoveItem",
            "moveMenuSlot", "moveItem", "moveSlot", "swapSlots", "dropSlot",
            "depositItem", "withdrawItem", "storeAllExcept",
            // Crafting in 2x2 inventory or 3x3 crafting table
            "craft", "craftGrid"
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
            obj.put(cx, "durability", obj, st.getDamageValue());
            obj.put(cx, "maxDurability", obj, st.getMaxDamage());
            obj.put(cx, "durabilityLeft", obj, st.getMaxDamage() - st.getDamageValue());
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

    public static int toMenuSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int invSlot = ((Number) args[0]).intValue();
        return ScriptEngine.submitToGameThread(() -> playerInvSlotToMenuSlot(activeMenu(), invSlot));
    }

    public static int toInventorySlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int menuSlot = ((Number) args[0]).intValue();
        return ScriptEngine.submitToGameThread(() -> menuSlotToPlayerInvSlot(activeMenu(), menuSlot));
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

    public static void close(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        ScriptEngine.submitToGameThread(() -> {
            if (MC.player != null) {
                MC.player.closeContainer();
            } else {
                MC.setScreen(null);
            }
        });
        ScriptEngine.waitTicks(1);
    }

    public static boolean isOpen(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.screen instanceof AbstractContainerScreen<?>);
    }

    // ==================== Creative Inventory ====================

    private record CreativePlacement(LocalPlayer player, int slot, ItemStack stack) {}

    public static boolean creativeGive(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (!hasArgument(args, 0)) return false;
        ResourceLocation id = ResourceLocation.tryParse(normalizeItemId(cx.toString(args[0]).trim()));
        if (id == null) return false;
        Object countArg = hasArgument(args, 1) ? args[1] : 1;
        if (!(countArg instanceof Number count) || !Double.isFinite(count.doubleValue())) return false;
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

            // The creative slot packet also has a server-side limit of 64.
            stack.setCount((int) Math.max(1, Math.min(count.doubleValue(), Math.min(64, stack.getMaxStackSize()))));
            int slot = requestedSlot;
            if (slot == -1) {
                slot = findCreativeSlot(player, stack);
                if (slot == -1) return null;
                stack.grow(player.getInventory().getItem(slot).getCount());
            }
            Slot target = player.inventoryMenu.getSlot(playerInvSlotToMenuSlot(slot));
            if (!target.mayPlace(stack) || stack.getCount() > target.getMaxStackSize(stack)) return null;
            writeCreativeSlot(target, stack);
            return new CreativePlacement(player, slot, stack);
        });
        if (placement == null) return false;
        ScriptEngine.waitTicks(2);
        return ScriptEngine.submitToGameThread(() -> creativePlayer() == placement.player()
                && ItemStack.matches(placement.stack(), placement.player().getInventory().getItem(placement.slot())));
    }

    public static boolean creativeClear(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        boolean singleSlot = hasArgument(args, 0);
        int slot = singleSlot ? creativeSlotArgument(args[0]) : 0;
        if (slot < 0) return false;
        int end = singleSlot ? slot + 1 : 41;
        LocalPlayer player = ScriptEngine.submitToGameThread(() -> {
            LocalPlayer creative = creativePlayer();
            if (creative == null) return null;
            for (int i = slot; i < end; i++) {
                Slot target = creative.inventoryMenu.getSlot(playerInvSlotToMenuSlot(i));
                writeCreativeSlot(target, ItemStack.EMPTY);
            }
            return creative;
        });
        if (player == null) return false;
        ScriptEngine.waitTicks(2);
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
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).isEmpty()) return i;
        }
        for (int i = 0; i < 36; i++) {
            Slot target = player.inventoryMenu.getSlot(playerInvSlotToMenuSlot(i));
            int packetRoom = 64 - target.getItem().getCount();
            if (Math.min(roomFor(target, stack), packetRoom) >= stack.getCount()) return i;
        }
        return -1;
    }

    private static void writeCreativeSlot(Slot target, ItemStack stack) {
        // Vanilla creative clicks update the local slot too. The picker suppresses
        // incoming updates for main inventory slots while its item grid is visible.
        MC.gameMode.handleCreativeModeItemAdd(stack, target.index);
        target.setByPlayer(stack.copy());
    }

    // ==================== Hotbar ====================

    public static boolean selectHotbar(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int slot = ((Number) args[0]).intValue();
        if (slot < 0 || slot >= 9) return false;
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return false;
            MC.player.getInventory().selected = slot;
            return true;
        });
    }

    public static int getSelectedSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> MC.player != null ? MC.player.getInventory().selected : 0);
    }

    // ==================== Player Inventory Queries (0-based) ====================

    public static Scriptable getItemInSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int slot = ((Number) args[0]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return null;
            Inventory inv = MC.player.getInventory();
            if (slot < 0 || slot >= inv.getContainerSize()) return null;
            return serializeStack(cx, thisObj, slot, inv.getItem(slot));
        });
    }

    public static Scriptable getItemInHand(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return null;
            return serializeStack(cx, thisObj, MC.player.getInventory().selected, MC.player.getMainHandItem());
        });
    }

    public static Scriptable getItemOffhand(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return null;
            return serializeStack(cx, thisObj, 40, MC.player.getOffhandItem());
        });
    }

    public static Scriptable getAllItems(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            NativeArray arr = (NativeArray) cx.newArray(thisObj, 0);
            if (MC.player == null) return arr;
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
            if (MC.player == null) return 0;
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

    public static Scriptable findSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return null;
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

    public static Scriptable findSlots(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        return ScriptEngine.submitToGameThread(() -> {
            NativeArray arr = (NativeArray) cx.newArray(thisObj, 0);
            if (MC.player == null) return arr;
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
            int slot = findBestFoodSlot(includeMain);
            if (slot < 0 || MC.player == null) return null;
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
        return ScriptEngine.submitToGameThread(() -> selectBestToolInternal(new BlockPos(x, y, z), minDur));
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

    public static boolean refillSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int hotbarSlot = ((Number) args[0]).intValue();
        String explicitQuery = args.length > 1 && args[1] != null && args[1] != dev.latvian.mods.rhino.Undefined.instance
                ? cx.toString(args[1]) : null;
        boolean ok = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return false;
            String q = explicitQuery;
            if (q == null || q.isEmpty()) {
                ItemStack cur = MC.player.getInventory().getItem(hotbarSlot);
                if (cur.isEmpty()) return false;
                ResourceLocation key = BuiltInRegistries.ITEM.getKey(cur.getItem());
                if (key == null) return false;
                q = key.toString();
            }
            return refillHotbarFromMain(hotbarSlot, q);
        });
        if (ok) ScriptEngine.waitTicks(1);
        return ok;
    }

    public static boolean equipOffhand(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        boolean ok = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.gameMode == null) return false;
            if (MC.player.containerMenu != MC.player.inventoryMenu) return false;
            Inventory inv = MC.player.getInventory();
            if (matchesItem(inv.getItem(40), query)) return true;
            for (int i = 0; i < 36; i++) {
                if (matchesItem(inv.getItem(i), query)) {
                    int menuSlot = playerInvSlotToMenuSlot(i);
                    if (menuSlot < 0) return false;
                    int cid = MC.player.inventoryMenu.containerId;
                    MC.gameMode.handleInventoryMouseClick(cid, menuSlot, 0, ClickType.PICKUP, MC.player);
                    MC.gameMode.handleInventoryMouseClick(cid, 45, 0, ClickType.PICKUP, MC.player);
                    if (!MC.player.inventoryMenu.getCarried().isEmpty()) {
                        MC.gameMode.handleInventoryMouseClick(cid, menuSlot, 0, ClickType.PICKUP, MC.player);
                    }
                    return true;
                }
            }
            return false;
        });
        if (ok) ScriptEngine.waitTicks(1);
        return ok;
    }

    // ==================== Container Operations ====================

    private static AbstractContainerMenu activeMenu() {
        if (MC.player == null) return null;
        return MC.player.containerMenu;
    }

    public static String getContainerType(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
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
            AbstractContainerMenu m = activeMenu();
            return m != null ? m.slots.size() : 0;
        });
    }

    public static int getContainerSize(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            if (m == null || (MC.player != null && m == MC.player.inventoryMenu)) return 0;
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
                        "Это inventory-индекс (" + n.intValue() + "), используйте toMenuSlot(" + n.intValue() + ")");
            }
            Object slotVal = ScriptableObject.getProperty(obj, "slot", cx);
            Object isPlayer = ScriptableObject.getProperty(obj, "isPlayerInv", cx);
            if (slotVal instanceof Number n && !(isPlayer instanceof Boolean)) {
                throw new IllegalArgumentException(
                        "Это inventory-индекс (" + n.intValue() + "), используйте toMenuSlot(" + n.intValue() + ")");
            }
            if (slotVal instanceof Number n) {
                return n.intValue();
            }
            throw new IllegalArgumentException("Expected menu slot index or slot object with menu field");
        }
        int slot = ((Number) arg).intValue();
        if (menu != null && MC.player != null && menu != MC.player.inventoryMenu
                && slot >= menu.slots.size() && slot <= 40) {
            throw new IllegalArgumentException(
                    "Это inventory-индекс (" + slot + "), используйте toMenuSlot(" + slot + ")");
        }
        return slot;
    }

    private static ClickType parseClickType(String typeStr) {
        if (typeStr == null) return ClickType.PICKUP;
        return switch (typeStr.toUpperCase()) {
            case "QUICK_MOVE", "SHIFT" -> ClickType.QUICK_MOVE;
            case "SWAP" -> ClickType.SWAP;
            case "CLONE" -> ClickType.CLONE;
            case "THROW", "DROP" -> ClickType.THROW;
            case "PICKUP_ALL" -> ClickType.PICKUP_ALL;
            default -> ClickType.PICKUP;
        };
    }

    public static boolean clickMenuSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Object slotArg = args[0];
        int button = args.length > 1 ? ((Number) args[1]).intValue() : 0;
        ClickType type = args.length > 2 ? parseClickType(cx.toString(args[2])) : ClickType.PICKUP;
        boolean ok = ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            if (m == null || MC.gameMode == null || MC.player == null) return false;
            int slot = resolveMenuSlotArg(cx, slotArg, m);
            if (slot < 0 && slot != -999) return false;
            if (slot >= m.slots.size()) return false;
            MC.gameMode.handleInventoryMouseClick(m.containerId, slot, button, type, MC.player);
            return true;
        });
        if (ok) ScriptEngine.waitTicks(1);
        return ok;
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

    public static boolean moveMenuSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Object fromArg = args[0];
        Object toArg = args[1];
        if (!clickMenuSlot(cx, thisObj, new Object[]{fromArg, 0, "PICKUP"}, funObj)) return false;
        if (!clickMenuSlot(cx, thisObj, new Object[]{toArg, 0, "PICKUP"}, funObj)) return false;
        // If swap left an item on cursor, put it back in `from`
        boolean hasCarried = ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            return m != null && !m.getCarried().isEmpty();
        });
        if (hasCarried) {
            clickMenuSlot(cx, thisObj, new Object[]{fromArg, 0, "PICKUP"}, funObj);
        }
        return true;
    }

    public static boolean moveSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return moveMenuSlot(cx, thisObj, args, funObj);
    }

    public static boolean moveItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return moveMenuSlot(cx, thisObj, args, funObj);
    }

    public static boolean swapSlots(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return moveMenuSlot(cx, thisObj, args, funObj);
    }

    public static int depositItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        int limit = args.length > 1 ? ((Number) args[1]).intValue() : Integer.MAX_VALUE;
        return transferItems(stack -> matchesItem(stack, query), true, false, limit);
    }

    public static int withdrawItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        int limit = args.length > 1 ? ((Number) args[1]).intValue() : Integer.MAX_VALUE;
        return transferItems(stack -> matchesItem(stack, query), false, false, limit);
    }

    private static int transferItems(Predicate<ItemStack> matches, boolean deposit,
                                     boolean skipHotbar, int limit) {
        if (limit <= 0) return 0;
        AbstractContainerMenu menu = ScriptEngine.submitToGameThread(InventoryApi::activeMenu);
        if (menu == null) return 0;
        int moved = 0;
        while (moved < limit) {
            int remaining = limit - moved;
            int batch = ScriptEngine.submitToGameThread(() -> {
                if (activeMenu() != menu || menu == MC.player.inventoryMenu || MC.gameMode == null
                        || !menu.getCarried().isEmpty()) return 0;
                for (int i = 0; i < menu.slots.size(); i++) {
                    Slot source = menu.getSlot(i);
                    ItemStack stack = source.getItem().copy();
                    if ((source.container instanceof Inventory) != deposit || stack.isEmpty()
                            || !source.isActive() || !source.mayPickup(MC.player) || !matches.test(stack)
                            || (skipHotbar && source.getSlotIndex() < 9)) continue;
                    int before = countPlayerItems(stack);
                    if (source instanceof ResultSlot) {
                        if (stack.getCount() <= remaining && playerRoomFor(menu, stack) >= stack.getCount()) {
                            takeOneResult(menu, i);
                        }
                    } else if (stack.getCount() <= remaining) {
                        clickMenu(menu, i, 0, ClickType.QUICK_MOVE);
                    } else {
                        transferPartial(menu, i, stack, deposit, remaining);
                    }
                    int change = countPlayerItems(stack) - before;
                    int transferred = deposit ? -change : change;
                    if (transferred > 0) return transferred;
                    if (!menu.getCarried().isEmpty()) return 0;
                }
                return 0;
            });
            if (batch <= 0) break;
            moved += batch;
            if (moved < limit) ScriptEngine.waitTicks(1);
        }
        return moved;
    }

    private static void transferPartial(AbstractContainerMenu menu, int sourceIndex, ItemStack stack,
                                        boolean deposit, int remaining) {
        // The unused part of the stack must be returnable to the original slot.
        if (!menu.getSlot(sourceIndex).mayPlace(stack)) return;
        boolean pickedUp = false;
        for (int i = 0; i < menu.slots.size() && remaining > 0; i++) {
            Slot destination = menu.getSlot(i);
            if ((destination.container instanceof Inventory) == deposit) continue;
            int amount = Math.min(remaining, roomFor(destination, stack));
            if (amount <= 0) continue;
            if (!pickedUp) {
                clickMenu(menu, sourceIndex, 0, ClickType.PICKUP);
                pickedUp = !menu.getCarried().isEmpty();
                if (!pickedUp) return;
            }
            for (int n = 0; n < amount && !menu.getCarried().isEmpty(); n++) {
                int carried = menu.getCarried().getCount();
                clickMenu(menu, i, 1, ClickType.PICKUP);
                int placed = carried - menu.getCarried().getCount();
                if (placed <= 0) break;
                remaining -= placed;
            }
        }
        if (pickedUp && !menu.getCarried().isEmpty()) clickMenu(menu, sourceIndex, 0, ClickType.PICKUP);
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

    private static int playerRoomFor(AbstractContainerMenu menu, ItemStack stack) {
        int capacity = 0;
        for (Slot slot : menu.slots) {
            if (isPlayerStorage(slot)) capacity += roomFor(slot, stack);
        }
        return capacity;
    }

    private static boolean isPlayerStorage(Slot slot) {
        return slot.container instanceof Inventory && slot.getSlotIndex() < 36;
    }

    private static void takeOneResult(AbstractContainerMenu menu, int resultSlot) {
        clickMenu(menu, resultSlot, 0, ClickType.PICKUP);
        for (int i = 0; i < menu.slots.size() && !menu.getCarried().isEmpty(); i++) {
            Slot slot = menu.getSlot(i);
            if (isPlayerStorage(slot) && roomFor(slot, menu.getCarried()) > 0) {
                clickMenu(menu, i, 0, ClickType.PICKUP);
            }
        }
    }

    private static void clickMenu(AbstractContainerMenu menu, int slot, int button, ClickType type) {
        MC.gameMode.handleInventoryMouseClick(menu.containerId, slot, button, type, MC.player);
    }

    /**
     * storeAllExcept(keepQueriesArray?) - moves all main inventory items from player into open container except hotbar and kept items.
     */
    public static int storeAllExcept(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        Set<String> keeps = new HashSet<>();
        if (args.length > 0 && args[0] instanceof NativeArray arr) {
            for (int i = 0; i < arr.getLength(); i++) {
                Object v = arr.get(cx, i, arr);
                if (v != null && v != dev.latvian.mods.rhino.Undefined.instance) {
                    keeps.add(cx.toString(v).trim());
                }
            }
        }
        return transferItems(stack -> keeps.stream().noneMatch(query -> matchesItem(stack, query)),
                true, true, Integer.MAX_VALUE);
    }

    /**
     * craftGrid(recipeIdsArray, repeatCount?)
     * recipeIdsArray: 4 entries for 2x2 inventory crafting (slots 1..4) or 9 entries for 3x3 CraftingMenu (slots 1..9).
     * Null or "" marks an empty slot in the crafting grid.
     */
    public static int craftGrid(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        if (args.length == 0 || !(args[0] instanceof NativeArray arr)) {
            throw new IllegalArgumentException("craftGrid expects an array of 4 or 9 item IDs");
        }
        int repeats = args.length > 1 ? Math.max(1, ((Number) args[1]).intValue()) : 1;
        if (arr.getLength() != 4 && arr.getLength() != 9) {
            throw new IllegalArgumentException("craftGrid expects exactly 4 or 9 slots");
        }
        int len = (int) arr.getLength();
        String[] recipe = new String[len];
        for (int i = 0; i < len; i++) {
            Object v = arr.get(cx, i, arr);
            String s = (v == null || v == dev.latvian.mods.rhino.Undefined.instance) ? "" : cx.toString(v).trim();
            recipe[i] = s.isEmpty() ? "" : normalizeItemId(s);
        }

        AbstractContainerMenu menu = ScriptEngine.submitToGameThread(InventoryApi::activeMenu);
        if (len == 4 ? !(menu instanceof InventoryMenu) : !(menu instanceof CraftingMenu)) return 0;
        int crafted = 0;
        for (int r = 0; r < repeats; r++) {
            if (!ScriptEngine.submitToGameThread(() -> prepareRecipe(menu, recipe))) break;
            // The result slot can be populated by a server update after the ingredient clicks.
            int result = 0;
            for (int attempt = 0; attempt < 10 && result == 0; attempt++) {
                ScriptEngine.waitTicks(1);
                result = ScriptEngine.submitToGameThread(() -> takeCraftingResult(menu, recipe));
            }
            if (result <= 0) {
                ScriptEngine.submitToGameThread(() -> {
                    if (activeMenu() == menu && MC.gameMode != null && gridMatches(menu, recipe)
                            && menu.getCarried().isEmpty()) clearCraftingGrid(menu, recipe.length);
                });
                break;
            }
            crafted += result;
        }
        return crafted;
    }

    private static boolean prepareRecipe(AbstractContainerMenu menu, String[] recipe) {
        if (activeMenu() != menu || MC.gameMode == null || !menu.getCarried().isEmpty()
                || !menu.getSlot(0).getItem().isEmpty()) return false;
        int[] sources = new int[recipe.length];
        Arrays.fill(sources, -1);
        int[] reserved = new int[menu.slots.size()];
        for (int g = 0; g < recipe.length; g++) {
            Slot target = menu.getSlot(1 + g);
            if (!target.getItem().isEmpty()) return false;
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
            if (sources[g] < 0) return false;
        }
        for (int g = 0; g < sources.length; g++) {
            int source = sources[g];
            if (source < 0) continue;
            clickMenu(menu, source, 0, ClickType.PICKUP);
            clickMenu(menu, 1 + g, 1, ClickType.PICKUP);
            if (!menu.getCarried().isEmpty()) clickMenu(menu, source, 0, ClickType.PICKUP);
        }
        return true;
    }

    // Zero means the result is still pending. Negative means the menu or recipe can no longer be used.
    private static int takeCraftingResult(AbstractContainerMenu menu, String[] recipe) {
        if (activeMenu() != menu || MC.gameMode == null || !gridMatches(menu, recipe)
                || !menu.getCarried().isEmpty()) return -1;
        ItemStack output = menu.getSlot(0).getItem().copy();
        if (output.isEmpty()) return 0;
        if (playerRoomFor(menu, output) < output.getCount()) return -1;

        int before = countPlayerItems(output);
        takeOneResult(menu, 0);
        int crafted = countPlayerItems(output) - before;
        if (crafted <= 0) return -1;
        clearCraftingGrid(menu, recipe.length);
        return crafted;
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

    private static void clearCraftingGrid(AbstractContainerMenu menu, int size) {
        for (int i = 1; i <= size; i++) {
            if (menu.getSlot(i).hasItem()) clickMenu(menu, i, 0, ClickType.QUICK_MOVE);
        }
    }

    private static String itemId(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    public static int craft(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return craftGrid(cx, thisObj, args, funObj);
    }
}
