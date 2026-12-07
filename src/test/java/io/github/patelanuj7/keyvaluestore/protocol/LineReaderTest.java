package io.github.patelanuj7.keyvaluestore.protocol;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import org.junit.jupiter.api.Test;

class LineReaderTest {

  private static LineReader reader(String text, int max) {
    return new LineReader(new ByteArrayInputStream(text.getBytes(UTF_8)), max);
  }

  @Test
  void readsLfAndCrlfTerminatedLines() throws Exception {
    LineReader r = reader("one\ntwo\r\n\r\nthree\n", 100);
    assertThat(r.readLine()).isEqualTo("one");
    assertThat(r.readLine()).isEqualTo("two");
    assertThat(r.readLine()).isEqualTo("");
    assertThat(r.readLine()).isEqualTo("three");
    assertThat(r.readLine()).isNull();
  }

  @Test
  void discardsAnUnterminatedFinalLine() throws Exception {
    LineReader r = reader("SET a 1\nSET b 2", 100);
    assertThat(r.readLine()).isEqualTo("SET a 1");
    assertThat(r.readLine()).isNull();
  }

  @Test
  void acceptsALineOfExactlyTheLimitWithEitherTerminator() throws Exception {
    String max = "x".repeat(20_000);
    assertThat(reader(max + "\n", 20_000).readLine()).isEqualTo(max);
    assertThat(reader(max + "\r\n", 20_000).readLine()).isEqualTo(max);
  }

  @Test
  void rejectsALineOverTheLimit() {
    assertThatThrownBy(() -> reader("x".repeat(20_001) + "\n", 20_000).readLine())
        .isInstanceOf(LineReader.LineTooLongException.class);
  }

  @Test
  void stopsReadingAnEndlessLineAtTheLimit() {
    // An infinite stream of 'x' without a newline: the reader must give up, not buffer forever.
    InputStream endless =
        new InputStream() {
          long served;

          @Override
          public int read() {
            served++;
            return 'x';
          }

          @Override
          public int read(byte[] b, int off, int len) {
            java.util.Arrays.fill(b, off, off + len, (byte) 'x');
            served += len;
            return len;
          }
        };
    assertThatThrownBy(() -> new LineReader(endless, 70 * 1024).readLine())
        .isInstanceOf(LineReader.LineTooLongException.class);
  }

  @Test
  void handlesInputArrivingOneByteAtATime() throws Exception {
    byte[] data = "GET a\r\nPING\n".getBytes(UTF_8);
    InputStream drip =
        new InputStream() {
          int i;

          @Override
          public int read() {
            return i < data.length ? data[i++] : -1;
          }

          @Override
          public int read(byte[] b, int off, int len) {
            if (i >= data.length) {
              return -1;
            }
            b[off] = data[i++];
            return 1;
          }
        };
    LineReader r = new LineReader(drip, 100);
    assertThat(r.readLine()).isEqualTo("GET a");
    assertThat(r.readLine()).isEqualTo("PING");
    assertThat(r.readLine()).isNull();
  }

  @Test
  void malformedUtf8IsReportedAndTheNextLineIsStillReadable() throws Exception {
    byte[] data = {'a', (byte) 0xC3, '\n', 'o', 'k', '\n'};
    LineReader r = new LineReader(new ByteArrayInputStream(data), 100);
    assertThatThrownBy(r::readLine).isInstanceOf(LineReader.MalformedLineException.class);
    assertThat(r.readLine()).isEqualTo("ok");
  }

  @Property(tries = 1_000)
  void randomBytesNeverCauseAnythingButIoExceptions(@ForAll byte[] bytes) {
    LineReader r = new LineReader(new ByteArrayInputStream(bytes), 64);
    try {
      String line;
      while ((line = r.readLine()) != null) {
        try {
          CommandParser.parse(line);
        } catch (ProtocolException expected) {
          // fine
        }
      }
    } catch (LineReader.LineTooLongException | LineReader.MalformedLineException expected) {
      // fine
    } catch (IOException e) {
      throw new AssertionError("unexpected I/O exception", e);
    }
  }
}
