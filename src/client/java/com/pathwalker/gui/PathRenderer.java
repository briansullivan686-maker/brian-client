package com.pathwalker.gui;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.navigation.*;
import java.util.*;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.gizmos.*;
import net.minecraft.world.phys.Vec3;

/**
 * What is left of the old route drawing: the Aspect of the Void route's points (a thin line through a box on each point
 * still ahead) and the route editor's frame (RouteEditor). The walking route's old visuals, the node boxes and the glow
 * ribbon with its jump arcs, landing rings, hazard highlights and turn blocks, are gone: the walking route is shown by the
 * guidance views (GuidanceRenderer).
 */
public final class PathRenderer {
    /** The Aspect of the Void route's points still ahead, fetched once a tick and drawn every frame. */
    private static volatile List<RouteNodes.Node> aotvPoints=List.of();
    private PathRenderer(){}
    public static void register() {
        LevelExtractionEvents.END_EXTRACTION.register(context->extract());
    }
    /** Kept for the settings screen: nothing is cached any more. */
    public static void invalidate(){}
    public static void draw(NavigationController nav) {
        Minecraft mc=Minecraft.getInstance();
        // Travelling by Aspect of the Void, or showing its route, its route is the line through the air. Only the points are
        // fetched here, once a tick; they are drawn every frame, in extract().
        var hops=com.pathwalker.PathWalkerClient.aotv()==null?List.<Vec3>of():com.pathwalker.PathWalkerClient.aotv().pointsAhead();
        if(mc.player!=null&&mc.level!=null&&!hops.isEmpty()&&nav.config().showPath) {
            List<RouteNodes.Node> points=new java.util.ArrayList<>();
            for(int i=0;i<hops.size();i++)points.add(new RouteNodes.Node(hops.get(i),i+1));
            aotvPoints=points;
            return;
        }
        aotvPoints=List.of();
    }
    private static void extract() {
        Minecraft mc=Minecraft.getInstance();NavigationController nav=PathWalkerClient.navigation();
        // A route being cleaned up by hand is drawn by the editor, the planner's line and the edited one together.
        if(RouteEditor.extract(mc))return;
        if(mc.player==null||mc.level==null||mc.gui.hud.isHidden()||!nav.config().showPath||aotvPoints.isEmpty())return;
        // A gizmo added here lasts one frame, so this has to run every frame.
        var style=nav.config().visuals;
        float tick=mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        try(var collection=mc.levelExtractor.collectPerFrameMainThreadGizmos()) {
            GizmoProperties shown=Gizmos.addGizmo(new NodeFrame(aotvPoints,mc.player.getPosition(tick),style.nodeColor,style.nodeLineWidth,style.opacity,style.nodeSize,Math.max(style.maxDistance,400)));
            if(style.throughBlocks)shown.setAlwaysOnTop();
        }
    }
    /** A thin line from the player's feet through each point, and on each a box with an outline and a light fill. */
    private record NodeFrame(List<RouteNodes.Node> nodes,Vec3 player,int color,float width,float opacity,double size,double distance) implements Gizmo {
        @Override public void emit(GizmoPrimitives g,float alpha) {
            double half=size/2;
            Vec3 from=player.add(0,half,0);
            double fromStrength=opacity;
            for(var node:nodes) {
                Vec3 at=node.position();
                Vec3 centre=at.add(0,half,0);
                double strength=player.distanceTo(at)>distance?0:opacity;
                double line=Math.min(fromStrength,strength)*alpha;
                // H5: in the menu theme's colours unless the player chose one, and each point a ring, not a wire box.
                int rgb=color!=0x7FD4F5?color:mix(com.brian.pathwalker.config.theme.Theme.INSTANCE.getLavender().getArgb(),com.brian.pathwalker.config.theme.Theme.INSTANCE.getMauve().getArgb(),Math.min(1.0,node.progress()/12.0));
                if(line>=0.01)g.addLine(from,centre,argb(rgb,line*0.85),width);
                if(strength>=0.01&&node.marked()) {
                    Vec3 last=null,inner=null;
                    for(int k=0;k<=20;k++) {
                        double a=Math.PI*2*k/20;
                        Vec3 p=new Vec3(centre.x+Math.cos(a)*half,centre.y,centre.z+Math.sin(a)*half),q=new Vec3(centre.x+Math.cos(a)*half*0.3,centre.y,centre.z+Math.sin(a)*half*0.3);
                        if(last!=null){g.addLine(last,p,argb(rgb,strength*0.95),width+0.5f);g.addLine(inner,q,argb(rgb,strength*0.95),width+0.5f);}
                        last=p;inner=q;
                    }
                }
                from=centre;
                fromStrength=strength;
            }
        }
    }
    private static int mix(int a,int b,double t){return (int)Math.round((a>>16&255)+((b>>16&255)-(a>>16&255))*t)<<16|(int)Math.round((a>>8&255)+((b>>8&255)-(a>>8&255))*t)<<8|(int)Math.round((a&255)+((b&255)-(a&255))*t);}
    private static int argb(int rgb,double alpha){return (Math.clamp((int)(alpha*254),1,254)<<24)|(rgb&0xFFFFFF);}
}
