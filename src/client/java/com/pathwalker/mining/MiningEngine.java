package com.pathwalker.mining;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.view.Hand;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ClipContext;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * The mining engine: stands where it is started and mines every block of the kinds it is given (and the player has
 * ticked) that is in reach and in sight, then waits for them to grow back. A miner is this engine with its own list of
 * block kinds (BlockKind) and its own settings (MiningSettings): see MithrilMiner, and docs/mining-engine.md for how to
 * add one.
 *
 * Each block is aimed at with the player's own hand (view/Hand: the model trained on their mouse movement), the next one
 * being whichever is the smallest turn from where the view is (quickest to break and beside the last one first, if those
 * settings are on), so it works round a wall the way a hand sweeps rather than jumping about. The aim is a point on a
 * face it can see well, kept off the edges, and the hand may land up to a few degrees off it, never off the block. Left
 * click is held only while the crosshair is on a block to mine, so the sweep between blocks never digs the stone round
 * them. Ping glide learns how long each kind takes with the tool in hand and sets off for the next block as this one
 * breaks on the server.
 *
 * It does not move. If the player is moved away from where it started (a teleport, a knockback), it stops.
 */
public class MiningEngine {
	public enum State { IDLE, MINING }

	/** Moved further than this from where it started (feet, in blocks), it stops. */
	private static final double MOVED_AWAY = 1.5;
	/** How long it keeps at one block before trying another, in ticks (a block it can't break, a server that never breaks it). */
	private static final int MOST_TICKS_ON_A_BLOCK = 240;
	/** A block given up on is left alone this long, in ticks. */
	private static final int SKIP_TICKS = 200;
	/** With the crosshair off every ticked block this long after a turn has landed, the block is aimed at again. */
	private static final int OFF_TICKS_BEFORE_AGAIN = 2;
	/** With nothing in reach, how often it looks again, in ticks. */
	private static final int WAIT_LOOK_TICKS = 5;
	/** How far off the aimed point the hand may land, in degrees: never more, and never more than the block's face allows. */
	private static final double MOST_RADIUS = 5.0;
	private static final double LEAST_RADIUS = 0.6;
	/** Of a block's face, the share either side of its middle that aim points are taken from. */
	/** An aim is kept this far inside a face's edges, moved up to AIM_JITTER about, and needs AIM_MARGIN round it in sight, in blocks. */
	private static final double AIM_INNER = 0.2;
	private static final double AIM_JITTER = 0.07;
	/** How far toward a random spot on the face the aim is pulled from the near spot: a share, picked between these. */
	private static final double SPOT_LEAST = 0.3;
	private static final double SPOT_MOST = 0.75;
	private static final double AIM_MARGIN = 0.17;
	/** A face is aimed at only if it faces the eye at least this much (the cosine), and costs this many degrees more the more side on it is. */
	private static final double LEAST_FACING = 0.15;
	private static final double SLIVER_COST = 10.0;
	/** A face seen this side on or more (a thin strip at the edge of a wall) is a last resort: mined only when nothing better is near. */
	private static final double THIN_FACING = 0.35;
	private static final double THIN_COST = 30.0;
	/** Landed off the block by no more than this, in degrees, it is put right by a quick flick rather than a whole turn. */
	private static final double CORRECT_BY_FLICK_DEGREES = 8.0;
	/** Landed on another block to mine, it is taken instead only if this far inside that block's face, in blocks. */
	private static final double ADOPT_INSIDE = 0.15;
	/** While a block breaks, the view shifts a little every so often: at least this many ticks apart, and up to this many more. */
	/*
	 * How the player's own hand moves while it holds on a block it mines, measured from their recording
	 * (benchmark-results/mithril-demo-hand1.csv, 22 blocks): one to three quick flicks soon after landing on it, then still
	 * until it breaks. Each list is that measure at the 0, 10, 25, 50, 75, 90 and 100th percentiles, sampled between.
	 */
	/** How long a flick takes, in ms. */
	private static final double[] FLICK_MS = {40, 50, 66, 100, 143, 252, 330};
	/** How far a flick goes, in degrees. */
	private static final double[] FLICK_DEGREES = {0.4, 0.6, 0.9, 2.8, 6.1, 8.7, 11.0};
	/** The still moment before a flick (after landing, or after the flick before), in ms. */
	private static final double[] FLICK_PAUSE_MS = {0, 0, 0, 109, 261, 593, 900};
	/** How long it holds still before the block is due to break, in ms. */
	private static final double[] STILL_BEFORE_BREAK_MS = {100, 120, 169, 688, 1235, 1500, 1800};
	/** How many flicks on one block: none, one, two or three, this often each. */
	private static final double[] FLICK_COUNT_SHARES = {0.15, 0.3, 0.35, 0.2};
	/** A flick never takes the crosshair nearer the block's edge than this, in blocks. */
	private static final double FLICK_EDGE = 0.12;
	/** Break time of a block of no known kind, in ticks. */
	private static final int GUESS_TICKS = 26;
	/** How many degrees of turn a tick of breaking is worth when choosing the next block: quick ones come first. */
	private static final double DEGREES_A_TICK = 0.35;
	/** How many degrees of turn a block beside the one just mined is let off when choosing the next. */
	private static final double BESIDE_BONUS = 8.0;
	/** How often the hand waits longer after a block breaks, as a person now and then does. */
	/** A block left by a glide that is still there this many ticks later was left too early. */
	private static final int GLIDE_CHECK_TICKS = 12;
	/** How much longer a kind of block is held next time after it was left too early, in ticks. */
	private static final int GLIDE_LATER_TICKS = 2;
	/** Held on one block this long without it breaking (5 s, longer than titanium takes with a weak tool), it is clicked afresh. */
	private static final int RECLICK_AFTER_TICKS = 100;
	/** A glide's turn is looked for from this many ticks before the block is due to break (the longest wait a turn sets off after). */
	private static final int MOST_GLIDE_START_TICKS = 16;
	/** A turn taking longer than this, and longer than CRAWL_TIMES the model's own slow turns of its size, is a crawl (planTurn). */
	private static final double MOST_TURN_MS = 260.0;
	private static final double CRAWL_TIMES = 1.25;
	private static final boolean DEBUG = "1".equals(System.getenv("PATHWALKER_MINE_DEBUG"));
	/** The block after this one is kept (and shown) while it is still there and in sight, up to this many ticks. */
	private static final int UPCOMING_TICKS = 400;

	private final Minecraft minecraft;
	/** The miner's name in chat ("Mithril Miner") and in the log ("mithril"). */
	private final String name;
	private final String tag;
	private final List<BlockKind> kinds;
	private final Supplier<MiningSettings> settings;
	/** The miner's switch in the menu: off, it stops and will not start. */
	private boolean on = true;
	private final Random random = new Random();

	private State state = State.IDLE;
	private String status = "Off";
	private Vec3 start;
	private BlockPos target;
	private Vec3 aim;
	/** The block mined last: the next is looked for beside it first, so it works along the vein as a hand does. */
	private BlockPos lastMined;
	/** On the tick of this number the view is moved a little on the block it is breaking (never dead still); -1 when none is due. */
	private int flickAt = -1;
	/** The dig (its first tick) the flicks are for, how many are left, and how long it holds still before the break. */
	private int flicksFor = -1;
	private int flicksLeft;
	private double stillBeforeMs;
	/** The next turn follows a block breaking: a mark that has only just appeared, and the hand sets off after a reaction. */
	private boolean afterBreak;
	/** Left click let go for this many more ticks, to click again afresh. */
	private int letGoTicks;
	/** The block under the crosshair last tick, and whether it was one to mine. */
	private BlockPos lastUnder;
	/** The block the box is on (show): only one being dug, so the box never goes ahead of the crosshair. */
	private BlockPos shownBlock;
	private boolean lastUnderWanted;
	/** Ticks the click has been held on the block under the crosshair without it breaking. */
	private int heldOnBlock;
	/** The block the click has been held on without a break since digSince (a tick number), as the server counts a dig. */
	private BlockPos digBlock;
	private int digSince;
	private String digKind;
	/** The dig before the one now, kept a tick: a block is seen broken the tick after its dig has ended. */
	private BlockPos endedDig;
	private int endedDigSince;
	private String endedDigKind;
	private boolean clickWasDown;
	/** Ping glide: how many ticks each kind of block took to break with the tool held, from the click to seeing it break. */
	private final java.util.Map<String, Integer> breakTicks = new java.util.HashMap<>();
	/** Blocks left by a glide before they were seen to break: [pos, tick left, kind key]. Each is counted when it breaks, or found left too early. */
	private final List<Object[]> leaving = new ArrayList<>();
	private int glides;
	private int glidesEarly;
	private Hand.Turn turn;
	private int ticksOnTarget;
	private int offTicks;
	private int waitTicks;
	private int mined;
	private int ticks;
	/** The block it means to go to after this one (shown, and what a glide goes to), and when it was picked. */
	private BlockPos upcoming;
	private Vec3 upcomingAim;
	private int upcomingAt;
	/** The block a glide has just turned away from, and where it aimed on it: shown until it breaks. */
	private BlockPos leftBlock;
	private Vec3 leftAim;
	private final List<long[]> skipped = new ArrayList<>();

	/**
	 * name: as said in chat; tag: in the log; kinds: every kind of block it can mine (each with a switch in its module);
	 * settings: read afresh every tick, so a change in the menu counts at once.
	 */
	public MiningEngine(Minecraft minecraft, String name, String tag, List<BlockKind> kinds, Supplier<MiningSettings> settings) {
		this.minecraft = minecraft;
		this.name = name;
		this.tag = tag;
		this.kinds = List.copyOf(kinds);
		this.settings = settings;
	}

	public String name() {
		return name;
	}

	public List<BlockKind> kinds() {
		return kinds;
	}

	public boolean isOn() {
		return on;
	}

	/** The miner's switch in the menu. Off, it stops and will not start. */
	public void setOn(boolean on) {
		this.on = on;
		if (!on) {
			stop("Switched off");
		}
	}

	private MiningSettings s() {
		return settings.get();
	}

	public boolean isMining() {
		return state == State.MINING;
	}

	public String status() {
		return status;
	}

	public int mined() {
		return mined;
	}

	public int ticks() {
		return ticks;
	}

	/** How far the block being dug has got, 0 to 1, from how long its kind takes with this tool. */
	public double broken() {
		return digBlock == null ? 0.0 : Math.min(1.0, (ticks - digSince) / (double) Math.max(1, expectedTicks(digKind)));
	}

	/** What the block being dug is, as its kind's label ("Gray mithril"), or null. */
	public String digging() {
		if (digBlock == null || minecraft.level == null) {
			return null;
		}
		BlockKind kind = kindOf(BuiltInRegistries.BLOCK.getKey(minecraft.level.getBlockState(digBlock).getBlock()).getPath());
		return kind == null ? null : kind.label();
	}

	/** The block it is mining now, or null. */
	public BlockPos target() {
		return target;
	}

	/** How many blocks of the ticked kinds are in reach and in sight now (for tests). */
	public int inReach() {
		LocalPlayer player = minecraft.player;
		ClientLevel level = minecraft.level;
		if (player == null || level == null) {
			return 0;
		}
		Vec3 eye = player.getEyePosition();
		double reach = player.blockInteractionRange();
		int r = (int) Math.ceil(reach);
		BlockPos centre = BlockPos.containing(eye);
		int count = 0;
		for (BlockPos pos : BlockPos.betweenClosed(centre.offset(-r, -r, -r), centre.offset(r, r, r))) {
			if (wanted(level.getBlockState(pos)) && bestAim(player, level, pos.immutable(), eye, reach) != null) {
				count++;
			}
		}
		return count;
	}

	public void toggle() {
		if (state == State.MINING) {
			stop("Stopped");
		} else {
			start();
		}
	}

	public void start() {
		LocalPlayer player = minecraft.player;
		if (player == null || state == State.MINING || !on) {
			return;
		}
		Hand hand = PathWalkerClient.hand();
		if (hand != null) {
			// The model and the player's smoothness, read again: a newly trained one is used without a restart.
			hand.refresh();
		}
		if (hand == null || !hand.isReady()) {
			say(name + ": can't turn without the hand model" + (hand == null ? "" : " (" + hand.problem() + ")"));
			return;
		}
		if (kinds.stream().noneMatch(kind -> s().mines(kind))) {
			say(name + ": tick at least one kind of block to mine");
			return;
		}
		if (player.getMainHandItem().isEmpty()) {
			say(name + ": hold your pickaxe or drill");
			return;
		}
		PathWalkerClient.navigation().stop();
		state = State.MINING;
		start = player.position();
		target = null;
		turn = null;
		mined = 0;
		ticks = 0;
		skipped.clear();
		leaving.clear();
		digBlock = null;
		glides = 0;
		glidesEarly = 0;
		status = "Mining";
		say(name + ": started");
		PathWalkerClient.LOGGER.info("[{}] started at {} with {}, mining {}", tag, player.blockPosition().toShortString(), player.getMainHandItem().getHoverName().getString(),
			kinds.stream().filter(kind -> s().mines(kind)).map(BlockKind::key).toList());
	}

	public void stop(String why) {
		if (state != State.MINING) {
			return;
		}
		state = State.IDLE;
		status = why;
		minecraft.options.keyAttack.setDown(false);
		Hand hand = PathWalkerClient.hand();
		if (hand != null && turn != null && hand.playing() == turn) {
			hand.rest();
		}
		turn = null;
		target = null;
		upcoming = null;
		MineView.clear();
		say(name + ": " + Character.toLowerCase(why.charAt(0)) + why.substring(1) + " (" + mined + " mined)");
		PathWalkerClient.LOGGER.info("[{}] stopped: {} after {} ticks, {} mined ({} a minute); {} glides, {} left too early", tag, why, ticks, mined, ticks == 0 ? 0 : Math.round(mined * 1200.0 / ticks), glides, glidesEarly);
	}

	/** Once a game tick, after the hand's own tick. */
	public void tick() {
		if (state != State.MINING) {
			return;
		}
		step();
		show();
	}

	/** The world view (MineView): the block being dug, filling as it breaks, and the one it goes to next. */
	private void show() {
		LocalPlayer player = minecraft.player;
		ClientLevel level = minecraft.level;
		if (state != State.MINING || player == null || level == null) {
			MineView.clear();
			return;
		}
		// The block being dug, if it is the one meant (or the one a glide is leaving): not one the view only passes over,
		// and not the next one before the crosshair is on it. Through a re-click (the click let go for a few ticks on the
		// same block) the box stays where it is.
		BlockPos now;
		if (digBlock != null && wanted(level.getBlockState(digBlock)) && (digBlock.equals(target) || digBlock.equals(leftBlock))) {
			now = digBlock;
		} else if (shownBlock != null && shownBlock.equals(lastUnder) && shownBlock.equals(target) && wanted(level.getBlockState(shownBlock))) {
			now = shownBlock;
		} else {
			now = null;
		}
		shownBlock = now;
		MineView.show(s().showTarget ? now : null, now != null && now.equals(digBlock) ? broken() : 0.0);
	}

	/**
	 * The block to go to after this one (leaveOut): the one picked before while it is still there and in sight, so what
	 * is shown as next is where it goes; looked for again every so often, or when it has gone.
	 */
	private Choice upcoming(LocalPlayer player, ClientLevel level, BlockPos leaveOut) {
		if (upcoming != null && !upcoming.equals(leaveOut) && wanted(level.getBlockState(upcoming)) && !isSkipped(upcoming) && ticks - upcomingAt < UPCOMING_TICKS) {
			Choice kept = bestAim(player, level, upcoming, player.getEyePosition(), player.blockInteractionRange());
			if (kept != null) {
				// The same spot as was shown, while it can still be seen: the aim is picked once, not each tick.
				if (upcomingAim != null && seenAt(player, level, upcoming, player.getEyePosition(), upcomingAim)) {
					Vec3 to = upcomingAim.subtract(player.getEyePosition());
					return new Choice(upcoming, upcomingAim, Math.hypot(Mth.wrapDegrees(yawOf(to) - player.getYRot()), pitchOf(to) - player.getXRot()), kept.radius, kept.cost);
				}
				upcomingAim = kept.point;
				return kept;
			}
		}
		Choice fresh = choose(player, level, leaveOut);
		upcoming = fresh == null ? null : fresh.pos;
		upcomingAim = fresh == null ? null : fresh.point;
		upcomingAt = ticks;
		return fresh;
	}

	private void step() {
		LocalPlayer player = minecraft.player;
		ClientLevel level = minecraft.level;
		Hand hand = PathWalkerClient.hand();
		if (player == null || level == null || hand == null) {
			stop("Left the world");
			return;
		}
		ticks++;
		if (s().stopIfMoved && player.position().distanceTo(start) > MOVED_AWAY) {
			stop("Moved away from where it started");
			return;
		}
		if (minecraft.gui.screen() != null) {
			// A menu or chat open: hands off until it is closed.
			minecraft.options.keyAttack.setDown(false);
			status = "Paused while a screen is open";
			return;
		}
		skipped.removeIf(s -> s[1] < ticks);
		// Left click only while the crosshair is on a block to mine: the sweep between blocks digs nothing else.
		BlockPos under = crosshairBlock(player);
		boolean onWanted = under != null && wanted(level.getBlockState(under));
		// The same block under the crosshair that has just become one to mine (grown back from bedrock while held on it):
		// the game would go on with the dig it began on the bedrock, which the server never counts. A fresh click, as a
		// person gives. The same if a block has been held on far longer than any takes to break.
		boolean sameBlock = under != null && under.equals(lastUnder);
		heldOnBlock = onWanted && sameBlock ? heldOnBlock + 1 : 0;
		if (onWanted && sameBlock && !lastUnderWanted || heldOnBlock > RECLICK_AFTER_TICKS) {
			letGoTicks = 2 + random.nextInt(3);
			heldOnBlock = 0;
		}
		lastUnder = under;
		lastUnderWanted = onWanted;
		if (letGoTicks > 0) {
			letGoTicks--;
			minecraft.options.keyAttack.setDown(false);
		} else {
			minecraft.options.keyAttack.setDown(onWanted);
		}
		boolean clickDown = minecraft.options.keyAttack.isDown();
		if (digBlock != null && (!clickDown || !digBlock.equals(under))) {
			endedDig = digBlock;
			endedDigSince = digSince;
			endedDigKind = digKind;
			digBlock = null;
		}
		if (clickDown && digBlock == null) {
			digBlock = under;
			digSince = ticks;
			digKind = kindKey(level.getBlockState(under));
		}
		clickWasDown = clickDown;
		checkLeaving(level);

		if (target != null && !wanted(level.getBlockState(target))) {
			// Broken (it is bedrock now, until it grows back) or gone some other way.
			mined++;
			if (target.equals(endedDig)) {
				learn(endedDigKind, ticks - endedDigSince);
				endedDig = null;
			}
			lastMined = target;
			target = null;
			flickAt = -1;
			afterBreak = true;
			waitTicks = reactionTicks();
		}
		if (target != null && s().pingGlide && glide(player, level, hand)) {
			return;
		}
		if (turn != null && hand.playing() == turn && !hand.hasLanded(turn)) {
			status = "Mining";
			return;
		}
		if (turn != null && hand.playing() == turn && !s().flicks) {
			// Landed: the hand model would go on settling a little after its click. Mining, the view holds still instead.
			hand.rest();
		}
		if (target != null) {
			ticksOnTarget++;
			if (ticksOnTarget > MOST_TICKS_ON_A_BLOCK) {
				skipped.add(new long[] {target.asLong(), ticks + SKIP_TICKS});
				PathWalkerClient.LOGGER.info("[{}] gave up on {} after {} ticks", tag, target.toShortString(), ticksOnTarget);
				target = null;
			} else {
				// Landed beside it on another block to mine is as good: that one is mined first, then this one.
				if (onWanted && !under.equals(target) && minecraft.hitResult instanceof BlockHitResult landed && wellInside(landed)) {
					// Landed on another block to mine beside it: that is the one being broken now, as a hand would take it.
					target = under;
					aim = minecraft.hitResult.getLocation();
					ticksOnTarget = 0;
				}
				// Off the block it means to mine (on stone, on air, or at the very edge of another): put right in a moment.
				offTicks = under != null && under.equals(target) ? 0 : offTicks + 1;
				if (offTicks >= OFF_TICKS_BEFORE_AGAIN) {
					offTicks = 0;
					flickAt = -1;
					aimAt(player, hand, target, "chain");
				} else if (onWanted && under.equals(target)) {
					// Breaking it: as the player's own hand, a flick or two soon after landing, then still until it breaks.
					drift(player, hand);
				}
				return;
			}
		}
		if (waitTicks > 0) {
			waitTicks--;
			return;
		}
		Choice next = upcoming(player, level, null);
		if (next == null) {
			status = "Waiting for blocks to grow back";
			waitTicks = WAIT_LOOK_TICKS;
			return;
		}
		target = next.pos;
		ticksOnTarget = 0;
		offTicks = 0;
		flickAt = -1;
		status = "Mining";
		aim(player, hand, next, "chain", Double.NaN);
		upcoming = null;
		afterBreak = false;
	}

	private record Choice(BlockPos pos, Vec3 point, double turn, double radius, double cost) {}

	/** Of the blocks to mine in reach and in sight, the one the smallest turn away (with a little chance in it), or null. */
	private Choice choose(LocalPlayer player, ClientLevel level) {
		return choose(player, level, null);
	}

	/** As choose, leaving out one block (the one about to break). */
	private Choice choose(LocalPlayer player, ClientLevel level, BlockPos leaveOut) {
		Vec3 eye = player.getEyePosition();
		double reach = player.blockInteractionRange();
		int r = (int) Math.ceil(reach);
		BlockPos centre = BlockPos.containing(eye);
		Choice best = null;
		double bestScore = Double.POSITIVE_INFINITY;
		for (BlockPos pos : BlockPos.betweenClosed(centre.offset(-r, -r, -r), centre.offset(r, r, r))) {
			if (!wanted(level.getBlockState(pos)) || isSkipped(pos) || pos.equals(leaveOut)) {
				continue;
			}
			Choice aimed = bestAim(player, level, pos.immutable(), eye, reach);
			if (aimed == null) {
				continue;
			}
			// Beside the block just mined counts as a smaller turn: it works along the vein rather than hopping about it.
			boolean beside = s().followVein && lastMined != null && Math.abs(pos.getX() - lastMined.getX()) <= 1 && Math.abs(pos.getY() - lastMined.getY()) <= 1 && Math.abs(pos.getZ() - lastMined.getZ()) <= 1;
			// Quick blocks first (gray): the most blocks a minute. A tick of breaking counts as DEGREES_A_TICK of turning.
			double score = aimed.cost + random.nextDouble() * 4.0 - (beside ? BESIDE_BONUS : 0.0) + (s().quickFirst ? expectedTicks(kindKey(level.getBlockState(pos))) * DEGREES_A_TICK : 0.0);
			if (score < bestScore) {
				bestScore = score;
				best = aimed;
			}
		}
		return best;
	}

	/**
	 * Where to aim at a block from here, or null when no face of it can be seen well enough within reach. Of its open faces
	 * that face the eye, each gets the spot where the crosshair would meet it if the view went straight on, pulled AIM_INNER
	 * inside its edges (a little different each time): the shortest turn that still lands well on it, as a hand goes for the
	 * near part of the next block rather than its middle. The spot counts only if it and a ring AIM_MARGIN round it can all
	 * be seen, so a hand landing within the radius given is on the block. A face seen side on (a sliver) costs more.
	 */
	private Choice bestAim(LocalPlayer player, ClientLevel level, BlockPos pos, Vec3 eye, double reach) {
		if (Vec3.atCenterOf(pos).distanceTo(eye) > reach + 0.9) {
			return null;
		}
		Vec3 look = Vec3.directionFromRotation(player.getXRot(), player.getYRot());
		Choice best = null;
		for (Direction face : Direction.values()) {
			if (level.getBlockState(pos.relative(face)).isSolidRender()) {
				continue;
			}
			Vec3 middle = facePoint(pos, face, 0, 0);
			Vec3 normal = new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
			Vec3 toEye = eye.subtract(middle);
			double facing = normal.dot(toEye.normalize());
			if (facing < LEAST_FACING) {
				continue;
			}
			// Where the view, gone straight on, meets the face's plane, along the face.
			double u = 0.0;
			double v = 0.0;
			double towards = look.dot(normal);
			if (towards < -1.0E-3) {
				Vec3 met = eye.add(look.scale(middle.subtract(eye).dot(normal) / towards)).subtract(middle);
				u = face.getAxis() == Direction.Axis.X ? met.y : met.x;
				v = face.getAxis() == Direction.Axis.Z ? met.y : met.z;
			}
			double inner = 0.5 - AIM_INNER;
			// Not the same spot every time: from the near spot, a random part of the way (SPOT_LEAST to SPOT_MOST) toward a
			// random spot on the face, so it lands somewhere new on each block but stays on the side it comes from.
			double pull = SPOT_LEAST + random.nextDouble() * (SPOT_MOST - SPOT_LEAST);
			u = Math.clamp(u, -inner, inner);
			v = Math.clamp(v, -inner, inner);
			u = Math.clamp(u + ((random.nextDouble() * 2.0 - 1.0) * inner - u) * pull + (random.nextDouble() * 2.0 - 1.0) * AIM_JITTER, -inner, inner);
			v = Math.clamp(v + ((random.nextDouble() * 2.0 - 1.0) * inner - v) * pull + (random.nextDouble() * 2.0 - 1.0) * AIM_JITTER, -inner, inner);
			for (int k = 0; k < 2; k++, u = 0.0, v = 0.0) {
				Vec3 point = facePoint(pos, face, u, v);
				if (point.distanceTo(eye) > reach - 0.1 || !seenAt(player, level, pos, eye, point)) {
					continue;
				}
				boolean ring = seenAt(player, level, pos, eye, facePoint(pos, face, u + AIM_MARGIN, v)) && seenAt(player, level, pos, eye, facePoint(pos, face, u - AIM_MARGIN, v))
					&& seenAt(player, level, pos, eye, facePoint(pos, face, u, v + AIM_MARGIN)) && seenAt(player, level, pos, eye, facePoint(pos, face, u, v - AIM_MARGIN));
				if (!ring) {
					continue;
				}
				double size = turnSize(player.getYRot(), player.getXRot(), point.subtract(eye));
				double cost = size + (1.0 - facing) * SLIVER_COST + (facing < THIN_FACING ? THIN_COST : 0.0);
				// Seen at a slant, a margin along the face is narrower across the view.
				double radius = Math.clamp(Math.toDegrees(Math.atan2(AIM_MARGIN * facing, point.distanceTo(eye))), LEAST_RADIUS, MOST_RADIUS);
				if (best == null || cost < best.cost) {
					best = new Choice(pos, point, size, radius, cost);
				}
				break;
			}
		}
		return best;
	}

	/** Whether a line from the eye to this point meets the block first. */
	private boolean seenAt(LocalPlayer player, ClientLevel level, BlockPos pos, Vec3 eye, Vec3 point) {
		BlockHitResult hit = level.clip(new ClipContext(eye, point.add(point.subtract(eye).normalize().scale(0.05)), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
		return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos);
	}

	/** A point on a face of the block: its middle moved u and v along the face (each -0.5 to 0.5). */
	private static Vec3 facePoint(BlockPos pos, Direction face, double u, double v) {
		double x = pos.getX() + 0.5 + face.getStepX() * 0.5;
		double y = pos.getY() + 0.5 + face.getStepY() * 0.5;
		double z = pos.getZ() + 0.5 + face.getStepZ() * 0.5;
		switch (face.getAxis()) {
			case X -> { y += u; z += v; }
			case Y -> { x += u; z += v; }
			default -> { x += u; y += v; }
		}
		return new Vec3(x, y, z);
	}

	/** Turns to the block again from wherever the view is: a quick flick when it is near, a turn of the hand when not. */
	private void aimAt(LocalPlayer player, Hand hand, BlockPos pos, String kind) {
		Choice aimed = bestAim(player, minecraft.level, pos, player.getEyePosition(), player.blockInteractionRange());
		if (aimed == null) {
			skipped.add(new long[] {pos.asLong(), ticks + SKIP_TICKS});
			target = null;
			return;
		}
		if (aimed.turn <= CORRECT_BY_FLICK_DEGREES) {
			Vec3 to = aimed.point.subtract(player.getEyePosition());
			aim = aimed.point;
			turn = hand.flick(player.getYRot(), player.getXRot(), yawOf(to), pitchOf(to), Math.clamp(sample(FLICK_MS), 70.0, 170.0));
			hand.play(turn);
			debugTurn("correct by flick", pos, aimed.point, yawOf(to), pitchOf(to));
			return;
		}
		aim(player, hand, aimed, kind, Double.NaN);
	}

	/** Turns to the choice's point. radius: how far off it the hand may land, in degrees; NaN for the choice's own. */
	private void aim(LocalPlayer player, Hand hand, Choice choice, String kind, double radiusDegrees) {
		Vec3 eye = player.getEyePosition();
		Vec3 to = choice.point.subtract(eye);
		float yaw = yawOf(to);
		float pitch = pitchOf(to);
		double radius = Double.isNaN(radiusDegrees) ? choice.radius : radiusDegrees;
		aim = choice.point;
		turn = planTurn(player, hand, yaw, pitch, kind, radius);
		if (turn != null) {
			hand.play(turn);
		}
		debugTurn("turn " + kind, choice.pos, choice.point, yaw, pitch);
	}

	/**
	 * While a block breaks: the flicks the player's own hand makes (see FLICK_MS), each to a spot still on the block's face,
	 * none in the last stillBeforeMs before it is due to break.
	 */
	private void drift(LocalPlayer player, Hand hand) {
		if (!s().flicks || digBlock == null || !digBlock.equals(target)) {
			return;
		}
		if (flicksFor != digSince) {
			flicksFor = digSince;
			double share = random.nextDouble();
			flicksLeft = 0;
			for (double part : FLICK_COUNT_SHARES) {
				share -= part;
				if (share < 0.0) {
					break;
				}
				flicksLeft++;
			}
			stillBeforeMs = sample(STILL_BEFORE_BREAK_MS);
			flickAt = ticks + ticksOf(sample(FLICK_PAUSE_MS));
		}
		if (flickAt < 0 || ticks < flickAt) {
			return;
		}
		double dueMs = expectedTicks(digKind) * 50.0 - (ticks - digSince) * 50.0;
		// Still for the last stretch; a long block (blue, titanium) has room for one now and then after the first few.
		boolean room = dueMs > stillBeforeMs + 100.0;
		if (!room || flicksLeft <= 0 && dueMs < stillBeforeMs + 1500.0) {
			flickAt = -1;
			return;
		}
		double ms = sample(FLICK_MS);
		flickAt = ticks + ticksOf(ms + (flicksLeft > 0 ? sample(FLICK_PAUSE_MS) : 600.0 + random.nextDouble() * 900.0));
		flicksLeft--;
		Vec3 eye = player.getEyePosition();
		double size = sample(FLICK_DEGREES);
		for (int tries = 0; tries < 6; tries++, size *= 0.7) {
			double way = random.nextDouble() * Math.PI * 2.0;
			float yaw = (float) (player.getYRot() + size * Math.cos(way));
			float pitch = (float) Math.clamp(player.getXRot() + size * Math.sin(way), -90.0, 90.0);
			if (staysOn(player, eye, yaw, pitch)) {
				turn = hand.flick(player.getYRot(), player.getXRot(), yaw, pitch, ms);
				hand.play(turn);
				return;
			}
		}
	}

	/** Whether a view with this yaw and pitch is on the target, FLICK_EDGE inside the edges of the face it meets. */
	private boolean staysOn(LocalPlayer player, Vec3 eye, float yaw, float pitch) {
		Vec3 look = Vec3.directionFromRotation(pitch, yaw);
		BlockHitResult hit = minecraft.level.clip(new ClipContext(eye, eye.add(look.scale(player.blockInteractionRange())), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
		if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(target)) {
			return false;
		}
		Vec3 local = hit.getLocation().subtract(Vec3.atCenterOf(target));
		// The two directions along the face it hit.
		Direction.Axis across = hit.getDirection().getAxis();
		double u = across == Direction.Axis.X ? local.y : local.x;
		double v = across == Direction.Axis.Z ? local.y : local.z;
		return Math.abs(u) <= 0.5 - FLICK_EDGE && Math.abs(v) <= 0.5 - FLICK_EDGE;
	}

	/** A value from a percentile table (0, 10, 25, 50, 75, 90, 100th), sampled between them. */
	private double sample(double[] table) {
		double[] at = {0.0, 0.1, 0.25, 0.5, 0.75, 0.9, 1.0};
		double p = random.nextDouble();
		for (int i = 1; i < at.length; i++) {
			if (p <= at[i]) {
				return table[i - 1] + (table[i] - table[i - 1]) * (p - at[i - 1]) / (at[i] - at[i - 1]);
			}
		}
		return table[table.length - 1];
	}

	private static int ticksOf(double ms) {
		return (int) Math.round(ms / 50.0);
	}

	/** How long a kind of block takes to break with the tool in hand: as seen, or guessed from its strength until it has been. */
	private int expectedTicks(String kind) {
		if (kind == null) {
			return GUESS_TICKS;
		}
		Integer seen = breakTicks.get(kind);
		if (seen != null) {
			return seen;
		}
		int with = kind.indexOf(" with ");
		BlockKind of = kindOf(with < 0 ? kind : kind.substring(0, with));
		return of == null ? GUESS_TICKS : of.guessedTicks();
	}

	/** What a kind of block is keyed by for its break time: the block and the tool in hand. */
	private String kindKey(BlockState state) {
		LocalPlayer player = minecraft.player;
		return BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath() + " with " + (player == null ? "" : player.getMainHandItem().getHoverName().getString());
	}

	private void learn(String kind, int seen) {
		if (kind == null || seen <= 0 || seen > MOST_TICKS_ON_A_BLOCK) {
			return;
		}
		Integer was = breakTicks.get(kind);
		// The quickest seen: a dig that took longer had a late click or a slow server tick in it.
		if (was == null || seen < was) {
			breakTicks.put(kind, seen);
			PathWalkerClient.LOGGER.info("[{}] {} breaks in {} ticks", tag, kind, seen);
		}
	}

	/**
	 * Ping glide: the turn to the next block is begun so the crosshair leaves this one as it breaks on the server, not
	 * when the client is told it has broken (a round trip later) or later still when a hand reacts to seeing it. The
	 * hand's turn sets off after its own wait (startMs), so it is begun that much before. Only for a kind of block whose
	 * break time has been seen with this tool. Returns whether a turn was begun.
	 */
	private boolean glide(LocalPlayer player, ClientLevel level, Hand hand) {
		if (digBlock == null || !digBlock.equals(target)) {
			return false;
		}
		Integer expected = breakTicks.get(digKind);
		if (expected == null) {
			return false;
		}
		int leaveAt = digSince + expected - Math.max(0, pingTicks() - 1);
		if (ticks < leaveAt - MOST_GLIDE_START_TICKS) {
			return false;
		}
		Choice next = upcoming(player, level, target);
		if (next == null) {
			return false;
		}
		Vec3 to = next.point.subtract(player.getEyePosition());
		double radius = next.radius;
		Hand.Turn planned = planTurn(player, hand, yawOf(to), pitchOf(to), "chain", radius);
		// Begun so the crosshair crosses off this block as it breaks: the view is already on its way while the block's
		// last moments go, as a hand that knows when it will go.
		// A turn begun now starts with the next frame, half a tick on; it should cross off at the break, not a tick or two after.
		if (planned == null || ticks + 0.5 + leavesAfterMs(player, level, planned, target) / 50.0 < leaveAt - 0.5) {
			return false;
		}
		upcoming = null;
		leaving.add(new Object[] {target, ticks, digKind});
		leftBlock = target;
		leftAim = aim;
		glides++;
		lastMined = target;
		target = next.pos;
		aim = next.point;
		ticksOnTarget = 0;
		offTicks = 0;
		flickAt = -1;
		turn = planned;
		hand.play(planned);
		debugTurn("glide", next.pos, next.point, yawOf(to), pitchOf(to));
		return true;
	}

	/**
	 * A turn to this mark that is not one of the model's crawls. A spot with a tiny landing radius (a face seen almost side
	 * on) can make the hand take a long, creeping aim at it: an 11 degree turn over a second and a half, the view wandering
	 * the whole way. A hand going for a block does not do that. Such a turn is asked for again, with the landing area made
	 * larger each time; if it still crawls, a quick straight flick to the spot, as the player's own hand gives.
	 */
	private Hand.Turn planTurn(LocalPlayer player, Hand hand, float yaw, float pitch, String kind, double radius) {
		double degrees = Math.hypot(Mth.wrapDegrees(yaw - player.getYRot()), pitch - player.getXRot());
		double most = Math.max(MOST_TURN_MS, CRAWL_TIMES * hand.slowMs(degrees, s().turnSpeed));
		double r = radius;
		for (int tries = 0; tries < 4; tries++, r = Math.max(r * 2.0, 0.5)) {
			Hand.Turn planned = hand.plan(player.getYRot(), player.getXRot(), yaw, pitch, kind, r, s().turnSpeed);
			if (planned == null || planned.clickMs() <= most) {
				return planned;
			}
			if (DEBUG) {
				PathWalkerClient.LOGGER.info("[{}] t{} a {} degree turn would take {} ms (most {}), radius {}: asked again", tag, ticks, fmt(degrees), fmt(planned.clickMs()), fmt(most), fmt(r));
			}
		}
		return hand.flick(player.getYRot(), player.getXRot(), yaw, pitch, Math.clamp(90.0 + 9.0 * degrees, 110.0, 380.0) / Math.max(0.5, s().turnSpeed));
	}

	private void debugTurn(String what, BlockPos pos, Vec3 point, float yaw, float pitch) {
		LocalPlayer player = minecraft.player;
		if (!DEBUG || player == null) {
			return;
		}
		Vec3 eye = player.getEyePosition();
		PathWalkerClient.LOGGER.info("[{}] t{} {} to {} point {} {} {} from view {} {} to mark {} {}; turn {} radius {} lands {} {} (start {} ms, click {} ms); eye {} {} {}", tag, ticks, what, pos.toShortString(),
			fmt(point.x), fmt(point.y), fmt(point.z), fmt(player.getYRot()), fmt(player.getXRot()), fmt(yaw), fmt(pitch),
			turn == null ? "none" : turn.kind(), turn == null ? "" : fmt(turn.radius()), turn == null ? "" : fmt(turn.landYaw()), turn == null ? "" : fmt(turn.landPitch()),
			turn == null ? "" : fmt(turn.startMs()), turn == null ? "" : fmt(turn.clickMs()), fmt(eye.x), fmt(eye.y), fmt(eye.z));
	}

	private static String fmt(double v) {
		return String.format(java.util.Locale.ROOT, "%.2f", v);
	}

	/** How long after a turn is begun the crosshair goes off this block: the turn's click if it never does. */
	private double leavesAfterMs(LocalPlayer player, ClientLevel level, Hand.Turn planned, BlockPos from) {
		Vec3 eye = player.getEyePosition();
		double reach = player.blockInteractionRange();
		for (double ms = planned.startMs(); ms < planned.clickMs(); ms += 10.0) {
			Vec3 look = Vec3.directionFromRotation(planned.pitchAt(ms), planned.yawAt(ms));
			BlockHitResult hit = level.clip(new ClipContext(eye, eye.add(look.scale(reach)), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
			if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(from)) {
				return ms;
			}
		}
		return planned.clickMs();
	}

	/** Blocks a glide left: counted once seen broken; one still there a while later was left too early, so its kind is held longer next time. */
	private void checkLeaving(ClientLevel level) {
		for (var it = leaving.iterator(); it.hasNext();) {
			Object[] left = it.next();
			BlockPos pos = (BlockPos) left[0];
			if (!wanted(level.getBlockState(pos))) {
				mined++;
				it.remove();
			} else if (ticks - (int) left[1] > GLIDE_CHECK_TICKS) {
				String kind = (String) left[2];
				breakTicks.computeIfPresent(kind, (k, v) -> v + GLIDE_LATER_TICKS);
				glidesEarly++;
				PathWalkerClient.LOGGER.info("[{}] left {} too early: {} now held {} ticks", tag, pos.toShortString(), kind, breakTicks.get(kind));
				it.remove();
			}
		}
	}

	/** The round trip to the server, in ticks. */
	private int pingTicks() {
		var connection = minecraft.getConnection();
		var info = connection == null || minecraft.player == null ? null : connection.getPlayerInfo(minecraft.player.getUUID());
		return info == null ? 0 : (int) Math.round(info.getLatency() / 50.0);
	}

	/**
	 * How long it waits after a block breaks before asking the hand for the next turn, in ticks. The hand's own "reaction"
	 * turn already sets off after the player's own reaction time; this is only a moment more, nothing more.
	 */
	private int reactionTicks() {
		double ms = Math.min(150.0, Math.abs(random.nextGaussian()) * 60.0);
		return (int) Math.round(ms / 50.0);
	}

	/** Whether the crosshair meets the block it is on at least ADOPT_INSIDE inside that face's edges. */
	private static boolean wellInside(BlockHitResult hit) {
		Vec3 local = hit.getLocation().subtract(Vec3.atCenterOf(hit.getBlockPos()));
		Direction.Axis across = hit.getDirection().getAxis();
		double u = across == Direction.Axis.X ? local.y : local.x;
		double v = across == Direction.Axis.Z ? local.y : local.z;
		return Math.abs(u) <= 0.5 - ADOPT_INSIDE && Math.abs(v) <= 0.5 - ADOPT_INSIDE;
	}

	private BlockPos crosshairBlock(LocalPlayer player) {
		HitResult hit = minecraft.hitResult;
		if (hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK) {
			return block.getBlockPos();
		}
		return null;
	}

	private boolean wanted(BlockState state) {
		if (state.isAir()) {
			return false;
		}
		BlockKind kind = kindOf(BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath());
		return kind != null && s().mines(kind);
	}

	/** The kind a block is of, by its name (minecraft:...), or null. */
	private BlockKind kindOf(String block) {
		for (BlockKind kind : kinds) {
			if (kind.blocks().contains(block)) {
				return kind;
			}
		}
		return null;
	}

	private boolean isSkipped(BlockPos pos) {
		long key = pos.asLong();
		for (long[] s : skipped) {
			if (s[0] == key) {
				return true;
			}
		}
		return false;
	}

	private static float yawOf(Vec3 to) {
		return (float) Math.toDegrees(Math.atan2(-to.x, to.z));
	}

	private static float pitchOf(Vec3 to) {
		return (float) -Math.toDegrees(Math.atan2(to.y, Math.sqrt(to.x * to.x + to.z * to.z)));
	}

	private static double turnSize(float viewYaw, float viewPitch, Vec3 to) {
		return Math.hypot(Mth.wrapDegrees(yawOf(to) - viewYaw), pitchOf(to) - viewPitch);
	}

	private void say(String text) {
		PathWalkerClient.LOGGER.info("[{}] {}", tag, text);
		if (minecraft.player != null) {
			minecraft.player.sendSystemMessage(Component.literal(text));
		}
	}
}
