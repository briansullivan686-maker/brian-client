package com.voidclient.gui.lab;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

/**
 * The lab's side of the integrated server: a small floor high in the air, chests on it, the player's inventory, and the
 * lab's own menus. Everything here runs on the server thread ({@link #call}); the engine itself only ever sees the
 * client's screens.
 */
public final class LabWorld {
	public static final BlockPos CENTER = new BlockPos(0, 220, 0);
	private static final List<int[]> DELAYED = new ArrayList<>();
	private static final List<Runnable> DELAYED_RUN = new ArrayList<>();

	private LabWorld() {
	}

	/** Runs on the server thread and waits for it. */
	public static <T> T call(MinecraftServer server, Supplier<T> what) {
		return server.submit(what).join();
	}

	public static void run(MinecraftServer server, Runnable what) {
		server.submit(what).join();
	}

	/** Runs at the end of this server tick (after the click being handled is finished), or {@code ticks} later. */
	public static void later(int ticks, Runnable what) {
		synchronized (DELAYED) {
			DELAYED.add(new int[] {Math.max(0, ticks)});
			DELAYED_RUN.add(what);
		}
	}

	/** Server tick: runs what was put off, and ticks the lab menu that is open. */
	public static void serverTick(MinecraftServer server) {
		List<Runnable> due = new ArrayList<>();
		synchronized (DELAYED) {
			for (int i = DELAYED.size() - 1; i >= 0; i--) {
				if (DELAYED.get(i)[0]-- <= 0) {
					due.add(0, DELAYED_RUN.remove(i));
					DELAYED.remove(i);
				}
			}
		}
		due.forEach(Runnable::run);
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (player.containerMenu instanceof LabMenu menu) {
				menu.serverTick(player);
			}
		}
	}

	public static void clearLater() {
		synchronized (DELAYED) {
			DELAYED.clear();
			DELAYED_RUN.clear();
		}
	}

	/** The floor, the player on it in survival, its inventory empty, no menu open. */
	public static void prepare(ServerPlayer player) {
		ServerLevel level = player.level();
		for (int dx = -5; dx <= 5; dx++) {
			for (int dz = -5; dz <= 5; dz++) {
				level.setBlockAndUpdate(CENTER.offset(dx, -1, dz), Math.abs(dx) == 5 || Math.abs(dz) == 5 ? Blocks.SEA_LANTERN.defaultBlockState() : Blocks.POLISHED_ANDESITE.defaultBlockState());
				for (int dy = 0; dy < 5; dy++) {
					level.setBlockAndUpdate(CENTER.offset(dx, dy, dz), Blocks.AIR.defaultBlockState());
				}
			}
		}
		player.closeContainer();
		player.setGameMode(GameType.SURVIVAL);
		player.getAbilities().invulnerable = true;
		player.getAbilities().mayfly = true;
		player.getAbilities().flying = false;
		player.onUpdateAbilities();
		player.teleportTo(level, CENTER.getX() + 0.5, CENTER.getY(), CENTER.getZ() + 0.5, Set.<Relative>of(), 180f, 30f, true);
		player.getInventory().clearContent();
		player.inventoryMenu.broadcastChanges();
	}

	/** Takes away the chests the last test left. */
	public static void clearFloor(ServerLevel level) {
		for (int dx = -4; dx <= 4; dx++) {
			for (int dz = -4; dz <= 4; dz++) {
				for (int dy = 0; dy < 3; dy++) {
					BlockPos p = CENTER.offset(dx, dy, dz);
					BlockEntity be = level.getBlockEntity(p);
					if (be instanceof Container c) {
						c.clearContent();
					}
					if (!level.getBlockState(p).isAir()) {
						level.setBlockAndUpdate(p, Blocks.AIR.defaultBlockState());
					}
				}
			}
		}
	}

	public static ChestBlockEntity placeChest(ServerLevel level, BlockPos pos, Direction facing, ChestType type) {
		BlockState state = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, facing).setValue(ChestBlock.TYPE, type);
		level.setBlock(pos, state, 3);
		return (ChestBlockEntity) level.getBlockEntity(pos);
	}

	/** A large chest: two halves side by side, {@code pos} and the block to its east, facing north (toward the player at the centre's south... any way). */
	public static ChestBlockEntity[] placeLargeChest(ServerLevel level, BlockPos west, Direction facing) {
		// For a chest facing north the left half (seen from the front) joins the block clockwise of it: east.
		BlockPos other = west.relative(facing.getClockWise());
		ChestBlockEntity a = placeChest(level, west, facing, ChestType.LEFT);
		ChestBlockEntity b = placeChest(level, other, facing, ChestType.RIGHT);
		return new ChestBlockEntity[] {a, b};
	}

	/** Opens one of the lab's menus for the player, as a server opens its item menus. */
	public static LabMenu open(ServerPlayer player, String title, int rows, String kind, LabMenu.Behaviour behaviour, Consumer<LabMenu> fill) {
		LabMenu[] made = new LabMenu[1];
		player.openMenu(new SimpleMenuProvider((id, inventory, p) -> {
			LabMenu menu = LabMenu.create(id, inventory, rows, kind, behaviour);
			fill.accept(menu);
			made[0] = menu;
			return menu;
		}, Component.literal(title)));
		return made[0];
	}

	/** "Name xN" for each non-empty slot, keyed by slot: what the server holds. */
	public static List<String> describe(Container container) {
		List<String> out = new ArrayList<>();
		for (int i = 0; i < container.getContainerSize(); i++) {
			ItemStack s = container.getItem(i);
			if (!s.isEmpty()) {
				out.add(i + ":" + s.getHoverName().getString() + " x" + s.getCount());
			}
		}
		return out;
	}

	/** The player's main inventory and hotbar (0-35) as the server has it. */
	public static List<String> describeInventory(Inventory inventory) {
		List<String> out = new ArrayList<>();
		for (int i = 0; i < 36; i++) {
			ItemStack s = inventory.getItem(i);
			if (!s.isEmpty()) {
				out.add(i + ":" + s.getHoverName().getString() + " x" + s.getCount());
			}
		}
		return out;
	}

	public static int count(Container container, String name) {
		int n = 0;
		for (int i = 0; i < container.getContainerSize(); i++) {
			ItemStack s = container.getItem(i);
			if (!s.isEmpty() && s.getHoverName().getString().equals(name)) {
				n += s.getCount();
			}
		}
		return n;
	}

	public static int countInventory(Inventory inventory, String name) {
		int n = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack s = inventory.getItem(i);
			if (!s.isEmpty() && s.getHoverName().getString().equals(name)) {
				n += s.getCount();
			}
		}
		return n;
	}

	public static void say(ServerPlayer player, String text) {
		player.sendSystemMessage(Component.literal(text));
	}
}
