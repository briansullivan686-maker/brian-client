package com.pathwalker.aotv;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.hand.model.Settings;
import com.pathwalker.movement.Transmission;
import com.pathwalker.view.Hand;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * Travelling by Aspect of the Void: its own search of the open air, its own pilot, its own command
 * (/pathwalker aotv x y z). It walks nothing itself. On its own command, where no teleport can be made it stops and says
 * so. On a trip of the walker's (navigation/NavigationController) it is the one that makes the trip: it teleports the
 * whole way, through the air where the air leads there and from block to block of the walker's route where it doesn't
 * (flat ground and downhill included), and hands back only for the last step onto the destination's own block, or from
 * a place no click can be made from.
 *
 * The route is a line through open space from AirPathfinder: up from where the player stands, across above whatever is
 * in the way, down to the destination. The pilot flies it one click at a time. Before each click it looks, from where
 * the player really is, for the look direction whose teleport comes out furthest along the route: first the point on
 * the route exactly one teleport away, then the route's own points nearer than that. Where a click will come out is
 * worked out with the same rule the item uses, so nothing is clicked that hasn't been checked. When the destination's
 * own floor is within reach and in sight the click goes to that, which is what sets the player down on it.
 *
 * The view is turned to each click by the hand (view/Hand): a turn made by the model trained on the player's own mouse
 * movement, a new one every time. The pilot only says where the mark is and how big it is; how long the turn takes, how
 * it gets there and where within the mark it lands are the model's. The click is made on the first tick after the turn
 * has reached its click, with the view where the turn left it: nothing is put on the aim, nothing is hurried, and a
 * turn under way is never changed. When the mark is somewhere else by then, a new turn is made from where the view is.
 * The player falls while the hand turns, so the mark is worked out for where they will be when the click comes.
 *
 * A route can also just be shown (preview), without flying it: the same search, and then the line and its teleport points
 * stay drawn until they are cleared. If no click works
 * from where they are, the route is found again from there, a limited number of times.
 */
public final class AotvTravel {
	private enum Phase { IDLE, FINDING, FLYING, SETTLING, PREVIEW }

	/** One click worked out in advance: where to look, where the player will appear, how far along the route that is, and whether it ends the trip. */
	private record Aim(float yaw, float pitch, Vec3 arrives, int index, boolean last, boolean down, boolean over, boolean round) {
		Aim(float yaw, float pitch, Vec3 arrives, int index, boolean last) {
			this(yaw, pitch, arrives, index, last, false, false, false);
		}

		Aim(float yaw, float pitch, Vec3 arrives, int index, boolean last, boolean down) {
			this(yaw, pitch, arrives, index, last, down, false, false);
		}

		Aim(float yaw, float pitch, Vec3 arrives, int index, boolean last, boolean down, boolean over) {
			this(yaw, pitch, arrives, index, last, down, over, false);
		}
	}

	/**
	 * How much of a tick the search for a way may take: the player stands still while it runs, so it gets most of what a
	 * tick has to spare. The count is only a ceiling; the time is what ends a step. (At 2,500 a tick, a long search kept
	 * the player standing for two and a half seconds before the first teleport.)
	 */
	private static final int FINDING_BUDGET = 40_000;
	private static final long FINDING_NANOS = 16_000_000L;
	private int standWaited;
	/** For the log: how long the search under way has taken, over how many ticks, and its slowest tick. */
	private long findNanos;
	private long findSlowestNanos;
	private int findTicks;
	/** How many route points ahead of the player a click may be aimed at or come out at. */
	private static final int POINTS_AHEAD = 9;
	/** How far from the route's line a click may come out: about the half-width of the open space the route runs through. */
	private static final double MAX_OFF_ROUTE_BLOCKS = 1.7;
	private static final double ARRIVED_BLOCKS = 2.0;
	/**
	 * How long a click is waited on before it is written off. A teleport is the world's doing and arrives when the world
	 * gets to it: at once as a rule, but half a second late when the world is busy (it stalls near the Dwarven Mines'
	 * spawn on every run, loading what a fast trip is flying into). Clicking again before it lands makes two teleports,
	 * the second from a place nobody worked it out for, so the wait is a long one, the way a player waits out a lag spike.
	 */
	private static final int ARRIVAL_WAIT_TICKS = 12;
	/** Where the player was on the last tick of flying, to notice a teleport by the jump it makes. */
	private Vec3 lastPlace;
	private int lastPlaceTick;
	private int lateLandings;
	/** Ticks without any workable click before the route is found again from where the player is. */
	private static final int NO_AIM_TICKS = 6;
	private static final int MAX_SEARCHES = 80;
	/** A search made once one this trip has already run to its limit: the long look has been had, so later ones are short. */
	private static final int SHORT_SEARCH = 16_000;
	/**
	 * Taking off. The way through the air may begin a click away from the player, in any cube of open air a teleport from
	 * where they stand comes out in: the cube the search then starts from, and the click that gets into it. Such a start
	 * is priced at this many times its distance and a cube more, so the way begins at the player whenever the air there
	 * leads on, and a click away only when it doesn't or goes far round.
	 */
	private static final double TAKE_OFF_COST = 2.0;
	private static final long NO_CUBE = Long.MIN_VALUE;
	/** Where the destination's own floor can be clicked onto from, as middles of cubes of open air: worked out once for a destination. */
	private BlockPos landingFor;
	private int landingUsed;
	private List<Vec3> landingCubes = List.of();
	/**
	 * Where the last long search that ran into the edge of the loaded world was made. That says nothing about the air, so
	 * it doesn't make the trip's later searches short for good: only until the player is this far on.
	 */
	private Vec3 farSearchFrom;
	private boolean searchLong;
	private static final double FAR_SEARCH_AGAIN_BLOCKS = 48.0;
	private long takeOffCube = NO_CUBE;
	/** Teleports made when the way was found: the take-off is the next one, and no other. */
	private int takeOffTeleports;
	/** The take-off click as last worked out, and the eye it was worked out from: worked out again only when the eye has moved. */
	private Aim takeOff;
	private Vec3 takeOffEye;
	private int takeOffPlaces;
	/** A way is only looked for again from somewhere else: this far, at least, from where the last one was looked for. */
	private static final double SAME_PLACE_BLOCKS = 6.0;
	/** Hopping along the walking route: how many of its blocks ahead a click may go, and the fewest worth a click. */
	private static final int GROUND_POINTS_AHEAD = 26;
	private static final int MIN_GROUND_GAIN = 3;
	/** After this far along the ground, the air is looked at again: there may be open space to fly through by now. */
	private static final double GROUND_SEARCH_AGAIN_BLOCKS = 10.0;
	/** Flying to a place on the walking route is worth it when it saves at least this many blocks of walking. */
	private static final int MIN_HAND_OVER_BLOCKS = 40;
	/** How long the air search waits for the walker's route when it couldn't reach the destination itself. */
	private static final int WALK_WAIT_TICKS = 60;
	/**
	 * A search for a destination in world that isn't loaded ends when it has got to the edge of what is loaded and then
	 * looked at this many cubes without getting nearer: about a tick's looking.
	 */
	private static final int STALLED_CUBES = 6_000;
	/** The air's own way is worth flying without the route on foot when it gets this much nearer the destination. */
	private static final double OWN_WAY_GAIN_BLOCKS = 48.0;
	/** Standing with nothing to go on until the walker's route arrives. */
	private boolean waitingForWalk;
	/** The way in force was flown without waiting for the walker's route: for the log. */
	private boolean flownAlone;
	/** In the air with nothing to click and nothing happening: after this the trip is handed back wherever the player is. */
	private static final int HANGING_TICKS = 100;
	private static final int SETTLE_TICKS = 60;
	/** Counted as arrived: this close to the destination, on the ground. */
	private static final double DESTINATION_BLOCKS = 3.0;
	/** How far from the destination the last click may set the player down when the destination's own floor can't be reached. */
	private static final int LANDING_REACH = 2;
	/** Route points are this far apart, so progress along it is counted in small steps. */
	private static final double POINT_SPACING_BLOCKS = 2.0;
	/** How many times in one trip the pilot may go straight up to get a view of the route. */
	private static final int MAX_UP_HOPS = 6;

	private final Minecraft minecraft;
	/** Turns the view: the only thing that does. */
	private final Hand hand;
	private Phase phase = Phase.IDLE;
	private BlockPos goal;
	private AirPathfinder finder;
	private List<Vec3> way = List.of();
	private int progress;
	private boolean waiting;
	private int waited;
	private Aim pending;
	private int noAimTicks;
	private int settleTicks;
	private int searches;
	private int teleports;
	private int misses;
	private int ticks;
	private String status = "Idle";
	private String result;
	private boolean succeeded;
	/** The hotbar slot in hand before the pilot took the AOTV for this flight, or -1. */
	private int heldBefore = -1;
	private boolean previewOnly;
	private boolean quiet;
	/**
	 * The walker's route, as the blocks stood in along it, when the walker is driving and has one. Through open space the
	 * trip is flown; where there is none (a tunnel, a cave, indoors) it hops along this route instead, each click put down
	 * exactly on one of its blocks, and where no click can do that the walker walks.
	 */
	private List<BlockPos> walk;
	private boolean walkPending;
	private int walkWaited;
	/** Whether a search this trip ran to its limit. */
	private boolean limitHit;
	/** This leg hops along the walking route (groundNodes, one for each point of the way) instead of flying. */
	private boolean ground;
	private List<BlockPos> groundNodes = List.of();
	/** Where this leg sets the player down: the destination, or the place on the walking route it flies to. Null: wherever the way ends. */
	private BlockPos target;
	private Vec3 searchedFrom;
	private boolean endedOnWalk;
	/** Where the teleports are expected to come out along the route, and the route point each is at: what is drawn. */
	private List<Vec3> stops = List.of();
	private int[] stopIndex = new int[0];
	/**
	 * A mark for the hand: the middle of the views that make one teleport, and how far from the middle a click still
	 * makes that same teleport (markOf). The pilot's own aim is one view; a hand needs something with a size to land in.
	 */
	private record Mark(float yaw, float pitch, double radius) {
	}

	/** The click as it stands for one moment ahead: the eye then, the click the pilot would make from it, and its mark. */
	private record Sight(int after, Vec3 eye, Aim aim, Mark mark) {
	}

	/** The turn the hand is making, the click it was made for, the eye that click was worked out from, and the tick the click comes on. */
	private Hand.Turn turn;
	private Aim turnAim;
	/** The click the mark of the turn under way was worked out for: the one on its own tick as a rule (turnAim), and when the turn was taken for the tick it really lands on, the one it was first asked for. */
	private Aim turnMadeFor;
	private Mark turnMark;
	private Vec3 turnEye;
	private int clickAt;
	/** The pilot's tick from which the item can be clicked again, whatever the hand is doing. */
	private int itemReadyAt;
	/** The next mark is one that has only just appeared (a way just found, a click that went wrong): the hand reacts to it. Otherwise it is the next along a way already in sight. */
	private boolean surprised;
	/** New turns made for the click in hand because the mark was somewhere else by the time the last one landed. */
	private int turnedAgain;
	/** A mark that moves more than this while the hand is on its way is a different mark: the turn is left for a new one. Less is the same mark, and whether the turn still hits it is seen when it lands. */
	private static final float RETARGET_DEGREES = 4.0F;
	/** After this many new turns for one click, a click that comes out in the next block is taken where the exact block doesn't matter. */
	private static final int TURNS_BEFORE_NEXT_BLOCK = 2;
	/**
	 * How many times running a turn is left for a new one before it has landed, because where it will land is already
	 * known not to make the click. After that a turn is let land, and what it makes of the click is seen then.
	 */
	private static final int TURNS_LEFT_EARLY = 2;
	private int leftEarly;
	/** How long the click waits for a turn that should have landed by now (frames that ran behind the ticks) before the turn is given up. */
	private static final int LATE_HAND_TICKS = 10;
	/** How many turns the model is asked for at most, looking for one whose click comes on the tick its mark was worked out for, and for how long (the asking alone: working out the click for another tick is not counted, and is done for three ticks at most). */
	private static final int TURN_DRAWS = 12;
	private static final long TURN_DRAW_NANOS = 8_000_000L;
	/** Turns asked for to the mark of one tick before the mark is worked out for the tick most of them came on instead. */
	private static final int TURNS_BEFORE_ANOTHER_TICK = 4;
	/** The ticks ahead the click is worked out for while a turn is being asked for: each is a search of its own. */
	private static final int SIGHTS_LOOKED_AT = 3;
	private static final int TURN_TICKS_COUNTED = 80;
	/** Beginning a turn that takes longer than this is said in the log: it is work done within one game tick. */
	private static final double SLOW_TURN_MS = 4.0;
	/** Where the time of beginning a turn went, for the log. */
	private long aimNanos;
	private long markNanos;
	private int marks;
	/** Marks: how fine the views round an aim are looked at, how far out, and how far the middle may be moved off the pilot's own aim. */
	private static final double MARK_STEP = 0.5;
	private static final double MARK_FINE_STEP = 0.125;
	private static final int MARK_CELLS = 6;
	private static final int MARK_CELLS_WIDE = 11;
	private static final double MARK_SHIFT = 2.5;
	/** The widest a mark is ever said to be: the hand's clicks land this far off the aim at most. */
	private static final double MOST_RADIUS = 5.0;
	/** The model was trained on marks 0.75 to 3 degrees across (half-width) and on few turns begun steeply up or down: counted, to be told. */
	private static final double KNOWN_SMALLEST = 0.75;
	private static final double KNOWN_BIGGEST = 3.0;
	private static final double STEEP_START_DEGREES = 50.0;
	private int upHops;
	/** For the log: where the last click was made from, and how many clicks of each kind this trip has made. */
	private Vec3 clickedFrom;
	/** The eye the last click was made from: where the item works out its teleport from, with the click's view (pending). */
	private Vec3 clickedEye;
	private boolean clickedNow;
	/** Development aid: PATHWALKER_AOTV_VIEW=1 logs where the view points at the end of every tick of a trip, for tools/aotv-log.ps1 -View to measure how it moves. */
	private static final boolean VIEW_LOG = "1".equals(System.getenv("PATHWALKER_AOTV_VIEW"));
	private static final String[] KINDS = {"air", "ground", "landing", "up", "down", "over"};
	private final int[] kinds = new int[KINDS.length];

	private int kindOf(Aim aim) {
		return aim.last() ? 2 : aim.over() ? 5 : aim.round() ? 3 : aim.down() ? (aim.pitch() < 0.0F ? 3 : 4) : ground ? 1 : 0;
	}

	private static String at(Vec3 place) {
		return String.format("%.1f, %.1f, %.1f", place.x, place.y, place.z);
	}

	private String legName() {
		return ground ? "along the walking route" : target == null ? "air, as far as it goes" : target.equals(goal) ? "air to the destination" : "air to the walking route";
	}
	/** Times the pilot has gone straight up on the way it has now. Once is a look; again from the same ground is bobbing up and down. */
	private int upHopsThisWay;
	/** Clicks straight up made in the air with nothing else to click, on the way in force. */
	private int airUpsThisWay;
	private static final int MAX_AIR_UPS = 3;
	/** A click straight down is only made with ground this near under where it comes out. */
	private static final int DOWN_GROUND_BLOCKS = 48;

	/** Watches every trip against its route: see RouteAudit. */
	private final RouteAudit audit = new RouteAudit();
	/** Whether this pilot opened the audit itself (its own command), as against the walker for a trip of its own. */
	private boolean ownAudit;
	private String walkerDoing = "-";

	public RouteAudit audit() {
		return audit;
	}

	/** What the walker is doing this tick, for the audit's record. */
	public void walkerIs(String doing) {
		walkerDoing = doing;
	}

	public AotvTravel(Minecraft minecraft, Hand hand) {
		this.minecraft = minecraft;
		this.hand = hand;
	}

	/** Sets off for a place on behalf of the walker, which reports the trip itself: nothing is said in chat. */
	public String startQuietly(BlockPos destination, List<BlockPos> walkingRoute, boolean routeToFollow) {
		String problem = start(destination);
		quiet = problem == null;
		walk = walkingRoute;
		walkPending = walkingRoute == null && routeToFollow;
		return problem;
	}

	/** The walker's route, once it has one; null when none is coming. */
	public void walkingRoute(List<BlockPos> route) {
		walk = route;
		walkPending = false;
	}

	/** A new trip of the walker's: what was learned about the air on the last one no longer holds. */
	public void beginTrip() {
		limitHit = false;
		farSearchFrom = null;
	}

	/** Still looking for its way, with the player left alone. */
	public boolean isFinding() {
		return phase == Phase.FINDING && !previewOnly;
	}

	/**
	 * Standing with nothing to go on until the walker's route arrives: the search of the air has ended, and found nothing
	 * worth flying from here. The walker cuts its own search short for this, since only the first of its route is wanted.
	 */
	public boolean isWaitingForRoute() {
		return phase == Phase.FINDING && waitingForWalk;
	}

	private boolean isGoalLoaded(Level level) {
		return level.getChunkSource().hasChunk(goal.getX() >> 4, goal.getZ() >> 4);
	}

	/**
	 * Whether the way the search of the air ended with, short of the destination, gets a good deal nearer it. That is what
	 * open air looks like when the destination is in world that isn't loaded: the way runs to the edge of what is loaded
	 * and stops there. Such a way is flown as it is, without the route on foot, and the rest is looked for in flight
	 * (lookAhead). Waiting for the walker's route first kept the player standing for a guide the look ahead then replaced.
	 */
	private boolean leadsOn(LocalPlayer player) {
		Vec3 end = finder == null ? null : finder.endPoint();
		if (end == null || finder.status() != AirPathfinder.Status.PARTIAL) {
			return false;
		}
		return distanceToGoal(player) - Math.sqrt(end.distanceToSqr(goal.getX() + 0.5, goal.getY() + 0.9, goal.getZ() + 0.5)) >= OWN_WAY_GAIN_BLOCKS;
	}

	/** Whether the last trip left the player standing on the walking route it was given. */
	public boolean endedOnWalkingRoute() {
		return endedOnWalk;
	}

	/** Whether an Aspect of the Void is in this player's hotbar. */
	public static boolean hasItem(LocalPlayer player) {
		return hotbarSlot(player) >= 0;
	}

	/** The reach last told in chat, so it is said once and again only when it changes. */
	private double toldReach = -1.0;

	/**
	 * Every click of a trip is planned for the reach of the item that makes it: the one in the hotbar, or the reach set in
	 * the config. It is taken when a trip begins, and said in chat the first time and whenever it changes.
	 */
	private void takeReach(LocalPlayer player, boolean say) {
		double set = PathWalkerClient.navigation().config().aotvRangeBlocks;
		net.minecraft.world.item.ItemStack item = heldItem(player);
		Double measured = set > 0.0 ? null : MEASURED_REACH.get(Transmission.identity(item));
		Transmission.Reach reach = set > 0.0 ? new Transmission.Reach(Mth.clamp(set, 1.0, 64.0), "set in the config")
			: measured != null ? new Transmission.Reach(measured, "measured in flight on an earlier trip") : Transmission.reachOf(item);
		Transmission.planFor(reach.blocks());
		java.util.Arrays.fill(reachVotes, 0);
		PathWalkerClient.LOGGER.info("[aotv] each click reaches {} blocks: {}", String.format("%.0f", reach.blocks()), reach.from());
		if (say && reach.blocks() != toldReach) {
			toldReach = reach.blocks();
			player.sendSystemMessage(net.minecraft.network.chat.Component.literal(String.format(com.pathwalker.PathWalkerClient.TAG + "AOTV: %.0f blocks a click (%s)", reach.blocks(), reach.from())));
		}
	}

	private static net.minecraft.world.item.ItemStack heldItem(LocalPlayer player) {
		int slot = hotbarSlot(player);
		return slot < 0 ? net.minecraft.world.item.ItemStack.EMPTY : player.getInventory().getItem(slot);
	}

	/**
	 * Reaches measured in flight, by the item they were measured with (Transmission.identity). For the rest of the game
	 * they are taken over what that item's data says.
	 */
	private static final Map<String, Double> MEASURED_REACH = new HashMap<>();
	/** How many clicks have to agree on another reach before the pilot changes to it. */
	private static final int REACH_VOTES = 2;
	/** Clicks since the reach was last taken that came out where another reach puts them: one count for each of 8 to 12 blocks. */
	private final int[] reachVotes = new int[Transmission.MOST_TUNERS + 1];

	/**
	 * After a click came out somewhere other than worked out: whether the item's own reach explains it. The click is worked
	 * out again from the eye and the view it was made with, for each reach the SkyBlock item can have (8 to 12 blocks).
	 * When exactly one of them puts the player where they are, and the reach being planned for doesn't, that click is a
	 * count for it; when two clicks agree, every click from then on is planned for that reach, and it is remembered for
	 * this item. One click alone is not taken: a click can come out elsewhere for other reasons (the world moving the
	 * player, a late teleport), and one of those could happen to fall where another reach would have put it.
	 */
	private void measureReach(LocalPlayer player) {
		if (clickedEye == null || pending == null || PathWalkerClient.navigation().config().aotvRangeBlocks > 0.0) {
			return;
		}
		Level level = player.level();
		Vec3 now = player.position();
		double planned = Transmission.range();
		Vec3 asPlanned = Transmission.destination(level, clickedEye, pending.yaw(), pending.pitch(), planned);
		if (asPlanned != null && cameOutAt(asPlanned, now)) {
			// The reach planned for puts it here after all: what moved was the eye or the view, not the reach.
			return;
		}
		int fits = -1;
		int fitting = 0;
		for (int tuners = 0; tuners <= Transmission.MOST_TUNERS; tuners++) {
			Vec3 out = Transmission.destination(level, clickedEye, pending.yaw(), pending.pitch(), Transmission.BASE_RANGE + tuners);
			if (out != null && cameOutAt(out, now)) {
				fits = tuners;
				fitting++;
			}
		}
		if (fitting != 1) {
			PathWalkerClient.LOGGER.info("[aotv] the reach can't be told from that click: {} of the reaches 8 to 12 blocks put it where it is", fitting);
			return;
		}
		double blocks = Transmission.BASE_RANGE + fits;
		reachVotes[fits]++;
		PathWalkerClient.LOGGER.info("[aotv] that click came out where a reach of {} blocks puts it, not {}: {} of {} clicks to change to it", String.format("%.0f", blocks),
			String.format("%.0f", planned), reachVotes[fits], REACH_VOTES);
		if (reachVotes[fits] < REACH_VOTES) {
			return;
		}
		Transmission.planFor(blocks);
		java.util.Arrays.fill(reachVotes, 0);
		MEASURED_REACH.put(Transmission.identity(heldItem(player)), blocks);
		toldReach = blocks;
		PathWalkerClient.LOGGER.info("[aotv] each click reaches {} blocks: measured in flight (it was planned for {})", String.format("%.0f", blocks), String.format("%.0f", planned));
		player.sendSystemMessage(net.minecraft.network.chat.Component.literal(String.format(com.pathwalker.PathWalkerClient.TAG + "AOTV: measured %.0f blocks a click in flight (it was planned for %.0f)", blocks, planned)));
	}

	/** Whether a teleport worked out to come out here is where the player is now: the same block, or under it after a short fall. */
	private static boolean cameOutAt(Vec3 out, Vec3 now) {
		return Math.abs(now.x - out.x) <= 0.35 && Math.abs(now.z - out.z) <= 0.35 && now.y <= out.y + 0.1 && now.y >= out.y - 2.5;
	}

	/** Sets off for a place. Returns a reason when it can't. */
	public String start(BlockPos destination) {
		LocalPlayer player = minecraft.player;
		if (player == null || minecraft.level == null) {
			return "Not in a world";
		}
		if (!PathWalkerClient.pathfindingOn()) {
			return PathWalkerClient.PATHFINDING_OFF;
		}
		if (hotbarSlot(player) < 0) {
			return "No Aspect of the Void in the hotbar (/pathwalker aotv gives one in a singleplayer world)";
		}
		// The view is turned by the hand model and by nothing else. Without one there is no teleporting: say so, once.
		hand.refresh();
		if (!hand.isReady()) {
			hand.sayProblem();
			return hand.problem();
		}
		PathWalkerClient.LOGGER.info("[aotv] the hand for this trip: smoothness {}, speed {}{}", String.format("%.2f", hand.smoothness()), String.format("%.2f", handSpeed()),
			SPEED_FOR_RUN > 0.0 ? " (the speed set for this run only)" : "");
		takeReach(player, true);
		goal = destination;
		previewOnly = false;
		quiet = false;
		walk = null;
		walkPending = false;
		endedOnWalk = false;
		leaveTurn();
		itemReadyAt = 0;
		// Where to was known before the first turn (the player or the walker chose it): no reaction pause before it, as
		// there is after a click that came out somewhere unexpected. That pause was a third of the wait before a hop.
		surprised = false;
		turnedAgain = 0;
		leftEarly = 0;
		roundMark = false;
		upHops = 0;
		lateLandings = 0;
		lastPlace = null;
		java.util.Arrays.fill(kinds, 0);
		searches = 0;
		teleports = 0;
		misses = 0;
		ticks = 0;
		result = null;
		succeeded = false;
		if (!audit.isOpen()) {
			// On its own command the pilot's trip is the whole trip. On a trip of the walker's, the walker has opened the audit.
			audit.begin(player, destination, "teleport trip");
			ownAudit = true;
		}
		beginFinding(player);
		return null;
	}

	public void stop(String why) {
		if (phase == Phase.PREVIEW || phase == Phase.FINDING && previewOnly) {
			clearPreview();
		} else if (phase != Phase.IDLE) {
			finish(false, why);
		}
	}

	/** Finds the route to a place from where the player stands and leaves it drawn, without flying it. Returns a reason when it can't. */
	public String preview(BlockPos destination) {
		LocalPlayer player = minecraft.player;
		if (player == null || minecraft.level == null) {
			return "Not in a world";
		}
		if (!PathWalkerClient.pathfindingOn()) {
			return PathWalkerClient.PATHFINDING_OFF;
		}
		if (phase != Phase.IDLE && phase != Phase.PREVIEW) {
			return "Already travelling";
		}
		takeReach(player, false);
		goal = destination;
		previewOnly = true;
		walk = null;
		walkPending = false;
		searches = 0;
		result = null;
		beginFinding(player);
		return null;
	}

	public void clearPreview() {
		if (phase == Phase.PREVIEW || phase == Phase.FINDING && previewOnly) {
			phase = Phase.IDLE;
			finder = null;
			way = List.of();
			stops = List.of();
			status = "Idle";
		}
	}

	/** Travelling, as against showing a route or doing nothing. */
	public boolean isTravelling() {
		return phase == Phase.FINDING && !previewOnly || phase == Phase.FLYING || phase == Phase.SETTLING;
	}

	public boolean isActive() {
		return phase != Phase.IDLE;
	}

	public String status() {
		return status;
	}

	/** How the last trip ended, or null while one is under way or before any. */
	public String result() {
		return result;
	}

	public boolean succeeded() {
		return succeeded;
	}

	/** Where the trip under way (or the last one) goes. */
	public BlockPos goal() {
		return goal;
	}

	public int teleports() {
		return teleports;
	}

	public int ticks() {
		return ticks;
	}

	public String summary() {
		return String.format("%d teleports, %d missed, %d routes found, %.2f s", teleports, misses, searches, ticks / 20.0);
	}

	/** The route still ahead, for drawing: its corners from where the player has got to, ending at the destination. */
	public List<Vec3> pointsAhead() {
		if (phase != Phase.FLYING && phase != Phase.SETTLING && phase != Phase.PREVIEW || stops.isEmpty()) {
			return List.of();
		}
		// The points are worked out once when the route is found; all that changes as the trip goes on is how many of them
		// are still ahead. (Working the corners out afresh from the player's place every frame made the first box slide along
		// the line and the rest flicker as the player moved.)
		List<Vec3> points = new ArrayList<>();
		for (int i = 0; i < stops.size(); i++) {
			if (phase == Phase.PREVIEW || stopIndex[i] > progress + 1) {
				points.add(stops.get(i));
			}
		}
		if (points.isEmpty()) {
			points.add(stops.get(stops.size() - 1));
		}
		return points;
	}

	/**
	 * Where the teleports are expected to come out: along the route from its start, each one teleport's range from the
	 * last, and the destination itself at the end. The real ones land a little differently (the player falls between
	 * clicks, and each is aimed from wherever they are), but this is the line they follow.
	 */
	private void layOutStops() {
		List<Vec3> points = new ArrayList<>();
		List<Integer> indices = new ArrayList<>();
		Vec3 from = way.get(0);
		for (int i = 1; i < way.size(); i++) {
			Vec3 a = way.get(i - 1);
			Vec3 b = way.get(i);
			if (a.distanceTo(from) <= Transmission.range() && b.distanceTo(from) > Transmission.range()) {
				from = a.lerp(b, crossing(from, a, b));
				points.add(below(from));
				indices.add(i);
			}
		}
		BlockPos down = target != null ? target : goal;
		points.add(new Vec3(down.getX() + 0.5, down.getY(), down.getZ() + 0.5));
		indices.add(way.size());
		stops = points;
		stopIndex = new int[indices.size()];
		for (int i = 0; i < stopIndex.length; i++) {
			stopIndex[i] = indices.get(i);
		}
	}

	/** Boxes are drawn standing on the point they are given, so a point in the air is handed over a little low to sit centred on it. */
	private static Vec3 below(Vec3 point) {
		return point.subtract(0.0, 0.25, 0.0);
	}

	/** Call at the start of each client tick. */
	public void tick() {
		if (phase == Phase.IDLE) {
			return;
		}
		LocalPlayer player = minecraft.player;
		if (player == null || minecraft.level == null || minecraft.gameMode == null) {
			finish(false, "Left the world");
			return;
		}
		if (player.isDeadOrDying()) {
			finish(false, "The player died");
			return;
		}
		clickedNow = false;
		if (phase == Phase.PREVIEW) {
			return;
		}
		if (minecraft.isPaused()) {
			// The game is standing still (the pause menu, or a world still loading): nothing in it moves, the hand holds its
			// turn (Hand.onFrame), and the trip does not count the time. Counted, it was half a second of standing at the
			// start of every test trip that nobody stood for, and a click waited on while the world was stopped was written off as missed.
			return;
		}
		if (!previewOnly && hotbarSlot(player) < 0) {
			finish(false, "The Aspect of the Void is no longer in the hotbar");
			return;
		}
		ticks++;
		switch (phase) {
			case FINDING -> tickFinding(player);
			case FLYING -> tickFlying(player);
			case SETTLING -> tickSettling(player);
			default -> {
			}
		}
	}

	/** The search under way was begun in flight on purpose (the way ran out ahead): it isn't waited on for the player to stand. */
	private boolean searchInFlight;
	/** The search under way was begun with the destination in world that isn't loaded. */
	private boolean searchBeforeLoaded;
	/**
	 * The way in force stops short of the destination where the loaded world did, not where the open air does. Only such a
	 * way is found on from in the air when it runs out: one that stops short with the destination loaded has no way on
	 * through the air from there, and the look from standing at its end has the clicks a standing player has as well.
	 */
	private boolean wayEndsAtEdge;

	private void beginFinding(LocalPlayer player) {
		searches++;
		searchInFlight = false;
		ahead = null;
		aheadTriedAt = null;
		approachEye = null;
		approachLogged = -1;
		searchedFrom = player.position();
		walkWaited = 0;
		findNanos = 0L;
		findSlowestNanos = 0L;
		findTicks = 0;
		standWaited = 0;
		searchLong = !limitHit && (farSearchFrom == null || player.position().distanceToSqr(farSearchFrom) >= FAR_SEARCH_AGAIN_BLOCKS * FAR_SEARCH_AGAIN_BLOCKS);
		finder = new AirPathfinder(player.level(), BlockPos.containing(player.getX(), player.getY() + 1.0E-6, player.getZ()), goal,
			searchLong ? AirPathfinder.MAX_EXPANSIONS : SHORT_SEARCH);
		searchBeforeLoaded = !isGoalLoaded(player.level());
		if (searchBeforeLoaded) {
			// It can't end at a destination the world hasn't loaded, so it ends when it has got as near as the loaded world goes.
			finder.endWhenStalled(STALLED_CUBES);
		}
		waitingForWalk = false;
		flownAlone = false;
		landingUsed = 0;
		if (finder.goalIsShutIn()) {
			// No way through the air leads to the destination's own cube: the way may end wherever its floor can be clicked onto from.
			for (Vec3 place : landingPlaces(player.level())) {
				if (finder.alsoTo(place)) {
					landingUsed++;
				}
			}
		}
		takeOffCube = NO_CUBE;
		takeOff = null;
		takeOffEye = null;
		takeOffPlaces = 0;
		if (player.onGround()) {
			// Standing: the search may also begin wherever a click from here comes out in open air.
			aimMoving = false;
			Vec3 feet = player.position();
			for (Aim click : clicksFrom(player.level(), player.getEyePosition(), NO_CUBE)) {
				if (finder.alsoFrom(click.arrives().add(0.0, 0.9, 0.0), TAKE_OFF_COST * click.arrives().distanceTo(feet) / AirSpace.CELL + 1.0)) {
					takeOffPlaces++;
				}
			}
		}
		phase = Phase.FINDING;
		status = "Finding a way through the air";
		waiting = false;
		leaveTurn();
		// The first mark of a new way has only just appeared: a surprise after a click that went wrong, not at a trip's start,
		// where where to was known before the turn (2026-12-13, the pause was a third of the wait before a hop).
		surprised = teleports + misses > 0;
		noAimTicks = 0;
	}

	private void tickFinding(LocalPlayer player) {
		long began = System.nanoTime();
		boolean searching = finder.status() == AirPathfinder.Status.RUNNING;
		AirPathfinder.Status found = searching ? finder.step(FINDING_BUDGET, FINDING_NANOS) : finder.status();
		if (searching) {
			long took = System.nanoTime() - began;
			findNanos += took;
			findSlowestNanos = Math.max(findSlowestNanos, took);
			findTicks++;
		}
		if (found == AirPathfinder.Status.RUNNING) {
			return;
		}
		if (quiet && !searchInFlight && !player.onGround() && !player.isInWater() && ++standWaited <= 12) {
			// What can be clicked from here is judged standing. On the tick after a landing, or in the middle of a step, the
			// player counts as in the air, and judged then there was "nothing to teleport to" on a stair with three clicks up it.
			return;
		}
		if (found != AirPathfinder.Status.FOUND && walkPending && walk == null && !previewOnly) {
			if (!isGoalLoaded(player.level()) && leadsOn(player)) {
				// The air's own way is flown as it is, without the walker's route: see leadsOn.
				flownAlone = true;
			} else if (++walkWaited <= WALK_WAIT_TICKS) {
				// The air doesn't lead all the way. What to do instead depends on the walker's route, which is still being planned.
				status = "Waiting for the route on foot";
				waitingForWalk = true;
				return;
			}
		}
		waitingForWalk = false;
		if (finder.hitLimit() && searchLong) {
			if (finder.reachedUnloaded()) {
				farSearchFrom = player.position();
			} else {
				limitHit = true;
			}
		}
		searchedFrom = player.position();
		ground = false;
		groundNodes = List.of();
		target = goal;
		upHopsThisWay = 0;
		airUpsThisWay = 0;
		List<Vec3> corners = null;
		String kind = found.toString();
		if (found == AirPathfinder.Status.FOUND || previewOnly || walk == null || walk.isEmpty()) {
			corners = finder.straightened();
		} else {
			// The air doesn't lead all the way, but the walking route does. Fly to the furthest place along it that the search
			// reached, if that saves a good stretch of walking; otherwise hop along it on the ground from here.
			int from = nearestWalkNode(player.position());
			for (int i = walk.size() - 1; i >= from + MIN_HAND_OVER_BLOCKS; i--) {
				if (!canStandAt(player.level(), walk.get(i))) {
					continue;
				}
				List<Vec3> to = finder.wayTo(walk.get(i));
				if (to == null) {
					continue;
				}
				if (to.size() >= 2 && lengthOf(to) <= 4.0 * (i - from) + 24.0) {
					corners = to;
					target = walk.get(i);
					kind = "to the walking route, " + (i - from) + " blocks of it saved";
				}
				break;
			}
			if (corners == null && walk.size() - 1 - from < MIN_HAND_OVER_BLOCKS && walk.get(walk.size() - 1).distSqr(goal) > DESTINATION_BLOCKS * DESTINATION_BLOCKS && leadsOn(player)) {
				// The route on foot has all but run out here. It was only a guide, cut short where the world wasn't loaded, and the
				// air's own way goes on a good deal nearer the destination: that is flown, and the rest looked for in flight.
				corners = finder.straightened();
				kind = found + ", on from where the walking route runs out";
			}
			if (corners == null) {
				ground = true;
				groundNodes = new ArrayList<>(walk.subList(from, walk.size()));
				BlockPos end = groundNodes.get(groundNodes.size() - 1);
				target = end.distSqr(goal) <= DESTINATION_BLOCKS * DESTINATION_BLOCKS ? goal : null;
				kind = "none worth flying: along the walking route";
			}
		}
		if (ground) {
			List<Vec3> points = new ArrayList<>();
			for (BlockPos node : groundNodes) {
				points.add(new Vec3(node.getX() + 0.5, node.getY() + 0.9, node.getZ() + 0.5));
			}
			way = points;
		} else {
			if (found == AirPathfinder.Status.FOUND && target == goal) {
				corners = fromAbove(player.level(), corners);
			}
			way = AirPathfinder.resample(corners, POINT_SPACING_BLOCKS);
		}
		PathWalkerClient.LOGGER.info("[aotv] way through the air {}: {} straight runs, {} cubes searched{}", kind, corners == null ? 0 : Math.max(0, corners.size() - 1), finder.expanded(),
			finder.reachedUnloaded() ? ", reached world that isn't loaded" : "");
		if (corners != null) {
			PathWalkerClient.LOGGER.info("[aotv] its corners: {}", cornersText(corners));
		}
		PathWalkerClient.LOGGER.info("[aotv] leg {} ({}): from {} to {}, destination {}, {} points, walking route {}, search {} of this trip{}", searches, legName(),
			at(player.position()), target == null ? "the end of the way" : target.toShortString(), goal.toShortString(), way.size(),
			walk == null ? (flownAlone ? "not waited for" : walkPending ? "not ready in time" : "none") : walk.size() + " blocks", searches, limitHit ? ", searches now short" : farSearchFrom != null ? ", searches short until further on" : "");
		PathWalkerClient.LOGGER.info("[aotv] search took {} ms over {} ticks, slowest tick {} ms; {} places a click from here comes out in open air, {} places a shut-in destination can be clicked onto from; "
			+ "nearest after {} cubes, {} the most without getting nearer{}", String.format("%.1f", findNanos / 1.0E6), findTicks, String.format("%.1f", findSlowestNanos / 1.0E6), takeOffPlaces, landingUsed,
			finder.nearestAfter(), finder.longestWithoutNearer(), finder.endedStalled() ? ", and ended there: the destination is in world that isn't loaded" : "");
		takeOffCube = NO_CUBE;
		takeOff = null;
		takeOffEye = null;
		if (!ground && corners != null && corners.size() >= 2 && !finder.beginsAtPlayer(corners.get(0))) {
			Vec3 first = corners.get(0);
			takeOffCube = AirSpace.keyAt(first.x, first.y, first.z);
			takeOffTeleports = teleports;
			PathWalkerClient.LOGGER.info("[aotv] take-off: the way begins a click away, in the open air at {}, {} blocks from the player", at(first), String.format("%.1f", first.distanceTo(player.position())));
		}
		finder = null;
		if (previewOnly) {
			if (way.size() < 2) {
				way = List.of(player.position().add(0.0, 0.9, 0.0));
			}
			progress = 0;
			layOutStops();
			phase = Phase.PREVIEW;
			status = found == AirPathfinder.Status.FOUND ? "Showing the route" : "Showing the route as far as it could be found";
			player.sendSystemMessage(net.minecraft.network.chat.Component.literal(String.format(com.pathwalker.PathWalkerClient.TAG + "AOTV route: %d teleports, %d straight runs%s. /pathfind clear removes it.",
				stops.size(), Math.max(0, corners.size() - 1), found == AirPathfinder.Status.FOUND ? "" : " (only part of the way was found)")));
			return;
		}
		if (way.size() < 2) {
			// Nowhere to fly to. Within reach of the destination that just means the last click is all there is left to do;
			// anywhere else it means there is no open space to fly through from here.
			if (distanceToGoal(player) > Transmission.range()) {
				finish(false, "No way through the air from here");
				return;
			}
			way = List.of(player.position().add(0.0, 0.9, 0.0));
		} else if (!ground && found != AirPathfinder.Status.FOUND && target == goal) {
			// A way that stops short is only worth flying when it gets a good deal nearer. One that ends about where it starts
			// (the player is in a cave with no opening wide enough) just has them hopping about inside it.
			double now = distanceToGoal(player);
			Vec3 end = way.get(way.size() - 1);
			double then = Math.sqrt(end.distanceToSqr(goal.getX() + 0.5, goal.getY() + 0.9, goal.getZ() + 0.5));
			// In flight, at the end of a way that ran out where the world did, any good stretch on is worth flying: the next
			// is looked for in the air again when it runs out, and in the open air there is no cave to hop about in.
			if (now - then < (searchInFlight ? 8.0 : Math.min(24.0, now * 0.5))) {
				finish(false, "No way through the air from here");
				return;
			}
			target = null;
		}
		progress = 0;
		wayEndsAtGoal = found == AirPathfinder.Status.FOUND;
		wayEndsAtEdge = !wayEndsAtGoal && searchBeforeLoaded;
		layOutStops();
		phase = Phase.FLYING;
		audit.route(way, target == null ? null : new Vec3(target.getX() + 0.5, target.getY() + 0.9, target.getZ() + 0.5), ground, legName(), player);
		status = ground ? "Teleporting along the route" : "Teleporting";
		if (quiet && chooseAim(player, player.getEyePosition()) == null) {
			// The walker is driving and nothing can be clicked from here: it keeps walking, and this is tried again further on.
			PathWalkerClient.LOGGER.info("[aotv] looked at:{}", ground ? consideredOnGround(player.level(), player.getEyePosition()) : considered(player.level(), player.getEyePosition()));
			finish(false, "Nothing to teleport to from here");
		}
	}

	private int nearestWalkNode(Vec3 place) {
		int best = 0;
		double bestSquared = Double.POSITIVE_INFINITY;
		for (int i = 0; i < walk.size(); i++) {
			BlockPos node = walk.get(i);
			double squared = place.distanceToSqr(node.getX() + 0.5, node.getY(), node.getZ() + 0.5);
			if (squared <= bestSquared) {
				bestSquared = squared;
				best = i;
			}
		}
		return best;
	}

	private static double lengthOf(List<Vec3> line) {
		double length = 0.0;
		for (int i = 1; i < line.size(); i++) {
			length += line.get(i - 1).distanceTo(line.get(i));
		}
		return length;
	}

	/** Somewhere to stand: a floor under the feet, room for the body, nothing harmful, no liquid. */
	private static boolean canStandAt(Level level, BlockPos feet) {
		return !level.getBlockState(feet.below()).getCollisionShape(level, feet.below()).isEmpty() && level.getFluidState(feet).isEmpty()
			&& level.getBlockState(feet).getCollisionShape(level, feet).isEmpty() && level.getBlockState(feet.above()).getCollisionShape(level, feet.above()).isEmpty()
			&& !com.pathwalker.navigation.WorldScanner.isHazard(level.getBlockState(feet.below()));
	}

	private void tickFlying(LocalPlayer player) {
		// A teleport shows as a jump: further in one tick than anything else moves the player.
		boolean jumped = lastPlace != null && lastPlaceTick == ticks - 1 && player.position().distanceToSqr(lastPlace) > 16.0;
		lastPlace = player.position();
		lastPlaceTick = ticks;
		lookAhead(player);
		if (jumped && !waiting) {
			// The click that was written off has landed after all. Nothing is clicked on the strength of where the player
			// was: the hand starts again from here.
			lateLandings++;
			teleports++;
			misses = Math.max(0, misses - 1);
			leaveTurn();
			surprised = true;
			itemReadyAt = Math.max(itemReadyAt, ticks + 2);
			PathWalkerClient.LOGGER.info("[aotv] landed late at {}: a click written off as missed arrived after all", at(player.position()));
			audit.missed("a click written off as missed landed late, at " + at(player.position()));
			audit.landed(player, null, progress);
		}
		if (waiting && jumped && player.position().distanceToSqr(pending.arrives()) > ARRIVED_BLOCKS * ARRIVED_BLOCKS) {
			// It has landed, but not where it was worked out. It still counts as landed: waiting on would only be falling.
			waiting = false;
			teleports++;
			roundMark = false;
			leaveTurn();
			surprised = true;
			PathWalkerClient.LOGGER.info("[aotv] came out elsewhere: click {} was worked out for {} and is at {}, {} away", teleports + misses, at(pending.arrives()), at(player.position()),
				String.format("%.1f", player.position().distanceTo(pending.arrives())));
			audit.landed(player, pending.arrives(), progress);
			measureReach(player);
		}
		if (waiting) {
			// Arrived: within two blocks of where it was worked out, and nearer it than half the click's own length (a click of
			// two blocks, standing, was taken as landed on the tick after it, before the teleport had come).
			double near = Math.min(ARRIVED_BLOCKS, 0.5 * (clickedFrom == null ? 2.0 * ARRIVED_BLOCKS : clickedFrom.distanceTo(pending.arrives())));
			if (player.position().distanceToSqr(pending.arrives()) <= near * near) {
				waiting = false;
				teleports++;
				// The item's wait runs from when the server used it, and that is no earlier than the tick before the teleport is
				// seen. When the server is late with a click, the wait counted from the click is over too soon: a click 4 ticks
				// after the last, but 1 after the server had used it, was refused, and the player fell 13 blocks waiting for it.
				itemReadyAt = Math.max(itemReadyAt, ticks + Transmission.COOLDOWN_TICKS - 1);
				PathWalkerClient.LOGGER.info("[aotv] landed {} after {} ticks at {}, {} from where it was worked out, {}", teleports + misses, waited + 1, at(player.position()),
					String.format("%.2f", player.position().distanceTo(pending.arrives())), isStanding(player) ? "standing" : "in the air");
				if (pending.down() && pending.pitch() < -45.0F) {
					upHops++;
					upHopsThisWay++;
				}
				progress = Math.max(progress, pending.index());
				audit.landed(player, pending.arrives(), progress);
				// The click straight up has been made. A turn already under way (planAhead) keeps what it was to.
				roundMark = turn != null && roundMark;
				if (pending.last()) {
					phase = Phase.SETTLING;
					settleTicks = 0;
					status = "Landing";
					return;
				}
				if (ground && searches < MAX_SEARCHES && player.position().distanceToSqr(searchedFrom) >= GROUND_SEARCH_AGAIN_BLOCKS * GROUND_SEARCH_AGAIN_BLOCKS) {
					// Some way along the ground now: there may be open space to fly through from here. The look is had while the
					// item recovers, so it costs nothing unless it is the first long one.
					beginFinding(player);
					return;
				}
			} else if (++waited > ARRIVAL_WAIT_TICKS) {
				waiting = false;
				misses++;
				itemReadyAt = ticks + Transmission.COOLDOWN_TICKS;
				roundMark = false;
				leaveTurn();
				surprised = true;
				PathWalkerClient.LOGGER.info("[aotv] missed: click {} ({}) from {} looking {}/{} for {} and is at {} after {} ticks (a [void-aspect] line just before says why, if the item refused it)",
					teleports + misses, KINDS[kindOf(pending)], clickedFrom == null ? "?" : at(clickedFrom), String.format("%.2f", pending.yaw()), String.format("%.2f", pending.pitch()),
					at(pending.arrives()), at(player.position()), waited);
				audit.missed(String.format("click %d (%s) from %s did nothing in %d ticks", teleports + misses, KINDS[kindOf(pending)], clickedFrom == null ? "?" : at(clickedFrom), waited));
			} else {
				audit.hand("waiting for the click to land: " + waited + " ticks");
				return;
			}
		}
		progress = nearestAhead(player.position().add(0.0, 0.9, 0.0), progress, POINTS_AHEAD);
		if (target == null && !ground && wayEndsAtEdge && way.size() - 1 - progress <= POINTS_AHEAD && searches < MAX_SEARCHES
			&& player.position().distanceToSqr(searchedFrom) >= SAME_PLACE_BLOCKS * SAME_PLACE_BLOCKS) {
			// The way runs out within a click, short of the destination: it went only as far as the world was loaded when it
			// was found, and nothing has carried it further (lookAhead). Its end is no place to land, only where the loaded
			// world stopped: flown to, the pilot clicked up and down about it, fell 87 blocks there once, and came down to the
			// ground before it looked for the way on. The world has loaded further since, so the way on is found from here, in
			// the air.
			PathWalkerClient.LOGGER.info("[aotv] the way runs out a click ahead at route point {} of {}, {} blocks from the destination: finding the way on from here, in the air", progress,
				way.size() - 1, String.format("%.1f", distanceToGoal(player)));
			beginFinding(player);
			searchInFlight = true;
			return;
		}
		if (target != null) {
			// Standing where this leg sets the player down, or about to come down on it: there is nothing left to click. (A
			// click of a block onto the exact spot is not something a player makes; the last step is walked.)
			double floor = floorUnder(player.level(), player.getX(), player.getY(), player.getZ(), 3);
			boolean there = player.onGround() ? isAtTarget(player.getX(), player.getY(), player.getZ(), true) : floor > player.getY() - 2.6 && isAtTarget(player.getX(), floor, player.getZ(), false);
			if (there && player.onGround() && !isAtTarget(player.getX(), player.getY(), player.getZ(), false)) {
				// Standing a couple of blocks from the exact spot. With it in front of the player a click puts them on it, and
				// that is quicker than walking; turning right round for a two-block teleport is not what a player does, so
				// from past it (in through a doorway and out just beyond) the last step is walked.
				aimMoving = false;
				Aim onto = landingAim(player.level(), player.getEyePosition());
				// Judged from the view a turn under way set off from: half way round already, it is still a turn right round.
				if (onto != null && Math.abs(Mth.wrapDegrees(onto.yaw() - aimingFrom(player)[0])) <= LAST_CLICK_TURN_DEGREES) {
					there = false;
				}
			}
			if (there) {
				if (player.onGround()) {
					phase = Phase.SETTLING;
					settleTicks = 0;
					status = "Landing";
				}
				// Whatever turn was under way was to a click that is no longer wanted: the hand lets go.
				leaveTurn();
				audit.hand("over the place to land: nothing left to click");
				return;
			}
		}
		// How many ticks until the click, as things stand: the tick the turn under way lands on or, with none under way, the
		// tick the item is ready. The click is made from wherever the player has fallen to by then, so that is where the
		// aim is worked out from. Worked out from where they are now, the aim climbed tick by tick as they fell.
		int until = turn != null ? Math.max(0, clickAt - ticks) : Math.max(1, itemReadyAt - ticks);
		Vec3 eyeAtClick = eyeAfter(player, until);
		Aim aim = chooseAim(player, eyeAtClick);
		roundMark = aim != null && aim.round();
		if (aim == null || aim.down()) {
			noAimTicks++;
		} else {
			noAimTicks = 0;
		}
		if (aim == null) {
			boolean standing = isStanding(player) || player.isInWater();
			audit.hand(String.format("no click works from the eye at %s, %d ticks from now: %d ticks without one", at(eyeAtClick), until, noAimTicks));
			if (standing && !ground && way.size() >= 2 && progress >= way.size() - 2) {
				// Standing at the end of the way with nothing left along it to click: it has been flown. Whatever comes next is
				// found from here, now, and not after standing a third of a second to make sure.
				leaveTurn();
				phase = Phase.SETTLING;
				settleTicks = 0;
				status = "Landing";
				return;
			}
			if (noAimTicks == (standing ? 2 : 10)) {
				Vec3 body = player.position().add(0.0, 0.9, 0.0);
				PathWalkerClient.LOGGER.info("[aotv] nothing to click at {} ({}): leg {}, route point {} of {}, {} from the route, {} from the destination, up hops {}",
					at(player.position()), standing ? "standing" : "in the air", legName(), progress, way.size() - 1,
					String.format("%.1f", distanceToRoute(body, Math.min(progress, way.size() - 1))), String.format("%.1f", distanceToGoal(player)), upHops);
				PathWalkerClient.LOGGER.info("[aotv] looked at:{}", ground ? consideredOnGround(player.level(), player.getEyePosition()) : considered(player.level(), player.getEyePosition()));
			}
			if (standing && noAimTicks > NO_AIM_TICKS || noAimTicks > HANGING_TICKS) {
				// Looking again from where the last look was had would find the same way and fail on it the same way. The way
				// is only found again from somewhere else; from the same place the trip is handed back (to the walker, if it
				// is driving) instead.
				boolean elsewhere = player.position().distanceToSqr(searchedFrom) >= SAME_PLACE_BLOCKS * SAME_PLACE_BLOCKS;
				if (standing && elsewhere && !ground && searches < MAX_SEARCHES) {
					PathWalkerClient.LOGGER.info("[aotv] no teleport works from {}: finding the way again", player.position());
					beginFinding(player);
				} else {
					finish(false, ground ? "Walking on from here" : "No teleport works from here");
				}
			}
			return;
		}
		if (turn == null) {
			// Nothing under way: a turn to the click is asked of the hand.
			beginTurn(player, aim, eyeAtClick, until, null);
			return;
		}
		if (ticks < clickAt) {
			// The hand is on its way. A turn is never changed: it is still good, or it is left for a new one from where
			// the view has got to.
			if (isSameMark(player.level(), eyeAtClick, aim)) {
				audit.hand(String.format("%s click to %s from the eye at %s; in %d ticks; the hand is on a %s turn of %.1f to %.1f/%.1f, a mark of radius %.2f, landing %.2f off its middle", KINDS[kindOf(aim)],
					at(aim.arrives()), at(eyeAtClick), until, turn.kind(), turn.size(), turnMark.yaw(), turnMark.pitch(), turn.radius(), turn.offMiddle()));
				return;
			}
			leftEarly++;
			beginTurn(player, aim, eyeAtClick, until, String.format("a different mark: %.1f/%.1f for %s, and the turn was to %.1f/%.1f for %s", aim.yaw(), aim.pitch(), at(aim.arrives()), turnMark.yaw(),
				turnMark.pitch(), at(turnAim.arrives())));
			return;
		}
		if (!hand.hasLanded(turn)) {
			// The tick the click was due on, and the turn has not been shown at its click: the frames ran behind the ticks.
			// The click waits for the view to be where the turn lands.
			audit.hand(String.format("waiting for the hand: the turn was due to land %d ticks ago", ticks - clickAt));
			if (ticks - clickAt > LATE_HAND_TICKS) {
				leaveTurn();
			}
			return;
		}
		if (ticks < itemReadyAt) {
			// The turn was timed for when the item would be ready as it stood then; a teleport seen late since has put that
			// back. The view is held where it landed until the item is ready. (Clicked on time all the same, a click a tick
			// after the server had used the item was refused, and the player fell 22 blocks waiting for it to land.)
			audit.hand(String.format("waiting for the item: ready in %d ticks", itemReadyAt - ticks));
			return;
		}
		// The tick of the click. The view is where the turn landed, and it is not moved. The click that view makes from
		// where the player really is has to be the click wanted from here: the same teleport. When it isn't (the player
		// is not where the mark was worked out for, or something else became the click to make), the mark has moved, and
		// the hand makes a new turn to it from where the view is.
		Level level = player.level();
		Vec3 eye = player.getEyePosition();
		float viewYaw = player.getYRot();
		float viewPitch = player.getXRot();
		Vec3 out = clickWith(level, eye, viewYaw, viewPitch, aim, turnedAgain >= TURNS_BEFORE_NEXT_BLOCK);
		if (out == null) {
			Vec3 planned = keptToPlan(level, eye, viewYaw, viewPitch);
			if (planned != null) {
				aim = turnAim;
				out = planned;
			}
		}
		boolean asItLanded = false;
		if (out == null && !ground && !isStanding(player)) {
			Aim landed = asLanded(level, eye, viewYaw, viewPitch);
			if (landed != null) {
				aim = landed;
				out = landed.arrives();
				asItLanded = true;
			}
		}
		// Where the exact block is not the point (a plain click through the air), the block next to it is as good (clickWith).
		boolean nextBlock = out != null && !isSameBlock(out, aim.arrives());
		if (out == null) {
			Vec3 comesOut = steadyArrival(level, eye, viewYaw, viewPitch);
			turnedAgain++;
			beginTurn(player, aim, eyeAtClick, until, String.format("the turn landed at %.2f/%.2f, which %s, and the click wanted from here is %.2f/%.2f for %s (time %d)", viewYaw, viewPitch,
				comesOut == null ? "is no click that can be counted on" : "comes out at " + at(comesOut), aim.yaw(), aim.pitch(), at(aim.arrives()), turnedAgain));
			return;
		}
		Aim made = new Aim(viewYaw, viewPitch, out, aim.index(), aim.last(), aim.down(), aim.over(), aim.round());
		// How far the click is from the pilot's own aim, as an angle between the two views.
		// (Taken as the view landed, the click is the view's own: how far it is from the aim its turn was made for is what tells.)
		double offAim = asItLanded ? angleBetween(viewYaw, viewPitch, turnMadeFor.yaw(), turnMadeFor.pitch()) : angleBetween(viewYaw, viewPitch, aim.yaw(), aim.pitch());
		// And from the aim its turn was made for, in degrees of yaw and pitch, which is what the size of a mark is in.
		double offTurnAim = turnSize(viewYaw, viewPitch, turnMadeFor.yaw(), turnMadeFor.pitch());
		int aotvSlot = hotbarSlot(player);
		if (player.getInventory().getSelectedSlot() != aotvSlot) {
			// The item in hand before the first click of this flight, put back when it ends (finish).
			if (heldBefore < 0) {
				heldBefore = player.getInventory().getSelectedSlot();
			}
			player.getInventory().setSelectedSlot(aotvSlot);
		}
		minecraft.gameMode.useItem(player, InteractionHand.MAIN_HAND);
		clickedFrom = player.position();
		clickedEye = eye;
		clickedNow = true;
		kinds[kindOf(made)]++;
		PathWalkerClient.LOGGER.info("[aotv] click {} ({}) from {} {} looking {}/{} for {}, {} blocks, route point {} to {} of {}; {} degrees off the aim {}/{} ({} off the aim the turn was made for), in a mark of radius {}{}", teleports + misses + 1,
			KINDS[kindOf(made)], at(player.position()), isStanding(player) ? "standing" : String.format("falling %.2f", -player.getDeltaMovement().y), String.format("%.2f", viewYaw),
			String.format("%.2f", viewPitch), at(out), String.format("%.1f", out.distanceTo(player.position())), progress, made.index(), way.size() - 1, String.format("%.2f", offAim),
			String.format("%.2f", aim.yaw()), String.format("%.2f", aim.pitch()), String.format("%.2f", offTurnAim), String.format("%.2f", turn.radius()), asItLanded ? "; taken where the view landed, as good a click as the one wanted" : nextBlock ? isSameBlock(out, turnAim.arrives()) ? "; the block the turn was made for, next to the one the pilot would pick now" : "; the next block to the one aimed for" : "");
		if (made.down() && !ground) {
			PathWalkerClient.LOGGER.info("[aotv] before that {} click, looked at:{}", KINDS[kindOf(made)], considered(level, eye));
		}
		audit.click(KINDS[kindOf(made)], player, out, viewYaw, viewPitch, offAim, offTurnAim, turn.radius(), turnedAgain, nextBlock, isSameBlock(out, turnAim.arrives()));
		pending = made;
		if (made.down() && made.pitch() < -45.0F && !made.round() && !isStanding(player)) {
			// Straight up in the air with nothing else to click (chooseAim): a few of those at most on one way.
			airUpsThisWay++;
		}
		waiting = true;
		waited = 0;
		itemReadyAt = ticks + Transmission.COOLDOWN_TICKS;
		turnedAgain = 0;
		leftEarly = 0;
		leaveTurn();
		planAhead(player, made);
	}

	/** Where the click just made sets the player down, while the next turn is worked out from there (planAhead); null otherwise. */
	private Vec3 landingAhead;

	/**
	 * Asks the hand for the turn to the next click on the tick this one is made: a hand sets off for the next mark as soon
	 * as it has clicked, not a tick later when the landing shows. Where the click sets the player down is known (the
	 * teleport goes where it was worked out to go), so the next click is worked out from there, from the eye as it will
	 * be after falling from where it comes out, with what the landing changes changed as it will be. Should the click come
	 * out elsewhere, or not at all, the turn is let go when that shows, as any turn is. Only for a click that leaves the
	 * player in the air with more to come. (Begun a tick later, a turn of fifty or sixty degrees after a climb came after
	 * a fall of 6.6 blocks; a tick sooner it is 5.7.)
	 */
	private void planAhead(LocalPlayer player, Aim made) {
		Level level = player.level();
		Vec3 at = made.arrives();
		double floor = floorUnder(level, at.x, at.y, at.z, 3);
		if (made.last() || ground || floor > at.y - 1.0E-3 || target != null && floor > at.y - 2.6 && isAtTarget(at.x, floor, at.z, false)) {
			return;
		}
		int wasProgress = progress;
		int wasTeleports = teleports;
		int wasUpHops = upHops;
		int wasUpHopsThisWay = upHopsThisWay;
		teleports++;
		if (made.down() && made.pitch() < -45.0F) {
			upHops++;
			upHopsThisWay++;
		}
		progress = nearestAhead(at.add(0.0, 0.9, 0.0), Math.max(progress, made.index()), POINTS_AHEAD);
		landingAhead = at;
		// Whatever the click just made was, the next one is chosen afresh.
		roundMark = false;
		try {
			int until = Math.max(1, itemReadyAt - ticks);
			Vec3 eye = eyeAfter(player, until);
			Aim aim = chooseAim(player, eye);
			if (aim != null) {
				roundMark = aim.round();
				beginTurn(player, aim, eye, until, null);
			}
		} finally {
			landingAhead = null;
			progress = wasProgress;
			teleports = wasTeleports;
			upHops = wasUpHops;
			upHopsThisWay = wasUpHopsThisWay;
		}
	}

	/**
	 * How many times as fast as the player's own hand the turns of a trip by teleport are: the player's setting for it
	 * (PathWalkerConfig.aotvTurnSpeed, the AOTV slider), which is apart from the hand's speed for walking. Read for every
	 * turn, so a change counts from the next one. PATHWALKER_AOTV_SPEED sets it for one run, to compare speeds.
	 */
	private static double handSpeed() {
		// Up to the hand's quickest (Hand.MOST_SPEED, 4): past 2 the model's own quickest turn played faster still. The user,
		// 2026-12-13: "i dont like how it takes so long when walking and doing the aotv make it very fast".
		double speed = SPEED_FOR_RUN > 0.0 ? SPEED_FOR_RUN : PathWalkerClient.navigation().config().aotvTurnSpeed;
		return Math.clamp(speed, 0.5, Hand.MOST_SPEED);
	}

	// Not Hand.forRun, which keeps to the model's own 0.5 to 2: a run may ask up to Hand.MOST_SPEED, as the setting may.
	private static final double SPEED_FOR_RUN = speedForRun();

	private static double speedForRun() {
		String value = System.getenv("PATHWALKER_AOTV_SPEED");
		try {
			return value == null || value.isBlank() ? 0.0 : Math.clamp(Double.parseDouble(value.trim()), 0.5, Hand.MOST_SPEED);
		} catch (NumberFormatException e) {
			return 0.0;
		}
	}

	/** The model's own time for a turn of this size, at the speed of teleport travel: its usual one, a quick one, a slow one. */
	private double usualMs(double degrees) {
		return hand.usualMs(degrees, handSpeed());
	}

	private double quickMs(double degrees) {
		return hand.quickMs(degrees, handSpeed());
	}

	private double slowMs(double degrees) {
		return hand.slowMs(degrees, handSpeed());
	}

	/** The hand lets go of the turn it was making, if any: the view stays where it has got to. */
	private void leaveTurn() {
		turn = null;
		turnAim = null;
		turnMadeFor = null;
		turnMark = null;
		turnEye = null;
		hand.rest();
	}

	private static boolean isSameBlock(Vec3 a, Vec3 b) {
		return a.distanceToSqr(b) < 0.01;
	}

	/** The angle between two views, in degrees. */
	private static double angleBetween(float yawA, float pitchA, float yawB, float pitchB) {
		return Math.toDegrees(Math.acos(Mth.clamp(Vec3.directionFromRotation(pitchA, yawA).dot(Vec3.directionFromRotation(pitchB, yawB)), -1.0, 1.0)));
	}

	/** How far the mouse has to go from one view to another, in degrees of yaw and pitch together: what the hand's time goes by. */
	private static double turnSize(float fromYaw, float fromPitch, float toYaw, float toPitch) {
		return Math.hypot(Mth.wrapDegrees(toYaw - fromYaw), toPitch - fromPitch);
	}

	/**
	 * Whether the turn under way is still a turn to the click wanted: where it lands makes that click from where the
	 * player will be (clickWith). A turn that will not is left for a new one straight away, a couple of times running at
	 * most; after that it is let land as long as the click wanted is within a few degrees of where it is going, and what
	 * it makes of the click is seen then.
	 */
	/**
	 * Where the click the turn under way was planned for comes out with this view from this eye, when it still does and is
	 * still worth making: a click along the route that is still ahead, or one of the others (onto the place to land, up and
	 * over, straight up or down) as it was worked out. A player keeps to the click they set out to make while it still
	 * works, even when another has become a little better. (Setting up a landing in mid-air, the best click moved a block
	 * or two every few ticks as the player fell, and the hand set out again four times without ever clicking: the player
	 * fell 30 blocks.)
	 */
	private Vec3 keptToPlan(Level level, Vec3 eye, float yaw, float pitch) {
		if (turnAim == null || !turnAim.last() && !turnAim.over() && !turnAim.down() && !turnAim.round() && turnAim.index() <= progress) {
			return null;
		}
		return clickWith(level, eye, yaw, pitch, turnAim, false);
	}

	/**
	 * In the air, the click the view the hand landed on makes, when it is as good as any: one along the way that the
	 * pilot would weigh (aimFromView), going somewhere, and near the end one that leaves a landing in hand; or, near the
	 * end, one that sets the landing up as the pilot's own choice of that would. Null when it isn't. A player who has
	 * turned a little wide of the click they meant, falling, clicks where they are looking if that will do, rather than
	 * turn again while they fall. (Setting up a landing on the Dwarven Mines' ramparts, a turn landed sixteen degrees low:
	 * its click would have set the landing up three blocks lower than the one wanted. The hand turned again instead, and the
	 * player fell eleven blocks to the ground.)
	 */
	private Aim asLanded(Level level, Vec3 eye, float yaw, float pitch) {
		Aim along = aimFromView(level, eye, yaw, pitch);
		if (along != null && along.arrives().distanceTo(eye.subtract(0.0, 1.62, 0.0)) >= SHORTEST_CLICK_BLOCKS && (!isNearing(eye) || landsAtAll(level, along))) {
			return along;
		}
		if (target != null && isNearing(eye)) {
			Scored setUp = approachCandidate(level, eye, new Vec3(target.getX() + 0.5, target.getY(), target.getZ() + 0.5), yaw, pitch, 0.0F);
			if (setUp != null && (landsFrom(level, setUp.aim()) || overAfter(level, setUp.aim()) > 0)) {
				return setUp.aim();
			}
		}
		return null;
	}

	private boolean isSameMark(Level level, Vec3 eye, Aim aim) {
		return clickWith(level, eye, turn.landYaw(), turn.landPitch(), aim, turnedAgain >= TURNS_BEFORE_NEXT_BLOCK) != null
			|| keptToPlan(level, eye, turn.landYaw(), turn.landPitch()) != null
			|| leftEarly >= TURNS_LEFT_EARLY && angleBetween(aim.yaw(), aim.pitch(), turnMark.yaw(), turnMark.pitch()) <= RETARGET_DEGREES;
	}

	/** The click as it stands this many ticks from now, with its mark; null when nothing can be clicked from there. */
	private Sight sightAt(LocalPlayer player, Level level, int wait) {
		Vec3 eye = eyeAfter(player, wait);
		long from = System.nanoTime();
		Aim aim = chooseAim(player, eye);
		aimNanos += System.nanoTime() - from;
		return aim == null ? null : new Sight(wait, eye, aim, markOf(level, eye, aim));
	}

	/**
	 * Asks the hand for a turn to the click, and begins it.
	 *
	 * The model decides how long the turn takes, and the player is falling meanwhile, so where the mark is depends on a
	 * turn that hasn't been made yet: a tick sooner or later and the same block is some degrees higher or lower in the
	 * view. So a turn is begun when its click comes on the tick its mark was worked out for. A first turn is asked for
	 * to the mark as it will stand when a turn of about that size is usually over, and its own click says on which tick
	 * it would really come: the mark is worked out for that tick, and the model is asked for turns to it until one's
	 * click comes on that same tick. That one is begun. When a few have gone by without one (the first was an unusually
	 * long or short turn, and the model seldom makes another like it), the mark is worked out for the tick most of them
	 * came on instead, and the asking goes on. The turns that are not begun are forgotten; none is altered. When none
	 * fits, the one that came nearest its tick is begun: where it lands is then a tick's fall off its mark, which for a
	 * click through the air is still a click (clickWith), and otherwise has the hand turn again when it lands.
	 */
	private void beginTurn(LocalPlayer player, Aim aimNow, Vec3 eyeNow, int waitNow, String again) {
		Level level = player.level();
		String kind = surprised ? "reaction" : "chain";
		int ready = Math.max(1, itemReadyAt - ticks);
		float viewYaw = player.getYRot();
		float viewPitch = player.getXRot();
		// Every click weighed while the turn is worked out is a turn from here.
		planningFrom = new float[] {viewYaw, viewPitch};
		long began = System.nanoTime();
		aimNanos = 0L;
		markNanos = 0L;
		marks = 0;
		// The click as it stands on each tick ahead that is looked at: a few at most, each is a search of its own.
		Map<Integer, Sight> sights = new HashMap<>();
		int guess = Math.max(ready, Hand.ticksIn(usualMs(turnSize(viewYaw, viewPitch, aimNow.yaw(), aimNow.pitch())) + (surprised ? hand.reactionMs(handSpeed()) : 0.0)) + 1);
		Sight target = guess == waitNow ? null : sightOn(sights, player, level, guess);
		if (target == null) {
			target = new Sight(waitNow, eyeNow, aimNow, markOf(level, eyeNow, aimNow));
			sights.put(waitNow, target);
		}
		int[] cameOn = new int[TURN_TICKS_COUNTED];
		Hand.Turn made = null;
		Sight sight = null;
		Aim madeFor = null;
		int needs = 0;
		Hand.Turn nearest = null;
		Sight nearestSight = null;
		int nearestNeeds = 0;
		int asked = 0;
		while (made == null) {
			Hand.Turn one = hand.plan(viewYaw, viewPitch, target.mark().yaw(), target.mark().pitch(), kind, target.mark().radius(), handSpeed());
			asked++;
			int its = Math.max(ready, hand.ticksToClick(one));
			if (its == target.after()) {
				made = one;
				sight = target;
				madeFor = target.aim();
				needs = its;
				break;
			}
			// It may be a turn to the click as it stands on its own tick all the same: the player is standing, or the
			// mark is no different then.
			Sight own = sights.get(its);
			if (own != null && clickWith(level, own.eye(), one.landYaw(), one.landPitch(), own.aim(), false) != null) {
				made = one;
				sight = new Sight(own.after(), own.eye(), own.aim(), target.mark());
				madeFor = target.aim();
				needs = its;
				break;
			}
			if (nearest == null || Math.abs(its - target.after()) < Math.abs(nearestNeeds - nearestSight.after())) {
				nearest = one;
				nearestSight = target;
				nearestNeeds = its;
			}
			cameOn[Math.min(its, TURN_TICKS_COUNTED - 1)]++;
			if (asked >= TURN_DRAWS || System.nanoTime() - began - aimNanos > TURN_DRAW_NANOS) {
				break;
			}
			if (asked == 1 || asked % TURNS_BEFORE_ANOTHER_TICK == 0) {
				// The first turn says when the click comes; after a few that didn't come then, the tick most came on does.
				int tick = its;
				for (int t = 0; asked > 1 && t < TURN_TICKS_COUNTED; t++) {
					tick = cameOn[t] > cameOn[Math.min(tick, TURN_TICKS_COUNTED - 1)] ? t : tick;
				}
				Sight then = sights.size() < SIGHTS_LOOKED_AT || sights.containsKey(tick) ? sightOn(sights, player, level, tick) : null;
				if (then != null && then != target) {
					if (then.after() == its && clickWith(level, then.eye(), one.landYaw(), one.landPitch(), then.aim(), false) != null) {
						// The turn just made is a turn to the click of its own tick as it is.
						made = one;
						sight = new Sight(then.after(), then.eye(), then.aim(), target.mark());
						madeFor = target.aim();
						needs = its;
					}
					target = then;
				}
			}
		}
		boolean fits = made != null;
		if (!fits) {
			made = nearest;
			sight = nearestSight;
			madeFor = nearestSight.aim();
			needs = nearestNeeds;
		}
		planningFrom = null;
		turn = made;
		turnAim = sight.aim();
		turnMadeFor = madeFor;
		turnMark = sight.mark();
		turnEye = sight.eye();
		clickAt = ticks + needs;
		hand.play(made);
		surprised = false;
		double took = (System.nanoTime() - began) / 1.0E6;
		audit.turn(kind, made.size(), made.radius(), made.clickMs(), asked, again != null, fits, Math.abs(viewPitch) > STEEP_START_DEGREES, made.radius() < KNOWN_SMALLEST, made.radius() > KNOWN_BIGGEST);
		audit.hand(String.format("%s click to %s from the eye at %s; a %s turn of %.1f begun, to %.1f/%.1f (the aim is %.1f/%.1f), a mark of radius %.2f, landing %.2f off its middle; its click comes in %.0f ms, "
			+ "%d ticks from now%s; %d asked of the model, %d ticks looked at, %.1f ms%s", KINDS[kindOf(sight.aim())], at(sight.aim().arrives()), at(sight.eye()), kind, made.size(), sight.mark().yaw(), sight.mark().pitch(),
			sight.aim().yaw(), sight.aim().pitch(), made.radius(), made.offMiddle(), made.clickMs(), needs, fits ? "" : ", and the mark was worked out for " + sight.after(), asked, sights.size(), took,
			again == null ? "" : "; a new turn: " + again));
		if (again != null) {
			PathWalkerClient.LOGGER.info("[aotv] the hand turns again at {}: {}", at(player.position()), again);
		}
		if (took > SLOW_TURN_MS) {
			PathWalkerClient.LOGGER.info("[aotv] beginning a turn took {} ms: {} asked of the model, {} ticks looked at; {} ms choosing the click, {} ms on {} marks", String.format("%.1f", took), asked, sights.size(),
				String.format("%.1f", aimNanos / 1.0E6), String.format("%.1f", markNanos / 1.0E6), marks);
		}
	}

	/** The click as it stands this many ticks from now, looked at once and remembered; null when nothing can be clicked from there. */
	private Sight sightOn(Map<Integer, Sight> sights, LocalPlayer player, Level level, int after) {
		if (!sights.containsKey(after)) {
			sights.put(after, sightAt(player, level, after));
		}
		return sights.get(after);
	}

	/**
	 * Where a click made with this view comes out, when that is the click wanted or as good as it; null when it is not.
	 *
	 * It is the click wanted when it makes the same teleport. For a plain click through the air, to no particular block
	 * (not the last one, not one onto or over a floor, not one straight up or down), the block next to the one aimed for
	 * is as good, as long as the view is within the five degrees of the pilot's own aim that a click is allowed to land
	 * off it: nobody in the air lines the same click up again to come out one block over. Not near the destination,
	 * though, and not when one of the two comes out standing on a floor and the other does not. After two more turns at the
	 * same click (anyNextBlock) the block next to it is taken however far the view is from the aim.
	 */
	private Vec3 clickWith(Level level, Vec3 eye, float yaw, float pitch, Aim aim, boolean anyNextBlock) {
		Vec3 out = steadyArrival(level, eye, yaw, pitch);
		if (out == null) {
			return null;
		}
		if (isSameBlock(out, aim.arrives())) {
			return out;
		}
		boolean plain = !aim.last() && !aim.over() && !aim.down() && !aim.round() && !ground && !isNearGoal(out, NEXT_BLOCK_GOAL_BLOCKS)
			&& standsOn(level, out) == standsOn(level, aim.arrives());
		return plain && out.distanceToSqr(aim.arrives()) <= 2.25 && (anyNextBlock || turnSize(yaw, pitch, aim.yaw(), aim.pitch()) <= MOST_RADIUS) ? out : null;
	}

	/**
	 * The mark a click is for the hand: the views round the pilot's aim that make the same teleport, as a middle and how
	 * far from the middle a click may land. The pilot works a click out as one view. A hand doesn't land on one view, and
	 * isn't asked to: the model is told how big the thing aimed at is and lands somewhere within it, as the player's
	 * clicks do. So the views to every side of the aim are looked at for where they come out, the middle is put where
	 * the most room is (the aim itself may be at the very edge of the views that come out in its block), and the size
	 * is as far as every view still comes out there, five degrees at most. A click the pilot counts on only when it
	 * doesn't hang on a hair (steadyArrival) has to be that all the way round the edge it may land on, too.
	 *
	 * A size of nought, the exact aim, is only ever given when no view beside the aim makes the same teleport, and the
	 * audit is told of it.
	 */
	private Mark markOf(Level level, Vec3 eye, Aim aim) {
		long from = System.nanoTime();
		try {
			return markFor(level, eye, aim);
		} finally {
			markNanos += System.nanoTime() - from;
			marks++;
		}
	}

	private Mark markFor(Level level, Vec3 eye, Aim aim) {
		Mark mark = markOn(level, eye, aim, MARK_STEP, MARK_CELLS);
		if (mark.radius() >= MARK_CELLS * MARK_STEP - 1.0E-6) {
			// Clear as far as was looked: looked at further out.
			mark = markOn(level, eye, aim, MARK_STEP, MARK_CELLS_WIDE);
		} else if (mark.radius() < MARK_STEP) {
			// Narrower than that look can tell: looked at finely.
			mark = markOn(level, eye, aim, MARK_FINE_STEP, MARK_CELLS);
		}
		// The click is never to land more than five degrees from the pilot's own aim, however much room there is: what
		// the middle was moved by comes off the size.
		double radius = Math.min(MOST_RADIUS - turnSize(aim.yaw(), aim.pitch(), mark.yaw(), mark.pitch()), mark.radius());
		while (radius > 0.0 && !isSteadyMark(level, eye, aim, mark, radius)) {
			radius = radius < 0.2 ? 0.0 : radius * 0.6;
		}
		return radius > 0.0 ? new Mark(mark.yaw(), mark.pitch(), radius) : new Mark(aim.yaw(), aim.pitch(), 0.0);
	}

	private boolean isSteadyMark(Level level, Vec3 eye, Aim aim, Mark mark, double radius) {
		for (int k = -1; k < 8; k++) {
			double far = k < 0 ? 0.0 : 0.95 * radius;
			float yaw = mark.yaw() + (float) (far * Math.cos(k * Math.PI / 4.0));
			float pitch = Mth.clamp(mark.pitch() + (float) (far * Math.sin(k * Math.PI / 4.0)), -90.0F, 90.0F);
			Vec3 out = steadyArrival(level, eye, yaw, pitch);
			if (out == null || !isSameBlock(out, aim.arrives())) {
				return false;
			}
		}
		return true;
	}

	/** The mark as seen on a grid of views round the aim, this many degrees apart and this many steps out to every side. */
	private static Mark markOn(Level level, Vec3 eye, Aim aim, double step, int cells) {
		int side = 2 * cells + 1;
		boolean[] same = new boolean[side * side];
		for (int i = 0; i < side; i++) {
			for (int j = 0; j < side; j++) {
				// Past straight up or down the view doesn't go: it stays there, and so does a turn that is played past it.
				Vec3 out = Transmission.destination(level, eye, aim.yaw() + (float) ((i - cells) * step), Mth.clamp(aim.pitch() + (float) ((j - cells) * step), -90.0F, 90.0F), Transmission.range());
				same[i * side + j] = out != null && isSameBlock(out, aim.arrives());
			}
		}
		int bestI = -1;
		int bestJ = -1;
		double bestRadius = -1.0;
		double bestOff = Double.POSITIVE_INFINITY;
		for (int i = 0; i < side; i++) {
			for (int j = 0; j < side; j++) {
				double off = Math.hypot(i - cells, j - cells) * step;
				double pitch = aim.pitch() + (j - cells) * step;
				if (!same[i * side + j] || off > MARK_SHIFT + 1.0E-9 || pitch < -90.0 || pitch > 90.0) {
					continue;
				}
				// How far the nearest view is that makes another teleport, or that wasn't looked at.
				double nearest = (cells + 1 - Math.max(Math.abs(i - cells), Math.abs(j - cells))) * step;
				for (int a = 0; a < side && nearest > step; a++) {
					for (int b = 0; b < side; b++) {
						if (!same[a * side + b]) {
							nearest = Math.min(nearest, Math.hypot(a - i, b - j) * step);
						}
					}
				}
				// The edge is somewhere between the last view that makes this teleport and the first that doesn't: a step is kept clear of it.
				double radius = nearest - step;
				if (radius > bestRadius + 1.0E-9 || Math.abs(radius - bestRadius) <= 1.0E-9 && off < bestOff) {
					bestI = i;
					bestJ = j;
					bestRadius = radius;
					bestOff = off;
				}
			}
		}
		if (bestI < 0) {
			return new Mark(aim.yaw(), aim.pitch(), 0.0);
		}
		return new Mark(aim.yaw() + (float) ((bestI - cells) * step), (float) (aim.pitch() + (bestJ - cells) * step), Math.max(0.0, bestRadius));
	}

	/**
	 * Where the player's eyes will be this many ticks from now if nothing is pressed: falling under gravity from the speed
	 * they have, until the ground stops them.
	 */
	private Vec3 eyeAfter(LocalPlayer player, int ticks) {
		Level level = player.level();
		double y = player.getY();
		double speed = player.getDeltaMovement().y;
		double x = player.getX();
		double z = player.getZ();
		if (landingAhead != null) {
			// From where the click just made comes out: the player is there a tick from now, not moving, and falls from then.
			x = landingAhead.x;
			y = landingAhead.y;
			z = landingAhead.z;
			speed = 0.0;
			ticks = Math.max(0, ticks - 1);
		}
		double floor = Double.NEGATIVE_INFINITY;
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int by = Mth.floor(y); by >= Mth.floor(y) - 24 && !level.isOutsideBuildHeight(by); by--) {
			pos.set(Mth.floor(x), by, Mth.floor(z));
			var shape = level.getBlockState(pos).getCollisionShape(level, pos);
			if (!shape.isEmpty() && by + shape.max(net.minecraft.core.Direction.Axis.Y) <= y + 1.0E-3) {
				floor = by + shape.max(net.minecraft.core.Direction.Axis.Y);
				break;
			}
		}
		for (int i = 0; i < ticks; i++) {
			y += speed;
			if (y <= floor) {
				y = floor;
				break;
			}
			speed = (speed - 0.08) * 0.98;
		}
		return new Vec3(x, y + player.getEyeHeight(), z);
	}

	/** Call at the end of each client tick. Nothing is done to the view here: the hand moves it, once a drawn frame. */
	public void onTickEnd() {
		LocalPlayer player = minecraft.player;
		if (minecraft.isPaused()) {
			// Not a tick of the trip (tick): the route check does not count it either.
			return;
		}
		audit.turning(phase == Phase.FLYING && turn != null && hand.isTurning());
		audit.tick(player, walkerDoing, phase.name(), progress, hand.tickDueNanos());
		if (VIEW_LOG && player != null && (phase == Phase.FLYING || phase == Phase.SETTLING)) {
			PathWalkerClient.LOGGER.info("[aotv-view] {} {} {} {}", ticks, String.format("%.3f", player.getYRot()), String.format("%.3f", player.getXRot()), clickedNow ? "click" : "-");
		}
	}

	private void tickSettling(LocalPlayer player) {
		if (!player.onGround() && !player.isInWater() && ++settleTicks <= SETTLE_TICKS) {
			return;
		}
		double left = distanceToGoal(player);
		if (left <= DESTINATION_BLOCKS) {
			finish(true, "Arrived");
		} else if (searches < MAX_SEARCHES && player.position().distanceToSqr(searchedFrom) >= SAME_PLACE_BLOCKS * SAME_PLACE_BLOCKS) {
			PathWalkerClient.LOGGER.info("[aotv] came down {} blocks from the destination: finding the way on from here", String.format("%.1f", left));
			beginFinding(player);
		} else {
			finish(false, String.format("Came down %.1f blocks from the destination", left));
		}
	}

	private void finish(boolean ok, String text) {
		phase = Phase.IDLE;
		leaveTurn();
		putBackHeld();
		finder = null;
		ahead = null;
		way = List.of();
		stops = List.of();
		waiting = false;
		ground = false;
		groundNodes = List.of();
		endedOnWalk = false;
		if (walk != null && !walk.isEmpty() && minecraft.player != null) {
			BlockPos node = walk.get(nearestWalkNode(minecraft.player.position()));
			endedOnWalk = minecraft.player.position().distanceToSqr(node.getX() + 0.5, node.getY(), node.getZ() + 0.5) <= 2.25;
		}
		succeeded = ok;
		result = text;
		status = text;
		PathWalkerClient.LOGGER.info("[aotv] {}: {}", ok ? "done" : "stopped", text + " (" + summary() + ")");
		PathWalkerClient.LOGGER.info("[aotv] clicks: {} air, {} along the ground, {} landing, {} straight up, {} straight down, {} up and over; ended at {}{}, {} from the destination", kinds[0], kinds[1], kinds[2],
			kinds[3], kinds[4], kinds[5], minecraft.player == null ? "?" : at(minecraft.player.position()), endedOnWalk ? " on the walking route" : "",
			minecraft.player == null || goal == null ? "?" : String.format("%.1f", distanceToGoal(minecraft.player)));
		if (ownAudit) {
			ownAudit = false;
			audit.end(ok ? "arrived" : "Stopped".equals(text) || "Paused".equals(text) ? "stopped" : "failed", text, minecraft.player);
		}
		if (minecraft.player != null && !quiet) {
			minecraft.player.sendSystemMessage(net.minecraft.network.chat.Component.literal(com.pathwalker.PathWalkerClient.TAG + "AOTV: " + text + " (" + summary() + ")"));
		}
	}

	/**
	 * The click to make from where the player is now: onto the destination if it can be seen and reached, else the one that
	 * comes out furthest along the route, else (at the route's end) straight down. Null when nothing works.
	 */
	private Aim chooseAim(LocalPlayer player, Vec3 eye) {
		Aim aim = pickAim(player, eye);
		return aim == null ? null : facingOn(player.level(), eye, aim, aimingFrom(player));
	}

	private Aim pickAim(LocalPlayer player, Vec3 eye) {
		Level level = player.level();
		aimMoving = landingAhead != null || !isStanding(player);
		if (ground) {
			return groundAim(player, level, eye);
		}
		Aim landing = landingAim(level, eye);
		if (landing != null) {
			return landing;
		}
		Aim off = takeOffAim(level, eye);
		if (off != null) {
			return off;
		}
		int last = way.size() - 1;
		List<Aim> along = new ArrayList<>();
		// The point on the route exactly one teleport away, where the route leaves the item's reach: the furthest a click can go along it.
		for (int i = Math.min(last - 1, progress + POINTS_AHEAD); i >= progress; i--) {
			Vec3 a = way.get(i);
			Vec3 b = way.get(i + 1);
			double da = a.distanceTo(eye);
			double db = b.distanceTo(eye);
			if (da <= Transmission.range() && db > Transmission.range()) {
				Vec3 target = a.lerp(b, crossing(eye, a, b));
				along.add(tryAim(level, eye, target));
				break;
			}
		}
		Aim furthest = null;
		for (int j = Math.min(last, progress + POINTS_AHEAD); j > progress; j--) {
			Aim one = tryAim(level, eye, way.get(j));
			along.add(one);
			furthest = better(furthest, one);
		}
		for (Aim one : along) {
			furthest = better(furthest, one);
		}
		// And the clicks a person flying along a line makes: the view as it is, with no turn at all, and part of the way
		// round to the furthest. The one taken is the one that gets furthest along the route for the time it takes.
		float[] from = aimingFrom(player);
		along.add(aimFromView(level, eye, from[0], from[1]));
		if (furthest != null) {
			float sweep = Mth.wrapDegrees(furthest.yaw() - from[0]);
			for (float share : PART_TURNS) {
				along.add(aimFromView(level, eye, from[0] + share * sweep, from[1] + share * (furthest.pitch() - from[1])));
			}
		}
		along.replaceAll(one -> one == null ? null : facingOn(level, eye, one, from));
		Aim best = quickest(level, along, from, eye.subtract(0.0, 1.62, 0.0));
		if (best == null) {
			best = cornerCut(level, eye);
		}
		if (best == null || isNearing(eye) && !landsFrom(level, best)) {
			// Nothing along the way works, or what does comes out where the place to land can't then be clicked onto (level
			// with a platform's floor, at the foot of a ledge). A click that sets the landing up is made instead, if there is one.
			Aim upAndOver = approachAim(level, eye);
			// One that only leaves a click down onto the place in hand is for when the click along the way leaves nothing at
			// all. Where that leaves a landing click of some kind, the way is kept to: it mostly lands on the very spot. So it
			// is where the click along the way still comes out more than a click from the place: the landing is set up from
			// there. (Off Galatea's woodland bank, 25 blocks out, the click made for a click down onto the place came out
			// beside a tree, the click down was never there, and the pilot went straight down, 7.7 blocks under the way;
			// along the way, the next click had the landing in hand.)
			boolean shortOfPlace = best != null && target != null
				&& best.arrives().distanceTo(new Vec3(target.getX() + 0.5, target.getY(), target.getZ() + 0.5)) > Transmission.range() + 1.0;
			if (upAndOver != null && !(approachOnlyOver && best != null && (shortOfPlace || landsAtAll(level, best)))) {
				return upAndOver;
			}
		}
		if (best != null) {
			Aim up = upOnTheWayRound(level, player, eye, best);
			return up != null ? up : best;
		}
		boolean standing = landingAhead == null && (isStanding(player) || player.isInWater());
		// At the end of the route with the destination's floor out of sight: straight down, onto whatever is below.
		if (progress >= last - 1 && !standing) {
			Vec3 arrives = Transmission.destination(level, eye, player.getYRot(), 90.0F, Transmission.range());
			// Not into lava or water: neither has anything to collide with, so a floor under it was all that was looked for, and
			// at the Forge the pilot clicked straight down into lava twice. And somewhere: a block down at least (coming down
			// onto a floor, it once clicked with the floor already under its feet, and went nowhere).
			if (arrives != null && !level.getBlockState(BlockPos.containing(arrives.x, arrives.y - 0.5, arrives.z)).getCollisionShape(level, BlockPos.containing(arrives.x, arrives.y - 0.5, arrives.z)).isEmpty()
				&& isSafeToStand(level, arrives) && arrives.y <= eye.y - 1.62 - 1.0) {
				return new Aim(player.getYRot(), 90.0F, arrives, last, true);
			}
		}
		if (!standing) {
			// Nothing along the route works from here, and the player is in the air. With the way above them, a click back up
			// to it first, if one comes out near enough.
			Aim back = backUpToRoute(level, eye);
			if (back != null) {
				return back;
			}
			// Left alone they would fall the whole way while the route was found again. A teleport straight down goes to the
			// ground if it is within reach and 12 blocks nearer it if not; the way is found again once they are standing.
			Aim down = downwards(player, eye);
			if (down != null) {
				return down;
			}
			// With no ground under them (off the edge of an island), straight down is into the void: they go straight up
			// instead, back towards where the route was, a few times at most. (Under the lip of a platform on Galatea the
			// pilot found nothing to click and went down twelve blocks at a time until it was under the world.)
			if (airUpsThisWay < MAX_AIR_UPS && floorUnder(level, eye.x, eye.y - 1.62, eye.z, DOWN_GROUND_BLOCKS) == Double.NEGATIVE_INFINITY) {
				Vec3 arrives = Transmission.destination(level, eye, player.getYRot(), -90.0F, Transmission.range());
				if (arrives != null && arrives.y >= eye.y - 1.62 + ROUND_GAIN_BLOCKS) {
					return new Aim(player.getYRot(), -90.0F, arrives, progress, false, true);
				}
			}
			return null;
		}
		// Standing, with nothing along the route in sight (under a ledge, among trees): straight up for a view of it.
		if (upHops < MAX_UP_HOPS && upHopsThisWay < 1 && (!quiet || isNearDestination(eye))) {
			Vec3 arrives = Transmission.destination(level, eye, player.getYRot(), -90.0F, Transmission.range());
			if (arrives != null && arrives.y >= player.getY() + 4.0) {
				return new Aim(yawRound(player, arrives, progress, true), -90.0F, arrives, progress, false, true);
			}
		}
		return null;
	}

	/** Part-way turns to the furthest click along the way that are weighed too, as shares of the turn. */
	private static final float[] PART_TURNS = {0.35F, 0.65F};
	/** How far from the route's line a click along a straight line of the view may come out, with the route on in sight from there. */
	private static final double LINE_OFF_ROUTE_BLOCKS = 2.2;
	/** Set while a turn is being begun: the view it begins from, which every click weighed for it is a turn from. */
	private float[] planningFrom;

	/**
	 * The view the clicks being weighed are turns from: the one a turn being begun starts from; with a turn under way, the
	 * one it started from (so the click it is on its way to stays the quickest while the view moves towards it, and is
	 * not left for one the view happens to be passing); otherwise the view as it is.
	 */
	private float[] aimingFrom(LocalPlayer player) {
		if (planningFrom != null) {
			return planningFrom;
		}
		if (turn != null) {
			return new float[] {(float) turn.fromYaw(), (float) turn.fromPitch()};
		}
		return new float[] {player.getYRot(), player.getXRot()};
	}

	/**
	 * A click with this view, if it comes out on the route further along: within the route's width of its line, or a little
	 * wider where the route on is in sight from where it comes out.
	 */
	private Aim aimFromView(Level level, Vec3 eye, float yaw, float pitch) {
		if (Math.abs(pitch) > 89.0F) {
			return null;
		}
		Vec3 arrives = steadyArrival(level, eye, yaw, pitch);
		if (arrives == null || isWetAt(level, arrives)) {
			return null;
		}
		Vec3 body = arrives.add(0.0, 0.9, 0.0);
		int index = nearestAhead(body, progress, 2 * POINTS_AHEAD);
		if (index <= progress) {
			return null;
		}
		double off = distanceToRoute(body, index);
		if (off > LINE_OFF_ROUTE_BLOCKS || off > MAX_OFF_ROUTE_BLOCKS && !isLineClear(level, arrives.add(0.0, 1.62, 0.0), way.get(Math.min(way.size() - 1, index + 4)))) {
			return null;
		}
		return new Aim(yaw, pitch, arrives, index, false);
	}

	/**
	 * Of the clicks along the way, the one that gets furthest along the route for the time it takes: blocks along the
	 * route to where it comes out, over the ticks to its click, which are the model's own time for a turn that size (at
	 * the speed of teleport travel) or the item's wait, whichever is longer. Where the way runs straight, no turn at all
	 * wins: the view is kept on the line and the clicks come as fast as the item allows. Where it bends, a turn is made
	 * when what it gains is worth its time. (Taking the furthest click every time, the view turned after nearly every
	 * click, a left after a right as often as not, and a click came every 6.9 ticks where the item allows 4.) Nearly as
	 * quick is as good, and then the smaller turn is taken.
	 */
	private Aim quickest(Level level, List<Aim> aims, float[] from, Vec3 feet) {
		List<Aim> usable = new ArrayList<>();
		List<double[]> rateAndTurn = new ArrayList<>();
		double top = 0.0;
		for (Aim aim : aims) {
			if (aim == null) {
				continue;
			}
			double gain = alongRoute(progress, aim.index());
			// And it goes somewhere: counted with the click after it, a click into a wall a few inches ahead looked as quick as
			// any, the next click doing all the getting on. (One went 0.2 blocks, and the trip came back on itself.)
			if (gain <= 0.0 || aim.arrives().distanceTo(feet) < SHORTEST_CLICK_BLOCKS) {
				continue;
			}
			double size = turnSize(from[0], from[1], aim.yaw(), aim.pitch());
			int ticksTo = Math.max(Transmission.COOLDOWN_TICKS, 1 + Hand.ticksIn(usualMs(size)));
			// With the click after it: the turn from this click's view to the route a teleport further on, from where this
			// one comes out. A click straight down where the way then runs on sideways costs the turn back up as well.
			Vec3 nextEye = aim.arrives().add(0.0, 1.62, 0.0);
			int on = furthestInReach(aim);
			// Within a click of the place to land, the turn after it is the one to land: a click that comes out beside the
			// place, facing past it, costs the turn round to it. (One did on the Dwarven Mines, and the landing turn after
			// it, a hundred degrees round, kept the player standing a second and a half.)
			Vec3 floor = target == null || aim.last() ? null : new Vec3(target.getX() + 0.5, target.getY() + 0.05, target.getZ() + 0.5);
			double nextSize = -1.0;
			if (floor != null && nextEye.distanceTo(floor) <= Transmission.range() - 0.5) {
				Vec3 then = floor.subtract(nextEye);
				nextSize = turnSize(aim.yaw(), aim.pitch(), yawOf(then), pitchOf(then));
				gain += alongRoute(aim.index(), way.size() - 1);
				ticksTo += Math.max(Transmission.COOLDOWN_TICKS, 1 + Hand.ticksIn(usualMs(nextSize)));
			} else if (on > aim.index()) {
				Vec3 then = way.get(on).subtract(nextEye);
				nextSize = turnSize(aim.yaw(), aim.pitch(), yawOf(then), pitchOf(then));
				gain += alongRoute(aim.index(), on);
				ticksTo += Math.max(Transmission.COOLDOWN_TICKS, 1 + Hand.ticksIn(usualMs(nextSize)));
			}
			if (nextSize >= 0.0 && !standsOn(level, aim.arrives())) {
				// Over liquid, the player has to be clear of it until the click after this one, with the hand at its slower time
				// for the turn to it. (Eight blocks over the water off Galatea's northwest shore was far enough for the click
				// itself; the turn after it, a hundred degrees round to the place to land, was not, and the player fell in.)
				double liquid = liquidUnder(level, aim.arrives().x, aim.arrives().y, aim.arrives().z, LIQUID_LOOK_BLOCKS);
				if (aim.arrives().y - fallenAfter(Math.max(Transmission.COOLDOWN_TICKS, 2 + Hand.ticksIn(slowMs(nextSize)))) < liquid + 1.0) {
					continue;
				}
			}
			double rate = gain / ticksTo;
			if (turnAim != null && isSameBlock(aim.arrives(), turnAim.arrives())) {
				// The click the hand is already on its way to: kept unless another is clearly quicker.
				rate /= NEARLY_AS_QUICK;
			}
			// Within a click of the place to land, the click after this one is the landing: one that comes out where it can't
			// be made (under the rim of a platform) is no good, if another click does leave it in hand. (On the way to the
			// Forge one came out five blocks further on than the run before, under the platform's rim, and the pilot could
			// only go straight up and come down again.)
			boolean leaves = floor == null || nextEye.distanceTo(floor) > Transmission.range() - 0.5 || landsAtAll(level, aim);
			usable.add(aim);
			rateAndTurn.add(new double[] {rate, size, leaves ? 1.0 : 0.0});
		}
		boolean anyLeaves = false;
		for (double[] it : rateAndTurn) {
			anyLeaves |= it[2] > 0.0;
		}
		for (double[] it : rateAndTurn) {
			if (it[2] > 0.0 || !anyLeaves) {
				top = Math.max(top, it[0]);
			}
		}
		Aim best = null;
		double bestTurn = Double.POSITIVE_INFINITY;
		for (int i = 0; i < usable.size(); i++) {
			double[] it = rateAndTurn.get(i);
			if (anyLeaves && it[2] <= 0.0) {
				continue;
			}
			if (it[0] >= top * NEARLY_AS_QUICK && it[1] < bestTurn) {
				best = usable.get(i);
				bestTurn = it[1];
			}
		}
		return best;
	}

	/**
	 * Near the destination the block next to the one aimed for is not as good: one block lower is the foot of the ledge
	 * the destination is on. (A click on the way to the Forge came out at the foot of a two-block step, and the pilot went
	 * twelve blocks up to come back down onto it.)
	 */
	private static final double NEXT_BLOCK_GOAL_BLOCKS = 8.0;

	private boolean isNearGoal(Vec3 place, double blocks) {
		return goal != null && place.distanceToSqr(goal.getX() + 0.5, goal.getY(), goal.getZ() + 0.5) < blocks * blocks;
	}

	/**
	 * Whether the player is standing: on the ground, with a floor right under their feet. On the tick a teleport is seen the
	 * game still has them on the ground they left, until its own step for that tick; taken at its word, the pilot planned
	 * from a ledge on Galatea as if standing there when it was in the air beside it, and a long turn as if the player could
	 * not fall during it: they fell more than six blocks.
	 */
	private static boolean isStanding(LocalPlayer player) {
		return player.onGround() && standsOn(player.level(), player.position());
	}

	/** Whether a teleport that comes out here comes out standing: a floor right under the feet. */
	private static boolean standsOn(Level level, Vec3 feet) {
		return floorUnder(level, feet.x, feet.y + 0.1, feet.z, 1) > feet.y - 0.6;
	}

	/** The furthest route point within a teleport of where a click comes out, among the next few; its own when none is (or it is the last). */
	private int furthestInReach(Aim aim) {
		Vec3 nextEye = aim.arrives().add(0.0, 1.62, 0.0);
		int on = aim.index();
		for (int i = aim.index() + 1; !aim.last() && i <= Math.min(way.size() - 1, aim.index() + POINTS_AHEAD); i++) {
			if (way.get(i).distanceTo(nextEye) <= Transmission.range()) {
				on = i;
			}
		}
		return on;
	}

	/** From this steep up or down, a view facing another way can make the same teleport. */
	private static final float STEEP_DEGREES = 55.0F;
	/** Views looked at between a steep click's own and one facing another way, each way. */
	private static final int FACING_STEPS = 6;
	/** How much steeper a view facing another way is let be, a step at a time, to come out in the same block. */
	private static final float STEEPER_STEP_DEGREES = 2.0F;

	/**
	 * A steep click, of all the views that make the same teleport, made with the one the hand gets to and on from
	 * quickest. Looking nearly straight up or down, the view can face almost any way and still come out in the same block,
	 * and which way it faces is all the hand's time: a turn is a move of the mouse, and a quarter turn round while looking
	 * straight up is as long a move as a quarter turn anywhere else. So the view is let face any way between the way it
	 * faces now and the way the route goes on from where the click comes out, a little steeper where it needs to be. Of
	 * those whose turn there and turn on after it take nearly the least of the model's time, the one the player falls
	 * least over is taken: nothing while standing, and in the air less over two middling turns than one long one and one
	 * short, since each click starts the fall afresh. (On Galatea, a click straight up was made facing whatever way its aim
	 * was worked out, and the turn after it spun the view 80 degrees round while it looked straight up: the player fell
	 * nearly ten of the twelve blocks gone up before the next click. A click nearly straight down to land was aimed facing
	 * the other way from the view, and the player fell 13 blocks while the view went round. Then, putting all the turning
	 * before a click straight up, the player fell more than six blocks before it.)
	 */
	private Aim facingOn(Level level, Vec3 eye, Aim aim, float[] from) {
		if (Math.abs(aim.pitch()) < STEEP_DEGREES) {
			return aim;
		}
		int on = furthestInReach(aim);
		float[] next = null;
		// The way on from where it comes out: within a click of the place to land, the landing. (A click nearly straight
		// down near Galatea's northwest shore faced away from the place, and the player fell into the water while the view
		// came round to land.)
		Vec3 nextEye = aim.arrives().add(0.0, 1.62, 0.0);
		Vec3 floor = target == null || aim.last() ? null : new Vec3(target.getX() + 0.5, target.getY() + 0.05, target.getZ() + 0.5);
		Vec3 then = floor != null && nextEye.distanceTo(floor) <= Transmission.range() - 0.5 ? floor.subtract(nextEye) : on > aim.index() ? way.get(on).subtract(nextEye) : null;
		if (then != null && then.horizontalDistanceSqr() > 1.0) {
			next = new float[] {yawOf(then), pitchOf(then)};
		}
		boolean standsAfter = standsOn(level, aim.arrives());
		// Between the way the view faces now and the way on; with no way on in reach, between the aim's and the view's.
		float startYaw = next == null ? aim.yaw() : from[0];
		float sweep = Mth.wrapDegrees((next == null ? from[0] : next[0]) - startYaw);
		float pole = Math.signum(aim.pitch()) * 90.0F;
		List<float[]> views = new ArrayList<>();
		views.add(new float[] {aim.yaw(), aim.pitch()});
		for (int k = 0; k <= FACING_STEPS && Math.abs(sweep) >= 1.0F; k++) {
			float yaw = startYaw + sweep * k / FACING_STEPS;
			for (float pitch = aim.pitch(); ; pitch = Math.abs(pole - pitch) <= STEEPER_STEP_DEGREES ? pole : pitch + Math.signum(pole - pitch) * STEEPER_STEP_DEGREES) {
				Vec3 out = Transmission.destination(level, eye, yaw, pitch, Transmission.range());
				if (out != null && isSameBlock(out, aim.arrives())) {
					views.add(new float[] {yaw, pitch});
					break;
				}
				if (pitch == pole) {
					break;
				}
			}
		}
		double[][] costs = new double[views.size()][];
		double quickest = Double.POSITIVE_INFINITY;
		for (int i = 0; i < views.size(); i++) {
			float[] view = views.get(i);
			double there = usualMs(turnSize(from[0], from[1], view[0], view[1]));
			double onFrom = next == null ? 0.0 : usualMs(turnSize(view[0], view[1], next[0], next[1]));
			double fallThere = aimMoving ? fallenAfter(turnTicks(there)) : 0.0;
			double fallOn = next == null || standsAfter ? 0.0 : fallenAfter(turnTicks(onFrom));
			costs[i] = new double[] {there + onFrom, fallThere + fallOn, Math.max(fallThere, fallOn)};
			quickest = Math.min(quickest, there + onFrom);
		}
		Aim best = aim;
		double[] bestCost = costs[0][0] <= quickest / NEARLY_AS_QUICK ? costs[0] : null;
		for (int i = 1; i < views.size(); i++) {
			float[] view = views.get(i);
			double[] cost = costs[i];
			if (cost[0] > quickest / NEARLY_AS_QUICK || bestCost != null && !(cost[1] < bestCost[1] - 0.25 || cost[1] <= bestCost[1] + 0.25 && cost[0] < bestCost[0])) {
				continue;
			}
			Vec3 out = steadyArrival(level, eye, view[0], view[1]);
			if (out != null && isSameBlock(out, aim.arrives())) {
				best = new Aim(view[0], view[1], out, aim.index(), aim.last(), aim.down(), aim.over(), aim.round());
				bestCost = cost;
			}
		}
		if (bestCost != null && bestCost[2] <= LONGEST_FALL_BLOCKS) {
			return best;
		}
		// The player would fall a long way in one of the two turns, and then click back up what they had fallen: the
		// quickest views put nearly all the turning in one of them. A view that shares it out is taken instead, if one is not
		// much slower, the quickest of those. (Under the overhang at Galatea's northwest shore, a second click straight up
		// was made facing the way the player had come; the turn on after it was 130 degrees, and they fell 7.6 blocks.)
		// Where no view keeps both falls that short (a turn of 150 degrees in all, up a cliff and away from it), the one whose
		// longer fall is shortest, if that is a block shorter at least: two falls of five and a half blocks, not one of eight.
		Aim shared = null;
		double[] sharedCost = null;
		for (int i = 0; i < views.size(); i++) {
			double[] cost = costs[i];
			if (cost[0] > quickest / SHARED_AS_QUICK) {
				continue;
			}
			boolean short1 = cost[2] <= LONGEST_FALL_BLOCKS;
			boolean better = sharedCost == null
				|| (short1 ? sharedCost[2] > LONGEST_FALL_BLOCKS || cost[0] < sharedCost[0] : sharedCost[2] > LONGEST_FALL_BLOCKS && cost[2] < sharedCost[2]);
			if (!better) {
				continue;
			}
			float[] view = views.get(i);
			Vec3 out = i == 0 ? aim.arrives() : steadyArrival(level, eye, view[0], view[1]);
			if (out != null && isSameBlock(out, aim.arrives())) {
				shared = i == 0 ? aim : new Aim(view[0], view[1], out, aim.index(), aim.last(), aim.down(), aim.over(), aim.round());
				sharedCost = cost;
			}
		}
		double bestFall = bestCost != null ? bestCost[2] : costs[0][2];
		return shared != null && (sharedCost[2] <= LONGEST_FALL_BLOCKS || sharedCost[2] <= bestFall - 1.0) ? shared : best;
	}

	/** The furthest the player should fall in either turn about a steep click, at the hand's usual time: under the audit's six with a slow turn to spare. */
	private static final double LONGEST_FALL_BLOCKS = 4.5;
	/** How much slower than the quickest a view that keeps both falls short may be, as a share. */
	private static final double SHARED_AS_QUICK = 0.75;

	/** Ticks from a click to the next after a turn of the model's usual time: the item's wait at least. */
	private static int turnTicks(double ms) {
		return Math.max(Transmission.COOLDOWN_TICKS, 1 + Hand.ticksIn(ms));
	}

	/** The shortest click along the way, in blocks from where the player is. */
	private static final double SHORTEST_CLICK_BLOCKS = 4.0;

	/** Within this share of the quickest, a click is as quick. */
	private static final double NEARLY_AS_QUICK = 0.95;

	/** Blocks along the route from one of its points to another further on. */
	private double alongRoute(int from, int to) {
		double length = 0.0;
		for (int i = Math.max(0, from); i < Math.min(to, way.size() - 1); i++) {
			length += way.get(i).distanceTo(way.get(i + 1));
		}
		return length;
	}

	/** A click straight up is worth making on the way round when the hand can make it this many ticks sooner than the click along the way. */
	private static final int LONG_TURN_TICKS = 6;
	/** A click straight up on the way round gains at least this much height. */
	private static final double ROUND_GAIN_BLOCKS = 6.0;
	/** The click the hand is on its way to is one straight up on the way round. */
	private boolean roundMark;

	/**
	 * Straight up, on the way round to the next click. Where the way climbs and then turns (up a cliff face and over its
	 * top), the click along it can be half a turn of the view away: three quarters of a second of the hand, in which the
	 * player falls ten blocks, back down what the last click climbed. (At the foot of a cliff on Galatea the pilot went
	 * up eleven, fell ten, went up to four above where it had been, fell seven, and only then got over the top.) A player
	 * climbing keeps climbing while they turn: straight up is the same click whichever way the view faces, so the hand
	 * only tips the view up to it, a short turn of its own with its own click, and turns to the click along the way
	 * from there. It is only made where it stays with the way: coming out within a corner's cut of it, further along
	 * it, with the way beyond in sight from there.
	 */
	private Aim upOnTheWayRound(Level level, LocalPlayer player, Vec3 eye, Aim next) {
		// Whether there is anything under the feet is looked at, not asked of the game: on the tick after a teleport made
		// from standing it still says the player is standing, and that is the very tick this is decided on.
		boolean falling = landingAhead != null || !player.isInWater() && level.noCollision(player, player.getBoundingBox().move(0.0, -0.05, 0.0));
		if (!falling || next.last() || next.over() || next.down() || isNearing(eye)) {
			return null;
		}
		// Worth it when the hand can have tipped the view straight up a good deal sooner than it can have turned to the
		// click along the way: how long each turn takes is the model's own time for a turn of that size. Once the hand is
		// on its way to this click it is made.
		int along = Hand.ticksIn(usualMs(turnSize(player.getYRot(), player.getXRot(), next.yaw(), next.pitch())));
		int up = Math.max(Math.max(0, itemReadyAt - ticks), Hand.ticksIn(usualMs(Math.abs(-90.0F - player.getXRot()))));
		if (!roundMark && along - up <= LONG_TURN_TICKS) {
			return null;
		}
		// Straight up is the same click whichever way the view faces: the view is only tipped up, not turned.
		Vec3 arrives = steadyArrival(level, eye, player.getYRot(), -90.0F);
		if (arrives == null || arrives.y < eye.y - 1.62 + ROUND_GAIN_BLOCKS || isWetAt(level, arrives)) {
			return null;
		}
		int last = way.size() - 1;
		Vec3 body = arrives.add(0.0, 0.9, 0.0);
		int index = nearestAhead(body, progress, 2 * POINTS_AHEAD);
		if (index <= progress + 1 || distanceToRoute(body, index) > CUT_BLOCKS || !isLineClear(level, arrives.add(0.0, 1.62, 0.0), way.get(Math.min(last, index + 4)))) {
			return null;
		}
		return new Aim(yawRound(player, arrives, index, false), -90.0F, arrives, index, false, false, false, true);
	}

	/** A click straight up takes the view round with it by at least as much as the hand turns in this many ticks. */
	private static final int ROUND_SHARE_TICKS = 9;
	/** The way has to lead this far to one side of a click straight up before it says which way the view goes on from there. */
	private static final double ONWARD_BLOCKS = 3.0;

	/**
	 * The yaw a click straight up is made at. Straight up is the same click whichever way the view faces, and the click
	 * after it is often a long way round: up a cliff face and back over its top is half a turn. Left facing the way it
	 * came, the view had the whole of that turn to make after the click, the best part of a second at the hand's own
	 * pace, falling all the while (on Galatea, 7.6 blocks back down what the click had just climbed). A player turns as
	 * they climb. So the view is taken round towards where the way leads on from where the click comes out: all the
	 * way when the player is standing, where turning costs nothing, and in the air by half of what is left, or by as
	 * much as the hand turns in about the time it takes to tip the view up, whichever is more. The rest is left for the
	 * click after, or for the next click straight up.
	 */
	private float yawRound(LocalPlayer player, Vec3 arrives, int index, boolean standing) {
		float view = player.getYRot();
		// Where the click after it goes: as far along the way as a click from where this one comes out reaches. (Judged
		// by the first point a few blocks out, it was the top of the cliff face the way climbs: on Galatea that faced 86
		// degrees away from the click that came next, and the turn to it took long enough to fall six blocks.)
		Vec3 eye = arrives.add(0.0, 1.62, 0.0);
		Vec3 onward = null;
		for (int i = Math.max(0, index); i <= Math.min(way.size() - 1, index + 3 * POINTS_AHEAD); i++) {
			Vec3 point = way.get(i);
			if (point.distanceTo(eye) > Transmission.range()) {
				if (onward != null) {
					break;
				}
				continue;
			}
			double dx = point.x - arrives.x;
			double dz = point.z - arrives.z;
			if (dx * dx + dz * dz >= ONWARD_BLOCKS * ONWARD_BLOCKS) {
				onward = point;
			}
		}
		if (onward == null) {
			return view;
		}
		return view + shareOf(Mth.wrapDegrees(yawOf(new Vec3(onward.x - arrives.x, 0.0, onward.z - arrives.z)) - view), Math.abs(-90.0F - player.getXRot()), standing);
	}

	/** How much of a turn of the view to one side is made on the way to a click straight up or down, this far off in pitch (yawRound). */
	private float shareOf(float sweep, double tip, boolean standing) {
		double all = Math.abs(sweep);
		if (standing) {
			return sweep;
		}
		double least = all;
		while (least > 0.0 && 1 + Hand.ticksIn(usualMs(Math.hypot(least, tip))) > ROUND_SHARE_TICKS) {
			least -= 5.0;
		}
		return (float) (Math.signum(sweep) * Math.min(all, Math.max(all / 2.0, Math.max(0.0, least))));
	}

	/**
	 * The cubes of open air the destination's own floor can be clicked onto from: where a click from the destination comes
	 * out, kept when a click back from the middle of that cube lands on the destination. Empty until the world round the
	 * destination is loaded.
	 */
	private List<Vec3> landingPlaces(Level level) {
		if (goal.equals(landingFor)) {
			return landingCubes;
		}
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if (!level.getChunkSource().hasChunk((goal.getX() >> 4) + dx, (goal.getZ() >> 4) + dz)) {
					return List.of();
				}
			}
		}
		List<Vec3> places = new ArrayList<>();
		if (canStandAt(level, goal)) {
			boolean was = aimMoving;
			// Judged as for a click made on the move: the eye will not be exactly in the middle of the cube.
			aimMoving = true;
			for (Aim click : clicksFrom(level, new Vec3(goal.getX() + 0.5, goal.getY() + 1.62, goal.getZ() + 0.5), NO_CUBE)) {
				Vec3 middle = new Vec3((Math.floorDiv(Mth.floor(click.arrives().x), AirSpace.CELL) + 0.5) * AirSpace.CELL,
					(Math.floorDiv(Mth.floor(click.arrives().y + 0.9), AirSpace.CELL) + 0.5) * AirSpace.CELL, (Math.floorDiv(Mth.floor(click.arrives().z), AirSpace.CELL) + 0.5) * AirSpace.CELL);
				if (aimOnto(level, middle, goal, 0, true) != null) {
					places.add(middle);
				}
			}
			aimMoving = was;
		}
		landingFor = goal;
		landingCubes = places;
		return places;
	}

	/**
	 * The click that begins a way which starts a click away from the player: into the cube of open air it starts in. Null
	 * once that click has been made, when the way begins at the player, or when nothing from this eye comes out there.
	 */
	private Aim takeOffAim(Level level, Vec3 eye) {
		if (takeOffCube == NO_CUBE) {
			return null;
		}
		if (teleports != takeOffTeleports) {
			takeOffCube = NO_CUBE;
			takeOff = null;
			return null;
		}
		if (takeOffEye == null || eye.distanceToSqr(takeOffEye) > 1.0E-4) {
			takeOffEye = eye;
			takeOff = null;
			double nearest = Double.POSITIVE_INFINITY;
			Vec3 start = way.get(0);
			for (Aim click : clicksFrom(level, eye, takeOffCube)) {
				double off = click.arrives().distanceToSqr(start.x, start.y - 0.9, start.z);
				if (off < nearest) {
					nearest = off;
					takeOff = click;
				}
			}
		}
		return takeOff;
	}

	/**
	 * The clicks from this eye that come out in open air, one for each cube of it (or, given a cube, every one that comes
	 * out in that cube): the view turned all the way round, from straight up to a little below level, ten degrees at a
	 * time. Only clicks that don't hang on a hair, and that go at least four blocks.
	 */
	private List<Aim> clicksFrom(Level level, Vec3 eye, long onlyCube) {
		List<Aim> clicks = new ArrayList<>();
		java.util.Set<Long> blocks = new java.util.HashSet<>();
		java.util.Set<Long> cubes = new java.util.HashSet<>();
		// The search under way has looked at the air already; with none under way (in flight), it is looked at afresh.
		AirSpace space = onlyCube == NO_CUBE && finder != null ? null : new AirSpace(level);
		for (int ring = 0; ring <= 12; ring++) {
			float pitch = -90.0F + ring * 10.0F;
			int around = ring == 0 ? 1 : Math.max(6, (int) Math.round(36.0 * Math.cos(Math.toRadians(pitch))));
			for (int k = 0; k < around; k++) {
				float yaw = (k + (ring % 2) * 0.5F) * 360.0F / around;
				Vec3 arrives = Transmission.destination(level, eye, yaw, pitch, Transmission.range());
				if (arrives == null || arrives.distanceToSqr(eye.x, eye.y - 1.62, eye.z) < 16.0 || !blocks.add(BlockPos.containing(arrives.x, arrives.y + 0.1, arrives.z).asLong())) {
					continue;
				}
				Vec3 body = arrives.add(0.0, 0.9, 0.0);
				long cube = AirSpace.keyAt(body.x, body.y, body.z);
				boolean open = space != null ? space.isOpenAt(body.x, body.y, body.z) : finder.isOpenAt(body);
				if (onlyCube == NO_CUBE ? cubes.contains(cube) || !open : cube != onlyCube || !open) {
					continue;
				}
				Vec3 steady = steadyArrival(level, eye, yaw, pitch);
				if (steady == null || steady.distanceToSqr(arrives) > 1.0E-6) {
					continue;
				}
				cubes.add(cube);
				clicks.add(new Aim(yaw, pitch, arrives, 0, false));
			}
		}
		return clicks;
	}

	/**
	 * The click that sets the player down at the destination: onto its own floor if that is within reach and in sight, and
	 * otherwise onto the nearest floor within LANDING_REACH blocks of it that is. A destination under a roof edge, beside a
	 * wall or on a block the line of sight can't reach from above has no click of its own; its neighbour usually has.
	 */
	private Aim landingAim(Level level, Vec3 eye) {
		double reach = Transmission.range() - 0.5;
		BlockPos goal = target;
		if (goal == null || eye.distanceToSqr(goal.getX() + 0.5, goal.getY(), goal.getZ() + 0.5) > (reach + LANDING_REACH) * (reach + LANDING_REACH)) {
			return null;
		}
		Aim best = null;
		double bestSquared = Double.POSITIVE_INFINITY;
		for (int dx = -LANDING_REACH; dx <= LANDING_REACH; dx++) {
			for (int dz = -LANDING_REACH; dz <= LANDING_REACH; dz++) {
				for (int dy = -1; dy <= 1; dy++) {
					double squared = dx * dx + dy * dy + dz * dz;
					if (squared >= bestSquared) {
						continue;
					}
					BlockPos feet = goal.offset(dx, dy, dz);
					// Somewhere to stand: a floor under the feet, room for the body, nothing harmful.
					if (level.getBlockState(feet.below()).getCollisionShape(level, feet.below()).isEmpty() || !level.getFluidState(feet).isEmpty()
						|| !level.getBlockState(feet).getCollisionShape(level, feet).isEmpty() || !level.getBlockState(feet.above()).getCollisionShape(level, feet.above()).isEmpty()
						|| com.pathwalker.navigation.WorldScanner.isHazard(level.getBlockState(feet.below()))) {
						continue;
					}
					Vec3 toFloor = new Vec3(feet.getX() + 0.5 - eye.x, feet.getY() + 0.05 - eye.y, feet.getZ() + 0.5 - eye.z);
					if (toFloor.lengthSqr() > reach * reach || toFloor.lengthSqr() < 2.25) {
						continue;
					}
					float yaw = yawOf(toFloor);
					float pitch = pitchOf(toFloor);
					Vec3 arrives = steadyArrival(level, eye, yaw, pitch);
					if (arrives != null && Mth.floor(arrives.x) == feet.getX() && Mth.floor(arrives.z) == feet.getZ() && Math.abs(arrives.y - feet.getY()) < 0.01) {
						best = new Aim(yaw, pitch, arrives, way.size() - 1, true);
						bestSquared = squared;
					}
				}
			}
		}
		return best;
	}

	private boolean isNearDestination(Vec3 eye) {
		double dx = goal.getX() + 0.5 - eye.x;
		double dz = goal.getZ() + 0.5 - eye.z;
		return target != null && target.equals(goal) && dx * dx + dz * dz <= NEAR_DESTINATION_BLOCKS * NEAR_DESTINATION_BLOCKS;
	}

	/** How far from the way a click across a corner may come out. */
	private static final double CUT_BLOCKS = 5.0;

	/**
	 * A click across the inside of a corner. Where the way turns, the line of sight to the way beyond the turn often
	 * clips the corner itself, and a click at anything short of the turn runs on past it; with neither, the pilot used to
	 * drop straight down and start again from the ground, which looked like a fall. A player cuts the corner: clicks
	 * into the open space inside the bend, from where the way on can be seen. So: towards a point further along the way,
	 * coming out within a few blocks of the way, with a clear line from there to the way further on still.
	 */
	private Aim cornerCut(Level level, Vec3 eye) {
		int last = way.size() - 1;
		for (int j = Math.min(last, progress + 2 * POINTS_AHEAD); j > progress + 2; j--) {
			Vec3 to = way.get(j).subtract(eye);
			if (to.lengthSqr() < 16.0) {
				continue;
			}
			float yaw = yawOf(to);
			float pitch = pitchOf(to);
			Vec3 arrives = steadyArrival(level, eye, yaw, pitch);
			if (arrives == null || isWetAt(level, arrives)) {
				continue;
			}
			Vec3 body = arrives.add(0.0, 0.9, 0.0);
			int index = nearestAhead(body, progress, 2 * POINTS_AHEAD);
			if (index <= progress + 1 || distanceToRoute(body, index) > CUT_BLOCKS) {
				continue;
			}
			if (!isLineClear(level, arrives.add(0.0, 1.62, 0.0), way.get(Math.min(last, index + 4)))) {
				continue;
			}
			return new Aim(yaw, pitch, arrives, index, false);
		}
		return null;
	}

	private static boolean isLineClear(Level level, Vec3 from, Vec3 to) {
		Vec3 along = to.subtract(from);
		int steps = Math.max(1, (int) Math.ceil(along.length() / 0.2));
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		long lastBlock = Long.MIN_VALUE;
		for (int i = 0; i <= steps; i++) {
			Vec3 p = from.add(along.scale((double) i / steps));
			pos.set(Mth.floor(p.x), Mth.floor(p.y), Mth.floor(p.z));
			if (pos.asLong() == lastBlock) {
				continue;
			}
			lastBlock = pos.asLong();
			if (!level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()) {
				return false;
			}
		}
		return true;
	}

	private static final double[] OVER_HEIGHTS = {0.6, 1.4, 2.4, 3.4};

	/**
	 * A click that comes out over the walking route: up to three blocks above one of its blocks, or the block beside
	 * one, with nothing in between, further along than the player is.
	 */
	private Aim aimOver(Level level, Vec3 eye) {
		int last = way.size() - 1;
		for (int j = Math.min(last, progress + GROUND_POINTS_AHEAD); j >= progress + MIN_GROUND_GAIN; j--) {
			BlockPos node = groundNodes.get(j);
			for (double height : OVER_HEIGHTS) {
				Vec3 to = new Vec3(node.getX() + 0.5 - eye.x, node.getY() + height - eye.y, node.getZ() + 0.5 - eye.z);
				if (to.lengthSqr() < 9.0 || to.lengthSqr() > 196.0) {
					continue;
				}
				float yaw = yawOf(to);
				float pitch = pitchOf(to);
				Vec3 arrives = Transmission.destination(level, eye, yaw, pitch, Transmission.range());
				if (arrives == null) {
					continue;
				}
				int under = nodeUnder(level, arrives);
				if (under >= progress + MIN_GROUND_GAIN && isOverRouteWhenNudged(level, eye, yaw, pitch)) {
					return new Aim(yaw, pitch, arrives, under, false);
				}
			}
		}
		return null;
	}

	/**
	 * Whether a click still comes out over the route ahead with the view a hair to either side, above or below. Up a
	 * stair a hair decides which step stops the click, and any step further on will do: it needn't be the same one.
	 */
	private boolean isOverRouteWhenNudged(Level level, Vec3 eye, float yaw, float pitch) {
		for (int i = 0; i < 4; i++) {
			Vec3 other = Transmission.destination(level, eye, i == 0 ? yaw + NUDGE_DEGREES : i == 1 ? yaw - NUDGE_DEGREES : yaw,
				Mth.clamp(i == 2 ? pitch + NUDGE_DEGREES : i == 3 ? pitch - NUDGE_DEGREES : pitch, -90.0F, 90.0F), Transmission.range());
			if (other == null || nodeUnder(level, other) <= progress) {
				return false;
			}
		}
		return true;
	}

	/** The block of the walking route a player arriving here comes down on or beside, or -1: within three blocks below, nothing in between. */
	private int nodeUnder(Level level, Vec3 arrives) {
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(Mth.floor(arrives.x), Mth.floor(arrives.y + 0.01), Mth.floor(arrives.z));
		for (int fall = 0; fall <= 3; fall++) {
			if (canStandAt(level, pos)) {
				for (int k = Math.min(way.size() - 1, progress + GROUND_POINTS_AHEAD + 8); k > progress; k--) {
					BlockPos node = groundNodes.get(k);
					if (Math.abs(node.getX() - pos.getX()) <= 1 && Math.abs(node.getZ() - pos.getZ()) <= 1 && Math.abs(node.getY() - pos.getY()) <= 1) {
						return k;
					}
				}
				return -1;
			}
			if (!level.getBlockState(pos).getCollisionShape(level, pos).isEmpty() || !level.getFluidState(pos).isEmpty()) {
				return -1;
			}
			pos.move(0, -1, 0);
		}
		return -1;
	}

	/** For the log, on a leg along the walking route: where a click at each block ahead would come out, at each height it is tried at. */
	private String consideredOnGround(Level level, Vec3 eye) {
		StringBuilder text = new StringBuilder();
		int last = way.size() - 1;
		for (int j = Math.min(last, progress + GROUND_POINTS_AHEAD); j >= progress + MIN_GROUND_GAIN && text.length() < 1300; j -= 3) {
			BlockPos node = groundNodes.get(j);
			text.append(String.format(" [block %d at %s%s:", j, node.toShortString(), canStandAt(level, node) ? "" : " (no standing there)"));
			for (double height : new double[] {0.02, 1.4, 2.4}) {
				Vec3 to = new Vec3(node.getX() + 0.5 - eye.x, node.getY() + height - eye.y, node.getZ() + 0.5 - eye.z);
				if (height == 0.02) {
					text.append(String.format(" %.1f away;", to.length()));
				}
				Vec3 arrives = Transmission.destination(level, eye, yawOf(to), pitchOf(to), Transmission.range());
				text.append(String.format(" +%.1f ", height)).append(arrives == null ? "blocked at once" : "out at " + at(arrives) + (nodeUnder(level, arrives) < 0 ? " off the route" : " over block " + nodeUnder(level, arrives)));
			}
			text.append("]");
		}
		return text.toString();
	}

	/** For the log: what each click that was looked at would have done, and so why none of them was taken. */
	private String considered(Level level, Vec3 eye) {
		StringBuilder text = new StringBuilder();
		int last = way.size() - 1;
		for (int j = Math.min(last, progress + 2 * POINTS_AHEAD); j > progress && text.length() < 1100; j -= 2) {
			Vec3 to = way.get(j).subtract(eye);
			float yaw = yawOf(to);
			float pitch = pitchOf(to);
			Vec3 arrives = Transmission.destination(level, eye, yaw, pitch, Transmission.range());
			text.append(String.format(" [point %d, %.1f away: ", j, to.length()));
			if (arrives == null) {
				text.append("blocked at once]");
				continue;
			}
			Vec3 body = arrives.add(0.0, 0.9, 0.0);
			int index = nearestAhead(body, progress, 2 * POINTS_AHEAD);
			text.append(String.format("out at %s after %.1f, %.1f off the way at point %d%s%s]", at(arrives), arrives.distanceTo(eye.subtract(0.0, 1.62, 0.0)), distanceToRoute(body, index), index,
				steadyArrival(level, eye, yaw, pitch) == null ? ", not steady" : "",
				isLineClear(level, arrives.add(0.0, 1.62, 0.0), way.get(Math.min(last, index + 4))) ? "" : ", no view on from there"));
		}
		return text.toString();
	}

	/**
	 * The click for a leg along the walking route: onto the furthest block of the route ahead that a click can be put down on
	 * exactly. Nothing is clicked that would come out anywhere else, so there is no running past a corner or into a wall:
	 * round a bend the furthest block in sight is the one at the bend. Made standing, the way a player does it in a tunnel.
	 */
	private Aim groundAim(LocalPlayer player, Level level, Vec3 eye) {
		Aim landing = landingAim(level, eye);
		if (landing != null) {
			return landing;
		}
		if (!isStanding(player)) {
			// Up in the air after going straight up for a look at the destination, and it still can't be clicked: back down.
			return upHops > 0 ? downwards(player, eye) : null;
		}
		int last = way.size() - 1;
		Aim onto = null;
		for (int j = Math.min(last, progress + GROUND_POINTS_AHEAD); j >= progress + MIN_GROUND_GAIN && onto == null; j--) {
			onto = aimOnto(level, eye, groundNodes.get(j), j, j == last && target != null);
		}
		// Where the route climbs, the floor ahead is above the eye and can't be aimed at. Then the click goes over the
		// route instead, and the player drops the last block or two onto it.
		Aim over = onto != null && onto.index() >= progress + 8 ? null : aimOver(level, eye);
		if (over != null && (onto == null || over.index() > onto.index() + 3)) {
			return over;
		}
		if (onto != null) {
			return onto;
		}
		Aim upAndOver = approachAim(level, eye);
		if (upAndOver != null) {
			return upAndOver;
		}
		// Close to the destination with no click onto it or towards it (it is up on a ledge, or round a corner): straight up,
		// and then down onto it from above, which is how a player with the item gets onto a ledge. Once.
		if (target != null && upHops < 1) {
			double dx = target.getX() + 0.5 - eye.x;
			double dz = target.getZ() + 0.5 - eye.z;
			if (dx * dx + dz * dz <= NEAR_DESTINATION_BLOCKS * NEAR_DESTINATION_BLOCKS) {
				Vec3 arrives = Transmission.destination(level, eye, player.getYRot(), -90.0F, Transmission.range());
				if (arrives != null && arrives.y >= player.getY() + 4.0) {
					// The click after this one is down onto the place: the view is turned to face it on the way up.
					float facing = dx * dx + dz * dz >= 1.0 ? player.getYRot() + Mth.wrapDegrees(yawOf(new Vec3(dx, 0.0, dz)) - player.getYRot()) : player.getYRot();
					return new Aim(facing, -90.0F, arrives, progress, false, true);
				}
			}
		}
		return null;
	}

	private static final double NEAR_DESTINATION_BLOCKS = 9.0;

	/**
	 * A click that comes out standing in exactly this block, or null. Aimed at its floor, which stops the teleport there;
	 * failing that at the middle and the top of the space above it, which works where something stands behind it (the next
	 * step of a stair, the wall at a bend).
	 */
	private Aim aimOnto(Level level, Vec3 eye, BlockPos feet, int index, boolean last) {
		if (!canStandAt(level, feet)) {
			return null;
		}
		for (double height : AIM_HEIGHTS) {
			Vec3 to = new Vec3(feet.getX() + 0.5 - eye.x, feet.getY() + height - eye.y, feet.getZ() + 0.5 - eye.z);
			double squared = to.lengthSqr();
			if (squared > (Transmission.range() - 0.3) * (Transmission.range() - 0.3) || squared < 6.25) {
				continue;
			}
			float yaw = yawOf(to);
			float pitch = pitchOf(to);
			Vec3 arrives = steadyArrival(level, eye, yaw, pitch);
			if (arrives != null && Mth.floor(arrives.x) == feet.getX() && Mth.floor(arrives.z) == feet.getZ() && Math.abs(arrives.y - feet.getY()) < 0.01) {
				return new Aim(yaw, pitch, arrives, index, last);
			}
		}
		return null;
	}

	private static final double[] AIM_HEIGHTS = {0.02, 0.9, 1.5};

	/**
	 * A click back up to the way, for when the player has fallen below it and nothing along it can be clicked: of the views
	 * at the points ahead and a little above each, the one that comes out furthest along it, within BACK_OFF_ROUTE_BLOCKS
	 * of it, clear of liquid and with the way on in sight from there. Null when the way isn't above the player.
	 *
	 * The clicks along the way have to come out within MAX_OFF_ROUTE_BLOCKS of it. On Galatea's woodland bank the way
	 * passed over a tree; the player came out of a click a little under it and fell into the top of the tree, and from
	 * there every click at the way ahead went into the leaves at once. One click up came out over the tree 4.7 blocks from
	 * the way, too far for a click along it, and the pilot went straight down onto the ground instead, nine blocks under
	 * the way, and climbed back.
	 */
	private Aim backUpToRoute(Level level, Vec3 eye) {
		int last = way.size() - 1;
		double body = eye.y - 1.62 + 0.9;
		if (ground || way.get(Math.min(last, progress + 2)).y < body + 1.0) {
			return null;
		}
		Aim best = null;
		double bestOff = Double.POSITIVE_INFINITY;
		for (int j = Math.min(last, progress + 2 * POINTS_AHEAD); j > progress; j--) {
			Vec3 to = way.get(j).subtract(eye);
			if (to.lengthSqr() < 1.0) {
				continue;
			}
			float yaw = yawOf(to);
			for (float up : BACK_UP_DEGREES) {
				float pitch = Math.max(-90.0F, pitchOf(to) - up);
				Vec3 arrives = steadyArrival(level, eye, yaw, pitch);
				if (arrives == null || arrives.distanceTo(eye.subtract(0.0, 1.62, 0.0)) < SHORTEST_CLICK_BLOCKS || isWetAt(level, arrives)) {
					continue;
				}
				Vec3 at = arrives.add(0.0, 0.9, 0.0);
				int index = nearestAhead(at, progress, 2 * POINTS_AHEAD);
				double off = distanceToRoute(at, index);
				if (index <= progress || off > BACK_OFF_ROUTE_BLOCKS || !isLineClear(level, arrives.add(0.0, 1.62, 0.0), way.get(Math.min(last, index + 4)))) {
					continue;
				}
				if (best == null || index > best.index() || index == best.index() && off < bestOff) {
					best = new Aim(yaw, pitch, arrives, index, false);
					bestOff = off;
				}
			}
		}
		if (best != null) {
			PathWalkerClient.LOGGER.info("[aotv] nothing along the way can be clicked from {}, and the way is above: back up to it, out at {}, {} off the way at point {}", at(eye.subtract(0.0, 1.62, 0.0)),
				at(best.arrives()), String.format("%.1f", bestOff), best.index());
		}
		return best;
	}

	/** How far above the line to a point of the way a click back up to it is tried, in degrees. */
	private static final float[] BACK_UP_DEGREES = {0.0F, 8.0F, 16.0F, 30.0F};
	/** How far from the way a click back up to it may come out: well inside the audit's 5.5 for a landing. */
	private static final double BACK_OFF_ROUTE_BLOCKS = 4.0;

	/** A teleport straight down: onto the ground if it is within reach, and as far towards it as the item goes if not. Null over a hazard or liquid. */
	private Aim downwards(LocalPlayer player, Vec3 eye) {
		Level level = player.level();
		Vec3 arrives = Transmission.destination(level, eye, player.getYRot(), 90.0F, Transmission.range());
		if (arrives == null || arrives.y > eye.y - player.getEyeHeight() - 2.0) {
			return null;
		}
		if (floorUnder(level, arrives.x, arrives.y + 0.1, arrives.z, DOWN_GROUND_BLOCKS) == Double.NEGATIVE_INFINITY) {
			// No ground under it within reach of a few more clicks: off the edge of the island, over the void.
			return null;
		}
		if (!isSafeToStand(level, arrives)) {
			return null;
		}
		return new Aim(player.getYRot(), 90.0F, arrives, progress, false, true);
	}

	/**
	 * Whether a click that comes out here puts the player in liquid, or over it closer than they fall before the next click:
	 * liquid where the feet or the head come out, or its top less than this many blocks under the feet with no floor between.
	 * (A click along the way came out two blocks over the lava beside the Forge's platform, and the player was in it before
	 * the next click; only the block it came out in was looked at.)
	 */
	private static boolean isWetAt(Level level, Vec3 arrives) {
		return !level.getFluidState(BlockPos.containing(arrives.x, arrives.y + 0.1, arrives.z)).isEmpty()
			|| !level.getFluidState(BlockPos.containing(arrives.x, arrives.y + 1.1, arrives.z)).isEmpty()
			|| arrives.y - liquidUnder(level, arrives.x, arrives.y, arrives.z, (int) Math.ceil(LIQUID_CLEARANCE_BLOCKS) + 1) < LIQUID_CLEARANCE_BLOCKS;
	}

	/** How far over liquid a click along the way has to come out: what the player falls in the item's wait and a short turn. */
	private static final double LIQUID_CLEARANCE_BLOCKS = 3.0;
	/** How far down liquid is looked for under a click, against the fall in the turn after it: the most that turn's fall comes to. */
	private static final int LIQUID_LOOK_BLOCKS = 16;

	/** No liquid where the feet or the head come out, nor under the feet, and nothing underfoot that hurts. */
	private static boolean isSafeToStand(Level level, Vec3 arrives) {
		BlockPos feet = BlockPos.containing(arrives.x, arrives.y + 0.1, arrives.z);
		return level.getFluidState(feet).isEmpty() && level.getFluidState(feet.above()).isEmpty() && level.getFluidState(feet.below()).isEmpty()
			&& !com.pathwalker.navigation.WorldScanner.isHazard(level.getBlockState(feet.below()));
	}

	private double distanceToGoal(LocalPlayer player) {
		double dx = goal.getX() + 0.5 - player.getX();
		double dy = goal.getY() - player.getY();
		double dz = goal.getZ() + 0.5 - player.getZ();
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}

	private Aim better(Aim best, Aim other) {
		return other != null && (best == null || other.index() > best.index()) ? other : best;
	}

	/** A click aimed at this point: where it would come out, if that is clear of liquid, on the route and further along it than the player is. */
	private Aim tryAim(Level level, Vec3 eye, Vec3 target) {
		Vec3 way = target.subtract(eye);
		if (way.lengthSqr() < 4.0) {
			return null;
		}
		float pitch = pitchOf(way);
		for (float aside : ASIDE_DEGREES) {
			float yaw = yawOf(way) + aside;
			Vec3 arrives = steadyArrival(level, eye, yaw, pitch);
			if (arrives == null || isWetAt(level, arrives)) {
				continue;
			}
			Vec3 body = arrives.add(0.0, 0.9, 0.0);
			int index = nearestAhead(body, progress, 2 * POINTS_AHEAD);
			if (index <= progress || distanceToRoute(body, index) > MAX_OFF_ROUTE_BLOCKS) {
				continue;
			}
			return new Aim(yaw, pitch, arrives, index, false);
		}
		return null;
	}

	/**
	 * Looking ahead. A way that doesn't end at the destination (it stops at the edge of the loaded world, or runs to a
	 * place on the walking route) used to be flown to its end: there the player landed, stood while the way on was found,
	 * and often had to go back round, because the place the first way ended was never chosen with the rest of the trip in
	 * mind (to the Forge it ended on the ledge above it, with the way down thirty blocks back). Now the way on is looked
	 * for while the first is being flown, from a place further along it, as soon as the world at the destination is
	 * loaded. When it is found the two are joined ahead of the player, with the corner between them cut, and the player
	 * never lands in between.
	 */
	private AirPathfinder ahead;
	/** The route point the way on is being looked for from. */
	private int aheadFrom;
	/** Where the player was when it was last looked for: after one that found nothing, not again until some way on. */
	private Vec3 aheadTriedAt;
	private long aheadNanos;
	private int aheadTicks;
	/** Whether the way in force ends at the destination; one that doesn't is looked ahead from. */
	private boolean wayEndsAtGoal;
	/** How much of a tick the look ahead may take: the player is flying, so less than a search made standing. */
	private static final long AHEAD_NANOS = 8_000_000L;
	/** How many route points ahead of the player the way on is looked for from. */
	private static final int AHEAD_POINTS = 48;
	/** The way is only changed beyond what a click now being worked out could be aimed at: this many points ahead. */
	private static final int AHEAD_JOIN_POINTS = 2 * POINTS_AHEAD + 2;
	private static final double AHEAD_AGAIN_BLOCKS = 36.0;
	/**
	 * Carrying the way further. With the destination in world that isn't loaded yet (further than the server's view
	 * distance), the way only goes as far as the loaded world does, and the world beyond loads as the player flies on.
	 * So it is looked ahead from every so often all the same: the search stops where the loaded world does, and when it
	 * ends a good deal nearer the destination than the way in force, that is joined on, as the way to the destination
	 * itself is once that is loaded. Waiting for the destination to load first, the way ran out before it did on a trip
	 * of 290 blocks on a server: the player came down at its end, stood, and set off again from there on a new way.
	 */
	private boolean aheadFurther;
	/** Carrying the way further is looked ahead from this often: each time some new world has loaded ahead. */
	private static final double FURTHER_AGAIN_BLOCKS = 24.0;
	/** A way carried further is joined on when it ends this much nearer the destination than the way in force. */
	private static final double FURTHER_GAIN_BLOCKS = 16.0;

	private void lookAhead(LocalPlayer player) {
		if (ground || wayEndsAtGoal || previewOnly || way.size() < 2) {
			ahead = null;
			return;
		}
		Level level = player.level();
		int last = way.size() - 1;
		if (ahead == null) {
			boolean goalLoaded = level.getChunkSource().hasChunk(goal.getX() >> 4, goal.getZ() >> 4);
			// Carried further, it is first looked for some way on from where the way in force was found: what was loaded then is what it already goes through.
			Vec3 triedAt = aheadTriedAt != null ? aheadTriedAt : goalLoaded ? null : searchedFrom;
			double again = goalLoaded ? AHEAD_AGAIN_BLOCKS : FURTHER_AGAIN_BLOCKS;
			if (last - progress < AHEAD_JOIN_POINTS + 6 || searches >= MAX_SEARCHES
				|| triedAt != null && player.position().distanceToSqr(triedAt) < again * again
				// A way to the walking route (the walker's hand-over) is only ever replaced by one to the destination itself.
				|| !goalLoaded && target != null) {
				return;
			}
			aheadFrom = Math.min(last, progress + AHEAD_POINTS);
			Vec3 from = way.get(aheadFrom);
			ahead = new AirPathfinder(level, BlockPos.containing(from.x, from.y, from.z), goal, limitHit ? SHORT_SEARCH : AirPathfinder.MAX_EXPANSIONS);
			aheadFurther = !goalLoaded;
			if (aheadFurther) {
				ahead.endWhenStalled(STALLED_CUBES);
			} else if (ahead.goalIsShutIn()) {
				for (Vec3 place : landingPlaces(level)) {
					ahead.alsoTo(place);
				}
			}
			aheadTriedAt = player.position();
			aheadNanos = 0L;
			aheadTicks = 0;
		}
		if (progress + AHEAD_JOIN_POINTS > aheadFrom) {
			PathWalkerClient.LOGGER.info("[aotv] looked ahead from route point {} of {}: not found before the player got there ({} cubes, {} ms over {} ticks)", aheadFrom, last, ahead.expanded(),
				String.format("%.1f", aheadNanos / 1.0E6), aheadTicks);
			ahead = null;
			return;
		}
		long began = System.nanoTime();
		AirPathfinder.Status found = ahead.step(FINDING_BUDGET, AHEAD_NANOS);
		aheadNanos += System.nanoTime() - began;
		aheadTicks++;
		if (found == AirPathfinder.Status.RUNNING) {
			return;
		}
		AirPathfinder search = ahead;
		ahead = null;
		boolean further = false;
		if (found != AirPathfinder.Status.FOUND) {
			Vec3 middle = new Vec3(goal.getX() + 0.5, goal.getY() + 0.9, goal.getZ() + 0.5);
			Vec3 end = search.endPoint();
			double gain = end == null ? 0.0 : way.get(last).distanceTo(middle) - end.distanceTo(middle);
			if (!aheadFurther || found != AirPathfinder.Status.PARTIAL || gain < FURTHER_GAIN_BLOCKS) {
				PathWalkerClient.LOGGER.info("[aotv] looked ahead from route point {} of {}: no way on to the destination through the air from there ({}, {} cubes, {} ms over {} ticks{}{})", aheadFrom, last, found,
					search.expanded(), String.format("%.1f", aheadNanos / 1.0E6), aheadTicks, search.reachedUnloaded() ? ", reached world that isn't loaded" : "",
					aheadFurther ? String.format(", the destination not loaded yet, and it ends %.1f blocks nearer it than the way in force", gain) : "");
				return;
			}
			further = true;
			PathWalkerClient.LOGGER.info("[aotv] carried further in flight: the destination isn't loaded yet, and the way from route point {} ends {} blocks nearer it, as far as the world is loaded now",
				aheadFrom, String.format("%.1f", gain));
		}
		// The old way is kept up to a little beyond the player; from there to where the way on begins it is only a line of
		// points like any other, so the corner where the two meet is cut wherever the air between is open.
		int join = progress + AHEAD_JOIN_POINTS;
		List<Vec3> raw = new ArrayList<>(way.subList(join, aheadFrom + 1));
		for (Vec3 point : search.points()) {
			if (raw.get(raw.size() - 1).distanceToSqr(point) > 0.01) {
				raw.add(point);
			}
		}
		// Coming down onto the place from above is for a way that ends there; one carried further ends wherever the loaded world does.
		List<Vec3> straight = search.straighten(raw);
		List<Vec3> corners = further ? straight : fromAbove(level, straight);
		List<Vec3> joined = new ArrayList<>(way.subList(0, join));
		joined.addAll(AirPathfinder.resample(corners, POINT_SPACING_BLOCKS));
		String was = legName();
		int before = way.size();
		way = joined;
		target = further ? null : goal;
		wayEndsAtGoal = !further;
		wayEndsAtEdge = further;
		searches++;
		layOutStops();
		audit.extended(way, further ? null : new Vec3(goal.getX() + 0.5, goal.getY() + 0.9, goal.getZ() + 0.5), legName());
		PathWalkerClient.LOGGER.info("[aotv] the way on was found in flight: from route point {} (the player is at {}) the way ({}, {} points) now runs {}, {} points, {} straight runs; "
			+ "looked for from point {}, {} cubes searched, {} ms over {} ticks", join, progress, was, before, further ? "further, as far as the world is loaded" : "to the destination", way.size(),
			Math.max(0, corners.size() - 1), aheadFrom, search.expanded(), String.format("%.1f", aheadNanos / 1.0E6), aheadTicks);
		PathWalkerClient.LOGGER.info("[aotv] its corners: {}", cornersText(corners));
	}

	/**
	 * A way that comes in level with a raised place to land (a platform, the top of a ledge: going back along the way from
	 * the place, the ground falls away or there is liquid) made to come down onto it from above instead: its last corner
	 * is put a few blocks over the place, if the lines to it and down from it are clear. Coming in level, a click falls
	 * short of the edge as often as not, and from the foot of a platform's rim nothing can be clicked onto it: on the way
	 * to the Forge, ringed with lava, the pilot went straight up from there and came back down in one run out of two.
	 * From above, the last click is down onto the place.
	 */
	private List<Vec3> fromAbove(Level level, List<Vec3> corners) {
		if (corners.size() < 2) {
			return corners;
		}
		Vec3 end = corners.get(corners.size() - 1);
		Vec3 before = corners.get(corners.size() - 2);
		Vec3 in = end.subtract(before);
		double flat = Math.hypot(in.x, in.z);
		// Already coming down steeply enough (30 degrees), or hardly across at all.
		if (flat < 4.0 || -in.y >= flat * 0.58) {
			return corners;
		}
		double floor = goal.getY();
		boolean raised = false;
		for (double d = 2.0; d <= 6.0 && !raised; d += 1.0) {
			double x = goal.getX() + 0.5 - in.x / flat * d;
			double z = goal.getZ() + 0.5 - in.z / flat * d;
			double under = floorUnder(level, x, floor + 1.0, z, 6);
			raised = under < floor - 1.5 || liquidUnder(level, x, floor + 1.0, z, 6) > under;
		}
		if (!raised) {
			return corners;
		}
		Vec3 place = new Vec3(goal.getX() + 0.5, floor + 0.9, goal.getZ() + 0.5);
		for (double up : FROM_ABOVE_BLOCKS) {
			Vec3 over = place.add(0.0, up, 0.0);
			if (isLineClear(level, before, over) && isLineClear(level, before.subtract(0.0, 0.9, 0.0), over.subtract(0.0, 0.9, 0.0))
				&& isLineClear(level, before.add(0.0, 0.9, 0.0), over.add(0.0, 0.9, 0.0)) && isLineClear(level, over.add(0.0, 0.9, 0.0), place)) {
				List<Vec3> out = new ArrayList<>(corners.subList(0, corners.size() - 1));
				out.add(over);
				out.add(place);
				PathWalkerClient.LOGGER.info("[aotv] the place to land is raised, and the way came in level with it: it now comes down onto it from {} blocks over it", String.format("%.0f", up));
				return out;
			}
		}
		return corners;
	}

	/** How high over a raised place to land the way is put to come down onto it from, highest first. */
	private static final double[] FROM_ABOVE_BLOCKS = {6.0, 4.0};

	/**
	 * The corners of a way, for the log: each point, and at each corner how far the way turns there, left or right and up
	 * or down, in degrees. It is what the turns in flight are measured against: a way with fewer and gentler corners needs
	 * fewer and smaller turns of the view.
	 */
	private static String cornersText(List<Vec3> corners) {
		StringBuilder out = new StringBuilder();
		double total = 0.0;
		int sharp = 0;
		for (int i = 0; i < corners.size(); i++) {
			Vec3 p = corners.get(i);
			out.append(String.format("%s%.0f %.0f %.0f", i == 0 ? "" : " > ", p.x, p.y, p.z));
			if (i > 0 && i + 1 < corners.size()) {
				Vec3 in = p.subtract(corners.get(i - 1));
				Vec3 on = corners.get(i + 1).subtract(p);
				double turn = Math.toDegrees(Math.acos(Mth.clamp(in.normalize().dot(on.normalize()), -1.0, 1.0)));
				double yaw = Mth.wrapDegrees(Math.toDegrees(Math.atan2(on.z, on.x) - Math.atan2(in.z, in.x)));
				double pitch = Math.toDegrees(Math.atan2(on.y, Math.hypot(on.x, on.z)) - Math.atan2(in.y, Math.hypot(in.x, in.z)));
				out.append(String.format(" (turns %.0f: %.0f across, %.0f up)", turn, yaw, pitch));
				total += turn;
				sharp += turn >= 30.0 ? 1 : 0;
			}
		}
		return String.format("%d corners, %.0f degrees of turning in all, %d of 30 or more; %s", Math.max(0, corners.size() - 2), total, sharp, out);
	}

	/** Near where the leg sets the player down: within two clicks of it, counted flat. */
	private static double approachBlocks() {
		return 2.0 * Transmission.range() - 2.0;
	}
	/**
	 * How far to either side of straight at the place the clicks that set a landing up are looked for. It was five degrees
	 * only. On Galatea's West Hill, a ledge with a rock standing in the straight line to it, the click that sets the landing
	 * up from the south-east is fifteen degrees to one side; with it not looked at, the pilot took the click along the way,
	 * came out beside the ledge and level with it, and had to go down and come back up.
	 */
	private static final float[] APPROACH_ASIDE = {0.0F, 5.0F, -5.0F, 10.0F, -10.0F, 15.0F, -15.0F};
	/** How far the player has fallen by the click after a landing, when the view has little to turn: the least and the most. */
	private static final double[] FALLEN_BLOCKS = {1.1, 2.3};
	/** The click that sets the landing up as last worked out, and what it was worked out for: worked out again only when one of those changes. */
	private Aim approach;
	/** Whether that click leaves only a click down onto the place in hand (overAfter), not a landing click. */
	private boolean approachOnlyOver;
	/** What that click was chosen for: 1 it leaves the landing click in hand, 2 it comes down on the place itself, 3 it leaves a click down onto the place in hand; 0 when there is none. */
	private int approachKind;
	private Vec3 approachEye;
	private int approachTeleports = -1;
	private int approachLogged = -1;
	private List<Vec3> approachWay;

	private record Scored(double score, Aim aim) {
	}

	private boolean isNearing(Vec3 eye) {
		if (target == null) {
			return false;
		}
		double dx = target.getX() + 0.5 - eye.x;
		double dz = target.getZ() + 0.5 - eye.z;
		return dx * dx + dz * dz <= approachBlocks() * approachBlocks() && Math.abs(target.getY() + 1.62 - eye.y) <= 2.0 * Transmission.range();
	}

	/** Standing this near the destination, on its level, the trip's teleports are done: what is left is the last step, which is walked. */
	private static final double LAST_STEP_BLOCKS = 2.5;
	/** From that near, the click onto the exact spot is still made when the view needn't turn further than this to make it. */
	private static final float LAST_CLICK_TURN_DEGREES = 75.0F;

	/**
	 * Whether a place on the floor is where the leg sets the player down: its block or one beside it. For a player already
	 * standing, at the destination itself, a little further counts too: a click of two blocks back to the exact spot
	 * (after flying in through a doorway and coming out just past it, say) is not something a player makes.
	 */
	private boolean isAtTarget(double x, double y, double z, boolean standing) {
		double dx = target.getX() + 0.5 - x;
		double dz = target.getZ() + 0.5 - z;
		double reach = standing && target.equals(goal) ? LAST_STEP_BLOCKS : 1.5;
		return dx * dx + dz * dz <= reach * reach && Math.abs(y - target.getY()) <= 1.0;
	}

	/** The top of the floor under a place, looking this many blocks down; minus infinity when there is none that near. */
	private static double floorUnder(Level level, double x, double y, double z, int depth) {
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int by = Mth.floor(y); by >= Mth.floor(y) - depth && !level.isOutsideBuildHeight(by); by--) {
			pos.set(Mth.floor(x), by, Mth.floor(z));
			var shape = level.getBlockState(pos).getCollisionShape(level, pos);
			if (!shape.isEmpty() && by + shape.max(net.minecraft.core.Direction.Axis.Y) <= y + 1.0E-3) {
				return by + shape.max(net.minecraft.core.Direction.Axis.Y);
			}
		}
		return Double.NEGATIVE_INFINITY;
	}

	/** Whether a click from this eye lands standing in exactly this block, aimed at its floor as the landing click is. */
	private boolean canLandOnto(Level level, Vec3 eye, BlockPos feet) {
		double reach = Transmission.range() - 0.5;
		Vec3 toFloor = new Vec3(feet.getX() + 0.5 - eye.x, feet.getY() + 0.05 - eye.y, feet.getZ() + 0.5 - eye.z);
		if (toFloor.lengthSqr() > reach * reach || toFloor.lengthSqr() < 2.25) {
			return false;
		}
		float yaw = yawOf(toFloor);
		float pitch = pitchOf(toFloor);
		// The click just as it is aimed, first: most that don't land there fail here, and whether one is steady is only
		// worth asking of one that does.
		Vec3 straight = Transmission.destination(level, eye, yaw, pitch, Transmission.range());
		if (straight == null || Mth.floor(straight.x) != feet.getX() || Mth.floor(straight.z) != feet.getZ() || Math.abs(straight.y - feet.getY()) >= 0.01) {
			return false;
		}
		return steadyArrival(level, eye, yaw, pitch) != null;
	}

	/**
	 * For the log: the blocks in the upright plane that runs from the player through the place to land, a column for each
	 * block along that line and a row for each level, so an arrival that went wrong can be read afterwards.
	 */
	private String sliceToPlace(Level level, Vec3 eye) {
		double dx = target.getX() + 0.5 - eye.x;
		double dz = target.getZ() + 0.5 - eye.z;
		double flat = Math.sqrt(dx * dx + dz * dz);
		if (flat < 1.0) {
			return "";
		}
		dx /= flat;
		dz /= flat;
		int from = -(int) Math.min(18.0, Math.ceil(flat));
		StringBuilder out = new StringBuilder();
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int dy = 6; dy >= -3; dy--) {
			out.append(String.format("%n    y %3d  ", target.getY() + dy));
			for (int along = from; along <= 5; along++) {
				pos.set(Mth.floor(target.getX() + 0.5 + dx * along), target.getY() + dy, Mth.floor(target.getZ() + 0.5 + dz * along));
				var shape = level.getBlockState(pos).getCollisionShape(level, pos);
				if (along == 0) {
					out.append('|');
				}
				out.append(!level.getFluidState(pos).isEmpty() ? '~' : shape.isEmpty() ? '.' : shape.max(net.minecraft.core.Direction.Axis.Y) < 0.99 ? '_' : '#');
			}
		}
		return out.toString();
	}

	/** A fall of more than this onto a floor hurts. */
	private static final double HARMLESS_FALL_BLOCKS = 3.0;
	/** How far below where a click comes out liquid is looked for: a player set down in the air falls until something stops them. */
	private static final int LIQUID_BELOW_BLOCKS = 16;
	/** Why the last click looked at doesn't leave the landing in hand: for the log. */
	private String landsWhyNot = "";

	/** How far a player has fallen this many ticks after a teleport set them down in the air. */
	private static double fallenAfter(int ticks) {
		double fallen = 0.0;
		double speed = 0.0;
		for (int i = 0; i < ticks; i++) {
			speed = (speed - 0.08) * 0.98;
			fallen -= speed;
		}
		return fallen;
	}

	/**
	 * Whether a click leaves the landing in hand: the player comes down standing where the leg ends, or the place itself
	 * can be clicked onto from where the click comes out, both early and late in the fall that follows (or standing, if
	 * there is a floor to stand on).
	 *
	 * Only the place itself counts, though the landing click settles for a floor beside it when it is made (landingAim).
	 * Counting those here was tried: on the way to the Goblins the pilot then flew on down the way, landed two blocks to
	 * one side of the place it was making for, and found no way on from there. A place that can't be clicked onto from
	 * the side it is come at from is what overAfter is for.
	 */
	private boolean landsFrom(Level level, Aim click) {
		if (target == null || !canStandAt(level, target)) {
			landsWhyNot = "the place can't be stood on";
			return false;
		}
		boolean was = aimMoving;
		try {
			return landsOn(level, click, target);
		} finally {
			aimMoving = was;
		}
	}

	/**
	 * Whether the landing click onto this floor is in hand after a click, early and late in the fall that follows it.
	 *
	 * How far the player has fallen by the landing click depends on how far the view has to turn to make it. The click
	 * after a small turn comes when the item is ready, a block or two down. A click that comes out past the place leaves
	 * the view pointing away from it, and the half turn back takes most of a second: at the Forge the player was six
	 * blocks down and in the lava beside the platform before the view had come round. So the fall is worked out for the turn.
	 */
	private boolean landsOn(Level level, Aim click, BlockPos feet) {
		Vec3 arrives = click.arrives();
		Vec3 toFloor = new Vec3(feet.getX() + 0.5 - arrives.x, feet.getY() + 0.05 - arrives.y - 1.62, feet.getZ() + 0.5 - arrives.z);
		// How long the hand takes over that turn is the model's own time for a turn of that size: one of its quicker ones
		// and one of its slower ones, counted from when the player comes out (a tick before the turn can begin).
		double size = Math.hypot(Mth.wrapDegrees(yawOf(toFloor) - click.yaw()), pitchOf(toFloor) - click.pitch());
		int quick = Math.max(Transmission.COOLDOWN_TICKS - 1, 1 + Hand.ticksIn(quickMs(size)));
		int slow = Math.max(quick, 2 + Hand.ticksIn(slowMs(size)));
		// The click comes somewhere between the two, and has to work from where the player has fallen to by either, and
		// in between: looked at only late, a click over a dip passed because the place could be clicked onto from the
		// bottom of it, and the pilot, falling into the dip, took the first floor beside the place that it could click onto.
		// And from where the player is when the item is first ready: the place has to be there to click by then too. It
		// is the place itself the turn was timed for; with only a floor beside it in sight that early, the hand has less
		// far to turn and the click is made onto that. (On the way to the Goblins a click passed on the strength of the
		// place being in sight seven ticks on; at six the pilot clicked onto the block beside it, two blocks off the
		// walking route it was flying to, and found no way on from there.)
		double[] depths = {Math.min(FALLEN_BLOCKS[0], fallenAfter(quick)), fallenAfter(quick), fallenAfter((quick + slow + 1) / 2), fallenAfter(slow)};
		double floor = floorUnder(level, arrives.x, arrives.y, arrives.z, (int) Math.ceil(depths[depths.length - 1]) + 1);
		for (double fallen : depths) {
			double y = Math.max(floor, arrives.y - fallen);
			boolean standing = y <= floor + 1.0E-3;
			if (standing && arrives.y - y > HARMLESS_FALL_BLOCKS) {
				landsWhyNot = String.format("a fall of %.1f onto the floor below, in a turn of %d to %d ticks", arrives.y - y, quick, slow);
				return false;
			}
			if (standing && isAtTarget(arrives.x, y, arrives.z, true)) {
				return true;
			}
			aimMoving = !standing;
			if (!canLandOnto(level, new Vec3(arrives.x, y + 1.62, arrives.z), feet)) {
				landsWhyNot = String.format("no click onto the place %s, %.1f down, in a turn of %d to %d ticks", standing ? "standing" : "falling", arrives.y - y, quick, slow);
				return false;
			}
			if (standing) {
				break;
			}
		}
		return true;
	}

	/** The views looked through for a click that comes down on the place: from a little above level to steeply down, a degree at a time. */
	private static final int OVER_PITCH_FROM = -20;
	private static final int OVER_PITCH_TO = 80;
	/**
	 * From where the player is, the views go on up to all but straight overhead: the place can be on top of a cliff the
	 * player is at the foot of. (On Galatea's West Hill, a ledge eleven blocks up, the only clicks looked at from the foot
	 * were along the way, which runs up the open air beside the ledge: the pilot came out level with the ledge and half a
	 * block off its edge, fell back to the foot, and did the same four more times. A click two degrees steeper comes out
	 * standing on it.)
	 */
	private static final int OVER_PITCH_FROM_BELOW = -89;
	/** A click up to the place from underneath may come out this far above its floor. */
	private static final double OVER_DROP_BLOCKS = 2.0;
	/** How many of the clicks that come out near the way are asked whether they leave a click down onto the place in hand. */
	private static final int OVER_CANDIDATES = 48;
	private static final float[] STRAIGHT_ON = {0.0F};

	/**
	 * A click from this eye, towards the place the leg sets the player down, that comes out standing at it; null when there
	 * is none. It is the click a player makes onto a platform with a rim: over the rim and down onto the floor behind it.
	 * A line of sight is stopped by the whole block a low thing stands in, so the Forge's spot, half a block behind its
	 * rim, can only be clicked onto from steeply above, while a click over the rim comes down a block or two past it from
	 * anywhere higher than the rim. The views that do it can be a couple of degrees wide (too low catches the rim, too high
	 * sails over the far side), so they are looked for a degree at a time, and of those that come out in the block nearest
	 * the place the middle one is taken. Given the click that brings the player here, only views the hand has turned to
	 * from that click's view within so many ticks of it are looked at, at the model's usual time for a turn of that size.
	 */
	private Aim overOnto(Level level, Vec3 eye, Aim after, int within) {
		if (target == null) {
			return null;
		}
		float towards = yawOf(new Vec3(target.getX() + 0.5 - eye.x, 0.0, target.getZ() + 0.5 - eye.z));
		Vec3 centre = new Vec3(target.getX() + 0.5, target.getY(), target.getZ() + 0.5);
		List<Aim> nearest = new ArrayList<>();
		double nearestScore = Double.POSITIVE_INFINITY;
		int from = after == null ? OVER_PITCH_FROM_BELOW : OVER_PITCH_FROM;
		int to = OVER_PITCH_TO;
		if (after != null) {
			// Asked of many clicks, tick by tick: only the views that can come down within reach of the place are looked
			// through. Its floor is within a block of the place's own, and no further from it than counts as there.
			double across = Math.hypot(centre.x - eye.x, centre.z - eye.z);
			double reach = LAST_STEP_BLOCKS + 1.5;
			double drop = eye.y - target.getY();
			from = Math.max(from, (int) Math.floor(Math.toDegrees(Math.atan2(drop - 2.0, across + reach))) - 1);
			to = Math.min(to, (int) Math.ceil(Math.toDegrees(Math.atan2(drop + 1.0, Math.max(0.25, across - reach)))) + 1);
		}
		for (float aside : after == null ? APPROACH_ASIDE : STRAIGHT_ON) {
			float yaw = towards + aside;
			for (int pitch = from; pitch <= to; pitch++) {
				if (after != null && 1 + Hand.ticksIn(usualMs(Math.hypot(Mth.wrapDegrees(yaw - after.yaw()), pitch - after.pitch()))) > within) {
					continue;
				}
				Vec3 arrives = Transmission.destination(level, eye, yaw, pitch, Transmission.range());
				if (arrives == null || arrives.distanceToSqr(eye.x, eye.y - 1.62, eye.z) < 9.0) {
					continue;
				}
				// A click down onto the place stops on its floor. One up to it from underneath is twelve blocks long whatever
				// is there, and comes out in the air over the floor: a step's drop onto it is the same landing.
				double floor = floorUnder(level, arrives.x, arrives.y, arrives.z, 3);
				if (arrives.y - floor > (after == null && pitch < OVER_PITCH_FROM ? OVER_DROP_BLOCKS : 1.0E-3) || !isAtTarget(arrives.x, floor, arrives.z, true)
					|| !canStandAt(level, BlockPos.containing(arrives.x, floor + 0.01, arrives.z))) {
					continue;
				}
				double score = arrives.distanceToSqr(centre) + Math.abs(aside) * 0.01;
				if (score > nearestScore + 1.0E-9 || steadyArrival(level, eye, yaw, pitch) == null) {
					continue;
				}
				if (score < nearestScore - 1.0E-9) {
					nearest.clear();
					nearestScore = score;
				}
				int index = ground ? progress : Math.max(progress, nearestAhead(arrives.add(0.0, 0.9, 0.0), progress, 2 * POINTS_AHEAD));
				nearest.add(new Aim(yaw, pitch, arrives, index, false, false, true));
			}
		}
		return nearest.isEmpty() ? null : nearest.get(nearest.size() / 2);
	}

	/** The latest a click down onto the place is counted on, in ticks after the click before it: the player has fallen under five blocks by then. */
	private static final int OVER_LATEST_TICKS = 11;
	/** Over liquid, how many ticks beyond the next the click down onto the place has to stay there to make (overAfter). */
	private static final int OVER_SPARE_TICKS = 3;

	/**
	 * How many ticks after a click the click down onto the place (overOnto) comes, from where the first comes out; 0 when
	 * there is none in hand. It is asked only of clicks that leave no landing click in hand (landsFrom).
	 *
	 * The player falls for as long as the hand takes to turn to the click down, and how far the hand has to turn depends
	 * on where they have fallen to by then. It used to be asked at two set depths with a set seven ticks for the hand,
	 * which was the made-up hand's pace: the model takes half a second over the forty degrees down onto a platform from
	 * beside it, so every such click was turned down, and at the Forge the pilot went to the foot of the platform,
	 * straight up and down again. So it is asked a tick at a time: the first tick by which the hand, at its usual time
	 * for the turn, has got to a view that comes down on the place from where the player is by then. It has to be there
	 * a tick later too (the click may be), and the player must by then be neither in liquid nor on a floor too far
	 * below to land on unhurt.
	 */
	private int overAfter(Level level, Aim click) {
		if (target == null) {
			return 0;
		}
		Vec3 arrives = click.arrives();
		double floor = floorUnder(level, arrives.x, arrives.y, arrives.z, 7);
		double liquid = liquidUnder(level, arrives.x, arrives.y, arrives.z, 8);
		boolean was = aimMoving;
		try {
			for (int after = Transmission.COOLDOWN_TICKS; after <= OVER_LATEST_TICKS; after++) {
				if (isOverAt(level, click, floor, liquid, after)) {
					// Over liquid, the click down has to be there for a few ticks more than the hand's usual time: the player is
					// in it as soon as the window shuts. (One there on the fourth tick and the fifth was made on the seventh, the
					// hand being slower than usual, and the player was in the water off Galatea's northwest shore.)
					int open = liquid == Double.NEGATIVE_INFINITY || liquid <= floor ? 1 : 1 + OVER_SPARE_TICKS;
					for (int more = 1; more <= open; more++) {
						if (!isOverAt(level, click, floor, liquid, after + more)) {
							return 0;
						}
					}
					return after;
				}
			}
			return 0;
		} finally {
			aimMoving = was;
		}
	}

	/** Whether a click down onto the place is there to make this many ticks after a click, the hand having turned to it by then (overAfter). */
	private boolean isOverAt(Level level, Aim click, double floor, double liquid, int after) {
		Vec3 arrives = click.arrives();
		// A click made this many ticks after another is made a tick's fall short of that: the tick the player comes out on, they don't fall.
		double y = Math.max(floor, arrives.y - fallenAfter(after - 1));
		boolean standing = y <= floor + 1.0E-3;
		if (standing && arrives.y - floor > HARMLESS_FALL_BLOCKS || y < liquid + 1.0) {
			return false;
		}
		aimMoving = !standing;
		return overOnto(level, new Vec3(arrives.x, y + 1.62, arrives.z), click, after) != null;
	}

	/** The top of the first liquid under a place, looking this many blocks down and no further than the first floor; minus infinity when there is none. */
	private static double liquidUnder(Level level, double x, double y, double z, int depth) {
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int by = Mth.floor(y); by >= Mth.floor(y) - depth && !level.isOutsideBuildHeight(by); by--) {
			pos.set(Mth.floor(x), by, Mth.floor(z));
			if (!level.getFluidState(pos).isEmpty()) {
				return by + 1.0;
			}
			if (!level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()) {
				break;
			}
		}
		return Double.NEGATIVE_INFINITY;
	}

	/**
	 * Whether a click leaves a landing of any kind in hand at the time the next click is usually made, a block into the
	 * fall (or standing): the landing click as it is really chosen, onto the place or a floor beside it (landingAim), or
	 * a click down onto the place (overOnto). It is a much weaker thing than landsFrom, which asks for the place itself
	 * early and late. A click along the way that fails this one leads to where nothing can be done but go straight up:
	 * the foot of the Forge's platform, below its rim.
	 */
	private boolean landsAtAll(Level level, Aim click) {
		if (target == null) {
			return false;
		}
		Vec3 arrives = click.arrives();
		double floor = floorUnder(level, arrives.x, arrives.y, arrives.z, 4);
		double y = Math.max(floor, arrives.y - FALLEN_BLOCKS[0]);
		boolean was = aimMoving;
		try {
			aimMoving = y > floor + 1.0E-3;
			Vec3 eye = new Vec3(arrives.x, y + 1.62, arrives.z);
			Aim landing = landingAim(level, eye);
			double liquid = liquidUnder(level, arrives.x, arrives.y, arrives.z, 8);
			if (landing != null && aimMoving && liquid > floor) {
				// Over liquid, the landing click has to come before the player is in it, with the hand at its slower time
				// for the turn. (Taken on a block into the fall, a click two blocks over the water off Galatea's northwest
				// shore was kept to; the turn to land beside the place was 40 degrees, and the player was in the water by then.)
				double size = turnSize(click.yaw(), click.pitch(), landing.yaw(), landing.pitch());
				if (arrives.y - fallenAfter(Math.max(Transmission.COOLDOWN_TICKS, 2 + Hand.ticksIn(slowMs(size)))) < liquid + 1.0) {
					landing = null;
				}
			}
			return landing != null || overAfter(level, click) > 0;
		} finally {
			aimMoving = was;
		}
	}

	/** How far a place is from the way still ahead, taken to run on to the place the leg sets the player down. */
	private double distanceToWayAhead(Vec3 place) {
		int last = way.size() - 1;
		double best = Double.POSITIVE_INFINITY;
		for (int i = Math.max(0, Math.min(progress, last) - 1); i < last; i++) {
			best = Math.min(best, distanceToSection(place, way.get(i), way.get(i + 1)));
		}
		return Math.min(best, distanceToSection(place, way.get(last), new Vec3(target.getX() + 0.5, target.getY() + 0.9, target.getZ() + 0.5)));
	}

	/**
	 * The click that sets the landing up: one that comes out standing where the leg ends, or where its floor can then be
	 * clicked onto. A destination on a platform, a ledge or a step up can't be clicked onto from below it or from level
	 * with its floor (the line of sight runs into its edge), and the way through the air comes in level with it. The
	 * pilot used to arrive at its foot, go straight up twelve blocks and come back down. A player goes up and over: a
	 * click a little above it, and they are on it. Looked for towards the place and a little to either side, from steeply
	 * up to a little down; the one that comes out nearest it wins. Never further from the way than a click across a
	 * corner may be.
	 */
	private Aim approachAim(Level level, Vec3 eye) {
		if (!isNearing(eye) || way.isEmpty()) {
			return null;
		}
		if (approachEye != null && approachTeleports == teleports && approachWay == way && eye.distanceToSqr(approachEye) < 0.0025) {
			return approach;
		}
		Vec3 centre = new Vec3(target.getX() + 0.5, target.getY(), target.getZ() + 0.5);
		if (approachEye != null && approachTeleports == teleports && approachWay == way && approach != null) {
			// The same landing, from a little further into the fall, or from where the player will be some ticks on. The
			// click chosen is kept to for as long as it still does what it was chosen for. Chosen afresh from every eye it
			// was a different one every few ticks, and the hand, sent to a new mark each time, made no click at all while
			// the player fell: thirteen blocks, coming in to land on Galatea.
			Aim kept = keptApproach(level, eye, centre);
			if (kept != null) {
				approachEye = eye;
				approach = kept;
				return kept;
			}
		}
		approachEye = eye;
		approachTeleports = teleports;
		approachWay = way;
		approach = null;
		approachKind = 0;
		float towards = yawOf(new Vec3(target.getX() + 0.5 - eye.x, 0.0, target.getZ() + 0.5 - eye.z));
		List<Scored> candidates = new ArrayList<>();
		for (float aside : APPROACH_ASIDE) {
			for (int step = 0; step <= 18; step++) {
				Scored candidate = approachCandidate(level, eye, centre, towards + aside, -60.0F + step * 5.0F, aside);
				if (candidate != null) {
					candidates.add(candidate);
				}
			}
		}
		candidates.sort(java.util.Comparator.comparingDouble(Scored::score));
		int tried = 0;
		StringBuilder turnedDown = new StringBuilder();
		for (Scored candidate : candidates) {
			tried++;
			if (landsFrom(level, candidate.aim())) {
				approach = candidate.aim();
				break;
			}
			if (tried <= 12) {
				turnedDown.append(String.format("; %.0f/%.0f out at %s: %s", candidate.aim().yaw(), candidate.aim().pitch(), at(candidate.aim().arrives()), landsWhyNot));
			}
		}
		boolean inHand = approach != null;
		approachKind = inHand ? 1 : 0;
		approachOnlyOver = false;
		String otherwise = "";
		if (approach == null && eye.distanceToSqr(centre) <= (Transmission.range() + LAST_STEP_BLOCKS + 1.0) * (Transmission.range() + LAST_STEP_BLOCKS + 1.0)) {
			// No click leaves a landing click in hand. One from here that comes down standing on the place is as good as any.
			approach = overOnto(level, eye, null, 0);
			if (approach != null) {
				approachKind = 2;
				otherwise = String.format("; a click from here comes down on the place, looking %.0f down: out at %s", approach.pitch(), at(approach.arrives()));
			}
		}
		if (approach == null) {
			// Failing that, a click that leaves one of those in hand from where it comes out: the one whose click down comes
			// soonest, which is the one the player falls least after. One with liquid far below it counts as two ticks
			// later than it is: it is taken when it is clearly the better click, and a click down that is late over it is
			// a swim. (Left to the end of the list and never reached, as they used to be, the clicks straight at the Forge's
			// platform, which is ringed with lava, were never looked at; the ones to either side need the view turned a
			// good deal further, and none of them was in hand.)
			int looked = 0;
			int number = 0;
			int soonest = Integer.MAX_VALUE;
			int soonestRanked = Integer.MAX_VALUE;
			for (Scored candidate : candidates) {
				if (++looked > OVER_CANDIDATES) {
					break;
				}
				if (candidate.aim().arrives().y < target.getY() - 1.0) {
					continue;
				}
				int after = overAfter(level, candidate.aim());
				int ranked = after + (candidate.score() >= 100.0 ? 2 : 0);
				if (after > 0 && ranked < soonestRanked) {
					approach = candidate.aim();
					soonest = after;
					soonestRanked = ranked;
					number = looked;
				}
			}
			if (approach != null) {
				approachKind = 3;
				approachOnlyOver = true;
				otherwise = String.format("; number %d leaves a click down onto the place in hand %d ticks after it: out at %s, looking %.1f up", number, soonest, at(approach.arrives()), -approach.pitch());
			}
		}
		if (approachLogged != teleports) {
			// Once for each place it is looked for from: what there was to choose from, for reading a bad arrival afterwards.
			approachLogged = teleports;
			PathWalkerClient.LOGGER.info("[aotv] setting up the landing from {}, {} from the place to land: {} clicks come out near the way, {}", at(eye.subtract(0.0, 1.62, 0.0)),
				String.format("%.1f", Math.sqrt(eye.distanceToSqr(centre.x, centre.y + 1.62, centre.z))), candidates.size(),
				!inHand ? "none of them leaves the landing in hand" + otherwise : String.format("number %d of them, nearest first, leaves the landing in hand: out at %s, %.1f from it, looking %.1f up", tried,
					at(approach.arrives()), approach.arrives().distanceTo(centre), -approach.pitch()));
			if (turnedDown.length() > 0) {
				PathWalkerClient.LOGGER.info("[aotv] turned down, nearest first (view, where it comes out, why){}", turnedDown);
			}
			if (!inHand) {
				PathWalkerClient.LOGGER.info("[aotv] the place to land, seen from the side: the line from the player (left) to the place (|) and five blocks on; # block, _ low block, ~ liquid, . air{}",
					sliceToPlace(level, eye));
			}
		}
		return approach;
	}

	/** A click that might set the landing up, made with this view: where it comes out and how it ranks, nearest the place first; null when it is none. */
	private Scored approachCandidate(Level level, Vec3 eye, Vec3 centre, float yaw, float pitch, float aside) {
		Vec3 arrives = steadyArrival(level, eye, yaw, pitch);
		if (arrives == null || arrives.distanceToSqr(eye.x, eye.y - 1.62, eye.z) < 9.0) {
			return null;
		}
		// Not into liquid, nor to fall into it. Liquid within a short fall rules a click out. Liquid further down, which the
		// player reaches only if the landing click comes late, puts it behind every click that has none under it.
		BlockPos.MutableBlockPos in = new BlockPos.MutableBlockPos(Mth.floor(arrives.x), Mth.floor(arrives.y + 1.1), Mth.floor(arrives.z));
		boolean wet = false;
		boolean wetFarBelow = false;
		for (int down = 0; down <= LIQUID_BELOW_BLOCKS && !wet && !wetFarBelow; down++) {
			boolean liquid = !level.getFluidState(in).isEmpty();
			wet = liquid && down <= 4;
			wetFarBelow = liquid && down > 4;
			if (down >= 1 && !level.getBlockState(in).getCollisionShape(level, in).isEmpty()) {
				break;
			}
			in.move(0, -1, 0);
		}
		Vec3 body = arrives.add(0.0, 0.9, 0.0);
		if (wet || distanceToWayAhead(body) > CUT_BLOCKS) {
			return null;
		}
		int index = ground ? progress : Math.max(progress, nearestAhead(body, progress, 2 * POINTS_AHEAD));
		return new Scored(arrives.distanceTo(centre) + Math.abs(aside) * 0.05 + (wetFarBelow ? 100.0 : 0.0), new Aim(yaw, pitch, arrives, index, false, false, true));
	}

	/**
	 * The click that was chosen to set the landing up, as it stands from another eye on the same landing: the same view
	 * (or, for a click down onto the place itself, the view that does it from here), when it still does what it was
	 * chosen for. Null when it no longer does, and the choice is made afresh.
	 */
	private Aim keptApproach(Level level, Vec3 eye, Vec3 centre) {
		if (approachKind == 2) {
			return overOnto(level, eye, null, 0);
		}
		Scored same = approachCandidate(level, eye, centre, approach.yaw(), approach.pitch(), 0.0F);
		if (same == null) {
			return null;
		}
		return (approachKind == 1 ? landsFrom(level, same.aim()) : overAfter(level, same.aim()) > 0) ? same.aim() : null;
	}

	/** A click is tried straight at its mark first, then turned a little to either side of it. */
	private static final float[] ASIDE_DEGREES = {0.0F, 0.8F, -0.8F, 1.6F, -1.6F};
	/** The view a little either way, and (in the air) the eye a little higher and lower: what a click's outcome must not depend on. */
	private static final float NUDGE_DEGREES = 0.08F;
	private static final double NUDGE_EYE_BLOCKS = 0.35;
	private boolean aimMoving;

	/**
	 * Where a click comes out, when that doesn't hang on a hair; null when it does. A line of sight that just clears a
	 * corner on this side of the game can catch it on the world's side, where the player's place is a tick behind while
	 * they fall: the click then stops against the corner, or does nothing, and the player drops. From the middle of a
	 * block, a line aimed exactly diagonally runs through the corner of every block on its way, which is how one click
	 * near the Dwarven Mines' spawn failed on every run. So the same click is worked out with the view a hair either way
	 * and, in the air, the eye a third of a block higher and lower, and it only counts when all of them come out together.
	 */
	private Vec3 steadyArrival(Level level, Vec3 eye, float yaw, float pitch) {
		Vec3 arrives = Transmission.destination(level, eye, yaw, pitch, Transmission.range());
		if (arrives == null) {
			return null;
		}
		for (int i = 0; i < (aimMoving ? 6 : 4); i++) {
			float otherYaw = i == 0 ? yaw + NUDGE_DEGREES : i == 1 ? yaw - NUDGE_DEGREES : yaw;
			float otherPitch = Mth.clamp(i == 2 ? pitch + NUDGE_DEGREES : i == 3 ? pitch - NUDGE_DEGREES : pitch, -90.0F, 90.0F);
			Vec3 otherEye = i == 4 ? eye.add(0.0, NUDGE_EYE_BLOCKS, 0.0) : i == 5 ? eye.add(0.0, -NUDGE_EYE_BLOCKS, 0.0) : eye;
			Vec3 other = Transmission.destination(level, otherEye, otherYaw, otherPitch, Transmission.range());
			if (other == null || other.distanceToSqr(arrives) > 2.25) {
				return null;
			}
		}
		return arrives;
	}

	/** The route point nearest a place, looking only from one point on for a few points, so progress never goes backwards or jumps to another part of the route. */
	private int nearestAhead(Vec3 place, int from, int span) {
		int best = from;
		double bestSquared = Double.POSITIVE_INFINITY;
		for (int i = from; i <= Math.min(way.size() - 1, from + span); i++) {
			double squared = way.get(i).distanceToSqr(place);
			if (squared < bestSquared) {
				bestSquared = squared;
				best = i;
			}
		}
		return best;
	}

	/** How far a place is from the route's line near one of its points: the nearer of the two sections that meet there. */
	private double distanceToRoute(Vec3 place, int index) {
		double best = way.get(index).distanceTo(place);
		if (index > 0) {
			best = Math.min(best, distanceToSection(place, way.get(index - 1), way.get(index)));
		}
		if (index < way.size() - 1) {
			best = Math.min(best, distanceToSection(place, way.get(index), way.get(index + 1)));
		}
		return best;
	}

	private static double distanceToSection(Vec3 place, Vec3 a, Vec3 b) {
		Vec3 along = b.subtract(a);
		double lengthSquared = along.lengthSqr();
		double t = lengthSquared < 1.0E-9 ? 0.0 : Mth.clamp(place.subtract(a).dot(along) / lengthSquared, 0.0, 1.0);
		return a.add(along.scale(t)).distanceTo(place);
	}

	/** Where between a (within the item's range of the eye) and b (beyond it) the section is exactly the range away. */
	private static double crossing(Vec3 eye, Vec3 a, Vec3 b) {
		double low = 0.0;
		double high = 1.0;
		for (int i = 0; i < 20; i++) {
			double mid = (low + high) / 2.0;
			if (a.lerp(b, mid).distanceTo(eye) <= Transmission.range()) {
				low = mid;
			} else {
				high = mid;
			}
		}
		return low;
	}

	private static float yawOf(Vec3 way) {
		return (float) (Mth.atan2(way.z, way.x) * Mth.RAD_TO_DEG) - 90.0F;
	}

	private static float pitchOf(Vec3 way) {
		return (float) -(Mth.atan2(way.y, Math.sqrt(way.x * way.x + way.z * way.z)) * Mth.RAD_TO_DEG);
	}

	/**
	 * Back to what was in hand before the flight (an axe a forager chops with, a drill, a hoe): the user, 2026-12-13, "make
	 * it switch back to the item it was using". Every flight, the walker's and its own, and every module that walks on
	 * PathWalker, ends holding what it began with. Left alone if the player has picked another slot since (not the AOTV's).
	 */
	private void putBackHeld() {
		int slot = heldBefore;
		heldBefore = -1;
		LocalPlayer player = minecraft.player;
		if (slot < 0 || player == null) {
			return;
		}
		if (player.getInventory().getSelectedSlot() == hotbarSlot(player) && slot != hotbarSlot(player)) {
			player.getInventory().setSelectedSlot(slot);
			PathWalkerClient.LOGGER.info("[aotv] back to hotbar slot {} ({})", slot + 1, player.getInventory().getItem(slot).getHoverName().getString());
		}
	}

	private static int hotbarSlot(LocalPlayer player) {
		for (int slot = 0; slot < 9; slot++) {
			if (Transmission.isItem(player.getInventory().getItem(slot))) {
				return slot;
			}
		}
		return -1;
	}
}
