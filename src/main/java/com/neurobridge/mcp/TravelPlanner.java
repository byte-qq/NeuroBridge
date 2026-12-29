package com.neurobridge.mcp;

import com.neurobridge.mcp.CollectCheckpoint.Point;
import java.util.ArrayList;
import java.util.List;

/** A bounded surface transect. Only confirmed live shores can become launch/landing sites. */
final class TravelPlanner {
    record Cell(Point pos, boolean water) {}
    record Leg(Point walk, Point dock, boolean frontier) {}
    interface Surface { Cell at(int x,int z); }

    static Leg plan(Point start, Point goal, Surface map, boolean mounted) {
        double dx=goal.x()-start.x(), dz=goal.z()-start.z();
        int length=(int)Math.ceil(Math.hypot(dx,dz));
        List<Cell> cells=new ArrayList<>();
        for (int i=0;i<=Math.min(96,length);i++) {
            int x=start.x()+(int)Math.round(dx*i/Math.max(1,length));
            int z=start.z()+(int)Math.round(dz*i/Math.max(1,length));
            var cell=map.at(x,z);
            if (cell==null) break;
            cells.add(cell);
        }
        int first=-1;
        for (int i=0;i<cells.size();i++) {
            if (cells.get(i).water()) {
                if (first<0) first=i;
            } else if (first>=0) {
                if (mounted || i-first>=8) {
                    if (!mounted && first>0) {
                        var bridge=bridge(cells,first-1,i,dx/length,dz/length,map);
                        if (bridge!=null) return new Leg(bridge,null,true);
                    }
                    var launch=first==0 ? start : cells.get(first-1).pos();
                    return new Leg(launch,cells.get(i).pos(),false);
                }
                first=-1;
            }
        }
        if (mounted) return new Leg(start,null,true);
        if (first>=0 && cells.size()-first>=8)
            return new Leg(first==0 ? start : cells.get(first-1).pos(),null,true);
        if (cells.size()<=length) {
            for (int i=cells.size()-3;i>0;i--)
                if (!cells.get(i).water()) return new Leg(cells.get(i).pos(),null,true);
            return new Leg(start,null,true);
        }
        return new Leg(goal,null,false);
    }

    // Look for a nearby dry parallel crossing. Direct Baritone to the far end
    // only when the entire strip has live support and no jump larger than one.
    private static Point bridge(List<Cell> cells,int from,int to,double dx,double dz,Surface map) {
        for (int offset : new int[]{-2,2,-4,4,-6,6}) {
            int sx=(int)Math.round(-dz*offset), sz=(int)Math.round(dx*offset);
            Point last=cells.get(from).pos();
            for (int j=from;j<=to;j++) {
                var p=cells.get(j).pos();
                var sample=map.at(p.x()+sx,p.z()+sz);
                if (sample==null || sample.water() || Math.abs(sample.pos().y()-last.y())>1) break;
                last=sample.pos();
                if (j==to && Math.abs(last.y()-p.y())<=1) return last;
            }
        }
        return null;
    }
}
