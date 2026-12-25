import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Asks HTTP trackers for the addresses of peers. */
public class TrackerClient {
  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  /**
   * Returns the peers of the first tracker that knows any.
   *
   * @param left the number of bytes still to download
   */
  public static List<InetSocketAddress> findPeers(List<String> trackers, byte[] infoHash, long left)
      throws IOException, InterruptedException {
    if (trackers.isEmpty()) throw new IOException("The torrent has no tracker");
    List<String> problems = new ArrayList<>();
    try (HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT)
        .followRedirects(HttpClient.Redirect.NORMAL).build()) {
      for (String tracker : trackers) {
        try {
          List<InetSocketAddress> peers = query(client, tracker, infoHash, left);
          if (!peers.isEmpty()) return peers;
          problems.add(tracker + ": no peers");
        } catch (IOException | IllegalArgumentException e) {
          problems.add(tracker + ": " + (e.getMessage() == null ? "cannot connect" : e.getMessage()));
        }
      }
    }
    throw new IOException("No peers found (" + String.join("; ", problems) + ")");
  }

  private static List<InetSocketAddress> query(HttpClient client, String tracker, byte[] infoHash, long left)
      throws IOException, InterruptedException {
    if (!tracker.startsWith("http://") && !tracker.startsWith("https://")) {
      throw new IOException("only HTTP trackers are supported");
    }
    // Every byte may be percent-encoded, so there is no need to tell them apart.
    String hash = HexFormat.of().withPrefix("%").formatHex(infoHash);
    URI uri = URI.create(tracker + (tracker.contains("?") ? "&" : "?") + "info_hash=" + hash
        + "&peer_id=" + new String(PeerConnection.PEER_ID, StandardCharsets.US_ASCII)
        + "&port=6881&uploaded=0&downloaded=0&left=" + left + "&compact=1&event=started");
    HttpResponse<byte[]> response = client.send(HttpRequest.newBuilder(uri).timeout(TIMEOUT).build(),
        HttpResponse.BodyHandlers.ofByteArray());
    if (response.statusCode() != 200) throw new IOException("HTTP status " + response.statusCode());
    if (!(BencodeDecoder.decode(response.body()) instanceof Map<?, ?> reply)) throw new IOException("invalid response");
    if (reply.get("failure reason") instanceof byte[] reason) {
      throw new IOException(new String(reason, StandardCharsets.UTF_8));
    }

    var peers = new LinkedHashSet<InetSocketAddress>();
    if (reply.get("peers") instanceof byte[] compact) addCompact(peers, compact, 4);
    if (reply.get("peers6") instanceof byte[] compact) addCompact(peers, compact, 16);
    if (reply.get("peers") instanceof List<?> list) {
      for (Object item : list) {
        if (item instanceof Map<?, ?> peer && peer.get("ip") instanceof byte[] host
            && peer.get("port") instanceof Long port && port > 0 && port < 65536) {
          peers.add(new InetSocketAddress(new String(host, StandardCharsets.US_ASCII), port.intValue()));
        }
      }
    }
    return List.copyOf(peers);
  }

  /** Reads peers that are packed as an address followed by a two-byte port. */
  private static void addCompact(LinkedHashSet<InetSocketAddress> peers, byte[] data, int addressSize)
      throws IOException {
    int size = addressSize + 2;
    for (int i = 0; i + size <= data.length; i += size) {
      int port = ByteBuffer.wrap(data).getShort(i + addressSize) & 0xFFFF;
      if (port == 0) continue;
      peers.add(new InetSocketAddress(InetAddress.getByAddress(Arrays.copyOfRange(data, i, i + addressSize)), port));
    }
  }
}
