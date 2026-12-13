package com.pathwalker.hand.model;

import java.util.Random;

/**
 * A small neural network, written out in full so the mod needs no library for it: layers of sums, each sum squashed by
 * tanh except in the last layer, whose sums are the answer. It is small on purpose. A few hundred recorded turns are a
 * few tens of thousands of steps, and a network much bigger than this one would learn those steps by heart instead of
 * learning the hand.
 *
 * Running it is a few thousand multiplications. Training it (Train) is the usual way: for a batch of examples, work out
 * how the answer should have differed, pass that back through the layers to get how each weight should change, and
 * move the weights a little (Adam).
 */
public final class Net {
	/** How many values go in, how many are in each hidden layer, how many come out. */
	public int[] sizes = new int[0];
	/** weights[layer][to * (values coming in) + from] */
	public double[][] weights = new double[0][];
	public double[][] biases = new double[0][];

	private transient double[][] meanW;
	private transient double[][] meanB;
	private transient double[][] varW;
	private transient double[][] varB;
	private transient long updates;

	/** For reading from a file. */
	public Net() {
	}

	public Net(int[] sizes, Random random) {
		this.sizes = sizes.clone();
		int layers = sizes.length - 1;
		weights = new double[layers][];
		biases = new double[layers][];
		for (int l = 0; l < layers; l++) {
			int in = sizes[l];
			int out = sizes[l + 1];
			weights[l] = new double[in * out];
			biases[l] = new double[out];
			double spread = Math.sqrt(2.0 / (in + out));
			for (int i = 0; i < weights[l].length; i++) {
				weights[l][i] = random.nextGaussian() * spread;
			}
		}
	}

	public int inputs() {
		return sizes[0];
	}

	public int outputs() {
		return sizes[sizes.length - 1];
	}

	public Net copy() {
		Net net = new Net();
		net.sizes = sizes.clone();
		net.weights = new double[weights.length][];
		net.biases = new double[biases.length][];
		for (int l = 0; l < weights.length; l++) {
			net.weights[l] = weights[l].clone();
			net.biases[l] = biases[l].clone();
		}
		return net;
	}

	/** The answer for one input. */
	public double[] run(double[] input) {
		double[] values = input;
		int layers = weights.length;
		for (int l = 0; l < layers; l++) {
			int in = sizes[l];
			int out = sizes[l + 1];
			double[] next = new double[out];
			double[] w = weights[l];
			double[] b = biases[l];
			for (int o = 0; o < out; o++) {
				double sum = b[o];
				int row = o * in;
				for (int i = 0; i < in; i++) {
					sum += w[row + i] * values[i];
				}
				next[o] = l < layers - 1 ? Math.tanh(sum) : sum;
			}
			values = next;
		}
		return values;
	}

	/** One thread's scratch for training: the values at every layer for the example in hand, and the changes asked for so far. */
	public static final class Work {
		final double[][] values;
		final double[][] blame;
		final double[][] changeW;
		final double[][] changeB;

		Work(Net net) {
			int layers = net.weights.length;
			values = new double[layers + 1][];
			blame = new double[layers][];
			changeW = new double[layers][];
			changeB = new double[layers][];
			for (int l = 0; l < layers; l++) {
				values[l + 1] = new double[net.sizes[l + 1]];
				blame[l] = new double[net.sizes[l + 1]];
				changeW[l] = new double[net.weights[l].length];
				changeB[l] = new double[net.biases[l].length];
			}
		}

		void clear() {
			for (int l = 0; l < changeW.length; l++) {
				java.util.Arrays.fill(changeW[l], 0.0);
				java.util.Arrays.fill(changeB[l], 0.0);
			}
		}

		/** The answer to the example last run. */
		public double[] answer() {
			return values[values.length - 1];
		}
	}

	public Work work() {
		return new Work(this);
	}

	/** Runs one example, keeping every layer's values for the pass back. */
	public double[] run(Work work, double[] input) {
		work.values[0] = input;
		int layers = weights.length;
		for (int l = 0; l < layers; l++) {
			int in = sizes[l];
			int out = sizes[l + 1];
			double[] from = work.values[l];
			double[] to = work.values[l + 1];
			double[] w = weights[l];
			double[] b = biases[l];
			for (int o = 0; o < out; o++) {
				double sum = b[o];
				int row = o * in;
				for (int i = 0; i < in; i++) {
					sum += w[row + i] * from[i];
				}
				to[o] = l < layers - 1 ? Math.tanh(sum) : sum;
			}
		}
		return work.values[layers];
	}

	/**
	 * Given how the loss changes with each value of the answer to the example last run, adds to the work's running
	 * totals how the loss changes with every weight.
	 */
	public void blame(Work work, double[] lossByAnswer) {
		int layers = weights.length;
		System.arraycopy(lossByAnswer, 0, work.blame[layers - 1], 0, lossByAnswer.length);
		for (int l = layers - 1; l >= 0; l--) {
			int in = sizes[l];
			int out = sizes[l + 1];
			double[] from = work.values[l];
			double[] blame = work.blame[l];
			double[] changeW = work.changeW[l];
			double[] changeB = work.changeB[l];
			double[] w = weights[l];
			for (int o = 0; o < out; o++) {
				double d = blame[o];
				if (d == 0.0) {
					continue;
				}
				changeB[o] += d;
				int row = o * in;
				for (int i = 0; i < in; i++) {
					changeW[row + i] += d * from[i];
				}
			}
			if (l > 0) {
				double[] before = work.blame[l - 1];
				for (int i = 0; i < in; i++) {
					double sum = 0.0;
					for (int o = 0; o < out; o++) {
						sum += w[o * in + i] * blame[o];
					}
					// The slope of tanh, from its own value.
					before[i] = sum * (1.0 - from[i] * from[i]);
				}
			}
		}
	}

	/** Moves the weights against the totals gathered over a batch of this many examples, then clears the totals. */
	public void learn(Work[] works, int examples, double rate, double shrink) {
		if (meanW == null) {
			meanW = like(weights);
			varW = like(weights);
			meanB = like(biases);
			varB = like(biases);
		}
		updates++;
		double fixMean = 1.0 - Math.pow(0.9, updates);
		double fixVar = 1.0 - Math.pow(0.999, updates);
		for (int l = 0; l < weights.length; l++) {
			step(weights[l], meanW[l], varW[l], works, l, true, examples, rate, shrink, fixMean, fixVar);
			step(biases[l], meanB[l], varB[l], works, l, false, examples, rate, 0.0, fixMean, fixVar);
		}
		for (Work work : works) {
			work.clear();
		}
	}

	private static void step(double[] values, double[] mean, double[] var, Work[] works, int layer, boolean ofWeights, int examples, double rate, double shrink, double fixMean,
		double fixVar) {
		for (int i = 0; i < values.length; i++) {
			double change = 0.0;
			for (Work work : works) {
				change += ofWeights ? work.changeW[layer][i] : work.changeB[layer][i];
			}
			change = change / examples + shrink * values[i];
			mean[i] = 0.9 * mean[i] + 0.1 * change;
			var[i] = 0.999 * var[i] + 0.001 * change * change;
			values[i] -= rate * (mean[i] / fixMean) / (Math.sqrt(var[i] / fixVar) + 1.0E-8);
		}
	}

	private static double[][] like(double[][] shape) {
		double[][] out = new double[shape.length][];
		for (int l = 0; l < shape.length; l++) {
			out[l] = new double[shape[l].length];
		}
		return out;
	}
}
