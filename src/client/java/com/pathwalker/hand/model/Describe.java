package com.pathwalker.hand.model;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Says what a folder of recorded sessions adds up to, without the game: the same lines as /hand stats, and for each turn
 * that can't be used, which one it was. Run it with gw.bat handStats; with no folder named it reads the recordings in
 * PathWalker's dev game folder. It writes nothing.
 */
public final class Describe {
	private Describe() {
	}

	public static void main(String[] args) throws IOException {
		Path folder = Path.of(args.length > 0 ? args[0] : "../run/config/pathwalker-hand/sessions");
		if (!Files.isDirectory(folder)) {
			System.out.println("No recordings in " + folder.toAbsolutePath().normalize());
			return;
		}
		List<Path> files;
		try (Stream<Path> listed = Files.list(folder)) {
			files = listed.filter(file -> file.getFileName().toString().endsWith(".json")).sorted().toList();
		}
		List<Session> sessions = new ArrayList<>();
		for (Path file : files) {
			Session session = Session.read(file);
			sessions.add(session);
			int unusable = 0;
			StringBuilder which = new StringBuilder();
			for (int i = 0; i < session.moves.size(); i++) {
				if (Shape.of(session.moves.get(i)) == null) {
					unusable++;
					which.append(which.length() == 0 ? "" : ", ").append(i + 1);
				}
			}
			System.out.println(file.getFileName() + ": " + session.moves.size() + " turns" + (unusable > 0 ? ", not usable: turn " + which : ""));
		}
		if (sessions.isEmpty()) {
			System.out.println("No recordings in " + folder.toAbsolutePath().normalize());
			return;
		}
		for (String line : HandProfile.build(sessions).describe()) {
			System.out.println("  " + line);
		}
	}
}
