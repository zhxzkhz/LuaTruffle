package com.zhhz.truffle.lua.test;

import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 覆盖大型纯数据表的解析快速路径（{@code return { ... }} 且字段全为字面量）。
 *
 * <p>测试文件必须超过 1MB 才会触发快速路径；语义断言与完整解析器保持一致，
 * 同时覆盖“表内出现函数/语法错误时回退完整解析器”的分支。
 */
class LuaLiteralChunkFastPathTest extends AbstractLuaTest {

    @TempDir
    Path tempDir;

    @Test
    void literalDataFileTakesFastPathAndPreservesOrdering() throws IOException {
        Path file = tempDir.resolve("big.lua");
        Files.writeString(file, literalData(20000));

        try (var context = newContextBuilder("lua").build()) {
            Value result = context.eval("lua", """
                    local t = dofile([[%s]])
                    return t.f19999.a, t.f19999.b, t.f19999.c,
                           t[1], t.list[1], t.list[2], t.mu[1]
                    """.formatted(file));
            assertEquals(19999, result.getArrayElement(0).asInt());
            assertEquals("s19999", result.getArrayElement(1).asString());
            assertEquals(-19999.5, result.getArrayElement(2).asDouble());
            assertEquals("keyed", result.getArrayElement(3).asString());
            assertEquals(9, result.getArrayElement(4).asInt());
            assertEquals(2, result.getArrayElement(5).asInt());
            assertEquals(1, result.getArrayElement(6).asInt());
        }
    }

    @Test
    void codeInsideLargeTableFallsBackToFullParser() throws IOException {
        Path file = tempDir.resolve("fallback.lua");
        Files.writeString(file, literalDataWithFunction(20000));

        try (var context = newContextBuilder("lua").build()) {
            Value result = context.eval("lua", """
                    local t = dofile([[%s]])
                    return t.fn(41), t.f19999.a
                    """.formatted(file));
            assertEquals(42, result.getArrayElement(0).asInt());
            assertEquals(19999, result.getArrayElement(1).asInt());
        }
    }

    @Test
    void syntaxErrorInsideLargeTableIsReportedByFullParser() throws IOException {
        Path file = tempDir.resolve("broken.lua");
        Files.writeString(file, "return {\n  bad = ,\n" + fillerRows(20000) + "}\n");

        try (var context = newContextBuilder("lua").build()) {
            Value result = context.eval("lua", """
                    local ok, err = pcall(dofile, [[%s]])
                    return ok, err
                    """.formatted(file));
            assertFalse(result.getArrayElement(0).asBoolean());
            String message = result.getArrayElement(1).asString();
            assertTrue(message.contains("broken.lua"), message);
        }
    }

    private static String literalData(int rows) {
        StringBuilder sb = new StringBuilder(rows * 64);
        sb.append("return {\n");
        sb.append("  [1] = 'keyed',\n");
        sb.append("  list = { 1, 2, [1] = 9 },\n");
        sb.append("  mu = { [1] = 2, 1 },\n");
        sb.append(fillerRows(rows));
        sb.append("}\n");
        return sb.toString();
    }

    private static String literalDataWithFunction(int rows) {
        return "return {\n  fn = function(x) return x + 1 end,\n" + fillerRows(rows) + "}\n";
    }

    private static String fillerRows(int rows) {
        StringBuilder sb = new StringBuilder(rows * 64);
        for (int i = 0; i < rows; i++) {
            sb.append("  f").append(i).append(" = { a = ").append(i)
                    .append(", b = \"s").append(i).append("\", c = -").append(i).append(".5 },\n");
        }
        return sb.toString();
    }
}
