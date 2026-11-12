package com.zhhz.truffle.lua.runtime;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.strings.TruffleString;
import com.zhhz.truffle.lua.LuaLanguage;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 短字符串驻留池。
 *
 * <p>标准 Lua 会把短字符串（{@code LUAI_MAXSHORTLEN = 40}）驻留到全局字符串表，
 * 因此等值字符串在 VM 内是同一个对象，表查找可以直接用身份比较。本引擎的字面量是
 * 源码切片的 {@link TruffleString}，配置表键与代码里的字段名各自独立，导致每次
 * {@code t.field} 都要做一次内容比较——这是运行时最大的热点之一。
 *
 * <p>这里提供同样语义的驻留：表在插入新字符串键时、字符串字面量节点在首次执行时
 * 调用 {@link #intern(TruffleString)}，之后等值字符串共享同一对象，
 * {@link LuaTableHash#keysEqual(Object, Object)} 的 {@code first == second} 快速路径
 * 即可命中。
 *
 * <p>池有容量上限，避免长时间运行的进程解析任意脚本时无界增长；达到上限后新字符串
 * 不再驻留（只是退回内容比较，语义不变）。长字符串不驻留，与标准 Lua 一致。
 */
public final class LuaStringPool {

    /** 与标准 Lua 的 {@code LUAI_MAXSHORTLEN} 一致。 */
    private static final int MAX_SHORT_LENGTH = 40;

    /** 驻留上限（约 5~10 MB），超出后只做普通字符串。 */
    private static final int MAX_ENTRIES = 1 << 17;

    private static final ConcurrentHashMap<TruffleString, TruffleString> POOL = new ConcurrentHashMap<>();

    /**
     * 身份直映缓存：{@code POOL} 的绝大多数调用都发生在把同一个已驻留字符串反复插入
     * 不同表时（全盘约 2400 万次、命中约 99.95%）。这些调用在 CHM 里仍要计算内容哈希
     * 并探测桶；先用 {@link System#identityHashCode(Object)} 做一次直接映射命中检查，
     * 命中即可直接返回，只有真正的第一次驻留才进入 CHM。
     *
     * <p>缓存只保存池中的规范对象，因此命中返回原对象在语义上总是正确的；未命中或
     * 竞争导致的旧值只会退回 CHM 路径。写操作只发生在新字符串驻留时（数量很小），
     * 引用写入本身是原子的。
     */
    private static final int IDENTITY_CACHE_SIZE = 1 << 15;
    private static final int IDENTITY_CACHE_MASK = IDENTITY_CACHE_SIZE - 1;
    private static final TruffleString[] IDENTITY_CACHE = new TruffleString[IDENTITY_CACHE_SIZE];

    private LuaStringPool() {
    }

    /**
     * 返回与 {@code value} 内容相同的驻留对象；长字符串或池已满时原样返回。
     */
    @TruffleBoundary
    public static TruffleString intern(TruffleString value) {
        if (value == null) {
            return null;
        }
        if (value.byteLength(LuaLanguage.STRING_ENCODING) > MAX_SHORT_LENGTH) {
            return value;
        }
        int slot = System.identityHashCode(value) & IDENTITY_CACHE_MASK;
        if (IDENTITY_CACHE[slot] == value) {
            return value;
        }
        if (POOL.size() >= MAX_ENTRIES) {
            return value;
        }
        TruffleString existing = POOL.putIfAbsent(value, value);
        TruffleString canonical = existing != null ? existing : value;
        IDENTITY_CACHE[slot] = canonical;
        return canonical;
    }
}
