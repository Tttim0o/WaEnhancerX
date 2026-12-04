package com.waenhancer.xposed.core.devkit;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import de.robv.android.xposed.XposedBridge;
import org.luckypray.dexkit.DexKitBridge;
import java.io.File;
import java.lang.reflect.Method;
import com.waenhancer.xposed.utils.HookErrors;

/**
 * Singleton wrapper around DexKitBridge for runtime signature-based class and method unobfuscation.
 */
public final class DexSearchEngine {

    private static volatile DexSearchEngine sInstance;
    private volatile DexKitBridge mBridge;
    /** True once a hook or lookup asked for the bridge (prewarming alone does not count). */
    private volatile boolean mRequested;

    /** Stored in the DexCacheManager file, so a host update clears it with the cache. */
    private static final String PREFS_NAME = "waex_dex_cache";
    private static final String KEY_USED_AT_STARTUP = "dexkit_used_at_startup";
    private int leases;
    private boolean closePending;

    static {
        try {
            System.loadLibrary("dexkit");
        } catch (Throwable ignored) { HookErrors.swallowed("DexSearchEngine", ignored); }
    }

    private DexSearchEngine() {}

    public static DexSearchEngine getInstance() {
        if (sInstance == null) {
            synchronized (DexSearchEngine.class) {
                if (sInstance == null) {
                    sInstance = new DexSearchEngine();
                }
            }
        }
        return sInstance;
    }

    public static void loadLibrary(@NonNull Context context) {
        try {
            String nativeLibraryDir = context.getPackageManager()
                    .getApplicationInfo("com.waenhancer", 0).nativeLibraryDir;
            File libFile = new File(nativeLibraryDir, "libdexkit.so");
            if (libFile.exists()) {
                System.load(libFile.getAbsolutePath());
                return;
            }
        } catch (Throwable ignored) { HookErrors.swallowed("DexSearchEngine", ignored); }

        try {
            String modulePath = com.waenhancer.xposed.MainHook.sModulePath;
            if (modulePath != null) {
                File baseApk = new File(modulePath);
                File parent = baseApk.getParentFile();
                if (parent != null) {
                    for (String abi : android.os.Build.SUPPORTED_ABIS) {
                        File libFile = new File(parent, "lib/" + abi + "/libdexkit.so");
                        if (libFile.exists()) {
                            System.load(libFile.getAbsolutePath());
                            return;
                        }
                    }
                }
            }
        } catch (Throwable ignored) { HookErrors.swallowed("DexSearchEngine", ignored); }

        try {
            System.loadLibrary("dexkit");
        } catch (Throwable ignored) { HookErrors.swallowed("DexSearchEngine", ignored); }
    }

    public void initialize(@NonNull Context context) {
        mRequested = true;
        create(context);
    }

    private synchronized void create(@NonNull Context context) {
        if (mBridge == null) {
            try {
                loadLibrary(context);
                mBridge = createBridge(context);
            } catch (Throwable t) {
                XposedBridge.log("[WAEX] Failed to initialize DexKitBridge: " + t.getMessage());
            }
        }
    }

    /**
     * Opening the bridge parses the whole host APK. When the previous start of this host
     * version needed it, open it on a background thread as soon as a Context exists, so the
     * work overlaps the host's own startup instead of blocking hook installation later.
     * Lookups still run exactly as before; {@link #initialize} waits for this to finish.
     */
    public static void prewarmIfUsedLastStart(@NonNull Context context) {
        Thread thread = new Thread(() -> {
            try {
                if (prefs(context).getLong(KEY_USED_AT_STARTUP, 0L) == 1L) {
                    getInstance().create(context);
                }
            } catch (Throwable t) {
                XposedBridge.log("[WAEX] DexKit prewarm skipped: " + t.getClass().getSimpleName());
            }
        }, "WAEX-DexKit-Prewarm");
        thread.setDaemon(true);
        thread.start();
    }

    /** Call once feature hooks are installed: remembers whether this start needed DexKit. */
    public void recordStartupUsage(@NonNull Context context) {
        try {
            long used = mRequested ? 1L : 0L;
            SharedPreferences prefs = prefs(context);
            if (prefs.getLong(KEY_USED_AT_STARTUP, -1L) != used) {
                prefs.edit().putLong(KEY_USED_AT_STARTUP, used).apply();
            }
        } catch (Throwable ignored) {}
    }

    private static SharedPreferences prefs(Context context) {
        Context app = context.getApplicationContext();
        return (app != null ? app : context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /**
     * Opens the host APK for scanning. Updating the host while it is still running removes the
     * APK this process was started from, so the dex files already loaded in memory are read instead.
     */
    @NonNull
    private static DexKitBridge createBridge(@NonNull Context context) {
        String apkPath = context.getApplicationInfo().sourceDir;
        if (new File(apkPath).exists()) return DexKitBridge.create(apkPath);
        XposedBridge.log("[WAEX] Host APK was replaced, scanning the loaded dex files instead");
        return DexKitBridge.create(context.getClassLoader(), true);
    }

    /** Keeps the native bridge alive across one complete feature-resolution transaction. */
    public synchronized void acquireLease() {
        leases++;
        closePending = false;
    }

    /** Releases a feature-resolution lease and honors a close requested while it was active. */
    public synchronized void releaseLease() {
        if (leases > 0) leases--;
        if (leases == 0 && closePending) closeNow();
    }

    @Nullable
    public DexKitBridge getBridge() {
        return mBridge;
    }

    /**
     * Resolves a method using DexCacheManager Tier 1 cache, falling back to DexKit scanning Tier 2.
     */
    @Nullable
    public Method findMethodWithCache(
            @NonNull Context context,
            @NonNull ClassLoader loader,
            @NonNull String cacheKey,
            @NonNull DexKitQuery query
    ) {
        DexCacheManager cache = DexCacheManager.getInstance(context);
        return cache.getMethod(loader, cacheKey, () -> {
            if (mBridge == null) {
                initialize(context);
            }
            if (mBridge == null) return null;
            return query.execute(mBridge, loader);
        });
    }

    /**
     * Resolves a Class using DexCacheManager Tier 1 cache, falling back to DexKit scanning Tier 2.
     */
    @Nullable
    public Class<?> findClassWithCache(
            @NonNull Context context,
            @NonNull ClassLoader loader,
            @NonNull String cacheKey,
            @NonNull DexKitClassQuery query
    ) {
        DexCacheManager cache = DexCacheManager.getInstance(context);
        return cache.getClass(loader, cacheKey, () -> {
            if (mBridge == null) {
                initialize(context);
            }
            if (mBridge == null) return null;
            return query.execute(mBridge, loader);
        });
    }

    /** Resolves and persists multiple methods produced by one DexKit query. */
    @Nullable
    public Method[] findMethodsWithCache(
            @NonNull Context context,
            @NonNull ClassLoader loader,
            @NonNull String cacheKey,
            @NonNull DexKitMethodsQuery query
    ) {
        DexCacheManager cache = DexCacheManager.getInstance(context);
        return cache.getMethods(loader, cacheKey, () -> {
            if (mBridge == null) initialize(context);
            if (mBridge == null) return null;
            return query.execute(mBridge, loader);
        });
    }

    /** Resolves and persists multiple classes produced by one DexKit query. */
    @Nullable
    public Class<?>[] findClassesWithCache(
            @NonNull Context context,
            @NonNull ClassLoader loader,
            @NonNull String cacheKey,
            @NonNull DexKitClassesQuery query
    ) {
        DexCacheManager cache = DexCacheManager.getInstance(context);
        return cache.getClasses(loader, cacheKey, () -> {
            if (mBridge == null) initialize(context);
            if (mBridge == null) return null;
            return query.execute(mBridge, loader);
        });
    }

    public synchronized void close() {
        if (leases > 0) {
            closePending = true;
            return;
        }
        closeNow();
    }

    private void closeNow() {
        if (mBridge != null) {
            try {
                mBridge.close();
            } catch (Throwable ignored) { HookErrors.swallowed("DexSearchEngine", ignored); }
            mBridge = null;
        }
        closePending = false;
    }

    @FunctionalInterface
    public interface DexKitQuery {
        Method execute(@NonNull DexKitBridge bridge, @NonNull ClassLoader loader) throws Throwable;
    }

    @FunctionalInterface
    public interface DexKitClassQuery {
        Class<?> execute(@NonNull DexKitBridge bridge, @NonNull ClassLoader loader) throws Throwable;
    }

    @FunctionalInterface
    public interface DexKitMethodsQuery {
        Method[] execute(@NonNull DexKitBridge bridge, @NonNull ClassLoader loader) throws Throwable;
    }

    @FunctionalInterface
    public interface DexKitClassesQuery {
        Class<?>[] execute(@NonNull DexKitBridge bridge, @NonNull ClassLoader loader) throws Throwable;
    }
}
