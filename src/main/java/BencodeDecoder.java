import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decodes bencoded data. Integers become {@code Long}, strings {@code byte[]} (they can hold
 * any bytes), lists {@code List} and dictionaries {@code Map}.
 */
public class BencodeDecoder {
  private static final int MAX_DEPTH = 100;

  private final byte[] data;
  private int position;
  private int depth;

  public BencodeDecoder(byte[] data, int position) {
    this.data = data;
    this.position = position;
  }

  /** Decodes data that holds exactly one value. */
  public static Object decode(byte[] data) throws IOException {
    BencodeDecoder decoder = new BencodeDecoder(data, 0);
    Object value = decoder.next();
    if (decoder.position != data.length) throw decoder.error("unexpected data after the value");
    return value;
  }

  /** The index of the first byte that has not been decoded. */
  public int position() {
    return position;
  }

  /** Decodes the next value. */
  public Object next() throws IOException {
    byte type = peek();
    if (type >= '0' && type <= '9') return string();
    position++;
    return switch (type) {
      case 'i' -> number('e');
      case 'l' -> {
        enter();
        List<Object> list = new ArrayList<>();
        while (!atEnd()) list.add(next());
        yield list;
      }
      case 'd' -> {
        enter();
        Map<String, Object> map = new LinkedHashMap<>();
        while (!atEnd()) map.put(new String(string(), StandardCharsets.UTF_8), next());
        yield map;
      }
      default -> {
        position--;
        throw error("unexpected byte");
      }
    };
  }

  /** Decodes a dictionary, and returns the encoded bytes of the value of {@code key}. */
  public static byte[] encodedValue(byte[] data, String key) throws IOException {
    BencodeDecoder decoder = new BencodeDecoder(data, 0);
    if (decoder.peek() != 'd') throw decoder.error("expected a dictionary");
    decoder.position++;
    decoder.enter();
    while (!decoder.atEnd()) {
      String name = new String(decoder.string(), StandardCharsets.UTF_8);
      int start = decoder.position;
      decoder.next();
      if (name.equals(key)) return Arrays.copyOfRange(data, start, decoder.position);
    }
    throw new IOException("'" + key + "' is missing");
  }

  private byte[] string() throws IOException {
    if (peek() < '0' || peek() > '9') throw error("expected a string");
    long length = number(':');
    if (length > data.length - position) throw error("the string is longer than the data");
    byte[] value = Arrays.copyOfRange(data, position, position + (int) length);
    position += (int) length;
    return value;
  }

  private long number(char end) throws IOException {
    int start = position;
    while (peek() != end) position++;
    String digits = new String(data, start, position++ - start, StandardCharsets.US_ASCII);
    try {
      return Long.parseLong(digits);
    } catch (NumberFormatException e) {
      position = start;
      throw error("invalid number");
    }
  }

  private void enter() throws IOException {
    if (++depth > MAX_DEPTH) throw error("the data is nested too deeply");
  }

  /** Moves past the end marker of a list or dictionary, if it is next. */
  private boolean atEnd() throws IOException {
    if (peek() != 'e') return false;
    position++;
    depth--;
    return true;
  }

  private byte peek() throws IOException {
    if (position >= data.length) throw error("unexpected end of data");
    return data[position];
  }

  private IOException error(String message) {
    return new IOException("Invalid bencoded data at byte " + position + ": " + message);
  }
}
