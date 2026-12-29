package com.neurobridge.command;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.neurobridge.combat.AutoHunt;
import com.neurobridge.combat.CombatGuard;
import com.neurobridge.combat.CombatMode;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.mcp.McpServer;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

import java.util.Locale;
import java.util.function.Consumer;

public final class NeuroCommand {
    // Brigadier dispatch and completion messages both run on the client thread.
    private static boolean mcpConfigChangePending;

    private NeuroCommand() {}

    public static LiteralArgumentBuilder<CommandSourceStack> create(String rootName) {
        return Commands.literal(rootName)
                .executes(ctx -> sendStatus(ctx.getSource()))
                .then(Commands.literal("hunt").executes(ctx -> { AutoHunt.menu(); return 1; })
                        .then(Commands.literal("off").executes(ctx -> { AutoHunt.stop(); return 1; })))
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
                // Interactive command requires unprivileged ports (1024-65535); neurobridge.json accepts 1-65535.
                .then(Commands.literal("port")
                        .then(Commands.argument("port", IntegerArgumentType.integer(NeuroConfig.COMMAND_MIN_PORT, NeuroConfig.MAX_PORT))
                                .executes(ctx -> changePort(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "port")))))
                .then(Commands.literal("abort").executes(ctx -> {
                    boolean ok = ScriptEngine.get().abort();
                    ctx.getSource().sendSuccess(() -> Component.literal(ok
                            ? "§e[NeuroBridge] Cancellation requested"
                            : "§7[NeuroBridge] No script or script navigation running"), false);
                    return 1;
                }))
                .then(Commands.literal("reload").executes(ctx -> reload(ctx.getSource())))
                .then(Commands.literal("combat")
                        .executes(ctx -> sendCombat(ctx.getSource()))
                        .then(Commands.literal("on").executes(ctx -> setCombat(ctx.getSource(), CombatMode.AUTO)))
                        .then(Commands.literal("auto").executes(ctx -> setCombat(ctx.getSource(), CombatMode.AUTO)))
                        .then(Commands.literal("off").executes(ctx -> setCombat(ctx.getSource(), CombatMode.OFF)))
                        .then(Commands.literal("advisory").executes(ctx -> setCombat(ctx.getSource(), CombatMode.ADVISORY)))
                        .then(Commands.argument("mode", StringArgumentType.word())
                                .executes(ctx -> {
                                    String mode = CombatMode.parse(StringArgumentType.getString(ctx, "mode"));
                                    return mode == null
                                            ? mcpFailure(ctx.getSource(), "Unknown combat mode; use on, off or advisory")
                                            : setCombat(ctx.getSource(), mode);
                                })))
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

    private static int changePort(CommandSourceStack source, int port) {
        if (mcpConfigChangePending) return mcpFailure(source, "An MCP settings change is still in progress");
        NeuroConfig config = NeuroConfig.get();
        McpServer server = McpServer.get();
        if (server.isListeningOn(config.mcpHost, port)) {
            savePort(source, config, port);
        } else {
            startForConfig(config.mcpHost, port, ok -> {
                if (ok) savePort(source, config, port);
                else mcpFailure(source, "Could not open MCP on " + config.mcpHost + ":" + port + ". " + listenerStatus(server));
            });
        }
        return 1;
    }

    private static void savePort(CommandSourceStack source, NeuroConfig config, int port) {
        config.mcpPort = port;
        if (NeuroConfig.save()) mcpSuccess(source, "MCP listening on " + config.mcpHost + ":" + port + " (saved)");
        else mcpFailure(source, "MCP listening on " + config.mcpHost + ":" + port + ", but the config could not be saved");
    }

    private static int reload(CommandSourceStack source) {
        if (mcpConfigChangePending) return mcpFailure(source, "An MCP settings change is still in progress");
        NeuroConfig before = NeuroConfig.get();
        McpServer server = McpServer.get();
        if (!NeuroConfig.load()) return mcpFailure(source, "Could not load neurobridge.json. " + listenerStatus(server));
        NeuroConfig config = NeuroConfig.get();
        BaritoneBridge.applyConfiguredTimeouts();
        if (!config.mcpEnabled) {
            server.stop();
            mcpSuccess(source, "Config reloaded. MCP disabled");
            return 1;
        }
        boolean changed = !before.mcpEnabled || before.mcpPort != config.mcpPort || !before.mcpHost.equals(config.mcpHost);
        if (!changed && server.isListeningOn(config.mcpHost, config.mcpPort)) {
            mcpSuccess(source, "Config reloaded. " + listenerStatus(server));
        } else {
            startForConfig(config.mcpHost, config.mcpPort, ok -> {
                if (ok) mcpSuccess(source, "Config reloaded. " + listenerStatus(server));
                else mcpFailure(source, "Config loaded, but MCP could not start on "
                        + config.mcpHost + ":" + config.mcpPort + ". " + listenerStatus(server));
            });
        }
        return 1;
    }

    private static void startForConfig(String host, int port, Consumer<Boolean> finished) {
        McpServer server = McpServer.get();
        mcpConfigChangePending = true;
        server.start(host, port).whenComplete((started, error) -> ScriptEngine.runOnGameThread(() -> {
            mcpConfigChangePending = false;
            finished.accept(error == null && Boolean.TRUE.equals(started) && server.isListeningOn(host, port));
        }));
    }

    private static String listenerStatus(McpServer server) {
        return server.isRunning() ? "MCP listening on " + server.getHost() + ":" + server.getPort() : "MCP is offline";
    }

    private static void mcpSuccess(CommandSourceStack source, String message) {
        source.sendSuccess(() -> Component.literal("§a[NeuroBridge] " + message), false);
    }

    private static int mcpFailure(CommandSourceStack source, String message) {
        source.sendFailure(Component.literal("§c[NeuroBridge] " + message));
        return 0;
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

    /** Reports the combat mode and what the guard is doing right now. */
    private static int sendCombat(CommandSourceStack src) {
        String mode = NeuroConfig.get().combatMode;
        src.sendSuccess(() -> Component.literal("§b[NeuroBridge]§r Combat: §e" + mode
                + "§r (guard " + guardState() + ")"), false);
        return 1;
    }

    /**
     * Sets {@code combatMode} from the command line. The mode lives in the config file, so the
     * change is saved immediately instead of being lost at the next restart.
     */
    private static int setCombat(CommandSourceStack src, String mode) {
        NeuroConfig config = NeuroConfig.get();
        config.combatMode = mode;
        boolean saved = NeuroConfig.save();
        src.sendSuccess(() -> Component.literal("§a[NeuroBridge] Combat: " + mode + ", guard "
                + guardState() + (saved ? " (saved)" : " (could not save neurobridge.json)")), false);
        return 1;
    }

    private static String guardState() {
        return CombatGuard.get().state().name().toLowerCase(Locale.ROOT);
    }

    private static int sendStatus(CommandSourceStack src) {        McpServer srv = McpServer.get();
        String msg = String.format(
                "§b[NeuroBridge]§r MCP: %s (%s:%d) | Baritone: native=%s any=%s | Script: %s",
                srv.isRunning() ? "§aON§r" : "§cOFF§r",
                srv.isRunning() ? srv.getHost() : NeuroConfig.get().mcpHost,
                srv.isRunning() ? srv.getPort() : NeuroConfig.get().mcpPort,
                BaritoneBridge.isNativeAvailable(),
                BaritoneBridge.isAnyAvailable(),
                ScriptEngine.get().isRunning() ? "running" : "idle"
        );
        src.sendSuccess(() -> Component.literal(msg), false);
        return 1;
    }
}
