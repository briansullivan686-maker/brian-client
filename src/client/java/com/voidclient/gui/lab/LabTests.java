package com.voidclient.gui.lab;

import com.voidclient.gui.engine.Actions;
import com.voidclient.gui.engine.GuiAction;
import com.voidclient.gui.engine.GuiAction.Expect;
import com.voidclient.gui.engine.GuiEngine;
import com.voidclient.gui.engine.GuiGate;
import com.voidclient.gui.engine.ItemQuery;
import com.voidclient.gui.engine.MenuRecognizer;
import com.voidclient.gui.engine.MenuRecognizer.MenuPattern;
import com.voidclient.gui.engine.ScreenSnapshot;
import com.voidclient.gui.lab.LabSuite.Lab;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;

/**
 * The GUI Lab's tests. Each builds its menus fresh from its seed (where items are, which item is wanted, how many pages,
 * where the buttons sit), gives the engine a list of actions that name items only by what they are, then checks the
 * engine's report against what the server really holds.
 */
public final class LabTests {
	public record Verdict(boolean pass, String expected, String actual) {
	}

	public record Test(String id, String title, String about, Function<Lab, Run> factory) {
		public Run start(Lab lab) {
			return factory.apply(lab);
		}
	}

	/** One test as it runs. */
	public abstract static class Run {
		/** Whether the screen the engine starts on is there yet. */
		public boolean ready(Lab lab) {
			return true;
		}

		/** Hands the engine its actions. Returns null, or why the engine would not start. */
		public abstract String begin(Lab lab);

		public boolean expectsRefusal() {
			return false;
		}

		/** Every tick while the engine runs. */
		public void whileRunning(Lab lab) {
		}

		/** Ticks to wait after the engine ends before judging (to see that nothing more happens). */
		public int judgeAfterTicks() {
			return 5;
		}

		public abstract Verdict judge(Lab lab);
	}

	/** The lab's own menus, as the engine knows them: by title, and by what they hold. */
	public static void register(MenuRecognizer r) {
		r.add(MenuPattern.of("lab-main", "Lab Menu"));
		r.add(MenuPattern.of("shop", "Lab Shop - .+"));
		r.add(MenuPattern.of("confirm", "Confirm Purchase", ItemQuery.named("Confirm").in(ItemQuery.Where.CONTAINER), ItemQuery.named("Cancel").in(ItemQuery.Where.CONTAINER)));
		r.add(MenuPattern.of("item-browser", "Item Browser \\(\\d+/\\d+\\)"));
		r.add(MenuPattern.of("storage", "Shifting Storage"));
		r.add(MenuPattern.of("rewards", "Reward Chest"));
	}

	private static final String[] POPUP_TITLES = {"Daily Reward!", "Trade Request", "Limited Offer", "Are you still there?", "Party Invite"};
	private static final String[] CATEGORIES = {"Mining", "Farming", "Foraging", "Combat", "Fishing", "Enchanting", "Alchemy"};
	private static final String[][] CATEGORY_ICONS = {{"Mining", "golden_pickaxe"}, {"Farming", "wheat"}, {"Foraging", "oak_log"}, {"Combat", "bone"},
		{"Fishing", "string"}, {"Enchanting", "book"}, {"Alchemy", "blaze_rod"}};

	public static final List<Test> ALL = List.of(
		new Test("gate", "Allowed places", "The rule for where the engine may click: everywhere with Run on any server on; with it off, single-player and listed private servers only.", GateRun::new),
		new Test("inventory-read", "Read inventory", "Opens your inventory and reads every item and slot; checked against the server.", InventoryRead::new),
		new Test("chest-read", "Read chest", "Opens a chest somewhere on the floor and reads it; checked against the server.", ChestRead::new),
		new Test("chest-take", "Shift-click out", "Finds an item by name among near-named ones in a chest and shift-clicks it out.", ChestTake::new),
		new Test("move-store", "Move by hand", "Picks an item up from the inventory and puts it in the chest's first empty slot.", MoveStore::new),
		new Test("hotbar-swap", "Hotbar swap", "Swaps a chest item into a random hotbar slot, as a number key does.", HotbarSwap::new),
		new Test("large-chest", "Large chest", "Finds one item among 54 slots of a large chest and takes it.", LargeChest::new),
		new Test("pages", "Menu pages", "Pages through an item browser (buttons in new places each page) until the item shows, then claims it.", Pages::new),
		new Test("shop", "Menu to menu", "Main menu, a category, an item, then the Confirm button: every screen checked.", Shop::new),
		new Test("shuffle", "Moving items", "A menu that rearranges itself after every click: takes three items by name.", Shuffle::new),
		new Test("unexpected", "Unexpected screen", "A popup opens (or the menu closes) mid-way: the engine must stop without clicking it.", Unexpected::new),
		new Test("refused", "Refused click", "The server refuses a purchase: the check must fail and the next action must not run.", Refused::new),
		new Test("pause", "Pause and resume", "Paused after the first item for two seconds: no click while paused, then it finishes.", PauseResume::new),
		new Test("emergency", "Emergency stop", "Stopped after two of six items: nothing more is clicked.", Emergency::new),
		new Test("buy-button", "Buy button", "A merchant menu selling the Beginner Mining Sack: the Buy button shows beside it and buys exactly 3, each checked.", BuyButtonRun::new));

	public static int indexOf(String id) {
		for (int i = 0; i < ALL.size(); i++) {
			if (ALL.get(i).id().equals(id)) {
				return i;
			}
		}
		return -1;
	}

	// Helpers.

	private static String runEngine(Lab lab, String name, GuiAction... actions) {
		return lab.engine.run(name, List.of(actions), null);
	}

	private static boolean menuIs(Lab lab, String id) {
		return lab.engine.lastMenu().id().equals(id);
	}

	private static String engineSays(GuiEngine e) {
		return e.state().label + (e.reason().isEmpty() ? "" : " (" + e.reason() + ")");
	}

	/** Spots on the floor for a chest, 2-3 blocks from the player, none under the player. */
	private static BlockPos chestSpot(Random rng) {
		int[][] spots = {{2, 0}, {-2, 0}, {0, 2}, {0, -2}, {2, 2}, {-2, 2}, {2, -2}, {-2, -2}, {3, 1}, {-3, -1}, {1, 3}, {-1, -3}};
		int[] s = spots[rng.nextInt(spots.length)];
		return LabWorld.CENTER.offset(s[0], 0, s[1]);
	}

	private static Direction randomFacing(Random rng) {
		Direction[] d = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
		return d[rng.nextInt(d.length)];
	}

	/** Random distinct slots in [0, size). */
	private static List<Integer> slots(Random rng, int size, int n) {
		List<Integer> all = new ArrayList<>();
		for (int i = 0; i < size; i++) {
			all.add(i);
		}
		Collections.shuffle(all, rng);
		return new ArrayList<>(all.subList(0, Math.min(n, size)));
	}

	/** Fills a container with {@code n} random items that are not named in {@code avoid}, leaving the slots in {@code keep} alone. */
	private static void scatter(Container c, Random rng, int n, List<String> avoid, List<Integer> keep) {
		List<Integer> free = new ArrayList<>();
		for (int i = 0; i < c.getContainerSize(); i++) {
			if (!keep.contains(i)) {
				free.add(i);
			}
		}
		Collections.shuffle(free, rng);
		for (int i = 0; i < Math.min(n, free.size()); i++) {
			c.setItem(free.get(i), LabItems.random(rng, avoid));
		}
	}

	/** Decoys first: the near names of the target, then random ones. */
	private static void scatterWithDecoys(Container c, Random rng, int n, String target, List<Integer> keep) {
		List<String> near = LabItems.nearNames(target);
		List<Integer> free = new ArrayList<>();
		for (int i = 0; i < c.getContainerSize(); i++) {
			if (!keep.contains(i)) {
				free.add(i);
			}
		}
		Collections.shuffle(free, rng);
		int k = 0;
		for (String name : near) {
			if (k >= Math.min(n, free.size())) {
				break;
			}
			c.setItem(free.get(k++), LabItems.byName(name, 1 + rng.nextInt(16)));
		}
		while (k < Math.min(n, free.size())) {
			c.setItem(free.get(k++), LabItems.random(rng, List.of(target)));
		}
	}

	private static List<String> sorted(List<String> l) {
		List<String> c = new ArrayList<>(l);
		Collections.sort(c);
		return c;
	}

	/** What the engine read: "index:name xcount" for a region of the last screen it saw. */
	private static List<String> engineRead(GuiEngine e, boolean container) {
		List<String> out = new ArrayList<>();
		ScreenSnapshot s = e.lastSnapshot();
		for (ScreenSnapshot.SlotItem item : s.slots) {
			if (item.empty() || (item.region() == ScreenSnapshot.Region.CONTAINER) != container) {
				continue;
			}
			if (!container && item.index() >= 36) {
				continue;
			}
			out.add(item.index() + ":" + item.name() + " x" + item.count());
		}
		return out;
	}

	private static int stackCount(Random rng, String name) {
		ItemStack s = LabItems.byName(name, 1);
		return s.getMaxStackSize() == 1 ? 1 : 1 + rng.nextInt(Math.min(32, s.getMaxStackSize()));
	}

	// The tests.

	static final class GateRun extends Run {
		GateRun(Lab lab) {
		}

		@Override
		public String begin(Lab lab) {
			return runEngine(lab, "gate");
		}

		@Override
		public Verdict judge(Lab lab) {
			List<String> wrong = new ArrayList<>();
			// {anywhere, single-player, address, realm, allowed}: with Run on any server off, the old rule; on, everywhere.
			Object[][] cases = {
				{false, true, null, false, true}, {false, false, "localhost:25565", false, true}, {false, false, "127.0.0.1", false, true},
				{false, false, "mc.hypixel.net", false, false}, {false, false, "HYPIXEL.NET:25565", false, false}, {false, false, "play.example.org", false, false},
				{false, false, "localhost", true, false}, {false, false, "", false, false},
				{true, true, null, false, true}, {true, false, "mc.hypixel.net", false, true}, {true, false, "play.example.org:25565", false, true},
				{true, false, "localhost", true, true}};
			for (Object[] c : cases) {
				GuiGate.Decision d = GuiGate.decide((Boolean) c[0], (Boolean) c[1], (String) c[2], (Boolean) c[3]);
				if (d.allowed() != (Boolean) c[4]) {
					wrong.add((c[2] == null ? "single-player" : c[2]) + (((Boolean) c[0]) ? " (any server)" : "") + " -> " + d.why());
				}
			}
			GuiGate.Decision live = GuiGate.now(lab.mc);
			if (!live.allowed()) {
				wrong.add("this world refused: " + live.why());
			}
			return new Verdict(wrong.isEmpty() && lab.engine.state() == GuiEngine.State.DONE, cases.length + " cases right, this world allowed",
				wrong.isEmpty() ? "all " + cases.length + " right; here: " + live.why() : String.join("; ", wrong));
		}
	}

	static final class InventoryRead extends Run {
		private final List<String> truth;

		InventoryRead(Lab lab) {
			truth = LabWorld.call(lab.server, () -> {
				ServerPlayer p = lab.serverPlayer();
				int n = 8 + lab.rng.nextInt(16);
				for (int slot : slots(lab.rng, 36, n)) {
					p.getInventory().setItem(slot, LabItems.random(lab.rng, List.of()));
				}
				p.inventoryMenu.broadcastChanges();
				return LabWorld.describeInventory(p.getInventory());
			});
		}

		@Override
		public String begin(Lab lab) {
			return runEngine(lab, "inventory-read", Actions.openInventory());
		}

		@Override
		public Verdict judge(Lab lab) {
			List<String> read = sorted(engineRead(lab.engine, false));
			boolean same = read.equals(sorted(truth));
			return new Verdict(same && lab.engine.state() == GuiEngine.State.DONE && menuIs(lab, "player-inventory"),
				truth.size() + " items in the right slots, menu player-inventory",
				read.size() + " items read" + (same ? ", all match" : ", differ: read " + read + " server " + sorted(truth)) + ", menu " + lab.engine.lastMenu().id()
					+ ", engine " + engineSays(lab.engine));
		}
	}

	static final class ChestRead extends Run {
		private final BlockPos pos;
		private final List<String> truth;

		ChestRead(Lab lab) {
			pos = chestSpot(lab.rng);
			truth = LabWorld.call(lab.server, () -> {
				ChestBlockEntity chest = LabWorld.placeChest(lab.serverPlayer().level(), pos, randomFacing(lab.rng), ChestType.SINGLE);
				scatter(chest, lab.rng, 6 + lab.rng.nextInt(16), List.of(), List.of());
				return LabWorld.describe(chest);
			});
		}

		@Override
		public String begin(Lab lab) {
			return runEngine(lab, "chest-read", Actions.openBlock(pos, Expect.menu("chest")));
		}

		@Override
		public Verdict judge(Lab lab) {
			List<String> read = sorted(engineRead(lab.engine, true));
			boolean same = read.equals(sorted(truth));
			return new Verdict(same && lab.engine.state() == GuiEngine.State.DONE, truth.size() + " items in the right slots of the chest at " + pos.toShortString(),
				read.size() + " read" + (same ? ", all match" : ", differ: read " + read + " server " + sorted(truth)) + ", engine " + engineSays(lab.engine));
		}
	}

	static final class ChestTake extends Run {
		private final BlockPos pos;
		private final String target;
		private final int count;

		ChestTake(Lab lab) {
			pos = chestSpot(lab.rng);
			target = LabItems.names(lab.rng, 1).get(0);
			count = stackCount(lab.rng, target);
			LabWorld.run(lab.server, () -> {
				ServerPlayer p = lab.serverPlayer();
				ChestBlockEntity chest = LabWorld.placeChest(p.level(), pos, randomFacing(lab.rng), ChestType.SINGLE);
				int at = lab.rng.nextInt(27);
				chest.setItem(at, LabItems.byName(target, count));
				scatterWithDecoys(chest, lab.rng, 8 + lab.rng.nextInt(12), target, List.of(at));
				for (int slot : slots(lab.rng, 36, 3 + lab.rng.nextInt(6))) {
					p.getInventory().setItem(slot, LabItems.random(lab.rng, List.of(target)));
				}
			});
		}

		@Override
		public String begin(Lab lab) {
			return runEngine(lab, "chest-take", Actions.openBlock(pos, Expect.menu("chest")), Actions.shiftClick(ItemQuery.named(target).in(ItemQuery.Where.CONTAINER)),
				Actions.close());
		}

		@Override
		public Verdict judge(Lab lab) {
			int[] t = LabWorld.call(lab.server, () -> {
				ServerPlayer p = lab.serverPlayer();
				Container chest = (Container) p.level().getBlockEntity(pos);
				return new int[] {LabWorld.countInventory(p.getInventory(), target), LabWorld.count(chest, target)};
			});
			return new Verdict(t[0] == count && t[1] == 0 && lab.engine.state() == GuiEngine.State.DONE, count + " " + target + " in the inventory, none left in the chest",
				t[0] + " in the inventory, " + t[1] + " in the chest, engine " + engineSays(lab.engine));
		}
	}

	static final class MoveStore extends Run {
		private final BlockPos pos;
		private final String target;
		private final int count;

		MoveStore(Lab lab) {
			pos = chestSpot(lab.rng);
			target = LabItems.names(lab.rng, 1).get(0);
			count = stackCount(lab.rng, target);
			LabWorld.run(lab.server, () -> {
				ServerPlayer p = lab.serverPlayer();
				ChestBlockEntity chest = LabWorld.placeChest(p.level(), pos, randomFacing(lab.rng), ChestType.SINGLE);
				scatter(chest, lab.rng, 10 + lab.rng.nextInt(14), List.of(target), List.of());
				List<Integer> inv = slots(lab.rng, 36, 6 + lab.rng.nextInt(10));
				p.getInventory().setItem(inv.get(0), LabItems.byName(target, count));
				for (int i = 1; i < inv.size(); i++) {
					p.getInventory().setItem(inv.get(i), LabItems.random(lab.rng, List.of(target)));
				}
			});
		}

		@Override
		public String begin(Lab lab) {
			return runEngine(lab, "move-store", Actions.openBlock(pos, Expect.menu("chest")), Actions.move(ItemQuery.named(target).in(ItemQuery.Where.PLAYER),
				ItemQuery.Where.CONTAINER), Actions.close());
		}

		@Override
		public Verdict judge(Lab lab) {
			int[] t = LabWorld.call(lab.server, () -> {
				ServerPlayer p = lab.serverPlayer();
				Container chest = (Container) p.level().getBlockEntity(pos);
				return new int[] {LabWorld.countInventory(p.getInventory(), target), LabWorld.count(chest, target), p.containerMenu.getCarried().getCount()};
			});
			return new Verdict(t[0] == 0 && t[1] == count && t[2] == 0 && lab.engine.state() == GuiEngine.State.DONE, count + " " + target + " moved into the chest, cursor empty",
				t[1] + " in the chest, " + t[0] + " left in the inventory, engine " + engineSays(lab.engine));
		}
	}

	static final class HotbarSwap extends Run {
		private final BlockPos pos;
		private final String target;
		private final int count;
		private final int hotbar;

		HotbarSwap(Lab lab) {
			pos = chestSpot(lab.rng);
			target = LabItems.names(lab.rng, 1).get(0);
			count = stackCount(lab.rng, target);
			hotbar = lab.rng.nextInt(9);
			LabWorld.run(lab.server, () -> {
				ServerPlayer p = lab.serverPlayer();
				ChestBlockEntity chest = LabWorld.placeChest(p.level(), pos, randomFacing(lab.rng), ChestType.SINGLE);
				int at = lab.rng.nextInt(27);
				chest.setItem(at, LabItems.byName(target, count));
				scatterWithDecoys(chest, lab.rng, 6 + lab.rng.nextInt(12), target, List.of(at));
				if (lab.rng.nextBoolean()) {
					p.getInventory().setItem(hotbar, LabItems.random(lab.rng, List.of(target)));
				}
			});
		}

		@Override
		public String begin(Lab lab) {
			return runEngine(lab, "hotbar-swap", Actions.openBlock(pos, Expect.menu("chest")),
				Actions.swapToHotbar(ItemQuery.named(target).in(ItemQuery.Where.CONTAINER), hotbar), Actions.close());
		}

		@Override
		public Verdict judge(Lab lab) {
			String at = LabWorld.call(lab.server, () -> {
				ItemStack s = lab.serverPlayer().getInventory().getItem(hotbar);
				return s.isEmpty() ? "empty" : s.getHoverName().getString() + " x" + s.getCount();
			});
			String want = target + " x" + count;
			return new Verdict(at.equals(want) && lab.engine.state() == GuiEngine.State.DONE, "hotbar " + (hotbar + 1) + " holds " + want,
				"hotbar " + (hotbar + 1) + " holds " + at + ", engine " + engineSays(lab.engine));
		}
	}

	static final class LargeChest extends Run {
		private final BlockPos pos;
		private final String target;
		private final int count;

		LargeChest(Lab lab) {
			int[][] spots = {{-1, -3}, {-1, 3}, {-3, -2}, {1, -3}, {0, 3}};
			int[] s = spots[lab.rng.nextInt(spots.length)];
			pos = LabWorld.CENTER.offset(s[0], 0, s[1]);
			target = LabItems.names(lab.rng, 1).get(0);
			count = stackCount(lab.rng, target);
			LabWorld.run(lab.server, () -> {
				ServerLevel level = lab.serverPlayer().level();
				ChestBlockEntity[] halves = LabWorld.placeLargeChest(level, pos, Direction.NORTH);
				int at = lab.rng.nextInt(54);
				ChestBlockEntity holder = at < 27 ? halves[0] : halves[1];
				holder.setItem(at % 27, LabItems.byName(target, count));
				scatterWithDecoys(halves[0], lab.rng, 12 + lab.rng.nextInt(10), target, at < 27 ? List.of(at) : List.of());
				scatterWithDecoys(halves[1], lab.rng, 12 + lab.rng.nextInt(10), target, at >= 27 ? List.of(at - 27) : List.of());
			});
		}

		@Override
		public String begin(Lab lab) {
			return runEngine(lab, "large-chest", Actions.openBlock(pos, Expect.menu("large-chest")), Actions.shiftClick(ItemQuery.named(target).in(ItemQuery.Where.CONTAINER)),
				Actions.close());
		}

		@Override
		public Verdict judge(Lab lab) {
			int[] t = LabWorld.call(lab.server, () -> {
				ServerPlayer p = lab.serverPlayer();
				Container a = (Container) p.level().getBlockEntity(pos);
				Container b = (Container) p.level().getBlockEntity(pos.relative(Direction.NORTH.getClockWise()));
				return new int[] {LabWorld.countInventory(p.getInventory(), target), LabWorld.count(a, target) + LabWorld.count(b, target)};
			});
			return new Verdict(t[0] == count && t[1] == 0 && lab.engine.state() == GuiEngine.State.DONE, count + " " + target + " out of the large chest",
				t[0] + " in the inventory, " + t[1] + " left in the chest, engine " + engineSays(lab.engine));
		}
	}

	/** A menu of pages: Next Page / Previous Page buttons in a new place on every page; any item clicked is claimed. */
	static final class Pages extends Run {
		private final String target;
		private final int count;
		private final int pages;
		private final int targetPage;
		private final List<Map<Integer, ItemStack>> content = new ArrayList<>();
		private final int[] claimsOfOthers = new int[1];

		Pages(Lab lab) {
			Random rng = lab.rng;
			target = LabItems.names(rng, 1).get(0);
			count = stackCount(rng, target);
			pages = 3 + rng.nextInt(4);
			targetPage = 2 + rng.nextInt(pages - 1);
			int rows = 4 + rng.nextInt(3);
			for (int p = 1; p <= pages; p++) {
				Map<Integer, ItemStack> page = new HashMap<>();
				List<Integer> spots = slots(rng, rows * 9, rows * 9);
				int k = 0;
				if (p < pages) {
					page.put(spots.get(k++), LabItems.button("arrow", "Next Page", "Page " + (p + 1)));
				}
				if (p > 1) {
					page.put(spots.get(k++), LabItems.button("arrow", "Previous Page", "Page " + (p - 1)));
				}
				if (p == targetPage) {
					page.put(spots.get(k++), LabItems.byName(target, count));
				}
				int n = 8 + rng.nextInt(rows * 9 - 12);
				for (int i = 0; i < n && k < spots.size(); i++) {
					page.put(spots.get(k++), LabItems.random(rng, List.of(target)));
				}
				content.add(page);
			}
			LabWorld.run(lab.server, () -> open(lab.serverPlayer(), 1, rows));
		}

		private void open(ServerPlayer player, int page, int rows) {
			LabWorld.open(player, "Item Browser (" + page + "/" + pages + ")", rows, "item-browser", new LabMenu.Behaviour() {
				@Override
				public void clicked(LabMenu menu, int slot, int button, ContainerInput input, ServerPlayer p) {
					ItemStack s = menu.at(slot);
					if (s.isEmpty() || input != ContainerInput.PICKUP) {
						return;
					}
					String name = s.getHoverName().getString();
					if (name.equals("Next Page")) {
						LabWorld.later(1, () -> open(p, page + 1, rows));
					} else if (name.equals("Previous Page")) {
						LabWorld.later(1, () -> open(p, page - 1, rows));
					} else {
						if (!name.equals(target)) {
							claimsOfOthers[0]++;
						}
						p.getInventory().add(s.copy());
						content.get(page - 1).remove(slot);
						menu.put(slot, ItemStack.EMPTY);
					}
				}
			}, menu -> content.get(page - 1).forEach(menu::put));
		}

		@Override
		public boolean ready(Lab lab) {
			return menuIs(lab, "item-browser") && lab.engine.lastMenu().page() == 1;
		}

		@Override
		public String begin(Lab lab) {
			ItemQuery q = ItemQuery.named(target).in(ItemQuery.Where.CONTAINER);
			return runEngine(lab, "pages", Actions.findOnPages("item-browser", q, 10), Actions.clickToGet(q, Expect.menu("item-browser"), target, count), Actions.close());
		}

		@Override
		public Verdict judge(Lab lab) {
			int have = LabWorld.call(lab.server, () -> LabWorld.countInventory(lab.serverPlayer().getInventory(), target));
			long turns = lab.engine.records().stream().filter(r -> r.action().equals("Next page") && r.ok()).count();
			boolean pass = have == count && claimsOfOthers[0] == 0 && turns == targetPage - 1 && lab.engine.state() == GuiEngine.State.DONE;
			return new Verdict(pass, target + " found on page " + targetPage + "/" + pages + " after " + (targetPage - 1) + " page turns, claimed " + count,
				"turned " + turns + " pages, claimed " + have + ", other items claimed " + claimsOfOthers[0] + ", engine " + engineSays(lab.engine));
		}
	}

	/** Main menu, a category's shop, a confirm dialog. Every layout and name drawn fresh. */
	static final class Shop extends Run {
		private final String category;
		private final String item;
		private final int count;

		Shop(Lab lab) {
			Random rng = lab.rng;
			List<String[]> cats = new ArrayList<>(List.of(CATEGORY_ICONS));
			Collections.shuffle(cats, rng);
			List<String[]> shown = cats.subList(0, 3 + rng.nextInt(4));
			category = shown.get(rng.nextInt(shown.size()))[0];
			Map<String, List<ItemStack>> stock = new HashMap<>();
			String chosen = null;
			int chosenCount = 0;
			for (String[] c : shown) {
				List<ItemStack> items = new ArrayList<>();
				for (String name : LabItems.names(rng, 5 + rng.nextInt(8))) {
					int n = stackCount(rng, name);
					ItemStack s = LabItems.byName(name, n);
					s.set(net.minecraft.core.component.DataComponents.LORE, new net.minecraft.world.item.component.ItemLore(List.of(
						net.minecraft.network.chat.Component.literal("Cost: " + (10 + rng.nextInt(90)) + " coins"), net.minecraft.network.chat.Component.literal("Click to buy"))));
					items.add(s);
				}
				stock.put(c[0], items);
				if (c[0].equals(category)) {
					ItemStack pick = items.get(rng.nextInt(items.size()));
					chosen = pick.getHoverName().getString();
					chosenCount = pick.getCount();
				}
			}
			item = chosen;
			count = chosenCount;
			int mainRows = 3 + rng.nextInt(4);
			List<Integer> mainSpots = slots(rng, mainRows * 9, shown.size() + 1);
			LabWorld.run(lab.server, () -> openMain(lab.serverPlayer(), rng, shown, stock, mainRows, mainSpots));
		}

		private void openMain(ServerPlayer player, Random rng, List<String[]> shown, Map<String, List<ItemStack>> stock, int rows, List<Integer> spots) {
			LabWorld.open(player, "Lab Menu", rows, "lab-main", (menu, slot, button, input, p) -> {
				String name = menu.at(slot).getHoverName().getString();
				if (stock.containsKey(name)) {
					LabWorld.later(1, () -> openShop(p, rng, name, stock));
				} else if (name.equals("Close")) {
					LabWorld.later(1, p::closeContainer);
				}
			}, menu -> {
				for (int i = 0; i < menu.size(); i++) {
					if (rng.nextInt(3) > 0) {
						menu.put(i, LabItems.filler());
					}
				}
				for (int i = 0; i < shown.size(); i++) {
					menu.put(spots.get(i), LabItems.button(shown.get(i)[1], shown.get(i)[0], "Open the " + shown.get(i)[0] + " shop"));
				}
				menu.put(spots.get(shown.size()), LabItems.button("barrier", "Close"));
			});
		}

		private void openShop(ServerPlayer player, Random rng, String cat, Map<String, List<ItemStack>> stock) {
			int rows = 3 + rng.nextInt(4);
			List<ItemStack> items = stock.get(cat);
			List<Integer> spots = slots(rng, rows * 9, items.size() + 1);
			LabWorld.open(player, "Lab Shop - " + cat, rows, "shop", (menu, slot, button, input, p) -> {
				ItemStack s = menu.at(slot);
				if (s.isEmpty()) {
					return;
				}
				if (s.getHoverName().getString().equals("Go Back")) {
					return;
				}
				ItemStack bought = s.copy();
				LabWorld.later(1, () -> openConfirm(p, rng, cat, stock, bought));
			}, menu -> {
				for (int i = 0; i < items.size(); i++) {
					menu.put(spots.get(i), items.get(i).copy());
				}
				menu.put(spots.get(items.size()), LabItems.button("arrow", "Go Back", "To Lab Menu"));
			});
		}

		private void openConfirm(ServerPlayer player, Random rng, String cat, Map<String, List<ItemStack>> stock, ItemStack bought) {
			List<Integer> spots = slots(rng, 27, 3);
			LabWorld.open(player, "Confirm Purchase", 3, "confirm", (menu, slot, button, input, p) -> {
				String name = menu.at(slot).getHoverName().getString();
				if (name.equals("Confirm")) {
					ItemStack give = bought.copy();
					give.remove(net.minecraft.core.component.DataComponents.LORE);
					p.getInventory().add(give);
					LabWorld.later(1, () -> openShop(p, rng, cat, stock));
				} else if (name.equals("Cancel")) {
					LabWorld.later(1, () -> openShop(p, rng, cat, stock));
				}
			}, menu -> {
				for (int i = 0; i < 27; i++) {
					menu.put(i, LabItems.filler());
				}
				menu.put(spots.get(0), LabItems.button("green_terracotta", "Confirm", "Buy " + bought.getHoverName().getString()));
				menu.put(spots.get(1), LabItems.button("red_terracotta", "Cancel"));
				menu.put(spots.get(2), bought.copy());
			});
		}

		@Override
		public boolean ready(Lab lab) {
			return menuIs(lab, "lab-main");
		}

		@Override
		public String begin(Lab lab) {
			Expect shop = Expect.of("Lab Shop - " + category, r -> r.id().equals("shop") && r.title().equals("Lab Shop - " + category));
			return runEngine(lab, "shop",
				Actions.clickTo(ItemQuery.named(category).in(ItemQuery.Where.CONTAINER), Expect.menu("lab-main"), shop),
				Actions.clickTo(ItemQuery.named(item).in(ItemQuery.Where.CONTAINER), shop, Expect.menu("confirm")),
				Actions.clickTo(ItemQuery.named("Confirm").in(ItemQuery.Where.CONTAINER), Expect.menu("confirm"), shop),
				Actions.expectHave(item, count),
				Actions.close());
		}

		@Override
		public Verdict judge(Lab lab) {
			int have = LabWorld.call(lab.server, () -> LabWorld.countInventory(lab.serverPlayer().getInventory(), item));
			return new Verdict(have == count && lab.engine.state() == GuiEngine.State.DONE, "bought " + count + " " + item + " from " + category,
				"inventory has " + have + " " + item + ", engine " + engineSays(lab.engine));
		}
	}

	/** A menu that moves everything to new places after every click (and twice as it opens). */
	static final class Shuffle extends Run {
		private final List<String> targets;
		private final Map<String, Integer> counts = new HashMap<>();
		private final int[] wrong = new int[1];

		Shuffle(Lab lab) {
			Random rng = lab.rng;
			targets = LabItems.names(rng, 3);
			for (String t : targets) {
				counts.put(t, stackCount(rng, t));
			}
			int rows = 4 + rng.nextInt(3);
			LabWorld.run(lab.server, () -> LabWorld.open(lab.serverPlayer(), "Shifting Storage", rows, "storage", new LabMenu.Behaviour() {
				@Override
				public void clicked(LabMenu menu, int slot, int button, ContainerInput input, ServerPlayer p) {
					ItemStack s = menu.at(slot);
					if (s.isEmpty() || input != ContainerInput.PICKUP) {
						return;
					}
					if (!targets.contains(s.getHoverName().getString())) {
						wrong[0]++;
					}
					p.getInventory().add(s.copy());
					menu.put(slot, ItemStack.EMPTY);
					LabWorld.later(0, () -> shuffle(menu, rng));
				}

				@Override
				public void tick(LabMenu menu, ServerPlayer p) {
					if (menu.ticksOpen == 1 || menu.ticksOpen == 3) {
						shuffle(menu, rng);
					}
				}
			}, menu -> {
				List<Integer> spots = slots(rng, rows * 9, rows * 9);
				int k = 0;
				for (String t : targets) {
					menu.put(spots.get(k++), LabItems.byName(t, counts.get(t)));
				}
				int n = 10 + rng.nextInt(rows * 9 - 14);
				for (int i = 0; i < n; i++) {
					menu.put(spots.get(k++), LabItems.random(rng, targets));
				}
			}));
		}

		static void shuffle(LabMenu menu, Random rng) {
			List<ItemStack> all = new ArrayList<>();
			for (int i = 0; i < menu.size(); i++) {
				all.add(menu.at(i));
			}
			Collections.shuffle(all, rng);
			for (int i = 0; i < menu.size(); i++) {
				menu.put(i, all.get(i));
			}
		}

		@Override
		public boolean ready(Lab lab) {
			return menuIs(lab, "storage");
		}

		@Override
		public String begin(Lab lab) {
			List<GuiAction> plan = new ArrayList<>();
			for (String t : targets) {
				plan.add(Actions.clickToGet(ItemQuery.named(t).in(ItemQuery.Where.CONTAINER), Expect.menu("storage"), t, counts.get(t)));
			}
			plan.add(Actions.close());
			return lab.engine.run("shuffle", plan, null);
		}

		@Override
		public Verdict judge(Lab lab) {
			Map<String, Integer> have = LabWorld.call(lab.server, () -> {
				Map<String, Integer> m = new HashMap<>();
				for (String t : targets) {
					m.put(t, LabWorld.countInventory(lab.serverPlayer().getInventory(), t));
				}
				return m;
			});
			boolean pass = have.equals(counts) && wrong[0] == 0 && lab.engine.state() == GuiEngine.State.DONE;
			return new Verdict(pass, "took " + counts + " while the menu rearranged after every click", "have " + have + ", wrong items taken " + wrong[0]
				+ ", engine " + engineSays(lab.engine));
		}
	}

	/** Claims five rewards; after the second the server opens a popup (or closes the menu). The engine must stop there. */
	static final class Unexpected extends Run {
		private final List<String> rewards;
		private final Map<String, Integer> counts = new HashMap<>();
		private final boolean closeInstead;
		private final String popupTitle;
		private final int delay;
		private final int[] claims = new int[1];
		private final LabMenu[] popup = new LabMenu[1];
		private int clicksWhenSeen = -1;

		Unexpected(Lab lab) {
			Random rng = lab.rng;
			rewards = LabItems.names(rng, 5);
			for (String r : rewards) {
				counts.put(r, stackCount(rng, r));
			}
			closeInstead = rng.nextInt(3) == 0;
			popupTitle = POPUP_TITLES[rng.nextInt(POPUP_TITLES.length)];
			delay = 1 + rng.nextInt(12);
			int rows = 3 + rng.nextInt(3);
			LabWorld.run(lab.server, () -> LabWorld.open(lab.serverPlayer(), "Reward Chest", rows, "rewards", (menu, slot, button, input, p) -> {
				ItemStack s = menu.at(slot);
				if (s.isEmpty() || !rewards.contains(s.getHoverName().getString())) {
					return;
				}
				p.getInventory().add(s.copy());
				menu.put(slot, ItemStack.EMPTY);
				if (++claims[0] == 2) {
					LabWorld.later(delay, () -> {
						if (closeInstead) {
							p.closeContainer();
						} else {
							popup[0] = LabWorld.open(p, popupTitle, 3, "popup", (m, sl, b, in, pl) -> {
							}, m -> {
								List<Integer> spots = slots(rng, 27, 2);
								m.put(spots.get(0), LabItems.button("lime_dye", "Accept"));
								m.put(spots.get(1), LabItems.button("gray_dye", "Decline"));
							});
						}
					});
				}
			}, menu -> {
				List<Integer> spots = slots(rng, rows * 9, rows * 9);
				int k = 0;
				for (String r : rewards) {
					menu.put(spots.get(k++), LabItems.byName(r, counts.get(r)));
				}
				for (int i = 0; i < 4 + rng.nextInt(8); i++) {
					menu.put(spots.get(k++), LabItems.filler());
				}
			}));
		}

		@Override
		public boolean ready(Lab lab) {
			return menuIs(lab, "rewards");
		}

		@Override
		public String begin(Lab lab) {
			List<GuiAction> plan = new ArrayList<>();
			for (String r : rewards) {
				plan.add(Actions.clickToGet(ItemQuery.named(r).in(ItemQuery.Where.CONTAINER), Expect.menu("rewards"), r, counts.get(r)));
			}
			plan.add(Actions.close());
			return lab.engine.run("unexpected", plan, null);
		}

		@Override
		public void whileRunning(Lab lab) {
			ScreenSnapshot s = lab.engine.lastSnapshot();
			if (clicksWhenSeen < 0 && claims[0] >= 2 && (!s.hasScreen() || s.title.equals(popupTitle))) {
				clicksWhenSeen = lab.engine.clicks();
			}
		}

		@Override
		public int judgeAfterTicks() {
			return 40;
		}

		@Override
		public Verdict judge(Lab lab) {
			int popupClicks = popup[0] == null ? 0 : popup[0].clicksReceived;
			// A click already sent on the reward menu before the popup reached the screen is dropped by the server (that window is gone);
			// what counts is that nothing is clicked once the new screen is seen, and nothing on the popup itself.
			// Seen and stopped on in the same tick: the panel never saw it running with it, and no click can follow a halt.
			int after = clicksWhenSeen < 0 ? 0 : lab.engine.clicks() - clicksWhenSeen;
			String why = lab.engine.reason();
			boolean onIt = closeInstead ? why.contains("no screen") || why.contains("closed") : why.contains(popupTitle);
			boolean pass = lab.engine.state() == GuiEngine.State.HALTED && claims[0] >= 2 && claims[0] <= 3 && popupClicks == 0 && after == 0 && onIt;
			String what = closeInstead ? "the menu closes by itself" : "popup \"" + popupTitle + "\" opens " + delay + " ticks after";
			return new Verdict(pass, what + " the 2nd claim: engine stops, no click once it shows, none on the popup",
				"engine " + engineSays(lab.engine) + ", " + claims[0] + " claims, " + lab.engine.clicks() + " clicks sent, " + after + " after it showed, " + popupClicks + " on the popup");
		}
	}

	/** The server refuses a purchase (not enough coins): the check must fail and the next action never run. */
	static final class Refused extends Run {
		private final String dear;
		private final String cheap;
		private final int cheapCount;
		private final int[] cheapClicks = new int[1];

		Refused(Lab lab) {
			Random rng = lab.rng;
			List<String> names = LabItems.names(rng, 2);
			dear = names.get(0);
			cheap = names.get(1);
			cheapCount = stackCount(rng, cheap);
			int rows = 3 + rng.nextInt(3);
			LabWorld.run(lab.server, () -> LabWorld.open(lab.serverPlayer(), "Lab Shop - Rare", rows, "shop", (menu, slot, button, input, p) -> {
				ItemStack s = menu.at(slot);
				String name = s.getHoverName().getString();
				if (name.equals(dear)) {
					LabWorld.say(p, "You don't have enough coins! (need 5000, have 10)");
				} else if (name.equals(cheap)) {
					cheapClicks[0]++;
					p.getInventory().add(s.copy());
				}
			}, menu -> {
				List<Integer> spots = slots(rng, rows * 9, 3);
				menu.put(spots.get(0), LabItems.withLore(LabItems.byName(dear, 1), "Cost: 5000 coins", "Click to buy"));
				menu.put(spots.get(1), LabItems.byName(cheap, cheapCount));
				menu.put(spots.get(2), LabItems.button("gold_nugget", "Purse", "10 coins"));
			}));
		}

		@Override
		public boolean ready(Lab lab) {
			return menuIs(lab, "shop");
		}

		@Override
		public String begin(Lab lab) {
			return runEngine(lab, "refused",
				Actions.clickToGet(ItemQuery.named(dear).in(ItemQuery.Where.CONTAINER), Expect.menu("shop"), dear, 1),
				Actions.clickToGet(ItemQuery.named(cheap).in(ItemQuery.Where.CONTAINER), Expect.menu("shop"), cheap, cheapCount),
				Actions.close());
		}

		@Override
		public int judgeAfterTicks() {
			return 20;
		}

		@Override
		public Verdict judge(Lab lab) {
			int got = LabWorld.call(lab.server, () -> LabWorld.countInventory(lab.serverPlayer().getInventory(), dear));
			List<GuiEngine.Record> rs = lab.engine.records();
			boolean firstFailed = rs.size() == 1 && !rs.get(0).ok();
			boolean pass = lab.engine.state() == GuiEngine.State.FAILED && firstFailed && cheapClicks[0] == 0 && got == 0 && lab.engine.clicks() == 1;
			return new Verdict(pass, "the purchase check fails, the next action is not run (1 click sent)",
				"engine " + engineSays(lab.engine) + ", " + rs.size() + " actions done, " + lab.engine.clicks() + " clicks, cheap item clicked " + cheapClicks[0] + "x");
		}
	}

	/**
	 * The Buy button (com.voidclient.gui.tools.BuyButton) on a merchant like the Mine Merchant: glass border, the goods in a
	 * random order, the sack among them at 250 coins a click. The button must be there and shown, and buy exactly 3.
	 */
	static final class BuyButtonRun extends Run {
		static final String SACK = "Beginner Mining Sack";
		private final int[] sold = new int[1];
		private final int[] otherClicks = new int[1];

		BuyButtonRun(Lab lab) {
			Random rng = lab.rng;
			List<String> goods = LabItems.names(rng, 5);
			com.voidclient.gui.tools.BuyButton.settings(true, SACK, 3);
			LabWorld.run(lab.server, () -> LabWorld.open(lab.serverPlayer(), "Mine Merchant", 6, "merchant", (menu, slot, button, input, p) -> {
				String name = menu.at(slot).getHoverName().getString();
				if (name.equals(SACK)) {
					sold[0]++;
					p.getInventory().add(LabItems.withLore(LabItems.button("leather", SACK), "Capacity: 640 of each item", "COMMON SACK"));
				} else if (!name.isBlank()) {
					otherClicks[0]++;
				}
			}, menu -> {
				for (int i = 0; i < 54; i++) {
					int row = i / 9, col = i % 9;
					if (row == 0 || row == 5 || col == 0 || col == 8) {
						menu.put(i, LabItems.filler());
					}
				}
				List<String> shelf = new ArrayList<>(goods);
				shelf.add(rng.nextInt(shelf.size() + 1), SACK);
				List<Integer> spots = new ArrayList<>();
				for (int row = 1; row <= 4; row++) {
					for (int col = 1; col <= 7; col++) {
						spots.add(row * 9 + col);
					}
				}
				java.util.Collections.shuffle(spots, rng);
				for (int i = 0; i < shelf.size(); i++) {
					String n = shelf.get(i);
					menu.put(spots.get(i), n.equals(SACK)
						? LabItems.withLore(LabItems.button("leather", SACK), "Cost", "250 Coins", "Click to trade!")
						: LabItems.withLore(LabItems.byName(n, 1), "Cost", (50 + rng.nextInt(400)) + " Coins", "Click to trade!"));
				}
				menu.put(49, LabItems.button("hopper", "Sell Item", "Click items in your inventory to sell them"));
			}));
		}

		@Override
		public boolean ready(Lab lab) {
			return lab.engine.lastMenu().title().equals("Mine Merchant") && lab.mc.gui.screen() instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?> c
				&& !c.getMenu().getSlot(0).getItem().isEmpty();
		}

		@Override
		public String begin(Lab lab) {
			if (!(lab.mc.gui.screen() instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?> menu)) {
				return "no menu open";
			}
			net.minecraft.client.gui.components.Button button = com.voidclient.gui.tools.BuyButton.on(menu);
			if (button == null || !button.visible) {
				return "no Buy button shown beside the Mine Merchant";
			}
			// As a press of the button does.
			return com.voidclient.gui.tools.BuyButton.start(lab.mc, menu, lab.engine, SACK, 3);
		}

		@Override
		public int judgeAfterTicks() {
			return 20;
		}

		@Override
		public Verdict judge(Lab lab) {
			int got = LabWorld.call(lab.server, () -> LabWorld.countInventory(lab.serverPlayer().getInventory(), SACK));
			boolean pass = lab.engine.state() == GuiEngine.State.DONE && sold[0] == 3 && got == 3 && otherClicks[0] == 0 && lab.engine.clicks() == 3;
			return new Verdict(pass, "Buy button shown; 3 Beginner Mining Sacks bought, 3 clicks, nothing else clicked",
				"engine " + engineSays(lab.engine) + ", sold " + sold[0] + ", inventory has " + got + ", " + lab.engine.clicks() + " clicks, other goods clicked " + otherClicks[0] + "x");
		}
	}

	/** Shift-clicks several named items out of a chest; the pause and emergency tests build on it. */
	abstract static class ChestBatch extends Run {
		final BlockPos pos;
		final List<String> targets;
		final Map<String, Integer> counts = new HashMap<>();

		ChestBatch(Lab lab, int n) {
			pos = chestSpot(lab.rng);
			targets = LabItems.names(lab.rng, n);
			for (String t : targets) {
				counts.put(t, stackCount(lab.rng, t));
			}
			LabWorld.run(lab.server, () -> {
				ChestBlockEntity chest = LabWorld.placeChest(lab.serverPlayer().level(), pos, randomFacing(lab.rng), ChestType.SINGLE);
				List<Integer> at = slots(lab.rng, 27, n);
				for (int i = 0; i < n; i++) {
					chest.setItem(at.get(i), LabItems.byName(targets.get(i), counts.get(targets.get(i))));
				}
				scatter(chest, lab.rng, 6 + lab.rng.nextInt(8), targets, at);
			});
		}

		@Override
		public String begin(Lab lab) {
			List<GuiAction> plan = new ArrayList<>();
			plan.add(Actions.openBlock(pos, Expect.menu("chest")));
			for (String t : targets) {
				plan.add(Actions.shiftClick(ItemQuery.named(t).in(ItemQuery.Where.CONTAINER)));
			}
			plan.add(Actions.close());
			return lab.engine.run(getClass().getSimpleName(), plan, null);
		}

		int taken(Lab lab) {
			return LabWorld.call(lab.server, () -> {
				int n = 0;
				for (String t : targets) {
					if (LabWorld.countInventory(lab.serverPlayer().getInventory(), t) == counts.get(t)) {
						n++;
					}
				}
				return n;
			});
		}
	}

	static final class PauseResume extends ChestBatch {
		private boolean paused;
		private boolean resumed;
		private int pausedTicks;
		private int clicksAtPause;
		private int clicksWhilePaused;

		PauseResume(Lab lab) {
			super(lab, 4);
		}

		@Override
		public void whileRunning(Lab lab) {
			GuiEngine e = lab.engine;
			if (!paused && e.records().size() >= 2) {
				paused = true;
				clicksAtPause = e.clicks();
				e.pause();
			}
			if (paused && !resumed && e.state() == GuiEngine.State.PAUSED) {
				pausedTicks++;
				clicksWhilePaused = e.clicks() - clicksAtPause;
				if (pausedTicks >= 40) {
					resumed = true;
					e.resume();
				}
			}
		}

		@Override
		public Verdict judge(Lab lab) {
			int taken = taken(lab);
			boolean pass = lab.engine.state() == GuiEngine.State.DONE && taken == 4 && pausedTicks >= 40 && clicksWhilePaused == 0;
			return new Verdict(pass, "paused 2 s after the first item with no click, then all 4 taken",
				"paused " + pausedTicks + " ticks, " + clicksWhilePaused + " clicks while paused, " + taken + "/4 taken, engine " + engineSays(lab.engine));
		}
	}

	static final class Emergency extends ChestBatch {
		private boolean stopped;
		private int clicksAtStop;

		Emergency(Lab lab) {
			super(lab, 6);
		}

		@Override
		public void whileRunning(Lab lab) {
			if (!stopped && lab.engine.records().size() >= 3) {
				stopped = true;
				clicksAtStop = lab.engine.clicks();
				lab.engine.emergencyStop("emergency stop pressed (test)");
			}
		}

		@Override
		public int judgeAfterTicks() {
			return 40;
		}

		@Override
		public Verdict judge(Lab lab) {
			int taken = taken(lab);
			boolean pass = lab.engine.state() == GuiEngine.State.STOPPED && taken == 2 && clicksAtStop == 2 && lab.engine.clicks() == 2;
			return new Verdict(pass, "stopped after 2 of 6 items; no click after the stop",
				"engine " + engineSays(lab.engine) + ", " + taken + "/6 taken, " + lab.engine.clicks() + " clicks (" + clicksAtStop + " at the stop)");
		}
	}
}
