package android.text;

/** The platform's, as far as Media3's parsers use it (see android.util.SparseArray here). */
public class TextUtils {
    public static boolean isEmpty(CharSequence text) { return text == null || text.length() == 0; }
    public static boolean equals(CharSequence a, CharSequence b) { return a == null ? b == null : b != null && a.toString().equals(b.toString()); }
}
