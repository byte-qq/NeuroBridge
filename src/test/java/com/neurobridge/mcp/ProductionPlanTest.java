package com.neurobridge.mcp;

import com.google.gson.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ProductionPlanTest {
    private static void parse(String s) {
        FlowPlan.parse(JsonParser.parseString("["+s+"]"),x->x);
    }
    @Test void preflight() {
        parse("""
            {"op":"gather","item":"raw_iron","gain":10},
            {"op":"travel","home":[0,64,2]},
            {"op":"smelt","input":"raw_iron","count":10,"fuel":"coal","station":[1,2,3]},
            {"op":"store","station":[1,2,3],"items":{"iron_ingot":7},"keep":{"iron_ingot":2}}
            """);
        for (String invalid:List.of(
                "{op:gather,item:coal,gain:2,until:3}",
                "{op:gather,item:coal,gain:0}",
                "{op:store,station:[0,0,0],items:{coal:1},keep:{sticks:1}}",
                "{op:travel,home:[1,2]}",
                "{op:smelt,station:[0,0,0],input:ore,fuel:coal,count:2,phase:take,batch:b}",
                "{op:smelt,station:[0,0,0],input:ore,fuel:coal,count:65}"))
            assertThrows(IllegalArgumentException.class,()->parse(invalid),invalid);
    }

    @Test void batchPair() {
        String load="{op:smelt,station:[0,0,0],input:ore,fuel:coal,count:2,phase:load,batch:b}";
        String take=load.replace("load","take");
        parse(load+",{op:verify,idle:true},"+take);
        assertThrows(IllegalArgumentException.class,()->parse(load+","+take.replace("count:2","count:1")));
        assertThrows(IllegalArgumentException.class,()->parse(load+","+load+","+take));
    }

    @Test void transferNeedsBothSides() {
        assertEquals(2,Production.transferred(10,4,8,6,7));
        assertEquals(0,Production.transferred(10,4,10,4,7));
        assertEquals(-1,Production.transferred(10,4,7,6,7));
        assertEquals(-1,Production.transferred(10,4,2,12,7));
    }

    @Test void boundedDelta() {
        var items=new TreeMap<String,Integer>();
        for(int i=0;i<10;i++) items.put("id"+i,1);
        var a=new OperationDelta(this,this,Map.of(),20,20,300,0,1,2,true,false,120);
        var b=new OperationDelta(this,this,items,19,5,50,0,1,2,false,true,118);
        var brief=OperationDelta.between(a,b,false);
        assertEquals(2,brief.get("omitted").getAsInt());
        assertEquals(8,brief.getAsJsonObject("items").size());
        assertEquals(10,OperationDelta.between(a,b,true).getAsJsonObject("items").size());
        assertTrue(brief.has("air") && brief.has("hp") && brief.has("hunger"));
        assertTrue(OperationDelta.between(a,null,false).get("unknown").getAsBoolean());
        assertFalse(OperationDelta.between(a,a,false).has("items"));
    }
}
