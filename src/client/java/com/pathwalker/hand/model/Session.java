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
import java.util.ArrayList;
import java.util.List;

/**
 * One sitting with the trainer, as a file: every turn and every stretch of following, with the settings they were made
 * under. The mouse settings matter: the same hand moves differently at a different sensitivity, so a profile is only
 * true for the settings it was recorded at.
 */
public final class Session {
	public int version = 1;
	/** When it was recorded, as an ISO time. */
	public String recorded = "";
	/** Made by the self-test's pretend hand, not a person. These are kept in a folder of their own. */
	public boolean synthetic;
	/** The game's mouse sensitivity, 0 to 1 (the options screen shows it doubled, as a percentage). */
	public double sensitivity;
	/** What one count of the mouse turns the view at that sensitivity, in degrees. */
	public double degreesPerCount;
	public int fov;
	public int windowWidth;
	public int windowHeight;
	/** Frames a second while recording: the view is read once a frame, so this is how finely a turn was seen. */
	public double fps;
	public List<Move> moves = new ArrayList<>();
	public List<Track> tracks = new ArrayList<>();

	private static final Gson GSON = new GsonBuilder().serializeSpecialFloatingPointValues().create();

	public void write(Path file) throws IOException {
		Files.createDirectories(file.getParent());
		try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
			GSON.toJson(this, writer);
		}
	}

	public static Session read(Path file) throws IOException {
		try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
			Session session = GSON.fromJson(reader, Session.class);
			if (session == null) {
				throw new IOException(file.getFileName() + " is empty");
			}
			if (session.moves == null) {
				session.moves = new ArrayList<>();
			}
			if (session.tracks == null) {
				session.tracks = new ArrayList<>();
			}
			return session;
		} catch (JsonParseException e) {
			throw new IOException(file.getFileName() + " is not a session file: " + e.getMessage(), e);
		}
	}

	/** Degrees are kept to a thousandth and times to a hundredth of a millisecond: finer than a mouse or a frame is. */
	public static double[] rounded(double[] values, double unit) {
		double[] out = new double[values.length];
		for (int i = 0; i < values.length; i++) {
			out[i] = Math.round(values[i] / unit) * unit;
			// So 12.346 is written as 12.346 and not 12.346000000000002.
			out[i] = Math.round(out[i] * 1.0E6) / 1.0E6;
		}
		return out;
	}
}
