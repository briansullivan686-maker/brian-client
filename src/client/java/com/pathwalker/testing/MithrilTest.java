package com.pathwalker.testing;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.mining.MithrilMiner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * Development only (PATHWALKER_MITHRIL_TEST=seconds, with PATHWALKER_REMOTE=1): the Mithril Miner on the local
 * SkyBlockLab server. Once joined, the player is given a loadout (PATHWALKER_MITHRIL_LOADOUT, mid_game unless set: a
 * mithril drill), moved beside a vein (PATHWALKER_MITHRIL_VEIN, SkyBlockLab's `veins tp`), and the miner is started for
 * that many seconds. Writes benchmark-results/mithril-NAME.csv (a row a tick: view, left click, the block under the
 * crosshair, the block aimed at) and a RESULT line to the log, then quits.
 */
public final class MithrilTest {
	private static final int SECONDS = Integer.parseInt(System.getenv().getOrDefault("PATHWALKER_MITHRIL_TEST", "60"));
	private static final String VEIN = System.getenv().getOrDefault("PATHWALKER_MITHRIL_VEIN", "cliffside_veins-004");
	private static final String LOADOUT = System.getenv().getOrDefault("PATHWALKER_MITHRIL_LOADOUT", "mid_game");
	private static final String NAME = System.getenv().getOrDefault("PATHWALKER_MITHRIL_NAME", "run");
	/** PATHWALKER_MITHRIL_SPEED: the player's Mining Speed held at this (SkyBlockLab "stat set"); empty: the override cleared, the loadout's own. */
	private static final String SPEED = System.getenv().getOrDefault("PATHWALKER_MITHRIL_SPEED", "");
	/** PATHWALKER_MITHRIL_TURN: the miner's turn speed for this run (MiningSettings.turnSpeed); empty: as configured. */
	private static final String TURN = System.getenv().getOrDefault("PATHWALKER_MITHRIL_TURN", "");

	private static int ticks;
	private static int startedAt = -1;
	private static int inReachAtStart;
	private static int wrongClicks;
	private static final List<String> ROWS = new ArrayList<>();
	/** PATHWALKER_MITHRIL_DEMO: nothing is driven. The player mines by hand and every drawn frame of it is written down (mithril-demo-NAME.csv) until the game is closed. */
	private static final boolean DEMO = System.getenv("PATHWALKER_MITHRIL_DEMO") != null;
	private static final List<String> FRAMES = new ArrayList<>();
	private static volatile boolean demoRunning;
	private static long demoStartNanos;
	private static int framesWritten;

	private MithrilTest() {
	}

	public static void install() {
		ClientTickEvents.END_CLIENT_TICK.register(MithrilTest::tick);
		if (DEMO) {
			net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents.END_EXTRACTION.register(context -> frame(Minecraft.getInstance()));
			net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents.CLIENT_STOPPING.register(client -> writeFrames());
		}
	}

	/** One row a drawn frame: ms since the demo began, view, left click, the block under the crosshair. */
	private static void frame(Minecraft minecraft) {
		if (!demoRunning || minecraft.player == null) {
			return;
		}
		HitResult hit = minecraft.hitResult;
		String under = "";
		if (hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK) {
			BlockPos pos = block.getBlockPos();
			under = BuiltInRegistries.BLOCK.getKey(minecraft.level.getBlockState(pos).getBlock()).getPath() + " " + pos.getX() + " " + pos.getY() + " " + pos.getZ();
		}
		FRAMES.add(String.format(Locale.ROOT, "%.1f,%.3f,%.3f,%d,%s", (System.nanoTime() - demoStartNanos) / 1.0e6, minecraft.player.getYRot(), minecraft.player.getXRot(),
			minecraft.options.keyAttack.isDown() ? 1 : 0, under));
		if (FRAMES.size() - framesWritten >= 600) {
			writeFrames();
		}
	}

	private static synchronized void writeFrames() {
		if (FRAMES.isEmpty()) {
			return;
		}
		Path out = Path.of(System.getenv().getOrDefault("PATHWALKER_PROJECT_DIR", "."), "benchmark-results", "mithril-demo-" + NAME + ".csv");
		try {
			Files.createDirectories(out.getParent());
			List<String> all = new ArrayList<>();
			all.add("ms,yaw,pitch,attack,under");
			all.addAll(FRAMES);
			Files.write(out, all);
			framesWritten = FRAMES.size();
		} catch (IOException e) {
			PathWalkerClient.LOGGER.error("[mithril-demo] could not write {}", out, e);
		}
	}

	/**
	 * PATHWALKER_LOCK_CHECK=1: your keys pressed through the game's own keyboard handler while the miner runs (W, then the
	 * hotbar key 5, then let go), and whether they got through (movement/InputLock).
	 */
	private static void lockCheck(Minecraft minecraft, int t) {
		if (!"1".equals(System.getenv("PATHWALKER_LOCK_CHECK"))) {
			return;
		}
		if (t == 60) {
			press(minecraft, "while mining");
		} else if (t == 100) {
			// As if the game window had gone behind another one: the game no longer has the mouse.
			minecraft.mouseHandler.releaseMouse();
			PathWalkerClient.LOGGER.info("[lock-check] mouse taken from the game: has it {}, mined so far {}", minecraft.mouseHandler.isMouseGrabbed(), PathWalkerClient.mithrilMiner().mined());
		} else if (t == 102 || t == 300) {
			PathWalkerClient.LOGGER.info("[lock-check] t{}: game has the mouse {}, mined so far {}", t, minecraft.mouseHandler.isMouseGrabbed(), PathWalkerClient.mithrilMiner().mined());
		}
	}

	/** W and the hotbar key 5 as your keyboard gives them to the game, read back at once, then let go. */
	private static void press(Minecraft minecraft, String when) {
		var w = com.mojang.blaze3d.platform.InputConstants.getKey("key.keyboard.w");
		var five = com.mojang.blaze3d.platform.InputConstants.getKey("key.keyboard.5");
		net.minecraft.client.KeyMapping.set(w, true);
		boolean forward = minecraft.options.keyUp.isDown();
		net.minecraft.client.KeyMapping.click(five);
		boolean clicked = minecraft.options.keyHotbarSlots[4].consumeClick();
		net.minecraft.client.KeyMapping.set(w, false);
		PathWalkerClient.LOGGER.info("[lock-check] {}: locked {}, mouse dropped {}; W -> forward key down {}; key 5 -> hotbar 5 clicked {}", when,
			com.pathwalker.movement.InputLock.locked(), com.pathwalker.movement.InputLock.dropMouse(), forward, clicked);
	}

	private static void tick(Minecraft minecraft) {
		if (minecraft.player == null || !RemoteLab.connected(minecraft)) {
			return;
		}
		ticks++;
		if ("1".equals(System.getenv("PATHWALKER_LOCK_CHECK")) && ticks == 125) {
			press(minecraft, "before mining");
		}
		String me = minecraft.player.getName().getString();
		MithrilMiner miner = PathWalkerClient.mithrilMiner();
		if (ticks == 60) {
			RemoteLab.command(minecraft, "sbl loadout " + me + " " + LOADOUT);
		} else if (ticks == 80) {
			RemoteLab.command(minecraft, "sbl veins tp " + me + " " + VEIN);
		} else if (ticks == 100) {
			if (!TURN.isBlank()) {
				PathWalkerClient.navigation().config().mithril.turnSpeed = Double.parseDouble(TURN);
				PathWalkerClient.LOGGER.info("[mithril-test] turn speed {}", TURN);
			}
			RemoteLab.command(minecraft, SPEED.isBlank() ? "sbl stat clear " + me + " mining_speed" : "sbl stat set " + me + " mining_speed " + SPEED);
		} else if (ticks == 120) {
			minecraft.player.getInventory().setSelectedSlot(0);
		} else if (ticks == 140 && DEMO) {
			demoStartNanos = System.nanoTime();
			demoRunning = true;
			PathWalkerClient.LOGGER.info("[mithril-demo] recording from now, at {}", minecraft.player.blockPosition().toShortString());
			minecraft.player.sendSystemMessage(net.minecraft.network.chat.Component.literal("Recording your mining now. Mine as you normally would; close the game when you are done."));
		} else if (ticks == 140) {
			inReachAtStart = miner.inReach();
			PathWalkerClient.LOGGER.info("[mithril-test] at {} holding {}: {} blocks to mine in reach", minecraft.player.blockPosition().toShortString(),
				minecraft.player.getMainHandItem().getHoverName().getString(), inReachAtStart);
			ROWS.add("tick,yaw,pitch,attack,under,target,status");
			miner.start();
			startedAt = ticks;
		} else if (startedAt >= 0 && ticks > startedAt) {
			lockCheck(minecraft, ticks - startedAt);
			HitResult hit = minecraft.hitResult;
			String under = "";
			if (hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK) {
				under = BuiltInRegistries.BLOCK.getKey(minecraft.level.getBlockState(block.getBlockPos()).getBlock()).getPath();
			}
			boolean attack = minecraft.options.keyAttack.isDown();
			if (attack && !(under.contains("wool") || under.contains("prismarine") || under.equals("cyan_terracotta") || under.equals("polished_diorite"))) {
				wrongClicks++;
			}
			BlockPos target = miner.target();
			ROWS.add(String.format(Locale.ROOT, "%d,%.2f,%.2f,%d,%s,%s,%s", ticks - startedAt, minecraft.player.getYRot(), minecraft.player.getXRot(), attack ? 1 : 0, under,
				target == null ? "" : target.getX() + " " + target.getY() + " " + target.getZ(), miner.status().replace(',', ';')));
			if (ticks - startedAt == SECONDS * 20 || !miner.isMining()) {
				boolean stoppedItself = !miner.isMining();
				miner.stop("Test over");
				double seconds = (ticks - startedAt) / 20.0;
				PathWalkerClient.LOGGER.info("[mithril-test] RESULT {}: {} s, {} mined ({} a minute), {} in reach at the start, {} ticks clicking off a wanted block{}",
					NAME, String.format(Locale.ROOT, "%.1f", seconds), miner.mined(), Math.round(miner.mined() * 60.0 / seconds), inReachAtStart, wrongClicks,
					stoppedItself ? ", stopped by itself: " + miner.status() : "");
				Path out = Path.of(System.getenv().getOrDefault("PATHWALKER_PROJECT_DIR", "."), "benchmark-results", "mithril-" + NAME + ".csv");
				try {
					Files.createDirectories(out.getParent());
					Files.write(out, ROWS);
				} catch (IOException e) {
					PathWalkerClient.LOGGER.error("[mithril-test] could not write {}", out, e);
				}
				startedAt = -1;
				minecraft.stop();
			}
		}
	}
}
