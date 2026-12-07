package io.github.patelanuj7.keyvaluestore.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CommandParserTest {

  @Test
  void parsesEveryCommand() throws Exception {
    assertThat(CommandParser.parse("SET k v")).isEqualTo(new Command.Set("k", "v"));
    assertThat(CommandParser.parse("GET k")).isEqualTo(new Command.Get("k"));
    assertThat(CommandParser.parse("DEL k")).isEqualTo(new Command.Del("k"));
    assertThat(CommandParser.parse("PING")).isEqualTo(new Command.Ping());
    assertThat(CommandParser.parse("STATS")).isEqualTo(new Command.Stats());
    assertThat(CommandParser.parse("QUIT")).isEqualTo(new Command.Quit());
  }

  @Test
  void commandNamesAreCaseInsensitive() throws Exception {
    assertThat(CommandParser.parse("set k v")).isEqualTo(new Command.Set("k", "v"));
    assertThat(CommandParser.parse("Ping")).isEqualTo(new Command.Ping());
  }

  @Test
  void valueIsTheRestOfTheLineIncludingSpaces() throws Exception {
    assertThat(CommandParser.parse("SET greeting hello  big world "))
        .isEqualTo(new Command.Set("greeting", "hello  big world "));
  }

  @Test
  void valueMayBeEmptyButTheSeparatorIsRequired() throws Exception {
    assertThat(CommandParser.parse("SET k ")).isEqualTo(new Command.Set("k", ""));
    assertThatThrownBy(() -> CommandParser.parse("SET k"))
        .isInstanceOf(ProtocolException.class)
        .hasMessageContaining("usage");
  }

  @Test
  void keysAreCaseSensitiveAndValidated() throws Exception {
    assertThat(CommandParser.parse("GET Key")).isEqualTo(new Command.Get("Key"));
    assertThatThrownBy(() -> CommandParser.parse("GET " + "k".repeat(257)))
        .isInstanceOf(ProtocolException.class)
        .hasMessageContaining("invalid key");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "NOPE",
        "GET",
        "GET a b",
        "GET ",
        "DEL",
        "SET",
        "SET  v",
        "PING x",
        "STATS now",
        "QUIT please",
        "SET k a\rb",
        "GET a\u0000"
      })
  void rejectsMalformedRequests(String line) {
    assertThatThrownBy(() -> CommandParser.parse(line)).isInstanceOf(ProtocolException.class);
  }

  @Provide
  Arbitrary<String> junk() {
    Arbitrary<String> words =
        Arbitraries.oneOf(
            Arbitraries.of("SET", "GET", "DEL", "PING", "STATS", "QUIT", "set", " ", "  ", "\r"),
            Arbitraries.strings().ofMaxLength(20),
            Arbitraries.strings().all().ofMaxLength(300));
    return words.list().ofMaxSize(6).map(parts -> String.join(" ", parts));
  }

  @Property(tries = 2_000)
  void neverThrowsAnythingButProtocolException(@ForAll("junk") String line) {
    try {
      Command command = CommandParser.parse(line);
      assertThat(command).isNotNull();
    } catch (ProtocolException expected) {
      assertThat(expected.getMessage()).isNotBlank().doesNotContain("\n");
    }
  }
}
