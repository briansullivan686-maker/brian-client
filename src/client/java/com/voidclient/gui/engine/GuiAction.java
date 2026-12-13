package com.voidclient.gui.engine;

import com.voidclient.gui.engine.MenuRecognizer.Recognized;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.world.inventory.ContainerInput;

/**
 * One thing to do in a GUI. An action does not hold slot numbers: each time it is about to act it looks at the screen
 * as it is now ({@link #plan}) and says what to click, what it expects to see afterwards, and how to check it.
 */
public abstract class GuiAction {
	public final String name;

	protected GuiAction(String name) {
		this.name = name;
	}

	/** The screen this action must begin on. Anything else is an unexpected screen and the engine stops. */
	public abstract Expect startsOn();

	/** What to do now, from a fresh look at the screen. */
	public abstract Step plan(ScreenSnapshot now, Recognized menu);

	@Override
	public String toString() {
		return name;
	}

	/** The engine's verdict on one check: whether what was expected is there, and what is there. */
	public record Verdict(boolean ok, String actual) {
		public static Verdict ok(String actual) {
			return new Verdict(true, actual);
		}

		public static Verdict no(String actual) {
			return new Verdict(false, actual);
		}
	}

	/** Compares the screen from just before the action with the screen now. */
	@FunctionalInterface
	public interface Check {
		Verdict verify(ScreenSnapshot before, ScreenSnapshot now, Recognized menu);
	}

	/** A screen the engine expects: the one already open, none, or a menu it recognizes. */
	public static final class Expect {
		public enum Kind { SAME, CLOSED, MENU, ANY_CONTAINER }

		public final Kind kind;
		public final String description;
		private final Predicate<Recognized> menu;

		private Expect(Kind kind, String description, Predicate<Recognized> menu) {
			this.kind = kind;
			this.description = description;
			this.menu = menu;
		}

		/** The same screen stays open (same window). */
		public static Expect same() {
			return new Expect(Kind.SAME, "same screen", r -> true);
		}

		public static Expect closed() {
			return new Expect(Kind.CLOSED, "no screen", r -> false);
		}

		public static Expect anyContainer() {
			return new Expect(Kind.ANY_CONTAINER, "any menu", r -> r.known() || r.id().equals("unknown-menu"));
		}

		public static Expect menu(String id) {
			return new Expect(Kind.MENU, "menu " + id, r -> r.id().equals(id));
		}

		public static Expect menuPage(String id, int page) {
			return new Expect(Kind.MENU, "menu " + id + " page " + page, r -> r.id().equals(id) && r.page() == page);
		}

		public static Expect of(String description, Predicate<Recognized> test) {
			return new Expect(Kind.MENU, description, test);
		}

		public boolean matches(ScreenSnapshot now, Recognized r) {
			return switch (kind) {
				case CLOSED -> !now.hasScreen();
				case SAME, ANY_CONTAINER -> now.isContainer();
				case MENU -> now.isContainer() && menu.test(r);
			};
		}

		@Override
		public String toString() {
			return description;
		}
	}

	/** What an action decided to do. */
	public sealed interface Step permits Click, Perform, Done, Fail, Expand {
	}

	/** Click a slot of the open menu the way a mouse click on it would. */
	public record Click(int slot, int button, ContainerInput input, String target, String expected, Check check, Expect after, int timeoutTicks) implements Step {
	}

	/** Do something other than a slot click (open a container, open the inventory, close the screen). */
	public record Perform(Runnable run, String target, String expected, Check check, Expect after, int timeoutTicks) implements Step {
	}

	/** Nothing to do: what the action wants is already so. */
	public record Done(String actual) implements Step {
	}

	public record Fail(String why) implements Step {
	}

	/** Replace this action with these, done in order (paging until an item shows up, a move that is pick-up then put-down). */
	public record Expand(List<GuiAction> actions) implements Step {
	}
}
