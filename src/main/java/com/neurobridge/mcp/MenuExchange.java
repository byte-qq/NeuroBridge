package com.neurobridge.mcp;

/**
 * One client prediction at a time. Vanilla sends OpenScreen and initial contents before
 * acknowledging the block use. The ack drains older uses, it does not prove a position.
 */
final class MenuExchange {
    static final int TIMEOUT = 40;
    private int outstanding;
    private long started, input;
    private Object menu, screen;
    private boolean pending, synced, confirmed, managed;

    boolean busy() { return outstanding != 0; }

    boolean use(int sequence, long tick, long input, boolean managed) {
        boolean ambiguous = busy();
        discard();
        outstanding = Math.max(outstanding, sequence);
        if (ambiguous || sequence <= 0) return false;
        this.input = input;
        this.managed = managed;
        started = tick;
        pending = true;
        return true;
    }

    void discard() {
        // Even a cancelled/timed-out use can still open a screen. Keep the fence until ack.
        pending = synced = confirmed = false;
        menu = screen = null;
    }

    /** True only for an acknowledged use without any screen, e.g. a blocked chest. */
    boolean acknowledge(int sequence) {
        if (!busy() || sequence < outstanding) return false;
        boolean noScreen = pending && menu == null;
        outstanding = 0;
        if (!synced) discard();
        return noScreen;
    }

    void open(Object menu, Object screen, boolean compatible) {
        if (!pending || this.menu != null || menu == null || screen == null || !compatible) {
            discard();
            return;
        }
        this.menu = menu;
        this.screen = screen;
    }

    void content(Object menu, Object screen, boolean complete) {
        if (this.menu == null || menu != this.menu || screen != this.screen || !complete) discard();
        else synced = true;
    }

    boolean valid(long tick, long input, Object menu, Object screen) {
        if ((pending && tick - started >= TIMEOUT) || ((pending || managed) && this.input != input)
                || this.menu != menu || this.screen != screen) discard();
        return pending || confirmed;
    }

    boolean ready() { return pending && synced && !busy(); }
    boolean confirmed() { return confirmed; }
    void confirm() {
        if (!ready()) throw new IllegalStateException("Incomplete menu exchange");
        confirmed = true;
        pending = false;
    }

    static boolean chestShape(int rows, int slots, boolean paired) {
        return rows == (paired ? 6 : 3) && slots == rows * 9 + 36;
    }
}
