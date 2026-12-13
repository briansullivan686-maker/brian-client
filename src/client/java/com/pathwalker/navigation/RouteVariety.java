package com.pathwalker.navigation;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.PathWalkerConfig;
import java.util.concurrent.ThreadLocalRandom;
import net.minecraft.util.Mth;

/**
 * Route variety (PathWalkerConfig.varyRoutes and routeVariety): the same trip isn't walked the same way, to the block, every
 * time, which is what a bot does and a person doesn't. Each walking trip draws a seed of its own, and from it two gentle
 * fields of noise over the ground, a few blocks across:
 * <ul>
 * <li>one prices walking a little cheaper in some places than in others, so of the routes that cost about the same, a
 * different one wins on a different trip. Only walking, and only ever cheaper: a jump, a drop or a swim is priced as it
 * always is, so variety never makes one of those look better than it would without it. Priced both ways, it once made a
 * stretch of walking dearer and a 3-block jump over lava in the Dwarven Mines won instead, a jump the walker then refused
 * as unsafe every time it tried, until it gave up;</li>
 * <li>the other leans the walking line off the exact middle of a passage, to one side or the other, and bends a long
 * straight walk across open ground a little, as nobody walks to a ruler.</li>
 * </ul>
 * None of it gets past the route's own safety checks: the moves are the same ones, only priced differently, and a line moved
 * aside is checked as walkable like any other. The seed lasts the whole trip, so a route planned again part way (after a
 * slip, for the next stretch) keeps to the same choices instead of changing its mind.
 *
 * Tests (PATHWALKER_AUTORUN, and the route-drawing check, PATHWALKER_VISUAL_CHECK) run without it, so a route is the same
 * from one run to the next and results and screenshots compare, unless
 * PATHWALKER_ROUTE_VARIETY gives the amount; PATHWALKER_ROUTE_SEED then fixes the seed too.
 */
public final class RouteVariety {
	/** Blocks between the noise's points: the size of the patches priced up or down, and the length of one lean. */
	private static final double COST_SPACING = 7.0;
	private static final double LEAN_SPACING = 11.0;
	/** At the usual amount, walking is priced up to 12% cheaper. */
	private static final double COST_SPREAD = 0.12;
	/** At the usual amount, the line leans off the middle of a passage by up to this share of the room on that side. */
	private static final double LEAN_SHARE = 0.35;
	private static final double MAX_LEAN_SHARE = 0.7;
	/** At the usual amount, a long straight walk in the open bends aside by up to this many blocks at its middle. */
	private static final double BEND_BLOCKS = 0.8;
	private static final long COST_CHANNEL = 0x51ED2701L;
	private static final long LEAN_CHANNEL = 0x7A3B9C11L;

	private static final boolean TESTING = System.getenv("PATHWALKER_AUTORUN") != null || System.getenv("PATHWALKER_VISUAL_CHECK") != null;
	private static volatile RouteVariety current;

	private final long seed;
	private final double amount;

	private RouteVariety(long seed, double amount) {
		this.seed = seed;
		this.amount = amount;
	}

	/** A new trip, with its own seed: or none, with variety off. The seed goes in the log, so a varied route can be walked again (PATHWALKER_ROUTE_SEED). */
	public static void newTrip(PathWalkerConfig config) {
		current = create(config);
		if (current != null) {
			PathWalkerClient.LOGGER.info("[route variety] seed {} amount {}", current.seed, current.amount);
		}
	}

	/** This trip's variety, or null when routes are not varied. */
	public static RouteVariety current() {
		return current;
	}

	private static RouteVariety create(PathWalkerConfig config) {
		if (config.legacyController || !config.expertMovement) {
			return null;
		}
		double amount;
		long seed = ThreadLocalRandom.current().nextLong();
		if (TESTING) {
			String asked = System.getenv("PATHWALKER_ROUTE_VARIETY");
			if (asked == null || asked.isBlank()) {
				return null;
			}
			amount = Double.parseDouble(asked.trim());
			String fixed = System.getenv("PATHWALKER_ROUTE_SEED");
			if (fixed != null && !fixed.isBlank()) {
				seed = Long.parseLong(fixed.trim());
			}
		} else {
			if (!config.varyRoutes) {
				return null;
			}
			amount = config.routeVariety;
		}
		amount = Mth.clamp(amount, 0.0, 2.0);
		return amount <= 0.0 ? null : new RouteVariety(seed, amount);
	}

	public long seed() {
		return seed;
	}

	public double amount() {
		return amount;
	}

	/** What walking onto this block costs, as a share of its usual cost: 1 in some places, a little less in others. */
	public double walkCostFactor(int x, int z) {
		return 1.0 - COST_SPREAD * amount * (noise(x + 0.5, z + 0.5, COST_SPACING, COST_CHANNEL) + 1.0) / 2.0;
	}

	/** Which way, and how far, the line leans here: -1 (all the way to the right) to 1 (to the left), changing slowly along the ground. */
	public double lean(double x, double z) {
		return noise(x, z, LEAN_SPACING, LEAN_CHANNEL);
	}

	/** The most the line leans off a passage's middle, as a share of the room on that side. */
	public double leanShare() {
		return Math.min(MAX_LEAN_SHARE, LEAN_SHARE * amount);
	}

	/** The most a long straight walk in the open bends aside, in blocks. */
	public double bendBlocks() {
		return BEND_BLOCKS * amount;
	}

	/** Smooth noise from -1 to 1: random values on a grid this many blocks apart, blended smoothly in between. */
	private double noise(double x, double z, double spacing, long channel) {
		double fx = x / spacing;
		double fz = z / spacing;
		int ix = Mth.floor(fx);
		int iz = Mth.floor(fz);
		double tx = smooth(fx - ix);
		double tz = smooth(fz - iz);
		double near = Mth.lerp(tx, at(ix, iz, channel), at(ix + 1, iz, channel));
		double far = Mth.lerp(tx, at(ix, iz + 1, channel), at(ix + 1, iz + 1, channel));
		return Mth.lerp(tz, near, far);
	}

	private static double smooth(double t) {
		return t * t * (3.0 - 2.0 * t);
	}

	private double at(int ix, int iz, long channel) {
		long h = mix(seed ^ channel);
		h = mix(h ^ ix * 0x9E3779B97F4A7C15L);
		h = mix(h ^ iz * 0xC2B2AE3D27D4EB4FL);
		return (h >>> 11) * 0x1.0p-53 * 2.0 - 1.0;
	}

	private static long mix(long z) {
		z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
		z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
		return z ^ (z >>> 31);
	}
}
