package com.pathwalker.gui;

/** Display preferences only. Serialized as part of the existing PathWalker config. */
public final class RouteVisualSettings {
    /**
     * The old walking-route visuals (node boxes, the glow ribbon and its jump arcs, landing rings, hazard highlights and turn
     * blocks) are gone; the walking route is shown by the guidance views below. These few settings are left for the Aspect
     * of the Void route's points and the route editor (PathRenderer, RouteEditor).
     */
    public boolean throughBlocks=true;
    public int nodeColor=0x7FD4F5;
    public float opacity=1.0f;
    public float nodeLineWidth=2.0f;
    public double nodeSize=0.5;
    public double maxDistance=96;
    /**
     * Guidance views (GuidanceRenderer), each on its own: the way on (the guidance field's way, or the route being followed
     * where there is no field), its corridor, the movement actually made, the plan being played, the landings of the field's
     * jumps, and the ticks it gives to the end. PATHWALKER_GUIDANCE_VIEW (a comma list of line, corridor, trail, plan,
     * landings, cost, alternatives, rejected, original, or "all") turns them on for a test run.
     */
    public boolean guideLine=true, guideCorridor=false, guideTrail=false, guidePlan=false, guideLandings=false, guideCost=false;
    /** G3: the trajectory search's other ends and how much dearer each was; the states and plans it threw out, by reason. */
    public boolean guideAlternatives=false, guideRejected=false;
    /** G1b: the route the block search found, when the route followed is the field's way. */
    public boolean guideOriginal=false;
    public void normalize() {
        nodeColor&=0xFFFFFF;
        opacity=Float.isFinite(opacity)?Math.clamp(opacity,0.1f,1):1.0f;
        nodeLineWidth=Float.isFinite(nodeLineWidth)?Math.clamp(nodeLineWidth,1,6):2.0f;
        nodeSize=Double.isFinite(nodeSize)?Math.clamp(nodeSize,0.2,1):0.5;
        maxDistance=Double.isFinite(maxDistance)?Math.clamp(maxDistance,16,192):96;
    }
}
