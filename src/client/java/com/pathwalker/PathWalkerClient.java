package com.pathwalker;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.pathwalker.aotv.AotvTravel;
import com.pathwalker.gui.DebugOverlay;
import com.pathwalker.gui.GuidanceRenderer;
import com.pathwalker.gui.PathRenderer;
import com.pathwalker.gui.PathWalkerScreen;
import com.pathwalker.gui.RouteEditor;
import com.pathwalker.navigation.NavigationController;
import com.pathwalker.testing.AutoRun;
import com.pathwalker.testing.BenchmarkRunner;
import com.pathwalker.testing.IslandBenchmark;
import com.pathwalker.testing.VoidAspect;
import com.pathwalker.view.Hand;
import java.util.List;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class PathWalkerClient implements ClientModInitializer {
	public static final String MOD_ID = "pathwalker";
	/** The name the player sees: in chat, on its screens and in the mods list (fabric.mod.json). The id stays MOD_ID. */
	public static final String NAME = "Void";
	/** What its chat messages begin with. */
	public static final String TAG = "[" + NAME + "] ";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
	/** When this client tick's START_CLIENT_TICK handlers began (TestClock). */
	private static long tickStartNanos;

	private static NavigationController navigation;
	private static BenchmarkRunner benchmark;
	private static IslandBenchmark islands;
	private static AotvTravel aotv;
	private static Hand hand;
	private static final AutoRun autoRun = new AutoRun();
	private static KeyMapping openScreenKey;
	private static KeyMapping stopKey;
	private static com.pathwalker.mining.SandMiner sandMiner;
	private static com.pathwalker.mining.Farmer farmer;
	private static com.pathwalker.mining.ForagingEngine forager;
	/** Every miner on the walk-and-break engine: ticked, and stopped with everything else. One walks at a time (PathWalker is one). */
	private static final java.util.List<com.pathwalker.mining.WalkBreakEngine> walkMiners = new java.util.ArrayList<>();
	private static com.pathwalker.mining.MithrilMiner mithrilMiner;
	/** Every miner on the mining engine: ticked, and stopped with everything else. */
	private static final java.util.List<com.pathwalker.mining.MiningEngine> miners = new java.util.ArrayList<>();
	/** The route editor's keys (gui/RouteEditor): they do nothing unless a route is being edited. */
	private static KeyMapping editDeleteKey;
	private static KeyMapping editAddKey;
	private static KeyMapping editUndoKey;

	public static KeyMapping editDeleteKey() {
		return editDeleteKey;
	}

	public static KeyMapping editAddKey() {
		return editAddKey;
	}

	public static KeyMapping editUndoKey() {
		return editUndoKey;
	}

	public static NavigationController navigation() {
		return navigation;
	}

	/** Said when a trip is asked for while the Pathfinding module is switched off. */
	public static final String PATHFINDING_OFF = "Pathfinding is switched off: turn it on under Pathfinding in the Right Shift menu";
	private static boolean pathfindingOn = true;

	/** Whether trips may be made: the Pathfinding module's ON/OFF in the config GUI (com.brian.pathwalker). On by default. */
	public static boolean pathfindingOn() {
		return pathfindingOn;
	}

	/** Switches pathfinding on or off. Off stops whatever is under way, walking, teleporting or a test run, and no trip starts until it is on again. */
	public static void pathfindingOn(boolean on) {
		if (pathfindingOn == on) {
			return;
		}
		pathfindingOn = on;
		if (!on) {
			stopEverything("Pathfinding switched off");
		}
	}


	/** The Sand Miner's switch in the menu: off, it stops and its key does nothing. */
	public static void sandMinerOn(boolean on) {
		if (sandMiner != null) {
			sandMiner.setOn(on);
		}
	}

	public static boolean sandMinerOn() {
		return sandMiner == null || sandMiner.isOn();
	}

	/** Adds a miner on the walk-and-break engine: it is ticked once a game tick and stopped with everything else. */
	public static <T extends com.pathwalker.mining.WalkBreakEngine> T addWalkMiner(T miner) {
		walkMiners.add(miner);
		return miner;
	}

	/** Every miner on the walk-and-break engine. */
	public static java.util.List<com.pathwalker.mining.WalkBreakEngine> walkMiners() {
		return java.util.Collections.unmodifiableList(walkMiners);
	}

	/** Adds a miner on the mining engine: it is ticked once a game tick and stopped with everything else. */
	public static <T extends com.pathwalker.mining.MiningEngine> T addMiner(T miner) {
		miners.add(miner);
		return miner;
	}

	/** Every miner on the mining engine. */
	public static java.util.List<com.pathwalker.mining.MiningEngine> miners() {
		return java.util.Collections.unmodifiableList(miners);
	}

	/** The Mithril Miner: stands and mines the mithril in reach (com.pathwalker.mining). */
	public static com.pathwalker.mining.MithrilMiner mithrilMiner() {
		return mithrilMiner;
	}

	/** Stops every trip: the walker, the teleport pilot and any test run. */
	public static void stopEverything(String why) {
		if (navigation == null) {
			return;
		}
		benchmark.cancel();
		islands.cancel();
		navigation.stop();
		walkMiners.forEach(miner -> miner.stop(why));
		miners.forEach(miner -> miner.stop(why));
		farmer.stop(why);
		forager.stop(why);
		aotv.stop(why);
	}

	/** The Sand Miner: loops over a sand field with the shovel down (com.pathwalker.mining). */
	public static com.pathwalker.mining.SandMiner sandMiner() {
		return sandMiner;
	}

	public static com.pathwalker.mining.ForagingEngine forager() {
		return forager;
	}

	public static com.pathwalker.mining.Farmer farmer() {
		return farmer;
	}

	/** Travel by Aspect of the Void: a system of its own, apart from the walker. */
	public static AotvTravel aotv() {
		return aotv;
	}

	/** The player's own hand: the model of their mouse movement, and the one thing in the mod that turns the view. */
	public static Hand hand() {
		return hand;
	}

	public static BenchmarkRunner benchmark() {
		return benchmark;
	}

	public static IslandBenchmark islands() {
		return islands;
	}

	public static KeyMapping openScreenKey() {
		return openScreenKey;
	}

	public static KeyMapping stopKey() {
		return stopKey;
	}

	public static Identifier id(String path) {
		return Identifier.fromNamespaceAndPath(MOD_ID, path);
	}

	@Override
	public void onInitializeClient() {
		Minecraft minecraft = Minecraft.getInstance();
		PathRenderer.register();
		GuidanceRenderer.register();
		com.pathwalker.mining.MinedBlocks.register();
		com.pathwalker.mining.SandArea.register();
		com.pathwalker.mining.FarmView.register();
		com.pathwalker.mining.MineView.register();
		com.pathwalker.mining.TreeView.register();
		navigation =new NavigationController(minecraft, PathWalkerConfig.load());
		benchmark = new BenchmarkRunner(minecraft, navigation);
		islands = new IslandBenchmark(minecraft, navigation);
		hand = new Hand(minecraft);
		aotv = new AotvTravel(minecraft, hand);
		navigation.useFlight(aotv);
		sandMiner = addWalkMiner(new com.pathwalker.mining.SandMiner(minecraft, navigation.config()));
		farmer = new com.pathwalker.mining.Farmer(minecraft, navigation.config());
		forager = new com.pathwalker.mining.ForagingEngine(minecraft);
		mithrilMiner = addMiner(new com.pathwalker.mining.MithrilMiner(minecraft, navigation.config()));
		if (System.getenv("PATHWALKER_MITHRIL_TEST") != null) {
			com.pathwalker.testing.MithrilTest.install();
		}
		if (System.getenv("PATHWALKER_AUTORUN") != null && System.getenv("PATHWALKER_SAND") != null) {
			com.pathwalker.testing.SandTest.install();
		}

		KeyMapping.Category category = KeyMapping.Category.register(id("controls"));
		openScreenKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.pathwalker.open", InputConstants.KEY_N, category));
		stopKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.pathwalker.stop", InputConstants.KEY_M, category));
		// The Sand Miner's key is set in its module (Right Shift menu): SandMinerModule.toggleKey.
		editDeleteKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.pathwalker.edit_delete", InputConstants.KEY_X, category));
		editAddKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.pathwalker.edit_add", InputConstants.KEY_V, category));
		editUndoKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.pathwalker.edit_undo", InputConstants.KEY_BACKSPACE, category));

		ServerTickEvents.END_SERVER_TICK.register(benchmark.positionAudit()::onServerTick);
		// A test run on a real map keeps it as it is from the world's first tick (IslandBenchmark.keepMapAsItIs).
		if (System.getenv("PATHWALKER_AUTORUN") != null && System.getenv("PATHWALKER_ISLAND_MAP") != null) {
			ServerLifecycleEvents.SERVER_STARTED.register(server -> {
				IslandBenchmark.keepMapAsItIs(server);
				LOGGER.info("[island] map kept as it is from the first tick: random_tick_speed {}", server.overworld().getGameRules().getAsString(
					net.minecraft.world.level.gamerules.GameRules.RANDOM_TICK_SPEED));
			});
		}
		LevelRenderEvents.END_MAIN.register(context -> benchmark.frameRecorder().onFrame());
		// The hand turns the view once for every frame drawn, not once a tick: a turn is as smooth as the screen is.
		LevelExtractionEvents.END_EXTRACTION.register(context -> {
			hand.onFrame();
			farmer.onFrame();
		});
		// M1: the terrain the client is sent is kept after it unloads and between visits (TerrainMemory).
		com.pathwalker.navigation.TerrainMemory.init(net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("pathwalker-terrain"));
		ClientChunkEvents.CHUNK_LOAD.register(com.pathwalker.navigation.TerrainMemory::onChunkLoad);
		ClientChunkEvents.CHUNK_UNLOAD.register(com.pathwalker.navigation.TerrainMemory::onChunkUnload);
		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> com.pathwalker.navigation.TerrainMemory.onStop());
		ClientTickEvents.START_CLIENT_TICK.register(client -> {
			tickStartNanos = System.nanoTime();
			com.pathwalker.navigation.TerrainMemory.tick();
			hand.onTick();
			autoRun.tick(client, benchmark, islands);
			benchmark.tick();
			islands.tick();
			walkMiners.forEach(com.pathwalker.mining.WalkBreakEngine::tick);
			miners.forEach(com.pathwalker.mining.MiningEngine::tick);
			farmer.tick();
			com.brian.pathwalker.module.impl.TreeOverlayModule.INSTANCE.push();
			com.brian.pathwalker.module.impl.ForagingModule.INSTANCE.push();
			forager.tick();
			com.pathwalker.mining.TreeView.tick(client);
			// The area and the dug blocks of the walking miner digging now (the Sand Miner's when none is).
			com.pathwalker.mining.WalkBreakEngine shown = walkMiners.stream().filter(com.pathwalker.mining.WalkBreakEngine::isMining).findFirst().orElse(sandMiner);
			com.pathwalker.mining.SandArea.show(shown.isOn() && shown.isMining() && shown.settings().showArea);
			com.pathwalker.mining.FarmView.show(farmer.isMining(), farmer.settings().showField, farmer.settings().showTargets);
			if (farmer.isMining()) {
				com.pathwalker.mining.MinedBlocks.tick(true, farmer.settings().showMined);
			} else {
				com.pathwalker.mining.MinedBlocks.tick(shown.isOn() && (shown.settings().showMined || shown.isMining()), shown.settings().showMined);
			}
			navigation.tick();
			aotv.tick();
			com.pathwalker.movement.InputLock.tick(client);
		});
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			com.pathwalker.view.ViewWatch.tick(client.player);
			navigation.onTickEnd();
			aotv.onTickEnd();
			while (openScreenKey.consumeClick()) {
				if (client.player != null) {
					client.gui.setScreen(new PathWalkerScreen());
				}
			}
			while (stopKey.consumeClick()) {
				stopEverything("Stopped");
			}
			RouteEditor.tick(client);
			while (editDeleteKey.consumeClick()) {
				editMessage(client, RouteEditor.deleteAimed());
			}
			while (editAddKey.consumeClick()) {
				editMessage(client, RouteEditor.addAtCrosshair(client));
			}
			while (editUndoKey.consumeClick()) {
				editMessage(client, RouteEditor.undo());
			}
			PathRenderer.draw(navigation);
			GuidanceRenderer.tick(navigation);
			// Test mode: a tick the game spent waiting for the planner isn't replayed in a burst afterwards (TestClock).
			com.pathwalker.testing.TestClock.afterTick(client, tickStartNanos);
		});

		VoidAspect.register();
		HudElementRegistry.addLast(id("debug_overlay"), DebugOverlay::extract);
		HudElementRegistry.addLast(id("route_editor"), RouteEditor::extractHud);
		HudElementRegistry.addLast(id("guidance_cost"), GuidanceRenderer::extractHud);
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, buildContext) -> registerCommands(dispatcher));
		LOGGER.info("{} ready", NAME);
	}

	private static void registerCommands(CommandDispatcher<FabricClientCommandSource> dispatcher) {
		// /pathfind walk|warp x y z only draws the route from where the player stands: nothing moves. For looking at a whole
		// route before taking it, and for seeing what a search came up with.
		dispatcher.register(literal("pathfind")
			.then(literal("walk")
				.then(argument("x", IntegerArgumentType.integer())
					.then(argument("y", IntegerArgumentType.integer())
						.then(argument("z", IntegerArgumentType.integer())
							.executes(context -> {
								aotv.clearPreview();
								RouteEditor.end();
								navigation.preview(new BlockPos(IntegerArgumentType.getInteger(context, "x"), IntegerArgumentType.getInteger(context, "y"),
									IntegerArgumentType.getInteger(context, "z")));
								context.getSource().sendFeedback(Component.literal(NAME + ": finding the walking route..."));
								return 1;
							})))))
			.then(literal("warp")
				.then(argument("x", IntegerArgumentType.integer())
					.then(argument("y", IntegerArgumentType.integer())
						.then(argument("z", IntegerArgumentType.integer())
							.executes(context -> {
								navigation.stop();
								String problem = aotv.preview(new BlockPos(IntegerArgumentType.getInteger(context, "x"), IntegerArgumentType.getInteger(context, "y"),
									IntegerArgumentType.getInteger(context, "z")));
								if (problem != null) {
									context.getSource().sendError(Component.literal(NAME + ": " + problem));
									return 0;
								}
								context.getSource().sendFeedback(Component.literal(NAME + ": finding the teleport route..."));
								return 1;
							})))))
			// Cleaning up a walking route by hand (gui/RouteEditor): edit starts on the route on show, save writes it out.
			.then(literal("edit").executes(context -> {
				String problem = RouteEditor.begin(navigation);
				if (problem != null) {
					context.getSource().sendError(Component.literal(NAME + ": " + problem));
					return 0;
				}
				context.getSource().sendFeedback(Component.literal(NAME + ": editing the route. Look at a box and press "
					+ editDeleteKey.getTranslatedKeyMessage().getString() + " to delete it, press " + editAddKey.getTranslatedKeyMessage().getString()
					+ " to add a node where you look, " + editUndoKey.getTranslatedKeyMessage().getString() + " undoes. /pathfind save [note] when it looks right."));
				return 1;
			}))
			.then(literal("undo").executes(context -> {
				editMessage(context.getSource().getClient(), RouteEditor.editing() ? RouteEditor.undo() : "Not editing a route: /pathfind edit first");
				return 1;
			}))
			.then(literal("save")
				.executes(context -> saveEdit(context.getSource(), ""))
				.then(argument("note", StringArgumentType.greedyString())
					.executes(context -> saveEdit(context.getSource(), StringArgumentType.getString(context, "note")))))
			.then(literal("clear").executes(context -> {
				RouteEditor.end();
				navigation.stop();
				aotv.clearPreview();
				context.getSource().sendFeedback(Component.literal(NAME + ": route cleared"));
				return 1;
			})));
		dispatcher.register(literal("pathwalker")
			.then(literal("goto")
				.then(argument("x", IntegerArgumentType.integer())
					.then(argument("z", IntegerArgumentType.integer())
						.executes(PathWalkerClient::gotoColumn))
					.then(argument("y", IntegerArgumentType.integer())
						.then(argument("z", IntegerArgumentType.integer())
							.executes(PathWalkerClient::gotoPosition)))))
			.then(literal("terrain")
				.then(argument("suite", StringArgumentType.word())
					.suggests(PathWalkerClient::suggestSuites)
					.executes(context -> runTerrain(context.getSource(), StringArgumentType.getString(context, "suite"), ""))
					.then(argument("focus", StringArgumentType.greedyString())
						.executes(context -> runTerrain(context.getSource(), StringArgumentType.getString(context, "suite"), StringArgumentType.getString(context, "focus"))))))
			.then(literal("islands")
				.then(argument("island", StringArgumentType.word())
					.then(argument("suite", StringArgumentType.word())
						.suggests(PathWalkerClient::suggestSuites)
						.executes(context -> runIslandMap(context.getSource(), StringArgumentType.getString(context, "island"), StringArgumentType.getString(context, "suite"))))))
			.then(literal("stop").executes(context -> {
				benchmark.cancel();
				islands.cancel();
				navigation.stop();
				walkMiners.forEach(miner -> miner.stop("Stopped"));
				miners.forEach(miner -> miner.stop("Stopped"));
				farmer.stop("Stopped");
				forager.stop("Stopped");
				return 1;
			}))
			.then(literal("mithril").executes(context -> {
				if (mithrilMiner.isOn()) {
					mithrilMiner.toggle();
				}
				return 1;
			}))
			.then(literal("sand").executes(context -> {
				if (sandMiner.isOn()) {
					sandMiner.toggle();
				}
				return 1;
			}))
			.then(literal("pause").executes(context -> {
				navigation.pause();
				return 1;
			}))
			.then(literal("resume").executes(context -> {
				navigation.resume();
				return 1;
			}))
			.then(literal("aotv").executes(context -> {
				// The test item only has its ability where the mod runs the world too, which is singleplayer.
				Minecraft client = context.getSource().getClient();
				var server = client.getSingleplayerServer();
				if (server == null || client.player == null) {
					context.getSource().sendError(Component.literal("The Aspect of the Void test item only works in singleplayer worlds"));
					return 0;
				}
				java.util.UUID id = client.player.getUUID();
				server.execute(() -> {
					var player = server.getPlayerList().getPlayer(id);
					if (player != null) {
						VoidAspect.give(player);
					}
				});
				context.getSource().sendFeedback(Component.literal(NAME + ": Aspect of the Void added. Right-click to teleport up to 12 blocks; /pathwalker aotv x y z flies there with it."));
				return 1;
			})
				.then(argument("x", IntegerArgumentType.integer())
					.then(argument("y", IntegerArgumentType.integer())
						.then(argument("z", IntegerArgumentType.integer())
							.executes(context -> {
								// Travel by teleport only: its own route through the air, nothing to do with the walker.
								navigation.stop();
								String problem = aotv.start(new BlockPos(IntegerArgumentType.getInteger(context, "x"),
									IntegerArgumentType.getInteger(context, "y"), IntegerArgumentType.getInteger(context, "z")));
								if (problem != null) {
									context.getSource().sendError(Component.literal(NAME + ": " + problem));
									return 0;
								}
								return 1;
							})))))
			.then(literal("status").executes(context -> {
				context.getSource().sendFeedback(Component.literal(NAME + ": " + navigation.statusMessage()));
				return 1;
			}))
			.then(literal("gui").executes(context -> {
				Minecraft client = context.getSource().getClient();
				// Chat closes after a command runs, so open the screen on the next frame.
				client.execute(() -> client.gui.setScreen(new PathWalkerScreen()));
				return 1;
			}))
			.then(literal("bench")
				.executes(context -> runBenchmark(context.getSource(), "both", null))
				.then(argument("mode", StringArgumentType.word())
					.suggests((context, builder) -> {
						builder.suggest("both");
						builder.suggest("expert");
						builder.suggest("v2");
						builder.suggest("v1");
						builder.suggest("pursuit");
						return builder.buildFuture();
					})
					.executes(context -> runBenchmark(context.getSource(), StringArgumentType.getString(context, "mode"), null))
					.then(argument("setup", StringArgumentType.word())
						.suggests((context, builder) -> {
							builder.suggest("all");
							for (BenchmarkRunner.Setup setup : BenchmarkRunner.Setup.values()) {
								builder.suggest(setup.label);
							}
							return builder.buildFuture();
						})
						.executes(context -> runBenchmark(context.getSource(), StringArgumentType.getString(context, "mode"), StringArgumentType.getString(context, "setup")))))));
	}

	/** A route editor's answer, in chat; nothing when it had nothing to say (not editing). */
	private static void editMessage(Minecraft client, String text) {
		if (text != null && client.player != null) {
			client.player.sendSystemMessage(Component.literal(TAG + text));
		}
	}

	private static int saveEdit(FabricClientCommandSource source, String note) {
		if (!RouteEditor.editing()) {
			source.sendError(Component.literal(NAME + ": not editing a route: /pathfind edit first"));
			return 0;
		}
		try {
			java.nio.file.Path file = RouteEditor.save(source.getClient(), note);
			source.sendFeedback(Component.literal(NAME + ": saved the route to " + file));
			return 1;
		} catch (java.io.IOException e) {
			LOGGER.warn("Could not save the edited route", e);
			source.sendError(Component.literal(NAME + ": could not save the route: " + e.getMessage()));
			return 0;
		}
	}

	private static int gotoColumn(CommandContext<FabricClientCommandSource> context) {
		LocalPlayer player = context.getSource().getPlayer();
		navigation.setDestination(new BlockPos(IntegerArgumentType.getInteger(context, "x"), player.getBlockY(), IntegerArgumentType.getInteger(context, "z")));
		return 1;
	}

	private static int gotoPosition(CommandContext<FabricClientCommandSource> context) {
		navigation.setDestination(new BlockPos(
			IntegerArgumentType.getInteger(context, "x"),
			IntegerArgumentType.getInteger(context, "y"),
			IntegerArgumentType.getInteger(context, "z")));
		return 1;
	}

	private static java.util.concurrent.CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> suggestSuites(
		CommandContext<FabricClientCommandSource> context, com.mojang.brigadier.suggestion.SuggestionsBuilder builder
	) {
		for (IslandBenchmark.Suite suite : IslandBenchmark.Suite.values()) {
			builder.suggest(suite.name().toLowerCase());
		}
		return builder.buildFuture();
	}

	private static IslandBenchmark.Suite parseSuite(FabricClientCommandSource source, String name) {
		try {
			return IslandBenchmark.Suite.valueOf(name.toUpperCase());
		} catch (IllegalArgumentException e) {
			source.sendError(Component.literal("Suites are quick, focused, regression and full"));
			return null;
		}
	}

	/** The generic terrain courses are built in the current world, so like the lane benchmark this belongs in a throwaway world. */
	private static int runTerrain(FabricClientCommandSource source, String suiteName, String focus) {
		IslandBenchmark.Suite suite = parseSuite(source, suiteName);
		if (suite == null) {
			return 0;
		}
		List<String> focusList = focus.isBlank() ? List.of() : List.of(focus.trim().split("[ ,]+"));
		return report(source, islands.start(suite, focusList, true, "", List.of()));
	}

	/** Runs an island's routes, taking the current world to be that island's verified map. */
	private static int runIslandMap(FabricClientCommandSource source, String island, String suiteName) {
		IslandBenchmark.Suite suite = parseSuite(source, suiteName);
		if (suite == null) {
			return 0;
		}
		return report(source, islands.start(suite, List.of(island), false, island, List.of()));
	}

	private static int report(FabricClientCommandSource source, String error) {
		if (error != null) {
			source.sendError(Component.literal(error));
			return 0;
		}
		return 1;
	}

	private static int runBenchmark(FabricClientCommandSource source, String mode, String setup) {
		List<BenchmarkRunner.Mode> modes = switch (mode) {
			case "mpc", "expert" -> List.of(BenchmarkRunner.Mode.EXPERT);
			case "v2" -> List.of(BenchmarkRunner.Mode.V2);
			case "pursuit" -> List.of(BenchmarkRunner.Mode.PURSUIT);
			case "v1" -> List.of(BenchmarkRunner.Mode.V1);
			default -> List.of(BenchmarkRunner.Mode.V2, BenchmarkRunner.Mode.EXPERT);
		};
		List<BenchmarkRunner.Setup> setups = List.of(BenchmarkRunner.Setup.STANDARD);
		if (setup != null) {
			if (setup.equals("all")) {
				setups = List.of(BenchmarkRunner.Setup.values());
			} else {
				setups = java.util.Arrays.stream(BenchmarkRunner.Setup.values()).filter(candidate -> candidate.label.equals(setup)).toList();
				if (setups.isEmpty()) {
					source.sendError(Component.literal("Unknown setup: " + setup));
					return 0;
				}
			}
		}
		String error = benchmark.start(modes, setups, List.of());
		if (error != null) {
			source.sendError(Component.literal(error));
			return 0;
		}
		return 1;
	}
}
