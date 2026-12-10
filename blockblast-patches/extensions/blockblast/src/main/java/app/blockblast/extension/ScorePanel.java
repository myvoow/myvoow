/*
 * Block Blast patches (Morphe). Licensed under the GNU General Public License v3.0.
 */
package app.blockblast.extension;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;


import org.json.JSONArray;
import org.json.JSONObject;

/** Hidden settings panel of the score multiplier, drawn over the game. */
final class ScorePanel {
    private static final Object PANEL_TAG = "blockblast_patches_panel";
    private static final float[] PRESETS = {1f, 2f, 5f, 10f};
    private static final int SLIDER_MAX = 100;

    private static final int COLOR_CARD = 0xF0202233;
    private static final int COLOR_BUTTON = 0xFF3B6FE0;
    private static final int COLOR_SELECTED = 0xFFFFB300;
    private static final int COLOR_SECONDARY = 0xFF4A4D63;

    private static final String PAUSE_JS =
            "try{if(typeof cc!=='undefined'){window.__bbmodPaused=cc.director.isPaused();cc.director.pause();}}catch(e){}";
    private static final String RESUME_JS =
            "try{if(typeof cc!=='undefined'&&!window.__bbmodPaused){cc.director.resume();}}catch(e){}";

    private final Activity activity;
    private final FrameLayout root;
    private final TextView value;
    private final TextView[] presetButtons = new TextView[PRESETS.length];
    private final SeekBar slider;
    private final EditText input;
    private final TextView status;
    private boolean updating;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            updateStatus();
            if (root.getParent() != null) root.postDelayed(this, 1000);
        }
    };

    static void show(Activity activity) {
        ViewGroup decor = (ViewGroup) activity.getWindow().getDecorView();
        if (decor.findViewWithTag(PANEL_TAG) != null) return;
        new ScorePanel(activity).open(decor);
    }

    private ScorePanel(Activity activity) {
        this.activity = activity;

        root = new FrameLayout(activity);
        root.setTag(PANEL_TAG);
        root.setBackgroundColor(0x99000000);
        root.setClickable(true); // The game gets no touch while the panel is open.
        root.setFocusableInTouchMode(true);
        root.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                if (keyCode != KeyEvent.KEYCODE_BACK) return false;
                if (event.getAction() == KeyEvent.ACTION_UP) close();
                return true;
            }
        });

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        card.setPadding(pad, pad, pad, pad);
        card.setBackgroundDrawable(rounded(COLOR_CARD, 16));
        card.setClickable(true);
        FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(dp(300),
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(card, cardParams);

        TextView title = text("Multiplicateur de score", 18);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(title);

        value = text("", 30);
        value.setTypeface(Typeface.DEFAULT_BOLD);
        value.setGravity(Gravity.CENTER);
        card.addView(value, matchWidth(dp(8)));

        LinearLayout presets = new LinearLayout(activity);
        presets.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < PRESETS.length; i++) {
            final float preset = PRESETS[i];
            TextView button = button(ScoreMod.format(preset), COLOR_BUTTON);
            button.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    apply(preset);
                }
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(40), 1f);
            if (i > 0) params.leftMargin = dp(6);
            presets.addView(button, params);
            presetButtons[i] = button;
        }
        card.addView(presets, matchWidth(dp(8)));

        slider = new SeekBar(activity);
        slider.setMax(SLIDER_MAX - 1);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser && !updating) apply(progress + 1);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        card.addView(slider, matchWidth(dp(12)));

        LinearLayout free = new LinearLayout(activity);
        free.setOrientation(LinearLayout.HORIZONTAL);
        free.setGravity(Gravity.CENTER_VERTICAL);
        input = new EditText(activity);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setSingleLine(true);
        input.setHint("1 à " + (int) ScoreMod.MAX);
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(0xFF9EA2B8);
        input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                applyInput();
                return true;
            }
        });
        free.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView ok = button("OK", COLOR_BUTTON);
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                applyInput();
            }
        });
        LinearLayout.LayoutParams okParams = new LinearLayout.LayoutParams(dp(56), dp(40));
        okParams.leftMargin = dp(6);
        free.addView(ok, okParams);
        card.addView(free, matchWidth(dp(4)));

        status = text("", 11);
        status.setTextColor(0xFFB8BCD0);
        status.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(status);
        card.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200)));
        ((LinearLayout.LayoutParams) scroll.getLayoutParams()).topMargin = dp(10);

        TextView copy = button("Copier le rapport", COLOR_SECONDARY);
        copy.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyReport();
            }
        });
        LinearLayout.LayoutParams copyParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36));
        copyParams.topMargin = dp(6);
        card.addView(copy, copyParams);

        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        TextView reset = button("Reset", COLOR_SECONDARY);
        reset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                apply(ScoreMod.MIN);
            }
        });
        actions.addView(reset, new LinearLayout.LayoutParams(0, dp(44), 1f));
        TextView close = button("Fermer", COLOR_BUTTON);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                close();
            }
        });
        LinearLayout.LayoutParams closeParams = new LinearLayout.LayoutParams(0, dp(44), 1f);
        closeParams.leftMargin = dp(8);
        actions.addView(close, closeParams);
        card.addView(actions, matchWidth(dp(12)));
    }

    private void open(ViewGroup decor) {
        decor.addView(root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        root.bringToFront();
        root.requestFocus();
        updateValue();
        ScoreMod.eval(activity, PAUSE_JS);
        // Installs the hooks now, so the panel can show what was found, then searches deeper.
        ScoreMod.inject();
        ScoreMod.deepScan();
        root.post(refresh);
    }

    private void close() {
        hideKeyboard();
        root.removeCallbacks(refresh);
        ViewGroup parent = (ViewGroup) root.getParent();
        if (parent != null) parent.removeView(root);
        ScoreMod.eval(activity, RESUME_JS);
    }

    private void apply(float multiplier) {
        ScoreMod.set(multiplier);
        updateValue();
    }

    private void applyInput() {
        String raw = input.getText().toString().trim().replace(',', '.');
        if (raw.length() == 0) return;
        try {
            apply(Float.parseFloat(raw));
            input.setText("");
            hideKeyboard();
        } catch (NumberFormatException e) {
            input.setError("Nombre invalide");
        }
    }

    private void updateValue() {
        float m = ScoreMod.get();
        value.setText(ScoreMod.format(m));
        updating = true;
        slider.setProgress(Math.max(0, Math.min(SLIDER_MAX, Math.round(m))) - 1);
        updating = false;
        for (int i = 0; i < PRESETS.length; i++) {
            presetButtons[i].setBackgroundDrawable(rounded(PRESETS[i] == m ? COLOR_SELECTED : COLOR_BUTTON, 10));
        }
        updateStatus();
    }

    private void updateStatus() {
        status.setText(buildReport());
    }

    private String buildReport() {
        StringBuilder sb = new StringBuilder();
        String error = ScoreMod.engineError;
        String report = ScoreMod.report;
        if (error != null) return sb.append("Moteur : ").append(error).toString();
        if (report == null) return sb.append("Moteur : en attente du jeu (lance une partie)").toString();
        try {
            JSONObject json = new JSONObject(report);
            JSONArray instances = json.optJSONArray("i");
            JSONArray counts = json.optJSONArray("n");
            String target = json.optString("t", "score");
            sb.append("Moteur OK, ").append(ScoreMod.format((float) json.optDouble("m", 1))).append(" (script v")
                    .append(json.optInt("v", 0)).append(')');
            if (instances == null || instances.length() == 0) {
                sb.append("\nScore du jeu : pas encore trouvé, lance une partie");
            } else {
                sb.append("\nScore du jeu : trouvé (").append(target).append(')');
            }
            list(sb, null, instances);
            String find = json.optString("fi", "");
            if (find.length() > 0) sb.append("\nRecherche : ").append(find);
            if (!json.isNull("ui") && json.has("ui")) sb.append("\nScore affiché : ").append(json.opt("ui"));
            if (!json.isNull("sv") && json.has("sv")) sb.append(", sauvegardé : ").append(json.opt("sv"));
            String fn = json.optString("a3", "");
            sb.append("\n\nFonction du score : ").append(fn.length() > 0 ? fn : "en apprentissage, joue des coups qui rapportent des points");
            String traced = json.optString("tf", "");
            if (traced.length() > 0) sb.append("\n").append(traced);
            list(sb, "Candidats (ont porté les points)", json.optJSONArray("cd"));
            list(sb, "Écartés", json.optJSONArray("bl"));
            String track = json.optString("tr", "");
            if (track.length() > 0) sb.append("\nSuivi du score : ").append(track);
            list(sb, "Scores suivis", json.optJSONArray("w"));
            if (counts != null && counts.length() == 2) {
                sb.append("\n\nChangements du score : ").append(counts.optInt(0))
                        .append(", multipliés : ").append(counts.optInt(1));
            }
            list(sb, "Derniers changements (avant → demandé ⇒ appliqué)", json.optJSONArray("k"));
            list(sb, "Mises à jour de l'affichage", json.optJSONArray("us"));
            list(sb, "Sauvegardes du score", json.optJSONArray("sf"));
            list(sb, "Appels des fonctions « score »", json.optJSONArray("fs"));
            String deep = json.optString("d", "");
            if (deep.length() > 0) {
                sb.append("\n\nRecherche profonde : ").append(deep);
                list(sb, "Mêmes valeurs que le score", json.optJSONArray("f"));
                list(sb, "Méthodes « score »", json.optJSONArray("fn"));
            }
            list(sb, "Sauvegardes", json.optJSONArray("ls"));
        } catch (Exception e) {
            sb.append("Rapport illisible");
        }
        return sb.toString();
    }

    private static void list(StringBuilder sb, String title, JSONArray items) throws Exception {
        if (items == null || items.length() == 0) return;
        if (title != null) sb.append("\n\n").append(title).append(" :");
        for (int i = 0; i < items.length(); i++) sb.append("\n• ").append(items.getString(i));
    }

    private void copyReport() {
        ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) return;
        clipboard.setPrimaryClip(ClipData.newPlainText("Block Blast score", buildReport()));
        Toast.makeText(activity, "Rapport copié", Toast.LENGTH_SHORT).show();
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
    }

    // ---- View helpers ----

    private int dp(float value) {
        return ScoreMod.dp(activity, value);
    }

    private TextView text(String s, float sp) {
        TextView view = new TextView(activity);
        view.setText(s);
        view.setTextColor(Color.WHITE);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        return view;
    }

    private TextView button(String label, int color) {
        TextView view = text(label, 15);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setGravity(Gravity.CENTER);
        view.setBackgroundDrawable(rounded(color, 10));
        view.setClickable(true);
        return view;
    }

    private GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radiusDp));
        return drawable;
    }

    private static LinearLayout.LayoutParams matchWidth(int topMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = topMargin;
        return params;
    }
}
