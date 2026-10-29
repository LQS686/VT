package io.vt.samplelibxposed;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

import java.lang.reflect.Method;

public class ModuleMain extends XposedModule {
    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        log(4, "VT-LIBXPOSED", "onPackageLoaded " + param.getPackageName()
                + " api=" + getApiVersion());
        if (!"io.vt.sampleapp".equals(param.getPackageName())) {
            return;
        }
        try {
            Class<?> app = param.getDefaultClassLoader()
                    .loadClass("io.vt.sampleapp.SampleApp");
            Method appTag = app.getDeclaredMethod("appTag");
            appTag.setAccessible(true);
            hook(appTag).setId("appTag").intercept(chain -> {
                Object result = chain.proceed();
                return String.valueOf(result) + " | libxposed=true";
            });

            Class<?> activity = param.getDefaultClassLoader()
                    .loadClass("io.vt.sampleapp.MainActivity");
            Method getMessage = activity.getDeclaredMethod("getMessage");
            getMessage.setAccessible(true);
            hook(getMessage).intercept(chain -> {
                Object result = chain.proceed();
                return "【libxposed】" + result;
            });
            log(4, "VT-LIBXPOSED", "hooks installed");
        } catch (Throwable t) {
            log(6, "VT-LIBXPOSED", "hook failed", t);
        }
    }
}
