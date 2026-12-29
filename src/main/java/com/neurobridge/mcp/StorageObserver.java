package com.neurobridge.mcp;

import com.neurobridge.api.ApiFailure;
import com.neurobridge.mcp.ChestRegistry.ChestEntry;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import com.neurobridge.mcp.StorageIndex.Entry;
import com.neurobridge.mcp.StorageObservationCore.Env;
import com.neurobridge.mcp.StorageObservationCore.Target;
import com.neurobridge.script.ScriptEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;

import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;

/** Client-thread only. Pair a local block use with the initial full menu sync. */
public final class StorageObserver {
    public static final int OPEN_TICKS = MenuExchange.TIMEOUT;
    private StorageObserver() {}

    private static final StorageObservationCore CORE = new StorageObservationCore();
    private static final Env ENV = new LiveEnv();

    private static final class LiveEnv implements Env {
        @Override
        public boolean isSameThread() {
            return Minecraft.getInstance().isSameThread();
        }

        @Override
        public Object level() {
            return Minecraft.getInstance().level;
        }

        @Override
        public Object player() {
            return Minecraft.getInstance().player;
        }

        @Override
        public boolean playerAlive() {
            var p = Minecraft.getInstance().player;
            return p != null && p.isAlive();
        }

        @Override
        public Object openMenu() {
            var p = Minecraft.getInstance().player;
            if (p == null || p.containerMenu == p.inventoryMenu) return null;
            return p.containerMenu;
        }

        @Override
        public Object screen() {
            return Minecraft.getInstance().screen;
        }

        @Override
        public Object screenMenu(Object screen) {
            return screen instanceof AbstractContainerScreen<?> gui ? gui.getMenu() : null;
        }

        @Override
        public long tickNow() {
            return ScriptEngine.get().getClientTicks();
        }

        @Override
        public long inputEpoch() {
            return FlowGuard.inputEpoch();
        }

        @Override
        public boolean sameSource(Target t) {
            ClientLevel level = (ClientLevel) t.level();
            BlockPos at = pos(t.pos());
            if (!level.hasChunkAt(at) || !level.getBlockState(at).is((Block) t.block())) return false;
            if (t.chest() == null) return true;
            return t.first() != null && level.hasChunkAt(pos(t.chest().pos()))
                    && t.first() == level.getBlockEntity(pos(t.chest().pos()))
                    && (t.chest().partner() == null || t.second() != null && level.hasChunkAt(pos(t.chest().partner()))
                    && t.second() == level.getBlockEntity(pos(t.chest().partner())))
                    && t.chest().equals(ChestInspection.canonicalizeChest(level, at));
        }

        @Override
        public CompletableFuture<Boolean> verifyBacking(Target target, int containerId) {
            return StorageObserver.verifyBacking(Minecraft.getInstance(), target, containerId);
        }

        @Override
        public boolean menuSynced(Object owner, Object menu) {
            return ScriptEngine.menuSynced(owner, (AbstractContainerMenu) menu);
        }

        @Override
        public void chestBlocked(Object owner) {
            ScriptEngine.chestBlocked(owner);
        }

        @Override
        public boolean isChestMenu(Object menu) {
            return menu instanceof ChestMenu;
        }

        @Override
        public int menuContainerId(Object menu) {
            return ((AbstractContainerMenu) menu).containerId;
        }

        @Override
        public int menuSlotCount(Object menu) {
            return ((AbstractContainerMenu) menu).slots.size();
        }

        @Override
        public int chestSlotCount(Object menu) {
            return ((ChestMenu) menu).getRowCount() * 9;
        }

        @Override
        public boolean cursorEmpty(Object menu) {
            return ((AbstractContainerMenu) menu).getCarried().isEmpty();
        }

        @Override
        public void readSlot(Object menu, int index, StorageSlotFingerprint.Slot out) {
            var stack = ((AbstractContainerMenu) menu).getSlot(index).getItem();
            if (!stack.isEmpty()) out.set(stack.getItem(), stack.getCount());
        }

        @Override
        public String itemId(Object rawItem) {
            return BuiltInRegistries.ITEM.getKey((Item) rawItem).toString();
        }

        @Override
        public long epochSecond() {
            return Instant.now().getEpochSecond();
        }

        @Override
        public void remember(Path file, Entry entry) {
            StorageMemory.remember(file, entry);
        }

        @Override
        public void flush(Path file) {
            StorageMemory.flush(file);
        }

        @Override
        public void flushAndInvalidate(Path file) {
            StorageMemory.flushAndInvalidate(file);
        }

        @Override
        public void flushAndResetSession(Path file) {
            StorageMemory.flushAndResetSession(file);
        }
    }

    static StorageMemory.Context current() {
        return ScriptEngine.submitToGameThread(() -> context(Minecraft.getInstance()));
    }

    private static StorageMemory.Context context(Minecraft mc) {
        String key = ChestRegistry.currentWorldKey(mc);
        var server = mc.getSingleplayerServer();
        Path root = server != null ? server.getWorldPath(LevelResource.ROOT).resolve("neurobridge-observed")
                : mc.gameDirectory.toPath().resolve("config/neurobridge-observed").resolve(key.substring(4));
        return new StorageMemory.Context(root.resolve(mc.player.getUUID() + ".json"),
                mc.level.dimension().location().toString(), mc.player.blockPosition());
    }

    public static void reset() {
        CORE.reset(ENV);
    }

    public static void resetForLogout() {
        CORE.resetForLogout(ENV);
    }

    public static void abandon(Object owner) {
        CORE.abandon(ENV, owner);
    }

    public static boolean busy() {
        return CORE.busy();
    }

    private static BlockPos pos(Point p) {
        return new BlockPos(p.x(), p.y(), p.z());
    }

    private static Point point(BlockPos p) {
        return new Point(p.getX(), p.getY(), p.getZ());
    }

    public static void onUse(PlayerInteractEvent.RightClickBlock event) {
        Minecraft mc = Minecraft.getInstance();
        if (!mc.isSameThread() || mc.level == null || mc.player == null || event.getEntity() != mc.player) return;
        CORE.discard(ENV);
        var prediction = mc.level.getBlockStatePredictionHandler();
        if (!prediction.isPredicting()) return;
        BlockPos at = event.getPos().immutable();
        Object owner = ScriptEngine.menuUse(at);
        ChestEntry chest = ChestInspection.canonicalizeChest(mc.level, at);
        // Even a modded block can send a generic chest screen. Drain any older block use.
        if (!CORE.beginUse(ENV, prediction.currentSequence(), owner != null)) return;
        if (owner == null && chest == null) return;
        if (mc.player.containerMenu != mc.player.inventoryMenu || mc.screen != null || mc.player.isShiftKeyDown()
                || event.isCanceled() || !mc.player.isAlive()) return;
        StorageMemory.Context context = null;
        if (chest != null) {
            try {
                context = context(mc);
            } catch (ApiFailure ignored) {
                return; // No storage memory or managed chest on public connections.
            }
        }
        CORE.activate(new Target(mc.level, mc.player, point(at), mc.level.getBlockState(at).getBlock(), chest,
                chest == null ? null : mc.level.getBlockEntity(pos(chest.pos())),
                chest == null || chest.partner() == null ? null : mc.level.getBlockEntity(pos(chest.partner())),
                context == null ? null : context.file(),
                context == null ? null : context.dimension(),
                owner));
    }

    public static void beforeOpen() {
        CORE.beforeOpen(ENV);
    }

    public static void beforeClose() {
        CORE.beforeClose(ENV);
    }

    public static void onScreenClosing(Screen closing) {
        if (!ENV.isSameThread()) return;
        CORE.onScreenClosing(ENV, closing);
    }

    public static void opened(ClientboundOpenScreenPacket packet) {
        if (!CORE.hasActive()) return;
        var mc = Minecraft.getInstance();
        var opened = mc.player == null ? null : mc.player.containerMenu;
        boolean compatible = opened != null && opened != mc.player.inventoryMenu
                && opened.containerId > 0 && opened.containerId == packet.getContainerId()
                && opened.getType() == packet.getType()
                && mc.screen instanceof AbstractContainerScreen<?> gui && gui.getMenu() == opened;
        ChestEntry chestTarget = CORE.activeChest();
        if (chestTarget != null) {
            boolean paired = chestTarget.partner() != null;
            compatible &= opened instanceof ChestMenu chest && chest.getClass() == ChestMenu.class
                    && packet.getType() == (paired ? MenuType.GENERIC_9x6 : MenuType.GENERIC_9x3)
                    && MenuExchange.chestShape(chest.getRowCount(), chest.slots.size(), paired);
        } else if (opened instanceof ChestMenu) {
            compatible = false;
        }
        CORE.opened(ENV, opened, compatible);
    }

    public static void content(ClientboundContainerSetContentPacket packet) {
        CORE.content(ENV, packet.getContainerId(), packet.getItems().size());
    }

    public static void acknowledge(int sequence) {
        CORE.acknowledge(ENV, sequence);
    }

    /** Read server objects only on the integrated server thread. LAN has no such witness. */
    private static CompletableFuture<Boolean> verifyBacking(Minecraft mc, Target target, int id) {
        var server = mc.getSingleplayerServer();
        if (server == null || target.chest() == null) return CompletableFuture.completedFuture(true);
        var uuid = ((LocalPlayer) target.player()).getUUID();
        var dimension = ((ClientLevel) target.level()).dimension();
        var first = pos(target.chest().pos());
        var second = target.chest().partner() == null ? null : pos(target.chest().partner());
        return server.submit(() -> {
            var player = server.getPlayerList().getPlayer(uuid);
            if (player == null || player.level().dimension() != dimension
                    || !(player.containerMenu instanceof ChestMenu chest) || chest.containerId != id) return false;
            var level = player.serverLevel();
            if (!level.hasChunkAt(first) || !(level.getBlockEntity(first) instanceof Container a)) return false;
            if (second == null) return chest.getContainer() == a;
            return level.hasChunkAt(second) && level.getBlockEntity(second) instanceof Container b
                    && chest.getContainer() instanceof CompoundContainer pair && pair.contains(a) && pair.contains(b);
        }).exceptionally(error -> false);
    }

    public static void tick() {
        CORE.tick(ENV);
    }

    public static boolean tracks(Object owner) {
        return CORE.tracks(ENV, owner);
    }

    public static boolean confirmed(Object owner, AbstractContainerMenu expected) {
        return CORE.confirmed(ENV, owner, expected);
    }

    public static boolean matches(ChestMenu opened, BlockPos at) {
        return matches(opened, point(at));
    }

    static boolean matches(ChestMenu opened, Point at) {
        return CORE.matches(ENV, opened, at);
    }

    static boolean matches(ChestMenu opened, ChestEntry source) {
        return CORE.matches(ENV, opened, source);
    }

    public static void observe() {
        CORE.observe(ENV);
    }
}
