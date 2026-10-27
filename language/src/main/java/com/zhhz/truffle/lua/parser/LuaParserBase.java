package com.zhhz.truffle.lua.parser;

import org.antlr.v4.runtime.BufferedTokenStream;
import org.antlr.v4.runtime.Parser;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStream;

import java.util.ArrayDeque;
import java.util.Deque;

public abstract class LuaParserBase extends Parser
{
    /** LUAI_MAXCCALLS（llimits.h）。 */
    private static final int MAX_CCALLS = 200;

    /** 标准 Lua 的 MAXREGS 检查里，函数调用的实参个数上限。 */
    private static final int MAX_ARGS = 249;

    /**
     * 解析期记录、整次解析成功后才报告的硬限制错误。推迟到解析成功后再抛，
     * 可以保证源码里的语法错误优先于这些限制错误被报告（与旧实现的顺序一致）。
     */
    private Token limitToken;
    private int limitLength = 1;
    private String limitMessage;

    /**
     * 解析期的 C 调用深度，复刻标准 Lua 的 {@code enterlevel}/{@code leavelevel}：
     * {@code statement} 与 {@code subexpr} 各计一层。ANTLR 对左递归规则（{@code exp}）
     * 用循环消除左结合链，因此只有在右操作数/一元操作数/嵌套子结构处才会再次进入
     * {@code exp}，与标准 Lua 的递归形态一致。初始为 1（对应 {@code luaY_parser} 的一次 enterlevel）。
     */
    private int cLevel = 1;

    /** 左递归规则进入时压栈的规则号，供 {@code unrollRecursionContexts} 配对出栈。 */
    private final Deque<Integer> recursionRules = new ArrayDeque<>();

    protected LuaParserBase(TokenStream input) {
        super(input);
    }

    /** 超过 LUAI_MAXCCALLS 时抛出，由 {@code parseLuaImpl} 转换为 LuaParseError。 */
    public static final class CLimitReached extends RuntimeException {
        public final transient Token token;

        CLimitReached(Token token) {
            this.token = token;
        }
    }

    @Override
    public void enterRule(ParserRuleContext localctx, int state, int ruleIndex) {
        super.enterRule(localctx, state, ruleIndex);
        if (ruleIndex == LuaParser.RULE_stat || ruleIndex == LuaParser.RULE_retstat) {
            enterLevel(localctx);
        }
    }

    @Override
    public void exitRule() {
        int ruleIndex = _ctx.getRuleIndex();
        // 旧实现（LuaParserLimits）在解析完成后再次遍历整棵 CST 只为了这两个检查。
        // 这里在规则退出时直接判断：语法错误仍由解析器先抛出，限制错误只记录，
        // 由 LuaBaseParser.parseLuaImpl 在整次解析成功后再报告。
        if (ruleIndex == LuaParser.RULE_stat) {
            if (_ctx instanceof LuaParser.StatAssignContext assign) {
                int nvars = assign.varlist().var().size();
                if (nvars + cLevel > MAX_CCALLS) {
                    recordLimit(assign, "too many C levels (limit is " + MAX_CCALLS + ") in main function");
                }
            }
        } else if (ruleIndex == LuaParser.RULE_args && _ctx instanceof LuaParser.ArgsParenContext args) {
            if (args.explist() != null && args.explist().exp().size() >= MAX_ARGS) {
                recordLimit(args, "function or expression too complex");
            }
        }
        super.exitRule();
        if (ruleIndex == LuaParser.RULE_stat || ruleIndex == LuaParser.RULE_retstat) {
            cLevel--;
        }
    }

    private void recordLimit(ParserRuleContext ctx, String message) {
        if (limitMessage != null) {
            return;
        }
        Token start = ctx.getStart();
        Token stop = ctx.getStop();
        limitToken = start;
        limitLength = start != null && stop != null ? stop.getStopIndex() - start.getStartIndex() + 1 : 1;
        limitMessage = message;
    }

    /** 解析期记录到的限制错误 token；没有则为 {@code null}。 */
    Token limitToken() {
        return limitToken;
    }

    /** 限制错误对应的源码长度。 */
    int limitLength() {
        return limitLength;
    }

    /** 限制错误消息（不含 chunk 前缀）；没有则为 {@code null}。 */
    String limitMessage() {
        return limitMessage;
    }

    @Override
    public void enterRecursionRule(ParserRuleContext localctx, int state, int ruleIndex, int precedence) {
        super.enterRecursionRule(localctx, state, ruleIndex, precedence);
        recursionRules.push(ruleIndex);
        if (ruleIndex == LuaParser.RULE_exp) {
            enterLevel(localctx);
        }
    }

    @Override
    public void unrollRecursionContexts(ParserRuleContext parentctx) {
        Integer ruleIndex = recursionRules.isEmpty() ? null : recursionRules.pop();
        super.unrollRecursionContexts(parentctx);
        if (ruleIndex != null && ruleIndex == LuaParser.RULE_exp) {
            cLevel--;
        }
    }

    private void enterLevel(ParserRuleContext ctx) {
        if (++cLevel > MAX_CCALLS) {
            throw new CLimitReached(ctx.getStart());
        }
    }

    public boolean IsFunctionCall()
    {
        BufferedTokenStream stream = (BufferedTokenStream)_input;
        var la = stream.LT(1);
        if (la.getType() != LuaLexer.NAME) return false;
        la = stream.LT(2);
        return la.getType() != LuaLexer.OP;
    }
}
