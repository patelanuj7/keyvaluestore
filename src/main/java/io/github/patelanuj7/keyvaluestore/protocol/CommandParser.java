package io.github.patelanuj7.keyvaluestore.protocol;

import io.github.patelanuj7.keyvaluestore.store.KeyValueLimits;
import java.util.Locale;

/**
 * Parses one request line (already stripped of its line terminator) into a {@link Command}.
 *
 * <p>Words are separated by exactly one space. Command names are case-insensitive. For {@code SET},
 * everything after the space that follows the key is the value, spaces included; it may be empty
 * ({@code "SET k "}). Keys are validated with {@link KeyValueLimits#validateKey(String)}. This
 * class never throws anything but {@link ProtocolException}.
 */
public final class CommandParser {

  private CommandParser() {}

  public static Command parse(String line) throws ProtocolException {
    if (line.isEmpty()) {
      throw new ProtocolException("empty command");
    }
    int firstSpace = line.indexOf(' ');
    String name = (firstSpace < 0 ? line : line.substring(0, firstSpace)).toUpperCase(Locale.ROOT);
    String rest = firstSpace < 0 ? null : line.substring(firstSpace + 1);
    return switch (name) {
      case "SET" -> parseSet(rest);
      case "GET" -> new Command.Get(singleKey("GET", rest));
      case "DEL" -> new Command.Del(singleKey("DEL", rest));
      case "PING" -> noArgs(new Command.Ping(), rest);
      case "STATS" -> noArgs(new Command.Stats(), rest);
      case "QUIT" -> noArgs(new Command.Quit(), rest);
      default -> throw new ProtocolException("unknown command '" + printable(name) + "'");
    };
  }

  private static Command parseSet(String rest) throws ProtocolException {
    if (rest == null) {
      throw new ProtocolException("usage: SET <key> <value>");
    }
    int space = rest.indexOf(' ');
    if (space < 0) {
      throw new ProtocolException("usage: SET <key> <value>");
    }
    String key = validKey(rest.substring(0, space));
    String value = rest.substring(space + 1);
    if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
      throw new ProtocolException("value must not contain CR or LF");
    }
    return new Command.Set(key, value);
  }

  private static String singleKey(String command, String rest) throws ProtocolException {
    if (rest == null || rest.indexOf(' ') >= 0) {
      throw new ProtocolException("usage: " + command + " <key>");
    }
    return validKey(rest);
  }

  private static Command noArgs(Command command, String rest) throws ProtocolException {
    if (rest != null) {
      throw new ProtocolException("this command takes no arguments");
    }
    return command;
  }

  private static String validKey(String key) throws ProtocolException {
    try {
      KeyValueLimits.validateKey(key);
      return key;
    } catch (IllegalArgumentException e) {
      throw new ProtocolException("invalid key: " + e.getMessage());
    }
  }

  private static String printable(String s) {
    String cut = s.length() > 32 ? s.substring(0, 32) + "..." : s;
    StringBuilder out = new StringBuilder();
    cut.codePoints()
        .forEach(cp -> out.append(Character.isISOControl(cp) ? '?' : Character.toString(cp)));
    return out.toString();
  }
}
