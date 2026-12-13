package com.pathwalker.movement;

import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.doubles.DoubleList;
import it.unimi.dsi.fastutil.floats.FloatArraySet;
import it.unimi.dsi.fastutil.floats.FloatArrays;
import java.util.List;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Predicts one player tick without touching the player. It mirrors LocalPlayer.aiStep, LivingEntity.travelInAir,
 * travelInWater, handleOnClimbable, EntityFluidInteraction and Entity.move, including their float rounding and Mth sine
 * tables, so predictions stay close to the real game. All movement values come from a live MovementProfile.
 */
public final class PhysicsSimulator {
	private static final float DEG_TO_RAD = (float) (Math.PI / 180.0);
	private static final double WATER_FLOW_SCALE = 0.014;
	private static final double FLUID_JUMP_THRESHOLD = 0.4;
	private static final double EYE_HEIGHT_RATIO = 0.9;
	private static final int GAP_RUN_CHECK_TICKS = 8;
	private static final int OBSTACLE_CHECK_TICKS = 8;
	private static final int JUMP_CLEAR_CHECK_TICKS = 14;
	private static final int JUMP_CLEAR_EXTRA_TICKS = 4;
	private static final double OBSTACLE_PAST_MARGIN = 0.5;
	/** Development switch (PATHWALKER_DOUBLE_TAP_SPRINT=0 turns it off): the game's double-tap sprint, see step. */
	private static final boolean DOUBLE_TAP_SPRINT = !"0".equals(System.getenv("PATHWALKER_DOUBLE_TAP_SPRINT"));
	private static final double JUMP_PROGRESS_RISE = 0.5;
	private static final double JUMP_PROGRESS_BLOCKS = 0.6;

	public static final class State {
		public double x, y, z, vx, vy, vz;
		public boolean onGround, sprinting, horizontalCollision, minorCollision, inWater, climbing, swimming;
		/**
		 * The bump read the old way, on the movement wanted before the wall: true for nearly every bump, since the movement
		 * wanted points along the keys. The game's own reading (minorCollision) decides the sprint; the checks for being
		 * blocked, pressing a wall or getting past an obstacle were tuned on this one, and keep it until they are measured on
		 * the game's.
		 */
		public boolean minorWanted;
		/** The head met a ceiling on the way up this step, which stops the rise dead. */
		public boolean ceilingHit;
		/** Vertical part of the direction the player looks, which is what steers depth while sprint swimming. */
		public double lookY;
		public int noJumpDelay;
		/** LocalPlayer.sprintTriggerTime: ticks left in which pressing forward again starts a sprint (a double tap). */
		public int sprintTriggerTime;
		/** Forward was pressed last tick (LocalPlayer reads it before the new keys, to see forward being pressed afresh). */
		public boolean forwardImpulse;
		/** Acceleration applied this step, kept so calibration can compare it with what really happened. */
		public double accelX, accelZ;
		public boolean accelOnGround;
		public boolean accelClean;

		public void copyFrom(State other) {
			x = other.x;
			y = other.y;
			z = other.z;
			vx = other.vx;
			vy = other.vy;
			vz = other.vz;
			onGround = other.onGround;
			sprinting = other.sprinting;
			horizontalCollision = other.horizontalCollision;
			minorCollision = other.minorCollision;
			minorWanted = other.minorWanted;
			ceilingHit = other.ceilingHit;
			inWater = other.inWater;
			climbing = other.climbing;
			swimming = other.swimming;
			lookY = other.lookY;
			noJumpDelay = other.noJumpDelay;
			sprintTriggerTime = other.sprintTriggerTime;
			forwardImpulse = other.forwardImpulse;
			accelX = other.accelX;
			accelZ = other.accelZ;
			accelOnGround = other.accelOnGround;
			accelClean = other.accelClean;
		}
	}

	private final Level level;
	private final Entity source;
	private final MovementProfile profile;
	private final PhysicsCalibrator calibrator;
	private final double halfWidth;
	/** Options.sprintWindow: how long after letting go of forward a second press still starts a sprint. */
	private final int sprintWindow;
	private final State probe = new State();
	private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

	private double fluidHeight;
	private boolean eyeInWater;
	private double currentX, currentY, currentZ;
	private int currentCount;
	private double currentHeight;

	/**
	 * Whether the sprint follows the game's reading of a bump (see move). Trajectory plans need it: with the old reading most
	 * plans were left at walls. The movement planner keeps the old one for now. On the game's reading it chose differently at
	 * Galatea's northwest-shore gap jump, where the arc meets an overhanging block: from a near tie in the air it cleared
	 * the block, came down in the water, found no way up the bank and circled (simA-tours: both seeds, +3.2 and +3.9 s;
	 * the old reading bounced off the block onto the bank in 18.10 s every run). Its tuning leans on the old reading there.
	 */
	private boolean gameBumpRule;

	public PhysicsSimulator gameBumpRule() {
		gameBumpRule = true;
		return this;
	}

	public PhysicsSimulator(LocalPlayer player, MovementProfile profile, PhysicsCalibrator calibrator) {
		this.level = player.level();
		this.source = player;
		this.profile = profile;
		this.calibrator = calibrator;
		this.halfWidth = profile.width / 2.0;
		this.sprintWindow = net.minecraft.client.Minecraft.getInstance().options.sprintWindow().get();
	}

	public State capture(LocalPlayer player, int noJumpDelay) {
		State state = new State();
		Vec3 velocity = player.getDeltaMovement();
		state.x = player.getX();
		state.y = player.getY();
		state.z = player.getZ();
		state.vx = velocity.x;
		state.vy = velocity.y;
		state.vz = velocity.z;
		state.onGround = player.onGround();
		state.sprinting = player.isSprinting();
		state.horizontalCollision = player.horizontalCollision;
		state.minorCollision = player.minorHorizontalCollision;
		state.minorWanted = player.minorHorizontalCollision;
		state.ceilingHit = player.verticalCollision && !player.onGround();
		state.inWater = player.isInWater();
		state.climbing = player.onClimbable();
		state.swimming = player.isSwimming();
		state.lookY = player.getLookAngle().y;
		state.noJumpDelay = noJumpDelay;
		state.sprintTriggerTime = ((com.pathwalker.movement.mixin.SprintTimerAccessor) player).pathwalker$sprintTriggerTime();
		state.forwardImpulse = player.input.hasForwardImpulse();
		return state;
	}

	public static Vec2 rawInput(Controls controls) {
		float forward = impulse(controls.forward(), controls.back());
		float left = impulse(controls.left(), controls.right());
		return new Vec2(left, forward).normalized();
	}

	private static float impulse(boolean positive, boolean negative) {
		return positive == negative ? 0.0F : positive ? 1.0F : -1.0F;
	}

	/** Same as LocalPlayer.modifyInput for a player who isn't sneaking or using an item. */
	private static Vec2 scaledInput(Vec2 raw) {
		if (raw.lengthSquared() == 0.0F) {
			return raw;
		}
		Vec2 scaled = raw.scale(0.98F);
		float length = scaled.length();
		if (length <= 0.0F) {
			return scaled;
		}
		Vec2 direction = scaled.scale(1.0F / length);
		float dx = Math.abs(direction.x);
		float dy = Math.abs(direction.y);
		float tan = dy > dx ? dx / dy : dy / dx;
		float toSquare = Mth.sqrt(1.0F + Mth.square(tan));
		return direction.scale(Math.min(length * toSquare, 1.0F));
	}

	/** Advances the state by one tick of the given controls. */
	public void step(State s, Controls controls) {
		Vec2 raw = rawInput(controls);
		boolean hasForward = raw.y > 1.0E-5F;
		s.accelClean = false;

		// Entity.baseTick: fluid state and currents are applied before the player's input is.
		scanFluid(s);
		s.inWater = fluidHeight > 0.0;
		applyCurrent(s);

		if (s.noJumpDelay > 0) {
			s.noJumpDelay--;
		}
		// LocalPlayer: sprint can only start in water with the eyes under, but a sprint swim carries on when they break the surface.
		boolean sprintPossible = profile.canSprint && (!s.inWater || eyeInWater);
		boolean canStartSprinting = !s.sprinting && hasForward && sprintPossible;
		if (DOUBLE_TAP_SPRINT) {
			// LocalPlayer.aiStep's double tap: forward pressed afresh within the sprint window of the last press starts a sprint,
			// sprint key or not; pressing back clears the window. A plan that lets go of forward for a tick and presses it again
			// sprints, which the simulator used to miss (Goldmine, a walk-up that re-pressed W was 0.28 out the next tick).
			if (s.sprintTriggerTime > 0) {
				s.sprintTriggerTime--;
			}
			if (controls.back()) {
				s.sprintTriggerTime = 0;
			}
			if (canStartSprinting && !s.forwardImpulse) {
				if (s.sprintTriggerTime > 0) {
					s.sprinting = true;
				} else {
					s.sprintTriggerTime = sprintWindow;
				}
			}
		}
		s.forwardImpulse = hasForward;
		if (canStartSprinting && controls.sprint()) {
			s.sprinting = true;
		}
		if (s.sprinting) {
			boolean stop = s.swimming
				? !profile.canSprint || !s.inWater || !hasForward && !s.onGround
				: !sprintPossible || !hasForward || s.horizontalCollision && !s.minorCollision;
			if (stop) {
				s.sprinting = false;
			}
		}
		s.swimming = s.sprinting && s.inWater && (s.swimming || eyeInWater);

		if (s.vx * s.vx + s.vz * s.vz < 9.0E-6) {
			s.vx = 0.0;
			s.vz = 0.0;
		}
		if (Math.abs(s.vy) < 0.003) {
			s.vy = 0.0;
		}

		applyJump(s, controls);
		s.climbing = isClimbable(s);

		if (s.inWater) {
			stepInWater(s, controls, raw);
		} else {
			stepInAir(s, controls, raw);
		}
	}

	private void applyJump(State s, Controls controls) {
		if (!controls.jump()) {
			s.noJumpDelay = 0;
			return;
		}
		boolean swimming = s.inWater && fluidHeight > 0.0;
		if (!swimming || s.onGround && fluidHeight <= FLUID_JUMP_THRESHOLD) {
			if ((s.onGround || swimming && fluidHeight <= FLUID_JUMP_THRESHOLD) && s.noJumpDelay == 0) {
				jump(s, controls.yaw());
				s.noJumpDelay = 10;
			}
		} else {
			s.vy += 0.04F;
		}
	}

	private void stepInAir(State s, Controls controls, Vec2 raw) {
		float blockFriction = s.onGround ? MovementProfile.modifiedFriction(frictionBelow(s), profile.frictionModifier) : 1.0F;
		float groundSpeed = s.sprinting ? profile.sprintSpeed() : profile.walkSpeed;
		float speed;
		if (s.onGround) {
			speed = blockFriction > 0.6 ? groundSpeed * (0.21600002F / (blockFriction * blockFriction * blockFriction)) : groundSpeed;
			speed = (float) (speed * profile.modelBias * calibrator.groundScale());
		} else {
			speed = (float) ((s.sprinting ? 0.025999999F : 0.02F) * calibrator.airScale());
		}
		Vec2 input = scaledInput(raw);
		s.accelOnGround = s.onGround;
		s.accelClean = !s.climbing;
		accelerate(s, input, speed, controls.yaw());
		if (s.climbing) {
			clampForClimbing(s);
		}
		move(s, input, controls.yaw());
		// The game looks for water again when the move ends (LivingEntity.checkFallDamage: "if (!isInWater())
		// updateFluidInteraction()"), before it judges the fall: landing on the bottom of shallow water in the tick of falling
		// into it is landing in water, with no fall damage. Known only from the start of the tick, a 21-block fall into the
		// pool at Galatea's lake dock was a deadly fall onto the ground, and every plan that dropped in was ruled out.
		if (!s.inWater) {
			scanFluid(s);
			s.inWater = fluidHeight > 0.0;
		}
		// The game looks for the vine at the new position for this, not the old one: jumping from beside a vine into its
		// column turns a Jump Boost jump into a 0.2-a-tick climb in the very tick of the take-off (Galatea's west hill).
		s.climbing = isClimbable(s);
		if ((s.horizontalCollision || controls.jump()) && s.climbing) {
			s.vy = 0.2;
		}

		if (profile.levitationLevel > 0) {
			s.vy += (0.05 * profile.levitationLevel - s.vy) * 0.2;
		} else {
			s.vy -= effectiveGravity(s);
		}
		float airDrag = MovementProfile.modifiedFriction(0.91F, profile.airDragModifier);
		float friction = blockFriction * airDrag;
		s.vx *= friction;
		s.vy *= MovementProfile.modifiedFriction(0.98F, profile.airDragModifier);
		s.vz *= friction;
	}

	private double effectiveGravity(State s) {
		return s.vy <= 0.0 && profile.slowFalling ? Math.min(profile.gravity, 0.01) : profile.gravity;
	}

	private void clampForClimbing(State s) {
		s.vx = Mth.clamp(s.vx, -0.15F, 0.15F);
		s.vz = Mth.clamp(s.vz, -0.15F, 0.15F);
		s.vy = Math.max(s.vy, -0.15F);
	}

	private void jump(State s, float yaw) {
		float power = profile.jumpStrength * jumpFactor(s) + profile.jumpBoost;
		if (power <= 1.0E-5F) {
			return;
		}
		s.vy = Math.max(power, s.vy);
		if (s.sprinting) {
			float angle = yaw * DEG_TO_RAD;
			s.vx += -Mth.sin(angle) * 0.2;
			s.vz += Mth.cos(angle) * 0.2;
		}
	}

	private void stepInWater(State s, Controls controls, Vec2 raw) {
		double baseGravity = effectiveGravity(s);
		boolean falling = s.vy <= 0.0;
		float drag = s.sprinting ? 0.9F : 0.8F;
		float speed = 0.02F;
		float efficiency = profile.waterEfficiency;
		if (!s.onGround) {
			efficiency *= 0.5F;
		}
		if (efficiency > 0.0F) {
			drag += (0.54600006F - drag) * efficiency;
			speed += ((s.sprinting ? profile.sprintSpeed() : profile.walkSpeed) - speed) * efficiency;
		}
		if (profile.dolphinsGrace) {
			drag = 0.96F;
		}
		// Player.travel: a sprint swimmer's vertical movement follows where they look.
		if (s.swimming) {
			double multiplier = s.lookY < -0.2 ? 0.085 : 0.06;
			cursor.set(Mth.floor(s.x), Mth.floor(s.y + 1.0 - 0.1), Mth.floor(s.z));
			if (s.lookY <= 0.0 || controls.jump() || !level.getFluidState(cursor).isEmpty()) {
				s.vy += (s.lookY - s.vy) * multiplier;
			}
		}
		Vec2 input = scaledInput(raw);
		double oldY = s.y;
		accelerate(s, input, speed, controls.yaw());
		move(s, input, controls.yaw());
		s.climbing = isClimbable(s);
		if (s.horizontalCollision && s.climbing) {
			s.vy = 0.2;
		}
		s.vx *= drag;
		s.vy *= 0.8F;
		s.vz *= drag;
		// LivingEntity.getFluidFallingAdjustedMovement
		if (baseGravity != 0.0 && !s.sprinting) {
			if (falling && Math.abs(s.vy - 0.005) >= 0.003 && Math.abs(s.vy - baseGravity / 16.0) < 0.003) {
				s.vy = -0.003;
			} else {
				s.vy -= baseGravity / 16.0;
			}
		}
		// LivingEntity.jumpOutOfFluid
		if (s.horizontalCollision && isFree(s, s.vx, s.vy + 0.6F - s.y + oldY, s.vz)) {
			s.vy = 0.3F;
		}
	}

	private boolean isFree(State s, double dx, double dy, double dz) {
		AABB box = boxAt(s.x + dx, s.y + dy, s.z + dz);
		return level.noCollision(source, box) && !level.containsAnyLiquid(box);
	}

	/**
	 * Whether anything is under the player's feet where they are now. Minecraft moves a player up or down before it moves them
	 * across, so on the tick they walk off an edge they still count as on the ground, with nothing under them any more.
	 */
	public boolean hasFloorUnder(State s) {
		return !level.noCollision(source, new AABB(s.x - halfWidth, s.y - FLOOR_PROBE_BLOCKS, s.z - halfWidth, s.x + halfWidth, s.y, s.z + halfWidth));
	}

	private static final double FLOOR_PROBE_BLOCKS = 0.06;

	private void scanFluid(State s) {
		fluidHeight = 0.0;
		eyeInWater = false;
		currentX = 0.0;
		currentY = 0.0;
		currentZ = 0.0;
		currentCount = 0;
		currentHeight = 0.0;
		AABB box = boxAt(s.x, s.y, s.z).deflate(0.001);
		int x0 = Mth.floor(box.minX);
		int y0 = Mth.floor(box.minY);
		int z0 = Mth.floor(box.minZ);
		int x1 = Mth.ceil(box.maxX) - 1;
		int y1 = Mth.ceil(box.maxY) - 1;
		int z1 = Mth.ceil(box.maxZ) - 1;
		double eyeY = s.y + profile.currentHeight * EYE_HEIGHT_RATIO;
		for (int x = x0; x <= x1; x++) {
			for (int y = y0; y <= y1; y++) {
				for (int z = z0; z <= z1; z++) {
					cursor.set(x, y, z);
					FluidState fluid = level.getFluidState(cursor);
					if (fluid.isEmpty() || !fluid.is(FluidTags.WATER)) {
						continue;
					}
					double top = y + fluid.getHeight(level, cursor);
					if (top < box.minY) {
						continue;
					}
					if (eyeY >= y && eyeY <= top && x == Mth.floor(s.x) && z == Mth.floor(s.z)) {
						eyeInWater = true;
					}
					fluidHeight = Math.max(top - s.y, fluidHeight);
					Vec3 flow = fluid.getFlow(level, cursor);
					currentHeight = Math.max(fluidHeight, currentHeight);
					double scale = currentHeight < 0.4 ? currentHeight : 1.0;
					currentX += flow.x * scale;
					currentY += flow.y * scale;
					currentZ += flow.z * scale;
					currentCount++;
				}
			}
		}
	}

	private void applyCurrent(State s) {
		if (currentCount == 0 || currentX * currentX + currentY * currentY + currentZ * currentZ < 1.0E-5F) {
			return;
		}
		double scale = WATER_FLOW_SCALE / currentCount;
		double ix = currentX * scale;
		double iy = currentY * scale;
		double iz = currentZ * scale;
		double length = Math.sqrt(ix * ix + iy * iy + iz * iz);
		if (Math.abs(s.vx) < 0.003 && Math.abs(s.vz) < 0.003 && length < 0.0045000000000000005) {
			double boost = 0.0045000000000000005 / length;
			ix *= boost;
			iy *= boost;
			iz *= boost;
		}
		s.vx += ix;
		s.vy += iy;
		s.vz += iz;
	}

	private boolean isClimbable(State s) {
		cursor.set(Mth.floor(s.x), Mth.floor(s.y), Mth.floor(s.z));
		BlockState state = level.getBlockState(cursor);
		return state.is(BlockTags.CLIMBABLE);
	}

	private static void accelerate(State s, Vec2 input, float speed, float yaw) {
		double xxa = input.x;
		double zza = input.y;
		double lengthSquared = xxa * xxa + zza * zza;
		if (lengthSquared < 1.0E-7) {
			s.accelX = 0.0;
			s.accelZ = 0.0;
			return;
		}
		if (lengthSquared > 1.0) {
			double length = Math.sqrt(lengthSquared);
			xxa /= length;
			zza /= length;
		}
		xxa *= speed;
		zza *= speed;
		float sin = Mth.sin(yaw * DEG_TO_RAD);
		float cos = Mth.cos(yaw * DEG_TO_RAD);
		s.accelX = xxa * cos - zza * sin;
		s.accelZ = zza * cos + xxa * sin;
		s.vx += s.accelX;
		s.vz += s.accelZ;
	}

	private AABB boxAt(double x, double y, double z) {
		return new AABB(x - halfWidth, y, z - halfWidth, x + halfWidth, y + profile.currentHeight, z + halfWidth);
	}

	private void move(State s, Vec2 input, float yaw) {
		AABB box = boxAt(s.x, s.y, s.z);
		Vec3 wanted = new Vec3(s.vx, s.vy, s.vz);
		Vec3 actual = collide(box, wanted, s.onGround);
		s.x += actual.x;
		s.y += actual.y;
		s.z += actual.z;

		boolean xHit = !Mth.equal(wanted.x, actual.x);
		boolean zHit = !Mth.equal(wanted.z, actual.z);
		boolean yHit = wanted.y != actual.y;
		s.horizontalCollision = xHit || zHit;
		// The game judges a bump minor by the movement left after the wall stopped it (Entity.move passes collide()'s result
		// to isHorizontalCollisionMinor): sliding along a wall within 8 degrees of the keys keeps a sprint, running into it
		// does not. Judged on the movement wanted, nearly every bump looked minor, and trajectory plans kept sprinting where
		// the game stopped (most of the plans left early on e13off-galatea, all at walls).
		s.minorWanted = s.horizontalCollision && isMinorCollision(input, yaw, wanted);
		s.minorCollision = gameBumpRule ? s.horizontalCollision && isMinorCollision(input, yaw, actual) : s.minorWanted;
		s.onGround = yHit && wanted.y < 0.0;
		s.ceilingHit = yHit && wanted.y > 0.0;
		if (xHit) {
			s.vx = 0.0;
		}
		if (zHit) {
			s.vz = 0.0;
		}
		if (yHit) {
			s.vy = 0.0;
		}
		if (s.horizontalCollision) {
			s.accelClean = false;
		}
		float factor = speedFactor(s);
		s.vx *= factor;
		s.vz *= factor;
	}

	/**
	 * The move the game would make, stepping up as Entity.collide does: every surface height within a step above the feet
	 * is a candidate, lowest first, and the first that gets further across is taken, with the feet left at that height.
	 * Lifting a whole step and dropping back down, as this did before, clears a carpet and the slab behind it, or both
	 * halves of a stair, in one stride. The game steps onto the lower one and the higher one stops the stride, which under
	 * Speed VIII happens often: the planner never saw those bumps coming (Dwarven Mines, a carpet before a cobblestone slab,
	 * 14.6 -> 6.4 b/s; Galatea's west hill stairs, stopped dead twice on the way up).
	 */
	private Vec3 collide(AABB box, Vec3 wanted, boolean onGround) {
		Vec3 result = Entity.collideBoundingBox(source, wanted, box, level, List.of());
		boolean xHit = wanted.x != result.x;
		boolean zHit = wanted.z != result.z;
		boolean landed = wanted.y != result.y && wanted.y < 0.0;
		float stepHeight = (float) profile.stepHeight;
		if (stepHeight > 0.0F && (landed || onGround) && (xHit || zHit)) {
			AABB base = landed ? box.move(0.0, result.y, 0.0) : box;
			AABB reach = base.expandTowards(wanted.x, stepHeight, wanted.z);
			if (!landed) {
				reach = reach.expandTowards(0.0, -1.0E-5F, 0.0);
			}
			List<VoxelShape> shapes = ImmutableList.copyOf(level.getBlockCollisions(source, reach));
			for (float height : stepHeights(base, shapes, stepHeight, (float) result.y)) {
				Vec3 stepped = collideWithShapes(new Vec3(wanted.x, height, wanted.z), base, shapes);
				if (stepped.horizontalDistanceSqr() > result.horizontalDistanceSqr()) {
					return stepped.subtract(0.0, box.minY - base.minY, 0.0);
				}
			}
		}
		return result;
	}

	/** The heights a step could go up to, lowest first: the top and bottom of every shape within reach (Entity.collectCandidateStepUpHeights). */
	private static float[] stepHeights(AABB box, List<VoxelShape> shapes, float stepHeight, float alreadyMoved) {
		FloatArraySet heights = new FloatArraySet(4);
		for (VoxelShape shape : shapes) {
			DoubleList coords = shape.getCoords(Direction.Axis.Y);
			for (int i = 0; i < coords.size(); i++) {
				float height = (float) (coords.getDouble(i) - box.minY);
				if (height < 0.0F || height == alreadyMoved) {
					continue;
				}
				if (height > stepHeight) {
					break;
				}
				heights.add(height);
			}
		}
		float[] sorted = heights.toFloatArray();
		FloatArrays.unstableSort(sorted);
		return sorted;
	}

	/** A move against these shapes alone, one axis at a time in the game's order (Entity.collideWithShapes). */
	private static Vec3 collideWithShapes(Vec3 movement, AABB box, List<VoxelShape> shapes) {
		if (shapes.isEmpty()) {
			return movement;
		}
		Vec3 result = Vec3.ZERO;
		for (Direction.Axis axis : Direction.axisStepOrder(movement)) {
			double along = movement.get(axis);
			if (along != 0.0) {
				result = result.with(axis, Shapes.collide(axis, box.move(result), shapes, along));
			}
		}
		return result;
	}

	private static boolean isMinorCollision(Vec2 input, float yaw, Vec3 movement) {
		float angle = yaw * DEG_TO_RAD;
		double sin = Mth.sin(angle);
		double cos = Mth.cos(angle);
		double ax = input.x * cos - input.y * sin;
		double az = input.y * cos + input.x * sin;
		double aSquared = ax * ax + az * az;
		double mSquared = movement.x * movement.x + movement.z * movement.z;
		if (aSquared < 1.0E-5F || mSquared < 1.0E-5F) {
			return false;
		}
		return Math.acos((ax * movement.x + az * movement.z) / Math.sqrt(aSquared * mSquared)) < 0.13962634F;
	}

	/**
	 * True when braking for a tick would leave the player moving faster than letting go: at a crawl the keys do more than
	 * cancel the motion and throw the player back the other way. Under Speed VIII one tick of S is a push of about 0.14
	 * blocks, so a player creeping at a few tenths a tick goes from forwards to backwards, the next tick's brake sends them
	 * forwards again, and they shake on the spot instead of coming to rest.
	 */
	public boolean brakeOvershoots(State s, Controls brake, Controls letGo) {
		probe.copyFrom(s);
		step(probe, brake);
		double braked = probe.vx * probe.vx + probe.vz * probe.vz;
		probe.copyFrom(s);
		step(probe, letGo);
		return braked >= probe.vx * probe.vx + probe.vz * probe.vz;
	}

	/** True when holding these controls for one more tick would carry the player off the block they're standing on. */
	public boolean wouldLeaveGround(State s, Controls withoutJump) {
		probe.copyFrom(s);
		step(probe, withoutJump);
		return !probe.onGround;
	}

	/**
	 * True when running straight on would carry the player over a gap and back onto ground at about the same height. At high
	 * speed a player falls so little crossing a small gap that they simply step up the far side, and a jump would only slow them.
	 */
	public boolean runsAcrossGap(State s, Controls withoutJump) {
		probe.copyFrom(s);
		for (int tick = 0; tick < GAP_RUN_CHECK_TICKS; tick++) {
			step(probe, withoutJump);
			if (probe.y < s.y - profile.stepHeight) {
				return false;
			}
			if (tick > 0 && probe.onGround) {
				return true;
			}
		}
		return false;
	}

	/**
	 * True on the last tick a jump can still clear whatever running straight on would hit. Running is faster than flying, so
	 * the best take-off is as late as possible, and how late that is depends on real speed and jump height.
	 */
	public boolean isLastChanceToClear(State s, Controls withoutJump) {
		probe.copyFrom(s);
		boolean willHit = false;
		for (int tick = 0; tick < OBSTACLE_CHECK_TICKS && !willHit; tick++) {
			step(probe, withoutJump);
			willHit = probe.horizontalCollision && !probe.minorWanted;
			if (!probe.onGround) {
				return false;
			}
		}
		if (!willHit) {
			return false;
		}
		double obstacleDistance = horizontalDistance(s, probe);
		Controls jumping = new Controls(withoutJump.yaw(), withoutJump.forward(), withoutJump.back(), withoutJump.left(), withoutJump.right(), true, withoutJump.sprint());
		probe.copyFrom(s);
		if (!jumpGetsPast(probe, jumping, withoutJump, s, obstacleDistance)) {
			return false;
		}
		probe.copyFrom(s);
		step(probe, withoutJump);
		if (!probe.onGround || probe.horizontalCollision && !probe.minorWanted) {
			return true;
		}
		return !jumpGetsPast(probe, jumping, withoutJump, s, obstacleDistance);
	}

	/**
	 * Whether a jump really carries the player past the obstacle. Landing before reaching it doesn't count: under a low
	 * ceiling a jump bumps the player's head and comes straight back down, having cleared nothing.
	 */
	private boolean jumpGetsPast(State state, Controls jumping, Controls afterJump, State origin, double obstacleDistance) {
		step(state, jumping);
		for (int tick = 0; tick < JUMP_CLEAR_CHECK_TICKS; tick++) {
			if (state.horizontalCollision && !state.minorWanted) {
				return false;
			}
			if (horizontalDistance(origin, state) > obstacleDistance + OBSTACLE_PAST_MARGIN) {
				return true;
			}
			if (state.onGround) {
				return false;
			}
			step(state, afterJump);
		}
		return false;
	}

	/**
	 * Whether jumping from here, holding the same keys, gets anywhere: up onto something, or along past it. Against a wall too
	 * high to clear, or under a ceiling too low to rise, it doesn't, and jumping again and again would only look broken.
	 */
	public boolean jumpMakesProgress(State s, Controls keys) {
		Controls jumping = new Controls(keys.yaw(), keys.forward(), keys.back(), keys.left(), keys.right(), true, keys.sprint());
		Controls after = new Controls(keys.yaw(), keys.forward(), keys.back(), keys.left(), keys.right(), false, keys.sprint());
		probe.copyFrom(s);
		step(probe, jumping);
		// Long enough for the whole jump: with Jump Boost IV the player is still in the air after 14 ticks, so the check said
		// "no progress" and the forced jump never fired, leaving the player stuck at the foot of 2-block steps on the Hub.
		int checkTicks = Math.max(JUMP_CLEAR_CHECK_TICKS, (int) Math.ceil(profile.airTicks(0.0)) + JUMP_CLEAR_EXTRA_TICKS);
		for (int tick = 0; tick < checkTicks && !probe.onGround; tick++) {
			// A jump that carries the body into a cobweb or other hazard on the way isn't progress, whatever it lands on.
			if (com.pathwalker.navigation.WorldScanner.bodyTouchesHazard(level, probe.x, probe.y, probe.z)) {
				return false;
			}
			step(probe, after);
		}
		return probe.onGround && (probe.y > s.y + JUMP_PROGRESS_RISE || horizontalDistance(s, probe) > JUMP_PROGRESS_BLOCKS);
	}

	private static double horizontalDistance(State a, State b) {
		double dx = a.x - b.x;
		double dz = a.z - b.z;
		return Math.sqrt(dx * dx + dz * dz);
	}

	/** True when something solid lies under this point, used to judge how close a landing is to the edge. */
	public boolean hasFloorUnder(double x, double y, double z) {
		cursor.set(Mth.floor(x), Mth.floor(y - 0.01), Mth.floor(z));
		return !level.getBlockState(cursor).getCollisionShape(level, cursor).isEmpty();
	}

	public boolean isLoaded(double x, double z) {
		return level.getChunkSource().hasChunk(Mth.floor(x) >> 4, Mth.floor(z) >> 4);
	}

	/**
	 * The block whose friction applies. Near an edge the game uses the block actually supporting the player, which isn't
	 * always the one under their centre.
	 */
	private BlockState stateBelow(State s) {
		int y = Mth.floor(s.y - 0.500001);
		cursor.set(Mth.floor(s.x), y, Mth.floor(s.z));
		BlockState center = level.getBlockState(cursor);
		if (!center.isAir()) {
			return center;
		}
		for (int corner = 0; corner < 4; corner++) {
			double cx = s.x + ((corner & 1) == 0 ? -halfWidth : halfWidth);
			double cz = s.z + ((corner & 2) == 0 ? -halfWidth : halfWidth);
			cursor.set(Mth.floor(cx), y, Mth.floor(cz));
			BlockState state = level.getBlockState(cursor);
			if (!state.isAir()) {
				return state;
			}
		}
		return center;
	}

	private float frictionBelow(State s) {
		return stateBelow(s).getBlock().getFriction();
	}

	private float speedFactor(State s) {
		cursor.set(Mth.floor(s.x), Mth.floor(s.y), Mth.floor(s.z));
		BlockState here = level.getBlockState(cursor);
		float factor = here.getBlock().getSpeedFactor();
		if (factor == 1.0F && !here.is(Blocks.WATER) && !here.is(Blocks.BUBBLE_COLUMN)) {
			factor = stateBelow(s).getBlock().getSpeedFactor();
		}
		return Mth.lerp(profile.movementEfficiency, factor, 1.0F);
	}

	private float jumpFactor(State s) {
		cursor.set(Mth.floor(s.x), Mth.floor(s.y), Mth.floor(s.z));
		float here = level.getBlockState(cursor).getBlock().getJumpFactor();
		return here == 1.0F ? stateBelow(s).getBlock().getJumpFactor() : here;
	}
}
