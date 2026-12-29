package com.murat.phonelink;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.speech.RecognizerIntent;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/** Chat with the bots on the PC: messages from them, answers, and new messages typed or spoken to any bot. */
public class MainActivity extends Activity {
    static final int VOICE = 11;
    private Link link;
    private Msgs msgs;
    private SharedPreferences ui;
    private TextView status;
    private Button stopRead;
    private LinearLayout list;
    private ScrollView scroll;
    private EditText box;
    private Spinner to;
    private final List<String> projects = new ArrayList<>();
    private ArrayAdapter<String> toAdapter;
    private String wantProject;

    // v3.2: font and text size picked by the user ("Aa" button), saved in the "ui" prefs
    static final String[] FONT_NAMES = {"Default", "Sans", "Serif", "Monospace", "Condensed", "Light"};
    static final String[] FONT_FAMILIES = {null, "sans-serif", "serif", "monospace", "sans-serif-condensed",
            "sans-serif-light"};
    static final String[] SIZE_NAMES = {"Small", "Normal", "Large", "Extra large", "Huge"};
    static final int[] SIZES = {13, 15, 18, 22, 26};

    private Typeface font(boolean bold) {
        String fam = FONT_FAMILIES[Math.max(0, Math.min(FONT_FAMILIES.length - 1, ui.getInt("font", 0)))];
        Typeface base = fam == null ? Typeface.DEFAULT : Typeface.create(fam, Typeface.NORMAL);
        return bold ? Typeface.create(base, Typeface.BOLD) : base;
    }

    private int textSize() { return ui.getInt("text_size", 15); }

    // v4: theme and colors, chosen in Settings ("ui" prefs). Every color on the screen comes from here.
    static final String[] THEME_NAMES = {"Follow phone", "Light", "Dark"};
    static final String[] ACCENT_NAMES = {"Blue", "Green", "Purple", "Orange", "Gray"};
    static final int[][] ACCENTS = {{214, 234, 255, 40, 70, 110}, {214, 245, 220, 30, 80, 45},
            {232, 222, 250, 70, 50, 105}, {255, 230, 205, 105, 60, 25}, {230, 230, 230, 70, 70, 70}};
    private boolean dark;
    private int cBg, cPanel, cText, cSub, cBubble, cMine, cStroke, cOk, cBad, cAnswer;

    private void palette() {
        int t = ui.getInt("theme", 0);
        dark = t == 2 || (t == 0 && (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES);
        int[] a = ACCENTS[Math.max(0, Math.min(ACCENTS.length - 1, ui.getInt("accent", 0)))];
        cBg = dark ? Color.rgb(18, 18, 18) : Color.WHITE;
        cPanel = dark ? Color.rgb(30, 30, 30) : Color.rgb(245, 245, 245);
        cText = dark ? Color.rgb(235, 235, 235) : Color.BLACK;
        cSub = dark ? Color.rgb(170, 170, 170) : Color.DKGRAY;
        cBubble = dark ? Color.rgb(44, 44, 44) : Color.WHITE;
        cMine = dark ? Color.rgb(a[3], a[4], a[5]) : Color.rgb(a[0], a[1], a[2]);
        cStroke = dark ? Color.rgb(60, 60, 60) : Color.rgb(220, 220, 220);
        cOk = dark ? Color.rgb(110, 210, 120) : Color.rgb(0, 130, 0);
        cBad = dark ? Color.rgb(255, 120, 110) : Color.rgb(190, 0, 0);
        cAnswer = dark ? Color.rgb(120, 220, 130) : Color.rgb(0, 110, 0);
    }

    private AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(this, dark ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert);
    }

    private void applyFont() {
        box.setTypeface(font(false));
        box.setTextSize(textSize());
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        link = new Link(this);
        msgs = new Msgs(this);
        ui = getSharedPreferences("ui", MODE_PRIVATE);
        palette();
        setTheme(dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        getWindow().setStatusBarColor(cBg);
        getWindow().setNavigationBarColor(cBg);
        getWindow().getDecorView().setSystemUiVisibility(dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        build();
        handle(getIntent());
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        askBattery();
        if (link.configured()) LinkService.start(this);
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); handle(i); }

    private void handle(Intent i) {
        if (i == null) return;
        // Setup is accepted only by SetupActivity (adb shell only); this exported screen ignores it.
        wantProject = i.getStringExtra("project");
    }

    @Override
    protected void onResume() {
        super.onResume();
        LinkService.stopRing();                      // opening the app silences the PC-off alarm
        Msgs.listener = () -> runOnUiThread(this::refresh);
        refresh();
    }

    @Override protected void onPause() { Msgs.listener = null; super.onPause(); }

    private void askBattery() {
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm.isIgnoringBatteryOptimizations(getPackageName()) || ui.getBoolean("asked_battery", false)) return;
        ui.edit().putBoolean("asked_battery", true).apply();
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------ screen
    private void build() {
        FrameLayout root = new FrameLayout(this);
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(cBg);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(14), dp(8), dp(6), dp(8));
        TextView name = new TextView(this);
        name.setText("PhoneLink");
        name.setTextSize(20);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setTextColor(cText);
        top.addView(name);
        // The status line and the Stop reading button share ONE fixed slot, so the top bar never changes size
        // (v3.0 put the button beside the status; with 4 items the status wrapped one letter per line).
        FrameLayout slot = new FrameLayout(this);
        status = new TextView(this);
        status.setTextSize(12);
        status.setPadding(dp(10), 0, 0, 0);
        status.setMaxLines(2);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        slot.addView(status, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL));
        stopRead = new Button(this);                       // shown instead of the status while reading aloud
        stopRead.setText("Stop");
        stopRead.setAllCaps(false);
        stopRead.setSingleLine(true);
        stopRead.setVisibility(View.INVISIBLE);
        stopRead.setOnClickListener(v -> {
            Intent i = new Intent(this, LinkService.class).setAction(LinkService.ACT_STOP_SPEAK);
            startForegroundService(i);
        });
        slot.addView(stopRead, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL));
        top.addView(slot, new LinearLayout.LayoutParams(0, dp(48), 1));
        Button set = new Button(this);
        set.setText("Settings");
        set.setAllCaps(false);
        set.setOnClickListener(v -> settings());
        top.addView(set);
        col.addView(top);

        scroll = new ScrollView(this);
        scroll.setBackgroundColor(cPanel);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(8), dp(8), dp(8), dp(8));
        scroll.addView(list);
        col.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout toRow = new LinearLayout(this);
        toRow.setGravity(Gravity.CENTER_VERTICAL);
        toRow.setPadding(dp(10), dp(4), dp(10), 0);
        TextView tl = new TextView(this);
        tl.setText("To:");
        tl.setTextColor(cSub);
        toRow.addView(tl);
        to = new Spinner(this);
        toAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, projects);
        to.setAdapter(toAdapter);
        toRow.addView(to, new LinearLayout.LayoutParams(0, -2, 1));
        col.addView(toRow);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setPadding(dp(6), 0, dp(6), dp(6));
        box = new EditText(this);
        box.setHint("Type, or tap the mic and speak");
        box.setTextColor(cText);
        box.setHintTextColor(cSub);
        box.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        box.setMaxLines(4);
        bottom.addView(box, new LinearLayout.LayoutParams(0, -2, 1));
        ImageButton mic = new ImageButton(this);
        mic.setImageResource(android.R.drawable.ic_btn_speak_now);
        mic.setContentDescription("Speak");
        mic.setOnClickListener(v -> listen());
        bottom.addView(mic, new LinearLayout.LayoutParams(dp(52), dp(52)));
        Button send = new Button(this);
        send.setText("Send");
        send.setAllCaps(false);
        send.setOnClickListener(v -> sendBox());
        bottom.addView(send);
        col.addView(bottom);
        applyFont();
        setContentView(root);
    }

    private void listen() {
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Say your message to " + to.getSelectedItem());
        try { startActivityForResult(i, VOICE); }
        catch (ActivityNotFoundException e) {
            Toast.makeText(this, "No speech recognizer on this phone", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != VOICE || res != RESULT_OK || data == null) return;
        ArrayList<String> said = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
        if (said == null || said.isEmpty()) return;
        String old = box.getText().toString().trim();
        box.setText(old.isEmpty() ? said.get(0) : old + " " + said.get(0));
        box.setSelection(box.getText().length());
        if (ui.getBoolean("send_after_voice", false)) sendBox();
    }

    private void sendBox() {
        String t = box.getText().toString().trim();
        if (t.isEmpty()) return;
        Object p = to.getSelectedItem();
        msgs.queue(p == null ? "pc" : p.toString(), t, 0);
        box.setText("");
        LinkService.start(this);
        LinkService.wake();
    }

    private void answer(JSONObject m, String text) {
        msgs.queue(m.optString("project", "pc"), text, m.optLong("id"));
        LinkService.start(this);
        LinkService.wake();
    }

    private Spinner labeled(LinearLayout v, String label, String[] items, int sel) {
        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(cSub);
        l.setPadding(0, dp(8), 0, 0);
        v.addView(l);
        Spinner sp = new Spinner(this);
        sp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, items));
        sp.setSelection(Math.max(0, Math.min(items.length - 1, sel)));
        v.addView(sp);
        return sp;
    }

    private void settings() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setPadding(dp(20), dp(10), dp(20), 0);
        Spinner theme = labeled(v, "Theme", THEME_NAMES, ui.getInt("theme", 0));
        Spinner accent = labeled(v, "Color of your messages", ACCENT_NAMES, ui.getInt("accent", 0));
        Spinner fonts = labeled(v, "Font", FONT_NAMES, ui.getInt("font", 0));
        int curSize = 1;
        for (int i = 0; i < SIZES.length; i++) if (SIZES[i] == textSize()) curSize = i;
        Spinner sizes = labeled(v, "Text size", SIZE_NAMES, curSize);
        CheckBox read = new CheckBox(this);
        read.setPadding(0, dp(8), 0, 0);
        read.setText("Read new messages aloud");
        read.setChecked(ui.getBoolean("read_aloud", false));
        v.addView(read);
        CheckBox auto = new CheckBox(this);
        auto.setText("Send right after speaking (no Send tap)");
        auto.setChecked(ui.getBoolean("send_after_voice", false));
        v.addView(auto);
        TextView addrs = new TextView(this);
        StringBuilder sb = new StringBuilder("Ways to reach the PC:\n");
        for (String u : link.urls()) sb.append("  ").append(LinkService.label(u)).append(": ").append(u).append('\n');
        addrs.setText(sb.toString());
        addrs.setTextColor(cSub);
        addrs.setPadding(0, dp(10), 0, 0);
        v.addView(addrs);
        EditText extra = new EditText(this);
        extra.setHint("Add an address, e.g. https://100.101.102.103:8790");
        extra.setSingleLine(true);
        v.addView(extra);
        ScrollView sv = new ScrollView(this);
        sv.addView(v);
        dialog().setTitle("Settings").setView(sv)
                .setPositiveButton("Save", (d, w) -> {
                    boolean look = theme.getSelectedItemPosition() != ui.getInt("theme", 0)
                            || accent.getSelectedItemPosition() != ui.getInt("accent", 0);
                    ui.edit().putBoolean("read_aloud", read.isChecked())
                            .putBoolean("send_after_voice", auto.isChecked())
                            .putInt("theme", Math.max(0, theme.getSelectedItemPosition()))
                            .putInt("accent", Math.max(0, accent.getSelectedItemPosition()))
                            .putInt("font", Math.max(0, fonts.getSelectedItemPosition()))
                            .putInt("text_size", SIZES[Math.max(0, sizes.getSelectedItemPosition())]).apply();
                    if (look) { recreate(); return; }
                    applyFont();
                    refresh();
                    String e = extra.getText().toString().trim();
                    if (e.startsWith("https://")) {
                        try {
                            JSONArray a = new JSONArray(link.prefs.getString("extra_urls", "[]"));
                            a.put(e);
                            link.prefs.edit().putString("extra_urls", a.toString()).apply();
                        } catch (Exception ignored) { }
                    }
                    LinkService.wake();
                })
                .setNeutralButton("Reconnect", (d, w) -> { LinkService.start(this); LinkService.wake(); })
                .setNegativeButton("Close", null).show();
    }

    // ------------------------------------------------------------------ messages
    private void refresh() {
        String st = link.configured() ? Msgs.status : "Not set up: connect the phone to the PC by USB";
        status.setText(st);
        stopRead.setVisibility(LinkService.speaking ? View.VISIBLE : View.INVISIBLE);
        status.setVisibility(LinkService.speaking ? View.INVISIBLE : View.VISIBLE);
        status.setTextColor(st.startsWith("Connected") ? cOk : cBad);
        List<JSONObject> all = msgs.all();
        TreeSet<String> names = new TreeSet<>();
        names.add("pc");
        for (JSONObject m : all) names.add(m.optString("project", "pc"));
        Object cur = to.getSelectedItem();
        String keep = wantProject != null ? wantProject : cur == null ? ui.getString("to", "pc") : cur.toString();
        wantProject = null;
        projects.clear();
        projects.addAll(names);
        toAdapter.notifyDataSetChanged();
        to.setSelection(Math.max(0, projects.indexOf(keep)));
        ui.edit().putString("to", keep).apply();

        list.removeAllViews();
        SimpleDateFormat f = new SimpleDateFormat("MMM d HH:mm", Locale.US);
        if (all.isEmpty()) {
            TextView e = new TextView(this);
            e.setText("No messages yet. Messages from the bots on your PC appear here.");
            e.setTextColor(cSub);
            e.setTypeface(font(false));
            e.setTextSize(textSize());
            list.addView(e);
        }
        for (JSONObject m : all) list.addView(bubble(m, f));
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private View bubble(JSONObject m, SimpleDateFormat f) {
        boolean mine = "in".equals(m.optString("dir"));
        String project = m.optString("project", "pc");
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setPadding(dp(10), dp(6), dp(10), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(mine ? cMine : cBubble);
        bg.setStroke(1, cStroke);
        b.setBackground(bg);
        TextView head = new TextView(this);
        String when = f.format(new Date((long) (m.optDouble("ts", 0) * 1000)));
        head.setText((mine ? "You to " + project : project) + "  ·  " + when
                + (m.optBoolean("pending") ? "  ·  waiting to send" : ""));
        head.setTextSize(Math.max(11, textSize() - 4));
        head.setTypeface(font(false));
        head.setTextColor(cSub);
        b.addView(head);
        String title = m.optString("title");
        if (!title.isEmpty()) {
            TextView t = new TextView(this);
            t.setText(title);
            t.setTextColor(cText);
            t.setTypeface(font(true));
            t.setTextSize(textSize());
            b.addView(t);
        }
        String body = m.optString("body");
        if (!body.isEmpty()) {
            TextView t = new TextView(this);
            t.setText(body);
            t.setTextColor(cText);
            t.setTypeface(font(false));
            t.setTextSize(textSize());
            t.setTextIsSelectable(true);
            b.addView(t);
        }
        JSONArray ch = m.optJSONArray("choices");
        String ans = m.isNull("answer") ? "" : m.optString("answer", "");
        if (!mine && !ans.isEmpty()) {
            TextView a = new TextView(this);
            a.setText("You answered: " + ans);
            a.setTextColor(cAnswer);
            a.setTypeface(font(false));
            a.setTextSize(textSize());
            b.addView(a);
        } else if (!mine && ch != null && ch.length() > 0) {
            LinearLayout row = new LinearLayout(this);
            for (int i = 0; i < ch.length(); i++) {
                final String c = ch.optString(i);
                Button btn = new Button(this);
                btn.setText(c);
                btn.setAllCaps(false);
                btn.setOnClickListener(v -> answer(m, c));
                row.addView(btn);
            }
            b.addView(row);
        }
        if (!mine) b.setOnClickListener(v -> to.setSelection(Math.max(0, projects.indexOf(project))));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, -2);
        lp.gravity = mine ? Gravity.END : Gravity.START;
        lp.setMargins(mine ? dp(40) : 0, dp(4), mine ? 0 : dp(40), dp(4));
        b.setLayoutParams(lp);
        return b;
    }
}
