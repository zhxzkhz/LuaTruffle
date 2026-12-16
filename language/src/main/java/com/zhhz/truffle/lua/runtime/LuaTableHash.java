package com.zhhz.truffle.lua.runtime;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.strings.TruffleString;

import java.util.function.UnaryOperator;

/**
 * Lua 表哈希部分的专用映射。
 *
 * <p>为什么不用 {@link java.util.HashMap}：GraalVM 的运行时编译 blocklist 禁止
 * {@code HashMap.get/put/remove/containsKey} 出现在可被运行时编译的方法里。表读写是所有
 * 分支最热的路径，不能为了绕过它退化成 {@code @TruffleBoundary}（那样每次字段访问都会
 * 跳出编译代码）。因此这里用一个最小的链地址法实现：方法体只有数组访问和对象比较，
 * 可以被 Truffle 部分求值，也不会触发原生镜像的 blocklist 检查。
 *
 * <p>键必须先由 {@link LuaTable#normalizeHashKey(Object)} 规范化；本类只负责查找与存储。
 * 值不允许为 Java {@code null}（Lua 的 nil 存为 {@link LuaNil#SINGLETON}），因此
 * {@code put}/{@code remove} 返回 {@code null} 表示“原来不存在”。
 */
final class LuaTableHash {

    /** 链地址法的一个条目。 */
    static final class Entry {
        final Object key;
        final int hash;
        Object value;
        Entry next;

        Entry(Object key, int hash, Object value, Entry next) {
            this.key = key;
            this.hash = hash;
            this.value = value;
            this.next = next;
        }
    }

    private Entry[] buckets;
    private int size;
    private int modCount;
    /** 任意写（含已有键的值更新）的版本，供调用点内联缓存失效。 */
    private int writeVersion;

    /**
     * 已出现过的键的 64 位指纹（{@code 1L << hash}）。只增不减：删除键后对应位仍保留，
     * 因此 {@link #mightContain(int)} 返回 {@code false} 一定表示键不存在，
     * 可以安全地跳过桶数组访问（方法查找的实例表几乎总是未命中）。
     */
    private long keyMask;

    LuaTableHash() {
        this(0);
    }

    /** 按预期条目数选择桶数组大小（负载因子 3/4），避免物化时反复扩容。 */
    LuaTableHash(int expected) {
        int capacity = 8;
        while (expected > (capacity * 3) >> 2) {
            capacity <<= 1;
        }
        this.buckets = new Entry[capacity];
    }

    /** 预留额外容量；仅用于已知最终规模的批量填充。 */
    void reserve(int additional) {
        if (additional <= 0) {
            return;
        }
        int capacity = buckets.length;
        while (size + additional > (capacity * 3) >> 2) {
            capacity <<= 1;
        }
        if (capacity != buckets.length) {
            resizeTo(capacity);
        }
    }

    int size() {
        return size;
    }

    /** 结构变更计数（新增/删除键），供 next 的键快照缓存失效。 */
    int modCount() {
        return modCount;
    }

    int writeVersion() {
        return writeVersion;
    }

    private static int spread(int hash) {
        return hash ^ (hash >>> 16);
    }

    /**
     * 计算规范化键的哈希。
     *
     * <p>Lua 键的类型是封闭的（整数/浮点/字符串/布尔/表/函数/宿主对象），这里先对已知类型
     * 直接计算，只有宿主对象才走 {@link #foreignHash(Object)}。这样做不只是快：对
     * {@code Object.hashCode()} 的虚调用会把所有可达类型的 {@code hashCode} 拉进运行时编译
     * 的调用图，进而触发 GraalVM 的 blocklist（例如 {@code HashMap}、{@code AbstractSet}）。
     */
    private static int hash(Object key) {
        if (key instanceof TruffleString value) {
            return spread(value.hashCode());
        }
        if (key instanceof Long value) {
            long bits = value;
            return spread((int) (bits ^ (bits >>> 32)));
        }
        if (key instanceof Double value) {
            long bits = Double.doubleToLongBits(value);
            return spread((int) (bits ^ (bits >>> 32)));
        }
        if (key instanceof LuaString value) {
            return spread(value.hashCode());
        }
        if (key instanceof LuaBoolean value) {
            return value.getValue() ? 0x3c6ef372 : 0x1b873593;
        }
        return foreignHash(key);
    }

    @TruffleBoundary
    private static int foreignHash(Object key) {
        if (key instanceof LuaValue || key instanceof TruffleObject) {
            // Lua 的表/函数/宿主对象按身份比较。
            return spread(System.identityHashCode(key));
        }
        return spread(key.hashCode());
    }

    private Entry findEntry(Object key, int hash) {
        Entry entry = buckets[(buckets.length - 1) & hash];
        while (entry != null) {
            if (entry.key == key || (entry.hash == hash && keysEqual(entry.key, key))) {
                return entry;
            }
            entry = entry.next;
        }
        return null;
    }

    /**
     * 字符串键特化：字符串键在插入时已驻留，绝大多数命中是同一个对象，
     * 因此先做身份比较，只有内容相等（宿主传入的非驻留字符串）才走 {@code equals}。
     */
    private Entry findEntry(TruffleString key, int hash) {
        Entry entry = buckets[(buckets.length - 1) & hash];
        while (entry != null) {
            Object entryKey = entry.key;
            if (entryKey == key) {
                return entry;
            }
            if (entry.hash == hash && entryKey instanceof TruffleString other && key.equals(other)) {
                return entry;
            }
            entry = entry.next;
        }
        return null;
    }

    /** 整数键特化：哈希部分里的整数键统一规范化为 {@code Long}。 */
    private Entry findEntry(long key, int hash) {
        Entry entry = buckets[(buckets.length - 1) & hash];
        while (entry != null) {
            if (entry.hash == hash && entry.key instanceof Long other && other.longValue() == key) {
                return entry;
            }
            entry = entry.next;
        }
        return null;
    }

    private static boolean keysEqual(Object first, Object second) {
        if (first == second) {
            return true;
        }
        if (first instanceof TruffleString value) {
            return second instanceof TruffleString other && value.equals(other);
        }
        if (first instanceof Long value) {
            return second instanceof Long other && value.longValue() == other.longValue();
        }
        if (first instanceof Double value) {
            return second instanceof Double other && value.doubleValue() == other.doubleValue();
        }
        if (first instanceof LuaString value) {
            return second instanceof LuaString other && value.equals(other);
        }
        // LuaBoolean / LuaTable / LuaFunction 等 LuaValue 按身份比较，first != second 即不等。
        if (first instanceof LuaValue) {
            return false;
        }
        return foreignKeysEqual(first, second);
    }

    @TruffleBoundary
    private static boolean foreignKeysEqual(Object first, Object second) {
        if (first instanceof LuaValue || second instanceof LuaValue
                || first instanceof TruffleObject || second instanceof TruffleObject) {
            return false;
        }
        return first.equals(second);
    }

    Object get(Object key) {
        Entry entry = findEntry(key, hash(key));
        return entry == null ? null : entry.value;
    }

    Object getOrDefault(Object key, Object fallback) {
        Entry entry = findEntry(key, hash(key));
        return entry == null ? fallback : entry.value;
    }

    /** TruffleString 键的读取：跳过 {@link #hash(Object)} 的类型分派。 */
    Object getOrDefault(TruffleString key, Object fallback) {
        Entry entry = findEntry(key, spread(key.hashCode()));
        return entry == null ? fallback : entry.value;
    }

    /** 已算好哈希的 TruffleString 读取：避免同一键在快路径里重复计算哈希。 */
    Object getOrDefault(TruffleString key, int hash, Object fallback) {
        Entry entry = findEntry(key, hash);
        return entry == null ? fallback : entry.value;
    }

    /** TruffleString 的规范化哈希（与 {@link #hash(Object)} 对字符串的处理一致）。 */
    static int stringHash(TruffleString key) {
        return spread(key.hashCode());
    }

    /**
     * 负向过滤：返回 {@code false} 时表中一定没有该哈希对应的键。
     * 由于指纹只增不减，删除键不会造成假阴性。
     */
    boolean mightContain(int hash) {
        return (keyMask & (1L << hash)) != 0;
    }

    /** 整数键的读取：跳过 {@code Long} 装箱与 {@link #hash(Object)} 的类型分派。 */
    Object getOrDefault(long key, Object fallback) {
        Entry entry = findEntry(key, spread((int) (key ^ (key >>> 32))));
        return entry == null ? fallback : entry.value;
    }

    boolean containsKey(Object key) {
        return findEntry(key, hash(key)) != null;
    }

    Object put(Object key, Object value) {
        int hash = hash(key);
        Entry entry = findEntry(key, hash);
        if (entry != null) {
            Object previous = entry.value;
            entry.value = value;
            writeVersion++;
            return previous;
        }
        if (key instanceof TruffleString stringKey) {
            // 仅新键需要驻留：已有键的 Entry.key 已经是本表的规范对象。
            // 驻留后哈希不变（内容哈希），因此可以直接沿用上面算好的 hash。
            key = LuaStringPool.intern(stringKey);
        }
        if (size + 1 > (buckets.length * 3) >> 2) {
            resize();
        }
        keyMask |= 1L << hash;
        int bucket = (buckets.length - 1) & hash;
        buckets[bucket] = new Entry(key, hash, value, buckets[bucket]);
        size++;
        modCount++;
        writeVersion++;
        return null;
    }

    Object remove(Object key) {
        int hash = hash(key);
        int bucket = (buckets.length - 1) & hash;
        Entry previous = null;
        Entry entry = buckets[bucket];
        while (entry != null) {
            if (entry.hash == hash && keysEqual(entry.key, key)) {
                if (previous == null) {
                    buckets[bucket] = entry.next;
                } else {
                    previous.next = entry.next;
                }
                size--;
                modCount++;
                writeVersion++;
                return entry.value;
            }
            previous = entry;
            entry = entry.next;
        }
        return null;
    }

    private void resize() {
        resizeTo(buckets.length << 1);
    }

    private void resizeTo(int capacity) {
        Entry[] oldBuckets = buckets;
        Entry[] newBuckets = new Entry[capacity];
        for (Entry entry : oldBuckets) {
            Entry current = entry;
            while (current != null) {
                Entry next = current.next;
                int bucket = (newBuckets.length - 1) & current.hash;
                current.next = newBuckets[bucket];
                newBuckets[bucket] = current;
                current = next;
            }
        }
        this.buckets = newBuckets;
    }

    /** 键快照（含值为 nil 的死键）；仅供 {@code @TruffleBoundary} 调用方使用。 */
    Object[] keysSnapshot() {
        Object[] keys = new Object[size];
        int index = 0;
        for (Entry entry : buckets) {
            for (Entry current = entry; current != null; current = current.next) {
                keys[index++] = current.key;
            }
        }
        return keys;
    }

    /** 值快照；仅供 {@code @TruffleBoundary} 调用方使用。 */
    Object[] valuesSnapshot() {
        Object[] values = new Object[size];
        int index = 0;
        for (Entry entry : buckets) {
            for (Entry current = entry; current != null; current = current.next) {
                values[index++] = current.value;
            }
        }
        return values;
    }

    /** 原地转换所有值；仅供 {@code @TruffleBoundary} 调用方使用。 */
    void replaceAllValues(UnaryOperator<Object> operator) {
        for (Entry entry : buckets) {
            for (Entry current = entry; current != null; current = current.next) {
                current.value = operator.apply(current.value);
            }
        }
        writeVersion++;
    }
}
