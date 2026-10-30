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
                if (info != null) {
                    String libDir = ModuleLoader.nativeLibDirFor(module.packageName);
                    if (libDir == null) return info;
                    ApplicationInfo copy = new ApplicationInfo(info);
                    copy.nativeLibraryDir = libDir;
                    return copy;
                }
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
        // libxposed 语义：框架名用于模块判断宿主能力。VT 按 LSPosed 的
        // transaction/service 协议实现（ModuleServiceBinder），部分模块
        // （如 HookVip）按白名单 {LSPosed, Vector} 决定是否安装业务 Hook，
        // 报真实自名会让这些模块"加载成功但不生效"。
        return "LSPosed";
    }

    @Override
    public String getFrameworkVersion() {
        // 必须与 framework 名一致地报告 LSPosed 身份：Dyyds 等模块会校验
        // framework version/versionCode，报 VT 自己的 0.1.0 会让 native 自检
        // 判定"验证失败"并中止初始化。7912/2.2.1 是 LSPosed 2.2.1 的实际值。
        return "2.2.1";
    }

    @Override
    public long getFrameworkVersionCode() {
        return 7912L;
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
        XSharedPreferences prefs = new XSharedPreferences(module.packageName, group);
        File file = prefs.getFile();
        XposedLog.log("[libxposed] remote prefs " + module.packageName + "/" + group
                + " file=" + (file == null ? "null" : file.getAbsolutePath())
                + " exists=" + (file != null && file.isFile())
                + " size=" + (file != null && file.isFile() ? file.length() : -1));
        return prefs;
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
        final String installer;
        final java.util.concurrent.atomic.AtomicBoolean invocationLogged =
                new java.util.concurrent.atomic.AtomicBoolean();
        XC_MethodHook.Unhook unhook;

        HookSlot(Executable executable, String installer) {
            this.executable = executable;
            this.installer = installer;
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
                // 官方 libxposed 语义：Hook 完整替代原方法/构造体，原体只在
                // chain.proceed() 中执行。链必须在 before 阶段运行，结束后用
                // returnEarly 阻断 Hooker 中间的原方法调用，避免构造体执行两次。
                runChain(slot, param, constructor);
            }
        };
        slot.unhook = XposedBridge.hookMethod(slot.executable, callback);
    }

    private static void runChain(HookSlot slot, XC_MethodHook.MethodHookParam param,
                                 boolean constructor) {
        List<HookEntry> snapshot = new ArrayList<>(slot.entries);
        if (snapshot.isEmpty()) return;
        if (slot.invocationLogged.compareAndSet(false, true)) {
            XposedLog.log("[libxposed] hook 首次触发: " + slot.installer + " -> " + slot.executable);
        }
        ChainImpl chain = new ChainImpl(slot.executable, param, snapshot, constructor);
        try {
            Object result = chain.proceed();
            // proceed() 已同步执行原方法（LSPlant backup，非虚派发），框架不能再执行一次。
            if (constructor) {
                if (!chain.originalInvoked) {
                    // 未初始化的对象会让 Guest 立即崩溃且难以归因；官方语义下
                    // 正常模块的构造器 Hooker 必然 proceed，这里只兜底异常写法。
                    XposedLog.log("[libxposed] ctor 链未调用 proceed，框架兜底执行: " + slot.executable);
                    chain.invokeOriginalDirect();
                }
                param.setResult(null);
            } else {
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
        boolean originalInvoked;
        Object thisObject;
        Object[] args;
        int index;
        Object lastResult;

        ChainImpl(Executable executable, XC_MethodHook.MethodHookParam param,
                  List<HookEntry> entries, boolean constructor) {
            this.executable = executable;
            this.entries = entries;
            this.constructor = constructor;
            this.thisObject = param.thisObject;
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
                // 官方语义：proceed/proceed(newArgs) 用当前（可能已被 hooker 改写的）
                // 参数在 receiver 上执行原构造体，返回 receiver。
                originalInvoked = true;
                return XposedBridge.invokeOriginalMethod(executable, thisObject, args);
            }
            Method method = (Method) executable;
            if (java.lang.reflect.Modifier.isNative(method.getModifiers())) {
                // Container backup for native methods has no JNI registration; invoking it
                // throws UnsatisfiedLinkError. Let the hooker supply its own result.
                XposedLog.log("[libxposed] native proceed -> default: " + method);
                return defaultValue(method.getReturnType());
            }
            try {
                // 用 LSPlant 的 backup 执行“被 Hook 的那一个方法体”：非虚派发，
                // 不会像 Method.invoke 那样再次进入子类覆写导致生命周期重复执行。
                return XposedBridge.invokeOriginalMethod(method, thisObject, args);
            } catch (InvocationTargetException e) {
                throw e.getCause() == null ? e : e.getCause();
            }
        }

        private Object invokeOriginalDirect() throws Throwable {
            return invokeOriginal();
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
                    slot = new HookSlot(origin, bridge.module.label);
                    HOOKS.put(origin, slot);
                    install(slot);
                    XposedLog.log("[libxposed] hook 安装: " + bridge.module.label + " -> " + origin);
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
