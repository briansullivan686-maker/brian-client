package com.voidclient.gui.lab;

import com.voidclient.gui.engine.GuiEngine;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * The GUI Lab's test panel: a button for each test, the whole suite, pause and the emergency stop, the seed (every
 * run draws new layouts from it), and the results of the last run.
 */
public final class GuiLabScreen extends Screen {
	private static final int[] SEED_COUNTS = {1, 3, 5};
	private static final int[] DELAYS = {0, 2, 4, 8, 16};

	public GuiLabScreen() {
		super(Component.literal("GUI Lab"));
	}

	@Override
	protected void init() {
		int x = 8;
		int y = 24;
		int w = 118;
		List<LabTests.Test> tests = LabTests.ALL;
		for (int i = 0; i < tests.size(); i++) {
			LabTests.Test t = tests.get(i);
			int index = i;
			int col = i % 2;
			int row = i / 2;
			addRenderableWidget(Button.builder(Component.literal(t.title()), b -> GuiLabClient.runTests("test " + t.id(), List.of(index), GuiLabClient.seeds(1)))
				.bounds(x + col * (w + 4), y + row * 22, w, 20).tooltip(Tooltip.create(Component.literal(t.about()))).build());
		}
		int by = y + ((tests.size() + 1) / 2) * 22 + 6;
		addRenderableWidget(Button.builder(Component.literal("Run suite (" + GuiLabClient.seedCount() + " seed" + (GuiLabClient.seedCount() > 1 ? "s" : "") + ")"),
			b -> GuiLabClient.runSuite()).bounds(x, by, w, 20).tooltip(Tooltip.create(Component.literal("Every test, on fresh random layouts for each seed."))).build());
		addRenderableWidget(Button.builder(Component.literal("Seeds: " + GuiLabClient.seedCount()), b -> {
			int c = GuiLabClient.seedCount();
			int next = SEED_COUNTS[0];
			for (int i = 0; i < SEED_COUNTS.length; i++) {
				if (SEED_COUNTS[i] == c) {
					next = SEED_COUNTS[(i + 1) % SEED_COUNTS.length];
				}
			}
			GuiLabClient.seedCount(next);
			rebuildWidgets();
		}).bounds(x + w + 4, by, w, 20).build());
		by += 22;
		addRenderableWidget(Button.builder(Component.literal("New seed (" + GuiLabClient.baseSeed() + ")"), b -> {
			GuiLabClient.newSeed();
			rebuildWidgets();
		}).bounds(x, by, w, 20).build());
		addRenderableWidget(Button.builder(Component.literal("Step delay: " + GuiLabClient.engine().stepDelay() + " ticks"), b -> {
			int c = GuiLabClient.engine().stepDelay();
			int next = DELAYS[0];
			for (int i = 0; i < DELAYS.length; i++) {
				if (DELAYS[i] == c) {
					next = DELAYS[(i + 1) % DELAYS.length];
				}
			}
			GuiLabClient.engine().stepDelay(next);
			rebuildWidgets();
		}).bounds(x + w + 4, by, w, 20).build());
		by += 22;
		GuiEngine e = GuiLabClient.engine();
		addRenderableWidget(Button.builder(Component.literal(e.pausedOrPausing() ? "Resume" : "Pause"), b -> {
			GuiLabClient.engine().togglePause();
			rebuildWidgets();
		}).bounds(x, by, w, 20).build());
		addRenderableWidget(Button.builder(Component.literal("EMERGENCY STOP"), b -> GuiLabClient.emergencyStop("emergency stop button"))
			.bounds(x + w + 4, by, w, 20).tooltip(Tooltip.create(Component.literal("Stops the engine at once: no click after this. Key: " + GuiLabClient.stopKeyName()))).build());
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
		super.extractRenderState(g, mouseX, mouseY, partialTick);
		g.text(font, "GUI Lab - Inventory and GUI Engine tests", 8, 8, LabPanel.EDGE, true);
		int x = 8 + 2 * 122 + 8;
		int y = 24;
		int w = Math.max(120, width - x - 8);
		int bottom = LabPanel.draw(g, minecraft, x, y, w);
		y = bottom + 6;
		List<LabSuite.Result> results = GuiLabClient.suite().lastRun();
		if (results.isEmpty()) {
			return;
		}
		// One line a test (over every seed of the run): passes, then the average and the slowest time; failures after, one each.
		java.util.Map<String, double[]> byTest = new java.util.LinkedHashMap<>();
		java.util.List<LabSuite.Result> failed = new java.util.ArrayList<>();
		java.util.Set<Long> seeds = new java.util.TreeSet<>();
		for (LabSuite.Result r : results) {
			double[] t = byTest.computeIfAbsent(r.test(), k -> new double[4]);
			t[0] += r.pass() ? 1 : 0;
			t[1] += 1;
			t[2] += r.ms();
			t[3] = Math.max(t[3], r.ms());
			seeds.add(r.seed());
			if (!r.pass()) {
				failed.add(r);
			}
		}
		int lines = 1 + byTest.size() + failed.size();
		int h = Math.min(height - y - 4, lines * 10 + 6);
		g.fill(x, y, x + w, y + h, LabPanel.BG);
		int ty = y + 4;
		g.text(font, "Last run: " + results.size() + " results, seeds " + seeds, x + 4, ty, LabPanel.WHITE, false);
		ty += 10;
		for (java.util.Map.Entry<String, double[]> e : byTest.entrySet()) {
			double[] t = e.getValue();
			boolean all = t[0] == t[1];
			if (ty > y + h - 10) {
				break;
			}
			int c = all ? LabPanel.GREEN : LabPanel.RED;
			g.text(font, (all ? "PASS " : "FAIL ") + (int) t[0] + "/" + (int) t[1], x + 4, ty, c, false);
			g.text(font, e.getKey(), x + 64, ty, c, false);
			g.text(font, String.format(Locale.ROOT, "avg %.0f ms", t[2] / t[1]), x + 160, ty, c, false);
			g.text(font, String.format(Locale.ROOT, "slowest %.0f ms", t[3]), x + 240, ty, c, false);
			ty += 10;
		}
		for (LabSuite.Result r : failed) {
			if (ty > y + h - 10) {
				break;
			}
			g.text(font, font.plainSubstrByWidth("FAIL " + r.test() + " seed " + r.seed() + ": " + r.actual(), w - 8), x + 4, ty, LabPanel.RED, false);
			ty += 10;
		}
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
