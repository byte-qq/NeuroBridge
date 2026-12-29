package com.neurobridge.api;

import com.google.gson.JsonObject;
import com.neurobridge.combat.CombatGuard;
import com.neurobridge.combat.FoodChoice;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.mcp.FlowGuard;
import com.neurobridge.script.ScriptEngine;
import com.google.gson.JsonArray;
import com.neurobridge.script.ScriptUndefined;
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
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.ShapelessRecipe;
import net.minecraft.world.level.block.Blocks;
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


    private InventoryApi() {}

    private static JsonObject stackData(int slot, ItemStack st) {
        if (st == null || st.isEmpty()) return null;
        JsonObject obj = new JsonObject();
        var key = BuiltInRegistries.ITEM.getKey(st.getItem());
        obj.addProperty("slot", slot);
        obj.addProperty("id", key != null ? key.toString() : "minecraft:air");
        obj.addProperty("name", st.getHoverName().getString());
        obj.addProperty("count", st.getCount());
        obj.addProperty("maxStack", st.getMaxStackSize());
        if (st.getItem() instanceof net.minecraft.world.item.BlockItem) obj.addProperty("blockItem", true);
        if (st.isDamageableItem()) {
            int damage = st.getDamageValue();
            int maxDamage = st.getMaxDamage();
            obj.addProperty("damage", damage);
            obj.addProperty("maxDamage", maxDamage);
            obj.addProperty("durabilityLeft", maxDamage - damage);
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
    public static int menuIndex(int invSlot) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            return playerInvSlotToMenuSlot(activeMenu(), invSlot);
        });
    }

    /**
     * Converts a slot index in the currently active {@code AbstractContainerMenu} back to a
     * 0-based player {@code Inventory} index ({@code 0..40}), or {@code -1} for non-player container slots.
     */
    public static int inventoryIndex(int menuSlot) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            return menuSlotToPlayerInvSlot(activeMenu(), menuSlot);
        });
    }

    // ==================== Open / Close Inventory ====================

    public static boolean openInventory() {
        boolean ok = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) return false;
            MC.setScreen(new InventoryScreen(MC.player));
            return true;
        });
        if (ok) ScriptEngine.waitTicks(1);
        return ok;
    }

    public static JsonObject closeInventory() {
        ScriptEngine.submitToGameThread(() -> {
            if (MC.player != null) {
                MC.player.closeContainer();
            }
            MC.setScreen(null);
        });
        for (int tick = 0; tick < 10; tick++) {
            ScriptEngine.waitTicks(1);
            if (ScriptEngine.submitToGameThread(() -> MC.screen == null)) {
                return ActionResult.jsonResult(ActionResult.OK);
            }
        }
        var failure = ActionResult.jsonResult(ActionResult.TIMEOUT);
        failure.addProperty("detail", "Screen remained open after closing the container");
        return failure;
    }

    public static boolean inventoryOpen() {
        return ScriptEngine.submitToGameThread(() -> MC.screen instanceof AbstractContainerScreen<?>);
    }

    // ==================== Creative Inventory ====================

    private record CreativePlacement(LocalPlayer player, int slot, ItemStack stack, int requestedCount) {}

    public static boolean creativeGive(Object[] args) {
        if (!hasArgument(args, 0)) return false;
        ResourceLocation id = ResourceLocation.tryParse(normalizeItemId(String.valueOf(args[0]).trim()));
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

    public static boolean creativeClear(Object[] args) {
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
        return index < args.length && args[index] != null && args[index] != ScriptUndefined.VALUE;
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

    public static boolean selectHotbarValue(Object target) {
        if (target instanceof CharSequence itemId) {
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
        if (!(target instanceof Number value)) return false;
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

    // ==================== Player Inventory Queries (0-based) ====================

    public static JsonObject itemAt(int slot) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            var inv = MC.player.getInventory();
            return slot < 0 || slot >= inv.getContainerSize() ? null : stackData(slot, inv.getItem(slot));
        });
    }

    public static JsonObject hand(boolean offhand) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            return offhand ? stackData(40, MC.player.getOffhandItem())
                    : stackData(MC.player.getInventory().selected, MC.player.getMainHandItem());
        });
    }

    public static JsonObject bestFood(boolean includeMain) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            int slot = findBestFoodSlot(includeMain);
            return slot < 0 ? null : stackData(slot, MC.player.getInventory().getItem(slot));
        });
    }

    private static JsonObject menuData(AbstractContainerMenu menu, int index) {
        if (menu == null || index < 0 || index >= menu.slots.size()) return null;
        Slot slot = menu.getSlot(index);
        var item = stackData(index, slot.getItem());
        if (item != null) {
            item.addProperty("menu", index);
            item.addProperty("isPlayerInv", slot.container instanceof Inventory);
            if (slot.container instanceof Inventory) item.addProperty("inv", slot.getSlotIndex());
        }
        return item;
    }

    public static JsonObject menuItem(int index) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            return menuData(activeMenu(), index);
        });
    }

    public static List<JsonObject> items(boolean menuSlots) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            var inv = MC.player.getInventory();
            var menu = activeMenu();
            int size = menuSlots ? (menu == null ? 0 : menu.slots.size()) : inv.getContainerSize();
            List<JsonObject> result = new java.util.ArrayList<>();
            for (int i = 0; i < size; i++) {
                var item = menuSlots ? menuData(menu, i) : stackData(i, inv.getItem(i));
                if (item != null) result.add(item);
            }
            return List.copyOf(result);
        });
    }

    public static int countMatching(String query) {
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

    public record FoundSlot(int inv, int menu, String container) {}

    public static List<FoundSlot> matchingSlots(String query) {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            Inventory inv = MC.player.getInventory();
            var menu = activeMenu();
            List<FoundSlot> result = new java.util.ArrayList<>();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                if (matchesItem(inv.getItem(i), query))
                    result.add(new FoundSlot(i, playerInvSlotToMenuSlot(menu, i), "player"));
            }
            return List.copyOf(result);
        });
    }

    public static FoundSlot firstMatch(String query) {
        var slots = matchingSlots(query);
        return slots.isEmpty() ? null : slots.get(0);
    }

    public static int firstIndex(String query) {
        var match = firstMatch(query);
        return match == null ? -1 : match.inv();
    }

    public static List<Integer> matchingIndices(String query) {
        return matchingSlots(query).stream().map(FoundSlot::inv).toList();
    }

    /**
     * Finds the first player inventory slot matching {@code query} and returns both index spaces:
     * {@code {inv, menu, container: "player"}}, or {@code null} if not found.
     * For the legacy numeric {@code Inventory} index ({@code 0..40} or {@code -1}), use {@link #findSlotIndex}.
     */
    /**
     * Finds all player inventory slots matching {@code query} as {@code {inv, menu, container: "player"}} objects.
     */
    /**
     * Legacy numeric search returning the first matching 0-based {@code Inventory} slot ({@code 0..40}), or {@code -1}.
     */
    /**
     * Legacy numeric search returning all matching 0-based {@code Inventory} slot indices ({@code 0..40}).
     */
    /**
     * Finds the best autonomously safe food slot (0..8, or 0..35 if {@code includeMainInv} is true).
     * Shares eligibility rules with {@code CombatGuard} via {@link FoodChoice}: matches full
     * namespaced IDs, rejects reserved/effect-bearing food and raw chicken (even without effects),
     * and keeps raw meat/fish for emergency thresholds only. Ranks safe food by effective
     * nutrition + saturation with a slight hotbar preference; ties keep the lower slot index.
     * Explicit slot/item requests in {@code PlayerApi.eatSmart} bypass this selector.
     */
    public static int findBestFoodSlot(boolean includeMainInv) {
        if (MC.player == null) return -1;
        Inventory inv = MC.player.getInventory();
        int maxSlot = includeMainInv ? 36 : 9;
        int hunger = MC.player.getFoodData().getFoodLevel();
        double health = MC.player.getHealth();
        double critical = NeuroConfig.get().combatFleeHealth;
        int bestSlot = -1;
        double bestScore = -1.0;
        for (int i = 0; i < maxSlot; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty() || !st.isEdible()) continue;
            FoodProperties food = st.getItem().getFoodProperties(st, MC.player);
            if (food == null) continue;
            ResourceLocation key = BuiltInRegistries.ITEM.getKey(st.getItem());
            String id = key != null ? key.toString() : null;
            double score = FoodChoice.autoEatScore(id, food.getNutrition(), food.getSaturationModifier(),
                    !food.getEffects().isEmpty(), i, hunger, health, critical);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = i;
            }
        }
        return bestSlot;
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
    public static int selectBestTool(Object[] args) {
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

    private static JsonObject serializeRefillResult(boolean ok, String reason,
                                                    int slot, String detail, String itemId, int count) {
        JsonObject res = new JsonObject();
        res.addProperty("ok", ok);
        res.addProperty("reason", reason != null ? reason : "");
        res.addProperty("slot", slot);
        if (detail != null && !detail.isEmpty()) res.addProperty("detail", detail);
        if (itemId != null) res.addProperty("id", itemId);
        if (count >= 0) res.addProperty("count", count);
        return res;
    }

    private record RefillAttempt(boolean dispatched, String reason, String detail, String query,
                                 ItemStack beforeStack, int source, ItemStack incoming, Inventory inventory) {
        RefillAttempt(boolean dispatched, String reason, String detail, String query, ItemStack beforeStack) {
            this(dispatched, reason, detail, query, beforeStack, -1, ItemStack.EMPTY, null);
        }
    }

    public static JsonObject refillSlot(Object[] args) {
        if (args.length == 0 || !(args[0] instanceof Number slotNum)) {
            return serializeRefillResult(false, ActionResult.INVALID_ARGUMENT, -1,
                    "refillSlot requires hotbarSlot (0..8)", null, -1);
        }
        int hotbarSlot = slotNum.intValue();
        if (hotbarSlot < 0 || hotbarSlot >= 9 || hotbarSlot != slotNum.doubleValue()) {
            return serializeRefillResult(false, ActionResult.INVALID_ARGUMENT, hotbarSlot,
                    "Hotbar slot must be 0..8", null, -1);
        }
        String explicitQuery = args.length > 1 && args[1] != null && args[1] != ScriptUndefined.VALUE
                ? String.valueOf(args[1]).trim() : null;
        if (explicitQuery != null && explicitQuery.isEmpty()) {
            return serializeRefillResult(false, ActionResult.INVALID_ARGUMENT, hotbarSlot,
                    "Explicit item query cannot be empty", null, -1);
        }
        if (explicitQuery != null && isUnknownExplicitItemId(explicitQuery)) {
            return serializeRefillResult(false, ActionResult.UNKNOWN_ID, hotbarSlot,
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
            // Optional compare-and-swap. Empty string requires an empty destination.
            boolean exchange = args.length == 4 && Boolean.TRUE.equals(args[3]) && explicitQuery != null;
            if (!MC.player.inventoryMenu.getCarried().isEmpty() ||
                    (args.length > 2 && (!(args[2] instanceof CharSequence expected)
                    || (cur.isEmpty() ? !expected.isEmpty() : !itemId(cur).equals(expected.toString())
                        || (!exchange && (cur.isDamageableItem() || !(cur.getItem() instanceof net.minecraft.world.item.BlockItem))))))) {
                return new RefillAttempt(false, ActionResult.BLOCKED, "Hotbar slot changed or protected", null, ItemStack.EMPTY);
            }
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
                    ItemStack before = cur.copy(), incoming = st.copy();
                    MC.gameMode.handleInventoryMouseClick(
                            MC.player.inventoryMenu.containerId, i, hotbarSlot, ClickType.SWAP, MC.player);
                    return new RefillAttempt(true, "", "", q, before, i, incoming, inv);
                }
            }
            return new RefillAttempt(false, ActionResult.BLOCKED, "No matching item in main inventory (9..35)", q, ItemStack.EMPTY);
        });
        if (!attempt.dispatched()) {
            return serializeRefillResult(false, attempt.reason(), hotbarSlot, attempt.detail(), null, -1);
        }

        ScriptEngine.waitTicks(2);
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null) {
                return serializeRefillResult(false, ActionResult.NO_WORLD, hotbarSlot, "No world loaded", null, -1);
            }
            ItemStack after = MC.player.getInventory().getItem(hotbarSlot);
            boolean updated = MC.player.getInventory() == attempt.inventory()
                    && ItemStack.matches(attempt.incoming(), after)
                    && ItemStack.matches(attempt.beforeStack(), attempt.inventory().getItem(attempt.source()))
                    && MC.player.inventoryMenu.getCarried().isEmpty();
            if (!updated) {
                return withHandSummary(serializeRefillResult(false, ActionResult.NOT_VERIFIED, hotbarSlot,
                        "Hotbar slot did not update after SWAP", null, after.isEmpty() ? 0 : after.getCount()));
            }
            return withHandSummary(serializeRefillResult(true, "", hotbarSlot, "", itemId(after), after.getCount()));
        });
    }

    private static JsonObject withHandSummary(JsonObject res) {
        if (MC.player != null) {
            int selected = MC.player.getInventory().selected;
            res.addProperty("selectedSlot", selected);
            res.add("mainHand", stackData(selected, MC.player.getMainHandItem()));
        }
        return res;
    }

    public static boolean equipOffhand(Object[] args) {
        String query = String.valueOf(args[0]);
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

    public static String containerType() {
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

    public static int menuSize() {
        return ScriptEngine.submitToGameThread(() -> {
            requirePlayer();
            AbstractContainerMenu m = activeMenu();
            return m != null ? m.slots.size() : 0;
        });
    }

    public static int containerSize() {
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

    /**
     * Resolves an argument for {@code AbstractContainerMenu}-indexed operations.
     *
     * <p>Bare numbers are rejected because {@code 0..40} is ambiguous between player {@code Inventory}
     * indices and container/crafting menu slots. Callers must pass a slot object from {@link #findSlot},
     * {@link #findSlots}, {@link #getContainerItem}, or {@link #getContainerAllItems}, or an explicit
     * {@code {menu: index}} (for example {@code {menu: mc.inv.toMenuSlot(invSlot)}}).
     */
    private static int resolveMenuSlotArg(Object arg, AbstractContainerMenu menu) {
        if (arg instanceof java.util.Map<?,?> obj) {
            Object menuVal = obj.get("menu");
            if (menuVal instanceof Number n) {
                int idx = n.intValue();
                if (idx < 0) {
                    throw new IllegalArgumentException("Slot is not present in the active container menu (menu=" + idx + ")");
                }
                return idx;
            }
            Object invVal = obj.get("inv");
            if (invVal instanceof Number n) {
                throw new IllegalArgumentException(
                        "This is a player inventory index (" + n.intValue()
                                + "); pass {menu: mc.inv.toMenuSlot(" + n.intValue() + ")} instead");
            }
            Object slotVal = obj.get("slot");
            Object isPlayer = obj.get("isPlayerInv");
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

    private static boolean canTransfer(AbstractContainerMenu menu, Slot source, ItemStack expected) {
        return menu.getCarried().isEmpty() && source.isActive() && source.mayPickup(MC.player)
                && ItemStack.matches(expected, source.getItem());
    }

    private static boolean clickAndWait(AbstractContainerMenu menu, int slot, int button, ClickType type,
                                        Predicate<Slot> canClick) {
        return clickAndWait(menu, slot, button, type, canClick, null);
    }

    private static boolean clickAndWait(AbstractContainerMenu menu, int slot, int button, ClickType type,
                                        Predicate<Slot> canClick, CraftGate firstPickup) {
        boolean sent = ScriptEngine.submitToGameThread(() -> {
            if (activeMenu() != menu || MC.gameMode == null || MC.player == null || !MC.player.isAlive()
                    || isCreativePicker(menu) || !ScriptEngine.allowsMenuClick(menu)) return false;
            if (slot < 0 || slot >= menu.slots.size() || !canClick.test(menu.getSlot(slot))) return false;
            if (firstPickup != null) return firstPickup.dispatch(() -> clickMenu(menu, slot, button, type));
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
        // Never replay managed clicks outside the run after cancellation or a failed guard.
        if (ScriptEngine.managedClicks()) return;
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
    public static boolean clickMenuSlot(Object[] args) {
        Object slotArg = args[0];
        int button = args.length > 1 ? ((Number) args[1]).intValue() : 0;
        ClickType type = args.length > 2 ? parseClickType(String.valueOf(args[2])) : ClickType.PICKUP;
        boolean ok = ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            if (m == null || MC.gameMode == null || MC.player == null) return false;
            requireNoCreativePicker(m);
            int slot = resolveMenuSlotArg(slotArg, m);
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

    public static boolean dropCarried(Object[] args) {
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

    public static boolean clickSlot(Object[] args) {
        return clickMenuSlot(args);
    }

    public static boolean clickSlotRight(Object[] args) {
        return clickMenuSlot(new Object[]{args[0], 1, "PICKUP"});
    }

    public static boolean quickMove(Object[] args) {
        return clickMenuSlot(new Object[]{args[0], 0, "QUICK_MOVE"});
    }

    public static boolean quickMoveItem(Object[] args) {
        return quickMove(args);
    }

    public static boolean dropSlot(Object[] args) {
        boolean all = args.length > 1 && (boolean) args[1];
        return clickMenuSlot(new Object[]{args[0], all ? 1 : 0, "THROW"});
    }

    private record MovePlan(AbstractContainerMenu menu, int from, int to, ItemStack fromBefore, ItemStack toBefore) {}

    public static boolean moveMenuSlot(Object[] args) {
        Object fromArg = args[0];
        Object toArg = args[1];
        MovePlan plan = ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            if (m == null || MC.gameMode == null || MC.player == null) return null;
            requireNoCreativePicker(m);
            int from = resolveMenuSlotArg(fromArg, m);
            int to = resolveMenuSlotArg(toArg, m);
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

    public static boolean moveSlot(Object[] args) {
        return moveMenuSlot(args);
    }

    public static boolean moveItem(Object[] args) {
        return moveMenuSlot(args);
    }

    private record SwapPlan(AbstractContainerMenu menu, int slotA, int slotB, ItemStack beforeA, ItemStack beforeB,
                            int directHotbarSlot, int directOtherMenuSlot,
                            int helperHotbarMenuSlot, int helperHotbarInvSlot, int emptyScratchSlot) {}

    public static boolean swapSlots(Object[] args) {
        Object aArg = args[0];
        Object bArg = args[1];
        SwapPlan plan = ScriptEngine.submitToGameThread(() -> {
            AbstractContainerMenu m = activeMenu();
            if (m == null || MC.gameMode == null || MC.player == null) return null;
            requireNoCreativePicker(m);
            int a = resolveMenuSlotArg(aArg, m);
            int b = resolveMenuSlotArg(bArg, m);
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

    public static JsonObject depositItem(Object[] args) {
        if (args.length == 0 || args[0] == null || args[0] == ScriptUndefined.VALUE) {
            return serializeTransferResult(false, 0, ActionResult.INVALID_ARGUMENT, "depositItem requires an item query");
        }
        String query = String.valueOf(args[0]).trim();
        if (query.isEmpty()) {
            return serializeTransferResult(false, 0, ActionResult.INVALID_ARGUMENT, "Item query cannot be empty");
        }
        if (isUnknownExplicitItemId(query)) {
            return serializeTransferResult(false, 0, ActionResult.UNKNOWN_ID, "Unknown item id: " + query);
        }
        int limit = args.length > 1 ? ((Number) args[1]).intValue() : Integer.MAX_VALUE;
        return transferItems(stack -> matchesItem(stack, query), true, false, limit);
    }

    public static JsonObject withdrawItem(Object[] args) {
        if (args.length == 0 || args[0] == null || args[0] == ScriptUndefined.VALUE) {
            return serializeTransferResult(false, 0, ActionResult.INVALID_ARGUMENT, "withdrawItem requires an item query");
        }
        String query = String.valueOf(args[0]).trim();
        if (query.isEmpty()) {
            return serializeTransferResult(false, 0, ActionResult.INVALID_ARGUMENT, "Item query cannot be empty");
        }
        if (isUnknownExplicitItemId(query)) {
            return serializeTransferResult(false, 0, ActionResult.UNKNOWN_ID, "Unknown item id: " + query);
        }
        int limit = args.length > 1 ? ((Number) args[1]).intValue() : Integer.MAX_VALUE;
        return transferItems(stack -> matchesItem(stack, query), false, false, limit);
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

    /** Keep transfers pinned to the same synchronized menu used for the preflight counts. */
    public static JsonObject transferChestItem(ChestMenu expected, String id, int amount, boolean deposit,
                                               java.util.function.Supplier<String> interruption) {
        Item item = exactStoredItem(id);
        if (expected == null || amount <= 0 || !ScriptEngine.submitToGameThread(() -> activeMenu() == expected))
            return serializeTransferResult(false, 0, ActionResult.BLOCKED, "Container changed");
        return ScriptEngine.guardClicks(interruption, () ->
                transferItems(expected, stack -> stack.is(item), deposit, false, amount, !deposit, interruption));
    }

    public static JsonObject takeContainerItem(Object[] args) {
        if (args.length < 2 || !(args[0] instanceof CharSequence itemId)
                || !ActionResult.integer(args[1]) || ((Number) args[1]).intValue() <= 0) {
            return serializeTransferResult(false, 0, ActionResult.INVALID_ARGUMENT,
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
            return serializeTransferResult(false, 0, failure.reason(), failure.getMessage());
        }
        int requested = ((Number) args[1]).intValue();
        JsonObject res = transferItems(menu, stack -> stack.is(item), false, false, requested, true);
        int moved = res.has("moved") ? res.get("moved").getAsInt() : 0;
        int have = ScriptEngine.submitToGameThread(() -> MC.player == null ? 0 : MC.player.getInventory().countItem(item));
        res.addProperty("have", have);
        res.addProperty("remaining", Math.max(0, requested - moved));
        return res;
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

    private static JsonObject serializeTransferResult(boolean ok, int moved, String reason, String detail) {
        JsonObject res = new JsonObject();
        res.addProperty("ok", ok);
        res.addProperty("moved", moved);
        res.addProperty("reason", reason != null ? reason : "");
        if (detail != null && !detail.isEmpty()) {
            res.addProperty("detail", detail);
        }
        return res;
    }

    private record TransferCandidate(int slotIndex, ItemStack stack, boolean isResultSlot, int roomAvailable) {}

    private static JsonObject transferItems(Predicate<ItemStack> matches,
                                            boolean deposit, boolean skipHotbar, int limit) {
        if (limit <= 0) {
            return serializeTransferResult(false, 0, ActionResult.INVALID_ARGUMENT, "Transfer limit must be positive");
        }
        return transferItems(ScriptEngine.submitToGameThread(InventoryApi::activeMenu),
                matches, deposit, skipHotbar, limit, false);
    }

    private static JsonObject transferItems(AbstractContainerMenu menu,
                                            Predicate<ItemStack> matches, boolean deposit, boolean skipHotbar,
                                            int limit, boolean splitStacks) {
        return transferItems(menu, matches, deposit, skipHotbar, limit, splitStacks, null);
    }

    private static JsonObject transferItems(AbstractContainerMenu menu, Predicate<ItemStack> matches,
                                            boolean deposit, boolean skipHotbar, int limit, boolean splitStacks,
                                            java.util.function.Supplier<String> interruption) {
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
            return serializeTransferResult(false, 0, initCheck[0], initCheck[1]);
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
                    return serializeTransferResult(false, moved, ActionResult.NO_WORLD, "Player left world during transfer");
                }
                boolean menuClosed = ScriptEngine.submitToGameThread(() -> activeMenu() != menu);
                if (menuClosed) {
                    return serializeTransferResult(false, moved, ActionResult.BLOCKED, "Container closed during transfer");
                }
                boolean carriedNonEmpty = ScriptEngine.submitToGameThread(() -> activeMenu() == menu && !menu.getCarried().isEmpty());
                if (carriedNonEmpty) {
                    return serializeTransferResult(false, moved, ActionResult.NOT_VERIFIED, "Item remained on cursor");
                }
                if (sawSpaceShortage) {
                    return serializeTransferResult(false, moved, ActionResult.BLOCKED, "No space in destination");
                }
                if (moved == 0 && !skipHotbar) {
                    return serializeTransferResult(false, 0, ActionResult.BLOCKED, "No matching items in source");
                }
                return serializeTransferResult(true, moved, "", "");
            }

            if (candidate.roomAvailable() <= 0 || (candidate.isResultSlot() && candidate.stack().getCount() > Math.min(remaining, candidate.roomAvailable()))) {
                return serializeTransferResult(false, moved, ActionResult.BLOCKED, "No space in destination");
            }

            if (interruption != null) {
                String stop = interruption.get();
                if (stop != null) return serializeTransferResult(false, moved, stop, "Transfer interrupted");
            }
            int before = transferCount(menu, candidate);
            if (before < 0) return serializeTransferResult(false, moved, "menu_changed", "Check transfer source");
            if (candidate.isResultSlot()) {
                takeOneResultTicks(menu, candidate.slotIndex());
            } else if (candidate.stack().getCount() <= remaining && candidate.roomAvailable() >= candidate.stack().getCount()) {
                clickAndWait(menu, candidate.slotIndex(), 0, ClickType.QUICK_MOVE,
                        source -> canTransfer(menu, source, candidate.stack()));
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
                    int after = transferCount(menu, candidate);
                    if (after < 0) return serializeTransferResult(false, moved, "menu_changed", "Check transfer and cursor");
                    int partial = deposit ? (before - after) : (after - before);
                    if (partial > 0) moved += partial;
                    return serializeTransferResult(false, moved, ActionResult.NOT_VERIFIED, "Item remained on cursor");
                }
            }

            if (ScriptEngine.submitToGameThread(() -> MC.player == null)) {
                return serializeTransferResult(false, moved, ActionResult.NO_WORLD, "Player left world during transfer");
            }
            if (ScriptEngine.submitToGameThread(() -> activeMenu() != menu)) {
                return serializeTransferResult(false, moved, ActionResult.BLOCKED, "Container closed during transfer");
            }

            int after = transferCount(menu, candidate);
            if (after < 0) return serializeTransferResult(false, moved, "menu_changed", "Check transfer result");
            int batch = deposit ? (before - after) : (after - before);
            if (batch <= 0) {
                sawSpaceShortage = true;
                return serializeTransferResult(false, moved, ActionResult.BLOCKED, "Destination rejected transfer or has no space");
            }
            moved += batch;
        }
        return serializeTransferResult(true, moved, "", "");
    }

    private static int transferCount(AbstractContainerMenu menu, TransferCandidate candidate) {
        return ScriptEngine.submitToGameThread(() -> activeMenu() == menu && ScriptEngine.allowsMenuClick(menu)
                ? countPlayerItems(candidate.stack()) : -1);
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

        var pickupStarted = new java.util.concurrent.atomic.AtomicBoolean();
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

                if (!pickupStarted.get()) {
                    if (!clickAndWait(menu, sourceIndex, 0, ClickType.PICKUP, source -> {
                        if (!canTransfer(menu, source, stack)) return false;
                        // Arm cleanup on the game thread. Cancellation can interrupt the very
                        // first tick wait after PICKUP, before the worker sees the cursor.
                        pickupStarted.set(true);
                        return true;
                    })) return;
                    if (!ScriptEngine.submitToGameThread(() -> activeMenu() == menu && !menu.getCarried().isEmpty())) return;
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
            if (pickupStarted.get()) {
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
    public static JsonObject storeAllExcept(Object[] args) {
        Set<String> keeps = new HashSet<>();
        if (args.length > 0 && args[0] instanceof List<?> arr) {
            for (int i = 0; i < arr.size(); i++) {
                Object v = arr.get(i);
                if (v != null && v != ScriptUndefined.VALUE) {
                    keeps.add(String.valueOf(v).trim());
                }
            }
        }
        return transferItems(
                stack -> keeps.stream().noneMatch(query -> matchesItem(stack, query)),
                true, true, Integer.MAX_VALUE);
    }

    private static JsonObject serializeCraftResult(boolean ok, String reason,
                                                   int crafted, String detail) {
        JsonObject res = new JsonObject();
        res.addProperty("ok", ok);
        res.addProperty("reason", reason != null ? reason : "");
        res.addProperty("crafted", crafted);
        if (detail != null && !detail.isEmpty()) {
            res.addProperty("detail", detail);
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
    public static JsonObject craftGrid(Object[] args) {
        if (args.length == 0 || !(args[0] instanceof List<?> arr)) {
            return serializeCraftResult(false, ActionResult.INVALID_ARGUMENT, 0,
                    "craftGrid expects an array of 4 or 9 item IDs");
        }
        if (arr.size() != 4 && arr.size() != 9) {
            return serializeCraftResult(false, ActionResult.INVALID_ARGUMENT, 0,
                    "craftGrid expects exactly 4 or 9 slots");
        }
        int repeats = 1;
        if (args.length > 1 && args[1] != null && args[1] != ScriptUndefined.VALUE) {
            if (!(args[1] instanceof Number num) || !Double.isFinite(num.doubleValue()) || num.intValue() <= 0) {
                return serializeCraftResult(false, ActionResult.INVALID_ARGUMENT, 0,
                        "repeatCount must be a positive integer");
            }
            repeats = num.intValue();
        }
        int len = arr.size();
        String[] recipe = new String[len];
        for (int i = 0; i < len; i++) {
            Object v = arr.get(i);
            String s = (v == null || v == ScriptUndefined.VALUE) ? "" : String.valueOf(v).trim();
            if (s.isEmpty()) {
                recipe[i] = "";
            } else {
                String norm = normalizeItemId(s);
                ResourceLocation rl = ResourceLocation.tryParse(norm);
                if (rl == null || BuiltInRegistries.ITEM.getOptional(rl).isEmpty()) {
                    return serializeCraftResult(false, ActionResult.UNKNOWN_ID, 0,
                            "Unknown item id in recipe: " + s);
                }
                recipe[i] = norm;
            }
        }

        String[] openCheck = ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.gameMode == null) {
                return new String[]{ActionResult.NO_WORLD, "No world loaded"};
            }
            var unsafe = Landing.unsafe(MC.player,false);
            if (unsafe != null) return new String[]{unsafe,"Crafting requires dry, supported footing"};
            AbstractContainerMenu m = activeMenu();
            if (m == null || isCreativePicker(m) || (len == 4 ? !(m instanceof InventoryMenu) : !(m instanceof CraftingMenu))) {
                return new String[]{ActionResult.BLOCKED,
                        len == 4 ? "Open 2x2 inventory crafting menu first" : "Open 3x3 crafting table menu first"};
            }
            return null;
        });
        if (openCheck != null) {
            return serializeCraftResult(false, openCheck[0], 0, openCheck[1]);
        }

        AbstractContainerMenu menu = ScriptEngine.submitToGameThread(InventoryApi::activeMenu);
        return executeCraftGrid(menu, recipe, repeats, null);
    }

    private static JsonObject executeCraftGrid(AbstractContainerMenu menu,
                                               String[] recipe, int repeats, String expectedItem) {
        return executeCraftGrid(menu, recipe, repeats, expectedItem, null);
    }

    private static JsonObject executeCraftGrid(AbstractContainerMenu menu,
                                               String[] recipe, int repeats, String expectedItem, CraftingRecipe possiblyLocked) {
        return executeCraftGrid(menu, recipe, repeats, expectedItem, possiblyLocked, null);
    }

    private static JsonObject executeCraftGrid(AbstractContainerMenu menu, String[] recipe, int repeats,
                                               String expectedItem, CraftingRecipe possiblyLocked, CraftGate gate) {
        int crafted = 0;
        for (int r = 0; r < repeats; r++) {
            String unsafe = ScriptEngine.submitToGameThread(() -> Landing.unsafe(MC.player,false));
            if (unsafe != null) return serializeCraftResult(false,unsafe,crafted,"Unsafe crafting position");
            RecipePlan prep = prepareRecipeTicks(menu, recipe, expectedItem != null, gate);
            if (!prep.reason().isEmpty()) {
                if (expectedItem == null) clearCraftingGridTicks(menu, recipe.length);
                return serializeCraftResult(false, prep.reason(), crafted, prep.detail());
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
                    return serializeCraftResult(false, ActionResult.BLOCKED, crafted, LOCKED_RECIPE_DETAIL);
                }
                return serializeCraftResult(false, failReason, crafted, failDetail);
            }
            crafted += result;
        }
        return serializeCraftResult(true, "", crafted, "");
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

    private static RecipePlan prepareRecipeTicks(AbstractContainerMenu menu, String[] recipe, boolean cleanPartialGrid, CraftGate gate) {
        RecipePlan plan = ScriptEngine.submitToGameThread(() -> planRecipeSources(menu, recipe));
        if (plan.sources() == null) return plan;
        int[] sources = plan.sources();
        int currentSource = -1;
        boolean prepared = false;
        boolean pickedSource = false;
        try {
            for (int g = 0; g < sources.length; g++) {
                int source = sources[g];
                if (source < 0) continue;
                currentSource = source;
                final String expectedId = recipe[g];
                boolean first = !pickedSource;
                if (!clickAndWait(menu, source, 0, ClickType.PICKUP, slot ->
                        gate == null || menu.getCarried().isEmpty() && !slot.getItem().isEmpty()
                                && expectedId.equals(itemId(slot.getItem())), first ? gate : null)) {
                    return new RecipePlan(null, ActionResult.BLOCKED, "Failed to pick up ingredient " + expectedId);
                }
                pickedSource = true;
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
            if (gate != null && !pickedSource) return new RecipePlan(null, ActionResult.BLOCKED, "Empty recipe");
            boolean ready = ScriptEngine.submitToGameThread(() -> activeMenu() == menu && menu.getCarried().isEmpty() && gridMatches(menu, recipe));
            if (!ready) {
                return new RecipePlan(null, ActionResult.NOT_VERIFIED, "Crafting grid state did not match recipe after placement");
            }
            prepared = true;
            return new RecipePlan(sources, "", "");
        } finally {
            // A refused first click grants no ownership of cursor/grid contents.
            if (gate == null || pickedSource) {
                ensureCursorCleared(menu, currentSource);
                if (cleanPartialGrid && !prepared) clearCraftingGridTicks(menu, recipe.length);
            }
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

    public static JsonObject furnaceStatus(Object[] args) {
        return ScriptEngine.submitToGameThread(() -> {
            if (MC.player == null || MC.level == null) return ActionResult.jsonResult(ActionResult.NO_WORLD, "detail", "No world loaded");
            if (!(activeMenu() instanceof AbstractFurnaceMenu menu)) {
                return ActionResult.jsonResult(ActionResult.BLOCKED, "detail", "Open a furnace first");
            }
            JsonObject status = new JsonObject();
            putFurnaceStack(status, menu, "input", AbstractFurnaceMenu.INGREDIENT_SLOT);
            putFurnaceStack(status, menu, "fuel", AbstractFurnaceMenu.FUEL_SLOT);
            putFurnaceStack(status, menu, "output", AbstractFurnaceMenu.RESULT_SLOT);
            status.addProperty("cookProgress", menu.getBurnProgress());
            status.addProperty("cookProgressMax", 24);
            status.addProperty("lit", menu.isLit());
            return status;
        });
    }

    private static void putFurnaceStack(JsonObject status,
                                       AbstractFurnaceMenu menu, String key, int slot) {
        status.add(key, stackData(slot, menu.getSlot(slot).getItem()));
    }

    private record FurnaceMove(int source, int destination, int count, ItemStack stack) {}
    private record FurnaceLoad(AbstractFurnaceMenu menu, List<FurnaceMove> moves, String reason, String detail) {
        static FurnaceLoad rejected(String reason, String detail) {
            return new FurnaceLoad(null, List.of(), reason, detail);
        }
    }

    public static JsonObject furnaceLoad(Object[] args) {
        return furnaceLoad(args, null);
    }

    public static JsonObject furnaceLoad(Object[] args, java.util.Map<String,Integer> reserve) {
        if (args.length == 0 || !(args[0] instanceof CharSequence input) || input.toString().isBlank()) {
            return furnaceLoadResult(ActionResult.INVALID_ARGUMENT, 0, 0, "Expected an input item id");
        }
        String inputId = registryItemId(input);
        if (inputId == null) return furnaceLoadResult(ActionResult.UNKNOWN_ID, 0, 0, "Unknown input item: " + input);
        int count = 1;
        if (args.length > 1 && args[1] != null && args[1] != ScriptUndefined.VALUE) {
            if (!ActionResult.integer(args[1]) || ((Number) args[1]).intValue() <= 0) {
                return furnaceLoadResult(ActionResult.INVALID_ARGUMENT, 0, 0, "Count must be a positive integer");
            }
            count = ((Number) args[1]).intValue();
        }
        String fuel = null;
        if (args.length > 2 && args[2] != null && args[2] != ScriptUndefined.VALUE) {
            if (!(args[2] instanceof CharSequence id) || id.toString().isBlank()) {
                return furnaceLoadResult(ActionResult.INVALID_ARGUMENT, 0, 0, "Expected a fuel item id");
            }
            fuel = registryItemId(id);
            if (fuel == null) return furnaceLoadResult(ActionResult.UNKNOWN_ID, 0, 0, "Unknown fuel item: " + id);
        }

        int fuelCount = 0;
        if (args.length > 3 && args[3] != ScriptUndefined.VALUE && args[3] != null) {
            if (!ActionResult.integer(args[3]) || ((Number) args[3]).intValue() <= 0) {
                return furnaceLoadResult(ActionResult.INVALID_ARGUMENT, 0, 0, "Fuel count must be a positive integer");
            }
            fuelCount = ((Number) args[3]).intValue();
        }
        int requested = count;
        int requestedFuel = fuelCount;
        String fuelId = fuel;
        FurnaceLoad load = ScriptEngine.submitToGameThread(() -> planFurnaceLoad(inputId, requested, fuelId, requestedFuel, reserve));
        if (!load.reason().isEmpty()) return furnaceLoadResult(load.reason(), 0, 0, load.detail());
        int loaded = 0;
        int fueled = 0;
        for (FurnaceMove move : load.moves()) {
            int moved = executeFurnaceMove(load.menu(), move);
            if (move.destination() == AbstractFurnaceMenu.INGREDIENT_SLOT) loaded += moved;
            else fueled += moved;
            if (moved != move.count() || !ScriptEngine.submitToGameThread(() -> activeMenu() == load.menu() && load.menu().getCarried().isEmpty())) {
                return furnaceLoadResult(ActionResult.NOT_VERIFIED, loaded, fueled, "Furnace or inventory changed during loading");
            }
        }
        return furnaceLoadResult(ActionResult.OK, loaded, fueled, null);
    }

    private static String registryItemId(CharSequence raw) {
        ResourceLocation id = ResourceLocation.tryParse(BlockIds.normalize(raw.toString()));
        return id != null && BuiltInRegistries.ITEM.getOptional(id).isPresent() ? id.toString() : null;
    }

    private static FurnaceLoad planFurnaceLoad(String input, int count, String fuel, int fuelCount, java.util.Map<String,Integer> keep) {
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
        if (fuel != null && fuelCount == 0) {
            var recipe = MC.level.getRecipeManager().getRecipeFor(recipeType,
                    new SimpleContainer(moves.get(0).stack()), MC.level).orElseThrow();
            var reserve = menu.getSlot(AbstractFurnaceMenu.FUEL_SLOT).getItem();
            boolean fast = recipeType == RecipeType.BLASTING || recipeType == RecipeType.SMOKING;
            int stored = reserve.isEmpty() ? 0 : reserve.getCount() * BatchFuel.duration(
                    net.minecraftforge.common.ForgeHooks.getBurnTime(reserve, recipeType),fast);
            int burn = menu.slots.stream().filter(slot -> isPlayerStorage(slot) && itemId(slot.getItem()).equals(fuel))
                    .mapToInt(slot -> BatchFuel.duration(net.minecraftforge.common.ForgeHooks.getBurnTime(slot.getItem(), recipeType),fast))
                    .filter(n -> n > 0).min().orElse(0);
            fuelCount = BatchFuel.required(count + menu.getSlot(AbstractFurnaceMenu.INGREDIENT_SLOT).getItem().getCount(),
                    recipe.getCookingTime(), stored, burn);
            if (fuelCount < 0) return FurnaceLoad.rejected(ActionResult.BLOCKED, "Missing or unsuitable fuel");
        }
        if (keep != null) {
            var slot = menu.getSlot(AbstractFurnaceMenu.FUEL_SLOT).getItem();
            if (menu.getRecipeBookType() != net.minecraft.world.inventory.RecipeBookType.FURNACE
                    || !menu.getSlot(0).getItem().isEmpty() || !menu.getSlot(2).getItem().isEmpty()
                    || (!slot.isEmpty() && !itemId(slot).equals(fuel)))
                return FurnaceLoad.rejected(ActionResult.BLOCKED, "Supplied furnace changed");
            for (var entry : keep.entrySet()) {
                int available = menu.slots.stream().filter(s -> isPlayerStorage(s) && itemId(s.getItem()).equals(entry.getKey()))
                        .mapToInt(s -> s.getItem().getCount()).sum();
                int cost = entry.getKey().equals(input) ? count : fuelCount;
                if (available - cost < entry.getValue())
                    return FurnaceLoad.rejected(ActionResult.BLOCKED, "Protected reserve changed");
            }
        }
        if (fuel != null && fuelCount > 0 && !planFurnaceSlot(menu, AbstractFurnaceMenu.FUEL_SLOT, fuelCount, fuel, reserved, moves,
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

    private static JsonObject furnaceLoadResult(String reason, int loaded, int fueled, String detail) {
        return ActionResult.jsonResult(reason, "loaded", loaded, "fueled", fueled, "detail", detail == null ? "" : detail);
    }

    private record FurnaceOutput(AbstractFurnaceMenu menu, ItemStack stack, int before, String reason) {}

    public static JsonObject furnaceTake(Object[] args) {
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
        if (!output.reason().isEmpty() || output.stack().isEmpty()) return ActionResult.jsonResult(output.reason(), "taken", 0, "detail", ActionResult.BLOCKED.equals(output.reason()) ? (output.menu() == null ? "Open a furnace first" : "Clear the cursor or make room in inventory") : "");
        ScriptEngine.waitTicks(1);
        int taken = ScriptEngine.submitToGameThread(() -> activeMenu() != output.menu() ? 0 : countPlayerItems(output.stack()) - output.before());
        return ActionResult.jsonResult(ActionResult.verified(taken > 0), "taken", Math.max(0, taken), "id", itemId(output.stack()));
    }

    public static JsonObject craft(Object[] args) {
        return craftGrid(args);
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

    public static JsonObject craftRecipe(Object[] args) {
        if (args.length == 0 || !(args[0] instanceof CharSequence itemId) || itemId.toString().isBlank()) {
            return recipeResult(ActionResult.INVALID_ARGUMENT, 0, List.of(), "Expected an item id");
        }
        ResourceLocation id = ResourceLocation.tryParse(BlockIds.normalize(itemId.toString()));
        if (id == null || BuiltInRegistries.ITEM.getOptional(id).isEmpty()) {
            return recipeResult(ActionResult.UNKNOWN_ID, 0, List.of(), "Unknown item id: " + itemId);
        }
        int count = 1;
        if (args.length > 1 && args[1] != null && args[1] != ScriptUndefined.VALUE) {
            if (!ActionResult.integer(args[1]) || ((Number) args[1]).intValue() <= 0) {
                return recipeResult(ActionResult.INVALID_ARGUMENT, 0, List.of(), "Count must be a positive integer");
            }
            count = ((Number) args[1]).intValue();
        }
        boolean autoIntermediate = args.length > 2 && Boolean.TRUE.equals(args[2]);
        if (args.length > 2 && args[2] != null && args[2] != ScriptUndefined.VALUE && !(args[2] instanceof Boolean)) {
            return recipeResult(ActionResult.INVALID_ARGUMENT, 0, List.of(), "autoIntermediate must be a boolean");
        }
        String initial = ScriptEngine.submitToGameThread(() -> Landing.unsafe(MC.player,false));
        if (initial != null) return recipeResult(initial,0,List.of(),"Crafting requires dry, supported footing");
        Boolean limitedCrafting = limitedCrafting();
        long crafted = 0;
        String via = null;
        while (crafted < count) {
            RecipeChoice choice = ScriptEngine.submitToGameThread(() -> chooseRecipe(id.toString(), autoIntermediate, Boolean.TRUE.equals(limitedCrafting)));
            var missing = choice.match() == null ? List.<RecipeIngredients.Missing>of() : choice.match().missing();
            if (!choice.reason().isEmpty()) return recipeResult(choice.reason(), crafted, missing, choice.detail(), via);
            var steps = choice.steps().isEmpty()
                    ? List.of(new RecipeIngredients.Step(choice.match().recipe().getId().toString(), id.toString(), choice.match().grid().grid())) : choice.steps();
            for (int i = 0; i < steps.size(); i++) {
                String unsafe = ScriptEngine.submitToGameThread(() -> Landing.unsafe(MC.player,false));
                if (unsafe != null) return recipeResult(unsafe,crafted,List.of(),"Unsafe crafting position",via);
                var step = steps.get(i);
                RecipeAccess access = ScriptEngine.submitToGameThread(() -> recipeAccess(choice.menu(), step.recipeId()));
                if (access == null) {
                    return recipeResult(ActionResult.NOT_VERIFIED, crafted, List.of(), "Crafting menu or recipe changed", via);
                }
                if (Boolean.TRUE.equals(limitedCrafting) && !access.unlocked()) {
                    return recipeResult(ActionResult.BLOCKED, crafted, List.of(), LOCKED_RECIPE_DETAIL, via);
                }
                JsonObject batch = access.unlocked() ? craftFromBook(choice.menu(), access.recipe(), step) : null;
                via = batch == null ? CRAFTING_GRID : RECIPE_BOOK;
                if (batch == null) {
                    boolean inferLocked = limitedCrafting == null && !access.unlocked() && access.outputEnabled();
                    batch = executeCraftGrid(choice.menu(), step.grid(), 1, step.output(), inferLocked ? access.recipe() : null);
                }
                if (i == steps.size() - 1) crafted += batch.get("crafted").getAsLong();
                if (!batch.get("ok").getAsBoolean()) {
                    var detail = batch.get("detail");
                    return recipeResult(batch.get("reason").getAsString(), crafted, List.of(),
                            detail == null ? null : detail.getAsString(), via);
                }
            }
        }
        return recipeResult(ActionResult.OK, crafted, List.of(), null, via);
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

    private static JsonObject craftFromBook(AbstractContainerMenu menu,
                                             CraftingRecipe recipe, RecipeIngredients.Step step) {
        return craftFromBook(menu, recipe, step, null);
    }

    private static JsonObject craftFromBook(AbstractContainerMenu menu, CraftingRecipe recipe,
                                             RecipeIngredients.Step step, CraftGate gate) {
        boolean sent = ScriptEngine.submitToGameThread(() -> {
            if (!(menu instanceof RecipeBookMenu<?> book) || book.getResultSlotIndex() != 0
                    || activeMenu() != menu || !ScriptEngine.allowsMenuClick(menu)
                    || MC.getConnection() == null
                    || !MC.player.getRecipeBook().contains(recipe)
                    || craftingGridProblem(menu, step.grid().length) != null) return false;
            // One packet per batch keeps count semantics and avoids leaving a shift-filled grid behind.
            Runnable send = () -> MC.getConnection().send(new ServerboundPlaceRecipePacket(menu.containerId, recipe, false));
            if (gate != null) return gate.dispatch(send);
            send.run();
            return true;
        });
        if (!sent) return gate == null ? null : serializeCraftResult(false, ActionResult.NOT_VERIFIED, 0,
                "Recipe book placement was refused");
        ScriptEngine.waitTicks(2);
        for (int tick = 0; tick <= 8; tick++) {
            BookOutput output = ScriptEngine.submitToGameThread(() -> takeBookOutput(menu, recipe, step.output()));
            if (output != null) {
                if (!output.reason().isEmpty()) {
                    if (ActionResult.BLOCKED.equals(output.reason()) && output.stack() != null) {
                        clearCraftingGridTicks(menu, step.grid().length);
                    }
                    return serializeCraftResult(false, output.reason(), 0, output.detail());
                }
                ScriptEngine.waitTicks(1);
                int moved = ScriptEngine.submitToGameThread(() -> activeMenu() == menu
                        ? countPlayerItems(output.stack()) - output.before() : 0);
                if (moved <= 0) return serializeCraftResult(false, ActionResult.NOT_VERIFIED, 0, "Recipe book output was not added to inventory");
                clearCraftingGridTicks(menu, step.grid().length);
                return serializeCraftResult(true, ActionResult.OK, moved, null);
            }
            if (tick < 8) ScriptEngine.waitTicks(1);
        }
        // A late packet is ambiguous. Only the legacy direct API retains its fallback.
        return gate == null ? null : serializeCraftResult(false, ActionResult.NOT_VERIFIED, 0,
                "Recipe book placement was not confirmed");
    }

    private static BookOutput takeBookOutput(AbstractContainerMenu menu, CraftingRecipe recipe, String expected) {
        if (MC.player == null || MC.gameMode == null) return new BookOutput(null, 0, ActionResult.NO_WORLD, "No world loaded");
        if (activeMenu() != menu || !ScriptEngine.allowsMenuClick(menu))
            return new BookOutput(null, 0, ActionResult.BLOCKED, "Crafting menu changed");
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
            if (tableRecipe != null) {
                if (best == null || tableRecipe.grid().missing().isEmpty()) {
                    if (tableRecipe.grid().missing().isEmpty()) {
                        return new RecipeChoice(menu, tableRecipe, ActionResult.BLOCKED, "need 3x3 crafting table");
                    }
                    return new RecipeChoice(menu, tableRecipe, ActionResult.BLOCKED, "Missing ingredients");
                }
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

    private static boolean craftingSlotsEmpty(AbstractContainerMenu menu, int cells) {
        for (int i = 0; i <= cells; i++) {
            if (menu.getSlot(i).hasItem()) return false;
        }
        return true;
    }

    private static String craftingGridProblem(AbstractContainerMenu menu, int cells) {
        if (!menu.getCarried().isEmpty()) return "Cursor is not empty";
        return craftingSlotsEmpty(menu, cells) ? null : "Crafting grid is not empty";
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

    private static JsonObject recipeResult(String reason, long crafted,
                                           List<RecipeIngredients.Missing> missing, String detail) {
        return recipeResult(reason, crafted, missing, detail, null);
    }

    private static JsonObject recipeResult(String reason, long crafted,
                                           List<RecipeIngredients.Missing> missing, String detail, String via) {
        JsonArray entries = new JsonArray();
        for (int i = 0; i < missing.size(); i++) {
            var entry = missing.get(i);
            JsonObject value = new JsonObject();
            value.addProperty(entry.tag() ? "tag" : "id", entry.reference());
            value.addProperty("need", entry.need());
            value.addProperty("have", entry.have());
            entries.add(value);
        }
        return detail == null ? ActionResult.jsonResult(reason, "crafted", crafted, "missing", entries, "via", via)
                : ActionResult.jsonResult(reason, "crafted", crafted, "missing", entries, "via", via, "detail", detail);
    }

    public static JsonObject ensureCraft(Object[] args) {
        return ensureCraft(args, new java.util.concurrent.atomic.AtomicBoolean());
    }

    /** Internal Flow entry point carrying per-invocation mutation evidence without altering public JSON or JS bindings. */
    public static JsonObject ensureCraftForFlow(String item, int targetCount,
                                                java.util.concurrent.atomic.AtomicBoolean mayHaveMutated) {
        return ensureCraft(new Object[]{item, targetCount}, java.util.Objects.requireNonNull(mayHaveMutated));
    }

    private static JsonObject ensureCraft(Object[] args, java.util.concurrent.atomic.AtomicBoolean mayHaveMutated) {
        if (args.length == 0 || !(args[0] instanceof CharSequence rawItem) || rawItem.toString().isBlank()) {
            return ensureCraftResult(ActionResult.INVALID_ARGUMENT, null, 0, 0, 0, null, null, "Expected an item id");
        }
        ResourceLocation id = ResourceLocation.tryParse(BlockIds.normalize(rawItem.toString()));
        Item targetItem = ScriptEngine.submitToGameThread(() ->
                id == null ? null : BuiltInRegistries.ITEM.getOptional(id).filter(value -> value != Items.AIR).orElse(null));
        if (targetItem == null) {
            return ensureCraftResult(ActionResult.UNKNOWN_ID, id != null ? id.toString() : rawItem.toString().trim(),
                    0, 0, 0, null, null, "Unknown item id: " + rawItem);
        }
        String targetId = id.toString();

        int targetCount = 1;
        if (args.length > 1 && args[1] != null && args[1] != ScriptUndefined.VALUE) {
            if (!ActionResult.integer(args[1]) || ((Number) args[1]).intValue() <= 0 || ((Number) args[1]).intValue() > 2304) {
                return ensureCraftResult(ActionResult.INVALID_ARGUMENT, targetId, 0, 0, 0, null, null,
                        "Count must be an integer from 1 to 2304");
            }
            targetCount = ((Number) args[1]).intValue();
        }
        boolean details = args.length > 2 && Boolean.TRUE.equals(args[2]);
        if (args.length > 2 && args[2] != null && args[2] != ScriptUndefined.VALUE && !(args[2] instanceof Boolean)) {
            return ensureCraftResult(ActionResult.INVALID_ARGUMENT, targetId, 0, 0, 0, null, null,
                    "details must be a boolean");
        }

        var result = CraftRun.run(new CraftClient(targetItem, targetCount, mayHaveMutated), targetId, targetCount);
        var failure = result.failure();
        String reason = failure == null ? ActionResult.OK : failure.reason();
        JsonObject out = ensureCraftResult(reason, targetId, Math.max(0, result.have() - result.initial()),
                result.have(), Math.max(0, targetCount - result.have()), result.missing(),
                details ? result.plan() : null, failure == null ? null : failure.detail());
        if (failure != null && failure.interrupted()) out.addProperty("interrupted", true);
        return out;
    }

    /** Per-call adapter. Pin identities on the client before any integrated-server wait. */
    private static final class CraftClient implements CraftRun.Port, CraftPreparation.Client {
        private final Item item;
        private final int target;
        private final CraftGate gate;
        private net.minecraft.client.multiplayer.ClientLevel level;
        private LocalPlayer player;
        private Object connection, gameMode, server, screen;
        private long input, damage;
        private float health;
        private AbstractContainerMenu original, menu;
        private BlockPos table;
        private boolean managed, cleanupFailed, clientLimited;
        private Boolean limited;
        private CraftCatalog catalog;
        private List<ItemStack> inventory;
        private int selected, initialHave;
        private List<RecipeIngredients.SlotItem> slots;

        CraftClient(Item item, int target, java.util.concurrent.atomic.AtomicBoolean mayHaveMutated) {
            this.item = item;
            this.target = target;
            this.gate = new CraftGate(this::live, this::unchanged, this::emptyGrid, () -> mayHaveMutated.set(true));
        }

        @Override public boolean onClient() { return MC.isSameThread(); }

        private int count() { return player.getInventory().countItem(item); }

        private String session() {
            String problem = FlowGuard.sessionProblem(level, player, input);
            if (problem != null) return problem;
            if (MC.getConnection() != connection || MC.gameMode != gameMode || MC.getSingleplayerServer() != server)
                return "world_changed";
            if (ScriptEngine.get().isAborted()) return "aborted";
            if (FlowGuard.damageEpoch() != damage || player.getHealth() < health) return "damage";
            if (CombatGuard.get().blocksActions()) return "combat";
            return Landing.unsafe(player, false);
        }

        private String originalMenu() {
            if (activeMenu() != original || MC.screen != screen) return "menu_changed";
            return null;
        }

        private boolean tableReachable() {
            return table != null && level.hasChunkAt(table) && level.getBlockState(table).is(Blocks.CRAFTING_TABLE)
                    && PlayerApi.canReachBlock(table);
        }

        @Override public String live() {
            String problem = session();
            if (problem != null) return problem;
            if (managed ? !ScriptEngine.ownsMenu(menu) : originalMenu() != null) return "menu_changed";
            if (menu instanceof CraftingMenu && !tableReachable()) return "need_crafting_table";
            if (!catalog.current(level) || clientLimited != level.getGameRules().getBoolean(GameRules.RULE_LIMITED_CRAFTING))
                return ActionResult.NOT_VERIFIED;
            return null;
        }

        @Override public String emptyGrid() {
            if (!menu.getCarried().isEmpty()) return "cursor_occupied";
            return craftingSlotsEmpty(menu, menu instanceof CraftingMenu ? 9 : 4)
                    ? null : "craft_grid_occupied";
        }

        @Override public String inventoryProblem() {
            Inventory inv = player.getInventory();
            if (inv.selected != selected || inv.getContainerSize() != inventory.size()
                    || !slots.equals(snapshotPlayerSlots())) return "inventory_changed";
            for (int i = 0; i < inventory.size(); i++) {
                if (!ItemStack.matches(inventory.get(i), inv.getItem(i))) return "inventory_changed";
            }
            return null;
        }

        private String unchanged() {
            String problem = inventoryProblem();
            if (problem != null) return problem;
            if (!catalog.sameUnlocks(player)) return "recipe_book_changed";
            return live(); // Recheck cancellation and shared tags after the book scan.
        }

        @Override public CraftCapture.State advance() { return catalog.advance(); }

        @Override public String publicationProblem() {
            if (table != null && !tableReachable()) return "need_crafting_table";
            if (table == null && findReachableCraftingTable() != null) return ActionResult.NOT_VERIFIED;
            return catalog.sameUnlocks(player) ? null : "recipe_book_changed";
        }

        private void pinInventory() {
            Inventory inv = player.getInventory();
            selected = inv.selected;
            inventory = new ArrayList<>(inv.getContainerSize());
            for (int i = 0; i < inv.getContainerSize(); i++) inventory.add(inv.getItem(i).copy());
            table = findReachableCraftingTable();
            slots = List.copyOf(snapshotPlayerSlots());
        }

        @Override public CraftSnapshot snapshot(Boolean rule) {
            limited = server == null ? (clientLimited ? Boolean.TRUE : null) : rule;
            return new CraftSnapshot(slots, catalog.patterns(), menu instanceof CraftingMenu,
                    table != null, limited);
        }

        private CraftSnapshot diagnostic() {
            if (emptyGrid() != null) return null;
            return CraftEvidence.reuse(this::live, () -> catalog.sameUnlocks(player),
                    this::pinInventory, () -> snapshot(limited));
        }

        private CraftRun.Start reject(int have, String reason, String detail) {
            return new CraftRun.Start(have, null, new CraftRun.Failure(reason, detail, false));
        }

        @Override public CraftRun.Start capture() {
            CraftRun.Start early = ScriptEngine.submitToGameThread(() -> {
                if (MC.player == null || MC.level == null || MC.gameMode == null || MC.getConnection() == null)
                    return reject(0, ActionResult.NO_WORLD, "No world loaded");
                level = MC.level;
                player = MC.player;
                connection = MC.getConnection();
                gameMode = MC.gameMode;
                server = MC.getSingleplayerServer();
                input = FlowGuard.inputEpoch();
                damage = FlowGuard.damageEpoch();
                health = player.getHealth();
                original = menu = activeMenu();
                screen = MC.screen;
                int have = initialHave = count();
                if (have >= target) return null;
                String problem = session();
                if (problem != null) return reject(have, problem, "Crafting requires dry, supported footing");
                if (isCreativePicker(menu) || (!(menu instanceof InventoryMenu) && !(menu instanceof CraftingMenu)))
                    return reject(have, ActionResult.BLOCKED, "Close open container before crafting");
                String grid = craftingGridProblem(menu, menu instanceof CraftingMenu ? 9 : 4);
                if (grid != null) return reject(have, ActionResult.BLOCKED, grid);
                clientLimited = level.getGameRules().getBoolean(GameRules.RULE_LIMITED_CRAFTING);
                catalog = new CraftCatalog(level, player);
                pinInventory();
                return null;
            });
            if (early != null) return early;
            return CraftPreparation.capture(this, initialHave, target,
                    server == null ? null : InventoryApi::limitedCrafting,
                    ScriptEngine::submitToGameThread, () -> ScriptEngine.waitTicks(1));
        }

        @Override public String validate(boolean forExecution) {
            // Integrated rules are server-owned. Never block the client waiting for the server.
            Boolean rule = server == null ? limited : limitedCrafting();
            return ScriptEngine.submitToGameThread(() -> {
                String problem = live();
                if (problem != null) return problem;
                if (!java.util.Objects.equals(limited, rule)) return ActionResult.NOT_VERIFIED;
                if (forExecution) return null; // Full scan is in the actual use/click callback.
                problem = emptyGrid();
                if (problem != null) return problem;
                if (table != null && !tableReachable()) return "need_crafting_table";
                if (table == null && findReachableCraftingTable() != null) return ActionResult.NOT_VERIFIED;
                return unchanged();
            });
        }

        @Override public CraftRun.Failure open() {
            // PlayerApi calls the same supplier before use and while polling for menu sync.
            // Between those two points only the lease can authenticate the arriving screen.
            var guard = new java.util.function.Supplier<String>() {
                private boolean sent;

                @Override public String get() {
                    if (sent) return session();
                    String problem = gate.beforeOpen();
                    if (problem != null) return problem;
                    if (!tableReachable()) return "need_crafting_table";
                    sent = true;
                    return null;
                }
            };
            JsonObject opened = PlayerApi.interactBlock(new Object[]{table.getX(), table.getY(), table.getZ()},
                    level, player, input, true, guard);
            if (!opened.get("ok").getAsBoolean()) {
                return new CraftRun.Failure(opened.get("reason").getAsString(), "Could not confirm crafting table", true);
            }
            boolean acquired = ScriptEngine.submitToGameThread(() -> {
                if (!(activeMenu() instanceof CraftingMenu cm) || !ScriptEngine.ownsMenu(cm)) return false;
                menu = cm;
                managed = true;
                return true;
            });
            if (!acquired) {
                ScriptEngine.closeOwnedMenu(null);
                return CraftRun.Failure.stopped("menu_changed");
            }
            String problem = validate(true);
            return problem == null ? null : CraftRun.Failure.stopped(problem);
        }

        @Override public CraftRun.Failure execute(RecipeIngredients.Step step) {
            record Access(String problem, RecipeAccess recipe) {}
            var checked = ScriptEngine.submitToGameThread(() -> {
                String problem = gate.check();
                if (problem == null) problem = emptyGrid();
                return new Access(problem, problem == null ? recipeAccess(menu, step.recipeId()) : null);
            });
            if (checked.problem() != null) return CraftRun.Failure.stopped(checked.problem());
            RecipeAccess access = checked.recipe();
            if (access == null) return new CraftRun.Failure(ActionResult.NOT_VERIFIED, "Crafting menu or recipe changed", false);
            if (Boolean.TRUE.equals(limited) && !access.unlocked())
                return new CraftRun.Failure("recipe_locked", LOCKED_RECIPE_DETAIL, false);

            JsonObject batch = ScriptEngine.guardClicks(gate::check, () -> {
                JsonObject book = access.unlocked() ? craftFromBook(menu, access.recipe(), step, gate) : null;
                if (book != null) return book;
                boolean inferLocked = limited == null && !access.unlocked() && access.outputEnabled();
                return executeCraftGrid(menu, step.grid(), 1, step.output(), inferLocked ? access.recipe() : null, gate);
            });
            if (batch.get("ok").getAsBoolean()) return null;
            String problem = ScriptEngine.submitToGameThread(gate::check);
            if (problem != null) return CraftRun.Failure.stopped(problem);
            return new CraftRun.Failure(batch.has("reason") ? batch.get("reason").getAsString() : ActionResult.BLOCKED,
                    batch.has("detail") ? batch.get("detail").getAsString() : null, false);
        }

        @Override public CraftEvidence<Void> progress(int confirmed) {
            return ScriptEngine.submitToGameThread(() ->
                    CraftEvidence.sample(gate.check(), confirmed, target, this::count, null));
        }

        @Override public void close() {
            if (!managed) return;
            cleanupFailed = !ScriptEngine.closeOwnedMenu(menu);
            if (!cleanupFailed) ScriptEngine.waitTicks(1);
        }

        @Override public CraftEvidence<CraftSnapshot> finish(int confirmed, boolean diagnose) {
            return ScriptEngine.submitToGameThread(() -> {
                String problem = session();
                if (problem == null) problem = cleanupFailed ? "cleanup_required" : originalMenu();
                if (problem == null) {
                    managed = false;
                    menu = original;
                    problem = live();
                }
                if (problem == null && diagnose) problem = gate.beforeFailureSample();
                return CraftEvidence.<CraftSnapshot>sample(problem, confirmed, target, this::count,
                        diagnose ? deficit -> diagnostic() : null);
            });
        }
    }

    private static BlockPos findReachableCraftingTable() {
        if (MC.player == null || MC.level == null) return null;
        BlockPos origin = MC.player.blockPosition();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed(origin.offset(-6, -4, -6), origin.offset(6, 5, 6))) {
            if (!MC.level.hasChunkAt(pos)) continue;
            if (!MC.level.getBlockState(pos).is(Blocks.CRAFTING_TABLE)) continue;
            if (!PlayerApi.canReachBlock(pos)) continue;
            double d = MC.player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
            if (d < bestDist) {
                bestDist = d;
                best = pos.immutable();
            }
        }
        return best;
    }

    private static List<RecipeIngredients.SlotItem> snapshotPlayerSlots() {
        Inventory inv = MC.player.getInventory();
        List<RecipeIngredients.SlotItem> slots = new ArrayList<>(36);
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) slots.add(RecipeIngredients.SlotItem.EMPTY);
            else slots.add(new RecipeIngredients.SlotItem(itemId(st), st.getCount(), st.getMaxStackSize()));
        }
        return slots;
    }

    private static JsonObject ensureCraftResult(String reason, String item, int crafted, int have, int remaining,
                                                RecipeIngredients.ChainPlan missingSource,
                                                RecipeIngredients.ChainPlan detailPlan, String detail) {
        JsonObject out = new JsonObject();
        boolean ok = reason.isEmpty();
        out.addProperty("ok", ok);
        if (!ok) out.addProperty("reason", reason);
        if (item != null) out.addProperty("item", item);
        out.addProperty("crafted", crafted);
        out.addProperty("have", have);
        if (!ok && remaining > 0) out.addProperty("remaining", remaining);
        if (!ok && missingSource != null && missingSource.missing() != null && !missingSource.missing().isEmpty()) {
            JsonObject missingObj = new JsonObject();
            missingSource.missing().forEach(missingObj::addProperty);
            out.add("missing", missingObj);
        }
        if (detailPlan != null) {
            var alternatives = missingSource != null ? missingSource.alternatives() : detailPlan.alternatives();
            if (alternatives != null && !alternatives.isEmpty()) {
                JsonArray alts = new JsonArray();
                alternatives.forEach(alts::add);
                out.add("alternatives", alts);
            }
            if (detailPlan.steps() != null && !detailPlan.steps().isEmpty()) {
                JsonArray planSteps = new JsonArray();
                for (RecipeIngredients.Step step : detailPlan.steps()) {
                    JsonObject s = new JsonObject();
                    s.addProperty("recipeId", step.recipeId());
                    s.addProperty("output", step.output());
                    planSteps.add(s);
                }
                out.add("plan", planSteps);
            }
        }
        if (detail != null && !detail.isEmpty()) out.addProperty("detail", detail);
        return out;
    }
}
