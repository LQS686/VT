package io.vt.xposed;

import android.app.AppComponentFactory;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * Bridges the libxposed API (io.github.libxposed.api 101/102) onto VT's LSPlant hook engine.
 * Legacy de.robv hooks and libxposed hooks coexist; each libxposed executable gets one
 * legacy Hooker whose before callback drives the libxposed interceptor chain.
 */
final class LibxposedBridge implements XposedInterface {
    private static final Map<Executable, HookSlot> HOOKS = new ConcurrentHashMap<>();

    final ModuleSpec module;
    final ApplicationInfo moduleInfo;

    LibxposedBridge(ModuleSpec module, ApplicationInfo moduleInfo) {
        this.module = module;
        this.moduleInfo = moduleInfo;
    }

    static void attach(XposedModule instance, ModuleSpec module, String processName,
                       ApplicationInfo guestAppInfo, ClassLoader guestClassLoader) {
        ApplicationInfo moduleInfo = resolveModuleInfo(module);
        LibxposedBridge bridge = new LibxposedBridge(module, moduleInfo);
        instance.attachFramework(bridge, () -> {
        });
        instance.onModuleLoaded(new ModuleLoadedParamImpl(processName));
        instance.onPackageLoaded(new PackageLoadedParamImpl(
                guestAppInfo == null ? "" : guestAppInfo.packageName,
                guestAppInfo, true, guestClassLoader));
        if (guestAppInfo != null) {
            try {
                instance.onPackageReady(new PackageReadyParamImpl(
                        guestAppInfo.packageName, guestAppInfo, guestClassLoader));
            } catch (Throwable t) {
                XposedLog.log("[libxposed] onPackageReady failed: " + t);
            }
        }
        XposedLog.log("[libxposed] " + module.label + " attached api="
                + instance.getApiVersion() + " pkg="
                + (guestAppInfo == null ? "" : guestAppInfo.packageName));
    }

    private static ApplicationInfo resolveModuleInfo(ModuleSpec module) {
        try {
            android.content.Context ctx = XposedRuntime.getContext();
            if (ctx != null) {
                ApplicationInfo info = ctx.getPackageManager()
                        .getApplicationInfo(module.packageName, 0);
                if (info != null) return info;
            }
        } catch (Throwable ignored) {
        }
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = module.packageName;
        info.sourceDir = module.apkPath;
        info.name = module.label;
        return info;
    }

    @Override
    public String getFrameworkName() {
        return "VT";
    }

    @Override
    public String getFrameworkVersion() {
        return "0.1.0";
    }

    @Override
    public long getFrameworkVersionCode() {
        return 1L;
    }

    @Override
    public long getFrameworkProperties() {
        return PROP_CAP_REMOTE;
    }

    @Override
    public HookBuilder hook(Executable origin) {
        if (origin == null) throw new IllegalArgumentException("origin == null");
        return new HookBuilderImpl(this, origin);
    }

    @Override
    public HookBuilder hookClassInitializer(Class<?> origin) {
        try {
            Method clinit = origin.getDeclaredMethod("<clinit>");
            clinit.setAccessible(true);
            return new HookBuilderImpl(this, clinit);
        } catch (NoSuchMethodException e) {
            throw new io.github.libxposed.api.error.HookFailedError(
                    "class has no static initializer: " + origin.getName(), e);
        }
    }

    @Override
    public boolean deoptimize(Executable executable) {
        try {
            return VtNative.deoptimize(executable);
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public Invoker<?, Method> getInvoker(Method method) {
        return new MethodInvoker(method);
    }

    @Override
    public <T> CtorInvoker<T> getInvoker(Constructor<T> constructor) {
        return new CtorInvokerImpl<>(constructor);
    }

    @Override
    public void log(int priority, String tag, String msg) {
        XposedLog.log((tag == null || tag.isEmpty() ? "" : tag + ": ") + msg);
    }

    @Override
    public void log(int priority, String tag, String msg, Throwable tr) {
        log(priority, tag, msg);
        if (tr != null) XposedLog.log(tr);
    }

    @Override
    public ApplicationInfo getModuleApplicationInfo() {
        return moduleInfo;
    }

    @Override
    public SharedPreferences getRemotePreferences(String group) {
        return new XSharedPreferences(module.packageName, group);
    }

    @Override
    public String[] listRemoteFiles() {
        File[] files = remoteDir().listFiles();
        if (files == null) return new String[0];
        String[] names = new String[files.length];
        for (int i = 0; i < files.length; i++) names[i] = files[i].getName();
        return names;
    }

    @Override
    public ParcelFileDescriptor openRemoteFile(String name) throws FileNotFoundException {
        if (name == null || name.contains("/") || name.contains("\\")
                || ".".equals(name) || "..".equals(name)) {
            throw new FileNotFoundException("invalid remote file name: " + name);
        }
        File file = new File(remoteDir(), name);
        if (!file.isFile()) throw new FileNotFoundException(name);
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private File remoteDir() {
        File base = XposedRuntime.getPrefsMirrorDir();
        File dir = new File(base == null ? new File("/data/local/tmp") : base,
                "files/" + module.packageName);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    private static final class HookSlot {
        final Executable executable;
        final List<HookEntry> entries = new CopyOnWriteArrayList<>();
        XC_MethodHook.Unhook unhook;

        HookSlot(Executable executable) {
            this.executable = executable;
        }
    }

    private static final class HookEntry {
        volatile Hooker hooker;
        final int priority;
        final ExceptionMode mode;
        final String id;

        HookEntry(Hooker hooker, int priority, ExceptionMode mode, String id) {
            this.hooker = hooker;
            this.priority = priority;
            this.mode = mode;
            this.id = id;
        }
    }

    private static void install(HookSlot slot) {
        final boolean constructor = slot.executable instanceof Constructor;
        XC_MethodHook callback = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!constructor) runChain(slot, param, false);
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (constructor) runChain(slot, param, true);
            }
        };
        slot.unhook = XposedBridge.hookMethod(slot.executable, callback);
    }

    private static void runChain(HookSlot slot, XC_MethodHook.MethodHookParam param,
                                 boolean constructor) {
        List<HookEntry> snapshot = new ArrayList<>(slot.entries);
        if (snapshot.isEmpty()) return;
        ChainImpl chain = new ChainImpl(slot.executable, param, snapshot, constructor);
        try {
            Object result = chain.proceed();
            // Void methods (Activity lifecycle etc.) must not be re-invoked from inside their
            // own before-hook: that repeats lifecycle work. Let the framework run the original
            // after this callback; if the hooker never called proceed, the original is skipped.
            if (!constructor && (!chain.deferred || !chain.proceedCalled)) {
                param.setResult(result);
            }
        } catch (Throwable t) {
            if (hasUnsatisfiedLinkError(t)) {
                XposedLog.log("[libxposed] native failure caught, default result: " + t);
                param.setResult(defaultValue(
                        param.method instanceof Method
                                ? ((Method) param.method).getReturnType() : void.class));
                return;
            }
            param.setThrowable(t);
        }
    }

    private static final class ChainImpl implements Chain {
        final Executable executable;
        final List<HookEntry> entries;
        final boolean constructor;
        final boolean deferred;
        Object thisObject;
        Object[] args;
        int index;
        Object lastResult;
        boolean proceedCalled;

        ChainImpl(Executable executable, XC_MethodHook.MethodHookParam param,
                  List<HookEntry> entries, boolean constructor) {
            this.executable = executable;
            this.entries = entries;
            this.constructor = constructor;
            this.thisObject = param.thisObject;
            this.deferred = !constructor && executable instanceof Method
                    && ((Method) executable).getReturnType() == void.class;
            Object[] paramArgs = param.args;
            this.args = paramArgs == null ? new Object[0] : paramArgs.clone();
        }

        @Override
        public Executable getExecutable() {
            return executable;
        }

        @Override
        public Object getThisObject() {
            return thisObject;
        }

        @Override
        public List<Object> getArgs() {
            List<Object> list = new ArrayList<>(args.length);
            Collections.addAll(list, args);
            return Collections.unmodifiableList(list);
        }

        @Override
        public Object getArg(int i) {
            return args[i];
        }

        @Override
        public Object proceed() throws Throwable {
            if (index < entries.size()) {
                HookEntry entry = entries.get(index++);
                int before = index;
                try {
                    Object result = entry.hooker.intercept(this);
                    lastResult = result;
                    return result;
                } catch (Throwable t) {
                    ExceptionMode mode = entry.mode == ExceptionMode.DEFAULT
                            ? ExceptionMode.PROTECTIVE : entry.mode;
                    if (mode == ExceptionMode.PASSTHROUGH) throw t;
                    XposedLog.log("[libxposed] hooker failed on " + executable + ": " + t);
                    XposedLog.log(t);
                    if (index > before) return lastResult;
                    return proceed();
                }
            }
            if (deferred) {
                // Void methods (lifecycle callbacks etc.) must not be re-invoked from inside
                // their own before-hook; let the framework continue the original call after
                // this callback. Multiple modules can hook different layers safely.
                proceedCalled = true;
                lastResult = null;
                return null;
            }
            Object result = invokeOriginal();
            lastResult = result;
            return result;
        }

        @Override
        public Object proceed(Object[] newArgs) throws Throwable {
            if (newArgs != null) args = newArgs.clone();
            return proceed();
        }

        @Override
        public Object proceedWith(Object newThis) throws Throwable {
            thisObject = newThis;
            return proceed();
        }

        @Override
        public Object proceedWith(Object newThis, Object[] newArgs) throws Throwable {
            thisObject = newThis;
            if (newArgs != null) args = newArgs.clone();
            return proceed();
        }

        private Object invokeOriginal() throws Throwable {
            if (constructor) {
                // Constructor chains run after the original body; the instance is ready.
                return thisObject;
            }
            Method method = (Method) executable;
            if (java.lang.reflect.Modifier.isNative(method.getModifiers())) {
                // Container backup for native methods has no JNI registration; invoking it
                // throws UnsatisfiedLinkError. Let the hooker supply its own result.
                XposedLog.log("[libxposed] native proceed -> default: " + method);
                return defaultValue(method.getReturnType());
            }
            io.vt.xposed.Hooker.beginBypass();
            try {
                if (!java.lang.reflect.Modifier.isStatic(method.getModifiers())
                        && thisObject != null
                        && thisObject.getClass() != method.getDeclaringClass()) {
                    try {
                        java.lang.invoke.MethodHandle handle = java.lang.invoke.MethodHandles
                                .lookup()
                                .unreflectSpecial(method, method.getDeclaringClass())
                                .bindTo(thisObject);
                        return handle.invokeWithArguments(args);
                    } catch (Throwable ignored) {
                    }
                }
                return method.invoke(
                        java.lang.reflect.Modifier.isStatic(method.getModifiers())
                                ? null : thisObject, args);
            } catch (UnsatisfiedLinkError e) {
                XposedLog.log("[libxposed] native proceed failed, default: " + method);
                return defaultValue(method.getReturnType());
            } catch (InvocationTargetException e) {
                if (hasUnsatisfiedLinkError(e)) {
                    XposedLog.log("[libxposed] native failure in " + method + ", default");
                    return defaultValue(method.getReturnType());
                }
                throw e.getCause() == null ? e : e.getCause();
            } finally {
                io.vt.xposed.Hooker.endBypass();
            }
        }
    }

    private static boolean hasUnsatisfiedLinkError(Throwable t) {
        Throwable current = t;
        for (int i = 0; i < 8 && current != null; i++) {
            if (current instanceof UnsatisfiedLinkError) return true;
            current = current.getCause();
        }
        return false;
    }

    private static Object defaultValue(Class<?> type) {
        if (type == void.class) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return (char) 0;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }

    private static final class HookBuilderImpl implements HookBuilder {
        final LibxposedBridge bridge;
        final Executable origin;
        int priority = PRIORITY_DEFAULT;
        ExceptionMode mode = ExceptionMode.DEFAULT;
        String id;

        HookBuilderImpl(LibxposedBridge bridge, Executable origin) {
            this.bridge = bridge;
            this.origin = origin;
        }

        @Override
        public HookBuilder setPriority(int priority) {
            this.priority = priority;
            return this;
        }

        @Override
        public HookBuilder setExceptionMode(ExceptionMode mode) {
            this.mode = mode == null ? ExceptionMode.DEFAULT : mode;
            return this;
        }

        @Override
        public HookBuilder setId(String id) {
            this.id = id;
            return this;
        }

        @Override
        public HookHandle intercept(Hooker hooker) {
            if (hooker == null) throw new IllegalArgumentException("hooker == null");
            synchronized (LibxposedBridge.class) {
                HookSlot slot = HOOKS.get(origin);
                if (slot == null) {
                    slot = new HookSlot(origin);
                    HOOKS.put(origin, slot);
                    install(slot);
                }
                if (id != null) {
                    for (HookEntry existing : slot.entries) {
                        if (id.equals(existing.id)) {
                            existing.hooker = hooker;
                            return new HookHandleImpl(slot, existing);
                        }
                    }
                }
                HookEntry entry = new HookEntry(hooker, priority, mode, id);
                slot.entries.add(entry);
                sort(slot.entries);
                return new HookHandleImpl(slot, entry);
            }
        }

        private static void sort(List<HookEntry> entries) {
            Collections.sort(entries, new Comparator<HookEntry>() {
                @Override
                public int compare(HookEntry a, HookEntry b) {
                    return Integer.compare(b.priority, a.priority);
                }
            });
        }
    }

    private static final class HookHandleImpl implements HookHandle {
        final HookSlot slot;
        final HookEntry entry;

        HookHandleImpl(HookSlot slot, HookEntry entry) {
            this.slot = slot;
            this.entry = entry;
        }

        @Override
        public Executable getExecutable() {
            return slot.executable;
        }

        @Override
        public void unhook() {
            synchronized (LibxposedBridge.class) {
                slot.entries.remove(entry);
                if (slot.entries.isEmpty()) {
                    HOOKS.remove(slot.executable, slot);
                    XC_MethodHook.Unhook unhook = slot.unhook;
                    slot.unhook = null;
                    if (unhook != null) unhook.unhook();
                }
            }
        }

        @Override
        public String getId() {
            return entry.id;
        }

        @Override
        public HookHandle replaceHook(Hooker hooker) {
            if (hooker == null) throw new IllegalArgumentException("hooker == null");
            entry.hooker = hooker;
            return new HookHandleImpl(slot, entry);
        }
    }

    private final class MethodInvoker implements Invoker<MethodInvoker, Method> {
        final Method method;
        Type type = Type.ORIGIN;

        MethodInvoker(Method method) {
            this.method = method;
            method.setAccessible(true);
        }

        @Override
        public MethodInvoker setType(Type type) {
            this.type = type == null ? Type.ORIGIN : type;
            return this;
        }

        @Override
        public Object invoke(Object thisObject, Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
            io.vt.xposed.Hooker.beginBypass();
            try {
                return method.invoke(thisObject, args);
            } finally {
                io.vt.xposed.Hooker.endBypass();
            }
        }

        @Override
        public Object invokeSpecial(Object thisObject, Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
            return invoke(thisObject, args);
        }
    }

    private final class CtorInvokerImpl<T> implements CtorInvoker<T> {
        final Constructor<T> constructor;
        Type type = Type.ORIGIN;

        CtorInvokerImpl(Constructor<T> constructor) {
            this.constructor = constructor;
            constructor.setAccessible(true);
        }

        @Override
        public CtorInvoker<T> setType(Type type) {
            this.type = type == null ? Type.ORIGIN : type;
            return this;
        }

        @Override
        public Object invoke(Object thisObject, Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
            try {
                return newInstance(args);
            } catch (InstantiationException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public Object invokeSpecial(Object thisObject, Object... args)
                throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
            return invoke(thisObject, args);
        }

        @Override
        public T newInstance(Object... args)
                throws InvocationTargetException, IllegalArgumentException,
                IllegalAccessException, InstantiationException {
            io.vt.xposed.Hooker.beginBypass();
            try {
                return constructor.newInstance(args);
            } finally {
                io.vt.xposed.Hooker.endBypass();
            }
        }

        @Override
        public <U> U newInstanceSpecial(Class<U> subClass, Object... args)
                throws InvocationTargetException, IllegalArgumentException,
                IllegalAccessException, InstantiationException {
            io.vt.xposed.Hooker.beginBypass();
            try {
                return subClass.cast(constructor.newInstance(args));
            } finally {
                io.vt.xposed.Hooker.endBypass();
            }
        }
    }

    private static final class ModuleLoadedParamImpl
            implements XposedModuleInterface.ModuleLoadedParam {
        final String processName;

        ModuleLoadedParamImpl(String processName) {
            this.processName = processName == null ? "" : processName;
        }

        @Override
        public boolean isSystemServer() {
            return false;
        }

        @Override
        public String getProcessName() {
            return processName;
        }
    }

    private static class PackageLoadedParamImpl
            implements XposedModuleInterface.PackageLoadedParam {
        final String packageName;
        final ApplicationInfo applicationInfo;
        final ClassLoader classLoader;

        PackageLoadedParamImpl(String packageName, ApplicationInfo applicationInfo,
                               boolean first, ClassLoader classLoader) {
            this.packageName = packageName == null ? "" : packageName;
            this.applicationInfo = applicationInfo;
            this.classLoader = classLoader;
        }

        @Override
        public String getPackageName() {
            return packageName;
        }

        @Override
        public ApplicationInfo getApplicationInfo() {
            if (applicationInfo == null) {
                ApplicationInfo info = new ApplicationInfo();
                info.packageName = packageName;
                return info;
            }
            return applicationInfo;
        }

        @Override
        public boolean isFirstPackage() {
            return true;
        }

        @Override
        public ClassLoader getDefaultClassLoader() {
            return classLoader;
        }
    }

    private static final class PackageReadyParamImpl extends PackageLoadedParamImpl
            implements XposedModuleInterface.PackageReadyParam {
        final AppComponentFactory factory = new AppComponentFactory() {
        };

        PackageReadyParamImpl(String packageName, ApplicationInfo applicationInfo,
                              ClassLoader classLoader) {
            super(packageName, applicationInfo, true, classLoader);
        }

        @Override
        public ClassLoader getClassLoader() {
            return classLoader;
        }

        @Override
        public AppComponentFactory getAppComponentFactory() {
            return factory;
        }
    }
}
