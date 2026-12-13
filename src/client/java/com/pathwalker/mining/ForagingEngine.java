package com.pathwalker.mining;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.navigation.NavigationController;
import com.pathwalker.view.Hand;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Foraging, as the user forages (their recording of 2026-12-12 in the Hub's Forest): round the trees in a loop that is not
 * the same each time, a tree every couple of seconds. Each tree is chopped from two or three blocks off, at about eye
 * height (its second log), and one break takes the whole tree (a Treecapitator); then straight on to the next.
 *
 * <p>The trees are only the ones the user marked green: the Tree Overlay's list for this place (TreeView: shift +
 * right-click). With none marked here it does not start. The next tree is the one ahead: near, little
 * turn from the way it is going, with some chance in it, so the way round differs each time and comes back on itself
 * only at the edge of the trees. A tree chopped is gone until it grows back, so it is not picked again until then.
 *
 * <p>PathWalker walks it to a spot by the trunk (hills, jumps and all); once the log is in reach and in sight the walk
 * stops, the view turns to the log with the hand model and the click is held until the tree goes.
 */
public final class ForagingEngine {
	private static final boolean DEBUG = System.getenv("PATHWALKER_SAND_DEBUG") != null;
	/** Logs are chopped from no further than this from the eye (the game's reach is 4.5). */
	private static final double REACH = 4.2;
	/** How near the trunk the walk aims to stand. */
	private static final double STAND_LEAST = 1.8, STAND_MOST = 3.2;
	/** Trees further than this are only gone to when there are none nearer. */
	private static final double FAR = 26.0;
	/** Ticks a tree may take to come down before it is left (leaves in the way, out of reach). */
	private static final int MOST_CHOP_TICKS = 50;
	/** Ticks the walk to a tree may take. */
	private static final int MOST_WALK_TICKS = 300;

	private enum Phase { IDLE, PICK, WALK, CHOP }

	private final Minecraft minecraft;
	private final Random random = new Random();
	private boolean on = true;
	private Phase phase = Phase.IDLE;
	private String status = "Idle";
	private ClientLevel level;

	private static volatile double turnSpeed = 1.0;

	/** The tree it is going for: its lowest log, its logs, the log aimed at and the point on it. */
	private long targetFoot;
	private Set<Long> targetLogs = Set.of();
	/** Logs of this tree the crosshair could not be put on (leaves in the way): not aimed at again. */
	private final Set<Long> missed = new HashSet<>();
	private BlockPos aimLog;
	private Vec3 aimPoint;
	private int aimTries;
	private BlockPos standAt;
	private final List<BlockPos> triedStands = new ArrayList<>();
	private Hand.Turn turn;
	private int phaseTicks;
	/** Ticks since the hand last moved the view. */
	private int handQuietTicks;
	/** Reach added while walking up to a tree: the slide still to come after the walk stops (see walk). */
	private double slideMargin;
	/** Ticks still to wait after a start before the first pick. */
	private int settleTicks;
	/** Ticks the log aimed at has been gone with the tree still not all down. */
	private int aimGoneTicks;
	/** The hotbar slot of the axe it chops with (picked at the start). */
	private int axeSlot = -1;
	private int ticks;
	private int idleTicks;
	/** The way it has been going (degrees): the next tree is picked from those ahead of it. */
	private double heading = Double.NaN;
	/**
	 * Which way this loop bends: +1 leans to trees on the left, -1 to the right. Drawn afresh at the start, after each wait
	 * for trees to grow back and now and then besides, so the loop goes round one way one time and the other the next.
	 */
	private double lean;
	private int leanTrees;
	private Vec3 lastPosition;
	/** Trees left out for now (could not be reached or hit), until this tick. */
	private final Map<Long, Integer> leftOut = new HashMap<>();
	/**
	 * Logs of trees felled, until this tick: a Treecapitator takes the tree log by log, so for a second or so the rest of it is
	 * still there, going. Not a tree to pick or to aim at (the user, 2026-12-13: "just break the one log and move on").
	 */
	private final Map<Long, Integer> felled = new HashMap<>();
	/** Logs of the target standing when the chop began: one fewer and the tree is felled. */
	private int standingAtChop;
	/** When each tree was chopped (tick): the one chopped longest ago is likely the first to grow back. */
	private final Map<Long, Integer> choppedAt = new HashMap<>();
	/** The tree it is waiting by for it to grow back, or Long.MIN_VALUE. */
	private long waitingBy = Long.MIN_VALUE;
	private int chopped;
	private int logs;
	private int skipped;
	private long lastFoot;

	public ForagingEngine(Minecraft minecraft) {
		this.minecraft = minecraft;
	}

	/** From the Foraging module, every tick. */
	public static void settings(double speed) {
		turnSpeed = speed;
	}

	public boolean isOn() {
		return on;
	}

	public void setOn(boolean on) {
		this.on = on;
		if (!on) {
			stop("Turned off");
		}
	}

	public boolean isMining() {
		return phase != Phase.IDLE;
	}

	public String status() {
		return status;
	}

	public int chopped() {
		return chopped;
	}

	public int logs() {
		return logs;
	}

	public int skipped() {
		return skipped;
	}

	/** Ticks since it was started. */
	public int ticks() {
		return ticks;
	}

	/** What it is doing now, for the HUD: "Chopping #12", "Walking to #7", "Waiting for trees to grow back". */
	public String doing() {
		int number = targetNumber();
		String tree = number > 0 ? " #" + number : "";
		return switch (phase) {
			case CHOP -> "Chopping" + tree;
			case WALK -> "Walking to" + (tree.isEmpty() ? " a tree" : tree);
			case PICK -> waitingBy != Long.MIN_VALUE ? "Waiting for trees to grow back" : "Picking the next tree";
			case IDLE -> status;
		};
	}

	/** The marked trees standing here (in view), for the HUD. */
	public int standing() {
		int n = 0;
		for (TreeView.Tree tree : TreeView.trees()) {
			if (tree.listed() && !logGone(tree.foot())) {
				n++;
			}
		}
		return n;
	}

	private int targetNumber() {
		for (TreeView.Tree tree : TreeView.trees()) {
			if (tree.foot() == targetFoot || holdsTarget(tree)) {
				return tree.number();
			}
		}
		return 0;
	}

	public void start() {
		LocalPlayer player = minecraft.player;
		if (player == null || isMining() || !on) {
			return;
		}
		Hand hand = PathWalkerClient.hand();
		if (hand != null) {
			hand.refresh();
		}
		if (hand == null || !hand.isReady()) {
			say("Foraging: can't turn without the hand model" + (hand == null ? "" : " (" + hand.problem() + ")"));
			return;
		}
		// The axe in hand: the one held, or the first in the hotbar (a Treecapitator is an axe too).
		if (!player.getMainHandItem().is(net.minecraft.tags.ItemTags.AXES)) {
			int slot = -1;
			for (int i = 0; i < 9 && slot < 0; i++) {
				if (player.getInventory().getItem(i).is(net.minecraft.tags.ItemTags.AXES)) {
					slot = i;
				}
			}
			if (slot < 0) {
				say("Foraging: put an axe in your hotbar");
				return;
			}
			player.getInventory().setSelectedSlot(slot);
		}
		axeSlot = player.getInventory().getSelectedSlot();
		if (TreeView.listHere().isEmpty()) {
			say("Foraging: mark your trees first (Tree Overlay on, shift + right-click a tree to make it green)");
			return;
		}
		PathWalkerClient.navigation().stop();
		level = minecraft.level;
		phase = Phase.PICK;
		ticks = 0;
		chopped = 0;
		logs = 0;
		skipped = 0;
		leftOut.clear();
		felled.clear();
		choppedAt.clear();
		waitingBy = Long.MIN_VALUE;
		heading = player.getYRot();
		newLean();
		settleTicks = 2;
		lastPosition = player.position();
		TreeView.needed = true;
		TreeView.scanNow();
		status = "Foraging";
		com.pathwalker.view.ViewWatch.reset();
		say("Foraging: started");
		PathWalkerClient.LOGGER.info("[forager] started at {} with {}", player.blockPosition().toShortString(), player.getMainHandItem().getHoverName().getString());
	}

	public void stop(String why) {
		if (!isMining()) {
			return;
		}
		phase = Phase.IDLE;
		status = why;
		minecraft.options.keyAttack.setDown(false);
		minecraft.options.keyUp.setDown(false);
		PathWalkerClient.navigation().stop();
		Hand hand = PathWalkerClient.hand();
		if (hand != null && turn != null && hand.playing() == turn) {
			hand.rest();
		}
		turn = null;
		TreeView.needed = false;
		say("Foraging: " + Character.toLowerCase(why.charAt(0)) + why.substring(1) + " (" + chopped + " trees)");
		PathWalkerClient.LOGGER.info("[forager] stopped: {} after {} ticks, {} trees ({} a minute), {} logs, {} left out; {}", why, ticks, chopped,
			ticks == 0 ? 0 : Math.round(chopped * 1200.0 / ticks), logs, skipped, com.pathwalker.view.ViewWatch.summary());
	}

	/** Once a game tick, after the hand's own tick. */
	public void tick() {
		if (!isMining()) {
			return;
		}
		LocalPlayer player = minecraft.player;
		if (player == null || minecraft.level == null || minecraft.level != level) {
			stop("World changed");
			return;
		}
		ticks++;
		phaseTicks++;
		Hand moving = PathWalkerClient.hand();
		handQuietTicks = moving != null && moving.isMoving() ? 0 : handQuietTicks + 1;
		// The way it is going: where it has walked over the last second or so.
		Vec3 now = player.position();
		if (lastPosition != null && now.distanceToSqr(lastPosition) > 2.25) {
			heading = Math.toDegrees(Math.atan2(-(now.x - lastPosition.x), now.z - lastPosition.z));
			lastPosition = now;
		}
		Phase was = phase;
		switch (phase) {
			case PICK -> pick(player);
			case WALK -> walk(player);
			case CHOP -> chop(player);
			default -> {
			}
		}
		Hand h = PathWalkerClient.hand();
		com.pathwalker.view.ViewWatch.context("forager " + was + (was != phase ? ">" + phase : "") + " t" + phaseTicks + (PathWalkerClient.navigation().isActive() ? " walking" : "")
			+ (h != null && h.playing() != null ? h.isTurning() ? " hand-turning" : " hand-after" : ""));
	}

	private void pick(LocalPlayer player) {
		minecraft.options.keyAttack.setDown(false);
		if (settleTicks > 0) {
			// Just started: the first frames after a start can be slow ones (chunks being drawn), and a turn begun in one jumps
			// the view (ViewWatch snap, 50 degrees in a tick, 2026-12-13). Between trees there is no wait.
			settleTicks--;
			return;
		}
		List<TreeView.Tree> trees = TreeView.trees();
		List<TreeView.Tree> ready = new ArrayList<>();
		List<Double> costs = new ArrayList<>();
		for (TreeView.Tree tree : trees) {
			// (The trees in view are looked for twice a second: one chopped since may still be among them.)
			// Only the trees the user marked green.
			if (!tree.listed() || logGone(tree.foot())) {
				continue;
			}
			Integer until = leftOut.get(tree.foot());
			if (until != null && until > ticks) {
				continue;
			}
			if (isFelled(tree)) {
				// Felled and still going, log by log: not the same tree again.
				continue;
			}
			BlockPos foot = BlockPos.of(tree.foot());
			double dx = foot.getX() + 0.5 - player.getX(), dz = foot.getZ() + 0.5 - player.getZ();
			double distance = Math.hypot(dx, dz);
			double signed = Double.isNaN(heading) ? 0.0 : Mth.wrapDegrees(Math.toDegrees(Math.atan2(-dx, dz)) - heading);
			double turn = Math.abs(signed);
			// Near and ahead: a tree behind costs as if it were about nine blocks further. The loop's lean: a tree on its side
			// up to four blocks cheaper, one on the other side dearer. Some chance in it besides, so the way round differs.
			double cost = distance + 9.0 * (1.0 - Math.cos(Math.toRadians(turn))) / 2.0 - 4.0 * lean * Math.sin(Math.toRadians(-signed))
				+ random.nextDouble() * 4.0 + (distance > FAR ? 40.0 : 0.0);
			ready.add(tree);
			costs.add(cost);
		}
		// Not always the cheapest: any within a few blocks of it, the cheaper the likelier, so the loop differs each time round.
		TreeView.Tree best = null;
		if (!ready.isEmpty()) {
			double least = costs.stream().mapToDouble(Double::doubleValue).min().orElse(0.0);
			double total = 0.0;
			double[] weights = new double[ready.size()];
			for (int i = 0; i < weights.length; i++) {
				double over = costs.get(i) - least;
				weights[i] = over > 10.0 ? 0.0 : Math.exp(-over / 3.5);
				total += weights[i];
			}
			double draw = random.nextDouble() * total;
			for (int i = 0; i < weights.length && best == null; i++) {
				draw -= weights[i];
				if (draw <= 0.0 && weights[i] > 0.0) {
					best = ready.get(i);
				}
			}
			if (best == null) {
				best = ready.get(costs.indexOf(least));
			}
		}
		if (best == null) {
			if (idleTicks == 0) {
				newLean();
			}
			idleTicks++;
			status = "Waiting for trees to grow back";
			waitByNext(player);
			if (idleTicks == 1) {
				PathWalkerClient.LOGGER.info("[forager] t{} no tree to go to ({} in view{}): waiting", ticks, trees.size(), ", marked ones only");
			}
			if (idleTicks > 6000) {
				stop("No trees grew back in 5 minutes");
			}
			return;
		}
		if (idleTicks > 0) {
			PathWalkerClient.navigation().stop();
		}
		idleTicks = 0;
		waitingBy = Long.MIN_VALUE;
		targetFoot = best.foot();
		targetLogs = new HashSet<>();
		missed.clear();
		for (long key : best.logs()) {
			targetLogs.add(key);
		}
		aimTries = 0;
		triedStands.clear();
		chooseAim(player);
		status = "Going to a tree";
		if (player.onGround() && findReach(player)) {
			beginChop(player);
			return;
		}
		standAt = standSpot(player, best);
		if (standAt == null) {
			leave("no place to stand by it");
			return;
		}
		walkTo(standAt);
		phase = Phase.WALK;
		phaseTicks = 0;
		debug("going to the tree at {} ({} logs, {}), standing at {}", BlockPos.of(targetFoot).toShortString(), best.logs().length, "#" + best.number(),
			standAt.toShortString());
	}

	private void walk(LocalPlayer player) {
		if (logGone(aimLog.asLong()) && targetGone()) {
			// Gone before it was reached (another player, or it was chopped already): the next.
			PathWalkerClient.navigation().stop();
			phase = Phase.PICK;
			phaseTicks = 0;
			return;
		}
		// On the ground only: stopped in a jump or off a ledge, it lands and slides on out of reach. Stopped a slide early: at
		// a run the player slides about half a block on after the keys are let go, so the walk stops that far short and the
		// turn to the log is made during the slide (the click comes as the crosshair reaches the tree), not after it.
		double moving = Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z);
		slideMargin = Math.min(0.35, moving * 0.6);
		// On the way there, only a trunk log in reach ends the walk: a canopy log overhead comes into reach first, and stopping
		// for it meant a turn of 50 degrees up into the leaves (2026-12-13). There, any log of it.
		boolean reached = player.onGround() && (PathWalkerClient.navigation().isActive() ? bestAim(player, REACH + slideMargin, true) : findReach(player));
		slideMargin = 0.0;
		if (reached) {
			PathWalkerClient.navigation().stop();
			beginChop(player);
			return;
		}
		var navigation = PathWalkerClient.navigation();
		boolean failed = navigation.state() == NavigationController.State.FAILED || phaseTicks > MOST_WALK_TICKS;
		if (!failed && !navigation.isActive() && phaseTicks > 20) {
			// There, and no log of it in sight and reach from here: another place by it, once, then another tree.
			triedStands.add(standAt);
			TreeView.Tree tree = TreeView.trees().stream().filter(t -> t.foot() == targetFoot).findFirst().orElse(null);
			BlockPos other = triedStands.size() < 2 && tree != null ? standSpot(player, tree) : null;
			if (other != null) {
				debug("at {} the tree at {} is not in sight (eye {}): to {} instead", player.blockPosition().toShortString(), BlockPos.of(targetFoot).toShortString(),
					String.format("%.1f", player.getEyePosition().distanceTo(Vec3.atCenterOf(aimLog))), other.toShortString());
				standAt = other;
				walkTo(standAt);
				phaseTicks = 0;
				return;
			}
			failed = true;
		}
		if (failed) {
			navigation.stop();
			leave("could not get to it (" + navigation.state() + ", at " + player.blockPosition().toShortString() + ")");
		}
	}

	private void beginChop(LocalPlayer player) {
		aimGoneTicks = 0;
		standingAtChop = standingLogs();
		if (!player.getMainHandItem().is(net.minecraft.tags.ItemTags.AXES) && axeSlot >= 0
			&& player.getInventory().getItem(axeSlot).is(net.minecraft.tags.ItemTags.AXES)) {
			// Something else in hand (a teleport on the way, the AOTV still out): the axe it started with, before the chop.
			player.getInventory().setSelectedSlot(axeSlot);
			debug("back to the axe in slot {}", axeSlot + 1);
		}
		phase = Phase.CHOP;
		phaseTicks = 0;
		status = "Chopping";
		if (minecraft.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
			&& targetLogs.contains(hit.getBlockPos().asLong()) && hit.getLocation().distanceTo(player.getEyePosition()) <= REACH) {
			// The crosshair is on the tree already (the walk there ended facing it): the click now, no turn at all.
			if (PathWalkerClient.navigation().isActive()) {
				PathWalkerClient.navigation().stop();
			}
			aimLog = hit.getBlockPos();
			aimPoint = hit.getLocation();
			turn = null;
			debug("on the log at {} already: no turn", aimLog.toShortString());
			return;
		}
		aimAt(player);
	}

	/**
	 * The log of the tree to hit from here, and where on it: the one the least turn away of those in reach and in sight
	 * (a trunk log a little before a branch's, as a break there takes the most tree), at the spot on its face nearest the
	 * crosshair, give or take a little. Before this (2026-12-13) it was always the second log up, at the middle of its face:
	 * a turn of 20 to 30 degrees on most trees where a few would do. Logs missed once (leaves in the way) are passed over.
	 */
	private boolean bestAim(LocalPlayer player, double reach) {
		return bestAim(player, reach, false);
	}

	private boolean bestAim(LocalPlayer player, double reach, boolean trunkOnly) {
		Vec3 eye = player.getEyePosition();
		Vec3 look = player.getViewVector(1.0F);
		BlockPos foot = BlockPos.of(targetFoot);
		record Option(BlockPos log, Vec3 point, double score) {}
		List<Option> options = new ArrayList<>();
		for (long key : targetLogs) {
			if (logGone(key) || missed.contains(key)) {
				continue;
			}
			BlockPos at = BlockPos.of(key);
			Vec3 centre = Vec3.atCenterOf(at);
			if (centre.distanceTo(eye) > reach + 0.5) {
				continue;
			}
			Vec3 face = centre.add(eye.subtract(centre).normalize().scale(0.45));
			// Where the crosshair would be at that distance, and the face's spot nearest it (kept inside the face).
			Vec3 crosshair = eye.add(look.scale(face.distanceTo(eye)));
			Vec3 toward = crosshair.subtract(face);
			// Near the middle all the same: the hand lands a few degrees off, and a spot near the edge is then missed (re-aims
			// on 30 of 55 trees when it was the edge nearest the crosshair, 2026-12-13).
			Vec3 point = face.add(Mth.clamp(toward.x, -0.12, 0.12) + (random.nextDouble() - 0.5) * 0.1,
				Mth.clamp(toward.y, -0.12, 0.12) + (random.nextDouble() - 0.5) * 0.1, Mth.clamp(toward.z, -0.12, 0.12) + (random.nextDouble() - 0.5) * 0.1);
			Vec3 to = point.subtract(eye).normalize();
			double degrees = Math.toDegrees(Math.acos(Mth.clamp(to.dot(look), -1.0, 1.0)));
			boolean trunk = at.getX() == foot.getX() && at.getZ() == foot.getZ() && at.getY() <= foot.getY() + 3;
			if (trunkOnly && !trunk) {
				continue;
			}
			// The low trunk before a branch or the canopy: up there leaves are in the way, and a break takes less of the tree.
			options.add(new Option(at, point, degrees + (trunk ? 0.0 : 15.0) + 4.0 * Math.max(0, at.getY() - foot.getY() - 2)));
		}
		options.sort(java.util.Comparator.comparingDouble(Option::score));
		BlockPos was = aimLog;
		Vec3 wasPoint = aimPoint;
		for (Option option : options) {
			aimLog = option.log();
			aimPoint = option.point();
			if (inReach(player)) {
				return true;
			}
		}
		aimLog = was;
		aimPoint = wasPoint;
		return false;
	}

	private void chop(LocalPlayer player) {
		if (targetGone() || standingLogs() < standingAtChop) {
			// One log broken is the tree felled: the Treecapitator takes the rest, log by log, while it walks on (the user,
			// 2026-12-13: it looked at the logs slowly going instead of moving on). Down, the whole tree with it. On at once (the user, 2026-12-13: "no delay after walker and then mining"): the hand
			// lets go of any turn still under way, here, and the walk takes the view from this tick (walkTo).
			Hand letGo = PathWalkerClient.hand();
			if (letGo != null && letGo.playing() != null) {
				letGo.rest();
			}
			turn = null;
			minecraft.options.keyAttack.setDown(false);
			minecraft.options.keyUp.setDown(false);
			chopped++;
			choppedAt.put(targetFoot, ticks);
			for (long key : targetLogs) {
				felled.put(key, ticks + FELLED_TICKS);
			}
			if (++leanTrees >= 4 + random.nextInt(6)) {
				newLean();
			}
			logs += targetLogs.size();
			lastFoot = targetFoot;
			debug("tree at {} down ({} logs) after {} ticks", BlockPos.of(targetFoot).toShortString(), targetLogs.size(), phaseTicks);
			phase = Phase.PICK;
			phaseTicks = 0;
			pick(player);
			return;
		}
		Hand hand = PathWalkerClient.hand();
		aimGoneTicks = logGone(aimLog.asLong()) ? aimGoneTicks + 1 : 0;
		if (aimGoneTicks > 2) {
			// The log aimed at went but some of the tree is still there (a log not joined to it): another log of it. Not at
			// once: a break takes the tree over a tick or two, and a turn begun to a log about to go was a wasted twitch on
			// a tree in three (2026-12-13).
			aimGoneTicks = 0;
			chooseAim(player);
			aimAt(player);
		}
		// The click held while the crosshair is on the tree, let go off it.
		boolean onTree = minecraft.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK && targetLogs.contains(hit.getBlockPos().asLong());
		boolean landed = turn == null || hand == null || hand.playing() != turn || hand.hasLanded(turn);
		if (onTree && hand != null && turn != null && hand.playing() == turn && hand.hasLanded(turn)) {
			// On the log: the hand stays there while the axe swings, not carried on past by the turn's follow-through.
			hand.rest();
		}
		minecraft.options.keyAttack.setDown(onTree);
		if (!onTree && landed && phaseTicks > 4) {
			// Landed off the tree (leaves or a branch in the way): another log of it in sight, then another tree.
			aimTries++;
			if (aimLog != null) {
				missed.add(aimLog.asLong());
			}
			if (aimTries > 3) {
				minecraft.options.keyAttack.setDown(false);
				leave("could not hit it");
				return;
			}
			if (!findReach(player)) {
				// Out of reach from here (slid on, or pushed): back to the tree, once.
				minecraft.options.keyAttack.setDown(false);
				// By any log still standing: a break that took the foot leaves the rest of the tree under another foot.
				TreeView.Tree tree = TreeView.trees().stream().filter(t -> t.foot() == targetFoot || holdsTarget(t)).findFirst().orElse(null);
				BlockPos spot = tree == null || aimTries > 2 ? null : standSpot(player, tree);
				if (spot == null) {
					leave("out of reach");
					return;
				}
				debug("out of reach of the tree at {} from {}: back to {}", BlockPos.of(targetFoot).toShortString(), player.blockPosition().toShortString(), spot.toShortString());
				standAt = spot;
				walkTo(spot);
				phase = Phase.WALK;
				phaseTicks = 0;
				return;
			}
			aimAt(player);
		}
		if (phaseTicks > MOST_CHOP_TICKS) {
			minecraft.options.keyAttack.setDown(false);
			leave("it did not come down");
		}
	}

	/**
	 * All the marked trees are growing back: off to the one chopped longest ago (likely the first back), to wait beside it,
	 * not standing where the last one was. Once, per wait.
	 */
	private void waitByNext(LocalPlayer player) {
		long next = Long.MIN_VALUE;
		int earliest = Integer.MAX_VALUE;
		for (int[] entry : TreeView.listHere()) {
			long foot = new BlockPos(entry[1], entry[2], entry[3]).asLong();
			int at = choppedAt.getOrDefault(foot, -1);
			if (at >= 0 && at < earliest) {
				earliest = at;
				next = foot;
			}
		}
		if (next == Long.MIN_VALUE || next == waitingBy) {
			return;
		}
		waitingBy = next;
		BlockPos foot = BlockPos.of(next);
		if (Math.sqrt(foot.distToCenterSqr(player.position())) < 5.0) {
			return;
		}
		BlockPos spot = null;
		double least = Double.MAX_VALUE;
		for (int dx = -3; dx <= 3; dx++) {
			for (int dz = -3; dz <= 3; dz++) {
				double r = Math.hypot(dx, dz);
				for (int dy = -2; dy <= 2 && r >= 2.0 && r <= 3.2; dy++) {
					BlockPos at = foot.offset(dx, dy, dz);
					double d = at.distToCenterSqr(player.position());
					if (d < least && standable(at)) {
						least = d;
						spot = at;
					}
				}
			}
		}
		if (spot != null) {
			debug("waiting by the tree at {} (chopped longest ago), at {}", foot.toShortString(), spot.toShortString());
			walkTo(spot);
		}
	}

	/**
	 * Off with PathWalker: the walking camera has the view from here, so any turn of the hand's still under way is let go
	 * first (2026-12-12: the two turning the view at once was the jerky view the user saw).
	 */
	private void walkTo(BlockPos goal) {
		Hand hand = PathWalkerClient.hand();
		if (hand != null && hand.playing() != null) {
			hand.rest();
		}
		turn = null;
		PathWalkerClient.navigation().start(goal, false);
	}

	private void newLean() {
		lean = random.nextBoolean() ? 1.0 : -1.0;
		leanTrees = 0;
	}

	/** Leaves this tree out for half a minute and picks another. */
	private void leave(String why) {
		minecraft.options.keyUp.setDown(false);
		skipped++;
		leftOut.put(targetFoot, ticks + 600);
		PathWalkerClient.LOGGER.info("[forager] t{} left the tree at {}: {}", ticks, BlockPos.of(targetFoot).toShortString(), why);
		phase = Phase.PICK;
		phaseTicks = 0;
	}

	/** How long logs of a tree felled are let be: time enough for the Treecapitator to take all of it. */
	private static final int FELLED_TICKS = 100;

	private int standingLogs() {
		int n = 0;
		for (long key : targetLogs) {
			if (!logGone(key)) {
				n++;
			}
		}
		return n;
	}

	/** A tree whose logs were felled a moment ago (the rest still going). */
	private boolean isFelled(TreeView.Tree tree) {
		Integer until = felled.get(tree.foot());
		if (until != null && until > ticks) {
			return true;
		}
		for (long key : tree.logs()) {
			Integer at = felled.get(key);
			if (at != null && at > ticks) {
				return true;
			}
		}
		return false;
	}

	private boolean targetGone() {
		for (long key : targetLogs) {
			if (!logGone(key)) {
				return false;
			}
		}
		return true;
	}

	private boolean logGone(long key) {
		return minecraft.level == null || !minecraft.level.getBlockState(BlockPos.of(key)).is(BlockTags.LOGS);
	}

	/** The log to hit: the trunk's second log, as the user does (the first if there is no second), a point on its near side. */
	private void chooseAim(LocalPlayer player) {
		if (bestAim(player, REACH)) {
			return;
		}
		BlockPos foot = BlockPos.of(targetFoot);
		List<BlockPos> trunk = new ArrayList<>();
		for (int up = 0; up < 4; up++) {
			BlockPos at = foot.above(up);
			if (targetLogs.contains(at.asLong()) && !logGone(at.asLong())) {
				trunk.add(at);
			}
		}
		if (trunk.isEmpty()) {
			for (long key : targetLogs) {
				if (!logGone(key)) {
					trunk.add(BlockPos.of(key));
					break;
				}
			}
		}
		if (trunk.isEmpty()) {
			aimLog = foot;
			aimPoint = Vec3.atCenterOf(foot);
			return;
		}
		// Second log first; after a miss the others in turn.
		int pick = Math.min(trunk.size() - 1, aimTries == 0 ? 1 : (aimTries + 1) % trunk.size());
		aimLog = trunk.get(pick);
		Vec3 eye = player.getEyePosition();
		Vec3 centre = Vec3.atCenterOf(aimLog);
		Vec3 toEye = new Vec3(eye.x - centre.x, 0.0, eye.z - centre.z).normalize();
		// On the side facing the player, somewhere in the middle of the face (not the same spot each time).
		double side = (random.nextDouble() - 0.5) * 0.5, up = (random.nextDouble() - 0.5) * 0.5;
		aimPoint = centre.add(toEye.scale(0.45)).add(new Vec3(-toEye.z, 0.0, toEye.x).scale(side)).add(0.0, up, 0.0);
	}

	/**
	 * A log of the tree in sight and reach from here, the one nearest the second log's height (as the user hits): made the
	 * one to aim at. False when none is.
	 */
	private boolean findReach(LocalPlayer player) {
		if (bestAim(player, REACH + slideMargin)) {
			return true;
		}
		Vec3 eye = player.getEyePosition();
		int second = BlockPos.of(targetFoot).getY() + 1;
		List<BlockPos> logs = new ArrayList<>();
		for (long key : targetLogs) {
			BlockPos at = BlockPos.of(key);
			if (!logGone(key) && Vec3.atCenterOf(at).distanceTo(eye) < REACH + 0.5 + slideMargin) {
				logs.add(at);
			}
		}
		logs.sort(java.util.Comparator.comparingDouble(at -> Math.abs(at.getY() - second) + 0.3 * Vec3.atCenterOf(at).distanceTo(eye)));
		for (BlockPos at : logs) {
			Vec3 centre = Vec3.atCenterOf(at);
			Vec3 toEye = eye.subtract(centre).normalize();
			// The middle of the face seen from here, give or take.
			Vec3 point = centre.add(toEye.scale(0.45)).add((random.nextDouble() - 0.5) * 0.3, (random.nextDouble() - 0.5) * 0.3, (random.nextDouble() - 0.5) * 0.3);
			BlockPos was = aimLog;
			Vec3 wasPoint = aimPoint;
			aimLog = at;
			aimPoint = point;
			if (inReach(player)) {
				return true;
			}
			aimLog = was;
			aimPoint = wasPoint;
		}
		return false;
	}

	private boolean holdsTarget(TreeView.Tree tree) {
		for (long log : tree.logs()) {
			if (targetLogs.contains(log) && !logGone(log)) {
				return true;
			}
		}
		return false;
	}

	private boolean inReach(LocalPlayer player) {
		Vec3 eye = player.getEyePosition();
		if (aimPoint == null || eye.distanceTo(aimPoint) > REACH + slideMargin) {
			return false;
		}
		BlockHitResult hit = minecraft.level.clip(new ClipContext(eye, aimPoint.add(aimPoint.subtract(eye).normalize().scale(0.3)), ClipContext.Block.OUTLINE,
			ClipContext.Fluid.NONE, player));
		return hit.getType() == HitResult.Type.BLOCK && targetLogs.contains(hit.getBlockPos().asLong());
	}

	private void aimAt(LocalPlayer player) {
		Hand hand = PathWalkerClient.hand();
		if (hand == null) {
			return;
		}
		// The hand has the view from here: the walk is stopped first, so the walking camera is not turning it too.
		if (PathWalkerClient.navigation().isActive()) {
			PathWalkerClient.navigation().stop();
		}
		Vec3 to = aimPoint.subtract(player.getEyePosition());
		float yaw = (float) Math.toDegrees(Math.atan2(-to.x, to.z));
		float pitch = (float) -Math.toDegrees(Math.atan2(to.y, Math.hypot(to.x, to.z)));
		double degrees = Math.hypot(Mth.wrapDegrees(yaw - player.getYRot()), pitch - player.getXRot());
		Hand.Turn planned = null;
		double radius = 0.25;
		for (int tries = 0; tries < 3 && planned == null; tries++, radius *= 2.0) {
			Hand.Turn t = hand.plan(player.getYRot(), player.getXRot(), yaw, pitch, "chain", radius, turnSpeed);
			if (t != null && t.clickMs() <= Math.max(450.0, 2.5 * hand.slowMs(degrees, turnSpeed))) {
				planned = t;
			}
		}
		debug("turn to the log at {}: {} degrees, {}", aimLog.toShortString(), String.format("%.0f", degrees), planned == null ? "a flick (no model turn fit)" : "the hand model's turn");
		if (planned == null) {
			planned = hand.flick(player.getYRot(), player.getXRot(), yaw, pitch, Math.clamp(90.0 + 9.0 * degrees, 110.0, 380.0) / Math.max(0.5, turnSpeed));
		}
		turn = planned;
		// The log was known all the way there: no reaction pause before the hand sets off.
		hand.playNow(planned);
	}

	/**
	 * A place to stand by the tree: open ground two or three blocks from the trunk, the nearest to the player, from which a
	 * log of it is in reach and in sight of the eye. Not one tried already, nor next to one.
	 */
	private BlockPos standSpot(LocalPlayer player, TreeView.Tree tree) {
		BlockPos foot = BlockPos.of(tree.foot());
		Set<Long> logs = new HashSet<>();
		for (long key : tree.logs()) {
			logs.add(key);
		}
		BlockPos best = null;
		double bestCost = Double.MAX_VALUE;
		for (int dx = -4; dx <= 4; dx++) {
			for (int dz = -4; dz <= 4; dz++) {
				double r = Math.hypot(dx, dz);
				if (r < STAND_LEAST || r > STAND_MOST + 0.5) {
					continue;
				}
				for (int dy = -2; dy <= 2; dy++) {
					BlockPos at = foot.offset(dx, dy, dz);
					if (!standable(at) || triedStands.stream().anyMatch(tried -> tried.distSqr(at) <= 2) || !reachesFrom(at, logs)) {
						continue;
					}
					// Facing the trunk on arrival: a spot on the way in (the walk there points at the trunk) beats one off to the side,
					// which leaves a turn to make before the click (median 29 degrees, 5 ticks, before this).
					double inX = at.getX() + 0.5 - player.getX(), inZ = at.getZ() + 0.5 - player.getZ();
					double onX = foot.getX() - at.getX(), onZ = foot.getZ() - at.getZ();
					double inLength = Math.hypot(inX, inZ), onLength = Math.hypot(onX, onZ);
					double facing = inLength < 1.0 || onLength < 0.1 ? 1.0 : (inX * onX + inZ * onZ) / (inLength * onLength);
					double cost = Math.sqrt(at.distToCenterSqr(player.position())) + Math.abs(dy) * 1.5 + 3.0 * (1.0 - facing);
					if (cost < bestCost) {
						bestCost = cost;
						best = at;
					}
				}
			}
		}
		return best;
	}

	/** From standing on this block, a log of the tree within reach (less a little, for where on the block it ends up) and in sight. */
	private boolean reachesFrom(BlockPos at, Set<Long> logs) {
		Vec3 eye = new Vec3(at.getX() + 0.5, at.getY() + 1.62, at.getZ() + 0.5);
		for (long key : logs) {
			Vec3 centre = Vec3.atCenterOf(BlockPos.of(key));
			if (centre.distanceTo(eye) > REACH - 0.6) {
				continue;
			}
			BlockHitResult hit = minecraft.level.clip(new ClipContext(eye, centre, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, minecraft.player));
			if (hit.getType() == HitResult.Type.BLOCK && logs.contains(hit.getBlockPos().asLong())) {
				return true;
			}
		}
		return false;
	}

	private boolean standable(BlockPos at) {
		ClientLevel l = minecraft.level;
		return !l.getBlockState(at.below()).getCollisionShape(l, at.below()).isEmpty()
			&& l.getBlockState(at).getCollisionShape(l, at).isEmpty() && l.getBlockState(at.above()).getCollisionShape(l, at.above()).isEmpty()
			&& l.getFluidState(at).isEmpty();
	}

	private void say(String text) {
		LocalPlayer player = minecraft.player;
		if (player != null) {
			player.sendSystemMessage(Component.literal(PathWalkerClient.TAG + text));
		}
	}

	private void debug(String text, Object... args) {
		if (DEBUG) {
			Object[] all = new Object[args.length + 1];
			all[0] = ticks;
			System.arraycopy(args, 0, all, 1, args.length);
			PathWalkerClient.LOGGER.info("[forager] t{} " + text, all);
		}
	}
}
