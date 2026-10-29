package android.content.res;

import android.util.DisplayMetrics;

import java.lang.reflect.Method;

/**
 * Minimal XModuleResources implementation for legacy modules that load resources from
 * their own APK. Resource IDs are the module APK's real IDs (no fake id remapping).
 */
public class XModuleResources extends Resources {
    private XModuleResources(AssetManager assets, DisplayMetrics metrics,
                             Configuration config) {
        super(assets, metrics, config);
    }

    public static XModuleResources createInstance(String modulePath, XResources origRes) {
        return createInstance(modulePath, (Resources) origRes);
    }

    public static XModuleResources createInstance(String modulePath, Resources origRes) {
        try {
            AssetManager assets = AssetManager.class.getDeclaredConstructor().newInstance();
            Method addAssetPath = AssetManager.class.getMethod("addAssetPath", String.class);
            addAssetPath.invoke(assets, modulePath);
            DisplayMetrics metrics = origRes != null
                    ? origRes.getDisplayMetrics() : Resources.getSystem().getDisplayMetrics();
            Configuration config = origRes != null
                    ? origRes.getConfiguration() : Resources.getSystem().getConfiguration();
            return new XModuleResources(assets, metrics, config);
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot create XModuleResources for " + modulePath, t);
        }
    }
}
