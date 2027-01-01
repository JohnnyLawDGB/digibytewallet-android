package android.util;

import java.util.Map;
import java.util.TreeMap;

/** The platform's, as far as Media3's parsers use it (MediaParserOracleTest). The stub in android.jar only throws. */
public class SparseArray<E> implements Cloneable {
    private final TreeMap<Integer, E> map = new TreeMap<>();

    public SparseArray() {}
    public SparseArray(int capacity) {}

    public E get(int key) { return map.get(key); }
    public E get(int key, E otherwise) { return map.containsKey(key) ? map.get(key) : otherwise; }
    public void put(int key, E value) { map.put(key, value); }
    public void append(int key, E value) { map.put(key, value); }
    public void remove(int key) { map.remove(key); }
    public void delete(int key) { map.remove(key); }
    public void clear() { map.clear(); }
    public int size() { return map.size(); }
    public int keyAt(int index) { return at(index).getKey(); }
    public E valueAt(int index) { return at(index).getValue(); }

    private Map.Entry<Integer, E> at(int index) {
        for (Map.Entry<Integer, E> entry : map.entrySet()) if (index-- == 0) return entry;
        throw new ArrayIndexOutOfBoundsException();
    }
}
