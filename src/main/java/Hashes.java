import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** SHA-1, which the BitTorrent protocol uses to identify torrents and check pieces. */
public class Hashes {

  public static byte[] sha1(byte[] data) {
    try {
      return MessageDigest.getInstance("SHA-1").digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e); // Every Java runtime provides SHA-1.
    }
  }
}
