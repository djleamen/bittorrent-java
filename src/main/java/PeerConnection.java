import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Map;

/**
 * A connection to one peer. Peers send messages in any order, so {@link #read} records what each
 * one says about the peer, whatever the caller is waiting for.
 */
public class PeerConnection implements AutoCloseable {
  /** A message. The payload does not include the ID. */
  public record Message(int id, byte[] payload) { }

  public static final int CHOKE = 0;
  public static final int UNCHOKE = 1;
  public static final int INTERESTED = 2;
  public static final int HAVE = 4;
  public static final int BITFIELD = 5;
  public static final int REQUEST = 6;
  public static final int PIECE = 7;
  public static final int EXTENDED = 20;

  /** Identifies this client. One ID is used for the tracker and all peers. */
  public static final byte[] PEER_ID = createPeerId();

  private static final byte[] PROTOCOL = "\u0013BitTorrent protocol".getBytes(StandardCharsets.US_ASCII);
  private static final int CONNECT_TIMEOUT_MS = 5_000;
  private static final int READ_TIMEOUT_MS = 30_000;
  private static final int MAX_MESSAGE_SIZE = 4 * 1024 * 1024;
  private static final int METADATA_BLOCK = 16 * 1024;
  private static final int MAX_METADATA_SIZE = 32 * 1024 * 1024;
  /** The ID that peers must use when they send metadata to this client. */
  private static final int OUR_METADATA_ID = 1;

  private final InetSocketAddress address;
  private final byte[] infoHash;
  private final Socket socket = new Socket();
  private final DataInputStream in;
  private final OutputStream out;
  private final byte[] peerId;
  private final boolean supportsExtensions;

  private byte[] bitfield = new byte[0];
  private boolean choked = true;
  private Map<?, ?> extensions;

  /** Connects and exchanges handshakes. */
  public PeerConnection(InetSocketAddress address, byte[] infoHash) throws IOException {
    this.address = address;
    this.infoHash = infoHash;
    try {
      socket.setTcpNoDelay(true);
      socket.setSoTimeout(READ_TIMEOUT_MS);
      socket.connect(address, CONNECT_TIMEOUT_MS);
      in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 64 * 1024));
      out = socket.getOutputStream();

      byte[] reserved = new byte[8];
      reserved[5] = 0x10; // Supports the extension protocol (BEP 10).
      out.write(ByteBuffer.allocate(68).put(PROTOCOL).put(reserved).put(infoHash).put(PEER_ID).array());

      byte[] reply = in.readNBytes(68);
      if (reply.length < 68) throw new EOFException("the peer closed the connection during the handshake");
      if (!Arrays.equals(reply, 0, 20, PROTOCOL, 0, 20)) throw new IOException("the peer does not speak BitTorrent");
      if (!Arrays.equals(reply, 28, 48, infoHash, 0, 20)) throw new IOException("the peer has a different torrent");
      supportsExtensions = (reply[25] & 0x10) != 0;
      peerId = Arrays.copyOfRange(reply, 48, 68);

      if (supportsExtensions) sendExtended(0, "d1:md11:ut_metadatai" + OUR_METADATA_ID + "eee");
    } catch (IOException | RuntimeException e) {
      close();
      throw e;
    }
  }

  private static byte[] createPeerId() {
    byte[] id = "-JB0100-000000000000".getBytes(StandardCharsets.US_ASCII);
    SecureRandom random = new SecureRandom();
    for (int i = 8; i < id.length; i++) id[i] = (byte) ('0' + random.nextInt(10));
    return id;
  }

  public InetSocketAddress address() {
    return address;
  }

  public byte[] peerId() {
    return peerId;
  }

  public boolean supportsExtensions() {
    return supportsExtensions;
  }

  public boolean isChoked() {
    return choked;
  }

  public boolean hasPiece(int piece) {
    return piece / 8 < bitfield.length && (bitfield[piece / 8] >> (7 - piece % 8) & 1) != 0;
  }

  /** Waits for the next message, skipping keep-alives. */
  public Message read() throws IOException {
    int length;
    do {
      length = in.readInt();
    } while (length == 0);
    if (length < 0 || length > MAX_MESSAGE_SIZE) throw new IOException("the peer sent an invalid message");

    int id = in.readUnsignedByte();
    byte[] payload = in.readNBytes(length - 1);
    if (payload.length < length - 1) throw new EOFException("the peer closed the connection");
    switch (id) {
      case CHOKE -> choked = true;
      case UNCHOKE -> choked = false;
      case HAVE -> {
        if (payload.length != 4) throw new IOException("the peer sent an invalid message");
        addPiece(ByteBuffer.wrap(payload).getInt());
      }
      case BITFIELD -> bitfield = payload;
      case EXTENDED -> {
        if (payload.length > 0 && payload[0] == 0
            && new BencodeDecoder(payload, 1).next() instanceof Map<?, ?> handshake) extensions = handshake;
      }
      default -> { }
    }
    return new Message(id, payload);
  }

  private void addPiece(int piece) throws IOException {
    if (piece < 0 || piece / 8 >= MAX_MESSAGE_SIZE) throw new IOException("the peer sent an invalid message");
    if (piece / 8 >= bitfield.length) bitfield = Arrays.copyOf(bitfield, piece / 8 + 1);
    bitfield[piece / 8] |= (byte) (0x80 >> piece % 8);
  }

  public void send(int id, byte[] payload) throws IOException {
    out.write(ByteBuffer.allocate(5 + payload.length).putInt(1 + payload.length).put((byte) id).put(payload).array());
  }

  private void sendExtended(int id, String text) throws IOException {
    byte[] data = text.getBytes(StandardCharsets.US_ASCII);
    send(EXTENDED, ByteBuffer.allocate(1 + data.length).put((byte) id).put(data).array());
  }

  /** Returns the ID that the peer uses for metadata messages (BEP 9). */
  public int metadataId() throws IOException {
    if (!supportsExtensions) throw new IOException("the peer does not support extensions");
    while (extensions == null) read();
    if (extensions.get("m") instanceof Map<?, ?> ids && ids.get("ut_metadata") instanceof Long id
        && id > 0 && id < 256) return id.intValue();
    throw new IOException("the peer does not share metadata");
  }

  /** Downloads the encoded info dictionary and checks it against the info hash. */
  public byte[] fetchMetadata() throws IOException {
    int id = metadataId();
    var metadata = new ByteArrayOutputStream();
    long total;
    int block = 0;
    do {
      sendExtended(id, "d8:msg_typei0e5:piecei" + block + "ee");
      Message message;
      do {
        message = read();
      } while (message.id() != EXTENDED || message.payload().length == 0 || message.payload()[0] != OUR_METADATA_ID);

      BencodeDecoder decoder = new BencodeDecoder(message.payload(), 1);
      if (!(decoder.next() instanceof Map<?, ?> header) || !Long.valueOf(1).equals(header.get("msg_type"))
          || !Long.valueOf(block).equals(header.get("piece")) || !(header.get("total_size") instanceof Long size)
          || size > MAX_METADATA_SIZE) {
        throw new IOException("the peer did not send the metadata");
      }
      total = size;
      metadata.write(message.payload(), decoder.position(), message.payload().length - decoder.position());
      block++;
    } while ((long) block * METADATA_BLOCK < total);

    byte[] info = metadata.toByteArray();
    if (!Arrays.equals(Hashes.sha1(info), infoHash)) throw new IOException("the peer sent wrong metadata");
    return info;
  }

  @Override
  public void close() {
    try {
      socket.close();
    } catch (IOException e) {
      // Nothing more can be done with the connection.
    }
  }
}
