package com.neurobridge.api;

import com.neurobridge.script.ScriptEngine;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.Function;
import dev.latvian.mods.rhino.NativeArray;
import dev.latvian.mods.rhino.Scriptable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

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
            // Hotbar & tools
            "selectHotbar", "getSelectedSlot", "selectBestTool", "refillSlot", "equipOffhand",
            // Player inventory queries
            "getItemInSlot", "getItemInHand", "getItemOffhand", "getAllItems",
            "hasItem", "countItem", "findSlot", "findSlots", "findBestFood",
            // Active container menu (chest, furnace, inventory, crafting table, etc.)
            "getContainerType", "getContainerSize", "getContainerItem", "getContainerAllItems",
            "clickSlot", "clickSlotRight", "quickMove", "quickMoveItem",
            "moveItem", "moveSlot", "swapSlots", "dropSlot",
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

    public static int findSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return -1;
            Inventory inv = MC.player.getInventory();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                if (matchesItem(inv.getItem(i), query)) {
                    return i;
                }
            }
            return -1;
        });
    }

    public static Scriptable findSlots(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        return ScriptEngine.submitToGameThread(() -> {
            NativeArray arr = (NativeArray) cx.newArray(thisObj, 0);
            if (MC.player == null) return arr;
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
            var key = BuiltInRegistries.MENU.getKey(m.getType());
            return key != null ? key.toString() : m.getClass().getSimpleName();
        });
    }

    public static int getContainerSize(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            return m != null ? m.slots.size() : 0;
        });
    }

    public static Scriptable getContainerItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int slot = ((Number) args[0]).intValue();
        return ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            if (m == null || slot < 0 || slot >= m.slots.size()) return null;
            return serializeStack(cx, thisObj, slot, m.getSlot(slot).getItem());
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
                    o.put(cx, "isPlayerInv", o, sl.container instanceof Inventory);
                    arr.put(cx, idx++, arr, o);
                }
            }
            return arr;
        });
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

    public static boolean clickSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int slot = ((Number) args[0]).intValue();
        int button = args.length > 1 ? ((Number) args[1]).intValue() : 0;
        ClickType type = args.length > 2 ? parseClickType(cx.toString(args[2])) : ClickType.PICKUP;
        boolean ok = ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            if (m == null || MC.gameMode == null || MC.player == null) return false;
            if (slot < 0 && slot != -999) return false;
            if (slot >= m.slots.size()) return false;
            MC.gameMode.handleInventoryMouseClick(m.containerId, slot, button, type, MC.player);
            return true;
        });
        if (ok) ScriptEngine.waitTicks(1);
        return ok;
    }

    public static boolean clickSlotRight(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int slot = ((Number) args[0]).intValue();
        return clickSlot(cx, thisObj, new Object[]{slot, 1, "PICKUP"}, funObj);
    }

    public static boolean quickMove(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int slot = ((Number) args[0]).intValue();
        return clickSlot(cx, thisObj, new Object[]{slot, 0, "QUICK_MOVE"}, funObj);
    }

    public static boolean quickMoveItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return quickMove(cx, thisObj, args, funObj);
    }

    public static boolean dropSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int slot = ((Number) args[0]).intValue();
        boolean all = args.length > 1 && cx.toBoolean(args[1]);
        return clickSlot(cx, thisObj, new Object[]{slot, all ? 1 : 0, "THROW"}, funObj);
    }

    public static boolean moveSlot(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        int from = ((Number) args[0]).intValue();
        int to = ((Number) args[1]).intValue();
        if (!clickSlot(cx, thisObj, new Object[]{from, 0, "PICKUP"}, funObj)) return false;
        if (!clickSlot(cx, thisObj, new Object[]{to, 0, "PICKUP"}, funObj)) return false;
        // If swap left an item on cursor, put it back in `from`
        boolean hasCarried = ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            return m != null && !m.getCarried().isEmpty();
        });
        if (hasCarried) {
            clickSlot(cx, thisObj, new Object[]{from, 0, "PICKUP"}, funObj);
        }
        return true;
    }

    public static boolean moveItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return moveSlot(cx, thisObj, args, funObj);
    }

    public static boolean swapSlots(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return moveSlot(cx, thisObj, args, funObj);
    }

    public static int depositItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        int limit = args.length > 1 ? ((Number) args[1]).intValue() : Integer.MAX_VALUE;
        int moved = 0;
        while (moved < limit) {
            int slot = ScriptEngine.submitToGameThread(() -> {
                AbstractContainerMenu m = activeMenu();
                if (m == null || m == MC.player.inventoryMenu) return -1;
                for (int i = 0; i < m.slots.size(); i++) {
                    Slot s = m.slots.get(i);
                    if (s.container instanceof Inventory && matchesItem(s.getItem(), query)) {
                        return i;
                    }
                }
                return -1;
            });
            if (slot < 0) break;
            int cnt = ScriptEngine.submitToGameThread(() -> activeMenu().getSlot(slot).getItem().getCount());
            if (!quickMove(cx, thisObj, new Object[]{slot}, funObj)) break;
            moved += cnt;
        }
        return moved;
    }

    public static int withdrawItem(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        String query = cx.toString(args[0]);
        int limit = args.length > 1 ? ((Number) args[1]).intValue() : Integer.MAX_VALUE;
        int moved = 0;
        while (moved < limit) {
            int slot = ScriptEngine.submitToGameThread(() -> {
                AbstractContainerMenu m = activeMenu();
                if (m == null || m == MC.player.inventoryMenu) return -1;
                for (int i = 0; i < m.slots.size(); i++) {
                    Slot s = m.slots.get(i);
                    if (!(s.container instanceof Inventory) && matchesItem(s.getItem(), query)) {
                        return i;
                    }
                }
                return -1;
            });
            if (slot < 0) break;
            int cnt = ScriptEngine.submitToGameThread(() -> activeMenu().getSlot(slot).getItem().getCount());
            if (!quickMove(cx, thisObj, new Object[]{slot}, funObj)) break;
            moved += cnt;
        }
        return moved;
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
        int moved = 0;
        for (int guard = 0; guard < 54; guard++) {
            int slot = ScriptEngine.submitToGameThread(() -> {
                AbstractContainerMenu m = activeMenu();
                if (m == null || m == MC.player.inventoryMenu) return -1;
                for (int i = 0; i < m.slots.size(); i++) {
                    Slot s = m.slots.get(i);
                    if (!(s.container instanceof Inventory) || s.getItem().isEmpty()) continue;
                    // Skip hotbar slots (Inventory 0..8) by default
                    if (s.getSlotIndex() < 9) continue;
                    boolean keep = false;
                    for (String q : keeps) {
                        if (matchesItem(s.getItem(), q)) {
                            keep = true;
                            break;
                        }
                    }
                    if (!keep) return i;
                }
                return -1;
            });
            if (slot < 0) break;
            int cnt = ScriptEngine.submitToGameThread(() -> activeMenu().getSlot(slot).getItem().getCount());
            if (!quickMove(cx, thisObj, new Object[]{slot}, funObj)) break;
            moved += cnt;
        }
        return moved;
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
        int len = (int) arr.getLength();
        String[] recipe = new String[len];
        for (int i = 0; i < len; i++) {
            Object v = arr.get(cx, i, arr);
            String s = (v == null || v == dev.latvian.mods.rhino.Undefined.instance) ? "" : cx.toString(v).trim();
            recipe[i] = s.isEmpty() ? "" : normalizeItemId(s);
        }

        int crafted = 0;
        for (int r = 0; r < repeats; r++) {
            for (int g = 0; g < recipe.length; g++) {
                String needed = recipe[g];
                if (needed.isEmpty()) continue;
                int targetMenuSlot = 1 + g;
                int srcSlot = ScriptEngine.submitToGameThread(() -> {
                    AbstractContainerMenu m = activeMenu();
                    if (m == null) return -1;
                    for (int i = 0; i < m.slots.size(); i++) {
                        Slot s = m.slots.get(i);
                        if (s.container instanceof Inventory && !s.getItem().isEmpty()
                                && BuiltInRegistries.ITEM.getKey(s.getItem().getItem()).toString().equals(needed)) {
                            return i;
                        }
                    }
                    return -1;
                });
                if (srcSlot < 0) return crafted;
                if (!clickSlot(cx, thisObj, new Object[]{srcSlot, 0, "PICKUP"}, funObj)) return crafted;
                if (!clickSlot(cx, thisObj, new Object[]{targetMenuSlot, 1, "PICKUP"}, funObj)) return crafted;
                if (!clickSlot(cx, thisObj, new Object[]{srcSlot, 0, "PICKUP"}, funObj)) return crafted;
            }
            boolean hasOut = ScriptEngine.submitToGameThread(() -> {
                AbstractContainerMenu m = activeMenu();
                return m != null && !m.getSlot(0).getItem().isEmpty();
            });
            if (!hasOut) return crafted;
            int outCount = ScriptEngine.submitToGameThread(() -> activeMenu().getSlot(0).getItem().getCount());
            quickMove(cx, thisObj, new Object[]{0}, funObj);
            crafted += outCount;
        }
        return crafted;
    }

    public static int craft(Context cx, Scriptable thisObj, Object[] args, Function funObj) {
        return craftGrid(cx, thisObj, args, funObj);
    }
}
