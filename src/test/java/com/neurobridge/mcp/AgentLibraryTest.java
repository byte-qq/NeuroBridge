package com.neurobridge.mcp;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AgentLibraryTest {
    private static String evaluate(String source) throws Throwable {
        try (var run = com.neurobridge.script.ScriptBackend.DEFAULT.session(true, () -> {})) {
            return run.evaluate(source);
        }
    }

    @Test void playTemplatesArePackagedAndArgumentsStayData() throws Throwable {
        var args = new com.google.gson.JsonObject();
        args.addProperty("item","a);evil();//");
        for (String name : new String[]{"route","build","fit","farm","iron","boat"}) {
            String code = AgentLibrary.play(name,args);
            assertTrue(code.startsWith("(function(a){"));
            assertTrue(code.contains("function main()"));
            assertTrue(code.contains("function finish(reason)"));
            assertTrue(code.contains("})(JSON.parse("));
        }
        assertThrows(IllegalArgumentException.class, () -> AgentLibrary.play("../mine",args));
        args.addProperty("long","a".repeat(16384));
        assertThrows(IllegalArgumentException.class, () -> AgentLibrary.play("build",args));
    }

    @Test void packagedProgramsCompileAndRouteExecutesInGameGraal() throws Throwable {
        var backend = com.neurobridge.script.ScriptBackend.DEFAULT;
        var args = com.google.gson.JsonParser.parseString("{\"home\":[1,64,2]}").getAsJsonObject();
        for (String name : new String[]{"route","build","fit","farm","iron","boat"}) {
            backend.validate(name, AgentLibrary.play(name,args));
        }
        var mock = """
                var br={settings:function(){return {allowBreak:'false',allowPlace:'false',allowBreakAnyway:'[]'};},
                        isIdle:function(){return true;},setting:function(k){return k==='allowBreakAnyway'?'[]':'false';}};
                var mc={gui:{isOpen:function(){return false;}},player:{getPos:function(){return {x:1,y:64,z:2};},landing:function(){return {ok:true,pos:this.getPos()};}}};
                """;
        var value = evaluate(mock + AgentLibrary.play("route",args));
        var report = com.google.gson.JsonParser.parseString(value.toString()).getAsJsonObject();
        assertTrue(report.get("ok").getAsBoolean());
        assertTrue(report.get("reached").getAsBoolean());
    }

    @Test void safeGraalRunsBuildAuditAndSurvivalChecks() throws Throwable {
        var mock = """
                var br={isIdle:function(){return true;},setting:function(){return "false";},
                  enterScopedSettings:function(name){return {ok:name==="protected_walk",token:42};},
                  exitScopedSettings:function(token){return {restored:token===42};},
                  settings:function(){return {allowBreak:"false",allowBreakAnyway:"[]",allowPlace:"false",
                    allowInventory:"false",buildInLayers:"false",layerOrder:"false",layerHeight:"1"};}};
                function progress(){return {ok:true,matched:0,ready:true,missing:1,
                  stock:[{item:"minecraft:stone",total:1,bar:0}]};}
                var mc={build:{progress:progress,verify:progress},
                  inv:{countItem:function(){return 0;}},gui:{isOpen:function(){return false;}},
                  world:{getBlockInfo:function(){return {id:"minecraft:wall_torch",properties:{facing:"west"}};},
                    getBlock:function(){return "minecraft:wheat";}},
                  player:{pilotBoat:function(x,y,z,r,land,launch){return {ok:x===1 && y===64 && z===2 && r===3 && land && !launch};},
                    getPos:function(){return {x:1,y:64,z:2};},landing:function(){return {ok:true,pos:this.getPos()};}}};
                """;
        for (String name : new String[]{"build","fit","farm","iron","boat"}) {
            var data = switch (name) {
                case "build" -> "{\"id\":1}";
                case "fit" -> "{\"cells\":[[1,64,2,\"minecraft:torch\",{\"facing\":\"west\"}]]}";
                case "farm" -> "{\"home\":[1,64,2],\"tiles\":[[1,63,3]]}";
                default -> "{\"home\":[1,64,2],\"table\":[0,64,2],\"furnace\":[2,64,2]}";
            };
            var code = AgentLibrary.play(name, com.google.gson.JsonParser.parseString(data).getAsJsonObject());
            var value = evaluate(mock + code);
            var report = com.google.gson.JsonParser.parseString(value.toString()).getAsJsonObject();
            String expected = switch (name) {
                case "build" -> "inventory_disabled";
                case "iron" -> "ore_shortage";
                default -> "verified";
            };
            assertEquals(expected, report.get("reason").getAsString(), name);
            if (name.equals("build")) assertTrue(report.get("restored").getAsBoolean());
        }
    }

    @Test void onlyBundledNamesExpand() throws Throwable {
        assertEquals("mc.gui.close()", AgentLibrary.expand("mc.gui.close()"));
        for (String name : new String[]{"mine", "region", "deposit"}) {
            String code = AgentLibrary.expand("@nb/" + name + " {\"item\":\"a);evil();//\"}");
            assertTrue(code.startsWith("var ARGS = JSON.parse(\"{\\\"item\\\":"));
            assertTrue(code.contains("})(ARGS)"));
        }
        for (String code : new String[]{"@nb/../mine {}", "@nb/mine.js {}", "@nb/mine []", "@nb/mine {};evil()"})
            assertThrows(RuntimeException.class, () -> AgentLibrary.expand(code));
    }
}
