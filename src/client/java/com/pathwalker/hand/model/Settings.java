package com.pathwalker.hand.model;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * How the model's turns are to be played: the person's own choices, kept beside the recordings as settings.json. They
 * are not part of the trained model, so training again leaves them alone.
 *
 * Both are plain multipliers from 0.5 to 2, and both begin at 1.
 */
public final class Settings {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	/** The least and the most of either setting. */
	public static final double LEAST = 0.5;
	public static final double MOST = 2.0;

	/**
	 * How smooth the model's turns are (TurnModel.plan). At 0.5 a turn is as the hand makes it, carrying past and
	 * correcting and all. At 1, where it begins, the turn carries past, bends and corrects half as much: the middle
	 * between the hand and a clean turn, which is what the person asked for. At 2, a quarter as much.
	 */
	public double smoothness = 1.0;

	/**
	 * How many times as fast as the hand the model's turns are (TurnModel.plan): 1 is the hand's own speed, at 2 a turn
	 * sets off and clicks in half the time, at 0.5 in twice the time, along the same path to the same place.
	 */
	public double speed = 1.0;

	/** A setting as it may be kept: within what is offered, and the 1 it begins at where it is no number at all. */
	public static double kept(double value) {
		return value > 0.0 ? Math.clamp(value, LEAST, MOST) : 1.0;
	}

	/** The settings in this file, or the ones everyone starts with when there is no such file or it can't be read. */
	public static Settings read(Path file) {
		if (Files.isRegularFile(file)) {
			try {
				Settings read = GSON.fromJson(Files.readString(file), Settings.class);
				if (read != null) {
					read.smoothness = kept(read.smoothness);
					read.speed = kept(read.speed);
					return read;
				}
			} catch (IOException | JsonParseException e) {
				// Unreadable settings are no reason to stop: the ones everyone starts with.
			}
		}
		return new Settings();
	}

	public void write(Path file) throws IOException {
		Files.createDirectories(file.getParent());
		Files.writeString(file, GSON.toJson(this));
	}
}
