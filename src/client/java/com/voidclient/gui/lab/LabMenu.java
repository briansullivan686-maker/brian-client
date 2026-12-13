package com.voidclient.gui.lab;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;

/**
 * A server-side menu of the GUI Lab, built the way servers build their item menus: a chest window whose items are
 * buttons. The player can't take or put items in it (as on a real server's menus); a click on one of its slots goes to
 * the menu's handler instead. The client sees an ordinary chest window with a title and items, nothing more.
 */
public final class LabMenu extends ChestMenu {
	/** What happens when a slot of the menu is clicked, and every server tick while it is open. */
	public interface Behaviour {
		void clicked(LabMenu menu, int slot, int button, ContainerInput input, ServerPlayer player);

		default void tick(LabMenu menu, ServerPlayer player) {
		}
	}

	private final SimpleContainer items;
	private final Behaviour behaviour;
	public final String kind;
	/** Clicks the server received on this menu's own slots: the lab checks some menus were never clicked. */
	public int clicksReceived;
	public int ticksOpen;

	private LabMenu(MenuType<?> type, int id, Inventory inventory, SimpleContainer items, int rows, String kind, Behaviour behaviour) {
		super(type, id, inventory, items, rows);
		this.items = items;
		this.kind = kind;
		this.behaviour = behaviour;
	}

	public static LabMenu create(int id, Inventory inventory, int rows, String kind, Behaviour behaviour) {
		MenuType<?> type = switch (rows) {
			case 1 -> MenuType.GENERIC_9x1;
			case 2 -> MenuType.GENERIC_9x2;
			case 3 -> MenuType.GENERIC_9x3;
			case 4 -> MenuType.GENERIC_9x4;
			case 5 -> MenuType.GENERIC_9x5;
			default -> MenuType.GENERIC_9x6;
		};
		return new LabMenu(type, id, inventory, new SimpleContainer(rows * 9), Math.max(1, Math.min(6, rows)), kind, behaviour);
	}

	public int size() {
		return items.getContainerSize();
	}

	public void put(int slot, ItemStack stack) {
		items.setItem(slot, stack);
	}

	public ItemStack at(int slot) {
		return items.getItem(slot);
	}

	public void clearAll() {
		items.clearContent();
	}

	@Override
	public void clicked(int slotId, int button, ContainerInput input, Player player) {
		if (slotId >= 0 && slotId < size()) {
			clicksReceived++;
			if (player instanceof ServerPlayer serverPlayer && behaviour != null) {
				behaviour.clicked(this, slotId, button, input, serverPlayer);
			}
			return;
		}
		// The player's own inventory below works as usual, but nothing goes into the menu.
		if (input == ContainerInput.QUICK_MOVE || input == ContainerInput.PICKUP_ALL || input == ContainerInput.QUICK_CRAFT) {
			return;
		}
		super.clicked(slotId, button, input, player);
	}

	@Override
	public ItemStack quickMoveStack(Player player, int slot) {
		return ItemStack.EMPTY;
	}

	public void serverTick(ServerPlayer player) {
		ticksOpen++;
		if (behaviour != null) {
			behaviour.tick(this, player);
		}
	}
}
