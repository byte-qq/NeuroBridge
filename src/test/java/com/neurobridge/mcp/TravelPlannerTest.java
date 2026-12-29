package com.neurobridge.mcp;

import com.google.gson.JsonParser;
import com.neurobridge.mcp.CollectCheckpoint.Point;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.neurobridge.mcp.TravelPlanner.*;

class TravelPlannerTest {
    private final Point start=new Point(-20,63,0), goal=new Point(20,63,0);
    @Test void shortStreamAndBridgeStayOnFoot() {
        var leg=plan(start,goal,(x,z)->new Cell(new Point(x,63,z),Math.abs(x)<3),false);
        assertEquals(goal,leg.walk());
        assertNull(leg.dock());
        assertFalse(leg.frontier());
    }
    @Test void twoShoresAreNeededBeforeLaunch() {
        var leg=plan(start,goal,(x,z)->new Cell(new Point(x,63,z),Math.abs(x)<12),false);
        assertEquals(-12,leg.walk().x());
        assertEquals(12,leg.dock().x());
        var missing=plan(start,goal,(x,z)->x>3?null:new Cell(new Point(x,63,z),x>-12),false);
        assertNull(missing.dock());
        assertTrue(missing.frontier());
        assertEquals(-12,missing.walk().x());
    }
    @Test void nearbyBridgeAvoidsLaunchingButAnIncompleteStripDoesNot() {
        var dry=plan(start,goal,(x,z)->new Cell(new Point(x,63,z),Math.abs(x)<12 && z!=4),false);
        assertNull(dry.dock());
        assertEquals(new Point(12,63,4),dry.walk());
        var gap=plan(start,goal,(x,z)->new Cell(new Point(x,63,z),Math.abs(x)<12 && (z!=4 || x==1)),false);
        assertNotNull(gap.dock());
    }
    @Test void invalidParametersFailBeforeMovement() {
        for (String bad : new String[]{"{home:'1,2,3'}","{home:[0,80,0],allowWater:true}",
                "{home:[0,80,0],seconds:281}","{home:[0,80,0],item:'minecraft:stick'}"})
            assertThrows(IllegalArgumentException.class,()->TravelProcedure.parse(JsonParser.parseString(bad).getAsJsonObject()));
    }
}
