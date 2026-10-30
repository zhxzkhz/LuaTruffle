package com.zhhz.truffle.lua.nodes.access;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.*;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.library.CachedLibrary;
import com.oracle.truffle.api.nodes.ExplodeLoop;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.NodeInfo;
import com.oracle.truffle.api.object.DynamicObjectLibrary;
import com.oracle.truffle.api.strings.TruffleString;
import com.zhhz.truffle.lua.LuaException;
import com.zhhz.truffle.lua.nodes.LuaExpressionNode;
import com.zhhz.truffle.lua.nodes.expression.LuaStringLiteralNode;
import com.zhhz.truffle.lua.nodes.util.LuaToMemberNode;
import com.zhhz.truffle.lua.nodes.util.LuaTypesUtil;
import com.zhhz.truffle.lua.runtime.LuaContext;
import com.zhhz.truffle.lua.runtime.LuaFunction;
import com.zhhz.truffle.lua.runtime.LuaMetatables;
import com.zhhz.truffle.lua.runtime.LuaMultiValue;
import com.zhhz.truffle.lua.runtime.LuaNil;
import com.zhhz.truffle.lua.runtime.LuaTable;
import com.zhhz.truffle.lua.runtime.LuaValue;

/**
 * 读取 table 成员的节点，例如 `t[k]`。
 *
 * <p>这个节点为整数键（数组访问）和非整数键（哈希访问）提供了特化的快速路径。
 */
@SuppressWarnings("deprecation")
@NodeInfo(shortName = "read_table")
@NodeChild(value = "tableNode", type = LuaExpressionNode.class)
@NodeChild(value = "keyNode", type = LuaExpressionNode.class)
public abstract class LuaReadTableNode extends LuaExpressionNode {

    static final int CACHE_LIMIT = 4;

    /** __index 元表内联缓存的条目数；超出后轮换，避免一个热点退化为 boundary 调用。 */
    private static final int INDEX_CACHE_LIMIT = 4;

    @Child private InteropLibrary indexInterop = InteropLibrary.getFactory().createDispatched(3);

    @CompilerDirectives.CompilationFinal(dimensions = 1)
    private final IndexCache[] indexCaches = new IndexCache[INDEX_CACHE_LIMIT];

    @CompilerDirectives.CompilationFinal
    private int indexCacheCursor;

    /**
     * 返回代表 "table" 的子表达式节点。
     * 这个抽象方法的【具体实现】将由 Truffle DSL 在生成的
     * `LuaReadTableNodeGen` 类中自动提供。
     */
    protected abstract LuaExpressionNode getTableNode();

    /**
     * 返回代表 "key" 的子表达式节点。
     */
    protected abstract LuaExpressionNode getKeyNode();

    // --- 快速路径特化 (保持不变，但增加慢路径调用) ---

    // 特化1: 整数键
    @Specialization(guards = "isArrayIndex(key)")
    protected Object readArray(LuaTable table, long key,
                                @CachedLibrary(limit = "CACHE_LIMIT") DynamicObjectLibrary objLib) {
        Object result = table.rawget(key, objLib);

        if (result == LuaNil.SINGLETON) {
            return readWithMetatable(table, key);
        }
        return result;
    }

    // 特化2: 字符串键 (这是一个很好的、常见情况的优化)
    // 说明：Lua 源码里的字符串字面量实际是 TruffleString，Java String 只会来自宿主
    // 互操作，保留这个特化仅用于该场景。
    @Specialization(replaces = "readArray", limit = "CACHE_LIMIT")
    protected Object readStringProperty(LuaTable table, String key,
                                        @CachedLibrary("table") DynamicObjectLibrary objLib) {
        Object result = table.rawget(key, objLib);

        // 【修改】如果直接没找到，就进入慢路径
        if (result == LuaNil.SINGLETON) {
            return readWithMetatable(table, key);
        }
        return result;
    }

    // 特化3: TruffleString 键（Lua 字符串字面量的实际类型）。
    // 直接走 LuaTable.rawget(TruffleString)，跳过数组索引探测与 normalizeHashKey。
    @Specialization(replaces = "readStringProperty", limit = "CACHE_LIMIT")
    protected Object readTruffleStringProperty(LuaTable table, TruffleString key,
                                               @CachedLibrary("table") DynamicObjectLibrary objLib) {
        Object result = table.rawget(key, objLib);

        if (result == LuaNil.SINGLETON) {
            return readWithMetatable(table, key);
        }
        return result;
    }

    // 特化4: 通用对象键
    @Specialization(replaces = "readTruffleStringProperty", limit = "CACHE_LIMIT")
    protected Object readObjectProperty(LuaTable table, Object key,
                                        @CachedLibrary("table") DynamicObjectLibrary objLib) {
        Object result = table.rawget(key, objLib);

        // 【修改】如果直接没找到，就进入慢路径
        if (result == LuaNil.SINGLETON) {
            return readWithMetatable(table, key);
        }
        return result;
    }

    // userdata 对象处理方法：宿主对象既支持成员（字段/方法），也支持数组元素
    // （Lua 下标从 1 开始，映射到宿主的 0 基下标）。
    @Specialization(replaces = "readObjectProperty", guards = "isForeignObject(object)", limit = "CACHE_LIMIT")
    protected static Object doHostObject(TruffleObject object, Object key,
                                         @Bind Node node,
                                          @CachedLibrary("object") InteropLibrary objects,
                                          @Cached LuaToMemberNode asMember) {
        try {
            long arrayIndex = LuaTypesUtil.hostArrayIndex(key);
            if (arrayIndex != Long.MIN_VALUE && objects.hasArrayElements(object)) {
                if (arrayIndex >= 1) {
                    long hostIndex = arrayIndex - 1;
                    if (hostIndex < objects.getArraySize(object) && objects.isArrayElementReadable(object, hostIndex)) {
                        return LuaTypesUtil.normalizeHostValue(objects.readArrayElement(object, hostIndex));
                    }
                }
                return LuaNil.SINGLETON;
            }
            // 宿主 Map 等以 hash entries 暴露键值；先查 hash，再回退到成员（允许访问方法/字段）。
            if (objects.hasHashEntries(object)) {
                Object hashKey = LuaTypesUtil.hostHashKey(key);
                if (objects.isHashEntryReadable(object, hashKey)) {
                    return LuaTypesUtil.normalizeHostValue(objects.readHashValue(object, hashKey));
                }
            }
            return LuaTypesUtil.normalizeHostValue(objects.readMember(object, asMember.execute(node, key)));
        } catch (UnsupportedMessageException | UnknownIdentifierException
                | com.oracle.truffle.api.interop.InvalidArrayIndexException | com.oracle.truffle.api.interop.UnknownKeyException e) {
            throw LuaException.undefinedProperty(node, key);
        }
    }

    // --- 回退路径 (Fallback) ---
    // 注意：@CachedLibrary 对 DynamicObjectLibrary 按 Shape 缓存，而每次 put 都会产生新 Shape，
    // 因此缓存条目会不断失效、耗尽 limit 后落到这里。必须先做一次 uncached rawget，
    // 否则已存在的键会被误判为 nil（触发元表逻辑）。
    @Fallback
    protected Object doNonTable(Object object, Object key) {
        if (object instanceof LuaTable luaTable) {
            Object result = luaTable.rawget(key, DynamicObjectLibrary.getUncached());
            if (result != LuaNil.SINGLETON) {
                return result;
            }
        }
        return readWithMetatable(object, key);
    }

    @TruffleBoundary
    public static Object readUncached(Node node, Object table, Object key) {
        return readUncached(node, table, key, null);
    }

    @TruffleBoundary
    public static Object readUncached(Node node, Object table, Object key, String indexSuffix) {
        if (table instanceof LuaTable luaTable) {
            Object result = luaTable.rawget(key, DynamicObjectLibrary.getUncached());
            if (result != LuaNil.SINGLETON) {
                return result;
            }
        } else if (table instanceof TruffleObject && !(table instanceof LuaValue)) {
            // 与 doHostObject 特化一致：宿主对象支持成员与（1 基映射的）数组元素。
            InteropLibrary interop = InteropLibrary.getUncached();
            try {
                long arrayIndex = LuaTypesUtil.hostArrayIndex(key);
                if (arrayIndex != Long.MIN_VALUE && interop.hasArrayElements(table)) {
                    if (arrayIndex >= 1) {
                        long hostIndex = arrayIndex - 1;
                        if (hostIndex < interop.getArraySize(table) && interop.isArrayElementReadable(table, hostIndex)) {
                            return LuaTypesUtil.normalizeHostValue(interop.readArrayElement(table, hostIndex));
                        }
                    }
                    return LuaNil.SINGLETON;
                }
                if (interop.hasHashEntries(table)) {
                    Object hashKey = LuaTypesUtil.hostHashKey(key);
                    if (interop.isHashEntryReadable(table, hashKey)) {
                        return LuaTypesUtil.normalizeHostValue(interop.readHashValue(table, hashKey));
                    }
                }
                String member = com.zhhz.truffle.lua.nodes.util.LuaToMemberNodeGen.getUncached().execute(node, key);
                return LuaTypesUtil.normalizeHostValue(interop.readMember(table, member));
            } catch (UnsupportedMessageException | UnknownIdentifierException
                    | com.oracle.truffle.api.interop.InvalidArrayIndexException | com.oracle.truffle.api.interop.UnknownKeyException e) {
                if (node != null) {
                    throw LuaException.undefinedProperty(node, key);
                }
            }
        }
        return readWithMetatableUncached(node, table, key, indexSuffix);
    }


    // --- 慢路径：元表处理 ---

    /**
     * 处理 table / string 等值的 {@code __index} 回退。
     *
     * <p>元表与 {@code __index} 值按元表身份做内联缓存；{@code __index} 变化时通过
     * {@link LuaTable#getIndexVersion()} 失效。函数形态不再使用 uncached interop，
     * 而是走缓存的 InteropLibrary，让 {@link LuaFunction} 自身的 DirectCallNode 缓存生效。
     */
    private Object readWithMetatable(Object table, Object key) {
        return readWithMetatable(this, table, key, null, indexCaches, indexInterop, true);
    }

    private static Object readWithMetatableUncached(Node node, Object table, Object key, String indexSuffix) {
        return readWithMetatable(node, table, key, indexSuffix, null, InteropLibrary.getUncached(), true);
    }

    /**
     * @param skipFirstLookup 调用者是否已经在进入前对 {@code table} 做过一次
     *        {@code rawget} 并确认未命中。所有调用点都满足这一条件（特化读、回退读、
     *        非缓存读都会先查表），因此跳过首次迭代的重复查找；若首次迭代的目标不是
     *        {@code LuaTable}（宿主对象、字符串等），该标志自然不起作用。元表链的后续
     *        迭代仍会正常查找。
     */
    private static Object readWithMetatable(Node node, Object table, Object key, String indexSuffix,
                                            IndexCache[] caches, InteropLibrary interop, boolean skipFirstLookup) {
        DynamicObjectLibrary objLib = DynamicObjectLibrary.getUncached();
        Object current = table;
        LuaContext context = null;
        for (int loop = 0; loop < MAX_TAG_LOOP; loop++) {
            Object indexValue;
            LuaTable metatable;
            if (current instanceof LuaTable luaTable) {
                if (!(skipFirstLookup && loop == 0)) {
                    Object result = luaTable.rawget(key, objLib);
                    if (result != LuaNil.SINGLETON) {
                        return result;
                    }
                }
                metatable = luaTable.getMetatable();
                if (metatable == null) {
                    return LuaNil.SINGLETON;
                }
            } else {
                if (context == null) {
                    context = LuaContext.get(node);
                }
                metatable = context.getEffectiveMetatable(current);
                if (metatable == null) {
                    return finishMissingIndex(node, table, indexSuffix);
                }
            }

            IndexCache cached = caches == null ? null : findIndexCache(caches, metatable);
            if (cached != null) {
                indexValue = cached.indexValue;
            } else {
                indexValue = metatable.rawget(LuaMetatables.__INDEX, objLib);
                if (caches != null && node instanceof LuaReadTableNode readNode) {
                    readNode.insertIndexCache(metatable, indexValue);
                }
            }

            if (indexValue == LuaNil.SINGLETON) {
                if (current instanceof LuaTable) {
                    return LuaNil.SINGLETON;
                }
                return finishMissingIndex(node, table, indexSuffix);
            }

            if (indexValue instanceof LuaFunction) {
                try {
                    Object result = interop.execute(indexValue, current, key);
                    return LuaMultiValue.firstValue(result);
                } catch (LuaException luaError) {
                    // 标准 Lua 中元方法抛出的错误对象原样向上传播（不做包装），
                    // 例如向上抛出一个 table 作为错误对象时必须保持其身份。
                    throw luaError;
                } catch (Exception e) {
                    throw indexMetamethodError(node, e);
                }
            }

            // 既不是函数也不是表：继续以该值为目标重复（与 luaV_gettable 一致）。
            current = indexValue;
        }
        throw LuaException.create("gettable chain too long; possible loop", node);
    }

    @ExplodeLoop
    private static IndexCache findIndexCache(IndexCache[] caches, LuaTable metatable) {
        for (int i = 0; i < INDEX_CACHE_LIMIT; i++) {
            IndexCache cache = caches[i];
            if (cache != null && cache.metatable == metatable) {
                return cache.version == metatable.getIndexVersion() ? cache : null;
            }
        }
        return null;
    }

    private void insertIndexCache(LuaTable metatable, Object indexValue) {
        CompilerDirectives.transferToInterpreterAndInvalidate();
        int slot = -1;
        for (int i = 0; i < INDEX_CACHE_LIMIT; i++) {
            IndexCache cache = indexCaches[i];
            if (cache == null || cache.metatable == metatable) {
                slot = i;
                break;
            }
        }
        if (slot < 0) {
            slot = indexCacheCursor;
            indexCacheCursor = (indexCacheCursor + 1) % INDEX_CACHE_LIMIT;
        }
        indexCaches[slot] = new IndexCache(metatable, indexValue, metatable.getIndexVersion());
    }

    private static final class IndexCache {
        final LuaTable metatable;
        final Object indexValue;
        final int version;

        IndexCache(LuaTable metatable, Object indexValue, int version) {
            this.metatable = metatable;
            this.indexValue = indexValue;
            this.version = version;
        }
    }


    /**
     * 当对象没有可用 {@code __index}（既无元表，元表也无 __index）时的收尾行为：
     * table 索引缺失键返回 nil；string 经字符串元表返回 nil；
     * 其余类型（nil/number/boolean/function 等）按 Lua 语义报 "attempt to index a X value"。
     */
    private static Object finishMissingIndex(Node node, Object table, String indexSuffix) {
        String typeName = LuaTypesUtil.getRuntimeTypeName(table);
        if ("table".equals(typeName) || "string".equals(typeName)) {
            return LuaNil.SINGLETON;
        }
        String suffix = indexSuffix != null ? indexSuffix : indexNameSuffix(node);
        throw missingIndexError(node, typeName, suffix);
    }

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private static RuntimeException missingIndexError(Node node, String typeName, String suffix) {
        return LuaException.runtimeError("attempt to index a " + typeName + " value" + suffix, node);
    }

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private static RuntimeException indexMetamethodError(Node node, Exception cause) {
        return LuaException.create("error in metamethod '__index': " + LuaException.messageOf(cause), node);
    }

    /** 依据被索引表达式的来源，构造类似 {@code (global 'X')} 的名字后缀。 */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private static String indexNameSuffix(Node node) {
        if (!(node instanceof LuaReadTableNode readNode)) {
            return "";
        }
        LuaExpressionNode tableNode = readNode.getTableNode();
        if (tableNode == null) {
            return "";
        }
        TruffleString name = tableNode.getUnresolvedVariableName();
        if (name == null) {
            return "";
        }
        String what;
        if (tableNode instanceof LuaReadGlobalVariableNode) {
            what = "global";
        } else if (tableNode instanceof LuaReadLocalVariableNode) {
            what = "local";
        } else if (tableNode instanceof LuaReadUpvalueNode) {
            what = "upvalue";
        } else if (tableNode instanceof LuaReadTableNode) {
            what = "field";
        } else {
            return "";
        }
        return " (" + what + " '" + name.toJavaStringUncached() + "')";
    }

    /** 对应 Lua 的 MAXTAGLOOP：__index 链的最大迭代次数。 */
    private static final int MAX_TAG_LOOP = 2000;

    // --- 卫语句 ---

    protected static boolean isArrayIndex(long l) {
        // Lua 数组索引从 1 开始
        return l >= 1 && l <= Integer.MAX_VALUE;
    }
    // 你的旧卫语句是 double，最好特化 long 和 double
    protected static boolean isArrayIndex(double d) {
        return d >= 1 && d <= Integer.MAX_VALUE && d == (long) d;
    }

    protected static boolean isForeignObject(Object value) {
        return !(value instanceof LuaValue);
    }


    @Override
    public TruffleString getUnresolvedVariableName() {
        return getKeyNode().getUnresolvedVariableName();
    }

    /**
     * 字段访问的运行时错误后缀：常量字符串键为 {@code (field 'x')}，
     * 动态键（如 {@code a[b]}）为 {@code (field '?')}，与标准 Lua 的 varinfo 一致。
     */
    private String errorSuffix;

    @Override
    public String getErrorSuffix() {
        String suffix = errorSuffix;
        if (suffix == null) {
            suffix = computeErrorSuffix();
            errorSuffix = suffix;
        }
        return suffix;
    }

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private String computeErrorSuffix() {
        LuaExpressionNode keyNode = getKeyNode();
        if (keyNode instanceof LuaStringLiteralNode literal) {
            TruffleString name = literal.getUnresolvedVariableName();
            if (name != null) {
                return " (field '" + name.toJavaStringUncached() + "')";
            }
        }
        return " (field '?')";
    }
}
