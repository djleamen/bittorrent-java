/**
 * Java implementation of BitTorrent.
 * From CodeCrafters.io build-your-own-bittorrent (Java).
 *
 * @author DJ Leamen
 * @version 1.0
 * @since 2026-04
 */

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

public class Main {
  private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
  private static final HexFormat HEX = HexFormat.of();
  /** Sent to trackers as the bytes left when only a magnet link is known. */
  private static final long UNKNOWN_LENGTH = 999;

  private static final String USAGE = """
      Usage: your_program.sh <command>

        decode <bencoded value>                       Print a value as JSON
        info <torrent>                                Describe a torrent file
        peers <torrent>                               List peers
        handshake <torrent> <host:port>               Print the ID of a peer
        download_piece -o <output> <torrent> <index>  Download one piece
        download -o <output> <torrent>                Download the file

        magnet_parse <link>                           Describe a magnet link
        magnet_handshake <link>                       Print the IDs of a peer
        magnet_info <link>                            Describe the torrent of a link
        magnet_download_piece -o <output> <link> <index>
        magnet_download -o <output> <link>
      """;

  /** A torrent that was found through a magnet link, and the peer that described it. */
  private record MagnetTorrent(Torrent torrent, List<InetSocketAddress> peers, PeerConnection connection) { }

  public static void main(String[] args) {
    System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8));
    int status = 0;
    try {
      if (!run(args)) {
        System.err.print(USAGE);
        status = 2;
      }
    } catch (IOException | IllegalArgumentException e) {
      System.err.println("Error: " + describe(e));
      status = 1;
    } catch (InterruptedException e) {
      status = 1;
    }
    System.exit(status);
  }

  /** Runs a command. Returns false if the arguments are not valid. */
  private static boolean run(String[] args) throws IOException, InterruptedException {
    String command = args.length == 0 ? "" : args[0];
    int count = switch (command) {
      case "decode", "info", "peers", "magnet_parse", "magnet_handshake", "magnet_info" -> 2;
      case "handshake" -> 3;
      case "download", "magnet_download" -> 4;
      case "download_piece", "magnet_download_piece" -> 5;
      default -> -1;
    };
    if (args.length != count || (count >= 4 && !args[1].equals("-o"))) return false;

    switch (command) {
      case "decode" -> {
        Object value = BencodeDecoder.decode(args[1].getBytes(StandardCharsets.UTF_8));
        System.out.println(GSON.toJson(toText(value)));
      }
      case "info" -> printInfo(Torrent.fromFile(Path.of(args[1])));
      case "peers" -> findPeers(Torrent.fromFile(Path.of(args[1]))).forEach(peer -> System.out.println(format(peer)));
      case "handshake" -> {
        byte[] infoHash = Torrent.fromFile(Path.of(args[1])).infoHash();
        try (PeerConnection peer = new PeerConnection(parseAddress(args[2]), infoHash)) {
          System.out.println("Peer ID: " + HEX.formatHex(peer.peerId()));
        }
      }
      case "download", "download_piece" -> {
        Torrent torrent = Torrent.fromFile(Path.of(args[3]));
        Integer piece = count == 5 ? parsePiece(args[4], torrent) : null;
        download(torrent, torrent.length() == 0 ? List.of() : findPeers(torrent), null, piece, args);
      }
      case "magnet_parse" -> {
        MagnetLink link = MagnetLink.parse(args[1]);
        link.trackers().forEach(tracker -> System.out.println("Tracker URL: " + tracker));
        System.out.println("Info Hash: " + HEX.formatHex(link.infoHash()));
      }
      case "magnet_handshake" -> {
        MagnetLink link = MagnetLink.parse(args[1]);
        List<InetSocketAddress> peers = TrackerClient.findPeers(link.trackers(), link.infoHash(), UNKNOWN_LENGTH);
        List<String> lines = firstResult(peers, link.infoHash(), peer -> {
          String id = "Peer ID: " + HEX.formatHex(peer.peerId());
          return peer.supportsExtensions() ? List.of(id, "Peer Metadata Extension ID: " + peer.metadataId()) : List.of(id);
        });
        lines.forEach(System.out::println);
      }
      case "magnet_info" -> printInfo(resolve(args[1]).torrent());
      case "magnet_download", "magnet_download_piece" -> {
        MagnetTorrent magnet = resolve(args[3]);
        Integer piece = count == 5 ? parsePiece(args[4], magnet.torrent()) : null;
        download(magnet.torrent(), magnet.peers(), magnet.connection(), piece, args);
      }
      default -> throw new IllegalStateException(command);
    }
    return true;
  }

  private static void printInfo(Torrent torrent) {
    torrent.trackers().stream().limit(1).forEach(tracker -> System.out.println("Tracker URL: " + tracker));
    System.out.println("Length: " + torrent.length());
    System.out.println("Info Hash: " + HEX.formatHex(torrent.infoHash()));
    System.out.println("Piece Length: " + torrent.pieceLength());
    System.out.println("Piece Hashes:");
    for (int i = 0; i < torrent.pieceCount(); i++) System.out.println(HEX.formatHex(torrent.pieceHash(i)));
  }

  /** Downloads one piece, or the whole file if {@code piece} is null. */
  private static void download(Torrent torrent, List<InetSocketAddress> peers, PeerConnection open, Integer piece,
      String[] args) throws IOException, InterruptedException {
    Path output = Path.of(args[2]).toAbsolutePath();
    if (Files.isDirectory(output)) throw new IOException(output + " is a directory");
    // Until the download is complete, keep the data apart from a file that may exist already.
    Path temporary = Files.createFile(output.resolveSibling(
        "." + output.getFileName() + "." + ProcessHandle.current().pid() + ".part"));
    try {
      try (FileChannel file = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
        List<Integer> pieces = piece != null ? List.of(piece) : IntStream.range(0, torrent.pieceCount()).boxed().toList();
        long start = (long) pieces.stream().findFirst().orElse(0) * torrent.pieceLength();
        Downloader.download(torrent, pieces, peers, open, (index, data) -> {
          ByteBuffer buffer = ByteBuffer.wrap(data);
          long position = (long) index * torrent.pieceLength() - start;
          while (buffer.hasRemaining()) position += file.write(buffer, position);
        });
      }
      Files.move(temporary, output, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temporary);
    }
    System.out.println(piece != null
        ? "Piece " + piece + " downloaded to " + args[2] + "."
        : "Downloaded " + args[3] + " to " + args[2] + ".");
  }

  private static MagnetTorrent resolve(String text) throws IOException, InterruptedException {
    MagnetLink link = MagnetLink.parse(text);
    List<InetSocketAddress> peers = TrackerClient.findPeers(link.trackers(), link.infoHash(), UNKNOWN_LENGTH);
    return firstResult(peers, link.infoHash(),
        peer -> new MagnetTorrent(Torrent.fromInfo(peer.fetchMetadata(), link.trackers()), peers, peer));
  }

  private interface PeerTask<T> {
    T run(PeerConnection peer) throws IOException;
  }

  /** Asks all peers at once and returns the first answer. The connection it came from stays open. */
  private static <T> T firstResult(List<InetSocketAddress> peers, byte[] infoHash, PeerTask<T> task)
      throws IOException, InterruptedException {
    ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    try {
      return executor.invokeAny(peers.stream().map(address -> (Callable<T>) () -> {
        PeerConnection peer = new PeerConnection(address, infoHash);
        try {
          return task.run(peer);
        } catch (IOException | RuntimeException e) {
          peer.close();
          throw new IOException(format(address) + ": " + describe(e), e);
        }
      }).toList());
    } catch (ExecutionException e) {
      throw new IOException("No peer answered: " + describe(e.getCause()), e);
    } finally {
      executor.shutdownNow();
    }
  }

  private static List<InetSocketAddress> findPeers(Torrent torrent) throws IOException, InterruptedException {
    return TrackerClient.findPeers(torrent.trackers(), torrent.infoHash(), torrent.length());
  }

  private static int parsePiece(String text, Torrent torrent) {
    int piece = Integer.parseInt(text);
    if (piece < 0 || piece >= torrent.pieceCount()) {
      throw new IllegalArgumentException("The torrent has " + torrent.pieceCount() + " pieces, numbered from 0");
    }
    return piece;
  }

  private static InetSocketAddress parseAddress(String text) {
    int colon = text.lastIndexOf(':');
    if (colon < 0) throw new IllegalArgumentException("Expected <host>:<port> instead of " + text);
    return new InetSocketAddress(text.substring(0, colon), Integer.parseInt(text.substring(colon + 1)));
  }

  /** Formats an address without looking up a name for it. */
  static String format(InetSocketAddress address) {
    String host = address.getAddress() == null ? address.getHostString() : address.getAddress().getHostAddress();
    return (host.contains(":") ? "[" + host + "]" : host) + ":" + address.getPort();
  }

  static String describe(Throwable e) {
    if (e instanceof NoSuchFileException) return "File not found: " + e.getMessage();
    return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
  }

  /** Converts byte strings to text, for output as JSON. */
  private static Object toText(Object value) {
    return switch (value) {
      case byte[] bytes -> new String(bytes, StandardCharsets.UTF_8);
      case List<?> list -> list.stream().map(Main::toText).toList();
      case Map<?, ?> map -> {
        Map<Object, Object> converted = new LinkedHashMap<>();
        map.forEach((key, item) -> converted.put(key, toText(item)));
        yield converted;
      }
      default -> value;
    };
  }
}
