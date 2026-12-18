-keep public class cn.pylin.xmxczq.Hook {
    public <init>();
    public void onModuleLoaded(...);
    public void onSystemServerStarting(...);
    public void onPackageReady(...);
    public boolean onHotReloading(...);
    public void onHotReloaded(...);
}
-dontwarn io.github.libxposed.**
-dontwarn androidx.annotation.**
