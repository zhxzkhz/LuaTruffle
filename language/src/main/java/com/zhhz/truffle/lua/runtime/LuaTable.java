package com.zhhz.truffle.lua.runtime;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.InvalidArrayIndexException;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.library.CachedLibrary;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.object.DynamicObject;
import com.oracle.truffle.api.object.DynamicObjectLibrary;
import com.oracle.truffle.api.object.Shape;
import com.oracle.truffle.api.strings.TruffleString;
import com.zhhz.truffle.lua.LuaLanguage;
import com.zhhz.truffle.lua.LuaException;
import com.zhhz.truffle.lua.nodes.util.LuaCoerceToIntegerNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.lang.ref.WeakReference;

import static com.zhhz.truffle.lua.runtime.LuaContext.toTruffleString;

/**
 * 代表Lua的table类型 (最终的组合模型)。
 *
 * <p>LuaTable 是一个 LuaValue，继承 DynamicObject 来存储哈希属性，
 * 以及一个 Object[] 来存储数组部分。
 * <p>它完整地实现了 InteropLibrary，可以作为对象、数组和哈希表与外界交互。
 */
@ExportLibrary(InteropLibrary.class)
public final class LuaTable extends LuaValue {

    // --- 内部状态 ---
    private static final Object[] EMPTY_ARRAY = new Object[0];

    private Object[] arrayPart;
    private int arraySize; // Lua's sequence length (#t)
    private int arrayLimit; // 数组部分曾用到的最大 1-based 索引（近似 Lua 的 sizearray，用于 next 的键有效性判断）

    /** 当元表的 {@code __mode} 含 'v' 时，值为弱引用（可被 JVM GC 回收）。 */
    private boolean weakValues;

    /** 当元表的 {@code __mode} 含 'k' 时，可回收对象键存放在弱哈希部分。 */
    private boolean weakKeys;
    private java.util.HashMap<WeakKeyRef, Object> weakKeyPart;
    private java.lang.ref.ReferenceQueue<Object> weakKeyQueue;

    /**
     * 弱表中的可回收对象键。使用身份相等（Lua 表键语义），键被回收后由
     * {@link #weakKeyQueue} 通知删除对应条目。
     */
    static final class WeakKeyRef extends WeakReference<Object> {
        private final int hash;

        WeakKeyRef(Object key, java.lang.ref.ReferenceQueue<Object> queue) {
            super(key, queue);
            this.hash = System.identityHashCode(key);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof WeakKeyRef ref)) {
                return false;
            }
            Object mine = get();
            return mine != null && mine == ref.get();
        }
    }

    // 遍历缓存：缓存形状对应的哈希键数组及 (键 -> 位置) 索引，避免 next 每次
    // 重建键数组并做 O(n) 线性查找，导致 pairs 遍历整体退化为 O(n^2)。
    // 当 shape 身份改变（哈希部分结构变化）时失效重建。
    private Object[] cachedHashKeyArray;
    private java.util.HashMap<Object, Integer> cachedHashKeyIndex;
    private List<WeakKeyRef> cachedWeakKeys;

    /**
     * 哈希部分：独立 HashMap。
     * <p>
     * 之前每个字段都存成 DynamicObject 的 property——每次写入新键都触发 Shape 转换，
     * 字段集各异的表（游戏代码的对象模拟）产生海量 Shape 链，令所有表访问点
     * megamorphic、已编译代码反复失效（deopt churn），全优化层永远无法落地。
     * 迁移后所有表终生共享同一个根 Shape，表访问点保持单态。
     */
    private LuaTableHash hashPart;

    /** {@code hashPart.modCount()} 的快照，供 next 的键数组缓存判断失效用。 */
    private int cachedHashModCount = -1;

    /**
     * {@code __index} 字段的变更计数。索引节点的元表内联缓存用它判断缓存是否仍然有效；
     * 只在该表作为元表且 {@code __index} 被写入时递增，避免普通字段写入使缓存失效。
     */
    private int indexVersion;

    /**
     * 本表作为元表时，其 {@code __index} 字段的缓存。方法调用先用它拿到类表，
     * 省掉对元表的一次哈希查找；{@code __index} 写入或弱模式变化时失效。
     */
    private Object cachedIndexValue;
    private boolean cachedIndexValid;

    /**
     * 创建一个新的、空的 LuaTable。
     */
    public LuaTable(Shape shape) {
        this(shape, 4);
    }

    /**
     * 创建空表并预分配数组部分容量。字面量表物化时已知字段数量，
     * 预分配可避免逐个追加时的多次扩容复制。
     */
    public LuaTable(Shape shape, int arrayCapacity) {
        super(shape);
        this.arrayPart = arrayCapacity > 0 ? new Object[arrayCapacity] : EMPTY_ARRAY;
        this.arraySize = 0;
    }

    /** 预分配哈希桶，避免物化大量字符串键时反复 rehash。 */
    public void reserveHashCapacity(int expected) {
        if (expected <= 0) {
            return;
        }
        if (hashPart == null) {
            hashPart = new LuaTableHash(expected);
        } else {
            hashPart.reserve(expected - hashPart.size());
        }
    }

    // --- Getters (供AST节点和内部使用) ---

    public DynamicObject getProperties() {
        return this;
    }

    public Object[] getArrayPart() {
        return this.arrayPart;
    }



    // --- 核心高性能读写 (由AST节点调用) ---

    /**
     * 提供一个统一的、高性能的内部接口来读取table的值。
     * 这个方法会被AST节点 (LuaReadTableNode) 和 Interop 消息 (readHashValue) 调用。
     *
     * <p>它实现了Lua的查找逻辑：优先检查键是否为有效的数组索引。
     *
     * @param key    The key to read (can be any Object).
     * @param objLib 一个用于操作内部 DynamicObject 的库实例。
     *               调用者 (通常是AST节点) 应该传入一个*缓存的*库以获得最佳性能。
     * @return The value associated with the key, or {@link LuaNil#SINGLETON} if not found.
     */
    public Object rawget(Object key, DynamicObjectLibrary objLib) {
        // 字符串/整数键走特化路径：元表链与方法查找（readWithMetatable/readUncached）
        // 都以 Object 形式传入原始键，而它们是最热的读取来源；这里一次类型分派即可
        // 跳过 toArrayIndex + normalizeHashKey 的多层 instanceof 检查。
        if (key instanceof TruffleString stringKey) {
            return rawget(stringKey, objLib);
        }
        if (key instanceof Long longKey) {
            return rawget(longKey.longValue(), objLib);
        }

        // --- 1. 快速路径：尝试作为数组索引读取 ---
        // 整数键优先读取数组部分；稀疏整数键仍可能存储在哈希部分。
        int arrayIndex = toArrayIndex(key);
        if (arrayIndex > 0) {
            int index = arrayIndex - 1;
            if (index < this.arraySize) {
                Object value = this.arrayPart[index];
                if (value != null) {
                    Object unwrapped = unwrapWeak(value);
                    if (unwrapped != LuaNil.SINGLETON) {
                        return unwrapped;
                    }
                }
            }
            key = (long) arrayIndex;
        }

        // --- 2. 回退路径：作为哈希部分读取 ---

        // 如果键不是一个有效的数组索引，或者索引越界，
        // 我们就在内部 HashMap（哈希部分）中查找它。
        Object normalizedKey = normalizeHashKey(key);
        if (this.weakKeys && isCollectableKey(normalizedKey)) {
            return weakKeyGet(normalizedKey);
        }
        return this.hashPart == null
                ? LuaNil.SINGLETON
                : unwrapWeak(this.hashPart.getOrDefault(normalizedKey, LuaNil.SINGLETON));
    }

    /**
     * 字符串键的直接读取：Lua 字符串在哈希部分已经是规范形式
     * （{@link #normalizeHashKey(Object)} 对 TruffleString 是恒等映射），
     * 且字符串永远不可能命中数组部分，因此可以跳过数组索引探测与键规范化。
     *
     * <p>这是 {@code t.name} / {@code t["name"]} 的最热路径，由
     * {@code LuaReadTableNode} 的 TruffleString 特化直接调用。
     */
    public Object rawget(TruffleString key, DynamicObjectLibrary objLib) {
        LuaTableHash hash = this.hashPart;
        if (hash == null) {
            return LuaNil.SINGLETON;
        }
        // 字符串不属于可回收键（isCollectableKey 只接受 LuaValue），
        // 即使 weakKeys 表也存放在普通哈希部分；弱值仍需解包。
        return unwrapWeak(hash.getOrDefault(key, LuaNil.SINGLETON));
    }

    public Object rawget(Object key) {
        return rawget(key,DynamicObjectLibrary.getUncached());
    }

    /**
     * 整数键的直接读取：跳过 {@code Long} 装箱与 {@link #toArrayIndex(Object)} 的类型分派。
     *
     * <p>数组下标读取（{@code a[i]}）在循环里极高频，旧路径每次都会把 {@code long}
     * 装箱成 {@code Long} 再在 {@link #rawget(Object, DynamicObjectLibrary)} 里拆箱；
     * 这里直接使用原始 {@code long} 完成数组部分与稀疏哈希部分的查找。
     */
    public Object rawget(long key, DynamicObjectLibrary objLib) {
        if (isArrayIndex(key)) {
            int index = (int) key - 1;
            if (index < this.arraySize) {
                Object value = this.arrayPart[index];
                if (value != null) {
                    Object unwrapped = unwrapWeak(value);
                    if (unwrapped != LuaNil.SINGLETON) {
                        return unwrapped;
                    }
                }
            }
        }
        LuaTableHash hash = this.hashPart;
        return hash == null ? LuaNil.SINGLETON
                : unwrapWeak(hash.getOrDefault(key, LuaNil.SINGLETON));
    }

    /** 元表的 {@code __index} 内容版本；索引内联缓存用。 */
    public int getIndexVersion() {
        return indexVersion;
    }

    /**
     * 本表作为元表时的 {@code __index} 字段值（缓存）。
     *
     * <p>弱值表不缓存：缓存会强引用本应可回收的值，破坏 {@code __mode='v'} 语义。
     */
    public Object getCachedIndexValue() {
        if (weakValues) {
            return rawget(LuaMetatables.__INDEX, DynamicObjectLibrary.getUncached());
        }
        if (!cachedIndexValid) {
            cachedIndexValue = rawget(LuaMetatables.__INDEX, DynamicObjectLibrary.getUncached());
            cachedIndexValid = true;
        }
        return cachedIndexValue;
    }

    /**
     * 方法调用的专用查找快路径。
     *
     * <p>Lua 的 {@code obj:method()} 在实例表上几乎总是未命中（方法定义在
     * {@code __index} 指向的类表里），因此这里先用哈希指纹确认实例没有同名键，
     * 再直接到缓存的 {@code __index} 类表里做一次原始查找。解析不了的情况
     * （实例可能覆盖了方法、{@code __index} 是函数、类表里也没有、元表链更深等）
     * 返回 {@code null}，由调用方回退到完整的 {@code readUncached} 路径。
     */
    public Object lookupMethodForCall(TruffleString key) {
        LuaTableHash hash = this.hashPart;
        int h = LuaTableHash.stringHash(key);
        if (hash == null || !hash.mightContain(h)) {
            LuaTable metatable = getMetatable();
            if (metatable == null) {
                return LuaNil.SINGLETON;
            }
            Object indexValue = metatable.getCachedIndexValue();
            if (indexValue instanceof LuaTable classTable) {
                LuaTableHash classHash = classTable.hashPart;
                if (classHash != null) {
                    Object value = classHash.getOrDefault(key, h, LuaNil.SINGLETON);
                    if (value != LuaNil.SINGLETON) {
                        return unwrapWeak(value);
                    }
                }
            }
        }
        return null;
    }

    public Object rawget(long key) {
        return rawget(key, DynamicObjectLibrary.getUncached());
    }

    public void rawset(Object key, Object value) {
        rawset(key, value, DynamicObjectLibrary.getUncached());
    }

    public void rawset(Object key, Object value, DynamicObjectLibrary objLib) {
        // 标准 Lua 语义：table 索引不能为 nil 或 NaN
        if (key == null || key == LuaNil.SINGLETON) {
            throw LuaException.create("table index is nil", null);
        }
        if (key instanceof Double doubleKey && doubleKey.isNaN()) {
            throw LuaException.create("table index is NaN", null);
        }
        int arrayIndex = toArrayIndex(key);
        Object normalizedKey = normalizePropertyKey(key, arrayIndex);
        if (normalizedKey == LuaMetatables.__INDEX || LuaMetatables.__INDEX.equals(normalizedKey)) {
            indexVersion++;
            cachedIndexValid = false;
        }
        if (arrayIndex > 0 && shouldUseArrayPart(arrayIndex)) {
            arrayRawSet(arrayIndex, value);
            // 键从哈希部分迁往数组部分：移除旧条目（键集变化）
            if (this.hashPart != null) {
                this.hashPart.remove(normalizedKey);
            }
            return;
        }
        if (value == LuaNil.SINGLETON) {
            // 标准 Lua 在把已存在的键赋为 nil 时保留一个“死键”（dead key），
            // 以便在遍历过程中删除当前键后 next 仍能定位后续键。若键不存在则不创建。
            if (this.weakKeys && isCollectableKey(normalizedKey)) {
                weakKeySetNil(normalizedKey);
            } else if (this.hashPart != null && this.hashPart.containsKey(normalizedKey)) {
                this.hashPart.put(normalizedKey, LuaNil.SINGLETON);
            }
        } else if (this.weakKeys && isCollectableKey(normalizedKey)) {
            weakKeyStore(normalizedKey, value);
        } else {
            if (this.hashPart == null) {
                this.hashPart = new LuaTableHash();
            }
            this.hashPart.put(normalizedKey, weakValues ? wrapWeakValue(value) : value);
        }
    }

    public void rawset(long key, Object value) {
        rawset(Long.valueOf(key), value, DynamicObjectLibrary.getUncached());
    }

    // --- 数组部分的具体实现 ---

    public void arrayRawSet(int luaIndex, Object value) {
        int index = luaIndex - 1; // 将基于1的Lua索引转换为基于0的Java索引
        if (value == LuaNil.SINGLETON) { // Deletion
            if (index < arraySize) {
                arrayPart[index] = null;
                if (index == arraySize - 1) {
                    recalculateArraySizeBoundary();
                }
            }
        } else { // Write or update
            ensureArrayCapacity(index);
            arrayPart[index] = weakValues ? wrapWeakValue(value) : value;
            if (index >= arraySize) {
                arraySize = index + 1;
            }
            if (luaIndex > arrayLimit) {
                arrayLimit = luaIndex;
            }
        }
    }

    /**
     * 直接、无检查地从数组部分读取一个值 (假设调用者已验证索引)。
     * “Raw”意味着它不处理元方法。
     * 这是一个供高性能AST节点调用的内部方法。
     *
     * @param luaIndex 1-based Lua 索引。
     * @return The value at the index, or {@link LuaNil#SINGLETON}.
     */
    public Object arrayRawGet(int luaIndex) {
        int index = luaIndex - 1; // 1. 索引转换

        if (index >= 0 && index < this.arraySize) { // 2. 边界检查
            Object value = this.arrayPart[index];
            return value == null ? LuaNil.SINGLETON : unwrapWeak(value); // 3. null -> nil 转换
        }

        // 如果数组部分越界，返回 nil
        return LuaNil.SINGLETON;
    }

    // ... 其他辅助方法 (isArrayIndex, ensureArrayCapacity, recalculateArraySizeBoundary) ...
    // ... 这些方法的实现与之前的回复相同 ...

    // --- 继承自 LuaValue ---
    @Override
    public String getTypeName() {
        return "table";
    }

    // =================================================================
    // InteropLibrary 实现 (使 table 能与外部世界交互)
    // =================================================================

    // === 成员协议 (用于字符串键) ===
    @ExportMessage
    boolean hasMembers() {
        return true;
    }

    // 已存在的成员可修改，不存在的成员可插入；二者互斥是 interop 的契约。
    @ExportMessage
    boolean isMemberModifiable(String member,
                               @Cached.Shared("fromStr") @Cached TruffleString.FromJavaStringNode fromJavaStringNode) {
        return this.hashPart != null
                && this.hashPart.containsKey(fromJavaStringNode.execute(member, LuaLanguage.STRING_ENCODING));
    }

    @ExportMessage
    boolean isMemberInsertable(String member,
                               @Cached.Shared("fromStr") @Cached TruffleString.FromJavaStringNode fromJavaStringNode) {
        return this.hashPart == null
                || !this.hashPart.containsKey(fromJavaStringNode.execute(member, LuaLanguage.STRING_ENCODING));
    }

    @ExportMessage
    Object getMembers(boolean includeInternal) {
        return getMembersBoundary();
    }

    @ExportMessage
    boolean isMemberReadable(String member,
                             @Cached.Shared("fromStr") @Cached TruffleString.FromJavaStringNode fromJavaStringNode) {
        return this.hashPart != null
                && this.hashPart.containsKey(fromJavaStringNode.execute(member, LuaLanguage.STRING_ENCODING));
    }

    @ExportMessage
    Object readMember(String member,
                      @Cached.Shared("fromStr") @Cached TruffleString.FromJavaStringNode fromJavaStringNode) throws UnknownIdentifierException {
        Object value = this.hashPart == null
                ? null
                : this.hashPart.get(fromJavaStringNode.execute(member, LuaLanguage.STRING_ENCODING));
        if (value == null) {
            throw UnknownIdentifierException.create(member);
        }
        return com.zhhz.truffle.lua.nodes.util.LuaTypesUtil.normalizeHostValue(value);
    }

    @ExportMessage
    void writeMember(String member, Object value,
                     @Cached.Shared("fromStr") @Cached TruffleString.FromJavaStringNode fromJavaStringNode) {

        if ("__index".equals(member)) {
            this.indexVersion++;
            this.cachedIndexValid = false;
        }
        // 2. 写入（宿主 null 统一存成 Lua nil）
        if (this.hashPart == null) {
            this.hashPart = new LuaTableHash();
        }
        this.hashPart.put(fromJavaStringNode.execute(member, LuaLanguage.STRING_ENCODING),
                com.zhhz.truffle.lua.nodes.util.LuaTypesUtil.normalizeHostValue(value));
    }

    // ... isMemberModifiable, isMemberInsertable, writeMember 的实现 ...

    // === 数组协议 (用于整数键) ===
    @ExportMessage
    boolean hasArrayElements() {
        return true;
    }

    @ExportMessage
    public int getArraySize() {
        return this.arraySize;
    }

    @ExportMessage
    boolean isArrayElementReadable(long index) {
        long luaIndex = index + 1;
        return luaIndex > 0 && luaIndex <= this.arraySize && this.arrayPart[(int) index] != null
                && unwrapWeak(this.arrayPart[(int) index]) != LuaNil.SINGLETON;
    }

    @ExportMessage
    Object readArrayElement(long index) throws InvalidArrayIndexException {
        if (!isArrayElementReadable(index)) {
            throw InvalidArrayIndexException.create(index);
        }
        return unwrapWeak(this.arrayPart[(int) index]);
    }

    @ExportMessage
    boolean isArrayElementModifiable(long index) {
        long luaIndex = index + 1;
        return luaIndex > 0 && luaIndex <= this.arraySize;
    }

    @ExportMessage
    boolean isArrayElementInsertable(long index) {
        return index >= 0 && index >= this.arraySize;
    }

    @ExportMessage
    void writeArrayElement(long index, Object value)
            throws InvalidArrayIndexException, com.oracle.truffle.api.interop.UnsupportedTypeException {
        long luaIndex = index + 1;
        if (luaIndex < 1) {
            throw InvalidArrayIndexException.create(index);
        }
        rawset(luaIndex, com.zhhz.truffle.lua.nodes.util.LuaTypesUtil.normalizeHostValue(value));
    }

    // === 哈希表协议 (用于任意对象键) ===
    @ExportMessage
    boolean hasHashEntries() {
        return true;
    }

    @ExportMessage
    @TruffleBoundary
    long getHashSize() {
        // 跳过“死键”（值为 nil 的保留键）。
        long size = this.arraySize;
        if (this.hashPart != null) {
            for (Object value : this.hashPart.valuesSnapshot()) {
                if (value != LuaNil.SINGLETON) {
                    size++;
                }
            }
        }
        if (this.weakKeyPart != null) {
            purgeClearedWeakKeys();
            for (Object value : this.weakKeyPart.values()) {
                if (value != LuaNil.SINGLETON) {
                    size++;
                }
            }
        }
        return size;
    }

    @ExportMessage
    boolean isHashEntryReadable(Object key) {
        return rawget(key) != LuaNil.SINGLETON;
    }

    @ExportMessage
    Object readHashValue(Object key) {
        return rawget(key);
    }

    @ExportMessage
    @TruffleBoundary
    Object getHashEntriesIterator() {
        List<Object> liveHashKeys = new ArrayList<>(this.hashPart == null ? 0 : this.hashPart.size());
        if (this.hashPart != null) {
            for (Object key : this.hashPart.keysSnapshot()) {
                Object value = this.hashPart.get(key);
                if (value != LuaNil.SINGLETON && unwrapWeak(value) != LuaNil.SINGLETON) {
                    liveHashKeys.add(key);
                }
            }
        }
        if (this.weakKeyPart != null) {
            purgeClearedWeakKeys();
            for (java.util.Map.Entry<WeakKeyRef, Object> entry : this.weakKeyPart.entrySet()) {
                Object key = entry.getKey().get();
                Object value = entry.getValue();
                if (key != null && value != LuaNil.SINGLETON && unwrapWeak(value) != LuaNil.SINGLETON) {
                    liveHashKeys.add(key);
                }
            }
        }
        List<Object> arrayKeyList = new ArrayList<>();
        for (int i = 0; i < this.arraySize; i++) {
            if (this.arrayPart[i] != null && unwrapWeak(this.arrayPart[i]) != LuaNil.SINGLETON) {
                arrayKeyList.add((double) (i + 1));
            }
        }
        return new LuaTableIterator(arrayKeyList.toArray(), liveHashKeys.toArray());
    }

    // === 辅助方法 ===
    private static boolean isArrayIndex(double d) {
        return d > 0 && d <= Integer.MAX_VALUE && d == (int) d;
    }

    /**
     * 当元表 {@code __mode} 含 'v' 时把值包成 {@link WeakReference}，
     * 使 JVM GC 可以回收仅被弱表引用的对象（Lua 弱表语义）。
     */
    static Object wrapWeakValue(Object value) {
        if (value instanceof LuaValue v && v != LuaNil.SINGLETON && !(v instanceof LuaBoolean)) {
            return new WeakReference<>(value);
        }
        // 数字/字符串/布尔等立即值不由弱引用持有（Lua 中它们不会被回收）。
        return value;
    }

    /** 读取时解开弱引用；引用已被 GC 清除则视为 nil。 */
    static Object unwrapWeak(Object value) {
        if (value instanceof WeakReference<?> ref) {
            Object referent = ref.get();
            return referent == null ? LuaNil.SINGLETON : referent;
        }
        return value;
    }

    /** 只有可回收对象才能作为弱表的弱键；数字/字符串/布尔等被视为值。 */
    static boolean isCollectableKey(Object key) {
        return key instanceof LuaValue value
                && !(value instanceof LuaNil)
                && !(value instanceof LuaBoolean)
                && !(value instanceof LuaNumber)
                && !(value instanceof LuaString);
    }

    /** 弱键读取（哈希查找与清理都放在边界外，避免把 HashMap 操作编入运行时编译的节点）。 */
    @TruffleBoundary
    private Object weakKeyGet(Object key) {
        purgeClearedWeakKeys();
        Object value = this.weakKeyPart.get(new WeakKeyRef(key, null));
        return value == null ? LuaNil.SINGLETON : unwrapWeak(value);
    }

    /** 写入弱键条目（保留 nil 墓碑）。 */
    @TruffleBoundary
    private void weakKeyStore(Object key, Object value) {
        ensureWeakKeyPart();
        purgeClearedWeakKeys();
        this.weakKeyPart.put(new WeakKeyRef(key, this.weakKeyQueue),
                this.weakValues ? wrapWeakValue(value) : value);
        this.cachedWeakKeys = null;
    }

    /** 把已存在的弱键值标记为 nil（保留死键以便 next 继续遍历）。 */
    @TruffleBoundary
    private void weakKeySetNil(Object key) {
        purgeClearedWeakKeys();
        WeakKeyRef lookup = new WeakKeyRef(key, null);
        if (this.weakKeyPart.containsKey(lookup)) {
            this.weakKeyPart.put(lookup, LuaNil.SINGLETON);
        }
    }

    @TruffleBoundary
    private void ensureWeakKeyPart() {
        if (this.weakKeyPart == null) {
            this.weakKeyPart = new java.util.HashMap<>();
            this.weakKeyQueue = new java.lang.ref.ReferenceQueue<>();
        }
    }

    /** 清理已被 JVM GC 回收的弱键条目。 */
    @TruffleBoundary
    private void purgeClearedWeakKeys() {
        if (this.weakKeyPart == null) {
            return;
        }
        java.lang.ref.Reference<?> ref;
        while ((ref = this.weakKeyQueue.poll()) != null) {
            this.weakKeyPart.remove(ref);
            this.cachedWeakKeys = null;
        }
    }

    /**
     * 元表变更时更新弱值模式，并把既有条目在强引用与弱引用之间转换。
     * （测试里 {@code setmetatable(x, {__mode='kv'})} 通常发生在元素写入之后。）
     */
    @TruffleBoundary
    void updateWeakMode(LuaTable metatable) {
        // 弱模式会改变值的包装方式（强引用 <-> WeakReference），缓存的 __index 可能失效。
        cachedIndexValid = false;
        String mode = "";
        if (metatable != null) {
            Object modeValue = metatable.rawget(LuaMetatables.__MODE);
            if (modeValue instanceof TruffleString modeString) {
                mode = modeString.toJavaStringUncached();
            }
        }
        boolean newWeakValues = mode.indexOf('v') >= 0;
        boolean newWeakKeys = mode.indexOf('k') >= 0;

        if (newWeakKeys != this.weakKeys) {
            if (newWeakKeys) {
                ensureWeakKeyPart();
                if (this.hashPart != null) {
                    for (Object key : this.hashPart.keysSnapshot()) {
                        Object normalized = normalizeHashKey(key);
                        if (isCollectableKey(normalized)) {
                            Object value = this.hashPart.remove(key);
                            if (value != null && value != LuaNil.SINGLETON) {
                                weakKeyPart.put(new WeakKeyRef(normalized, weakKeyQueue), value);
                            }
                        }
                    }
                }
            } else {
                if (weakKeyPart != null) {
                    for (java.util.Map.Entry<WeakKeyRef, Object> entry : weakKeyPart.entrySet()) {
                        Object key = entry.getKey().get();
                        Object value = entry.getValue();
                        if (key != null && value != LuaNil.SINGLETON) {
                            if (this.hashPart == null) {
                                this.hashPart = new LuaTableHash();
                            }
                            this.hashPart.put(key, value);
                        }
                    }
                    weakKeyPart = null;
                    weakKeyQueue = null;
                }
            }
            this.weakKeys = newWeakKeys;
            this.cachedWeakKeys = null;
        }

        if (newWeakValues == this.weakValues) {
            return;
        }
        if (newWeakValues) {
            for (int i = 0; i < arrayPart.length; i++) {
                if (arrayPart[i] != null && !(arrayPart[i] instanceof WeakReference)) {
                    arrayPart[i] = wrapWeakValue(arrayPart[i]);
                }
            }
            if (this.hashPart != null) {
                this.hashPart.replaceAllValues(v -> v == LuaNil.SINGLETON || v instanceof WeakReference
                        ? v : wrapWeakValue(v));
            }
            if (weakKeyPart != null) {
                for (java.util.Map.Entry<WeakKeyRef, Object> entry : weakKeyPart.entrySet()) {
                    Object v = entry.getValue();
                    if (v != LuaNil.SINGLETON && !(v instanceof WeakReference)) {
                        entry.setValue(wrapWeakValue(v));
                    }
                }
            }
        } else {
            for (int i = 0; i < arrayPart.length; i++) {
                if (arrayPart[i] instanceof WeakReference<?> ref) {
                    arrayPart[i] = ref.get();
                }
            }
            if (this.hashPart != null) {
                this.hashPart.replaceAllValues(v -> {
                    if (v instanceof WeakReference<?> ref) {
                        Object referent = ref.get();
                        return referent == null ? LuaNil.SINGLETON : referent;
                    }
                    return v;
                });
            }
            if (weakKeyPart != null) {
                for (java.util.Map.Entry<WeakKeyRef, Object> entry : weakKeyPart.entrySet()) {
                    if (entry.getValue() instanceof WeakReference<?> ref) {
                        Object referent = ref.get();
                        entry.setValue(referent == null ? LuaNil.SINGLETON : referent);
                    }
                }
            }
        }
        this.weakValues = newWeakValues;
    }

    private static boolean isArrayIndex(long value) {
        return value > 0 && value <= Integer.MAX_VALUE;
    }

    private static int toArrayIndex(Object key) {
        if (key instanceof Integer integer && integer > 0) {
            return integer;
        }
        if (key instanceof Long longValue && isArrayIndex(longValue)) {
            return longValue.intValue();
        }
        if (key instanceof Double doubleValue && isArrayIndex(doubleValue)) {
            return doubleValue.intValue();
        }
        return -1;
    }

    private boolean shouldUseArrayPart(int arrayIndex) {
        return arrayIndex <= (long) arraySize + 1 || arrayIndex <= arrayPart.length;
    }

    private static Object normalizePropertyKey(Object key, int arrayIndex) {
        if (arrayIndex > 0) {
            return (long) arrayIndex;
        }
        return normalizeHashKey(key);
    }

    /**
     * 规范化哈希键：
     * <ul>
     *   <li>字符串统一为 TruffleString；</li>
     *   <li>布尔统一为 LuaBoolean 单例，使字面量 true/false 与比较运算产生的
     *       java.lang.Boolean 指向同一键；</li>
     *   <li>值等于整数的浮点键（如 2.0）转换为整数键，符合 Lua 的键等价规则。</li>
     * </ul>
     */
    static Object normalizeHashKey(Object key) {
        if (key instanceof String string) {
            return toTruffleString(string);
        }
        if (key instanceof Boolean bool) {
            return LuaBoolean.valueOf(bool);
        }
        if (key instanceof Integer integer) {
            return integer.longValue();
        }
        if (key instanceof Double number && isExactInteger(number)) {
            return (long) (double) number;
        }
        return key;
    }

    /** 判断浮点数是否为可精确表示为 Lua 整数的值（位于 [-2^63, 2^63)）。 */
    private static boolean isExactInteger(double value) {
        if (value != Math.rint(value)) {
            return false;
        }
        return value >= -9.223372036854775808E18 && value < 9.223372036854775808E18;
    }

    private void ensureArrayCapacity(int index) {
        if (index >= arrayPart.length) {
            growArray(index + 1);
        }
    }

    @TruffleBoundary
    private void growArray(int minCapacity) {
        int oldCapacity = arrayPart.length;
        int newCapacity = oldCapacity + (oldCapacity >> 1);
        if (newCapacity < minCapacity || newCapacity < 4) { // Min capacity of 4
            newCapacity = Math.max(minCapacity, 4);
        }
        arrayPart = Arrays.copyOf(arrayPart, newCapacity);
    }

    @TruffleBoundary
    private void recalculateArraySizeBoundary() {
        int newSize = arrayPart.length;
        while (newSize > 0 && arrayPart[newSize - 1] == null) {
            newSize--;
        }
        this.arraySize = newSize;
    }

    @TruffleBoundary
    private Object getMembersBoundary() {
        List<Object> allKeys = new ArrayList<>(this.hashPart == null ? 0 : this.hashPart.size());
        if (this.hashPart != null) {
            for (Object key : this.hashPart.keysSnapshot()) {
                // 成员协议只接受字符串键；数字键属于数组协议，不能出现在成员列表中。
                if (!(key instanceof TruffleString) && !(key instanceof LuaString)) {
                    continue;
                }
                if (this.hashPart.get(key) != LuaNil.SINGLETON) {
                    allKeys.add(key);
                }
            }
        }
        return new LuaTableKeys(allKeys.toArray());
    }

    /**
     * 【关键实现】查找下一个键（pairs/next）。
     * @param key 上一个键，如果是 nil，则返回第一个键。
     * @return 下一个键，如果没有则返回 LuaNil.SINGLETON。
     */
    @TruffleBoundary
    public Object nextKey(Object key) {

        // --- 状态 1: 遍历的开始 (key 是 nil) ---
        if (key == null || key == LuaNil.SINGLETON) {
            Object arrayKey = nextLiveArrayKey(0);
            if (arrayKey != LuaNil.SINGLETON) {
                return arrayKey;
            }
            Object hashKey = nextLiveHashKey(0);
            if (hashKey != LuaNil.SINGLETON) {
                return hashKey;
            }
            return nextLiveWeakKey(0);
        }

        // --- 状态 2: 当前 key 落在数组部分（1..arrayLimit 为合法数组索引） ---
        int arrayKey = toArrayIndex(key);
        if (arrayKey > 0 && arrayKey <= this.arrayLimit) {
            Object nextArrayKey = nextLiveArrayKey(arrayKey);
            if (nextArrayKey != LuaNil.SINGLETON) {
                return nextArrayKey;
            }
            Object hashKey = nextLiveHashKey(0);
            if (hashKey != LuaNil.SINGLETON) {
                return hashKey;
            }
            return nextLiveWeakKey(0);
        }

        // --- 状态 3: 当前 key 在哈希部分 ---
        Object normalizedKey = normalizeHashKey(key);
        Object[] propKeys = cachedHashKeys();
        Integer index = hashKeyIndexMap(propKeys).get(normalizedKey);
        if (index != null) {
            Object hashKey = nextLiveHashKey(index + 1);
            if (hashKey != LuaNil.SINGLETON) {
                return hashKey;
            }
            return nextLiveWeakKey(0);
        }
        if (this.weakKeys && isCollectableKey(normalizedKey)) {
            purgeClearedWeakKeys();
            List<WeakKeyRef> weakKeys = weakKeyRefs();
            for (int i = 0; i < weakKeys.size(); i++) {
                if (weakKeys.get(i).get() == normalizedKey) {
                    return nextLiveWeakKey(i + 1);
                }
            }
        }
        // 键不存在：标准 Lua 抛出 "invalid key to 'next'"
        throw LuaException.create("invalid key to 'next'", null);
    }

    /** 从 0-based 下标 {@code from} 起返回第一个非空数组键（1-based）。 */
    private Object nextLiveArrayKey(int from) {
        for (int i = from; i < this.arrayPart.length; i++) {
            if (this.arrayPart[i] != null && unwrapWeak(this.arrayPart[i]) != LuaNil.SINGLETON) {
                return (long) (i + 1);
            }
        }
        return LuaNil.SINGLETON;
    }

    @TruffleBoundary
    private List<WeakKeyRef> weakKeyRefs() {
        if (this.cachedWeakKeys == null) {
            this.cachedWeakKeys = this.weakKeyPart == null
                    ? new ArrayList<>()
                    : new ArrayList<>(this.weakKeyPart.keySet());
        }
        return this.cachedWeakKeys;
    }

    /** 从弱键列表的 {@code from} 起返回第一个值为非 nil 的对象键。 */
    @TruffleBoundary
    private Object nextLiveWeakKey(int from) {
        if (this.weakKeyPart == null) {
            return LuaNil.SINGLETON;
        }
        purgeClearedWeakKeys();
        List<WeakKeyRef> keys = weakKeyRefs();
        for (int i = from; i < keys.size(); i++) {
            Object key = keys.get(i).get();
            if (key != null) {
                Object value = this.weakKeyPart.get(keys.get(i));
                if (value != null && value != LuaNil.SINGLETON) {
                    return key;
                }
            }
        }
        return LuaNil.SINGLETON;
    }

    /**
     * 返回当前哈希键快照，按结构变更计数（hashModCount）缓存。
     * 快照语义与标准 Lua 的 next 一致：遍历中新增键的行为未定义，但删除当前键
     * 必须能继续定位——链地址法扩容会改变桶顺序，因此用数组快照遍历。
     */
    @TruffleBoundary
    private Object[] cachedHashKeys() {
        int modCount = this.hashPart == null ? 0 : this.hashPart.modCount();
        if (this.cachedHashKeyArray != null && this.cachedHashModCount == modCount) {
            return this.cachedHashKeyArray;
        }
        Object[] propKeys = this.hashPart == null
                ? new Object[0]
                : this.hashPart.keysSnapshot();
        this.cachedHashKeyArray = propKeys;
        this.cachedHashKeyIndex = null;
        this.cachedHashModCount = modCount;
        return propKeys;
    }

    /**
     * 返回哈希键数组中每个键的位置索引。结果与键数组一同按结构变更计数缓存，
     * 使 next 的查找降为 O(1)。
     */
    @TruffleBoundary
    private java.util.HashMap<Object, Integer> hashKeyIndexMap(Object[] propKeys) {
        if (this.cachedHashKeyIndex != null && this.cachedHashKeyArray == propKeys) {
            return this.cachedHashKeyIndex;
        }
        java.util.HashMap<Object, Integer> map = new java.util.HashMap<>(Math.max(16, propKeys.length * 2));
        for (int i = 0; i < propKeys.length; i++) {
            map.putIfAbsent(propKeys[i], i);
        }
        this.cachedHashKeyIndex = map;
        return map;
    }

    /**
     * 从快照下标 {@code from} 起返回第一个值为非 nil 的哈希键，跳过“死键”（值为 nil 的保留键）。
     * 死键仅用于在遍历中删除当前键后仍能定位后续键。
     */
    private Object nextLiveHashKey(int from) {
        Object[] propKeys = cachedHashKeys();
        if (this.hashPart == null) {
            return LuaNil.SINGLETON;
        }
        for (int i = from; i < propKeys.length; i++) {
            Object value = this.hashPart.get(propKeys[i]);
            if (value != null && value != LuaNil.SINGLETON && unwrapWeak(value) != LuaNil.SINGLETON) {
                return propKeys[i];
            }
        }
        return LuaNil.SINGLETON;
    }


    /**
     * 哈希部分键快照（含死键）。供 JSON 编码等需要遍历原始键集的调用方使用；
     * 返回新建数组，调用方可安全修改表。
     */
    @TruffleBoundary
    public Object[] hashKeysSnapshot() {
        return this.hashPart == null
                ? new Object[0]
                : this.hashPart.keysSnapshot();
    }

    // 检查本表作为“被设置对象的元表”时是否带有 __metatable 保护字段
    @TruffleBoundary
    public Object getMetatableProtection() {
        // __metatable 是元表自身上的一个普通字段（TruffleString 键）。
        Object protection = this.rawget(LuaMetatables.__METATABLE);
        return protection == LuaNil.SINGLETON ? null : protection;
    }

}
