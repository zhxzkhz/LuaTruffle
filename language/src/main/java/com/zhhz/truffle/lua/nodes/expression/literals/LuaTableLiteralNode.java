package com.zhhz.truffle.lua.nodes.expression.literals;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.NodeInfo;
import com.oracle.truffle.api.object.Shape;
import com.zhhz.truffle.lua.nodes.LuaExpressionNode;
import com.zhhz.truffle.lua.runtime.LuaContext;
import com.zhhz.truffle.lua.runtime.LuaTable;

/**
 * 纯字面量 table 构造器。
 *
 * <p>用于“整个 chunk 就是 {@code return { ... }}”的数据文件快速路径：
 * {@code LuaNodeParser} 用词法器扫描后生成紧凑的 {@link TableData} 树，执行时再一次性
 * 物化成 {@link LuaTable}。这样既避免为每个字段创建 Truffle AST 节点，也保证每次调用
 * chunk 都得到全新的表（与标准 Lua 语义一致）。
 *
 * <p>只承载字面量标量（数字/字符串/布尔/nil）与嵌套 table；出现任何其他语法时快速路径
 * 会放弃并回退到完整 ANTLR 解析，因此这里不需要处理变量、函数调用或运算符。
 */
@NodeInfo(shortName = "table-literal")
public final class LuaTableLiteralNode extends LuaExpressionNode {

    /**
     * 紧凑的 table 字面量结构，由快速解析器填充。
     *
     * <p>字段严格按源码顺序保存：Lua 的 table 构造器按书写顺序逐项赋值，
     * 例如 {@code { [1] = 2, 1 }} 的最终结果是 {@code [1] = 1}。把数组项和
     * 哈希项分开存储会破坏这一语义，因此这里用 {@link #ARRAY_FIELD} 标记列表式字段，
     * 物化时顺序执行。
     */
    public static final class TableData {
        private static final Object ARRAY_FIELD = new Object();

        private Object[] keys = new Object[8];
        private Object[] values = new Object[8];
        private int count;
        private int arrayCount;
        private int hashCount;

        public void addArray(Object value) {
            arrayCount++;
            add(ARRAY_FIELD, value);
        }

        public void addHash(Object key, Object value) {
            hashCount++;
            add(key, value);
        }

        /** 列表式字段数量，供物化时预分配数组部分。 */
        public int arrayCount() {
            return arrayCount;
        }

        /** 哈希字段数量，供物化时预分配哈希桶。 */
        public int hashCount() {
            return hashCount;
        }

        private void add(Object key, Object value) {
            if (count == keys.length) {
                keys = java.util.Arrays.copyOf(keys, keys.length * 2);
                values = java.util.Arrays.copyOf(values, values.length * 2);
            }
            keys[count] = key;
            values[count] = value;
            count++;
        }
    }

    private final TableData data;

    public LuaTableLiteralNode(TableData data) {
        this.data = data;
    }

    @Override
    public Object executeGeneric(VirtualFrame frame) {
        return materialize(data, LuaContext.get(this).getTableShape());
    }

    @TruffleBoundary
    private static Object materialize(Object value, Shape shape) {
        if (!(value instanceof TableData tableData)) {
            return value;
        }
        LuaTable table = new LuaTable(shape, tableData.arrayCount());
        table.reserveHashCapacity(tableData.hashCount());
        int arrayIndex = 0;
        for (int i = 0; i < tableData.count; i++) {
            Object key = tableData.keys[i];
            if (key == TableData.ARRAY_FIELD) {
                table.arrayRawSet(++arrayIndex, materialize(tableData.values[i], shape));
            } else {
                table.rawset(materialize(key, shape), materialize(tableData.values[i], shape));
            }
        }
        return table;
    }
}
