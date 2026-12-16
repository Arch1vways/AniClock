package dev.aniclock;

import android.graphics.Canvas;
import android.graphics.Rect;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedInterface.Hooker;
import io.github.libxposed.api.XposedModule;

/**
 * LSPosed entry point (libxposed API 102). Finds the lock screen root view and hands it to {@link ClockController}.
 * OriginOS: the keyguard comes from the vivo System UI plugin and is loaded lazily, so class loading is watched.
 * Other ROMs: AOSP's KeyguardStatusView is used as a fallback anchor.
 */
public final class HookEntry extends XposedModule {
    private static final String SYSTEMUI = "com.android.systemui";
    private static final String PLUGIN_PKG = "com.vivo.systemuiplugin";
    /** OriginOS lock screen root (vivo System UI plugin). */
    private static final String VIVO_KEYGUARD =
            "com.vivo.systemuiplugin.keyguard.legacy.keyguard.views.keyguardstyleos5.KeyguardOsView";
    private static final String AOSP_STATUS = "com.android.keyguard.KeyguardStatusView";
    private static final String STYLE_ROOT = "com.vivo.systemuiplugin.keyguard.time.style.";
    private static final String TIME_COMPONENT = STYLE_ROOT + "TimeComponent";
    private static final String AOD_REPO_IMPL =
            "com.vivo.systemuiplugin.keyguard.aod.data.KeyguardAodRepoImpl";
    private static final String TRANSITION_STATE =
            "com.vivo.systemuiplugin.keyguard.aod.data.TransitionState";
    private static final String AOD_INTERACTOR_IMPL =
            "com.vivo.systemuiplugin.keyguard.aod.interactor.IntegrationAodInteractorImpl";
    private static final String BLUR_APPLIER =
            "com.vivo.systemuiplugin.keyguard.time.material.applier.BlurApplier";
    private static final String MATERIAL_DELEGATOR =
            "com.vivo.systemuiplugin.keyguard.blur.VivoMaterialBlurDelegator";
    private static final String[] AOD_STATE_BINDERS = {
            "s1.S1StateViewBinder",
            "s2.S2StateViewBinder",
            "s3.S3StateViewBinder",
            "s5.S5StateViewBinder",
            "s6.S6StateViewBinder",
            "s7.S7StateViewBinder",
            "s8.S8StateViewBinder",
            "s9.S9StateViewBinder",
            "s10.S10StateViewBinder",
            "s11.S11StateViewBinder",
            "s12.S12StateViewBinder",
    };

    private static final AtomicBoolean WATCHING = new AtomicBoolean();
    private static final Set<Class<?>> INSTALLED = Collections.newSetFromMap(new WeakHashMap<Class<?>, Boolean>());
    private static final Set<ClassLoader> AOD_HOOKED_LOADERS =
            Collections.newSetFromMap(new WeakHashMap<ClassLoader, Boolean>());
    private static final ThreadLocal<Object> AOD_RECT_COMPONENT = new ThreadLocal<>();

    @Override public void onModuleLoaded(ModuleLoadedParam param) {
        xposed = this;
        ClockController.modulePath = getModuleApplicationInfo().sourceDir;   // the module APK
    }

    @Override public void onPackageReady(PackageReadyParam param) {
        String pkg = param.getPackageName();
        if (!SYSTEMUI.equals(pkg) && !PLUGIN_PKG.equals(pkg)) return;
        hookDraw();
        hookSetText();
        for (String name : new String[]{VIVO_KEYGUARD, AOSP_STATUS}) {
            try {
                install(Class.forName(name, false, param.getClassLoader()));
            } catch (Throwable ignored) {
                // not loaded in this class loader (yet); the watcher below catches it later
            }
        }
        if (WATCHING.compareAndSet(false, true)) {
            try {
                interceptMethods(ClassLoader.class, "loadClass", chain -> {
                    Object result = chain.proceed();
                    if (result instanceof Class) {
                        try {
                            Class<?> loaded = (Class<?>) result;
                            if (VIVO_KEYGUARD.equals(loaded.getName()) || isVivoAodClock(loaded)) install(loaded);
                        } catch (Throwable t) {
                            Log.e(ClockController.TAG, "class watcher", t);
                        }
                    }
                    return result;
                });
            } catch (Throwable ignored) {
                // without the watcher only classes already loaded are hooked
            }
        }
    }

    private static void install(Class<?> type) {
        synchronized (INSTALLED) {
            if (!INSTALLED.add(type)) return;
        }
        final boolean vendor = type.getName().startsWith("com.vivo.");
        Hooker onView = chain -> {
            Object result = chain.proceed();
            Object o = chain.getThisObject();
            if (o instanceof View) schedule((View) o, vendor);
            return result;
        };
        try {
            interceptConstructors(type, onView);
        } catch (Throwable ignored) {
            // the lifecycle hooks below still cover attachment
        }
        for (String method : new String[]{"onFinishInflate", "onAttachedToWindow", "onWindowVisibilityChanged"}) {
            try {
                interceptMethods(type, method, onView);
            } catch (Throwable ignored) {
                // skip this entry point
            }
        }
        if (VIVO_KEYGUARD.equals(type.getName())) {
            installOriginOsAodHooks(type.getClassLoader());
        }
    }

    private static void installOriginOsAodHooks(ClassLoader loader) {
        if (loader == null) return;
        synchronized (AOD_HOOKED_LOADERS) {
            if (!AOD_HOOKED_LOADERS.add(loader)) return;
        }
        try {
            Class<?> repo = Class.forName(AOD_REPO_IMPL, false, loader);
            Class<?> ts = Class.forName(TRANSITION_STATE, false, loader);
            // OriginOS 6: TransitionState.Companion.stateToStr(int)
            Object comp = null;
            Method toStr = null;
            try {
                Field compField = ts.getDeclaredField("Companion");
                compField.setAccessible(true);
                comp = compField.get(null);
                if (comp != null) toStr = comp.getClass().getMethod("stateToStr", int.class);
            } catch (Throwable ignored) { }
            final Object companion = comp;
            final Method stateToStr = toStr;

            // OriginOS 7: KeyguardAodRepoImpl.currentTransitionState (TransitionState with isTransitionToAod / isTransitionToKeyguard)
            Field curStateField = null;
            Method mToAod = null, mToKeyguard = null;
            try {
                curStateField = repo.getDeclaredField("currentTransitionState");
                curStateField.setAccessible(true);
            } catch (Throwable ignored) { }
            try { mToAod = ts.getMethod("isTransitionToAod"); } catch (Throwable ignored) { }
            try { mToKeyguard = ts.getMethod("isTransitionToKeyguard"); } catch (Throwable ignored) { }
            final Field fCurState = curStateField;
            final Method fToAod = mToAod, fToKeyguard = mToKeyguard;

            Hooker aodHook = chain -> {
                Object res = chain.proceed();
                try {
                    Boolean next = null;
                    List<Object> args = chain.getArgs();
                    if (stateToStr != null && companion != null
                            && !args.isEmpty() && args.get(0) instanceof Integer) {
                        Object sObj = stateToStr.invoke(companion, args.get(0));
                        String s = sObj instanceof String ? ((String) sObj).toLowerCase(Locale.ROOT) : "";
                        if (s.equals("aod") || s.equals("keyguard_to_aod")) next = Boolean.TRUE;
                        else if (s.equals("keyguard") || s.equals("aod_to_keyguard") || s.equals("no_keyguard")) next = Boolean.FALSE;
                    } else {
                        Object stateObj = (fCurState != null && chain.getThisObject() != null)
                                ? fCurState.get(chain.getThisObject()) : null;
                        if (stateObj != null) {
                            if (fToAod != null && Boolean.TRUE.equals(fToAod.invoke(stateObj))) next = Boolean.TRUE;
                            else if (fToKeyguard != null && Boolean.TRUE.equals(fToKeyguard.invoke(stateObj))) next = Boolean.FALSE;
                        }
                        if (next == null && !args.isEmpty() && args.get(0) instanceof Integer) {
                            int st = (Integer) args.get(0);
                            if (st == 1 || st == 3 || st == 6) next = Boolean.TRUE;
                            else if (st == 0 || st == 2 || st == 4 || st == 5 || st == 7) next = Boolean.FALSE;
                        }
                    }
                    if (next != null) ClockController.onAodStateChanged(next);
                } catch (Throwable ignored) { }
                return res;
            };
            interceptMethods(repo, "updateState", aodHook);
            try { interceptMethods(repo, "updateStateDirect", aodHook); } catch (Throwable ignored) { }
        } catch (Throwable ignored) { }

        try {
            Hooker binderHook = chain -> {
                List<Object> args = chain.getArgs();
                Object comp = args.isEmpty() ? null : args.get(0);
                Object prev = AOD_RECT_COMPONENT.get();
                AOD_RECT_COMPONENT.set(comp);
                try {
                    return chain.proceed();
                } finally {
                    if (prev == null) AOD_RECT_COMPONENT.remove();
                    else AOD_RECT_COMPONENT.set(prev);
                }
            };
            for (String rel : AOD_STATE_BINDERS) {
                try {
                    Class<?> binder = Class.forName(STYLE_ROOT + rel, false, loader);
                    for (Method m : binder.getDeclaredMethods()) {
                        String name = m.getName();
                        if (Modifier.isAbstract(m.getModifiers())) continue;
                        if (!(name.startsWith("updateAodPosition")
                                || name.startsWith("updateOS6TimeRealRect")
                                || name.startsWith("updateOS7TimeRealRect"))) continue;
                        Class<?>[] params = m.getParameterTypes();
                        if (params.length == 2 && (params[1] == boolean.class || params[1] == Boolean.class)) {
                            intercept(m, binderHook);
                        }
                    }
                } catch (Throwable ignored) { }
            }

            Class<?> interactorCls = Class.forName(AOD_INTERACTOR_IMPL, false, loader);
            Hooker rectHook = chain -> {
                try {
                    List<Object> args = chain.getArgs();
                    if (!args.isEmpty() && args.get(0) instanceof Rect) {
                        Rect trimmed = ClockController.trimAodTimeRect((Rect) args.get(0), AOD_RECT_COMPONENT.get());
                        if (trimmed != null) {
                            Object[] next = args.toArray();
                            next[0] = trimmed;
                            return chain.proceed(next);
                        }
                    }
                } catch (Throwable t) {
                    hookError("trim AOD time rect", t);
                }
                return chain.proceed();
            };
            // OriginOS 6 uses updateOS6TimeRealRect, OriginOS 7 uses updateOS7TimeRealRect
            for (String methodName : new String[]{"updateOS6TimeRealRect", "updateOS7TimeRealRect"}) {
                try {
                    interceptMethods(interactorCls, methodName, rectHook);
                } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            hookError("hook AOD rect trimmer", t);
        }

        // Catch dynamically inflated DOF clock layers (time_container_deep / timeViewDof) before their
        // first AOD or depth-effect frame so stock digits never draw on top of AniClock.
        try {
            Class<?> tc = Class.forName(TIME_COMPONENT, false, loader);
            Hooker dofInflateHook = chain -> {
                Object res = chain.proceed();
                try { ClockController.rescanAll(); } catch (Throwable ignored) { }
                return res;
            };
            for (String mName : new String[]{"loadDof", "initDofView", "setTimeViewDof", "load", "onStartedGoingToSleep"}) {
                try { interceptMethods(tc, mName, dofInflateHook); } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }

        // OriginOS 7 applies Vivo Liquid Glass / Vibrancy blur material to clock TextViews via
        // BlurApplier / VivoMaterialBlurDelegator, which breaks AnimatedImageDrawable rendering
        // inside ReplacementSpan (leaving the lock screen clock blank). Clear those effects whenever
        // OriginOS re-applies material onto an AniClock-owned TextView.
        try {
            Hooker materialHook = chain -> {
                Object res = chain.proceed();
                try {
                    for (Object arg : chain.getArgs()) {
                        if (arg instanceof TextView && ClockController.isTrackedPrimary((TextView) arg)) {
                            ClockController.clearOriginOsMaterial((TextView) arg);
                            break;
                        }
                    }
                } catch (Throwable ignored) { }
                return res;
            };
            try {
                Class<?> applier = Class.forName(BLUR_APPLIER, false, loader);
                interceptMethods(applier, "apply", materialHook);
            } catch (Throwable ignored) { }
            try {
                Class<?> delegator = Class.forName(MATERIAL_DELEGATOR, false, loader);
                for (String mName : new String[]{
                        "setMaterial", "setMaterialCustomized", "setLiquidGlassEffect",
                        "setLiquidGlassRimLightIfNeeded", "setMaterialDamageHardwareLayer",
                        "updateTimeBlurCustomized", "updateTimeBlurCustomized$default"}) {
                    try { interceptMethods(delegator, mName, materialHook); } catch (Throwable ignored) { }
                }
            } catch (Throwable ignored) { }
        } catch (Throwable ignored) { }
    }

    private static final AtomicBoolean DRAW_HOOKED = new AtomicBoolean(), SET_TEXT_HOOKED = new AtomicBoolean();

    private static void hookSetText() {
        if (!SET_TEXT_HOOKED.compareAndSet(false, true)) return;
        try {
            intercept(TextView.class.getDeclaredMethod("setText", CharSequence.class, TextView.BufferType.class), chain -> {
                Object r = chain.proceed();
                Object v = chain.getThisObject();
                if (v instanceof TextView) ClockController.onTrackedTextChanged((TextView) v);
                return r;
            });
        } catch (Throwable t) {
            hookError("setText hook", t);
        }
    }

    /**
     * The date next to the replaced clock is not drawn at all (instead of alpha 0 applied again by a check), so it
     * cannot show up for a moment when the system re-inflates, shows or fades it on screen on/off. Every other view
     * goes straight through; while nothing is blocked the check is a single volatile read.
     */
    private static void hookDraw() {
        if (!DRAW_HOOKED.compareAndSet(false, true)) return;
        Hooker skip = chain -> {
            Object v = chain.getThisObject();
            if (v instanceof View && ClockController.skipDraw((View) v)) return null;
            return chain.proceed();
        };
        try {
            intercept(View.class.getDeclaredMethod("draw", Canvas.class), skip);
            // ViewGroups without a background record only dispatchDraw, without a draw call
            intercept(ViewGroup.class.getDeclaredMethod("dispatchDraw", Canvas.class), skip);
            ClockController.drawHooked = true;
        } catch (Throwable t) {
            hookError("draw hooks (the date falls back to alpha 0)", t);
        }
    }

    /** View.post() on a not-yet-attached view runs once it is attached, so this also covers the constructor hook. */
    private static void schedule(final View view, final boolean vendor) {
        view.post(() -> {
            try {
                ConfigStore.ensure(view.getContext());
                ViewGroup host = vendor ? asGroup(view) : null;
                if (host == null) host = asGroup(view.getRootView());
                if (host != null) ClockController.attach(host, vendor);
            } catch (Throwable t) {
                Log.e(ClockController.TAG, "attach", t);   // never break the lock screen
            }
        });
    }

    private static ViewGroup asGroup(View v) {
        return v instanceof ViewGroup ? (ViewGroup) v : null;
    }

    /** Vivo loads AOD clock implementations lazily from the SystemUI plugin, often after the normal keyguard. */
    private static boolean isVivoAodClock(Class<?> type) {
        String name = type.getName().toLowerCase(java.util.Locale.ROOT);
        return View.class.isAssignableFrom(type)
                && name.startsWith("com.vivo.systemuiplugin.")
                && name.contains("aod")
                && (name.contains("clock") || name.contains("time"));
    }

    // ------------------------------------------------------------------ libxposed API 102 hooks

    private static final String HOOK_TAG = "AniClock";

    /** Framework interface of the loaded module, set in onModuleLoaded. */
    static volatile XposedInterface xposed;

    /** Intercepts one method or constructor: {@code hook(target).intercept(hooker)}. */
    static HookHandle intercept(Executable target, Hooker hooker) {
        XposedInterface x = xposed;
        if (x == null) throw new IllegalStateException("Xposed module is not loaded");
        return x.hook(target)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(hooker);
    }

    /** Every non-abstract method with this name declared by {@code type}; fails only if none could be hooked. */
    static List<HookHandle> interceptMethods(Class<?> type, String name, Hooker hooker) {
        List<Executable> targets = new ArrayList<>();
        for (Method m : type.getDeclaredMethods()) {
            if (m.getName().equals(name) && !Modifier.isAbstract(m.getModifiers())) targets.add(m);
        }
        return interceptAll(targets, hooker);
    }

    /** Every constructor declared by {@code type}; fails only if none could be hooked. */
    static List<HookHandle> interceptConstructors(Class<?> type, Hooker hooker) {
        List<Executable> targets = new ArrayList<>();
        for (Constructor<?> c : type.getDeclaredConstructors()) targets.add(c);
        return interceptAll(targets, hooker);
    }

    private static List<HookHandle> interceptAll(List<Executable> targets, Hooker hooker) {
        List<HookHandle> out = new ArrayList<>(targets.size());
        Throwable failure = null;
        for (Executable e : targets) {
            try {
                out.add(intercept(e, hooker));
            } catch (Throwable t) {
                failure = t;
                hookError("hook " + e, t);
            }
        }
        if (out.isEmpty() && failure != null) {
            if (failure instanceof Error) throw (Error) failure;
            throw failure instanceof RuntimeException ? (RuntimeException) failure : new RuntimeException(failure);
        }
        return out;
    }

    private static void hookError(String what, Throwable t) {
        XposedInterface x = xposed;
        if (x != null) x.log(Log.ERROR, HOOK_TAG, what, t);
        else Log.e(HOOK_TAG, what, t);
    }
}
