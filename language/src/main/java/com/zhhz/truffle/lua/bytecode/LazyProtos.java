package com.zhhz.truffle.lua.bytecode;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * 按需编译的字节码原型来源。
 *
 * <p>AST 解释器只需要 {@link Proto} 来实现 {@code string.dump} 与 {@code debug.*}
 * 的静态信息查询。过去 {@code LuaNodeParser} 在每次解析后都会把整棵 CST 再编译
 * 一遍字节码（{@code attachBytecodeProtos}），而实际运行中几乎不会调用
 * {@code string.dump}，这部分工作纯属浪费（JFR 采样约占主线程 12%）。
 *
 * <p>现在只记录源码位置，第一次真正查询 Proto 时才重新解析并编译整个 chunk，
 * 之后缓存结果。编译失败时缓存空结果，避免每次查询都重试。
 */
public final class LazyProtos {

    private static final Proto[] EMPTY = new Proto[0];

    private final String sourceName;
    private final Supplier<String> sourceText;
    private Proto[] protos;
    private boolean compiled;

    public LazyProtos(String sourceName, Supplier<String> sourceText) {
        this.sourceName = sourceName;
        this.sourceText = sourceText;
    }

    /**
     * 返回 chunk 前序遍历中第 {@code index} 个 Proto（主 chunk 为 0）。
     * 索引越界或编译失败时返回 {@code null}。
     */
    public synchronized Proto protoAt(int index) {
        if (!compiled) {
            compiled = true;
            try {
                protos = flatten(LuaCompiler.compile(sourceText.get(), sourceName));
            } catch (RuntimeException e) {
                protos = EMPTY;
            }
        }
        return index >= 0 && index < protos.length ? protos[index] : null;
    }

    private static Proto[] flatten(Proto main) {
        List<Proto> out = new ArrayList<>();
        collect(main, out);
        return out.toArray(EMPTY);
    }

    private static void collect(Proto proto, List<Proto> out) {
        out.add(proto);
        for (Proto child : proto.p) {
            collect(child, out);
        }
    }
}
