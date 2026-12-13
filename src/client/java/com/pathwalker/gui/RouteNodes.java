package com.pathwalker.gui;

import com.pathwalker.navigation.FollowPath;
import com.pathwalker.navigation.MoveType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import net.minecraft.world.phys.Vec3;

/**
 * The corners of a route: the few points where it really changes direction or height. The "nodes" style draws its line
 * through them, and a box on the ones that matter (marked). A route has far more points than that. Where it hasn't been
 * optimised yet there is one for every block, and every rounded corner has several, so a box on each would bury the route
 * in boxes. Even its corners were too many to box: across flat ground a route bends gently, keeping to the middle of a
 * walkway or leaning off it, and a box on every gentle bend was clutter, "stupid nodes when flat". So a box goes only where
 * the player does something: a jump, a drop or a climb begins or ends, the route turns sharply, or it ends. A stair, a step of
 * a block up or down, counts as walking (a box on every step of the Hub's stairways was the same clutter), and along a run of
 * one move, a climb up a ladder or a swim, only its two ends get boxes. The line still goes through every step.
 */
public final class RouteNodes {
    /** A corner, and how far along the route it is. */
    public record Node(Vec3 position,double progress,boolean marked){
        /** A point that always gets its box, as each click spot of a teleport route does. */
        public Node(Vec3 position,double progress){this(position,progress,true);}
    }
    /**
     * How far a point may lie from the straight line between its neighbouring corners before it becomes a corner itself.
     * Just under half a block: a diagonal staircase of block-to-block steps stays one straight line, a real bend doesn't.
     */
    private static final double TOLERANCE=0.45;
    /** Corners closer together than this share one box, so boxes never touch or overlap. */
    private static final double MIN_SPACING=1.0;
    /** A walking corner gets a box only if the route turns at least this much there, in degrees. */
    private static final double MARKED_TURN_DEGREES=35.0;
    /** Boxes closer together than this along a walk are one too many: the later one goes, unless it is a jump's, a drop's or the end's. */
    private static final double MARKED_SPACING=2.5;
    /** A jump up or a drop of no more than this is a step, as on a stair, and gets no box of its own. */
    private static final double STEP_HEIGHT=1.25;
    private RouteNodes(){}

    /**
     * Every corner of the route after its start, in order. Found over the whole route at once (Ramer-Douglas-Peucker), so
     * the corners depend only on the route and don't shift about as the player moves along it.
     */
    public static List<Node> of(FollowPath path) {
        int count=path.size();
        boolean[] corner=new boolean[count];
        boolean[] move=new boolean[count];
        corner[count-1]=true;
        // Where a jump, a drop or a climb begins or ends is always a corner, even on the level: it is where the player acts.
        // Every step of a stair is a corner too, so the line follows the steps, but only a change of move, or a gap jump, gets
        // its box for that alone.
        for(int i=1;i<count-1;i++) {
            if(path.segmentType(i-1)!=MoveType.WALK||path.segmentType(i)!=MoveType.WALK) {
                corner[i]=true;
                MoveType before=kind(path,i-1),after=kind(path,i);
                move[i]=before!=after||before==MoveType.GAP_JUMP||after==MoveType.GAP_JUMP;
            }
        }
        if(count>=2&&kind(path,count-2)!=MoveType.WALK)move[count-1]=true;
        Deque<int[]> spans=new ArrayDeque<>();
        spans.push(new int[]{0,count-1});
        while(!spans.isEmpty()) {
            int[] span=spans.pop();
            int a=span[0],b=span[1];
            if(b-a<2)continue;
            Vec3 from=path.point(a),to=path.point(b);
            double worst=TOLERANCE;
            int at=-1;
            for(int i=a+1;i<b;i++) {
                double off=distanceToSegment(path.point(i),from,to);
                if(off>worst){worst=off;at=i;}
            }
            if(at>=0){corner[at]=true;spans.push(new int[]{a,at});spans.push(new int[]{at,b});}
        }
        List<Integer> corners=new ArrayList<>();
        corners.add(0);
        for(int i=1;i<count;i++)if(corner[i])corners.add(i);
        List<Node> nodes=new ArrayList<>();
        Vec3 last=null;
        Vec3 lastMarked=null;
        for(int c=1;c<corners.size();c++) {
            int i=corners.get(c);
            Vec3 point=path.point(i);
            boolean end=i==count-1;
            boolean marked=end||move[i]||turnDegrees(path.point(corners.get(c-1)),point,c+1<corners.size()?path.point(corners.get(c+1)):null)>=MARKED_TURN_DEGREES;
            if(marked&&!end&&!move[i]&&lastMarked!=null&&point.distanceTo(lastMarked)<MARKED_SPACING)marked=false;
            Node node=new Node(point,path.distanceAtPoint(i),marked);
            if(last!=null&&point.distanceTo(last)<MIN_SPACING) {
                // Too close to the corner before it: their boxes would touch. The earlier one stays, except at the very end
                // of the route, which always gets its box, or where only the later one has a box to show.
                if(i==count-1||marked&&!nodes.get(nodes.size()-1).marked()){nodes.set(nodes.size()-1,node);last=point;if(marked)lastMarked=point;}
                continue;
            }
            nodes.add(node);
            last=point;
            if(marked)lastMarked=point;
        }
        return List.copyOf(nodes);
    }

    /** What the player does along a section, for its boxes: a step up or down a block counts as walking. */
    private static MoveType kind(FollowPath path,int segment) {
        MoveType type=path.segmentType(segment);
        if((type==MoveType.JUMP_UP||type==MoveType.DROP)&&Math.abs(path.point(segment+1).y-path.point(segment).y)<=STEP_HEIGHT)return MoveType.WALK;
        return type;
    }

    /** How far the route turns at b, coming from a and going on to c, seen from above, in degrees; 0 at the end. */
    private static double turnDegrees(Vec3 a,Vec3 b,Vec3 c) {
        if(c==null)return 0;
        double inX=b.x-a.x,inZ=b.z-a.z,outX=c.x-b.x,outZ=c.z-b.z;
        double inLength=Math.sqrt(inX*inX+inZ*inZ),outLength=Math.sqrt(outX*outX+outZ*outZ);
        if(inLength<1.0E-6||outLength<1.0E-6)return 0;
        double cos=(inX*outX+inZ*outZ)/(inLength*outLength);
        return Math.toDegrees(Math.acos(Math.clamp(cos,-1,1)));
    }

    private static double distanceToSegment(Vec3 p,Vec3 a,Vec3 b) {
        Vec3 along=b.subtract(a);
        double length=along.lengthSqr();
        if(length<1.0E-9)return p.distanceTo(a);
        double t=Math.clamp(p.subtract(a).dot(along)/length,0,1);
        return p.distanceTo(a.add(along.scale(t)));
    }
}
