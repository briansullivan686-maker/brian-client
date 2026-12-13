package com.voidclient.gui.lab;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;

/** Items for the lab's menus and chests: named and with lore, as server menus have them, drawn from a seeded random. */
public final class LabItems {
	/** Name and the item it is shown as. Some names are near others on purpose ("Enchanted Diamond" and "Enchanted Diamond Block"). */
	static final String[][] POOL = {
		{"Enchanted Diamond", "diamond"}, {"Enchanted Diamond Block", "diamond_block"}, {"Diamond", "diamond"},
		{"Enchanted Iron", "iron_ingot"}, {"Enchanted Iron Block", "iron_block"}, {"Iron Ingot", "iron_ingot"},
		{"Mithril", "prismarine_crystals"}, {"Enchanted Mithril", "prismarine_crystals"}, {"Refined Mithril", "prismarine_crystals"},
		{"Titanium", "quartz"}, {"Enchanted Titanium", "quartz"}, {"Hard Stone", "stone"}, {"Cobblestone", "cobblestone"},
		{"Glacite Shard", "amethyst_shard"}, {"Golden Tooth", "gold_nugget"}, {"Ancient Claw", "flint"}, {"Lapis Crystal", "lapis_lazuli"},
		{"Enchanted Lapis", "lapis_lazuli"}, {"Coal Chunk", "coal"}, {"Enchanted Coal", "coal"}, {"Redstone Dust", "redstone"},
		{"Starfall", "nether_star"}, {"Treasurite", "emerald"}, {"Enchanted Emerald", "emerald"}, {"Fuel Tank", "hopper"},
		{"Drill Engine", "clock"}, {"Old Compass", "compass"}, {"Bone Fragment", "bone"}, {"Ender Shard", "ender_pearl"},
		{"Blaze Core", "blaze_rod"}, {"Slime Gel", "slime_ball"}, {"Wheat Bundle", "wheat"}, {"Carrot Crate", "carrot"},
		{"Golden Shovel", "golden_shovel"}, {"Golden Pickaxe", "golden_pickaxe"}, {"Diamond Pickaxe", "diamond_pickaxe"},
		{"Experience Flask", "experience_bottle"}, {"Lab Notes", "book"}, {"Paper Slip", "paper"}, {"Copper Coin", "copper_ingot"},
	};
	static final String[] RARITY = {"COMMON", "UNCOMMON", "RARE", "EPIC", "LEGENDARY"};

	private LabItems() {
	}

	public static Item item(String id) {
		return BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace(id));
	}

	public static ItemStack named(String id, String name, int count, String... lore) {
		ItemStack stack = new ItemStack(item(id), Math.max(1, Math.min(count, item(id).getDefaultMaxStackSize())));
		stack.set(DataComponents.CUSTOM_NAME, Component.literal(name).withStyle(s -> s.withItalic(false).withColor(ChatFormatting.WHITE)));
		if (lore.length > 0) {
			List<Component> lines = new ArrayList<>();
			for (String line : lore) {
				lines.add(Component.literal(line).withStyle(s -> s.withItalic(false).withColor(ChatFormatting.GRAY)));
			}
			stack.set(DataComponents.LORE, new ItemLore(lines));
		}
		return stack;
	}

	/** A random item from the pool, not named in {@code avoid}. */
	public static ItemStack random(Random rng, List<String> avoid) {
		for (int tries = 0; tries < 100; tries++) {
			String[] pick = POOL[rng.nextInt(POOL.length)];
			if (avoid.contains(pick[0])) {
				continue;
			}
			return of(pick, rng);
		}
		return named("paper", "Paper Slip", 1);
	}

	static ItemStack of(String[] pick, Random rng) {
		int max = item(pick[1]).getDefaultMaxStackSize();
		int count = max == 1 ? 1 : 1 + rng.nextInt(Math.min(max, 64));
		return named(pick[1], pick[0], count, "Rarity: " + RARITY[rng.nextInt(RARITY.length)], "Lab item");
	}

	/** A pool entry by name, as a stack of {@code count}. */
	public static ItemStack byName(String name, int count) {
		for (String[] p : POOL) {
			if (p[0].equals(name)) {
				return named(p[1], p[0], count, "Rarity: RARE", "Lab item");
			}
		}
		return named("paper", name, count);
	}

	/** {@code n} different names from the pool, in random order. */
	public static List<String> names(Random rng, int n) {
		List<String> all = new ArrayList<>();
		for (String[] p : POOL) {
			all.add(p[0]);
		}
		java.util.Collections.shuffle(all, rng);
		return new ArrayList<>(all.subList(0, Math.min(n, all.size())));
	}

	/** The near names of {@code name} in the pool (the decoys a careless match would take). */
	public static List<String> nearNames(String name) {
		List<String> out = new ArrayList<>();
		String[] words = name.split(" ");
		for (String[] p : POOL) {
			if (!p[0].equals(name) && (p[0].contains(name) || name.contains(p[0]) || p[0].contains(words[words.length - 1]))) {
				out.add(p[0]);
			}
		}
		return out;
	}

	/** The stack with its lore replaced by these lines. */
	public static ItemStack withLore(ItemStack stack, String... lore) {
		List<Component> lines = new ArrayList<>();
		for (String line : lore) {
			lines.add(Component.literal(line).withStyle(s -> s.withItalic(false).withColor(ChatFormatting.GRAY)));
		}
		stack.set(DataComponents.LORE, new ItemLore(lines));
		return stack;
	}

	public static ItemStack filler() {
		return named("black_stained_glass_pane", " ", 1);
	}

	public static ItemStack button(String id, String name, String... lore) {
		return named(id, name, 1, lore);
	}
}
