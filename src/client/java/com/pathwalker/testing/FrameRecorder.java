package com.pathwalker.testing;

import com.pathwalker.PathWalkerClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

/**
 * Records the camera the game actually rendered, once per drawn frame. Tick-level numbers can't show stepping between ticks;
 * this can, because it reads the final camera state at full frame rate rather than anything the bot computed.
 */
public final class FrameRecorder {
	public record Summary(String label, int frames, double fps, double worstFrameMs, double stepFraction, double maxFrameYaw, double meanYawChangePerFrame, double positionStepJitter) {
		public String toRow() {
			return String.format("%-34s frames %5d fps %5.1f worst %6.1fms held-frames %5.1f%% max-yaw/frame %5.2f mean-yaw-accel %.3f pos-jitter %.4f",
				label, frames, fps, worstFrameMs, stepFraction * 100.0, maxFrameYaw, meanYawChangePerFrame, positionStepJitter);
		}
	}

	private static final double TURNING_DEGREES_PER_SECOND = 20.0;

	private final List<double[]> frames = new ArrayList<>();
	private String label;
	private boolean recording;

	public void start(String label) {
		this.label = label;
		frames.clear();
		recording = true;
	}

	/** Called from the render loop, after the world has been drawn. */
	public void onFrame() {
		if (!recording) {
			return;
		}
		Camera camera = Minecraft.getInstance().gameRenderer.mainCamera();
		Vec3 position = camera.position();
		frames.add(new double[] {System.nanoTime() / 1.0E9, camera.yRot(), camera.xRot(), position.x, position.y, position.z});
	}

	public Summary stop() {
		recording = false;
		if (frames.size() < 3) {
			return new Summary(label, frames.size(), 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
		}
		writeCsv();
		double seconds = frames.get(frames.size() - 1)[0] - frames.get(0)[0];
		double worst = 0.0;
		double maxYaw = 0.0;
		double yawChange = 0.0;
		int turningFrames = 0;
		int heldFrames = 0;
		double stepSum = 0.0;
		double stepDeviation = 0.0;
		double previousYawStep = 0.0;
		double previousMove = 0.0;
		for (int i = 1; i < frames.size(); i++) {
			double[] a = frames.get(i - 1);
			double[] b = frames.get(i);
			double dt = b[0] - a[0];
			worst = Math.max(worst, dt);
			double yawStep = b[1] - a[1];
			maxYaw = Math.max(maxYaw, Math.abs(yawStep));
			yawChange += Math.abs(yawStep - previousYawStep);
			previousYawStep = yawStep;
			double move = Math.sqrt(square(b[3] - a[3]) + square(b[5] - a[5]));
			stepSum += move;
			stepDeviation += Math.abs(move - previousMove);
			previousMove = move;
			// Over a window that spans a tick, is the view turning? If so, a frame with no change means it was held still between ticks.
			double[] earlier = frames.get(Math.max(0, i - 6));
			double[] later = frames.get(Math.min(frames.size() - 1, i + 6));
			double windowRate = Math.abs(later[1] - earlier[1]) / Math.max(1.0E-6, later[0] - earlier[0]);
			if (windowRate > TURNING_DEGREES_PER_SECOND) {
				turningFrames++;
				if (Math.abs(yawStep) < 1.0E-4) {
					heldFrames++;
				}
			}
		}
		int steps = frames.size() - 1;
		return new Summary(label, frames.size(), steps / seconds, worst * 1000.0, turningFrames == 0 ? 0.0 : heldFrames / (double) turningFrames, maxYaw, yawChange / steps,
			stepSum <= 0.0 ? 0.0 : stepDeviation / stepSum);
	}

	private void writeCsv() {
		Path directory = FabricLoader.getInstance().getGameDir().resolve("pathwalker-frames");
		List<String> lines = new ArrayList<>();
		lines.add("seconds,yaw,pitch,x,y,z");
		double start = frames.get(0)[0];
		for (double[] frame : frames) {
			lines.add(String.format("%.5f,%.4f,%.4f,%.4f,%.4f,%.4f", frame[0] - start, frame[1], frame[2], frame[3], frame[4], frame[5]));
		}
		try {
			Files.createDirectories(directory);
			Files.write(directory.resolve(label + ".csv"), lines);
		} catch (IOException e) {
			PathWalkerClient.LOGGER.warn("Could not save frame data", e);
		}
	}

	private static double square(double value) {
		return value * value;
	}
}
