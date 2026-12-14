package com.chekayo.feishuantirecall;

import java.lang.reflect.Member;

/** 动态菜单与渲染块首次出现时安装的幂等 Hook 登记门面，统一委托给 {@link HookBridge}。 */
final class RecallHooks {
    static boolean hook(Member member, String id, HookBridge.Callback callback) {
        return HookBridge.hook(member, id, callback);
    }

    static boolean installed(String id) {
        return HookBridge.isInstalled(id);
    }

    private RecallHooks() {}
}
