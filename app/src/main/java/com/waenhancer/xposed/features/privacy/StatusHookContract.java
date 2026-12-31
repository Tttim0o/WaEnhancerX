package com.waenhancer.xposed.features.privacy;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Set;

/** Narrow status revoke/playback contracts independent of obfuscated member names. */
public final class StatusHookContract {
    private final Class<?> keyClass;
    private final Field idField;
    private final Field fromMeField;
    private final Object acknowledgement;
    private final Layout layout;

    private enum Layout {
        LEGACY(3, 0, 2), POSTER(5, 1, 4), DISPATCH(7, 1, 5);

        final int count, metadata, incoming;

        Layout(int count, int metadata, int incoming) {
            this.count = count;
            this.metadata = metadata;
            this.incoming = incoming;
        }

        static Layout identify(Method method, Class<?> key) {
            if (method == null || key == null || method.isBridge() || method.isSynthetic()
                    || Modifier.isAbstract(method.getModifiers())) return null;
            Class<?>[] p = method.getParameterTypes();
            boolean instance = !Modifier.isStatic(method.getModifiers());
            if (p.length == 3 && instance && p[0] == key && p[1] == key && p[2] == boolean.class)
                return LEGACY;
            // Newer builds prefix the two status keys with a nullable poster identity.
            if ((p.length != 5 && p.length != 7) || p[0].isPrimitive() || p[0] == key
                    || p[0] == String.class || p[1] != key || p[2] != key) return null;
            if (p.length == 5 && instance && p[3] == String.class && p[4] == boolean.class)
                return POSTER;
            // The static implementation takes its manager explicitly. The trailing
            // flag controls side effects and is independent of the incoming flag.
            if (p.length == 7 && !instance && p[3] == method.getDeclaringClass()
                    && p[4] == String.class && p[5] == boolean.class && p[6] == boolean.class)
                return DISPATCH;
            return null;
        }
    }

    private StatusHookContract(Class<?> keyClass, Field idField, Field fromMeField,
                               Object acknowledgement, Layout layout) {
        this.layout = layout;
        this.keyClass = keyClass;
        this.idField = idField;
        this.fromMeField = fromMeField;
        this.acknowledgement = acknowledgement;
    }

    /**
     * All supported receivers carry the event key followed by the original status key.
     * Its callers require a non-null enum and treat STORED as successful consumption,
     * including cleanup of a pending revoke. A preserved revoke is acknowledged with
     * that native constant; no host status deletion or replacement is performed.
     */
    public static StatusHookContract resolveRevoke(Method method, Class<?> keyClass) {
        Layout layout = Layout.identify(method, keyClass);
        if (layout == null) return null;
        Object acknowledgement = storedAcknowledgement(method.getReturnType());
        if (acknowledgement == null) return null;
        Field id = uniqueInstanceField(keyClass, String.class);
        Field fromMe = uniqueInstanceField(keyClass, boolean.class);
        if (id == null || fromMe == null) return null;
        try {
            id.setAccessible(true);
            fromMe.setAccessible(true);
            return new StatusHookContract(keyClass, id, fromMe, acknowledgement, layout);
        } catch (RuntimeException inaccessible) {
            return null;
        }
    }

    public static boolean supportsKeyClass(Class<?> keyClass) {
        return keyClass != null && uniqueInstanceField(keyClass, String.class) != null
                && uniqueInstanceField(keyClass, boolean.class) != null;
    }

    public static Method selectRevokeMethod(Iterable<Method> candidates, Class<?> keyClass) {
        Method selected = null;
        Method wrapper = null;
        for (Method candidate : candidates) {
            StatusHookContract contract = resolveRevoke(candidate, keyClass);
            if (contract == null) continue;
            if (contract.layout == Layout.POSTER) {
                if (wrapper != null && !wrapper.equals(candidate)) return null;
                wrapper = candidate;
            } else {
                if (selected != null && !selected.equals(candidate)) return null;
                selected = candidate;
            }
        }
        if (selected == null) return wrapper;
        if (wrapper == null) return selected;
        // A wrapper and its shared implementation are one path. Hook once.
        if (Layout.identify(selected, keyClass) != Layout.DISPATCH
                || selected.getDeclaringClass() != wrapper.getDeclaringClass()
                || selected.getReturnType() != wrapper.getReturnType()
                || selected.getParameterTypes()[0] != wrapper.getParameterTypes()[0]) return null;
        return selected;
    }

    /** Invalid, local, self-owned, or ambiguous calls retain the host's normal path. */
    public Target incomingTarget(Object[] args) {
        if (args == null || args.length != layout.count || !Boolean.TRUE.equals(args[layout.incoming])) return null;
        Object metadata = args[layout.metadata];
        if (metadata != null && !keyClass.isInstance(metadata)) return null;
        Object key = args[layout.metadata + 1];
        String id = incomingId(key);
        return id == null ? null : new Target(key, metadata, id);
    }

    /** Playback and revocation must use the same key field and ownership check. */
    public String incomingId(Object key) {
        if (!keyClass.isInstance(key)) return null;
        try {
            if (fromMeField.getBoolean(key)) return null;
            String id = (String) idField.get(key);
            return id == null || id.trim().isEmpty() ? null : id;
        } catch (IllegalAccessException | IllegalArgumentException inaccessible) {
            return null;
        }
    }

    public Object acknowledgement() {
        return acknowledgement;
    }

    public static final class Target {
        public final Object key;
        public final String id;

        public final Object metadata;

        private Target(Object key, Object metadata, String id) {
            this.metadata = metadata;
            this.key = key;
            this.id = id;
        }
    }

    public static boolean isStatusMapper(Method method, Class<?> messageClass) {
        if (!isConcreteInstanceMethod(method) || messageClass == null) return false;
        Class<?>[] parameters = method.getParameterTypes();
        return parameters.length == 1 && !parameters[0].isPrimitive()
                && parameters[0] != Object.class
                && messageClass.isAssignableFrom(method.getReturnType());
    }

    public static Method selectStatusMapper(Iterable<Method> candidates, Class<?> messageClass) {
        Method selected = null;
        for (Method candidate : candidates) {
            if (!isStatusMapper(candidate, messageClass)) continue;
            if (selected != null && !selected.equals(candidate)) return null;
            selected = candidate;
        }
        return selected;
    }

    private static boolean isConcreteInstanceMethod(Method method) {
        return method != null && !method.isSynthetic() && !method.isBridge()
                && !Modifier.isStatic(method.getModifiers())
                && !Modifier.isAbstract(method.getModifiers());
    }

    private static Field uniqueInstanceField(Class<?> owner, Class<?> type) {
        Field selected = null;
        for (Class<?> current = owner; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()
                        || field.getType() != type) continue;
                if (selected != null) return null;
                selected = field;
            }
        }
        return selected;
    }

    private static Object storedAcknowledgement(Class<?> resultClass) {
        if (!resultClass.isEnum()) return null;
        Object[] values = resultClass.getEnumConstants();
        if (values == null || values.length != 4) return null;
        Set<String> names = new HashSet<>();
        Object stored = null;
        for (Object value : values) {
            String name = ((Enum<?>) value).name();
            names.add(name);
            if ("STORED".equals(name)) stored = value;
        }
        if (names.size() != 4 || !names.contains("STORED") || !names.contains("STORED_ORPHAN")
                || !names.contains("FAILED_TO_STORE") || !names.contains("DIDNT_STORE")) return null;
        return stored;
    }
}
