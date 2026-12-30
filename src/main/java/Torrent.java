import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** The description of a single-file torrent. */
public record Torrent(List<String> trackers, byte[] infoHash, long length, int pieceLength, byte[] hashes) {

  public static Torrent fromFile(Path path) throws IOException {
    byte[] data = Files.readAllBytes(path);
    if (!(BencodeDecoder.decode(data) instanceof Map<?, ?> file)) {
      throw new IOException(path + " is not a torrent file");
    }
    List<String> trackers = new ArrayList<>();
    if (file.get("announce") instanceof byte[] url) trackers.add(text(url));
    if (file.get("announce-list") instanceof List<?> tiers) {
      for (Object tier : tiers) {
        if (!(tier instanceof List<?> urls)) continue;
        for (Object url : urls) {
          if (url instanceof byte[] bytes && !trackers.contains(text(bytes))) trackers.add(text(bytes));
        }
      }
    }
    return fromInfo(BencodeDecoder.encodedValue(data, "info"), trackers);
  }

  /** Reads an encoded info dictionary, whose hash identifies the torrent. */
  public static Torrent fromInfo(byte[] encoded, List<String> trackers) throws IOException {
    if (!(BencodeDecoder.decode(encoded) instanceof Map<?, ?> info)) throw new IOException("Invalid info dictionary");
    if (info.containsKey("files")) throw new IOException("Torrents with several files are not supported");
    if (!(info.get("length") instanceof Long length) || length < 0
        || !(info.get("piece length") instanceof Long pieceLength) || pieceLength <= 0 || pieceLength > Integer.MAX_VALUE
        || !(info.get("pieces") instanceof byte[] hashes)
        || hashes.length % 20 != 0 || hashes.length / 20 != Math.ceilDiv(length, pieceLength)) {
      throw new IOException("Invalid info dictionary");
    }
    return new Torrent(trackers, Hashes.sha1(encoded), length, pieceLength.intValue(), hashes);
  }

  public int pieceCount() {
    return hashes.length / 20;
  }

  /** The size of a piece. The last one can be shorter than the others. */
  public int pieceSize(int piece) {
    return (int) Math.min(pieceLength, length - (long) piece * pieceLength);
  }

  public byte[] pieceHash(int piece) {
    return Arrays.copyOfRange(hashes, piece * 20, piece * 20 + 20);
  }

  private static String text(byte[] bytes) {
    return new String(bytes, StandardCharsets.UTF_8);
  }
}
