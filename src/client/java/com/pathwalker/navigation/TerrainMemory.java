package com.pathwalker.navigation;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import com.pathwalker.testing.TripLog;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;

/**
 * M1: the terrain the client has been sent, kept after it unloads and from one visit to the next.
 *
 * A route toward a destination that is not loaded is a guess: the cheapest way to the edge of what is loaded (F1). Where the
 * guess is wrong the player turns round when the world that shows it loads, and with a short view that is most long trips
 * (f7-far6-long-rt, deb8100: Dwarven long 02, 06, Galatea long 02, 06). The only way not to guess is to know: every chunk
 * the client receives is copied here as it loads and again as it unloads, WorldScanner reads a chunk that is not loaded from
 * here, and so the route search, the explorer and the guidance fields plan through everything that has ever been seen.
 *
 * Kept on disk by map, not by server or world name: islands of one server share their coordinates, and nothing the client
 * is told names the island. A map is recognised by its content: each chunk has a signature (the top block of 16 columns),
 * the first chunks a level loads are compared with the saved maps' signatures at the same places, and the map most of them
 * agree with is this level's. None agreeing, the level is a new map.
 *
 * What it cannot do: a place no visit has ever seen is still unknown, and the way toward it is still a guess.
 */
public final class TerrainMemory {
	public static final boolean ON = !"0".equals(System.getenv("PATHWALKER_TERRAIN_MEMORY"));
	private static final int MAGIC = 0x5057544D;
	private static final int VERSION = 1;
	/** Signature columns to a chunk, and how many must agree for two chunks to be the same place. */
	private static final int SIGNATURE = 16;
	private static final int SIGNATURE_AGREE = 12;
	/** Chunks compared before a level is called a new map, and the chunks a saved map must agree on to be this level's. */
	private static final int DECIDE_CHUNKS = 48;
	private static final int MATCH_CHUNKS = 6;
	/** Maps kept on disk (the least recently used go first) and chunks kept in memory (the farthest go first). */
	private static final int MAX_MAPS = 24;
	private static final int MAX_CHUNKS = 24000;
	private static final int SAVE_TICKS = 20 * Math.max(5, Integer.getInteger("pathwalker.terrainSaveSeconds", envInt("PATHWALKER_TERRAIN_SAVE_SECONDS", 120)));
	private static final BlockState AIR = Blocks.AIR.defaultBlockState();
	private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "PathWalker terrain memory");
		t.setDaemon(true);
		t.setPriority(Thread.MIN_PRIORITY);
		return t;
	});

	/** One 16 by 16 by 16 section: the game's own container copied, or a palette and indices read from disk. */
	private static final class Section {
		final PalettedContainer<BlockState> states;
		final BlockState[] palette;
		final byte[] bytes;
		final short[] shorts;

		Section(PalettedContainer<BlockState> states) {
			this.states = states;
			this.palette = null;
			this.bytes = null;
			this.shorts = null;
		}

		Section(BlockState[] palette, byte[] bytes, short[] shorts) {
			this.states = null;
			this.palette = palette;
			this.bytes = bytes;
			this.shorts = shorts;
		}

		BlockState get(int x, int y, int z) {
			if (states != null) {
				return states.get(x, y, z);
			}
			if (palette.length == 1) {
				return palette[0];
			}
			int i = y << 8 | z << 4 | x;
			return palette[bytes != null ? bytes[i] & 0xFF : shorts[i] & 0xFFFF];
		}
	}

	private record Remembered(int chunkX, int chunkZ, int minSectionY, Section[] sections, int[] signature) {
		BlockState state(int x, int y, int z) {
			int index = (y >> 4) - minSectionY;
			if (index < 0 || index >= sections.length || sections[index] == null) {
				return AIR;
			}
			return sections[index].get(x & 15, y & 15, z & 15);
		}
	}

	/** A saved map's signatures: enough to recognise it without reading its chunks. */
	private record Index(String id, String dimension, Map<Long, int[]> signatures) {
	}

	private static volatile Level bound;
	private static volatile ConcurrentHashMap<Long, Remembered> chunks = new ConcurrentHashMap<>();
	private static Path folder;
	private static String dimension = "";
	/** The map this level is, once decided: a saved one or a new one. Null while the first chunks are compared. */
	private static volatile String mapId;
	/** False while a saved map's chunks are being read: nothing is saved over it until they are in. */
	private static volatile boolean mapRead = true;
	private static volatile List<Index> indexes;
	private static final List<Remembered> undecided = new ArrayList<>();
	private static volatile boolean dirty;
	private static int ticks;
	private static int lastChunkX, lastChunkZ;
	private static final Map<Block, Integer> blockHashes = new java.util.IdentityHashMap<>();

	/** Notes for the trip log, written on the client thread (the log is not for other threads). */
	private static final java.util.concurrent.ConcurrentLinkedQueue<Object[]> notes = new java.util.concurrent.ConcurrentLinkedQueue<>();

	private TerrainMemory() {
	}

	private static void note(Object... details) {
		notes.add(details);
	}

	private static int envInt(String name, int otherwise) {
		try {
			String value = System.getenv(name);
			return value == null || value.isBlank() ? otherwise : Integer.parseInt(value.trim());
		} catch (NumberFormatException e) {
			return otherwise;
		}
	}

	/** Where the maps are kept: PATHWALKER_TERRAIN_DIR, else this folder (the game folder's pathwalker-terrain). */
	public static void init(Path defaultFolder) {
		String dir = System.getenv("PATHWALKER_TERRAIN_DIR");
		folder = dir != null && !dir.isBlank() ? Path.of(dir.trim()) : defaultFolder;
	}

	/** True where this chunk of the level is remembered (whether or not it is loaded now). */
	public static boolean has(Level level, int chunkX, int chunkZ) {
		return ON && level == bound && chunks.containsKey(AStarPathfinder.chunkKey(chunkX, chunkZ));
	}

	/** The block remembered at (x, y, z), or null where the chunk is not remembered. */
	public static BlockState state(Level level, int x, int y, int z) {
		if (!ON || level != bound) {
			return null;
		}
		Remembered chunk = chunks.get(AStarPathfinder.chunkKey(x >> 4, z >> 4));
		return chunk == null ? null : chunk.state(x, y, z);
	}

	public static int size() {
		return chunks.size();
	}

	public static String describe() {
		return ON ? chunks.size() + " chunks, map " + (mapId == null ? "undecided" : mapId) + (mapRead ? "" : " (reading)") : "off";
	}

	/** A chunk has been received: it is copied, and while the level's map is undecided, compared with the saved ones. */
	public static void onChunkLoad(Level level, LevelChunk chunk) {
		if (!ON || folder == null) {
			return;
		}
		Remembered copy = remember(level, chunk);
		if (mapId == null) {
			undecided.add(copy);
			if (undecided.size() % 8 == 0) {
				decide();
			}
		}
	}

	/** A chunk is about to go: copied again, as it is now. */
	public static void onChunkUnload(Level level, LevelChunk chunk) {
		if (ON && folder != null) {
			remember(level, chunk);
		}
	}

	private static Remembered remember(Level level, LevelChunk chunk) {
		if (level != bound) {
			changeLevel(level);
		}
		LevelChunkSection[] live = chunk.getSections();
		Section[] sections = new Section[live.length];
		for (int i = 0; i < live.length; i++) {
			if (live[i] != null && !live[i].hasOnlyAir()) {
				sections[i] = new Section(live[i].getStates().copy());
			}
		}
		Remembered copy = new Remembered(chunk.getPos().x(), chunk.getPos().z(), chunk.getMinSectionY(), sections, null);
		copy = new Remembered(copy.chunkX, copy.chunkZ, copy.minSectionY, sections, signature(copy));
		chunks.put(AStarPathfinder.chunkKey(copy.chunkX, copy.chunkZ), copy);
		lastChunkX = copy.chunkX;
		lastChunkZ = copy.chunkZ;
		dirty = true;
		return copy;
	}

	/** Each client tick: saves what has changed every so often, so a game that is killed loses little. */
	public static void tick() {
		if (!ON || folder == null || bound == null) {
			return;
		}
		for (Object[] details = notes.poll(); details != null; details = notes.poll()) {
			TripLog.event("terrain-memory", details);
		}
		if (++ticks % SAVE_TICKS == 0) {
			save(false);
		}
	}

	/** The game is closing: what is remembered is written before it goes. */
	public static void onStop() {
		if (ON && folder != null && bound != null) {
			save(true);
		}
	}

	private static void changeLevel(Level level) {
		save(false);
		bound = level;
		chunks = new ConcurrentHashMap<>();
		dimension = level.dimension().toString();
		mapId = null;
		mapRead = true;
		undecided.clear();
		dirty = false;
		indexes = null;
		Path dir = folder;
		IO.execute(() -> indexes = readIndexes(dir));
	}

	/** The top block of 16 columns: its height and what it is. The same place gives the same numbers on any visit. */
	private static int[] signature(Remembered chunk) {
		int[] signature = new int[SIGNATURE];
		for (int i = 0; i < SIGNATURE; i++) {
			int x = 2 + 4 * (i & 3), z = 2 + 4 * (i >> 2);
			column:
			for (int s = chunk.sections.length - 1; s >= 0; s--) {
				Section section = chunk.sections[s];
				if (section == null) {
					continue;
				}
				for (int y = 15; y >= 0; y--) {
					BlockState state = section.get(x, y, z);
					if (!state.isAir()) {
						signature[i] = ((chunk.minSectionY + s) * 16 + y) * 131 + blockHash(state.getBlock());
						break column;
					}
				}
			}
		}
		return signature;
	}

	private static int blockHash(Block block) {
		synchronized (blockHashes) {
			return blockHashes.computeIfAbsent(block, b -> BuiltInRegistries.BLOCK.getKey(b).toString().hashCode());
		}
	}

	private static boolean same(int[] a, int[] b) {
		int agree = 0;
		for (int i = 0; i < SIGNATURE; i++) {
			if (a[i] == b[i]) {
				agree++;
			}
		}
		return agree >= SIGNATURE_AGREE;
	}

	/** Which saved map this level is, from the chunks received so far; a new one when enough have come and none agrees. */
	private static void decide() {
		List<Index> saved = indexes;
		if (saved == null) {
			return;
		}
		Index best = null;
		int bestAgree = 0;
		for (Index index : saved) {
			if (!index.dimension.equals(dimension)) {
				continue;
			}
			int agree = 0, differ = 0;
			for (Remembered chunk : undecided) {
				int[] signature = index.signatures.get(AStarPathfinder.chunkKey(chunk.chunkX, chunk.chunkZ));
				if (signature != null) {
					if (same(signature, chunk.signature)) {
						agree++;
					} else {
						differ++;
					}
				}
			}
			if (agree >= MATCH_CHUNKS && agree >= 3 * differ && agree > bestAgree) {
				best = index;
				bestAgree = agree;
			}
		}
		if (best != null) {
			String id = best.id;
			mapRead = false;
			mapId = id;
			undecided.clear();
			ConcurrentHashMap<Long, Remembered> into = chunks;
			Path dir = folder;
			IO.execute(() -> {
				int read = readMap(dir, id, into);
				mapRead = true;
				note("map", id, "read", read, "chunks", into.size());
			});
		} else if (undecided.size() >= DECIDE_CHUNKS) {
			mapId = Long.toHexString(System.nanoTime() ^ (long) undecided.get(0).signature[0] << 32 ^ undecided.size());
			undecided.clear();
			note("map", mapId, "read", 0, "chunks", chunks.size(), "new", true);
		}
	}

	private static void save(boolean wait) {
		String id = mapId;
		if (id == null || !mapRead || !dirty || chunks.isEmpty()) {
			return;
		}
		dirty = false;
		ConcurrentHashMap<Long, Remembered> from = chunks;
		String dim = dimension;
		Path dir = folder;
		int centreX = lastChunkX, centreZ = lastChunkZ;
		Runnable job = () -> {
			try {
				trim(from, centreX, centreZ);
				writeMap(dir, id, dim, from);
				prune(dir);
			} catch (IOException | RuntimeException e) {
				note("error", String.valueOf(e));
			}
		};
		if (wait) {
			try {
				IO.submit(job).get(20, java.util.concurrent.TimeUnit.SECONDS);
			} catch (Exception e) {
				// The game is closing: what was saved before stands.
			}
		} else {
			IO.execute(job);
		}
	}

	private static void trim(ConcurrentHashMap<Long, Remembered> map, int centreX, int centreZ) {
		if (map.size() <= MAX_CHUNKS) {
			return;
		}
		List<Remembered> all = new ArrayList<>(map.values());
		all.sort((a, b) -> Long.compare(distance(b, centreX, centreZ), distance(a, centreX, centreZ)));
		for (int i = 0; i < all.size() && map.size() > MAX_CHUNKS * 9 / 10; i++) {
			map.remove(AStarPathfinder.chunkKey(all.get(i).chunkX, all.get(i).chunkZ));
		}
	}

	private static long distance(Remembered chunk, int x, int z) {
		long dx = chunk.chunkX - x, dz = chunk.chunkZ - z;
		return dx * dx + dz * dz;
	}

	private static void writeMap(Path dir, String id, String dim, ConcurrentHashMap<Long, Remembered> map) throws IOException {
		Files.createDirectories(dir);
		List<Remembered> all = new ArrayList<>(map.values());
		Reference2IntOpenHashMap<BlockState> ids = new Reference2IntOpenHashMap<>();
		ids.defaultReturnValue(-1);
		List<String> names = new ArrayList<>();
		ByteArrayOutputStream bodyBytes = new ByteArrayOutputStream(1 << 20);
		short[] indices = new short[4096];
		Reference2IntOpenHashMap<BlockState> local = new Reference2IntOpenHashMap<>();
		local.defaultReturnValue(-1);
		List<BlockState> localStates = new ArrayList<>();
		try (DataOutputStream body = new DataOutputStream(new GZIPOutputStream(bodyBytes, 1 << 16))) {
			body.writeInt(all.size());
			for (Remembered chunk : all) {
				body.writeInt(chunk.chunkX);
				body.writeInt(chunk.chunkZ);
				body.writeInt(chunk.minSectionY);
				body.writeInt(chunk.sections.length);
				for (int value : chunk.signature) {
					body.writeInt(value);
				}
				for (Section section : chunk.sections) {
					if (section == null) {
						body.writeShort(0);
						continue;
					}
					local.clear();
					localStates.clear();
					for (int y = 0; y < 16; y++) {
						for (int z = 0; z < 16; z++) {
							for (int x = 0; x < 16; x++) {
								BlockState state = section.get(x, y, z);
								int at = local.getInt(state);
								if (at < 0) {
									at = localStates.size();
									local.put(state, at);
									localStates.add(state);
								}
								indices[y << 8 | z << 4 | x] = (short) at;
							}
						}
					}
					body.writeShort(localStates.size());
					for (BlockState state : localStates) {
						int global = ids.getInt(state);
						if (global < 0) {
							global = names.size();
							ids.put(state, global);
							names.add(BlockStateParser.serialize(state));
						}
						body.writeInt(global);
					}
					if (localStates.size() > 256) {
						for (short index : indices) {
							body.writeShort(index);
						}
					} else if (localStates.size() > 1) {
						for (short index : indices) {
							body.writeByte(index);
						}
					}
				}
			}
		}
		Path temp = dir.resolve(id + ".map.tmp");
		try (OutputStream out = Files.newOutputStream(temp)) {
			GZIPOutputStream zip = new GZIPOutputStream(out);
			DataOutputStream head = new DataOutputStream(zip);
			head.writeInt(MAGIC);
			head.writeInt(VERSION);
			head.writeUTF(dim);
			head.writeInt(names.size());
			for (String name : names) {
				head.writeUTF(name);
			}
			head.flush();
			zip.finish();
			bodyBytes.writeTo(out);
		}
		Path tempIndex = dir.resolve(id + ".idx.tmp");
		try (DataOutputStream index = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(tempIndex)))) {
			index.writeInt(MAGIC);
			index.writeInt(VERSION);
			index.writeUTF(dim);
			index.writeInt(all.size());
			for (Remembered chunk : all) {
				index.writeInt(chunk.chunkX);
				index.writeInt(chunk.chunkZ);
				for (int value : chunk.signature) {
					index.writeInt(value);
				}
			}
		}
		Files.move(temp, dir.resolve(id + ".map"), StandardCopyOption.REPLACE_EXISTING);
		Files.move(tempIndex, dir.resolve(id + ".idx"), StandardCopyOption.REPLACE_EXISTING);
	}

	private static List<Index> readIndexes(Path dir) {
		List<Index> found = new ArrayList<>();
		if (dir == null || !Files.isDirectory(dir)) {
			return found;
		}
		try (var files = Files.list(dir)) {
			for (Path file : (Iterable<Path>) files.filter(f -> f.getFileName().toString().endsWith(".idx"))::iterator) {
				try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file))))) {
					if (in.readInt() != MAGIC || in.readInt() != VERSION) {
						continue;
					}
					String dim = in.readUTF();
					int count = in.readInt();
					Map<Long, int[]> signatures = new HashMap<>(count * 2);
					for (int i = 0; i < count; i++) {
						int x = in.readInt(), z = in.readInt();
						int[] signature = new int[SIGNATURE];
						for (int j = 0; j < SIGNATURE; j++) {
							signature[j] = in.readInt();
						}
						signatures.put(AStarPathfinder.chunkKey(x, z), signature);
					}
					String name = file.getFileName().toString();
					found.add(new Index(name.substring(0, name.length() - 4), dim, signatures));
				} catch (IOException | RuntimeException e) {
					// An index that cannot be read is a map that is not recognised: the level becomes a new one.
				}
			}
		} catch (IOException e) {
			// As above.
		}
		return found;
	}

	/** Reads a saved map's chunks into the level's, leaving those this visit has already received. */
	private static int readMap(Path dir, String id, ConcurrentHashMap<Long, Remembered> into) {
		Path file = dir.resolve(id + ".map");
		int read = 0;
		try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file), 1 << 16), 1 << 16))) {
			if (in.readInt() != MAGIC || in.readInt() != VERSION) {
				return 0;
			}
			in.readUTF();
			BlockState[] states = new BlockState[in.readInt()];
			for (int i = 0; i < states.length; i++) {
				states[i] = BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, in.readUTF(), false).blockState();
			}
			int count = in.readInt();
			for (int c = 0; c < count; c++) {
				int x = in.readInt(), z = in.readInt(), minSectionY = in.readInt();
				Section[] sections = new Section[in.readInt()];
				int[] signature = new int[SIGNATURE];
				for (int j = 0; j < SIGNATURE; j++) {
					signature[j] = in.readInt();
				}
				for (int s = 0; s < sections.length; s++) {
					int size = in.readUnsignedShort();
					if (size == 0) {
						continue;
					}
					BlockState[] palette = new BlockState[size];
					for (int p = 0; p < size; p++) {
						palette[p] = states[in.readInt()];
					}
					byte[] bytes = null;
					short[] shorts = null;
					if (size > 256) {
						shorts = new short[4096];
						for (int i = 0; i < 4096; i++) {
							shorts[i] = in.readShort();
						}
					} else if (size > 1) {
						bytes = new byte[4096];
						in.readFully(bytes);
					}
					sections[s] = new Section(palette, bytes, shorts);
				}
				if (into.putIfAbsent(AStarPathfinder.chunkKey(x, z), new Remembered(x, z, minSectionY, sections, signature)) == null) {
					read++;
				}
			}
			try {
				Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
			} catch (IOException e) {
				// Only the order maps are dropped in.
			}
		} catch (Exception e) {
			// A map that cannot be read (another game version's blocks, a file cut short) is learned again from what loads.
			note("error", String.valueOf(e), "read", read);
		}
		return read;
	}

	/** Keeps the MAX_MAPS most recently used maps. */
	private static void prune(Path dir) throws IOException {
		List<Path> maps = new ArrayList<>();
		try (var files = Files.list(dir)) {
			files.filter(f -> f.getFileName().toString().endsWith(".map")).forEach(maps::add);
		}
		if (maps.size() <= MAX_MAPS) {
			return;
		}
		maps.sort((a, b) -> Long.compare(a.toFile().lastModified(), b.toFile().lastModified()));
		for (int i = 0; i < maps.size() - MAX_MAPS; i++) {
			String name = maps.get(i).getFileName().toString();
			Files.deleteIfExists(maps.get(i));
			Files.deleteIfExists(dir.resolve(name.substring(0, name.length() - 4) + ".idx"));
		}
	}
}
