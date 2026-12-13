package com.pathwalker.aotv;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.movement.Transmission;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * Checks a teleport trip against its own route, every tick, and says what went wrong with it.
 *
 * The pilot (AotvTravel) reports each route it adopts, each click and each landing; the walker (NavigationController)
 * reports when the trip begins and ends and each tick it walks. From those and from where the player is each tick, this
 * works out how far the player is from the route's line, whether a landing came out where it was worked out, whether the
 * trip went back over ground it had covered or away from the destination, how long the player stood, fell or walked, and
 * whether a route was found again from the place the last one was. Each finding is a note (worth a look) or a problem
 * (something a person watching would call a mistake), logged the moment it happens as an "[audit]" line and counted in a
 * result line when the trip ends. A trip with no problems is CLEAN.
 *
 * Every tick of the trip is also written to a file of its own in the game folder (aotv-audit/), one line a tick: where
 * the player was, what the walker and the pilot were doing, which route and how far along it, how far off it, and what
 * happened on that tick. tools/aotv-audit.ps1 reads the "[audit]" lines of a run and fails when any trip had a problem.
 *
 * Nothing here steers anything: it only watches. A failure in it (a file that can't be written) is logged once and the
 * trip goes on unwatched.
 */
public final class RouteAudit {
	/** A landing this far from the route's line is noted; this far, it is a problem. A click across a corner may come out five blocks from the way. */
	private static final double LANDING_NOTE_BLOCKS = 2.5;
	private static final double LANDING_PROBLEM_BLOCKS = 5.5;
	/** In flight the player falls between clicks, so a tick may be further off the line than a landing is. */
	private static final double FLIGHT_NOTE_BLOCKS = 5.0;
	private static final double FLIGHT_PROBLEM_BLOCKS = 8.0;
	/** Standing still in the middle of a trip: noted after this long, a problem after this long. */
	private static final int STOOD_NOTE_TICKS = 12;
	private static final int STOOD_PROBLEM_TICKS = 30;
	/** Before the first click the way has to be found and the view turned to it, as a player looks round before setting off. */
	private static final int STOOD_AT_START_NOTE_TICKS = 20;
	private static final int STOOD_AT_START_PROBLEM_TICKS = 40;
	/**
	 * A landing this far from where the click was worked out to come out. The pilot only makes clicks whose outcome is
	 * the same block or the next one when the view is a hair off (a line of sight that ends on the edge between two
	 * blocks can come out in either), so up to a block and a half is noted and anything more is a problem.
	 */
	private static final double ELSEWHERE_NOTE_BLOCKS = 0.5;
	private static final double ELSEWHERE_PROBLEM_BLOCKS = 1.5;
	/** A landing this near (sideways, and up or down) a place the player had been two or more landings before is going back. */
	private static final double BACK_SIDE_BLOCKS = 6.0;
	private static final double BACK_UP_BLOCKS = 8.0;
	/**
	 * Further from the destination than the nearest the trip has been: noted from this much. A problem when it is this
	 * much and also this share of how near the trip had got. A way round a mountain goes thirty blocks the wrong way with
	 * two hundred still to go, and that is the map; thirty blocks away from a destination that was thirty blocks off is
	 * the trip having gone to the wrong place first.
	 */
	private static final double AWAY_NOTE_BLOCKS = 8.0;
	private static final double AWAY_PROBLEM_BLOCKS = 24.0;
	private static final double AWAY_PROBLEM_SHARE = 0.5;
	/** A fall between one landing and the next click or the ground. */
	private static final double FELL_NOTE_BLOCKS = 5.0;
	private static final double FELL_PROBLEM_BLOCKS = 10.0;
	/**
	 * A fall this far before a click that comes out as high as the fall began, or higher: the trip had the height, dropped
	 * it and climbed it again. Six blocks is thirteen ticks in the air, most of a second's worth of clicks not made.
	 */
	private static final double FELL_BACK_BLOCKS = 6.0;
	/** Walking nearer the destination than this is the last step, which is the walker's to make. */
	private static final double LAST_STEP_BLOCKS = 3.0;
	/** A new route from this near where the last one was found is the same look had twice. */
	private static final double SAME_PLACE_BLOCKS = 6.0;
	/** The view turning this far in one tick is a snap; the pilot's hand stays near 25. */
	private static final double VIEW_SNAP_DEGREES = 45.0;
	/**
	 * A click this near the pilot's own aim is on it. The hand's clicks land where its turns end, somewhere in the mark;
	 * a trip of this many clicks or more with most of them on the aim has had its view put there.
	 */
	private static final double ON_THE_AIM_DEGREES = 0.05;
	private static final int ON_THE_AIM_CLICKS = 4;
	/** The furthest from the aim its turn was made for that a click may land: the most a mark is allowed to reach. */
	private static final double MOST_OFF_AIM_DEGREES = 5.0;
	private static final int KEEP_FILES = 300;

	private boolean open;
	private String what = "";
	private BlockPos goal;
	private Vec3 startedAt;
	private int ticks;
	private Vec3 lastPos;
	private float lastYaw;
	private float lastPitch;
	private float lastHealth;
	private boolean wasInLiquid;

	private List<Vec3> way = List.of();
	private boolean ground;
	private String routeKind = "none";
	private int routes;
	private Vec3 routeFoundAt;
	/** Whether the player has got onto the route in force: a route may begin a click away from them. */
	private boolean onRoute;

	private final List<Vec3> places = new ArrayList<>();
	private int clicks;
	private int landings;
	private int lastClickTick = -1000;
	private int shortestGap = Integer.MAX_VALUE;
	private double flown;
	private double nearest;
	private boolean awayNoted;
	private boolean awayProblem;
	private double highY;
	private double worstFall;
	/** When the trip began, and how many ticks at its start were for time from before then (tick). */
	private long beganNanos;
	private int caughtUp;
	private double worstLanding;
	private double landingSum;
	private int landingsMeasured;
	private double worstInFlight;

	private int offTicks;
	private double offMost;
	private Vec3 offWhere;

	private int stillTicks;
	private boolean stillAtStart;
	private boolean roundNoted;
	private String stillDoing = "";
	private Vec3 stillAt;
	private int stoodTicks;
	private int longestStand;

	private boolean walkingNow;
	private String walkingWhy = "";
	private int walkedTicks;
	private int walkedFarTicks;
	private int farStretch;
	private Vec3 farFrom;

	private int problemCount;
	private int noteCount;
	private final Map<String, Integer> problems = new LinkedHashMap<>();
	private final Map<String, Integer> notes = new LinkedHashMap<>();
	private final StringBuilder events = new StringBuilder();
	private String hand = "";
	/**
	 * The hand (view/Hand): the turns it began, how many of them were a second go at a click whose mark had moved, how
	 * many turns the model was asked for to get them, how many were begun though their click didn't come on the tick the
	 * mark was worked out for, and the turns of kinds the model has seen few of (begun steeply up or down, to a mark
	 * smaller or bigger than the ones it was trained on).
	 */
	private int turns;
	private int turnsAgain;
	private int turnsAsked;
	private int turnsUnfit;
	private int steepStarts;
	private int smallMarks;
	private int bigMarks;
	/** How far from the pilot's own aim the clicks landed, in degrees: the sum, the most, how many were dead on it, and how many had a mark with any room in it. */
	private double offAimSum;
	private double offAimMost;
	private int onTheAim;
	private int roomyClicks;
	/** Clicks through the air that came out in the block next to the one aimed for: made as they were, not lined up again. */
	private int nextBlocks;
	/** Clicks that came out in the very block their turn was made for. */
	private int asPlanned;
	private double markSum;
	private boolean handTurning;
	private int stillTurning;
	private BufferedWriter file;
	private Path filePath;
	private boolean fileFailed;

	public boolean isOpen() {
		return open;
	}

	/** A trip begins. One still open is closed first, as stopped. */
	public void begin(LocalPlayer player, BlockPos destination, String what) {
		if (open) {
			end("stopped", "another trip began", player);
		}
		if (player == null || destination == null) {
			return;
		}
		if (PathWalkerClient.hand() != null) {
			// The frames are counted from the start of the trip.
			PathWalkerClient.hand().takeFrames();
		}
		open = true;
		this.what = what;
		goal = destination;
		startedAt = player.position();
		beganNanos = System.nanoTime();
		caughtUp = 0;
		ticks = 0;
		lastPos = startedAt;
		lastYaw = player.getYRot();
		lastPitch = player.getXRot();
		lastHealth = player.getHealth();
		wasInLiquid = player.isInWater() || player.isInLava();
		way = List.of();
		ground = false;
		routeKind = "none";
		routes = 0;
		routeFoundAt = null;
		onRoute = false;
		places.clear();
		places.add(startedAt);
		clicks = 0;
		landings = 0;
		lastClickTick = -1000;
		shortestGap = Integer.MAX_VALUE;
		flown = 0.0;
		nearest = toGoal(startedAt);
		awayNoted = false;
		awayProblem = false;
		highY = startedAt.y;
		worstFall = 0.0;
		worstLanding = 0.0;
		landingSum = 0.0;
		landingsMeasured = 0;
		worstInFlight = 0.0;
		offTicks = 0;
		offMost = 0.0;
		stillTicks = 0;
		stillAtStart = false;
		roundNoted = false;
		stoodTicks = 0;
		longestStand = 0;
		walkingNow = false;
		walkedTicks = 0;
		walkedFarTicks = 0;
		farStretch = 0;
		problemCount = 0;
		noteCount = 0;
		problems.clear();
		notes.clear();
		events.setLength(0);
		turns = 0;
		turnsAgain = 0;
		turnsAsked = 0;
		turnsUnfit = 0;
		steepStarts = 0;
		smallMarks = 0;
		bigMarks = 0;
		offAimSum = 0.0;
		offAimMost = 0.0;
		onTheAim = 0;
		roomyClicks = 0;
		nextBlocks = 0;
		asPlanned = 0;
		markSum = 0.0;
		handTurning = false;
		stillTurning = 0;
		openFile();
		PathWalkerClient.LOGGER.info("[audit] BEGIN {} from {} to {}, {} blocks in a straight line{}", what, at(startedAt), destination.toShortString(), String.format("%.1f", nearest),
			filePath == null ? "" : ", every tick in " + filePath);
	}

	/** The pilot has a route: its points, where it is meant to end (null when it only goes as far as it goes), and what kind it is. */
	public void route(List<Vec3> points, Vec3 end, boolean alongTheGround, String kind, LocalPlayer player) {
		if (!open || player == null) {
			return;
		}
		closeOff();
		Vec3 at = player.position();
		routes++;
		if (routes > 1 && !(alongTheGround && ground)) {
			double moved = routeFoundAt == null ? Double.POSITIVE_INFINITY : at.distanceTo(routeFoundAt);
			String text = String.format("route %d (%s, after %s) found %.1f blocks from where the last was", routes, kind, routeKind, moved);
			if (moved < SAME_PLACE_BLOCKS) {
				problem("route-redone", text + ": the same look had twice");
			} else {
				note("route-changed", text);
			}
			if (routeKind.contains("as far as it goes") && player.onGround() && goal != null) {
				// The last way stopped short of the destination (at the edge of the loaded world, on a server with a short view
				// distance, or where the open air did), and nothing joined the way on to it in flight: the player came down at
				// its end, mid-trip, and stood while the way on was looked for.
				problem("stopped-short", String.format("route %d was found standing at %s, %.1f blocks from the destination: route %d stopped short of it, and no way on was joined to it in flight",
					routes, at(at), Math.sqrt(at.distanceToSqr(goal.getX() + 0.5, goal.getY(), goal.getZ() + 0.5)), routes - 1));
			}
		}
		List<Vec3> line = new ArrayList<>(points);
		if (end != null && (line.isEmpty() || line.get(line.size() - 1).distanceToSqr(end) > 0.01)) {
			line.add(end);
		}
		way = line;
		ground = alongTheGround;
		routeKind = kind;
		routeFoundAt = at;
		onRoute = !line.isEmpty() && distanceToWay(at.add(0.0, 0.9, 0.0), 0, true) <= 4.0;
		events.append(String.format("route %d %s %d points%s;", routes, kind.replace(' ', '_'), line.size(), onRoute ? "" : " begins_a_click_away"));
	}

	/**
	 * The route in force has been changed ahead of the player: the way on was found in flight and joined to it. The part
	 * already flown, and the part the player is on, are the same points as before.
	 */
	public void extended(List<Vec3> points, Vec3 end, String kind) {
		if (!open) {
			return;
		}
		List<Vec3> line = new ArrayList<>(points);
		if (end != null && (line.isEmpty() || line.get(line.size() - 1).distanceToSqr(end) > 0.01)) {
			line.add(end);
		}
		way = line;
		routeKind = kind;
		events.append(String.format("route_joined %s %d points;", kind.replace(' ', '_'), line.size()));
	}

	/**
	 * The hand has begun a turn to a click: what kind ("reaction" or "chain"), how far the view has to go, how far off
	 * the middle of the mark the click may land, when its click comes, how many turns the model was asked for before
	 * this one was begun, whether it is another go at a click whose mark had moved by the time the last turn landed,
	 * and whether its click comes on the tick its mark was worked out for.
	 */
	public void turn(String kind, double size, double radius, double clickMs, int asked, boolean again, boolean fits, boolean steepStart, boolean smallMark, boolean bigMark) {
		if (!open) {
			return;
		}
		turns++;
		turnsAsked += asked;
		turnsAgain += again ? 1 : 0;
		turnsUnfit += fits ? 0 : 1;
		steepStarts += steepStart ? 1 : 0;
		smallMarks += smallMark ? 1 : 0;
		bigMarks += bigMark ? 1 : 0;
		events.append(String.format("turn %s %.1f deg mark %.2f click %.0f ms asked %d%s%s;", kind, size, radius, clickMs, asked, again ? " again" : "", fits ? "" : " unfit"));
		if (radius <= 0.0) {
			// Never without saying so: a click that has to be on the exact aim is one the hand is given no room for.
			note("exact-aim", String.format("turn %d had to be to the exact aim: no view beside it makes the same teleport", turns));
		}
	}

	/** Whether the hand is moving the view this tick: standing while it does is the hand's time, not a wait. */
	public void turning(boolean now) {
		handTurning = now;
	}

	/**
	 * A click: where it will come out, the view it was made with, how far that view is from the pilot's own aim as it
	 * stands at the click (the click is made where the hand's turn landed, not on the aim) and from the aim the turn was
	 * made for, how far off the middle of its mark it was allowed to land, and how many more turns it took because the
	 * mark had moved.
	 */
	public void click(String kind, LocalPlayer player, Vec3 arrives, float yaw, float pitch, double offAim, double offTurnAim, double radius, int turnedAgain, boolean nextBlock, boolean asPlanned) {
		if (!open || player == null) {
			return;
		}
		nextBlocks += nextBlock ? 1 : 0;
		this.asPlanned += asPlanned ? 1 : 0;
		if (offTurnAim > MOST_OFF_AIM_DEGREES + 0.05 && !nextBlock) {
			// The hand is given a mark that keeps its click within five degrees of the aim the turn was made for.
			problem("off-the-mark", String.format("click %d landed %.2f degrees from the aim its turn was made for: more than the %.0f a mark allows", clicks + 1, offTurnAim, MOST_OFF_AIM_DEGREES));
		}
		offAimSum += offAim;
		offAimMost = Math.max(offAimMost, offAim);
		if (radius > 0.0) {
			roomyClicks++;
			markSum += radius;
			onTheAim += offAim < ON_THE_AIM_DEGREES ? 1 : 0;
		}
		clicks++;
		int gap = ticks - lastClickTick;
		if (clicks > 1) {
			shortestGap = Math.min(shortestGap, gap);
			if (gap < Transmission.COOLDOWN_TICKS) {
				problem("clicked-too-soon", String.format("click %d came %d ticks after the one before; the item needs %d", clicks, gap, Transmission.COOLDOWN_TICKS));
			}
		}
		lastClickTick = ticks;
		double dropped = highY - player.getY();
		if (dropped >= FELL_BACK_BLOCKS && arrives != null && arrives.y > highY - 1.0) {
			// Height that was had, let go of, and bought again with a click: a wait in the air that a person wouldn't make.
			worstFall = Math.max(worstFall, dropped);
			problem("fell-back", String.format("fell %.1f blocks from %.1f, and click %d then went back up to %.1f", dropped, highY, clicks, arrives.y));
			highY = player.getY();
		}
		fell(player.getY(), "before click " + clicks);
		if ("up".equals(kind)) {
			note("straight-up", String.format("click %d went straight up from %s", clicks, at(player.position())));
		} else if ("down".equals(kind)) {
			note("straight-down", String.format("click %d went straight down from %s", clicks, at(player.position())));
		}
		events.append(String.format("click %d %s to %s yaw %.2f pitch %.2f off aim %.2f (%.2f off the turn's) mark %.2f%s;", clicks, kind, at(arrives).replace(", ", "/"), yaw, pitch, offAim, offTurnAim, radius,
			(nextBlock ? asPlanned ? " the block the turn was made for" : " the next block" : "") + (turnedAgain > 0 ? " after " + turnedAgain + " more turns" : "")));
	}

	/** A teleport has landed. Expected is where the click was worked out to come out; null when nobody worked it out (a late one). */
	public void landed(LocalPlayer player, Vec3 expected, int progress) {
		if (!open || player == null) {
			return;
		}
		Vec3 at = player.position();
		landings++;
		if (expected != null && at.distanceTo(expected) > ELSEWHERE_NOTE_BLOCKS) {
			String text = String.format("landing %d is at %s, %.1f blocks from %s where it was worked out", landings, at(at), at.distanceTo(expected), at(expected));
			if (at.distanceTo(expected) > ELSEWHERE_PROBLEM_BLOCKS) {
				problem("landed-elsewhere", text);
			} else {
				note("landed-elsewhere", text + ": the next block, which a click that ends on the edge between two can come out in");
			}
		}
		if (way.size() >= 2) {
			double off = distanceToWay(at.add(0.0, 0.9, 0.0), progress, false);
			worstLanding = Math.max(worstLanding, off);
			landingSum += off;
			landingsMeasured++;
			String text = String.format("landing %d at %s is %.1f blocks from the route (%s)", landings, at(at), off, routeKind);
			if (off > LANDING_PROBLEM_BLOCKS) {
				problem("landing-off-route", text);
			} else if (off > LANDING_NOTE_BLOCKS) {
				note("landing-off-route", text);
			}
			onRoute = true;
		}
		for (int i = 0; i < places.size() - 1; i++) {
			Vec3 was = places.get(i);
			if (Math.hypot(at.x - was.x, at.z - was.z) < BACK_SIDE_BLOCKS && Math.abs(at.y - was.y) < BACK_UP_BLOCKS) {
				String text = String.format("landing %d at %s is back where the trip had been %d landings before (%s)", landings, at(at), places.size() - i, at(was));
				if (ground) {
					note("went-back", text + ", along the ground");
				} else {
					problem("went-back", text);
				}
				break;
			}
			if (!roundNoted && i < places.size() - 2 && Math.hypot(at.x - was.x, at.z - was.z) < BACK_SIDE_BLOCKS) {
				// Over or under a place it had been: fine where the map goes round (a way down a cliff), a detour where it needn't have.
				roundNoted = true;
				note("came-round", String.format("landing %d at %s is %.0f blocks %s where the trip had been %d landings before (%s)", landings, at(at), Math.abs(at.y - was.y),
					at.y < was.y ? "under" : "over", places.size() - i, at(was)));
			}
		}
		flown += at.distanceTo(places.get(places.size() - 1));
		places.add(at);
		double left = toGoal(at);
		if (left < nearest) {
			nearest = left;
			awayNoted = false;
			awayProblem = false;
		} else if (left > nearest + Math.max(AWAY_PROBLEM_BLOCKS, AWAY_PROBLEM_SHARE * nearest) && !awayProblem) {
			awayProblem = true;
			problem("wrong-way", String.format("landing %d at %s is %.1f blocks further from the destination than the trip had got", landings, at(at), left - nearest));
		} else if (left > nearest + AWAY_NOTE_BLOCKS && !awayNoted) {
			awayNoted = true;
			note("wrong-way", String.format("landing %d at %s is %.1f blocks further from the destination than the trip had got", landings, at(at), left - nearest));
		}
		highY = at.y;
		events.append(String.format("landed %d;", landings));
	}

	/** A click that did nothing, came out late, or was refused. */
	public void missed(String how) {
		if (open) {
			problem("missed", how);
		}
	}

	/** The pilot gave the trip back to the walker before the destination. */
	public void handedBack(String why) {
		if (open) {
			note("handed-back", why);
		}
	}

	/** The walker is moving the player this tick, with the item to hand. */
	public void walking(String why) {
		walkingNow = true;
		walkingWhy = why;
	}

	/** A trip that was only a route being shown: nothing is said about it and its file is removed. */
	public void discard() {
		if (!open) {
			return;
		}
		closeFile();
		try {
			if (filePath != null) {
				Files.deleteIfExists(filePath);
			}
		} catch (IOException e) {
			failed(e);
		}
		open = false;
	}

	/**
	 * What the pilot's hand was doing this tick, in its own words: which click it is turning to and when that comes, what
	 * it is waiting for, why the tick of a click passed without one. It goes in the tick's row of the file and nowhere
	 * else: it is there to answer "why did nothing happen for those ten ticks".
	 */
	public void hand(String doing) {
		hand = doing == null ? "" : doing;
	}

	/**
	 * Once a tick, at its end. dueNanos is when the tick fell due (System.nanoTime): a tick of a run the game makes at
	 * once, after standing still, fell due earlier than it runs.
	 */
	public void tick(LocalPlayer player, String walker, String pilot, int progress, long dueNanos) {
		if (!open || player == null) {
			return;
		}
		boolean before = dueNanos - beganNanos < 0L;
		if (before) {
			// A tick for time from before the trip began: the game stood still just before it (a test's warm-up), and makes
			// up the ticks it missed one after another, drawing nothing between them. Nobody saw the player stand there.
			caughtUp++;
		} else if (caughtUp > 0 && ticks == 0) {
			PathWalkerClient.LOGGER.info("[audit] {} ticks at the start ran at once, for time from before the trip began (the game stood still and drew nothing): not counted", caughtUp);
		}
		if (before || "PAUSED".equals(walker)) {
			// The player has taken over, or asked for a pause: nothing they do then is the trip's doing.
			stillTicks = 0;
			lastPos = player.position();
			lastYaw = player.getYRot();
			lastPitch = player.getXRot();
			lastHealth = player.getHealth();
			highY = player.getY();
			walkingNow = false;
			return;
		}
		ticks++;
		Vec3 pos = player.position();
		double moved = pos.distanceTo(lastPos);
		double left = toGoal(pos);
		boolean flying = "FLYING".equals(pilot);

		double off = Double.NaN;
		if (flying && onRoute && way.size() >= 2) {
			off = distanceToWay(pos.add(0.0, 0.9, 0.0), progress, false);
			worstInFlight = Math.max(worstInFlight, off);
			if (off > FLIGHT_NOTE_BLOCKS) {
				offTicks++;
				if (off > offMost) {
					offMost = off;
					offWhere = pos;
				}
			} else {
				closeOff();
			}
		} else {
			closeOff();
		}

		boolean still = moved < 0.03 && player.onGround();
		if (still) {
			if (stillTicks == 0) {
				stillDoing = "walker " + walker + ", pilot " + pilot;
				stillAt = pos;
				stillAtStart = clicks == 0;
				stillTurning = 0;
			}
			stillTicks++;
			stoodTicks++;
			stillTurning += handTurning ? 1 : 0;
		} else {
			closeStand();
		}

		if (player.onGround()) {
			fell(pos.y, "onto the ground");
			highY = pos.y;
		}
		float health = player.getHealth();
		if (health < lastHealth - 0.01F) {
			problem("hurt", String.format("lost %.1f health at %s", lastHealth - health, at(pos)));
		}
		lastHealth = health;
		boolean inLiquid = player.isInWater() || player.isInLava();
		if (inLiquid && !wasInLiquid) {
			problem("in-liquid", (player.isInLava() ? "in lava at " : "in water at ") + at(pos));
		}
		wasInLiquid = inLiquid;

		double turned = Math.hypot(Mth.wrapDegrees(player.getYRot() - lastYaw), player.getXRot() - lastPitch);
		if (turned > VIEW_SNAP_DEGREES && !"IDLE".equals(pilot)) {
			note("view-snap", String.format("the view turned %.1f degrees in one tick", turned));
		}
		lastYaw = player.getYRot();
		lastPitch = player.getXRot();

		if (walkingNow) {
			walkedTicks++;
			if (left > LAST_STEP_BLOCKS) {
				walkedFarTicks++;
				if (farStretch == 0) {
					farFrom = pos;
				}
				farStretch++;
			} else {
				closeWalk(pos);
			}
		} else {
			closeWalk(pos);
		}

		write(String.format("%d,%s,%s,%.3f,%.3f,%.3f,%d,%.3f,%.2f,%.2f,%.1f,%d,%s,%d,%d,%s,%.2f,%s,%s", ticks, walker, pilot, pos.x, pos.y, pos.z, player.onGround() ? 1 : 0,
			player.getDeltaMovement().y, player.getYRot(), player.getXRot(), health, routes, routeKind.replace(' ', '_').replace(',', ';'), progress, way.size(),
			Double.isNaN(off) ? "" : String.format("%.2f", off), left, events.toString().replace(',', ' '), hand.replace(',', ' ')));
		events.setLength(0);
		hand = "";
		walkingNow = false;
		lastPos = pos;
	}

	/** The trip is over: arrived, failed or stopped. */
	public void end(String outcome, String result, LocalPlayer player) {
		if (!open) {
			return;
		}
		Vec3 pos = player != null ? player.position() : lastPos;
		closeOff();
		closeStand();
		closeWalk(pos);
		double left = toGoal(pos);
		if ("arrived".equals(outcome) && left > LAST_STEP_BLOCKS) {
			problem("ended-short", String.format("said to have arrived, %.1f blocks from the destination", left));
		} else if ("failed".equals(outcome)) {
			problem("trip-failed", result);
		}
		if (roomyClicks >= ON_THE_AIM_CLICKS && onTheAim * 2 > roomyClicks) {
			// The clicks are made where the hand's turns land, somewhere in the mark. Most of them dead on the pilot's
			// own aim means something is putting the view there.
			problem("on-the-aim", String.format("%d of %d clicks landed within %.2f degrees of the exact aim, though their marks had room: the view is being put on the aim, not turned to it by the hand",
				onTheAim, roomyClicks, ON_THE_AIM_DEGREES));
		}
		double straight = toGoal(startedAt);
		int fewest = (int) Math.ceil(Math.max(0.0, straight - LAST_STEP_BLOCKS) / Transmission.range());
		PathWalkerClient.LOGGER.info("[audit] RESULT {} problems={} notes={} to={} outcome={} seconds={} teleports={} fewest={} routes={} flown={} straight={} stood={} longestStand={} "
			+ "walked={} walkedFar={} worstLanding={} meanLanding={} worstInFlight={} worstFall={} shortestGap={} endedAt={} file={} clicks={} offAim={} offAimMost={} onTheAim={} mark={} "
			+ "turns={} turnedAgain={} asked={} unfit={} steepStarts={} smallMarks={} bigMarks={} nextBlock={} asPlanned={}",
			problemCount == 0 ? "CLEAN" : "PROBLEMS", problemCount, noteCount, goal.getX() + "/" + goal.getY() + "/" + goal.getZ(), outcome, String.format("%.2f", ticks / 20.0), landings, fewest, routes,
			String.format("%.1f", flown), String.format("%.1f", straight), stoodTicks, longestStand, walkedTicks, walkedFarTicks, String.format("%.2f", worstLanding),
			String.format("%.2f", landingsMeasured == 0 ? 0.0 : landingSum / landingsMeasured), String.format("%.2f", worstInFlight), String.format("%.1f", worstFall),
			shortestGap == Integer.MAX_VALUE ? "-" : Integer.toString(shortestGap), String.format("%.1f", left), filePath == null ? "-" : filePath.getFileName(), clicks,
			String.format("%.2f", clicks == 0 ? 0.0 : offAimSum / clicks), String.format("%.2f", offAimMost), onTheAim, String.format("%.2f", roomyClicks == 0 ? 0.0 : markSum / roomyClicks),
			turns, turnsAgain, turnsAsked, turnsUnfit, steepStarts, smallMarks, bigMarks, nextBlocks, asPlanned);
		if (PathWalkerClient.hand() != null) {
			PathWalkerClient.LOGGER.info("[audit] frames: {}", PathWalkerClient.hand().takeFrames());
		}
		if (!problems.isEmpty()) {
			PathWalkerClient.LOGGER.info("[audit] problems: {}", counted(problems));
		}
		if (!notes.isEmpty()) {
			PathWalkerClient.LOGGER.info("[audit] notes: {}", counted(notes));
		}
		if (problemCount > 0 && player != null && !"stopped".equals(outcome)) {
			player.sendSystemMessage(Component.literal(String.format(com.pathwalker.PathWalkerClient.TAG + "route check: %d problem%s (%s). The log has each one as an [audit] line.", problemCount, problemCount == 1 ? "" : "s",
				counted(problems))));
		}
		write("# " + (problemCount == 0 ? "CLEAN" : "PROBLEMS " + counted(problems)) + " " + outcome + ": " + result);
		closeFile();
		open = false;
	}

	private void closeOff() {
		if (offTicks > 0) {
			String text = String.format("%d ticks off the route in flight, %.1f blocks at most, at %s (%s)", offTicks, offMost, offWhere == null ? "?" : at(offWhere), routeKind);
			if (offMost > FLIGHT_PROBLEM_BLOCKS) {
				problem("off-route", text);
			} else {
				note("off-route", text);
			}
		}
		offTicks = 0;
		offMost = 0.0;
		offWhere = null;
	}

	private void closeStand() {
		if (stillTicks >= (stillAtStart ? STOOD_AT_START_NOTE_TICKS : STOOD_NOTE_TICKS)) {
			// How much of the stand the hand spent turning is said, and counts all the same: a stand is a stand.
			String text = String.format("stood %d ticks (%.1f s) at %s%s, the hand turning for %d of them: %s", stillTicks, stillTicks / 20.0, stillAt == null ? "?" : at(stillAt),
				stillAtStart ? " before the first click" : "", stillTurning, stillDoing);
			if (stillTicks >= (stillAtStart ? STOOD_AT_START_PROBLEM_TICKS : STOOD_PROBLEM_TICKS)) {
				problem("stood", text);
			} else {
				note("stood", text);
			}
		}
		longestStand = Math.max(longestStand, stillTicks);
		stillTicks = 0;
	}

	private void closeWalk(Vec3 pos) {
		if (farStretch > 0) {
			problem("walked", String.format("walked %d ticks (%.1f s) from %s to %s, %.1f blocks from the destination at the end: %s", farStretch, farStretch / 20.0,
				farFrom == null ? "?" : at(farFrom), at(pos), toGoal(pos), walkingWhy));
		}
		farStretch = 0;
	}

	private void fell(double y, String when) {
		double drop = highY - y;
		if (drop > worstFall) {
			worstFall = drop;
		}
		if (drop >= FELL_PROBLEM_BLOCKS) {
			problem("fell", String.format("fell %.1f blocks %s", drop, when));
			highY = y;
		} else if (drop >= FELL_NOTE_BLOCKS) {
			note("fell", String.format("fell %.1f blocks %s", drop, when));
			highY = y;
		}
	}

	/**
	 * How far a place is from the route's line. Looked for near where the pilot says the player is along it (a little
	 * behind, well ahead), so that being near a part of the route flown long ago doesn't count as being on it; over the
	 * whole of it when asked.
	 */
	private double distanceToWay(Vec3 place, int progress, boolean anywhere) {
		int last = way.size() - 1;
		int from = anywhere ? 0 : Mth.clamp(progress - 8, 0, last);
		int to = anywhere ? last : Mth.clamp(progress + 30, 0, last);
		double best = way.get(from).distanceTo(place);
		for (int i = from; i < to; i++) {
			Vec3 a = way.get(i);
			Vec3 along = way.get(i + 1).subtract(a);
			double lengthSquared = along.lengthSqr();
			double t = lengthSquared < 1.0E-9 ? 0.0 : Mth.clamp(place.subtract(a).dot(along) / lengthSquared, 0.0, 1.0);
			best = Math.min(best, a.add(along.scale(t)).distanceTo(place));
		}
		return best;
	}

	private double toGoal(Vec3 pos) {
		return Math.sqrt(pos.distanceToSqr(goal.getX() + 0.5, goal.getY(), goal.getZ() + 0.5));
	}

	private void problem(String kind, String text) {
		record(true, kind, text);
	}

	private void note(String kind, String text) {
		record(false, kind, text);
	}

	private void record(boolean problem, String kind, String text) {
		(problem ? problems : notes).merge(kind, 1, Integer::sum);
		if (problem) {
			problemCount++;
		} else {
			noteCount++;
		}
		events.append(problem ? "PROBLEM " : "note ").append(kind).append(';');
		PathWalkerClient.LOGGER.info("[audit] {} {} tick {}: {}", problem ? "PROBLEM" : "note", kind, ticks, text);
	}

	private static String counted(Map<String, Integer> counts) {
		StringBuilder text = new StringBuilder();
		for (Map.Entry<String, Integer> entry : counts.entrySet()) {
			if (text.length() > 0) {
				text.append(", ");
			}
			text.append(entry.getKey()).append(" x").append(entry.getValue());
		}
		return text.toString();
	}

	private static String at(Vec3 place) {
		return String.format("%.1f, %.1f, %.1f", place.x, place.y, place.z);
	}

	private void openFile() {
		file = null;
		filePath = null;
		try {
			Path folder = FabricLoader.getInstance().getGameDir().resolve("aotv-audit");
			Files.createDirectories(folder);
			prune(folder);
			filePath = folder.resolve(String.format("%s_to_%d_%d_%d.csv", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss-SSS")), goal.getX(), goal.getY(), goal.getZ()));
			file = Files.newBufferedWriter(filePath, StandardCharsets.UTF_8);
			file.write("tick,walker,pilot,x,y,z,ground,vy,yaw,pitch,health,route,kind,progress,points,off,toGoal,events,hand");
			file.newLine();
		} catch (IOException | RuntimeException e) {
			failed(e);
		}
	}

	private void write(String line) {
		if (file == null) {
			return;
		}
		try {
			file.write(line);
			file.newLine();
		} catch (IOException e) {
			failed(e);
		}
	}

	private void closeFile() {
		if (file != null) {
			try {
				file.close();
			} catch (IOException e) {
				failed(e);
			}
		}
		file = null;
	}

	private void failed(Exception e) {
		file = null;
		filePath = null;
		if (!fileFailed) {
			fileFailed = true;
			PathWalkerClient.LOGGER.warn("[audit] the tick file can't be written, so trips go on without one: {}", e.toString());
		}
	}

	/** The folder is kept to its newest files: names begin with the time, so the oldest sort first. */
	private static void prune(Path folder) throws IOException {
		List<Path> files;
		try (Stream<Path> all = Files.list(folder)) {
			files = new ArrayList<>(all.filter(path -> path.getFileName().toString().endsWith(".csv")).sorted().toList());
		}
		for (int i = 0; i < files.size() - KEEP_FILES; i++) {
			Files.deleteIfExists(files.get(i));
		}
	}
}
