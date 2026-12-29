package com.neurobridge.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.neurobridge.api.ApiFailure;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Volatile history of messages received by this client. Each reader owns its cursor. */
public final class ChatInbox {
    private static final int CAPACITY = 128;
    private static final int MAX_TEXT = 4096;
    private static final int PREVIEW_TEXT = 160;
    private static final ChatInbox INSTANCE = new ChatInbox();

    record Message(String id, long time, String type, UUID sender, String text, Boolean truncated) {}
    record Summary(int newCount, Message latest, Boolean gap) {}
    record Page(List<Message> messages, String nextAfterId, boolean hasMore, Boolean gap,
                Integer olderCount, String olderAfterId) {}
    private record Cursor(UUID session, long sequence) {}

    private final ArrayDeque<Message> messages = new ArrayDeque<>();
    private UUID session = UUID.randomUUID();
    private long sequence;

    public static ChatInbox get() {
        return INSTANCE;
    }

    public synchronized void receive(String type, UUID sender, String text) {
        Message message = new Message(id(++sequence), System.currentTimeMillis(), type, sender, text, null);
        if (messages.size() == CAPACITY) messages.removeFirst();
        messages.addLast(shorten(message, MAX_TEXT));
    }

    synchronized String cursorId() { return id(sequence); }

    public synchronized void clear() {
        messages.clear();
        session = UUID.randomUUID();
        sequence = 0;
    }

    static void validateSummaryCursor(JsonObject args) {
        if (args != null && args.has("chatAfterId")) {
            cursor(args, "chatAfterId");
        }
    }

    synchronized Summary summary(JsonObject args) {
        Cursor cursor = cursor(args, "chatAfterId");
        long after = effectiveAfter(cursor);
        int count = (int) (sequence - after);
        return new Summary(count, count == 0 ? null : shorten(messages.getLast(), PREVIEW_TEXT), gap(cursor, after));
    }

    synchronized Page read(JsonObject args) {
        Cursor cursor = cursor(args, "afterId");
        if (cursor == null && !args.has("limit")) return latest(pageBudget(args));
        long after = effectiveAfter(cursor);
        int unseen = (int) (sequence - after);
        int limit = Math.min(unseen, limit(args));
        List<Message> page = new ArrayList<>(limit);
        var iterator = messages.iterator();
        for (int skip = messages.size() - unseen; skip > 0; skip--) iterator.next();
        int budget = pageBudget(args);
        while (page.size() < limit) {
            Message next = iterator.next();
            if (next.text().length() > budget) break;
            page.add(next);
            budget -= next.text().length();
        }
        return new Page(page, id(after + page.size()), unseen > page.size(), gap(cursor, after), null, null);
    }

    private Page latest(int budget) {
        List<Message> page = new ArrayList<>(3);
        var iterator = messages.descendingIterator();
        while (iterator.hasNext() && page.size() < 3) {
            Message next = iterator.next();
            if (next.text().length() > budget) break;
            page.add(next);
            budget -= next.text().length();
        }
        java.util.Collections.reverse(page);
        int older = messages.size() - page.size();
        return new Page(page, id(sequence), false, null,
                older > 0 ? older : null, older > 0 ? id(sequence - messages.size()) : null);
    }

    private long effectiveAfter(Cursor cursor) {
        long oldest = sequence - messages.size();
        if (cursor == null || !session.equals(cursor.session()) || cursor.sequence() > sequence) return oldest;
        return Math.max(oldest, cursor.sequence());
    }

    private Boolean gap(Cursor cursor, long after) {
        return cursor != null && (!session.equals(cursor.session()) || cursor.sequence() != after) ? true : null;
    }

    private String id(long number) {
        return session + ":" + number;
    }

    private static Cursor cursor(JsonObject args, String key) {
        JsonElement value = args.get(key);
        if (value == null) return null;
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            String id = value.getAsString();
            if (id.length() >= 38 && id.length() <= 56 && id.charAt(36) == ':') {
                try {
                    UUID session = UUID.fromString(id.substring(0, 36));
                    long seq = Long.parseLong(id.substring(37));
                    if (seq >= 0) return new Cursor(session, seq);
                } catch (IllegalArgumentException ignored) {
                    // Report the same validation error for malformed session IDs and sequences.
                }
            }
        }
        throw new ApiFailure("invalid_argument", key + " must be a chat cursor");
    }

    private static int pageBudget(JsonObject args) {
        JsonElement value = args.get("maxTextChars");
        if (value == null) return Integer.MAX_VALUE;
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                int count = value.getAsBigDecimal().intValueExact();
                if (count >= MAX_TEXT && count <= 50 * MAX_TEXT) return count;
            } catch (ArithmeticException ignored) {
                // Use the range error for non-integers too.
            }
        }
        throw new IllegalArgumentException("maxTextChars must be an integer from 4096 to 204800");
    }

    private static int limit(JsonObject args) {
        JsonElement value = args.get("limit");
        if (value == null) return 3;
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
            try {
                int limit = value.getAsBigDecimal().intValueExact();
                if (limit >= 1 && limit <= 50) return limit;
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Use the range error for non-integers too.
            }
        }
        throw new IllegalArgumentException("limit must be an integer from 1 to 50");
    }

    private static Message shorten(Message message, int maxLength) {
        if (message.text().length() <= maxLength) return message;
        int end = Character.isHighSurrogate(message.text().charAt(maxLength - 1)) ? maxLength - 1 : maxLength;
        return new Message(message.id(), message.time(), message.type(), message.sender(),
                message.text().substring(0, end), true);
    }
}
