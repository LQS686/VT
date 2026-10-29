package io.vt.xposed;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Persists the last module load result per (module, guest, process) for the UI. */
public final class ModuleStatus {
    private static volatile File statusFile;

    private ModuleStatus() {
    }

    public static void init(File file) {
        statusFile = file;
    }

    public static synchronized void record(String module, String guest, String process,
                                           boolean ok, String message) {
        File file = statusFile;
        if (file == null) return;
        try {
            JSONArray existing = new JSONArray();
            if (file.isFile()) {
                String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                if (!text.trim().isEmpty()) existing = new JSONArray(text);
            }
            JSONArray out = new JSONArray();
            for (int i = 0; i < existing.length(); i++) {
                JSONObject item = existing.optJSONObject(i);
                if (item == null) continue;
                if (module.equals(item.optString("module"))
                        && guest.equals(item.optString("guest"))
                        && process.equals(item.optString("process"))) {
                    continue;
                }
                out.put(item);
            }
            JSONObject entry = new JSONObject();
            entry.put("module", module);
            entry.put("guest", guest);
            entry.put("process", process);
            entry.put("ok", ok);
            entry.put("message", message == null ? "" : message);
            entry.put("time", System.currentTimeMillis());
            out.put(entry);
            while (out.length() > 100) out.remove(0);
            File temp = new File(file.getParentFile(), file.getName() + ".tmp");
            Files.write(temp.toPath(), out.toString().getBytes(StandardCharsets.UTF_8));
            if (!temp.renameTo(file)) {
                Files.write(file.toPath(), out.toString().getBytes(StandardCharsets.UTF_8));
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        } catch (Throwable ignored) {
        }
    }
}
