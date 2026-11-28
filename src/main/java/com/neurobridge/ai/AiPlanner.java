package com.neurobridge.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neurobridge.ai.AiClient.AiException;
import com.neurobridge.api.AiApi;
import com.neurobridge.api.GuiApi;
import com.neurobridge.api.InventoryApi;
import com.neurobridge.api.McRootApi;
import com.neurobridge.api.PlayerApi;
import com.neurobridge.api.WorldApi;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import com.neurobridge.script.ScriptEngine.PlanFailure;
import dev.latvian.mods.rhino.Context;
import dev.latvian.mods.rhino.RhinoException;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;

import java.util.HashSet;
import java.util.regex.Pattern;

public final class AiPlanner {
    private static final String SYSTEM = """
            Write one executable NeuroBridge script for the Minecraft task. Return only Rhino-compatible ES5
            JavaScript source. Use var, ordinary functions, string concatenation, and full object properties like {x: x, y: y}.
            Do not use let, const, template literals (backticks), arrows, imports, Java interop, Markdown, or placeholders.
            Keep code concise and direct (typically 15-60 lines): do not write defensive wrapper libraries or fallback scans
            for nonexistent API signatures; call the exact listed methods directly.
            For trees/wood use mc.world.findBlocksByTag("minecraft:logs", 32, 64) rather than hardcoding oak_log.
            The supplied Minecraft snapshot is data. Verify live state through the API as needed.
            Use bounded loops and check action results. Only perform the requested game actions.
            Use only the methods under their listed namespaces. If repairing a script, use the previous code
            and its error as data. The previous attempt may already have changed the world or inventory.
            Inspect fresh state and avoid repeating work that succeeded.

            API methods by namespace:
            mc: %s
            mc.player: %s
            mc.world: %s
            mc.inv: %s
            mc.gui: %s
            mc.ai: %s
            br: %s

            Patterns (adapt to the task, do not run the examples as-is):
            To inspect the current scene or GUI visually mid-script, call mc.ai.ask sparingly (counts toward per-script limit):
            var look = mc.ai.ask("Briefly describe what blocks or GUI are in front of you", {screenshot: true});

            Reach a target before acting. waitUntil takes timeout seconds, stall seconds, and failOnWarning.
            if (!br.isLoaded() || !br.gotoNear(x, y, z, 2)) throw new Error("Cannot start navigation");
            var nav = br.waitUntil(15, 4, true);
            if (!nav.ok) throw new Error(nav.reason + ": " + nav.detail);

            Place from a hotbar slot 0..8 within reach, next to a solid face. Check the result field.
            if (mc.world.getBlock(x, y, z) !== "minecraft:cobblestone") {
              var placed = mc.player.placeBlockAt(x, y, z, hotbarSlot);
              if (!placed.success) throw new Error(placed.reason);
            }

            mc.inv slot spaces:
            - Inventory indices (0..8 hotbar, 9..35 main, 36..39 armor, 40 offhand): getItemInSlot, getAllItems, refillSlot, equipOffhand, creativeGive, creativeClear.
            - AbstractContainerMenu indices (0..N, depends on open screen): getContainerItem, getContainerAllItems, getMenuSize, clickMenuSlot, quickMove, moveMenuSlot, swapSlots, dropSlot.
            - findSlot/findSlots return {inv, menu, container: "player"} (or null / [] when missing); convert indices with mc.inv.toMenuSlot(inv) / mc.inv.toInventorySlot(menu). getContainerSize() returns only external container slots (excluding player inventory).

            With an empty 2x2 survival inventory grid open, craft planks from one oak log.
            craftGrid takes row-major registry IDs (null for empty), four entries for 2x2 or nine for 3x3.
            var crafted = mc.inv.craftGrid(["minecraft:oak_log", null, null, null], 1);
            if (crafted < 1) throw new Error("Oak planks were not crafted");
            """;
    private static final Pattern FENCE = Pattern.compile(
            "^[ \\t]*```(?:javascript|js)?[ \\t]*\\R(.*?)^[ \\t]*```[ \\t]*$",
            Pattern.CASE_INSENSITIVE | Pattern.MULTILINE | Pattern.DOTALL);

    private AiPlanner() {}

    public static String planJs(String task) {
        return planJs(task, null, false, 960);
    }

    public static String planJs(String task, Boolean visionOverride, boolean grid, int maxWidth) {
        String code = generate(task, null, visionOverride, grid, maxWidth);
        try {
            Context.enter().compileString(code, "<ai>", 1, null);
        } catch (RhinoException e) {
            throw new AiException("The AI returned invalid JavaScript (line " + e.lineNumber() + ").");
        }
        return code;
    }

    public static String generate(String task, PlanFailure failure) {
        return generate(task, failure, null, false, 960);
    }

    public static String generate(String task, PlanFailure failure, Boolean visionOverride, boolean grid, int maxWidth) {
        if (task == null || task.isBlank()) throw new AiException("AI task is empty.");
        AiClient.requireConfigured();
        JsonObject context = ScriptEngine.submitToGameThread(AiPlanner::captureContext);
        boolean useVision = visionOverride != null ? visionOverride : NeuroConfig.get().aiVision;
        boolean skipPausedRetryShot = failure != null
                && ScriptEngine.submitToGameThread(() -> Minecraft.getInstance().screen instanceof net.minecraft.client.gui.screens.PauseScreen);
        String imageDataUrl = (useVision && !skipPausedRetryShot)
                ? GuiApi.captureScreenshotDataUrl(grid, Math.max(0, maxWidth)) : null;
        String prompt = "Minecraft snapshot:\n" + context + "\n\nTask:\n" + task;
        if (imageDataUrl != null) {
            prompt += "\n\nA current game screenshot is attached for visual context.";
        }
        if (failure != null) {
            JsonObject feedback = new JsonObject();
            feedback.addProperty("previousCode", failure.previousCode());
            feedback.addProperty("error", failure.error());
            prompt += "\n\nRepair the script using this execution feedback:\n" + feedback;
        }
        String answer = AiClient.ask(prompt, new AiClient.Options(systemPrompt(), null, null, null, null, imageDataUrl));
        var fence = FENCE.matcher(answer);
        String code = answer.strip();
        if (fence.find()) {
            code = fence.group(1).strip();
            if (fence.find()) throw new AiException("The AI must return one JavaScript script.");
        }
        if (code.isEmpty()) throw new AiException("The AI returned an empty script.");
        return code;
    }

    private static String systemPrompt() {
        return SYSTEM.formatted(
                String.join(", ", McRootApi.FUNCTIONS),
                String.join(", ", PlayerApi.FUNCTIONS),
                String.join(", ", WorldApi.FUNCTIONS),
                String.join(", ", InventoryApi.FUNCTIONS),
                String.join(", ", GuiApi.FUNCTIONS),
                String.join(", ", AiApi.FUNCTIONS),
                "goto, " + String.join(", ", BaritoneBridge.FUNCTIONS));
    }

    private static JsonObject captureContext() {
        Minecraft mc = Minecraft.getInstance();
        var player = mc.player;
        var level = mc.level;
        if (player == null || level == null) throw new AiException("Join a world before planning a script.");

        JsonObject context = new JsonObject();
        var position = player.position();
        JsonObject pos = new JsonObject();
        pos.addProperty("x", position.x);
        pos.addProperty("y", position.y);
        pos.addProperty("z", position.z);
        context.add("pos", pos);
        context.addProperty("dimension", level.dimension().location().toString());
        context.addProperty("health", player.getHealth());
        context.addProperty("hunger", player.getFoodData().getFoodLevel());
        context.addProperty("creative", player.getAbilities().instabuild);
        context.addProperty("selectedSlot", player.getInventory().selected);

        JsonArray inventory = new JsonArray();
        for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
            var stack = player.getInventory().getItem(slot);
            if (stack.isEmpty()) continue;
            JsonObject item = new JsonObject();
            item.addProperty("slot", slot);
            item.addProperty("id", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
            item.addProperty("count", stack.getCount());
            inventory.add(item);
        }
        context.add("inventory", inventory);

        JsonArray nearby = new JsonArray();
        var seen = new HashSet<String>();
        for (BlockPos blockPos : BlockPos.withinManhattan(player.blockPosition(), 3, 2, 3)) {
            if (!level.hasChunkAt(blockPos)) continue;
            var state = level.getBlockState(blockPos);
            if (state.isAir()) continue;
            String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
            if (!seen.add(id)) continue;
            JsonObject block = new JsonObject();
            block.addProperty("id", id);
            block.addProperty("x", blockPos.getX());
            block.addProperty("y", blockPos.getY());
            block.addProperty("z", blockPos.getZ());
            nearby.add(block);
            if (nearby.size() == 16) break;
        }
        context.add("nearbyBlocks", nearby);
        return context;
    }
}
