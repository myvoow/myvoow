/*
 * Block Blast patches (Morphe). Licensed under the GNU General Public License v3.0.
 */
package app.blockblast.extension;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Score multiplier.
 *
 * <p>The game logic of Block Blast runs in Cocos JavaScript that ships encrypted, so it is not
 * patched. Instead this class evaluates a small script in the running JS engine, through the
 * engine's own bridge ({@code Cocos2dxJavascriptJavaBridge.evalString}). The script looks for
 * number fields named like a score (score, _score, curScore...) on the live components, their
 * models and the registered singletons, and turns them into accessors: every increase is
 * multiplied. Best score and combo fields are left alone, so the best score is simply saved
 * from the multiplied score.</p>
 *
 * <p>A hidden zone in the top right corner opens {@link ScorePanel} after 5 taps within 2
 * seconds. The zone never consumes touches: the game still gets them.</p>
 */
@SuppressWarnings("unused")
public final class ScoreMod {
    static final String TAG = "BlockBlastPatches";

    private static final String GAME_ACTIVITY = "org.cocos2dx.javascript.AppActivity";
    private static final String PREFS = "blockblast_patches";
    private static final String KEY_MULTIPLIER = "score_multiplier";
    private static final Object TRIGGER_TAG = "blockblast_patches_trigger";

    static final float MIN = 1f;
    static final float MAX = 1000f;

    private static final int TRIGGER_DP = 60;
    private static final int TRIGGER_TAPS = 5;
    private static final long TRIGGER_WINDOW_MS = 2000;

    private static final long INJECT_DELAY_MS = 4000;
    private static final int INJECT_TRIES = 15;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<Application, Boolean> REGISTERED =
            Collections.synchronizedMap(new WeakHashMap<Application, Boolean>());

    private static Context appContext;
    private static float multiplier = MIN;
    private static WeakReference<Activity> gameActivity = new WeakReference<Activity>(null);
    private static int injectTries;

    /** Last state sent by the script (JSON), null until the script ran once. */
    static volatile String report;
    /** Why the engine could not be reached, null when it could. */
    static volatile String engineError;

    private ScoreMod() {
    }

    /** Called by {@link ModInit} when the app starts. */
    static void init(Context context) {
        final Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        appContext = app;
        multiplier = clamp(app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(KEY_MULTIPLIER, MIN));
        register(app);
        // The NetEase wrapper swaps the Application object while the app starts: register on
        // the final one too.
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                register(app.getApplicationContext());
            }
        });
    }

    private static void register(Context context) {
        if (!(context instanceof Application)) return;
        Application application = (Application) context;
        if (REGISTERED.put(application, Boolean.TRUE) != null) return;
        application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityResumed(Activity activity) {
                try {
                    onGameResumed(activity);
                } catch (Throwable t) {
                    Log.e(TAG, "Score multiplier: resume", t);
                }
            }

            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
            }

            @Override
            public void onActivityStarted(Activity activity) {
            }

            @Override
            public void onActivityPaused(Activity activity) {
            }

            @Override
            public void onActivityStopped(Activity activity) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
            }
        });
    }

    private static void onGameResumed(Activity activity) {
        if (!GAME_ACTIVITY.equals(activity.getClass().getName())) return;
        gameActivity = new WeakReference<Activity>(activity);
        attachTrigger(activity);
        if (multiplier != MIN && report == null) {
            injectTries = 0;
            scheduleInjection();
        }
    }

    // ---- Multiplier ----

    static float get() {
        return multiplier;
    }

    static void set(float value) {
        multiplier = clamp(value);
        if (appContext != null) {
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putFloat(KEY_MULTIPLIER, multiplier).apply();
        }
        inject();
    }

    static float clamp(float value) {
        if (Float.isNaN(value) || value < MIN) return MIN;
        return Math.min(value, MAX);
    }

    static String format(float value) {
        if (value == Math.rint(value)) return "x" + (long) value;
        String s = String.format(java.util.Locale.US, "%.2f", value);
        while (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        return "x" + s;
    }

    // ---- JS engine ----

    /** Injects the script until it reports, as the engine may not be ready at first. */
    private static void scheduleInjection() {
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (report != null || injectTries++ >= INJECT_TRIES) return;
                inject();
                scheduleInjection();
            }
        }, INJECT_DELAY_MS);
    }

    /** Installs the hooks if needed and sets the multiplier in the running game. */
    static void inject() {
        Activity activity = gameActivity.get();
        if (activity == null) return;
        String m = String.valueOf(multiplier);
        eval(activity, HOOK_SCRIPT.replace("__BBM__", m));
    }

    /** Called by the script, on the GL thread, through jsb.reflection.callStaticMethod. */
    public static void onJsReport(String json) {
        report = json;
    }

    /** Evaluates JS on the engine thread. Returns false if the engine bridge was not found. */
    static boolean eval(Activity activity, final String js) {
        final Method evalString;
        try {
            Class<?> bridge = Class.forName("org.cocos2dx.lib.Cocos2dxJavascriptJavaBridge", true,
                    activity.getClassLoader());
            evalString = bridge.getMethod("evalString", String.class);
        } catch (Throwable t) {
            engineError = "pont JS introuvable (" + t.getClass().getSimpleName() + ")";
            Log.e(TAG, "Score multiplier: " + engineError, t);
            return false;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    evalString.invoke(null, js);
                } catch (Throwable t) {
                    engineError = "evalString a échoué (" + t.getClass().getSimpleName() + ")";
                    Log.e(TAG, "Score multiplier: evalString", t);
                }
            }
        };
        if (!runOnGlThread(activity, task)) {
            engineError = "thread du moteur introuvable";
            Log.e(TAG, "Score multiplier: " + engineError);
            return false;
        }
        engineError = null;
        return true;
    }

    private static boolean runOnGlThread(Activity activity, Runnable task) {
        try {
            activity.getClass().getMethod("runOnGLThread", Runnable.class).invoke(activity, task);
            return true;
        } catch (Throwable ignored) {
        }
        try {
            Class.forName("org.cocos2dx.lib.Cocos2dxHelper", true, activity.getClassLoader())
                    .getMethod("runOnGLThread", Runnable.class).invoke(null, task);
            return true;
        } catch (Throwable ignored) {
        }
        try {
            Object view = Class.forName("org.cocos2dx.lib.Cocos2dxGLSurfaceView", true,
                    activity.getClassLoader()).getMethod("getInstance").invoke(null);
            if (view instanceof GLSurfaceView) {
                ((GLSurfaceView) view).queueEvent(task);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ---- Hidden trigger ----

    static int dp(Context context, float value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                context.getResources().getDisplayMetrics());
    }

    private static void attachTrigger(Activity activity) {
        ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
        View trigger = decor.findViewWithTag(TRIGGER_TAG);
        if (trigger == null) {
            trigger = new Trigger(activity);
            trigger.setTag(TRIGGER_TAG);
            int size = dp(activity, TRIGGER_DP);
            decor.addView(trigger, new FrameLayout.LayoutParams(size, size, Gravity.TOP | Gravity.RIGHT));
        }
        // Last child gets touches first.
        trigger.bringToFront();
    }

    /** Invisible zone that counts taps and lets every touch through to the game. */
    private static final class Trigger extends View {
        private final Activity activity;
        private long firstTap;
        private int taps;

        Trigger(Activity activity) {
            super(activity);
            this.activity = activity;
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                long now = SystemClock.uptimeMillis();
                if (taps == 0 || now - firstTap > TRIGGER_WINDOW_MS) {
                    firstTap = now;
                    taps = 1;
                } else if (++taps >= TRIGGER_TAPS) {
                    taps = 0;
                    try {
                        ScorePanel.show(activity);
                    } catch (Throwable t) {
                        Log.e(TAG, "Score multiplier: panel", t);
                    }
                }
            }
            // Not consumed: the touch goes on to the views below (game, settings button...).
            return false;
        }
    }

    // ---- Script injected in the JS engine. __BBM__ is replaced with the multiplier. ----

    private static final String HOOK_SCRIPT =
            "(function (M) {\n" +
            "  try {\n" +
            "    var g = typeof window !== 'undefined' ? window : globalThis;\n" +
            "    if (typeof cc === 'undefined' || !cc.director || !cc.director.getScene || !cc.director.getScene()) return;\n" +
            "    var mod = g.__bbmod;\n" +
            "    if (mod) { mod.mult = M; mod.last = ''; mod.scan(); return; }\n" +
            "    mod = g.__bbmod = { mult: M, refs: [], cands: {}, last: '' };\n" +
            "    var NAME = /^_?(m_)?(score|curScore|currScore|currentScore|gameScore|totalScore|nowScore|playScore|scoreNum|scoreValue|realScore)$/i;\n" +
            "    var ANY = /score/i;\n" +
            "    var SKIP_GLOBALS = /^(cc|jsb|sp|dragonBones|spine|gfx|renderer|middleware|window|globalThis|self|document|navigator|location|console|System|__bbmod|CC_.*|__.*)$/;\n" +
            "    function isEngineObj(v) {\n" +
            "      try {\n" +
            "        return (cc.Node && v instanceof cc.Node) || (cc.Component && v instanceof cc.Component) ||\n" +
            "          (cc.Asset && v instanceof cc.Asset) || (cc.Event && v instanceof cc.Event);\n" +
            "      } catch (e) { return false; }\n" +
            "    }\n" +
            "    function cname(o) {\n" +
            "      try { return (cc.js && cc.js.getClassName && cc.js.getClassName(o)) || (o.constructor && o.constructor.name) || 'Object'; }\n" +
            "      catch (e) { return 'Object'; }\n" +
            "    }\n" +
            "    function isCopy(ref, n) {\n" +
            "      // A value equal to another hooked score is a copy (display synced from the model): keep it.\n" +
            "      for (var i = 0; i < mod.refs.length; i++) {\n" +
            "        var r = mod.refs[i];\n" +
            "        if (r !== ref && r.get() === n) return true;\n" +
            "      }\n" +
            "      return false;\n" +
            "    }\n" +
            "    function hook(o, k, label) {\n" +
            "      var d = Object.getOwnPropertyDescriptor(o, k);\n" +
            "      if (!d || !('value' in d) || !d.configurable || !d.writable) return;\n" +
            "      var v = d.value;\n" +
            "      var ref = { label: label, get: function () { return v; } };\n" +
            "      Object.defineProperty(o, k, {\n" +
            "        configurable: true, enumerable: d.enumerable,\n" +
            "        get: function () { return v; },\n" +
            "        set: function (n) {\n" +
            "          if (typeof n === 'number' && typeof v === 'number' && n > v && isFinite(n) &&\n" +
            "              mod.mult !== 1 && !isCopy(ref, n)) {\n" +
            "            n = v + Math.round((n - v) * mod.mult);\n" +
            "          }\n" +
            "          v = n;\n" +
            "        }\n" +
            "      });\n" +
            "      mod.refs.push(ref);\n" +
            "    }\n" +
            "    function visit(o, depth, path, seen) {\n" +
            "      if (!o || (typeof o !== 'object' && typeof o !== 'function') || seen.has(o)) return;\n" +
            "      seen.add(o);\n" +
            "      var keys;\n" +
            "      try { keys = Object.getOwnPropertyNames(o); } catch (e) { return; }\n" +
            "      for (var i = 0; i < keys.length && i < 400; i++) {\n" +
            "        var k = keys[i], d;\n" +
            "        if (k === 'prototype' || k === 'constructor' || k.indexOf('__') === 0) continue;\n" +
            "        try { d = Object.getOwnPropertyDescriptor(o, k); } catch (e) { continue; }\n" +
            "        if (!d || !('value' in d)) continue;\n" +
            "        var val = d.value;\n" +
            "        if (typeof val === 'number') {\n" +
            "          if (ANY.test(k)) {\n" +
            "            var label = path + '.' + k;\n" +
            "            mod.cands[label] = val;\n" +
            "            if (NAME.test(k)) hook(o, k, label);\n" +
            "          }\n" +
            "        } else if (depth > 0 && val && typeof val === 'object' && !Array.isArray(val) && !isEngineObj(val)) {\n" +
            "          visit(val, depth - 1, path + '.' + k, seen);\n" +
            "        }\n" +
            "      }\n" +
            "    }\n" +
            "    function walk(n, seen, level) {\n" +
            "      if (!n || level > 64) return;\n" +
            "      var cs = n._components || [];\n" +
            "      for (var i = 0; i < cs.length; i++) visit(cs[i], 2, cname(cs[i]), seen);\n" +
            "      var ch = n._children || n.children || [];\n" +
            "      for (var j = 0; j < ch.length; j++) walk(ch[j], seen, level + 1);\n" +
            "    }\n" +
            "    function report() {\n" +
            "      var h = [], c = [];\n" +
            "      for (var i = 0; i < mod.refs.length; i++) h.push(mod.refs[i].label + '=' + mod.refs[i].get());\n" +
            "      for (var l in mod.cands) { if (c.length >= 40) break; c.push(l + '=' + mod.cands[l]); }\n" +
            "      var msg = JSON.stringify({ m: mod.mult, h: h, c: c });\n" +
            "      if (msg === mod.last) return;\n" +
            "      mod.last = msg;\n" +
            "      try {\n" +
            "        jsb.reflection.callStaticMethod('app/blockblast/extension/ScoreMod', 'onJsReport', '(Ljava/lang/String;)V', msg);\n" +
            "      } catch (e) { console.log('[bbmod] ' + msg); }\n" +
            "    }\n" +
            "    mod.scan = function () {\n" +
            "      try {\n" +
            "        var seen = new Set();\n" +
            "        mod.cands = {};\n" +
            "        walk(cc.director.getScene(), seen, 0);\n" +
            "        var pr = cc.game && cc.game._persistRootNodes;\n" +
            "        if (pr) for (var id in pr) walk(pr[id], seen, 0);\n" +
            "        var reg = cc.js && cc.js._registeredClassNames;\n" +
            "        if (reg) for (var name in reg) {\n" +
            "          if (/^(cc|sp|dragonBones|jsb)\\./.test(name)) continue;\n" +
            "          visit(reg[name], 2, name, seen);\n" +
            "        }\n" +
            "        var gk = Object.keys(g);\n" +
            "        for (var i = 0; i < gk.length; i++) {\n" +
            "          if (SKIP_GLOBALS.test(gk[i])) continue;\n" +
            "          var gv;\n" +
            "          try { gv = g[gk[i]]; } catch (e) { continue; }\n" +
            "          if (gv && typeof gv === 'object' && !isEngineObj(gv)) visit(gv, 1, 'window.' + gk[i], seen);\n" +
            "        }\n" +
            "      } catch (e) { console.log('[bbmod] scan error ' + e); }\n" +
            "      report();\n" +
            "    };\n" +
            "    mod.scan();\n" +
            "    setInterval(mod.scan, 2000);\n" +
            "  } catch (e) { console.log('[bbmod] ' + e); }\n" +
            "})(__BBM__);\n";
}
