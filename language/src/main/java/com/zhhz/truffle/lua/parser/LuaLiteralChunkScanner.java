package com.zhhz.truffle.lua.parser;

import com.oracle.truffle.api.strings.TruffleString;
import com.zhhz.truffle.lua.nodes.expression.literals.LuaTableLiteralNode;
import com.zhhz.truffle.lua.runtime.LuaNil;
import org.antlr.v4.runtime.CommonToken;
import org.antlr.v4.runtime.Token;

/**
 * 大型字面量数据表的专用扫描器。
 *
 * <p>快速路径只需要识别 Lua 的一个极小子集：{@code return { ... }}，字段为
 * 字面量标量（数字/字符串/布尔/nil）或嵌套 table。完整 ANTLR 词法器为每个
 * 字符运行 ATN 模拟器，在这类 80MB+ 数据文件上占启动时间的三分之一以上；
 * 这里用一段线性扫描替代，遇到任何超出子集的语法立即抛出 {@link Bailout}，
 * 由调用方回退到完整解析器。
 *
 * <p>字符串转义、长字符串换行规范化和数字语义直接复用 {@link LuaNodeParser}
 * 的现有实现，保证与完整解析器逐字节一致。扫描器只负责确定 token 边界，
 * 不做任何求值。
 */
final class LuaLiteralChunkScanner {

    /** 快速路径允许的最大嵌套层数；超过后交给完整解析器报告 C levels 错误。 */
    private static final int MAX_DEPTH = 200;

    /** 扫描结果：紧凑 table 数据，以及 {@code return} token 的位置信息。 */
    record Result(LuaTableLiteralNode.TableData data, int returnStart, int returnLine) {
    }

    /** 扫描器内部的控制流异常；不会暴露给调用方。 */
    static final class Bailout extends RuntimeException {
        Bailout() {
            super(null, null, false, false);
        }
    }

    private static final Bailout BAILOUT = new Bailout();

    private final LuaNodeParser owner;
    private final String text;
    private final int length;
    private int pos;
    private int line = 1;
    private int lineStart;

    /**
     * 复用的 token，仅用于把字符串的源码位置传给 {@link LuaNodeParser#unescapeLuaString}。
     * 快速路径会先校验转义序列，正常情况下该 token 不会被读取。
     */
    private final CommonToken token = new CommonToken(Token.INVALID_TYPE);

    LuaLiteralChunkScanner(LuaNodeParser owner, String text) {
        this.owner = owner;
        this.text = text;
        this.length = text.length();
    }

    /**
     * 扫描整个 chunk。不匹配 {@code return { ... }} 子集时抛出 {@link Bailout}。
     */
    Result scan() {
        skipTrivia();
        int returnStart = pos;
        if (!consumeKeyword("return")) {
            throw BAILOUT;
        }
        int returnLine = line;
        skipTrivia();
        LuaTableLiteralNode.TableData data = parseTable(0);
        skipTrivia();
        if (consume(';')) {
            skipTrivia();
        }
        if (pos != length) {
            throw BAILOUT;
        }
        return new Result(data, returnStart, returnLine);
    }

    /**
     * 扫描一个 table 构造器。调用时调用方已跳过空白且当前位置在 {@code {}}，
     * 返回时已消费右花括号。
     */
    private LuaTableLiteralNode.TableData parseTable(int depth) {
        if (depth > MAX_DEPTH) {
            throw BAILOUT;
        }
        expect('{');
        LuaTableLiteralNode.TableData data = new LuaTableLiteralNode.TableData();
        skipTrivia();
        if (consume('}')) {
            return data;
        }

        while (true) {
            // 循环顶不重复 skipTrivia：进入循环前的空白已由首字段前的
            // skipTrivia 或分隔符后的处理跳过。
            char c = current();
            if (c == '[' && !isLongStringStart()) {
                // [key] = value
                pos++;
                Object key = parseValue(depth + 1);
                expectAfterTrivia(']');
                expectAfterTrivia('=');
                if (key == LuaNil.SINGLETON) {
                    // 标准 Lua 在运行期报 "table index is nil"，交给完整解析器保持错误一致。
                    throw BAILOUT;
                }
                data.addHash(key, parseValue(depth + 1));
            } else if (isNameStart(c)) {
                int nameStart = pos;
                int nameEnd = readName();
                if (matches(nameStart, nameEnd, "nil")) {
                    data.addArray(LuaNil.SINGLETON);
                } else if (matches(nameStart, nameEnd, "true")) {
                    data.addArray(Boolean.TRUE);
                } else if (matches(nameStart, nameEnd, "false")) {
                    data.addArray(Boolean.FALSE);
                } else if (isKeyword(nameStart, nameEnd)) {
                    // 保留字不能作为字段名；完整解析器会给出准确的语法错误。
                    throw BAILOUT;
                } else {
                    // NAME = value 等价于 ["NAME"] = value
                    expectAfterTrivia('=');
                    TruffleString key = owner.asTruffleString(nameStart, nameEnd - 1);
                    data.addHash(key, parseValue(depth + 1));
                }
            } else {
                // 列表式字段：空白已跳过，直接扫描值。
                data.addArray(parseValueAfterTrivia(depth + 1));
            }

            // 字段结束：值后紧跟 '}' / ',' / ';' 的紧凑写法直接比较，省去一次 skipTrivia。
            if (pos < length && (c = text.charAt(pos)) == '}') {
                return data;
            }
            if (pos < length && (c == ',' || c == ';')) {
                pos++;
            } else {
                skipTrivia();
                if (consume('}')) {
                    return data;
                }
                if (!consume(',') && !consume(';')) {
                    throw BAILOUT;
                }
            }
            // 分隔符后：紧跟 '}'（末尾多余分隔符）时也免一次 skipTrivia；
            // 否则跳过空白，进入下一轮循环（循环顶不再重复跳过）。
            if (pos < length && text.charAt(pos) == '}') {
                // 允许末尾多余的分隔符
                return data;
            }
            skipTrivia();
            if (consume('}')) {
                return data;
            }
        }
    }

    /**
     * 扫描一个字面量表达式。只接受本快速路径支持的标量、嵌套 table 与一元负号。
     */
    private Object parseValue(int depth) {
        if (pos < length) {
            char c = text.charAt(pos);
            // 与 skipTrivia 的判断一致：非空白、非注释即视为值已就绪
            // （'#' 仅在 pos==0 时是 shebang，这里 pos 必大于 0）。
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n' && c != '\u000B' && c != '\u000C'
                    && (c != '-' || pos + 1 >= length || text.charAt(pos + 1) != '-')) {
                return parseValueAfterTrivia(depth);
            }
        }
        skipTrivia();
        return parseValueAfterTrivia(depth);
    }

    /**
     * 与 {@link #parseValue} 相同，但要求调用时已跳过空白。
     */
    private Object parseValueAfterTrivia(int depth) {
        char c = current();
        if (c == '{') {
            return parseTable(depth);
        }
        if (c == '"' || c == '\'') {
            return parseShortString(c);
        }
        if (c == '[') {
            if (!isLongStringStart()) {
                throw BAILOUT;
            }
            return parseLongString();
        }
        if (c == '-') {
            pos++;
            skipTrivia();
            if (!isNumberStart()) {
                // -变量、-字符串等交给完整解析器（运行期错误也要保持一致）。
                throw BAILOUT;
            }
            return LuaNodeParser.negateLiteralNumber(parseNumber());
        }
        if (isNumberStart()) {
            return parseNumber();
        }
        if (isNameStart(c)) {
            int start = pos;
            int end = readName();
            if (matches(start, end, "nil")) {
                return LuaNil.SINGLETON;
            }
            if (matches(start, end, "true")) {
                return Boolean.TRUE;
            }
            if (matches(start, end, "false")) {
                return Boolean.FALSE;
            }
            // 变量、函数调用等：回退完整解析器。
            throw BAILOUT;
        }
        throw BAILOUT;
    }

    /**
     * 扫描一个数字 token，并复用完整解析器的数字语义（十进制溢出回退浮点、
     * 十六进制整数按 64 位环绕等）。
     */
    private Object parseNumber() {
        int start = pos;
        if (isHexPrefix()) {
            pos += 2;
            int digitsBefore = consumeHexDigits();
            if (pos < length && text.charAt(pos) == '.') {
                pos++;
                int digitsAfter = consumeHexDigits();
                if (digitsBefore == 0 && digitsAfter == 0) {
                    throw BAILOUT;
                }
            }
            consumeExponent('p', 'P');
        } else if (isDigit(text.charAt(pos))) {
            consumeDecimalDigits();
            if (pos < length && text.charAt(pos) == '.') {
                pos++;
                consumeDecimalDigits();
            }
            consumeExponent('e', 'E');
        } else {
            // .5
            pos++;
            consumeDecimalDigits();
            consumeExponent('e', 'E');
        }
        // 数字 token 必须在此结束。紧随其后的名字字符或 '.' 会被完整词法器切成
        // 另一个 token（`1..2`、`123e` 等），这类源码不是合法的字面量表，回退。
        if (pos < length) {
            char next = text.charAt(pos);
            if (isNameChar(next) || next == '.') {
                throw BAILOUT;
            }
        }
        try {
            return LuaNodeParser.literalNumberValue(text, start, pos - 1);
        } catch (NumberFormatException e) {
            throw BAILOUT;
        }
    }

    private boolean consumeExponent(char lower, char upper) {
        if (pos >= length) {
            return false;
        }
        char c = text.charAt(pos);
        if (c != lower && c != upper) {
            return false;
        }
        int save = pos;
        pos++;
        if (pos < length && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) {
            pos++;
        }
        if (pos < length && isDigit(text.charAt(pos))) {
            consumeDecimalDigits();
            return true;
        }
        // 不是合法的指数部分（例如 1e 中的 e）：留给下一个 token，由完整解析器报错。
        pos = save;
        return false;
    }

    private boolean isHexPrefix() {
        return pos + 2 < length && text.charAt(pos) == '0'
                && (text.charAt(pos + 1) == 'x' || text.charAt(pos + 1) == 'X')
                && (isHexDigit(text.charAt(pos + 2))
                || (text.charAt(pos + 2) == '.' && pos + 3 < length && isHexDigit(text.charAt(pos + 3))));
    }

    private boolean isNumberStart() {
        if (pos >= length) {
            return false;
        }
        char c = text.charAt(pos);
        return isDigit(c) || (c == '.' && pos + 1 < length && isDigit(text.charAt(pos + 1)));
    }

    private int consumeDecimalDigits() {
        int start = pos;
        while (pos < length && isDigit(text.charAt(pos))) {
            pos++;
        }
        return pos - start;
    }

    private int consumeHexDigits() {
        int start = pos;
        while (pos < length && isHexDigit(text.charAt(pos))) {
            pos++;
        }
        return pos - start;
    }

    /**
     * 扫描短字符串。转义序列按 {@code LuaLexer.g4} 的 EscapeSequence 规则严格校验，
     * 任何词法错误都回退完整解析器；值本身交给 {@link LuaNodeParser#unescapeLuaString}。
     */
    private TruffleString parseShortString(char quote) {
        int start = pos;
        int startLine = line;
        int startCharPosition = start - lineStart;
        pos++;
        boolean hasEscape = false;
        while (true) {
            if (pos >= length) {
                throw BAILOUT;
            }
            char c = text.charAt(pos);
            if (c == quote) {
                pos++;
                break;
            }
            if (c == '\\') {
                hasEscape = true;
                parseEscape();
                continue;
            }
            if (c == '\r' || c == '\n') {
                // 短字符串不允许原始换行。
                throw BAILOUT;
            }
            pos++;
        }

        if (!hasEscape) {
            // 常见情况：纯文本字符串直接引用源文本切片，无需复制或逐字节解码。
            return owner.asTruffleString(start + 1, pos - 2);
        }

        String raw = text.substring(start, pos);
        token.setLine(startLine);
        token.setCharPositionInLine(startCharPosition);
        token.setText(raw);
        token.setStartIndex(start);
        token.setStopIndex(pos - 1);
        try {
            return owner.unescapeLuaString(raw.substring(1, raw.length() - 1), token);
        } catch (LuaParseError e) {
            // 扫描器校验与完整解析器不一致时，交给完整解析器给出准确错误。
            throw BAILOUT;
        }
    }

    private void parseEscape() {
        pos++; // '\\'
        if (pos >= length) {
            throw BAILOUT;
        }
        char c = text.charAt(pos);
        switch (c) {
            case 'a', 'b', 'f', 'n', 'r', 't', 'v', '\\', '"', '\'', '|', '$', '#' -> pos++;
            case 'z' -> {
                pos++;
                while (pos < length && isLuaWhitespace(text.charAt(pos))) {
                    if (text.charAt(pos) == '\r' || text.charAt(pos) == '\n') {
                        consumeNewline();
                    } else {
                        pos++;
                    }
                }
            }
            case '\r', '\n' -> consumeNewline();
            case 'x' -> {
                pos++;
                if (pos + 1 >= length || !isHexDigit(text.charAt(pos)) || !isHexDigit(text.charAt(pos + 1))) {
                    throw BAILOUT;
                }
                pos += 2;
            }
            case 'u' -> parseUtfEscape();
            default -> {
                if (isDigit(c)) {
                    parseDecimalEscape(c);
                } else {
                    throw BAILOUT;
                }
            }
        }
    }

    private void parseUtfEscape() {
        pos++; // 'u'
        if (pos >= length || text.charAt(pos) != '{') {
            throw BAILOUT;
        }
        pos++;
        int digits = 0;
        long value = 0;
        while (pos < length && text.charAt(pos) != '}') {
            int digit = hexDigit(text.charAt(pos));
            if (digit < 0) {
                throw BAILOUT;
            }
            value = value * 16 + digit;
            if (value > 0x7FFFFFFFL) {
                // 标准 Lua 在数字累积处报 "UTF-8 value too large"；交给完整解析器。
                throw BAILOUT;
            }
            digits++;
            pos++;
        }
        if (digits == 0 || pos >= length) {
            throw BAILOUT;
        }
        pos++; // '}'
    }

    private void parseDecimalEscape(char first) {
        int value;
        if (first <= '2' && pos + 2 < length
                && isDigit(text.charAt(pos + 1)) && isDigit(text.charAt(pos + 2))) {
            value = (first - '0') * 100 + (text.charAt(pos + 1) - '0') * 10 + (text.charAt(pos + 2) - '0');
            pos += 3;
        } else {
            value = first - '0';
            pos++;
            if (pos < length && isDigit(text.charAt(pos))) {
                value = value * 10 + (text.charAt(pos) - '0');
                pos++;
            }
        }
        if (value > 255) {
            // "decimal escape too large"：交给完整解析器。
            throw BAILOUT;
        }
    }

    /**
     * 扫描长字符串（{@code [[...]]} / {@code [==[...]==]}），内容规范化复用完整解析器。
     */
    private TruffleString parseLongString() {
        int start = pos;
        int equalsCount = longBracketEqualsCount();
        pos += equalsCount + 2;
        while (pos < length) {
            char c = text.charAt(pos);
            if (c == ']' && matchesLongClose(pos, equalsCount)) {
                pos += equalsCount + 2;
                return LuaNodeParser.parseLuaLongString(text.substring(start, pos));
            }
            if (c == '\r' || c == '\n') {
                consumeNewline();
            } else {
                pos++;
            }
        }
        // 未闭合的长字符串：完整解析器负责报错。
        throw BAILOUT;
    }

    /** 当前位置是 '['，判断它是否开启一个长括号（而非 table key 的 '['）。 */
    private boolean isLongStringStart() {
        if (pos >= length || text.charAt(pos) != '[') {
            return false;
        }
        int i = pos + 1;
        while (i < length && text.charAt(i) == '=') {
            i++;
        }
        return i < length && text.charAt(i) == '[';
    }

    private int longBracketEqualsCount() {
        int i = pos + 1;
        while (i < length && text.charAt(i) == '=') {
            i++;
        }
        return i - pos - 1;
    }

    private boolean matchesLongClose(int index, int equalsCount) {
        if (index + equalsCount + 1 >= length || text.charAt(index) != ']') {
            return false;
        }
        for (int i = 0; i < equalsCount; i++) {
            if (text.charAt(index + 1 + i) != '=') {
                return false;
            }
        }
        return text.charAt(index + equalsCount + 1) == ']';
    }

    private void skipTrivia() {
        // 空白扫描是大文件的主要开销：用局部变量承载 pos，
        // 避免循环体内逐字符读写实例字段（JIT 无法把实例字段跨
        // consumeNewline/skipComment 调用提升到寄存器）。
        String t = text;
        int n = length;
        int p = pos;
        while (p < n) {
            char c = t.charAt(p);
            if (c == ' ' || c == '\t' || c == '\u000B' || c == '\u000C') {
                p++;
            } else if (c == '\r' || c == '\n') {
                pos = p;
                consumeNewline();
                p = pos;
            } else if (c == '-' && p + 1 < n && t.charAt(p + 1) == '-') {
                pos = p;
                skipComment();
                p = pos;
            } else if (c == '#' && p == 0) {
                // 与 LuaLexer 的 SHEBANG 一致：文件首字符 '#' 后的整行被忽略。
                while (p < n && t.charAt(p) != '\r' && t.charAt(p) != '\n') {
                    p++;
                }
            } else {
                pos = p;
                return;
            }
        }
        pos = p;
    }

    private void skipComment() {
        pos += 2;
        if (pos < length && text.charAt(pos) == '[') {
            int equalsCount = longBracketEqualsCount();
            if (pos + equalsCount + 1 < length && text.charAt(pos + equalsCount + 1) == '[') {
                // 长注释
                pos += equalsCount + 2;
                while (pos < length) {
                    char c = text.charAt(pos);
                    if (c == ']' && matchesLongClose(pos, equalsCount)) {
                        pos += equalsCount + 2;
                        return;
                    }
                    if (c == '\r' || c == '\n') {
                        consumeNewline();
                    } else {
                        pos++;
                    }
                }
                // 未闭合的长注释：完整解析器负责报错。
                throw BAILOUT;
            }
        }
        // 短注释：到行尾（换行由 skipTrivia 继续处理）
        while (pos < length && text.charAt(pos) != '\r' && text.charAt(pos) != '\n') {
            pos++;
        }
    }

    private void consumeNewline() {
        char c = text.charAt(pos++);
        if (pos < length) {
            char next = text.charAt(pos);
            if ((c == '\r' && next == '\n') || (c == '\n' && next == '\r')) {
                pos++;
            }
        }
        line++;
        lineStart = pos;
    }

    private boolean consumeKeyword(String keyword) {
        if (pos + keyword.length() > length || !text.startsWith(keyword, pos)) {
            return false;
        }
        int end = pos + keyword.length();
        if (end < length && isNameChar(text.charAt(end))) {
            return false;
        }
        pos = end;
        return true;
    }

    private int readName() {
        // 与 skipTrivia 相同：局部变量承载 pos，名字字符扫描免读写实例字段。
        String t = text;
        int n = length;
        int p = pos + 1;
        while (p < n) {
            char c = t.charAt(p);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || (c >= '0' && c <= '9')) {
                p++;
            } else {
                break;
            }
        }
        pos = p;
        return p;
    }

    private boolean isKeyword(int start, int end) {
        return switch (end - start) {
            case 2 -> matches(start, end, "do") || matches(start, end, "if")
                    || matches(start, end, "in") || matches(start, end, "or");
            case 3 -> matches(start, end, "and") || matches(start, end, "end")
                    || matches(start, end, "for") || matches(start, end, "nil")
                    || matches(start, end, "not");
            case 4 -> matches(start, end, "else") || matches(start, end, "goto")
                    || matches(start, end, "then") || matches(start, end, "true");
            case 5 -> matches(start, end, "break") || matches(start, end, "false")
                    || matches(start, end, "local") || matches(start, end, "until")
                    || matches(start, end, "while");
            case 6 -> matches(start, end, "elseif") || matches(start, end, "repeat")
                    || matches(start, end, "return");
            case 8 -> matches(start, end, "function") || matches(start, end, "continue");
            default -> false;
        };
    }

    private boolean matches(int start, int end, String keyword) {
        return end - start == keyword.length() && text.regionMatches(start, keyword, 0, keyword.length());
    }

    private boolean consume(char expected) {
        if (pos < length && text.charAt(pos) == expected) {
            pos++;
            return true;
        }
        return false;
    }

    /**
     * 等价于 {@code skipTrivia(); expect(expected);}，但字符紧跟在前时直接
     * 比较，省去一次 skipTrivia 调用（紧凑数据表的常见形态）。
     */
    private void expectAfterTrivia(char expected) {
        if (pos < length && text.charAt(pos) == expected) {
            pos++;
        } else {
            skipTrivia();
            expect(expected);
        }
    }

    private void expect(char expected) {
        if (!consume(expected)) {
            throw BAILOUT;
        }
    }

    private char current() {
        if (pos >= length) {
            throw BAILOUT;
        }
        return text.charAt(pos);
    }

    private static boolean isNameStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isNameChar(char c) {
        return isNameStart(c) || isDigit(c);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isHexDigit(char c) {
        return hexDigit(c) >= 0;
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    private static boolean isLuaWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == '\u000B';
    }
}
