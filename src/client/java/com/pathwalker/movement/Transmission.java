package com.pathwalker.movement;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.Vec3;

/**
 * The Aspect of the Void's teleport: a right-click carries the player some blocks the way they are looking. The rule for
 * where it puts them is here, in one place, because two things have to agree on it: the item, which does it (the test
 * item in local worlds, testing/VoidAspect), and the pilot, which works out before every click where it will come out
 * (aotv/AotvTravel).
 *
 * Two items are recognised. PathWalker's own test item, a diamond shovel named "Aspect of the Void", reaches TEST_RANGE.
 * The Hypixel SkyBlock item (its SkyBlock id ASPECT_OF_THE_VOID in the item's custom data) reaches 8 blocks and one more
 * for each Transmission Tuner on it, four at most (the SkyBlock wiki, December 2026). Its rule for where it puts the
 * player isn't published, and nothing here has been checked against a server: the rule below is the test item's, which
 * the wiki's description fits (it stops at walls, and always puts the player in the middle of a block).
 */
public final class Transmission {
	public static final String ITEM_NAME = "Aspect of the Void";
	/** The SkyBlock item's id, in its custom data. */
	public static final String SKYBLOCK_ID = "ASPECT_OF_THE_VOID";
	/** How far one use of the test item carries the player. PATHWALKER_AOTV_RANGE sets it for one run, to fly a test as the real item would. */
	public static final double TEST_RANGE = rangeForRun(12.0);
	/** The SkyBlock item's reach with no Transmission Tuners, and how many it takes. */
	public static final double BASE_RANGE = 8.0;
	public static final int MOST_TUNERS = 4;
	/** Ticks between uses: the pilot's own, as quick as a player clicks (the SkyBlock item has no wait of its own, only a mana cost). */
	public static final int COOLDOWN_TICKS = 4;
	private static final double STEP = 0.1;
	/** "Teleport 8 blocks ahead of you", as the SkyBlock item's description says it. */
	private static final Pattern SAYS_REACH = Pattern.compile("Teleport (\\d+) blocks? ahead");

	/** The reach the pilot plans its clicks for: the item's own, set when a trip begins. */
	private static double range = TEST_RANGE;

	/** How far an item reaches, and where that was read from (for the log). */
	public record Reach(double blocks, String from) {
	}

	private Transmission() {
	}

	/** The reach the trip under way plans its clicks for (AotvTravel sets it when a trip begins). */
	public static double range() {
		return range;
	}

	/** From now on clicks are planned for this reach. */
	public static void planFor(double blocks) {
		range = blocks;
	}

	/**
	 * Whether this stack is an Aspect of the Void: the SkyBlock item by its id, or a diamond shovel with the name in its
	 * own (the test item is named that exactly; a reforged SkyBlock one is "Heroic Aspect of the Void" and the like).
	 */
	public static boolean isItem(ItemStack stack) {
		if (stack == null || stack.isEmpty()) {
			return false;
		}
		return isSkyBlockItem(stack) || stack.is(Items.DIAMOND_SHOVEL) && stack.getHoverName().getString().contains(ITEM_NAME);
	}

	/** Whether this is the SkyBlock item, by the id in its custom data. */
	public static boolean isSkyBlockItem(ItemStack stack) {
		CompoundTag data = skyBlockData(stack);
		return data != null && SKYBLOCK_ID.equals(data.getStringOr("id", ""));
	}

	/**
	 * How far this item carries the player. The SkyBlock item: 8 blocks and one for each Transmission Tuner, read from its
	 * custom data (tuned_transmission), else from the reach its description gives, else 8. Anything else is the test item.
	 */
	public static Reach reachOf(ItemStack stack) {
		if (stack == null || stack.isEmpty() || !isSkyBlockItem(stack)) {
			return new Reach(TEST_RANGE, "the test item");
		}
		CompoundTag data = skyBlockData(stack);
		if (data.contains("tuned_transmission")) {
			int tuners = Mth.clamp(data.getIntOr("tuned_transmission", 0), 0, MOST_TUNERS);
			return new Reach(BASE_RANGE + tuners, String.format("the SkyBlock item, %d Transmission Tuner%s", tuners, tuners == 1 ? "" : "s"));
		}
		ItemLore lore = stack.get(DataComponents.LORE);
		if (lore != null) {
			for (Component line : lore.lines()) {
				Matcher says = SAYS_REACH.matcher(line.getString());
				if (says.find()) {
					double blocks = Mth.clamp(Integer.parseInt(says.group(1)), BASE_RANGE, BASE_RANGE + MOST_TUNERS);
					return new Reach(blocks, "the SkyBlock item, as its description says");
				}
			}
		}
		return new Reach(BASE_RANGE, "the SkyBlock item, no Transmission Tuners found on it");
	}

	/**
	 * What tells this item from another, for remembering a reach measured with it: the SkyBlock item's own uuid, else its
	 * name. Two copies of the test item, or two SkyBlock ones that carry no uuid, are the same item here.
	 */
	public static String identity(ItemStack stack) {
		if (stack == null || stack.isEmpty()) {
			return "";
		}
		CompoundTag data = skyBlockData(stack);
		String uuid = data == null ? "" : data.getStringOr("uuid", "");
		return uuid.isEmpty() ? "name:" + stack.getHoverName().getString() : "uuid:" + uuid;
	}

	/** The SkyBlock data in an item's custom data: at its top, or (on older items) under ExtraAttributes. Null when it has none. */
	private static CompoundTag skyBlockData(ItemStack stack) {
		CustomData custom = stack.get(DataComponents.CUSTOM_DATA);
		if (custom == null) {
			return null;
		}
		CompoundTag tag = custom.copyTag();
		return tag.contains("ExtraAttributes") ? tag.getCompoundOrEmpty("ExtraAttributes") : tag;
	}

	private static double rangeForRun(double otherwise) {
		try {
			String value = System.getenv("PATHWALKER_AOTV_RANGE");
			return value == null || value.isBlank() ? otherwise : Mth.clamp(Double.parseDouble(value.trim()), 1.0, 64.0);
		} catch (NumberFormatException e) {
			return otherwise;
		}
	}

	/**
	 * Where a use from this eye position, looking this way, puts the player's feet: the middle of a block, at its bottom.
	 * Null when the way is blocked from the first step.
	 *
	 * The line of sight is followed from the eye until it runs into a block or reaches the range. The line is at head height,
	 * so the feet go to the block under the last clear one when that is clear too, and into the last clear one otherwise.
	 * Looking level across flat ground therefore lands on the ground the range on, and looking down at a spot on the
	 * floor lands on that spot, which is how the range is shortened on purpose. Nothing is checked about what lies under
	 * the feet: over a drop the player arrives in the air and falls.
	 */
	public static Vec3 destination(BlockGetter level, Vec3 eye, float yaw, float pitch, double range) {
		Vec3 look = Vec3.directionFromRotation(pitch, yaw);
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		Vec3 best = null;
		long lastBlock = Long.MIN_VALUE;
		for (double d = STEP; d <= range + 1.0E-9; d += STEP) {
			pos.set(Mth.floor(eye.x + look.x * d), Mth.floor(eye.y + look.y * d), Mth.floor(eye.z + look.z * d));
			long key = pos.asLong();
			if (key == lastBlock) {
				continue;
			}
			lastBlock = key;
			if (!isClear(level, pos)) {
				break;
			}
			BlockPos below = pos.below();
			if (isClear(level, below)) {
				best = new Vec3(below.getX() + 0.5, below.getY(), below.getZ() + 0.5);
			} else if (isClear(level, pos.above())) {
				best = new Vec3(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
			}
		}
		return best;
	}

	private static boolean isClear(BlockGetter level, BlockPos pos) {
		return level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
	}
}
