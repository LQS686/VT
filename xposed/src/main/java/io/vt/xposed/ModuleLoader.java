package io.vt.xposed;

import android.content.pm.ApplicationInfo;
import android.content.res.Resources;
import android.content.res.XResources;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import dalvik.system.PathClassLoader;

import de.robv.android.xposed.IXposedHookInitPackageResources;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_InitPackageResources;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** Loads legacy Xposed modules inside a guest process. */
final class ModuleLoader {
    private static final Set<String> LOADED_ZYGOTE = new HashSet<>();
    private static final Set<String> LOADED_PACKAGES = new HashSet<>();
    private static final java.util.Map<String, String> NATIVE_LIB_DIRS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private ModuleLoader() {
    }

    static String nativeLibDirFor(String packageName) {
        return NATIVE_LIB_DIRS.get(packageName);
    }

    static List<String> load(List<ModuleSpec> modules, ClassLoader guestClassLoader,
                             ApplicationInfo guestAppInfo, Resources guestResources,
                             String processName) {
        if (modules == null || modules.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> report = new ArrayList<>();
        String guestPackage = guestAppInfo == null ? "" : guestAppInfo.packageName;
        String loadKey = guestPackage + "@" + processName;
        synchronized (LOADED_PACKAGES) {
            if (!LOADED_PACKAGES.add(loadKey)) {
                return Collections.singletonList("该进程的模块已加载，跳过重复初始化");
            }
        }

        XC_LoadPackage.LoadPackageParam loadParam =
                new XC_LoadPackage.LoadPackageParam(new CopyOnWriteArraySet<>());
        loadParam.packageName = guestPackage;
        loadParam.processName = processName;
        loadParam.classLoader = guestClassLoader;
        loadParam.appInfo = guestAppInfo;
        loadParam.isFirstApplication = true;

        XResources xResources = null;
        if (guestResources != null) {
            try {
                xResources = new XResources(guestResources.getAssets(),
                        guestResources.getDisplayMetrics(), guestResources.getConfiguration());
            } catch (Throwable t) {
                XposedLog.log("Cannot create XResources: " + t);
            }
        }
        XC_InitPackageResources.InitPackageResourcesParam resParam =
                new XC_InitPackageResources.InitPackageResourcesParam(new CopyOnWriteArraySet<>());
        resParam.packageName = guestPackage;
        resParam.res = xResources;

        for (ModuleSpec module : modules) {
            String key = module.packageName + "@" + processName;
            try {
                int minApi = readMinApiVersion(module.apkPath);
                if (minApi > XposedInterface.LIB_API) {
                    String message = "[" + module.label + "] 需要 libxposed API " + minApi
                            + "，当前支持 " + XposedInterface.LIB_API;
                    XposedLog.log(message);
                    ModuleStatus.record(module.packageName, guestPackage, processName,
                            false, message);
                    report.add(message);
                    continue;
                }
                List<String> entries = readEntries(module.apkPath);
                if (entries.isEmpty()) {
                    String message = "[" + module.label + "] 未找到 assets/xposed_init 或 META-INF/xposed/java_init.list";
                    XposedLog.log(message);
                    ModuleStatus.record(module.packageName, guestPackage, processName,
                            false, message);
                    report.add(message);
                    continue;
                }
                ModuleClassLoader classLoader =
                        new ModuleClassLoader(module.apkPath, resolveNativeLibDir(module),
                                XposedRuntime.class.getClassLoader(), module.packageName);
                XposedLog.log("加载模块 " + module.label + " (" + module.packageName + "), entry=" + entries);
                String failure = null;
                for (String entry : entries) {
                    failure = loadEntry(module, entry, classLoader, loadParam, resParam, key);
                    if (failure != null) break;
                }
                if (failure == null) {
                    report.add(module.label + " 已加载");
                    ModuleStatus.record(module.packageName, guestPackage, processName,
                            true, "");
                } else {
                    report.add(module.label + " 加载失败: " + failure);
                    ModuleStatus.record(module.packageName, guestPackage, processName,
                            false, failure);
                }
            } catch (Throwable t) {
                String message = "[" + module.label + "] 加载失败: " + t;
                XposedLog.log(message);
                XposedLog.log(t);
                ModuleStatus.record(module.packageName, guestPackage, processName,
                        false, String.valueOf(t));
                report.add(message);
            }
        }
        if (!loadParam.packageName.isEmpty()) {
            XposedLog.log("派发 hookLoadPackage 回调: " + loadParam.packageName
                    + "@" + loadParam.processName);
            XposedBridge.dispatchLoadPackage(loadParam);
            XposedBridge.dispatchInitPackageResources(resParam);
        }
        return report;
    }

    private static String loadEntry(ModuleSpec module, String entry, ClassLoader classLoader,
                                    XC_LoadPackage.LoadPackageParam loadParam,
                                    XC_InitPackageResources.InitPackageResourcesParam resParam,
                                    String key) {
        try {
            Class<?> clazz = Class.forName(entry, true, classLoader);
            Object instance = clazz.getDeclaredConstructor().newInstance();
            boolean handled = false;

            if (instance instanceof XposedModule) {
                LibxposedBridge.attach((XposedModule) instance, module,
                        loadParam.processName, loadParam.appInfo, loadParam.classLoader);
                XposedLog.log("[" + module.label + "] libxposed 回调完成: "
                        + loadParam.packageName + "@" + loadParam.processName);
                handled = true;
            }
            if (!handled && instance instanceof IXposedHookZygoteInit) {
                synchronized (LOADED_ZYGOTE) {
                    if (LOADED_ZYGOTE.add(module.packageName + "@" + ProcessHandle.currentProcess())) {
                        IXposedHookZygoteInit.StartupParam startup = newStartupParam();
                        startup.modulePath = module.apkPath;
                        startup.startsSystemServer = false;
                        ((IXposedHookZygoteInit) instance).initZygote(startup);
                        XposedLog.log("[" + module.label + "] initZygote 完成");
                    }
                }
                handled = true;
            }
            if (!handled && instance instanceof IXposedHookLoadPackage) {
                ((IXposedHookLoadPackage) instance).handleLoadPackage(loadParam);
                XposedLog.log("[" + module.label + "] handleLoadPackage 完成: "
                        + loadParam.packageName + "@" + loadParam.processName);
                handled = true;
            }
            if (!handled && instance instanceof IXposedHookInitPackageResources) {
                if (resParam.res == null) {
                    XposedLog.log("[" + module.label + "] 资源替换跳过：无 guest Resources");
                } else {
                    ((IXposedHookInitPackageResources) instance)
                            .handleInitPackageResources(resParam);
                    XposedLog.log("[" + module.label + "] 资源回调完成（字符串替换有限支持）");
                }
                handled = true;
            }
            if (!handled) {
                XposedLog.log("[" + module.label + "] 入口 " + entry + " 未实现任何 Xposed 接口");
                return "入口未实现 Xposed 接口";
            }
            return null;
        } catch (Throwable t) {
            XposedLog.log("[" + module.label + "] 入口 " + entry + " 失败: " + t);
            XposedLog.log(t);
            return String.valueOf(t);
        }
    }

    private static IXposedHookZygoteInit.StartupParam newStartupParam() throws Exception {
        Constructor<IXposedHookZygoteInit.StartupParam> constructor =
                IXposedHookZygoteInit.StartupParam.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        return constructor.newInstance();
    }

    private static List<String> readEntries(String apkPath) throws IOException {
        try (ZipFile zip = new ZipFile(new File(apkPath))) {
            // LSPosed modules may ship both a legacy and a libxposed entry.
            // Prefer the libxposed entry when present to avoid double initialization.
            List<String> modern = new ArrayList<>();
            readEntry(zip, "META-INF/xposed/java_init.list", modern);
            if (!modern.isEmpty()) return modern;
            List<String> legacy = new ArrayList<>();
            readEntry(zip, "assets/xposed_init", legacy);
            return legacy;
        }
    }

    private static int readMinApiVersion(String apkPath) {
        try (ZipFile zip = new ZipFile(new File(apkPath))) {
            ZipEntry prop = zip.getEntry("META-INF/xposed/module.prop");
            if (prop == null) return 0;
            try (InputStream input = zip.getInputStream(prop);
                 BufferedReader reader = new BufferedReader(
                         new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.startsWith("minApiVersion")) {
                        int eq = line.indexOf('=');
                        if (eq > 0) return Integer.parseInt(line.substring(eq + 1).trim());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static void readEntry(ZipFile zip, String path, List<String> out) throws IOException {
        ZipEntry entry = zip.getEntry(path);
        if (entry == null) {
            return;
        }
        try (InputStream input = zip.getInputStream(entry);
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty() && !line.startsWith("#") && !out.contains(line)) {
                    out.add(line);
                }
            }
        }
    }

    private static final class ProcessHandle {
        static String currentProcess() {
            try {
                return android.app.Application.getProcessName();
            } catch (Throwable ignored) {
                return "";
            }
        }
    }

    /**
     * 模块 APK 的 native 库不一定被安装器解出（extractNativeLibs=false 时 lib 目录为空），
     * 而 libxposed 模块可能在自己的类里 System.loadLibrary。优先用已安装目录，
     * 否则从 APK 解压到宿主私有目录并交给模块 ClassLoader。
     */
    private static String resolveNativeLibDir(ModuleSpec module) {
        String installed = null;
        try {
            android.content.Context ctx = XposedRuntime.getContext();
            if (ctx != null) {
                ApplicationInfo info = ctx.getPackageManager()
                        .getApplicationInfo(module.packageName, 0);
                String dir = info == null ? null : info.nativeLibraryDir;
                if (dir != null && containsNativeLib(dir)) {
                    NATIVE_LIB_DIRS.put(module.packageName, dir);
                    return dir;
                }
                installed = dir;
            }
        } catch (Throwable ignored) {
        }
        try {
            android.content.Context ctx = XposedRuntime.getContext();
            if (ctx == null) return installed;
            File apk = new File(module.apkPath);
            File dir = new File(new File(ctx.getFilesDir(), "module_native"),
                    module.packageName + "_" + apk.length());
            String abi = null;
            java.util.List<String> libNames = new ArrayList<>();
            try (ZipFile zip = new ZipFile(module.apkPath)) {
                java.util.List<String> abis = new ArrayList<>();
                java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (!name.startsWith("lib/") || !name.endsWith(".so")) continue;
                    String[] parts = name.split("/");
                    if (parts.length != 3) continue;
                    if (!abis.contains(parts[1])) abis.add(parts[1]);
                }
                for (String supported : android.os.Build.SUPPORTED_ABIS) {
                    if (abis.contains(supported)) {
                        abi = supported;
                        break;
                    }
                }
                if (abi == null && !abis.isEmpty()) abi = abis.get(0);
                if (abi == null) return installed;
                String prefix = "lib/" + abi + "/";
                entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (!name.startsWith(prefix) || !name.endsWith(".so")) continue;
                    String fileName = name.substring(prefix.length());
                    if (fileName.contains("/")) continue;
                    libNames.add(fileName);
                }
                if (libNames.isEmpty()) return installed;
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                for (String fileName : libNames) {
                    File target = new File(dir, fileName);
                    if (target.isFile() && target.length() > 0) continue;
                    ZipEntry entry = zip.getEntry(prefix + fileName);
                    if (entry == null) continue;
                    File temp = new File(dir, fileName + ".tmp");
                    try (InputStream input = zip.getInputStream(entry);
                         FileOutputStream output = new FileOutputStream(temp)) {
                        byte[] buffer = new byte[8192];
                        int read;
                        while ((read = input.read(buffer)) != -1) {
                            output.write(buffer, 0, read);
                        }
                    }
                    if (!temp.renameTo(target)) {
                        //noinspection ResultOfMethodCallIgnored
                        target.delete();
                        //noinspection ResultOfMethodCallIgnored
                        temp.renameTo(target);
                    }
                }
            }
            XposedLog.log("模块 native 库: " + module.packageName + " abi=" + abi
                    + " libs=" + libNames + " dir=" + dir.getAbsolutePath());
            NATIVE_LIB_DIRS.put(module.packageName, dir.getAbsolutePath());
            return dir.getAbsolutePath();
        } catch (Throwable t) {
            XposedLog.log("模块 native 库解压失败 " + module.packageName + ": " + t);
            return installed;
        }
    }

    private static boolean containsNativeLib(String dir) {
        File[] files = new File(dir).listFiles();
        if (files == null) return false;
        for (File file : files) {
            if (file.isFile() && file.getName().endsWith(".so")) return true;
        }
        return false;
    }

    /** Child-first for module classes, parent-first for the Xposed API and platform classes. */
    static final class ModuleClassLoader extends PathClassLoader {
        private final String moduleApkPath;
        private final String modulePackage;
        private final String abi;
        private final Set<String> apkNativeEntries = new HashSet<>();

        ModuleClassLoader(String apkPath, String nativeLibDir, ClassLoader parent,
                          String packageName) {
            super(apkPath, nativeLibDir, parent);
            this.moduleApkPath = apkPath;
            this.modulePackage = packageName;
            this.abi = android.os.Build.SUPPORTED_ABIS.length > 0
                    ? android.os.Build.SUPPORTED_ABIS[0] : "arm64-v8a";
        }

        /**
         * 真机模块（extractNativeLibs=false）的 .so 直接从 APK 内加载，
         * 加载路径形如 …/base.apk!/lib/<abi>/lib.so。Dyyds 的 native 自检
         * 依赖该形态（解析自身 ELF/APK），解压到宿主目录会让它判"验证失败"。
         */
        @Override
        public String findLibrary(String name) {
            if ("com.ss.android.ugc.aweme.yyds".equals(modulePackage)) {
                String mapped = System.mapLibraryName(name);
                String entry = "lib/" + abi + "/" + mapped;
                synchronized (apkNativeEntries) {
                    if (apkNativeEntries.isEmpty()) apkNativeEntries.addAll(listNativeEntries());
                    if (apkNativeEntries.contains(entry)) {
                        return moduleApkPath + "!/" + entry;
                    }
                }
            }
            return super.findLibrary(name);
        }

        private List<String> listNativeEntries() {
            List<String> result = new ArrayList<>();
            try (ZipFile zip = new ZipFile(moduleApkPath)) {
                java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String n = entry.getName();
                    if (n.startsWith("lib/") && n.endsWith(".so")) result.add(n);
                }
            } catch (Throwable ignored) {
            }
            return result;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("de.robv.android.xposed.")
                    || name.startsWith("io.github.libxposed.")
                    || name.startsWith("android.")
                    || name.startsWith("androidx.annotation.")
                    || name.startsWith("java.")
                    || name.startsWith("javax.")
                    || name.startsWith("dalvik.")
                    || name.startsWith("sun.")
                    || name.startsWith("libcore.")
                    || name.startsWith("io.vt.xposed.")) {
                return super.loadClass(name, resolve);
            }
            synchronized (this) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    try {
                        loaded = findClass(name);
                    } catch (ClassNotFoundException ignored) {
                        loaded = super.loadClass(name, false);
                    }
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }
    }
}
