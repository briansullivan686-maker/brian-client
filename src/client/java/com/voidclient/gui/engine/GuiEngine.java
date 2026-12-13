package com.voidclient.gui.engine;

import com.voidclient.gui.engine.GuiAction.Click;
import com.voidclient.gui.engine.GuiAction.Done;
import com.voidclient.gui.engine.GuiAction.Expand;
import com.voidclient.gui.engine.GuiAction.Expect;
import com.voidclient.gui.engine.GuiAction.Fail;
import com.voidclient.gui.engine.GuiAction.Perform;
import com.voidclient.gui.engine.GuiAction.Step;
import com.voidclient.gui.engine.GuiAction.Verdict;
import com.voidclient.gui.engine.MenuRecognizer.Recognized;
import com.voidclient.gui.mixin.ContainerScreenInvoker;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.world.inventory.Slot;

/**
 * The Inventory and GUI Engine. Runs a list of {@link GuiAction}s one at a time, every client tick:
 *
 * <ol>
 * <li>waits until the screen has held still for a couple of ticks (menus that fill in or rearrange settle first),</li>
 * <li>checks the screen is the one the action begins on, and stops if it is not,</li>
 * <li>has the action find its item on the screen as it is now and clicks it through the screen's own slot click,</li>
 * <li>verifies the expected result, held for two ticks after the server has had time to answer, before the next action.</li>
 * </ol>
 *
 * A failed check stops the list there. A screen nobody asked for (a menu opening by itself, or the menu closing) stops
 * it at once without another click. Pause holds before the next click; the emergency stop ends everything at once.
 * Runs only where {@link GuiGate} allows, and checks that every tick.
 */
public final class GuiEngine {
	public enum State {
		IDLE("Idle"), WAITING("Waiting for the screen to settle"), VERIFYING("Verifying"), PAUSED("Paused"), DONE("Done"),
		FAILED("Failed"), HALTED("Stopped: unexpected screen"), STOPPED("Emergency stopped"), REFUSED("Refused");

		public final String label;

		State(String label) {
			this.label = label;
		}

		public boolean busy() {
			return this == WAITING || this == VERIFYING || this == PAUSED;
		}
	}

	/** One action as it went. */
	public record Record(int index, String action, String screen, String target, String expected, String actual, boolean ok, long micros, int ticks) {
		public double ms() {
			return micros / 1000.0;
		}
	}

	private static final int SETTLE_TICKS = 2;
	private static final int HOLD_TICKS = 2;
	private static final int CLOSED_GRACE_TICKS = 30;
	private static final int STRANGER_GRACE_TICKS = 3;

	private final MenuRecognizer recognizer;
	private final Deque<GuiAction> queue = new ArrayDeque<>();
	private final List<Record> records = new ArrayList<>();
	private State state = State.IDLE;
	private String plan = "";
	private String reason = "";
	private boolean pauseWanted;
	private int stepDelay = 4;
	private int wait;
	private int stillTicks;
	private int lastSignature;

	// The action in hand.
	private GuiAction action;
	private int actionIndex;
	private String target = "";
	private String expected = "";
	private String actual = "";
	private GuiAction.Check check;
	private Expect after;
	private ScreenSnapshot before;
	private int timeout;
	private int ticksSince;
	private int okTicks;
	private int closedTicks;
	private int strangerTicks;
	private long actedNanos;
	private int targetSlot = -1;
	/** The window the last verified action left open, -1 for none; anything else showing up between actions is unexpected. */
	private int knownContainer = -2;
	private boolean knownScreen;
	private int strayTicks;

	private ScreenSnapshot lastSnapshot;
	private Recognized lastMenu = Recognized.NONE;
	private int clicks;
	private long planStartNanos;
	private long planMicros;
	private Runnable onEnd;

	public GuiEngine(MenuRecognizer recognizer) {
		this.recognizer = recognizer;
	}

	public MenuRecognizer recognizer() {
		return recognizer;
	}

	/** Ticks to wait after each verified action before the next (0 = straight on). */
	public void stepDelay(int ticks) {
		stepDelay = Math.max(0, ticks);
	}

	public int stepDelay() {
		return stepDelay;
	}

	/** Starts a list of actions. Returns null when started, or why not. */
	public String run(String name, List<GuiAction> actions, Runnable onEnd) {
		Minecraft mc = Minecraft.getInstance();
		if (state.busy()) {
			return "already running " + plan;
		}
		GuiGate.Decision gate = GuiGate.now(mc);
		records.clear();
		queue.clear();
		queue.addAll(actions);
		plan = name;
		actionIndex = 0;
		clicks = 0;
		action = null;
		pauseWanted = false;
		knownContainer = -2;
		this.onEnd = onEnd;
		planStartNanos = System.nanoTime();
		planMicros = 0;
		if (!gate.allowed()) {
			end(State.REFUSED, "automated clicking is not allowed here: " + gate.why());
			return reason;
		}
		reason = "";
		state = State.WAITING;
		wait = 0;
		stillTicks = 0;
		return null;
	}

	public void pause() {
		pauseWanted = true;
	}

	public void resume() {
		pauseWanted = false;
		if (state == State.PAUSED) {
			state = State.WAITING;
			stillTicks = 0;
		}
	}

	public void togglePause() {
		if (pauseWanted) {
			resume();
		} else {
			pause();
		}
	}

	/** Ends everything at once. No click is sent after this; what the cursor holds stays there for the player. */
	public void emergencyStop(String why) {
		if (state.busy()) {
			end(State.STOPPED, why);
		}
	}

	public void tick(Minecraft mc) {
		ScreenSnapshot now = ScreenSnapshot.take(mc);
		Recognized menu = recognizer.recognize(now);
		lastSnapshot = now;
		lastMenu = menu;
		if (!state.busy()) {
			return;
		}
		GuiGate.Decision gate = GuiGate.now(mc);
		if (!gate.allowed()) {
			end(State.REFUSED, "no longer allowed: " + gate.why());
			return;
		}
		if (state == State.VERIFYING) {
			verify(now, menu);
			return;
		}
		// Between actions: nothing we did can change the screen now, so any change is someone else's.
		if (knownContainer != -2 && (now.containerId != knownContainer || now.hasScreen() != knownScreen)) {
			if (++strayTicks >= 2) {
				end(State.HALTED, "between actions the screen became " + now.describe() + " (" + menu.describe() + ")");
			}
			return;
		}
		strayTicks = 0;
		if (pauseWanted) {
			state = State.PAUSED;
			return;
		}
		if (now.signature() == lastSignature) {
			stillTicks++;
		} else {
			stillTicks = 0;
			lastSignature = now.signature();
		}
		if (wait > 0) {
			wait--;
			return;
		}
		if (stillTicks < SETTLE_TICKS) {
			return;
		}
		if (action == null) {
			if (queue.isEmpty()) {
				end(State.DONE, "all " + records.size() + " actions verified");
				return;
			}
			action = queue.poll();
		}
		Expect startsOn = action.startsOn();
		if (!startsOn.matches(now, menu)) {
			end(State.HALTED, action.name + " begins on " + startsOn + " but the screen is " + now.describe() + " (" + menu.describe() + ")");
			return;
		}
		Step step = action.plan(now, menu);
		switch (step) {
			case Done done -> {
				records.add(new Record(++actionIndex, action.name, menu.describe(), "-", "already so", done.actual(), true, 0, 0));
				actual = done.actual();
				expected = "already so";
				action = null;
			}
			case Fail fail -> {
				records.add(new Record(++actionIndex, action.name, menu.describe(), "-", "possible", fail.why(), false, 0, 0));
				actual = fail.why();
				end(State.FAILED, fail.why());
			}
			case Expand expand -> {
				List<GuiAction> list = expand.actions();
				for (int i = list.size() - 1; i >= 0; i--) {
					queue.addFirst(list.get(i));
				}
				action = null;
			}
			case Click click -> act(mc, now, click.target(), click.expected(), click.check(), click.after(), click.timeoutTicks(), click.slot(), () -> click(mc, now, click));
			case Perform perform -> act(mc, now, perform.target(), perform.expected(), perform.check(), perform.after(), perform.timeoutTicks(), -1, perform.run());
		}
	}

	private void act(Minecraft mc, ScreenSnapshot now, String target, String expected, GuiAction.Check check, Expect after, int timeout, int slot, Runnable doIt) {
		this.target = target;
		this.expected = expected;
		this.actual = "";
		this.check = check;
		this.after = after;
		this.before = now;
		this.timeout = timeout;
		this.targetSlot = slot;
		ticksSince = 0;
		okTicks = 0;
		closedTicks = 0;
		strangerTicks = 0;
		actedNanos = System.nanoTime();
		try {
			doIt.run();
		} catch (RuntimeException e) {
			records.add(new Record(++actionIndex, action.name, lastMenu.describe(), target, expected, "could not act: " + e, false, 0, 0));
			end(State.FAILED, "could not act: " + e.getMessage());
			return;
		}
		if (state.busy()) {
			state = State.VERIFYING;
		}
	}

	/** The click itself: the screen's own slot click, on the window it was planned for. */
	private void click(Minecraft mc, ScreenSnapshot planned, Click click) {
		if (!(mc.gui.screen() instanceof AbstractContainerScreen<?> screen) || screen.getMenu().containerId != planned.containerId) {
			throw new IllegalStateException("the menu changed before the click");
		}
		Slot slot = screen.getMenu().getSlot(click.slot());
		((ContainerScreenInvoker) screen).voidgui$slotClicked(slot, click.slot(), click.button(), click.input());
		clicks++;
	}

	private void verify(ScreenSnapshot now, Recognized menu) {
		ticksSince++;
		// Is this a screen we were expecting?
		boolean sameWindow = now.isContainer() && now.containerId == before.containerId;
		switch (after.kind) {
			case SAME -> {
				if (!sameWindow && !(before.playerInventoryScreen && now.playerInventoryScreen)) {
					fail(State.HALTED, "expected the same screen, but it became " + now.describe() + " (" + menu.describe() + ")", now);
					return;
				}
			}
			case CLOSED -> {
				if (now.hasScreen() && !sameWindow && !(before.hasScreen() && now.screenClass.equals(before.screenClass) && now.title.equals(before.title))) {
					fail(State.HALTED, "expected the screen to close, but " + now.describe() + " opened", now);
					return;
				}
			}
			case MENU, ANY_CONTAINER -> {
				if (!now.hasScreen()) {
					if (before.hasScreen() && ++closedTicks > CLOSED_GRACE_TICKS) {
						fail(State.HALTED, "expected " + after + ", but the screen closed", now);
						return;
					}
				} else if (!sameWindow && !after.matches(now, menu)) {
					if (++strangerTicks > STRANGER_GRACE_TICKS) {
						fail(State.HALTED, "expected " + after + ", but " + now.describe() + " (" + menu.describe() + ") opened", now);
						return;
					}
				} else {
					strangerTicks = 0;
				}
			}
		}
		Verdict v = after.kind == Expect.Kind.SAME || after.matches(now, menu) ? check.verify(before, now, menu) : GuiAction.Verdict.no(now.describe());
		actual = v.actual();
		okTicks = v.ok() ? okTicks + 1 : 0;
		if (okTicks >= HOLD_TICKS && ticksSince >= settleTicks()) {
			long micros = (System.nanoTime() - actedNanos) / 1000;
			records.add(new Record(++actionIndex, action.name, menu.describe(), target, expected, actual, true, micros, ticksSince));
			action = null;
			targetSlot = -1;
			knownContainer = now.isContainer() ? now.containerId : -1;
			knownScreen = now.hasScreen();
			strayTicks = 0;
			state = pauseWanted ? State.PAUSED : State.WAITING;
			wait = stepDelay;
			stillTicks = 0;
			return;
		}
		if (ticksSince >= timeout) {
			fail(State.FAILED, "not verified in " + timeout + " ticks: expected " + expected + ", got " + actual, now);
		}
	}

	/** Ticks to give the server to answer before a check counts: two, more on a slow connection. */
	private int settleTicks() {
		Minecraft mc = Minecraft.getInstance();
		int ping = 0;
		if (mc.getConnection() != null && mc.player != null) {
			PlayerInfo info = mc.getConnection().getPlayerInfo(mc.player.getUUID());
			if (info != null) {
				ping = info.getLatency();
			}
		}
		return 2 + (int) Math.ceil(ping / 50.0);
	}

	private void fail(State how, String why, ScreenSnapshot now) {
		long micros = (System.nanoTime() - actedNanos) / 1000;
		records.add(new Record(++actionIndex, action.name, lastMenu.describe(), target, expected, actual.isEmpty() ? now.describe() : actual, false, micros, ticksSince));
		end(how, why);
	}

	private void end(State how, String why) {
		state = how;
		reason = why;
		queue.clear();
		action = null;
		targetSlot = -1;
		planMicros = (System.nanoTime() - planStartNanos) / 1000;
		Runnable r = onEnd;
		onEnd = null;
		if (r != null) {
			r.run();
		}
	}

	// What the test panel shows.

	public State state() {
		return state;
	}

	public boolean pausedOrPausing() {
		return pauseWanted;
	}

	public String plan() {
		return plan;
	}

	public String reason() {
		return reason;
	}

	public String currentAction() {
		return action == null ? (queue.isEmpty() ? "-" : "next: " + queue.peek().name) : action.name;
	}

	public String target() {
		return target;
	}

	public String expected() {
		return expected;
	}

	public String actual() {
		return actual;
	}

	public int targetSlot() {
		return targetSlot;
	}

	public int verifyTicks() {
		return ticksSince;
	}

	public List<Record> records() {
		return List.copyOf(records);
	}

	public int clicks() {
		return clicks;
	}

	public int actionsLeft() {
		return queue.size() + (action == null ? 0 : 1);
	}

	public ScreenSnapshot lastSnapshot() {
		return lastSnapshot;
	}

	public Recognized lastMenu() {
		return lastMenu;
	}

	public double planMs() {
		return (state.busy() ? (System.nanoTime() - planStartNanos) / 1000 : planMicros) / 1000.0;
	}
}
