package com.waenhancer.xposed.features.privacy;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.waenhancer.xposed.core.BaseFeature;
import com.waenhancer.xposed.core.wa.WaJid;
import com.waenhancer.xposed.utils.HookErrors;
import com.waenhancer.xposed.core.wa.WaTargets;
import de.robv.android.xposed.XC_MethodHook;
import com.waenhancer.xposed.core.privacy.PrivacyToggle;
import com.waenhancer.xposed.core.wa.SafeHooks;
import java.lang.reflect.Method;

/**
 * Filter outgoing presence by its original state before optionally changing the typing indicator.
 *
 * The target is HandleMeComposing/sendComposing. Its int argument is the state
 * (0 = typing, 1 = recording) and its Jid argument is the chat.
 */
public class TypingPrivacyHook extends BaseFeature {

    private static final int STATE_TYPING = 0;
    private static final int STATE_RECORDING = 1;

    public TypingPrivacyHook(@NonNull Context context, @NonNull ClassLoader classLoader, @NonNull SharedPreferences prefs) {
        super(context, classLoader, prefs);
    }

    @Override
    public void hook() throws Throwable {
        Method sendComposing = WaTargets.sendComposing(context, classLoader);
        SafeHooks.requireVoid(sendComposing);
        final int stateIndex = firstIntParameter(sendComposing);
        if (stateIndex < 0) throw new NoSuchMethodException("sendComposing state parameter");

        XposedBridge.hookMethod(sendComposing, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Object rawState = param.args[stateIndex];
                if (!(rawState instanceof Integer)) return;
                int state = (Integer) rawState;
                if (state != STATE_TYPING && state != STATE_RECORDING) return;
                try {
                    if (shouldHide(state, findChatJid(param.args))) {
                        param.setResult(null);
                    } else if (state == STATE_TYPING && getPrivacy().isOn(PrivacyToggle.TYPING_AS_RECORDING)) {
                        param.args[stateIndex] = STATE_RECORDING;
                    }
                } catch (Throwable error) {
                    // A failed privacy lookup must never trigger a rewrite.
                    HookErrors.swallowed("TypingPrivacyHook", error);
                }
            }
        });
    }

    private boolean shouldHide(int state, @Nullable String chatJid) {
        PrivacyToggle toggle = state == STATE_TYPING ? PrivacyToggle.HIDE_TYPING : PrivacyToggle.HIDE_RECORDING;
        return getPrivacy().appliesTo(context, toggle, chatJid);
    }

    @Nullable
    private static String findChatJid(@NonNull Object[] args) {
        for (Object arg : args) {
            if (WaJid.isJid(arg)) return WaJid.raw(arg);
        }
        return null;
    }

    private static int firstIntParameter(@NonNull Method method) {
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (types[i] == int.class || types[i] == Integer.class) return i;
        }
        return -1;
    }

    @NonNull
    @Override
    public String getName() {
        return "Typing Privacy";
    }
}
