package com.neurobridge.script;

/** Game-thread state of a raw script. Identity, not UUID alone, pins queued actions. */
final class RunSession {
    private Object level, player, connection;
    private String destination;
    private long expires;
    private boolean acceptedPacket;

    RunSession(Object level, Object player, Object connection) {
        this.level = level;
        this.player = player;
        this.connection = connection;
    }

    String problem(Object level, Object player, Object connection, boolean alive) {
        if (this.level != level || this.player != player || this.connection != connection) return "world_changed";
        return player != null && !alive ? "death" : null;
    }

    boolean arm(String from, String to, long expires, boolean flow) {
        if (flow || player == null || connection == null || destination != null || from.equals(to)) return false;
        this.destination = to;
        this.expires = expires;
        return true;
    }

    boolean armed() { return destination != null; }

    void packet(String to, long tick, boolean originalAlive, boolean keepAttributes, boolean keepEntityData,
                boolean touchingPortal) {
        acceptedPacket = armed() && destination.equals(to) && tick < expires && originalAlive
                && keepAttributes && keepEntityData && touchingPortal;
    }

    boolean replace(Object oldPlayer, Object newLevel, Object newPlayer, Object connection,
                    String to, boolean sameProfile, boolean alive, boolean flow) {
        boolean allowed = !flow && acceptedPacket && destination.equals(to) && oldPlayer == player
                && newLevel != null && newLevel != level && newPlayer != null && newPlayer != player
                && this.connection == connection && sameProfile && alive;
        disarm();
        if (allowed) {
            level = newLevel;
            player = newPlayer;
        }
        return allowed;
    }

    void disarm() {
        destination = null;
        acceptedPacket = false;
    }
}
