package com.pathwalker;

/**
 * Development switches with the verified configuration as the default. Every verification run of the final round
 * (docs/quality.md) set PATHWALKER_GUIDANCE=1, PATHWALKER_FIELD=explore-first and PATHWALKER_ADAPT=1; a game started
 * without them (the user's own) ran the old follower instead. Those three now default to what was tested; an
 * environment variable still overrides each (PATHWALKER_GUIDANCE=0 is the old follower).
 */
public final class Switches {
	private Switches() {}

	public static String env(String name) {
		String value = System.getenv(name);
		if (value != null) {
			return value;
		}
		return switch (name) {
			case "PATHWALKER_GUIDANCE", "PATHWALKER_ADAPT" -> "1";
			case "PATHWALKER_FIELD" -> "explore-first";
			default -> null;
		};
	}
}
