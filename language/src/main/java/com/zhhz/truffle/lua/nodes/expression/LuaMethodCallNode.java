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
import com.oracle.truffle.api.strings.TruffleString;
import com.zhhz.truffle.lua.LuaException;
import com.zhhz.truffle.lua.nodes.LuaExpressionNode;
import com.zhhz.truffle.lua.nodes.access.LuaReadTableNode;
import com.zhhz.truffle.lua.runtime.LuaFunction;
import com.zhhz.truffle.lua.runtime.LuaMultiValue;
import com.zhhz.truffle.lua.runtime.LuaNil;
import com.zhhz.truffle.lua.runtime.LuaTable;
import com.zhhz.truffle.lua.runtime.LuaTailCallException;
import com.zhhz.truffle.lua.runtime.LuaValue;

@NodeInfo(shortName = "method_call")
public final class LuaMethodCallNode extends LuaExpressionNode {

    @Child private LuaExpressionNode receiverNode;
    @Child private LuaExpressionNode methodKeyNode;
    @Children private final LuaExpressionNode[] argumentNodes;
    @Child private InteropLibrary library;
    @Child private LuaCallNode luaCallNode;

    /** 是否处于尾调用位置（由 LuaReturnNode 在解析期标记）。 */
    private boolean tailCall;

    // 方法查找的 1 项内联缓存：绝大多数调用点的 (类表, 方法名) 恒定，
    // 命中即可跳过类表的哈希查找；类表增删键时按结构版本失效。
    private LuaTable cachedClassTable;
    private TruffleString cachedMethodName;
    private int cachedClassModCount;
    private Object cachedMethodValue;

    public LuaMethodCallNode(LuaExpressionNode receiverNode, LuaExpressionNode methodKeyNode, LuaExpressionNode[] argumentNodes) {
        this.receiverNode = receiverNode;
        this.methodKeyNode = methodKeyNode;
        this.argumentNodes = argumentNodes;
        this.library = InteropLibrary.getFactory().createDispatched(3);
        this.luaCallNode = LuaCallNodeGen.create();
    }

    /** 标记此调用处于尾调用位置（return obj:method(...)）。 */
    public void markTailCall() {
        this.tailCall = true;
    }

    private Object unpackResult(Object result) {
        return LuaMultiValue.firstValue(result);
    }

    private void clearMethodCache() {
        cachedClassTable = null;
        cachedMethodName = null;
        cachedMethodValue = null;
    }

    @Override
    public Object executeGeneric(VirtualFrame frame) {
        return LuaMultiValue.firstValue(executeMultiValue(frame));
    }

    @Override
    public Object executeMultiValue(VirtualFrame frame) {
        Object receiverValue = receiverNode.executeGeneric(frame);

        Object methodKey = methodKeyNode.executeGeneric(frame);

        // 宿主对象：按 interop 约定调用成员方法（成员函数已绑定接收者，不能再补 self）。
        if (!(receiverValue instanceof LuaValue) && receiverValue instanceof com.oracle.truffle.api.interop.TruffleObject) {
            return dispatchHostCall(receiverValue, methodKey, evaluateArguments(frame));
        }

        int explicitArgCount = this.argumentNodes.length;
        // 数组布局直接采用被调 Lua 帧的约定 [function, receiver, ...args]：
        // 先给方法查找结果预留 [0]，接收者放在 [1]，实参从 [2] 开始写入。
        // 旧实现需要“显式实参数组 + 接收者数组 + 尾调用/interop 复制”，
        // 这里非尾调用路径只分配一次，并让 Lua 调用点直接复用该数组。
        Object[] arguments;
        int argOffset;
        if (tailCall) {
            // 尾调用负载不含函数对象：[receiver, ...args]。
            arguments = new Object[explicitArgCount + 1];
            arguments[0] = receiverValue;
            argOffset = 1;
        } else {
            arguments = new Object[explicitArgCount + 2];
            arguments[1] = receiverValue;
            argOffset = 2;
        }
        if (explicitArgCount != 0) {
            arguments = evaluateArgumentsInto(frame, arguments, argOffset);
        }

        // 方法查找发生在实参求值之后（与标准 Lua 的 SELF 指令顺序一致）。
        // 快路径：实例表没有同名键时直接查缓存的 __index 类表，省掉两次哈希查找；
        // 解析不了（实例覆盖、__index 是函数、更深的链等）再回退完整路径。
        Object functionValue;
        if (receiverValue instanceof LuaTable table && methodKey instanceof TruffleString name) {
            Object indexTable = table.getMethodIndexTable(name);
            if (indexTable instanceof LuaTable classTable) {
                int mod = classTable.getHashModCount();
                Object value;
                if (cachedClassTable == classTable && cachedMethodName == name && cachedClassModCount == mod) {
                    value = cachedMethodValue;
                } else {
                    value = classTable.rawget(name);
                    if (value != LuaNil.SINGLETON) {
                        cachedClassTable = classTable;
                        cachedMethodName = name;
                        cachedClassModCount = mod;
                        cachedMethodValue = value;
                    } else {
                        clearMethodCache();
                    }
                }
                if (value != LuaNil.SINGLETON) {
                    functionValue = value;
                } else {
                    // 类表只有原始查找；方法可能来自类表的元表链，交给完整读取。
                    functionValue = unpackResult(LuaReadTableNode.readUncached(this, receiverValue, methodKey, receiverNode.getErrorSuffix()));
                }
            } else if (indexTable == LuaNil.SINGLETON) {
                clearMethodCache();
                functionValue = LuaNil.SINGLETON;
            } else {
                clearMethodCache();
                functionValue = unpackResult(LuaReadTableNode.readUncached(this, receiverValue, methodKey, receiverNode.getErrorSuffix()));
            }
        } else {
            clearMethodCache();
            functionValue = unpackResult(LuaReadTableNode.readUncached(this, receiverValue, methodKey, receiverNode.getErrorSuffix()));
        }

        // Lua 函数：直接走专用调用节点，省掉 InteropLibrary 分发与一次额外的数组复制。
        // 所有 LuaFunction 都通过 interop 报告 isExecutable() == true，因此这里可以
        // 先按种类派发，只有非 LuaFunction 才需要查询 interop。
        if (functionValue instanceof LuaFunction luaFunction) {
            int kind = luaFunction.getCallTargetKind();
            if (kind == LuaFunction.CALL_TARGET_LUA) {
                if (tailCall) {
                    throw new LuaTailCallException(luaFunction, arguments);
                }
                arguments[0] = luaFunction;
                return luaCallNode.execute(luaFunction, arguments);
            }
            // 内建（C 函数）：非尾调用同样可以直连其 BuiltinRootNode，跳过 interop 与
            // LuaFunction.invoke 的数组复制；尾调用仍走原路径（C 函数不做 TCO）。
            if (!tailCall && kind == LuaFunction.CALL_TARGET_BUILTIN) {
                arguments[0] = luaFunction;
                return luaCallNode.execute(luaFunction, arguments);
            }
        } else if (!library.isExecutable(functionValue)) {
            String message = getMessage(functionValue);
            throw LuaException.runtimeError(message, this);
        }

        if (tailCall) {
            return dispatchCall(functionValue, arguments);
        }
        // 非 Lua 目标：interop 需要不含预留函数槽的 [receiver, ...args]。
        Object[] callArguments = new Object[arguments.length - 1];
        System.arraycopy(arguments, 1, callArguments, 0, callArguments.length);
        return dispatchCall(functionValue, callArguments);
    }

    /** 使用 {@link LuaFunction} 构造期缓存的 CallTarget 种类，避免每次调用重新检查根节点。 */
    private static boolean isLuaRootCallTarget(LuaFunction function) {
        return function.getCallTargetKind() == LuaFunction.CALL_TARGET_LUA;
    }

    @ExplodeLoop
    private Object[] evaluateArguments(VirtualFrame frame) {
        int explicitArgCount = this.argumentNodes.length;
        if (explicitArgCount == 0) {
            return LuaMultiValue.EMPTY_ARGUMENTS;
        }
        return evaluateArgumentsInto(frame, new Object[explicitArgCount], 0);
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
        int explicitArgCount = this.argumentNodes.length;
        for (int i = 0; i < explicitArgCount - 1; i++) {
            Object rawArg = this.argumentNodes[i].executeGeneric(frame);
            if (rawArg == null) {
                throw LuaException.create("unexpected multi-return or nil in method call argument", this);
            }
            target[offset + i] = LuaMultiValue.firstValue(rawArg);
        }

        Object lastResult = this.argumentNodes[explicitArgCount - 1].executeMultiValue(frame);
        if (lastResult == null) {
            throw LuaException.create("unexpected multi-return or nil in method call argument", this);
        }
        int lastIndex = offset + explicitArgCount - 1;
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

    private Object dispatchHostCall(Object receiver, Object methodKey, Object[] arguments) {
        String member;
        try {
            member = com.zhhz.truffle.lua.nodes.util.LuaToMemberNodeGen.getUncached().execute(this, methodKey);
        } catch (com.oracle.truffle.api.interop.UnknownIdentifierException e) {
            throw LuaException.undefinedProperty(this, methodKey);
        }
        try {
            return com.zhhz.truffle.lua.nodes.util.LuaTypesUtil.normalizeHostValue(
                    library.invokeMember(receiver, member, arguments));
        } catch (ArityException | UnsupportedTypeException | UnsupportedMessageException
                | com.oracle.truffle.api.interop.UnknownIdentifierException e) {
            throw LuaException.undefinedFunction(this, e);
        }
    }

    /**
     * 派发调用：若处于尾调用位置且目标为 Lua 函数，抛出 {@link LuaTailCallException}
     * 由根节点循环重试，避免 Java 栈增长；否则走普通 InteropLibrary 调用路径。
     * <p>
     * 仅对真正的 Lua 函数（{@link com.zhhz.truffle.lua.nodes.LuaRootNode}）做 TCO；
     * 内建函数（{@link com.zhhz.truffle.lua.builtins.BuiltinRootNode}，对应 C 函数）
     * 不做尾调用优化——它们对应 Lua 语义中的 C 调用，不应替换栈帧（Lua 5.3 手册 3.4.10）。
     */
    private Object dispatchCall(Object functionValue, Object[] finalArguments) {
        if (tailCall && functionValue instanceof LuaFunction luaFunction
                && isLuaRootCallTarget(luaFunction)) {
            throw new LuaTailCallException(luaFunction, finalArguments);
        }
        try {
            return execReturn(functionValue, finalArguments);
        } catch (ArityException | UnsupportedTypeException | UnsupportedMessageException e) {
            throw LuaException.undefinedFunction(this, e);
        }
    }

    private Object execReturn(Object functionValue, Object[] finalArguments) throws UnsupportedMessageException, UnsupportedTypeException, ArityException {
        return library.execute(functionValue, finalArguments);
    }

    @TruffleBoundary
    private String getMessage(Object functionValue) {
        String methodName = "?";
        if (methodKeyNode instanceof com.zhhz.truffle.lua.nodes.expression.LuaStringLiteralNode literal) {
            TruffleString name = literal.getUnresolvedVariableName();
            if (name != null) {
                methodName = name.toJavaStringUncached();
            }
        }
        return "attempt to call a "
                + com.zhhz.truffle.lua.nodes.util.LuaTypesUtil.getRuntimeTypeName(functionValue)
                + " value (method '" + methodName + "')";
    }

    @Override
    public boolean hasTag(Class<? extends Tag> tag) {
        if (tag == StandardTags.CallTag.class) {
            return true;
        }
        return super.hasTag(tag);
    }

    /** 调试信息：方法名 key 节点（debug.getinfo 调用点分析）。 */
    public LuaExpressionNode getDebugMethodKeyNode() {
        return methodKeyNode;
    }
}
