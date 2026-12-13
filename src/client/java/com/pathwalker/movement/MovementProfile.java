package com.pathwalker.movement;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;

/**
 * What this player can physically do right now, read from live attributes and effects rather than assumed from potion
 * levels. Everything derived here (jump reach, travel time) is computed by stepping the game's own movement formulas.
 */
public final class MovementProfile {
	private static final float SPRINT_MULTIPLIER = 1.3F;
	private static final Identifier SPRINTING_MODIFIER = Identifier.withDefaultNamespace("sprinting");
	private static final float AIR_ACCEL_SPRINT = 0.025999999F;
	private static final float FORWARD_INPUT = 0.98F;
	private static final float DEFAULT_BLOCK_FRICTION = 0.6F;
	private static final int MAX_SIM_TICKS = 400;

	public final float walkSpeed;
	public final float jumpStrength;
	public final float jumpBoost;
	public final double gravity;
	public final double stepHeight;
	public final double safeFallDistance;
	public final float frictionModifier;
	public final float airDragModifier;
	public final float waterEfficiency;
	public final float movementEfficiency;
	public final double width;
	public final double height;
	/** The hitbox right now, which swimming and crawling shrink. The simulator uses this; route planning uses the standing height. */
	public final double currentHeight;
	public final boolean canSprint;
	public final boolean slowFalling;
	public final boolean dolphinsGrace;
	public final int levitationLevel;
	public final List<String> activeEffects;
	/** Test hook: deliberately mis-scales ground acceleration so calibration can be exercised against the real game. */
	public final float modelBias;

	/** Shared by the game thread, the guidance thread and the lab's workers: a plain HashMap there could lose or corrupt entries. */
	private final Map<Long, Double> reachCache = new java.util.concurrent.ConcurrentHashMap<>();
	/**
	 * The jump's arc for each take-off speed, tick by tick: where it is along and up at each tick, and its vertical and
	 * horizontal speed. Simulated once a speed (the field asks with a handful: the run-ups of 0 to 4 blocks) and read after,
	 * with the same doubles the loop it replaces would make. arcHeightBetween was 11% of the explorer's time, re-simulated
	 * on every call.
	 */
	private final Map<Long, Arc> arcs = new java.util.concurrent.ConcurrentHashMap<>();
	/** moveAfterRunUp by run-up length, NaN until asked. */
	private final double[] runUpMoves = filledNaN(33);

	private record Arc(double[] travelled, double[] y, double[] velocity, double[] horizontal) {
	}

	private static double[] filledNaN(int n) {
		double[] a = new double[n];
		java.util.Arrays.fill(a, Double.NaN);
		return a;
	}

	private Arc arc(double startMove) {
		return arcs.computeIfAbsent(Double.doubleToLongBits(startMove), k -> {
			double[] travelledAt = new double[MAX_SIM_TICKS + 1], yAt = new double[MAX_SIM_TICKS + 1];
			double[] velocityAt = new double[MAX_SIM_TICKS + 1], horizontalAt = new double[MAX_SIM_TICKS + 1];
			double y = 0.0;
			double velocity = jumpPower();
			double horizontal = startMove + (canSprint ? 0.2 : 0.0);
			double travelled = 0.0;
			for (int tick = 0; tick < MAX_SIM_TICKS; tick++) {
				travelledAt[tick] = travelled;
				yAt[tick] = y;
				velocityAt[tick] = velocity;
				horizontalAt[tick] = horizontal;
				travelled = travelled + horizontal;
				y = y + velocity;
				velocity = (velocity - gravity) * verticalDrag();
				horizontal = horizontal * (tick == 0 ? groundDrag() : airDrag()) + AIR_ACCEL_SPRINT * FORWARD_INPUT;
			}
			travelledAt[MAX_SIM_TICKS] = travelled;
			yAt[MAX_SIM_TICKS] = y;
			velocityAt[MAX_SIM_TICKS] = velocity;
			horizontalAt[MAX_SIM_TICKS] = horizontal;
			return new Arc(travelledAt, yAt, velocityAt, horizontalAt);
		});
	}
	private double steadyMove = -1.0;
	private double hopSpeed = -1.0;
	private double apex = -1.0;

	private MovementProfile(
		float walkSpeed, float jumpStrength, float jumpBoost, double gravity, double stepHeight, double safeFallDistance,
		float frictionModifier, float airDragModifier, float waterEfficiency, float movementEfficiency, double width, double height, double currentHeight,
		boolean canSprint, boolean slowFalling, boolean dolphinsGrace, int levitationLevel, List<String> activeEffects, float modelBias
	) {
		this.walkSpeed = walkSpeed;
		this.jumpStrength = jumpStrength;
		this.jumpBoost = jumpBoost;
		this.gravity = gravity;
		this.stepHeight = stepHeight;
		this.safeFallDistance = safeFallDistance;
		this.frictionModifier = frictionModifier;
		this.airDragModifier = airDragModifier;
		this.waterEfficiency = waterEfficiency;
		this.movementEfficiency = movementEfficiency;
		this.width = width;
		this.height = height;
		this.currentHeight = currentHeight;
		this.canSprint = canSprint;
		this.slowFalling = slowFalling;
		this.dolphinsGrace = dolphinsGrace;
		this.levitationLevel = levitationLevel;
		this.activeEffects = activeEffects;
		this.modelBias = modelBias;
	}

	public static MovementProfile of(LocalPlayer player, float modelBias) {
		AttributeInstance speedAttribute = player.getAttribute(Attributes.MOVEMENT_SPEED);
		// Sprinting is a +30% multiplicative modifier, so take it back out to get the walking value. Check for the modifier
		// itself: after a teleport the server can re-send it while the client isn't sprinting, so the flag can't be trusted.
		boolean hasSprintBonus = speedAttribute != null && speedAttribute.getModifier(SPRINTING_MODIFIER) != null;
		double speed = speedAttribute == null ? 0.1 : speedAttribute.getValue();
		float walk = (float) (hasSprintBonus ? speed / SPRINT_MULTIPLIER : speed);
		boolean slowFalling = player.hasEffect(MobEffects.SLOW_FALLING);
		double fallMultiplier = player.getAttributeValue(Attributes.FALL_DAMAGE_MULTIPLIER);
		double safeFall = slowFalling || fallMultiplier <= 0.0 ? Double.POSITIVE_INFINITY : player.getAttributeValue(Attributes.SAFE_FALL_DISTANCE);
		MobEffectInstance levitation = player.getEffect(MobEffects.LEVITATION);
		List<String> effects = new ArrayList<>();
		for (MobEffectInstance effect : player.getActiveEffects()) {
			effects.add(effect.getEffect().getRegisteredName().replace("minecraft:", "") + " " + (effect.getAmplifier() + 1));
		}
		// Plan for the player's standing size. Swimming shrinks the hitbox to 0.6, and routes planned for that wouldn't fit afterwards.
		EntityDimensions standing = player.getDimensions(Pose.STANDING);
		return new MovementProfile(
			walk,
			(float) player.getAttributeValue(Attributes.JUMP_STRENGTH),
			player.getJumpBoostPower(),
			player.getAttributeValue(Attributes.GRAVITY),
			player.maxUpStep(),
			safeFall,
			(float) player.getAttributeValue(Attributes.FRICTION_MODIFIER),
			(float) player.getAttributeValue(Attributes.AIR_DRAG_MODIFIER),
			(float) player.getAttributeValue(Attributes.WATER_MOVEMENT_EFFICIENCY),
			(float) player.getAttributeValue(Attributes.MOVEMENT_EFFICIENCY),
			standing.width(),
			standing.height(),
			player.getBbHeight(),
			player.getFoodData().hasEnoughFood() || player.getAbilities().mayfly,
			slowFalling,
			player.hasEffect(MobEffects.DOLPHINS_GRACE),
			levitation == null ? 0 : levitation.getAmplifier() + 1,
			effects,
			modelBias
		);
	}

	/** Plain vanilla numbers, used by the v1 comparison controller, which assumed them. */
	public static MovementProfile vanilla() {
		return new MovementProfile(0.1F, 0.42F, 0.0F, 0.08, 0.6, 3.0, 1.0F, 1.0F, 0.0F, 0.0F, 0.6, 1.8, 1.8, true, false, false, 0, List.of(), 1.0F);
	}

	/**
	 * A profile from attribute values, with no player (the headless lab): walkSpeed is the movement speed attribute without
	 * sprinting, jumpBoost the effect's jump power (0.1 a level), safeFall the safe fall distance attribute.
	 */
	public static MovementProfile of(float walkSpeed, float jumpBoost, double safeFall) {
		return new MovementProfile(walkSpeed, 0.42F, jumpBoost, 0.08, 0.6, safeFall, 1.0F, 1.0F, 0.0F, 0.0F, 0.6, 1.8, 1.8, true, false, false, 0, List.of(), 1.0F);
	}

	/**
	 * The God Potion's movement as the island runs give it (PATHWALKER_PROFILES=enhanced): Speed VIII (+160% walking speed)
	 * and Jump Boost IV (+0.4 jump power, +4 safe fall).
	 */
	public static MovementProfile enhanced() {
		return of(0.26F, 0.4F, 7.0);
	}

	public static float modifiedFriction(float friction, float modifier) {
		return Mth.clamp(1.0F - (1.0F - friction) * modifier, 0.0F, 1.0F);
	}

	public float sprintSpeed() {
		return walkSpeed * SPRINT_MULTIPLIER;
	}

	public float jumpPower() {
		return jumpStrength + jumpBoost;
	}

	/** The raw per-tick factors, for an independent simulation (the lab's flight check): drag in the air, on ordinary ground, vertically; the air's push forward. */
	public float airDragFactor() {
		return airDrag();
	}

	public float groundDragFactor() {
		return groundDrag();
	}

	public float verticalDragFactor() {
		return verticalDrag();
	}

	public double airAccelPerTick() {
		return (canSprint ? AIR_ACCEL_SPRINT : 0.02F) * FORWARD_INPUT;
	}

	private float airDrag() {
		return modifiedFriction(0.91F, airDragModifier);
	}

	private float verticalDrag() {
		return modifiedFriction(0.98F, airDragModifier);
	}

	private float groundDrag() {
		return modifiedFriction(DEFAULT_BLOCK_FRICTION, frictionModifier) * airDrag();
	}

	private float topGroundSpeed() {
		return canSprint ? sprintSpeed() : walkSpeed;
	}

	/** Blocks moved per tick at top running speed on ordinary ground. */
	public double steadyMovePerTick() {
		if (steadyMove < 0.0) {
			steadyMove = topGroundSpeed() * FORWARD_INPUT / Math.max(0.01, 1.0 - groundDrag());
		}
		return steadyMove;
	}

	public double groundAccelPerTick() {
		return topGroundSpeed() * FORWARD_INPUT;
	}

	/** Speed a run-up of this many blocks builds from a standstill. */
	public double moveAfterRunUp(int blocks) {
		if (blocks <= 0) {
			return groundAccelPerTick();
		}
		if (blocks < runUpMoves.length) {
			double cached = runUpMoves[blocks];
			if (!Double.isNaN(cached)) {
				return cached;
			}
			double move = simulateRunUp(blocks);
			runUpMoves[blocks] = move;
			return move;
		}
		return simulateRunUp(blocks);
	}

	private double simulateRunUp(int blocks) {
		double travelled = 0.0;
		double velocity = 0.0;
		for (int tick = 0; tick < MAX_SIM_TICKS; tick++) {
			double moved = velocity + groundAccelPerTick();
			travelled += moved;
			if (travelled >= blocks) {
				return moved;
			}
			velocity = moved * groundDrag();
			if (Math.abs(moved - steadyMovePerTick()) < 1.0E-4) {
				return moved;
			}
		}
		return steadyMovePerTick();
	}

	/**
	 * Horizontal speed a jump lands with (blocks a tick, after the last air tick), from a take-off at startMove, landing at
	 * rise; NaN if it doesn't get there. The air keeps less of a fast take-off than the ground built: what a chained jump
	 * carries into its next take-off.
	 */
	public double landingMove(double rise, double startMove) {
		Arc arc = arc(startMove);
		double top = 0.0;
		for (int tick = 0; tick < MAX_SIM_TICKS; tick++) {
			double y = arc.y[tick + 1];
			top = Math.max(top, y);
			if (arc.velocity[tick + 1] < 0.0 && y <= rise) {
				return top >= rise ? arc.horizontal[tick + 1] : Double.NaN;
			}
		}
		return Double.NaN;
	}

	/**
	 * The take-off speed (as moveAfterRunUp gives it) after landing at landingMove and running on this many blocks: 0 is a
	 * jump again on landing, as continuous sprint jumping does (hopSpeedPerTick). Never below what a run-up of the same blocks
	 * from a standstill builds.
	 */
	public double moveAfterLanding(double landingMove, int blocks) {
		double velocity = landingMove;
		double travelled = 0.0;
		double moved = velocity + groundAccelPerTick();
		for (int tick = 0; tick < MAX_SIM_TICKS && blocks > 0; tick++) {
			moved = velocity + groundAccelPerTick();
			travelled += moved;
			if (travelled >= blocks) {
				break;
			}
			velocity = moved * groundDrag();
		}
		return Math.max(moved, moveAfterRunUp(blocks));
	}

	/** Highest the feet rise in a jump from flat ground. */
	public double jumpApex() {
		if (apex < 0.0) {
			double y = 0.0;
			double velocity = jumpPower();
			double best = 0.0;
			for (int tick = 0; tick < MAX_SIM_TICKS && velocity > 0.0; tick++) {
				y += velocity;
				best = Math.max(best, y);
				velocity = (velocity - gravity) * verticalDrag();
			}
			apex = best;
		}
		return apex;
	}

	/** Ticks until a jump's feet first reach this height, or -1 if it never does. */
	public int ticksToRise(double rise) {
		double y = 0.0;
		double velocity = jumpPower();
		for (int tick = 1; tick < MAX_SIM_TICKS && velocity > 0.0; tick++) {
			y += velocity;
			velocity = (velocity - gravity) * verticalDrag();
			if (y >= rise) {
				return tick;
			}
		}
		return -1;
	}

	/**
	 * Ticks a jump under a ceiling stays airborne before landing at rise: the feet go no higher than cap (the game stops the
	 * rise when the head meets the ceiling: the upward speed is lost), then fall to rise. -1 if the feet never get to rise.
	 */
	public int cappedAirTicks(double rise, double cap) {
		double y = 0.0;
		double velocity = jumpPower();
		boolean over = false;
		for (int tick = 1; tick < MAX_SIM_TICKS; tick++) {
			y += velocity;
			if (y >= cap) {
				y = cap;
				velocity = 0.0;
			}
			over |= y >= rise;
			velocity = (velocity - gravity) * verticalDrag();
			if (velocity < 0.0 && y <= rise) {
				return over ? tick : -1;
			}
		}
		return -1;
	}

	/** Ticks a jump stays airborne before landing at the given height relative to take-off. */
	public int airTicks(double rise) {
		double y = 0.0;
		double velocity = jumpPower();
		for (int tick = 1; tick < MAX_SIM_TICKS; tick++) {
			y += velocity;
			velocity = (velocity - gravity) * verticalDrag();
			if (velocity < 0.0 && y <= rise) {
				return tick;
			}
		}
		return MAX_SIM_TICKS;
	}

	/**
	 * Horizontal distance a jump carries before landing at the given height, starting from this running speed. The
	 * take-off tick still uses ground friction, which is why high ground speed adds much less jump distance than it seems.
	 */
	public double jumpReach(double rise, double startMove) {
		long key = (Math.round(rise * 8.0) << 32) | Math.round(startMove * 200.0);
		Double cached = reachCache.get(key);
		if (cached != null) {
			return cached;
		}
		double result = Double.NaN;
		double y = 0.0;
		double velocity = jumpPower();
		double top = 0.0;
		double horizontal = startMove + (canSprint ? 0.2 : 0.0);
		double travelled = 0.0;
		for (int tick = 0; tick < MAX_SIM_TICKS; tick++) {
			travelled += horizontal;
			y += velocity;
			top = Math.max(top, y);
			velocity = (velocity - gravity) * verticalDrag();
			horizontal = horizontal * (tick == 0 ? groundDrag() : airDrag()) + AIR_ACCEL_SPRINT * FORWARD_INPUT;
			if (velocity < 0.0 && y <= rise) {
				result = top >= rise ? travelled : Double.NaN;
				break;
			}
		}
		reachCache.put(key, result);
		return result;
	}

	/**
	 * The height range of a jump's arc while the player is between two horizontal distances from take-off. Returned as
	 * {low, high}, or null if the jump lands first. This is what lets a route go over an obstacle rather than via its top.
	 */
	public double[] arcHeightBetween(double fromDistance, double toDistance, double startMove) {
		return arcHeightBetween(fromDistance, toDistance, startMove, 0.0);
	}

	/**
	 * The same, for a jump that lands at this height relative to take-off: the arc is followed down to there, not just to
	 * the take-off height. With 0 a jump down could never be checked past the distance a level jump lands at (NG1: every
	 * jump down longer than a level jump read as blocked).
	 */
	/** The jump's feet height (from the take-off floor) where it has come distance along, between whole ticks by straight line. */
	public double arcHeightAt(double distance, double startMove) {
		Arc arc = arc(startMove);
		double[] t = arc.travelled, y = arc.y;
		if (distance <= 0.0) {
			return 0.0;
		}
		for (int tick = 0; tick < MAX_SIM_TICKS; tick++) {
			if (t[tick + 1] >= distance) {
				double span = t[tick + 1] - t[tick];
				double f = span <= 0.0 ? 1.0 : (distance - t[tick]) / span;
				return y[tick] + f * (y[tick + 1] - y[tick]);
			}
		}
		return y[MAX_SIM_TICKS];
	}

	/** The highest the jump's feet get from where it has come distance along on (its apex, or where it is if past that). */
	public double arcPeakFrom(double distance, double startMove) {
		Arc arc = arc(startMove);
		double[] t = arc.travelled, y = arc.y;
		double peak = Double.NEGATIVE_INFINITY;
		boolean from = distance <= 0.0;
		if (from) {
			peak = 0.0;
		}
		for (int tick = 0; tick < MAX_SIM_TICKS; tick++) {
			if (!from && t[tick + 1] >= distance) {
				from = true;
				peak = arcHeightAt(distance, startMove);
			}
			if (from) {
				if (arc.velocity[tick] < 0.0 && y[tick + 1] < peak) {
					break;
				}
				peak = Math.max(peak, y[tick + 1]);
			}
		}
		return peak;
	}

	public double[] arcHeightBetween(double fromDistance, double toDistance, double startMove, double landing) {
		Arc arc = arc(startMove);
		double[] travelledAt = arc.travelled, yAt = arc.y, velocityAt = arc.velocity;
		double low = Double.POSITIVE_INFINITY;
		double high = Double.NEGATIVE_INFINITY;
		for (int tick = 0; tick < MAX_SIM_TICKS; tick++) {
			double travelled = travelledAt[tick], y = yAt[tick];
			double nextTravelled = travelledAt[tick + 1];
			double nextY = yAt[tick + 1];
			if (nextY <= landing && velocityAt[tick] < 0.0 && nextTravelled < toDistance) {
				return null;
			}
			if (nextTravelled >= fromDistance && travelled <= toDistance) {
				low = Math.min(low, Math.min(y, nextY));
				high = Math.max(high, Math.max(y, nextY));
			}
			if (travelled > toDistance) {
				break;
			}
		}
		return low == Double.POSITIVE_INFINITY ? null : new double[] {low, high};
	}

	/** Average speed of continuous sprint jumping on flat ground, in blocks per tick. */
	public double hopSpeedPerTick() {
		if (hopSpeed < 0.0) {
			int air = airTicks(0.0);
			double horizontal = steadyMovePerTick() * groundDrag();
			double travelled = 0.0;
			int ticks = 0;
			for (int hop = 0; hop < 4; hop++) {
				double takeOff = horizontal + groundAccelPerTick() + (canSprint ? 0.2 : 0.0);
				double speed = takeOff;
				for (int tick = 0; tick < air; tick++) {
					travelled += speed;
					ticks++;
					speed = speed * (tick == 0 ? groundDrag() : airDrag()) + AIR_ACCEL_SPRINT * FORWARD_INPUT;
				}
				horizontal = speed;
			}
			hopSpeed = ticks == 0 ? 0.0 : travelled / ticks;
		}
		return hopSpeed;
	}

	public double bestMovePerTick() {
		return Math.max(steadyMovePerTick(), hopSpeedPerTick());
	}

	public int fallTicks(double blocks) {
		double y = 0.0;
		double velocity = 0.0;
		for (int tick = 1; tick < MAX_SIM_TICKS; tick++) {
			velocity = (velocity - gravity) * verticalDrag();
			y += velocity;
			if (-y >= blocks) {
				return tick;
			}
		}
		return MAX_SIM_TICKS;
	}

	/** True when a change is big enough that the current route may no longer be the right one. */
	public boolean differsSignificantly(MovementProfile other) {
		return differs(walkSpeed, other.walkSpeed, 0.05)
			|| differs(jumpPower(), other.jumpPower(), 0.03)
			|| differs(gravity, other.gravity, 0.03)
			|| differs(stepHeight, other.stepHeight, 0.03)
			|| differs(width, other.width, 0.03)
			|| differs(height, other.height, 0.03)
			|| canSprint != other.canSprint
			|| safeFallDistance != other.safeFallDistance;
	}

	private static boolean differs(double a, double b, double fraction) {
		return Math.abs(a - b) > Math.max(Math.abs(a), Math.abs(b)) * fraction;
	}
}
