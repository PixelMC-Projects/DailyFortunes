package cn.pixelmc.dailyfortunes.client;

import com.google.gson.JsonObject;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Optional client-only bridge to PixelMC-Hub (cache invalidation, reveal screen, fortunes page).
 */
public final class HubInvalidation {
    public static void received(String type, JsonObject data) {
        received(type, data, HubInvalidation.class.getClassLoader());
    }

    static void received(String type, JsonObject data, ClassLoader loader) {
        if (data == null
                || !("read".equals(type)
                        || "reveal".equals(type)
                        || "open_hub".equals(type)
                        || "calendar".equals(type)
                        || "changed".equals(type))) return;
        if ("changed".equals(type) && !data.entrySet().isEmpty()) return;
        try {
            Class<?> session =
                    Class.forName("com.pixelmc.hub.client.ClientHubSession", false, loader);
            Method notification = session.getMethod("fortunesChanged");
            if (Modifier.isStatic(notification.getModifiers())
                    && notification.getReturnType() == void.class) notification.invoke(null);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            // The Hub is optional. Missing/incompatible/failing integrations must not affect
            // physical play.
        }
    }

    public static boolean openReveal(String fortuneJson) {
        return openReveal(fortuneJson, HubInvalidation.class.getClassLoader());
    }

    static boolean openReveal(String fortuneJson, ClassLoader loader) {
        if (fortuneJson == null || fortuneJson.isBlank()) return false;
        try {
            Class<?> bootstrap =
                    Class.forName("com.pixelmc.hub.client.ClientBootstrap", false, loader);
            Method open = bootstrap.getMethod("openFortuneReveal", String.class);
            if (Modifier.isStatic(open.getModifiers())) {
                open.invoke(null, fortuneJson);
                return true;
            }
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            // Optional Hub absent or older version.
        }
        return false;
    }

    public static boolean openFortunesPage() {
        return openFortunesPage(HubInvalidation.class.getClassLoader());
    }

    static boolean openFortunesPage(ClassLoader loader) {
        try {
            Class<?> bootstrap =
                    Class.forName("com.pixelmc.hub.client.ClientBootstrap", false, loader);
            Method open = bootstrap.getMethod("openFortunesPage");
            if (Modifier.isStatic(open.getModifiers())) {
                open.invoke(null);
                return true;
            }
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            // Optional Hub absent or older version.
        }
        return false;
    }

    private HubInvalidation() {}
}
