package com.neurobridge.api;

import java.util.*;

/** Integer corners have a 2 by 2 footprint. Cardinal edges cannot cut through a corner. */
final class BoatRoute {
    record Point(int x, int z) {
        double distance(double x, double z) { return Math.hypot(this.x-x, this.z-z); }
        Point plus(int dx,int dz) { return new Point(x+dx,z+dz); }
    }
    record Dock(int x,int y,int z) {}
    record Path(List<Point> nodes, Dock dock) {}
    interface Grid {
        boolean open(Point node);
        Dock dock(Point node);
    }
    private record Step(Point p,int cost,double score) {}
    static final int[][] DIR = {{1,0},{0,1},{-1,0},{0,-1}};
    static Path plan(Point start, double x, double z, int radius, boolean land, Grid grid) {
        var queue = new PriorityQueue<Step>(Comparator.comparingDouble(Step::score));
        var seen = new HashSet<Point>();
        var parent = new HashMap<Point,Point>();
        var cost = new HashMap<Point,Integer>();
        if (!grid.open(start)) return null;
        queue.add(new Step(start,0,0));
        cost.put(start,0);
        Point best = start;
        boolean distant = start.distance(x,z) > 64;
        while (!queue.isEmpty() && seen.size()<1200) {
            var step = queue.remove();
            var p = step.p;
            if (!seen.add(p)) continue;
            double d = p.distance(x,z);
            if (d < best.distance(x,z)) best = p;
            if (d <= radius + (land ? 2 : 0)) {
                Dock dock = land ? grid.dock(p) : null;
                if (!land || dock != null) return path(p,parent,dock);
            }
            if (distant && start.distance(p.x,p.z)>=48 && d < start.distance(x,z)-8) break;
            for (int[] dir : DIR) {
                var next = p.plus(dir[0],dir[1]);
                int n = step.cost+1;
                if (cost.getOrDefault(next,Integer.MAX_VALUE)<=n || start.distance(next.x,next.z)>72
                        || !grid.open(next)) continue;
                cost.put(next,n);
                parent.put(next,p);
                queue.add(new Step(next,n,n+1.12*(Math.abs(next.x-x)+Math.abs(next.z-z))));
            }
        }
        return distant && best.distance(x,z)<start.distance(x,z)-3 ? path(best,parent,null) : null;
    }
    private static Path path(Point end, Map<Point,Point> parent, Dock dock) {
        var nodes = new LinkedList<Point>();
        for (Point p=end;p!=null;p=parent.get(p)) nodes.addFirst(p);
        return new Path(List.copyOf(nodes),dock);
    }

    // Sample a swept hull conservatively. All four neighbouring integer corners
    // must fit at non-integral points, including the inside of a turn.
    static boolean corridor(Grid grid, double x, double z, Point end) {
        int samples = Math.max(1,(int)Math.ceil(end.distance(x,z)*4));
        for (int i=1;i<=samples;i++) {
            double a=x+(end.x-x)*i/samples, b=z+(end.z-z)*i/samples;
            for (int u=(int)Math.floor(a);u<=Math.ceil(a);u++)
                for (int v=(int)Math.floor(b);v<=Math.ceil(b);v++)
                    if (!grid.open(new Point(u,v))) return false;
        }
        return true;
    }

    // Water retains about 90% of angular and forward velocity each tick.
    record Keys(boolean left, boolean right, boolean forward) {}
    static Keys steer(double headingError, double turn, double speed, double distance) {
        double lead = headingError - 9*turn;
        if (Math.abs(headingError)>150 && Math.abs(turn)>1) lead = Math.copySign(180,turn)-9*turn;
        return new Keys(lead < -6, lead > 6, Math.abs(headingError)<18 && Math.abs(turn)<4
                && speed < .28 && distance > speed*9 + .18);
    }
}
