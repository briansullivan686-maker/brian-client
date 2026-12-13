package com.pathwalker.hand.model;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Everything the recordings say about one person's hand, in one file: the figures (how long a turn of a given size takes,
 * how fast it gets, how soon it starts, when the click comes, how often it carries past) and every usable turn itself, to
 * be played back. It is rebuilt from all the session files each time one is added, so it is never edited by hand and a
 * bad session is undone by deleting its file.
 */
public final class HandProfile {
	/** The sizes of turn the figures are broken down by, in degrees. */
	private static final double[] BIN_EDGES = {0.0, 6.0, 15.0, 35.0, 70.0, 120.0, 1.0E9};
	/** A turn's time is fitted against log2(1 + degrees / this), the form the teleport pilot's own hand uses. */
	public static final double FIT_DEGREES = 8.0;
	/** Following: within this many degrees counts as on the target. */
	public static final double FOLLOW_DEGREES = 2.5;

	public static final class Bin {
		public double from;
		public double to;
		public int turns;
		public double typicalMs;
		public double typicalPeak;
		public double carriedPast;
	}

	public int version = 1;
	public String built = "";
	public int sessions;
	public int turns;
	public int reactionTurns;
	public int chainTurns;
	/** Turns that were recorded but can't be used: clicked off the target first, or cut short. */
	public int unusable;
	public double followSeconds;
	/** The settings of the newest session. */
	public double sensitivity;
	public double degreesPerCount;
	public int fov;
	public double fps;
	/** A turn takes turnBaseMs + turnPerDoublingMs x log2(1 + degrees / 8) milliseconds; turnFit is how well that holds, 0 to 1. */
	public double turnBaseMs;
	public double turnPerDoublingMs;
	public double turnFit;
	/** Each of these three is the 10th, 50th and 90th percentile, in milliseconds. */
	public double[] reactionStart = new double[3];
	public double[] chainStart = new double[3];
	public double[] clickDelay = new double[3];
	/** Share of clicks made before the view had come to rest. */
	public double clickedMoving;
	/** Share of turns that carried past the mark, and by what share of the turn they typically did. */
	public double carriedPast;
	public double carriedPastBy;
	/** Degrees a second at the fastest moment of a turn: typical, and the 95th percentile. */
	public double peakSpeed;
	public double peakSpeedHigh;
	/** How far from the middle a click typically lands, in degrees and as a share of the target's radius. */
	public double clickError;
	public double clickErrorOfRadius;
	/** Every usable turn's click error as a share of its radius: playback draws its own errors from these. */
	public double[] errors = new double[0];
	public List<Bin> bins = new ArrayList<>();
	/** Following: how far behind the target the view runs, how far off it is on average, and the share of time on it. */
	public double followLagMs;
	public double followError;
	public double followOnTarget;
	public List<Shape> shapes = new ArrayList<>();

	private static final Gson GSON = new GsonBuilder().serializeSpecialFloatingPointValues().create();

	public static HandProfile build(List<Session> sessions) {
		HandProfile profile = new HandProfile();
		profile.built = Instant.now().toString();
		List<Track> tracks = new ArrayList<>();
		for (Session session : sessions) {
			profile.sessions++;
			profile.sensitivity = session.sensitivity;
			profile.degreesPerCount = session.degreesPerCount;
			profile.fov = session.fov;
			profile.fps = session.fps;
			for (Move move : session.moves) {
				Shape shape = Shape.of(move);
				if (shape == null) {
					profile.unusable++;
				} else {
					profile.shapes.add(shape);
				}
			}
			tracks.addAll(session.tracks);
		}
		profile.measureTurns();
		profile.measureFollowing(tracks);
		return profile;
	}

	private void measureTurns() {
		turns = shapes.size();
		List<Double> reaction = new ArrayList<>();
		List<Double> chain = new ArrayList<>();
		List<Double> delays = new ArrayList<>();
		List<Double> peaks = new ArrayList<>();
		List<Double> pastBy = new ArrayList<>();
		List<Double> off = new ArrayList<>();
		List<Double> offOfRadius = new ArrayList<>();
		int moving = 0;
		for (Shape shape : shapes) {
			if ("chain".equals(shape.kind)) {
				chainTurns++;
				chain.add(shape.latencyMs);
			} else {
				reactionTurns++;
				reaction.add(shape.latencyMs);
			}
			delays.add(shape.clickDelayMs);
			if (shape.clickDelayMs < 1.0) {
				moving++;
			}
			peaks.add(shape.peakSpeed);
			if (carried(shape)) {
				pastBy.add(shape.overshoot / shape.amplitude);
			}
			off.add(shape.clickError);
			if (shape.radius > 0.0) {
				offOfRadius.add(shape.clickError / shape.radius);
			}
		}
		reactionStart = spread(reaction);
		chainStart = spread(chain);
		clickDelay = spread(delays);
		clickedMoving = turns == 0 ? 0.0 : moving / (double) turns;
		carriedPast = turns == 0 ? 0.0 : pastBy.size() / (double) turns;
		carriedPastBy = percentile(pastBy, 0.5);
		peakSpeed = percentile(peaks, 0.5);
		peakSpeedHigh = percentile(peaks, 0.95);
		clickError = percentile(off, 0.5);
		clickErrorOfRadius = percentile(offOfRadius, 0.5);
		errors = new double[offOfRadius.size()];
		for (int i = 0; i < errors.length; i++) {
			errors[i] = Math.round(offOfRadius.get(i) * 1000.0) / 1000.0;
		}
		fitTurnTime();
		bins.clear();
		for (int b = 0; b + 1 < BIN_EDGES.length; b++) {
			Bin bin = new Bin();
			bin.from = BIN_EDGES[b];
			bin.to = Math.min(180.0, BIN_EDGES[b + 1]);
			List<Double> times = new ArrayList<>();
			List<Double> binPeaks = new ArrayList<>();
			int past = 0;
			for (Shape shape : shapes) {
				if (shape.amplitude >= BIN_EDGES[b] && shape.amplitude < BIN_EDGES[b + 1]) {
					times.add(shape.moveMs);
					binPeaks.add(shape.peakSpeed);
					if (carried(shape)) {
						past++;
					}
				}
			}
			bin.turns = times.size();
			bin.typicalMs = percentile(times, 0.5);
			bin.typicalPeak = percentile(binPeaks, 0.5);
			bin.carriedPast = times.isEmpty() ? 0.0 : past / (double) times.size();
			bins.add(bin);
		}
	}

	/** Past the mark by more than half a degree and more than 3% of the turn: less than that is the hand settling. */
	private static boolean carried(Shape shape) {
		return shape.overshoot > Math.max(0.5, 0.03 * shape.amplitude);
	}

	/** Least squares of the time moving against log2(1 + degrees / 8). */
	private void fitTurnTime() {
		int n = shapes.size();
		turnBaseMs = 0.0;
		turnPerDoublingMs = 0.0;
		turnFit = 0.0;
		if (n < 8) {
			return;
		}
		double sumX = 0.0;
		double sumY = 0.0;
		for (Shape shape : shapes) {
			sumX += doublings(shape.amplitude);
			sumY += shape.moveMs;
		}
		double meanX = sumX / n;
		double meanY = sumY / n;
		double sxx = 0.0;
		double sxy = 0.0;
		double syy = 0.0;
		for (Shape shape : shapes) {
			double dx = doublings(shape.amplitude) - meanX;
			double dy = shape.moveMs - meanY;
			sxx += dx * dx;
			sxy += dx * dy;
			syy += dy * dy;
		}
		if (sxx < 1.0E-9) {
			return;
		}
		turnPerDoublingMs = sxy / sxx;
		turnBaseMs = meanY - turnPerDoublingMs * meanX;
		turnFit = syy < 1.0E-9 ? 1.0 : Math.clamp(sxy * sxy / (sxx * syy), 0.0, 1.0);
	}

	private static double doublings(double degrees) {
		return Math.log(1.0 + degrees / FIT_DEGREES) / Math.log(2.0);
	}

	/** Whether there are enough turns for the fitted turn time to mean anything. */
	public boolean hasTurnTime() {
		return turns >= 20 && turnPerDoublingMs > 0.0;
	}

	/** How long a turn of this many degrees takes this hand, from the fit. */
	public double turnMs(double degrees) {
		return Math.max(20.0, turnBaseMs + turnPerDoublingMs * doublings(degrees));
	}

	private void measureFollowing(List<Track> tracks) {
		double seconds = 0.0;
		double lagSum = 0.0;
		double errorSum = 0.0;
		double onTarget = 0.0;
		double weight = 0.0;
		for (Track track : tracks) {
			int n = track.t.length;
			if (n < 50) {
				continue;
			}
			double length = track.t[n - 1] - track.t[0];
			seconds += length / 1000.0;
			// The lag is how far back in time the target has to be read for the view to match it best.
			double bestLag = 0.0;
			double bestError = Double.MAX_VALUE;
			for (double lag = 0.0; lag <= 600.0; lag += 10.0) {
				double sum = 0.0;
				int count = 0;
				for (double at = track.t[0] + 700.0; at <= track.t[n - 1]; at += 10.0) {
					double dy = Shape.read(track.t, track.yaw, at) - Shape.read(track.t, track.targetYaw, at - lag);
					double dp = Shape.read(track.t, track.pitch, at) - Shape.read(track.t, track.targetPitch, at - lag);
					sum += dy * dy + dp * dp;
					count++;
				}
				if (count > 0 && sum / count < bestError) {
					bestError = sum / count;
					bestLag = lag;
				}
			}
			double off = 0.0;
			int on = 0;
			for (int i = 0; i < n; i++) {
				double distance = Math.hypot(track.yaw[i] - track.targetYaw[i], track.pitch[i] - track.targetPitch[i]);
				off += distance;
				if (distance <= FOLLOW_DEGREES) {
					on++;
				}
			}
			lagSum += bestLag * length;
			errorSum += off / n * length;
			onTarget += on / (double) n * length;
			weight += length;
		}
		followSeconds = seconds;
		followLagMs = weight == 0.0 ? 0.0 : lagSum / weight;
		followError = weight == 0.0 ? 0.0 : errorSum / weight;
		followOnTarget = weight == 0.0 ? 0.0 : onTarget / weight;
	}

	/** The profile in plain words, a line a fact, for chat and the log. */
	public List<String> describe() {
		List<String> lines = new ArrayList<>();
		if (turns == 0 && followSeconds == 0.0) {
			lines.add("Nothing recorded yet.");
			return lines;
		}
		lines.add(String.format(Locale.ROOT, "%d turns from %d session%s (%d to targets that appeared, %d along a chain)%s%s", turns, sessions, sessions == 1 ? "" : "s",
			reactionTurns, chainTurns, unusable > 0 ? String.format(Locale.ROOT, ", %d more not usable", unusable) : "",
			followSeconds > 0.0 ? String.format(Locale.ROOT, ", %.0f s of following", followSeconds) : ""));
		if (turns >= 8) {
			lines.add(String.format(Locale.ROOT, "A turn takes %.0f ms + %.0f ms for each doubling: 10 degrees %.0f ms, 45 degrees %.0f ms, 120 degrees %.0f ms (fit %.2f)",
				turnBaseMs, turnPerDoublingMs, turnMs(10.0), turnMs(45.0), turnMs(120.0), turnFit));
			lines.add(String.format(Locale.ROOT, "Fastest moment of a turn: typically %.0f degrees a second, up to %.0f", peakSpeed, peakSpeedHigh));
		}
		if (reactionTurns > 0) {
			lines.add(String.format(Locale.ROOT, "Starts moving %.0f ms after a target appears (%.0f to %.0f)", reactionStart[1], reactionStart[0], reactionStart[2]));
		}
		if (chainTurns > 0) {
			lines.add(String.format(Locale.ROOT, "Along a chain, starts for the next %.0f ms after the click (%.0f to %.0f)", chainStart[1], chainStart[0], chainStart[2]));
		}
		if (turns > 0) {
			lines.add(String.format(Locale.ROOT, "Clicks %.0f ms after the view stops (%.0f to %.0f); %.0f%% of clicks while still moving", clickDelay[1], clickDelay[0], clickDelay[2],
				clickedMoving * 100.0));
			lines.add(String.format(Locale.ROOT, "Carries past the mark on %.0f%% of turns, by %.0f%% of the turn; lands %.1f degrees from the middle", carriedPast * 100.0,
				carriedPastBy * 100.0, clickError));
		}
		if (followSeconds > 0.0) {
			lines.add(String.format(Locale.ROOT, "Following: %.0f ms behind the target, %.1f degrees off on average, on it %.0f%% of the time", followLagMs, followError, followOnTarget * 100.0));
		}
		return lines;
	}

	public void write(Path file) throws IOException {
		Files.createDirectories(file.getParent());
		try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
			GSON.toJson(this, writer);
		}
	}

	public static HandProfile read(Path file) throws IOException {
		try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
			HandProfile profile = GSON.fromJson(reader, HandProfile.class);
			if (profile == null) {
				throw new IOException(file.getFileName() + " is empty");
			}
			if (profile.shapes == null) {
				profile.shapes = new ArrayList<>();
			}
			return profile;
		} catch (JsonParseException e) {
			throw new IOException(file.getFileName() + " is not a profile: " + e.getMessage(), e);
		}
	}

	private static double[] spread(List<Double> values) {
		return new double[] {percentile(values, 0.1), percentile(values, 0.5), percentile(values, 0.9)};
	}

	static double percentile(List<Double> values, double share) {
		if (values.isEmpty()) {
			return 0.0;
		}
		List<Double> sorted = new ArrayList<>(values);
		Collections.sort(sorted);
		double at = share * (sorted.size() - 1);
		int lo = (int) Math.floor(at);
		int hi = Math.min(sorted.size() - 1, lo + 1);
		return sorted.get(lo) + (sorted.get(hi) - sorted.get(lo)) * (at - lo);
	}
}
