package com.neurobridge.api;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BatchFuelTest {
    @Test void tenOreNeedTwoCoalAndStoredFuelCounts() {
        assertEquals(2,BatchFuel.required(10,200,0,1600));
        assertEquals(1,BatchFuel.required(10,200,1600,1600));
        assertEquals(0,BatchFuel.required(8,200,1600,0));
        assertEquals(2,BatchFuel.required(10,100,0,800));
    }
    @Test void fastFurnacesHalveEachFuelItemBeforeSumming() {
        assertEquals(2,BatchFuel.required(10,100,0,BatchFuel.duration(1600,true)));
        assertEquals(1,BatchFuel.required(10,100,BatchFuel.duration(1600,true),BatchFuel.duration(1600,true)));
        assertEquals(1600,BatchFuel.duration(1600,false));
        assertEquals(100,BatchFuel.duration(201,true));
    }
    @Test void rejectMissingFuelAndOverflow() {
        assertEquals(-1,BatchFuel.required(10,200,0,0));
        assertEquals(-1,BatchFuel.required(64,Integer.MAX_VALUE,0,1600));
    }
}
