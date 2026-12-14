package com.chekayo.feishuantirecall;

import java.lang.reflect.Member;

/** 会话滑动功能的框架中立适配层。 */
final class ConversationSwipeHooks {
    static final class Param {
        final Object thisObject;
        final Object[] args;
        private final HookBridge.CallFrame host;
        Param(HookBridge.CallFrame host) { this.host = host; thisObject = host.thisObject; args = host.args; }
        Object result() { return host.getResult(); }
        void result(Object value) { host.setResult(value); }
    }
    static abstract class Callback {
        void before(Param p) throws Throwable {}
        void after(Param p) throws Throwable {}
    }
    static void hook(Member method, final Callback callback) {
        RecallHooks.hook(method, "conversation.read." + method.toString(), new HookBridge.Callback() {
            @Override protected void before(HookBridge.CallFrame f) throws Throwable { callback.before(new Param(f)); }
            @Override protected void after(HookBridge.CallFrame f) throws Throwable { callback.after(new Param(f)); }
        });
    }
    private ConversationSwipeHooks() {}
}
