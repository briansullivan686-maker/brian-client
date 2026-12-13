package com.voidclient.gui.lab;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.voidclient.gui.engine.GuiEngine;
import com.voidclient.gui.engine.MenuRecognizer;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The GUI Lab: an interactive test bench for the Inventory and GUI Engine (com.voidclient.gui.engine), separate from
 * PathWalker. /guilab (or the Void menu's GUI Lab page) opens the test panel. The lab builds its chests and menus on the
 * single-player world's own server; the engine only ever sees the client's screens and clicks through them.
 *
 * <p>Headless (development): VOID_GUILAB_SEEDS="1,2,3" runs the whole suite once per seed as soon as a world is open,
 * writes benchmark-results/guilab-NAME.csv (VOID_GUILAB_NAME) and closes the game.
 */
public final class GuiLabClient implements ClientModInitializer {
	public static final Logger LOG = LoggerFactory.getLogger("Void GUI Lab");
	private static final MenuRecognizer RECOGNIZER = new MenuRecognizer();
	private static final GuiEngine ENGINE = new GuiEngine(RECOGNIZER);
	private static final LabSuite SUITE = new LabSuite(ENGINE);
	private static final String HEADLESS = System.getenv("VOID_GUILAB_SEEDS");
	private static int stopKey = InputConstants.KEY_END;
	private static int pauseKey = InputConstants.KEY_F8;
	private static boolean stopWasDown;
	private static boolean pauseWasDown;
	private static long baseSeed = System.currentTimeMillis() % 100000;
	private static int seedCount = 1;
	private static boolean pinned = true;
	private static int ticksInWorld;
	private static boolean headlessStarted;
	private static int quitIn = -1;
	private static boolean reopenPanel;

	@Override
	public void onInitializeClient() {
		LabTests.register(RECOGNIZER);
		String delay = System.getenv("VOID_GUILAB_DELAY");
		if (delay != null && !delay.isBlank()) {
			ENGINE.stepDelay(Integer.parseInt(delay.trim()));
		}
		ServerTickEvents.END_SERVER_TICK.register(LabWorld::serverTick);
		ClientTickEvents.END_CLIENT_TICK.register(GuiLabClient::tick);
		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("pathwalker", "gui_lab_panel"), (g, delta) -> {
			Minecraft mc = Minecraft.getInstance();
			if (mc.gui.screen() == null && LabPanel.shown()) {
				LabPanel.draw(g, mc, 4, 4, Math.min(300, mc.getWindow().getGuiScaledWidth() / 2 - 8));
			}
		});
		ScreenEvents.AFTER_INIT.register((client, screen, w, h) -> {
			if (screen instanceof GuiLabScreen) {
				return;
			}
			com.voidclient.gui.tools.BuyButton.addTo(client, screen, w, ENGINE);
			ScreenEvents.afterExtract(screen).register((s, g, mx, my, delta) -> {
				if (!LabPanel.shown()) {
					return;
				}
				int room = screen instanceof AbstractContainerScreen<?> c ? ((com.voidclient.gui.mixin.ContainerScreenInvoker) c).voidgui$leftPos() - 8 : w / 2;
				g.nextStratum();
				LabPanel.draw(g, client, 4, 4, Math.max(140, Math.min(300, room)));
				if (screen instanceof AbstractContainerScreen<?> c) {
					LabPanel.markSlot(g, c);
				}
			});
			if (SUITE.running() || ENGINE.state().busy()) {
				// Pause and stop on the screen itself while the lab runs: clicks on them never reach the menu.
				Button pause = Button.builder(Component.literal(ENGINE.pausedOrPausing() ? "Resume" : "Pause"), b -> ENGINE.togglePause()).bounds(w - 128, h - 48, 120, 20).build();
				Screens.getWidgets(screen).add(pause);
				// The label follows the engine, however it was paused (key, panel, a test).
				ScreenEvents.afterExtract(screen).register((s, g, mx, my, delta) -> pause.setMessage(Component.literal(ENGINE.pausedOrPausing() ? "Resume" : "Pause")));
				Screens.getWidgets(screen).add(Button.builder(Component.literal("EMERGENCY STOP"), b -> emergencyStop("emergency stop button"))
					.bounds(w - 128, h - 26, 120, 20).build());
			}
		});
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, context) -> dispatcher.register(literal("guilab")
			.executes(c -> {
				Minecraft.getInstance().execute(GuiLabClient::openPanel);
				return 1;
			})
			.then(literal("suite").executes(c -> say(runSuite()))
				.then(argument("seed", LongArgumentType.longArg()).executes(c -> {
					baseSeed = LongArgumentType.getLong(c, "seed");
					return say(runSuite());
				})))
			.then(literal("test").then(argument("name", StringArgumentType.word())
				.suggests((c, b) -> {
					LabTests.ALL.forEach(t -> b.suggest(t.id()));
					return b.buildFuture();
				})
				.executes(c -> {
					int i = LabTests.indexOf(StringArgumentType.getString(c, "name"));
					return i < 0 ? say("no such test") : say(runTests("test", List.of(i), seeds(1)));
				})))
			.then(literal("stop").executes(c -> {
				emergencyStop("/guilab stop");
				return 1;
			}))
			.then(literal("pause").executes(c -> {
				ENGINE.pause();
				return 1;
			}))
			.then(literal("resume").executes(c -> {
				ENGINE.resume();
				return 1;
			}))));
		LOG.info("GUI Lab ready (/guilab)");
	}

	private static int say(String problem) {
		Minecraft mc = Minecraft.getInstance();
		if (problem != null && mc.player != null) {
			mc.player.sendSystemMessage(Component.literal("[Void] GUI Lab: " + problem));
		}
		return problem == null ? 1 : 0;
	}

	public static void openPanel() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player != null) {
			mc.gui.setScreen(new GuiLabScreen());
		}
	}

	private static void tick(Minecraft mc) {
		ENGINE.tick(mc);
		SUITE.tick(mc);
		boolean stopDown = stopKey != InputConstants.UNKNOWN.getValue() && InputConstants.isKeyDown(stopKey);
		if (stopDown && !stopWasDown && (ENGINE.state().busy() || SUITE.running())) {
			emergencyStop("emergency stop key");
		}
		stopWasDown = stopDown;
		boolean pauseDown = pauseKey != InputConstants.UNKNOWN.getValue() && InputConstants.isKeyDown(pauseKey);
		if (pauseDown && !pauseWasDown && ENGINE.state().busy()) {
			ENGINE.togglePause();
		}
		pauseWasDown = pauseDown;
		if (reopenPanel && !SUITE.running() && mc.player != null) {
			reopenPanel = false;
			if (mc.gui.screen() == null) {
				openPanel();
			}
		}
		headless(mc);
	}

	private static void headless(Minecraft mc) {
		if (HEADLESS == null || HEADLESS.isBlank()) {
			return;
		}
		if (quitIn >= 0) {
			if (quitIn-- == 0) {
				LOG.info("[guilab] finished");
				mc.stop();
			}
			return;
		}
		if (mc.player == null || headlessStarted) {
			return;
		}
		mc.options.pauseOnLostFocus = false;
		if (++ticksInWorld < 100) {
			return;
		}
		headlessStarted = true;
		mc.options.guiScale().set(2);
		mc.resizeGui();
		List<Long> seeds = new ArrayList<>();
		for (String s : HEADLESS.split(",")) {
			seeds.add(Long.parseLong(s.trim()));
		}
		List<Integer> all = new ArrayList<>();
		String only = System.getenv("VOID_GUILAB_TESTS");
		for (int i = 0; i < LabTests.ALL.size(); i++) {
			if (only == null || only.isBlank() || List.of(only.split(",")).contains(LabTests.ALL.get(i).id())) {
				all.add(i);
			}
		}
		String problem = SUITE.start("headless", all, seeds, results -> {
			String name = System.getenv().getOrDefault("VOID_GUILAB_NAME", "run");
			Path dir = Path.of(System.getenv().getOrDefault("PATHWALKER_PROJECT_DIR", "."), "benchmark-results");
			try {
				LabSuite.writeCsv(dir.resolve("guilab-" + name + ".csv"), results);
			} catch (IOException e) {
				LOG.error("[guilab] could not write the results", e);
			}
			long pass = results.stream().filter(LabSuite.Result::pass).count();
			LOG.info(String.format(Locale.ROOT, "[guilab] RESULT %d/%d passed over %d seeds", pass, results.size(), seeds.size()));
			// End on the test panel with its results, for the recording.
			Minecraft.getInstance().execute(GuiLabClient::openPanel);
			quitIn = 140;
		});
		if (problem != null) {
			LOG.error("[guilab] could not start: {}", problem);
			quitIn = 0;
		}
	}

	public static String runSuite() {
		List<Integer> all = new ArrayList<>();
		for (int i = 0; i < LabTests.ALL.size(); i++) {
			all.add(i);
		}
		return runTests("suite", all, seeds(seedCount));
	}

	public static String runTests(String label, List<Integer> tests, List<Long> seeds) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.gui.screen() instanceof GuiLabScreen) {
			mc.gui.setScreen(null);
		}
		String problem = SUITE.start(label, tests, seeds, results -> {
			long pass = results.stream().filter(LabSuite.Result::pass).count();
			say(pass + "/" + results.size() + " tests passed");
			reopenPanel = HEADLESS == null;
		});
		if (problem != null) {
			say(problem);
		}
		return problem;
	}

	public static List<Long> seeds(int n) {
		List<Long> s = new ArrayList<>();
		for (int i = 0; i < n; i++) {
			s.add(baseSeed + i);
		}
		return s;
	}

	public static void emergencyStop(String why) {
		ENGINE.emergencyStop(why);
		SUITE.stopAll();
	}

	/** A headless run of the lab (tools/guilab-test.ps1): the game never takes the mouse (LabMouseMixin). */
	public static boolean headless() {
		return HEADLESS != null && !HEADLESS.isBlank();
	}

	public static GuiEngine engine() {
		return ENGINE;
	}

	public static LabSuite suite() {
		return SUITE;
	}

	public static MenuRecognizer recognizer() {
		return RECOGNIZER;
	}

	public static boolean panelPinned() {
		return pinned;
	}

	public static void panelPinned(boolean on) {
		pinned = on;
	}

	public static long baseSeed() {
		return baseSeed;
	}

	public static void newSeed() {
		baseSeed = (baseSeed * 6364136223846793005L + 1442695040888963407L >>> 33) % 100000;
	}

	public static int seedCount() {
		return seedCount;
	}

	public static void seedCount(int n) {
		seedCount = Math.max(1, n);
	}

	public static void keys(int stop, int pause) {
		stopKey = stop;
		pauseKey = pause;
	}

	public static String stopKeyName() {
		return keyName(stopKey);
	}

	public static String pauseKeyName() {
		return keyName(pauseKey);
	}

	private static String keyName(int key) {
		return key < 0 ? "none" : InputConstants.Type.KEYBOARD.getOrCreate(key).getDisplayName().getString();
	}
}
