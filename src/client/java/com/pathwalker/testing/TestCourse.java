package com.pathwalker.testing;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;

/** Builds benchmark lanes high above the world, each one testing a single kind of movement. */
public final class TestCourse {
	public record Lane(String name, BlockPos start, BlockPos end, boolean original) {}

	public static final String LONG_LANE = "long";

	private static final int BASE_Y = 180;
	private static final int ORIGIN_X = 10000;
	private static final int ORIGIN_Z = 10000;
	/** Wide enough that even extreme jump reach can't skip a lane's challenge by leaping across to the next one. */
	private static final int LANE_SPACING = 40;
	private static final int LENGTH = 72;
	private static final int HALF_WIDTH = 7;
	private static final int PIT_DEPTH = 3;
	private static final int LONG_LENGTH = 1000;
	private static final int FLAGS = Block.UPDATE_CLIENTS;

	private final ServerLevel level;
	private final List<Lane> lanes = new ArrayList<>();

	private TestCourse(ServerLevel level) {
		this.level = level;
	}

	/** Must run on the server thread. */
	public static List<Lane> build(ServerLevel level) {
		TestCourse course = new TestCourse(level);
		course.straight(0);
		course.turns(1);
		course.jumps(2);
		course.slopes(3);
		course.obstacles(4);
		course.terrain(5);
		course.hazards(6);
		course.mixed(7);
		course.narrow(8);
		course.hairpin(9);
		course.forest(10);
		course.mountain(11);
		course.cave(12);
		course.climbing(13);
		course.water(14);
		course.lakeNear(16, LakeVariant.FREE);
		course.lakeNear(17, LakeVariant.SWIM_ONLY);
		course.lakeNear(18, LakeVariant.WALK_ONLY);
		course.lakeFar(20, LakeVariant.FREE);
		course.lakeFar(22, LakeVariant.SWIM_ONLY);
		course.lakeFar(24, LakeVariant.WALK_ONLY);
		course.fences(26);
		course.longDistance();
		return course.lanes;
	}

	private int laneZ(int lane) {
		return ORIGIN_Z + lane * LANE_SPACING;
	}

	private void set(int x, int y, int z, BlockState state) {
		level.setBlock(new BlockPos(ORIGIN_X + x, BASE_Y + y, z), state, FLAGS);
	}

	/** Lays a clean lane: floor over solid ground, with air above. */
	private void prepare(int lane) {
		int center = laneZ(lane);
		for (int x = -4; x <= LENGTH + 4; x++) {
			for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
				for (int y = 0; y <= 10; y++) {
					set(x, y, z, Blocks.AIR.defaultBlockState());
				}
				for (int y = -PIT_DEPTH - 1; y <= -1; y++) {
					set(x, y, z, Blocks.STONE.defaultBlockState());
				}
			}
		}
	}

	private void add(String name, int lane, int endZOffset, boolean original) {
		int center = laneZ(lane);
		lanes.add(new Lane(name,
			new BlockPos(ORIGIN_X, BASE_Y, center),
			new BlockPos(ORIGIN_X + LENGTH, BASE_Y, center + endZOffset),
			original));
	}

	private void wallColumn(int x, int fromZ, int toZ, int height, BlockState state) {
		for (int z = fromZ; z <= toZ; z++) {
			for (int y = 0; y < height; y++) {
				set(x, y, z, state);
			}
		}
	}

	private void floorStrip(int fromX, int toX, int center, BlockState state) {
		for (int x = fromX; x <= toX; x++) {
			for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
				set(x, -1, z, state);
			}
		}
	}

	private void pit(int fromX, int toX, int center) {
		for (int x = fromX; x <= toX; x++) {
			for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
				for (int y = -PIT_DEPTH; y <= -1; y++) {
					set(x, y, z, Blocks.AIR.defaultBlockState());
				}
			}
		}
	}

	private void straight(int lane) {
		prepare(lane);
		add("straight", lane, 0, true);
	}

	private void turns(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		BlockState wall = Blocks.BRICKS.defaultBlockState();
		wallColumn(12, center - HALF_WIDTH, center + 3, 3, wall);
		wallColumn(24, center - 3, center + HALF_WIDTH, 3, wall);
		wallColumn(36, center - HALF_WIDTH, center + 3, 3, wall);
		wallColumn(48, center - 3, center + HALF_WIDTH, 3, wall);
		wallColumn(60, center - HALF_WIDTH, center + 3, 3, wall);
		add("turns", lane, 0, true);
	}

	private void jumps(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		pit(10, 10, center);
		pit(18, 19, center);
		pit(28, 30, center);
		// Up one block across a gap, then down one across a gap.
		pit(40, 41, center);
		for (int x = 42; x <= 50; x++) {
			for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
				set(x, 0, z, Blocks.STONE.defaultBlockState());
			}
		}
		pit(51, 52, center);
		add("jumps", lane, 0, true);
	}

	private void slopes(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		BlockState bottomSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM);
		BlockState stairsEast = Blocks.STONE_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST);
		BlockState stairsWest = Blocks.STONE_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.WEST);
		BlockState stone = Blocks.STONE.defaultBlockState();
		for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
			// Slab ramp up and over a 2 high plateau.
			set(8, 0, z, bottomSlab);
			set(9, 0, z, stone);
			set(10, 0, z, stone);
			set(10, 1, z, bottomSlab);
			for (int x = 11; x <= 20; x++) {
				set(x, 0, z, stone);
				set(x, 1, z, stone);
			}
			set(21, 1, z, bottomSlab);
			set(21, 0, z, stone);
			set(22, 0, z, bottomSlab);
			// Staircase up and down.
			for (int step = 0; step < 4; step++) {
				set(30 + step, step, z, stairsEast);
				for (int y = 0; y < step; y++) {
					set(30 + step, y, z, stone);
				}
				set(45 - step, step, z, stairsWest);
				for (int y = 0; y < step; y++) {
					set(45 - step, y, z, stone);
				}
			}
			for (int x = 34; x <= 41; x++) {
				for (int y = 0; y < 4; y++) {
					set(x, y, z, stone);
				}
			}
		}
		add("slopes", lane, 0, true);
	}

	private void obstacles(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		BlockState stone = Blocks.COBBLESTONE.defaultBlockState();
		// Pillar field.
		for (int x = 8; x <= 24; x += 4) {
			for (int z = center - 6 + (x % 8 == 0 ? 0 : 2); z <= center + 6; z += 4) {
				wallColumn(x, z, z, 3, stone);
			}
		}
		// Low ceiling, where sprint jumping just bumps the player's head.
		for (int x = 30; x <= 44; x++) {
			for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
				set(x, 2, z, stone);
			}
		}
		// Single block hurdles, then a wall with one doorway.
		wallColumn(50, center - HALF_WIDTH, center + HALF_WIDTH, 1, stone);
		wallColumn(54, center - HALF_WIDTH, center + HALF_WIDTH, 1, stone);
		wallColumn(60, center - HALF_WIDTH, center + 3, 4, stone);
		wallColumn(60, center + 5, center + HALF_WIDTH, 4, stone);
		add("obstacles", lane, 0, true);
	}

	private void terrain(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		floorStrip(10, 22, center, Blocks.BLUE_ICE.defaultBlockState());
		floorStrip(30, 38, center, Blocks.PACKED_ICE.defaultBlockState());
		// Soul sand across most of the lane; the shortcut costs more time than going round.
		for (int x = 44; x <= 52; x++) {
			for (int z = center - HALF_WIDTH; z <= center + 4; z++) {
				set(x, -1, z, Blocks.SOUL_SAND.defaultBlockState());
			}
		}
		// Shallow water that has to be crossed.
		for (int x = 58; x <= 61; x++) {
			for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
				set(x, -1, z, Blocks.WATER.defaultBlockState());
			}
		}
		add("terrain", lane, 0, true);
	}

	private void hazards(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		// Lava across the lane apart from a side route.
		for (int x = 12; x <= 20; x++) {
			for (int z = center - HALF_WIDTH; z <= center + 3; z++) {
				set(x, -1, z, Blocks.LAVA.defaultBlockState());
			}
		}
		for (int x = 30; x <= 38; x++) {
			for (int z = center - 3; z <= center + HALF_WIDTH; z++) {
				set(x, -1, z, Blocks.MAGMA_BLOCK.defaultBlockState());
			}
		}
		for (int z = center - 6; z <= center + 2; z += 2) {
			set(46, -1, z, Blocks.SAND.defaultBlockState());
			set(46, 0, z, Blocks.CACTUS.defaultBlockState());
		}
		for (int z = center - HALF_WIDTH; z <= center + 3; z++) {
			set(56, 0, z, Blocks.FIRE.defaultBlockState());
		}
		add("hazards", lane, 0, true);
	}

	private void mixed(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		BlockState stone = Blocks.STONE.defaultBlockState();
		wallColumn(10, center - HALF_WIDTH, center + 2, 3, stone);
		pit(16, 17, center);
		for (int x = 24; x <= 34; x++) {
			for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
				set(x, 0, z, stone);
			}
		}
		floorStrip(40, 48, center, Blocks.BLUE_ICE.defaultBlockState());
		wallColumn(44, center - 2, center + HALF_WIDTH, 3, stone);
		pit(54, 55, center);
		wallColumn(62, center - HALF_WIDTH, center + 2, 3, stone);
		add("mixed", lane, 2, true);
	}

	/** One block wide beams with 90 degree turns and gaps, over a pit. High speed overshoot shows up clearly here. */
	private void narrow(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		pit(5, 66, center);
		BlockState beam = Blocks.POLISHED_ANDESITE.defaultBlockState();
		for (int x = 5; x <= 20; x++) {
			set(x, -1, center, beam);
		}
		for (int z = center; z <= center + 4; z++) {
			set(20, -1, z, beam);
		}
		for (int x = 20; x <= 34; x++) {
			set(x, -1, center + 4, beam);
		}
		// Gap of 2, landing on a beam.
		for (int x = 37; x <= 45; x++) {
			set(x, -1, center + 4, beam);
		}
		// Gap of 3.
		for (int x = 49; x <= 56; x++) {
			set(x, -1, center + 4, beam);
		}
		for (int z = center; z <= center + 4; z++) {
			set(56, -1, z, beam);
		}
		for (int x = 56; x <= 66; x++) {
			set(x, -1, center, beam);
		}
		add("narrow", lane, 0, false);
	}

	/** Walls close together so the route doubles back through tight 180 degree turns. */
	private void hairpin(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		BlockState wall = Blocks.BRICKS.defaultBlockState();
		boolean left = true;
		for (int x = 8; x <= 64; x += 4) {
			if (left) {
				wallColumn(x, center - HALF_WIDTH, center + 5, 3, wall);
			} else {
				wallColumn(x, center - 5, center + HALF_WIDTH, 3, wall);
			}
			left = !left;
		}
		add("hairpin", lane, 0, false);
	}

	/** Trunks, low leaf canopy and bushes, from a fixed seed so every run sees the same forest. */
	private void forest(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		Random random = new Random(26_3L);
		BlockState log = Blocks.OAK_LOG.defaultBlockState();
		BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.PERSISTENT, true);
		for (int tree = 0; tree < 42; tree++) {
			int x = 5 + random.nextInt(62);
			int z = center - HALF_WIDTH + random.nextInt(HALF_WIDTH * 2 + 1);
			int height = 4 + random.nextInt(3);
			for (int dx = -2; dx <= 2; dx++) {
				for (int dz = -2; dz <= 2; dz++) {
					for (int y = height - 2; y <= height; y++) {
						if (Math.abs(dz) <= HALF_WIDTH && Math.abs(z + dz - center) <= HALF_WIDTH) {
							set(x + dx, y, z + dz, leaves);
						}
					}
				}
			}
			for (int y = 0; y < height; y++) {
				set(x, y, z, log);
			}
		}
		for (int bush = 0; bush < 26; bush++) {
			int x = 5 + random.nextInt(62);
			int z = center - HALF_WIDTH + random.nextInt(HALF_WIDTH * 2 + 1);
			set(x, 0, z, leaves);
		}
		add("forest", lane, 0, false);
	}

	/** Rolling high ground in single block steps with occasional slabs. */
	private void mountain(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		BlockState stone = Blocks.STONE.defaultBlockState();
		BlockState slab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM);
		for (int x = 6; x <= 66; x++) {
			double taper = Math.min(1.0, Math.min((x - 6) / 8.0, (66 - x) / 8.0));
			for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
				double wave = 4.5 + 3.0 * Math.sin(x * 0.18) * Math.cos((z - center) * 0.32) + 1.5 * Math.sin(x * 0.07 + 1.0);
				int height = Math.max(0, Mth.floor(wave * taper));
				for (int y = 0; y < height; y++) {
					set(x, y, z, stone);
				}
				if ((x * 7 + z * 13) % 11 == 0) {
					set(x, height, z, slab);
				}
			}
		}
		add("mountain", lane, 0, false);
	}

	/** A winding tunnel through solid rock: 2 high and 1 wide, rising and falling. */
	private void cave(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		BlockState rock = Blocks.DEEPSLATE.defaultBlockState();
		for (int x = 6; x <= 66; x++) {
			for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
				for (int y = 0; y <= 8; y++) {
					set(x, y, z, rock);
				}
			}
		}
		int floor = 0;
		for (int x = 6; x <= 20; x++) {
			carve(x, floor, center, 2);
		}
		for (int z = center; z <= center + 5; z++) {
			carve(20, floor, z, 2);
		}
		for (int x = 20; x <= 36; x++) {
			if (x > 20 && x % 4 == 0 && floor < 3) {
				floor++;
				carve(x - 1, floor - 1, center + 5, 3);
				for (int y = 0; y < floor; y++) {
					set(x, y, center + 5, rock);
				}
				carve(x, floor, center + 5, 2);
			} else {
				carve(x, floor, center + 5, 2);
			}
		}
		for (int z = center + 5; z >= center - 4; z--) {
			carve(36, floor, z, 2);
		}
		for (int x = 36; x <= 66; x++) {
			if (x > 36 && x % 5 == 0 && floor > 0) {
				carve(x, floor - 1, center - 4, 3);
				floor--;
			} else {
				carve(x, floor, center - 4, 2);
			}
		}
		for (int z = center - 4; z <= center; z++) {
			carve(66, floor, z, 2);
		}
		add("cave", lane, 0, false);
	}

	private void carve(int x, int floor, int z, int height) {
		for (int y = floor; y < floor + height; y++) {
			set(x, y, z, Blocks.AIR.defaultBlockState());
		}
	}

	/** A cliff with only a ladder up, a plateau, and only vines back down. Strong jump boosts can skip them. */
	private void climbing(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		BlockState stone = Blocks.STONE.defaultBlockState();
		for (int x = 20; x <= 44; x++) {
			for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
				for (int y = 0; y < 6; y++) {
					set(x, y, z, stone);
				}
			}
		}
		BlockState ladder = Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.WEST);
		BlockState vine = Blocks.VINE.defaultBlockState().setValue(VineBlock.WEST, true);
		for (int y = 0; y < 6; y++) {
			set(19, y, center, ladder);
			set(45, y, center, vine);
		}
		add("climbing", lane, 0, false);
	}

	/** A deep pool that has to be swum, then a trench with a current flowing against the route. */
	private void water(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		for (int x = 18; x <= 32; x++) {
			for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
				for (int y = -PIT_DEPTH; y <= -1; y++) {
					set(x, y, z, Blocks.WATER.defaultBlockState());
				}
			}
		}
		for (int x = 44; x <= 60; x++) {
			for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
				set(x, -1, z, Blocks.AIR.defaultBlockState());
			}
		}
		// A real source block, so the game itself spreads and simulates the flowing water.
		for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
			level.setBlock(new BlockPos(ORIGIN_X + 60, BASE_Y - 1, z), Blocks.WATER.defaultBlockState(), Block.UPDATE_ALL);
		}
		add("water", lane, 0, false);
	}

	/**
	 * Lakes that can be swum straight across or walked around, to test that the faster of the two gets picked. Each comes in three
	 * versions: free choice, and one with each option shut off, so the test can measure what each option really takes.
	 */
	private enum LakeVariant {
		FREE(""), SWIM_ONLY("-swim"), WALK_ONLY("-walk");

		final String suffix;

		LakeVariant(String suffix) {
			this.suffix = suffix;
		}
	}

	private static final int LAKE_WALL_HEIGHT = 8;

	/**
	 * Fences stand 1.5 high, too high to jump without a boost, and take up more room than the block they sit in. A fence
	 * across the lane with one gap, a lone post in the way, and a fence on a step where the top half reaches above the step.
	 */
	private void fences(int lane) {
		prepare(lane);
		int center = laneZ(lane);
		BlockState fence = Blocks.OAK_FENCE.defaultBlockState();
		for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
			if (z < center + 4 || z > center + 5) {
				level.setBlock(new BlockPos(ORIGIN_X + 20, BASE_Y, z), fence, Block.UPDATE_ALL);
			}
		}
		level.setBlock(new BlockPos(ORIGIN_X + 34, BASE_Y, center), fence, Block.UPDATE_ALL);
		BlockState stone = Blocks.STONE.defaultBlockState();
		for (int x = 44; x <= 72; x++) {
			for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
				set(x, 0, z, stone);
			}
		}
		for (int z = center - HALF_WIDTH; z <= center + HALF_WIDTH; z++) {
			if (z < center - 5 || z > center - 4) {
				level.setBlock(new BlockPos(ORIGIN_X + 43, BASE_Y, z), fence, Block.UPDATE_ALL);
			}
		}
		lanes.add(new Lane("fences", new BlockPos(ORIGIN_X, BASE_Y, center), new BlockPos(ORIGIN_X + LENGTH, BASE_Y + 1, center), false));
	}

	/** A long lake with a strip of shore beside it, so walking round is only a few blocks further and much faster than swimming. */
	private void lakeNear(int lane, LakeVariant variant) {
		prepare(lane);
		int center = laneZ(lane);
		BlockState stone = Blocks.STONE.defaultBlockState();
		int fromX = 16;
		int toX = 56;
		int shoreZ = center + 4;
		fill(fromX, toX, -PIT_DEPTH, -1, center - HALF_WIDTH, shoreZ - 1, variant == LakeVariant.WALK_ONLY ? stone : Blocks.WATER.defaultBlockState());
		if (variant == LakeVariant.WALK_ONLY) {
			fill(fromX, toX, 0, LAKE_WALL_HEIGHT, center - HALF_WIDTH, shoreZ - 1, stone);
		}
		if (variant == LakeVariant.SWIM_ONLY) {
			fill(fromX, toX, 0, LAKE_WALL_HEIGHT, shoreZ, center + HALF_WIDTH, stone);
		}
		add("lake-near" + variant.suffix, lane, 0, false);
	}

	/**
	 * A lake filling the whole lane, with the only way round a long walled path out to one side. Without effects swimming is
	 * faster, but Speed VIII runs round in less time than it takes to swim across.
	 */
	private void lakeFar(int lane, LakeVariant variant) {
		prepare(lane);
		int center = laneZ(lane);
		BlockState stone = Blocks.STONE.defaultBlockState();
		BlockState glass = Blocks.GLASS.defaultBlockState();
		int fromX = 20;
		int toX = 50;
		fill(fromX, toX, -PIT_DEPTH, -1, center - HALF_WIDTH, center + HALF_WIDTH, variant == LakeVariant.WALK_ONLY ? stone : Blocks.WATER.defaultBlockState());
		if (variant == LakeVariant.WALK_ONLY) {
			fill(fromX, toX, 0, LAKE_WALL_HEIGHT, center - HALF_WIDTH, center + HALF_WIDTH, stone);
		}
		// Walls along the lane keep the walkway the only way round, and are too high for any jump to clear.
		int outX1 = 15;
		int outX2 = 55;
		int far = center + 22;
		fill(8, 62, 0, LAKE_WALL_HEIGHT, center - HALF_WIDTH - 1, center - HALF_WIDTH - 1, glass);
		fill(8, 62, 0, LAKE_WALL_HEIGHT, center + HALF_WIDTH + 1, center + HALF_WIDTH + 1, glass);
		if (variant == LakeVariant.SWIM_ONLY) {
			add("lake-far" + variant.suffix, lane, 0, false);
			return;
		}
		// The walkway: two blocks wide, out from the lane, along, and back in, walled in on both sides.
		walkway(outX1, outX1 + 1, center + HALF_WIDTH + 1, far + 1);
		walkway(outX1, outX2 + 1, far, far + 1);
		walkway(outX2, outX2 + 1, center + HALF_WIDTH + 1, far + 1);
		add("lake-far" + variant.suffix, lane, 0, false);
	}

	/** A walled two-wide path, with a stone floor, from one corner to the other. Walls go up round it wherever there's no floor. */
	private void walkway(int fromX, int toX, int fromZ, int toZ) {
		BlockState stone = Blocks.STONE.defaultBlockState();
		BlockState glass = Blocks.GLASS.defaultBlockState();
		for (int x = fromX - 1; x <= toX + 1; x++) {
			for (int z = fromZ - 1; z <= toZ + 1; z++) {
				boolean inside = x >= fromX && x <= toX && z >= fromZ && z <= toZ;
				if (inside) {
					set(x, -1, z, stone);
					for (int y = 0; y <= LAKE_WALL_HEIGHT; y++) {
						set(x, y, z, Blocks.AIR.defaultBlockState());
					}
				} else if (!isWalkwayFloor(x, z)) {
					for (int y = 0; y <= LAKE_WALL_HEIGHT; y++) {
						set(x, y, z, glass);
					}
				}
			}
		}
	}

	private boolean isWalkwayFloor(int x, int z) {
		return level.getBlockState(new BlockPos(ORIGIN_X + x, BASE_Y - 1, z)).is(Blocks.STONE)
			&& level.getBlockState(new BlockPos(ORIGIN_X + x, BASE_Y, z)).isAir();
	}

	private void fill(int fromX, int toX, int fromY, int toY, int fromZ, int toZ, BlockState state) {
		for (int x = fromX; x <= toX; x++) {
			for (int y = fromY; y <= toY; y++) {
				for (int z = fromZ; z <= toZ; z++) {
					set(x, y, z, state);
				}
			}
		}
	}

	/** Far longer than render distance, with a gap every so often, so the route has to be planned in legs as chunks load. */
	private void longDistance() {
		int z = ORIGIN_Z - 2 * LANE_SPACING;
		BlockState stone = Blocks.STONE.defaultBlockState();
		for (int x = -4; x <= LONG_LENGTH + 4; x++) {
			boolean gap = x > 50 && x % 120 <= 1;
			for (int dz = -2; dz <= 2; dz++) {
				if (!gap) {
					set(x, -1, z + dz, stone);
				}
			}
		}
		lanes.add(new Lane(LONG_LANE, new BlockPos(ORIGIN_X, BASE_Y, z), new BlockPos(ORIGIN_X + LONG_LENGTH, BASE_Y, z), false));
	}
}
