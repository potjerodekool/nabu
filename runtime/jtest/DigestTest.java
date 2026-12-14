import java.security.MessageDigest;

// MessageDigest through the JDK's providers (Security properties, ServiceLoader-free Providers, VarHandle views of byte arrays).
public class DigestTest {
    static String hex(byte[] h) { StringBuilder sb = new StringBuilder(); for (byte b : h) sb.append(Integer.toHexString((b & 255) | 256).substring(1)); return sb.toString(); }
    public static void main(String[] args) throws Exception {
        System.out.println(hex(MessageDigest.getInstance("SHA-256").digest("abc".getBytes())));
        System.out.println(hex(MessageDigest.getInstance("MD5").digest("hello".getBytes())));
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        sha1.update("a".getBytes()); sha1.update("bc".getBytes());
        System.out.println(hex(sha1.digest()) + " " + sha1.getAlgorithm() + " " + sha1.getDigestLength());
        try { MessageDigest.getInstance("NOPE"); } catch (java.security.NoSuchAlgorithmException e) { System.out.println("NSAE"); }
    }
}
