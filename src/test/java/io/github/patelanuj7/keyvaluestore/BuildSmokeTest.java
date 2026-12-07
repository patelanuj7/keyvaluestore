package io.github.patelanuj7.keyvaluestore;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class BuildSmokeTest {
  @Test
  void toolchainIsJava21OrNewer() {
    assertThat(Runtime.version().feature()).isGreaterThanOrEqualTo(21);
  }
}
