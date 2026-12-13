package com.voidclient.gui.engine;

import com.voidclient.gui.engine.GuiAction.Check;
import com.voidclient.gui.engine.GuiAction.Click;
import com.voidclient.gui.engine.GuiAction.Done;
import com.voidclient.gui.engine.GuiAction.Expand;
import com.voidclient.gui.engine.GuiAction.Expect;
import com.voidclient.gui.engine.GuiAction.Fail;
import com.voidclient.gui.engine.GuiAction.Perform;
import com.voidclient.gui.engine.GuiAction.Step;
import com.voidclient.gui.engine.GuiAction.Verdict;
import com.voidclient.gui.engine.MenuRecognizer.Recognized;
import com.voidclient.gui.engine.ScreenSnapshot.Region;
import com.voidclient.gui.engine.ScreenSnapshot.SlotItem;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** The engine's actions. Each finds its item by what it is, on the screen as it is when the action begins. */
public final class Actions {
	static final int CLICK_TIMEOUT = 60;
	static final int OPEN_TIMEOUT = 100;

	private Actions() {
	}

	private abstract static class Simple extends GuiAction {
		private final Expect startsOn;

		Simple(String name, Expect startsOn) {
			super(name);
			this.startsOn = startsOn;
		}

		@Override
		public Expect startsOn() {
			return startsOn;
		}
	}

	/** Opens the player's own inventory, as the inventory key does. */
	public static GuiAction openInventory() {
		return new Simple("Open inventory", Expect.closed()) {
			@Override
			public Step plan(ScreenSnapshot now, Recognized menu) {
				return new Perform(() -> {
					Minecraft mc = Minecraft.getInstance();
					mc.gui.setScreen(new InventoryScreen(mc.player));
				}, "inventory key", "player inventory open", (b, n, r) -> r.id().equals("player-inventory")
					? Verdict.ok("player inventory open, " + n.itemCount() + " items") : Verdict.no(n.describe()), Expect.menu("player-inventory"), OPEN_TIMEOUT);
			}
		};
	}

	/** Uses (right-clicks) a block, as the use key does on it: opens a chest. */
	public static GuiAction openBlock(BlockPos pos, Expect opens) {
		return new Simple("Open block at " + pos.toShortString(), Expect.closed()) {
			@Override
			public Step plan(ScreenSnapshot now, Recognized menu) {
				return new Perform(() -> {
					Minecraft mc = Minecraft.getInstance();
					mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false));
				}, "block " + pos.toShortString(), opens.description, (b, n, r) -> opens.matches(n, r)
					? Verdict.ok(r.describe() + " \"" + n.title + "\" open") : Verdict.no(n.describe()), opens, OPEN_TIMEOUT);
			}
		};
	}

	/** Closes the open screen, as Escape does. */
	public static GuiAction close() {
		return new Simple("Close screen", Expect.anyContainer()) {
			@Override
			public Step plan(ScreenSnapshot now, Recognized menu) {
				return new Perform(() -> {
					Minecraft mc = Minecraft.getInstance();
					if (mc.gui.screen() != null) {
						mc.gui.screen().onClose();
					}
				}, "Escape", "no screen", (b, n, r) -> n.hasScreen() ? Verdict.no(n.describe()) : Verdict.ok("no screen"), Expect.closed(), OPEN_TIMEOUT);
			}
		};
	}

	/** Clicks a button in a menu that opens another menu (or another page of it). */
	public static GuiAction clickTo(ItemQuery button, Expect startsOn, Expect opens) {
		return new Simple("Click " + button + " -> " + opens, startsOn) {
			@Override
			public Step plan(ScreenSnapshot now, Recognized menu) {
				SlotItem s = now.first(button);
				if (s == null) {
					return new Fail(button + " is not on " + menu.describe());
				}
				return new Click(s.slot(), 0, ContainerInput.PICKUP, describe(s), opens.description,
					(b, n, r) -> opens.matches(n, r) ? Verdict.ok(r.describe()) : Verdict.no(r.describe() + " \"" + n.title + "\""), opens, CLICK_TIMEOUT);
			}
		};
	}

	/**
	 * Clicks a menu item that should give the player an item (a claim or a purchase): verified by the player holding
	 * {@code gains} more of it, with the same menu still open.
	 */
	public static GuiAction clickToGet(ItemQuery button, Expect startsOn, String gainedName, int amount) {
		ItemQuery gained = ItemQuery.named(gainedName).in(ItemQuery.Where.PLAYER);
		return new Simple("Click " + button + " to get " + gainedName, startsOn) {
			@Override
			public Step plan(ScreenSnapshot now, Recognized menu) {
				SlotItem s = now.first(button);
				if (s == null) {
					return new Fail(button + " is not on " + menu.describe());
				}
				int before = now.count(gained);
				return new Click(s.slot(), 0, ContainerInput.PICKUP, describe(s), "inventory has " + (before + amount) + " " + gainedName + ", nothing on cursor",
					(b, n, r) -> {
						int have = n.count(gained);
						String actual = "inventory has " + have + " " + gainedName + (n.carried.empty() ? "" : ", cursor " + n.carried.describe());
						return have == before + amount && n.carried.empty() ? Verdict.ok(actual) : Verdict.no(actual);
					}, Expect.same(), CLICK_TIMEOUT);
			}
		};
	}

	/** Shift-clicks an item over to the other side (menu to inventory, or inventory to menu). */
	public static GuiAction shiftClick(ItemQuery item) {
		return new Simple("Shift-click " + item, Expect.anyContainer()) {
			@Override
			public Step plan(ScreenSnapshot now, Recognized menu) {
				SlotItem s = now.first(item);
				if (s == null) {
					return new Fail(item + " is not on " + menu.describe());
				}
				ItemQuery.Where to = s.region() == Region.CONTAINER ? ItemQuery.Where.PLAYER : ItemQuery.Where.CONTAINER;
				ItemQuery from = ItemQuery.named(s.name()).in(s.region() == Region.CONTAINER ? ItemQuery.Where.CONTAINER : ItemQuery.Where.PLAYER);
				ItemQuery dest = ItemQuery.named(s.name()).in(to);
				int destBefore = now.count(dest);
				int fromBefore = now.count(from);
				int moving = s.count();
				String side = to == ItemQuery.Where.PLAYER ? "inventory" : "menu";
				return new Click(s.slot(), 0, ContainerInput.QUICK_MOVE, describe(s), side + " has " + (destBefore + moving) + " " + s.name(),
					(b, n, r) -> {
						int d = n.count(dest);
						int f = n.count(from);
						String actual = side + " has " + d + " " + s.name() + ", " + f + " left where it was";
						return d == destBefore + moving && f == fromBefore - moving && n.carried.empty() ? Verdict.ok(actual) : Verdict.no(actual);
					}, Expect.same(), CLICK_TIMEOUT);
			}
		};
	}

	/** Moves an item by hand: picks it up, then puts it down in the first empty slot on the other side. Each half is checked. */
	public static GuiAction move(ItemQuery item, ItemQuery.Where to) {
		return new Simple("Move " + item + " to " + to.name().toLowerCase(), Expect.anyContainer()) {
			@Override
			public Step plan(ScreenSnapshot now, Recognized menu) {
				SlotItem s = now.first(item);
				if (s == null) {
					return new Fail(item + " is not on " + menu.describe());
				}
				return new Expand(List.of(pickUp(item), putDown(to)));
			}
		};
	}

	/** Picks an item up onto the cursor. */
	public static GuiAction pickUp(ItemQuery item) {
		return new Simple("Pick up " + item, Expect.anyContainer()) {
			@Override
			public Step plan(ScreenSnapshot now, Recognized menu) {
				if (!now.carried.empty()) {
					return new Fail("the cursor already holds " + now.carried.describe());
				}
				SlotItem s = now.first(item);
				if (s == null) {
					return new Fail(item + " is not on " + menu.describe());
				}
				return new Click(s.slot(), 0, ContainerInput.PICKUP, describe(s), "cursor holds " + s.describe() + ", slot " + s.slot() + " empty",
					(b, n, r) -> {
						SlotItem was = n.slot(s.slot());
						String actual = "cursor holds " + n.carried.describe() + ", slot " + s.slot() + " " + (was == null ? "gone" : was.describe());
						return n.carried.name().equals(s.name()) && n.carried.count() == s.count() && was != null && was.empty() ? Verdict.ok(actual) : Verdict.no(actual);
					}, Expect.same(), CLICK_TIMEOUT);
			}
		};
	}

	/** Puts what the cursor holds into the first empty slot of {@code to}. */
	public static GuiAction putDown(ItemQuery.Where to) {
		return new Simple("Put down in " + to.name().toLowerCase(), Expect.anyContainer()) {
			@Override
			public Step plan(ScreenSnapshot now, Recognized menu) {
				if (now.carried.empty()) {
					return new Fail("the cursor holds nothing");
				}
				SlotItem empty = now.firstEmpty(to == ItemQuery.Where.CONTAINER ? Region.CONTAINER : to == ItemQuery.Where.HOTBAR ? Region.HOTBAR : Region.PLAYER_MAIN);
				if (empty == null) {
					return new Fail("no empty slot in " + to.name().toLowerCase());
				}
				SlotItem held = now.carried;
				return new Click(empty.slot(), 0, ContainerInput.PICKUP, "empty slot " + empty.slot(), "slot " + empty.slot() + " holds " + held.describe() + ", cursor empty",
					(b, n, r) -> {
						SlotItem at = n.slot(empty.slot());
						String actual = "slot " + empty.slot() + " holds " + (at == null ? "?" : at.describe()) + ", cursor " + n.carried.describe();
						return at != null && at.name().equals(held.name()) && at.count() == held.count() && n.carried.empty() ? Verdict.ok(actual) : Verdict.no(actual);
					}, Expect.same(), CLICK_TIMEOUT);
			}
		};
	}

	/** Swaps an item with hotbar slot {@code hotbar} (0-8), as pressing a number key over it does. */
	public static GuiAction swapToHotbar(ItemQuery item, int hotbar) {
		return new Simple("Swap " + item + " with hotbar " + (hotbar + 1), Expect.anyContainer()) {
			@Override
			public Step plan(ScreenSnapshot now, Recognized menu) {
				SlotItem s = now.first(item);
				if (s == null) {
					return new Fail(item + " is not on " + menu.describe());
				}
				SlotItem bar = now.playerSlot(hotbar);
				if (bar == null) {
					return new Fail("this screen shows no hotbar");
				}
				if (bar.slot() == s.slot()) {
					return new Done(s.describe() + " is already in hotbar " + (hotbar + 1));
				}
				SlotItem old = bar;
				return new Click(s.slot(), hotbar, ContainerInput.SWAP, describe(s), "hotbar " + (hotbar + 1) + " holds " + s.describe() + ", slot " + s.slot() + " holds " + old.describe(),
					(b, n, r) -> {
						SlotItem nb = n.playerSlot(hotbar);
						SlotItem ns = n.slot(s.slot());
						String actual = "hotbar " + (hotbar + 1) + " holds " + (nb == null ? "?" : nb.describe()) + ", slot " + s.slot() + " holds " + (ns == null ? "?" : ns.describe());
						return nb != null && nb.same(s) && ns != null && (old.empty() ? ns.empty() : ns.same(old)) ? Verdict.ok(actual) : Verdict.no(actual);
					}, Expect.same(), CLICK_TIMEOUT);
			}
		};
	}

	/** Goes to the next page of a menu: verified by the page number going up (or, where the menu shows none, its contents changing). */
	public static GuiAction nextPage(String menuId) {
		return new Simple("Next page", Expect.menu(menuId)) {
			@Override
			public Step plan(ScreenSnapshot now, Recognized menu) {
				SlotItem s = now.first(MenuRecognizer.NEXT_PAGE);
				if (s == null) {
					return new Fail("no Next Page button on " + menu.describe());
				}
				int page = menu.page();
				Expect after = page > 0 ? Expect.menuPage(menuId, page + 1) : Expect.menu(menuId);
				Check check = (b, n, r) -> {
					boolean ok = page > 0 ? r.page() == page + 1 : n.signature() != b.signature();
					return ok ? Verdict.ok(r.describe()) : Verdict.no(r.describe());
				};
				return new Click(s.slot(), 0, ContainerInput.PICKUP, describe(s), page > 0 ? "page " + (page + 1) : "a new page", check,
					page > 0 ? after : Expect.of("menu " + menuId, r -> r.id().equals(menuId)), CLICK_TIMEOUT);
			}
		};
	}

	/** Turns pages until {@code item} is on the page, then stops there. Fails at the last page. */
	public static GuiAction findOnPages(String menuId, ItemQuery item, int pagesLeft) {
		return new Simple("Find " + item + " on the pages", Expect.menu(menuId)) {
			@Override
			public Step plan(ScreenSnapshot now, Recognized menu) {
				SlotItem s = now.first(item);
				if (s != null) {
					return new Done(s.describe() + " found on " + menu.describe() + " at slot " + s.slot());
				}
				if (!menu.hasNext() || pagesLeft <= 0) {
					return new Fail(item + " is on none of the pages (last: " + menu.describe() + ")");
				}
				return new Expand(List.of(nextPage(menuId), findOnPages(menuId, item, pagesLeft - 1)));
			}
		};
	}

	/** A check with no click: the player's inventory (as the open screen shows it) holds {@code count} of {@code name}. */
	public static GuiAction expectHave(String name, int count) {
		ItemQuery q = ItemQuery.named(name).in(ItemQuery.Where.PLAYER);
		return new Simple("Check inventory has " + count + " " + name, Expect.anyContainer()) {
			@Override
			public Step plan(ScreenSnapshot now, Recognized menu) {
				int have = now.count(q);
				return have == count ? new Done("inventory has " + have + " " + name) : new Fail("inventory has " + have + " " + name + ", expected " + count);
			}
		};
	}

	static String describe(SlotItem s) {
		return s.describe() + " (slot " + s.slot() + ")";
	}
}
