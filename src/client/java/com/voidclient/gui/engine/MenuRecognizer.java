package com.voidclient.gui.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Names the screen: which menu it is, by its title and by what it holds (a confirm dialog is the one with a Confirm and
 * a Cancel button, wherever they are), and which page of how many when the menu has pages. Patterns are added by
 * whoever uses the engine; a few plain ones (the player's inventory, chests) are always known.
 */
public final class MenuRecognizer {
	private static final Pattern PAGE_IN_TITLE = Pattern.compile("\\((\\d+)\\s*/\\s*(\\d+)\\)|\\bpage\\s+(\\d+)(?:\\s*(?:/|of)\\s*(\\d+))?", Pattern.CASE_INSENSITIVE);
	public static final ItemQuery NEXT_PAGE = ItemQuery.nameContains("next page").in(ItemQuery.Where.CONTAINER);
	public static final ItemQuery PREVIOUS_PAGE = ItemQuery.nameContains("previous page").in(ItemQuery.Where.CONTAINER);

	/** A kind of menu: a title rule and the items it must hold. */
	public record MenuPattern(String id, Pattern title, List<ItemQuery> needs) {
		public static MenuPattern of(String id, String titleRegex, ItemQuery... needs) {
			return new MenuPattern(id, Pattern.compile(titleRegex, Pattern.CASE_INSENSITIVE), List.of(needs));
		}

		boolean matches(ScreenSnapshot s) {
			if (!s.isContainer() || !title.matcher(s.title).matches()) {
				return false;
			}
			for (ItemQuery q : needs) {
				if (s.first(q) == null) {
					return false;
				}
			}
			return true;
		}
	}

	/** What the screen was taken to be. page and pages are 0 when the menu shows none. */
	public record Recognized(String id, String title, int page, int pages, boolean hasNext, boolean hasPrevious) {
		public static final Recognized NONE = new Recognized("none", "", 0, 0, false, false);

		public boolean known() {
			return !id.equals("none") && !id.equals("unknown-screen") && !id.equals("unknown-menu");
		}

		public String describe() {
			StringBuilder b = new StringBuilder(id);
			if (page > 0) {
				b.append(" page ").append(page).append(pages > 0 ? "/" + pages : "");
			}
			return b.toString();
		}
	}

	private final List<MenuPattern> patterns = new CopyOnWriteArrayList<>();

	public void add(MenuPattern pattern) {
		patterns.removeIf(p -> p.id().equals(pattern.id()));
		patterns.add(pattern);
	}

	public List<MenuPattern> patterns() {
		return new ArrayList<>(patterns);
	}

	public Recognized recognize(ScreenSnapshot s) {
		if (!s.hasScreen()) {
			return Recognized.NONE;
		}
		if (!s.isContainer()) {
			return new Recognized("unknown-screen", s.title, 0, 0, false, false);
		}
		boolean next = s.first(NEXT_PAGE) != null;
		boolean previous = s.first(PREVIOUS_PAGE) != null;
		int page = 0;
		int pages = 0;
		Matcher m = PAGE_IN_TITLE.matcher(s.title);
		if (m.find()) {
			if (m.group(1) != null) {
				page = Integer.parseInt(m.group(1));
				pages = Integer.parseInt(m.group(2));
			} else {
				page = Integer.parseInt(m.group(3));
				pages = m.group(4) == null ? 0 : Integer.parseInt(m.group(4));
			}
		}
		for (MenuPattern p : patterns) {
			if (p.matches(s)) {
				return new Recognized(p.id(), s.title, page, pages, next, previous);
			}
		}
		if (s.playerInventoryScreen) {
			return new Recognized("player-inventory", s.title, 0, 0, false, false);
		}
		if (s.title.equalsIgnoreCase("Large Chest")) {
			return new Recognized("large-chest", s.title, page, pages, next, previous);
		}
		if (s.title.equalsIgnoreCase("Chest") || s.title.equalsIgnoreCase("Barrel")) {
			return new Recognized("chest", s.title, page, pages, next, previous);
		}
		return new Recognized("unknown-menu", s.title, page, pages, next, previous);
	}
}
