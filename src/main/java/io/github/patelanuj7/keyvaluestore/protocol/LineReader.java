package io.github.patelanuj7.keyvaluestore.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Reads {@code \n}- or {@code \r\n}-terminated UTF-8 lines with a hard length limit that is
 * enforced <em>while reading</em>: at most {@code maxLineBytes} bytes of a line are ever buffered,
 * so a client cannot make the server allocate an unbounded line.
 *
 * <p>Not thread-safe; one per connection.
 */
public final class LineReader {

  /** The line exceeded the limit before a terminator was seen. */
  public static final class LineTooLongException extends IOException {
    private static final long serialVersionUID = 1L;

    LineTooLongException(int max) {
      super("line longer than " + max + " bytes");
    }
  }

  /** The line is not valid UTF-8. The reader stays usable; the next line can be read. */
  public static final class MalformedLineException extends IOException {
    private static final long serialVersionUID = 1L;

    MalformedLineException() {
      super("line is not valid UTF-8");
    }
  }

  private final InputStream in;
  private final int maxLineBytes;
  private final byte[] buf = new byte[8192];
  private int pos;
  private int limit;
  private byte[] line = new byte[256];

  public LineReader(InputStream in, int maxLineBytes) {
    this.in = in;
    this.maxLineBytes = maxLineBytes;
  }

  /**
   * Returns the next line without its terminator, or {@code null} at end of stream. A final line
   * without a terminator is discarded: the client disconnected before finishing it, so it is never
   * executed.
   *
   * @throws LineTooLongException if the line (excluding the terminator) exceeds the limit
   * @throws MalformedLineException if the line is not valid UTF-8
   */
  public String readLine() throws IOException {
    int length = 0;
    while (true) {
      if (pos == limit) {
        limit = in.read(buf, 0, buf.length);
        pos = 0;
        if (limit <= 0) {
          limit = 0;
          return null;
        }
      }
      int start = pos;
      int newline = -1;
      for (int i = pos; i < limit; i++) {
        if (buf[i] == '\n') {
          newline = i;
          break;
        }
      }
      int end = newline >= 0 ? newline : limit;
      int chunk = end - start;
      // +1 allows for a '\r' that belongs to the terminator, checked once the line is complete.
      if (length + chunk > maxLineBytes + 1) {
        throw new LineTooLongException(maxLineBytes);
      }
      if (length + chunk > line.length) {
        line =
            Arrays.copyOf(
                line, Math.min(Math.max(line.length * 2, length + chunk), maxLineBytes + 1));
      }
      System.arraycopy(buf, start, line, length, chunk);
      length += chunk;
      if (newline >= 0) {
        pos = newline + 1;
        if (length > 0 && line[length - 1] == '\r') {
          length--;
        }
        if (length > maxLineBytes) {
          throw new LineTooLongException(maxLineBytes);
        }
        return decode(line, length);
      }
      pos = limit;
    }
  }

  private static String decode(byte[] bytes, int length) throws MalformedLineException {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes, 0, length))
          .toString();
    } catch (CharacterCodingException e) {
      throw new MalformedLineException();
    }
  }
}
