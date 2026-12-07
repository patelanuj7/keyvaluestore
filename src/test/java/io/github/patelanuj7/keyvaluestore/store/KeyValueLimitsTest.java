package io.github.patelanuj7.keyvaluestore.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class KeyValueLimitsTest {

  @Test
  void acceptsOrdinaryKeysAndReturnsUtf8() {
    assertThat(KeyValueLimits.validateKey("user:42"))
        .isEqualTo("user:42".getBytes(StandardCharsets.UTF_8));
    assertThat(KeyValueLimits.validateKey("ключ")).hasSize(8);
  }

  @Test
  void acceptsKeyOfExactlyMaxBytes() {
    assertThat(KeyValueLimits.validateKey("k".repeat(256))).hasSize(256);
    // 128 two-byte characters = 256 bytes
    assertThat(KeyValueLimits.validateKey("é".repeat(128))).hasSize(256);
  }

  @Test
  void rejectsKeyOverMaxBytes() {
    assertThatThrownBy(() -> KeyValueLimits.validateKey("k".repeat(257)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("257 bytes");
    // 129 characters but 258 bytes: the limit is on bytes, not characters
    assertThatThrownBy(() -> KeyValueLimits.validateKey("é".repeat(129)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsEmptyAndNullKeys() {
    assertThatThrownBy(() -> KeyValueLimits.validateKey(""))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> KeyValueLimits.validateKey(null))
        .isInstanceOf(NullPointerException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"a b", "a\tb", "a\nb", "a\rb", "a\u0000b", "a\u007fb", "a b", "a b"})
  void rejectsWhitespaceAndControlCharacters(String key) {
    assertThatThrownBy(() -> KeyValueLimits.validateKey(key))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsUnpairedSurrogate() {
    assertThatThrownBy(() -> KeyValueLimits.validateKey("a\uD800b"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("UTF-8");
  }

  @Test
  void valueLimitIsConfigurableAndInclusive() {
    KeyValueLimits limits = new KeyValueLimits(4);
    limits.validateValue(new byte[0]);
    limits.validateValue(new byte[4]);
    assertThatThrownBy(() -> limits.validateValue(new byte[5]))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("5 bytes");
  }

  @Test
  void defaultValueLimitIs64KiB() {
    KeyValueLimits.DEFAULT.validateValue(new byte[64 * 1024]);
    assertThatThrownBy(() -> KeyValueLimits.DEFAULT.validateValue(new byte[64 * 1024 + 1]))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
