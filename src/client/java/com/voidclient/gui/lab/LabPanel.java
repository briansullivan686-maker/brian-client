package com.voidclient.gui.lab;

import com.voidclient.gui.engine.GuiEngine;
import com.voidclient.gui.engine.GuiGate;
import com.voidclient.gui.engine.MenuRecognizer.Recognized;
import com.voidclient.gui.engine.ScreenSnapshot;
import com.voidclient.gui.mixin.ContainerScreenInvoker;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.Slot;

/**
 * The live test panel drawn beside whatever screen is open (and on the HUD with none): the screen and the menu the
 * engine recognized, what it sees, the action, its state, what is expected and what is there, pass or fail, and the time.
 */
public final class LabPanel {
	static final int BG = 0xD0101018;
	static final int EDGE = 0xFF7A5CFF;
	static final int WHITE = 0xFFFFFFFF;
	static final int GREY = 0xFFAAAAB4;
	static final int GREEN = 0xFF55E07A;
	static final int RED = 0xFFFF5A5A;
	static final int YELLOW = 0xFFFFD34D;
	static final int BLUE = 0xFF6EC8FF;

	private LabPanel() {
	}

	/**
	 * Whether the panel has anything to show: while the lab's tests run, or while the engine works on something else from
	 * the lab (with Show the panel on). Never for the Buy button, and not once the engine is done: the user, 2026-12-13,
	 * "make this go away for me because im not debuging it im just playing".
	 */
	public static boolean shown() {
		GuiEngine e = GuiLabClient.engine();
		return GuiLabClient.suite().running() || e.state().busy() && !e.plan().startsWith("Buy ") && GuiLabClient.panelPinned();
	}

	/** The panel at the left edge, {@code width} wide. Returns its bottom. */
	public static int draw(GuiGraphicsExtractor g, Minecraft mc, int x, int y, int width) {
		Font font = mc.font;
		GuiEngine e = GuiLabClient.engine();
		LabSuite suite = GuiLabClient.suite();
		List<Line> lines = new ArrayList<>();
		lines.add(new Line("GUI LAB" + (suite.running() ? "  seed " + suite.currentSeed() : ""), EDGE));
		if (suite.running()) {
			lines.add(new Line("Test: " + suite.currentTest() + " - " + suite.currentTitle() + "  (" + suite.left() + " left)", WHITE));
		}
		GuiGate.Decision gate = GuiGate.now(mc);
		lines.add(new Line("Allowed: " + (gate.allowed() ? "yes, " : "NO, ") + gate.why(), gate.allowed() ? GREY : RED));
		ScreenSnapshot s = e.lastSnapshot();
		Recognized menu = e.lastMenu();
		if (s != null) {
			lines.add(new Line("Screen: " + s.describe(), WHITE));
			lines.add(new Line("Menu: " + menu.describe() + (menu.hasNext() ? "  [next page]" : "") + (menu.hasPrevious() ? "  [prev page]" : ""), BLUE));
			int own = 0;
			int mine = 0;
			for (ScreenSnapshot.SlotItem it : s.slots) {
				if (!it.empty()) {
					if (it.region() == ScreenSnapshot.Region.CONTAINER) {
						own++;
					} else {
						mine++;
					}
				}
			}
			lines.add(new Line("Items: " + own + " in the menu, " + mine + " in the inventory" + (s.carried.empty() ? "" : ", cursor: " + s.carried.describe()), GREY));
			int shownItems = 0;
			for (ScreenSnapshot.SlotItem it : s.slots) {
				if (!it.empty() && it.region() == ScreenSnapshot.Region.CONTAINER && shownItems < 5) {
					lines.add(new Line("  slot " + it.slot() + ": " + it.describe(), it.slot() == e.targetSlot() ? YELLOW : GREY));
					shownItems++;
				}
			}
		}
		lines.add(new Line("Plan: " + e.plan() + "  (" + e.actionsLeft() + " left)", GREY));
		lines.add(new Line("Action: " + e.currentAction(), WHITE));
		lines.add(new Line((e.state() == GuiEngine.State.VERIFYING ? "Target: " : "Last target: ") + e.target(), YELLOW));
		int stateColor = switch (e.state()) {
			case DONE -> GREEN;
			case FAILED, HALTED, STOPPED, REFUSED -> RED;
			case PAUSED -> YELLOW;
			default -> WHITE;
		};
		lines.add(new Line("State: " + e.state().label + (e.state() == GuiEngine.State.VERIFYING ? " (tick " + e.verifyTicks() + ")" : "")
			+ (e.pausedOrPausing() && e.state() != GuiEngine.State.PAUSED ? " (pausing)" : ""), stateColor));
		if (!e.reason().isEmpty()) {
			lines.add(new Line("  " + e.reason(), stateColor));
		}
		lines.add(new Line("Expected result: " + e.expected(), WHITE));
		lines.add(new Line("Actual result: " + e.actual(), WHITE));
		List<GuiEngine.Record> records = e.records();
		if (!records.isEmpty()) {
			GuiEngine.Record r = records.get(records.size() - 1);
			lines.add(new Line("Last: " + (r.ok() ? "SUCCESS" : "FAILURE") + String.format(Locale.ROOT, "  %.0f ms (%d ticks)  ", r.ms(), r.ticks()) + r.action(), r.ok() ? GREEN : RED));
		}
		lines.add(new Line(String.format(Locale.ROOT, "Plan time: %.0f ms, %d actions, %d clicks", e.planMs(), records.size(), e.clicks()), GREY));
		int pass = 0;
		int fail = 0;
		for (LabSuite.Result r : suite.lastRun()) {
			if (r.pass()) {
				pass++;
			} else {
				fail++;
			}
		}
		if (pass + fail > 0) {
			lines.add(new Line("Tests: " + pass + " passed, " + fail + " failed", fail == 0 ? GREEN : RED));
		}
		lines.add(new Line("[" + GuiLabClient.stopKeyName() + "] emergency stop   [" + GuiLabClient.pauseKeyName() + "] pause", GREY));

		int h = lines.size() * 10 + 6;
		g.fill(x, y, x + width, y + h, BG);
		g.outline(x, y, width, h, EDGE);
		int ty = y + 4;
		for (Line l : lines) {
			g.text(font, font.plainSubstrByWidth(l.text, width - 8), x + 4, ty, l.color, false);
			ty += 10;
		}
		return y + h;
	}

	/** On a container screen: a box round the slot the engine is about to click or checking. */
	public static void markSlot(GuiGraphicsExtractor g, AbstractContainerScreen<?> screen) {
		GuiEngine e = GuiLabClient.engine();
		int slotId = e.targetSlot();
		if (slotId < 0 || slotId >= screen.getMenu().slots.size()) {
			return;
		}
		Slot slot = screen.getMenu().getSlot(slotId);
		ContainerScreenInvoker at = (ContainerScreenInvoker) screen;
		int x = at.voidgui$leftPos() + slot.x;
		int y = at.voidgui$topPos() + slot.y;
		int color = e.state() == GuiEngine.State.VERIFYING ? YELLOW : BLUE;
		g.nextStratum();
		g.fill(x, y, x + 16, y + 16, (color & 0x00FFFFFF) | 0x50000000);
		g.outline(x - 1, y - 1, 18, 18, color);
	}

	private record Line(String text, int color) {
	}
}
