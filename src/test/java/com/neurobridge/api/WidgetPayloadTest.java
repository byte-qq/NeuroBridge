package com.neurobridge.api;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WidgetPayloadTest {
    @Test void flattensInDepthFirstOrderAndUsesOnlyReadFields() {
        var widgets = JsonParser.parseString("""
                [{"type":"List","children":[{"type":"Button","text":"Play","x":10}]},{"type":"EditBox","value":"abc"}]
                """).getAsJsonArray();
        assertEquals(JsonParser.parseString("""
                [{"index":0,"type":"List","text":""},{"index":1,"type":"Button","text":"Play"},
                 {"index":2,"type":"EditBox","text":""}]
                """), WidgetPayload.compact(widgets));
    }
}
