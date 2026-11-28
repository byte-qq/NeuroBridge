package com.neurobridge.command;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.neurobridge.ai.AiClient;
import com.neurobridge.ai.AiPlanner;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.mcp.McpServer;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

public final class NeuroCommand {
    private NeuroCommand() {}

    public static LiteralArgumentBuilder<CommandSourceStack> create(String rootName) {
        return Commands.literal(rootName)
                .executes(ctx -> sendStatus(ctx.getSource()))
                .then(Commands.literal("status").executes(ctx -> sendStatus(ctx.getSource())))
                .then(Commands.literal("start").executes(ctx -> {
                    NeuroConfig cfg = NeuroConfig.get();
                    McpServer.get().start(cfg.mcpHost, cfg.mcpPort).thenAccept(ok ->
                            ScriptEngine.runOnGameThread(() -> ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? ("§a[NeuroBridge] MCP started on " + cfg.mcpHost + ":" + cfg.mcpPort)
                                            : "§c[NeuroBridge] Failed to start MCP"), false)));
                    return 1;
                }))
                .then(Commands.literal("stop").executes(ctx -> {
                    McpServer.get().stop();
                    ctx.getSource().sendSuccess(() -> Component.literal("§e[NeuroBridge] MCP stopped"), false);
                    return 1;
                }))
                .then(Commands.literal("restart").executes(ctx -> {
                    NeuroConfig cfg = NeuroConfig.get();
                    McpServer.get().start(cfg.mcpHost, cfg.mcpPort).thenAccept(ok ->
                            ScriptEngine.runOnGameThread(() -> ctx.getSource().sendSuccess(() -> Component.literal(
                                    ok ? ("§a[NeuroBridge] MCP restarted on " + cfg.mcpHost + ":" + cfg.mcpPort)
                                            : "§c[NeuroBridge] Failed to restart MCP"), false)));
                    return 1;
                }))
                .then(Commands.literal("port")
                        .then(Commands.argument("port", IntegerArgumentType.integer(1024, 65535)).executes(ctx -> {
                            int p = IntegerArgumentType.getInteger(ctx, "port");
                            NeuroConfig cfg = NeuroConfig.get();
                            cfg.mcpPort = p;
                            NeuroConfig.save();
                            McpServer.get().start(cfg.mcpHost, p);
                            ctx.getSource().sendSuccess(() -> Component.literal("§a[NeuroBridge] Port set to " + p), false);
                            return 1;
                        })))
                .then(Commands.literal("abort").executes(ctx -> abort(ctx.getSource())))
                .then(Commands.literal("reload").executes(ctx -> {
                    NeuroConfig.load();
                    NeuroConfig cfg = NeuroConfig.get();
                    ctx.getSource().sendSuccess(() -> Component.literal(String.format(
                            "§a[NeuroBridge] Config reloaded (aiEnabled=%s, aiVision=%s, maxTokens=%d)",
                            cfg.aiEnabled, cfg.aiVision, cfg.aiMaxTokens)), false);
                    return 1;
                }))
                .then(Commands.literal("ai")
                        .then(Commands.literal("stop").executes(ctx -> abort(ctx.getSource())))
                        .then(Commands.argument("task", StringArgumentType.greedyString()).executes(ctx ->
                                runAi(ctx.getSource(), StringArgumentType.getString(ctx, "task"), null))))
                .then(Commands.literal("aivision")
                        .then(Commands.argument("task", StringArgumentType.greedyString()).executes(ctx ->
                                runAi(ctx.getSource(), StringArgumentType.getString(ctx, "task"), Boolean.TRUE))))
                .then(Commands.literal("eat").executes(ctx -> runQuickScript(ctx.getSource(), "eatSmart", "mc.log(JSON.stringify(mc.player.eatSmart()))")))
                .then(Commands.literal("sleep").executes(ctx -> runQuickScript(ctx.getSource(), "sleepNearestBed", "mc.log(JSON.stringify(mc.player.sleepNearestBed(32, true)))")))
                .then(Commands.literal("eval")
                        .then(Commands.argument("code", StringArgumentType.greedyString()).executes(ctx -> {
                            String code = StringArgumentType.getString(ctx, "code");
                            try {
                                ScriptEngine.get().startScript(code);
                                ctx.getSource().sendSuccess(() -> Component.literal("§a[NeuroBridge] Script started"), false);
                            } catch (Exception e) {
                                ctx.getSource().sendFailure(Component.literal("§c[NeuroBridge] " + e.getMessage()));
                            }
                            return 1;
                        })));
    }

    private static int abort(CommandSourceStack src) {
        boolean ok = ScriptEngine.get().abort();
        src.sendSuccess(() -> Component.literal(ok
                ? "§e[NeuroBridge] Cancellation requested"
                : "§7[NeuroBridge] No AI request, script or script navigation running"), false);
        return 1;
    }

    private static int runAi(CommandSourceStack src, String task, Boolean visionOverride) {
        try {
            AiClient.requireConfigured();
            ScriptEngine.get().startPlannedScript(failure -> {
                if (failure != null) {
                    ScriptEngine.runOnGameThread(() -> src.sendSuccess(
                            () -> Component.literal("§e[NeuroBridge] AI script failed. Asking for a fix: "
                                    + failure.error()), false));
                }
                String code = AiPlanner.generate(task, failure, visionOverride, false, 960);
                ScriptEngine.runOnGameThread(() -> src.sendSuccess(
                        () -> Component.literal("§a[NeuroBridge] AI script started"), false));
                return code;
            }).whenComplete((result, failure) -> {
                if (failure != null) ScriptEngine.runOnGameThread(() ->
                        src.sendFailure(Component.literal("§c[NeuroBridge] " + failure.getMessage())));
            });
            src.sendSuccess(() -> Component.literal("§b[NeuroBridge] Thinking..."), false);
            return 1;
        } catch (IllegalStateException | AiClient.AiException e) {
            src.sendFailure(Component.literal("§c[NeuroBridge] " + e.getMessage()));
            return 0;
        }
    }

    private static int runQuickScript(CommandSourceStack src, String label, String code) {
        try {
            ScriptEngine.get().startScript(code);
            src.sendSuccess(() -> Component.literal("§a[NeuroBridge] " + label + " started"), false);
        } catch (Exception e) {
            src.sendFailure(Component.literal("§c[NeuroBridge] " + e.getMessage()));
        }
        return 1;
    }

    private static int sendStatus(CommandSourceStack src) {
        McpServer srv = McpServer.get();
        String msg = String.format(
                "§b[NeuroBridge]§r MCP: %s (%s:%d) | Baritone: native=%s any=%s | Script: %s",
                srv.isRunning() ? "§aON§r" : "§cOFF§r",
                NeuroConfig.get().mcpHost,
                srv.isRunning() ? srv.getPort() : NeuroConfig.get().mcpPort,
                BaritoneBridge.isNativeAvailable(),
                BaritoneBridge.isAnyAvailable(),
                ScriptEngine.get().isRunning() ? "running" : "idle"
        );
        src.sendSuccess(() -> Component.literal(msg), false);
        return 1;
    }
}
