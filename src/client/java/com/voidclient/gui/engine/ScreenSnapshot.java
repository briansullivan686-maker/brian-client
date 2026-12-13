package com.voidclient.gui.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;

/**
 * What is on screen this tick, as plain values: the screen, its title, the menu's slots and what is in each, and the
 * item held on the cursor. Taken fresh every tick; nothing in the engine keeps slot numbers from one tick to the next.
 */
public final class ScreenSnapshot {
	/** Where a slot belongs: the open menu's own container, the player's main inventory, or the hotbar. */
	public enum Region {
		CONTAINER, PLAYER_MAIN, HOTBAR, PLAYER_OTHER;

		public boolean isPlayer() {
			return this != CONTAINER;
		}
	}

	/** One slot. {@code slot} is the menu's slot number (what a click names); {@code index} is the slot in its own container. */
	public record SlotItem(int slot, int index, Region region, String id, int count, String name, List<String> lore, boolean empty) {
		public String describe() {
			return empty ? "empty" : name + (count > 1 ? " x" + count : "");
		}

		public boolean same(SlotItem other) {
			return other != null && empty == other.empty && count == other.count && id.equals(other.id) && name.equals(other.name);
		}
	}

	public final String screenClass;
	/** Empty when no screen is open. */
	public final String title;
	/** -1 when no container screen is open. */
	public final int containerId;
	public final int stateId;
	/** Slots in the menu's own container (27 for a chest, 54 for a large one, 0 for the player's own inventory screen). */
	public final int containerSlots;
	/** Every slot of the menu, empty ones too, in menu order. */
	public final List<SlotItem> slots;
	public final SlotItem carried;
	public final boolean playerInventoryScreen;
	private final int signature;

	private ScreenSnapshot(String screenClass, String title, int containerId, int stateId, int containerSlots, List<SlotItem> slots,
		SlotItem carried, boolean playerInventoryScreen) {
		this.screenClass = screenClass;
		this.title = title;
		this.containerId = containerId;
		this.stateId = stateId;
		this.containerSlots = containerSlots;
		this.slots = List.copyOf(slots);
		this.carried = carried;
		this.playerInventoryScreen = playerInventoryScreen;
		int h = Objects.hash(screenClass, title, containerId);
		for (SlotItem s : slots) {
			h = h * 31 + (s.empty ? 0 : Objects.hash(s.id, s.count, s.name));
		}
		h = h * 31 + (carried.empty ? 0 : Objects.hash(carried.id, carried.count, carried.name));
		this.signature = h;
	}

	public static ScreenSnapshot take(Minecraft client) {
		Screen screen = client.gui.screen();
		String screenClass = screen == null ? "none" : screen.getClass().getSimpleName();
		String title = screen == null ? "" : plain(screen.getTitle());
		if (!(screen instanceof AbstractContainerScreen<?> containerScreen) || client.player == null) {
			return new ScreenSnapshot(screenClass, title, -1, 0, 0, List.of(), emptyItem(-1), false);
		}
		AbstractContainerMenu menu = containerScreen.getMenu();
		List<SlotItem> slots = new ArrayList<>();
		int own = 0;
		boolean inventoryScreen = menu == client.player.inventoryMenu;
		for (Slot slot : menu.slots) {
			Region region;
			if (slot.container instanceof Inventory) {
				int i = slot.getContainerSlot();
				region = i < 9 ? Region.HOTBAR : i < 36 ? Region.PLAYER_MAIN : Region.PLAYER_OTHER;
			} else {
				region = Region.CONTAINER;
				own++;
			}
			slots.add(item(slot.index, slot.getContainerSlot(), region, slot.getItem()));
		}
		if (inventoryScreen) {
			own = 0;
		}
		return new ScreenSnapshot(screenClass, title, menu.containerId, menu.getStateId(), own, slots, item(-1, -1, Region.PLAYER_OTHER, menu.getCarried()),
			inventoryScreen);
	}

	static SlotItem item(int slot, int index, Region region, ItemStack stack) {
		if (stack == null || stack.isEmpty()) {
			return new SlotItem(slot, index, region, "", 0, "", List.of(), true);
		}
		List<String> lore = new ArrayList<>();
		ItemLore itemLore = stack.get(DataComponents.LORE);
		if (itemLore != null) {
			for (Component line : itemLore.lines()) {
				lore.add(plain(line));
			}
		}
		return new SlotItem(slot, index, region, BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath(), stack.getCount(), plain(stack.getHoverName()), lore, false);
	}

	private static SlotItem emptyItem(int slot) {
		return new SlotItem(slot, -1, Region.PLAYER_OTHER, "", 0, "", List.of(), true);
	}

	/** Text without colour codes, as servers often put section-sign codes into names. */
	public static String plain(Component component) {
		String s = component.getString();
		String stripped = ChatFormatting.stripFormatting(s);
		return stripped == null ? s : stripped.trim();
	}

	public boolean hasScreen() {
		return !"none".equals(screenClass);
	}

	public boolean isContainer() {
		return containerId >= 0;
	}

	public int signature() {
		return signature;
	}

	public SlotItem slot(int slot) {
		return slot >= 0 && slot < slots.size() ? slots.get(slot) : null;
	}

	/** Every non-empty slot matching the query, in menu order. */
	public List<SlotItem> find(ItemQuery query) {
		List<SlotItem> out = new ArrayList<>();
		for (SlotItem s : slots) {
			if (!s.empty && query.matches(s)) {
				out.add(s);
			}
		}
		return out;
	}

	public SlotItem first(ItemQuery query) {
		for (SlotItem s : slots) {
			if (!s.empty && query.matches(s)) {
				return s;
			}
		}
		return null;
	}

	/** How many items match, counting stack sizes. */
	public int count(ItemQuery query) {
		int n = 0;
		for (SlotItem s : find(query)) {
			n += s.count;
		}
		return n;
	}

	public SlotItem firstEmpty(Region region) {
		for (SlotItem s : slots) {
			if (s.empty && (region == null || s.region == region || region == Region.PLAYER_MAIN && s.region == Region.HOTBAR)) {
				return s;
			}
		}
		return null;
	}

	/** The menu slot showing player inventory slot {@code index} (0-8 hotbar), or null. */
	public SlotItem playerSlot(int index) {
		for (SlotItem s : slots) {
			if (s.region.isPlayer() && s.index == index) {
				return s;
			}
		}
		return null;
	}

	public int itemCount() {
		int n = 0;
		for (SlotItem s : slots) {
			if (!s.empty) {
				n++;
			}
		}
		return n;
	}

	public String describe() {
		return hasScreen() ? screenClass + " \"" + title + "\"" : "no screen";
	}
}
