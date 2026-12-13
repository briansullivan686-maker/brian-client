package com.pathwalker.testing;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.navigation.WorldScanner;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import net.minecraft.server.level.ServerLevel;

/**
 * Development only. Surveys an imported map for where a player can stand, without changing anything: it loads the chunks of
 * a box from disk on the server side and lists every standing spot in each column, grouped into 8-block height bands. Spots
 * with a roof overhead count as cave floors, the rest as open ground, which is how the levels of a mine show up. Used before
 * building a multi-level route, so the route is only ever made between floors the map really has.
 */
public final class MapProbe {
	private static final int BAND = 8;
	private static final int SAMPLES_PER_BAND = 6;
	private static final int ROOF_SEARCH = 24;
	private static final int FLOOD_NODES = 4_000_000;

	private MapProbe() {
	}

	/**
	 * spec: "x,y,z,x1,z1,x2,z2". Floods out from a standing spot with the island benchmark's own fair-walking rules (one block
	 * up, up to three down, four directions, inside the box) and reports how many spots it reaches in each height band, with
	 * samples, so it shows which levels of a mine really join up with the start.
	 */
	public static Path flood(ServerLevel level, String spec, Path out) throws IOException {
		String[] p = spec.split(",");
		net.minecraft.core.BlockPos start = new net.minecraft.core.BlockPos(Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim()), Integer.parseInt(p[2].trim()));
		int minX = Math.min(Integer.parseInt(p[3].trim()), Integer.parseInt(p[5].trim()));
		int maxX = Math.max(Integer.parseInt(p[3].trim()), Integer.parseInt(p[5].trim()));
		int minZ = Math.min(Integer.parseInt(p[4].trim()), Integer.parseInt(p[6].trim()));
		int maxZ = Math.max(Integer.parseInt(p[4].trim()), Integer.parseInt(p[6].trim()));
		java.util.ArrayDeque<net.minecraft.core.BlockPos> open = new java.util.ArrayDeque<>();
		java.util.HashSet<net.minecraft.core.BlockPos> seen = new java.util.HashSet<>();
		open.add(start);
		seen.add(start);
		TreeMap<Integer, Integer> counts = new TreeMap<>();
		TreeMap<Integer, List<String>> samples = new TreeMap<>();
		while (!open.isEmpty() && seen.size() < FLOOD_NODES) {
			net.minecraft.core.BlockPos node = open.poll();
			int band = Math.floorDiv(node.getY(), BAND) * BAND;
			int count = counts.merge(band, 1, Integer::sum);
			List<String> list = samples.computeIfAbsent(band, k -> new ArrayList<>());
			if (list.size() < SAMPLES_PER_BAND && (count - 1) % 250 == 0) {
				list.add(node.getX() + " " + node.getY() + " " + node.getZ());
			}
			for (int[] step : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
				for (int dy = 1; dy >= -3; dy--) {
					net.minecraft.core.BlockPos next = node.offset(step[0], dy, step[1]);
					if (next.getX() < minX || next.getX() > maxX || next.getZ() < minZ || next.getZ() > maxZ) {
						break;
					}
					level.getChunk(next.getX() >> 4, next.getZ() >> 4);
					if (dy == 1 && !level.getBlockState(node.above(2)).getCollisionShape(level, node.above(2)).isEmpty()) {
						continue;
					}
					if (IslandBenchmark.isStandable(level, next)) {
						if (seen.add(next)) {
							open.add(next);
						}
						break;
					}
					if (!level.getBlockState(next.above()).getCollisionShape(level, next.above()).isEmpty() && dy <= 0) {
						break;
					}
				}
			}
		}
		List<String> lines = new ArrayList<>();
		lines.add(String.format("flood from %s in box x %d..%d z %d..%d: %d spots reached%s", start.toShortString(), minX, maxX, minZ, maxZ, seen.size(),
			seen.size() >= FLOOD_NODES ? " (stopped at the node limit)" : ""));
		lines.add("band  reached  samples");
		for (var entry : counts.descendingMap().entrySet()) {
			lines.add(String.format("%4d  %7d  %s", entry.getKey(), entry.getValue(), String.join(" | ", samples.getOrDefault(entry.getKey(), List.of()))));
		}
		Files.createDirectories(out.getParent());
		Files.write(out, lines, StandardCharsets.UTF_8);
		PathWalkerClient.LOGGER.info("[probe] wrote {}", out);
		return out;
	}

	/** spec: "x1,z1,x2,z2,step". Writes the report and returns its path. */
	public static Path run(ServerLevel level, String spec, Path out) throws IOException {
		String[] p = spec.split(",");
		int x1 = Integer.parseInt(p[0].trim());
		int z1 = Integer.parseInt(p[1].trim());
		int x2 = Integer.parseInt(p[2].trim());
		int z2 = Integer.parseInt(p[3].trim());
		int step = p.length > 4 ? Integer.parseInt(p[4].trim()) : 2;
		WorldScanner scanner = new WorldScanner(level, 1.8, true);
		TreeMap<Integer, int[]> counts = new TreeMap<>();
		TreeMap<Integer, List<String>> samples = new TreeMap<>();
		int columns = 0;
		int minY = level.getMinY() + 1;
		int maxY = level.getMaxY() - 2;
		for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x += step) {
			for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z += step) {
				level.getChunk(x >> 4, z >> 4);
				columns++;
				for (int y = minY; y <= maxY; y++) {
					double stand = scanner.standHeight(x, y, z);
					if (Double.isNaN(stand) || stand != y && Math.floor(stand) != y || !scanner.fits(x, z, stand)) {
						continue;
					}
					boolean roofed = false;
					for (int up = 2; up <= ROOF_SEARCH && !roofed; up++) {
						roofed = !scanner.cell(x, y + up, z).empty();
					}
					int band = Math.floorDiv(y, BAND) * BAND;
					int[] c = counts.computeIfAbsent(band, k -> new int[2]);
					c[roofed ? 0 : 1]++;
					List<String> list = samples.computeIfAbsent(band, k -> new ArrayList<>());
					if (roofed && list.size() < SAMPLES_PER_BAND && (c[0] - 1) % 400 == 0) {
						list.add(String.format("%d %.1f %d", x, stand, z));
					}
				}
			}
		}
		List<String> lines = new ArrayList<>();
		lines.add(String.format("probe %s step %d: %d columns, y %d to %d", spec, step, columns, minY, maxY));
		lines.add("band  roofed  open  sample roofed spots");
		for (var entry : counts.descendingMap().entrySet()) {
			lines.add(String.format("%4d  %6d  %5d  %s", entry.getKey(), entry.getValue()[0], entry.getValue()[1], String.join(" | ", samples.getOrDefault(entry.getKey(), List.of()))));
		}
		Files.createDirectories(out.getParent());
		Files.write(out, lines, StandardCharsets.UTF_8);
		PathWalkerClient.LOGGER.info("[probe] wrote {}", out);
		return out;
	}

	/**
	 * spec: "trees:x1,z1,x2,z2". A census of the trees in a box, before a foraging test is set up on them: every tree (logs
	 * joined where they touch, corners too) with its wood, how many logs, where its trunk stands and how tall, and the leaves
	 * round it; then a map seen from above, a character a column: T a trunk's foot, l a log, + leaves, . grass or dirt,
	 * p a path, ~ water, # anything else, space for nothing.
	 */
	public static Path trees(ServerLevel level, String spec, Path out) throws IOException {
		String[] p = spec.substring(spec.indexOf(':') + 1).split(",");
		int x1 = Math.min(Integer.parseInt(p[0].trim()), Integer.parseInt(p[2].trim()));
		int x2 = Math.max(Integer.parseInt(p[0].trim()), Integer.parseInt(p[2].trim()));
		int z1 = Math.min(Integer.parseInt(p[1].trim()), Integer.parseInt(p[3].trim()));
		int z2 = Math.max(Integer.parseInt(p[1].trim()), Integer.parseInt(p[3].trim()));
		int minY = level.getMinY();
		int maxY = level.getMaxY();
		java.util.HashMap<Long, String> logs = new java.util.HashMap<>();
		int leaves = 0;
		char[][] map = new char[z2 - z1 + 1][x2 - x1 + 1];
		net.minecraft.core.BlockPos.MutableBlockPos at = new net.minecraft.core.BlockPos.MutableBlockPos();
		for (int x = x1; x <= x2; x++) {
			for (int z = z1; z <= z2; z++) {
				level.getChunk(x >> 4, z >> 4);
				char top = ' ';
				for (int y = maxY; y >= minY; y--) {
					net.minecraft.world.level.block.state.BlockState state = level.getBlockState(at.set(x, y, z));
					if (state.isAir()) {
						continue;
					}
					String name = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
					boolean log = name.endsWith("_log") || name.endsWith("_wood") || name.endsWith("_stem") && !name.contains("melon") && !name.contains("pumpkin");
					if (log) {
						logs.put(at.asLong(), name.replace("stripped_", "").replace("_log", "").replace("_wood", ""));
					}
					if (name.endsWith("_leaves")) {
						leaves++;
					}
					if (top == ' ') {
						top = log ? 'l' : name.endsWith("_leaves") ? '+' : name.equals("grass_block") || name.contains("dirt") || name.equals("podzol") ? '.'
							: name.contains("path") ? 'p' : !state.getFluidState().isEmpty() ? '~' : state.getCollisionShape(level, at).isEmpty() ? ' ' : '#';
						if (top == ' ' && !state.getCollisionShape(level, at).isEmpty()) {
							top = '#';
						}
					}
				}
				map[z - z1][x - x1] = top;
			}
		}
		// Trees: logs joined where they touch.
		java.util.HashSet<Long> left = new java.util.HashSet<>(logs.keySet());
		List<int[]> trees = new ArrayList<>();
		java.util.TreeMap<String, int[]> byWood = new java.util.TreeMap<>();
		List<String> rows = new ArrayList<>();
		while (!left.isEmpty()) {
			long first = left.iterator().next();
			left.remove(first);
			java.util.ArrayDeque<Long> open = new java.util.ArrayDeque<>();
			open.add(first);
			int count = 0, lowY = Integer.MAX_VALUE, highY = Integer.MIN_VALUE;
			java.util.TreeMap<String, Integer> woods = new java.util.TreeMap<>();
			java.util.HashSet<Long> footColumns = new java.util.HashSet<>();
			List<long[]> members = new ArrayList<>();
			while (!open.isEmpty()) {
				long key = open.poll();
				int x = net.minecraft.core.BlockPos.getX(key), y = net.minecraft.core.BlockPos.getY(key), z = net.minecraft.core.BlockPos.getZ(key);
				count++;
				woods.merge(logs.get(key), 1, Integer::sum);
				members.add(new long[] {x, y, z});
				lowY = Math.min(lowY, y);
				highY = Math.max(highY, y);
				for (int dx = -1; dx <= 1; dx++) {
					for (int dy = -1; dy <= 1; dy++) {
						for (int dz = -1; dz <= 1; dz++) {
							long next = net.minecraft.core.BlockPos.asLong(x + dx, y + dy, z + dz);
							if (left.remove(next)) {
								open.add(next);
							}
						}
					}
				}
			}
			int sx = 0, sz = 0, feet = 0;
			for (long[] m : members) {
				if (m[1] == lowY) {
					sx += (int) m[0];
					sz += (int) m[2];
					feet++;
					footColumns.add(net.minecraft.core.BlockPos.asLong((int) m[0], 0, (int) m[2]));
					int mx = (int) m[0] - x1, mz = (int) m[2] - z1;
					map[mz][mx] = 'T';
				}
			}
			String wood = woods.firstKey();
			for (var e : woods.entrySet()) {
				if (e.getValue() > woods.get(wood)) {
					wood = e.getKey();
				}
			}
			net.minecraft.world.level.block.state.BlockState under = level.getBlockState(at.set(sx / feet, lowY - 1, sz / feet));
			int[] w = byWood.computeIfAbsent(wood, k -> new int[3]);
			w[0]++;
			w[1] += count;
			w[2] = Math.max(w[2], count);
			trees.add(new int[] {sx / feet, lowY, sz / feet});
			rows.add(String.format("%-10s %3d logs  foot %d %d %d (%d wide)  %d tall  on %s%s", wood, count, sx / feet, lowY, sz / feet, feet, highY - lowY + 1,
				net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(under.getBlock()).getPath(), woods.size() > 1 ? "  " + woods : ""));
		}
		rows.sort(java.util.Comparator.naturalOrder());
		List<String> lines = new ArrayList<>();
		lines.add(String.format("trees %s: %d trees, %d logs, %d leaves", spec, trees.size(), logs.size(), leaves));
		for (var e : byWood.entrySet()) {
			lines.add(String.format("  %s: %d trees, %d logs, the biggest %d", e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2]));
		}
		lines.add("");
		lines.addAll(rows);
		lines.add("");
		lines.add(String.format("map, x %d..%d left to right, z %d..%d top to bottom", x1, x2, z1, z2));
		for (char[] row : map) {
			lines.add(new String(row));
		}
		Files.createDirectories(out.getParent());
		Files.write(out, lines, StandardCharsets.UTF_8);
		PathWalkerClient.LOGGER.info("[probe] wrote {}", out);
		return out;
	}

	/**
	 * spec: "crops:x1,z1,x2,z2". A census of the crops in a box: for each kind (wheat, carrots, melons, sugar cane and the
	 * rest), how many, how grown, and the fields they make (chunks with any of that kind, joined where they touch), each with
	 * its box, height and how many. Used to find a map's farms before a farming test is set up on them.
	 */
	public static Path crops(ServerLevel level, String spec, Path out) throws IOException {
		String[] p = spec.substring(spec.indexOf(':') + 1).split(",");
		int x1 = Math.min(Integer.parseInt(p[0].trim()), Integer.parseInt(p[2].trim()));
		int x2 = Math.max(Integer.parseInt(p[0].trim()), Integer.parseInt(p[2].trim()));
		int z1 = Math.min(Integer.parseInt(p[1].trim()), Integer.parseInt(p[3].trim()));
		int z2 = Math.max(Integer.parseInt(p[1].trim()), Integer.parseInt(p[3].trim()));
		java.util.Set<String> wanted = java.util.Set.of("wheat", "carrots", "potatoes", "beetroots", "melon", "pumpkin", "sugar_cane", "cactus", "cocoa",
			"nether_wart", "red_mushroom", "brown_mushroom", "farmland", "melon_stem", "pumpkin_stem", "attached_melon_stem", "attached_pumpkin_stem", "sunflower", "wildflowers", "rose_bush", "moonflower");
		// kind -> chunk key -> [count, minY, maxY, sampleX, sampleY, sampleZ]; kind -> age -> count.
		java.util.TreeMap<String, java.util.HashMap<Long, int[]>> chunks = new java.util.TreeMap<>();
		java.util.TreeMap<String, java.util.TreeMap<Integer, Integer>> ages = new java.util.TreeMap<>();
		net.minecraft.core.BlockPos.MutableBlockPos at = new net.minecraft.core.BlockPos.MutableBlockPos();
		for (int cx = x1 >> 4; cx <= x2 >> 4; cx++) {
			for (int cz = z1 >> 4; cz <= z2 >> 4; cz++) {
				net.minecraft.world.level.chunk.LevelChunk chunk = level.getChunk(cx, cz);
				net.minecraft.world.level.chunk.LevelChunkSection[] sections = chunk.getSections();
				for (int si = 0; si < sections.length; si++) {
					if (sections[si].hasOnlyAir()) {
						continue;
					}
					int baseY = level.getSectionYFromSectionIndex(si) << 4;
					for (int dx = 0; dx < 16; dx++) {
						for (int dz = 0; dz < 16; dz++) {
							for (int dy = 0; dy < 16; dy++) {
								net.minecraft.world.level.block.state.BlockState state = sections[si].getBlockState(dx, dy, dz);
								if (state.isAir()) {
									continue;
								}
								String name = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
								if (!wanted.contains(name)) {
									continue;
								}
								int x = (cx << 4) + dx;
								int y = baseY + dy;
								int z = (cz << 4) + dz;
								int[] c = chunks.computeIfAbsent(name, k -> new java.util.HashMap<>()).computeIfAbsent((((long) (cx)) << 32 | ((cz) & 0xffffffffL)), k -> new int[] {0, Integer.MAX_VALUE, Integer.MIN_VALUE, x, y, z});
								c[0]++;
								// The sample: the one nearest the chunk's middle.
								if (Math.abs(dx - 8) + Math.abs(dz - 8) < Math.abs((c[3] & 15) - 8) + Math.abs((c[5] & 15) - 8)) {
									c[3] = x;
									c[4] = y;
									c[5] = z;
								}
								c[1] = Math.min(c[1], y);
								c[2] = Math.max(c[2], y);
								for (var property : state.getProperties()) {
									if (property.getName().equals("age") && property instanceof net.minecraft.world.level.block.state.properties.IntegerProperty age) {
										ages.computeIfAbsent(name, k -> new java.util.TreeMap<>()).merge(state.getValue(age), 1, Integer::sum);
									}
								}
							}
						}
					}
				}
			}
		}
		List<String> lines = new ArrayList<>();
		lines.add("crops " + spec);
		for (var kind : chunks.entrySet()) {
			java.util.HashMap<Long, int[]> map = kind.getValue();
			int total = map.values().stream().mapToInt(c -> c[0]).sum();
			lines.add("");
			lines.add(kind.getKey() + ": " + total + " in " + map.size() + " chunks" + (ages.containsKey(kind.getKey()) ? ", ages " + ages.get(kind.getKey()) : ""));
			// Fields: chunks joined where they touch (8 ways).
			java.util.HashSet<Long> left = new java.util.HashSet<>(map.keySet());
			List<int[]> fields = new ArrayList<>();
			while (!left.isEmpty()) {
				long first = left.iterator().next();
				left.remove(first);
				java.util.ArrayDeque<Long> open = new java.util.ArrayDeque<>();
				open.add(first);
				List<int[]> samples = new ArrayList<>();
				int[] field = {0, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, 0, 0, 0};
				while (!open.isEmpty()) {
					long key = open.poll();
					int[] c = map.get(key);
					int cx = (int) (key >> 32);
					int cz = (int) key;
					field[0] += c[0];
					field[1] = Math.min(field[1], cx << 4);
					field[2] = Math.min(field[2], cz << 4);
					field[3] = Math.max(field[3], (cx << 4) + 15);
					field[4] = Math.max(field[4], (cz << 4) + 15);
					field[5] = Math.min(field[5], c[1]);
					field[6] = Math.max(field[6], c[2]);
					samples.add(new int[] {c[3], c[4], c[5]});
					for (int ox = -1; ox <= 1; ox++) {
						for (int oz = -1; oz <= 1; oz++) {
							long next = (((long) (cx + ox)) << 32 | ((cz + oz) & 0xffffffffL));
							if (left.remove(next)) {
								open.add(next);
							}
						}
					}
				}
				// The field's sample: the chunk sample nearest the middle of its box.
				double mx = (field[1] + field[3]) / 2.0;
				double mz = (field[2] + field[4]) / 2.0;
				samples.sort(java.util.Comparator.comparingDouble(q -> Math.hypot(q[0] - mx, q[2] - mz)));
				field[8] = samples.get(0)[0];
				field[7] = samples.get(0)[1];
				field[9] = samples.get(0)[2];
				fields.add(field);
			}
			fields.sort((a, b) -> b[0] - a[0]);
			for (int[] field : fields.subList(0, Math.min(12, fields.size()))) {
				lines.add(String.format("  %5d in x %d..%d z %d..%d, y %d..%d, one at %d %d %d", field[0], field[1], field[3], field[2], field[4], field[5], field[6], field[8], field[7], field[9]));
			}
		}
		Files.createDirectories(out.getParent());
		Files.write(out, lines, StandardCharsets.UTF_8);
		PathWalkerClient.LOGGER.info("[probe] wrote {}", out);
		return out;
	}
}
