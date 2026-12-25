import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/** A magnet link, which has the info hash of a torrent but not its description. */
public record MagnetLink(byte[] infoHash, List<String> trackers) {
  private static final String BASE32 = "abcdefghijklmnopqrstuvwxyz234567";

  public static MagnetLink parse(String link) {
    if (!link.startsWith("magnet:?")) throw new IllegalArgumentException("Not a magnet link: " + link);
    byte[] infoHash = null;
    List<String> trackers = new ArrayList<>();
    for (String parameter : link.substring("magnet:?".length()).split("&")) {
      String[] parts = parameter.split("=", 2);
      if (parts.length < 2) continue;
      String value = URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
      // A number is added to the name if a parameter is repeated, for example "tr.1".
      switch (parts[0].replaceFirst("\\.\\d+$", "")) {
        case "xt" -> {
          if (value.startsWith("urn:btih:")) infoHash = parseHash(value.substring("urn:btih:".length()));
        }
        case "tr" -> trackers.add(value);
        default -> { }
      }
    }
    if (infoHash == null) throw new IllegalArgumentException("The magnet link has no BitTorrent v1 info hash");
    return new MagnetLink(infoHash, trackers);
  }

  /** Reads a hash of 40 hexadecimal digits, or 32 base32 digits as in older links. */
  private static byte[] parseHash(String text) {
    if (text.matches("[0-9a-fA-F]{40}")) return HexFormat.of().parseHex(text);
    if (!text.matches("[a-zA-Z2-7]{32}")) throw new IllegalArgumentException("Invalid info hash: " + text);
    byte[] hash = new byte[20];
    String digits = text.toLowerCase(Locale.ROOT);
    for (int bit = 0; bit < 160; bit++) {
      int digit = BASE32.indexOf(digits.charAt(bit / 5));
      if ((digit >> (4 - bit % 5) & 1) != 0) hash[bit / 8] |= (byte) (0x80 >> bit % 8);
    }
    return hash;
  }
}
