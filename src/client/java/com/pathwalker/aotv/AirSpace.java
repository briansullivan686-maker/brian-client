package com.pathwalker.aotv;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * Open space, taken in cubes of CELL blocks: a cube is open only when every block in it is clear, so whatever fits
 * through open cubes has room to spare. This is what every search of the air reads, so they all mean the same thing by
 * "open": the route search, which weighs teleporting against walking (navigation/AStarPathfinder), and the pilot's own
 * search for the line to fly (AirPathfinder).
 *
 * A cube is read once and remembered. A search moving in 26 directions asks about the same neighbours again and again (a
 * corner move asks about seven cubes, six of which other moves ask about too), and each asking was a lookup in a big
 * table: some 280 for every cube a search took, which was most of its time. lookFrom/canMove keep the 27 cubes round the
 * one being looked at in a small array instead.
 */
public final class AirSpace {
	public static final int CELL = 3;
	public static final byte OPEN = 1;
	public static final byte SOLID = 2;
	public static final byte UNLOADED = 3;
	/** What a cube costs beyond its length: with something solid in the cube below it, in the one below that, and in each cube beside it. */
	private static final double ON_THE_GROUND_COST = 1.2;
	private static final double NEAR_THE_GROUND_COST = 0.45;
	private static final double BESIDE_SOMETHING_COST = 0.2;

	private final Level level;
	private final Long2ByteOpenHashMap cells = new Long2ByteOpenHashMap();
	private final BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
	private final byte[] around = new byte[27];
	private int fromX;
	private int fromY;
	private int fromZ;
	/** The chunk the last block was read from: a cube's 27 blocks lie in one chunk, or two. Forgotten between ticks. */
	private LevelChunk chunk;
	private int chunkX;
	private int chunkZ;
	private boolean reachedUnloaded;

	public AirSpace(Level level) {
		this.level = level;
	}

	/** Whether a read ran into world that isn't loaded yet. */
	public boolean reachedUnloaded() {
		return reachedUnloaded;
	}

	/** Call before reading in a new tick: chunks come and go between ticks, and one held on to might have gone. */
	public void beginTick() {
		chunk = null;
	}

	public boolean isOpen(int x, int y, int z) {
		return cell(x, y, z) == OPEN;
	}

	/** Whether the cube this block position lies in is open. */
	public boolean isOpenAt(double x, double y, double z) {
		return cell(Math.floorDiv((int) Math.floor(x), CELL), Math.floorDiv((int) Math.floor(y), CELL), Math.floorDiv((int) Math.floor(z), CELL)) == OPEN;
	}

	/** The cube a place lies in, as one number. */
	public static long keyAt(double x, double y, double z) {
		return BlockPos.asLong(Math.floorDiv((int) Math.floor(x), CELL), Math.floorDiv((int) Math.floor(y), CELL), Math.floorDiv((int) Math.floor(z), CELL));
	}

	/** Whether a cube is open (every block in it clear, no liquid), has something in it, or lies in world that isn't loaded. */
	public byte cell(int x, int y, int z) {
		long key = BlockPos.asLong(x, y, z);
		byte known = cells.get(key);
		if (known != 0) {
			return known;
		}
		byte state = read(x, y, z);
		cells.put(key, state);
		return state;
	}

	/** Moves are asked about from this cube until the next call. */
	public void lookFrom(int x, int y, int z) {
		fromX = x;
		fromY = y;
		fromZ = z;
		Arrays.fill(around, (byte) 0);
	}

	/**
	 * A move from the cube given to lookFrom is allowed when the cube it goes to is open and so is every cube it passes on
	 * a diagonal, so no corner is cut through anything solid.
	 */
	public boolean canMove(int dx, int dy, int dz) {
		for (int ax = 0; ax <= Math.abs(dx); ax++) {
			for (int ay = 0; ay <= Math.abs(dy); ay++) {
				for (int az = 0; az <= Math.abs(dz); az++) {
					if (ax == 0 && ay == 0 && az == 0) {
						continue;
					}
					if (!isOpenAround(ax * dx, ay * dy, az * dz)) {
						return false;
					}
				}
			}
		}
		return true;
	}

	/** Read when first asked about, and then remembered until lookFrom moves on. */
	private boolean isOpenAround(int dx, int dy, int dz) {
		int index = (dx + 1) * 9 + (dy + 1) * 3 + dz + 1;
		byte known = around[index];
		if (known == 0) {
			known = cell(fromX + dx, fromY + dy, fromZ + dz);
			around[index] = known;
		}
		return known == OPEN;
	}

	/**
	 * How much more than its length a cube costs to fly through, as a share of it: flying is priced up along the ground
	 * and beside walls, which is what puts a way through the air up in the air.
	 */
	public double surcharge(int x, int y, int z) {
		double extra = 0.0;
		if (cell(x, y - 1, z) != OPEN) {
			extra += ON_THE_GROUND_COST;
		} else if (cell(x, y - 2, z) != OPEN) {
			extra += NEAR_THE_GROUND_COST;
		}
		if (cell(x + 1, y, z) != OPEN) {
			extra += BESIDE_SOMETHING_COST;
		}
		if (cell(x - 1, y, z) != OPEN) {
			extra += BESIDE_SOMETHING_COST;
		}
		if (cell(x, y, z + 1) != OPEN) {
			extra += BESIDE_SOMETHING_COST;
		}
		if (cell(x, y, z - 1) != OPEN) {
			extra += BESIDE_SOMETHING_COST;
		}
		return extra;
	}

	/**
	 * The nearest open cube to a place on the ground: the one it is in, or failing that the ones above it (this many at
	 * most) and around those.
	 */
	public int[] openCellNear(int blockX, int blockY, int blockZ, int reachUp) {
		int x = Math.floorDiv(blockX, CELL);
		int y = Math.floorDiv(blockY, CELL);
		int z = Math.floorDiv(blockZ, CELL);
		for (int up = 0; up <= reachUp; up++) {
			for (int ring = 0; ring <= 1; ring++) {
				for (int dx = -ring; dx <= ring; dx++) {
					for (int dz = -ring; dz <= ring; dz++) {
						if (Math.max(Math.abs(dx), Math.abs(dz)) == ring && cell(x + dx, y + up, z + dz) == OPEN) {
							return new int[] {x + dx, y + up, z + dz};
						}
					}
				}
			}
		}
		return null;
	}

	private byte read(int x, int y, int z) {
		int bx = x * CELL;
		int by = y * CELL;
		int bz = z * CELL;
		if (level.isOutsideBuildHeight(by) || level.isOutsideBuildHeight(by + CELL - 1)) {
			return SOLID;
		}
		if (!level.getChunkSource().hasChunk(bx >> 4, bz >> 4) || !level.getChunkSource().hasChunk((bx + CELL - 1) >> 4, (bz + CELL - 1) >> 4)) {
			reachedUnloaded = true;
			return UNLOADED;
		}
		for (int dx = 0; dx < CELL; dx++) {
			for (int dy = 0; dy < CELL; dy++) {
				for (int dz = 0; dz < CELL; dz++) {
					probe.set(bx + dx, by + dy, bz + dz);
					int cx = probe.getX() >> 4;
					int cz = probe.getZ() >> 4;
					if (chunk == null || chunkX != cx || chunkZ != cz) {
						chunk = level.getChunk(cx, cz);
						chunkX = cx;
						chunkZ = cz;
					}
					BlockState block = chunk.getBlockState(probe);
					if (block.isAir()) {
						continue;
					}
					if (!block.getCollisionShape(level, probe).isEmpty() || !block.getFluidState().isEmpty()) {
						return SOLID;
					}
				}
			}
		}
		return OPEN;
	}
}
