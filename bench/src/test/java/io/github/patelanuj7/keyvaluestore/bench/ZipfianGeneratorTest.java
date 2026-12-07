package io.github.patelanuj7.keyvaluestore.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class ZipfianGeneratorTest {

  @Test
  void matchesTheTheoreticalFrequenciesOfTheHottestItems() {
    int n = 1_000;
    double theta = ZipfianGenerator.DEFAULT_THETA;
    ZipfianGenerator zipf = new ZipfianGenerator(n, theta);
    SplittableRandom random = new SplittableRandom(42);
    int draws = 500_000;
    long[] counts = new long[n];
    for (int i = 0; i < draws; i++) {
      long v = zipf.next(random);
      assertThat(v).isBetween(0L, (long) n - 1);
      counts[(int) v]++;
    }
    double zeta = 0;
    for (int i = 1; i <= n; i++) {
      zeta += 1 / Math.pow(i, theta);
    }
    for (int rank = 0; rank < 2; rank++) {
      double expected = 1 / Math.pow(rank + 1, theta) / zeta;
      assertThat((double) counts[rank] / draws)
          .as("rank %d", rank)
          .isCloseTo(expected, within(0.005));
    }
    // The distribution is heavily skewed: the top 1% of keys get far more than 1% of draws.
    long top = 0;
    for (int i = 0; i < n / 100; i++) {
      top += counts[i];
    }
    assertThat((double) top / draws).isGreaterThan(0.3);
  }

  @Test
  void singleItemAlwaysReturnsZero() {
    ZipfianGenerator zipf = new ZipfianGenerator(1, ZipfianGenerator.DEFAULT_THETA);
    SplittableRandom random = new SplittableRandom(1);
    for (int i = 0; i < 100; i++) {
      assertThat(zipf.next(random)).isZero();
    }
  }
}
