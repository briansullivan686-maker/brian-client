package com.pathwalker.navigation;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.shapes.VoxelShape;

/** Classifies blocks into solid, empty, water, climbable and hazard cells, and answers where a player can stand. */
public final class WorldScanner {
	private static final double EPS = 1.0E-3;
	private static final float SLAB_HEIGHT = 0.6F;

	/** path: a surface someone laid to be walked on (see isPathSurface). */
	public record Cell(boolean loaded, boolean empty, float minY, float maxY, boolean water, boolean flowing, boolean hazard, boolean avoid, boolean climbable, float friction, float speedFactor, boolean path) {
		public static final Cell UNLOADED = new Cell(false, true, 0.0F, 0.0F, false, false, true, false, false, 0.6F, 1.0F, false);
	}

	/**
	 * Where the cells come from without a level: the headless lab (src/headless) reads a synthetic voxel world through this,
	 * so the route search and the guidance fields run with no game. Null when reading a level.
	 */
	public interface CellSource {
		Cell read(int x, int y, int z);

		boolean isLoaded(int x, int z);
	}

	private final Level level;
	private final CellSource source;
	private final double playerHeight;
	private final boolean climbingAllowed;
	/**
	 * Cells read so far, in blocks of 8 by 8 by 8 (BLOCK_SHIFT), and the blocks used last in a small table by their place, so
	 * that most looks need no hashing at all. The search looks at a few hundred cells for each node it expands. Kept in one
	 * hash map of every cell, a profile put 57% of the search's time in that map's get: it grew far too big to stay in the
	 * processor's cache, and neighbouring cells were scattered all over it. Cells that read the same are one object
	 * (shared), so the few hundred kinds there are stay in the cache too.
	 */
	private final Long2ObjectOpenHashMap<Cell[]> blocks = new Long2ObjectOpenHashMap<>();
	private final long[] recentKeys = new long[RECENT_BLOCKS];
	private final Cell[][] recentBlocks = new Cell[RECENT_BLOCKS][];
	private final java.util.HashMap<Cell, Cell> shared = new java.util.HashMap<>();
	private final java.util.IdentityHashMap<BlockState, Cell> byState = new java.util.IdentityHashMap<>();
	private static final int BLOCK_SHIFT = 3;
	private static final int BLOCK_MASK = (1 << BLOCK_SHIFT) - 1;
	/** 4 by 4 by 4 blocks, by the low two bits of each block coordinate: neighbouring blocks never share a place. */
	private static final int RECENT_BLOCKS = 64;
	private final it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap pathAreas = new it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap();
	private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
	private boolean sawUnloaded;

	public WorldScanner(Level level, double playerHeight, boolean climbingAllowed) {
		this.level = level;
		this.source = null;
		this.playerHeight = playerHeight;
		this.climbingAllowed = climbingAllowed;
	}

	/** A scanner over cells from a source rather than a level (headless). */
	public WorldScanner(CellSource source, double playerHeight, boolean climbingAllowed) {
		this.level = null;
		this.source = source;
		this.playerHeight = playerHeight;
		this.climbingAllowed = climbingAllowed;
	}

	public void invalidate() {
		blocks.clear();
		java.util.Arrays.fill(recentBlocks, null);
		pathAreas.clear();
		closedInCache.clear();
		besideWallCache.clear();
	}

	public double playerHeight() {
		return playerHeight;
	}

	/** True once a scan has run into a chunk the client hasn't received yet. */
	public boolean sawUnloadedChunk() {
		return sawUnloaded;
	}

	/**
	 * ClientLevel.hasChunk always answers true, so the real question has to go to the chunk source. Without this, unloaded
	 * chunks read as empty air.
	 */
	public boolean isLoaded(int x, int z) {
		if (source != null) {
			return source.isLoaded(x, z);
		}
		return level.getChunkSource().hasChunk(x >> 4, z >> 4) || TerrainMemory.has(level, x >> 4, z >> 4);
	}

	public Cell cell(int x, int y, int z) {
		int bx = x >> BLOCK_SHIFT;
		int by = y >> BLOCK_SHIFT;
		int bz = z >> BLOCK_SHIFT;
		long key = BlockPos.asLong(bx, by, bz);
		int slot = bx & 3 | (by & 3) << 2 | (bz & 3) << 4;
		Cell[] block = recentBlocks[slot];
		if (block == null || recentKeys[slot] != key) {
			block = blocks.get(key);
			if (block == null) {
				block = new Cell[1 << 3 * BLOCK_SHIFT];
				blocks.put(key, block);
			}
			recentBlocks[slot] = block;
			recentKeys[slot] = key;
		}
		int index = (y & BLOCK_MASK) << 2 * BLOCK_SHIFT | (z & BLOCK_MASK) << BLOCK_SHIFT | x & BLOCK_MASK;
		Cell cell = block[index];
		if (cell == null) {
			cell = read(x, y, z);
			block[index] = cell;
		}
		return cell;
	}

	private Cell read(int x, int y, int z) {
		if (source != null) {
			if (!source.isLoaded(x, z)) {
				sawUnloaded = true;
				return Cell.UNLOADED;
			}
			return source.read(x, y, z);
		}
		pos.set(x, y, z);
		if (level.isOutsideBuildHeight(y)) {
			return Cell.UNLOADED;
		}
		if (!isLoaded(x, z)) {
			sawUnloaded = true;
			return Cell.UNLOADED;
		}
		// M1: a chunk that is not loaded now is read as it was when the client last had it (TerrainMemory).
		BlockState state = level.getChunkSource().hasChunk(x >> 4, z >> 4) ? level.getBlockState(pos) : TerrainMemory.state(level, x, y, z);
		if (state == null) {
			sawUnloaded = true;
			return Cell.UNLOADED;
		}
		// Q7: one cell a block state, where its shape is the same everywhere (no random offset, no block entity behind it).
		// Reading a block made a new cell each time and hashed its twelve fields to share it; the explorer reads millions.
		boolean fixed = !state.hasOffsetFunction() && !state.hasBlockEntity();
		if (fixed) {
			Cell known = byState.get(state);
			if (known != null) {
				return known;
			}
		}
		VoxelShape shape = state.getCollisionShape(level, pos);
		boolean empty = shape.isEmpty();
		float minY = empty ? 0.0F : (float) shape.min(Direction.Axis.Y);
		float maxY = empty ? 0.0F : (float) shape.max(Direction.Axis.Y);
		FluidState fluid = state.getFluidState();
		boolean water = fluid.is(FluidTags.WATER);
		boolean flowing = water && !fluid.isSource();
		boolean climbable = climbingAllowed && state.is(BlockTags.CLIMBABLE);
		boolean avoid = state.is(Blocks.SLIME_BLOCK) || state.is(Blocks.HONEY_BLOCK) || !climbingAllowed && state.is(BlockTags.CLIMBABLE);
		Cell cell = new Cell(true, empty, minY, maxY, water, flowing, isHazard(state), avoid, climbable, state.getBlock().getFriction(), state.getBlock().getSpeedFactor(), isPathSurface(state));
		Cell same = shared.putIfAbsent(cell, cell);
		if (same != null) {
			cell = same;
		}
		if (fixed) {
			byState.put(state, cell);
		}
		return cell;
	}

	/**
	 * Whether this block is the kind of ground a road, walkway, bridge or floor is made of, as against ground that is just
	 * there. Routes keep to these where they can (PathWalkerConfig.preferPaths), the way a player follows the road instead
	 * of cutting straight across whatever lies between.
	 *
	 * It is a rule of thumb for built maps. Anything shaped or laid counts: slabs, stairs, planks, bricks, cobblestone,
	 * smooth and polished stone, carpet. So do the bare-earth blocks builders make tracks from: dirt, coarse dirt, dirt path,
	 * podzol, gravel. Natural ground does not: grass, stone, sand, snow, ice, ore, and the wool and terracotta that stand in
	 * for ore veins on SkyBlock maps. Measured on the Dwarven Mines, a third of the ground beside the routes was dirt or
	 * coarse dirt track and the routes used it for a fifth of their length, walking on the bare stone and ore next to it.
	 */
	public static boolean isPathSurface(BlockState state) {
		return state.is(BlockTags.SLABS) || state.is(BlockTags.STAIRS) || state.is(BlockTags.PLANKS) || state.is(BlockTags.STONE_BRICKS)
			|| state.is(BlockTags.WOOL_CARPETS)
			|| state.is(Blocks.DIRT) || state.is(Blocks.COARSE_DIRT) || state.is(Blocks.DIRT_PATH) || state.is(Blocks.PODZOL) || state.is(Blocks.GRAVEL)
			|| state.is(Blocks.PACKED_MUD) || state.is(Blocks.COBBLESTONE) || state.is(Blocks.MOSSY_COBBLESTONE) || state.is(Blocks.SMOOTH_STONE)
			|| state.is(Blocks.BRICKS) || state.is(Blocks.POLISHED_ANDESITE) || state.is(Blocks.POLISHED_DIORITE) || state.is(Blocks.POLISHED_GRANITE);
	}

	public static boolean isHazard(BlockState state) {
		return state.getFluidState().is(FluidTags.LAVA)
			|| state.is(BlockTags.FIRE)
			|| state.is(Blocks.MAGMA_BLOCK)
			|| state.is(Blocks.CACTUS)
			|| state.is(Blocks.CAMPFIRE)
			|| state.is(Blocks.SOUL_CAMPFIRE)
			|| state.is(Blocks.SWEET_BERRY_BUSH)
			|| state.is(Blocks.WITHER_ROSE)
			|| state.is(Blocks.POWDER_SNOW)
			|| state.is(Blocks.COBWEB)
			|| state.is(Blocks.POINTED_DRIPSTONE);
	}

	/** The standing player's box, just inside its true edges so merely touching a block's face doesn't count as being inside it. */
	private static final double BODY_HALF_WIDTH = 0.299;
	private static final double BODY_HEIGHT = 1.799;

	/**
	 * True when any block the player's body overlaps at this position is a hazard. The whole body counts: mid-jump the head
	 * reaches up to three blocks above the feet and the body spans up to four columns, which is how a jump ends in a cobweb.
	 */
	public static boolean bodyTouchesHazard(Level level, double x, double y, double z) {
		return bodyTouchesHazard(level, x, y, z, 0.0);
	}

	/**
	 * The same, with the body widened by a margin on every side. Predictions drift a few tenths of a block over a long fall, so
	 * judging a planned move by the true body size lets a landing that only just misses lava turn into one that doesn't.
	 */
	public static boolean bodyTouchesHazard(Level level, double x, double y, double z, double margin) {
		double half = BODY_HALF_WIDTH + margin;
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		for (int bx = (int) Math.floor(x - half); bx <= (int) Math.floor(x + half); bx++) {
			for (int bz = (int) Math.floor(z - half); bz <= (int) Math.floor(z + half); bz++) {
				for (int by = (int) Math.floor(y); by <= (int) Math.floor(y + BODY_HEIGHT); by++) {
					if (isHazard(level.getBlockState(cursor.set(bx, by, bz)))) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/** Exact feet height for a player standing in block column (x, z) with feet in block y, or NaN if they can't. */
	public double standHeight(int x, int y, int z) {
		Cell here = cell(x, y, z);
		if (!here.loaded() || here.hazard()) {
			return Double.NaN;
		}
		if (here.climbable()) {
			return y;
		}
		if (here.water() && here.empty()) {
			// Surface swimming only: the route never plans to go fully underwater.
			return cell(x, y + 1, z).water() && cell(x, y + 2, z).water() ? Double.NaN : y;
		}
		if (!here.empty()) {
			return here.minY() <= 0.01F && here.maxY() <= 0.6F ? y + here.maxY() : Double.NaN;
		}
		Cell below = cell(x, y - 1, z);
		// Mud, soul sand, farmland and dirt paths stop short of a full block, and the player's feet sink into the top of that
		// block, so anything from half height up counts as the floor here. Lower than that is handled as a step in its own cell.
		if (!below.loaded() || below.hazard() || below.water() && below.empty() || below.empty() || below.maxY() <= SLAB_HEIGHT) {
			return Double.NaN;
		}
		return y - 1 + below.maxY();
	}

	/** True when a box of this height starting at fromY fits in the column with nothing dangerous inside it. */
	public boolean clear(int x, int z, double fromY, double height) {
		double top = fromY + height;
		int first = (int) Math.floor(fromY + EPS);
		// Fences, walls and closed gates stand 1.5 high, so the block below can reach up into the space being checked.
		Cell under = cell(x, first - 1, z);
		if (under.loaded() && !under.empty() && !under.climbable() && first - 1 + under.maxY() > fromY + EPS) {
			return false;
		}
		for (int y = first; y < top - EPS; y++) {
			Cell cell = cell(x, y, z);
			if (!cell.loaded() || cell.hazard()) {
				return false;
			}
			if (!cell.empty() && !cell.climbable() && y + cell.minY() < top - EPS && y + cell.maxY() > fromY + EPS) {
				return false;
			}
		}
		return true;
	}

	public boolean fits(int x, int z, double fromY) {
		return clear(x, z, fromY, playerHeight);
	}

	/**
	 * Whether a player with feet in block y of this column is on a built surface: at least a third of the ground under
	 * them and the eight columns round them is path material (isPathSurface).
	 *
	 * Judged by area, not block by block, because built floors are patterns. A hall floor in the Dwarven Mines is stone
	 * brick set with plain stone; taken a block at a time the stone tiles counted as rough ground, and a route across the
	 * flat open floor bent from tile to tile to keep off them. By area the whole floor is one surface, a stray stone block
	 * in a track is part of the track, and one brick in a field of stone is not a road.
	 */
	public boolean pathArea(int x, int y, int z) {
		long key = BlockPos.asLong(x, y, z);
		byte known = pathAreas.get(key);
		if (known != 0) {
			return known > 0;
		}
		int built = 0;
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if (floorCell(x + dx, y, z + dz).path()) {
					built++;
				}
			}
		}
		boolean area = built >= 3;
		pathAreas.put(key, (byte) (area ? 1 : -1));
		return area;
	}

	/** The block whose surface carries a player with feet in block y of this column. */
	public Cell floorCell(int x, int y, int z) {
		Cell here = cell(x, y, z);
		return !here.empty() || here.water() ? here : cell(x, y - 1, z);
	}

	/**
	 * exp/quality: ticks a route pays for coming to a place hemmed in at head height (PATHWALKER_CONFINE_TICKS, 0 for none).
	 * A 1-wide shaft or corridor is where the walker runs into walls, gets hung on vines and loses its speed (ng4-long's
	 * Galatea long-13: down a vine shaft through mushroom blocks, wall 19% of the leg), and a way out in the open is
	 * worth some distance. Charged by closedIn, in both the route search and the field.
	 */
	public static final double CONFINE_TICKS = envDouble("PATHWALKER_CONFINE_TICKS", 4.0);
	/**
	 * exp/quality: climbing (ladders and vines, up and down, and moving through a climbable cell) costs both planners this
	 * many times its time (PATHWALKER_CLIMB_FACTOR, 1 for the time alone). The user (2026-12-09): routes shouldn't go for
	 * climbing, it is super slow. At 8.5 ticks a block up it is already a ninth of a sprint, and in the game runs it is where
	 * the walker loses most (the vine shaft by Galatea's Lake Dock, the jungle trunk on long-02); at 3 a ten-block climb is
	 * taken only where the way round is more than some 60 blocks longer.
	 */
	public static final double CLIMB_FACTOR = Math.max(1.0, envDouble("PATHWALKER_CLIMB_FACTOR", 3.0));
	private final it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap closedInCache = new it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap();
	/**
	 * H7: ticks a route pays for a place beside a wall where there is a freer place next to it (PathWalkerConfig
	 * humanWalking and wallDistance, set at each trip's start; PATHWALKER_WALL_TICKS for a test; 0 for none). The user,
	 * 2026-12-11, of the walker with only its steering keeping off walls (H1): "it's still perfect route and hugging the
	 * wall". The route and the guidance were still the quickest way, which runs along the inside wall of every bend, and
	 * the steering was pulled back to it. Charged in the route search and both fields, like closedIn. Not charged where
	 * every place around is beside a wall too (a passage one or two wide): there is no better place to be, and a charge
	 * on every step would only make the search wander.
	 */
	public static final double WALL_TICKS_SET = envDouble("PATHWALKER_WALL_TICKS", -1.0);
	public static volatile double WALL_TICKS = WALL_TICKS_SET >= 0.0 ? WALL_TICKS_SET : 2.0;
	/**
	 * The charge as a share of a block's walking time, at a wall distance of 1 (PATHWALKER_WALL_SHARE): 0.95, which with
	 * the God Potion is the 2 ticks the tours were walked at (h8n-tours-rt: 44 of 44, 3.0% of moving ground ticks within
	 * half a block of a wall for 14.4%, 837.8 s for 826.1). At 0.4 (h10-two) two worlds took the same time as at 2 ticks,
	 * 431.1 s for 430.9, and Galatea was walked nearer its walls, 7.7% for 3.8%: the lower charge bought nothing.
	 */
	public static final double WALL_SHARE = envDouble("PATHWALKER_WALL_SHARE", 0.95);
	private final it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap besideWallCache = new it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap();

	/** closedIn, and with it the share of CONFINE_TICKS that WALL_TICKS comes to where the place is beside a wall with room to be off it. */
	public float hemmedIn(int x, int z, double floorY) {
		float closed = closedIn(x, z, floorY);
		double wall = WALL_TICKS;
		if (wall <= 0.0 || CONFINE_TICKS <= 0.0) {
			return closed;
		}
		return closed + (float) (wall / CONFINE_TICKS) * besideWall(x, z, floorY);
	}

	/** 1 where a wall stands in one of the 8 columns round the place and one of the others is ground with no wall round it; else 0. */
	public float besideWall(int x, int z, double floorY) {
		long key = BlockPos.asLong(x, (int) Math.round(floorY * 2.0), z);
		float known = besideWallCache.getOrDefault(key, -1.0F);
		if (known >= 0.0F) {
			return known;
		}
		float beside = 0.0F;
		if (wallAround(x, z, floorY)) {
			int y = (int) Math.floor(floorY - 0.01);
			search:
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					if ((dx != 0 || dz != 0) && headRoom(x + dx, z + dz, floorY) && (!cell(x + dx, y, z + dz).empty() || !cell(x + dx, y - 1, z + dz).empty())
						&& !wallAround(x + dx, z + dz, floorY)) {
						beside = 1.0F;
						break search;
					}
				}
			}
		}
		besideWallCache.put(key, beside);
		return beside;
	}

	private boolean wallAround(int x, int z, double floorY) {
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if ((dx != 0 || dz != 0) && !headRoom(x + dx, z + dz, floorY)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * How closed in a place is, from 0 (4 or more of the 8 neighbouring columns open at head height) to 1 (none open): 3
	 * open 0.15, 2 open 0.4 (a corridor a block wide), 1 open 0.75 (a dead end or a shaft's mouth). Head height is the
	 * band from a block over the floor to the top of the body, so a step or a stair beside the place doesn't close it in,
	 * a wall does. Climbable cells and unloaded columns count as open (vines are passed through; the unknown isn't a wall).
	 */
	public float closedIn(int x, int z, double floorY) {
		long key = BlockPos.asLong(x, (int) Math.round(floorY * 2.0), z);
		float known = closedInCache.getOrDefault(key, -1.0F);
		if (known >= 0.0F) {
			return known;
		}
		int open = 0;
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if ((dx != 0 || dz != 0) && headRoom(x + dx, z + dz, floorY)) {
					open++;
				}
			}
		}
		float closed = open >= 4 ? 0.0F : open == 3 ? 0.15F : open == 2 ? 0.4F : open == 1 ? 0.75F : 1.0F;
		closedInCache.put(key, closed);
		return closed;
	}

	private boolean headRoom(int x, int z, double floorY) {
		double from = floorY + 1.0, top = floorY + playerHeight;
		for (int y = (int) Math.floor(from + EPS); y < top - EPS; y++) {
			Cell cell = cell(x, y, z);
			if (!cell.loaded()) {
				return true;
			}
			if (!cell.empty() && !cell.climbable() && y + cell.minY() < top - EPS && y + cell.maxY() > from + EPS) {
				return false;
			}
		}
		return true;
	}

	/** exp/quality: climbable cells a body's feet pass falling in this column from fromY down to toY (a vine catches a fall). */
	public int climbableCells(int x, int z, double toY, double fromY) {
		int cells = 0;
		for (int y = (int) Math.floor(toY + EPS); y < fromY - EPS; y++) {
			if (cell(x, y, z).climbable()) {
				cells++;
			}
		}
		return cells;
	}

	private static double envDouble(String name, double fallback) {
		String v = System.getenv(name);
		if (v == null || v.isBlank()) {
			return fallback;
		}
		try {
			return Double.parseDouble(v.trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	public boolean hazardNear(int x, int y, int z) {
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if (dx == 0 && dz == 0) {
					continue;
				}
				if (isLoadedHazard(x + dx, y, z + dz) || isLoadedHazard(x + dx, y - 1, z + dz) || isLoadedHazard(x + dx, y + 1, z + dz)) {
					return true;
				}
			}
		}
		return false;
	}

	private boolean isLoadedHazard(int x, int y, int z) {
		Cell cell = cell(x, y, z);
		return cell.loaded() && cell.hazard();
	}
}
