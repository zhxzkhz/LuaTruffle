package com.zhhz.truffle.lua.parser;

import org.antlr.v4.runtime.ANTLRErrorListener;
import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.CommonToken;
import org.antlr.v4.runtime.CommonTokenFactory;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenFactory;
import org.antlr.v4.runtime.TokenSource;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.misc.Pair;

/**
 * 手写 Lua 词法器，替代 ANTLR 生成的 {@link LuaLexer}。
 *
 * <p>ANTLR 词法器为每个 token 执行 ATN/LexerATNSimulator（并发 NFA 模拟 + DFA
 * 表驱动 + 大量虚调用与工厂层封装），在启动阶段（4500 文件全量 parseonly）词法
 * 占主要采样份额。本类直接在字节模型文本上扫描，输出与生成词法器逐 token 一致：
 * 类型/通道/位置/起始行列/文本（含隐藏通道 WS/NL/COMMENT/SHEBANG）、NUMBER 家族
 * 的贪心最长匹配与最近可接受态回退、错误事件消息（{@code token recognition
 * error at: '...'}，文本为 token 起点到失败点的双闭区间经 getErrorDisplay 转义）
 * 以及 {@code unfinished long comment} 事件。
 *
 * <p>行列语义复刻 {@link LuaLexerBase}：孤立 {@code \r} 补计行但列不清零、
 * {@code \r\n}/{@code \n\r} 配对计一、注释体手动消费非换行不推进列、长短字符串
 * 后按标准 Lua 逻辑换行数重算行列等。错误事件后按 ANTLR {@code recover} 消费
 * 一个字符（经 LexerATNSimulator.consume 的行列簿记）继续扫描；生成词法器在
 * 首个错误即被解析器终止，错误后的具体轨迹不影响最终结果。
 */
public final class LuaFastLexer implements TokenSource {

    private final String text;
    private final int length;
    private final LuaCharStream input;
    private final Pair<TokenSource, CharStream> sourcePair;

    private ANTLRErrorListener errorListener;
    private int index;
    private int line = 1;
    private int col;
    private boolean hitEOF;

    public LuaFastLexer(String text) {
        this.text = text;
        this.length = text.length();
        this.input = new LuaCharStream(this);
        this.sourcePair = new Pair<>(this, this.input);
    }

    /**
     * 设置唯一的词法错误监听器（ANTLR {@code removeErrorListeners} +
     * {@code addErrorListener} 的等价物）。传 null 关闭错误事件（对应
     * {@code compile(String)} 移除全部监听器的行为）。
     */
    public void setErrorListener(ANTLRErrorListener listener) {
        this.errorListener = listener;
    }

    private static final TokenFactory<?> FACTORY = CommonTokenFactory.DEFAULT;

    @Override
    public TokenFactory<?> getTokenFactory() {
        return FACTORY;
    }

    @Override
    public void setTokenFactory(TokenFactory<?> factory) {
        // 与 ANTLR 默认一致：不接受外部替换（本项目从不调用 setTokenFactory）
    }

    @Override
    public Token nextToken() {
        if (hitEOF) {
            return emitEOF();
        }
        while (true) {
            int start = index;
            int startLine = line;
            int startCol = col;
            Token t = scan();
            if (t != null) {
                if (index >= length) {
                    hitEOF = true;
                }
                return t;
            }
            // 错误事件已发出；按 Lexer.recover 复刻：LA(1)!=EOF 时经模拟器簿记消费 1 字符。
            recover();
        }
    }

    private void recover() {
        if (index < length) {
            char c = text.charAt(index);
            index++;
            if (c == '\n') {
                line++;
                col = 0;
            } else {
                col++;
            }
        }
    }

    private Token emitEOF() {
        CommonToken t = new CommonToken(sourcePair, Token.EOF, Token.DEFAULT_CHANNEL, index, index - 1);
        t.setLine(line);
        t.setCharPositionInLine(col);
        t.setText("<EOF>");
        return t;
    }

    private CommonToken makeToken(int type, int channel, int start, int stop, int startLine, int startCol) {
        CommonToken t = new CommonToken(sourcePair, type, channel, start, stop);
        t.setLine(startLine);
        t.setCharPositionInLine(startCol);
        return t;
    }

    /**
     * 复刻 ANTLR notifyListeners：文本 = getText(tokenStart..input.index()) 双闭区间
     * （包含 killer，EOF 时截到 size-1），行/列为 token 起始行列；经 getErrorDisplay
     * 逐字符转义（\n→\\n、\r→\\r、\t→\\t，其余原样）。recognizer 传 null：
     * 下游监听器（SllErrorListener/BailoutErrorListener）不依赖非 Parser 的 recognizer。
     */
    private void fireRecognitionError(int start, int startLine, int startCol, int stop) {
        if (errorListener == null) {
            return;
        }
        int last = stop < length ? stop : length - 1;
        StringBuilder body = new StringBuilder();
        for (int i = start; i <= last && i < length; i++) {
            if (i >= start) {
                escapeChar(text.charAt(i), body);
            }
        }
        errorListener.syntaxError(null, null, startLine, startCol,
                "token recognition error at: '" + body + '\'', null);
    }

    private static void escapeChar(char c, StringBuilder sb) {
        switch (c) {
            case '\n' -> sb.append("\\n");
            case '\r' -> sb.append("\\r");
            case '\t' -> sb.append("\\t");
            default -> sb.append(c);
        }
    }

    @Override
    public String getSourceName() {
        return "<unknown>";
    }

    @Override
    public int getLine() {
        return line;
    }

    @Override
    public int getCharPositionInLine() {
        return col;
    }

    @Override
    public CharStream getInputStream() {
        return input;
    }

    /**
     * 轻量 CharStream：仅作 CommonToken 懒求值文本与 {@code textOf} 的载体；
     * getText 复刻 CodePointCharStream 的截断语义（stop>=size 截到 size-1）。
     */
    private static final class LuaCharStream implements CharStream {
        private final LuaFastLexer owner;

        LuaCharStream(LuaFastLexer owner) {
            this.owner = owner;
        }

        @Override
        public String getText(Interval interval) {
            String text = owner.text;
            int n = text.length();
            int start = interval.a;
            if (start >= n) {
                return "";
            }
            int stop = Math.min(interval.b, n - 1);
            if (start > stop) {
                return "";
            }
            return text.substring(start, stop + 1);
        }

        @Override
        public void consume() {
            owner.recover();
        }

        @Override
        public int LA(int i) {
            int p = owner.index;
            if (i == 1) {
                return p < owner.length ? owner.text.charAt(p) : Token.EOF;
            }
            p = i > 0 ? p + i - 1 : p + i;
            return (p >= 0 && p < owner.length) ? owner.text.charAt(p) : Token.EOF;
        }

        @Override
        public int mark() {
            return 0;
        }

        @Override
        public void release(int marker) {
        }

        @Override
        public int index() {
            return owner.index;
        }

        @Override
        public void seek(int position) {
            owner.index = position;
        }

        @Override
        public int size() {
            return owner.length;
        }

        @Override
        public String getSourceName() {
            return "<unknown>";
        }

        @Override
        public String toString() {
            return owner.text;
        }
    }

    // ---- 扫描主体 ----
    //
    // 复刻 LexerATNSimulator 的逐字符簿记：路径内每匹配一个字符
    // advance() 一次（'\n' → 行+1列=0，其余含 '\r' → 列+1）；
    // 数值族先纯前瞻后提交实现最近可接受态回退。

    /**
     * 从当前位置匹配一个 token；失败发出错误事件并返回 null（nextToken 负责恢复）。
     */
    private Token scan() {
        int start = index;
        int startLine = line;
        int startCol = col;
        if (start >= length) {
            hitEOF = true;
            return emitEOF();
        }
        char c = text.charAt(start);
        switch (c) {
            case ' ', '\t', '\u000B', '\u000C':
                return scanWs(start, startLine, startCol);
            case '\r', '\n':
                return scanNl(start, startLine, startCol);
            case '"':
                return scanString(true, start, startLine, startCol);
            case '\'':
                return scanString(false, start, startLine, startCol);
            case '[':
                return scanLongStringOrOb(start, startLine, startCol);
            case '#':
                return scanShebangOrPound(start, startLine, startCol);
            default:
                break;
        }
        if (isNameStart(c)) {
            return scanName(start, startLine, startCol);
        }
        if (c >= '0' && c <= '9') {
            return scanNumber(start, startLine, startCol);
        }
        switch (c) {
            case ';': return scanPlain(LuaLexer.SEMI, start, startLine, startCol);
            case ',': return scanPlain(LuaLexer.COMMA, start, startLine, startCol);
            case '(': return scanPlain(LuaLexer.OP, start, startLine, startCol);
            case ')': return scanPlain(LuaLexer.CP, start, startLine, startCol);
            case '{': return scanPlain(LuaLexer.OCU, start, startLine, startCol);
            case '}': return scanPlain(LuaLexer.CCU, start, startLine, startCol);
            case ']': return scanPlain(LuaLexer.CB, start, startLine, startCol);
            case '&': return scanPlain(LuaLexer.AMP, start, startLine, startCol);
            case '|': return scanPlain(LuaLexer.PIPE, start, startLine, startCol);
            case '^': return scanPlain(LuaLexer.CARET, start, startLine, startCol);
            case '%': return scanPlain(LuaLexer.PER, start, startLine, startCol);
            case '+': return scanPlain(LuaLexer.PLUS, start, startLine, startCol);
            case '*': return scanPlain(LuaLexer.STAR, start, startLine, startCol);
            case '=':
                return two(start, startLine, startCol, '=', LuaLexer.EE, LuaLexer.EQ);
            case '~':
                return two(start, startLine, startCol, '=', LuaLexer.SQEQ, LuaLexer.SQUIG);
            case '<':
                return three(start, startLine, startCol, '<', '=', LuaLexer.LL, LuaLexer.LE, LuaLexer.LT);
            case '>':
                return three(start, startLine, startCol, '>', '=', LuaLexer.GG, LuaLexer.GE, LuaLexer.GT);
            case ':':
                return two(start, startLine, startCol, ':', LuaLexer.CC, LuaLexer.COL);
            case '/':
                return two(start, startLine, startCol, '/', LuaLexer.SS, LuaLexer.SLASH);
            case '-':
                if (peekAt(start + 1) == '-') {
                    return scanComment(start, startLine, startCol);
                }
                return scanPlain(LuaLexer.MINUS, start, startLine, startCol);
            case '.':
                return scanDot(start, startLine, startCol);
            default:
                fireRecognitionError(start, startLine, startCol, index);
                return null;
        }
    }

    private static boolean isNameStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isNamePart(char c) {
        return isNameStart(c) || (c >= '0' && c <= '9');
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isHexDigit(char c) {
        return isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    /** 尝试内推进一个已匹配字符（LexerATNSimulator 簿记）。 */
    private void advance(char c) {
        index++;
        if (c == '\n') {
            line++;
            col = 0;
        } else {
            col++;
        }
    }

    private char charAt(int p) {
        return p < length ? text.charAt(p) : '\u0000';
    }

    private char peekAt(int p) {
        return p < length ? text.charAt(p) : '\u0000';
    }

    private Token scanPlain(int type, int start, int startLine, int startCol) {
        advance(text.charAt(start));
        return makeToken(type, Token.DEFAULT_CHANNEL, start, start, startLine, startCol);
    }

    /** 可选二字符 token：second 命中取 longType，否则单字符。 */
    private Token two(int start, int startLine, int startCol, char second, int longType, int shortType) {
        if (peekAt(start + 1) == second) {
            advance(text.charAt(start));
            advance(second);
            return makeToken(longType, Token.DEFAULT_CHANNEL, start, start + 1, startLine, startCol);
        }
        return scanPlain(shortType, start, startLine, startCol);
    }

    private Token three(int start, int startLine, int startCol, char c2, char c3,
                        int llType, int leType, int ltType) {
        char nxt = peekAt(start + 1);
        if (nxt == c2) {
            advance(text.charAt(start));
            advance(c2);
            return makeToken(llType, Token.DEFAULT_CHANNEL, start, start + 1, startLine, startCol);
        }
        if (nxt == c3) {
            advance(text.charAt(start));
            advance(c3);
            return makeToken(leType, Token.DEFAULT_CHANNEL, start, start + 1, startLine, startCol);
        }
        return scanPlain(ltType, start, startLine, startCol);
    }

    private Token scanWs(int start, int startLine, int startCol) {
        int p = start;
        while (p < length) {
            char w = text.charAt(p);
            if (w == ' ' || w == '\t' || w == '\u000B' || w == '\u000C') {
                advance(w);
                p++;
            } else {
                break;
            }
        }
        return makeToken(LuaLexer.WS, 1, start, p - 1, startLine, startCol);
    }

    private Token scanNl(int start, int startLine, int startCol) {
        char c = text.charAt(start);
        advance(c);
        if (c == '\r' && peekAt(index) == '\n') {
            advance('\n');
            return makeToken(LuaLexer.NL, 2, start, start + 1, startLine, startCol);
        }
        if (c == '\r') {
            // 孤立 '\r'：ANTLR 只按模拟器推进列；标准 Lua 的补计行由
            // AdjustNewlineLine 实现——prev=='\n'（含 '\n\r' 配对）不补计，
            // start==0 时无 prev 字符照样补计。
            if (start == 0 || text.charAt(start - 1) != '\n') {
                line++;
            }
        }
        return makeToken(LuaLexer.NL, 2, start, start, startLine, startCol);
    }

    private Token scanName(int start, int startLine, int startCol) {
        int p = start;
        advance(text.charAt(p));
        p++;
        while (p < length) {
            char n = text.charAt(p);
            if (isNamePart(n)) {
                advance(n);
                p++;
            } else {
                break;
            }
        }
        int type = keywordType(start, p - start);
        if (type == 0) {
            type = LuaLexer.NAME;
        }
        return makeToken(type, Token.DEFAULT_CHANNEL, start, p - 1, startLine, startCol);
    }

    private int keywordType(int start, int len) {
        String t = text;
        switch (t.charAt(start)) {
            case 'b':
                return len == 5 && t.regionMatches(start, "break", 0, 5) ? LuaLexer.BREAK : 0;
            case 'g':
                return len == 4 && t.regionMatches(start, "goto", 0, 4) ? LuaLexer.GOTO : 0;
            case 'd':
                return len == 2 && t.charAt(start + 1) == 'o' ? LuaLexer.DO : 0;
            case 'e':
                if (len == 3 && t.regionMatches(start, "end", 0, 3)) return LuaLexer.END;
                if (len == 4 && t.regionMatches(start, "else", 0, 4)) return LuaLexer.ELSE;
                if (len == 6 && t.regionMatches(start, "elseif", 0, 6)) return LuaLexer.ELSEIF;
                return 0;
            case 'w':
                return len == 5 && t.regionMatches(start, "while", 0, 5) ? LuaLexer.WHILE : 0;
            case 'r':
                if (len == 6 && t.regionMatches(start, "repeat", 0, 6)) return LuaLexer.REPEAT;
                if (len == 6 && t.regionMatches(start, "return", 0, 6)) return LuaLexer.RETURN;
                return 0;
            case 'u':
                return len == 5 && t.regionMatches(start, "until", 0, 5) ? LuaLexer.UNTIL : 0;
            case 'i':
                if (len == 2) {
                    char c = t.charAt(start + 1);
                    if (c == 'f') return LuaLexer.IF;
                    if (c == 'n') return LuaLexer.IN;
                }
                return 0;
            case 't':
                if (len == 4) {
                    char c = t.charAt(start + 1);
                    if (c == 'h' && t.regionMatches(start, "then", 0, 4)) return LuaLexer.THEN;
                    if (c == 'r' && t.regionMatches(start, "true", 0, 4)) return LuaLexer.TRUE;
                }
                return 0;
            case 'f':
                if (len == 3 && t.regionMatches(start, "for", 0, 3)) return LuaLexer.FOR;
                if (len == 5 && t.regionMatches(start, "false", 0, 5)) return LuaLexer.FALSE;
                if (len == 8 && t.regionMatches(start, "function", 0, 8)) return LuaLexer.FUNCTION;
                return 0;
            case 'l':
                return len == 5 && t.regionMatches(start, "local", 0, 5) ? LuaLexer.LOCAL : 0;
            case 'n':
                if (len == 3) {
                    char c1 = t.charAt(start + 1);
                    char c2 = t.charAt(start + 2);
                    if (c1 == 'o' && c2 == 't') return LuaLexer.NOT;
                    if (c1 == 'i' && c2 == 'l') return LuaLexer.NIL;
                }
                return 0;
            case 'a':
                return len == 3 && t.regionMatches(start, "and", 0, 3) ? LuaLexer.AND : 0;
            case 'o':
                return len == 2 && t.charAt(start + 1) == 'r' ? LuaLexer.OR : 0;
            case 'c':
                return len == 8 && t.regionMatches(start, "continue", 0, 8) ? LuaLexer.CONTINUE : 0;
            default:
                return 0;
        }
    }

    // ---- NUMBER 家族 ----
    //
    // 四个规则（INT/HEX/FLOAT/HEX_FLOAT）同时出发、贪心最长匹配优先，
    // 同长度按声明顺序（不可能出现的平局由 INT<HEX<FLOAT<HEX_FLOAT 仲裁）。
    // 纯前瞻计算各规则最长完成点，取最大者提交（accept() 的 seek 回退语义）；
    // 无可完成（数字/点起始必有 INT/DOT 接受，故不会发生）时不发事件。

    /** 数值族专用前瞻，不修改词法器状态。 */
    private record NumMatch(int end, int type) {
    }

    private NumMatch longer(NumMatch cur, NumMatch cand) {
        if (cand == null) {
            return cur;
        }
        if (cur == null || cand.end > cur.end) {
            return cand;
        }
        return cur;
    }

    private Token scanNumber(int start, int startLine, int startCol) {
        NumMatch best = longer(
                tryInt(start),
                longer(tryHex(start),
                        longer(tryFloat(start), tryHexFloat(start))));
        int end = best.end();
        for (int p = start; p < end; p++) {
            advance(text.charAt(p));
        }
        return makeToken(best.type(), Token.DEFAULT_CHANNEL, start, end - 1, startLine, startCol);
    }

    private NumMatch num(int end, int type) {
        return new NumMatch(end, type);
    }

    private NumMatch tryInt(int p) {
        int e = digitsRun(p);
        return e > p ? num(e, LuaLexer.INT) : null;
    }

    private NumMatch tryHex(int p) {
        if (charAt(p) != '0') {
            return null;
        }
        char x = peekAt(p + 1);
        if (x != 'x' && x != 'X') {
            return null;
        }
        int e = hexRun(p + 2);
        return e > p + 2 ? num(e, LuaLexer.HEX) : null;
    }

    /** [eE][+-]?[0-9]+ 从 q 开始的可延续长度（成功返回新终点，失败返回 -1）。 */
    private int decimalExponent(int q) {
        char e = peekAt(q);
        if (e != 'e' && e != 'E') {
            return -1;
        }
        int r = q + 1;
        char sign = peekAt(r);
        if (sign == '+' || sign == '-') {
            r++;
        }
        int d = digitsRun(r);
        return d > r ? d : -1;
    }

    /** [pP][+-]?[0-9]+ 从 q 开始（HEX_FLOAT 的指数）。 */
    private int hexExponent(int q) {
        char e = peekAt(q);
        if (e != 'p' && e != 'P') {
            return -1;
        }
        int r = q + 1;
        char sign = peekAt(r);
        if (sign == '+' || sign == '-') {
            r++;
        }
        int d = digitsRun(r);
        return d > r ? d : -1;
    }

    private NumMatch tryFloat(int p) {
        NumMatch best = null;
        // FLOAT: Digit+ '.' Digit* ExponentPart?
        int dA = digitsRun(p);
        if (dA > p && peekAt(dA) == '.') {
            int e0 = digitsRun(dA + 1); // Digit* 可为空
            int e1 = decimalExponent(e0);
            best = longer(best, num(e1 >= 0 ? e1 : e0, LuaLexer.FLOAT));
        }
        // FLOAT: '.' Digit+ ExponentPart?
        if (peekAt(p) == '.') {
            int d = digitsRun(p + 1);
            if (d > p + 1) {
                int e1 = decimalExponent(d);
                best = longer(best, num(e1 >= 0 ? e1 : d, LuaLexer.FLOAT));
            }
        }
        // FLOAT: Digit+ ExponentPart
        if (dA > p) {
            int e = decimalExponent(dA);
            if (e >= 0) {
                best = longer(best, num(e, LuaLexer.FLOAT));
            }
        }
        return best;
    }

    private NumMatch tryHexFloat(int p) {
        if (charAt(p) != '0') {
            return null;
        }
        char x = peekAt(p + 1);
        if (x != 'x' && x != 'X') {
            return null;
        }
        NumMatch best = null;
        int hFront = hexRun(p + 2);
        // HEX_FLOAT: HexDigit+ '.' HexDigit* HexExponentPart?
        if (hFront > p + 2 && peekAt(hFront) == '.') {
            int hBack = hexRun(hFront + 1);
            int e1 = hexExponent(hBack);
            best = longer(best, num(e1 >= 0 ? e1 : hBack, LuaLexer.HEX_FLOAT));
        }
        // HEX_FLOAT: '.' HexDigit+ HexExponentPart?
        if (peekAt(p + 2) == '.') {
            int h = hexRun(p + 3);
            if (h > p + 3) {
                int e1 = hexExponent(h);
                best = longer(best, num(e1 >= 0 ? e1 : h, LuaLexer.HEX_FLOAT));
            }
        }
        // HEX_FLOAT: HexDigit+ HexExponentPart
        if (hFront > p + 2) {
            int e = hexExponent(hFront);
            if (e >= 0) {
                best = longer(best, num(e, LuaLexer.HEX_FLOAT));
            }
        }
        return best;
    }

    private int digitsRun(int p) {
        int e = p;
        while (e < length && isDigit(text.charAt(e))) {
            e++;
        }
        return e;
    }

    private int hexRun(int p) {
        int e = p;
        while (e < length && isHexDigit(text.charAt(e))) {
            e++;
        }
        return e;
    }

    // ---- 字符串 ----

    /**
     * 短字符串（NORMALSTRING/CHARSTRING）：体内不得出现裸 \r/\n（killer），
     * 转义序列复刻 EscapeSequence；接受后按 AdjustShortStringLine 重算行列
     * （仅当存在逻辑换行；否则保留模拟器计数）。
     */
    private Token scanString(boolean doubleQuoted, int start, int startLine, int startCol) {
        char quote = doubleQuoted ? '"' : '\'';
        advance(text.charAt(start));
        while (index < length) {
            char c = text.charAt(index);
            if (c == quote) {
                advance(c);
                Token t = makeToken(doubleQuoted ? LuaLexer.NORMALSTRING : LuaLexer.CHARSTRING,
                        Token.DEFAULT_CHANNEL, start, index - 1, startLine, startCol);
                adjustShortStringLine(start, startLine);
                return t;
            }
            if (c == '\\') {
                advance(c);
                if (!scanEscape(start, startLine, startCol)) {
                    return null;
                }
                continue;
            }
            if (c == '\r' || c == '\n') {
                // 裸换行未闭合：killer 即该换行（事件区间含之且不被消费）。
                fireRecognitionError(start, startLine, startCol, index);
                return null;
            }
            advance(c);
        }
        // 消费到输入末尾仍未闭合：killer 为 EOF，事件区间截到 size-1。
        fireRecognitionError(start, startLine, startCol, length);
        return null;
    }

    /**
     * 消费 '\ 后的转义序列余下部分。返回 false 表示致命失败
     * （killer 位于失败点且未被消费，事件已发出）。
     */
    private boolean scanEscape(int start, int startLine, int startCol) {
        if (index >= length) {
            fireRecognitionError(start, startLine, startCol, index);
            return false;
        }
        char d = text.charAt(index);
        switch (d) {
            case 'a', 'b', 'f', 'n', 'r', 't', 'v', '"', '\'', '|', '$', '#', '\\':
                advance(d);
                return true;
            case 'z': // \z [ \t\u000B\u000C\r\n]*
                advance(d);
                while (index < length) {
                    char w = text.charAt(index);
                    if (w == ' ' || w == '\t' || w == '\u000B' || w == '\u000C' || w == '\r' || w == '\n') {
                        advance(w);
                    } else {
                        break;
                    }
                }
                return true;
            case '\r':
                advance(d);
                if (peekAt(index) == '\n') {
                    advance('\n');
                }
                return true;
            case '\n':
                advance(d);
                if (peekAt(index) == '\r') {
                    advance('\r');
                }
                return true;
            case 'x': {
                advance(d);
                char h1 = peekAt(index);
                if (!isHexDigit(h1)) {
                    fireRecognitionError(start, startLine, startCol, index);
                    return false;
                }
                advance(h1);
                char h2 = peekAt(index);
                if (!isHexDigit(h2)) {
                    fireRecognitionError(start, startLine, startCol, index);
                    return false;
                }
                advance(h2);
                return true;
            }
            case 'u': {
                advance('u');
                if (peekAt(index) != '{') {
                    fireRecognitionError(start, startLine, startCol, index);
                    return false;
                }
                advance('{');
                boolean any = false;
                while (index < length && isHexDigit(text.charAt(index))) {
                    advance(text.charAt(index));
                    any = true;
                }
                if (!any || peekAt(index) != '}') {
                    fireRecognitionError(start, startLine, startCol, index);
                    return false;
                }
                advance('}');
                return true;
            }
            default: {
                if (isDigit(d)) {
                    // DecimalEscape '\\'<[0-2]>ddd | \dd | \d（贪心级联；路径差异不影响消费结果）
                    advance(d);
                    if (isDigit(peekAt(index))) {
                        advance(text.charAt(index));
                        if (d >= '0' && d <= '2' && isDigit(peekAt(index))) {
                            advance(text.charAt(index));
                        }
                    }
                    return true;
                }
                fireRecognitionError(start, startLine, startCol, index);
                return false;
            }
        }
    }

    /** AdjustShortStringLine：log&gt;0 时 line = 起始行 + 逻辑换行数、col = 0。 */
    private void adjustShortStringLine(int tokenStart, int tokenStartLine) {
        int logical = logicalNewlines(tokenStart, index);
        if (logical > 0) {
            line = tokenStartLine + logical;
            col = 0;
        }
    }

    /** 标准 Lua 逻辑换行计数：\r\n 与 \n\r 配对各计一，孤立 \r/\n 各计一。 */
    private int logicalNewlines(int from, int to) {
        int logical = 0;
        for (int i = from; i < to; i++) {
            char c = text.charAt(i);
            if (c == '\r') {
                if (i + 1 < to && text.charAt(i + 1) == '\n') {
                    i++;
                }
                logical++;
            } else if (c == '\n') {
                if (i + 1 < to && text.charAt(i + 1) == '\r') {
                    i++;
                }
                logical++;
            }
        }
        return logical;
    }

    private Token scanDot(int start, int startLine, int startCol) {
        if (peekAt(start + 1) == '.') {
            advance(text.charAt(start));
            advance('.');
            if (peekAt(index) == '.') {
                advance('.');
                return makeToken(LuaLexer.DDD, Token.DEFAULT_CHANNEL, start, start + 2, startLine, startCol);
            }
            return makeToken(LuaLexer.DD, Token.DEFAULT_CHANNEL, start, start + 1, startLine, startCol);
        }
        if (isDigit(peekAt(start + 1))) {
            return scanNumber(start, startLine, startCol);
        }
        return scanPlain(LuaLexer.DOT, start, startLine, startCol);
    }

    // ---- 长字符串 / 注释 / SHEBANG ----

    /**
     * LONGSTRING：按 NESTED_STR 惰性语义（与标准 Lua 长括号一致）扫描 =
     * 与闭合回环；与预期闭合不符时仍未闭合则回落 OB（与生成词法器一致，
     * 不报"unfinished long string"——那是解析器 detectUnfinishedLongBracket 的工作）。
     * 接受后按 AdjustLongStringLine 无条件重算 line = 起始行 + 逻辑换行、col = 0。
     */
    private Token scanLongStringOrOb(int start, int startLine, int startCol) {
        int sep = 0;
        while (peekAt(start + 1 + sep) == '=') {
            sep++;
        }
        if (charAt(start + 1 + sep) == '[') {
            int body = start + 2 + sep;
            for (int j = body; j < length; j++) {
                if (text.charAt(j) != ']') {
                    continue;
                }
                int trailEnd = j + 1 + sep;
                if (trailEnd >= length) {
                    continue;
                }
                boolean ok = true;
                for (int k = j + 1; k < trailEnd; k++) {
                    if (text.charAt(k) != '=') {
                        ok = false;
                        break;
                    }
                }
                if (ok && text.charAt(trailEnd) == ']') {
                    for (int p = start; p <= trailEnd; p++) {
                        advance(text.charAt(p));
                    }
                    Token t = makeToken(LuaLexer.LONGSTRING, Token.DEFAULT_CHANNEL,
                            start, trailEnd, startLine, startCol);
                    line = startLine + logicalNewlines(start, trailEnd + 1);
                    col = 0;
                    return t;
                }
            }
        }
        return scanPlain(LuaLexer.OB, start, startLine, startCol);
    }

    /**
     * COMMENT：'--' 经模拟器消费（列+2），其余体由 HandleComment 手动消费
     * （consumeChar：\r\n/\n\r 配对计一，孤立 \r/\n 各计一；非换行不推进列）。
     * '[=^n[' 开启长括号注释体，缺失闭合报 unfinished long comment
     * （事件行列为 '--' 起始处）。
     */
    private Token scanComment(int start, int startLine, int startCol) {
        advance(text.charAt(start));
        advance('-');
        if (peekAt(index) == '[') {
            int sep = skipSep();
            if (sep >= 2) {
                readLongString(sep, startLine, startCol);
                return makeToken(LuaLexer.COMMENT, 1, start, index - 1, startLine, startCol);
            }
        }
        while (index < length) {
            char la = text.charAt(index);
            if (la == '\n' || la == '\r') {
                break;
            }
            manualConsume();
        }
        return makeToken(LuaLexer.COMMENT, 1, start, index - 1, startLine, startCol);
    }

    /** HandleComment 的手动逐字符消费（skip_sep/read_long_string 共用）。 */
    private void manualConsume() {
        char c = text.charAt(index);
        index++;
        if (c == '\r') {
            if (peekAt(index) == '\n') {
                index++;
            }
            line++;
            col = 0;
        } else if (c == '\n') {
            if (peekAt(index) == '\r') {
                index++;
            }
            line++;
            col = 0;
        }
        // 非换行字符不推进列（LuaLexerBase.consumeChar 的怪癖）
    }

    /**
     * skip_sep：消费首个字符（'[' 或 ']'），统计 '=' 数；随后若仍为
     * 同字符则 +2（视为层级分隔完成），否则无 '=' 记 1、有 '=' 记 0。
     */
    private int skipSep() {
        int count = 0;
        char s = text.charAt(index);
        manualConsume();
        while (index < length && text.charAt(index) == '=') {
            manualConsume();
            count++;
        }
        if (peekAt(index) == s) {
            count += 2;
        } else if (count == 0) {
            count = 1;
        } else {
            count = 0;
        }
        return count;
    }

    private void readLongString(int sep, int eventLine, int eventCol) {
        boolean done = false;
        manualConsume(); // 层级 '['
        while (!done) {
            if (index >= length) {
                done = true;
                if (errorListener != null) {
                    errorListener.syntaxError(null, null, eventLine, eventCol,
                            "unfinished long comment", null);
                }
                break;
            }
            switch (text.charAt(index)) {
                case ']' -> {
                    if (skipSep() == sep) {
                        manualConsume();
                        done = true;
                    }
                }
                default -> manualConsume();
            }
        }
    }

    /**
     * SHEBANG 谓词 IsLine1Col0：在消费 '#' 后求值，cs.index()==1 且 LA(1)=='!'。
     * 其余情况回落 POUND。shebang 体止于 \r/\n/\u0085（单行字符语义）。
     */
    private Token scanShebangOrPound(int start, int startLine, int startCol) {
        advance(text.charAt(start));
        if (index == 1 && peekAt(index) == '!') {
            advance('!');
            while (index < length) {
                char c = text.charAt(index);
                if (c == '\n' || c == '\r' || c == '\u0085' || c == '\u2028' || c == '\u2029') {
                    break;
                }
                advance(c);
            }
            return makeToken(LuaLexer.SHEBANG, 1, start, index - 1, startLine, startCol);
        }
        return makeToken(LuaLexer.POUND, Token.DEFAULT_CHANNEL, start, start, startLine, startCol);
    }
}
