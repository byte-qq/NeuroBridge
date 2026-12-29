package com.neurobridge.script;

import com.neurobridge.api.StatusNumbers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * Lightweight passive telemetry observer for fast agent feedback:
 * - Hooks Baritone logger messages without touching vanilla chat
 * - Tracks movement stall ONLY while Baritone is actively navigating and not breaking/paused
 * - Tracks significant incoming damage outside intentional melee attacks
 * - Powers live script/status diagnostics and reactive script/watch wakeups
 */
public final class TelemetryTracker {
    private static final TelemetryTracker INSTANCE = new TelemetryTracker();
    private static final int MAX_MESSAGES = 30;

    public record BaritoneEntry(long tsMs, String text, boolean warning) {}

    private final Object signalLock = new Object();
    private final Deque<BaritoneEntry> baritoneEntries = new ArrayDeque<>();

    private volatile String progressLabel = "";
    private volatile long progressTsMs = 0L;

    /**
     * Monotonic counter and text of the most recent Baritone warning. A caller snapshots
     * {@link #getWarningSequence()} before an action; {@link #getWarningSince(long)} then
     * answers only for warnings that arrived after that point, without timestamp races.
     */
    private volatile long warningSequence = 0L;
    private final String warningEpoch = java.util.UUID.randomUUID().toString();
    private volatile String lastWarningText = "";

    private Vec3 lastMovePos = null;
    private volatile long lastMoveMs = 0L;
    private volatile long currentStallMs = 0L;

    private float prevHp = -1.0F;
    private volatile long lastDamageMs = 0L;
    private volatile long damageSequence;
    private volatile float lastDamageAmount = 0.0F;
    private volatile long lastCombatAttackMs = 0L;

    private TelemetryTracker() {}

    public static TelemetryTracker get() {
        return INSTANCE;
    }

    public void setProgress(String label) {
        this.progressLabel = label != null ? label : "";
        this.progressTsMs = System.currentTimeMillis();
        // Script reporting progress resets stall clock
        this.lastMoveMs = System.nanoTime() / 1_000_000L;
        this.currentStallMs = 0L;
    }

    /** Last progress label a running script reported, or an empty string. */
    public String getProgressLabel() {
        return progressLabel;
    }

    public void markCombatAttack() {
        this.lastCombatAttackMs = System.currentTimeMillis();
    }

    public void onBaritoneMessage(String raw) {
        String clean = BaritoneMessage.clean(raw);
        if (clean.isEmpty()) return;
        boolean warn = BaritoneMessage.isWarning(clean);

        long now = System.currentTimeMillis();
        synchronized (baritoneEntries) {
            if (baritoneEntries.size() >= MAX_MESSAGES) {
                baritoneEntries.pollFirst();
            }
            baritoneEntries.addLast(new BaritoneEntry(now, clean, warn));
            if (warn) {
                lastWarningText = clean;
                warningSequence++;
            }
        }
        if (warn) notifyWaiters();
    }

    public void onClientTick() {
        Minecraft mc = Minecraft.getInstance();
        long now = System.currentTimeMillis();
        long movementMs = System.nanoTime() / 1_000_000L;

        if (mc.player == null || mc.level == null || mc.isPaused()) {
            resetTransientState(movementMs);
            return;
        }

        // 1. Damage tracking (ignores intentional combat hits and tiny scratches < 2 HP in watch)
        float hp = mc.player.getHealth();
        if (prevHp >= 0.0F && hp < prevHp - 0.1F) {
            float delta = prevHp - hp;
            boolean inActiveCombat = (now - lastCombatAttackMs) < 2500L;
            if (!inActiveCombat) {
                if (now - lastDamageMs > 1500L) {
                    lastDamageAmount = delta;
                } else {
                    lastDamageAmount += delta;
                }
                lastDamageMs = now;
                damageSequence++;
                if (lastDamageAmount >= 2.0F) {
                    notifyWaiters();
                }
            }
        }
        prevHp = hp;

        // 2. Movement stall detection strictly while Baritone is actively trying to navigate
        boolean breakingNow = (mc.gameMode != null && mc.gameMode.isDestroying()) || mc.player.swinging;
        boolean navActive = mc.screen == null && !breakingNow && BaritoneBridge.isActuallyNavigatingFast();

        if (navActive) {
            Vec3 pos = mc.player.position();
            if (lastMovePos == null || pos.distanceToSqr(lastMovePos) >= 0.09) {
                lastMovePos = pos;
                lastMoveMs = movementMs;
                currentStallMs = 0L;
            } else {
                long stalled = movementMs - lastMoveMs;
                long prevStall = currentStallMs;
                currentStallMs = stalled;
                if (prevStall < 3000L && stalled >= 3000L) {
                    notifyWaiters();
                }
            }
        } else {
            lastMovePos = mc.player.position();
            lastMoveMs = movementMs;
            currentStallMs = 0L;
        }
    }

    public void onScriptFinished() {
        notifyWaiters();
    }

    private void resetTransientState(long movementMs) {
        lastMovePos = null;
        lastMoveMs = movementMs;
        currentStallMs = 0L;
        prevHp = -1.0F;
    }

    private void notifyWaiters() {
        synchronized (signalLock) {
            signalLock.notifyAll();
        }
    }

    public long getCurrentStallMs() {
        return currentStallMs;
    }

    public String getLatestWarningSince(long sinceMs) {
        synchronized (baritoneEntries) {
            BaritoneEntry latest = null;
            for (BaritoneEntry e : baritoneEntries) {
                if (e.warning() && e.tsMs() >= sinceMs) {
                    latest = e;
                }
            }
            return latest != null ? latest.text() : null;
        }
    }

    /** Current warning counter, to snapshot before an action. */
    public long getWarningSequence() {
        return warningSequence;
    }

    /**
     * Text of the most recent warning, but only if one arrived after {@code sequence} was
     * sampled. Returns {@code null} when nothing new failed.
     */
    public String getWarningSince(long sequence) {
        return warningSequence > sequence ? lastWarningText : null;
    }

    /** Text of the most recent warning regardless of age, or an empty string. */
    public String getLastWarningText() {
        return lastWarningText;
    }

    public List<BaritoneEntry> getEntriesSince(long sinceMs, boolean warningsOnly) {
        List<BaritoneEntry> out = new ArrayList<>();
        synchronized (baritoneEntries) {
            for (BaritoneEntry e : baritoneEntries) {
                if (e.tsMs() >= sinceMs && (!warningsOnly || e.warning())) {
                    out.add(e);
                }
            }
        }
        return out;
    }

    /**
     * Reactive wait used by MCP script/watch: returns early on finish, Baritone warning,
     * movement stall, or significant unexpected damage without aborting the script itself.
     */
    public String awaitWatch(long timeoutMs, long stallThresholdMs, boolean watchWarnings, boolean watchDamage) {
        if (timeoutMs < 200 || timeoutMs > 120_000) throw new IllegalArgumentException("Invalid watch duration");
        long start = System.nanoTime();
        long warnBaseline = warningSequence;
        long damageBaseline = damageSequence;
        ScriptEngine eng = ScriptEngine.get();

        while (true) {
            if (!eng.isRunning()) {
                return eng.getLastError() != null && !eng.getLastError().isEmpty()
                        ? "script_failed" : "script_finished";
            }
            if (watchWarnings && warningSequence != warnBaseline) {
                return "baritone_warning";
            }
            if (stallThresholdMs > 0 && currentStallMs >= stallThresholdMs) {
                return "stalled";
            }
            if (watchDamage && damageSequence != damageBaseline && lastDamageAmount >= 2.0F) {
                return "damage_taken";
            }
            long rem = timeoutMs - (System.nanoTime() - start) / 1_000_000L;
            if (rem <= 0) {
                return "timeout";
            }
            synchronized (signalLock) {
                try {
                    signalLock.wait(Math.min(150L, rem));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return "interrupted";
                }
            }
        }
    }

    public JsonObject buildSnapshot(long sinceMs) {
        return buildSnapshot(sinceMs, false, null);
    }

    public JsonObject buildSnapshot(long sinceMs, boolean compact, String warningAfter) {
        JsonObject o = new JsonObject();
        o.addProperty("progress", progressLabel);
        o.addProperty("progressAgeMs", progressTsMs > 0 ? Math.max(0L, System.currentTimeMillis() - progressTsMs) : -1L);
        o.addProperty("stallSeconds", StatusNumbers.oneDecimal(currentStallMs / 1000.0));

        if (lastDamageMs >= sinceMs && lastDamageAmount > 0.0F) {
            o.addProperty("recentDamage", StatusNumbers.oneDecimal(lastDamageAmount));
            o.addProperty("damageAgeMs", System.currentTimeMillis() - lastDamageMs);
        }

        if (compact) {
            synchronized (baritoneEntries) {
                String cursor = warningEpoch + ":" + warningSequence;
                o.addProperty("warningCursor", cursor);
                if (warningSequence > 0 && !cursor.equals(warningAfter)) o.addProperty("latestWarning", lastWarningText);
            }
        } else {
            addHistory(o, sinceMs);
        }

        return addScriptMetrics(o);
    }

    private void addHistory(JsonObject o, long sinceMs) {
        JsonArray warns = new JsonArray();
        JsonArray logs = new JsonArray();
        List<BaritoneEntry> entries = getEntriesSince(sinceMs, false);
        int startIdx = Math.max(0, entries.size() - 8);
        for (int i = startIdx; i < entries.size(); i++) {
            BaritoneEntry e = entries.get(i);
            logs.add(e.text());
            if (e.warning()) warns.add(e.text());
        }
        o.add("baritoneWarnings", warns);
        o.add("baritoneRecent", logs);

        String liveLogs = ScriptEngine.get().drainLogs();
        if (liveLogs.length() > 1200) {
            liveLogs = "...\n" + liveLogs.substring(liveLogs.length() - 1200);
        }
        o.addProperty("liveLogs", liveLogs);
    }

    private JsonObject addScriptMetrics(JsonObject o) {
        try {
            JsonObject clientState = ScriptEngine.submitToGameThread(() -> {
                Minecraft mc = Minecraft.getInstance();
                JsonObject c = new JsonObject();
                c.addProperty("inWorld", mc.level != null && mc.player != null);
                c.addProperty("screen", mc.screen != null ? mc.screen.getClass().getSimpleName() : "none");
                if (mc.player != null) {
                    JsonObject pos = new JsonObject();
                    pos.addProperty("x", StatusNumbers.oneDecimal(mc.player.getX()));
                    pos.addProperty("y", StatusNumbers.oneDecimal(mc.player.getY()));
                    pos.addProperty("z", StatusNumbers.oneDecimal(mc.player.getZ()));
                    c.add("pos", pos);
                    c.addProperty("hp", StatusNumbers.oneDecimal(mc.player.getHealth()));
                    c.addProperty("hunger", mc.player.getFoodData().getFoodLevel());
                }
                return c;
            });
            for (String k : clientState.keySet()) {
                o.add(k, clientState.get(k));
            }
        } catch (Exception ignored) {
        }
        o.addProperty("baritoneActive", BaritoneBridge.isActuallyNavigatingFast());
        return o;
    }
}
