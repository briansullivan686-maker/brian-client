package com.pathwalker.mining;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.PathWalkerConfig;
import java.util.Random;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * The harvest engine: farming as the user farms (their second recording of 2026-12-12, the Hub's wheat). The view swings
 * back and forth across the crops ahead with the click held, never stopping, and every so often W is tapped for a step
 * as the swing crosses the way it is going. Each step goes toward the most grown crops ahead; where none are in reach
 * it walks on to the nearest. The swings are drawn a frame at a time (onFrame). It drives the keys itself (no route, no
 * PathWalker) and only ever steps onto the field's own ground at its own
 * level, so it never drops, climbs, or walks into water, a wall or off the field.
 *
 * A miner on it is this engine with its blocks and tool (WalkBlocks, with the ground they stand on as the floor) and its
 * settings (HarvestSettings); see Farmer.
 */
public class HarvestEngine {
	/** PATHWALKER_SAND_DEBUG: every step and swing logged. */
	private static final boolean DEBUG = System.getenv("PATHWALKER_SAND_DEBUG") != null;
	/** How far crops are broken from where the player stands, in blocks (the game's reach, less a little). */
	private static final double REACH = 4.3;
	/** How far it looks for grown crops to walk on to when none are in reach. */
	private static final int FAR = 20;

	protected final Minecraft minecraft;
	private final PathWalkerConfig config;
	private final String name;
	private final String tag;
	private final WalkBlocks blocks;
	private final Supplier<HarvestSettings> settings;
	private final Random random = new Random();

	private boolean on = true;
	private boolean farming;
	private String status = "Idle";
	private ClientLevel level;
	private int ticks;

	/** The way it is going, in degrees (yaw): the middle of the swings. */
	private double heading;
	/** The swing now going: from, to, when it began (System.nanoTime) and how long it takes, in seconds. */
	private double swingYaw0, swingPitch0, swingYaw1, swingPitch1, swingSeconds;
	private long swingStart;
	private boolean swinging;
	/** This swing's unevenness: the hitch along it (degrees, and where it falls) and the pitch's wander (degrees). */
	private double wobbleYaw, wobblePhase, wobblePitch;
	/** Which way the pitch leans over a swing: down a little on one side, up on the other, as the user's arm does. */
	private double tilt;
	/** A step to take during this swing: W held this many ticks more, once the view comes round to the heading. */
	private int stepTicks;
	/** Ticks since the step was chosen. */
	private int stepAge;
	// Ticks stood at this spot (no step, no walk on), and how long it may stand at this one.
	private int spotTicks;
	private int spotLimit = 16;
	/** Walking on to grown crops further off (null: farming where it stands). */
	private Vec3 walkTo;
	/** The walk on is a stroll to another field over the ground between (a path, grass), not over this field: walked as the user walks, no PathWalker. */
	private boolean stroll;
	private int strollLimit;
	/** The last crop walked on to, and how many were broken then. */
	private Vec3 lastWalkTo;
	private int walkBroken;
	private int walkTicks;
	private Vec3 lastPosition;
	private int idleTicks;
	/** Ticks until the field's outline is mapped again. */
	private int fieldTicks;
	private int steps;
	private int sweeps;
	private int walks;
	private int travels;
	/** Walking to the next field with PathWalker (null: not), and for how long. */
	private BlockPos travelGoal;
	private int travelTicks;
	/** Fields it could not get to, left out after. */
	private final java.util.List<BlockPos> unreachable = new java.util.ArrayList<>();
	/** Crops it could not hit (BlockPos keys), left out after. */
	// Crops it could not hit, with where it stood: left out from about there only (from somewhere else, up a terrace or
	// round a wall, they may be in sight); left out for good once missed from two places.
	private final java.util.Map<Long, Vec3> ignoredAt = new java.util.HashMap<>();
	private final java.util.Map<Long, Integer> ignoredTimes = new java.util.HashMap<>();

	private void ignore(long key) {
		LocalPlayer player = minecraft.player;
		Vec3 at = player == null ? Vec3.ZERO : player.position();
		Vec3 before = ignoredAt.get(key);
		if (before == null || before.distanceTo(at) >= 4.0) {
			ignoredTimes.merge(key, 1, Integer::sum);
		}
		ignoredAt.put(key, at);
	}

	private boolean isIgnored(long key) {
		Vec3 at = ignoredAt.get(key);
		if (at == null) {
			return false;
		}
		LocalPlayer player = minecraft.player;
		return ignoredTimes.getOrDefault(key, 0) >= 2 || player == null || at.distanceTo(player.position()) < 4.0;
	}
	private int lastBroken;
	/** The crops the swing now going is aimed at, how many were broken when it began, and swings in a row that broke none. */
	private long[] swingKeys = new long[0];
	private int swingBroken;
	private int misses;
	private int sinceBreak;

	public HarvestEngine(Minecraft minecraft, PathWalkerConfig config, String name, String tag, WalkBlocks blocks, Supplier<HarvestSettings> settings) {
		this.minecraft = minecraft;
		this.config = config;
		this.name = name;
		this.tag = tag;
		this.blocks = blocks;
		this.settings = settings;
	}

	public HarvestSettings settings() {
		return settings.get();
	}

	public WalkBlocks blocks() {
		return blocks;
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

	public boolean isMining() {
		return farming;
	}

	public String status() {
		return status;
	}

	public int steps() {
		return steps;
	}

	public int sweeps() {
		return sweeps;
	}

	public int walks() {
		return walks;
	}

	public int travels() {
		return travels;
	}

	/** Ticks since it started. */
	public int ticks() {
		return ticks;
	}

	public void toggle() {
		if (farming) {
			stop("Stopped");
		} else {
			start();
		}
	}

	/** Starts where the player stands. Says why not when it can't. */
	public boolean start() {
		LocalPlayer player = minecraft.player;
		if (player == null || minecraft.level == null) {
			return false;
		}
		if (farming) {
			return true;
		}
		if (!on) {
			return false;
		}
		if (PathWalkerClient.navigation().isActive()) {
			return refuse("stop the trip first");
		}
		int slot = toolSlot(player);
		if (slot < 0) {
			return refuse("put a " + blocks.toolName() + " in your hotbar");
		}
		level = minecraft.level;
		int floor = floorY(player);
		if (!field(player.getBlockX(), player.getBlockZ(), floor) || grownNear(player.position(), floor, 8) < 4) {
			return refuse("stand in a field of " + blocks.what() + " to start (" + (field(player.getBlockX(), player.getBlockZ(), floor) ? grownNear(player.position(), floor, 8) + " grown near" : "not on the field's ground at " + floor) + ")");
		}
		if (player.getInventory().getSelectedSlot() != slot) {
			player.getInventory().setSelectedSlot(slot);
		}
		farming = true;
		status = "Farming";
		ticks = 0;
		steps = 0;
		sweeps = 0;
		walks = 0;
		idleTicks = 0;
		stepTicks = 0;
		walkTo = null;
		stroll = false;
		lastFloor = Integer.MIN_VALUE;
		travelGoal = null;
		travels = 0;
		unreachable.clear();
		ignoredAt.clear();
		ignoredTimes.clear();
		swingKeys = new long[0];
		misses = 0;
		lastBroken = 0;
		sinceBreak = 0;
		fieldTicks = 0;
		heading = player.getYRot();
		tilt = (random.nextBoolean() ? 1.0 : -1.0) * (2.0 + random.nextDouble());
		lastPosition = player.position();
		config.miningNow = true;
		MinedBlocks.use(blocks);
		MinedBlocks.resetCount();
		swinging = false;
		planSwing(player);
		say(name + ": started");
		PathWalkerClient.LOGGER.info("[" + tag + "] start at {} {} {}", String.format("%.1f", player.getX()), floor, String.format("%.1f", player.getZ()));
		return true;
	}

	public void stop(String why) {
		if (!farming) {
			return;
		}
		farming = false;
		status = why;
		config.miningNow = false;
		var o = minecraft.options;
		o.keyUp.setDown(false);
		o.keyAttack.setDown(false);
		o.keyJump.setDown(false);
		swinging = false;
		if (travelGoal != null) {
			travelGoal = null;
			PathWalkerClient.navigation().stop();
		}
		FarmView.clear();
		say(name + ": " + Character.toLowerCase(why.charAt(0)) + why.substring(1));
		PathWalkerClient.LOGGER.info("[" + tag + "] stopped: {} after {} ticks, {} steps, {} swings, {} walks on, {} fields walked to, {} broken", why, ticks, steps, sweeps, walks, travels, MinedBlocks.count());
	}

	/** Once a game tick, before the player moves: the keys. The view is the swing's, moved every frame (onFrame). */
	public void tick() {
		if (!farming) {
			return;
		}
		LocalPlayer player = minecraft.player;
		if (player == null || minecraft.level == null || minecraft.level != level || !player.isAlive()) {
			stop("The world changed");
			return;
		}
		if (minecraft.gui.screen() != null) {
			stop("A screen opened");
			return;
		}
		if (!blocks.tool().test(player.getInventory().getSelectedItem())) {
			stop("The " + blocks.toolName() + " is not in hand");
			return;
		}
		if (player.position().distanceTo(lastPosition) > 4.0) {
			stop("Moved away");
			return;
		}
		lastPosition = player.position();
		ticks++;
		if (travelGoal != null) {
			travelTick(player);
			return;
		}
		if (fieldTicks-- <= 0) {
			fieldTicks = 100;
			FarmView.field(outline(player.getBlockX(), player.getBlockZ(), floorY(player)));
		}
		// Walking, never a sprint: and no double tap of W left open to start one (each step lets go of W and presses it again).
		((com.pathwalker.movement.mixin.SprintTimerAccessor) player).pathwalker$setSprintTriggerTime(0);
		if (player.isSprinting()) {
			player.setSprinting(false);
		}
		minecraft.options.keySprint.setDown(false);
		// The click held, as the user's is, but let go while the crosshair is on anything but grown crops, the field's
		// ground or the open air: never leaves, grass, a wall, a seedling, or someone standing there.
		boolean click = true;
		if (minecraft.hitResult instanceof net.minecraft.world.phys.BlockHitResult hit && hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK) {
			BlockState aimed = level.getBlockState(hit.getBlockPos());
			click = blocks.breaks().test(aimed) && !isIgnored(hit.getBlockPos().asLong()) || blocks.floor().test(aimed);
		} else if (minecraft.hitResult != null && minecraft.hitResult.getType() == net.minecraft.world.phys.HitResult.Type.ENTITY) {
			click = false;
		}
		minecraft.options.keyAttack.setDown(click);
		int floor = floorY(player);
		// Crops it cannot hit (nothing broken for 8 s with them in reach) are left out, so it moves on from them.
		int broken = MinedBlocks.count();
		if (broken != lastBroken) {
			lastBroken = broken;
			sinceBreak = 0;
		} else if (++sinceBreak > 160) {
			sinceBreak = 0;
			int left = ignoreNear(player.position(), floor);
			PathWalkerClient.LOGGER.info("[" + tag + "] nothing broken for 8 s: {} grown crops here left out", left);
		}
		boolean w = false;
		boolean jump = false;
		if (walkTo != null) {
			// Walking on to the crops further off, the view swinging gently about the way there.
			walkTicks++;
			double left = Math.hypot(walkTo.x - player.getX(), walkTo.z - player.getZ());
			// W while the view is near the way there and the way is open; the way shut, the walk is over (no standing about).
			boolean open = stroll ? passable(player.position(), dir(heading), floor, 0.9) != null : clear(player.position(), dir(heading), floor, 0.9);
			// (A stroll keeps W down its first half second whatever the view: no hitch as PathWalker hands over.)
			w = open && (Math.abs(Mth.wrapDegrees(player.getYRot() - heading)) < 25.0 || stroll && walkTicks < 10);
			// (A stroll goes on right into the crops, cutting as they come in reach, not stopping at the edge.)
			if (left < (stroll ? 1.5 : REACH - 1.0) || walkTicks > (stroll ? strollLimit : 60) || !open) {
				walkTo = null;
				w = false;
				if (stroll) {
					stroll = false;
					config.miningNow = true;
					spotTicks = 0;
				}
			}
		} else if (stepTicks <= 0) {
			spotTicks++;
		}
		if (walkTo == null && stepTicks > 0) {
			// A step: W while the view is near the way it goes (the swing carries it across), and the way is field.
			boolean facing = Math.abs(Mth.wrapDegrees(player.getYRot() - heading)) < 35.0;
			w = facing && passable(player.position(), dir(player.getYRot()), floor, 0.9) != null;
			if (w) {
				stepTicks--;
			}
			// A step the field's edge cuts short (it can't finish in 1.5 s) is dropped: the next swing chooses again.
			if (++stepAge > 30) {
				stepTicks = 0;
			}
		}
		// A terrace step just ahead while walking: a hop up it as the user hops, W still down.
		if (w && (stroll || stepTicks > 0) && player.onGround()) {
			Vec3 ahead = player.position().add(dir(heading).scale(0.9));
			Integer top = groundAt(Mth.floor(ahead.x), Mth.floor(ahead.z), floor, jumpUp(player));
			jump = top != null && top > floor;
		}
		minecraft.options.keyUp.setDown(w);
		minecraft.options.keyJump.setDown(jump);
		// A swing that has ended (the frames stopped: the window hidden) is followed on here.
		if (!swinging) {
			planSwing(player);
		}
		if (DEBUG && ticks % 10 == 0) {
			PathWalkerClient.LOGGER.info("[" + tag + "-tick] t{} {} {} yaw {} pitch {} heading {} speed {}{}", ticks, String.format("%.2f", player.getX()),
				String.format("%.2f", player.getZ()), String.format("%.1f", player.getYRot()), String.format("%.1f", player.getXRot()), String.format("%.0f", heading),
				String.format("%.1f", Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z) * 20.0), w ? " W" : "");
		}
	}

	/**
	 * The next swing, as the last ends: the view never stops, as the user's never does (their recording: about 100
	 * degrees one way in a third to half a second, straight back the other way, the pitch dipping a few degrees on one
	 * side and rising on the other). It swings to the other side of the heading, as far as the grown crops it can hit on
	 * that side (a few degrees past the last), looking down at how far off they are. When too few are left to hit here,
	 * the swing carries a step: a new heading, toward the most grown crops (next), W going down as the view crosses it.
	 */
	private void planSwing(LocalPlayer player) {
		HarvestSettings s = settings.get();
		int floor = floorY(player);
		// Two swings in a row at crops that broke none: those crops can't be hit from here (behind something), left out.
		if (swingKeys.length > 0 && MinedBlocks.count() == swingBroken) {
			if (++misses >= 2) {
				for (long key : swingKeys) {
					ignore(key);
				}
				PathWalkerClient.LOGGER.info("[" + tag + "] two swings broke nothing: {} crops left out", swingKeys.length);
				misses = 0;
			}
		} else if (MinedBlocks.count() != swingBroken) {
			misses = 0;
		}
		double view = player.getYRot();
		if (walkTo == null && stepTicks <= 0) {
			// The user never stands to clear a spot: about a second at most (their recording: one stand of over 1.5 s in 32 s),
			// then a step on, sweeping as they go; what is left behind is got on the way round.
			Targets here = targets(player, floor, 0.0);
			if (here.count < 4 || spotTicks > spotLimit) {
				boolean restless = spotTicks > spotLimit;
				spotTicks = 0;
				spotLimit = 10 + random.nextInt(14);
				next(player, floor, restless);
			}
		}
		double side = Mth.wrapDegrees(view - heading) >= 0.0 ? -1.0 : 1.0;
		double reach;
		double pitch;
		long[] shown;
		Targets ahead = walkTo != null && stroll ? targets(player, floor, side) : null;
		if (walkTo != null && (ahead == null || ahead.count == 0)) {
			reach = 3.0 + 4.0 * random.nextDouble();
			// Walking over to another field the view is up a little, ahead, as the user's is.
			pitch = stroll ? Math.max(5.0, s.pitch - 7.0) : s.pitch;
			shown = new long[0];
		} else {
			Targets that = ahead != null ? ahead : targets(player, floor, side);
			// The swing goes as far as the crops on that side and a little past, no further: the user's never sweeps bare
			// ground. With none that side, the view only eases a few degrees past the way it goes.
			reach = that.count == 0 ? 2.0 + 4.0 * random.nextDouble() : Math.clamp(that.extent + 3.0 + 4.0 * random.nextDouble(), 8.0, Math.max(25.0, s.sweep * 1.4));
			pitch = that.count == 0 ? s.pitch : that.pitch(s.pitch);
			shown = that.keys;
		}
		swingYaw0 = view;
		swingPitch0 = player.getXRot();
		// Never onto a wall or a bush close by: the swing ends short of it (a player's view stays on the crops).
		double pitchAt = Math.clamp(pitch, 3.0, 60.0);
		while (reach > 8.0 && blockedView(player, heading + side * reach, pitchAt)) {
			reach = Math.max(5.0, reach - 6.0);
		}
		swingYaw1 = view + Mth.wrapDegrees(heading + side * reach - view);
		swingPitch1 = Math.clamp(pitch - side * tilt * 0.5 + random.nextGaussian() * 0.8, 3.0, 60.0);
		double degrees = Math.abs(swingYaw1 - swingYaw0);
		// A short one is an easy drift, not a flick.
		double base = degrees < 20.0 ? Math.max(0.12 + degrees / 330.0, 0.35 + 0.3 * random.nextDouble()) : 0.12 + degrees / 330.0;
		swingSeconds = Math.clamp(base * (0.9 + 0.2 * random.nextDouble()) / Math.clamp(s.turnSpeed, 0.5, 2.0), 0.15, 1.0);
		wobbleYaw = random.nextGaussian() * 0.04 * degrees;
		wobblePitch = random.nextGaussian() * 1.0;
		wobblePhase = random.nextDouble() * Math.PI * 2.0;
		swingStart = System.nanoTime();
		swinging = true;
		sweeps++;
		swingKeys = shown;
		swingBroken = MinedBlocks.count();
		FarmView.targets(shown);
	}

	/** Once a frame drawn: the view along the swing, so it moves as smoothly as the screen draws; the next swing as it ends. */
	public void onFrame() {
		LocalPlayer player = minecraft.player;
		if (!farming || !swinging || travelGoal != null || player == null) {
			return;
		}
		double t = Math.min(1.0, (System.nanoTime() - swingStart) / 1.0E9 / swingSeconds);
		// Quick to get going, longer to come round, as the user's swings are: minimum jerk on time bent a little.
		double u = Math.pow(t, 0.85);
		double e = u * u * u * (10.0 - 15.0 * u + 6.0 * u * u);
		// A hand is never quite even: a little hitch along the swing and the pitch wandering a degree or so (nothing at
		// either end, so each swing still starts and ends where it was meant to).
		double bell = Math.sin(Math.PI * t);
		double yaw = swingYaw0 + (swingYaw1 - swingYaw0) * e + wobbleYaw * bell * bell * Math.sin(2.0 * Math.PI * t + wobblePhase);
		double pitch = swingPitch0 + (swingPitch1 - swingPitch0) * e + wobblePitch * bell;
		float dYaw = (float) Mth.wrapDegrees(yaw - player.getYRot());
		float dPitch = (float) (pitch - player.getXRot());
		com.pathwalker.view.ViewWatch.note("harvest");
		player.turn(dYaw / 0.15, dPitch / 0.15);
		if (t >= 1.0) {
			swinging = false;
			planSwing(player);
		}
	}

	/**
	 * After too few crops are left to hit here: the next step. Each way it could go (every 10 degrees, the step clear over
	 * the field) is scored by the grown crops it could reach from where it would stand, and a little for those further on
	 * that way (so it heads for the thick of them, not into a pocket), less a little for turning. None near: a walk on to
	 * the nearest grown crops; none at all: a wait for them to grow.
	 */
	private void next(LocalPlayer player, int floor, boolean restless) {
		HarvestSettings s = settings.get();
		Vec3 here = player.position();
		double best = Double.NEGATIVE_INFINITY;
		double bestYaw = heading;
		int bestNear = 0;
		int bestFar = 0;
		int[] whyNot = new int[4];
		for (int k = 0; k < 36; k++) {
			double yaw = heading + (k - 18) * 10.0;
			double turnBy = Math.abs(Mth.wrapDegrees(yaw - heading));
			// Over the field, on its own level or a terrace row up (a hop) or down.
			Integer to = passable(here, dir(yaw), floor, s.step + 0.6);
			Vec3 at = here.add(dir(yaw).scale(s.step));
			if (to == null || !field(Mth.floor(at.x), Mth.floor(at.z), to)) {
				whyNot[to == null ? 0 : 1]++;
				continue;
			}
			// A player keeps room round them: never a step up against a bush or a wall (the crops by it are in reach from further off).
			if (!roomy(at, to)) {
				whyNot[2]++;
				continue;
			}
			if (to != floor) {
				whyNot[3]++;
			}
			int near = grownAhead(at, yaw, to, s.sweep + 25.0, 0.0, REACH);
			int far = grownAhead(at, yaw, to, 30.0, REACH, 9.0);
			double score = near + 0.3 * far - 0.02 * turnBy + random.nextDouble() * 0.5;
			if (score > best) {
				best = score;
				bestYaw = yaw;
				bestNear = near;
				bestFar = far;
			}
		}
		// A step when there are crops to sweep from there; one or two only, with more further on: a walk on to them instead
		// (a player walks across bare ground to the wheat, not a step and a swing over nothing).
		// Only for a few crops together, as the user does: one or two on their own are left.
		if (bestNear >= 3 || bestFar >= 6) {
			idleTicks = 0;
			heading = Mth.wrapDegrees(bestYaw);
			steps++;
			// Nothing to sweep a step on: a longer step, to the crops further on.
			double length = s.step * (bestNear >= 1 ? 0.8 + 0.4 * random.nextDouble() : 1.8);
			stepTicks = Math.max(3, (int) Math.round(length / 0.25));
			stepAge = 0;
			FarmView.step(new Vec3(here.x + dir(heading).x * length, here.y, here.z + dir(heading).z * length));
			if (DEBUG) {
				PathWalkerClient.LOGGER.info("[" + tag + "] step t{} heading {} for {} grown near, {} further, {} ticks", ticks, String.format("%.0f", heading), bestNear, bestFar, stepTicks);
			}
			return;
		}
		Vec3 far = nearestGrown(here, floor);
		// The same crop walked on to again with nothing broken since: it can't be got at, left out.
		if (far != null && far.equals(lastWalkTo) && MinedBlocks.count() == walkBroken) {
			ignore(BlockPos.asLong(Mth.floor(far.x), cropY(Mth.floor(far.x), Mth.floor(far.z), floor), Mth.floor(far.z)));
			far = nearestGrown(here, floor);
		}
		if (far != null) {
			lastWalkTo = far;
			walkBroken = MinedBlocks.count();
			idleTicks = 0;
			walkTo = far;
			walkTicks = 0;
			heading = Math.toDegrees(Math.atan2(-(far.x - here.x), far.z - here.z));
			walks++;
			FarmView.step(far);
			if (DEBUG) {
				PathWalkerClient.LOGGER.info("[" + tag + "] walk on t{} to {} {} ({} blocks)", ticks, String.format("%.1f", far.x), String.format("%.1f", far.z),
					String.format("%.1f", Math.hypot(far.x - here.x, far.z - here.z)));
			}
			return;
		}
		// Grown crops still in sight and reach, any way round: turn to them and swing there (a walk with PathWalker for a
		// few blocks would only look odd; any it can't hit are soon left out).
		// (Stood here long enough already: on to the next field first, these only when there is none.)
		// The odd crop still in reach is turned to only when there is no field to go to.
		double toward = nearestInSight(player, floor);
		// Nothing grown in this field: off to the next.
		BlockPos pod = nextPod(here, floor);
		if (pod != null) {
			idleTicks = 0;
			if (DEBUG) {
				// What is left round here, by level: grown, left out, in a bush.
				java.util.Map<Integer, int[]> byLevel = new java.util.TreeMap<>();
				BlockPos.MutableBlockPos q = new BlockPos.MutableBlockPos();
				for (int dx = -8; dx <= 8; dx++) {
					for (int dz = -8; dz <= 8; dz++) {
						for (int y = floor - 4; y <= floor + 6; y++) {
							int x = Mth.floor(here.x) + dx;
							int z = Mth.floor(here.z) + dz;
							if (blocks.floor().test(level.getBlockState(q.set(x, y, z))) && blocks.breaks().test(level.getBlockState(q.set(x, y + 1, z)))) {
								int[] c = byLevel.computeIfAbsent(y - floor, k -> new int[3]);
								c[0]++;
								c[1] += isIgnored(BlockPos.asLong(x, y + 1, z)) ? 1 : 0;
								c[2] += inBush(x, y + 1, z) ? 1 : 0;
							}
						}
					}
				}
				StringBuilder sb = new StringBuilder();
				byLevel.forEach((k, c) -> sb.append(" ").append(k).append(":").append(c[0]).append("/").append(c[1]).append("i/").append(c[2]).append("b"));
				PathWalkerClient.LOGGER.info("[" + tag + "] leaving t{} at {} {} {}: grown within 8 by level (grown/ignored/in bush):{}", ticks, String.format("%.1f", here.x), floor, String.format("%.1f", here.z), sb);
			}
			if (!strollTo(player, pod, floor, 16.0)) {
				travel(player, pod);
			}
			return;
		}
		if (!Double.isNaN(toward)) {
			idleTicks = 0;
			heading = toward;
			return;
		}
		// None anywhere near: swing on where it stands a while for it to grow, then give up.
		if (DEBUG && idleTicks % 100 == 0) {
			PathWalkerClient.LOGGER.info("[" + tag + "] idle t{} at floor {}: steps refused: no way {}, not field {}, no room {}; level-changing steps allowed {}; best near {} far {}", ticks, floor, whyNot[0], whyNot[1], whyNot[2], whyNot[3], bestNear, bestFar);
		}
		idleTicks += 10;
		if (idleTicks > 400) {
			stop("No grown " + blocks.what() + " near");
		}
	}

	/**
	 * The next field, when this one has nothing grown left it can reach: the grown crops within 64 blocks (6 up or down),
	 * each scored by how far off it is less a little for each grown crop round it (so it goes to a field, not a stray;
	 * one with fewer than six round it is not a field at all),
	 * leaving out any it could not get to before. The one to walk to (where its feet will be), or null.
	 */
	private BlockPos nextPod(Vec3 here, int floor) {
		final int r = 64;
		java.util.List<BlockPos> grown = new java.util.ArrayList<>();
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		for (int dx = -r; dx <= r; dx++) {
			for (int dz = -r; dz <= r; dz++) {
				int x = Mth.floor(here.x) + dx;
				int z = Mth.floor(here.z) + dz;
				if (dx * dx + dz * dz > r * r) {
					continue;
				}
				for (int y = floor - 6; y <= floor + 6; y++) {
					if (blocks.floor().test(level.getBlockState(at.set(x, y, z))) && blocks.breaks().test(level.getBlockState(at.set(x, y + 1, z))) && !isIgnored(BlockPos.asLong(x, y + 1, z))) {
						grown.add(new BlockPos(x, y + 1, z));
						break;
					}
				}
			}
		}
		BlockPos best = null;
		double bestScore = Double.MAX_VALUE;
		for (BlockPos crop : grown) {
			double d = Math.hypot(crop.getX() + 0.5 - here.x, crop.getZ() + 0.5 - here.z);
			// (Close by is no other field, unless it is a terrace up or down.)
			if (d < 3.0 && Math.abs(crop.getY() - 1 - floor) < 2 || unreachable.stream().anyMatch(bad -> bad.distManhattan(crop) <= 6)) {
				continue;
			}
			int round = 0;
			for (BlockPos other : grown) {
				if (Math.abs(other.getX() - crop.getX()) <= 3 && Math.abs(other.getZ() - crop.getZ()) <= 3) {
					round++;
				}
			}
			// A field, not a few plants by a house (once walked to over its roof): six grown at least round it.
			if (round < 12) {
				continue;
			}
			double score = d - 1.5 * Math.min(round, 12);
			if (score < bestScore) {
				bestScore = score;
				best = crop;
			}
		}
		return best;
	}

	/** Off to the next field: PathWalker takes it there (no click held, no swings), and the farming goes on when it gets there. */
	/**
	 * A field near and straight across level ground: walked to as the user walks between fields, the view easing about
	 * the way there, W held, the click let go over the ground between; no PathWalker, no stop and start. False when it is
	 * too far or the way over is not plain level ground.
	 */
	private boolean strollTo(LocalPlayer player, BlockPos goal, int floor, double most) {
		Vec3 here = player.position();
		Vec3 to = new Vec3(goal.getX() + 0.5, here.y, goal.getZ() + 0.5);
		double d = Math.hypot(to.x - here.x, to.z - here.z);
		if (d > most || Math.abs(goal.getY() - 1 - floor) > 3) {
			return false;
		}
		double yaw = Math.toDegrees(Math.atan2(-(to.x - here.x), to.z - here.z));
		// Level ground, or terrace steps the user would hop up (as high as their jump goes, two at most) or drop down.
		Integer end = passable(here, dir(yaw), floor, Math.max(0.6, d - 0.3));
		if (end == null || end != goal.getY() - 1 && d > 1.5) {
			return false;
		}
		walkTo = to;
		walkTicks = 0;
		stroll = true;
		strollLimit = (int) (d / 0.2) + 30;
		heading = yaw;
		stepTicks = 0;
		idleTicks = 0;
		lastWalkTo = to;
		walkBroken = MinedBlocks.count();
		travels++;
		FarmView.step(to);
		PathWalkerClient.LOGGER.info("[" + tag + "] strolling to the next field t{}: {} {} {} ({} blocks)", ticks, goal.getX(), goal.getY(), goal.getZ(), String.format("%.1f", d));
		return true;
	}

	/**
	 * The way over ground that may step: each bit of the way the ground there, at the height it is at or a terrace step up
	 * onto field (as high as a jump goes) or a drop of up to three; room for the body all along. The floor it ends at,
	 * or null when the way is not walkable so.
	 */
	private Integer passable(Vec3 here, Vec3 way, int floor, double length) {
		int h = floor;
		int up = jumpUp(minecraft.player);
		double px = -way.z * 0.3;
		double pz = way.x * 0.3;
		for (double d = 0.4; d <= length + 1.0E-6; d += 0.3) {
			double x = here.x + way.x * d;
			double z = here.z + way.z * d;
			Integer top = groundAt(Mth.floor(x), Mth.floor(z), h, up);
			if (top == null) {
				return null;
			}
			// The body's width beside the way: room there at the new height (no wall brushed, no bush).
			BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
			for (int side = -1; side <= 1; side += 2) {
				for (int yy = 1; yy <= 2; yy++) {
					at.set(Mth.floor(x + side * px), top + yy, Mth.floor(z + side * pz));
					if (!level.getBlockState(at).getCollisionShape(level, at).isEmpty()) {
						return null;
					}
				}
			}
			// Room overhead for a hop up.
			for (int yy = h + 3; yy <= top + 2; yy++) {
				at.set(Mth.floor(x), yy, Mth.floor(z));
				if (!level.getBlockState(at).getCollisionShape(level, at).isEmpty()) {
					return null;
				}
			}
			h = top;
		}
		return h;
	}

	/** The ground to stand on in this column near the height h: h itself, a step up onto field ground, or a drop of up to three. */
	private Integer groundAt(int x, int z, int h, int up) {
		if (ground(x, z, h)) {
			return h;
		}
		for (int y = h + 1; y <= h + up; y++) {
			if (field(x, z, y)) {
				return y;
			}
		}
		for (int y = h - 1; y >= h - 3; y--) {
			if (ground(x, z, y)) {
				return y;
			}
		}
		return null;
	}

	/** How many blocks up the player can hop (jump boost counted), two at most: higher would not look like a step. */
	private static int jumpUp(LocalPlayer player) {
		if (player == null) {
			return 1;
		}
		var effect = player.getEffect(net.minecraft.world.effect.MobEffects.JUMP_BOOST);
		double v = 0.42 + (effect == null ? 0.0 : 0.1 * (effect.getAmplifier() + 1));
		double y = 0.0;
		while (v > 0.0) {
			y += v;
			v = (v - 0.08) * 0.98;
		}
		return Math.clamp((int) Math.floor(y - 0.15), 1, 2);
	}

	/** Level ground to walk over this way: a solid top at the floor's height (field, path, grass, planks) and room above. */
	private boolean walkable(Vec3 here, Vec3 way, int floor, double length) {
		double px = -way.z * 0.3;
		double pz = way.x * 0.3;
		for (double d = 0.4; d <= length + 1.0E-6; d += 0.3) {
			double x = here.x + way.x * d;
			double z = here.z + way.z * d;
			if (!ground(Mth.floor(x), Mth.floor(z), floor) || !ground(Mth.floor(x + px), Mth.floor(z + pz), floor) || !ground(Mth.floor(x - px), Mth.floor(z - pz), floor)) {
				return false;
			}
		}
		return true;
	}

	private boolean ground(int x, int z, int floor) {
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos(x, floor, z);
		BlockState below = level.getBlockState(at);
		if (below.getCollisionShape(level, at).isEmpty() || below.getCollisionShape(level, at).max(net.minecraft.core.Direction.Axis.Y) < 0.85
			|| below.getCollisionShape(level, at).max(net.minecraft.core.Direction.Axis.Y) > 1.0
			|| below.is(Blocks.CACTUS) || below.is(Blocks.MAGMA_BLOCK) || below.is(Blocks.SWEET_BERRY_BUSH)) {
			return false;
		}
		for (int up = 1; up <= 2; up++) {
			at.set(x, floor + up, z);
			BlockState state = level.getBlockState(at);
			if (!state.getCollisionShape(level, at).isEmpty() || !state.getFluidState().isEmpty() || state.is(Blocks.SWEET_BERRY_BUSH)) {
				return false;
			}
		}
		return true;
	}

	private void travel(LocalPlayer player, BlockPos goal) {
		minecraft.options.keyJump.setDown(false);
		travelGoal = goal;
		walkTo = null;
		stroll = false;
		travelTicks = 0;
		swinging = false;
		minecraft.options.keyUp.setDown(false);
		minecraft.options.keyAttack.setDown(false);
		config.miningNow = false;
		FarmView.targets(new long[0]);
		FarmView.step(new Vec3(goal.getX() + 0.5, goal.getY(), goal.getZ() + 0.5));
		travels++;
		PathWalkerClient.navigation().start(roomyNear(goal), false);
		PathWalkerClient.LOGGER.info("[" + tag + "] off to the next field t{}: {} {} {} ({} blocks)", ticks, goal.getX(), goal.getY(), goal.getZ(),
			String.format("%.1f", Math.hypot(goal.getX() + 0.5 - player.getX(), goal.getZ() + 0.5 - player.getZ())));
	}

	/** While PathWalker walks it to the next field: there, the farming starts again; stuck, that field is left out. */
	private void travelTick(LocalPlayer player) {
		travelTicks++;
		minecraft.options.keyAttack.setDown(false);
		var navigation = PathWalkerClient.navigation();
		double left = Math.hypot(travelGoal.getX() + 0.5 - player.getX(), travelGoal.getZ() + 0.5 - player.getZ());
		var state = navigation.state();
		// There: by the goal crop, or PathWalker done within reach of it (it may stop a step short).
		boolean there = left < 2.5 && Math.abs(travelGoal.getY() - player.getY()) < 2.0
			|| state == com.pathwalker.navigation.NavigationController.State.ARRIVED && left < REACH + 0.5;
		// Nearly there with level ground straight to the crops: PathWalker hands over and the walk goes on into the field
		// unbroken (no stop at the edge, then a start).
		if (!there && travelTicks > 5 && left < 12.0 && navigation.isActive()) {
			BlockPos goal = travelGoal;
			int floor = floorY(player);
			if (strollTo(player, goal, floor, 12.0)) {
				travels--;
				navigation.stop();
				// W stays down through the hand-over: the walk goes on, no stop.
				minecraft.options.keyUp.setDown(true);
				travelGoal = null;
				lastPosition = player.position();
				sinceBreak = 0;
				PathWalkerClient.LOGGER.info("[" + tag + "] walking on into the field t{} after {} ticks", ticks, travelTicks);
				planSwing(player);
				return;
			}
		}
		// Walking through grown crops on the way (the user would never walk through wheat without cutting it): farm here.
		int floorHere = floorY(player);
		if (!there && travelTicks > 5 && field(player.getBlockX(), player.getBlockZ(), floorHere) && grownNear(player.position(), floorHere, 3) >= 8) {
			there = true;
			PathWalkerClient.LOGGER.info("[" + tag + "] grown crops on the way t{}: farming them", ticks);
		}
		boolean failed = !there && (state == com.pathwalker.navigation.NavigationController.State.FAILED || !navigation.isActive() && travelTicks > 40 || travelTicks > 1200);
		if (!there && !failed) {
			return;
		}
		if (navigation.isActive()) {
			navigation.stop();
		}
		BlockPos goal = travelGoal;
		travelGoal = null;
		lastPosition = player.position();
		if (failed) {
			unreachable.add(goal);
			PathWalkerClient.LOGGER.info("[" + tag + "] could not get to {} {} {} ({}, {} ticks): leaving it out", goal.getX(), goal.getY(), goal.getZ(), state, travelTicks);
			next(player, floorY(player), false);
			if (travelGoal == null && walkTo == null && stepTicks <= 0 && farming) {
				planSwing(player);
			}
			return;
		}
		PathWalkerClient.LOGGER.info("[" + tag + "] at the next field t{} after {} ticks", ticks, travelTicks);
		config.miningNow = true;
		sinceBreak = 0;
		heading = Math.toDegrees(Math.atan2(-(goal.getX() + 0.5 - player.getX()), goal.getZ() + 0.5 - player.getZ()));
		fieldTicks = 0;
		idleTicks = 0;
		// Still moving: the walk carries on a step into the crops (W kept down), not a dead stop at the edge.
		Vec3 motion = player.getDeltaMovement();
		if (Math.hypot(motion.x, motion.z) > 0.1) {
			double way = Math.toDegrees(Math.atan2(-motion.x, motion.z));
			if (walkable(player.position(), dir(way), floorY(player), 2.0)) {
				heading = way;
				walkTo = player.position().add(dir(way).scale(3.0));
				walkTicks = 0;
				stroll = true;
				strollLimit = 16;
				spotTicks = 0;
				minecraft.options.keyUp.setDown(true);
			}
		}
		planSwing(player);
	}

	/** The grown crops a swing can hit: their keys, how far round the last is from the heading, and how far off they are. */
	private record Targets(int count, long[] keys, double extent, double[] aims) {
		/**
		 * Looking at the middle of them: the pitch that puts the crosshair on the middle crop's middle (each aim is the
		 * pitch to one crop's middle, at its own height: on a terraced field a level up is nearly level), drawn a little
		 * toward the setting.
		 */
		double pitch(double base) {
			return Math.clamp(0.7 * aims[aims.length / 2] + 0.3 * base, base - 15.0, base + 12.0);
		}
	}

	/**
	 * The crops one pass can hit from here, on one side of the heading (side +1 or -1; 0: both): the nearest grown crop in
	 * each 6 degrees of bearing (those behind it are hit only once it is gone).
	 */
	private Targets targets(LocalPlayer player, int floor, double side) {
		HarvestSettings s = settings.get();
		Vec3 here = player.position();
		double limit = Math.max(40.0, s.sweep * 1.6);
		int bins = (int) Math.ceil(2 * limit / 6.0) + 1;
		long[] nearestKey = new long[bins];
		double[] nearest = new double[bins];
		double[] bearing = new double[bins];
		java.util.Arrays.fill(nearest, Double.MAX_VALUE);
		int r = (int) Math.ceil(REACH);
		for (int dx = -r; dx <= r; dx++) {
			for (int dz = -r; dz <= r; dz++) {
				int x = Mth.floor(here.x) + dx;
				int z = Mth.floor(here.z) + dz;
				double cx = x + 0.5 - here.x;
				double cz = z + 0.5 - here.z;
				double d = Math.hypot(cx, cz);
				int y = d < 1.0 || d > REACH ? Integer.MIN_VALUE : cropY(x, z, floor);
				if (y == Integer.MIN_VALUE || !inSight(player, x, y, z)) {
					continue;
				}
				double rel = Mth.wrapDegrees(Math.toDegrees(Math.atan2(-cx, cz)) - heading);
				if (Math.abs(rel) > limit || side != 0.0 && rel * side < -10.0) {
					continue;
				}
				int bin = (int) ((rel + limit) / 6.0);
				if (d < nearest[bin]) {
					nearest[bin] = d;
					nearestKey[bin] = BlockPos.asLong(x, y, z);
					bearing[bin] = rel;
				}
			}
		}
		java.util.List<Long> keys = new java.util.ArrayList<>();
		java.util.List<Double> aims = new java.util.ArrayList<>();
		double extent = 0.0;
		for (int bin = 0; bin < bins; bin++) {
			if (nearest[bin] != Double.MAX_VALUE) {
				keys.add(nearestKey[bin]);
				aims.add(Math.toDegrees(Math.atan2(player.getEyeY() - (BlockPos.getY(nearestKey[bin]) + 0.5), nearest[bin])));
				extent = Math.max(extent, side == 0.0 ? Math.abs(bearing[bin]) : bearing[bin] * side);
			}
		}
		java.util.Collections.sort(aims);
		// Each crop's aim (the pitch to its middle), sorted: the middle one is the median.
		long[] k = new long[keys.size()];
		double[] d = new double[aims.size()];
		for (int i = 0; i < k.length; i++) {
			k[i] = keys.get(i);
			d[i] = aims.get(i);
		}
		return new Targets(k.length, k, extent, d);
	}

	/** Grown crops 'from' to 'to' blocks from 'at', within 'half' degrees either side of 'yaw' (in reach: what a sweep from there would break). */
	private int grownAhead(Vec3 at, double yaw, int floor, double half, double from, double to) {
		int count = 0;
		int r = (int) Math.ceil(to);
		for (int dx = -r; dx <= r; dx++) {
			for (int dz = -r; dz <= r; dz++) {
				double cx = Mth.floor(at.x) + dx + 0.5 - at.x;
				double cz = Mth.floor(at.z) + dz + 0.5 - at.z;
				double d = Math.hypot(cx, cz);
				if (d < Math.max(0.8, from) || d > to) {
					continue;
				}
				double bearing = Math.toDegrees(Math.atan2(-cx, cz));
				if (Math.abs(Mth.wrapDegrees(bearing - yaw)) > half) {
					continue;
				}
				count += grown(Mth.floor(at.x) + dx, Mth.floor(at.z) + dz, floor) ? 1 : 0;
			}
		}
		return count;
	}

	private int grownNear(Vec3 at, int floor, int r) {
		int count = 0;
		for (int dx = -r; dx <= r; dx++) {
			for (int dz = -r; dz <= r; dz++) {
				count += grown(Mth.floor(at.x) + dx, Mth.floor(at.z) + dz, floor) ? 1 : 0;
			}
		}
		return count;
	}

	/** The nearest grown crop it can walk straight to over the field, within FAR blocks; null when there is none. */
	private Vec3 nearestGrown(Vec3 here, int floor) {
		Vec3 best = null;
		double bestDistance = Double.MAX_VALUE;
		for (int dx = -FAR; dx <= FAR; dx++) {
			for (int dz = -FAR; dz <= FAR; dz++) {
				int x = Mth.floor(here.x) + dx;
				int z = Mth.floor(here.z) + dz;
				double d = Math.hypot(x + 0.5 - here.x, z + 0.5 - here.z);
				// Beyond the swings' reach only: nearer, a walk on would end where it began.
				if (d - 8.0 >= bestDistance || d > FAR || d < REACH - 0.5 || !grown(x, z, floor)) {
					continue;
				}
				Vec3 to = new Vec3(x + 0.5, here.y, z + 0.5);
				double yaw = Math.toDegrees(Math.atan2(-(to.x - here.x), to.z - here.z));
				// The biggest clump near, not a stray: each grown crop round it counts as a block nearer.
				int round = 0;
				for (int ox = -2; ox <= 2; ox++) {
					for (int oz = -2; oz <= 2; oz++) {
						round += (ox != 0 || oz != 0) && grown(x + ox, z + oz, floor) ? 1 : 0;
					}
				}
				// A player does not walk about after the odd plant left in a field: a walk on is to a clump (three or more
				// together), and to a small one only when it is close; the strays are left, and when only they are left it is
				// off to the next field.
				if (round < 5 || round < 8 && d > 10.0) {
					continue;
				}
				double score = d - Math.min(round, 8);
				if (score < bestDistance && clear(here, dir(yaw), floor, Math.max(0.6, d - REACH + 1.0))) {
					best = to;
					bestDistance = score;
				}
			}
		}
		return best;
	}

	/** The bearing (yaw) of the nearest grown crop in reach and in sight, any way round; NaN when there is none. */
	private double nearestInSight(LocalPlayer player, int floor) {
		Vec3 here = player.position();
		double best = Double.MAX_VALUE;
		double bearing = Double.NaN;
		int r = (int) Math.ceil(REACH);
		for (int dx = -r; dx <= r; dx++) {
			for (int dz = -r; dz <= r; dz++) {
				int x = Mth.floor(here.x) + dx;
				int z = Mth.floor(here.z) + dz;
				double cx = x + 0.5 - here.x;
				double cz = z + 0.5 - here.z;
				double d = Math.hypot(cx, cz);
				if (d < 1.0 || d > REACH || d >= best) {
					continue;
				}
				int y = cropY(x, z, floor);
				if (y != Integer.MIN_VALUE && inSight(player, x, y, z)) {
					best = d;
					bearing = Math.toDegrees(Math.atan2(-cx, cz));
				}
			}
		}
		return bearing;
	}

	/**
	 * Whether the crosshair could reach this crop from the eye: a line to its middle (or near its top, over a terrace's
	 * edge) that meets nothing first but the crop or another grown crop (which goes first). Crops behind a wall, a bush or
	 * a terrace's side are not aimed at.
	 */
	private boolean inSight(LocalPlayer player, int x, int y, int z) {
		Vec3 eye = player.getEyePosition();
		for (double up : new double[] {0.5, 0.85}) {
			net.minecraft.world.phys.BlockHitResult hit = level.clip(new net.minecraft.world.level.ClipContext(eye, new Vec3(x + 0.5, y + up, z + 0.5),
				net.minecraft.world.level.ClipContext.Block.OUTLINE, net.minecraft.world.level.ClipContext.Fluid.NONE, player));
			if (hit.getType() == net.minecraft.world.phys.HitResult.Type.MISS) {
				return true;
			}
			BlockPos at = hit.getBlockPos();
			if (at.getX() == x && at.getY() == y && at.getZ() == z || blocks.breaks().test(level.getBlockState(at))) {
				return true;
			}
		}
		return false;
	}

	/** A crop grown into a bush (leaves beside it or over it): left, as a player leaves it, rather than swung at through the leaves. */
	private boolean inBush(int x, int y, int z) {
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
		for (int ox = -1; ox <= 1; ox++) {
			for (int oz = -1; oz <= 1; oz++) {
				for (int up = 0; up <= 1; up++) {
					if (level.getBlockState(p.set(x + ox, y + up, z + oz)).is(net.minecraft.tags.BlockTags.LEAVES)) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/** Whether the view that way would be on a wall, a bush or anything but crops and the ground within 2 blocks. */
	private boolean blockedView(LocalPlayer player, double yaw, double pitch) {
		Vec3 eye = player.getEyePosition();
		double p = Math.toRadians(pitch);
		double r = Math.toRadians(yaw);
		Vec3 to = eye.add(-Math.sin(r) * Math.cos(p) * 2.0, -Math.sin(p) * 2.0, Math.cos(r) * Math.cos(p) * 2.0);
		net.minecraft.world.phys.BlockHitResult hit = level.clip(new net.minecraft.world.level.ClipContext(eye, to,
			net.minecraft.world.level.ClipContext.Block.OUTLINE, net.minecraft.world.level.ClipContext.Fluid.NONE, player));
		if (hit.getType() == net.minecraft.world.phys.HitResult.Type.MISS) {
			return false;
		}
		BlockState state = level.getBlockState(hit.getBlockPos());
		// The ground is fine to look at; anything standing up from it (a wall, its top too, a bush, a fence) is not.
		// Grass and flowers (nothing to bump into) are fine too.
		boolean plant = state.getCollisionShape(level, hit.getBlockPos()).isEmpty() && !state.is(net.minecraft.tags.BlockTags.LEAVES);
		return !plant && !blocks.breaks().test(state) && !blocks.placeholder().test(state) && hit.getBlockPos().getY() >= Mth.floor(player.getY() + 0.1);
	}

	/** Where to walk to for a crop in another field: a spot on that field with room round it, as near the crop as there is (the crop itself if none). */
	private BlockPos roomyNear(BlockPos crop) {
		BlockPos best = crop;
		double bestDistance = Double.MAX_VALUE;
		int floor = crop.getY() - 1;
		for (int ox = -3; ox <= 3; ox++) {
			for (int oz = -3; oz <= 3; oz++) {
				int x = crop.getX() + ox;
				int z = crop.getZ() + oz;
				double d = Math.hypot(ox, oz);
				if (d < bestDistance && field(x, z, floor) && roomy(new Vec3(x + 0.5, floor + 1, z + 0.5), floor)) {
					best = new BlockPos(x, floor + 1, z);
					bestDistance = d;
				}
			}
		}
		return best;
	}

	/**
	 * Room round a spot, as a player keeps: nothing to bump into (a wall, a bush's leaves, a fence) within a block of it,
	 * from the ground to over the head.
	 */
	private boolean roomy(Vec3 at, int floor) {
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
		for (int ox = -1; ox <= 1; ox++) {
			for (int oz = -1; oz <= 1; oz++) {
				int x = Mth.floor(at.x + ox * 0.9);
				int z = Mth.floor(at.z + oz * 0.9);
				for (int up = 1; up <= 3; up++) {
					p.set(x, floor + up, z);
					BlockState state = level.getBlockState(p);
					if (state.is(net.minecraft.tags.BlockTags.LEAVES)) {
						return false;
					}
					if (!state.getCollisionShape(level, p).isEmpty()) {
						// The next terrace row up (ground to stand on, a block or two up) is no wall.
						if (up <= 2 && (field(x, z, floor + up) || ground(x, z, floor + up))) {
							break;
						}
						return false;
					}
				}
			}
		}
		return true;
	}

	private boolean grown(int x, int z, int floor) {
		return cropY(x, z, floor) != Integer.MIN_VALUE;
	}

	/**
	 * Where a grown crop stands in this column, on its own level or a level up or down (a terraced field: the swings take
	 * those too, though the steps keep to its own level): the crop's y, or Integer.MIN_VALUE when there is none.
	 */
	private int cropY(int x, int z, int floor) {
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		for (int dy : LEVELS) {
			int y = floor + dy;
			if (blocks.floor().test(level.getBlockState(at.set(x, y, z))) && blocks.breaks().test(level.getBlockState(at.set(x, y + 1, z)))
				&& !isIgnored(BlockPos.asLong(x, y + 1, z)) && !inBush(x, y + 1, z)) {
				return y + 1;
			}
		}
		return Integer.MIN_VALUE;
	}

	private static final int[] LEVELS = {0, 1, -1, 2, -2};

	/** Leaves out the grown crops within 5 blocks; how many. */
	private int ignoreNear(Vec3 here, int floor) {
		int count = 0;
		for (int dx = -5; dx <= 5; dx++) {
			for (int dz = -5; dz <= 5; dz++) {
				int x = Mth.floor(here.x) + dx;
				int z = Mth.floor(here.z) + dz;
				int y = cropY(x, z, floor);
				if (y != Integer.MIN_VALUE) {
					ignore(BlockPos.asLong(x, y, z));
					count++;
				}
			}
		}
		return count;
	}

	/** Whether the player's box can go 'length' blocks that way and stay on the field, at its own level. */
	private boolean clear(Vec3 here, Vec3 way, int floor, double length) {
		double px = -way.z * 0.3;
		double pz = way.x * 0.3;
		for (double d = 0.4; d <= length + 1.0E-6; d += 0.3) {
			double x = here.x + way.x * d;
			double z = here.z + way.z * d;
			if (!field(Mth.floor(x), Mth.floor(z), floor) || !field(Mth.floor(x + px), Mth.floor(z + pz), floor) || !field(Mth.floor(x - px), Mth.floor(z - pz), floor)) {
				return false;
			}
		}
		return true;
	}

	/** The field's own ground at this level, with room to walk over it: the floor block, nothing solid or wet above. */
	private boolean field(int x, int z, int floor) {
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos(x, floor, z);
		if (!blocks.floor().test(level.getBlockState(at))) {
			return false;
		}
		for (int up = 1; up <= 2; up++) {
			at.set(x, floor + up, z);
			BlockState state = level.getBlockState(at);
			if (!state.getCollisionShape(level, at).isEmpty() || !state.getFluidState().isEmpty() || state.is(Blocks.CACTUS) || state.is(Blocks.SWEET_BERRY_BUSH)) {
				return false;
			}
		}
		return true;
	}

	/**
	 * The field it stands in, as its edge for the view (FarmView): the field's ground joined side to side from here (40
	 * blocks out at most), each edge where it meets anything else, runs along a row joined into one. Per edge: x1, z1, x2,
	 * z2, y (the feet's height).
	 */
	private float[] outline(int x0, int z0, int floor) {
		final int r = 40;
		final int n = 2 * r + 1;
		boolean[] in = new boolean[n * n];
		int[] queue = new int[n * n];
		int head = 0;
		int tail = 0;
		if (field(x0, z0, floor)) {
			in[r * n + r] = true;
			queue[tail++] = r * n + r;
		}
		int[] ox = {1, -1, 0, 0};
		int[] oz = {0, 0, 1, -1};
		while (head < tail && tail < 6000) {
			int c = queue[head++];
			int cx = c % n;
			int cz = c / n;
			for (int k = 0; k < 4; k++) {
				int nx = cx + ox[k];
				int nz = cz + oz[k];
				if (nx < 0 || nz < 0 || nx >= n || nz >= n || in[nz * n + nx]) {
					continue;
				}
				if (field(x0 - r + nx, z0 - r + nz, floor)) {
					in[nz * n + nx] = true;
					queue[tail++] = nz * n + nx;
				}
			}
		}
		float y = floor + 0.94F;
		java.util.List<Float> edges = new java.util.ArrayList<>();
		// Edges across z (north and south sides), run along x; then across x (west and east), run along z.
		for (int side = 0; side < 4; side++) {
			for (int a = 0; a < n; a++) {
				int start = -1;
				for (int b = 0; b <= n; b++) {
					boolean edge = false;
					if (b < n) {
						int cx = side < 2 ? b : a;
						int cz = side < 2 ? a : b;
						int nx = cx + (side == 2 ? -1 : side == 3 ? 1 : 0);
						int nz = cz + (side == 0 ? -1 : side == 1 ? 1 : 0);
						edge = in[cz * n + cx] && (nx < 0 || nz < 0 || nx >= n || nz >= n || !in[nz * n + nx]);
					}
					if (edge && start < 0) {
						start = b;
					} else if (!edge && start >= 0) {
						if (side < 2) {
							float z = z0 - r + a + (side == 1 ? 1 : 0);
							edges.add((float) (x0 - r + start)); edges.add(z); edges.add((float) (x0 - r + b)); edges.add(z); edges.add(y);
						} else {
							float x = x0 - r + a + (side == 3 ? 1 : 0);
							edges.add(x); edges.add((float) (z0 - r + start)); edges.add(x); edges.add((float) (z0 - r + b)); edges.add(y);
						}
						start = -1;
					}
				}
			}
		}
		float[] out = new float[edges.size()];
		for (int i = 0; i < out.length; i++) {
			out[i] = edges.get(i);
		}
		return out;
	}

	/** The floor it stands on; in the air (a hop up a terrace), the one it last stood on. */
	private int floorY(LocalPlayer player) {
		if (player.onGround() || lastFloor == Integer.MIN_VALUE || Math.abs(player.getY() - lastFloor) > 6.0) {
			lastFloor = Mth.floor(player.getY() - 0.1);
		}
		return lastFloor;
	}

	private int lastFloor = Integer.MIN_VALUE;

	/** The way a yaw faces, on the ground. */
	private static Vec3 dir(double yaw) {
		double r = Math.toRadians(yaw);
		return new Vec3(-Math.sin(r), 0.0, Math.cos(r));
	}

	private int toolSlot(LocalPlayer player) {
		if (blocks.tool().test(player.getInventory().getSelectedItem())) {
			return player.getInventory().getSelectedSlot();
		}
		for (int slot = 0; slot < 9; slot++) {
			if (blocks.tool().test(player.getInventory().getItem(slot))) {
				return slot;
			}
		}
		return -1;
	}

	/** Won't start: why, on the screen and in the log (status). */
	private boolean refuse(String why) {
		status = why;
		say(name + ": " + why.replaceAll(" \\(.*", ""));
		PathWalkerClient.LOGGER.info("[" + tag + "] would not start: {}", why);
		return false;
	}

	private void say(String text) {
		if (minecraft.player != null) {
			minecraft.player.sendOverlayMessage(Component.literal(text));
		}
	}
}
