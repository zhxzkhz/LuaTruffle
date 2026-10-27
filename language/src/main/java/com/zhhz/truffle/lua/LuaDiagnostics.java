package com.zhhz.truffle.lua;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 解析器诊断计数器。
 *
 * <p>仅用于测试与性能排查：Truffle 的模块只导出 {@code com.zhhz.truffle.lua}，
 * 测试无法直接读取 parser 包内部的静态状态，因此把需要断言的计数器放在这里。
 */
public final class LuaDiagnostics {

    /** 成功走字面量数据表快速路径的 chunk 数量。 */
    public static final AtomicLong LITERAL_FAST_PATH_CHUNKS = new AtomicLong();

    private LuaDiagnostics() {
    }
}
