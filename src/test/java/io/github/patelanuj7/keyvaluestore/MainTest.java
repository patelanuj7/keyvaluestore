package io.github.patelanuj7.keyvaluestore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class MainTest {

  @Test
  void parsesKnownFlags() {
    assertThat(Main.parseFlags(new String[] {"--port=0", "--fsync=never", "--help"}))
        .containsEntry("port", "0")
        .containsEntry("fsync", "never")
        .containsEntry("help", "");
  }

  @Test
  void rejectsUnknownFlagsAndBareArguments() {
    assertThatThrownBy(() -> Main.parseFlags(new String[] {"--prot=1"}))
        .hasMessageContaining("unknown option --prot");
    assertThatThrownBy(() -> Main.parseFlags(new String[] {"7379"}))
        .hasMessageContaining("unexpected argument");
  }
}
