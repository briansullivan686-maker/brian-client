package com.voidclient.gui.engine;

import com.voidclient.gui.engine.ScreenSnapshot.Region;
import com.voidclient.gui.engine.ScreenSnapshot.SlotItem;
import java.util.Locale;

/**
 * Which item is meant, by what it is (its name, its id, a line of its lore) and where (the open menu, or the player's
 * inventory), never by slot number: layouts change, names don't.
 */
public final class ItemQuery {
	public enum Where {
		CONTAINER, PLAYER, HOTBAR, ANYWHERE
	}

	private final String name;
	private final boolean exact;
	private final String id;
	private final String lore;
	private final Where where;

	private ItemQuery(String name, boolean exact, String id, String lore, Where where) {
		this.name = name;
		this.exact = exact;
		this.id = id;
		this.lore = lore;
		this.where = where;
	}

	/** The item whose name is exactly this (ignoring case and colour), anywhere. */
	public static ItemQuery named(String name) {
		return new ItemQuery(name, true, null, null, Where.ANYWHERE);
	}

	public static ItemQuery nameContains(String part) {
		return new ItemQuery(part, false, null, null, Where.ANYWHERE);
	}

	public static ItemQuery id(String id) {
		return new ItemQuery(null, false, id, null, Where.ANYWHERE);
	}

	public ItemQuery in(Where where) {
		return new ItemQuery(name, exact, id, lore, where);
	}

	public ItemQuery withLore(String part) {
		return new ItemQuery(name, exact, id, part, where);
	}

	public boolean matches(SlotItem s) {
		if (s.empty()) {
			return false;
		}
		switch (where) {
			case CONTAINER -> {
				if (s.region() != Region.CONTAINER) {
					return false;
				}
			}
			case PLAYER -> {
				if (s.region() != Region.PLAYER_MAIN && s.region() != Region.HOTBAR) {
					return false;
				}
			}
			case HOTBAR -> {
				if (s.region() != Region.HOTBAR) {
					return false;
				}
			}
			default -> {
			}
		}
		if (name != null) {
			String n = s.name().toLowerCase(Locale.ROOT);
			String want = name.toLowerCase(Locale.ROOT);
			if (exact ? !n.equals(want) : !n.contains(want)) {
				return false;
			}
		}
		if (id != null && !s.id().equals(id)) {
			return false;
		}
		if (lore != null) {
			String want = lore.toLowerCase(Locale.ROOT);
			boolean found = false;
			for (String line : s.lore()) {
				if (line.toLowerCase(Locale.ROOT).contains(want)) {
					found = true;
					break;
				}
			}
			if (!found) {
				return false;
			}
		}
		return true;
	}

	@Override
	public String toString() {
		StringBuilder b = new StringBuilder();
		if (name != null) {
			b.append(exact ? "\"" + name + "\"" : "name has \"" + name + "\"");
		}
		if (id != null) {
			b.append(b.isEmpty() ? "" : " ").append("id ").append(id);
		}
		if (lore != null) {
			b.append(" lore has \"").append(lore).append('"');
		}
		if (where != Where.ANYWHERE) {
			b.append(" in ").append(where.name().toLowerCase(Locale.ROOT));
		}
		return b.toString();
	}
}
