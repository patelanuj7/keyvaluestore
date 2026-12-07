package io.github.patelanuj7.keyvaluestore.bench;

import java.util.SplittableRandom;

/**
 * Draws integers in {@code [0, n)} with a Zipfian distribution: item {@code i} has probability
 * proportional to {@code 1 / (i + 1)^theta}. With the default {@code theta = 0.99} (as in YCSB), a
 * small set of hot keys receives most of the traffic.
 *
 * <p>Uses the rejection-free method from Gray et al., "Quickly Generating Billion-Record Synthetic
 * Databases" (SIGMOD 1994), which costs O(n) once to compute {@code zeta(n)} and O(1) per draw.
 */
final class ZipfianGenerator {

  static final double DEFAULT_THETA = 0.99;

  private final long n;
  private final double theta;
  private final double alpha;
  private final double zetaN;
  private final double eta;
  private final double half;

  ZipfianGenerator(long n, double theta) {
    if (n < 1) {
      throw new IllegalArgumentException("n must be >= 1");
    }
    this.n = n;
    this.theta = theta;
    this.alpha = 1.0 / (1.0 - theta);
    this.zetaN = zeta(n, theta);
    double zeta2 = zeta(2, theta);
    this.eta = (1 - Math.pow(2.0 / n, 1 - theta)) / (1 - zeta2 / zetaN);
    this.half = 1 + Math.pow(0.5, theta);
  }

  long next(SplittableRandom random) {
    double u = random.nextDouble();
    double uz = u * zetaN;
    if (uz < 1.0) {
      return 0;
    }
    if (uz < half) {
      return Math.min(1, n - 1);
    }
    long value = (long) (n * Math.pow(eta * u - eta + 1, alpha));
    return Math.min(value, n - 1);
  }

  private static double zeta(long n, double theta) {
    double sum = 0;
    for (long i = 1; i <= n; i++) {
      sum += 1 / Math.pow(i, theta);
    }
    return sum;
  }
}
