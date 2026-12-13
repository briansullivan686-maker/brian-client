package com.pathwalker.gui;

import com.pathwalker.movement.TrajectoryPlanner;
import com.pathwalker.navigation.GuidanceField;
import com.pathwalker.navigation.MoveType;
import com.pathwalker.navigation.NavigationController;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.gizmos.Gizmo;
import net.minecraft.gizmos.GizmoPrimitives;
import net.minecraft.gizmos.GizmoProperties;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.world.phys.Vec3;

/**
 * exp/guidance: what the guidance field says and what the player did, drawn over the world, each view on its own
 * (RouteVisualSettings guide*, or PATHWALKER_GUIDANCE_VIEW for a test run). The route found by the block search is
 * PathRenderer's, unchanged, so the two can be compared on screen:
 * <ul>
 * <li>line: the field's way on from the player, a floating line at the body's middle, smoothed; where there is no field
 * (guidance off, or not built yet), the route being followed, drawn the same way;</li>
 * <li>corridor: the open ground either side of that way (the field's width), its edges on the ground and a gate across it
 *     every few blocks at waist height;</li>
 * <li>trail: where the player has been, the last 20 seconds;</li>
 * <li>plan: the plan being played, as its search or the movement planner predicted it;</li>
 * <li>landings: where each jump on the field's way comes down;</li>
 * <li>cost: the ticks the field gives from here to the end, against the route's by the same model (on screen).</li>
 * <li>original: the route the block search found, grey, when the route followed is the field's way (G1b);</li>
 * <li>alternatives: the trajectory search's best other ends, each as its moves went, and how much dearer (on screen);</li>
 * <li>rejected: a sample of the states the search threw out, a cross coloured by reason (water blue, below the route
 *     orange, unloaded grey, out of bounds yellow, hazard red, touching a hazard dark red, too far a fall purple, off the
 *     route's levels green), and a plan found but not played in red, with the reason on screen.</li>
 * </ul>
 * Built once a tick, drawn every frame.
 */
public final class GuidanceRenderer {
	private static final String VIEW = System.getenv("PATHWALKER_GUIDANCE_VIEW") == null ? "" : System.getenv("PATHWALKER_GUIDANCE_VIEW").toLowerCase(Locale.ROOT);
	private static final int TRAIL_TICKS = 400;
	/** Further than this in a tick is a teleport, not movement. */
	private static final double TELEPORT_BLOCKS = 8.0;
	private static final int WAY_POINTS = 400;
	private static final double SHOWN = 96.0;
	private static final int LINE_COLOR = 0x37F2D0;
	private static final int CORRIDOR_COLOR = 0x5C8DFF;
	private static final int TRAIL_COLOR = 0xFFFFFF;
	private static final int PLAN_COLOR = 0xFF4FD8;
	private static final int LANDING_COLOR = 0xFFD23F;
	private static final int ALTERNATIVE_COLOR = 0x9CFFB0;
	private static final int ORIGINAL_COLOR = 0xB0B0B0;
	private static final int DROPPED_COLOR = 0xFF3030;
	/** By TrajectoryPlanner.REJECT_NAMES: -, water, below, unloaded, corridor, hazard, hazardContact, fall, level, offField. */
	private static final int[] REJECT_COLORS = {0xFFFFFF, 0x3FA9FF, 0xFF9A3C, 0x9A9A9A, 0xFFE14D, 0xFF3B3B, 0xC81E1E, 0xB36BFF, 0x7CFF6B, 0xFF66D9};
	/** A search view not replaced for this many ticks is old (the planner drives, or nothing is searched). */
	private static final int VIEW_FRESH_TICKS = 60;

	private static final ArrayDeque<Vec3> trail = new ArrayDeque<>();
	private static volatile Frame frame;
	/**
	 * H5: the way on as players see it. A band laid on the floor in the menu theme's colours, with arrowheads running along it
	 * toward the destination and a marker where the trip ends; what is behind blocks shows through as a faint line. It took
	 * the place of a one-pixel line floating at chest height, which read as a debugging aid and not as part of a product.
	 */
	private static volatile Ribbon ribbon;
	private static final double RIBBON_LIFT = 0.07;
	private static final double RIBBON_HALF = 0.24;
	private static final long ORIGIN = System.nanoTime();
	private static volatile String cost;
	private static volatile String search;
	private static TrajectoryPlanner.SearchView seenView;
	private static int viewAge;

	private GuidanceRenderer() {
	}

	public static void register() {
		LevelExtractionEvents.END_EXTRACTION.register(context -> extract());
	}

	private static boolean on(boolean setting, String name) {
		return setting || VIEW.equals("all") || VIEW.contains(name);
	}

	/** Once a tick: the views' lines from the field and the player. */
	public static void tick(NavigationController nav) {
		Minecraft mc = Minecraft.getInstance();
		var s = nav.config().visuals;
		boolean line = on(s.guideLine, "line"), corridor = on(s.guideCorridor, "corridor"), trailOn = on(s.guideTrail, "trail");
		boolean plan = on(s.guidePlan, "plan"), landings = on(s.guideLandings, "landings"), costOn = on(s.guideCost, "cost");
		boolean alternatives = on(s.guideAlternatives, "alternatives"), rejected = on(s.guideRejected, "rejected");
		boolean original = on(s.guideOriginal, "original");
		TrajectoryPlanner.exportView = alternatives || rejected || plan;
		if (mc.player == null || nav.state() == NavigationController.State.IDLE || !nav.config().showPath
			|| !(line || corridor || trailOn || plan || landings || costOn || alternatives || rejected || original)) {
			frame = null;
			ribbon = null;
			cost = null;
			search = null;
			TrajectoryPlanner.clearView();
			trail.clear();
			return;
		}
		Vec3 at = mc.player.position();
		if (trailOn) {
			// A teleport (the next leg of a test run) starts a new trail: no line across the jump.
			if (!trail.isEmpty() && trail.peekLast().distanceTo(at) > TELEPORT_BLOCKS) {
				trail.clear();
			}
			trail.addLast(at);
			while (trail.size() > TRAIL_TICKS) {
				trail.removeFirst();
			}
		}
		boolean cut = false;
		Ribbon laid = null;
		GuidanceField field = nav.guidance();
		List<Vec3> centre = List.of();
		List<Vec3> left = List.of(), right = List.of();
		List<Vec3[]> gates = List.of();
		List<Vec3> landed = List.of();
		if (field != null && (line || corridor || landings)) {
			GuidanceField.Way way = field.way(at.x, at.y, at.z, WAY_POINTS);
			List<Vec3> points = new ArrayList<>();
			List<MoveType> types = new ArrayList<>();
			for (int i = 0; i < way.points().size(); i++) {
				Vec3 p = way.points().get(i);
				if (p.distanceTo(at) > SHOWN) {
					cut = true;
					break;
				}
				points.add(p);
				if (i > 0) {
					types.add(way.types().get(i - 1));
				}
			}
			if (points.size() >= 2) {
				List<Vec3> floating = new ArrayList<>(points.size() + 1);
				floating.add(at.add(0, 1.0, 0));
				for (Vec3 p : points) {
					floating.add(p.add(0, 1.0, 0));
				}
				if (line) {
					List<Vec3> onFloor = new ArrayList<>(points.size() + 1);
					onFloor.add(at);
					onFloor.addAll(points);
					laid = lay(mc.level, onFloor, cut || way.points().size() >= WAY_POINTS, goalOf(nav, at));
				}
				if (corridor) {
					left = new ArrayList<>();
					right = new ArrayList<>();
					gates = new ArrayList<>();
					for (int i = 0; i < points.size(); i++) {
						Vec3 p = points.get(i);
						Vec3 q = points.get(Math.min(points.size() - 1, i + 1));
						Vec3 o = points.get(Math.max(0, i - 1));
						double dx = q.x - o.x, dz = q.z - o.z, length = Math.hypot(dx, dz);
						if (length < 1.0E-6) {
							continue;
						}
						double w = field.width(p.x, p.y, p.z);
						double px = -dz / length * w, pz = dx / length * w;
						Vec3 l = new Vec3(p.x + px, p.y + 0.06, p.z + pz), r = new Vec3(p.x - px, p.y + 0.06, p.z - pz);
						left.add(l);
						right.add(r);
						if (i % 4 == 2) {
							gates.add(new Vec3[] {l, l.add(0, 1.6, 0), r.add(0, 1.6, 0), r});
						}
					}
					left = smooth(left, 2);
					right = smooth(right, 2);
				}
				if (landings) {
					landed = new ArrayList<>();
					for (int i = 0; i < types.size(); i++) {
						if (types.get(i).needsJump() || types.get(i) == MoveType.DROP) {
							landed.add(points.get(i + 1));
						}
					}
				}
			}
		}
		if (field == null && line && nav.path() != null && nav.projection() != null) {
			// No field: the line is the route being followed, from the player on.
			var route = nav.path();
			List<Vec3> floating = new ArrayList<>();
			floating.add(at.add(0, 1.0, 0));
			for (int i = nav.projection().segment() + 1; i < route.size(); i++) {
				Vec3 p = route.point(i);
				if (p.distanceTo(at) > SHOWN) {
					break;
				}
				floating.add(p.add(0, 1.0, 0));
			}
			if (floating.size() >= 2) {
				List<Vec3> onFloor = new ArrayList<>(floating.size());
				for (Vec3 p : floating) {
					onFloor.add(p.add(0, -1.0, 0));
				}
				laid = lay(mc.level, onFloor, floating.size() - 1 < route.size() - (nav.projection().segment() + 1), goalOf(nav, at));
			}
		}
		List<Vec3> played = plan ? List.copyOf(nav.movement().predictedTrajectory()) : List.of();
		TrajectoryPlanner.SearchView view = TrajectoryPlanner.lastView();
		if (view != seenView) {
			seenView = view;
			viewAge = 0;
		} else {
			viewAge++;
		}
		boolean fresh = view != null && viewAge <= VIEW_FRESH_TICKS;
		List<Vec3> planLandings = plan && fresh ? view.landings() : List.of();
		List<List<Vec3>> others = alternatives && fresh ? view.alternatives() : List.of();
		float[] thrown = rejected && fresh ? view.rejected() : new float[0];
		List<Vec3> dropped = rejected && fresh ? view.dropped() : List.of();
		List<Vec3> found = new ArrayList<>();
		if (original && nav.guidanceRoute() != null && nav.guidanceRoute() != nav.path()) {
			var route = nav.guidanceRoute();
			for (int i = 0; i < route.size(); i++) {
				Vec3 p = route.point(i);
				if (p.distanceTo(at) <= SHOWN) {
					found.add(p.add(0, 0.08, 0));
				} else if (!found.isEmpty()) {
					break;
				}
			}
		}
		ribbon = laid;
		frame = new Frame(centre, left, right, gates, landed, trailOn ? List.copyOf(trail) : List.of(), played, planLandings, others, thrown, dropped, found);
		search = (alternatives || rejected) ? searchLine(view, fresh, alternatives, rejected) : null;
		if (costOn && field != null) {
			double here = field.ticks(at.x, at.y, at.z);
			double route = nav.guidanceRoute() == null ? Double.NaN : GuidanceField.priceRoute(nav.guidanceRoute(), nav.movement().profile());
			cost = Double.isNaN(here) ? "Guidance: off the field" : String.format(Locale.ROOT, "Guidance: %.0f ticks to go (%.1f s); the route as found, by the same model, %.0f ticks; field %s",
				here, here / 20.0, route, field.nodes > 0 ? String.format(Locale.ROOT, "%d places, built in %.0f ms", field.nodes, field.millis) : "-");
		} else {
			cost = costOn ? "Guidance: no field yet" : null;
		}
	}

	/** The search view on screen: what was played, how much dearer the others were, and what was thrown out and why. */
	private static String searchLine(TrajectoryPlanner.SearchView view, boolean fresh, boolean alternatives, boolean rejected) {
		if (view == null || !fresh) {
			return "Search: none lately (the movement planner drives)";
		}
		StringBuilder b = new StringBuilder(String.format(Locale.ROOT, "Search #%d %s, played: %s", view.id(), view.status(), view.source()));
		if (alternatives) {
			b.append("; others ").append(view.alternativeWhy().isEmpty() ? "none" : String.join(" ", view.alternativeWhy()));
		}
		if (rejected) {
			long[] counts = view.rejectCounts();
			StringBuilder r = new StringBuilder();
			for (int i = 1; i < counts.length; i++) {
				if (counts[i] > 0) {
					r.append(r.length() == 0 ? "" : ", ").append(TrajectoryPlanner.rejectName(i)).append(' ').append(counts[i]);
				}
			}
			b.append("; thrown out: ").append(r.length() == 0 ? "none" : r);
			if (view.droppedWhy() != null) {
				b.append("; not played: ").append(view.droppedWhy());
			}
		}
		return b.toString();
	}

	/** Chaikin's corner cutting, a few rounds: a smooth line through the field's places, ends kept. */
	private static List<Vec3> smooth(List<Vec3> points, int rounds) {
		List<Vec3> out = points;
		for (int r = 0; r < rounds && out.size() >= 3; r++) {
			List<Vec3> next = new ArrayList<>(out.size() * 2);
			next.add(out.get(0));
			for (int i = 0; i + 1 < out.size(); i++) {
				Vec3 a = out.get(i), b = out.get(i + 1);
				next.add(a.scale(0.75).add(b.scale(0.25)));
				next.add(a.scale(0.25).add(b.scale(0.75)));
			}
			next.add(out.get(out.size() - 1));
			out = next;
		}
		return out;
	}

	private static void extract() {
		Minecraft mc = Minecraft.getInstance();
		Frame f = frame;
		Ribbon r = ribbon;
		if (f == null && r == null || mc.player == null || mc.gui.hud.isHidden()) {
			return;
		}
		try (var collection = mc.levelExtractor.collectPerFrameMainThreadGizmos()) {
			if (r != null) {
				Vec3 player = mc.player.getPosition(mc.getDeltaTracker().getGameTimeDeltaPartialTick(false));
				double seconds = (System.nanoTime() - ORIGIN) / 1.0E9;
				int from = com.brian.pathwalker.config.theme.Theme.INSTANCE.getLavender().getArgb();
				int to = com.brian.pathwalker.config.theme.Theme.INSTANCE.getMauve().getArgb();
				Gizmos.addGizmo(new RibbonGizmo(r, player, seconds, false, from, to));
				if (com.pathwalker.PathWalkerClient.navigation().config().visuals.throughBlocks) {
					Gizmos.addGizmo(new RibbonGizmo(r, player, seconds, true, from, to)).setAlwaysOnTop();
				}
			}
			if (f != null) {
				GizmoProperties shown = Gizmos.addGizmo(f);
				shown.setAlwaysOnTop();
			}
		}
	}

	/** Where the trip ends, for its marker: null when that is too far off to show. */
	private static Vec3 goalOf(NavigationController nav, Vec3 at) {
		BlockPos goal = nav.destination();
		if (goal == null) {
			return null;
		}
		Vec3 v = Vec3.atBottomCenterOf(goal);
		return v.distanceTo(at) <= SHOWN + 32.0 ? v : null;
	}

	/** The way as a band on the floor: smoothed across, each point at the top of whatever floor is under it, with its two edges. */
	private static Ribbon lay(Level level, List<Vec3> way, boolean cut, Vec3 goal) {
		List<Vec3> smoothed = smooth(level == null ? way : ease(level, way), 2);
		int n = smoothed.size();
		Vec3[] centre = new Vec3[n], left = new Vec3[n], right = new Vec3[n];
		double[] along = new double[n];
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
		for (int i = 0; i < n; i++) {
			Vec3 v = smoothed.get(i);
			double top = level == null ? Double.NaN : floorTop(level, p, v.x, v.y, v.z);
			centre[i] = new Vec3(v.x, (Double.isNaN(top) ? v.y : top) + RIBBON_LIFT, v.z);
			along[i] = i == 0 ? 0.0 : along[i - 1] + centre[i].distanceTo(centre[i - 1]);
		}
		for (int i = 0; i < n; i++) {
			Vec3 a = centre[Math.max(0, i - 1)], b = centre[Math.min(n - 1, i + 1)];
			double dx = b.x - a.x, dz = b.z - a.z, length = Math.hypot(dx, dz);
			double px = length < 1.0E-6 ? 0.0 : -dz / length * RIBBON_HALF, pz = length < 1.0E-6 ? 0.0 : dx / length * RIBBON_HALF;
			left[i] = centre[i].add(px, 0, pz);
			right[i] = centre[i].add(-px, 0, -pz);
		}
		return new Ribbon(centre, left, right, along, cut, goal);
	}

	/**
	 * The way with its block-to-block kinks taken out, for drawing: the way comes off a grid, a step straight and a step
	 * across by turns, and drawn as it comes the band wriggled a third of a block either side every few blocks (h8-gal).
	 * Each point on level ground is moved to the weighted middle of the five round it, twice over, where that is still
	 * open floor at its own height; points at a step, a jump or a drop stay where they are.
	 */
	private static List<Vec3> ease(Level level, List<Vec3> way) {
		int n = way.size();
		if (n < 5) {
			return way;
		}
		List<Vec3> out = new java.util.ArrayList<>(way);
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
		for (int round = 0; round < 2; round++) {
			List<Vec3> from = new java.util.ArrayList<>(out);
			for (int i = 2; i < n - 2; i++) {
				Vec3 c = from.get(i);
				double x = 0.0, z = 0.0;
				boolean level5 = true;
				for (int k = -2; k <= 2; k++) {
					Vec3 v = from.get(i + k);
					int weight = 3 - Math.abs(k);
					x += v.x * weight;
					z += v.z * weight;
					level5 &= Math.abs(v.y - c.y) < 0.6 && Math.abs(v.x - c.x) < 3.0 && Math.abs(v.z - c.z) < 3.0;
				}
				if (!level5) {
					continue;
				}
				x /= 9.0;
				z /= 9.0;
				double own = floorTop(level, p, c.x, c.y, c.z), top = floorTop(level, p, x, c.y, z);
				if (Double.isNaN(own) || Double.isNaN(top) || Math.abs(top - own) > 0.3
					|| !level.getBlockState(p.set(Mth.floor(x), Mth.floor(own + 0.2), Mth.floor(z))).getCollisionShape(level, p).isEmpty()
					|| !level.getBlockState(p.set(Mth.floor(x), Mth.floor(own + 1.2), Mth.floor(z))).getCollisionShape(level, p).isEmpty()) {
					continue;
				}
				out.set(i, new Vec3(x, c.y, z));
			}
		}
		return out;
	}

	/** The top of the floor under a point of the way (a stair's or slab's own top where it stands on one); NaN over a gap. */
	private static double floorTop(Level level, BlockPos.MutableBlockPos p, double x, double y, double z) {
		int bx = Mth.floor(x), bz = Mth.floor(z);
		for (int by = Mth.floor(y + 0.6); by >= Mth.floor(y - 1.6); by--) {
			var shape = level.getBlockState(p.set(bx, by, bz)).getCollisionShape(level, p);
			if (shape.isEmpty()) {
				continue;
			}
			double top = shape.max(Direction.Axis.Y, z - bz, x - bx);
			if (Double.isFinite(top) && top > 0.0 && by + top <= y + 0.75) {
				return by + top;
			}
		}
		return Double.NaN;
	}

	private record Ribbon(Vec3[] centre, Vec3[] left, Vec3[] right, double[] along, boolean cut, Vec3 goal) {
	}

	/** One frame of the band: drawn from where the player is in this frame, the arrowheads where they have got to by now. */
	private record RibbonGizmo(Ribbon r, Vec3 player, double seconds, boolean onTop, int from, int to) implements Gizmo {
		private static final double ARROW_EVERY = 3.0, ARROW_SPEED = 2.5;

		@Override
		public void emit(GizmoPrimitives g, float alpha) {
			int n = r.centre.length;
			double total = n == 0 ? 0.0 : r.along[n - 1];
			for (int i = 0; i + 1 < n; i++) {
				double mid = (r.along[i] + r.along[i + 1]) / 2.0;
				double s = alpha * strength(mid, total, r.centre[i]);
				if (s < 0.02) {
					continue;
				}
				int rgb = mix(from, to, Math.min(1.0, mid / 48.0));
				if (onTop) {
					g.addLine(r.centre[i], r.centre[i + 1], argb(rgb, s * 0.20), 1.5F);
					continue;
				}
				// Both ways round, so it shows from above and from below; seen through, the two together are the fill.
				g.addQuad(r.left[i], r.left[i + 1], r.right[i + 1], r.right[i], argb(rgb, s * 0.11));
				g.addQuad(r.right[i], r.right[i + 1], r.left[i + 1], r.left[i], argb(rgb, s * 0.11));
				g.addLine(r.left[i], r.left[i + 1], argb(rgb, s * 0.95), 2.5F);
				g.addLine(r.right[i], r.right[i + 1], argb(rgb, s * 0.95), 2.5F);
			}
			if (!onTop && n >= 2) {
				int i = 0;
				for (double d = seconds * ARROW_SPEED % ARROW_EVERY; d < total; d += ARROW_EVERY) {
					while (i + 2 < n && r.along[i + 1] < d) {
						i++;
					}
					Vec3 a = r.centre[i], b = r.centre[i + 1];
					double span = r.along[i + 1] - r.along[i], dx = b.x - a.x, dz = b.z - a.z, flat = Math.hypot(dx, dz);
					if (span < 1.0E-6 || flat < 1.0E-6) {
						continue;
					}
					Vec3 at = a.lerp(b, Mth.clamp((d - r.along[i]) / span, 0.0, 1.0)).add(0, 0.01, 0);
					double s = alpha * strength(d, total, at);
					if (s < 0.02) {
						continue;
					}
					double ux = dx / flat, uz = dz / flat, w = RIBBON_HALF * 0.62;
					Vec3 tip = at.add(ux * 0.17, 0, uz * 0.17);
					int white = argb(mix(mix(from, to, Math.min(1.0, d / 48.0)), 0xFFFFFF, 0.6), s * 0.95);
					g.addLine(at.add(-ux * 0.10 - uz * w, 0, -uz * 0.10 + ux * w), tip, white, 2.5F);
					g.addLine(at.add(-ux * 0.10 + uz * w, 0, -uz * 0.10 - ux * w), tip, white, 2.5F);
				}
			}
			if (r.goal != null) {
				marker(g, r.goal.add(0, RIBBON_LIFT, 0), alpha * (onTop ? 0.30F : 1.0F));
			}
		}

		/** Faded in over the first steps from the player, so the band never runs under the feet, and out toward where it is cut off. */
		private double strength(double along, double total, Vec3 at) {
			double near = along > 6.0 ? 1.0 : Mth.clamp((Math.hypot(at.x - player.x, at.z - player.z) - 0.7) / 1.3, 0.0, 1.0);
			double far = r.cut ? Mth.clamp((total - along) / 14.0, 0.0, 1.0) : 1.0;
			return near * far;
		}

		/** The destination: a disc with a ring, a second ring spreading out from it every two seconds, and a thin column of light. */
		private void marker(GizmoPrimitives g, Vec3 c, float alpha) {
			double beat = seconds * 0.5 % 1.0;
			circle(g, c, 0.42, to, alpha * 0.95, 2.5F);
			circle(g, c, 0.42 + 0.55 * beat, to, alpha * 0.8 * (1.0 - beat), 2.0F);
			if (!onTop) {
				Vec3[] fan = new Vec3[26];
				fan[0] = c;
				for (int k = 0; k <= 24; k++) {
					double a = Math.PI * 2 * k / 24;
					fan[k + 1] = new Vec3(c.x + Math.cos(a) * 0.42, c.y, c.z - Math.sin(a) * 0.42);
				}
				g.addTriangleFan(fan, argb(to, alpha * 0.20));
			}
			for (int k = 0; k < 6; k++) {
				g.addLine(c.add(0, k * 0.5, 0), c.add(0, k * 0.5 + 0.5, 0), argb(mix(to, 0xFFFFFF, 0.35), alpha * 0.85 * (1.0 - k / 6.0)), 3.0F);
			}
		}

		private static void circle(GizmoPrimitives g, Vec3 c, double radius, int rgb, double alpha, float width) {
			if (alpha < 0.02) {
				return;
			}
			Vec3 last = null;
			for (int k = 0; k <= 32; k++) {
				double a = Math.PI * 2 * k / 32;
				Vec3 p = new Vec3(c.x + Math.cos(a) * radius, c.y, c.z + Math.sin(a) * radius);
				if (last != null) {
					g.addLine(last, p, argb(rgb, alpha), width);
				}
				last = p;
			}
		}

		private static int mix(int a, int b, double t) {
			int red = (int) Math.round(Mth.lerp(t, a >> 16 & 255, b >> 16 & 255)), green = (int) Math.round(Mth.lerp(t, a >> 8 & 255, b >> 8 & 255));
			return red << 16 | green << 8 | (int) Math.round(Mth.lerp(t, a & 255, b & 255));
		}
	}

	/** The cost line, under the debug overlay's place, while that view is on. */
	public static void extractHud(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null) {
			return;
		}
		int y = mc.getWindow().getGuiScaledHeight() - 72;
		for (String text : new String[] {search, cost}) {
			if (text == null) {
				continue;
			}
			int width = mc.font.width(text);
			int x = Math.max(2, (mc.getWindow().getGuiScaledWidth() - width) / 2);
			graphics.fill(x - 2, y - 2, x + width + 2, y + mc.font.lineHeight + 1, 0x90000000);
			graphics.text(mc.font, text, x, y, 0xFF8FFFE6, true);
			y -= mc.font.lineHeight + 4;
		}
	}

	private record Frame(List<Vec3> centre, List<Vec3> left, List<Vec3> right, List<Vec3[]> gates, List<Vec3> landings, List<Vec3> trail,
		List<Vec3> plan, List<Vec3> planLandings, List<List<Vec3>> alternatives, float[] rejected, List<Vec3> dropped, List<Vec3> original) implements Gizmo {
		@Override
		public void emit(GizmoPrimitives g, float alpha) {
			polyline(g, original, ORIGINAL_COLOR, 2.0F, alpha * 0.7F);
			polyline(g, centre, LINE_COLOR, 3.0F, alpha * 0.95F);
			polyline(g, left, CORRIDOR_COLOR, 2.0F, alpha * 0.7F);
			polyline(g, right, CORRIDOR_COLOR, 2.0F, alpha * 0.7F);
			for (Vec3[] gate : gates) {
				for (int i = 0; i + 1 < gate.length; i++) {
					g.addLine(gate[i], gate[i + 1], argb(CORRIDOR_COLOR, alpha * 0.45), 1.5F);
				}
			}
			polyline(g, trail, TRAIL_COLOR, 2.0F, alpha * 0.8F);
			polyline(g, plan, PLAN_COLOR, 3.0F, alpha * 0.95F);
			for (Vec3 p : landings) {
				ring(g, p.add(0, 0.05, 0), 0.35, LANDING_COLOR, alpha);
			}
			for (Vec3 p : planLandings) {
				ring(g, p.add(0, 0.05, 0), 0.25, PLAN_COLOR, alpha);
			}
			for (List<Vec3> other : alternatives) {
				polyline(g, other, ALTERNATIVE_COLOR, 1.5F, alpha * 0.75F);
				if (!other.isEmpty()) {
					ring(g, other.get(other.size() - 1).add(0, 0.05, 0), 0.15, ALTERNATIVE_COLOR, alpha * 0.8F);
				}
			}
			polyline(g, dropped, DROPPED_COLOR, 2.5F, alpha * 0.9F);
			for (int i = 0; i + 3 < rejected.length; i += 4) {
				int reason = (int) rejected[i + 3];
				int rgb = REJECT_COLORS[Math.clamp(reason, 0, REJECT_COLORS.length - 1)];
				double x = rejected[i], y = rejected[i + 1] + 0.1, z = rejected[i + 2], d = 0.09;
				g.addLine(new Vec3(x - d, y, z - d), new Vec3(x + d, y, z + d), argb(rgb, alpha * 0.85), 1.5F);
				g.addLine(new Vec3(x - d, y, z + d), new Vec3(x + d, y, z - d), argb(rgb, alpha * 0.85), 1.5F);
			}
		}

		private static void polyline(GizmoPrimitives g, List<Vec3> points, int rgb, float width, float strength) {
			for (int i = 0; i + 1 < points.size(); i++) {
				g.addLine(points.get(i), points.get(i + 1), argb(rgb, strength), width);
			}
		}

		private static void ring(GizmoPrimitives g, Vec3 c, double r, int rgb, float alpha) {
			Vec3 last = null;
			for (int k = 0; k <= 12; k++) {
				double a = Math.PI * 2 * k / 12;
				Vec3 p = new Vec3(c.x + Math.cos(a) * r, c.y, c.z + Math.sin(a) * r);
				if (last != null) {
					g.addLine(last, p, argb(rgb, alpha * 0.95), 2.5F);
				}
				last = p;
			}
		}
	}

	private static int argb(int rgb, double alpha) {
		return (Math.clamp((int) (alpha * 254), 1, 254) << 24) | (rgb & 0xFFFFFF);
	}
}
