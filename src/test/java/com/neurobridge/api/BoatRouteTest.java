package com.neurobridge.api;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.neurobridge.api.BoatRoute.*;

class BoatRouteTest {
    private static Grid pool(boolean gap,boolean dry) {
        return new Grid() {
            public boolean open(Point p) {
                return Math.abs(p.z())<=8 && (p.x()!=4 || gap && p.z()>=6);
            }
            public Dock dock(Point p) {
                return dry && p.x()==9 && p.z()==0 ? new Dock(10,64,0) : null;
            }
        };
    }
    @Test void goesAroundWallAndEndsAtDryDock() {
        var path=plan(new Point(0,0),10.5,.5,2,true,pool(true,true));
        assertEquals(10,path.dock().x());
        assertTrue(path.nodes().contains(new Point(4,6)));
        for(int i=1;i<path.nodes().size();i++) {
            var a=path.nodes().get(i-1);
            assertEquals(1,path.nodes().get(i).distance(a.x(),a.z()));
        }
    }
    @Test void waterGoalDoesNotCountAsLanding() {
        assertNull(plan(new Point(0,0),10.5,.5,2,true,pool(true,false)));
        assertNotNull(plan(new Point(0,0),10.5,.5,2,false,pool(true,false)));
        assertNull(plan(new Point(0,0),10.5,.5,2,false,pool(false,true)));
    }
    @Test void distantTargetsUsePartialPathsWithoutClaimingDock() {
        var partial=plan(new Point(0,0),-100,.5,2,true,pool(false,false));
        assertNull(partial.dock());
        assertTrue(partial.nodes().size()>=20);
    }
    @Test void longReachChecksDockAndAvoidsClippingCorners() {
        var grid=pool(true,true);
        assertFalse(corridor(grid,0,0,new Point(7,7)));
        assertTrue(corridor(grid,0,7,new Point(7,7)));
        assertNull(plan(new Point(-35,0),10.5,.5,2,true,pool(true,false)));
        assertNotNull(plan(new Point(-35,0),10.5,.5,2,true,grid).dock());
    }
    @Test void momentumAndTurnDirection() {
        assertTrue(steer(90,0,0,8).right());
        assertTrue(steer(-90,0,0,8).left());
        assertTrue(steer(0,0,0,8).forward());
        assertFalse(steer(0,0,.2,1).forward());
        assertTrue(steer(5,2,0,1).left());
    }
}
