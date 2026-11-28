package com.neurobridge;

import com.mojang.logging.LogUtils;
import com.neurobridge.command.NeuroCommand;
import com.neurobridge.config.NeuroConfig;
import com.neurobridge.control.PlayerController;
import com.neurobridge.mcp.McpServer;
import com.neurobridge.script.BaritoneBridge;
import com.neurobridge.script.ScriptEngine;
import com.neurobridge.script.TelemetryTracker;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.slf4j.Logger;

@Mod(NeuroBridgeMod.MOD_ID)
public final class NeuroBridgeMod {
    public static final String MOD_ID = "neurobridge";
    public static final Logger LOGGER = LogUtils.getLogger();

    public NeuroBridgeMod() {
        FMLJavaModLoadingContext.get().getModEventBus().addListener(this::onClientSetup);
        MinecraftForge.EVENT_BUS.register(this);
    }

    private void onClientSetup(FMLClientSetupEvent event) {
        NeuroConfig.load();
        ScriptEngine.get().initialize();
        BaritoneBridge.isNativeAvailable();
        NeuroConfig cfg = NeuroConfig.get();
        if (cfg.mcpEnabled) {
            McpServer.get().start(cfg.mcpHost, cfg.mcpPort);
        }
        LOGGER.info("NeuroBridge initialized.");
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(NeuroCommand.create("nb"));
        event.getDispatcher().register(NeuroCommand.create("mcp"));
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            ScriptEngine.get().onClientTick();
            PlayerController.get().onClientTick();
            TelemetryTracker.get().onClientTick();
        } else {
            ScriptEngine.get().onClientTickEnd();
        }
    }

    @SubscribeEvent
    public void onPlayerLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        ScriptEngine.get().abort();
        PlayerController.get().stopAll();
    }

    @SubscribeEvent
    public void onPlayerClone(ClientPlayerNetworkEvent.Clone event) {
        // Смерть/респавн или переход между измерениями: сохранённые координаты и накопленный
        // ввод относятся уже к другому миру. Скрипт намеренно не абортим (портал может быть
        // частью задачи), но движение, копание и использование предмета сбрасываем, иначе
        // breakingPos из старого измерения продолжит ломать блоки по тем же координатам.
        PlayerController.get().stopAll();
    }
}
