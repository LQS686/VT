package de.robv.android.xposed;

import android.content.SharedPreferences;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Read-only SharedPreferences bridge. Module private storage is not readable across UIDs on
 * modern Android, so VT looks for a mirrored copy under the container's private files first.
 */
public class XSharedPreferences implements SharedPreferences {
    private static volatile File mirrorBase;
    private static final Set<String> MISSING_LOGGED =
            Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    private static final Set<String> BLOCKED_LOGGED =
            Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    /** Container-owned roots a File-based instance is allowed to read directly. */
    private static final Set<String> ALLOWED_ROOTS =
            Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    private final String packageName;
    private final String prefFileName;
    private final File directFile;
    private final Map<String, Object> values = new HashMap<>();
    private final List<OnSharedPreferenceChangeListener> listeners = new CopyOnWriteArrayList<>();
    private volatile long lastModified;
    private volatile boolean loaded;
    private volatile boolean missingFile;

    public XSharedPreferences(String packageName) {
        this(packageName, packageName + "_preferences");
    }

    public XSharedPreferences(String packageName, String prefFileName) {
        this.packageName = packageName;
        this.prefFileName = prefFileName;
        this.directFile = null;
    }

    public XSharedPreferences(File prefFile) {
        this.packageName = null;
        this.prefFileName = prefFile.getName();
        this.directFile = prefFile;
    }

    /** Must be called by the runtime with a container-wide preferences mirror directory. */
    public static void setMirrorBase(File dir) {
        mirrorBase = dir;
        addAllowedRoot(dir);
    }

    /**
     * Registers a container-owned data directory (e.g. the current Guest sandbox).
     * File-based reads outside these roots are never served from the host filesystem.
     */
    public static void addAllowedRoot(File dir) {
        if (dir == null) return;
        String path = canonicalPath(dir);
        if (path != null) ALLOWED_ROOTS.add(path);
    }

    private File resolveFile() {
        if (directFile != null) {
            if (isUnderAllowedRoot(directFile)) {
                return directFile;
            }
            // Modules sometimes hardcode /data/data/<module>/shared_prefs/... .
            // Serve the container mirror instead of the host module's private data.
            File mirrored = mirrorForRealPrefPath(directFile);
            if (mirrored != null) {
                logBlocked(directFile, "mapped to container mirror");
                return mirrored;
            }
            logBlocked(directFile, "denied (outside container roots)");
            return new File("/__vt_xsp_blocked__", prefFileName == null ? "blocked.xml" : prefFileName);
        }
        File base = mirrorBase;
        if (base != null && packageName != null) {
            return new File(new File(base, packageName), prefFileName + ".xml");
        }
        return packageName == null ? null
                : new File("/data/data/" + packageName + "/shared_prefs/" + prefFileName + ".xml");
    }

    private static boolean isUnderAllowedRoot(File file) {
        String path = canonicalPath(file);
        if (path == null) return false;
        for (String root : ALLOWED_ROOTS) {
            if (path.equals(root) || path.startsWith(root + File.separator)) return true;
        }
        return false;
    }

    private static String canonicalPath(File file) {
        try {
            return file.getCanonicalPath();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Maps /data/(data|user/0|user_de/0)/&lt;pkg&gt;/shared_prefs/&lt;name&gt; to the container mirror. */
    private static File mirrorForRealPrefPath(File file) {
        File base = mirrorBase;
        if (base == null) return null;
        String path = file.getAbsolutePath().replace('\\', '/');
        String[] roots = {"/data/data/", "/data/user/0/", "/data/user_de/0/"};
        for (String root : roots) {
            if (!path.startsWith(root)) continue;
            String rest = path.substring(root.length());
            int slash = rest.indexOf('/');
            if (slash <= 0) return null;
            String pkg = rest.substring(0, slash);
            String tail = rest.substring(slash + 1);
            if (!tail.startsWith("shared_prefs/")) return null;
            String name = tail.substring("shared_prefs/".length());
            if (name.isEmpty() || name.indexOf('/') >= 0) return null;
            return new File(new File(base, pkg), name);
        }
        return null;
    }

    private static void logBlocked(File file, String reason) {
        if (BLOCKED_LOGGED.size() >= 100) return;
        String path = file.getAbsolutePath();
        if (BLOCKED_LOGGED.add(path)) {
            io.vt.xposed.XposedLog.log("[XSharedPreferences] " + path + " " + reason);
        }
    }

    public synchronized void startLoad() {
        reload();
    }

    public synchronized boolean hasFileChanged() {
        File file = resolveFile();
        return file != null && file.lastModified() != lastModified;
    }

    public boolean makeWorldReadable() {
        return false;
    }

    public File getFile() {
        return resolveFile();
    }

    @Override
    public synchronized Map<String, ?> getAll() {
        ensureLoaded();
        return Collections.unmodifiableMap(new HashMap<>(values));
    }

    @Override
    public String getString(String key, String defValue) {
        ensureLoaded();
        logMissing(key);
        Object value = values.get(key);
        return value instanceof String ? (String) value : defValue;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Set<String> getStringSet(String key, Set<String> defValues) {
        ensureLoaded();
        logMissing(key);
        Object value = values.get(key);
        if (value instanceof Set) {
            return new HashSet<>((Set<String>) value);
        }
        return defValues;
    }

    @Override
    public int getInt(String key, int defValue) {
        ensureLoaded();
        logMissing(key);
        Object value = values.get(key);
        return value instanceof Integer ? (Integer) value : defValue;
    }

    @Override
    public long getLong(String key, long defValue) {
        ensureLoaded();
        logMissing(key);
        Object value = values.get(key);
        return value instanceof Long ? (Long) value : defValue;
    }

    @Override
    public float getFloat(String key, float defValue) {
        ensureLoaded();
        logMissing(key);
        Object value = values.get(key);
        return value instanceof Float ? (Float) value : defValue;
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        ensureLoaded();
        logMissing(key);
        Object value = values.get(key);
        return value instanceof Boolean ? (Boolean) value : defValue;
    }

    @Override
    public boolean contains(String key) {
        ensureLoaded();
        logMissing(key);
        return values.containsKey(key);
    }

    @Override
    public Editor edit() {
        throw new UnsupportedOperationException("XSharedPreferences is read-only");
    }

    @Override
    public synchronized void registerOnSharedPreferenceChangeListener(
            OnSharedPreferenceChangeListener listener) {
        listeners.add(listener);
    }

    @Override
    public synchronized void unregisterOnSharedPreferenceChangeListener(
            OnSharedPreferenceChangeListener listener) {
        listeners.remove(listener);
    }

    public synchronized void reload() {
        File file = resolveFile();
        if (file == null || !file.isFile()) {
            missingFile = true;
            values.clear();
            loaded = true;
            return;
        }
        missingFile = false;
        lastModified = file.lastModified();
        Map<String, Object> parsed = new HashMap<>();
        try (FileInputStream input = new FileInputStream(file)) {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(input, "utf-8");
            int event;
            String currentKey = null;
            while ((event = parser.next()) != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    String tag = parser.getName();
                    if ("string".equals(tag)) {
                        currentKey = parser.getAttributeValue(null, "name");
                        parsed.put(currentKey, parser.nextText());
                    } else if ("boolean".equals(tag)) {
                        parsed.put(parser.getAttributeValue(null, "name"),
                                Boolean.parseBoolean(parser.getAttributeValue(null, "value")));
                    } else if ("int".equals(tag)) {
                        parsed.put(parser.getAttributeValue(null, "name"),
                                Integer.parseInt(parser.getAttributeValue(null, "value")));
                    } else if ("long".equals(tag)) {
                        parsed.put(parser.getAttributeValue(null, "name"),
                                Long.parseLong(parser.getAttributeValue(null, "value")));
                    } else if ("float".equals(tag)) {
                        parsed.put(parser.getAttributeValue(null, "name"),
                                Float.parseFloat(parser.getAttributeValue(null, "value")));
                    } else if ("set".equals(tag)) {
                        currentKey = parser.getAttributeValue(null, "name");
                        Set<String> set = new HashSet<>();
                        int depth = parser.getDepth();
                        while (parser.next() != XmlPullParser.END_DOCUMENT
                                && !(parser.getEventType() == XmlPullParser.END_TAG
                                && parser.getDepth() == depth)) {
                            if (parser.getEventType() == XmlPullParser.START_TAG
                                    && "string".equals(parser.getName())) {
                                set.add(parser.nextText());
                            }
                        }
                        parsed.put(currentKey, set);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        values.clear();
        values.putAll(parsed);
        loaded = true;
    }

    private void ensureLoaded() {
        if (!loaded) {
            reload();
        }
    }

    private void logMissing(String key) {
        if (!missingFile || key == null) return;
        if (MISSING_LOGGED.size() >= 300) return;
        String id = packageName + "/" + prefFileName + ":" + key;
        if (MISSING_LOGGED.add(id)) {
            io.vt.xposed.XposedLog.log("[XSharedPreferences] missing " + id);
        }
    }
}
