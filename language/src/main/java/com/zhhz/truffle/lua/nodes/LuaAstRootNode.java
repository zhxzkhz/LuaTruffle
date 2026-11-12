/*
 * Copyright (c) 2022, 2024, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.zhhz.truffle.lua.nodes;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.IndirectCallNode;
import com.oracle.truffle.api.source.SourceSection;
import com.oracle.truffle.api.strings.TruffleString;
import com.zhhz.truffle.lua.LuaLanguage;
import com.zhhz.truffle.lua.nodes.controlflow.LuaBlockNode;
import com.zhhz.truffle.lua.nodes.controlflow.LuaReturnException;
import com.zhhz.truffle.lua.runtime.LuaFunction;
import com.zhhz.truffle.lua.runtime.LuaLineHook;
import com.zhhz.truffle.lua.runtime.LuaMultiValue;
import com.zhhz.truffle.lua.runtime.LuaNil;
import com.zhhz.truffle.lua.runtime.LuaTailCallException;

public final class LuaAstRootNode extends LuaRootNode {

    @Child private LuaStatementNode bodyNode;

    private final TruffleString name;

    private final SourceSection sourceSection;

    /**
     * 是否为顶层入口（main chunk / dofile 等）。顶层 execute 自行处理尾调用循环，
     * 因为其外层没有 {@link LuaFunction.Execute} 的循环来捕获冒泡的
     * {@link LuaTailCallException}。非顶层函数（由 LuaFunction 调用）不在此捕获，
     * 让异常冒泡到 {@link LuaFunction.Execute} 的循环。
     */
    private final boolean topLevel;

    /**
     * 顶层尾调用重试缓存。构造期创建并 adopt，使尾调用循环本身可以参与编译，
     * 同时避免运行期编译代码里创建 Node（native image 会因此拒绝运行期编译）。
     */
    @Child private IndirectCallNode tailCallNode;

    public LuaAstRootNode(LuaLanguage language, FrameDescriptor frameDescriptor, LuaStatementNode bodyNode,
                          SourceSection sourceSection, TruffleString name) {
        this(language, frameDescriptor, bodyNode, sourceSection, name, false);
    }

    public LuaAstRootNode(LuaLanguage language, FrameDescriptor frameDescriptor, LuaStatementNode bodyNode,
                          SourceSection sourceSection, TruffleString name, boolean topLevel) {
        super(language, frameDescriptor, name);
        this.bodyNode = bodyNode;
        this.sourceSection = sourceSection;
        this.name = name;
        this.topLevel = topLevel;
        this.tailCallNode = topLevel ? insert(IndirectCallNode.create()) : null;
    }

    @Override
    public SourceSection getSourceSection() {
        return sourceSection;
    }

    public TruffleString getTSName() {
        return name;
    }

    /** 是否为顶层入口（main chunk / dofile / load 的 chunk）：其 {@code what} 为 "main"。 */
    public boolean isTopLevel() {
        return topLevel;
    }

    @Override
    protected boolean isInstrumentable() {
        return super.isInstrumentable();
    }

    @Override
    public Object execute(VirtualFrame frame) {
        com.zhhz.truffle.lua.runtime.LuaContext context = com.zhhz.truffle.lua.runtime.LuaContext.get(this);
        // 每次调用只解析一次当前 LuaThread：尾调用标记、调试帧入栈/出栈都复用它，
        // 避免在热路径上反复穿过 TruffleBoundary 查询 ThreadLocal。
        com.zhhz.truffle.lua.runtime.LuaThread thread = context != null ? context.currentThreadFast() : null;
        if (thread != null) {
            // 尾调用标记必须无条件消费：traceback 需要区分尾调用帧
            // （参考实现 CallInfo.istailcall），不能只在钩子活跃时记录。
            boolean tailEntry = thread.takePendingTailCall();
            context.enterLuaCall(this);
            thread.pushAstFrame(tailEntry);
            // 与参考实现一致：call 钩子在函数帧建立之后触发，
            // 因此钩子内 debug.getinfo(2) 看到的是被调用的函数（而不是调用点）。
            // 由尾调用进入时报告 "tail call"（ldo.c:callhook 检查前一条指令）。
            if (context.mayHaveActiveHooks()) {
                if (tailEntry) {
                    LuaLineHook.fireTailCall(context);
                } else {
                    LuaLineHook.fireCall(context);
                }
            }
        } else if (context != null) {
            context.enterLuaCall(this);
        }
        boolean tailExit = false;
        try {
            try {
                if (bodyNode instanceof LuaBlockNode block) {
                    Object directResult = block.executeVoidOrReturnDirect(frame);
                    if (directResult != null) {
                        return directResult;
                    }
                } else {
                    bodyNode.executeVoid(frame);
                }
            } catch (LuaReturnException e) {
                return e.getResult();
            } catch (LuaTailCallException e) {
                // 本函数的返回被尾调用取代：不再单独触发 return（参考实现复用 CallInfo），
                // 由链尾函数负责唯一一次 return。
                tailExit = true;
                if (topLevel) {
                    return doTailCall(e);
                }
                // 非顶层：让异常冒泡到调用本 CallTarget 的 LuaFunction.Execute 循环
                throw e;
            }
            // Lua 函数体正常结束且无 return：对 Lua 调用方意味着 0 个返回值；
            // 而 host 直接 eval 一个 chunk 时（调用参数为空），约定映射为 nil。
            if (topLevel && frame.getArguments().length == 0) {
                return LuaNil.SINGLETON;
            }
            return LuaMultiValue.EMPTY;
        } finally {
            if (thread != null) {
                // return 钩子在帧销毁之前触发，level 2 仍是将返回的函数。
                if (!tailExit && context.mayHaveActiveHooks()) {
                    LuaLineHook.fireReturn(context);
                }
                thread.popAstFrame();
                context.exitLuaCall();
            } else if (context != null) {
                context.exitLuaCall();
            }
        }
    }

    /**
     * 顶层尾调用重试循环：在固定 Java 栈深度下反复执行尾递归目标，直到正常返回。
     */
    private Object doTailCall(LuaTailCallException initial) {
        LuaTailCallException e = initial;
        while (true) {
            LuaFunction target = e.getFunction();
            CallTarget callTarget = target.getCallTarget();
            Object[] args = e.getArguments();
            Object[] frameArguments = new Object[args.length + 1];
            frameArguments[0] = target;
            System.arraycopy(args, 0, frameArguments, 1, args.length);

            com.zhhz.truffle.lua.runtime.LuaContext context =
                    com.zhhz.truffle.lua.runtime.LuaContext.get(this);
            // 无条件标记：目标帧需要知道自己是尾调用进入的（钩子事件与 traceback 标记共用）。
            if (context != null) {
                context.setPendingTailCall(true);
            }
            try {
                return tailCallNode.call(callTarget, frameArguments);
            } catch (LuaTailCallException next) {
                e = next;
            } finally {
                if (context != null) {
                    context.setPendingTailCall(false);
                }
            }
        }
    }

}
