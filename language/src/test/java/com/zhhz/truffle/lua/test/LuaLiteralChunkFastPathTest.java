package com.zhhz.truffle.lua.test;

import com.zhhz.truffle.lua.LuaDiagnostics;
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

    @Test
    void trickyLiteralsMatchFullParser() throws IOException {
        Path file = tempDir.resolve("tricky.lua");
        Files.writeString(file, trickyLiteralData());

        long before = LuaDiagnostics.LITERAL_FAST_PATH_CHUNKS.get();
        try (var context = newContextBuilder("lua").build()) {
            Value result = context.eval("lua", """
                    local path = [[%s]]
                    local handle = assert(io.open(path, "rb"))
                    local text = handle:read("a")
                    handle:close()

                    -- dofile 走文件型 Source（快速路径）；load 走字符串 Source（完整解析器）。
                    local fast = dofile(path)
                    local slow = assert(load(text, "=reference"))()

                    local function same(x, y, where)
                      if type(x) ~= type(y) then
                        return false, where .. ": type " .. type(x) .. " vs " .. type(y)
                      end
                      if type(x) == "table" then
                        local nx, ny = 0, 0
                        for k, v in pairs(x) do
                          nx = nx + 1
                          if y[k] == nil then
                            return false, where .. ": missing key " .. tostring(k)
                          end
                          local ok, why = same(v, y[k], where .. "." .. tostring(k))
                          if not ok then return false, why end
                        end
                        for _ in pairs(y) do ny = ny + 1 end
                        if nx ~= ny then
                          return false, where .. ": size " .. nx .. " vs " .. ny
                        end
                        return true
                      end
                      if type(x) == "number" and math.type
                              and math.type(x) ~= math.type(y) then
                        return false, where .. ": number subtype "
                                .. math.type(x) .. " vs " .. math.type(y)
                      end
                      if x ~= y then
                        return false, where .. ": " .. tostring(x) .. " vs " .. tostring(y)
                      end
                      return true
                    end

                    local ok, why = same(fast, slow, "root")
                    return ok, why or ""
                    """.formatted(file));
            assertTrue(result.getArrayElement(0).asBoolean(), () -> result.getArrayElement(1).asString());
        }
        assertTrue(LuaDiagnostics.LITERAL_FAST_PATH_CHUNKS.get() > before,
                "tricky literal file should take the fast path");
    }

    @Test
    void malformedNumberAfterLiteralFallsBackToFullParser() throws IOException {
        Path file = tempDir.resolve("badnumber.lua");
        Files.writeString(file, "return {\n  bad = { 1..2 },\n" + fillerRows(20000) + "}\n");

        assertLargeFileIsRejected(file);
    }

    @Test
    void continueKeywordFallsBackToFullParser() throws IOException {
        Path file = tempDir.resolve("continue.lua");
        Files.writeString(file, "return {\n  continue = 1,\n" + fillerRows(20000) + "}\n");

        assertLargeFileIsRejected(file);
    }

    private void assertLargeFileIsRejected(Path file) {
        try (var context = newContextBuilder("lua").build()) {
            Value result = context.eval("lua", """
                    local ok, err = pcall(dofile, [[%s]])
                    return ok, err
                    """.formatted(file));
            assertFalse(result.getArrayElement(0).asBoolean());
            assertTrue(result.getArrayElement(1).asString().contains(file.getFileName().toString()));
        }
    }

    private static String trickyLiteralData() {
        StringBuilder sb = new StringBuilder(1_400_000);
        sb.append("#!/usr/bin/env lua\n");
        sb.append("-- short comment before the table\n");
        sb.append("return {\n");
        sb.append("  [1] = 'hash-one',\n");
        sb.append("  order = { [1] = 2, 1 },\n");
        sb.append("  nilhole = { nil, 'second', nil, 'fourth' },\n");
        sb.append("  bools = { true, false, [true] = 'T', [false] = 'F' },\n");
        sb.append("  nums = {\n");
        sb.append("    0, -0, 42, -42, 3.5, -3.5, .5, 1e3, 1E-3, 0x10, 0xFF, -0x2A,\n");
        sb.append("    0x1p4, 0x1.8p1, 0x.8p0, 0x1e2, 9223372036854775807,\n");
        sb.append("    9223372036854775808, -9223372036854775808, 0xFFFFFFFFFFFFFFFF,\n");
        sb.append("    0x7FFFFFFFFFFFFFFF, 1., 1.e2, 0x1P+3, 0x1p-2,\n");
        sb.append("  },\n");
        sb.append("  strs = {\n");
        sb.append("    'plain',\n");
        sb.append("    'single',\n");
        sb.append("    \"esc\\a\\b\\f\\n\\r\\t\\v\\\\\\\"\\'\\65\\x42\\u{43}\",\n");
        sb.append("    \"cont\\\r\nline\",\n");
        sb.append("    \"skip\\z\r\n       ws\",\n");
        sb.append("    [[long basic]],\n");
        sb.append("    [==[long with ]=] and ]] inside]==],\n");
        sb.append("    [=[\nline1\nline2]=],\n");
        sb.append("    \"high\\255\\0byte\",\n");
        sb.append("    \"\",\n");
        sb.append("  },\n");
        sb.append("  [ [[long key]] ] = 'long-key-value',\n");
        sb.append("  ['quoted key'] = 1,\n");
        sb.append("  name = { nested = { deeper = { value = 'deep' } } },\n");
        sb.append("  [2] = 'hash-two',\n");
        sb.append("  semis = { 1; 2; 3, },\n");
        sb.append("  trailing = { 1, 2, 3, },\n");
        sb.append("  --[==[ long comment\n  with ]=] inside\n  ]==]\n");
        sb.append("  afterComment = true,\n");

        sb.append("  bigString = [====[\n");
        for (int i = 0; i < 20000; i++) {
            sb.append("row").append(i);
            switch (i % 3) {
                case 0 -> sb.append("\r\n");
                case 1 -> sb.append('\n');
                default -> sb.append('\r');
            }
        }
        sb.append("]====],\n");

        sb.append("  --[==[\n");
        for (int i = 0; i < 1000; i++) {
            sb.append("  long comment line ").append(i).append('\n');
        }
        sb.append("  ]==]\n");

        String paddingLine = "--" + "x".repeat(96) + "\n";
        for (int i = 0; i < 11000; i++) {
            sb.append(paddingLine);
        }
        sb.append("}\n");
        return sb.toString();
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
