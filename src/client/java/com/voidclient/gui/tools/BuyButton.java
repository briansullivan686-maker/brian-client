package com.voidclient.gui.tools;

import com.voidclient.gui.engine.Actions;
import com.voidclient.gui.engine.GuiAction;
import com.voidclient.gui.engine.GuiAction.Expect;
import com.voidclient.gui.engine.GuiEngine;
import com.voidclient.gui.engine.ItemQuery;
import com.voidclient.gui.mixin.ContainerScreenInvoker;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;

/**
 * A button beside any menu that holds the item set on the Void menu's GUI Lab page (the user's first, 2026-12-13: the
 * Beginner Mining Sack at the Mine Merchant, 3 times): pressed, the GUI engine buys it that many times, one click at a
 * time, each one checked (one more in the inventory, the same menu still open) before the next. A failed check, another
 * screen, or the button pressed again (or the stop key) ends it.
 */
public final class BuyButton {
	private static volatile boolean shown = true;
	private static volatile String item = "Beginner Mining Sack";
	private static volatile int times = 3;

	private BuyButton() {
	}

	public static void settings(boolean on, String name, int count) {
		shown = on;
		item = name == null ? "" : name.trim();
		times = Math.max(1, Math.min(64, count));
	}

	/** From the screen's init: the button, when the menu holds the item. */
	public static void addTo(Minecraft client, Screen screen, int width, GuiEngine engine) {
		if (!shown || item.isEmpty() || !(screen instanceof AbstractContainerScreen<?> menu) || screen instanceof InventoryScreen
			|| screen instanceof CreativeModeInventoryScreen) {
			return;
		}
		ContainerScreenInvoker at = (ContainerScreenInvoker) menu;
		int w = Math.max(90, Math.min(240, client.font.width("Buy " + times + "x " + item) + 16));
		int x = at.voidgui$leftPos() + at.voidgui$imageWidth() + 4;
		if (x + w > width - 2) {
			x = Math.max(2, at.voidgui$leftPos() - w - 4);
		}
		String name = item;
		int count = times;
		Button button = Button.builder(Component.literal("Buy " + count + "x " + name), b -> press(client, menu, engine, name, count))
			.bounds(x, at.voidgui$topPos(), w, 20).build();
		button.visible = holds(menu, name);
		Screens.getWidgets(screen).add(button);
		ScreenEvents.afterExtract(screen).register((s, g, mx, my, delta) -> {
			// The menu's items come a moment after it opens, and change: shown while the item is there, or while buying.
			boolean buying = engine.state().busy() && engine.plan().startsWith("Buy ");
			button.visible = buying || holds(menu, name);
			button.setMessage(Component.literal(buying ? "Stop buying" : "Buy " + count + "x " + name));
		});
	}

	private static void press(Minecraft client, AbstractContainerScreen<?> menu, GuiEngine engine, String name, int count) {
		if (engine.state().busy()) {
			engine.emergencyStop("stopped with the buy button");
			say(client, "Buying stopped.");
			return;
		}
		String refused = start(client, menu, engine, name, count);
		if (refused != null) {
			say(client, "Can't buy: " + refused);
		}
	}

	/** What the button does: null when the buying started, or why not. */
	public static String start(Minecraft client, AbstractContainerScreen<?> menu, GuiEngine engine, String name, int count) {
		String title = menu.getTitle().getString();
		Expect here = Expect.of("the menu \"" + title + "\"", r -> r.title().equals(title));
		List<GuiAction> buys = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			buys.add(Actions.clickToGet(ItemQuery.named(name).in(ItemQuery.Where.CONTAINER), here, name, 1));
		}
		return engine.run("Buy " + count + "x " + name, buys, () -> say(client, "Buy " + count + "x " + name + ": "
			+ engine.state().label + (engine.reason().isEmpty() ? "" : " (" + engine.reason() + ")") + ", " + engine.clicks() + " clicks"));
	}

	/** The button on this screen, if there is one (for the GUI Lab's test). */
	public static Button on(Screen screen) {
		for (var widget : Screens.getWidgets(screen)) {
			if (widget instanceof Button b && b.getMessage().getString().startsWith("Buy ")) {
				return b;
			}
		}
		return null;
	}

	/** The menu's own slots (not the player's inventory) hold an item of that name. */
	private static boolean holds(AbstractContainerScreen<?> menu, String name) {
		for (Slot slot : menu.getMenu().slots) {
			if (!(slot.container instanceof Inventory) && slot.hasItem() && slot.getItem().getHoverName().getString().equals(name)) {
				return true;
			}
		}
		return false;
	}

	private static void say(Minecraft client, String text) {
		if (client.player != null) {
			client.player.sendSystemMessage(Component.literal("[Void] " + text));
		}
	}
}
