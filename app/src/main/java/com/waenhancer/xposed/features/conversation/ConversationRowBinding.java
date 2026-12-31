package com.waenhancer.xposed.features.conversation;

import android.content.Context;
import android.view.ViewGroup;
import com.waenhancer.xposed.core.devkit.DexSearchEngine;
import com.waenhancer.xposed.core.wa.WaMessage;
import com.waenhancer.xposed.utils.HookErrors;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.enums.StringMatchType;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/** Resolves the actual bubble when an adapter returns a wrapper or updates a row in place. */
public final class ConversationRowBinding {
    private ConversationRowBinding() {}

    private static final ConcurrentHashMap<Class<?>, Method> getters = new ConcurrentHashMap<>();
    private static final java.util.Set<Class<?>> misses = ConcurrentHashMap.newKeySet();

    public static Object message(ViewGroup row) {
        Class<?> type = row.getClass();
        if (misses.contains(type)) return null;
        try {
            Method getter = getters.get(type);
            if (getter == null) {
                getter = type.getMethod("getFMessage");
                if (Modifier.isStatic(getter.getModifiers())) return null;
                getter.setAccessible(true);
                getters.put(type, getter);
            }
            Object bound = getter.invoke(row);
            return WaMessage.isMessage(bound) ? bound : null;
        } catch (NoSuchMethodException missing) {
            misses.add(type);
        } catch (ReflectiveOperationException | RuntimeException error) {
            HookErrors.swallowed("ConversationRowBinding", error);
        }
        return null;
    }

    public static void onRefresh(Context context, ClassLoader loader, BiConsumer<ViewGroup, Object> render) {
        try {
            Method method = DexSearchEngine.getInstance().findMethodWithCache(context, loader,
                    "waex_conversation_row_refresh_v1", (bridge, cl) -> {
                        List<MethodData> candidates = bridge.findMethod(FindMethod.create()
                                .matcher(MethodMatcher.create().returnType("void")
                                        .addUsingString("conversation/refresh:", StringMatchType.Contains)));
                        return candidates.size() == 1 ? candidates.get(0).getMethodInstance(cl) : null;
                    });
            if (method == null) return;
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable()) return;
                    ViewGroup row = null;
                    Object changed = null;
                    for (Object arg : param.args) {
                        if (arg instanceof ViewGroup) row = (ViewGroup) arg;
                        if (WaMessage.isMessage(arg)) changed = arg;
                    }
                    if (row == null || changed == null) return;
                    Object bound = message(row);
                    String id = WaMessage.id(bound);
                    String chat = WaMessage.remoteJid(bound);
                    if (id != null && chat != null && id.equals(WaMessage.id(changed))
                            && chat.equals(WaMessage.remoteJid(changed))) render.accept(row, bound);
                }
            });
        } catch (Throwable error) {
            HookErrors.swallowed("ConversationRowBinding", error);
        }
    }
}
