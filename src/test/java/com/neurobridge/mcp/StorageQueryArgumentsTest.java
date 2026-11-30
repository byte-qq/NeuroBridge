package com.neurobridge.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StorageQueryArgumentsTest {
    @Test
    void acceptsTheOriginalItemAndAnOrderedArray() {
        assertEquals(new StorageQuery(false, List.of("gravel"), 5), arguments("{\"item\":\"gravel\"}"));
        assertEquals(new StorageQuery(true, List.of("gravel", "iron_ingot"), 1), arguments("""
                {"items":["gravel"," iron_ingot "]}
                """));
    }

    @Test
    void acceptsAnExplicitLimitPerItem() {
        assertEquals(3, arguments("{\"items\":[\"coal\"],\"limit\":3}").limit());
        assertEquals(2, arguments("{\"item\":\"coal\",\"limit\":2}").limit());
        for (String limit : List.of("0", "6", "1.5", "null", "\"3\"")) {
            assertThrows(IllegalArgumentException.class,
                    () -> arguments("{\"items\":[\"coal\"],\"limit\":" + limit + "}"), limit);
        }
    }

    @Test
    void rejectsAmbiguousOrMalformedQueries() {
        for (String args : List.of(
                "{}",
                "{\"item\":\"gravel\",\"items\":[\"coal\"]}",
                "{\"items\":[]}",
                "{\"items\":null}",
                "{\"items\":\"coal\"}",
                "{\"items\":[\"coal\",1]}",
                "{\"items\":[\"coal\",\" \"]}")) {
            assertThrows(IllegalArgumentException.class, () -> arguments(args), args);
        }
    }

    @Test
    void rejectsMoreThanTheBatchLimit() {
        JsonArray items = new JsonArray();
        for (int i = 0; i <= StorageQuery.MAX_ITEMS; i++) items.add("gravel");
        JsonObject args = new JsonObject();
        args.add("items", items);
        assertThrows(IllegalArgumentException.class, () -> StorageQuery.parse(args));
    }

    private static StorageQuery arguments(String json) {
        return StorageQuery.parse(JsonParser.parseString(json).getAsJsonObject());
    }
}
