import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** Downloads pieces from several peers at once. If a peer fails, others take over its pieces. */
public class Downloader {
  /** Receives each piece once its hash has been checked. Calls do not overlap. */
  public interface PieceWriter {
    void write(int piece, byte[] data) throws IOException;
  }

  private static final int BLOCK_SIZE = 16 * 1024;
  /** The number of requests to keep open, so that the peer always has the next one. */
  private static final int PIPELINE = 10;
  private static final int MAX_PEERS = 30;

  private record Block(int piece, int begin, int length) { }

  /** A piece that is being received from one peer. */
  private static class PartialPiece {
    final byte[] data;
    final BitSet received = new BitSet();

    PartialPiece(int size) {
      data = new byte[size];
    }

    int blockCount() {
      return Math.ceilDiv(data.length, BLOCK_SIZE);
    }
  }

  private final Torrent torrent;
  private final PieceWriter writer;
  private final TreeSet<Integer> waiting;
  private int unfinished;
  private int activePeers;
  private IOException writeError;
  private String lastProblem = "no peer has the missing pieces";

  private Downloader(Torrent torrent, Collection<Integer> pieces, PieceWriter writer) {
    this.torrent = torrent;
    this.writer = writer;
    waiting = new TreeSet<>(pieces);
    unfinished = waiting.size();
  }

  /**
   * Downloads the given pieces.
   *
   * @param open a connection to use first, or null
   */
  public static void download(Torrent torrent, Collection<Integer> pieces, List<InetSocketAddress> peers,
      PeerConnection open, PieceWriter writer) throws IOException, InterruptedException {
    new Downloader(torrent, pieces, writer).run(peers, open);
  }

  private synchronized void run(List<InetSocketAddress> peers, PeerConnection open)
      throws IOException, InterruptedException {
    Deque<InetSocketAddress> addresses = new ArrayDeque<>(peers);
    if (open != null) {
      addresses.remove(open.address());
      start(open, addresses);
    }
    while (activePeers < MAX_PEERS && !addresses.isEmpty()) start(null, addresses);

    while (unfinished > 0 && activePeers > 0 && writeError == null) wait();
    if (writeError != null) throw writeError;
    if (unfinished > 0) throw new IOException("Download failed: " + lastProblem);
  }

  /** Starts a thread that uses one peer after another until nothing is left to do. */
  private void start(PeerConnection open, Deque<InetSocketAddress> addresses) {
    InetSocketAddress first = open == null ? addresses.poll() : open.address();
    activePeers++;
    // Virtual threads do not keep the program running, so slow peers cannot delay its end.
    Thread.startVirtualThread(() -> {
      PeerConnection connection = open;
      try {
        for (InetSocketAddress address = first; address != null; address = nextAddress(addresses)) {
          try (PeerConnection peer = connection != null ? connection : new PeerConnection(address, torrent.infoHash())) {
            downloadFrom(peer);
          } catch (IOException e) {
            report(address, e);
          }
          connection = null;
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        finishPeer();
      }
    });
  }

  private void downloadFrom(PeerConnection peer) throws IOException, InterruptedException {
    Map<Integer, PartialPiece> partial = new HashMap<>();
    Deque<Block> blocks = new ArrayDeque<>();
    Deque<Block> requested = new ArrayDeque<>();
    try {
      peer.send(PeerConnection.INTERESTED, new byte[0]);
      while (peer.isChoked()) peer.read();

      while (true) {
        while (!peer.isChoked() && requested.size() < PIPELINE) {
          if (blocks.isEmpty()) {
            Integer piece = takePiece(peer, partial.isEmpty());
            if (piece == null) break;
            int size = torrent.pieceSize(piece);
            partial.put(piece, new PartialPiece(size));
            for (int begin = 0; begin < size; begin += BLOCK_SIZE) {
              blocks.add(new Block(piece, begin, Math.min(BLOCK_SIZE, size - begin)));
            }
          }
          Block block = blocks.remove();
          peer.send(PeerConnection.REQUEST,
              ByteBuffer.allocate(12).putInt(block.piece()).putInt(block.begin()).putInt(block.length()).array());
          requested.add(block);
        }
        if (partial.isEmpty()) return;

        PeerConnection.Message message = peer.read();
        if (message.id() == PeerConnection.CHOKE) {
          // The peer drops open requests when it chokes, so ask again later.
          while (!requested.isEmpty()) blocks.addFirst(requested.removeLast());
        } else if (message.id() == PeerConnection.PIECE) {
          receive(message.payload(), partial, blocks, requested);
        }
      }
    } finally {
      putBack(partial.keySet());
    }
  }

  private void receive(byte[] payload, Map<Integer, PartialPiece> partial, Deque<Block> blocks, Deque<Block> requested)
      throws IOException {
    if (payload.length < 8) throw new IOException("the peer sent an invalid block");
    ByteBuffer buffer = ByteBuffer.wrap(payload);
    Block block = new Block(buffer.getInt(), buffer.getInt(), buffer.remaining());
    // A block can still arrive after a choke, when it is no longer in the list of open requests.
    if (!requested.remove(block) && !blocks.remove(block)) return;

    PartialPiece piece = partial.get(block.piece());
    buffer.get(piece.data, block.begin(), block.length());
    piece.received.set(block.begin() / BLOCK_SIZE);
    if (piece.received.cardinality() < piece.blockCount()) return;

    if (!Arrays.equals(Hashes.sha1(piece.data), torrent.pieceHash(block.piece()))) {
      throw new IOException("the peer sent wrong data for piece " + block.piece());
    }
    partial.remove(block.piece());
    finishPiece(block.piece(), piece.data);
  }

  // ── State shared by all peers ────────────────────────────────────────────

  /**
   * Reserves a piece that the peer has. If there is none, either returns null or waits, because
   * another peer can fail and give its pieces back.
   */
  private synchronized Integer takePiece(PeerConnection peer, boolean wait) throws InterruptedException {
    while (true) {
      for (Integer piece : waiting) {
        if (peer.hasPiece(piece)) {
          waiting.remove(piece);
          return piece;
        }
      }
      boolean othersAreBusy = unfinished > waiting.size();
      if (!wait || !othersAreBusy || writeError != null) return null;
      wait();
    }
  }

  private synchronized void putBack(Collection<Integer> pieces) {
    waiting.addAll(pieces);
    notifyAll();
  }

  private synchronized void finishPiece(int piece, byte[] data) {
    if (writeError != null) return;
    try {
      writer.write(piece, data);
      unfinished--;
    } catch (IOException e) {
      writeError = e;
    }
    notifyAll();
  }

  private synchronized InetSocketAddress nextAddress(Deque<InetSocketAddress> addresses) {
    return unfinished == 0 || writeError != null ? null : addresses.poll();
  }

  private synchronized void report(InetSocketAddress address, IOException e) {
    lastProblem = Main.format(address) + ": " + Main.describe(e);
  }

  private synchronized void finishPeer() {
    activePeers--;
    notifyAll();
  }
}
