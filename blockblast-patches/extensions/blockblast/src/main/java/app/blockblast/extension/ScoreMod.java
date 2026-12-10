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

    /** Searches the whole JS heap for the score values: slow, run when the panel opens. */
    static void deepScan() {
        Activity activity = gameActivity.get();
        if (activity == null) return;
        eval(activity, "try{if(window.__bbmod&&window.__bbmod.deep)window.__bbmod.deep();}catch(e){}");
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
            "    if (mod && mod.v === 5) { mod.mult = M; mod.last = ''; mod.tick(); return; }\n" +
            "    if (mod && mod.timer) clearInterval(mod.timer);\n" +
            "    mod = g.__bbmod = {\n" +
            "      v: 5, mult: M, refs: [], watched: new WeakMap(), protos: [], insts: [], instMap: new WeakMap(),\n" +
            "      calls: [], nCalls: 0, nMult: 0, inSet: 0, busy: 0, ticks: 0, findInfo: '',\n" +
            "      tr: { s: null, map: null, done: false, tries: 0, info: 'en attente d\\'un score' }, ui: null, uiComp: null, uiStacks: [],\n" +
            "      finds: [], methods: [], storage: {}, deepInfo: '', last: '',\n" +
            "      proven: false, moves: 0, seq: 0, moveSeq: 0, lastT: null, trace: [], fns: {}, nFns: 0, tags: new Map(), tagCount: {},\n" +
            "      cands: {}, black: {}, active: null, actInfo: '', traceInfo: '', traceTick: -1, saveFrames: []\n" +
            "    };\n" +
            "    // The game's score model: an accessor on a class prototype (hs.accountInfo), saved under SAVE_KEY.\n" +
            "    var TARGET = 'classicScore';\n" +
            "    var SAVE_KEY = 'block-blast-classScore';\n" +
            "    // The top bar: it only displays the score, but tells us its current value.\n" +
            "    var UI_CLASS = 'ClassTopInfo';\n" +
            "    var ANY = /score/i;\n" +
            "    var NOT_BACKING = /high|best|max|record|add|history|last|top|old|prev|init|base|anim|show|display|ratio|rate|time/i;\n" +
            "    var RESTORE = /restore|recover|resume|fromJSON|deserial|readCache|getCache|syncData|initData|load(Game|Data|Save|Cache|Record|Progress)/i;\n" +
            "    var SKIP_GLOBALS = /^(cc|jsb|sp|dragonBones|spine|gfx|renderer|middleware|window|global|globalThis|self|parent|top|frames|opener|screen|document|navigator|location|console|performance|System|__bbmod|CC_.*|__.*)$/;\n" +
            "    var BB = '__bbHook';\n" +
            "\n" +
            "    function isEngineObj(v) {\n" +
            "      try {\n" +
            "        return (cc.Node && v instanceof cc.Node) || (cc.Component && v instanceof cc.Component) ||\n" +
            "          (cc.Asset && v instanceof cc.Asset) || (cc.Event && v instanceof cc.Event);\n" +
            "      } catch (e) { return false; }\n" +
            "    }\n" +
            "    function isComp(v) { try { return !!(cc.Component && v instanceof cc.Component); } catch (e) { return false; } }\n" +
            "    function cname(o) {\n" +
            "      try { return (cc.js && cc.js.getClassName && cc.js.getClassName(o)) || (o.constructor && o.constructor.name) || 'Object'; }\n" +
            "      catch (e) { return 'Object'; }\n" +
            "    }\n" +
            "    function isProto(o) {\n" +
            "      try { return !!(o.constructor && o.constructor.prototype === o); } catch (e) { return true; }\n" +
            "    }\n" +
            "    function short(p) { return p.length > 90 ? '\u2026' + p.slice(p.length - 89) : p; }\n" +
            "    // Function names of the current call stack, without our own frames.\n" +
            "    function bbFrames(max) {\n" +
            "      try {\n" +
            "        var lim = Error.stackTraceLimit;\n" +
            "        Error.stackTraceLimit = 40;\n" +
            "        var st = String(new Error().stack || '');\n" +
            "        Error.stackTraceLimit = lim;\n" +
            "        var lines = st.split('\\n'), out = [];\n" +
            "        for (var i = 0; i < lines.length && out.length < (max || 7); i++) {\n" +
            "          var m = /at\\s+(?:new\\s+)?([^\\s(]+)/.exec(lines[i]);\n" +
            "          if (m && !/bb[A-Z]/.test(m[1])) out.push(m[1]);\n" +
            "        }\n" +
            "        return out.join(' < ');\n" +
            "      } catch (e) { return ''; }\n" +
            "    }\n" +
            "    function bbSaved() {\n" +
            "      try {\n" +
            "        var s = cc.sys.localStorage.getItem(SAVE_KEY);\n" +
            "        if (s == null) return NaN;\n" +
            "        s = String(s);\n" +
            "        var i = s.lastIndexOf('^_^');\n" +
            "        return Number(i >= 0 ? s.slice(i + 3) : s);\n" +
            "      } catch (e) { return NaN; }\n" +
            "    }\n" +
            "    // A score loaded back from the save (resumed game) must not be multiplied again.\n" +
            "    function bbIsRestore(n, frames) {\n" +
            "      return n === bbSaved() || n >= 200 || RESTORE.test(frames);\n" +
            "    }\n" +
            "    // A value equal to another score we follow is a copy of it (already multiplied).\n" +
            "    function bbIsCopy(self, n) {\n" +
            "      for (var i = 0; i < mod.refs.length; i++) {\n" +
            "        var r = mod.refs[i];\n" +
            "        if (r === self) continue;\n" +
            "        try { if (r.get() === n) return true; } catch (e) {}\n" +
            "      }\n" +
            "      return false;\n" +
            "    }\n" +
            "    function bbApply(old, n, via, self) {\n" +
            "      if (typeof n !== 'number' || !isFinite(n) || n === old) return n;\n" +
            "      var o0 = typeof old === 'number' && isFinite(old) ? old : 0, out = n, why = '', fr = bbFrames(6);\n" +
            "      // Overwritten with a lower, non-zero value: this field copies a score kept elsewhere.\n" +
            "      if (self && n < o0 && n !== 0) { self.mirror = true; why = 'copie d\\'un score ailleurs'; }\n" +
            "      if (n > o0 && mod.mult !== 1) {\n" +
            "        if (o0 === 0 && bbIsRestore(n, fr)) why = 'reprise de partie';\n" +
            "        else if (bbIsCopy(self, n) || (self && self.mirror)) why = 'copie';\n" +
            "        else if (mod.active) why = 'd\u00e9j\u00e0 multipli\u00e9 par la fonction';\n" +
            "        else { out = o0 + Math.round((n - o0) * mod.mult); mod.nMult++; if (self) self.mult = true; }\n" +
            "      }\n" +
            "      mod.nCalls++;\n" +
            "      mod.calls.push(via + ' ' + old + ' \u2192 ' + n + (out !== n ? ' \u21d2 ' + out : '') + (why ? ' (' + why + ')' : '') +\n" +
            "        '  [' + fr.split(' < ').slice(0, 5).join(' < ') + ']');\n" +
            "      if (mod.calls.length > 8) mod.calls.shift();\n" +
            "      return out;\n" +
            "    }\n" +
            "    function bbMark(o, k) {\n" +
            "      var s = mod.watched.get(o);\n" +
            "      if (!s) { s = {}; mod.watched.set(o, s); }\n" +
            "      if (s[k]) return false;\n" +
            "      s[k] = true;\n" +
            "      return true;\n" +
            "    }\n" +
            "    function bbFieldOk(o, k) {\n" +
            "      var d = Object.getOwnPropertyDescriptor(o, k);\n" +
            "      return d && ('value' in d) && d.configurable && d.writable ? d : null;\n" +
            "    }\n" +
            "    // Score field written in place: obj.score += points.\n" +
            "    function bbWatchField(o, k, label) {\n" +
            "      var d = bbFieldOk(o, k);\n" +
            "      if (!d || !bbMark(o, k)) return null;\n" +
            "      var v = d.value, ref = { label: label, get: function () { return v; } };\n" +
            "      var getter = function bbFieldGet() { return v; };\n" +
            "      getter[BB] = true;\n" +
            "      Object.defineProperty(o, k, {\n" +
            "        configurable: true, enumerable: d.enumerable, get: getter,\n" +
            "        set: function bbFieldSet(n) { v = mod.inSet > 0 ? n : bbApply(v, n, label, ref); }\n" +
            "      });\n" +
            "      mod.refs.push(ref);\n" +
            "      return ref;\n" +
            "    }\n" +
            "    // Object holding the score, replaced as a whole: this.state = {...this.state, score: x}.\n" +
            "    function bbBox(par, pk, k, label) {\n" +
            "      var d = bbFieldOk(par, pk);\n" +
            "      if (!d || !bbMark(par, pk)) return null;\n" +
            "      var cur = d.value, ref = { label: label, get: function () { return cur && cur[k]; } };\n" +
            "      var getter = function bbBoxGet() { return cur; };\n" +
            "      getter[BB] = true;\n" +
            "      Object.defineProperty(par, pk, {\n" +
            "        configurable: true, enumerable: d.enumerable, get: getter,\n" +
            "        set: function bbBoxSet(nv) {\n" +
            "          try {\n" +
            "            if (mod.inSet === 0 && nv && typeof nv === 'object' && nv !== cur) {\n" +
            "              var n = nv[k], m = bbApply(cur ? cur[k] : undefined, n, label, ref);\n" +
            "              if (m !== n) {\n" +
            "                nv[k] = m;\n" +
            "                if (nv[k] !== m) { nv = Object.assign(Object.create(Object.getPrototypeOf(nv)), nv); nv[k] = m; }\n" +
            "              }\n" +
            "            }\n" +
            "          } catch (e) {}\n" +
            "          cur = nv;\n" +
            "        }\n" +
            "      });\n" +
            "      mod.refs.push(ref);\n" +
            "      return ref;\n" +
            "    }\n" +
            "\n" +
            "    // ---- Route 1: hs.accountInfo.classicScore ----\n" +
            "    function bbRaw(o) {\n" +
            "      mod.busy++;\n" +
            "      try { return o[TARGET]; } catch (e) { return undefined; } finally { mod.busy--; }\n" +
            "    }\n" +
            "    // Watch the score-named number fields of the model. The one that classicScore returns after a\n" +
            "    // write is the real one: from then on its increases are multiplied (including that first write).\n" +
            "    function bbProbe(rec) {\n" +
            "      rec.probed = true;\n" +
            "      var o = rec.o, keys;\n" +
            "      try { keys = Object.getOwnPropertyNames(o); } catch (e) { return; }\n" +
            "      keys.forEach(function (k) {\n" +
            "        var d = bbFieldOk(o, k);\n" +
            "        if (!d || typeof d.value !== 'number' || !ANY.test(k) || NOT_BACKING.test(k) || !bbMark(o, k)) return;\n" +
            "        var v = d.value, label = 'champ ' + k, ref = { label: short(rec.label) + '.' + k, get: function () { return v; } };\n" +
            "        var getter = function bbProbeGet() { return v; };\n" +
            "        getter[BB] = true;\n" +
            "        rec.probes[k] = ref;\n" +
            "        Object.defineProperty(o, k, {\n" +
            "          configurable: true, enumerable: d.enumerable, get: getter,\n" +
            "          set: function bbProbeSet(n) {\n" +
            "            if (mod.inSet > 0) { v = n; return; }\n" +
            "            if (rec.field === k) { v = bbApply(v, n, label, ref); return; }\n" +
            "            var old = v;\n" +
            "            v = n;\n" +
            "            if (rec.field || n === old) return;\n" +
            "            if (bbRaw(o) === n) { rec.field = k; mod.refs.push(ref); v = bbApply(old, n, label, ref); }\n" +
            "          }\n" +
            "        });\n" +
            "      });\n" +
            "    }\n" +
            "    function bbBacking(rec) {\n" +
            "      if (rec.field) return;\n" +
            "      if (!rec.probed) bbProbe(rec);\n" +
            "      var o = rec.o, cur = bbRaw(o);\n" +
            "      if (typeof cur !== 'number' || cur === 0) return; // 0 matches too many fields: wait for a real score\n" +
            "      var hits = [];\n" +
            "      for (var k in rec.probes) if (rec.probes[k].get() === cur) hits.push(k);\n" +
            "      var pick = '';\n" +
            "      for (var j = 0; j < hits.length; j++) if (/classic/i.test(hits[j])) pick = hits[j];\n" +
            "      if (!pick && hits.length === 1) pick = hits[0];\n" +
            "      if (pick) { rec.field = pick; mod.refs.push(rec.probes[pick]); return; }\n" +
            "      // One level down: this.data.score.\n" +
            "      var keys = Object.getOwnPropertyNames(o);\n" +
            "      for (var i = 0; i < keys.length; i++) {\n" +
            "        var d = Object.getOwnPropertyDescriptor(o, keys[i]), sub = d && d.value;\n" +
            "        if (!sub || typeof sub !== 'object' || Array.isArray(sub) || isEngineObj(sub)) continue;\n" +
            "        var sk = Object.getOwnPropertyNames(sub);\n" +
            "        for (var s = 0; s < sk.length; s++) {\n" +
            "          var sd = Object.getOwnPropertyDescriptor(sub, sk[s]);\n" +
            "          if (sd && sd.value === cur && ANY.test(sk[s]) && !NOT_BACKING.test(sk[s]) &&\n" +
            "              bbWatchField(sub, sk[s], short(rec.label) + '.' + keys[i] + '.' + sk[s])) {\n" +
            "            rec.field = keys[i] + '.' + sk[s];\n" +
            "            return;\n" +
            "          }\n" +
            "        }\n" +
            "      }\n" +
            "      rec.note = 'champ interne introuvable';\n" +
            "    }\n" +
            "    function bbSeeInst(o, label) {\n" +
            "      if (!o || typeof o !== 'object' || isProto(o)) return;\n" +
            "      var rec = mod.instMap.get(o);\n" +
            "      if (!rec) {\n" +
            "        rec = { o: o, label: label || cname(o), field: '', note: '', probes: {}, probed: false };\n" +
            "        mod.instMap.set(o, rec);\n" +
            "        mod.insts.push(rec);\n" +
            "        if (mod.insts.length > 4) mod.insts.shift();\n" +
            "      } else if (label && rec.label.indexOf('.') < 0) rec.label = label;\n" +
            "      if (!rec.field) {\n" +
            "        mod.busy++;\n" +
            "        try { bbBacking(rec); } catch (e) {} finally { mod.busy--; }\n" +
            "      }\n" +
            "    }\n" +
            "    function bbWrap(holder, label) {\n" +
            "      var d = Object.getOwnPropertyDescriptor(holder, TARGET);\n" +
            "      if (!d || !d.set || d.set[BB]) return;\n" +
            "      if (!d.configurable) { mod.findInfo = label + '.' + TARGET + ' non modifiable'; return; }\n" +
            "      var oset = d.set, oget = d.get;\n" +
            "      var set = function bbModelSet(n) {\n" +
            "        var old;\n" +
            "        mod.busy++;\n" +
            "        try { old = oget ? oget.call(this) : undefined; } catch (e) {} finally { mod.busy--; }\n" +
            "        var out = bbApply(old, n, 'setter', null);\n" +
            "        mod.inSet++;\n" +
            "        try { return oset.call(this, out); } finally { mod.inSet--; }\n" +
            "      };\n" +
            "      set[BB] = true;\n" +
            "      var get = oget && function bbModelGet() {\n" +
            "        var v = oget.call(this);\n" +
            "        if (!mod.busy) { try { bbSeeInst(this, null); } catch (e) {} }\n" +
            "        return v;\n" +
            "      };\n" +
            "      Object.defineProperty(holder, TARGET, { configurable: true, enumerable: d.enumerable, get: get, set: set });\n" +
            "      mod.protos.push(label);\n" +
            "    }\n" +
            "\n" +
            "    // Breadth-first walk over everything reachable from the scene, registered classes and globals.\n" +
            "    function bfs(onObj, onNum, budget, skip) {\n" +
            "      var seen = new Set([mod]), queue = [];\n" +
            "      if (skip) for (var si = 0; si < skip.length; si++) if (skip[si]) seen.add(skip[si]);\n" +
            "      var push = function (o, p, dep, par, pk) {\n" +
            "        if (o && (typeof o === 'object' || typeof o === 'function') && !seen.has(o)) { seen.add(o); queue.push([o, p, dep, par, pk]); }\n" +
            "      };\n" +
            "      var walk = function (n, level) {\n" +
            "        if (!n || level > 64) return;\n" +
            "        var cs = n._components || [];\n" +
            "        for (var i = 0; i < cs.length; i++) push(cs[i], cname(cs[i]), 0, null, null);\n" +
            "        var ch = n._children || n.children || [];\n" +
            "        for (var j = 0; j < ch.length; j++) walk(ch[j], level + 1);\n" +
            "      };\n" +
            "      walk(cc.director.getScene(), 0);\n" +
            "      var pr = cc.game && cc.game._persistRootNodes;\n" +
            "      if (pr) for (var id in pr) walk(pr[id], 0);\n" +
            "      var reg = cc.js && cc.js._registeredClassNames;\n" +
            "      if (reg) for (var name in reg) if (!/^(cc|sp|dragonBones|jsb)\\./.test(name)) push(reg[name], name, 0, null, null);\n" +
            "      var gk = Object.getOwnPropertyNames(g);\n" +
            "      for (var gi = 0; gi < gk.length; gi++) {\n" +
            "        if (SKIP_GLOBALS.test(gk[gi])) continue;\n" +
            "        try { push(g[gk[gi]], 'window.' + gk[gi], 0, g, gk[gi]); } catch (e) {}\n" +
            "      }\n" +
            "      push(cc.director, 'cc.director', 0, null, null);\n" +
            "      push(cc.game, 'cc.game', 0, null, null);\n" +
            "      if (cc.systemEvent) push(cc.systemEvent, 'cc.systemEvent', 0, null, null);\n" +
            "      for (var qi = 0; qi < queue.length && budget > 0; qi++) {\n" +
            "        var o = queue[qi][0], p = queue[qi][1], dep = queue[qi][2], par = queue[qi][3], ppk = queue[qi][4];\n" +
            "        if (typeof o === 'object' && onObj && onObj(o, p) === false) break;\n" +
            "        if (typeof Map !== 'undefined' && o instanceof Map) {\n" +
            "          var mc = 0;\n" +
            "          o.forEach(function (v, key) { if (mc++ < 100) push(v, p + '<' + String(key).slice(0, 20) + '>', dep + 1, null, null); });\n" +
            "          continue;\n" +
            "        }\n" +
            "        if ((typeof ArrayBuffer !== 'undefined') && (o instanceof ArrayBuffer || ArrayBuffer.isView(o))) continue;\n" +
            "        var keys;\n" +
            "        try { keys = Object.getOwnPropertyNames(o); } catch (e) { continue; }\n" +
            "        var isArr = Array.isArray(o);\n" +
            "        for (var i = 0; i < keys.length && i < (isArr ? 100 : 300); i++) {\n" +
            "          budget--;\n" +
            "          var k = keys[i], d;\n" +
            "          if (k === 'prototype' || k === 'caller' || k === 'arguments') continue;\n" +
            "          try { d = Object.getOwnPropertyDescriptor(o, k); } catch (e) { continue; }\n" +
            "          if (!d) continue;\n" +
            "          var val;\n" +
            "          if ('value' in d) val = d.value; else if (d.get && d.get[BB]) val = d.get(); else continue;\n" +
            "          var path = isArr ? p + '[' + k + ']' : p + '.' + k;\n" +
            "          if (typeof val === 'number') {\n" +
            "            if (onNum) onNum(path, val, o, k, par, ppk);\n" +
            "          } else if (val && (typeof val === 'object' || typeof val === 'function') && dep < 7) {\n" +
            "            if (isEngineObj(val) && !isComp(val)) continue;\n" +
            "            var cn = typeof val === 'object' && !Array.isArray(val) ? cname(val) : '';\n" +
            "            push(val, cn && cn !== 'Object' && cn !== 'Map' ? path + '{' + cn + '}' : path, dep + 1, o, k);\n" +
            "          }\n" +
            "        }\n" +
            "      }\n" +
            "      return queue.length + ' objets' + (budget <= 0 ? ', limite atteinte' : '');\n" +
            "    }\n" +
            "    // Find the model: any object whose class defines the TARGET accessor.\n" +
            "    function bbFind() {\n" +
            "      var t0 = Date.now(), checked = new Set(), found = false;\n" +
            "      var info = bfs(function (o, p) {\n" +
            "        var x = o, lvl = 0;\n" +
            "        while (x && x !== Object.prototype && lvl++ < 8) {\n" +
            "          if (x !== o) { if (checked.has(x)) break; checked.add(x); }\n" +
            "          var d;\n" +
            "          try { d = Object.getOwnPropertyDescriptor(x, TARGET); } catch (e) { break; }\n" +
            "          if (d && (d.get || d.set)) {\n" +
            "            bbWrap(x, x === o ? p : cname(o));\n" +
            "            if (!isProto(o)) { bbSeeInst(o, p); found = true; }\n" +
            "            break;\n" +
            "          }\n" +
            "          x = Object.getPrototypeOf(x);\n" +
            "        }\n" +
            "        return !found;\n" +
            "      }, null, 250000);\n" +
            "      mod.findInfo = (found ? 'trouv\u00e9' : 'pas encore trouv\u00e9') + ' (' + (Date.now() - t0) + ' ms, ' + info + ')';\n" +
            "      return found;\n" +
            "    }\n" +
            "\n" +
            "    // ---- Route 2: follow the value shown in the top bar ----\n" +
            "    function bbUi() {\n" +
            "      var c = mod.uiComp;\n" +
            "      try { if (c && c.isValid !== false && (!c.node || c.node.isValid !== false)) return c; } catch (e) {}\n" +
            "      mod.uiComp = c = null;\n" +
            "      var walk = function (n, l) {\n" +
            "        if (!n || c || l > 64) return;\n" +
            "        var cs = n._components || [];\n" +
            "        for (var i = 0; i < cs.length; i++) if (cname(cs[i]) === UI_CLASS) { c = cs[i]; return; }\n" +
            "        var ch = n._children || n.children || [];\n" +
            "        for (var j = 0; j < ch.length && !c; j++) walk(ch[j], l + 1);\n" +
            "      };\n" +
            "      walk(cc.director.getScene(), 0);\n" +
            "      if (c) { mod.uiComp = c; bbUiWatch(c); }\n" +
            "      if (c) bbUiField(c);\n" +
            "      return c;\n" +
            "    }\n" +
            "    function bbUiLog(a, b) {\n" +
            "      mod.uiStacks.push(a + ' \u2192 ' + b + '  [' + bbFrames(16) + ']');\n" +
            "      if (mod.uiStacks.length > 3) mod.uiStacks.shift();\n" +
            "    }\n" +
            "    function bbUiField(c) {\n" +
            "      var s;\n" +
            "      try { s = c._state; } catch (e) { return; }\n" +
            "      if (!s || typeof s !== 'object') return;\n" +
            "      var d = bbFieldOk(s, 'currentScore');\n" +
            "      if (!d || !bbMark(s, 'currentScore')) return;\n" +
            "      var v = d.value;\n" +
            "      var getter = function bbUiFieldGet() { return v; };\n" +
            "      getter[BB] = true;\n" +
            "      Object.defineProperty(s, 'currentScore', {\n" +
            "        configurable: true, enumerable: d.enumerable, get: getter,\n" +
            "        set: function bbUiFieldSet(n) { if (typeof n === 'number' && n !== v) { try { bbUiLog(v, n); } catch (e) {} } v = n; }\n" +
            "      });\n" +
            "    }\n" +
            "    // Passive: records which calls update the displayed score (diagnostic only).\n" +
            "    function bbUiWatch(c) {\n" +
            "      var d = bbFieldOk(c, '_state');\n" +
            "      if (!d || !bbMark(c, '_state')) return;\n" +
            "      var cur = d.value;\n" +
            "      var getter = function bbUiGet() { return cur; };\n" +
            "      getter[BB] = true;\n" +
            "      Object.defineProperty(c, '_state', {\n" +
            "        configurable: true, enumerable: d.enumerable, get: getter,\n" +
            "        set: function bbUiSet(nv) {\n" +
            "          try {\n" +
            "            var a = cur && cur.currentScore, b = nv && nv.currentScore;\n" +
            "            if (typeof b === 'number' && b !== a) bbUiLog(a, b);\n" +
            "          } catch (e) {}\n" +
            "          cur = nv;\n" +
            "        }\n" +
            "      });\n" +
            "    }\n" +
            "    function bbUiScore() {\n" +
            "      var c = bbUi();\n" +
            "      try { var s = c && c._state; return s && typeof s.currentScore === 'number' ? s.currentScore : null; }\n" +
            "      catch (e) { return null; }\n" +
            "    }\n" +
            "    function bbScanValue(S) {\n" +
            "      var out = {}, n = 0, skip = [mod.uiComp];\n" +
            "      try { if (mod.uiComp) skip.push(mod.uiComp._state); } catch (e) {}\n" +
            "      bfs(null, function (path, val, o, k, par, pk) {\n" +
            "        if (val === S && n < 300 && !(path in out)) { out[path] = { o: o, k: k, par: par, pk: pk }; n++; }\n" +
            "      }, 250000, skip);\n" +
            "      return out;\n" +
            "    }\n" +
            "    // Places holding the displayed score at two different scores are where the game keeps it.\n" +
            "    function bbTrack() {\n" +
            "      var S = bbUiScore(), tr = mod.tr;\n" +
            "      mod.ui = S;\n" +
            "      if (typeof S !== 'number' || !isFinite(S)) return;\n" +
            "      if (tr.s !== null && S < tr.s) { tr.map = null; tr.done = false; tr.tries = 0; tr.info = 'nouvelle partie'; }\n" +
            "      if (mod.mult === 1 || tr.done || mod.active || S < 10 || S === tr.s) { tr.s = S; return; }\n" +
            "      for (var r = 0; r < mod.refs.length; r++) {\n" +
            "        // A multiplied value that reached the display: the real score is followed.\n" +
            "        try { if (mod.refs[r].mult && !mod.refs[r].mirror && mod.refs[r].get() === S) { tr.done = true; mod.proven = true; tr.s = S; tr.info = 'score suivi (' + mod.refs[r].label + ')'; return; } } catch (e) {}\n" +
            "      }\n" +
            "      var t0 = Date.now(), scan = bbScanValue(S), cnt = Object.keys(scan).length;\n" +
            "      if (tr.map) {\n" +
            "        var same = [], box = [], hooked = [];\n" +
            "        for (var p in scan) {\n" +
            "          var a = tr.map[p], b = scan[p];\n" +
            "          if (!a) continue;\n" +
            "          if (a.o === b.o) same.push(p); else if (b.par && a.par === b.par) box.push(p);\n" +
            "        }\n" +
            "        same.forEach(function (q) { if (!/storage|cache/i.test(q) && bbWatchField(scan[q].o, scan[q].k, short(q))) hooked.push(q); });\n" +
            "        if (!same.length) box.forEach(function (q) { if (!/storage|cache/i.test(q) && bbBox(scan[q].par, scan[q].pk, scan[q].k, short(q))) hooked.push(q); });\n" +
            "        if (hooked.length) {\n" +
            "          tr.done = true;\n" +
            "          tr.info = 'trouv\u00e9 : ' + hooked.map(short).join(', ') + ' (' + (Date.now() - t0) + ' ms)';\n" +
            "        } else if (same.length || box.length) {\n" +
            "          // Only places we already follow: the source is out of reach (closure).\n" +
            "          if (++tr.tries >= 5) tr.done = true;\n" +
            "          tr.info = 'seulement des copies d\u00e9j\u00e0 suivies : ' + same.concat(box).map(short).join(', ') + ', source cach\u00e9e';\n" +
            "        } else {\n" +
            "          if (++tr.tries >= 8) tr.done = true;\n" +
            "          tr.info = cnt + ' endroits valent ' + S + ', aucun ne suivait ' + tr.s + ' (' + (Date.now() - t0) + ' ms)';\n" +
            "        }\n" +
            "        if (tr.done && !hooked.length) tr.info = 'abandon apr\u00e8s ' + tr.tries + ' essais, source introuvable. ' + tr.info;\n" +
            "      } else {\n" +
            "        tr.info = cnt + ' endroits valent ' + S + ', il faut un autre coup';\n" +
            "      }\n" +
            "      tr.map = tr.done ? null : scan;\n" +
            "      tr.s = S;\n" +
            "    }\n" +
            "\n" +
            "\n" +
            "    // ---- Route 3: the functions that carry the points ----\n" +
            "    // Score-named methods of the game's classes are wrapped (they still run unchanged). Each move\n" +
            "    // saves the new score: a function that received or returned exactly the points (or the new\n" +
            "    // total) on two different moves carries the score. Its value gets multiplied, then checked: the\n" +
            "    // display and the save must both show the multiplied score, else it is dropped for the next one.\n" +
            "    var NEVER = /^(is|has|check|can|should|less|more|replace)/i;   // tests: never hooked\n" +
            "    var READS = /^(get|read)/i;                                     // reads: hooked only when they return the points\n" +
            "    // On a class that has score methods, these may carry the points too.\n" +
            "    var POINTS = /point|calc|bonus|combo|reward|gain|^add(?!(Child|Event|Listener|Component|Observer|Handler))/i;\n" +
            "    function bbNums(x, pre, out) {\n" +
            "      if (typeof x === 'number') { if (isFinite(x)) out.push([pre, x]); return; }\n" +
            "      if (!x || typeof x !== 'object' || Array.isArray(x) || isEngineObj(x)) return;\n" +
            "      try { if (cc.ValueType && x instanceof cc.ValueType) return; } catch (e) {}\n" +
            "      var ks;\n" +
            "      try { ks = Object.keys(x); } catch (e) { return; }\n" +
            "      for (var i = 0, c = 0; i < ks.length && i < 30 && c < 8; i++) {\n" +
            "        var d = Object.getOwnPropertyDescriptor(x, ks[i]);\n" +
            "        if (d && typeof d.value === 'number' && isFinite(d.value)) { out.push([pre + '.' + ks[i], d.value]); c++; }\n" +
            "      }\n" +
            "    }\n" +
            "    function bbAdjust(act, v) {\n" +
            "      if (typeof v !== 'number' || !isFinite(v) || mod.mult === 1) return v;\n" +
            "      var out = v;\n" +
            "      if (act.kind === 'delta') {\n" +
            "        if (v > 0) { out = Math.round(v * mod.mult); act.sumRaw += v; act.sumOut += out; act.fired++; }\n" +
            "      } else {\n" +
            "        var base = act.base;\n" +
            "        if (typeof base !== 'number' || !isFinite(base) || v <= base) act.base = v;\n" +
            "        else if (base === 0 && bbIsRestore(v, '')) act.base = v;\n" +
            "        else { out = base + Math.round((v - base) * mod.mult); act.sumRaw += v - base; act.sumOut += out - base; act.fired++; act.base = out; act.lastOut = out; }\n" +
            "      }\n" +
            "      if (out !== v) {\n" +
            "        mod.nMult++;\n" +
            "        mod.calls.push(act.id + ' ' + act.slot + ' ' + v + ' \u21d2 ' + out);\n" +
            "        if (mod.calls.length > 8) mod.calls.shift();\n" +
            "      }\n" +
            "      return out;\n" +
            "    }\n" +
            "    function bbAdjustArgs(act, args) {\n" +
            "      var m = /^a(\\d+)(?:\\.(.+))?$/.exec(act.slot);\n" +
            "      if (!m) return args;\n" +
            "      var a = Array.prototype.slice.call(args), i = +m[1];\n" +
            "      if (m[2]) {\n" +
            "        var o = a[i];\n" +
            "        if (o && typeof o === 'object') { var v = o[m[2]], nv = bbAdjust(act, v); if (nv !== v) o[m[2]] = nv; }\n" +
            "      } else a[i] = bbAdjust(act, a[i]);\n" +
            "      return a;\n" +
            "    }\n" +
            "    function bbAdjustRet(act, ret) {\n" +
            "      if (act.slot === 'r') return bbAdjust(act, ret);\n" +
            "      var k = act.slot.slice(2);\n" +
            "      if (ret && typeof ret === 'object') { var v = ret[k], nv = bbAdjust(act, v); if (nv !== v) ret[k] = nv; }\n" +
            "      return ret;\n" +
            "    }\n" +
            "    function bbTraceMethod(pr, name, id) {\n" +
            "      var d = Object.getOwnPropertyDescriptor(pr, name);\n" +
            "      if (!d || typeof d.value !== 'function' || d.value[BB] || (!d.writable && !d.configurable)) return;\n" +
            "      var orig = d.value, info = { id: id, n: 0, last: '' };\n" +
            "      var w = function bbTraced() {\n" +
            "        var args = arguments, act = mod.active && mod.active.id === id ? mod.active : null;\n" +
            "        var rec = { seq: ++mod.seq, rseq: 0, id: id, a: [], r: [] };\n" +
            "        info.n++;\n" +
            "        try {\n" +
            "          for (var i = 0; i < args.length && i < 4; i++) bbNums(args[i], 'a' + i, rec.a);\n" +
            "          if (act && act.slot.charAt(0) === 'a') args = bbAdjustArgs(act, args);\n" +
            "        } catch (e) {}\n" +
            "        var ret = orig.apply(this, args);\n" +
            "        try {\n" +
            "          rec.rseq = ++mod.seq;\n" +
            "          bbNums(ret, 'r', rec.r);\n" +
            "          if (act && act.slot.charAt(0) === 'r') ret = bbAdjustRet(act, ret);\n" +
            "          if (rec.a.length || rec.r.length) {\n" +
            "            mod.trace.push(rec);\n" +
            "            if (mod.trace.length > 1000) mod.trace.shift();\n" +
            "            info.last = rec.a.concat(rec.r).slice(0, 4).map(function (p) { return p[0] + '=' + p[1]; }).join(', ');\n" +
            "          }\n" +
            "        } catch (e) {}\n" +
            "        return ret;\n" +
            "      };\n" +
            "      w[BB] = true;\n" +
            "      try { Object.defineProperty(pr, name, { value: w, writable: true, configurable: d.configurable, enumerable: d.enumerable }); }\n" +
            "      catch (e) { try { pr[name] = w; } catch (e2) { return; } }\n" +
            "      if (pr[name] !== w) return;\n" +
            "      mod.fns[id] = info;\n" +
            "      mod.nFns++;\n" +
            "    }\n" +
            "    function bbTag(pr) {\n" +
            "      var t = mod.tags.get(pr);\n" +
            "      if (t) return t;\n" +
            "      var base = cname(pr), n = (mod.tagCount[base] = (mod.tagCount[base] || 0) + 1);\n" +
            "      t = n > 1 ? base + '#' + n : base;\n" +
            "      mod.tags.set(pr, t);\n" +
            "      return t;\n" +
            "    }\n" +
            "    function bbTraceScan() {\n" +
            "      var t0 = Date.now(), protos = new Set();\n" +
            "      var info = bfs(function (o) {\n" +
            "        if (mod.nFns >= 250 || isProto(o)) return;\n" +
            "        if (/^(cc|sp|dragonBones|jsb)\\./.test(cname(o))) return;\n" +
            "        var pr = Object.getPrototypeOf(o), lvl = 0;\n" +
            "        while (pr && pr !== Object.prototype && lvl++ < 5) {\n" +
            "          if ((cc.Component && pr === cc.Component.prototype) || protos.has(pr)) break;\n" +
            "          protos.add(pr);\n" +
            "          var ks;\n" +
            "          try { ks = Object.getOwnPropertyNames(pr); } catch (e) { break; }\n" +
            "          var scoreClass = ks.some(function (n) { return ANY.test(n); });\n" +
            "          for (var i = 0; i < ks.length; i++) {\n" +
            "            if (ks[i] === 'constructor' || !(ANY.test(ks[i]) || (scoreClass && POINTS.test(ks[i])))) continue;\n" +
            "            var d = Object.getOwnPropertyDescriptor(pr, ks[i]);\n" +
            "            if (d && typeof d.value === 'function' && !d.value[BB]) bbTraceMethod(pr, ks[i], bbTag(pr) + '.' + ks[i]);\n" +
            "          }\n" +
            "          pr = Object.getPrototypeOf(pr);\n" +
            "        }\n" +
            "      }, null, 250000, null);\n" +
            "      mod.traceTick = mod.ticks;\n" +
            "      mod.traceInfo = mod.nFns + ' fonctions \u00ab score \u00bb surveill\u00e9es (' + (Date.now() - t0) + ' ms, ' + info + ')';\n" +
            "    }\n" +
            "    // A move was saved: learn which function carried its points.\n" +
            "    function bbOnSave(T) {\n" +
            "      if (typeof T !== 'number' || !isFinite(T)) return;\n" +
            "      var prev = mod.lastT, from = mod.moveSeq, act = mod.active;\n" +
            "      mod.lastT = T;\n" +
            "      mod.moveSeq = mod.seq;\n" +
            "      if (typeof prev !== 'number' || !isFinite(prev)) return;\n" +
            "      if (T < prev && act) act.base = T; // new game: the total starts again from the save\n" +
            "      if (T < prev && act && !act.verified) {\n" +
            "        act.startT = T; act.base = T; act.sumOut = 0; act.sumRaw = 0; act.fired = 0; act.saves = 0; act.bad = 0; act.outAtSave = 0;\n" +
            "      }\n" +
            "      if (T <= prev) return;\n" +
            "      if (act) {\n" +
            "        act.saves++;\n" +
            "        var moveOut = act.sumOut - act.outAtSave;\n" +
            "        act.outAtSave = act.sumOut;\n" +
            "        // Points that went around the hooked function: it only carries part of the score.\n" +
            "        var bypass = act.kind === 'delta' ? T - prev > moveOut : moveOut === 0 || T !== act.lastOut;\n" +
            "        if (bypass && mod.mult !== 1 && ++act.partial >= 2) {\n" +
            "          for (var bk in mod.cands) if (mod.cands[bk].id === act.id) mod.black[bk] = true;\n" +
            "          mod.actInfo = '\u00e9cart\u00e9 : ' + act.id + ' ne porte qu\\'une partie des points';\n" +
            "          mod.active = null;\n" +
            "          bbActivate();\n" +
            "        }\n" +
            "        return;\n" +
            "      }\n" +
            "      mod.moves++;\n" +
            "      var D = T - prev, evs = [];\n" +
            "      for (var i = mod.trace.length - 1; i >= 0 && mod.trace[i].seq > from; i--) {\n" +
            "        var r = mod.trace[i], j;\n" +
            "        for (j = 0; j < r.a.length; j++) evs.push([r.seq, r.id, r.a[j][0], r.a[j][1]]);\n" +
            "        for (j = 0; j < r.r.length; j++) evs.push([r.rseq, r.id, r.r[j][0], r.r[j][1]]);\n" +
            "      }\n" +
            "      evs.sort(function (x, y) { return x[0] - y[0]; });\n" +
            "      var rank = 0, seen = {};\n" +
            "      for (var e = 0; e < evs.length; e++) {\n" +
            "        var v = evs[e][3];\n" +
            "        var kind = D >= 2 && v === D ? 'delta' : T >= 10 && v === T ? 'total' : null;\n" +
            "        if (!kind) continue;\n" +
            "        var key = evs[e][1] + ' ' + evs[e][2] + ' (' + (kind === 'delta' ? 'points' : 'total') + ')';\n" +
            "        if (seen[key]) continue;\n" +
            "        seen[key] = true;\n" +
            "        var c = mod.cands[key] || (mod.cands[key] = { key: key, id: evs[e][1], slot: evs[e][2], kind: kind, n: 0, hits: 0, first: mod.moves, lastV: null, ord: 0, ordN: 0 });\n" +
            "        c.hits++;\n" +
            "        if (c.lastV !== v) { c.n++; c.lastV = v; }\n" +
            "        c.ord = (c.ord * c.ordN + rank) / (c.ordN + 1);\n" +
            "        c.ordN++;\n" +
            "        rank++;\n" +
            "      }\n" +
            "      bbActivate();\n" +
            "    }\n" +
            "    function bbCover(c) { return Math.round(100 * c.hits / Math.max(1, mod.moves - c.first + 1)) / 100; }\n" +
            "    function bbActivate() {\n" +
            "      if (mod.active || mod.mult === 1 || mod.proven) return;\n" +
            "      // Prefer the function that carried the points on every move (not only placements), then the\n" +
            "      // points over the total, then for points the last one before the save (where they add up),\n" +
            "      // for a total the first one (the score itself, before its copies).\n" +
            "      var best = null, bc = 0;\n" +
            "      for (var k in mod.cands) {\n" +
            "        var c = mod.cands[k], fn = c.id.slice(c.id.lastIndexOf('.') + 1), cv = bbCover(c);\n" +
            "        if (c.n < 2 || mod.black[k] || NEVER.test(fn) || (READS.test(fn) && c.kind !== 'delta') || /Algorithm|Strategy/.test(c.id)) continue;\n" +
            "        var better = !best || cv > bc + 0.01 || (Math.abs(cv - bc) <= 0.01 && (\n" +
            "          (c.kind === 'delta' && best.kind !== 'delta') ||\n" +
            "          (c.kind === best.kind && (c.kind === 'delta' ? c.ord > best.ord : c.ord < best.ord))));\n" +
            "        if (better) { best = c; bc = cv; }\n" +
            "      }\n" +
            "      if (!best) return;\n" +
            "      mod.active = {\n" +
            "        key: best.key, id: best.id, slot: best.slot, kind: best.kind, base: mod.lastT, startT: mod.lastT,\n" +
            "        sumOut: 0, sumRaw: 0, fired: 0, saves: 0, bad: 0, verified: false, lastOut: null, outAtSave: 0, partial: 0\n" +
            "      };\n" +
            "      mod.actInfo = 'en test : ' + best.key;\n" +
            "    }\n" +
            "    // After a move with the hook on: the save and the display must both hold the multiplied score.\n" +
            "    function bbVerify() {\n" +
            "      var act = mod.active, S = mod.ui, T = mod.lastT;\n" +
            "      if (!act || act.verified || !act.fired || !act.saves || typeof S !== 'number' || typeof T !== 'number') return;\n" +
            "      var reached = act.kind === 'delta' ? T - act.startT >= act.sumOut : T >= act.lastOut;\n" +
            "      if (reached && S === T) {\n" +
            "        act.verified = true;\n" +
            "        mod.actInfo = 'actif et v\u00e9rifi\u00e9 : ' + act.key;\n" +
            "        return;\n" +
            "      }\n" +
            "      if (++act.bad < 2) return;\n" +
            "      mod.black[act.key] = true;\n" +
            "      mod.actInfo = '\u00e9cart\u00e9 : ' + act.key + ' (affich\u00e9 ' + S + ', sauv\u00e9 ' + T + ')';\n" +
            "      mod.active = null;\n" +
            "      bbActivate();\n" +
            "    }\n" +
            "\n" +
            "    function report() {\n" +
            "      var st = [], ins = [], w = [], cd = [], fs = [];\n" +
            "      var cl = Object.keys(mod.cands).map(function (k) { return mod.cands[k]; });\n" +
            "      cl.sort(function (x, y) { return y.n - x.n || x.ord - y.ord; });\n" +
            "      for (var ci = 0; ci < cl.length && ci < 8; ci++) {\n" +
            "        cd.push(cl[ci].key + ' : ' + cl[ci].hits + ' coups (' + Math.round(bbCover(cl[ci]) * 100) + ' %), rang ' + Math.round(cl[ci].ord * 10) / 10 + (mod.black[cl[ci].key] ? ', \u00e9cart\u00e9' : ''));\n" +
            "      }\n" +
            "      var fl = Object.keys(mod.fns).map(function (k) { return mod.fns[k]; }).filter(function (f) { return f.n > 0; });\n" +
            "      fl.sort(function (x, y) { return (y.last ? 1 : 0) - (x.last ? 1 : 0) || y.n - x.n; });\n" +
            "      for (var fi = 0; fi < fl.length && fi < 16; fi++) fs.push(fl[fi].id + ' \u00d7' + fl[fi].n + (fl[fi].last ? '  ' + fl[fi].last : ''));\n" +
            "      for (var sk in mod.storage) st.push(sk + '=' + mod.storage[sk]);\n" +
            "      for (var i = 0; i < mod.insts.length; i++) {\n" +
            "        var r = mod.insts[i], v = bbRaw(r.o);\n" +
            "        ins.push(short(r.label) + ' : ' + TARGET + '=' + v + (r.field ? ', champ ' + r.field + ' suivi' : r.note ? ', ' + r.note : ''));\n" +
            "      }\n" +
            "      for (var j = 0; j < mod.refs.length && w.length < 8; j++) {\n" +
            "        var rv;\n" +
            "        try { rv = mod.refs[j].get(); } catch (e) { rv = '?'; }\n" +
            "        w.push(mod.refs[j].label + '=' + rv);\n" +
            "      }\n" +
            "      var msg = JSON.stringify({\n" +
            "        v: 5, m: mod.mult, t: TARGET, i: ins, fi: mod.findInfo, n: [mod.nCalls, mod.nMult], k: mod.calls,\n" +
            "        ui: mod.ui, sv: mod.lastT, tr: mod.tr.info, w: w, us: mod.uiStacks, tf: mod.traceInfo,\n" +
            "        a3: mod.mult === 1 && !mod.active ? 'inactive \u00e0 x1 (elle continue d\\'apprendre)' : mod.actInfo,\n" +
            "        cd: cd, fs: fs, sf: mod.saveFrames, bl: Object.keys(mod.black), f: mod.finds, fn: mod.methods, ls: st, d: mod.deepInfo\n" +
            "      });\n" +
            "      if (msg === mod.last) return;\n" +
            "      mod.last = msg;\n" +
            "      try {\n" +
            "        jsb.reflection.callStaticMethod('app/blockblast/extension/ScoreMod', 'onJsReport', '(Ljava/lang/String;)V', msg);\n" +
            "      } catch (e) { console.log('[bbmod] ' + msg); }\n" +
            "    }\n" +
            "    mod.tick = function () {\n" +
            "      try {\n" +
            "        mod.ticks++;\n" +
            "        // Keep looking until an instance shows up; back off after a minute.\n" +
            "        if (!mod.insts.length && (mod.ticks < 30 || mod.ticks % 5 === 0)) bbFind();\n" +
            "        for (var i = 0; i < mod.insts.length; i++) {\n" +
            "          var rec = mod.insts[i];\n" +
            "          if (!rec.field) { mod.busy++; try { bbBacking(rec); } catch (e) {} finally { mod.busy--; } }\n" +
            "        }\n" +
            "      } catch (e) { mod.findInfo = 'erreur ' + e; }\n" +
            "      try { bbTrack(); } catch (e) { mod.tr.info = 'erreur ' + e; }\n" +
            "      try {\n" +
            "        if (mod.uiComp && (mod.traceTick < 0 || (mod.ticks - mod.traceTick >= 30 && !(mod.active && mod.active.verified)))) bbTraceScan();\n" +
            "        bbVerify();\n" +
            "        bbActivate();\n" +
            "      } catch (e) { mod.actInfo = 'erreur ' + e; }\n" +
            "      report();\n" +
            "    };\n" +
            "    // Deep search, run when the panel opens: where else does the score value live, and which\n" +
            "    // methods are named after the score.\n" +
            "    mod.deep = function () {\n" +
            "      var t0 = Date.now();\n" +
            "      try {\n" +
            "        var targets = {}, nt = 0;\n" +
            "        var add = function (v) { if (typeof v === 'number' && v >= 10 && !targets[v]) { targets[v] = true; nt++; } };\n" +
            "        add(bbSaved());\n" +
            "        add(bbUiScore());\n" +
            "        for (var ti = 0; ti < mod.insts.length; ti++) add(bbRaw(mod.insts[ti].o));\n" +
            "        for (var ri = 0; ri < mod.refs.length; ri++) { try { add(mod.refs[ri].get()); } catch (e) {} }\n" +
            "        var finds = [], logic = {}, ui = {}, protos = new Set();\n" +
            "        var info = bfs(function (o) {\n" +
            "          var pr = Object.getPrototypeOf(o), lvl = 0, cn = cname(o), into = isComp(o) ? ui : logic;\n" +
            "          while (pr && pr !== Object.prototype && lvl++ < 4) {\n" +
            "            if ((cc.Component && pr === cc.Component.prototype) || protos.has(pr)) break;\n" +
            "            protos.add(pr);\n" +
            "            var names;\n" +
            "            try { names = Object.getOwnPropertyNames(pr); } catch (e) { break; }\n" +
            "            for (var i = 0; i < names.length; i++) {\n" +
            "              if (!ANY.test(names[i])) continue;\n" +
            "              var d = Object.getOwnPropertyDescriptor(pr, names[i]);\n" +
            "              if (d && typeof d.value === 'function') into[cn + '.' + names[i] + '()'] = true;\n" +
            "              else if (d && (d.get || d.set)) into[cn + '.' + names[i] + ' (get/set)'] = true;\n" +
            "            }\n" +
            "            pr = Object.getPrototypeOf(pr);\n" +
            "          }\n" +
            "        }, function (path, val) {\n" +
            "          if (targets[val] && finds.length < 40) finds.push(short(path) + '=' + val);\n" +
            "        }, 250000, null);\n" +
            "        mod.finds = finds;\n" +
            "        mod.methods = Object.keys(logic).concat(Object.keys(ui)).slice(0, 40);\n" +
            "        mod.deepInfo = (Date.now() - t0) + ' ms, ' + info + ', ' + nt + ' valeurs cherch\u00e9es';\n" +
            "      } catch (e) { mod.deepInfo = 'erreur ' + e; }\n" +
            "      mod.last = '';\n" +
            "      report();\n" +
            "    };\n" +
            "    // Which storage keys the game writes for scores (best score save).\n" +
            "    try {\n" +
            "      var ls = cc.sys && cc.sys.localStorage;\n" +
            "      if (ls && !ls[BB]) {\n" +
            "        var orig = ls.setItem;\n" +
            "        ls.setItem = function bbSetItem(key, value) {\n" +
            "          try {\n" +
            "            if (String(key) === SAVE_KEY) {\n" +
            "              var sv = String(value), si = sv.lastIndexOf('^_^'), T = Number(si >= 0 ? sv.slice(si + 3) : sv);\n" +
            "              mod.saveFrames.push(mod.lastT + ' \u2192 ' + T + '  [' + bbFrames(16) + ']');\n" +
            "              if (mod.saveFrames.length > 2) mod.saveFrames.shift();\n" +
            "              bbOnSave(T);\n" +
            "            }\n" +
            "          } catch (e) {}\n" +
            "          try {\n" +
            "            if (/score|best|high|record/i.test(String(key))) {\n" +
            "              var sk = String(key).slice(0, 40);\n" +
            "              if (sk in mod.storage || Object.keys(mod.storage).length < 8) {\n" +
            "                mod.storage[sk] = String(value).slice(0, 60) + '  [' + bbFrames().split(' < ').slice(0, 3).join(' < ') + ']';\n" +
            "              }\n" +
            "            }\n" +
            "          } catch (e) {}\n" +
            "          return orig.apply(this, arguments);\n" +
            "        };\n" +
            "        ls[BB] = true;\n" +
            "      }\n" +
            "    } catch (e) {}\n" +
            "    mod.lastT = bbSaved();\n" +
            "    mod.tick();\n" +
            "    mod.timer = setInterval(mod.tick, 2000);\n" +
            "  } catch (e) { console.log('[bbmod] ' + e); }\n" +
            "})(__BBM__);\n";
}
