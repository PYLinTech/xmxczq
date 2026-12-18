package cn.pylin.xmxczq;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Process;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedModule;

public final class Hook extends XposedModule {

    private static final String PKG_SYSTEMUI = "com.android.systemui";
    private static final int MAX_FREEFORM = 256;
    private static final int WINDOWING_MODE_PINNED = 2;
    private static final int WINDOWING_MODE_FREEFORM = 5;
    private static final int DEFAULT_BOUNDS = 0xC0000000;
    private static final int ICON_CACHE_LIMIT = 512;

    private static final Hooker RETURN_MAX = new ConstHooker(MAX_FREEFORM);
    private static final Hooker RETURN_ZERO = new ConstHooker(0);
    private static final Hooker RETURN_TRUE = new ConstHooker(Boolean.TRUE);
    private static final Hooker RETURN_NULL = new ConstHooker(null);

    private static final String[] BLACKLIST_FIELDS = {
            "FREEFORM_BLACK_LIST",
            "sSmallWindowBlackList",
            "ABNORMAL_FREEFORM_BLACK_LIST",
            "START_FROM_FREEFORM_BLACK_LIST_ACTIVITY",
            "FOREGROUND_PIN_APP_BLACK_LIST"
    };

    private static final String[] BLACKLIST_SETTERS = {
            "setFreeformBlackList",
            "setAbnormalFreeformBlackList",
            "setStartFromFreeformBlackList",
            "setForegroundPinAppBlackList"
    };

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        if (!param.isSystemServer() && !PKG_SYSTEMUI.equals(param.getProcessName())) {
            detachIfSupported();
        }
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        installSystemServer(param.getClassLoader());
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!PKG_SYSTEMUI.equals(param.getPackageName())) return;
        installSystemUi(param.getClassLoader());
    }

    @Override
    public boolean onHotReloading(HotReloadingParam param) {
        return true;
    }

    @Override
    public void onHotReloaded(HotReloadedParam param) {
        ClassLoader targetCl = null;
        for (HookHandle h : param.getOldHookHandles()) {
            if (targetCl == null) {
                ClassLoader cl = h.getExecutable().getDeclaringClass().getClassLoader();
                if (cl != null) targetCl = cl;
            }
            h.unhook();
        }
        if (targetCl == null) {
            targetCl = ClassLoader.getSystemClassLoader();
        }
        if (param.isSystemServer()) {
            installSystemServer(targetCl);
        } else if (PKG_SYSTEMUI.equals(param.getProcessName())) {
            installSystemUi(targetCl);
        }
    }

    private void installSystemServer(ClassLoader cl) {
        hookFreeformCount(cl);
        hookForegroundPin(cl);
        Field[] atmsResizeFields = hookBlacklistAndResize(cl);
        hookUnifiedFreeform(cl, atmsResizeFields[0], atmsResizeFields[1]);
    }

    // 1. 解除多小窗数量上限（含游戏小窗）
    private void hookFreeformCount(ClassLoader cl) {
        Class<?> strategy = loadClass(cl, "com.android.server.wm.MiuiFreeFormStackDisplayStrategy");
        if (strategy != null) {
            hookMethods(strategy, "getMaxMiuiFreeFormStackCount", true, int.class, RETURN_MAX);

            Field fDefault = findField(strategy, "mDefaultMaxFreeformCount", int.class);
            Field fGame = findField(strategy, "mDefaultMaxGameFreeformCount", int.class);
            if (fDefault != null || fGame != null) {
                Hooker ctorHooker = new IntFieldsHooker(fDefault, fGame, MAX_FREEFORM);
                for (Constructor<?> ctor : strategy.getDeclaredConstructors()) {
                    try {
                        hook(ctor).intercept(ctorHooker);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        Class<?> manager = loadClass(cl, "com.android.server.wm.MiuiFreeFormManagerService");
        if (manager != null) {
            hookMethods(manager, "getGameFreeFormCount", false, int.class, RETURN_ZERO);
        }
    }

    // 2. 贴边小窗强制前台
    private void hookForegroundPin(ClassLoader cl) {
        Class<?> gesture = loadClass(cl, "com.android.server.wm.MiuiFreeFormGestureController");
        if (gesture != null) {
            hookMethods(gesture, "needForegroundPin", false, boolean.class, RETURN_TRUE);
        }
    }

    // 3. 零热路径 Hook 解除黑名单与非可缩放限制
    private Field[] hookBlacklistAndResize(ClassLoader cl) {
        Field fForceResize = null;
        Field fDevNonResize = null;
        Class<?> atms = loadClass(cl, "com.android.server.wm.ActivityTaskManagerService");
        if (atms != null) {
            fForceResize = findField(atms, "mForceResizableActivities", boolean.class);
            fDevNonResize = findField(atms, "mDevEnableNonResizableMultiWindow", boolean.class);
            if (fForceResize != null || fDevNonResize != null) {
                hookMethods(atms, "retrieveSettings", false, void.class,
                        new TrueFieldsHooker(fForceResize, fDevNonResize));
            }
        }

        Class<?> observer = loadClass(cl, "com.android.server.wm.WindowManagerService$SettingsObserver");
        if (observer != null) {
            hookMethods(observer, "updateForceResizableTasks", false, void.class, RETURN_NULL);
            hookMethods(observer, "updateDevEnableNonResizableMultiWindow", false, void.class, RETURN_NULL);
        }

        Class<?> adapter = loadClass(cl, "android.util.MiuiMultiWindowAdapter");
        if (adapter != null) {
            // 置为 true 让 getFreeformBlackList 原生无锁零分配返回 sEmptyList
            Field fDebug = findField(adapter, "sEnableBlackListAppFreeFormDebug", Boolean.class);
            if (fDebug != null && Modifier.isStatic(fDebug.getModifiers())) {
                try {
                    fDebug.set(null, Boolean.TRUE);
                } catch (Throwable ignored) {
                }
            }
            for (String fieldName : BLACKLIST_FIELDS) {
                Field f = findField(adapter, fieldName, null);
                if (f != null && Modifier.isStatic(f.getModifiers())) {
                    boolean cleared = false;
                    try {
                        Object cur = f.get(null);
                        if (cur instanceof List<?> list) {
                            list.clear();
                            cleared = true;
                        }
                    } catch (Throwable ignored) {
                    }
                    if (!cleared && f.getType().isAssignableFrom(ArrayList.class)) {
                        try {
                            f.set(null, new ArrayList<>(0));
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            // 仅拦云控回写 setter，8 个高频 getter 全部零 Hook
            for (String setter : BLACKLIST_SETTERS) {
                hookMethods(adapter, setter, false, void.class, RETURN_NULL);
            }
        }

        // 保持 isForceResizeable = true，使 packageSupportFreeform 亦原生返回 true
        hookMethods(loadClass(cl, "android.util.MiuiMultiWindowUtils"),
                "isForceResizeable", false, boolean.class, RETURN_TRUE);

        return new Field[]{fForceResize, fDevNonResize};
    }

    // 4 & 5. 统一纯白名单小窗启动（仅目标方有桌面图标才小窗）
    private void hookUnifiedFreeform(ClassLoader cl, Field fForceResize, Field fDevNonResize) {
        Class<?> starterCls = loadClass(cl, "com.android.server.wm.ActivityStarter");
        Class<?> reqCls = loadClass(cl, "com.android.server.wm.ActivityStarter$Request");
        Class<?> safeOptsCls = loadClass(cl, "com.android.server.wm.SafeActivityOptions");
        Class<?> atmsCls = loadClass(cl, "com.android.server.wm.ActivityTaskManagerService");
        Class<?> mwUtilsCls = loadClass(cl, "android.util.MiuiMultiWindowUtils");
        if (starterCls == null || reqCls == null || safeOptsCls == null || atmsCls == null || mwUtilsCls == null) {
            return;
        }

        Field fService = findField(starterCls, "mService", null);
        Field fContext = findField(atmsCls, "mContext", Context.class);
        Field fIntent = findField(reqCls, "intent", Intent.class);
        Field fActivityInfo = findField(reqCls, "activityInfo", ActivityInfo.class);
        Field fCallingPkg = findField(reqCls, "callingPackage", String.class);
        Field fRealCallingUid = findField(reqCls, "realCallingUid", int.class);
        Field fPendingIntent = findField(reqCls, "originatingPendingIntent", null);
        Field fRequestCode = findField(reqCls, "requestCode", int.class);
        Field fInTask = findField(reqCls, "inTask", null);
        Field fOptions = findField(reqCls, "activityOptions", null);
        Field fOrigOpts = findField(safeOptsCls, "mOriginalOptions", ActivityOptions.class);
        Field fCallerOpts = findField(safeOptsCls, "mCallerOptions", ActivityOptions.class);
        Field fWinMode = findField(ActivityOptions.class, "mLaunchWindowingMode", int.class);
        Method mMakeOpts = findExactMethod(mwUtilsCls, "makeActivityOptions",
                Context.class, String.class, int.class, int.class);
        Constructor<?> ctorSafeOpts = findExactCtor(safeOptsCls, ActivityOptions.class, int.class, int.class);

        if (fService == null || fContext == null || fIntent == null || fCallingPkg == null
                || fOptions == null || mMakeOpts == null || ctorSafeOpts == null) {
            return;
        }

        hookMethods(starterCls, "executeRequest", false, int.class, new UnifiedFreeformHooker(
                fService, fContext, fForceResize, fDevNonResize,
                fIntent, fActivityInfo, fCallingPkg, fRealCallingUid,
                fPendingIntent, fRequestCode, fInTask, fOptions, fOrigOpts, fCallerOpts,
                fWinMode, mMakeOpts, ctorSafeOpts));
    }

    // SystemUI：仅 2 个 Hook（通知点击原生无闪屏小窗 + 任意通知下拉小窗）
    private void installSystemUi(ClassLoader cl) {
        Class<?> mwUtilsCls = loadClass(cl, "android.util.MiuiMultiWindowUtils");
        if (mwUtilsCls != null) {
            Method mGetOpts2 = findExactMethod(mwUtilsCls, "getActivityOptions", Context.class, String.class);
            Method mMakeOpts = findExactMethod(mwUtilsCls, "makeActivityOptions",
                    Context.class, String.class, int.class, int.class);
            if (mGetOpts2 != null && mMakeOpts != null) {
                try {
                    hook(mGetOpts2).intercept(new NotifClickFreeformHooker(mMakeOpts));
                } catch (Throwable ignored) {
                }
            }
        }

        Class<?> rowInjector = loadClass(cl, "com.android.systemui.statusbar.notification.row.ExpandableNotificationRowInjector");
        if (rowInjector != null) {
            Field fCanSlide = findField(rowInjector, "canSlide", boolean.class);
            if (fCanSlide != null) {
                hookMethods(rowInjector, "updateMiniWindowBar", false, void.class,
                        new TrueFieldsHooker(fCanSlide, null));
            }
        }
    }

    private void hookMethods(Class<?> cls, String name, boolean prefix, Class<?> returnType, Hooker hooker) {
        if (cls == null) return;
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            boolean found = false;
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isAbstract(m.getModifiers())) continue;
                String mn = m.getName();
                if (!(prefix ? mn.startsWith(name) : mn.equals(name))) continue;
                if (returnType != null && m.getReturnType() != returnType) continue;
                try {
                    hook(m).intercept(hooker);
                    found = true;
                } catch (Throwable ignored) {
                }
            }
            if (found) break;
        }
    }

    private void detachIfSupported() {
        try {
            if (getApiVersion() >= API_102) {
                detach();
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean hasLauncherIcon(Context ctx, String pkg, ConcurrentHashMap<String, Boolean> cache) {
        if (pkg == null) return false;
        Boolean cached = cache.get(pkg);
        if (cached != null) return cached;
        boolean has = false;
        try {
            Intent query = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setPackage(pkg);
            has = ctx.getPackageManager().resolveActivity(query, 0) != null;
        } catch (Throwable ignored) {
        }
        if (cache.size() >= ICON_CACHE_LIMIT) {
            cache.clear();
        }
        cache.put(pkg, has);
        return has;
    }

    private static Class<?> loadClass(ClassLoader cl, String name) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findField(Class<?> cls, String name, Class<?> expectedType) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                if (expectedType != null && f.getType() != expectedType) return null;
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static Method findExactMethod(Class<?> cls, String name, Class<?>... params) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static Constructor<?> findExactCtor(Class<?> cls, Class<?>... params) {
        try {
            Constructor<?> c = cls.getDeclaredConstructor(params);
            c.setAccessible(true);
            return c;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class ConstHooker implements Hooker {
        private final Object value;

        ConstHooker(Object value) {
            this.value = value;
        }

        @Override
        public Object intercept(Chain chain) {
            return value;
        }
    }

    private static final class IntFieldsHooker implements Hooker {
        private final Field f1;
        private final Field f2;
        private final int value;

        IntFieldsHooker(Field f1, Field f2, int value) {
            this.f1 = f1;
            this.f2 = f2;
            this.value = value;
        }

        @Override
        public Object intercept(Chain chain) throws Throwable {
            Object res = chain.proceed();
            Object self = chain.getThisObject();
            if (self != null) {
                if (f1 != null) f1.setInt(self, value);
                if (f2 != null) f2.setInt(self, value);
            }
            return res;
        }
    }

    private static final class TrueFieldsHooker implements Hooker {
        private final Field f1;
        private final Field f2;

        TrueFieldsHooker(Field f1, Field f2) {
            this.f1 = f1;
            this.f2 = f2;
        }

        @Override
        public Object intercept(Chain chain) throws Throwable {
            Object res = chain.proceed();
            Object self = chain.getThisObject();
            if (self != null) {
                if (f1 != null) f1.setBoolean(self, true);
                if (f2 != null) f2.setBoolean(self, true);
            }
            return res;
        }
    }

    private static final class NotifClickFreeformHooker implements Hooker {
        private final Method mMakeOpts;
        private final ConcurrentHashMap<String, Boolean> iconCache = new ConcurrentHashMap<>(64);

        NotifClickFreeformHooker(Method mMakeOpts) {
            this.mMakeOpts = mMakeOpts;
        }

        @Override
        public Object intercept(Chain chain) throws Throwable {
            Object ctx = chain.getArg(0);
            String pkg = (String) chain.getArg(1);
            if (ctx instanceof Context c && hasLauncherIcon(c, pkg, iconCache)) {
                try {
                    Object opts = mMakeOpts.invoke(null, c, pkg, DEFAULT_BOUNDS, DEFAULT_BOUNDS);
                    if (opts != null) return opts;
                } catch (Throwable ignored) {
                }
            }
            return chain.proceed();
        }
    }

    private static final class UnifiedFreeformHooker implements Hooker {
        private final Field fService;
        private final Field fContext;
        private final Field fForceResize;
        private final Field fDevNonResize;
        private final Field fIntent;
        private final Field fActivityInfo;
        private final Field fCallingPkg;
        private final Field fRealCallingUid;
        private final Field fPendingIntent;
        private final Field fRequestCode;
        private final Field fInTask;
        private final Field fOptions;
        private final Field fOrigOpts;
        private final Field fCallerOpts;
        private final Field fWinMode;
        private final Method mMakeOpts;
        private final Constructor<?> ctorSafeOpts;
        private final ConcurrentHashMap<String, Boolean> iconCache = new ConcurrentHashMap<>(64);

        private volatile boolean atmsPatched;
        private volatile int systemUiUid = -1;
        private volatile int homeUid = -1;
        private volatile String homePkg;

        UnifiedFreeformHooker(
                Field fService, Field fContext, Field fForceResize, Field fDevNonResize,
                Field fIntent, Field fActivityInfo, Field fCallingPkg, Field fRealCallingUid,
                Field fPendingIntent, Field fRequestCode, Field fInTask, Field fOptions,
                Field fOrigOpts, Field fCallerOpts, Field fWinMode,
                Method mMakeOpts, Constructor<?> ctorSafeOpts) {
            this.fService = fService;
            this.fContext = fContext;
            this.fForceResize = fForceResize;
            this.fDevNonResize = fDevNonResize;
            this.fIntent = fIntent;
            this.fActivityInfo = fActivityInfo;
            this.fCallingPkg = fCallingPkg;
            this.fRealCallingUid = fRealCallingUid;
            this.fPendingIntent = fPendingIntent;
            this.fRequestCode = fRequestCode;
            this.fInTask = fInTask;
            this.fOptions = fOptions;
            this.fOrigOpts = fOrigOpts;
            this.fCallerOpts = fCallerOpts;
            this.fWinMode = fWinMode;
            this.mMakeOpts = mMakeOpts;
            this.ctorSafeOpts = ctorSafeOpts;
        }

        @Override
        public Object intercept(Chain chain) throws Throwable {
            try {
                Object req = chain.getArg(0);
                if (req != null) {
                    applyIfNeeded(chain.getThisObject(), req);
                }
            } catch (Throwable ignored) {
            }
            return chain.proceed();
        }

        private void applyIfNeeded(Object starter, Object req) throws Throwable {
            if (!atmsPatched) {
                patchAtmsOnce(starter);
            }

            boolean isPending = fPendingIntent != null && fPendingIntent.get(req) != null;
            ActivityInfo info = fActivityInfo != null ? (ActivityInfo) fActivityInfo.get(req) : null;
            String targetPkg = info != null ? info.packageName : null;

            // 95%+ 热路径：非通知且同 App 内跳自身界面，3 次字段读直接短路返回（零分配、零 PM 查询）
            String callingPkg = null;
            if (!isPending) {
                callingPkg = (String) fCallingPkg.get(req);
                if (callingPkg == null || callingPkg.equals(targetPkg)) return;
            }

            if (fInTask != null && fInTask.get(req) != null) return;

            Intent intent = (Intent) fIntent.get(req);
            if (intent == null || intent.hasCategory(Intent.CATEGORY_HOME)) return;

            if (targetPkg == null) {
                if (intent.getComponent() == null) return;
                targetPkg = intent.getComponent().getPackageName();
                if (!isPending && callingPkg.equals(targetPkg)) return;
            }

            Object safeOpts = fOptions.get(req);
            int balMode = 0;
            if (safeOpts != null) {
                ActivityOptions orig = fOrigOpts != null ? (ActivityOptions) fOrigOpts.get(safeOpts) : null;
                ActivityOptions caller = fCallerOpts != null ? (ActivityOptions) fCallerOpts.get(safeOpts) : null;
                if (isAlreadyMultiWindow(orig) || isAlreadyMultiWindow(caller)) return;
                if (caller != null) {
                    balMode = caller.getPendingIntentBackgroundActivityStartMode();
                }
                if (balMode == 0 && orig != null) {
                    balMode = orig.getPendingIntentBackgroundActivityStartMode();
                }
            }

            Object service = fService.get(starter);
            Context ctx = service != null ? (Context) fContext.get(service) : null;
            if (ctx == null) return;

            int realUid = fRealCallingUid != null ? fRealCallingUid.getInt(req) : -1;
            int sysUiUid = getSystemUiUid(ctx);
            boolean fromNotif = isPending && realUid > 0 && realUid == sysUiUid;

            if (!fromNotif) {
                ensureHomeResolved(ctx);
                if (realUid == 0 || realUid == Process.SHELL_UID
                        || (realUid > 0 && (realUid == sysUiUid || realUid == homeUid))) {
                    return;
                }
                if (callingPkg == null) {
                    callingPkg = (String) fCallingPkg.get(req);
                }
                if (callingPkg == null || callingPkg.equals(targetPkg)
                        || callingPkg.equals(homePkg) || PKG_SYSTEMUI.equals(callingPkg)) {
                    return;
                }
            }

            // 唯一白名单：目标方必须是有桌面图标的 App（内存缓存 O(1)）
            if (!hasLauncherIcon(ctx, targetPkg, iconCache)) return;

            if (!fromNotif && (fRequestCode == null || fRequestCode.getInt(req) < 0)) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }

            ActivityOptions freeform = (ActivityOptions) mMakeOpts.invoke(
                    null, ctx, targetPkg, DEFAULT_BOUNDS, DEFAULT_BOUNDS);
            if (freeform == null) return;

            if (balMode != 0) {
                freeform.setPendingIntentBackgroundActivityStartMode(balMode);
            }
            fOptions.set(req, ctorSafeOpts.newInstance(freeform, Process.myPid(), Process.SYSTEM_UID));
        }

        private void patchAtmsOnce(Object starter) {
            if (fForceResize == null && fDevNonResize == null) {
                atmsPatched = true;
                return;
            }
            try {
                Object service = fService.get(starter);
                if (service != null) {
                    if (fForceResize != null) fForceResize.setBoolean(service, true);
                    if (fDevNonResize != null) fDevNonResize.setBoolean(service, true);
                    atmsPatched = true;
                }
            } catch (Throwable ignored) {
                atmsPatched = true;
            }
        }

        private boolean isAlreadyMultiWindow(ActivityOptions opts) throws IllegalAccessException {
            if (opts == null || fWinMode == null) return false;
            int mode = fWinMode.getInt(opts);
            return mode == WINDOWING_MODE_FREEFORM || mode == WINDOWING_MODE_PINNED;
        }

        private int getSystemUiUid(Context ctx) {
            int uid = systemUiUid;
            if (uid > 0) return uid;
            try {
                uid = ctx.getPackageManager().getPackageUid(PKG_SYSTEMUI, 0);
                if (uid > 0) systemUiUid = uid;
            } catch (Throwable ignored) {
            }
            return uid;
        }

        private void ensureHomeResolved(Context ctx) {
            if (homePkg != null) return;
            try {
                Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
                ResolveInfo ri = ctx.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
                if (ri != null && ri.activityInfo != null) {
                    homePkg = ri.activityInfo.packageName;
                    if (ri.activityInfo.applicationInfo != null) {
                        homeUid = ri.activityInfo.applicationInfo.uid;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
