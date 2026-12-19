package cn.pylin.xmxczq;

import android.app.ActivityOptions;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.Display;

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
    private static final String KEY_WINDOWING_MODE = "android.activity.windowingMode";
    private static final String KEY_ANIM_TYPE = "android:activity.animType";
    private static final String KEY_REMOTE_ANIM = "android:activity.animRemoteAdapter";
    private static final String KEY_REMOTE_TRANSITION = "android:activity.remoteTransition";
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
        ClassLoader bootCl = Object.class.getClassLoader();
        ClassLoader targetCl = null;
        for (HookHandle h : param.getOldHookHandles()) {
            if (targetCl == null) {
                ClassLoader cl = h.getExecutable().getDeclaringClass().getClassLoader();
                if (cl != null && cl != bootCl) {
                    targetCl = cl;
                }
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
        hookCrossAppFreeform(cl, atmsResizeFields[0], atmsResizeFields[1]);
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

    // 3. 零热路径 Hook 解除黑名单与非可缩放限制（system_server）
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

        clearMiuiBlacklistAndForceResize(cl);
        return new Field[]{fForceResize, fDevNonResize};
    }

    // 清空当前进程内的 MIUI 小窗黑名单并强制 isForceResizeable = true（system_server 与 SystemUI 共用）
    private void clearMiuiBlacklistAndForceResize(ClassLoader cl) {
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
            // 仅拦云控回写 setter，高频 getter 全部零 Hook
            for (String setter : BLACKLIST_SETTERS) {
                hookMethods(adapter, setter, false, void.class, RETURN_NULL);
            }
        }

        // 保持 isForceResizeable = true，使 packageSupportFreeform 亦原生返回 true
        hookMethods(loadClass(cl, "android.util.MiuiMultiWindowUtils"),
                "isForceResizeable", false, boolean.class, RETURN_TRUE);
    }

    // 5. 纯跨应用跳转小窗：切在 startActivityUnchecked，直接复用系统已解析完的 resultTo / occludesParent / isActivityTypeHome / ActivityOptions
    private void hookCrossAppFreeform(ClassLoader cl, Field fForceResize, Field fDevNonResize) {
        Class<?> starterCls = loadClass(cl, "com.android.server.wm.ActivityStarter");
        Class<?> recordCls = loadClass(cl, "com.android.server.wm.ActivityRecord");
        Class<?> taskCls = loadClass(cl, "com.android.server.wm.Task");
        Class<?> atmsCls = loadClass(cl, "com.android.server.wm.ActivityTaskManagerService");
        Class<?> mwUtilsCls = loadClass(cl, "android.util.MiuiMultiWindowUtils");
        if (starterCls == null || recordCls == null || atmsCls == null || mwUtilsCls == null) {
            return;
        }

        Field fService = findField(starterCls, "mService", null);
        Field fContext = findField(atmsCls, "mContext", Context.class);
        Field fPackageName = findField(recordCls, "packageName", String.class);
        Field fIntent = findField(recordCls, "intent", Intent.class);
        Field fResultTo = findField(recordCls, "resultTo", recordCls);
        Method mOccludesParent = findExactMethod(recordCls, "occludesParent");
        Method mIsHome = findExactMethod(recordCls, "isActivityTypeHome");
        Field fWinMode = findField(ActivityOptions.class, "mLaunchWindowingMode", int.class);
        Method mMakeOpts = findExactMethod(mwUtilsCls, "makeActivityOptions",
                Context.class, String.class, int.class, int.class);

        if (fService == null || fContext == null || fPackageName == null || fIntent == null
                || fResultTo == null || mMakeOpts == null) {
            return;
        }

        for (Method m : starterCls.getDeclaredMethods()) {
            if (!"startActivityUnchecked".equals(m.getName()) || m.getReturnType() != int.class) continue;
            Class<?>[] pTypes = m.getParameterTypes();
            if (pTypes.length < 3 || pTypes[0] != recordCls || pTypes[1] != recordCls) continue;

            int optsIdx = -1;
            int inTaskIdx = -1;
            for (int i = 2; i < pTypes.length; i++) {
                if (optsIdx < 0 && pTypes[i] == ActivityOptions.class) optsIdx = i;
                else if (inTaskIdx < 0 && taskCls != null && pTypes[i] == taskCls) inTaskIdx = i;
            }
            if (optsIdx < 0) continue;

            try {
                hook(m).intercept(new CrossAppFreeformHooker(
                        fService, fContext, fForceResize, fDevNonResize,
                        fPackageName, fIntent, fResultTo, mOccludesParent, mIsHome,
                        fWinMode, mMakeOpts, optsIdx, inTaskIdx));
            } catch (Throwable ignored) {
            }
        }
    }

    // 4. SystemUI：通知无差异进小窗（黑名单同步放行 + 源头点击原生注入 + 任意通知下拉解锁）
    private void installSystemUi(ClassLoader cl) {
        clearMiuiBlacklistAndForceResize(cl);

        ConcurrentHashMap<String, Boolean> iconCache = new ConcurrentHashMap<>(64);
        Class<?> mwUtilsCls = loadClass(cl, "android.util.MiuiMultiWindowUtils");
        Method mMakeOpts = mwUtilsCls != null
                ? findExactMethod(mwUtilsCls, "makeActivityOptions",
                Context.class, String.class, int.class, int.class)
                : null;

        if (mMakeOpts != null) {
            // 4a. SystemUI 内 MiuiMultiWindowUtils.getActivityOptions 原生返回 null 时兜底补齐小窗选项
            hookMethods(mwUtilsCls, "getActivityOptions", false, ActivityOptions.class,
                    new MultiWindowOptsHooker(mMakeOpts, iconCache));

            // 4b. 通知点击唯一源头：记 PendingIntent 引用，在 sendAndReturnResult 指针 == 命中后直接合并原生小窗
            Class<?> notifStarter = loadClass(cl,
                    "com.android.systemui.statusbar.phone.StatusBarNotificationActivityStarter");
            if (notifStarter != null) {
                NotifSourceFreeformState state = new NotifSourceFreeformState(
                        findField(notifStarter, "mContext", Context.class), mMakeOpts, iconCache);
                hookMethods(notifStarter, "startNotificationIntent", false, null, state.captureHooker);
                hookMethods(PendingIntent.class, "sendAndReturnResult", false, int.class, state.sendHooker);
            }
        }

        // 4c. 通知下拉小窗彻底解锁（通知行 canSlide + NotificationSettingsManager 滑动白名单）
        Class<?> rowInjector = loadClass(cl,
                "com.android.systemui.statusbar.notification.row.ExpandableNotificationRowInjector");
        if (rowInjector != null) {
            Field fCanSlide = findField(rowInjector, "canSlide", boolean.class);
            if (fCanSlide != null) {
                hookMethods(rowInjector, "updateMiniWindowBar", false, void.class,
                        new TrueFieldsHooker(fCanSlide, null));
            }
            hookMethods(rowInjector, "canSlide", false, boolean.class, RETURN_TRUE);
            hookMethods(rowInjector, "getCanSlide", false, boolean.class, RETURN_TRUE);
        }

        Class<?> notifSettings = loadClass(cl,
                "com.android.systemui.statusbar.notification.NotificationSettingsManager");
        if (notifSettings == null) {
            notifSettings = loadClass(cl, "com.miui.systemui.NotificationSettingsManager");
        }
        if (notifSettings != null) {
            hookMethods(notifSettings, "canSlide", false, boolean.class, RETURN_TRUE);
            hookMethods(notifSettings, "canNotificationSlide", false, boolean.class, RETURN_TRUE);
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
        if (ctx == null || pkg == null) return false;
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

    private static final class MultiWindowOptsHooker implements Hooker {
        private final Method mMakeOpts;
        private final ConcurrentHashMap<String, Boolean> iconCache;

        MultiWindowOptsHooker(Method mMakeOpts, ConcurrentHashMap<String, Boolean> iconCache) {
            this.mMakeOpts = mMakeOpts;
            this.iconCache = iconCache;
        }

        @Override
        public Object intercept(Chain chain) throws Throwable {
            Object res = chain.proceed();
            if (res != null) return res;
            List<Object> args = chain.getArgs();
            if (args.size() >= 2 && args.get(0) instanceof Context c && args.get(1) instanceof String pkg
                    && hasLauncherIcon(c, pkg, iconCache)) {
                try {
                    Object opts = mMakeOpts.invoke(null, c, pkg, DEFAULT_BOUNDS, DEFAULT_BOUNDS);
                    if (opts != null) return opts;
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    }

    private static final class NotifSourceFreeformState {
        private final Field fStarterContext;
        private final Method mMakeOpts;
        private final ConcurrentHashMap<String, Boolean> iconCache;

        private volatile PendingIntent lastNotifPi;
        private volatile Context fallbackCtx;

        final Hooker captureHooker = new Hooker() {
            @Override
            public Object intercept(Chain chain) throws Throwable {
                for (Object arg : chain.getArgs()) {
                    if (arg instanceof PendingIntent pi) {
                        lastNotifPi = pi;
                        break;
                    }
                }
                if (fallbackCtx == null && fStarterContext != null) {
                    Object self = chain.getThisObject();
                    if (self != null) {
                        try {
                            Object ctx = fStarterContext.get(self);
                            if (ctx instanceof Context c) fallbackCtx = c;
                        } catch (Throwable ignored) {
                        }
                    }
                }
                return chain.proceed();
            }
        };

        final Hooker sendHooker = new Hooker() {
            @Override
            public Object intercept(Chain chain) throws Throwable {
                Object self = chain.getThisObject();
                if (self == null || self != lastNotifPi) {
                    return chain.proceed();
                }
                lastNotifPi = null;

                Class<?>[] pTypes = chain.getExecutable().getParameterTypes();
                int bundleIdx = -1;
                for (int i = pTypes.length - 1; i >= 0; i--) {
                    if (pTypes[i] == Bundle.class) {
                        bundleIdx = i;
                        break;
                    }
                }
                if (bundleIdx < 0) {
                    return chain.proceed();
                }

                Bundle orig = chain.getArg(bundleIdx) instanceof Bundle b ? b : null;
                if (orig != null) {
                    int mode = orig.getInt(KEY_WINDOWING_MODE, 0);
                    if (mode == WINDOWING_MODE_FREEFORM || mode == WINDOWING_MODE_PINNED) {
                        return chain.proceed();
                    }
                }

                Context ctx = pTypes.length > 0 && chain.getArg(0) instanceof Context c ? c : fallbackCtx;
                String pkg = ((PendingIntent) self).getCreatorPackage();
                if (ctx != null && hasLauncherIcon(ctx, pkg, iconCache)) {
                    try {
                        ActivityOptions opts = (ActivityOptions) mMakeOpts.invoke(
                                null, ctx, pkg, DEFAULT_BOUNDS, DEFAULT_BOUNDS);
                        if (opts != null) {
                            Bundle merged = orig != null ? new Bundle(orig) : new Bundle();
                            merged.remove(KEY_ANIM_TYPE);
                            merged.remove(KEY_REMOTE_ANIM);
                            merged.remove(KEY_REMOTE_TRANSITION);
                            merged.putAll(opts.toBundle());
                            Object[] args = chain.getArgs().toArray();
                            args[bundleIdx] = merged;
                            return chain.proceed(args);
                        }
                    } catch (Throwable ignored) {
                    }
                }
                return chain.proceed();
            }
        };

        NotifSourceFreeformState(Field fStarterContext, Method mMakeOpts,
                                 ConcurrentHashMap<String, Boolean> iconCache) {
            this.fStarterContext = fStarterContext;
            this.mMakeOpts = mMakeOpts;
            this.iconCache = iconCache;
        }
    }

    private static final class CrossAppFreeformHooker implements Hooker {
        private final Field fService;
        private final Field fContext;
        private final Field fForceResize;
        private final Field fDevNonResize;
        private final Field fPackageName;
        private final Field fIntent;
        private final Field fResultTo;
        private final Method mOccludesParent;
        private final Method mIsHome;
        private final Field fWinMode;
        private final Method mMakeOpts;
        private final int optsIdx;
        private final int inTaskIdx;
        private final ConcurrentHashMap<String, Boolean> iconCache = new ConcurrentHashMap<>(64);

        private volatile boolean atmsPatched;

        CrossAppFreeformHooker(
                Field fService, Field fContext, Field fForceResize, Field fDevNonResize,
                Field fPackageName, Field fIntent, Field fResultTo,
                Method mOccludesParent, Method mIsHome, Field fWinMode,
                Method mMakeOpts, int optsIdx, int inTaskIdx) {
            this.fService = fService;
            this.fContext = fContext;
            this.fForceResize = fForceResize;
            this.fDevNonResize = fDevNonResize;
            this.fPackageName = fPackageName;
            this.fIntent = fIntent;
            this.fResultTo = fResultTo;
            this.mOccludesParent = mOccludesParent;
            this.mIsHome = mIsHome;
            this.fWinMode = fWinMode;
            this.mMakeOpts = mMakeOpts;
            this.optsIdx = optsIdx;
            this.inTaskIdx = inTaskIdx;
        }

        @Override
        public Object intercept(Chain chain) throws Throwable {
            ActivityOptions replacement = null;
            try {
                replacement = resolveFreeformOptions(chain);
            } catch (Throwable ignored) {
            }
            if (replacement != null) {
                Object[] args = chain.getArgs().toArray();
                args[optsIdx] = replacement;
                return chain.proceed(args);
            }
            return chain.proceed();
        }

        private ActivityOptions resolveFreeformOptions(Chain chain) throws Throwable {
            Object starter = chain.getThisObject();
            if (!atmsPatched) {
                patchAtmsOnce(starter);
            }

            Object r = chain.getArg(0);
            Object source = chain.getArg(1);
            if (r == null || source == null) return null;
            if (inTaskIdx >= 0 && chain.getArg(inTaskIdx) != null) return null;

            // 95%+ 热路径：同 App 内跳自身界面，直接短路返回
            String targetPkg = (String) fPackageName.get(r);
            String sourcePkg = (String) fPackageName.get(source);
            if (targetPkg == null || targetPkg.equals(sourcePkg)) return null;

            // 放行所有需要回调的启动（含直接 startActivityForResult 与多跳 FLAG_ACTIVITY_FORWARD_RESULT 接力）
            if (fResultTo.get(r) != null) return null;

            // 放行桌面（含第三方桌面）与 SystemUI 发起
            if (PKG_SYSTEMUI.equals(sourcePkg)
                    || (mIsHome != null && Boolean.TRUE.equals(mIsHome.invoke(source)))) {
                return null;
            }

            // 放行透明中转页与弹窗/对话框式 Activity
            if (mOccludesParent != null && !Boolean.TRUE.equals(mOccludesParent.invoke(r))) {
                return null;
            }

            Intent intent = (Intent) fIntent.get(r);
            if (intent == null || intent.hasCategory(Intent.CATEGORY_HOME)) return null;

            ActivityOptions orig = chain.getArg(optsIdx) instanceof ActivityOptions ao ? ao : null;
            if (isAlreadyMultiWindow(orig)) return null;

            Object service = fService.get(starter);
            Context ctx = service != null ? (Context) fContext.get(service) : null;
            if (ctx == null || !hasLauncherIcon(ctx, targetPkg, iconCache)) return null;

            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ActivityOptions freeform = (ActivityOptions) mMakeOpts.invoke(
                    null, ctx, targetPkg, DEFAULT_BOUNDS, DEFAULT_BOUNDS);
            if (freeform == null) return null;

            if (orig != null) {
                copyLaunchAndBalOptions(freeform, orig);
            }
            return freeform;
        }

        private static void copyLaunchAndBalOptions(ActivityOptions dst, ActivityOptions orig) {
            int displayId = orig.getLaunchDisplayId();
            if (displayId != Display.INVALID_DISPLAY) {
                dst.setLaunchDisplayId(displayId);
            }
            int callerBal = orig.getPendingIntentBackgroundActivityStartMode();
            if (callerBal != 0) {
                dst.setPendingIntentBackgroundActivityStartMode(callerBal);
            }
            int creatorBal = orig.getPendingIntentCreatorBackgroundActivityStartMode();
            if (creatorBal != 0) {
                dst.setPendingIntentCreatorBackgroundActivityStartMode(creatorBal);
            }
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
    }
}
