package com.neurobridge.mcp;

import com.neurobridge.mcp.ChestRegistry.ChestEntry;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import com.neurobridge.mcp.StorageIndex.Entry;
import com.neurobridge.mcp.StorageIndex.Spot;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Client-thread storage observation state machine. Separated from Minecraft static singletons
 * so tests execute the exact production validation, fingerprinting and close decision path.
 */
final class StorageObservationCore {
    record Target(Object level, Object player, Point pos, Object block,
                  ChestEntry chest, Object first, Object second,
                  Path file, String dimension, Object owner) {}

    interface Env {
        boolean isSameThread();
        Object level();
        Object player();
        boolean playerAlive();
        Object openMenu();
        Object screen();
        Object screenMenu(Object screen);
        long tickNow();
        long inputEpoch();
        boolean sameSource(Target target);
        CompletableFuture<Boolean> verifyBacking(Target target, int containerId);
        boolean menuSynced(Object owner, Object menu);
        void chestBlocked(Object owner);
        boolean isChestMenu(Object menu);
        int menuContainerId(Object menu);
        int menuSlotCount(Object menu);
        int chestSlotCount(Object menu);
        boolean cursorEmpty(Object menu);
        void readSlot(Object menu, int index, StorageSlotFingerprint.Slot out);
        String itemId(Object rawItem);
        long epochSecond();
        void remember(Path file, Entry entry);
        void flush(Path file);
        void flushAndInvalidate(Path file);
        void flushAndResetSession(Path file);
    }

    private MenuExchange exchange = new MenuExchange();
    private Target active;
    private Object menu;
    private CompletableFuture<Boolean> backing;
    private Map<String, Integer> last;
    private final StorageSlotFingerprint fingerprint = new StorageSlotFingerprint();

    boolean busy() {
        return exchange.busy();
    }

    boolean hasActive() {
        return active != null;
    }

    ChestEntry activeChest() {
        return active == null ? null : active.chest();
    }

    void reset(Env env) {
        discard(env, true, false);
        exchange = new MenuExchange();
    }

    void resetForLogout(Env env) {
        discard(env, true, true);
        exchange = new MenuExchange();
    }

    void discard(Env env) {
        discard(env, false, false);
    }

    private void discard(Env env, boolean invalidateCache, boolean clearSession) {
        Path flushFile = active != null ? active.file() : null;
        active = null;
        menu = null;
        backing = null;
        last = null;
        fingerprint.reset();
        exchange.discard();
        if (clearSession) {
            env.flushAndResetSession(flushFile);
        } else if (invalidateCache) {
            env.flushAndInvalidate(flushFile);
        } else if (flushFile != null) {
            env.flush(flushFile);
        }
    }

    void abandon(Env env, Object owner) {
        if (active != null && active.owner() == owner) discard(env);
    }

    boolean beginUse(Env env, int sequence, boolean managed) {
        return exchange.use(sequence, env.tickNow(), env.inputEpoch(), managed);
    }

    void activate(Target target) {
        active = target;
    }

    private void observeAndDiscard(Env env) {
        observe(env);
        if (active != null) discard(env);
    }

    void beforeOpen(Env env) {
        if (active == null) return;
        if (menu != null) {
            observeAndDiscard(env);
        } else if (env.player() == null || env.openMenu() != null || env.screen() != null) {
            discard(env);
        }
    }

    void beforeClose(Env env) {
        if (active == null || menu == null) return;
        observeAndDiscard(env);
    }

    void onScreenClosing(Env env, Object closing) {
        if (active == null || menu == null || closing == null || env.screen() != closing) return;
        observeAndDiscard(env);
    }

    void opened(Env env, Object opened, boolean compatible) {
        if (active == null) return;
        exchange.open(opened, env.screen(), compatible);
        menu = opened;
        validate(env);
    }

    void content(Env env, int containerId, int itemCount) {
        if (active == null || containerId == 0) return;
        boolean complete = menu != null && env.menuContainerId(menu) == containerId
                && itemCount == env.menuSlotCount(menu);
        exchange.content(menu, env.screen(), complete);
        tick(env);
    }

    void acknowledge(Env env, int sequence) {
        if (exchange.acknowledge(sequence) && active != null && active.chest() != null && active.owner() != null) {
            env.chestBlocked(active.owner());
        }
        if (active != null) tick(env);
    }

    boolean validate(Env env) {
        if (active == null) return false;
        if (env.level() != active.level()
                || env.player() != active.player()
                || !env.playerAlive()
                || !exchange.valid(env.tickNow(), env.inputEpoch(), env.openMenu(), env.screen())
                || (menu != null && env.screenMenu(env.screen()) != menu)
                || !env.sameSource(active)) {
            discard(env);
            return false;
        }
        return true;
    }

    void tick(Env env) {
        if (!validate(env)) return;
        if (exchange.ready()) {
            if (backing == null) backing = env.verifyBacking(active, env.menuContainerId(menu));
            if (!backing.isDone()) return;
            if (!backing.getNow(false)) {
                discard(env);
                return;
            }
            exchange.confirm();
            if (active.owner() != null && !env.menuSynced(active.owner(), menu)) {
                discard(env);
                return;
            }
        }
        observe(env);
    }

    boolean tracks(Env env, Object owner) {
        return validate(env) && active.owner() == owner;
    }

    boolean confirmed(Env env, Object owner, Object expected) {
        return tracks(env, owner) && exchange.confirmed() && expected == menu;
    }

    boolean matches(Env env, Object opened, Point at) {
        return validate(env) && exchange.confirmed() && menu == opened && active.chest() != null
                && (at.equals(active.chest().pos()) || at.equals(active.chest().partner()));
    }

    boolean matches(Env env, Object opened, ChestEntry source) {
        return matches(env, opened, source.pos())
                && source.pos().equals(active.chest().pos())
                && source.type().equals(active.chest().type())
                && Objects.equals(source.partner(), active.chest().partner());
    }

    private static Spot spot(String dimension, Point point) {
        return point == null ? null : new Spot(dimension, point.x(), point.y(), point.z());
    }

    void observe(Env env) {
        if (menu == null || !env.isChestMenu(menu) || !exchange.confirmed() || !validate(env)
                || active.file() == null || !env.cursorEmpty(menu)) return;
        int size = env.chestSlotCount(menu);
        if (!fingerprint.update(size, (index, out) -> env.readSlot(menu, index, out))) return;
        Map<String, Integer> items = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) {
            Object rawItem = fingerprint.itemAt(i);
            if (rawItem != null) {
                items.merge(env.itemId(rawItem), fingerprint.countAt(i), Integer::sum);
            }
        }
        if (items.equals(last)) return;
        last = items;
        env.remember(active.file(), new Entry(spot(active.dimension(), active.chest().pos()),
                spot(active.dimension(), active.chest().partner()),
                env.epochSecond(), Map.copyOf(items)));
    }
}
