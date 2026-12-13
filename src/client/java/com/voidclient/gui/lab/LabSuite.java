package com.voidclient.gui.lab;

import com.voidclient.gui.engine.GuiEngine;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * Runs lab tests one after another, each on fresh, randomized menus: prepares the server side, waits for the screen,
 * hands the engine its actions, then judges the engine's report against what the server really holds.
 */
public final class LabSuite {
	public enum Phase { IDLE, PREPARE, READY_WAIT, RUNNING, JUDGE_WAIT, CLEANUP, FINISHED }

	/** One test's result. */
	public record Result(long seed, String test, boolean pass, String expected, String actual, double ms, int actions, int clicks, String engineState) {
	}

	/** What a test gets: the game, the server, the engine, and its own seeded random. */
	public static final class Lab {
		public final Minecraft mc;
		public final IntegratedServer server;
		public final GuiEngine engine;
		public final Random rng;
		public final long seed;
		public int ticks;

		Lab(Minecraft mc, IntegratedServer server, GuiEngine engine, long seed) {
			this.mc = mc;
			this.server = server;
			this.engine = engine;
			this.seed = seed;
			this.rng = new Random(seed);
		}

		public ServerPlayer serverPlayer() {
			return server.getPlayerList().getPlayer(mc.player.getUUID());
		}
	}

	private static final int TEST_TIMEOUT_TICKS = 20 * 60;
	private static final int READY_TIMEOUT_TICKS = 100;

	private final GuiEngine engine;
	private final List<long[]> queue = new ArrayList<>();
	private final List<Result> results = new ArrayList<>();
	private final List<Result> lastRun = new ArrayList<>();
	private Phase phase = Phase.IDLE;
	private LabTests.Test test;
	private LabTests.Run run;
	private Lab lab;
	private int wait;
	private int phaseTicks;
	private String label = "";
	private Consumer<List<Result>> onFinish;
	private boolean stopRequested;

	public LabSuite(GuiEngine engine) {
		this.engine = engine;
	}

	/** Queues tests (index into {@link LabTests#ALL}) with seeds. Returns null when started, or why not. */
	public String start(String label, List<Integer> tests, List<Long> seeds, Consumer<List<Result>> onFinish) {
		Minecraft mc = Minecraft.getInstance();
		if (phase != Phase.IDLE && phase != Phase.FINISHED) {
			return "the lab is already running";
		}
		if (mc.getSingleplayerServer() == null || mc.player == null) {
			return "the GUI Lab builds its menus on the game's own server: open a single-player world";
		}
		queue.clear();
		lastRun.clear();
		for (long seed : seeds) {
			for (int t : tests) {
				queue.add(new long[] {t, seed});
			}
		}
		this.label = label;
		this.onFinish = onFinish;
		stopRequested = false;
		phase = Phase.PREPARE;
		wait = 0;
		return null;
	}

	/** Stops after the engine's emergency stop: no more tests. */
	public void stopAll() {
		stopRequested = true;
		queue.clear();
	}

	public void tick(Minecraft mc) {
		if (phase == Phase.IDLE || phase == Phase.FINISHED) {
			return;
		}
		phaseTicks++;
		if (wait > 0) {
			wait--;
			return;
		}
		IntegratedServer server = mc.getSingleplayerServer();
		if (server == null || mc.player == null) {
			finish();
			return;
		}
		switch (phase) {
			case PREPARE -> {
				if (queue.isEmpty() || stopRequested) {
					finish();
					return;
				}
				long[] next = queue.remove(0);
				test = LabTests.ALL.get((int) next[0]);
				lab = new Lab(mc, server, engine, next[1] * 7919L + next[0] * 104729L);
				lab.ticks = 0;
				LabWorld.clearLater();
				LabWorld.run(server, () -> {
					ServerPlayer p = lab.serverPlayer();
					LabWorld.clearFloor(p.level());
					LabWorld.prepare(p);
				});
				try {
					run = test.start(lab);
				} catch (RuntimeException e) {
					record(new Result(next[1], test.id(), false, "test set up", "set-up failed: " + e, 0, 0, 0, "-"));
					GuiLabClient.LOG.error("[guilab] set-up failed for " + test.id(), e);
					phase = Phase.CLEANUP;
					return;
				}
				currentSeed = next[1];
				phase = Phase.READY_WAIT;
				phaseTicks = 0;
				wait = 5;
			}
			case READY_WAIT -> {
				lab.ticks++;
				if (run.ready(lab)) {
					String problem = run.begin(lab);
					if (problem != null && !run.expectsRefusal()) {
						record(new Result(currentSeed, test.id(), false, "engine starts", problem, 0, 0, 0, engine.state().name()));
						phase = Phase.CLEANUP;
						return;
					}
					phase = Phase.RUNNING;
					phaseTicks = 0;
				} else if (phaseTicks > READY_TIMEOUT_TICKS) {
					record(new Result(currentSeed, test.id(), false, "lab screen ready", "never ready: " + engine.lastSnapshot().describe(), 0, 0, 0, "-"));
					phase = Phase.CLEANUP;
				}
			}
			case RUNNING -> {
				lab.ticks++;
				if (engine.state().busy()) {
					run.whileRunning(lab);
					if (phaseTicks > TEST_TIMEOUT_TICKS) {
						engine.emergencyStop("test took over a minute");
					}
					return;
				}
				phase = Phase.JUDGE_WAIT;
				phaseTicks = 0;
				wait = run.judgeAfterTicks();
			}
			case JUDGE_WAIT -> {
				LabTests.Verdict v;
				try {
					v = run.judge(lab);
				} catch (RuntimeException e) {
					v = new LabTests.Verdict(false, "a verdict", "judge failed: " + e);
				}
				record(new Result(currentSeed, test.id(), v.pass(), v.expected(), v.actual(), engine.planMs(), engine.records().size(), engine.clicks(),
					engine.state().name()));
				phase = Phase.CLEANUP;
			}
			case CLEANUP -> {
				LabWorld.clearLater();
				LabWorld.run(server, () -> {
					ServerPlayer p = lab == null ? null : lab.serverPlayer();
					if (p != null) {
						p.closeContainer();
					}
				});
				if (mc.gui.screen() != null && !(mc.gui.screen() instanceof GuiLabScreen)) {
					mc.gui.setScreen(null);
				}
				phase = Phase.PREPARE;
				wait = 10;
			}
			default -> {
			}
		}
	}

	private long currentSeed;

	private void record(Result r) {
		results.add(r);
		lastRun.add(r);
		GuiLabClient.LOG.info(String.format(Locale.ROOT, "[guilab] %s seed=%d %s %.0f ms, %d actions, %d clicks, engine %s | expected: %s | actual: %s",
			r.pass() ? "PASS" : "FAIL", r.seed(), r.test(), r.ms(), r.actions(), r.clicks(), r.engineState(), r.expected(), r.actual()));
	}

	private void finish() {
		phase = Phase.FINISHED;
		test = null;
		run = null;
		LabWorld.clearLater();
		Consumer<List<Result>> f = onFinish;
		onFinish = null;
		if (f != null) {
			f.accept(List.copyOf(lastRun));
		}
	}

	public boolean running() {
		return phase != Phase.IDLE && phase != Phase.FINISHED;
	}

	public Phase phase() {
		return phase;
	}

	public String currentTest() {
		return test == null ? "-" : test.id();
	}

	public String currentTitle() {
		return test == null ? "" : test.title();
	}

	public long currentSeed() {
		return currentSeed;
	}

	public int left() {
		return queue.size();
	}

	public String label() {
		return label;
	}

	public List<Result> lastRun() {
		return List.copyOf(lastRun);
	}

	public List<Result> all() {
		return List.copyOf(results);
	}

	/** Writes results to a CSV (seed,test,result,ms,actions,clicks,engine,expected,actual). */
	public static void writeCsv(Path file, List<Result> results) throws IOException {
		StringBuilder b = new StringBuilder("seed,test,result,ms,actions,clicks,engine,expected,actual\n");
		for (Result r : results) {
			b.append(r.seed()).append(',').append(r.test()).append(',').append(r.pass() ? "PASS" : "FAIL").append(',')
				.append(String.format(Locale.ROOT, "%.1f", r.ms())).append(',').append(r.actions()).append(',').append(r.clicks()).append(',')
				.append(r.engineState()).append(',').append(csv(r.expected())).append(',').append(csv(r.actual())).append('\n');
		}
		Files.createDirectories(file.getParent());
		Files.writeString(file, b.toString(), StandardCharsets.UTF_8);
	}

	private static String csv(String s) {
		return '"' + s.replace("\"", "\"\"").replace('\n', ' ') + '"';
	}
}
