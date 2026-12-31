package com.waenhancer.xposed.features.customization;


import com.waenhancer.app.R;
import com.waenhancer.utils.UiText;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Handler;
import android.os.Looper;
import android.view.MenuItem;

import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;

import com.waenhancer.xposed.core.BaseFeature;
import com.waenhancer.xposed.core.db.MessageStore;
import com.waenhancer.xposed.core.wa.WaJid;
import com.waenhancer.xposed.core.devkit.DexSearchEngine;

import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.enums.StringMatchType;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import android.app.Activity;
import com.waenhancer.xposed.utils.ActivityTracker;
import com.waenhancer.xposed.utils.HookErrors;
import com.waenhancer.xposed.utils.HostFields;
import java.util.Locale;
import java.util.Map;

/** Adds a dedicated Groups home tab and filters the Chats/Groups fragment data sets. */
public final class SeparateGroupsHook extends BaseFeature {
    private static final String TAG = "[WAEX][SeparateGroups]";
    private static final int CHATS = 200;
    private static final int GROUPS = 500;

    private static final ArrayList<Integer> tabs = new ArrayList<>();
    private static final WeakHashMap<Object, Integer> fragmentTabs = new WeakHashMap<>();

    private static Context sAppContext;
    private static SharedPreferences sPrefs;
    private static Method sTabBadgeMethod;
    private static Class<?> sEmptyBadgeClass;
    private static Constructor<?> sBadgeWrapperConstructor;
    private static Constructor<?> sBadgeItemConstructor;
    private static int sIntIndex = -1;
    private static int sBadgeIndex = -1;
    private static int sContextIndex = -1;

    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());
    private static final ExecutorService sBadgeExecutor = Executors.newSingleThreadExecutor();
    private static final AtomicLong sBadgeUpdateSeq = new AtomicLong(0);
    private static final AtomicReference<WeakReference<Object>> sLastBadgeTarget =
            new AtomicReference<>(new WeakReference<>(null));
    private static final AtomicReference<WeakReference<Context>> sLastBadgeContext =
            new AtomicReference<>(new WeakReference<>(null));

    /** Returns the active conversation pager tab, or -1 while a non-conversation tab is resumed. */
    public static int getResumedConversationTab() {
        synchronized (fragmentTabs) {
            for (Map.Entry<Object, Integer> entry : fragmentTabs.entrySet()) {
                Object fragment = entry.getKey();
                if (fragment instanceof Fragment && ((Fragment) fragment).isResumed()) {
                    return entry.getValue();
                }
            }
        }
        return -1;
    }

    public SeparateGroupsHook(@NonNull Context context, @NonNull ClassLoader classLoader,
                              @NonNull SharedPreferences prefs) {
        super(context, classLoader, prefs);
        sAppContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        sPrefs = prefs;
    }

    @NonNull @Override public String getName() { return "Separate Chats and Groups"; }

    @Override public void hook() throws Throwable {
        if (!prefs.getBoolean("separate_groups_tabs", false)
                && !prefs.getBoolean("separategroups", false)) return;

        DexSearchEngine engine = DexSearchEngine.getInstance();
        engine.initialize(context);
        if (engine.getBridge() == null) throw new IllegalStateException("DexKit unavailable");

        Method tabList = resolveTabList(engine);
        Method getTab = resolveGetTab(engine);
        Class<?> conversations = XposedHelpers.findClassIfExists(
                "com.whatsapp.conversationslist.ConversationsFragment", classLoader);
        if (conversations == null) conversations = resolveClass(engine, ".ConversationsFragment");
        if (conversations == null) throw new ClassNotFoundException("ConversationsFragment");

        hookTabList(tabList);
        hookFragments(getTab, conversations);
        hookTabName(getTab);
        observeUnread(engine);
        hookTabIcon(engine);
        hookUnreadBadges(engine);

        refreshCurrentHomeActivity();
    }

    private void refreshCurrentHomeActivity() {
        Activity activity = ActivityTracker.getCurrentActivity();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        String name = activity.getClass().getName().toLowerCase(Locale.ROOT);
        if (!name.contains("home") && !name.contains("main")) return;
        activity.runOnUiThread(() -> {
            if (!activity.isFinishing() && !activity.isDestroyed()) {
                activity.recreate();
            }
        });
    }

    private Method resolveTabList(DexSearchEngine engine) throws Throwable {
        return engine.findMethodWithCache(context, classLoader, "separate_groups.tab_list", (bridge, loader) -> {
            var result = bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                    .addUsingNumber(200).addUsingNumber(300).returnType(ArrayList.class)));
            if (result.isEmpty()) return null;
            return result.get(0).getMethodInstance(loader);
        });
    }

    private Method resolveGetTab(DexSearchEngine engine) throws Throwable {
        return engine.findMethodWithCache(context, classLoader, "separate_groups.get_tab", (bridge, loader) -> {
            var result = bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                    .addUsingString("No HomeFragment mapping for community tab id:", StringMatchType.Contains)));
            for (var candidate : result) {
                Method method = candidate.getMethodInstance(loader);
                Class<?>[] methodParameters = method.getParameterTypes();
                if (methodParameters.length > 0 && methodParameters[0] == int.class) return method;
            }
            return null;
        });
    }

    private Class<?> resolveClass(DexSearchEngine engine, String suffix) throws Throwable {
        var result = engine.getBridge().findClass(FindClass.create().matcher(
                ClassMatcher.create().className(suffix, StringMatchType.EndsWith)));
        return result.isEmpty() ? null : result.get(0).getInstance(classLoader);
    }

    private void hookTabList(Method method) {
        if (method == null) throw new IllegalStateException("Tab list method not found");
        XposedBridge.hookMethod(method, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!(param.getResult() instanceof ArrayList)) return;
                ArrayList<?> raw = (ArrayList<?>) param.getResult();
                for (Object id : raw) if (!(id instanceof Integer)) return;
                @SuppressWarnings("unchecked") ArrayList<Integer> result = (ArrayList<Integer>) raw;
                ArrayList<Integer> configured = SeparateGroupsTabPolicy.rewrite(result);
                if (!result.equals(configured)) {
                    result.clear();
                    result.addAll(configured);
                }
                synchronized (tabs) { tabs.clear(); tabs.addAll(result); }
            }
        });
    }

    private void hookFragments(Method getTab, Class<?> conversations) throws Throwable {
        if (getTab == null) throw new IllegalStateException("Home tab factory not found");
        Constructor<?> emptyConstructor = null;
        for (Constructor<?> constructor : conversations.getDeclaredConstructors()) {
            if (constructor.getParameterTypes().length == 0) {
                constructor.setAccessible(true);
                emptyConstructor = constructor;
                break;
            }
        }
        if (emptyConstructor == null) throw new NoSuchMethodException("ConversationsFragment()");
        Constructor<?> finalConstructor = emptyConstructor;

        XposedBridge.hookMethod(getTab, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                int index = (int) param.args[0];
                int tab = tabAt(index);
                if (tab == GROUPS) param.setResult(finalConstructor.newInstance());
            }

            @Override protected void afterHookedMethod(MethodHookParam param) {
                int index = (int) param.args[0];
                int tab = tabAt(index);
                Object fragment = param.getResult();
                if (fragment != null && (tab == CHATS || tab == GROUPS)) {
                    synchronized (fragmentTabs) { fragmentTabs.put(fragment, tab); }
                    refreshBadges();
                }
            }
        });

        hookRowProviders(conversations);
    }

    /**
     * Hooks every list-producing method in the fragment hierarchy regardless of name, parameters,
     * visibility or declaring class (obfuscated names and the declaring class change between
     * releases). A result is only rewritten when it is a list of chat rows, i.e. its elements
     * expose a Jid, and the owning fragment is one of the tracked Chats/Groups fragments.
     */
    private void hookRowProviders(Class<?> conversations) {
        Class<?> type = conversations;
        while (type != null && type != Object.class && !isFrameworkClass(type)) {
            for (Method method : type.getDeclaredMethods()) {
                int mods = method.getModifiers();
                if (Modifier.isAbstract(mods) || Modifier.isNative(mods) || method.isBridge()
                        || !List.class.isAssignableFrom(method.getReturnType())) continue;
                try {
                    method.setAccessible(true);
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            Object result = param.getResult();
                            if (!(result instanceof List) || ((List<?>) result).isEmpty()) return;
                            Integer tab = trackedTab(param.thisObject);
                            if (tab == null && param.args != null) {
                                for (Object arg : param.args) {
                                    tab = trackedTab(arg);
                                    if (tab != null) break;
                                }
                            }
                            if (tab == null || !looksLikeChatRows((List<?>) result)) return;
                            param.setResult(filter((List<?>) result, tab == GROUPS));
                        }
                    });
                } catch (Throwable t) {
                    HookErrors.swallowed("SeparateGroupsHook", t);
                }
            }
            type = type.getSuperclass();
        }
    }

    private static boolean isFrameworkClass(Class<?> type) {
        String name = type.getName();
        return name.startsWith("android.") || name.startsWith("androidx.") || name.startsWith("java.");
    }

    private static Integer trackedTab(Object candidate) {
        if (candidate == null) return null;
        synchronized (fragmentTabs) { return fragmentTabs.get(candidate); }
    }

    private boolean looksLikeChatRows(List<?> list) {
        for (Object item : list) {
            if (item != null) return findJid(item) != null;
        }
        return false;
    }

    private int tabAt(int index) {
        synchronized (tabs) {
            return index >= 0 && index < tabs.size() ? tabs.get(index) : -1;
        }
    }

    private List<Object> filter(Collection<?> source, boolean groups) {
        ArrayList<Object> result = new ArrayList<>();
        for (Object item : source) if (item == null || isGroup(item) == groups) result.add(item);
        return result;
    }

    private boolean isGroup(Object chat) {
        Object jid = findJid(chat);
        if (jid == null) return false;
        try {
            Object server = XposedHelpers.callMethod(jid, "getServer");
            return "g.us".equals(server) || "broadcast".equals(server);
        } catch (Throwable ignored) {
            return jid.toString().contains("@g.us") || jid.toString().contains("@broadcast");
        }
    }

    private static final Map<Class<?>, Field> JID_FIELD_CACHE = new ConcurrentHashMap<>();

    private static final Map<Class<?>, Boolean> NO_JID_CLASSES = new ConcurrentHashMap<>();

    private Object findJid(Object chat) {
        if (chat == null) return null;
        Class<?> chatClass = chat.getClass();
        if (NO_JID_CLASSES.containsKey(chatClass) || isFrameworkClass(chatClass)) return null;
        Field cached = JID_FIELD_CACHE.get(chatClass);
        if (cached != null) {
            try {
                return cached.get(chat);
            } catch (Throwable ignored) { HookErrors.swallowed("SeparateGroupsHook", ignored); }
        }
        Class<?> type = chatClass;
        while (type != null && type != Object.class) {
            for (Field field : HostFields.declared(type)) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(chat);
                    if (value == null) continue;
                    if (XposedHelpers.findMethodExactIfExists(value.getClass(), "getServer") != null
                            || value.getClass().getName().contains("jid.")) {
                        JID_FIELD_CACHE.put(chatClass, field);
                        return value;
                    }
                } catch (Throwable ignored) { HookErrors.swallowed("SeparateGroupsHook", ignored); }
            }
            type = type.getSuperclass();
        }
        NO_JID_CLASSES.put(chatClass, Boolean.TRUE);
        return null;
    }

    private static volatile UnreadCounts nativeCounts;

    private void observeUnread(DexSearchEngine engine) {
        try {
            Method unread = engine.findMethodWithCache(context, classLoader, "groups.native_unread.v1",
                    (bridge, loader) -> {
                        var matches = bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                                .paramCount(0).returnType(java.util.HashSet.class)
                                .addCaller(MethodMatcher.create().name("handleMessage")
                                        .addUsingString("last_seen_community_activity"))));
                        return matches.size() == 1 ? matches.get(0).getMethodInstance(loader) : null;
                    });
            if (unread == null) return;
            XposedBridge.hookMethod(unread, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    nativeCounts = null;
                    if (!(p.getResult() instanceof java.util.Set<?> ids)) return;
                    int chats = 0, groups = 0;
                    for (Object id : ids) {
                        String raw = WaJid.raw(id);
                        if (raw == null) return;
                        if (WaJid.isStatus(raw) || WaJid.isNewsletter(raw)) continue;
                        if (WaJid.isGroup(raw) || raw.endsWith("@broadcast")) groups++;
                        else if (WaJid.isPhone(raw) || WaJid.isLid(raw)) chats++;
                    }
                    nativeCounts = new UnreadCounts(chats, groups);
                    refreshBadges();
                }
            });
        } catch (Throwable error) { HookErrors.swallowed("SeparateGroupsHook", error); }
    }

    private void hookTabName(Method getTab) {
        try {
            Method title = DexSearchEngine.getInstance().findMethodWithCache(context, classLoader,
                    "groups.tab_title.v2", (bridge, loader) -> {
                        var candidates = bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                                .returnType(String.class).paramTypes(int.class)
                                .addUsingNumber(200).addUsingNumber(300).addUsingNumber(400)
                                .declaredClass(ClassMatcher.create().addUsingString("TabsPagerAdapter/getItem position="))));
                        if (candidates.size() == 1) return candidates.get(0).getMethodInstance(loader);
                        var legacy = bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                                .returnType(String.class).paramTypes(int.class)
                                .addUsingString("No tab title override for tab id: ")));
                        return legacy.size() == 1 ? legacy.get(0).getMethodInstance(loader) : null;
                    });
            for (Method method : title == null ? getTab.getDeclaringClass().getDeclaredMethods() : new Method[]{title}) {
                Class<?>[] methodParameters = method.getParameterTypes();
                if (methodParameters.length != 1 || methodParameters[0] != int.class
                        || !CharSequence.class.isAssignableFrom(method.getReturnType())) continue;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        if ((int) param.args[0] == GROUPS) param.setResult(UiText.get(R.string.waex_ui_groups, "Groups"));
                    }
                });
            }
        } catch (Throwable t) { XposedBridge.log(TAG + " label hook unavailable: " + t); }
    }

    private void hookTabIcon(DexSearchEngine engine) {
        try {
            int communities = context.getResources().getIdentifier(
                    "home_tab_communities_selector", "drawable", context.getPackageName());
            if (communities == 0) return;
            var builders = engine.getBridge().findMethod(FindMethod.create().matcher(
                    MethodMatcher.create().addUsingString(
                            "Maximum number of items supported by", StringMatchType.Contains)));
            for (var data : builders) {
                Method method = data.getMethodInstance(classLoader);
                if (!MenuItem.class.isAssignableFrom(method.getReturnType())) continue;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        MenuItem item = (MenuItem) param.getResult();
                        if (item != null && item.getItemId() == GROUPS) {
                            item.setTitle(UiText.get(R.string.waex_ui_groups, UiText.get(R.string.waex_ui_groups, "Groups")));
                            item.setIcon(communities);
                            item.setCheckable(true);
                        }
                    }
                });
            }
        } catch (Throwable t) { XposedBridge.log(TAG + " icon hook unavailable: " + t); }
    }

    /**
     * Resolves the tab badge controller method and badge model classes using DexKit,
     * then intercepts the combined conversation tab badge to asynchronously compute and
     * apply separate unread badges for the Chats tab and Groups tab.
     */
    private void hookUnreadBadges(DexSearchEngine engine) {
        try {
            Method tabBadgeMethod = engine.findMethodWithCache(context, classLoader,
                    "separate_groups.tab_badge_method", (bridge, loader) -> {
                        var result = bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                                .addUsingString("Tried to set badge for invalid", StringMatchType.Contains)));
                        for (var data : result) {
                            if (data.isMethod()) {
                                Method m = data.getMethodInstance(loader);
                                Class<?>[] params = m.getParameterTypes();
                                boolean hasInt = false;
                                boolean hasObject = false;
                                for (Class<?> p : params) {
                                    if (p == int.class) hasInt = true;
                                    else if (!p.isPrimitive() && !Context.class.isAssignableFrom(p)) hasObject = true;
                                }
                                if (hasInt && hasObject) {
                                    return m;
                                }
                            }
                        }
                        return null;
                    });

            if (tabBadgeMethod == null) {
                XposedBridge.log(TAG + " tab badge method not found");
                return;
            }

            Class<?>[] paramTypes = tabBadgeMethod.getParameterTypes();
            int tmpInt = -1, tmpBadge = -1, tmpCtx = -1;
            for (int i = 0; i < paramTypes.length; i++) {
                if (paramTypes[i] == int.class) {
                    tmpInt = i;
                } else if (Context.class.isAssignableFrom(paramTypes[i])) {
                    tmpCtx = i;
                } else if (!paramTypes[i].isPrimitive()) {
                    tmpBadge = i;
                }
            }

            if (tmpInt < 0 || tmpBadge < 0) {
                XposedBridge.log(TAG + " tab badge method parameters unrecognized");
                return;
            }

            final int intIndex = tmpInt;
            final int badgeIndex = tmpBadge;
            final int contextIndex = tmpCtx;
            final Class<?> badgeBaseClass = paramTypes[badgeIndex];

            // Resolve both models from the same subclass scan on a cold cache.
            Class<?>[] models = engine.findClassesWithCache(context, classLoader,
                    "separate_groups.badge_models.v1", (bridge, loader) -> {
                        Class<?> empty = null, wrapper = null;
                        for (var data : bridge.findClass(FindClass.create().matcher(
                                ClassMatcher.create().superClass(badgeBaseClass.getName())))) {
                            Class<?> candidate = data.getInstance(loader);
                            for (Constructor<?> ctor : candidate.getDeclaredConstructors()) {
                                Class<?>[] types = ctor.getParameterTypes();
                                if (types.length == 0 && empty == null) empty = candidate;
                                if (types.length > 0 && !types[0].isPrimitive() && wrapper == null)
                                    wrapper = candidate;
                            }
                            if (empty != null && wrapper != null) return new Class<?>[]{empty, wrapper};
                        }
                        return null;
                    });
            if (models == null || models.length != 2) return;
            Class<?> emptyBadgeClass = models[0];
            Class<?> badgeWrapperClass = models[1];

            if (emptyBadgeClass == null || badgeWrapperClass == null) {
                XposedBridge.log(TAG + " badge classes could not be resolved");
                return;
            }

            Constructor<?> foundWrapperCtor = null;
            for (Constructor<?> ctor : badgeWrapperClass.getDeclaredConstructors()) {
                int count = ctor.getParameterTypes().length;
                if (count >= 1 && !ctor.getParameterTypes()[0].isPrimitive()) {
                    if (foundWrapperCtor == null || count < foundWrapperCtor.getParameterTypes().length) {
                        foundWrapperCtor = ctor;
                    }
                }
            }
            if (foundWrapperCtor == null) return;
            foundWrapperCtor.setAccessible(true);
            final Constructor<?> wrapperCtor = foundWrapperCtor;
            final Class<?> badgeItemBaseClass = wrapperCtor.getParameterTypes()[0];

            Class<?> badgeItemClass = engine.findClassWithCache(context, classLoader,
                    "separate_groups.badge_item_class", (bridge, loader) -> {
                        for (Constructor<?> ctor : badgeItemBaseClass.getDeclaredConstructors()) {
                            if (ctor.getParameterTypes().length == 1 && ctor.getParameterTypes()[0] == int.class) {
                                return badgeItemBaseClass;
                            }
                        }
                        var candidates = bridge.findClass(FindClass.create().matcher(ClassMatcher.create()
                                .superClass(badgeItemBaseClass.getName())));
                        for (var data : candidates) {
                            Class<?> cls = data.getInstance(loader);
                            for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
                                if (ctor.getParameterTypes().length == 1 && ctor.getParameterTypes()[0] == int.class) {
                                    return cls;
                                }
                            }
                        }
                        return null;
                    });

            if (badgeItemClass == null) {
                XposedBridge.log(TAG + " badge item class could not be resolved");
                return;
            }

            Constructor<?> foundItemCtor = null;
            for (Constructor<?> ctor : badgeItemClass.getDeclaredConstructors()) {
                if (ctor.getParameterTypes().length == 1 && ctor.getParameterTypes()[0] == int.class) {
                    ctor.setAccessible(true);
                    foundItemCtor = ctor;
                    break;
                }
            }
            if (foundItemCtor == null) return;
            final Constructor<?> itemCtor = foundItemCtor;

            sTabBadgeMethod = tabBadgeMethod;
            sEmptyBadgeClass = emptyBadgeClass;
            sBadgeWrapperConstructor = wrapperCtor;
            sBadgeItemConstructor = itemCtor;
            sIntIndex = intIndex;
            sBadgeIndex = badgeIndex;
            sContextIndex = contextIndex;

            XposedBridge.hookMethod(tabBadgeMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (!isSeparateGroupsActive()) return;
                    int renderedIndex = (int) param.args[intIndex];
                    int chatsIndex = tabIndex(CHATS);
                    if (renderedIndex != chatsIndex) {
                        return;
                    }

                    if (param.thisObject == null && !Modifier.isStatic(tabBadgeMethod.getModifiers())) return;
                    // Cancel default combined badge rendering on Chats tab
                    param.setResult(null);

                    Object target = param.thisObject;
                    sLastBadgeTarget.set(new WeakReference<>(target));
                    if (contextIndex >= 0 && param.args[contextIndex] instanceof Context) {
                        sLastBadgeContext.set(new WeakReference<>((Context) param.args[contextIndex]));
                    }

                    scheduleBadgeUpdate(target, contextIndex >= 0 ? param.args[contextIndex] : null);
                }
            });

        } catch (Throwable t) {
            XposedBridge.log(TAG + " unread badge hook unavailable: " + t);
        }
    }

    private static void scheduleBadgeUpdate(Object target, Object ctx) {
        if (sTabBadgeMethod == null || (target == null && !Modifier.isStatic(sTabBadgeMethod.getModifiers()))) return;
        final long seq = sBadgeUpdateSeq.incrementAndGet();
        sBadgeExecutor.execute(() -> {
            if (seq < sBadgeUpdateSeq.get()) return;
            UnreadCounts counts = queryUnreadCountsStatic();
            if (seq < sBadgeUpdateSeq.get()) return;

            sMainHandler.post(() -> {
                if (seq < sBadgeUpdateSeq.get()) return;
                try {
                    int cIndex = tabIndex(CHATS);
                    int gIndex = tabIndex(GROUPS);

                    Object emptyBadge = getEmptyBadge(sEmptyBadgeClass);
                    Object chatsBadge = counts.chats > 0
                            ? createCountBadge(sBadgeWrapperConstructor, sBadgeItemConstructor, counts.chats)
                            : emptyBadge;
                    Object groupsBadge = counts.groups > 0
                            ? createCountBadge(sBadgeWrapperConstructor, sBadgeItemConstructor, counts.groups)
                            : emptyBadge;

                    Class<?>[] pTypes = sTabBadgeMethod.getParameterTypes();
                    if (cIndex >= 0 && chatsBadge != null) {
                        Object[] args = new Object[pTypes.length];
                        if (sContextIndex >= 0) args[sContextIndex] = ctx;
                        args[sIntIndex] = cIndex;
                        args[sBadgeIndex] = chatsBadge;
                        de.robv.android.xposed.XposedBridge.invokeOriginalMethod(sTabBadgeMethod, target, args);
                    }
                    if (gIndex >= 0 && groupsBadge != null) {
                        Object[] args = new Object[pTypes.length];
                        if (sContextIndex >= 0) args[sContextIndex] = ctx;
                        args[sIntIndex] = gIndex;
                        args[sBadgeIndex] = groupsBadge;
                        de.robv.android.xposed.XposedBridge.invokeOriginalMethod(sTabBadgeMethod, target, args);
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + " error applying badges: " + t);
                }
            });
        });
    }

    public static void refreshBadges() {
        Object target = sLastBadgeTarget.get().get();
        Context ctx = sLastBadgeContext.get().get();
        if (sTabBadgeMethod != null && (target != null || (Modifier.isStatic(sTabBadgeMethod.getModifiers()) && ctx != null))) {
            scheduleBadgeUpdate(target, ctx);
        }
    }

    private static Object getEmptyBadge(Class<?> emptyBadgeClass) {
        if (emptyBadgeClass == null) return null;
        for (Field f : HostFields.declared(emptyBadgeClass)) {
            if (Modifier.isStatic(f.getModifiers()) && emptyBadgeClass.isAssignableFrom(f.getType())) {
                try {
                    f.setAccessible(true);
                    Object val = f.get(null);
                    if (val != null) return val;
                } catch (Throwable ignored) { HookErrors.swallowed("SeparateGroupsHook", ignored); }
            }
        }
        for (Constructor<?> ctor : emptyBadgeClass.getDeclaredConstructors()) {
            if (ctor.getParameterTypes().length == 0) {
                try {
                    ctor.setAccessible(true);
                    return ctor.newInstance();
                } catch (Throwable ignored) { HookErrors.swallowed("SeparateGroupsHook", ignored); }
            }
        }
        return null;
    }

    private static Object createCountBadge(Constructor<?> wrapperCtor,
                                           Constructor<?> itemCtor,
                                           int count) {
        try {
            Object item = itemCtor.newInstance(count);
            Class<?>[] pTypes = wrapperCtor.getParameterTypes();
            Object[] args = new Object[pTypes.length];
            args[0] = item;
            for (int i = 1; i < pTypes.length; i++) {
                if (pTypes[i] == boolean.class) args[i] = false;
                else if (pTypes[i] == int.class) args[i] = 0;
                else if (pTypes[i] == long.class) args[i] = 0L;
                else args[i] = null;
            }
            return wrapperCtor.newInstance(args);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " createCountBadge failed: " + t);
            return null;
        }
    }

    private static final class UnreadCounts {
        final int chats;
        final int groups;
        UnreadCounts(int chats, int groups) {
            this.chats = chats;
            this.groups = groups;
        }
    }

    private static UnreadCounts queryUnreadCountsStatic() {
        UnreadCounts current = nativeCounts;
        if (current != null) return current;
        if (sAppContext == null) return new UnreadCounts(0, 0);
        try {
            SQLiteDatabase db = MessageStore.getInstance(sAppContext).getDatabase();
            if (db == null || !db.isOpen()) {
                return new UnreadCounts(0, 0);
            }

            return countUnreadChats(db);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " queryUnreadCounts error: " + t.getClass().getSimpleName());
        }
        return new UnreadCounts(0, 0);
    }

    private static UnreadCounts countUnreadChats(SQLiteDatabase db) {
        java.util.Set<String> fields = new java.util.HashSet<>();
        try (Cursor schema = db.rawQuery("PRAGMA table_info(chat)", null)) {
            while (schema.moveToNext()) fields.add(schema.getString(1));
        }
        // Only use filters available in this generation of the chat table.
        StringBuilder filters = new StringBuilder("c.archived = 0 AND c.unseen_message_count != 0")
                .append(" AND j.server != 'newsletter'")
                .append(" AND NOT (j.user = 'status' AND j.server = 'broadcast')");
        if (fields.contains("hidden")) filters.append(" AND c.hidden = 0");
        if (fields.contains("group_type")) {
            filters.append(" AND c.group_type IN (0, 6)");
            if (fields.contains("chat_lock")) filters.append(" AND c.chat_lock = 0");
        }

        String sql = "SELECT j.server, COUNT(*) FROM chat c JOIN jid j ON c.jid_row_id = j._id "
                + "WHERE " + filters + " GROUP BY j.server";
        int groups = 0;
        int direct = 0;
        try (Cursor rows = db.rawQuery(sql, null)) {
            while (rows.moveToNext()) {
                if ("g.us".equals(rows.getString(0))) groups += rows.getInt(1);
                else direct += rows.getInt(1);
            }
        }
        return new UnreadCounts(direct, groups);
    }

    private static int tabIndex(int tabId) {
        synchronized (tabs) {
            int idx = tabs.indexOf(tabId);
            if (idx >= 0) return idx;
        }
        if (tabId == CHATS) return 0;
        if (tabId == GROUPS) return 1;
        return -1;
    }

    private static boolean isSeparateGroupsActive() {
        if (sPrefs != null) {
            return sPrefs.getBoolean("separate_groups_tabs", false) || sPrefs.getBoolean("separategroups", false);
        }
        return false;
    }
}
