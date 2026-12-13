package com.pathwalker.testing;

import com.pathwalker.movement.Transmission;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

/**
 * The test item itself, for local worlds: a diamond shovel named "Aspect of the Void" whose right-click teleports the
 * player by the rule in movement/Transmission. A singleplayer world runs its server inside the game, so the mod can give
 * the shovel its ability there; on a real server the mod has no say, and this class does nothing.
 */
public final class VoidAspect {
	private static final Map<UUID, Long> lastUse = new HashMap<>();
	private static final int REFUSE_WITHIN_TICKS = 2;

	private VoidAspect() {
	}

	public static void register() {
		// Whoever carries the item takes no fall damage, here in local worlds. Travelling by it means being high in the air
		// most of the time, and anything that goes wrong up there would otherwise be a death.
		net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) ->
			!(entity instanceof ServerPlayer player && source.is(net.minecraft.tags.DamageTypeTags.IS_FALL) && carries(player)));
		UseItemCallback.EVENT.register((player, level, hand) -> {
			if (!Transmission.isItem(player.getItemInHand(hand))) {
				return InteractionResult.PASS;
			}
			// The game's own side just passes the click on; the world's side is where the player is moved.
			if (level.isClientSide() || !(player instanceof ServerPlayer serverPlayer) || !(level instanceof ServerLevel serverLevel)) {
				return InteractionResult.PASS;
			}
			long now = level.getGameTime();
			Long last = lastUse.get(player.getUUID());
			// The wait between uses is the pilot's to keep, and it keeps a longer one than the item asks. Here only a double
			// click is refused. Counted in this world's own ticks, the item's full wait comes out short whenever the world
			// falls behind the game (loading chunks on a fast trip), and a use refused in mid-air is a fall.
			if (last != null && now - last >= 0 && now - last < REFUSE_WITHIN_TICKS) {
				com.pathwalker.PathWalkerClient.LOGGER.info("[void-aspect] refused at world tick {}: used {} ticks ago (looking {} / {})", now, now - last,
					String.format("%.2f", player.getYRot()), String.format("%.2f", player.getXRot()));
				return InteractionResult.FAIL;
			}
			Vec3 to = Transmission.destination(level, player.getEyePosition(), player.getYRot(), player.getXRot(), reachOf(player.getItemInHand(hand)));
			if (to == null) {
				com.pathwalker.PathWalkerClient.LOGGER.info("[void-aspect] refused: nothing clear from {} looking {} / {}", player.getEyePosition(), player.getYRot(), player.getXRot());
				return InteractionResult.FAIL;
			}
			lastUse.put(player.getUUID(), now);
			// Every use is written down, not only the refused ones: a teleport the pilot didn't click (a stray click in the
			// game's window, a use left over from before a leg began) shows as a use here with no click of the pilot's beside it.
			com.pathwalker.PathWalkerClient.LOGGER.info("[void-aspect] used at world tick {}: from {} looking {} / {} to {}", now,
				String.format("%.1f, %.1f, %.1f", player.getX(), player.getY(), player.getZ()), String.format("%.2f", player.getYRot()), String.format("%.2f", player.getXRot()),
				String.format("%.1f, %.1f, %.1f", to.x, to.y, to.z));
			serverPlayer.teleportTo(serverLevel, to.x, to.y, to.z, Set.of(), player.getYRot(), player.getXRot(), false);
			// Arriving is not a fall: whatever height was lost on the way doesn't count, only the drop from here.
			serverPlayer.resetFallDistance();
			level.playSound(null, to.x, to.y, to.z, SoundEvents.ENDERMAN_TELEPORT, SoundSource.PLAYERS, 0.6F, 1.0F);
			return InteractionResult.SUCCESS;
		});
	}

	/**
	 * Development aid: PATHWALKER_AOTV_TUNERS=n gives a copy of the SkyBlock item in place of the test item, as the pilot
	 * finds that one: its SkyBlock id and n Transmission Tuners in its custom data, and a reforged name. Here it teleports
	 * as far as that item does (Transmission.reachOf), 8 + n blocks, so a test is flown as the real item would be.
	 */
	private static final String TUNERS_FOR_RUN = System.getenv("PATHWALKER_AOTV_TUNERS");
	/**
	 * Development aid: with PATHWALKER_AOTV_HIDE_TUNERS=1 as well, the copy's tuners are kept under a key of PathWalker's
	 * own instead of tuned_transmission. It still teleports 8 + n blocks here, but the pilot finds no tuners on it and
	 * plans for 8, as it would with a real item whose tuners it can't read: a test of the reach measured in flight.
	 */
	private static final boolean HIDE_TUNERS = "1".equals(System.getenv("PATHWALKER_AOTV_HIDE_TUNERS"));
	private static final String HIDDEN_TUNERS = "pathwalker_tuners";

	/** How far this item teleports here: by its hidden tuners when it has them, else as the pilot reads it (Transmission.reachOf). */
	private static double reachOf(ItemStack stack) {
		net.minecraft.world.item.component.CustomData custom = stack.get(DataComponents.CUSTOM_DATA);
		if (custom != null) {
			net.minecraft.nbt.CompoundTag tag = custom.copyTag();
			if (tag.contains(HIDDEN_TUNERS)) {
				return Transmission.BASE_RANGE + net.minecraft.util.Mth.clamp(tag.getIntOr(HIDDEN_TUNERS, 0), 0, Transmission.MOST_TUNERS);
			}
		}
		return Transmission.reachOf(stack).blocks();
	}

	/** A new Aspect of the Void. */
	public static ItemStack create() {
		ItemStack stack = new ItemStack(Items.DIAMOND_SHOVEL);
		if (isSkyBlockCopy()) {
			int tuners;
			try {
				tuners = Integer.parseInt(TUNERS_FOR_RUN.trim());
			} catch (NumberFormatException e) {
				tuners = 0;
			}
			net.minecraft.nbt.CompoundTag data = new net.minecraft.nbt.CompoundTag();
			data.putString("id", Transmission.SKYBLOCK_ID);
			data.putInt(HIDE_TUNERS ? HIDDEN_TUNERS : "tuned_transmission", tuners);
			stack.set(DataComponents.CUSTOM_DATA, net.minecraft.world.item.component.CustomData.of(data));
			stack.set(DataComponents.CUSTOM_NAME, Component.literal("Heroic " + Transmission.ITEM_NAME));
		} else {
			stack.set(DataComponents.CUSTOM_NAME, Component.literal(Transmission.ITEM_NAME));
		}
		stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
		return stack;
	}

	private static boolean isSkyBlockCopy() {
		return TUNERS_FOR_RUN != null && !TUNERS_FOR_RUN.isBlank();
	}

	/** Puts one in the player's inventory unless they have one already. Call on the server thread. */
	public static boolean give(ServerPlayer player) {
		if (isSkyBlockCopy()) {
			// A test item, or a copy made for another run, left in the world's inventory is swapped for this run's copy.
			ItemStack wanted = create();
			for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
				ItemStack held = player.getInventory().getItem(slot);
				if (Transmission.isItem(held) && !ItemStack.isSameItemSameComponents(held, wanted)) {
					player.getInventory().setItem(slot, ItemStack.EMPTY);
				}
			}
		}
		return !carries(player) && player.getInventory().add(create());
	}

	private static boolean carries(ServerPlayer player) {
		for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
			if (Transmission.isItem(player.getInventory().getItem(slot))) {
				return true;
			}
		}
		return false;
	}
}
