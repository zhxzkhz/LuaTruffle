package com.zhhz.truffle.lua.nodes.expression;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.instrumentation.StandardTags;
import com.oracle.truffle.api.instrumentation.Tag;
import com.oracle.truffle.api.interop.ArityException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.interop.UnsupportedTypeException;
import com.oracle.truffle.api.nodes.ExplodeLoop;
import com.oracle.truffle.api.nodes.NodeInfo;
import com.oracle.truffle.api.nodes.UnexpectedResultException;
import com.oracle.truffle.api.strings.TruffleString;
import com.zhhz.truffle.lua.LuaException;
import com.zhhz.truffle.lua.nodes.LuaExpressionNode;
import com.zhhz.truffle.lua.nodes.access.LuaReadTableNode;
import com.zhhz.truffle.lua.nodes.util.LuaMetatableNode;
import com.zhhz.truffle.lua.nodes.util.LuaMetatableNodeGen;
import com.zhhz.truffle.lua.runtime.LuaFunction;
import com.zhhz.truffle.lua.runtime.LuaMetatables;
import com.zhhz.truffle.lua.runtime.LuaMultiValue;
import com.zhhz.truffle.lua.runtime.LuaTailCallException;
import com.zhhz.truffle.lua.runtime.LuaValue;


@NodeInfo(shortName = "invoke")
public final class LuaInvokeNode extends LuaExpressionNode {

    @Child private LuaExpressionNode functionNode;
    @Children private final LuaExpressionNode[] argumentNodes;
    @Child private InteropLibrary library;
    @Child private LuaMetatableNode metatableNode;
    @Child private LuaCallNode luaCallNode;

    /** 是否处于尾调用位置（由 LuaReturnNode 在解析期标记）。 */
    private boolean tailCall;

    public LuaInvokeNode(LuaExpressionNode functionNode, LuaExpressionNode[] argumentNodes) {
        this.functionNode = functionNode;
        if (functionNode == null){
            throw new RuntimeException("functionNode 为空");
        }
        this.argumentNodes = argumentNodes;
        this.library = InteropLibrary.getFactory().createDispatched(3);
        this.metatableNode = LuaMetatableNodeGen.create();
        this.luaCallNode = LuaCallNodeGen.create();
    }

    /** 标记此调用处于尾调用位置（return f(...)）。 */
    public void markTailCall() {
        this.tailCall = true;
    }

    @Override
    @ExplodeLoop
    public Object executeGeneric(VirtualFrame frame) {
        return LuaMultiValue.firstValue(executeMultiValue(frame));
    }

    @Override
    public long executeLong(VirtualFrame frame) throws UnexpectedResultException {
        Object result = executeGeneric(frame);
        if (result instanceof Long l) {
            return l;
        }
        throw new UnexpectedResultException(result);
    }

    @Override
    @ExplodeLoop
    public Object executeMultiValue(VirtualFrame frame) {

        Object functionValue = LuaMultiValue.firstValue(functionNode.executeGeneric(frame));
        Object callableReceiver = null;
        boolean instantiate = false;
        boolean notCallable = false;

        if (!library.isExecutable(functionValue)) {
            Object metamethod = metatableNode.lookup(functionValue, LuaMetatables.__CALL);
            if (metamethod == null || !library.isExecutable(metamethod)) {
                // import() 导入的宿主 Java 类：调用即实例化（Date() -> new Date(...)）
                if (library.isInstantiable(functionValue)) {
                    instantiate = true;
                } else {
                    // 标准 Lua 先求值全部实参，再到 CALL 指令处才报告函数不可调用；
                    // 因此这里只做标记，延迟到实参求值之后再抛错（保证报错点位与顺序一致）。
                    notCallable = true;
                }
            } else {
                callableReceiver = functionValue;
                functionValue = metamethod;
            }
        }



        // 2. 实参求值。尾调用负载与普通调用布局不同，分别处理以避免多一次复制。
        if (tailCall) {
            Object[] explicitArguments = evaluateArguments(frame);
            if (notCallable) {
                throw LuaException.runtimeError(getMessage(functionValue), this);
            }
            LuaFunction luaFunction = functionValue instanceof LuaFunction lf && isLuaRootCallTarget(lf)
                    ? lf : null;
            if (luaFunction != null) {
                throw new LuaTailCallException(luaFunction, withReceiver(callableReceiver, explicitArguments));
            }
            Object[] finalArguments = explicitArguments.length == 0 && callableReceiver == null
                    ? null
                    : withReceiver(callableReceiver, explicitArguments);
            return dispatchInteropCall(functionValue, finalArguments, instantiate);
        }

        // 普通调用：直接按被调 Lua 帧的约定一次构造 [function, receiver?, ...args]，
        // 实参就地写入；只有目标不是 Lua 函数时才剥掉函数槽复制一次。
        int argCount = this.argumentNodes.length;
        int offset = 1 + (callableReceiver == null ? 0 : 1);
        Object[] frameArguments = new Object[offset + argCount];
        frameArguments[0] = functionValue;
        if (callableReceiver != null) {
            frameArguments[1] = callableReceiver;
        }
        if (argCount != 0) {
            frameArguments = evaluateArgumentsInto(frame, frameArguments, offset);
        }

        if (notCallable) {
            throw LuaException.runtimeError(getMessage(functionValue), this);
        }

        // Lua 函数：直接走专用调用节点，省掉 InteropLibrary 分发。
        LuaFunction luaFunction = functionValue instanceof LuaFunction lf && isLuaRootCallTarget(lf)
                ? lf : null;
        if (luaFunction != null) {
            frameArguments[0] = luaFunction;
            return luaCallNode.execute(luaFunction, frameArguments);
        }
        // 内建（C 函数）：直连 BuiltinRootNode，跳过 interop 与一次数组复制。
        if (functionValue instanceof LuaFunction builtinFunction && isBuiltinRootCallTarget(builtinFunction)) {
            frameArguments[0] = builtinFunction;
            return luaCallNode.execute(builtinFunction, frameArguments);
        }

        Object[] finalArguments = null;
        if (frameArguments.length > 1) {
            finalArguments = new Object[frameArguments.length - 1];
            System.arraycopy(frameArguments, 1, finalArguments, 0, finalArguments.length);
        }
        return dispatchInteropCall(functionValue, finalArguments, instantiate);
    }

    /**
     * 求值实参并写入 {@code target} 的 {@code offset} 起始位置。
     *
     * <p>常见情况下最后一个实参只产生一个值，此时整次求值只使用调用方预分配的
     * {@code target}；只有最后一个实参展开为 0 个或多个值时，才按实际长度重新分配。
     * 前缀（{@code [0, offset)}，例如被调函数与接收者）在扩容时会被保留。
     */
    @ExplodeLoop
    private Object[] evaluateArgumentsInto(VirtualFrame frame, Object[] target, int offset) {
        int argCount = this.argumentNodes.length;
        for (int i = 0; i < argCount - 1; i++) {
            Object rawArg = this.argumentNodes[i].executeGeneric(frame);
            if (rawArg == null) {
                throw new RuntimeException("unexpected array or null return value");
            }
            target[offset + i] = LuaMultiValue.firstValue(rawArg);
        }
        // 最后一个参数可能返回多值。
        Object lastResult = this.argumentNodes[argCount - 1].executeMultiValue(frame);
        if (lastResult == null) {
            throw new RuntimeException("unexpected array or null return value");
        }
        int lastIndex = offset + argCount - 1;
        if (lastResult instanceof LuaMultiValue multiValue) {
            Object[] trailing = multiValue.values();
            if (trailing.length == 1) {
                target[lastIndex] = trailing[0];
                return target;
            }
            Object[] expanded = new Object[lastIndex + trailing.length];
            System.arraycopy(target, 0, expanded, 0, lastIndex);
            System.arraycopy(trailing, 0, expanded, lastIndex, trailing.length);
            return expanded;
        }
        target[lastIndex] = lastResult;
        return target;
    }

    @ExplodeLoop
    private Object[] evaluateArguments(VirtualFrame frame) {
        int argCount = this.argumentNodes.length;
        if (argCount == 0) {
            return LuaMultiValue.EMPTY_ARGUMENTS;
        }
        // 前 N-1 个参数长度固定为 1；最后一个参数通常也只产生一个值。
        // 先按 N 个槽分配一次，只有最后一个参数真的展开成 0/多个值时才重新分配，
        // 避免旧实现里 prefixArgs + collect 的二次分配。
        final Object[] arguments = new Object[argCount];
        for (int i = 0; i < argCount - 1; i++) {
            Object rawArg = this.argumentNodes[i].executeGeneric(frame);
            if (rawArg == null) {
                throw new RuntimeException("unexpected array or null return value");
            }
            arguments[i] = LuaMultiValue.firstValue(rawArg);
        }
        // 最后一个参数可能返回多值。
        Object lastResult = this.argumentNodes[argCount - 1].executeMultiValue(frame);
        if (lastResult == null) {
            throw new RuntimeException("unexpected array or null return value");
        }
        if (lastResult instanceof LuaMultiValue multiValue) {
            Object[] trailing = multiValue.values();
            if (trailing.length == 1) {
                arguments[argCount - 1] = trailing[0];
                return arguments;
            }
            Object[] expanded = new Object[argCount - 1 + trailing.length];
            System.arraycopy(arguments, 0, expanded, 0, argCount - 1);
            System.arraycopy(trailing, 0, expanded, argCount - 1, trailing.length);
            return expanded;
        }
        arguments[argCount - 1] = lastResult;
        return arguments;
    }

    private static Object[] withReceiver(Object receiver, Object[] arguments) {
        if (receiver == null) {
            return arguments;
        }
        Object[] result = new Object[arguments.length + 1];
        result[0] = receiver;
        System.arraycopy(arguments, 0, result, 1, arguments.length);
        return result;
    }

    /** 以 CallTarget 的根节点区分 Lua 函数与内建（C）函数。 */
    private static boolean isLuaRootCallTarget(LuaFunction function) {
        return function.getCallTarget() instanceof com.oracle.truffle.api.RootCallTarget rct
                && rct.getRootNode() instanceof com.zhhz.truffle.lua.nodes.LuaRootNode;
    }

    private static boolean isBuiltinRootCallTarget(LuaFunction function) {
        return function.getCallTarget() instanceof com.oracle.truffle.api.RootCallTarget rct
                && rct.getRootNode() instanceof com.zhhz.truffle.lua.builtins.BuiltinRootNode;
    }

    /**
     * 非 Lua 调用的派发（宿主可执行对象、实例化等）：走 InteropLibrary。
     * 内建函数已在上面直连，参数错误消息所需的调用点由 {@code LuaTypesUtil.activeCallSite()}
     * 在冷路径从栈上恢复。
     */
    private Object dispatchInteropCall(Object functionValue, Object[] finalArguments, boolean instantiate) {
        try {
            return instantiate
                    ? execInstantiate(functionValue, finalArguments)
                    : execReturn(functionValue, finalArguments);
        } catch (ArityException | UnsupportedTypeException | UnsupportedMessageException e) {
            throw LuaException.undefinedFunction(this, e);
        }
    }

    /** 宿主类实例化：interop 的 instantiate 消息（import 导入的 Java 类构造调用）。 */
    private Object execInstantiate(Object functionValue, Object[] finalArguments) throws UnsupportedMessageException, UnsupportedTypeException, ArityException {
        if (finalArguments == null) {
            return library.instantiate(functionValue);
        }
        return library.instantiate(functionValue, finalArguments);
    }

    private Object execReturn(Object functionValue,Object[] finalArguments) throws UnsupportedMessageException, UnsupportedTypeException, ArityException {
        Object result;
        if (finalArguments == null){
            result = library.execute(functionValue);
        } else {
            result = library.execute(functionValue, finalArguments);
        }

        return functionValue instanceof com.zhhz.truffle.lua.runtime.LuaValue
                ? result
                : com.zhhz.truffle.lua.nodes.util.LuaTypesUtil.normalizeHostValue(result);
    }

    @TruffleBoundary
    private String getMessage(Object functionValue) {
        return "attempt to call a "
                + com.zhhz.truffle.lua.nodes.util.LuaTypesUtil.getRuntimeTypeName(functionValue)
                + " value" + this.functionNode.getErrorSuffix();
    }

    @Override
    public boolean hasTag(Class<? extends Tag> tag) {
        if (tag == StandardTags.CallTag.class) {
            return true;
        }
        return super.hasTag(tag);
    }



    /** 调试信息：被调用函数的表达式节点（debug.getinfo 调用点分析）。 */
    public LuaExpressionNode getDebugFunctionNode() {
        return functionNode;
    }
}
