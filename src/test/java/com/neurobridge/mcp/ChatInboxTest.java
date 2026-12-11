package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatInboxTest {
    @Test
    void pollingDoesNotAdvanceTheCursorAndReadingReturnsOldestFirst() {
        ChatInbox inbox = new ChatInbox();
        UUID sender = UUID.randomUUID();
        inbox.receive("player", sender, "First");
        inbox.receive("system", null, "Second");
        assertEquals(2, inbox.summary(new JsonObject()).newCount());
        assertEquals("Second", inbox.summary(new JsonObject()).latest().text());

        JsonObject first = new JsonObject();
        first.addProperty("limit", 1);
        var page = inbox.read(first);
        assertEquals("First", page.messages().get(0).text());
        assertEquals(sender, page.messages().get(0).sender());
        assertTrue(page.hasMore());
        assertEquals(page, inbox.read(first));
        assertEquals(1, inbox.summary(cursor("chatAfterId", page.nextAfterId())).newCount());
        assertEquals(List.of("Second"), inbox.read(cursor("afterId", page.nextAfterId()))
                .messages().stream().map(ChatInbox.Message::text).toList());
    }

    @Test
    void textBudgetLeavesUnreadMessagesForTheNextPage() {
        ChatInbox inbox = new ChatInbox();
        inbox.receive("system", null, "a".repeat(4096));
        inbox.receive("system", null, "second");
        JsonObject args = new JsonObject();
        args.addProperty("maxTextChars", 4096);
        var page = inbox.read(args);
        assertEquals(1, page.messages().size());
        assertTrue(page.hasMore());
        args.addProperty("afterId", page.nextAfterId());
        var next = inbox.read(args);
        assertEquals("second", next.messages().get(0).text());
    }

    @Test
    void reportsGapsOnOverflowAndAcrossGameSessions() {
        ChatInbox inbox = new ChatInbox();
        String oldCursor = inbox.read(new JsonObject()).nextAfterId();
        for (int i = 0; i < 130; i++) inbox.receive("system", null, Integer.toString(i));
        var page = inbox.read(cursor("afterId", oldCursor));
        assertEquals(Boolean.TRUE, page.gap());
        assertEquals("2", page.messages().get(0).text());
        assertNull(inbox.read(new JsonObject()).gap());

        inbox.clear();
        inbox.receive("system", null, "New session");
        var afterRestart = inbox.read(cursor("afterId", page.nextAfterId()));
        assertEquals(Boolean.TRUE, afterRestart.gap());
        assertEquals("New session", afterRestart.messages().get(0).text());
        assertEquals(0, inbox.summary(cursor("chatAfterId", afterRestart.nextAfterId())).newCount());
    }

    @Test
    void previewKeepsTheSameIdAndDoesNotSplitSurrogatePairs() {
        ChatInbox inbox = new ChatInbox();
        String text = "a".repeat(159) + "\uD83C\uDFA3";
        inbox.receive("player", null, text);
        var preview = inbox.summary(new JsonObject()).latest();
        var full = inbox.read(new JsonObject()).messages().get(0);
        assertEquals(full.id(), preview.id());
        assertEquals("a".repeat(159), preview.text());
        assertEquals(Boolean.TRUE, preview.truncated());
        assertEquals(text, full.text());
    }

    private static JsonObject cursor(String key, String id) {
        JsonObject args = new JsonObject();
        args.addProperty(key, id);
        return args;
    }
}
