package com.pathwalker.gui;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.PathWalkerConfig;
import com.pathwalker.hand.model.Settings;
import com.pathwalker.navigation.NavigationController;
import com.pathwalker.view.Hand;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/** Destination entry, trip controls and settings. */
public final class PathWalkerScreen extends Screen {
	private static final int FIELD_WIDTH = 60;
	private static final int ROW_HEIGHT = 22;
	/** The rows of the screen, the destination fields first and Done last. */
	private static final int ROWS = 11;
	private static final int BUTTON_HEIGHT = 20;
	private static final int TEXT_COLOR = 0xFFFFFFFF;
	private static final int ERROR_COLOR = 0xFFFF6B6B;
	private static final int[] HORIZON_STEPS = {10, 12, 16, 20, 24, 30, 40};
	private static final double[] MARGIN_STEPS = {0.0, 0.1, 0.2, 0.3};
	private static final double[] AGGRESSION_STEPS = {0.0, 0.25, 0.5, 0.75, 1.0};

	private EditBox xField;
	private EditBox yField;
	private EditBox zField;
	private String error = "";
	/** The AOTV speed slider was moved: PathWalker's own settings are to be saved when the screen is left. */
	private boolean speedChanged;

	public PathWalkerScreen() {
		super(Component.literal(com.pathwalker.PathWalkerClient.NAME));
		// What the trainer's /hand smooth and /hand speed last wrote is what the sliders start at: the file is one and the same.
		PathWalkerClient.hand().readSettings();
	}

	@Override
	protected void init() {
		NavigationController navigation = PathWalkerClient.navigation();
		PathWalkerConfig config = navigation.config();
		int center = width / 2;
		int y = 32;
		// The rows are as far apart as the window has room for, so the last of them is not below its edge where that can be helped.
		int room = height - y - BUTTON_HEIGHT;
		int row = Math.clamp(room / (ROWS - 1), BUTTON_HEIGHT, ROW_HEIGHT);
		int gap = room - row * (ROWS - 1) >= 2 ? 2 : 0;

		BlockPos initial = navigation.destination() != null
			? navigation.destination()
			: minecraft.player != null ? minecraft.player.blockPosition() : BlockPos.ZERO;
		xField = coordinateField(center - 96, y, "X", initial.getX());
		yField = coordinateField(center - 30, y, "Y", initial.getY());
		zField = coordinateField(center + 36, y, "Z", initial.getZ());
		y += row;

		addRenderableWidget(Button.builder(Component.literal("Use my position"), b -> fillFromPlayer()).bounds(center - 154, y, 150, BUTTON_HEIGHT).build());
		addRenderableWidget(Button.builder(Component.literal("Use crosshair block"), b -> fillFromCrosshair()).bounds(center + 4, y, 150, BUTTON_HEIGHT).build());
		y += row;

		addRenderableWidget(Button.builder(Component.literal("Go"), b -> go()).bounds(center - 154, y, 74, BUTTON_HEIGHT).build());
		addRenderableWidget(Button.builder(Component.literal("Pause"), b -> navigation.pause()).bounds(center - 76, y, 74, BUTTON_HEIGHT).build());
		addRenderableWidget(Button.builder(Component.literal("Resume"), b -> navigation.resume()).bounds(center + 2, y, 74, BUTTON_HEIGHT).build());
		addRenderableWidget(Button.builder(Component.literal("Stop"), b -> navigation.stop()).bounds(center + 80, y, 74, BUTTON_HEIGHT).build());
		y += row + gap;

		toggle(center - 154, y, "Predictive movement", c -> c.useMpc, (c, v) -> c.useMpc = v, config);
		toggle(center + 4, y, "Parkour jumps", c -> c.allowParkour, (c, v) -> c.allowParkour = v, config);
		y += row;
		toggle(center - 154, y, "Sprint jumping", c -> c.allowSprintJumping, (c, v) -> c.allowSprintJumping = v, config);
		toggle(center + 4, y, "Show path", c -> c.showPath, (c, v) -> c.showPath = v, config);
		y += row;
		if (DebugOverlay.FOR_DEVELOPMENT) {
			toggle(center - 154, y, "Debug overlay", c -> c.showDebugOverlay, (c, v) -> c.showDebugOverlay = v, config);
		} else {
			// Players see the trip on the status HUD (Right Shift, Pathfinding); this places it.
			addRenderableWidget(Button.builder(Component.literal("Move status HUD…"), b -> minecraft.gui.setScreen(com.brian.pathwalker.config.hud.ui.HudElementEditorUI.INSTANCE))
				.bounds(center - 154, y, 150, BUTTON_HEIGHT).build());
		}
		toggle(center + 4, y, "Pause on keypress", c -> c.pauseOnManualInput, (c, v) -> c.pauseOnManualInput = v, config);
		y += row;

		cycle(center - 154, y, 150, () -> "Max safe fall: +" + config.maxFallBlocks + " blocks", () -> config.maxFallBlocks = config.maxFallBlocks >= 6 ? 1 : config.maxFallBlocks + 1, config);
		cycle(center + 4, y, 150, () -> "Prediction horizon: " + config.horizonTicks + " ticks", () -> config.horizonTicks = nextInt(HORIZON_STEPS, config.horizonTicks), config);
		y += row;
		cycle(center - 154, y, 150, () -> "Safety margin: " + config.safetyMargin + " blocks", () -> config.safetyMargin = nextDouble(MARGIN_STEPS, config.safetyMargin), config);
		cycle(center + 4, y, 150, () -> "Aggressiveness: " + (int) (config.aggressiveness * 100.0) + "%", () -> config.aggressiveness = nextDouble(AGGRESSION_STEPS, config.aggressiveness), config);
		y += row;
		toggle(center - 154, y, "Expert movement", c -> c.expertMovement, (c, v) -> c.expertMovement = v, config);
		addRenderableWidget(Button.builder(Component.literal("Route visuals…"), b -> minecraft.gui.setScreen(new RouteVisualScreen(this))).bounds(center + 4, y, 150, BUTTON_HEIGHT).build());
		y += row;
		// How the hand model's turns are played: the trainer's own two sliders, on the settings file the trainer reads too.
		Hand hand = PathWalkerClient.hand();
		// Three side by side, a little wider than the rest where the window has the room: the smoothness of every turn, and a
		// speed for each of the two ways of travelling.
		int wide = Math.min(150, (width - 28) / 3);
		int left = center - (3 * wide + 8) / 2;
		addRenderableWidget(new Times(left, y, wide, "Turn smoothness", hand.keptSmoothness(),
			"How tidy the hand model's turns are. 0.50x: your hand as it is, overshoots and corrections and all. 1.00x: those are half the size. 2.00x: a quarter. "
				+ "The same setting as the trainer's /hand smooth. Counts from the next turn.") {
			@Override
			void set(double times) {
				hand.smoothness(times);
			}
		});
		addRenderableWidget(new Times(left + wide + 4, y, wide, "Walk turn speed", Settings.kept(config.walkTurnSpeed),
			"How fast the view comes round when walking. 1.00x: as it always has. 2.00x: every turn in about half the time. 0.50x: in about twice. "
				+ "The walker goes where the view points, so a slower view takes corners wider. The same setting as Rotations in the Right Shift menu.") {
			@Override
			void set(double times) {
				config.walkTurnSpeed = times;
				speedChanged = true;
			}
		});
		addRenderableWidget(new Times(left + 2 * (wide + 4), y, wide, "AOTV turn speed", Settings.kept(config.aotvTurnSpeed),
			"How fast the hand turns and clicks when travelling by Aspect of the Void. 1.00x: your own speed. 2.00x: every turn in half the time. "
				+ "The player is falling for as long as a turn takes, so a slower hand drops further between clicks. Counts from the next turn.") {
			@Override
			void set(double times) {
				config.aotvTurnSpeed = times;
				speedChanged = true;
			}
		});
		y += row;
		addRenderableWidget(Button.builder(Component.literal("Done"), b -> onClose()).bounds(center - 75, y, 150, BUTTON_HEIGHT).build());
	}

	/** Where on a slider a multiplier sits: the least at the left end, 1 in the middle, the most at the right end. As the trainer's screen has it. */
	private static double place(double times) {
		return Math.clamp(Math.log(times / Settings.LEAST) / Math.log(Settings.MOST / Settings.LEAST), 0.0, 1.0);
	}

	/** The multiplier at a place on a slider, to the nearest 0.05. */
	private static double times(double place) {
		return Settings.kept(Math.round(Settings.LEAST * Math.pow(Settings.MOST / Settings.LEAST, place) * 20.0) / 20.0);
	}

	/**
	 * A slider of one of the hand's settings, in the form of the trainer's own (TurnSettingsScreen): 0.50x to 2.00x
	 * with 1.00x in the middle, in steps of 0.05. What it is set to counts from the next turn the model makes, and is kept
	 * in the file when the screen is left.
	 */
	private abstract static class Times extends AbstractSliderButton {
		private final String name;

		Times(int x, int y, int width, String name, double now, String what) {
			super(x, y, width, BUTTON_HEIGHT, Component.empty(), place(now));
			this.name = name;
			setTooltip(Tooltip.create(Component.literal(what)));
			updateMessage();
		}

		@Override
		protected void updateMessage() {
			setMessage(Component.literal(String.format(Locale.ROOT, "%s: %.2fx", name, times(value))));
		}

		@Override
		protected void applyValue() {
			double times = times(value);
			value = place(times);
			set(times);
		}

		abstract void set(double times);
	}

	private static int nextInt(int[] steps, int current) {
		for (int step : steps) {
			if (step > current) {
				return step;
			}
		}
		return steps[0];
	}

	private static double nextDouble(double[] steps, double current) {
		for (double step : steps) {
			if (step > current + 1.0E-6) {
				return step;
			}
		}
		return steps[0];
	}

	private void cycle(int x, int y, int buttonWidth, Supplier<String> label, Runnable advance, PathWalkerConfig config) {
		addRenderableWidget(Button.builder(Component.literal(label.get()), button -> {
			advance.run();
			config.save();
			button.setMessage(Component.literal(label.get()));
		}).bounds(x, y, buttonWidth, BUTTON_HEIGHT).build());
	}

	private EditBox coordinateField(int x, int y, String name, int value) {
		EditBox box = new EditBox(font, x, y, FIELD_WIDTH, BUTTON_HEIGHT, Component.literal(name));
		box.setMaxLength(9);
		box.setValue(Integer.toString(value));
		return addRenderableWidget(box);
	}

	private void toggle(int x, int y, String name, Function<PathWalkerConfig, Boolean> getter, BooleanSetter setter, PathWalkerConfig config) {
		Function<Boolean, Component> label = on -> Component.literal(name + ": " + (on ? "ON" : "OFF"));
		addRenderableWidget(Button.builder(label.apply(getter.apply(config)), button -> {
			setter.set(config, !getter.apply(config));
			config.save();
			button.setMessage(label.apply(getter.apply(config)));
		}).bounds(x, y, 150, BUTTON_HEIGHT).build());
	}

	private interface BooleanSetter {
		void set(PathWalkerConfig config, boolean value);
	}

	private void fillFromPlayer() {
		if (minecraft.player != null) {
			fill(minecraft.player.blockPosition());
		}
	}

	private void fillFromCrosshair() {
		if (minecraft.player == null) {
			return;
		}
		HitResult hit = minecraft.player.pick(256.0, 1.0F, false);
		if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK) {
			fill(blockHit.getBlockPos().above());
		} else {
			error = "No block in the crosshair";
		}
	}

	/** Sets the destination fields. Also used by the real-game GUI test. */
	public void fill(BlockPos pos) {
		error = "";
		xField.setValue(Integer.toString(pos.getX()));
		yField.setValue(Integer.toString(pos.getY()));
		zField.setValue(Integer.toString(pos.getZ()));
	}

	private void go() {
		try {
			BlockPos goal = new BlockPos(
				Integer.parseInt(xField.getValue().trim()),
				Integer.parseInt(yField.getValue().trim()),
				Integer.parseInt(zField.getValue().trim())
			);
			PathWalkerClient.navigation().setDestination(goal);
			onClose();
		} catch (NumberFormatException e) {
			error = "X, Y and Z must be whole numbers";
		}
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		super.extractRenderState(graphics, mouseX, mouseY, partialTick);
		int center = width / 2;
		graphics.centeredText(font, title, center, 6, TEXT_COLOR);
		String line = error.isEmpty() ? "Destination (X, Y, Z)   Status: " + PathWalkerClient.navigation().statusMessage() : error;
		graphics.centeredText(font, line, center, 19, error.isEmpty() ? TEXT_COLOR : ERROR_COLOR);
	}

	/** However the screen is left (Done, Escape, Go, another screen over it), the sliders are kept: once, not at every step of dragging them. */
	@Override
	public void removed() {
		PathWalkerClient.hand().keep();
		if (speedChanged) {
			PathWalkerClient.navigation().config().save();
			speedChanged = false;
		}
		super.removed();
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
