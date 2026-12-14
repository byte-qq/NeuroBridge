package com.neurobridge.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RouteProcedureTest {
    private static final Point HOME = new Point(10,68,369);
    private static final Point VIA = new Point(5,68,365);
    private static JsonObject json(String value) { return JsonParser.parseString(value).getAsJsonObject(); }
    private static RouteProcedure route(String options) {
        return RouteProcedure.parse(json("{home:[10,68,369]" + options + "}"));
    }

    private static class Fake extends RouteProcedure.Navigation {
        final List<Point> goals = new ArrayList<>();
        boolean busy, unsafe, stopped;
        Point current = new Point(0,68,369);
        @Override JsonObject diagnostics() { return new JsonObject(); }
        @Override JsonObject settings() {
            return json("{allowBreak:'" + unsafe + "',allowPlace:'false',allowBreakAnyway:'[]'}");
        }
        @Override boolean idle() { return !busy; }
        @Override boolean screen() { return false; }
        @Override JsonObject inspect(Point p, int r, int dy, boolean swim, boolean search) {
            if (current.equals(p)) return json("{ok:true,pos:{},reason:verified}");
            return json("{ok:false,pos:{},reason:goal_unmet,target:["+p.x()+","+p.y()+","+p.z()+"]}");
        }
        @Override String begin(Point p, int r,Point center,int choices,int dy) { goals.add(p); busy = true; return null; }
        @Override JsonObject await(double timeout) {
            busy = false;
            if (goals.size()==1) return json("{ok:false,reason:stalled}");
            current = goals.get(goals.size()-1);
            return json("{ok:true}");
        }
        @Override void stopOwned() { stopped = true; busy = false; }
    }

    @Test void excavationRequiresLoadedLandingAndNormalTravelNeverEnablesIt() {
        var nav = new Fake() {
            boolean enabled, unloaded=true;
            @Override boolean enableExcavation() { enabled=true; return true; }
            @Override JsonObject inspect(Point p,int r,int dy,boolean swim,boolean search) {
                if (unloaded && search) return json("{ok:false,pos:{},unloaded:true,reason:goal_unmet}");
                return super.inspect(p,r,dy,swim,search);
            }
        };
        assertEquals("exit_unloaded",route("").run(nav,true).get("reason").getAsString());
        assertFalse(nav.enabled);
        assertTrue(nav.goals.isEmpty());
        nav.unloaded=false;
        assertFalse(route("").run(nav).get("ok").getAsBoolean());
        assertFalse(nav.enabled);
        assertTrue(route("").run(nav,true).get("ok").getAsBoolean());
        assertTrue(nav.enabled);
    }

    @Test void blockedWorkshopSuggestsDryCellWithoutWalkingOrChangingGoal() {
        var nav = new Fake() {
            @Override JsonObject inspect(Point p, int r, int dy, boolean swim, boolean search) {
                assertFalse(swim);
                if (search && r==3 && dy==1) return json("{ok:false,pos:{},target:[12,69,369]}");
                assertEquals(1,r);
                assertEquals(0,dy);
                return json("{ok:false,pos:{},reason:no_safe_landing}");
            }
        };
        var result = route(",radius:1,maxDy:0,via:[5,68,365]").run(nav);
        assertEquals("[12,69,369]",result.get("suggestedLanding").toString());
        assertEquals("no_safe_landing",result.get("reason").getAsString());
        assertFalse(result.get("ok").getAsBoolean());
        assertTrue(nav.goals.isEmpty());
    }

    @Test void widerSearchCanSuggestCurrentCellAtNegativeCoordinates() {
        var nav = new Fake() {
            @Override JsonObject inspect(Point p, int r, int dy, boolean swim, boolean search) {
                if (r==3) return json("{ok:true,pos:{x:-37.5,y:103,z:347.5}}");
                return json("{ok:false,pos:{},reason:no_safe_landing}");
            }
        };
        var result = RouteProcedure.parse(json("{home:[-38,102,347],radius:0,maxDy:0}")).run(nav);
        assertEquals("[-38,103,347]",result.get("suggestedLanding").toString());
        assertFalse(result.get("ok").getAsBoolean());
        assertTrue(nav.goals.isEmpty());
    }

    @Test void validatesBeforeScheduling() {
        for (String invalid : List.of(",radius:9",",allowWater:'true'",",maxDy:9",",via:[1,2]",
                ",seconds:0",",attempts:3",",inventory:1",",radius:0.1",",via:[1,2,30000001]"))
            assertThrows(IllegalArgumentException.class, () -> route(invalid), invalid);
        assertThrows(IllegalArgumentException.class, () -> RouteProcedure.parse(json("{home:'1,2,3'}")));
    }

    @Test void retriesOnlyViaExplicitPointAndChecksFinalPosition() {
        var nav = new Fake();
        var out = route(",via:[5,68,365]").run(nav);
        assertEquals(List.of(HOME,VIA,HOME),nav.goals);
        assertTrue(out.get("ok").getAsBoolean());
        assertTrue(out.get("detour").getAsBoolean());
        assertEquals("stalled",out.get("routeStop").getAsString());
        var once = new Fake();
        assertFalse(route(",via:[5,68,365],attempts:1").run(once).get("ok").getAsBoolean());
        assertEquals(List.of(HOME),once.goals);
    }

    @Test void rejectsUnsafeSettingsAndNeverCancelsBusyNavigation() {
        var nav = new Fake();
        nav.unsafe = true;
        assertEquals("unsafe_navigation_settings",route("").run(nav).get("reason").getAsString());
        nav.unsafe = false;
        nav.busy = true;
        assertEquals("navigation_busy",route("").run(nav).get("reason").getAsString());
        assertTrue(nav.goals.isEmpty());
        assertFalse(nav.stopped);
    }

    @Test void stopsOwnNavigationOnWaitException() {
        var nav = new Fake() {
            @Override JsonObject await(double timeout) { throw new IllegalStateException(); }
        };
        assertThrows(IllegalStateException.class, () -> route("").run(nav));
        assertTrue(nav.stopped);
    }

    @Test void baritoneSuccessCannotOverrideWetLandingOrHeight() {
        for (var reason : List.of("in_water","height_mismatch")) {
            var nav = new Fake() {
                @Override JsonObject inspect(Point p, int r, int dy, boolean swim, boolean search) {
                    assertEquals(7,r);
                    assertEquals(1,dy);
                    assertFalse(swim);
                    if (search) return super.inspect(p,r,dy,swim,true);
                    return json("{ok:false,pos:{},reason:"+reason+"}");
                }
                @Override JsonObject await(double timeout) { busy=false; return json("{ok:true}"); }
            };
            var result = route(",radius:7").run(nav);
            assertFalse(result.get("reached").getAsBoolean());
            assertEquals(reason,result.get("reason").getAsString());
        }
    }

    @Test void unloadedTargetGetsOnlyOneRetarget() {
        var nav = new Fake() {
            @Override JsonObject inspect(Point p, int r, int dy, boolean swim, boolean search) {
                assertTrue(swim);
                assertEquals(3,dy);
                return json("{ok:false,pos:{},unloaded:true,reason:height_mismatch}");
            }
        };
        var result = route(",allowWater:true,maxDy:3").run(nav);
        assertEquals(List.of(HOME,HOME),nav.goals);
        assertTrue(result.get("retargeted").getAsBoolean());
        assertFalse(result.get("ok").getAsBoolean());
    }
}
