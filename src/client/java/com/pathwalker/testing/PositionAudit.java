package com.pathwalker.testing;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/**
 * Checks the simulator against the integrated server's own record of the player. The server keeps that position itself and
 * validates each move, so this doesn't rely on anything the bot's code reported. Client and server don't tick in exact step,
 * so each server sample is compared with the nearest point on the predicted track rather than the same tick number.
 */
public final class PositionAudit {
	public record Summary(int samples, double mean, double p99, double max) {
		public String toRow() {
			return String.format("server-vs-prediction samples %d mean %.5f p99 %.5f max %.5f", samples, mean, p99, max);
		}
	}

	private static final int SEARCH_WINDOW = 40;

	private final ConcurrentLinkedQueue<Vec3> serverPositions = new ConcurrentLinkedQueue<>();
	private final List<Vec3> predictions = new ArrayList<>();
	private volatile UUID player;

	public void start(UUID player, Vec3 startPosition) {
		serverPositions.clear();
		predictions.clear();
		// The track has to begin where the player does, or samples before the first move look like errors.
		predictions.add(startPosition);
		this.player = player;
	}

	public void stop() {
		player = null;
	}

	/** Runs on the server thread at the end of every server tick. */
	public void onServerTick(MinecraftServer server) {
		UUID id = player;
		if (id == null) {
			return;
		}
		ServerPlayer serverPlayer = server.getPlayerList().getPlayer(id);
		if (serverPlayer != null) {
			serverPositions.add(serverPlayer.position());
		}
	}

	/** Runs on the client thread with each tick's prediction, made before the tick happens. */
	public void addPrediction(double x, double y, double z) {
		if (player != null) {
			predictions.add(new Vec3(x, y, z));
		}
	}

	public Summary summarize() {
		List<Vec3> server = new ArrayList<>(serverPositions);
		List<Double> errors = new ArrayList<>();
		if (predictions.size() < 2) {
			return new Summary(0, 0.0, 0.0, 0.0);
		}
		// Advance through the predicted track in order, so that a route crossing itself can't match the wrong pass.
		int cursor = 0;
		for (Vec3 position : server) {
			double best = Double.POSITIVE_INFINITY;
			int bestIndex = cursor;
			int last = Math.min(predictions.size() - 1, cursor + SEARCH_WINDOW);
			for (int i = Math.max(0, cursor - SEARCH_WINDOW); i < last; i++) {
				double distance = distanceToSegment(position, predictions.get(i), predictions.get(i + 1));
				if (distance < best) {
					best = distance;
					bestIndex = i;
				}
			}
			cursor = bestIndex;
			if (best != Double.POSITIVE_INFINITY) {
				errors.add(best);
			}
		}
		if (errors.isEmpty()) {
			return new Summary(0, 0.0, 0.0, 0.0);
		}
		List<Double> sorted = new ArrayList<>(errors);
		sorted.sort(null);
		double sum = 0.0;
		for (double error : sorted) {
			sum += error;
		}
		return new Summary(sorted.size(), sum / sorted.size(), sorted.get((int) Math.min(sorted.size() - 1, Math.floor(sorted.size() * 0.99))), sorted.get(sorted.size() - 1));
	}

	private static double distanceToSegment(Vec3 point, Vec3 a, Vec3 b) {
		Vec3 ab = b.subtract(a);
		double lengthSquared = ab.lengthSqr();
		double t = lengthSquared < 1.0E-12 ? 0.0 : Math.max(0.0, Math.min(1.0, point.subtract(a).dot(ab) / lengthSquared));
		return a.add(ab.scale(t)).distanceTo(point);
	}
}
