package com.pathwalker.mining;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.PathWalkerConfig;
import com.pathwalker.navigation.NavigationController;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Random;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * The walk-and-break engine: digs a field of blocks the way a player does by hand, sprinting long wandering loops over
 * it with the tool held on the ground ahead. A miner is this engine with its own blocks and tool (WalkBlocks) and its
 * own settings (WalkSettings): see SandMiner, and docs/walk-break-engine.md for how to add one.
 *
 * <p>It is built on PathWalker and does no walking of its own. It only chooses where to go next: a point on the field some
 * way off and round to one side, clear of hazards (cactus and the like) and of the field's edge, by a way that still has
 * blocks to dig on it. PathWalker finds the route there and walks it (its route search, its walking, its view), and before
 * the player arrives the next point is given (NavigationController.continueTo), so the walk never stops. The points are a
 * few blocks apart along one smooth curve, each a small turn on from the last, so every segment leads into the next: the
 * curve bends one way for a loop, each loop has another size, its bend eases in and out, and now and then one goes round
 * the other way. It keeps off houses (stacked building blocks) and to one level unless told otherwise.
 *
 * <p>All this class adds to the walk is the view held down at the ground ahead (MovementController.holdPitch) and the
 * attack key held, as a key state, so the game does the digging itself.
 */
public class WalkBreakEngine {
	public enum State { IDLE, MINING }

	private final Minecraft minecraft;
	private final PathWalkerConfig config;
	/** The miner's name in chat ("Sand Miner") and in the log ("sand"), what it digs and with what, and its settings. */
	private final String name;
	private final String tag;
	private final WalkBlocks blocks;
	private final java.util.function.Supplier<WalkSettings> settings;
	/** The miner's switch in the menu: off, it stops and will not start. */
	private boolean on = true;
	private final Random random = new Random();
	private final BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
	private final ArrayDeque<Vec3> visited = new ArrayDeque<>();

	private State state = State.IDLE;
	private String status = "Idle";
	private ClientLevel level;
	private int ticks;
	private float lastHealth;
	private Vec3 lastPosition;
	private boolean wasOnGround = true;
	private double anchorX;
	private double anchorZ;
	private int anchorY;
	private int turnedBack;

	// The loop it has in mind, and the point PathWalker is walking to.
	private double loopRadius;
	private int loopSign = 1;
	private int loopLegsLeft;
	/** How much turning is left in the loop being walked, in degrees, and how much of a straight before it, in blocks. */
	private double loopTurnLeft;
	private double straightLeft;
	/**
	 * A point of the curve, with how the curve faces there (degrees, as a view's yaw), how it bends (degrees a block, signed),
	 * the bend it was being brought to, and how many steps it has been over dirt.
	 */
	private record Step(Vec3 point, double heading, double bend, double to, int dry, boolean up) {
	}

	/** The last point given to PathWalker; and the points beyond it, laid out and not yet given. */
	private Step target;
	/** The last point taken from those laid out, given or passed over (one beside a cactus is not given: PathWalker is not sent to stand there). */
	private Step end;
	private final ArrayDeque<Step> planned = new ArrayDeque<>();
	/** Columns by what they are to the curve (kind), kept a few ticks; and the sand the points laid out will have dug, by the tick till when. */
	private final Long2IntOpenHashMap cells = new Long2IntOpenHashMap();
	private final Long2IntOpenHashMap claimed = new Long2IntOpenHashMap();
	private final Long2IntOpenHashMap walls = new Long2IntOpenHashMap();
	/** The home field: each of its columns, with how deep inside the field it is (steps from the field's edge), plus one. */
	private final Long2IntOpenHashMap field = new Long2IntOpenHashMap();
	private int fieldDeepest;
	private boolean fieldPartial;
	private boolean fieldOneLevel;
	private int fieldChunks;
	/** Columns by whether a building stands on them (1) or not (0), looked at once. */
	private final Long2IntOpenHashMap builtColumns = new Long2IntOpenHashMap();
	/** How deep inside the field the lap in mind runs; and the tick the curve last stepped up a level. */
	private double wantDepth = 6.0;
	private int lastUp = -100000;
	private int deadEnds;
	/**
	 * How many of the points laid out, from the first, are a way out of a corner (pick): kept until given. Dropped by the
	 * next dead end, it went back into the same corner, again and again, while nothing was given and the route ran out (c4:
	 * 3 s of it, four stops).
	 */
	private int escapes;
	private int sideKeyTicks;
	private int woodTicks;
	private long searchNanos;
	private double lastLeft;
	private int cuts;
	private double cutBlocks;
	private double givenBlocks;
	private boolean gaveThisTick;
	private static final boolean DEBUG = System.getenv("PATHWALKER_SAND_DEBUG") != null;
	private int laid;
	private int corners;
	private int askedAt;
	private int failures;

	// The view: how far down, wandering a little.
	private double pitchBase;
	private double pitchDrift;
	private double pitchJitter;
	private double pitchNudge;

	// What a test reads.
	private double turned;
	private float lastYaw;
	private int points;
	private int reversals;
	private int restarts;

	/**
	 * name: as said in chat; tag: in the log; blocks: what it digs and with what; settings: read afresh every tick, so a
	 * change in the menu counts at once. config: PathWalker's own, whose walking it adjusts while it digs.
	 */
	public WalkBreakEngine(Minecraft minecraft, PathWalkerConfig config, String name, String tag, WalkBlocks blocks, java.util.function.Supplier<WalkSettings> settings) {
		this.minecraft = minecraft;
		this.config = config;
		this.name = name;
		this.tag = tag;
		this.blocks = blocks;
		this.settings = settings;
		cells.defaultReturnValue(-1);
		claimed.defaultReturnValue(-1);
		walls.defaultReturnValue(-1);
		builtColumns.defaultReturnValue(-1);
	}

	public State state() {
		return state;
	}

	public String name() {
		return name;
	}

	public WalkBlocks blocks() {
		return blocks;
	}

	public WalkSettings settings() {
		return settings.get();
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

	private WalkSettings s() {
		return settings.get();
	}

	/** Ticks since it started (or, stopped, how long it ran). */
	public int ticks() {
		return ticks;
	}

	public boolean isMining() {
		return state == State.MINING;
	}

	public String status() {
		return status;
	}

	public double loopRadius() {
		return loopRadius;
	}

	public int loopSign() {
		return loopSign;
	}

	public boolean walking() {
		return PathWalkerClient.navigation().state() == NavigationController.State.FOLLOWING;
	}

	public double loopsTurned() {
		return turned / 360.0;
	}

	/** Points given to PathWalker so far. */
	public int points() {
		return points;
	}

	public int reversals() {
		return reversals;
	}

	/** Times the walk came to an end and had to be started again (none, when all goes well). */
	public int restarts() {
		return restarts;
	}

	public void toggle() {
		if (state == State.MINING) {
			stop("Stopped");
		} else {
			start();
		}
	}

	/** Starts mining where the player stands. Says why not when it can't. */
	public boolean start() {
		LocalPlayer player = minecraft.player;
		if (player == null || minecraft.level == null) {
			return false;
		}
		if (state == State.MINING) {
			return true;
		}
		if (!on) {
			return false;
		}
		NavigationController navigation = PathWalkerClient.navigation();
		if (!PathWalkerClient.pathfindingOn()) {
			say(name + ": Pathfinding is switched off");
			return false;
		}
		if (navigation.isActive()) {
			say(name + ": stop the trip first");
			return false;
		}
		int slot = shovelSlot(player);
		if (slot < 0) {
			say(name + ": put a " + blocks.toolName() + " in your hotbar");
			return false;
		}
		level = minecraft.level;
		int feet = Mth.floor(player.getY() + 0.2);
		int sand = 0;
		for (int dx = -6; dx <= 6; dx++) {
			for (int dz = -6; dz <= 6; dz++) {
				int y = surface(player.getBlockX() + dx, player.getBlockZ() + dz, feet);
				sand += y != NONE && isSand(player.getBlockX() + dx, y, player.getBlockZ() + dz) ? 1 : 0;
			}
		}
		if (sand < 12) {
			say(name + ": stand on " + blocks.what() + " to start");
			return false;
		}
		if (player.getInventory().getSelectedSlot() != slot) {
			player.getInventory().setSelectedSlot(slot);
		}
		state = State.MINING;
		status = "Mining";
		ticks = 0;
		MinedBlocks.use(blocks);
		MinedBlocks.resetCount();
		SandArea.clear();
		lastHealth = player.getHealth();
		lastPosition = player.position();
		lastYaw = player.getYRot();
		anchorX = player.getX();
		anchorZ = player.getZ();
		anchorY = Mth.floor(player.getY() + 0.2);
		turnedBack = 0;
		visited.clear();
		// The view settles a little short of what it is asked for (the walker's own slow drift is on top), hence the 3.
		pitchBase = Math.clamp(s().pitch + 3.0 + random.nextGaussian() * 2.0, 25.0, 75.0);
		pitchDrift = 0.0;
		loopSign = random.nextBoolean() ? 1 : -1;
		loopLegsLeft = 0;
		planned.clear();
		escapes = 0;
		claimed.clear();
		roamAt = -1;
		roamMissed.clear();
		cells.clear();
		walls.clear();
		builtColumns.clear();
		lastUp = -100000;
		buildField();
		if (field.size() < 60) {
			state = State.IDLE;
			status = "Idle";
			say(s().area == 1 ? name + ": no open " + blocks.what() + " a level below near here" : name + ": stand on open " + blocks.what() + ", away from houses");
			return false;
		}
		deadEnds = 0;
		corners = 0;
		askedAt = 0;
		loopTurnLeft = 0.0;
		straightLeft = 0.0;
		turned = 0.0;
		points = 0;
		reversals = 0;
		restarts = 0;
		failures = 0;
		target = null;
		config.noSprintJumpsNow = true;
		// PathWalker gives a cactus a wider berth than on a trip: the walk passes hundreds of them, and one touch ends it.
		config.hazardCostNow = 1.0;
		// The curve is walked as laid, not cut across: the loops keep their shape, and their clearance of the cactus.
		com.pathwalker.movement.TrajectoryPlanner.widthNow = ROUTE_WIDTH;
		com.pathwalker.movement.TrajectoryPlanner.jumpsOnlyUp = true;
		// W alone, as a hand mining holds it; the view steers.
		com.pathwalker.movement.MovementOptimizer.forwardOnly = true;
		com.pathwalker.movement.MovementOptimizer.wobbleDegrees = s().viewWobble;
		com.pathwalker.movement.MovementOptimizer.wobblePhase = random.nextDouble() * Math.PI * 2.0;
		com.pathwalker.movement.BotInput.stripped = 0;
		com.pathwalker.movement.BotInput.letThrough = 0;
		sideKeyTicks = 0;
		woodTicks = 0;
		// The view turns at the mining turn speed (Rotations), not the walking one.
		config.miningNow = true;
		say(name + ": started");
		return true;
	}

	public void stop(String why) {
		if (state != State.MINING) {
			return;
		}
		state = State.IDLE;
		status = why;
		config.noSprintJumpsNow = false;
		com.pathwalker.movement.TrajectoryPlanner.widthNow = 0.0;
		com.pathwalker.movement.TrajectoryPlanner.jumpsOnlyUp = false;
		com.pathwalker.movement.MovementOptimizer.forwardOnly = false;
		com.pathwalker.movement.MovementOptimizer.wobbleDegrees = 0.0;
		if (DEBUG) {
			PathWalkerClient.LOGGER.info("[" + tag + "] keys: {} ticks with A, D or S held, {} taken off by forward-only, {} let through stuck; {} ticks on wood", sideKeyTicks, com.pathwalker.movement.BotInput.stripped, com.pathwalker.movement.BotInput.letThrough, woodTicks);
		}
		config.hazardCostNow = 1.0;
		config.miningNow = false;
		com.pathwalker.navigation.PathSmoother.keepShape = false;
		minecraft.options.keyAttack.setDown(false);
		SandArea.clear();
		NavigationController navigation = PathWalkerClient.navigation();
		navigation.movement().holdPitch(Float.NaN);
		navigation.stop();
		say(name + ": " + Character.toLowerCase(why.charAt(0)) + why.substring(1));
		PathWalkerClient.LOGGER.info("[" + tag + "] HUD count: {} dug", MinedBlocks.count());
		PathWalkerClient.LOGGER.info("[" + tag + "] stopped: {} after {} ticks, {} points, {} restarts, {} curves taken back, {} corners; {} blocks of curve given, {} cuts of {} blocks", why, ticks, points, restarts, turnedBack, corners, (int) givenBlocks, cuts, (int) cutBlocks);
	}

	/** Once a game tick, before PathWalker's own. */
	public void tick() {
		if (state != State.MINING) {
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
		// A tap from a cactus is no reason to stop (the user: no big deal); it is only logged, for the tests.
		if (DEBUG && player.getHealth() < lastHealth - 0.01F) {
			if (DEBUG) {
				net.minecraft.world.damagesource.DamageSource source = player.getLastDamageSource();
				PathWalkerClient.LOGGER.info("[" + tag + "] hurt t{} by {} at {} {} {} from {}", ticks, source == null ? "?" : source.type().msgId(), String.format("%.3f", player.getX()),
					String.format("%.3f", player.getY()), String.format("%.3f", player.getZ()), source == null ? "-" : source.getSourcePosition());
				StringBuilder near = new StringBuilder();
				BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
				for (int dx = -2; dx <= 2; dx++) {
					for (int dz = -2; dz <= 2; dz++) {
						for (int dy = -1; dy <= 2; dy++) {
							at.set(player.getBlockX() + dx, player.getBlockY() + dy, player.getBlockZ() + dz);
							if (level.getBlockState(at).getBlock() == Blocks.CACTUS) {
								double gx = Math.max(Math.max(at.getX() - (player.getX() + 0.3), player.getX() - 0.3 - (at.getX() + 1)), 0.0);
								double gz = Math.max(Math.max(at.getZ() - (player.getZ() + 0.3), player.getZ() - 0.3 - (at.getZ() + 1)), 0.0);
								double gy = Math.max(Math.max(at.getY() - (player.getY() + 1.8), player.getY() - (at.getY() + 1)), 0.0);
								near.append(String.format(" %d,%d,%d gap %.2f/%.2f/%.2f", at.getX(), at.getY(), at.getZ(), gx, gy, gz));
							}
						}
					}
				}
				PathWalkerClient.LOGGER.info("[" + tag + "] cacti near:{}", near);
			}
		}
		lastHealth = player.getHealth();
		if (DEBUG && wasOnGround && !player.onGround() && player.getDeltaMovement().y > 0.2) {
			PathWalkerClient.LOGGER.info("[" + tag + "-jump] t{} {} {} plan {}", ticks, String.format("%.1f", player.getX()), String.format("%.1f", player.getZ()), PathWalkerClient.navigation().movement().activePlan());
		}
		wasOnGround = player.onGround();
		if (DEBUG && player.onGround() && ticks > 40) {
			double speed = lastPosition == null ? 99.0 : Math.hypot(player.getX() - lastPosition.x, player.getZ() - lastPosition.z) * 20.0;
			if (speed < 10.0) {
				PathWalkerClient.LOGGER.info("[" + tag + "-slow] t{} {} {} speed {} W {} sprint {} plan {}", ticks, String.format("%.1f", player.getX()), String.format("%.1f", player.getZ()),
					String.format("%.1f", speed), player.input.keyPresses.forward() ? 1 : 0, player.isSprinting() ? 1 : 0, PathWalkerClient.navigation().movement().activePlan());
			}
		}
		if (DEBUG && (player.input.keyPresses.left() || player.input.keyPresses.right() || player.input.keyPresses.backward())) {
			sideKeyTicks++;
		}
		if (DEBUG && (kind(player.getBlockX(), player.getBlockZ()) & WOOD) != 0) {
			woodTicks++;
		}
		Vec3 position = player.position();
		if (position.distanceToSqr(lastPosition) > 64.0) {
			stop("Moved by something else");
			return;
		}
		lastPosition = position;
		ticks++;
		turned += Math.abs(Mth.wrapDegrees(player.getYRot() - lastYaw));
		lastYaw = player.getYRot();

		if (ticks % 600 == 0) {
			int old = ticks - (int) MEMORY;
			claimed.values().removeIf(when -> when < old);
		}
		if (fieldPartial && ticks % 100 == 0 && loadedChunks() != fieldChunks) {
			// More of the ground round about has loaded since the field was worked out.
			walls.clear();
			buildField();
		}
		NavigationController navigation = PathWalkerClient.navigation();
		NavigationController.State walk = navigation.state();
		if (!navigation.isActive()) {
			// The first point, or the walk came to an end (it arrived before the way on was joined, or found no way).
			if (target != null) {
				restarts++;
				failures = walk == NavigationController.State.FAILED ? failures + 1 : failures;
				if (failures >= 3) {
					stop("Could not find a way over the " + blocks.what());
					return;
				}
			}
			// The curve from where the player stands, a few steps of it, so there is some way to walk while the rest is laid out.
			planned.clear();
		escapes = 0;
			// What was dug is remembered through a restart: forgotten, the whole field looked new again.
			deadEnds = 0;
			laid = 0;
			// Which way to set off: the way the player faces if a curve goes on from it, else the nearest way round that one does.
			// Off the area (the lower level chosen, from above it): first to the nearest of it, well inside its edge.
			Step at = null;
			Vec3 into = field.get(BlockPos.asLong(player.getBlockX(), 0, player.getBlockZ())) > 0 ? null : nearestInField(position);
			for (int k = 0; k < 24 && at == null && into == null; k++) {
				Step tried = new Step(position, player.getYRot() + (k % 2 == 1 ? -30.0 : 30.0) * ((k % 12 + 1) / 2), 0.0, 0.0, 0, false);
				at = onward(tried, k < 12 ? MUST_REACH : 2) != null ? tried : null;
			}
			Step first = null;
			for (int i = 0; i < 4 && at != null; i++) {
				Step step = onward(at, 1);
				if (step == null || i > 0 && besideCactus(step)) {
					break;
				}
				first = step;
				at = step;
			}
			if (first == null && into != null) {
				first = new Step(into, facing(position, into), 0.0, 0.0, 0, false);
			}
			if (first == null) {
				Vec3 point = pick(position, player.getYRot(), Mth.floor(player.getY() + 0.2));
				if (point == null) {
					stop("No " + blocks.what() + " to walk to from here");
					return;
				}
				first = new Step(point, facing(position, point), 0.0, 0.0, 0, false);
			}
			end = first;
			give(first);
			navigation.start(BlockPos.containing(first.point.x, first.point.y, first.point.z), false);
		} else if (walk == NavigationController.State.FOLLOWING && target != null) {
			double left = navigation.routeLeft();
			if (DEBUG) {
				if (left < lastLeft - 2.0) {
					cuts++;
					cutBlocks += lastLeft - left;
					PathWalkerClient.LOGGER.info("[" + tag + "] cut t{} left {} -> {} at {} {} gave {}", ticks, String.format("%.1f", lastLeft), String.format("%.1f", left), String.format("%.1f", position.x), String.format("%.1f", position.z), gaveThisTick);
				}
				lastLeft = left;
				gaveThisTick = false;
			}
			long began = System.nanoTime();
			extend(left);
			searchNanos += System.nanoTime() - began;
			if (ticks == 300 && DEBUG) {
				StringBuilder dump = new StringBuilder();
				cells.clear();
				walls.clear();
				for (int z = -440; z < -310; z++) {
					for (int x = 110; x < 350; x++) {
						int kind = kind(x, z);
						dump.append(field.get(BlockPos.asLong(x, 0, z)) <= 0 && (kind & (LEVEL | FLAT)) != 0 && (kind & HURTS) == 0 ? '.' : (kind & UNKNOWN) != 0 ? '?' : (kind & HURTS) != 0 ? 'C' : (kind & WOOD) != 0 ? 'W' : (kind & STONE) != 0 ? 'S' : (kind & LEVEL) != 0 ? (char) ('0' + levelOf(kind) - anchorY + 1) : (kind & FLAT) != 0 ? (char) ('a' + levelOf(kind) - anchorY + 1) : '#');
					}
					dump.append('\n');
				}
				StringBuilder levels = new StringBuilder();
				for (int z = -440; z < -310; z++) {
					for (int x = 110; x < 350; x++) {
						int kind = kind(x, z);
						levels.append((kind & UNKNOWN) != 0 ? '?' : (kind & HURTS) != 0 ? 'C' : (kind & (LEVEL | FLAT)) == 0 ? '#' : (char) ((kind & LEVEL) != 0 ? '5' + levelOf(kind) - anchorY : 'e' + levelOf(kind) - anchorY));
					}
					levels.append('\n');
				}
				try {
					java.nio.file.Files.writeString(java.nio.file.Path.of("sand-levels.txt"), levels.toString());
					java.nio.file.Files.writeString(java.nio.file.Path.of("sand-kinds.txt"), dump.toString());
				} catch (java.io.IOException e) {
					PathWalkerClient.LOGGER.warn("[" + tag + "] dump failed", e);
				}
			}
			if (ticks % 20 == 0 && DEBUG) {
				PathWalkerClient.LOGGER.info("[" + tag + "] t{} left {} planned {} deadEnds {} complete {} end {} {} search {} ms a tick", ticks, String.format("%.1f", left), planned.size(), deadEnds,
					navigation.routeComplete(), String.format("%.1f", end.point.x), String.format("%.1f", end.point.z), String.format("%.2f", searchNanos / 20.0E6));
				searchNanos = 0;
			}
			if (navigation.routeComplete()) {
				// The route in hand is kept this far ahead of the player, a point at a time; a few points more are held back,
				// laid out but not yet given, so a curve that turns out to lead nowhere can be taken back before it is walked.
				double ahead = Math.max(12.0, s().ahead);
				if (left < ahead && (planned.size() > RESERVE || left < Math.min(25.0, ahead) && !planned.isEmpty())) {
					Step next = planned.peekFirst();
					if (DEBUG && besideCactus(next) && planned.size() > 1) {
						PathWalkerClient.LOGGER.info("[" + tag + "-skip] {} {} {}", ticks, String.format("%.2f", next.point.x), String.format("%.2f", next.point.z));
					}
					if (besideCactus(next) && planned.size() > 1) {
						// Not a place to send PathWalker to stand: the point after it is given instead, and the way there goes round.
						end = planned.removeFirst();
						escapes = Math.max(0, escapes - 1);
					} else if (navigation.continueTo(BlockPos.containing(next.point.x, next.point.y, next.point.z))) {
						end = planned.removeFirst();
						escapes = Math.max(0, escapes - 1);
						failures = 0;
						givenBlocks += Math.hypot(next.point.x - target.point.x, next.point.z - target.point.z);
						gaveThisTick = true;
						give(next);
						askedAt = ticks;
					}
				}
			} else if (ticks - askedAt > 30) {
				// The way on to the last point given has not been joined: asked for again.
				navigation.continueTo(BlockPos.containing(target.point.x, target.point.y, target.point.z));
				askedAt = ticks;
			}
		}
		// The view down at the ground ahead, never quite still; the shovel on it while the walk goes.
		pitchDrift += -pitchDrift * 0.05 / 4.0 + 3.0 * Math.sqrt(2.0 * 0.05 / 4.0) * random.nextGaussian();
		// And a quicker, smaller unsteadiness over it, with now and then a little nudge up or down, as a hand resettles.
		pitchJitter += -pitchJitter / 12.0 + s().viewWobble * 0.8 * Math.sqrt(2.0 / 12.0) * random.nextGaussian();
		if (random.nextDouble() < 1.0 / 50.0) {
			pitchNudge = random.nextGaussian() * s().viewWobble * 1.5;
		}
		pitchNudge *= 0.985;
		navigation.movement().holdPitch((float) Math.clamp(pitchBase + pitchDrift + pitchJitter + pitchNudge, 25.0, 75.0));
		// Held the whole time it walks, over dirt as over sand, as a hand holds it.
		minecraft.options.keyAttack.setDown(navigation.state() == NavigationController.State.FOLLOWING);
	}

	private boolean besideCactus(Step step) {
		int x = Mth.floor(step.point.x);
		int z = Mth.floor(step.point.z);
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if ((kind(x + dx, z + dz) & HURTS) != 0) {
					return true;
				}
			}
		}
		return false;
	}

	/** The field's column nearest the player at least INTO_DEEP inside its edge (or the deepest there is), as a point to walk to. */
	private Vec3 nearestInField(Vec3 from) {
		long best = Long.MIN_VALUE;
		double nearest = Double.MAX_VALUE;
		int deep = Math.min(INTO_DEEP, fieldDeepest);
		for (var entry : field.long2IntEntrySet()) {
			if (entry.getIntValue() - 1 < deep) {
				continue;
			}
			long key = entry.getLongKey();
			double away = Math.hypot(BlockPos.getX(key) + 0.5 - from.x, BlockPos.getZ(key) + 0.5 - from.z);
			if (away < nearest) {
				nearest = away;
				best = key;
			}
		}
		if (best == Long.MIN_VALUE) {
			return null;
		}
		int x = BlockPos.getX(best);
		int z = BlockPos.getZ(best);
		return new Vec3(x + 0.5, levelOf(kind(x, z)), z + 0.5);
	}

	private static final int INTO_DEEP = 3;

	private static double facing(Vec3 from, Vec3 to) {
		return Math.toDegrees(Math.atan2(-(to.x - from.x), to.z - from.z));
	}

	private void give(Step next) {
		target = next;
		if (DEBUG) {
			PathWalkerClient.LOGGER.info("[" + tag + "-give] {} {} {} {} {}", ticks, String.format("%.2f", next.point.x), String.format("%.2f", next.point.z), (int) next.point.y, next.up ? 1 : 0);
		}
		points++;
		visited.addLast(next.point);
		if (visited.size() > 6) {
			visited.removeFirst();
		}
	}

	/**
	 * Lays the curve out further: a point on from the last one, up to QUEUE of them beyond what PathWalker has. Where the
	 * curve would lead nowhere (the sand's edge, a house, another level), the last few points are taken back and the loop is
	 * turned the other way from there: seen and settled a long way before the player is there, so there is no corner to it.
	 */
	/** Route left, in blocks, under which a curve that has come to a dead end twice is given up for a point somewhere else. */
	private static final double SHORT_ROUTE = 18.0;

	private void extend(double routeLeft) {
		if (planned.size() >= QUEUE) {
			return;
		}
		Step from = planned.isEmpty() ? end : planned.peekLast();
		// How far on a curve must be seen to go: less with each one taken back (in a tight place a short way on is all
		// there is), and with the route running short any step that can be walked will do.
		int reach = routeLeft < 20.0 && planned.isEmpty() ? 1 : Math.max(1, MUST_REACH - 2 * deadEnds);
		Step next = onward(from, reach);
		if (next == null && waiting) {
			return;
		}
		if (next != null) {
			planned.addLast(next);
			claim(next.point);
			if (next.up) {
				lastUp = ticks;
			}
			if (++laid >= 8) {
				laid = 0;
				deadEnds = Math.max(0, deadEnds - 1);
			}
			return;
		}
		deadEnds++;
		turnedBack++;
		laid = 0;
		for (int drop = Math.min(planned.size() - escapes, 3 * deadEnds); drop > 0; drop--) {
			planned.removeLast();
		}
		if (deadEnds == 1) {
			// The other way round, from further back.
			loopSign = -loopSign;
			loopTurnLeft = 0.0;
			straightLeft = 0.0;
			newLoop(false);
		}
		// With the route running short it does not wait for six dead ends: the player would come to its end and stand (s61:
		// seven stops of a quarter of a second, each where the curve had run into a corner of the field).
		boolean short_ = routeLeft < SHORT_ROUTE && deadEnds >= 2;
		if ((planned.isEmpty() || short_) && deadEnds >= (short_ ? 2 : 6)) {
			// No curve goes on from the last point, however tight: a point somewhere else, and a new curve from there.
			// From the last point kept: the points after it led into the corner, and go.
			while (planned.size() > escapes) {
				planned.removeLast();
			}
			Step last = planned.isEmpty() ? end : planned.peekLast();
			Vec3 point = pick(last.point, last.heading, Mth.floor(last.point.y + 0.2));
			if (point != null) {
				planned.addLast(new Step(point, facing(last.point, point), 0.0, 0.0, 0, false));
				escapes = planned.size();
			}
			corners++;
			deadEnds = 3;
		}
	}

	private void claim(Vec3 point) {
		int x = Mth.floor(point.x);
		int z = Mth.floor(point.z);
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				claimed.put(BlockPos.asLong(x + dx, 0, z + dz), ticks);
			}
		}
	}

	private static final int LEVEL = 1;
	private static final int HURTS = 4;
	private static final int FLAT = 8;
	private static final int ARM = 16;
	/** A column in a part of the world not loaded yet: a curve stops there for now without being counted as leading nowhere. */
	private static final int UNKNOWN = 32;
	/** Planks, logs or wooden slabs underfoot: the plank track and walkways, kept off where there is another way. */
	private static final int WOOD = 64;
	/** Sandstone that is not sand dug and growing back: the desert's own, nothing to dig. Walked on like dirt, not counted as sand. */
	private static final int STONE = 128;
	private boolean sawUnknown;

	/**
	 * What a column is to the curve, which digging does not change: sand to stand on (LEVEL), other flat ground such as a
	 * patch of dirt or a path (FLAT), a cactus or the like where the body would be (HURTS) or overhead, where a jump would
	 * meet it (ARM: the desert's cactus has arms). None of them: a wall, a hole, water.
	 */
	private int kind(int x, int z) {
		long key = BlockPos.asLong(x, 0, z);
		int known = cells.get(key);
		if (known >= 0) {
			return known;
		}
		if (!level.hasChunk(x >> 4, z >> 4)) {
			// Not loaded yet: not known, and not kept, so it is looked at again once it is.
			sawUnknown = true;
			return UNKNOWN;
		}
		int kind = 0;
		int y = surface(x, z, anchorY + 1);
		if (y != NONE && Math.abs(y + 1 - anchorY) <= LEVELS) {
			kind |= LEVEL | (y + 1 - anchorY + LEVELS) << 8;
			// What would be broken here: the ground itself, or what stands on it.
			int at = blocks.raised() ? y + 1 : y;
			BlockState top = level.getBlockState(probe.set(x, at, z));
			if (blocks.placeholder().test(top) && !MinedBlocks.isDug(BlockPos.asLong(x, at, z))) {
				kind |= STONE;
			}
		} else {
			int ground = ground(x, z);
			if (ground != NONE) {
				kind |= FLAT | (ground - anchorY + LEVELS) << 8;
				BlockState top = level.getBlockState(probe.set(x, ground - 1, z));
				if (top.is(BlockTags.PLANKS) || top.is(BlockTags.WOODEN_SLABS) || top.is(BlockTags.WOODEN_STAIRS) || top.is(BlockTags.LOGS) || top.is(BlockTags.WOODEN_TRAPDOORS)) {
					kind |= WOOD;
				}
			}
		}
		if (kind != 0) {
			int at = levelOf(kind);
			if (hurtsAt(x, at, z) || hurtsAt(x, at + 1, z)) {
				kind |= HURTS;
			}
			for (int h = at + 2; h <= at + 4; h++) {
				if (hurtsAt(x, h, z)) {
					kind |= ARM;
				}
			}
		} else {
			for (int h = anchorY - LEVELS; h <= anchorY + LEVELS + 1; h++) {
				if (hurtsAt(x, h, z)) {
					kind |= HURTS;
				}
			}
		}
		cells.put(key, kind);
		return kind;
	}

	/**
	 * The level a player could stand at on a column that is not sand: flat ground of some other kind (dirt, a path, a slab), a
	 * block up or down from where it started at most. NONE where the column is a wall, a fence, a hole, water.
	 */
	private int ground(int x, int z) {
		for (int y = anchorY + LEVELS + 2; y >= anchorY - LEVELS - 1; y--) {
			BlockState state = level.getBlockState(probe.set(x, y, z));
			if (!state.getFluidState().isEmpty() || hurts(state.getBlock())) {
				return NONE;
			}
			VoxelShape shape = state.getCollisionShape(level, probe);
			if (shape.isEmpty()) {
				continue;
			}
			return y + 1 <= anchorY + LEVELS && shape.max(Direction.Axis.Y) <= 1.0 ? y + 1 : NONE;
		}
		return NONE;
	}

	/** The level a player stands at on a column that has the LEVEL or the FLAT flag. */
	private int levelOf(int kind) {
		return (kind >> 8) - LEVELS + anchorY;
	}

	/**
	 * The sand it started on is the sand it digs: a block up or down from there at most (a sand field is rarely one level
	 * all over, and a hand goes down a step and back up one without a thought), never up a hill, terrace by terrace.
	 */
	private static final int LEVELS = 1;
	/** A wall further off than this is not felt; one nearer than WALL_GAP is too near to walk by. */
	private static final int WALL_SEEN = 4;
	private static final int WALL_GAP = 2;

	/** How far the nearest wall is (a house, a hill's side, a hole, water: nowhere to stand, and not a cactus), in blocks, up to WALL_SEEN. */
	private int wallDistance(int x, int z) {
		long key = BlockPos.asLong(x, 0, z);
		int known = walls.get(key);
		if (known >= 0) {
			return known;
		}
		int distance = WALL_SEEN;
		boolean before = sawUnknown;
		sawUnknown = false;
		search:
		for (int r = 0; r < WALL_SEEN; r++) {
			for (int i = -r; i <= r; i++) {
				if (isWall(x + i, z - r) || isWall(x + i, z + r) || isWall(x - r, z + i) || isWall(x + r, z + i)) {
					distance = r;
					break search;
				}
			}
		}
		if (!sawUnknown) {
			walls.put(key, distance);
		}
		sawUnknown |= before;
		return distance;
	}

	private boolean isWall(int x, int z) {
		return (kind(x, z) & (LEVEL | FLAT | HURTS | UNKNOWN)) == 0;
	}

	/** How lately the curve has been over a column: 1 just now, down to 0 after MEMORY ticks. */
	private double warmth(int x, int z) {
		int when = claimed.get(BlockPos.asLong(x, 0, z));
		return when < 0 ? 0.0 : Math.max(0.0, 1.0 - (ticks - when) / MEMORY);
	}

	private static final double MEMORY = 1200.0;
	/** The curve is tried out in steps of this many blocks, and a point of it is every STEPS_A_POINT of them. */
	private static final double STEP = 1.5;
	private static final int STEPS_A_POINT = 2;
	/** How far on a curve is tried out, in points; and how many it must be seen to go on, or it leads nowhere. */
	private static final int AHEAD = 15;
	private static final int MUST_REACH = 9;
	private static final int QUEUE = 9;
	private static final int RESERVE = 4;
	/** How many curves are kept at each point on (the best, one for each place and facing). */
	private static final int BEAM = 80;
	/** The most a curve bends, in degrees a block: as a rule, and where nothing gentler goes on (a rounded turn about, at a dead end). */
	private static final double BEND = 7.0;
	private static final double TIGHT_BEND = 18.0;
	/** How far across dirt a curve may go before it must be on sand again, in steps. */
	private static final int DRY_STEPS = 2;
	/**
	 * What a step over dirt costs a curve, and each block of dirt or path beside it: enough that a curve crosses a dirt band
	 * where it is narrowest or has a sand strip through it, rather than anywhere (f4: 51 ticks of 1800 on dirt, most of them
	 * three crossings of the mottled band west of the start, the user: "goes a little too far onto the dirt for a section").
	 */
	private static final double DRY_COST = 2.5;
	private static final double FLAT_COST = 0.7;
	/**
	 * And planks underfoot (centre 4, each beside 1). Doubling it did not keep the walk off the old plank road half buried
	 * across the lower field (f7 164 ticks of 1800 on wood, f8 at 3.0 139): its planks lie among sand still to dig.
	 */
	private static final double WOOD_COST = 1.5;
	/** How far from the curve the walk may stray, in blocks. */
	private static final double ROUTE_WIDTH = 1.6;
	/** The least time between two steps up a level, in ticks. */
	private static final int UP_EVERY = 600;
	/** Roaming: how hard the curve is drawn to the place it roams to (a block nearer is worth this), when it has got there, and how long it tries. */
	private static final double ROAM_PULL = 0.12;
	private static final double ROAM_REACHED = 10.0;
	private static final int ROAM_MOST = 700;
	/** A place to roam to is at least this far off. */
	private static final double ROAM_NEAREST = 30.0;
	private double roamX;
	private double roamZ;
	private int roamAt = -1;
	private double roamTurn = 10.0;
	private final Long2IntOpenHashMap roamDist = new Long2IntOpenHashMap();
	{
		roamDist.defaultReturnValue(-1);
	}
	private static final int ROAM_AIM = 8;
	private static final int ROAM_WIDE = 3;
	private static final int ROAM_STALL = 240;
	private static final double ROAM_FARTHEST = 70.0;
	private int roamProgressAt;
	private double roamBest;
	private final it.unimi.dsi.fastutil.longs.LongOpenHashSet wideHere = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
	/** Places roamed to and not got to, with the tick: none near one is picked for ROAM_MISS_TICKS. */
	private final ArrayList<double[]> roamMissed = new ArrayList<>();
	private static final int ROAM_MISS_TICKS = 3600;
	private static final double ROAM_MISS_NEAR = 25.0;

	private boolean nearMissed(double x, double z) {
		roamMissed.removeIf(m -> ticks - m[2] > ROAM_MISS_TICKS);
		for (double[] m : roamMissed) {
			if (Math.hypot(x - m[0], z - m[1]) < ROAM_MISS_NEAR) {
				return true;
			}
		}
		return false;
	}

	/** Steps over the field from (x, z) to the place roamed to; off the field, as far as the farthest field column. */
	private double roamDistance(int x, int z) {
		int d = roamDist.get(BlockPos.asLong(x, 0, z));
		return d >= 0 ? d : 200.0;
	}

	/** Somewhere deep in the field, far from (x, z), whose sand has gone longest undug; a little at random among the like. */
	private void pickRoam(double x, double z) {
		double best = Double.NEGATIVE_INFINITY;
		// Only somewhere joined to here by wide sand (ROAM_WIDE from the field's edge and more): a place through a neck or over
		// the planks is one the curves do not get to (s53: three picks in a row in the far field, each missed after 35 s).
		wideHere.clear();
		java.util.ArrayDeque<Long> open = new java.util.ArrayDeque<>();
		int hx = Mth.floor(x), hz = Mth.floor(z);
		for (int dx = -5; dx <= 5; dx++) {
			for (int dz = -5; dz <= 5; dz++) {
				long k = BlockPos.asLong(hx + dx, 0, hz + dz);
				if (field.get(k) >= 1 + ROAM_WIDE && wideHere.add(k)) {
					open.add(k);
				}
			}
		}
		while (!open.isEmpty()) {
			long at = open.poll();
			int ax = BlockPos.getX(at), az = BlockPos.getZ(at);
			for (int k = 0; k < 4; k++) {
				long next = BlockPos.asLong(ax + (k == 0 ? 1 : k == 1 ? -1 : 0), 0, az + (k == 2 ? 1 : k == 3 ? -1 : 0));
				if (field.get(next) >= 1 + ROAM_WIDE && wideHere.add(next)) {
					open.add(next);
				}
			}
		}
		for (it.unimi.dsi.fastutil.longs.Long2IntMap.Entry e : field.long2IntEntrySet()) {
			if (e.getIntValue() < 1 + CORE_DEEP) {
				continue;
			}
			long key = e.getLongKey();
			int cx = BlockPos.getX(key), cz = BlockPos.getZ(key);
			if (Math.floorMod(cx, 3) != 0 || Math.floorMod(cz, 3) != 0) {
				continue;
			}
			double d = Math.hypot(cx + 0.5 - x, cz + 0.5 - z);
			if (d < ROAM_NEAREST || nearMissed(cx + 0.5, cz + 0.5) || !wideHere.isEmpty() && !wideHere.contains(key)) {
				continue;
			}
			double cold = 0.0;
			int n = 0;
			for (int dx = -4; dx <= 4; dx += 2) {
				for (int dz = -4; dz <= 4; dz += 2) {
					cold += 1.0 - warmth(cx + dx, cz + dz);
					n++;
				}
			}
			if (d > ROAM_FARTHEST) {
				continue;
			}
			// Sand left longest is what counts; a little for being further, so the loops run long.
			// And open sand: deep inside the field there is room for a big loop (s55: picks in the small far field, crowded with
			// cacti, gave tangles of small ones).
			double score = 2.0 * cold / n + 0.3 * d / ROAM_FARTHEST + 0.08 * Math.min(e.getIntValue() - 1, 15) + random.nextDouble() * 0.5;
			if (score > best) {
				best = score;
				roamX = cx + 0.5;
				roamZ = cz + 0.5;
			}
		}
		if (best == Double.NEGATIVE_INFINITY) {
			roamAt = -1;
			return;
		}
		roamAt = ticks;
		roamProgressAt = ticks;
		roamBest = Double.POSITIVE_INFINITY;
		// Steps over the field from the place, for the curve to be drawn along.
		roamDist.clear();
		java.util.ArrayDeque<Long> queue = new java.util.ArrayDeque<>();
		long goal = BlockPos.asLong(Mth.floor(roamX), 0, Mth.floor(roamZ));
		roamDist.put(goal, 0);
		queue.add(goal);
		while (!queue.isEmpty()) {
			long at = queue.poll();
			int d = roamDist.get(at);
			int ax = BlockPos.getX(at), az = BlockPos.getZ(at);
			for (int k = 0; k < 4; k++) {
				long next = BlockPos.asLong(ax + (k == 0 ? 1 : k == 1 ? -1 : 0), 0, az + (k == 2 ? 1 : k == 3 ? -1 : 0));
				if (field.containsKey(next) && !roamDist.containsKey(next)) {
					roamDist.put(next, d + 1);
					queue.add(next);
				}
			}
		}
		roamTurn = 8.0 + random.nextDouble() * 8.0;
		if (DEBUG) {
			PathWalkerClient.LOGGER.info("[" + tag + "] roam t{} from {} {} to {} {} turn {}", ticks, String.format("%.0f", x), String.format("%.0f", z), String.format("%.0f", roamX), String.format("%.0f", roamZ), String.format("%.1f", roamTurn));
		}
	}
	/** Depth inside the field is told apart up to this; nearer the edge than EDGE_NEAR counts against a curve. */
	private static final int DEPTH_SEEN = 14;
	private static final int EDGE_NEAR = 3;
	/** Sand is open when this share of the square about it (OPEN_WIDE each way) is sand; the home field is the open sand joined to the start. */
	private static final double OPEN_SAND = 0.25;
	private static final int OPEN_WIDE = 7;
	/** A field smaller than this is no field: more is let in (other levels, then less open sand). */
	private static final int FIELD_LEAST = 400;
	private static final int LEVEL_LEAST = 900;
	/** A pocket joined to the field by a neck narrower than twice this is left out; a gap in the field of up to HOLE_MOST columns (a cactus, a bush) is not its edge. */
	private static final int CORE_DEEP = 3;
	/** The field reaches this far over dirt or a path from its sand, no further (the user: it went too far onto the dirt). */
	private static final int FIELD_DRY = 2;
	private static final int HOLE_MOST = 6;
	/** Houses this near each other have a village between them; and how near a house the field comes. */
	private static final int HOUSE_JOIN = 11;
	private static final int HOUSE_KEEP = 5;

	/**
	 * Works out the home field: the open sand where it started. Sand between houses, by paths or among rock has too little
	 * sand about it to be open, so a village's sand is not part of the field though it touches it; nor is a pocket of sand
	 * off a narrow neck, where a loop would not fit. The curve never leaves the field.
	 */
	private void buildField() {
		int reach = (int) MAP_REACH;
		int n = 2 * reach + 1;
		int x0 = Mth.floor(anchorX) - reach;
		int z0 = Mth.floor(anchorZ) - reach;
		int[] kinds = new int[n * n];
		boolean before = sawUnknown;
		sawUnknown = false;
		for (int j = 0; j < n; j++) {
			for (int i = 0; i < n; i++) {
				kinds[j * n + i] = kind(x0 + i, z0 + j);
			}
		}
		fieldPartial = sawUnknown;
		sawUnknown |= before;
		fieldChunks = loadedChunks();
		boolean[] village = village(kinds, n, x0, z0);
		// How much sand there is in any square, from sums over the whole.
		int[] sum = new int[(n + 1) * (n + 1)];
		for (int j = 0; j < n; j++) {
			for (int i = 0; i < n; i++) {
				int kind = kinds[j * n + i];
				int sand = (kind & (UNKNOWN | STONE)) == 0 && (kind & (LEVEL | HURTS)) != 0 ? 1 : 0;
				sum[(j + 1) * (n + 1) + i + 1] = sand + sum[j * (n + 1) + i + 1] + sum[(j + 1) * (n + 1) + i] - sum[j * (n + 1) + i];
			}
		}
		boolean[] in = new boolean[n * n];
		fieldOneLevel = false;
		// The chosen area: the level it starts on (or any level, if that has too little), the level below only, or both.
		boolean below = s().area == 1;
		for (int pass = 0; pass < 5; pass++) {
			boolean oneLevel = pass == 0 || below;
			if (pass == 0 && s().area == 2) {
				continue;
			}
			double least = pass <= 1 ? OPEN_SAND : pass == 2 ? OPEN_SAND * 0.8 : pass == 3 ? OPEN_SAND * 0.6 : 0.0;
			in = flood(kinds, sum, village, n, reach, least, oneLevel, below ? anchorY - 1 : oneLevel ? anchorY : Integer.MIN_VALUE);
			fieldOneLevel = oneLevel;
			if (count(in) >= (oneLevel ? LEVEL_LEAST : FIELD_LEAST)) {
				break;
			}
		}
		int flooded = count(in);
		int[] deep = depths(in, n);
		boolean[] kept = core(in, deep, n, reach);
		if (kept != null && count(kept) >= FIELD_LEAST) {
			in = kept;
			deep = depths(in, n);
		}
		field.clear();
		fieldDeepest = 0;
		SandArea.set(outline(in, kinds, n, x0, z0));
		for (int j = 0; j < n; j++) {
			for (int i = 0; i < n; i++) {
				if (in[j * n + i]) {
					field.put(BlockPos.asLong(x0 + i, 0, z0 + j), deep[j * n + i] + 1);
					fieldDeepest = Math.max(fieldDeepest, deep[j * n + i]);
				}
			}
		}
		if (DEBUG) {
			PathWalkerClient.LOGGER.info("[" + tag + "] field t{}: {} columns ({} before the neck cut), deepest {}, one level {}, partial {}", ticks, field.size(), flooded, fieldDeepest, fieldOneLevel, fieldPartial);
		}
	}

	/**
	 * How far round the start the sand is mapped, each way, in blocks. The field is the open sand joined to the start within
	 * it: its own edges (rock, houses, the village, a neck too narrow for a loop) bound the loops, not a distance.
	 */
	private static final double MAP_REACH = 140.0;
	/** The longest piece the outline is drawn in, in blocks (pieces are culled by distance as a whole). */
	private static final int OUTLINE_PIECE = 8;
	/** How far the outline's straight runs may stray from the grid's edge, in blocks; loops of fewer grid edges are not drawn. */
	private static final double OUTLINE_SLACK = 0.8;
	private static final int OUTLINE_LEAST = 12;

	/** A closed loop with the corners that stray less than slack from the line past them taken out (Douglas-Peucker). */
	private static ArrayList<double[]> straightened(ArrayList<double[]> loop, double slack) {
		int count = loop.size();
		int far = 0;
		double most = -1.0;
		for (int k = 1; k < count; k++) {
			double d = Math.hypot(loop.get(k)[0] - loop.get(0)[0], loop.get(k)[1] - loop.get(0)[1]);
			if (d > most) {
				most = d;
				far = k;
			}
		}
		boolean[] keep = new boolean[count];
		keep[0] = true;
		keep[far] = true;
		ArrayDeque<int[]> spans = new ArrayDeque<>();
		spans.add(new int[] {0, far});
		spans.add(new int[] {far, count});
		while (!spans.isEmpty()) {
			int[] span = spans.poll();
			double[] p = loop.get(span[0]);
			double[] q = loop.get(span[1] % count);
			int worst = -1;
			double worstOff = slack;
			for (int k = span[0] + 1; k < span[1]; k++) {
				double off = offLine(loop.get(k), p, q);
				if (off > worstOff) {
					worstOff = off;
					worst = k;
				}
			}
			if (worst >= 0) {
				keep[worst] = true;
				spans.add(new int[] {span[0], worst});
				spans.add(new int[] {worst, span[1]});
			}
		}
		ArrayList<double[]> kept = new ArrayList<>();
		for (int k = 0; k < count; k++) {
			if (keep[k]) {
				kept.add(loop.get(k));
			}
		}
		return kept;
	}

	private static double offLine(double[] r, double[] p, double[] q) {
		double dx = q[0] - p[0];
		double dz = q[1] - p[1];
		double length = dx * dx + dz * dz;
		double f = length < 1.0E-9 ? 0.0 : Mth.clamp(((r[0] - p[0]) * dx + (r[1] - p[1]) * dz) / length, 0.0, 1.0);
		return Math.hypot(r[0] - p[0] - f * dx, r[1] - p[1] - f * dz);
	}

	/** A closed loop with its corners cut a quarter of the way along each side (one round of Chaikin's). */
	private static ArrayList<double[]> rounded(ArrayList<double[]> loop) {
		ArrayList<double[]> out = new ArrayList<>(loop.size() * 2);
		for (int k = 0; k < loop.size(); k++) {
			double[] p = loop.get(k);
			double[] q = loop.get((k + 1) % loop.size());
			out.add(new double[] {0.75 * p[0] + 0.25 * q[0], 0.75 * p[1] + 0.25 * q[1], p[2]});
			out.add(new double[] {0.25 * p[0] + 0.75 * q[0], 0.25 * p[1] + 0.75 * q[1], Math.max(p[2], q[2])});
		}
		return out;
	}

	/**
	 * The field's outline for SandArea: the edges between its columns and the ground outside it, as pieces of at most
	 * OUTLINE_PIECE blocks along x or z at the feet's height. Holes inside it (a cactus, a rock) are not outlined.
	 */
	private float[] outline(boolean[] in, int[] kinds, int n, int x0, int z0) {
		// The outside: what is not field and can be reached from the map's edge without crossing the field.
		boolean[] outside = new boolean[n * n];
		int[] queue = new int[n * n];
		int head = 0;
		int tail = 0;
		for (int k = 0; k < n; k++) {
			for (int at : new int[] {k, (n - 1) * n + k, k * n, k * n + n - 1}) {
				if (!in[at] && !outside[at]) {
					outside[at] = true;
					queue[tail++] = at;
				}
			}
		}
		while (head < tail) {
			int at = queue[head++];
			int i = at % n;
			int j = at / n;
			for (int side = 0; side < 4; side++) {
				int a = i + (side == 0 ? 1 : side == 1 ? -1 : 0);
				int b = j + (side == 2 ? 1 : side == 3 ? -1 : 0);
				if (a >= 0 && b >= 0 && a < n && b < n && !in[b * n + a] && !outside[b * n + a]) {
					outside[b * n + a] = true;
					queue[tail++] = b * n + a;
				}
			}
		}
		// The area's edge: grid edges between the area (the field and its holes) and the outside, each running clockwise
		// round it, chained into closed loops, then straightened (a staircase becomes the slant it steps along) and rounded.
		int m = n + 1;
		HashMap<Long, ArrayDeque<long[]>> from = new HashMap<>();
		for (int j = 0; j < n; j++) {
			for (int i = 0; i < n; i++) {
				if (outside[j * n + i]) {
					continue;
				}
				long y = levelOf(kinds[j * n + i]);
				if (j == 0 || outside[(j - 1) * n + i]) {
					from.computeIfAbsent((long) j * m + i, k -> new ArrayDeque<>()).add(new long[] {(long) j * m + i + 1, y});
				}
				if (i == n - 1 || outside[j * n + i + 1]) {
					from.computeIfAbsent((long) j * m + i + 1, k -> new ArrayDeque<>()).add(new long[] {(long) (j + 1) * m + i + 1, y});
				}
				if (j == n - 1 || outside[(j + 1) * n + i]) {
					from.computeIfAbsent((long) (j + 1) * m + i + 1, k -> new ArrayDeque<>()).add(new long[] {(long) (j + 1) * m + i, y});
				}
				if (i == 0 || outside[j * n + i - 1]) {
					from.computeIfAbsent((long) (j + 1) * m + i, k -> new ArrayDeque<>()).add(new long[] {(long) j * m + i, y});
				}
			}
		}
		it.unimi.dsi.fastutil.floats.FloatArrayList edges = new it.unimi.dsi.fastutil.floats.FloatArrayList();
		for (long start : new ArrayList<>(from.keySet())) {
			while (!from.get(start).isEmpty()) {
				ArrayList<double[]> loop = new ArrayList<>();
				long at = start;
				while (true) {
					ArrayDeque<long[]> out = from.get(at);
					if (out == null || out.isEmpty()) {
						break;
					}
					long[] edge = out.poll();
					loop.add(new double[] {x0 + at % m, z0 + at / m, edge[1]});
					at = edge[0];
					if (at == start) {
						break;
					}
				}
				if (loop.size() < OUTLINE_LEAST) {
					continue;
				}
				ArrayList<double[]> shape = rounded(rounded(straightened(loop, OUTLINE_SLACK)));
				for (int k = 0; k < shape.size(); k++) {
					double[] p = shape.get(k);
					double[] q = shape.get((k + 1) % shape.size());
					int pieces = (int) Math.ceil(Math.hypot(q[0] - p[0], q[1] - p[1]) / OUTLINE_PIECE);
					for (int s = 0; s < pieces; s++) {
						double f = (double) s / pieces;
						double g = (double) (s + 1) / pieces;
						edges.addElements(edges.size(), new float[] {(float) (p[0] + (q[0] - p[0]) * f), (float) (p[1] + (q[1] - p[1]) * f),
							(float) (p[0] + (q[0] - p[0]) * g), (float) (p[1] + (q[1] - p[1]) * g), (float) Math.max(p[2], q[2])});
					}
				}
			}
		}
		return edges.toFloatArray();
	}

	/** How many of the chunks the field is worked out over are loaded. */
	private int loadedChunks() {
		int reach = (int) MAP_REACH;
		int loaded = 0;
		for (int cx = Mth.floor(anchorX) - reach >> 4; cx <= Mth.floor(anchorX) + reach >> 4; cx++) {
			for (int cz = Mth.floor(anchorZ) - reach >> 4; cz <= Mth.floor(anchorZ) + reach >> 4; cz++) {
				loaded += level.hasChunk(cx, cz) ? 1 : 0;
			}
		}
		return loaded;
	}

	/** A block a house is built of (planks, logs, wool, glass and the like), as against the ground and what grows on it. */
	private static boolean isBuilt(BlockState state) {
		return state.is(BlockTags.PLANKS) || state.is(BlockTags.LOGS) || state.is(BlockTags.WOODEN_STAIRS) || state.is(BlockTags.WOODEN_SLABS) || state.is(BlockTags.WOODEN_FENCES)
			|| state.is(BlockTags.FENCE_GATES) || state.is(BlockTags.WOODEN_DOORS) || state.is(BlockTags.WOODEN_TRAPDOORS) || state.is(BlockTags.WOOL) || state.is(BlockTags.WOOL_CARPETS)
			|| state.is(BlockTags.BEDS) || state.is(BlockTags.IMPERMEABLE) || state.is(Blocks.HAY_BLOCK) || state.is(Blocks.CRAFTING_TABLE) || state.is(Blocks.BOOKSHELF)
			|| state.is(Blocks.CHEST) || state.is(Blocks.BARREL) || state.is(Blocks.LADDER);
	}

	/**
	 * The village: the houses, the ground between houses that stand near each other, and a margin about them. A house is a
	 * clump of columns with building blocks stacked on them (a wall); a wooden track or a fence post on the sand is not one.
	 * The houses are grown by HOUSE_JOIN, which closes the ground between neighbours, and shrunk back to leave HOUSE_KEEP.
	 */
	private boolean[] village(int[] kinds, int n, int x0, int z0) {
		boolean[] built = new boolean[n * n];
		for (int j = 0; j < n; j++) {
			for (int i = 0; i < n; i++) {
				if ((kinds[j * n + i] & UNKNOWN) != 0) {
					continue;
				}
				long key = BlockPos.asLong(x0 + i, 0, z0 + j);
				int known = builtColumns.get(key);
				if (known < 0) {
					int stacked = 0;
					for (int y = anchorY - 1; y <= anchorY + 12 && stacked < 3; y++) {
						stacked += isBuilt(level.getBlockState(probe.set(x0 + i, y, z0 + j))) ? 1 : 0;
					}
					known = stacked >= 3 ? 1 : 0;
					builtColumns.put(key, known);
				}
				built[j * n + i] = known == 1;
			}
		}
		boolean[] house = new boolean[n * n];
		boolean any = false;
		for (int j = 0; j < n; j++) {
			for (int i = 0; i < n; i++) {
				if (!built[j * n + i]) {
					continue;
				}
				int near = 0;
				for (int dz = -3; dz <= 3; dz++) {
					for (int dx = -3; dx <= 3; dx++) {
						int a = i + dx;
						int b = j + dz;
						near += a >= 0 && b >= 0 && a < n && b < n && built[b * n + a] ? 1 : 0;
					}
				}
				house[j * n + i] = near >= 5;
				any |= near >= 5;
			}
		}
		if (!any) {
			return house;
		}
		int[] grown = spread(house, n, HOUSE_JOIN, true);
		boolean[] big = new boolean[n * n];
		for (int at = 0; at < n * n; at++) {
			big[at] = grown[at] >= 0;
		}
		int[] shrunk = spread(big, n, HOUSE_JOIN - HOUSE_KEEP, false);
		boolean[] village = new boolean[n * n];
		for (int at = 0; at < n * n; at++) {
			village[at] = big[at] && shrunk[at] < 0;
		}
		return village;
	}

	/** Steps from the nearest column that is (or is not) of the set, out to 'most' of them; -1 further off. */
	private static int[] spread(boolean[] set, int n, int most, boolean of) {
		int[] steps = new int[n * n];
		java.util.Arrays.fill(steps, -1);
		int[] queue = new int[n * n];
		int head = 0;
		int tail = 0;
		for (int at = 0; at < n * n; at++) {
			if (set[at] == of) {
				steps[at] = 0;
				queue[tail++] = at;
			}
		}
		while (head < tail) {
			int at = queue[head++];
			if (steps[at] >= most) {
				continue;
			}
			int i = at % n;
			int j = at / n;
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					int a = i + dx;
					int b = j + dz;
					if (a < 0 || b < 0 || a >= n || b >= n || steps[b * n + a] >= 0) {
						continue;
					}
					steps[b * n + a] = steps[at] + 1;
					queue[tail++] = b * n + a;
				}
			}
		}
		return steps;
	}

	private static int count(boolean[] in) {
		int count = 0;
		for (boolean one : in) {
			count += one ? 1 : 0;
		}
		return count;
	}

	/** The open sand joined to the start (the middle of the square), with the narrow strips of other flat ground that run through it. */
	private boolean[] flood(int[] kinds, int[] sum, boolean[] village, int n, int middle, double least, boolean oneLevel, int wanted) {
		boolean[] in = new boolean[n * n];
		int start = -1;
		search:
		// The open sand nearest the start, of the level wanted: by the feet for the level it stands on, further off for another.
		for (int r = 0; r <= (wanted == Integer.MIN_VALUE || wanted == anchorY ? 10 : middle); r++) {
			for (int i = -r; i <= r; i++) {
				int[] ring = { middle + i, middle - r, middle + i, middle + r, middle - r, middle + i, middle + r, middle + i };
				for (int k = 0; k < 8; k += 2) {
					int kind = kinds[ring[k + 1] * n + ring[k]];
					if ((kind & LEVEL) != 0 && (kind & (HURTS | UNKNOWN | STONE)) == 0 && (wanted == Integer.MIN_VALUE || levelOf(kind) == wanted) && !village[ring[k + 1] * n + ring[k]] && open(sum, n, ring[k], ring[k + 1]) >= least) {
						start = ring[k + 1] * n + ring[k];
						break search;
					}
				}
			}
		}
		if (start < 0) {
			return in;
		}
		int home = levelOf(kinds[start]);
		boolean[] seen = new boolean[n * n];
		int[] queue = new int[n * n];
		byte[] dry = new byte[n * n];
		int head = 0;
		int tail = 0;
		queue[tail++] = start;
		seen[start] = true;
		while (head < tail) {
			int at = queue[head++];
			in[at] = true;
			int i = at % n;
			int j = at / n;
			for (int side = 0; side < 4; side++) {
				int a = i + (side == 0 ? 1 : side == 1 ? -1 : 0);
				int b = j + (side == 2 ? 1 : side == 3 ? -1 : 0);
				if (a < 0 || b < 0 || a >= n || b >= n || seen[b * n + a]) {
					continue;
				}
				int kind = kinds[b * n + a];
				if ((kind & (HURTS | UNKNOWN)) != 0 || (kind & (LEVEL | FLAT)) == 0 || village[b * n + a] || oneLevel && levelOf(kind) != home) {
					continue;
				}
				double open = open(sum, n, a, b);
				if ((kind & LEVEL) != 0 && (kind & STONE) == 0) {
					if (open < least) {
						continue;
					}
					dry[b * n + a] = 0;
				} else if (dry[at] < FIELD_DRY && open >= least * 0.7) {
					dry[b * n + a] = (byte) (dry[at] + 1);
				} else {
					continue;
				}
				seen[b * n + a] = true;
				queue[tail++] = b * n + a;
			}
		}
		return in;
	}

	private static double open(int[] sum, int n, int i, int j) {
		int a = Math.max(0, i - OPEN_WIDE);
		int b = Math.min(n, i + OPEN_WIDE + 1);
		int c = Math.max(0, j - OPEN_WIDE);
		int d = Math.min(n, j + OPEN_WIDE + 1);
		return (sum[d * (n + 1) + b] - sum[c * (n + 1) + b] - sum[d * (n + 1) + a] + sum[c * (n + 1) + a]) / (double) ((2 * OPEN_WIDE + 1) * (2 * OPEN_WIDE + 1));
	}

	/** How deep inside the field each column is: steps from the nearest ground outside it (0 outside). A cactus or an odd block inside the field is not its edge. */
	private static int[] depths(boolean[] in, int n) {
		boolean[] inside = in.clone();
		boolean[] marked = new boolean[n * n];
		int[] queue = new int[n * n];
		for (int from = 0; from < n * n; from++) {
			if (inside[from] || marked[from]) {
				continue;
			}
			int head = 0;
			int tail = 0;
			boolean open = false;
			queue[tail++] = from;
			marked[from] = true;
			while (head < tail) {
				int at = queue[head++];
				int i = at % n;
				int j = at / n;
				for (int side = 0; side < 4; side++) {
					int a = i + (side == 0 ? 1 : side == 1 ? -1 : 0);
					int b = j + (side == 2 ? 1 : side == 3 ? -1 : 0);
					if (a < 0 || b < 0 || a >= n || b >= n) {
						open = true;
						continue;
					}
					if (in[b * n + a] || marked[b * n + a]) {
						continue;
					}
					marked[b * n + a] = true;
					queue[tail++] = b * n + a;
				}
			}
			if (!open && tail <= HOLE_MOST) {
				for (int k = 0; k < tail; k++) {
					inside[queue[k]] = true;
				}
			}
		}
		int[] deep = new int[n * n];
		java.util.Arrays.fill(deep, -1);
		int head = 0;
		int tail = 0;
		for (int at = 0; at < n * n; at++) {
			if (!inside[at]) {
				deep[at] = 0;
				queue[tail++] = at;
			}
		}
		while (head < tail) {
			int at = queue[head++];
			int i = at % n;
			int j = at / n;
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					int a = i + dx;
					int b = j + dz;
					if (a < 0 || b < 0 || a >= n || b >= n || deep[b * n + a] >= 0) {
						continue;
					}
					deep[b * n + a] = deep[at] + 1;
					queue[tail++] = b * n + a;
				}
			}
		}
		for (int at = 0; at < n * n; at++) {
			if (deep[at] < 0) {
				// No ground outside it anywhere in the square.
				deep[at] = inside[at] ? n : 0;
			}
		}
		return deep;
	}

	/** The field without its pockets: what lies within reach of its deep middle, taken from the start. Null when it has no deep middle. */
	private static boolean[] core(boolean[] in, int[] deep, int n, int middle) {
		int best = -1;
		double nearest = Double.MAX_VALUE;
		for (int at = 0; at < n * n; at++) {
			if (deep[at] >= CORE_DEEP) {
				double away = Math.hypot(at % n - middle, at / n - middle);
				if (away < nearest) {
					nearest = away;
					best = at;
				}
			}
		}
		if (best < 0) {
			return null;
		}
		int[] near = new int[n * n];
		java.util.Arrays.fill(near, -1);
		int[] queue = new int[n * n];
		int head = 0;
		int tail = 0;
		queue[tail++] = best;
		near[best] = 0;
		// The deep middle joined to the start; then out from it as far as the edge is.
		for (int phase = 0; phase < 2; phase++) {
			while (head < tail) {
				int at = queue[head++];
				if (phase == 1 && near[at] > CORE_DEEP) {
					continue;
				}
				int i = at % n;
				int j = at / n;
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						int a = i + dx;
						int b = j + dz;
						if (a < 0 || b < 0 || a >= n || b >= n || near[b * n + a] >= 0 || deep[b * n + a] < (phase == 0 ? CORE_DEEP : 1)) {
							continue;
						}
						near[b * n + a] = phase == 0 ? 0 : near[at] + 1;
						queue[tail++] = b * n + a;
					}
				}
			}
			head = 0;
		}
		boolean[] kept = new boolean[n * n];
		for (int at = 0; at < n * n; at++) {
			kept[at] = near[at] >= 0 && in[at];
		}
		return kept;
	}

	/** A curve being tried out: where it has got to, how it faces and bends, and what it is worth so far. */
	private static final class Trial {
		double x, z, facing, easing, score, weight, to;
		int level;
		int dry;
		int ups;
		/** It has come to the end of the loaded world: it goes no further, and is not at a dead end. */
		boolean open;
		Step first;

		Trial copy() {
			Trial other = new Trial();
			other.x = x;
			other.z = z;
			other.facing = facing;
			other.easing = easing;
			other.score = score;
			other.weight = weight;
			other.to = to;
			other.level = level;
			other.dry = dry;
			other.ups = ups;
			other.open = open;
			other.first = first;
			return other;
		}
	}

	/**
	 * Takes a trial curve one short step on, bending towards 'to' (degrees a block): the bend comes on gradually, as a hand
	 * brings the mouse round. False where the step cannot be walked: a wall or a house near, a cactus underfoot, a drop or
	 * a rise of two, too far over dirt, a jump up under a cactus arm.
	 */
	private boolean roll(Trial trial, double to, double range) {
		if (trial.open) {
			return true;
		}
		if ((kind(Mth.floor(trial.x - Math.sin(Math.toRadians(trial.facing)) * STEP), Mth.floor(trial.z + Math.cos(Math.toRadians(trial.facing)) * STEP)) & UNKNOWN) != 0) {
			trial.open = true;
			return true;
		}
		trial.easing += (to - trial.easing) * 0.225;
		trial.facing += trial.easing * STEP * 0.5;
		trial.x += -Math.sin(Math.toRadians(trial.facing)) * STEP;
		trial.z += Math.cos(Math.toRadians(trial.facing)) * STEP;
		trial.facing += trial.easing * STEP * 0.5;
		int bx = Mth.floor(trial.x);
		int bz = Mth.floor(trial.z);
		int centre = kind(bx, bz);
		int here = levelOf(centre);
		if ((centre & UNKNOWN) != 0) {
			trial.open = true;
			return true;
		}
		if ((centre & (LEVEL | FLAT)) == 0 || (centre & HURTS) != 0 || Math.abs(here - trial.level) > 1) {
			return false;
		}
		int inField = field.get(BlockPos.asLong(bx, 0, bz));
		if (inField == 0) {
			// Outside the home field: the village, a pocket off a narrow neck, another level when it keeps to one.
			return false;
		}
		trial.dry = (centre & LEVEL) != 0 ? 0 : trial.dry + 1;
		if (trial.dry > DRY_STEPS) {
			return false;
		}
		int wall = wallDistance(bx, bz);
		if (wall <= WALL_GAP) {
			return false;
		}
		int sand = 0;
		int flat = 0;
		int cactus = 0;
		int uneven = 0;
		int wood = 0;
		boolean arms = false;
		for (int dx = -2; dx <= 2; dx++) {
			for (int dz = -2; dz <= 2; dz++) {
				int kind = kind(bx + dx, bz + dz);
				boolean beside = Math.abs(dx) <= 1 && Math.abs(dz) <= 1;
				arms |= (kind & ARM) != 0;
				if ((kind & HURTS) != 0) {
					// A cactus by the way is walked round by PathWalker, as on any trip: it only counts against the curve.
					cactus += beside ? 3 : 1;
				} else if (beside) {
					uneven += levelOf(kind) != here ? 1 : 0;
					flat += (kind & LEVEL) == 0 || (kind & STONE) != 0 ? 1 : 0;
					wood += (kind & WOOD) != 0 ? (dx == 0 && dz == 0 ? 4 : 1) : 0;
					sand += (kind & LEVEL) != 0 && isSand(bx + dx, levelOf(kind) - 1, bz + dz) ? 1 : 0;
				}
			}
		}
		if (arms && here > trial.level) {
			return false;
		}
		// Right beside a cactus (not cornerwise) there is a quarter of a block to spare: not where a curve should run.
		boolean tight = ((kind(bx + 1, bz) | kind(bx - 1, bz) | kind(bx, bz + 1) | kind(bx, bz - 1)) & HURTS) != 0;
		// On W alone a curve cannot step aside or pull up short: cornerwise to a cactus is close too (s44: stood 1.5 s a third
		// of a block from one, turning round, where a curve threaded three of them).
		boolean close = ((kind(bx + 1, bz + 1) | kind(bx - 1, bz - 1) | kind(bx - 1, bz + 1) | kind(bx + 1, bz - 1)) & HURTS) != 0;
		if (here > trial.level) {
			// A step up is a jump: one now and then, as a hand crosses to the other level and stays a while.
			// And with no cactus by the step: a jump up beside one is a jump made slowly, from a stand (s49: four times at the
			// same step, between two cacti).
			if (trial.ups > 0 || ticks - lastUp < UP_EVERY || cactus > 0) {
				return false;
			}
			trial.ups++;
		}
		int deep = Math.min(DEPTH_SEEN, inField - 1);
		double far = Math.max(0.0, Math.hypot(trial.x - anchorX, trial.z - anchorZ) - range);
		// Sand still to dig is what it is after; ground lately gone over, dirt, cactus, steps and the nearness of walls count against.
		trial.score += trial.weight * (sand / 9.0 * 1.5 - 1.5 * warmth(bx, bz) - (trial.dry > 0 ? DRY_COST + 0.8 * trial.dry : 0.0) - FLAT_COST * flat - WOOD_COST * wood - 1.2 * cactus - (tight ? 8.0 : close ? 3.0 : 0.0) - 0.2 * uneven
			- (here > trial.level ? 5.0 : here < trial.level ? 2.0 : 0.0) - 0.1 * (WALL_SEEN - wall) * (WALL_SEEN - wall) - 0.3 * far - (roamAt >= 0 ? ROAM_PULL * roamDistance(bx, bz) : 0.0)
			- 0.15 * Math.min(6.0, Math.abs(deep - wantDepth)) - (deep < EDGE_NEAR ? 0.5 * (EDGE_NEAR - deep) : 0.0));
		trial.level = here;
		trial.weight *= 0.95;
		return true;
	}

	/** A loop to walk next: its size, how far round it goes, and sometimes the other way round or a straight before it. */
	private void newLoop(boolean free) {
		double least = Math.max(4.0, Math.min(s().loopMin, s().loopMax));
		double most = Math.max(least, Math.max(s().loopMin, s().loopMax));
		loopRadius = Math.exp(Math.log(least) + random.nextDouble() * (Math.log(most) - Math.log(least)));
		if (fieldDeepest > 0) {
			// No bigger than the field holds: a loop that does not fit is a string of dead ends.
			loopRadius = Math.min(loopRadius, Math.max(least * 0.6, 0.85 * fieldDeepest));
		}
		wantDepth = 4.0 + random.nextDouble() * 6.0;
		loopTurnLeft = 240.0 + random.nextDouble() * 480.0;
		if (free && s().reverse && random.nextDouble() < 0.35) {
			loopSign = -loopSign;
			reversals++;
		}
		straightLeft = free && random.nextDouble() < 0.3 ? 8.0 + random.nextDouble() * 22.0 : 0.0;
	}

	private final HashMap<Long, Trial> nextBeam = new HashMap<>();
	private final ArrayList<Trial> beam = new ArrayList<>();
	/** Set by onward when it gave no point only because the world on from there is not loaded yet. */
	private boolean waiting;

	/**
	 * The next point of the curve: the first of the best run of points found on from 'from', by a search over how the bend
	 * changes from point to point (the loop in mind is what the bend is drawn to; the ground decides the rest). Looked for
	 * AHEAD points on, so the sand's edge, a house or a dead end is turned from a long way before it. Null when no run goes
	 * 'reach' points on; with a reach of 1, tighter bends are tried too.
	 */
	private Step onward(Step from, int reach) {
		if (straightLeft <= 0.0 && loopTurnLeft <= 0.0) {
			newLoop(true);
		}
		// Degrees a block: a loop of radius r turns 180/pi/r of them.
		double wanted = straightLeft > 0.0 ? 0.0 : loopSign * Math.toDegrees(1.0 / loopRadius);
		if (s().roam) {
			// Big long loops, as a hand mines: across the field to sand not dug for a while, a wide turn there, and across
			// again somewhere else (s46: circles of radius 7 kept to one part of the field for a minute).
			boolean reached = roamAt >= 0 && Math.hypot(from.point.x - roamX, from.point.z - roamZ) < ROAM_REACHED;
			if (roamAt >= 0) {
				double now = roamDistance(Mth.floor(from.point.x), Mth.floor(from.point.z));
				if (now < roamBest - 2.0) {
					roamBest = now;
					roamProgressAt = ticks;
				}
			}
			// Missed: no nearer for ROAM_STALL ticks, or not there in ROAM_MOST (s54: curves pressed for 35 s against the far
			// side of the middle field, toward places they never got to).
			boolean missed = roamAt >= 0 && !reached && (ticks - roamAt > ROAM_MOST || ticks - roamProgressAt > ROAM_STALL);
			if (missed) {
				// Not got to in time: somewhere the curves do not go (through a neck, over the planks). Not picked again for a while
				// (s51, s52: every place picked was in the far field, none reached, the big field west left to itself).
				roamMissed.add(new double[] {roamX, roamZ, ticks});
				if (DEBUG) {
					PathWalkerClient.LOGGER.info("[" + tag + "] roam missed t{} {} {}", ticks, String.format("%.0f", roamX), String.format("%.0f", roamZ));
				}
			}
			if (roamAt < 0 || reached || missed) {
				pickRoam(from.point.x, from.point.z);
			}
			// Toward the place on the field's own ways (round walls, through necks), by the column some blocks off that is nearest it.
			int fx = Mth.floor(from.point.x), fz = Mth.floor(from.point.z);
			double aimX = roamX, aimZ = roamZ;
			int least = Integer.MAX_VALUE;
			for (int a = 0; a < 32; a++) {
				double angle = a * Math.PI / 16.0;
				int cx = fx + (int) Math.round(-Math.sin(angle) * ROAM_AIM), cz = fz + (int) Math.round(Math.cos(angle) * ROAM_AIM);
				int d = roamDist.get(BlockPos.asLong(cx, 0, cz));
				if (d >= 0 && d < least) {
					least = d;
					aimX = cx + 0.5;
					aimZ = cz + 0.5;
				}
			}
			double toward = Math.toDegrees(Math.atan2(-(aimX - from.point.x), aimZ - from.point.z));
			double off = Mth.wrapDegrees(toward - from.heading);
			double most = Math.toDegrees(1.0 / roamTurn);
			wanted = Mth.clamp(off / 6.0, -most, most);
		}
		double limit = reach <= 1 ? TIGHT_BEND : BEND;
		double range = MAP_REACH;
		Trial start = new Trial();
		start.x = from.point.x;
		start.z = from.point.z;
		start.facing = from.heading;
		start.easing = from.bend;
		start.weight = 1.0;
		start.to = from.to;
		start.level = Mth.floor(from.point.y + 0.2);
		start.dry = from.dry;
		beam.clear();
		beam.add(start);
		waiting = false;
		int reached = 0;
		double[] tos = new double[7];
		for (int depth = 0; depth < AHEAD; depth++) {
			nextBeam.clear();
			for (Trial state : beam) {
				tos[0] = wanted;
				tos[1] = state.to;
				tos[2] = state.to - 2.5;
				tos[3] = state.to + 2.5;
				tos[4] = -limit;
				tos[5] = limit;
				tos[6] = 0.0;
				candidates:
				for (int i = 0; i < tos.length; i++) {
					double to = Math.clamp(tos[i], -limit, limit);
					for (int j = 0; j < i; j++) {
						if (Math.clamp(tos[j], -limit, limit) == to) {
							continue candidates;
						}
					}
					Trial trial = state.copy();
					double weight = trial.weight;
					boolean walked = true;
					for (int k = 0; k < STEPS_A_POINT && walked; k++) {
						walked = roll(trial, to, range);
					}
					if (!walked) {
						continue;
					}
					if (trial.open && trial.first == null) {
						// The very next point would be in world not loaded yet: nothing is laid till it is.
						waiting = true;
						continue;
					}
					// Drawn to the loop's own bend, and against changing bend from point to point; a little chance in the first, so no two runs are alike.
					trial.score -= weight * (0.3 * Math.abs(trial.easing - wanted) + 0.2 * Math.abs(to - state.to) + 0.6 * Math.max(0.0, Math.abs(trial.easing) - Math.max(Math.abs(wanted), 4.5)))
						- (depth == 0 ? random.nextDouble() * 0.3 : 0.0);
					trial.to = to;
					if (trial.first == null) {
						trial.first = new Step(new Vec3(trial.x, trial.level, trial.z), trial.facing, trial.easing, to, trial.dry, trial.ups > 0);
					}
					long key = BlockPos.asLong(Mth.floor(trial.x), (int) Math.round(trial.facing / 20.0) & 0x7FF, Mth.floor(trial.z));
					Trial had = nextBeam.get(key);
					if (had == null || had.score < trial.score) {
						nextBeam.put(key, trial);
					}
				}
			}
			if (nextBeam.isEmpty()) {
				break;
			}
			reached = depth + 1;
			beam.clear();
			beam.addAll(nextBeam.values());
			beam.sort((p, q) -> Double.compare(q.score, p.score));
			if (beam.size() > BEAM) {
				beam.subList(BEAM, beam.size()).clear();
			}
		}
		if (reached < reach || beam.get(0).first == null) {
			if (DEBUG) {
				PathWalkerClient.LOGGER.info("[" + tag + "] dead end t{} from {} {} level {} heading {} bend {} to {} dry {}: reach {} reached {} wanted {} radius {} waiting {} planned {}", ticks, String.format("%.1f", from.point.x), String.format("%.1f", from.point.z),
					start.level, String.format("%.0f", from.heading), String.format("%.1f", from.bend), String.format("%.1f", from.to), from.dry, reach, reached, String.format("%.1f", wanted), String.format("%.0f", loopRadius), waiting, planned.size());
			}
			return null;
		}
		Step best = beam.get(0).first;
		double walked = Math.hypot(best.point.x - from.point.x, best.point.z - from.point.z);
		if (straightLeft > 0.0) {
			straightLeft -= walked;
		} else {
			loopTurnLeft -= Math.abs(best.bend) * walked;
		}
		return best;
	}

	/**
	 * A point to start from, or to go to when the curve can't go on: some way on from 'from' and round to the loop's side, on the sand, clear of cactus and
	 * of the sand's edge, by a way with sand still on it. Null when there is nowhere.
	 */
	private Vec3 pick(Vec3 from, double headingNow, int feet) {
		if (loopLegsLeft-- <= 0) {
			double least = Math.max(3.0, Math.min(s().loopMin, s().loopMax));
			double most = Math.max(least, Math.max(s().loopMin, s().loopMax));
			loopRadius = Math.exp(Math.log(least) + random.nextDouble() * (Math.log(most) - Math.log(least)));
			loopLegsLeft = 2 + random.nextInt(5);
			if (points > 0 && s().reverse && random.nextDouble() < 0.3) {
				loopSign = -loopSign;
				reversals++;
			}
		}
		Vec3 best = null;
		double bestScore = -1.0E9;
		double range = MAP_REACH;
		for (int i = 0; i < 90; i++) {
			// The loop's own turn and reach first; then, if nothing there will do, anywhere round about.
			boolean loop = i < 40 && target == null;
			double turn = loop ? loopSign * (random.nextDouble() < 0.12 ? random.nextDouble() * 20.0 : 30.0 + random.nextDouble() * 75.0) + random.nextGaussian() * 8.0
				: random.nextDouble() * 360.0 - 180.0;
			double reach = loop ? Math.clamp(2.0 * loopRadius * Math.sin(Math.toRadians(Math.abs(turn)) / 2.0) * (0.75 + random.nextDouble() * 0.5), 8.0, 36.0)
				: 5.0 + random.nextDouble() * 12.0;
			if (i == 40 && best != null) {
				break;
			}
			double angle = Math.toRadians(headingNow + turn);
			double dirX = -Math.sin(angle);
			double dirZ = Math.cos(angle);
			int x = Mth.floor(from.x + dirX * reach);
			int z = Mth.floor(from.z + dirZ * reach);
			int y = surface(x, z, feet);
			// Only the level it started on: a step up or down is a jump, and a hand digging sand does not jump about.
			if (y == NONE || Math.abs(y + 1 - anchorY) > LEVELS || field.get(BlockPos.asLong(x, 0, z)) == 0) {
				continue;
			}
			// Room about it: sand all round, and no cactus within two blocks.
			int open = 0;
			boolean hazard = false;
			for (int dx = -2; dx <= 2 && !hazard; dx++) {
				for (int dz = -2; dz <= 2; dz++) {
					int near = surface(x + dx, z + dz, y + 1);
					open += near != NONE ? 1 : 0;
					hazard |= hurtsAt(x + dx, y + 1, z + dz) || hurtsAt(x + dx, y + 2, z + dz);
				}
			}
			if (hazard || open < 20) {
				continue;
			}
			// The way there: how much of it is sand still to dig, and how much is not sand at all.
			int sand = 0;
			int off = 0;
			int seen = 0;
			int at = feet;
			for (double s = 2.0; s <= reach; s += 1.0) {
				for (int side = -1; side <= 1; side++) {
					int cx = Mth.floor(from.x + dirX * s - dirZ * side);
					int cz = Mth.floor(from.z + dirZ * s + dirX * side);
					int cy = surface(cx, cz, at);
					seen++;
					if (cy == NONE) {
						off++;
					} else {
						sand += isSand(cx, cy, cz) ? 1 : 0;
						at = side == 0 ? cy + 1 : at;
					}
				}
			}
			double score = 12.0 * sand / Math.max(1, seen) - 8.0 * off / Math.max(1, seen) + 0.15 * open + random.nextDouble() * 1.5 - (loop ? 0.0 : 0.2 * Math.abs(turn));
			score -= 0.8 * Math.max(0.0, Math.hypot(x + 0.5 - anchorX, z + 0.5 - anchorZ) - range);
			for (Vec3 been : visited) {
				score -= Math.hypot(been.x - (x + 0.5), been.z - (z + 0.5)) < 7.0 ? 2.5 : 0.0;
			}
			if (score > bestScore) {
				bestScore = score;
				best = new Vec3(x + 0.5, y + 1.0, z + 0.5);
			}
		}
		return best;
	}

	private static final int NONE = Integer.MIN_VALUE;

	/** The height of the sand a player could stand on in this column, looked for within three blocks of 'feet'; NONE when there is none. */
	private int surface(int x, int z, int feet) {
		for (int y = feet + 2; y >= feet - 4; y--) {
			BlockState ground = level.getBlockState(probe.set(x, y, z));
			if (ground.isAir()) {
				continue;
			}
			Block block = ground.getBlock();
			if (blocks.raised() ? !blocks.floor().test(ground) : !blocks.breaks().test(ground) && !blocks.placeholder().test(ground)) {
				// Something stands in the column: a plant with nothing to it is passed through, anything else ends it.
				if (ground.getCollisionShape(level, probe).isEmpty() && ground.getFluidState().isEmpty() && !hurts(block)) {
					continue;
				}
				return NONE;
			}
			BlockState above = level.getBlockState(probe.set(x, y + 1, z));
			BlockState head = level.getBlockState(probe.set(x, y + 2, z));
			boolean open = above.getCollisionShape(level, probe.set(x, y + 1, z)).isEmpty() && above.getFluidState().isEmpty() && !hurts(above.getBlock())
				&& head.getCollisionShape(level, probe.set(x, y + 2, z)).isEmpty() && head.getFluidState().isEmpty() && !hurts(head.getBlock());
			return open ? y : NONE;
		}
		return NONE;
	}

	private boolean isSand(int x, int y, int z) {
		return blocks.breaks().test(level.getBlockState(probe.set(x, blocks.raised() ? y + 1 : y, z)));
	}

	private boolean hurtsAt(int x, int y, int z) {
		return hurts(level.getBlockState(probe.set(x, y, z)).getBlock());
	}

	private static boolean hurts(Block block) {
		return block == Blocks.CACTUS || block == Blocks.MAGMA_BLOCK || block == Blocks.FIRE || block == Blocks.LAVA || block == Blocks.SWEET_BERRY_BUSH
			|| block == Blocks.WITHER_ROSE || block == Blocks.CAMPFIRE;
	}

	private int shovelSlot(LocalPlayer player) {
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

	private void say(String text) {
		if (minecraft.player != null) {
			minecraft.player.sendOverlayMessage(Component.literal(text));
		}
	}
}
