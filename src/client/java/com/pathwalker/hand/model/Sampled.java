package com.pathwalker.hand.model;

/** A motion kept as points a fixed time apart, read off by going straight from each point to the next. */
final class Sampled implements Motion {
	private final double startMs;
	private final double stepMs;
	private final double[] yaw;
	private final double[] pitch;
	private final double clickMs;

	Sampled(double startMs, double stepMs, double[] yaw, double[] pitch, double clickMs) {
		this.startMs = startMs;
		this.stepMs = stepMs;
		this.yaw = yaw;
		this.pitch = pitch;
		this.clickMs = clickMs;
	}

	@Override
	public double yawAt(double ms) {
		return read(yaw, ms);
	}

	@Override
	public double pitchAt(double ms) {
		return read(pitch, ms);
	}

	private double read(double[] values, double ms) {
		double at = (ms - startMs) / stepMs;
		if (at <= 0.0) {
			return values[0];
		}
		if (at >= values.length - 1) {
			return values[values.length - 1];
		}
		int index = (int) at;
		return values[index] + (values[index + 1] - values[index]) * (at - index);
	}

	@Override
	public double startMs() {
		return startMs;
	}

	@Override
	public double clickMs() {
		return clickMs;
	}

	@Override
	public double endMs() {
		return startMs + (yaw.length - 1) * stepMs;
	}
}
