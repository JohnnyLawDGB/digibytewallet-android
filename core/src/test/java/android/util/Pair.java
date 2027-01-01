package android.util;

import java.util.Objects;

/** The platform's (see SparseArray here). */
public class Pair<F, S> {
    public final F first;
    public final S second;

    public Pair(F first, S second) { this.first = first; this.second = second; }
    public static <A, B> Pair<A, B> create(A a, B b) { return new Pair<>(a, b); }

    @Override public boolean equals(Object o) {
        return o instanceof Pair && Objects.equals(first, ((Pair<?, ?>) o).first) && Objects.equals(second, ((Pair<?, ?>) o).second);
    }
    @Override public int hashCode() { return Objects.hash(first, second); }
}
