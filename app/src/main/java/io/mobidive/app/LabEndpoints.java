package io.mobidive.app;

import android.content.Context;
import android.content.pm.ApplicationInfo;

import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/** Optional adb run-as provisioned credentials. Local URLs only, no caller-supplied addresses. */
final class LabEndpoints {
    private LabEndpoints() {}

    static ChatBackend.Endpoint[] local(Context ctx) {
        if ((ctx.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) return null;
        String plan = key(ctx, "intent.key");
        if (plan.isEmpty()) return null;
        return new ChatBackend.Endpoint[] {
            new ChatBackend.Endpoint("http://127.0.0.1:48780/v1", "audio", key(ctx, "audio.key")),
            new ChatBackend.Endpoint("http://127.0.0.1:48778/v1", "intent", plan)
        };
    }

    private static String key(Context ctx, String file) {
        try (FileInputStream in = ctx.openFileInput(file)) {
            long n = in.getChannel().size();
            if (n < 1 || n > 4096) return "";
            byte[] bytes = new byte[(int)n];
            new java.io.DataInputStream(in).readFully(bytes);
            String value = new String(bytes, StandardCharsets.US_ASCII).trim();
            return value.matches("[!-~]+") ? value : "";
        } catch (java.io.IOException missing) {
            return "";
        }
    }
}
