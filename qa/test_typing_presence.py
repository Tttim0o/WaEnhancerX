"""Run the production presence callback and privacy resolver with a fake host on JDK 17."""
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]
src = root / "app/src/main/java/com/waenhancer"
sources = [src / path for path in (
    "config/DndPreferencePolicy.java",
    "xposed/core/privacy/PrivacyPrefs.java",
    "xposed/core/privacy/PrivacyToggle.java",
    "xposed/features/privacy/TypingPrivacyHook.java",
)]
stubs = {
    "androidx.annotation.NonNull": "public @interface NonNull {}",
    "androidx.annotation.Nullable": "public @interface Nullable {}",
    "android.content.Context": """
public class Context { public String getPackageName() { return "com.whatsapp"; } }
""",
    "android.content.SharedPreferences": """
public class SharedPreferences extends java.util.HashMap<String, Boolean> {
    public boolean contains(String key) { return containsKey(key); }
    public boolean getBoolean(String k, boolean d) { return getOrDefault(k,d); }
    public String getString(String k, String d) { throw new AssertionError(); }
    public int getInt(String k, int d) { throw new AssertionError(); }
    public java.util.Map<String, ?> getAll() { return this; }
    public SharedPreferences edit() { return this; }
    public SharedPreferences putBoolean(String k, boolean v) { put(k,v); return this; }
    public void apply() {}
}
""",
    "com.waenhancer.xposed.bridge.client.PreferenceBridgeClient":
        "public class PreferenceBridgeClient extends android.content.SharedPreferences {}",
    "org.json.JSONObject": """
public class JSONObject extends java.util.HashMap<String,Boolean> {
    public boolean has(String k) { return containsKey(k); }
    public boolean optBoolean(String k, boolean d) { return getOrDefault(k,d); }
}
""",
    "com.waenhancer.xposed.features.privacy.CustomPrivacyHook": """
public class CustomPrivacyHook {
    public static final org.json.JSONObject rule = new org.json.JSONObject();
    public static org.json.JSONObject getContactPrivacy(android.content.Context c,
            android.content.SharedPreferences p, String jid) {
        if ("error".equals(jid)) throw new IllegalStateException();
        return "alice".equals(jid) ? rule : null;
    }
}
""",
    "com.waenhancer.xposed.utils.HookErrors": """
public class HookErrors {
    public static int errors;
    public static void swallowed(String site, Throwable t) { errors++; }
}
""",
    "com.waenhancer.xposed.core.wa.WaJid": """
public class WaJid {
    public static boolean isJid(Object o) { return o instanceof String; }
    public static String raw(Object o) { return (String)o; }
    public static boolean isGroup(String jid) { return false; }
}
""",
    "com.waenhancer.xposed.core.wa.WaTargets": """
public class WaTargets {
    public static void send(String jid, int state) {}
    public static java.lang.reflect.Method sendComposing(android.content.Context c, ClassLoader l)
            throws NoSuchMethodException { return WaTargets.class.getMethod("send",String.class,int.class); }
}
""",
    "com.waenhancer.xposed.core.wa.SafeHooks":
        "public class SafeHooks { public static void requireVoid(java.lang.reflect.Method m) {} }",
    "de.robv.android.xposed.XC_MethodHook": """
public abstract class XC_MethodHook {
    public static class MethodHookParam {
        public Object[] args;
        public boolean cancelled;
        public void setResult(Object result) { cancelled = true; }
    }
    protected abstract void beforeHookedMethod(MethodHookParam p);
}
""",
    "com.waenhancer.xposed.core.BaseFeature": """
import android.content.*;
import com.waenhancer.xposed.core.privacy.PrivacyPrefs;
import de.robv.android.xposed.XC_MethodHook;
public abstract class BaseFeature {
    protected Context context;
    protected ClassLoader classLoader;
    private PrivacyPrefs privacy;
    public BaseFeature(Context c, ClassLoader l, SharedPreferences p) {
        context=c; classLoader=l; privacy=PrivacyPrefs.of(c,p);
    }
    protected PrivacyPrefs getPrivacy() { return privacy; }
    public abstract String getName();
    public abstract void hook() throws Throwable;
    public static class XposedBridge {
        public static XC_MethodHook callback;
        public static void hookMethod(java.lang.reflect.Method m, XC_MethodHook h) { callback=h; }
    }
}
""",
    "de.robv.android.xposed.PresenceProbe": """
import android.content.*;
import com.waenhancer.xposed.core.BaseFeature.XposedBridge;
import com.waenhancer.xposed.features.privacy.*;
import com.waenhancer.xposed.utils.HookErrors;
public class PresenceProbe {
    static int checks;
    static void check(String jid, int state, int expected) {
        XC_MethodHook.MethodHookParam p = new XC_MethodHook.MethodHookParam();
        p.args = new Object[]{jid,state};
        XposedBridge.callback.beforeHookedMethod(p);
        int actual = p.cancelled ? -1 : (int)p.args[1];
        if (actual != expected || p.args[0] != jid || (p.cancelled && (int)p.args[1] != state))
            throw new AssertionError(jid+" state="+state+" expected="+expected+" actual="+actual);
        checks++;
    }
    public static void main(String[] args) throws Throwable {
        SharedPreferences p = new SharedPreferences();
        new TypingPrivacyHook(new Context(), PresenceProbe.class.getClassLoader(), p).hook();
        check("bob",0,0);
        p.put("com.whatsapp.w4b:typing_as_recording", true);
        check("bob",0,0);
        p.put("com.whatsapp:typing_as_recording", true);
        check("bob",0,1);
        check("bob",1,1);
        check("bob",2,2);
        check("error",0,0);
        if (HookErrors.errors != 1) throw new AssertionError("unexpected lookup errors");
        CustomPrivacyHook.rule.put("HideTyping",true);
        check("alice",0,-1);
        check("bob",0,1);
        p.put("ghostmode_r",true);
        check("bob",1,-1);
        check("bob",0,1);
        p.put("ghostmode_t",true);
        check("bob",0,-1);
        CustomPrivacyHook.rule.put("HideTyping",false);
        check("alice",0,1);
        p.put("ghostmode_active",true);
        check("alice",0,-1);
        check("alice",1,-1);
        p.clear();
        check("alice",0,0);
        System.out.println("PASS: "+checks+" typing and recording callback checks");
    }
}
""",
}

with tempfile.TemporaryDirectory() as tmp:
    for key, body in stubs.items():
        package, name = key.rsplit(".", 1)
        path = Path(tmp) / (name + ".java")
        path.write_text(f"package {package};\n{body}", encoding="utf-8")
        sources.append(path)
    subprocess.run(["javac", "--release", "17", "-d", tmp, *sources], check=True)
    subprocess.run(["java", "-cp", tmp, "de.robv.android.xposed.PresenceProbe"], check=True)
