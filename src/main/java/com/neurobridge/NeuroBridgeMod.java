package com.neurobridge;

import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;
import com.neurobridge.api.BuildScaffolds;
import com.neurobridge.combat.AutoHunt;
import com.neurobridge.combat.CombatGuard;
import com.neurobridge.command.NeuroCommand;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.control.AirRescue;
import net.minecraftforge.client.event.MovementInputUpdateEvent;
import net.minecraftforge.client.event.ScreenEvent;
import com.neurobridge.control.FishingAction;
import com.neurobridge.control.PlayerController;
import com.neurobridge.mcp.ChatInbox;
import com.neurobridge.mcp.FlowGuard;
import net.minecraftforge.client.event.InputEvent;
import com.neurobridge.mcp.McpServer;
import com.neurobridge.mcp.StorageObserver;
import com.neurobridge.mcp.ScreenshotCapture;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import com.neurobridge.script.TelemetryTracker;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraftforge.client.event.ClientChatReceivedEvent;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.client.event.ViewportEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.slf4j.Logger;

@Mod(NeuroBridgeMod.MOD_ID)
public final class NeuroBridgeMod {
    public static final String MOD_ID = "neurobridge_mc";
    public static final Logger LOGGER = LogUtils.getLogger();

    private static boolean freeCursor = Boolean.getBoolean("neurobridge.freeCursor");

    public static boolean freeCursor() { return freeCursor; }

    public NeuroBridgeMod() {
        FMLJavaModLoadingContext.get().getModEventBus().addListener(this::onClientSetup);
        MinecraftForge.EVENT_BUS.register(this);
    }

    private void onClientSetup(FMLClientSetupEvent event) {
        NeuroConfig.load();
        ScriptEngine.get().initialize();
        BaritoneBridge.isNativeAvailable();
        BaritoneBridge.applyConfiguredTimeouts();
        reportBaritone();
        NeuroConfig cfg = NeuroConfig.get();
        if (cfg.mcpEnabled) {
            McpServer.get().start(cfg.mcpHost, cfg.mcpPort);
        }
        LOGGER.info("NeuroBridge initialized.");
    }

    /**
     * Baritone is a requirement, not an optional extra: mine, build, farm, explore and follow are
     * all its processes, and the combat guard defers to its routeing when it is not fighting. Saying
     * so at startup turns a pile of {@code baritone_unavailable} answers later into one clear line.
     */
    private static void reportBaritone() {
        if (BaritoneBridge.isAnyAvailable()) {
            LOGGER.info("NeuroBridge: Baritone is available.");
        } else {
            LOGGER.error("NeuroBridge: Baritone was not found. Navigation tools will answer "
                    + "baritone_unavailable until baritone-1.10.x for Forge 1.20.1 is installed.");
        }
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(NeuroCommand.create("nb"));
        event.getDispatcher().register(NeuroCommand.create("mcp"));
    }

    @SubscribeEvent
    public void onKey(InputEvent.Key event) {
        if (event.getAction() == GLFW.GLFW_PRESS && event.getKey() == GLFW.GLFW_KEY_F8
                && event.getModifiers() == 0) {
            var mc = Minecraft.getInstance();
            if (mc.player != null && mc.screen == null) {
                FlowGuard.manualInput();
                freeCursor = !freeCursor;
                if (freeCursor) mc.mouseHandler.releaseMouse();
                else mc.mouseHandler.grabMouse();
                mc.player.displayClientMessage(net.minecraft.network.chat.Component.literal(
                        freeCursor ? "NeuroBridge: free cursor" : "NeuroBridge: mouse captured"),true);
                return;
            }
        }
        if (event.getAction() == 1) {
            AutoHunt.stop();
            FlowGuard.manualInput();
        }
    }

    @SubscribeEvent
    public void onMouse(InputEvent.MouseButton.Pre event) {
        if (freeCursor && Minecraft.getInstance().screen == null && event.getAction() == GLFW.GLFW_PRESS) {
            event.setCanceled(true);
            return;
        }
        if (event.getAction() == 1) {
            AutoHunt.stop();
            FlowGuard.manualInput();
        }
    }

    // A screen can consume a hotbar key before Forge emits InputEvent.Key.
    @SubscribeEvent
    public void onScreenKey(ScreenEvent.KeyPressed.Pre event) {
        FlowGuard.manualInput();
    }

    @SubscribeEvent
    public void onScreenScroll(ScreenEvent.MouseScrolled.Pre event) {
        FlowGuard.manualInput();
    }

    @SubscribeEvent
    public void onScreenClosing(ScreenEvent.Closing event) {
        StorageObserver.onScreenClosing(event.getScreen());
    }

    @SubscribeEvent
    public void onScroll(InputEvent.MouseScrollingEvent event) {
        FlowGuard.manualInput();
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onMovement(MovementInputUpdateEvent event) {
        if (event.getEntity() instanceof net.minecraft.client.player.LocalPlayer p)
            AirRescue.steer(p, event.getInput());
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            AirRescue.tick();
            FlowGuard.tick();
            BaritoneBridge.updateBuildSettings();
            ScriptEngine.get().onClientTick();
            PlayerController.get().onClientTick();
            TelemetryTracker.get().onClientTick();
            CombatGuard.get().onClientTick(ScriptEngine.get().isRunning() || FishingAction.get().isRunning());
        } else {
            ScriptEngine.get().onClientTickEnd();
            StorageObserver.tick();
            BuildScaffolds.onClientTick();
            FishingAction.get().onClientTick();
            AutoHunt.tick();
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public void onBlockUse(PlayerInteractEvent.RightClickBlock event) {
        StorageObserver.onUse(event);
        if (!event.isCanceled()) BuildScaffolds.onBlockUse(event);
    }

    @SubscribeEvent
    public void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase == TickEvent.Phase.END) McpServer.get().onRenderFrame();
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onCameraAngles(ViewportEvent.ComputeCameraAngles event) {
        ScreenshotCapture.get().onCameraAngles(event);
    }

    @SubscribeEvent
    public void onPlayerLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        AirRescue.reset();
        ChatInbox.get().clear();
        AutoHunt.stop();
        FishingAction.get().disconnected();
        BuildScaffolds.clear();
        StorageObserver.resetForLogout();
        FlowGuard.playerChanged();
        ScriptEngine.get().forgetRetainedMenu();
        ScriptEngine.get().abort();
        PlayerController.get().stopAll();
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onChatReceived(ClientChatReceivedEvent event) {
        if (event instanceof ClientChatReceivedEvent.System system && system.isOverlay()) return;
        boolean system = event.isSystem();
        ChatInbox.get().receive(system ? "system" : "player", system ? null : event.getSender(),
                event.getMessage().getString());
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onClientItemSpawn(EntityJoinLevelEvent event) {
        if (event.getLevel().isClientSide() && event.getEntity() instanceof ItemEntity item) {
            FishingAction.get().onItemSpawn(item);
        }
    }

    @SubscribeEvent
    public void onPlayerClone(ClientPlayerNetworkEvent.Clone event) {
        AutoHunt.stop();
        FishingAction.get().disconnected();
        StorageObserver.reset();
        FlowGuard.playerChanged();
        ScriptEngine.get().playerChanged(event.getOldPlayer(), event.getNewPlayer());
        PlayerController.get().stopAll(false);
    }
}
