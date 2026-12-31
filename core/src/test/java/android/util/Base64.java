package android.util;

/** The platform's lenient decoder (see SparseArray here): what is not of the alphabet is passed over. */
public class Base64 {
    public static final int DEFAULT = 0;

    public static byte[] decode(String text, int flags) { return java.util.Base64.getMimeDecoder().decode(text); }
}
