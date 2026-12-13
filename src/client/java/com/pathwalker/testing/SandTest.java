package com.pathwalker.testing;

import com.pathwalker.PathWalkerClient;
import net.minecraft.world.level.block.state.BlockState;
import com.pathwalker.movement.mixin.MouseGrabAccessor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * Development only (PATHWALKER_SAND="x,y,z,seconds"): the Sand Miner on a private copy of a map, with sand made to behave
 * as it does on the Mushroom Desert: a dug sand block turns to sandstone at once and is sand again some seconds later
 * (PATHWALKER_SAND_REGEN ticks, 100 unless set), and nothing else can be dug. The player is given a golden shovel with
 * Efficiency II that never wears out, and the movement a God Potion gives when PATHWALKER_PROFILES says enhanced.
 *
 * <p>Writes benchmark-results/sand-NAME.csv (a row a tick) and a RESULT line to the log.
 */
public final class SandTest {
	private static final int REGEN_TICKS = Integer.parseInt(env("PATHWALKER_SAND_REGEN", "100"));
	/** PATHWALKER_WALK_KIND=farm: the Farming miner on a crop field (grown crops broken, seedlings until they grow back) instead of sand. */
	private static final boolean FARM = "farm".equals(System.getenv("PATHWALKER_WALK_KIND"));
	/**
	 * PATHWALKER_WALK_KIND=forage: trees, as on the Hub's Forest (hypixelskyblock.minecraft.wiki, Forest and Sweep): one log
	 * broken takes the whole tree it is part of (every log joined to it, as a Treecapitator does; SWEEP_MOST is only a guard), and the tree is back whole after the regrow time. Only logs
	 * can be broken. There is no foraging module yet: with PATHWALKER_SAND_DEMO the player chops by hand and is recorded;
	 * without it, the test chops the nearest tree itself every few seconds, to check that trees go and come back.
	 */
	private static final boolean FORAGE = "forage".equals(System.getenv("PATHWALKER_WALK_KIND"));
	/**
	 * The most logs one break takes. The wiki gives Sweep "at most 36" for Forest and Park trees, but the user wants every
	 * log of the tree to go, the way their Treecapitator takes it (2026-12-12): this only stops a run-away into wooden
	 * buildings, as does taking only logs of the same wood as the one broken.
	 */
	private static final int SWEEP_MOST = 80;
	/**
	 * Logs a Treecapitator takes per tick after the first (PATHWALKER_TREECAP_PER_TICK, 0 for the whole tree at once). The
	 * real one takes a tree log by log, nearest first, so for most of a second the rest of the tree is still there going
	 * (the user, 2026-12-13: the forager kept looking at it): 2 a tick by default, as that looks.
	 */
	private static final int FELL_PER_TICK = perTick();
	/** Logs still to go of trees taken: {pos, tick to go}. */
	private static final ArrayDeque<long[]> FELL = new ArrayDeque<>();

	private static int perTick() {
		String value = System.getenv("PATHWALKER_TREECAP_PER_TICK");
		try {
			return value == null ? 2 : Math.max(0, Integer.parseInt(value.trim()));
		} catch (NumberFormatException e) {
			return 2;
		}
	}
	/** PATHWALKER_FOREST_OVERVIEW: after 15 s the player hovers over the forest (from the north, then the south) to show the Tree Overlay from above. */
	private static final boolean OVERVIEW = System.getenv("PATHWALKER_FOREST_OVERVIEW") != null;
	/** PATHWALKER_FORAGER: the Foraging module forages the forest: the trees marked here are used; with none, every other one of the nearest 16 is marked green first, as a player would. */
	private static final boolean FORAGER = System.getenv("PATHWALKER_FORAGER") != null;
	private boolean foragerOwnList;
	private static volatile int trees;
	private static volatile int regrownLogs;
	private int nextChop = 60;
	private static volatile boolean active;
	private static volatile int broken;
	private static final Map<String, Integer> DENIED = new TreeMap<>();
	private static final ArrayDeque<long[]> REGROW = new ArrayDeque<>();
	private static int serverTicks;
	/** PATHWALKER_SAND_DEMO: nothing is driven. The player digs by hand and every tick and frame of it is written down. */
	private static final boolean DEMO = System.getenv("PATHWALKER_SAND_DEMO") != null;
	/** PATHWALKER_SAND_KEYCHECK: first the module's toggle key is pressed three times (on, off, on) and checked, then the run goes on. */
	private static final boolean KEY_CHECK = System.getenv("PATHWALKER_SAND_KEYCHECK") != null;
	/** PATHWALKER_SPRINT_CHECK: first Auto Sprint is tried (forward held with it on, then off), then the run goes on. */
	private static final boolean SPRINT_CHECK = System.getenv("PATHWALKER_SPRINT_CHECK") != null;
	/** PATHWALKER_QOL_CHECK: first the QOL modules are tried one by one (com.brian.pathwalker.dev.QolCheck), then the run goes on with their HUD boxes up. */
	private static final boolean QOL_CHECK = System.getenv("PATHWALKER_QOL_CHECK") != null;
	private int sprintProblems;
	private int keyTicks;
	private int keyProblems;
	private static final List<String> FRAMES = new ArrayList<>();
	private static volatile boolean demoRunning;
	private static long demoStartNanos;
	private int written;

	private final BlockPos start;
	private final int seconds;
	private final List<String> rows = new ArrayList<>();
	private int phase;
	private int wait;
	private int ticks;
	private float healthAtStart;
	private double leastCactus = 99.0;
	private double damage;
	private float lastHealth;
	private String ended = "ran the whole time";
	private boolean finished;

	private SandTest(BlockPos start, int seconds) {
		this.start = start;
		this.seconds = seconds;
	}

	public static SandTest parse(String text) {
		String[] parts = text.split(",");
		return new SandTest(new BlockPos(Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim()), Integer.parseInt(parts[2].trim())),
			parts.length > 3 ? Integer.parseInt(parts[3].trim()) : 60);
	}

	/** The server side of the test, registered once as the game starts: what sand does when it is dug. */
	public static void install() {
		ServerLifecycleEvents.SERVER_STARTED.register(IslandBenchmark::keepMapAsItIs);
		if (DEMO) {
			net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents.END_EXTRACTION.register(context -> {
				LocalPlayer player = Minecraft.getInstance().player;
				if (demoRunning && player != null) {
					synchronized (FRAMES) {
						FRAMES.add(String.format(Locale.ROOT, "%.2f,%.3f,%.3f", (System.nanoTime() - demoStartNanos) / 1.0E6, player.getYRot(), player.getXRot()));
					}
				}
			});
			net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents.CLIENT_STOPPING.register(client -> demoRunning = false);
		}
		PlayerBlockBreakEvents.BEFORE.register((level, player, pos, state, entity) -> {
			if (!active) {
				return true;
			}
			Block block = state.getBlock();
			if (FORAGE ? state.is(net.minecraft.tags.BlockTags.LOGS) : FARM ? grownCrop(state) : block == Blocks.SAND || block == Blocks.RED_SAND) {
				return true;
			}
			synchronized (DENIED) {
				DENIED.merge(BuiltInRegistries.BLOCK.getKey(block).getPath(), 1, Integer::sum);
			}
			return false;
		});
		PlayerBlockBreakEvents.AFTER.register((level, player, pos, state, entity) -> {
			Block block = state.getBlock();
			if (active && FORAGE && state.is(net.minecraft.tags.BlockTags.LOGS)) {
				sweep(level, pos, state);
				return;
			}
			if (active && FARM && grownCrop(state)) {
				// Broken: a seedling of the same crop, grown again after a while.
				level.setBlock(pos, block.defaultBlockState(), 3);
				broken++;
				REGROW.add(new long[] {pos.asLong(), serverTicks + REGEN_TICKS, 2});
				return;
			}
			if (!active || block != Blocks.SAND && block != Blocks.RED_SAND) {
				return;
			}
			level.setBlock(pos, (block == Blocks.SAND ? Blocks.SANDSTONE : Blocks.RED_SANDSTONE).defaultBlockState(), 3);
			broken++;
			REGROW.add(new long[] {pos.asLong(), serverTicks + REGEN_TICKS, block == Blocks.SAND ? 0 : 1});
		});
		ServerTickEvents.END_SERVER_TICK.register(server -> {
			serverTicks++;
			ServerLevel level = server.overworld();
			while (!FELL.isEmpty() && FELL.peek()[1] <= serverTicks) {
				long[] next = FELL.poll();
				BlockPos pos = BlockPos.of(next[0]);
				if (level.getBlockState(pos).is(net.minecraft.tags.BlockTags.LOGS)) {
					level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
					REGROW.add(new long[] {next[0], serverTicks + REGEN_TICKS, next[2]});
				}
			}
			while (!REGROW.isEmpty() && REGROW.peek()[1] <= serverTicks) {
				long[] next = REGROW.poll();
				BlockPos pos = BlockPos.of(next[0]);
				Block now = level.getBlockState(pos).getBlock();
				if (next[2] >= 10) {
					// A log of a tree taken, back as it was.
					if (level.getBlockState(pos).isAir()) {
						level.setBlock(pos, Block.stateById((int) next[2] - 10), 2);
						regrownLogs++;
					}
				} else if (next[2] == 2) {
					level.setBlock(pos, grown(level.getBlockState(pos)), 3);
				} else if (now == Blocks.SANDSTONE || now == Blocks.RED_SANDSTONE) {
					level.setBlock(pos, (next[2] == 0 ? Blocks.SAND : Blocks.RED_SAND).defaultBlockState(), 3);
				}
			}
			if (active && serverTicks % 20 == 0) {
				// The server gives the sand to the player; here the dropped items are only in the way.
				server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(), "kill @e[type=item]");
			}
		});
	}

	/** The tree a broken log was part of, taken with it (logs joined to it, corners too, up to SWEEP_MOST), and grown back later. */
	private static void sweep(net.minecraft.world.level.Level level, BlockPos first, BlockState state) {
		java.util.ArrayDeque<BlockPos> open = new java.util.ArrayDeque<>();
		java.util.HashSet<BlockPos> seen = new java.util.HashSet<>();
		open.add(first);
		seen.add(first);
		REGROW.add(new long[] {first.asLong(), serverTicks + REGEN_TICKS, 10 + Block.getId(state)});
		int taken = 1;
		while (!open.isEmpty() && taken < SWEEP_MOST) {
			BlockPos at = open.poll();
			for (int dx = -1; dx <= 1 && taken < SWEEP_MOST; dx++) {
				for (int dy = -1; dy <= 1 && taken < SWEEP_MOST; dy++) {
					for (int dz = -1; dz <= 1 && taken < SWEEP_MOST; dz++) {
						BlockPos next = at.offset(dx, dy, dz);
						if (!seen.add(next)) {
							continue;
						}
						BlockState log = level.getBlockState(next);
						if (!log.is(net.minecraft.tags.BlockTags.LOGS) || log.getBlock() != state.getBlock()) {
							continue;
						}
						if (FELL_PER_TICK == 0) {
							level.setBlock(next, Blocks.AIR.defaultBlockState(), 2);
							REGROW.add(new long[] {next.asLong(), serverTicks + REGEN_TICKS, 10 + Block.getId(log)});
						} else {
							// Log by log, nearest first: gone a tick or so apart, as the real Treecapitator takes it.
							FELL.add(new long[] {next.asLong(), serverTicks + 1 + (taken - 1) / FELL_PER_TICK, 10 + Block.getId(log)});
						}
						taken++;
						open.add(next);
					}
				}
			}
		}
		broken += taken;
		trees++;
		PathWalkerClient.LOGGER.info("[forage] tree at {} taken: {} logs", first.toShortString(), taken);
	}

	private static final Map<BlockPos, BlockState> CUT = new java.util.HashMap<>();

	/** Shift + right-clicks the log at (or the nearest log above) this place, through the game. */
	private static void shiftClickAt(Minecraft client, LocalPlayer player, BlockPos at) {
		BlockPos log = at;
		for (int up = 0; up < 8 && !client.level.getBlockState(log).is(net.minecraft.tags.BlockTags.LOGS); up++) {
			log = log.above();
		}
		client.gameMode.useItemOn(player, net.minecraft.world.InteractionHand.MAIN_HAND,
			new net.minecraft.world.phys.BlockHitResult(net.minecraft.world.phys.Vec3.atCenterOf(log), net.minecraft.core.Direction.UP, log, false));
		PathWalkerClient.LOGGER.info("[tree-list] shift + right-clicked {}", log.toShortString());
	}

	/** Turns to the n-th nearest standing tree (10 logs or more) and shift + right-clicks its nearest log, through the game. */
	private static void shiftClickTree(Minecraft client, LocalPlayer player, int nth) {
		List<com.pathwalker.mining.TreeView.Tree> near = new ArrayList<>(com.pathwalker.mining.TreeView.trees().stream().filter(t -> t.logs().length >= 10).toList());
		near.sort(java.util.Comparator.comparingDouble(t -> t.top().distanceToSqr(player.position())));
		if (near.size() <= nth) {
			PathWalkerClient.LOGGER.info("[tree-list] no tree {} to click", nth);
			return;
		}
		long best = 0;
		double nearest = Double.MAX_VALUE;
		for (long key : near.get(nth).logs()) {
			double d = net.minecraft.world.phys.Vec3.atCenterOf(BlockPos.of(key)).distanceToSqr(player.getEyePosition());
			if (d < nearest) {
				nearest = d;
				best = key;
			}
		}
		BlockPos log = BlockPos.of(best);
		net.minecraft.world.phys.Vec3 to = net.minecraft.world.phys.Vec3.atCenterOf(log).subtract(player.getEyePosition());
		player.setYRot((float) Math.toDegrees(Math.atan2(-to.x, to.z)));
		player.setXRot((float) -Math.toDegrees(Math.atan2(to.y, Math.hypot(to.x, to.z))));
		client.gameMode.useItemOn(player, net.minecraft.world.InteractionHand.MAIN_HAND,
			new net.minecraft.world.phys.BlockHitResult(net.minecraft.world.phys.Vec3.atCenterOf(log), net.minecraft.core.Direction.UP, log, false));
		PathWalkerClient.LOGGER.info("[tree-list] shift + right-clicked {}", log.toShortString());
	}

	/** Farmland stays farmland when landed on (FarmlandTrampleMixin), as on the server: only while a farming test runs. */
	public static boolean noTrample() {
		return FARM && active;
	}

	private static boolean grownCrop(BlockState state) {
		return com.pathwalker.mining.Farmer.KINDS.stream().anyMatch(kind -> kind.grown().test(state));
	}

	/** The same crop fully grown, from its seedling or itself. */
	private static BlockState grown(BlockState state) {
		if (state.getBlock() instanceof net.minecraft.world.level.block.CropBlock crop) {
			return crop.getStateForAge(crop.getMaxAge());
		}
		return state.is(Blocks.NETHER_WART) ? state.setValue(net.minecraft.world.level.block.NetherWartBlock.AGE, net.minecraft.world.level.block.NetherWartBlock.MAX_AGE) : state;
	}

	public boolean isFinished() {
		return finished;
	}

	public void tick(Minecraft client) {
		LocalPlayer player = client.player;
		MinecraftServer server = client.getSingleplayerServer();
		if (finished || player == null || server == null) {
			return;
		}
		com.pathwalker.mining.WalkBreakEngine miner = PathWalkerClient.sandMiner();
		com.pathwalker.mining.Farmer farmer = PathWalkerClient.farmer();
		switch (phase) {
			case 0 -> {
				boolean enhanced = env("PATHWALKER_PROFILES", "enhanced").contains("enhanced");
				// In a forest the given height may be in a tree: stand on the ground under it instead (the lowest place with
				// solid ground below and room for the body, looking up from a few blocks down).
				BlockPos stand = start;
				if (FORAGE) {
					ServerLevel overworld = server.overworld();
					for (int y = start.getY() - 8; y <= start.getY() + 8; y++) {
						BlockPos at = new BlockPos(start.getX(), y, start.getZ());
						if (!overworld.getBlockState(at.below()).getCollisionShape(overworld, at.below()).isEmpty()
							&& overworld.getBlockState(at).getCollisionShape(overworld, at).isEmpty() && overworld.getBlockState(at.above()).getCollisionShape(overworld, at.above()).isEmpty()) {
							stand = at;
							break;
						}
					}
				}
				BlockPos standAt = stand;
				server.execute(() -> {
					ServerPlayer serverPlayer = server.getPlayerList().getPlayer(player.getUUID());
					IslandBenchmark.applyProfile(serverPlayer, enhanced);
					serverPlayer.setHealth(serverPlayer.getMaxHealth());
					serverPlayer.getFoodData().setFoodLevel(20);
					serverPlayer.teleportTo(server.overworld(), standAt.getX() + 0.5, standAt.getY(), standAt.getZ() + 0.5, Set.of(), 20.0F, 5.0F, true);
					serverPlayer.setDeltaMovement(0.0, 0.0, 0.0);
					for (String command : new String[] {
						"clear @a",
						FORAGE ? "item replace entity @a hotbar.3 with minecraft:diamond_axe[minecraft:enchantments={\"minecraft:efficiency\":5},minecraft:unbreakable={}]"
							: FARM ? "item replace entity @a hotbar.3 with minecraft:stone_hoe[minecraft:unbreakable={}]"
							: "item replace entity @a hotbar.3 with minecraft:golden_shovel[minecraft:enchantments={\"minecraft:efficiency\":2},minecraft:unbreakable={}]",
						"time set noon", "weather clear"
					}) {
						server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(), command);
					}
					if ("1".equals(System.getenv("PATHWALKER_SAND_AOTV"))) {
						// An AOTV in the hotbar too (sand-test.ps1 -Aotv): the walker teleports on the way, as in the user's game, and
						// the item in hand has to come back after (the user, 2026-12-13).
						com.pathwalker.testing.VoidAspect.give(serverPlayer);
					}
					PathWalkerClient.LOGGER.info("[sand-test] set up at {}: hotbar 3 holds {}, sand comes back after {} ticks", standAt,
						serverPlayer.getInventory().getItem(3), REGEN_TICKS);
				});
				phase = 1;
				wait = 60;
			}
			case 1 -> {
				if (--wait > 0) {
					return;
				}
				active = true;
				broken = 0;
				if (DEMO) {
					rows.add("tick,ms,x,y,z,yaw,pitch,vx,vz,health,w,a,s,d,jump,sprint,sneak,attack,slot,on_ground,broken,cactus");
					demoStartNanos = System.nanoTime();
					demoRunning = true;
					if (FORAGE) {
						// The Tree Overlay on, so the trees show as they do in your game.
						com.brian.pathwalker.module.impl.TreeOverlayModule.INSTANCE.getObservable().setValue(true);
					}
					player.sendSystemMessage(net.minecraft.network.chat.Component.literal(PathWalkerClient.TAG + (FORAGE
						? "Shift + right-click trees to mark them green. Then press G to start Foraging (G or M stops it). One break takes the whole tree. Close the game when you are done."
						: "Recording. Dig the sand the way you want it done, then close the game.")));
					phase = 4;
					return;
				}
				((MouseGrabAccessor) client.mouseHandler).pathwalker$setMouseGrabbed(true);
				healthAtStart = player.getHealth();
				lastHealth = healthAtStart;
				if (QOL_CHECK) {
					com.brian.pathwalker.module.impl.SandMinerModule.INSTANCE.getObservable().setValue(false);
					phase = 7;
					return;
				}
				if (SPRINT_CHECK) {
					com.brian.pathwalker.module.impl.SandMinerModule.INSTANCE.getObservable().setValue(false);
					keyTicks = 0;
					phase = 6;
					return;
				}
				if (KEY_CHECK) {
					// The module switched off, then driven by its toggle key alone (as the key reaches the game).
					com.brian.pathwalker.module.impl.SandMinerModule.INSTANCE.getObservable().setValue(false);
					keyTicks = 0;
					phase = 5;
					return;
				}
				if (FORAGE && FORAGER) {
					com.brian.pathwalker.module.impl.TreeOverlayModule.INSTANCE.getObservable().setValue(true);
					// The trees marked here already (the user's own, 2026-12-12) are kept; only with none does the test mark its own.
					foragerOwnList = com.pathwalker.mining.TreeView.listHere().isEmpty();
					rows.add("tick,x,y,z,yaw,pitch,vx,vz,health,w,sprint,jump,attack,on_ground,logs,trees,nav,view,plan");
					com.pathwalker.view.ViewWatch.reset();
					phase = 10;
					wait = 15;
					return;
				}
				if (FORAGE) {
					// The Tree Overlay on, to see which trees count and their numbers.
					com.brian.pathwalker.module.impl.TreeOverlayModule.INSTANCE.getObservable().setValue(true);
					rows.add("tick,x,y,z,yaw,pitch,health,logs,trees,regrown");
					phase = 9;
					return;
				}
				if (FARM) {
					if (!farmer.start()) {
						ended = "would not start: " + farmer.status();
						finish(client, null);
						return;
					}
					rows.add("tick,x,y,z,yaw,pitch,vx,vz,health,w,a,d,sprint,attack,on_ground,broken");
					phase = 8;
					return;
				}
				if (!miner.start()) {
					ended = "would not start: " + miner.status();
					finish(client, miner);
					return;
				}
				rows.add("tick,x,y,z,yaw,pitch,vx,vz,health,rate_target,rate,loop_radius,loop_sign,walking,broken,cactus");
				phase = 2;
			}
			case 10 -> {
				// The Foraging module, as a player would use it: started (after the trees are looked for), left to it.
				((MouseGrabAccessor) client.mouseHandler).pathwalker$setMouseGrabbed(true);
				var forager = PathWalkerClient.forager();
				if (wait > 0) {
					if (wait == 5 && foragerOwnList) {
						var near = new java.util.ArrayList<>(com.pathwalker.mining.TreeView.trees());
						near.sort(java.util.Comparator.comparingDouble(t -> BlockPos.of(t.foot()).distSqr(player.blockPosition())));
						for (int i = 0; i < Math.min(16, near.size()); i += 2) {
							com.pathwalker.mining.TreeView.toggle(client.level, BlockPos.of(near.get(i).foot()));
						}
						PathWalkerClient.LOGGER.info("[forage-check] listed {} of the {} trees in view", com.pathwalker.mining.TreeView.listHere().size(), near.size());
					}
					if (--wait == 0) {
						forager.setOn(true);
						forager.start();
						if (!forager.isMining()) {
							ended = "would not start: " + forager.status();
							finish(client, null);
						}
					}
					return;
				}
				ticks++;
				damage += Math.max(0.0F, lastHealth - player.getHealth());
				lastHealth = player.getHealth();
				var o = client.options;
				rows.add(String.format(Locale.ROOT, "%d,%.3f,%.3f,%.3f,%.2f,%.2f,%.4f,%.4f,%.1f,%d,%d,%d,%d,%d,%d,%d,%d,%s,%s", ticks, player.getX(), player.getY(), player.getZ(),
					player.getYRot(), player.getXRot(), player.getDeltaMovement().x, player.getDeltaMovement().z, player.getHealth(), o.keyUp.isDown() ? 1 : 0,
					player.isSprinting() ? 1 : 0, o.keyJump.isDown() ? 1 : 0, o.keyAttack.isDown() ? 1 : 0, player.onGround() ? 1 : 0, broken, trees,
					PathWalkerClient.navigation().isActive() ? 1 : 0, com.pathwalker.view.ViewWatch.owners().isEmpty() ? "-" : com.pathwalker.view.ViewWatch.owners(),
					PathWalkerClient.navigation().isActive() ? String.valueOf(PathWalkerClient.navigation().movement().activePlan()).replace(",", ";") : "-"));
				if (!forager.isMining()) {
					ended = "stopped by itself: " + forager.status();
					finish(client, null);
				} else if (ticks >= seconds * 20) {
					forager.stop("Test over");
					ended = "ran the whole time";
					finish(client, null);
				}
			}
			case 9 -> {
				// No foraging module yet: the nearest tree within reach is chopped every five seconds, as a check that a tree
				// goes whole and comes back.
				ticks++;
				rows.add(String.format(Locale.ROOT, "%d,%.3f,%.3f,%.3f,%.2f,%.2f,%.1f,%d,%d,%d", ticks, player.getX(), player.getY(), player.getZ(),
					player.getYRot(), player.getXRot(), player.getHealth(), broken, trees, regrownLogs));
				if (ticks >= nextChop) {
					nextChop = ticks + 100;
					server.execute(() -> {
						ServerPlayer serverPlayer = server.getPlayerList().getPlayer(player.getUUID());
						ServerLevel overworld = server.overworld();
						BlockPos feet = serverPlayer.blockPosition();
						BlockPos best = null;
						double nearest = Double.MAX_VALUE;
						for (BlockPos at : BlockPos.betweenClosed(feet.offset(-5, -1, -5), feet.offset(5, 4, 5))) {
							if (overworld.getBlockState(at).is(net.minecraft.tags.BlockTags.LOGS) && at.distSqr(feet) < nearest) {
								nearest = at.distSqr(feet);
								best = at.immutable();
							}
						}
						if (best == null) {
							PathWalkerClient.LOGGER.info("[forage-check] t{}: no log within reach", ticks);
						} else {
							int before = broken;
							boolean done = serverPlayer.gameMode.destroyBlock(best);
							PathWalkerClient.LOGGER.info("[forage-check] t{}: chopped {}: {}, {} logs went; {} logs grown back so far", ticks, best.toShortString(), done, broken - before, regrownLogs);
						}
					});
				}
				if (OVERVIEW && (ticks == 300 || ticks == 560)) {
					// Up over the forest, hovering, to see the boxes and numbers from above: from the north, then from the south.
					boolean north = ticks == 300;
					nextChop = Integer.MAX_VALUE;
					server.execute(() -> {
						ServerPlayer serverPlayer = server.getPlayerList().getPlayer(player.getUUID());
						serverPlayer.getAbilities().mayfly = true;
						serverPlayer.getAbilities().flying = true;
						serverPlayer.onUpdateAbilities();
						serverPlayer.teleportTo(server.overworld(), start.getX() + 30.5, start.getY() + 26, start.getZ() + (north ? -50.5 : 50.5), Set.of(), north ? 0.0F : 180.0F, 38.0F, true);
						serverPlayer.setDeltaMovement(0.0, 0.0, 0.0);
					});
				}
				if (OVERVIEW && ticks == 700) {
					// Straight down from high over the middle of the forest, every tree in it shaded and numbered: a map.
					com.pathwalker.mining.TreeView.testReach = 64;
					server.execute(() -> {
						ServerPlayer serverPlayer = server.getPlayerList().getPlayer(player.getUUID());
						serverPlayer.teleportTo(server.overworld(), start.getX() + 30.5, start.getY() + 70, start.getZ() - 4.5, Set.of(), 180.0F, 90.0F, true);
						serverPlayer.setDeltaMovement(0.0, 0.0, 0.0);
					});
				}
				if (ticks == 2) {
					com.pathwalker.mining.TreeView.clearHere();
				}
				if (ticks == 40) {
					PathWalkerClient.LOGGER.info("[tree-overlay] {} standing trees in view", com.pathwalker.mining.TreeView.trees().size());
				}
				// The list by shift + right-click, as you would: the nearest tree added, the next added, taken off, added again.
				if (ticks == 44 || ticks == 74 || ticks == 104 || ticks == 134) {
					client.options.keyShift.setDown(true);
				}
				if (ticks == 54 || ticks == 84 || ticks == 114 || ticks == 144) {
					client.options.keyShift.setDown(false);
				}
				// A tree listed while growing back (its lowest logs gone), then whole again and listed: the whole one must
				// replace the part, not sit beside it.
				if (ticks == 30) {
					server.execute(() -> {
						ServerLevel overworld = server.overworld();
						BlockPos foot = new BlockPos(97, 37, 252);
						for (int y = 0; y < 3; y++) {
							BlockPos at = foot.above(y);
							if (overworld.getBlockState(at).is(net.minecraft.tags.BlockTags.LOGS)) {
								CUT.put(at.immutable(), overworld.getBlockState(at));
								overworld.setBlock(at, Blocks.AIR.defaultBlockState(), 2);
							}
						}
						PathWalkerClient.LOGGER.info("[tree-list] took {} logs off the bottom of the tree at {}", CUT.size(), foot.toShortString());
					});
				}
				if (ticks == 65) {
					server.execute(() -> {
						CUT.forEach((at, state) -> server.overworld().setBlock(at, state, 2));
						PathWalkerClient.LOGGER.info("[tree-list] put {} logs back", CUT.size());
					});
				}
				if (ticks == 50 || ticks == 80) {
					shiftClickAt(client, player, new BlockPos(97, 41, 252));
				}
				if (ticks == 110 || ticks == 140) {
					shiftClickTree(client, player, 1);
				}
				if (ticks == 160) {
					StringBuilder list = new StringBuilder();
					for (int[] t : com.pathwalker.mining.TreeView.listHere()) {
						list.append(String.format(Locale.ROOT, " #%d %d logs at %d %d %d;", t[0], t[4], t[1], t[2], t[3]));
					}
					PathWalkerClient.LOGGER.info("[tree-list] {} on the list:{}", com.pathwalker.mining.TreeView.listHere().size(), list);
				}
				if (ticks >= seconds * 20) {
					ended = "chopped " + trees + " trees";
					finish(client, null);
				}
			}
			case 8 -> {
				((MouseGrabAccessor) client.mouseHandler).pathwalker$setMouseGrabbed(true);
				ticks++;
				damage += Math.max(0.0F, lastHealth - player.getHealth());
				lastHealth = player.getHealth();
				var o = client.options;
				rows.add(String.format(Locale.ROOT, "%d,%.3f,%.3f,%.3f,%.2f,%.2f,%.4f,%.4f,%.1f,%d,%d,%d,%d,%d,%d,%d", ticks, player.getX(), player.getY(), player.getZ(),
					player.getYRot(), player.getXRot(), player.getDeltaMovement().x, player.getDeltaMovement().z, player.getHealth(), o.keyUp.isDown() ? 1 : 0,
					o.keyLeft.isDown() ? 1 : 0, o.keyRight.isDown() ? 1 : 0, player.isSprinting() ? 1 : 0, o.keyAttack.isDown() ? 1 : 0, player.onGround() ? 1 : 0, broken));
				if (!farmer.isMining()) {
					ended = "stopped by itself: " + farmer.status();
					finish(client, null);
				} else if (ticks >= seconds * 20) {
					farmer.stop("Test over");
					finish(client, null);
				}
			}
			case 2 -> {
				((MouseGrabAccessor) client.mouseHandler).pathwalker$setMouseGrabbed(true);
				ticks++;
				double cactus = nearestCactus(player);
				leastCactus = Math.min(leastCactus, cactus);
				damage += Math.max(0.0F, lastHealth - player.getHealth());
				lastHealth = player.getHealth();
				rows.add(String.format(Locale.ROOT, "%d,%.3f,%.3f,%.3f,%.2f,%.2f,%.4f,%.4f,%.1f,%.1f,%.1f,%.2f,%d,%d,%d,%.2f", ticks, player.getX(), player.getY(), player.getZ(),
					player.getYRot(), player.getXRot(), player.getDeltaMovement().x, player.getDeltaMovement().z, player.getHealth(), (double) miner.points(), (double) miner.restarts(),
					miner.loopRadius(), miner.loopSign(), miner.walking() ? 1 : 0, broken, cactus));
				if (QOL_CHECK && ticks == 400) {
					com.brian.pathwalker.dev.QolCheck.INSTANCE.shot(client, "hud-while-mining");
					PathWalkerClient.LOGGER.info("[qol-check] pickup log shows {} sand after {} broken", com.brian.pathwalker.module.impl.qol.PickupLogModule.INSTANCE.shown("Sand"), broken);
				}
				if (!miner.isMining()) {
					ended = "stopped by itself: " + miner.status();
					finish(client, miner);
				} else if (ticks >= seconds * 20) {
					miner.stop("Test over");
					finish(client, miner);
				}
			}
			case 6 -> {
				// Auto Sprint: forward held with it on (sprints), let go (the key comes back up), held with it off (walks).
				((MouseGrabAccessor) client.mouseHandler).pathwalker$setMouseGrabbed(true);
				keyTicks++;
				var sprint = com.brian.pathwalker.module.impl.AutoSprintModule.INSTANCE;
				if (keyTicks == 1) {
					sprint.getObservable().setValue(true);
					client.options.keyUp.setDown(true);
				}
				if (keyTicks == 10) {
					boolean ok = player.isSprinting() && client.options.keySprint.isDown();
					sprintProblems += ok ? 0 : 1;
					PathWalkerClient.LOGGER.info("[sprint-check] on, forward held: sprinting {}, key {}: {}", player.isSprinting(), client.options.keySprint.isDown(), ok ? "ok" : "WRONG");
					client.options.keyUp.setDown(false);
				}
				if (keyTicks == 16) {
					boolean ok = !client.options.keySprint.isDown();
					sprintProblems += ok ? 0 : 1;
					PathWalkerClient.LOGGER.info("[sprint-check] on, forward let go: key {}: {}", client.options.keySprint.isDown(), ok ? "ok" : "WRONG");
					sprint.getObservable().setValue(false);
					player.setYRot(player.getYRot() + 180.0F);
					client.options.keyUp.setDown(true);
				}
				if (keyTicks == 26) {
					boolean ok = !player.isSprinting() && !client.options.keySprint.isDown();
					sprintProblems += ok ? 0 : 1;
					PathWalkerClient.LOGGER.info("[sprint-check] off, forward held: sprinting {}, key {}: {}", player.isSprinting(), client.options.keySprint.isDown(), ok ? "ok" : "WRONG");
					client.options.keyUp.setDown(false);
					PathWalkerClient.LOGGER.info("[sprint-check] RESULT {}", sprintProblems == 0 ? "Auto Sprint works" : sprintProblems + " problem(s)");
				}
				if (keyTicks == 40) {
					if (!miner.start()) {
						ended = "would not start: " + miner.status();
						finish(client, miner);
						return;
					}
					rows.add("tick,x,y,z,yaw,pitch,vx,vz,health,rate_target,rate,loop_radius,loop_sign,walking,broken,cactus");
					phase = 2;
				}
			}
			case 7 -> {
				((MouseGrabAccessor) client.mouseHandler).pathwalker$setMouseGrabbed(true);
				if (com.brian.pathwalker.dev.QolCheck.INSTANCE.tick(client, player)) {
					com.brian.pathwalker.module.impl.SandMinerModule.INSTANCE.getObservable().setValue(true);
					if (!miner.start()) {
						ended = "would not start: " + miner.status();
						finish(client, miner);
						return;
					}
					rows.add("tick,x,y,z,yaw,pitch,vx,vz,health,rate_target,rate,loop_radius,loop_sign,walking,broken,cactus");
					phase = 2;
				}
			}
			case 5 -> {
				((MouseGrabAccessor) client.mouseHandler).pathwalker$setMouseGrabbed(true);
				keyTicks++;
				var module = com.brian.pathwalker.module.impl.SandMinerModule.INSTANCE;
				if (keyTicks == 1 || keyTicks == 60 || keyTicks == 120) {
					PathWalkerClient.LOGGER.info("[sand-keycheck] t{} press K: module {}, digging {}", keyTicks, module.getEnabled() ? "on" : "off", miner.isMining());
					new com.brian.pathwalker.event.impl.InputEvent.Keyboard.Press(new net.minecraft.client.input.KeyEvent(com.mojang.blaze3d.platform.InputConstants.KEY_K, 0, 0)).post();
				}
				if (keyTicks == 40 || keyTicks == 100 || keyTicks == 160) {
					boolean wantOn = keyTicks != 100;
					boolean ok = module.getEnabled() == wantOn && miner.isMining() == wantOn && PathWalkerClient.sandMinerOn() == wantOn;
					keyProblems += ok ? 0 : 1;
					PathWalkerClient.LOGGER.info("[sand-keycheck] t{} after the press: module {}, digging {}, wanted {}: {}", keyTicks, module.getEnabled() ? "on" : "off",
						miner.isMining(), wantOn ? "on and digging" : "off and stopped", ok ? "ok" : "WRONG");
				}
				if (keyTicks == 160) {
					PathWalkerClient.LOGGER.info("[sand-keycheck] RESULT {}", keyProblems == 0 ? "the toggle key works" : keyProblems + " problem(s)");
					if (!miner.isMining() && !miner.start()) {
						ended = "would not start: " + miner.status();
						finish(client, miner);
						return;
					}
					rows.add("tick,x,y,z,yaw,pitch,vx,vz,health,rate_target,rate,loop_radius,loop_sign,walking,broken,cactus");
					phase = 2;
				}
			}
			case 4 -> {
				ticks++;
				var o = client.options;
				rows.add(String.format(Locale.ROOT, "%d,%.1f,%.3f,%.3f,%.3f,%.3f,%.3f,%.4f,%.4f,%.1f,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%.2f", ticks,
					(System.nanoTime() - demoStartNanos) / 1.0E6, player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot(),
					player.getDeltaMovement().x, player.getDeltaMovement().z, player.getHealth(), o.keyUp.isDown() ? 1 : 0, o.keyLeft.isDown() ? 1 : 0,
					o.keyDown.isDown() ? 1 : 0, o.keyRight.isDown() ? 1 : 0, o.keyJump.isDown() ? 1 : 0, player.isSprinting() ? 1 : 0, o.keyShift.isDown() ? 1 : 0,
					o.keyAttack.isDown() ? 1 : 0, player.getInventory().getSelectedSlot(), player.onGround() ? 1 : 0, broken, nearestCactus(player)));
				if (ticks % 40 == 0) {
					flushDemo();
				}
			}
			default -> { }
		}
	}

	/** How far the player's box is from the nearest cactus block, in blocks (9 when none is within 6). */
	private static double nearestCactus(LocalPlayer player) {
		double least = 9.0;
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		int px = player.getBlockX();
		int py = player.getBlockY();
		int pz = player.getBlockZ();
		for (int dx = -6; dx <= 6; dx++) {
			for (int dz = -6; dz <= 6; dz++) {
				for (int dy = 0; dy <= 1; dy++) {
					if (player.level().getBlockState(pos.set(px + dx, py + dy, pz + dz)).getBlock() == Blocks.CACTUS) {
						// The gap between the player's box (0.3 either side) and the block, each way; touching when both are below 0.
						double ex = Math.abs(player.getX() - (px + dx + 0.5)) - 0.8;
						double ez = Math.abs(player.getZ() - (pz + dz + 0.5)) - 0.8;
						least = Math.min(least, ex < 0.0 && ez < 0.0 ? Math.max(ex, ez) : Math.hypot(Math.max(ex, 0.0), Math.max(ez, 0.0)));
					}
				}
			}
		}
		return least;
	}

	/** Adds what has been recorded since the last time to the two files, so closing the game loses two seconds at most. */
	private void flushDemo() {
		Path folder = Path.of(env("PATHWALKER_PROJECT_DIR", "."), "benchmark-results");
		String name = env("PATHWALKER_SAND_NAME", "demo");
		try {
			Files.createDirectories(folder);
			Files.write(folder.resolve("sand-" + name + ".csv"), rows.subList(written, rows.size()), java.nio.file.StandardOpenOption.CREATE,
				written == 0 ? java.nio.file.StandardOpenOption.TRUNCATE_EXISTING : java.nio.file.StandardOpenOption.APPEND);
			written = rows.size();
			List<String> frames;
			synchronized (FRAMES) {
				frames = new ArrayList<>(FRAMES);
				FRAMES.clear();
			}
			Files.write(folder.resolve("sand-" + name + "-frames.csv"), frames, java.nio.file.StandardOpenOption.CREATE,
				java.nio.file.StandardOpenOption.APPEND);
		} catch (IOException e) {
			PathWalkerClient.LOGGER.error("[sand-test] could not write the demo", e);
		}
	}

	private void finish(Minecraft client, com.pathwalker.mining.WalkBreakEngine miner) {
		active = false;
		phase = 3;
		finished = true;
		String denied;
		synchronized (DENIED) {
			denied = DENIED.isEmpty() ? "none" : DENIED.toString();
		}
		double secondsRun = ticks / 20.0;
		if (FORAGE) {
			PathWalkerClient.LOGGER.info("[sand-test] RESULT {}: {} s, {} logs from {} trees ({} logs a minute), {} logs grown back, damage {}, breaks refused {}", ended,
				String.format("%.1f", secondsRun), broken, trees, secondsRun > 0.0 ? Math.round(broken * 60.0 / secondsRun) : 0, regrownLogs, String.format("%.1f", damage), denied);
		} else if (miner == null) {
			com.pathwalker.mining.Farmer farmer = PathWalkerClient.farmer();
			PathWalkerClient.LOGGER.info("[sand-test] RESULT {}: {} s, {} crops broken ({} a minute), {} steps, {} sweeps, {} walks on, {} fields walked to, damage {}, breaks refused {}", ended,
				String.format("%.1f", secondsRun), broken, secondsRun > 0.0 ? Math.round(broken * 60.0 / secondsRun) : 0, farmer.steps(), farmer.sweeps(), farmer.walks(), farmer.travels(),
				String.format("%.1f", damage), denied);
		} else
		PathWalkerClient.LOGGER.info("[sand-test] RESULT {}: {} s, {} sand dug ({} a minute), {} loops turned, {} points given, {} reversals, {} restarts, "
			+ "damage {}, nearest cactus {} blocks, digs refused {}", ended, String.format("%.1f", secondsRun), broken,
			secondsRun > 0.0 ? Math.round(broken * 60.0 / secondsRun) : 0, String.format("%.1f", miner.loopsTurned()), miner.points(), miner.reversals(),
			miner.restarts(), String.format("%.1f", damage), String.format("%.2f", leastCactus), denied);
		PathWalkerClient.LOGGER.info("[sand-test] VIEW {}", com.pathwalker.view.ViewWatch.summary());
		Path out = Path.of(env("PATHWALKER_PROJECT_DIR", "."), "benchmark-results", "sand-" + env("PATHWALKER_SAND_NAME", "run") + ".csv");
		try {
			Files.createDirectories(out.getParent());
			Files.write(out, rows);
		} catch (IOException e) {
			PathWalkerClient.LOGGER.error("[sand-test] could not write {}", out, e);
		}
	}

	private static String env(String name, String fallback) {
		String value = System.getenv(name);
		return value == null || value.isBlank() ? fallback : value;
	}
}
