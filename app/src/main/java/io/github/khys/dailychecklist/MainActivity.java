package io.github.khys.dailychecklist;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.TimePickerDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

public class MainActivity extends Activity {
    // ---------- model ----------
    // v1.5: モデルは SyncLogic の Data/ListData/TaskData に移した (同期マージと
    // JVMテストのため)。内部 SharedPreferences が作業コピーで、同期ファイルは
    // その JSON を SAF 経由で共有するだけ。同期ファイル未設定時は従来どおり。

    private static final int REQ_EXPORT = 1001;
    private static final int REQ_IMPORT = 1002;
    private static final int REQ_SYNC_OPEN = 1003;
    private static final int REQ_SYNC_CREATE = 1004;
    private static final int PRIMARY = Color.rgb(0, 121, 107);      // #00796B (teal)
    private static final int PRIMARY_DARK = Color.rgb(0, 105, 92);  // #00695C
    private static final int TEAL_PALE = Color.rgb(224, 242, 241);  // #E0F2F1
    private static final int CHIP_BG = Color.rgb(238, 243, 242);
    private static final int BG = Color.rgb(247, 248, 250);         // #F7F8FA
    private static final int CARD = Color.WHITE;
    private static final int TEXT_DARK = Color.rgb(33, 37, 41);
    private static final int TEXT_MUTED = Color.rgb(117, 117, 117);
    private static final int BORDER = Color.rgb(224, 228, 232); // #E0E4E8
    private static final int TRACK = Color.rgb(224, 230, 232);
    private static final int DANGER = Color.rgb(198, 40, 40);

    private SyncLogic.Data data = new SyncLogic.Data();
    private volatile boolean syncBusy = false;
    private volatile boolean syncWritePending = false;
    private String currentId = null;
    private boolean settingsOpen = false;
    private String pendingExport = null;
    // 診断レポート送信 (v1.8): 送信中フラグと診断カードの状態行参照。
    // render() でカードが作り直されるたびに参照を差し替える。
    private volatile boolean reportSending = false;
    private TextView diagStatusView, diagCrashView, diagSendBtn, diagRetryBtn;
    // クラッシュ自動送信はプロセス内で1回だけ試す (回転での再生成で再送しない)
    private static boolean crashAutoSendAttempted = false;

    private LinearLayout root, contentBox, settingsPanel;
    private TextView banner, countdownView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final HashMap<String, Long> knownPeriods = new HashMap<>();
    private boolean ticking = false;
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            checkCrossing(true);
            updateCountdown();
            handler.postDelayed(this, 1000);
        }
    };

    // ---------- lifecycle ----------
    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        load();
        ensureDefaultList();
        save(); // v1.4 以前のデータのマイグレーション結果を確定させる
        buildUi();
        syncKnownPeriods();
        render();
        syncFromFile();
        maybeAutoSendCrash();
    }

    /** リストが1つも無い状態 (初回起動 / 同期で全削除) では空リストを1つ作る。 */
    private void ensureDefaultList() {
        if (data.lists.isEmpty()) {
            long now = System.currentTimeMillis();
            SyncLogic.ListData l = new SyncLogic.ListData();
            l.id = newId(); l.name = "寝る前"; l.mode = "auto"; l.resetMinutes = 4 * 60;
            l.updatedAt = now; l.orderKey = SyncLogic.ORDER_STEP; l.orderUpdatedAt = now;
            data.lists.add(l); currentId = l.id;
        }
        if (current() == null) currentId = data.lists.get(0).id;
    }

    @Override protected void onResume() {
        super.onResume();
        checkCrossing(true);
        syncFromFile();
        if (!ticking) { ticking = true; handler.postDelayed(ticker, 1000); }
    }

    @Override protected void onPause() {
        super.onPause();
        ticking = false;
        handler.removeCallbacks(ticker);
    }

    // ---------- persistence ----------
    private SharedPreferences prefs() { return getSharedPreferences("daily_checklist", MODE_PRIVATE); }

    /** ローカル保存のみ (作業コピー)。 */
    private void save() {
        try {
            JSONObject rootJ = dataToJson(data);
            rootJ.put("currentId", currentId == null ? JSONObject.NULL : currentId);
            prefs().edit().putString("data", rootJ.toString()).apply();
        } catch (Exception ignored) {}
    }

    /** データ変更時の保存: ローカル保存 + 同期ファイルへの書き出し。 */
    private void persist() {
        save();
        writeSyncFile();
    }

    private void load() {
        data = new SyncLogic.Data();
        String s = prefs().getString("data", null);
        if (s == null) return;
        try {
            JSONObject rootJ = new JSONObject(s);
            currentId = rootJ.isNull("currentId") ? null : rootJ.optString("currentId", null);
            data = dataFromJson(rootJ);
        } catch (Exception e) { data = new SyncLogic.Data(); }
    }

    private static JSONObject dataToJson(SyncLogic.Data d) throws Exception {
        JSONObject root = new JSONObject();
        root.put("app", "daily-checklist");
        root.put("version", 2);
        JSONArray arr = new JSONArray();
        for (SyncLogic.ListData l : d.lists) arr.put(listToJson(l));
        root.put("lists", arr);
        JSONObject lt = new JSONObject();
        for (String k : d.listTombstones.keySet()) lt.put(k, d.listTombstones.get(k));
        root.put("listTombstones", lt);
        JSONObject tt = new JSONObject();
        for (String k : d.taskTombstones.keySet()) tt.put(k, d.taskTombstones.get(k));
        root.put("taskTombstones", tt);
        return root;
    }

    /**
     * JSON → Data。v1.4 以前の形式 (updatedAt 等が無い) も読める:
     * その場合は updatedAt/orderUpdatedAt = 0、checkUpdatedAt = checkedAt、
     * orderKey は出現順から振り直す。ID が UUID 形式でなければ UUID に
     * 置き換える (データとチェック状態はそのまま引き継ぐ)。
     */
    private static SyncLogic.Data dataFromJson(JSONObject root) {
        SyncLogic.Data d = new SyncLogic.Data();
        JSONArray arr = root.optJSONArray("lists");
        if (arr != null) for (int i = 0; i < arr.length(); i++) {
            JSONObject j = arr.optJSONObject(i);
            if (j != null) d.lists.add(listFromJson(j, i));
        }
        readTombstones(root.optJSONObject("listTombstones"), d.listTombstones);
        readTombstones(root.optJSONObject("taskTombstones"), d.taskTombstones);
        SyncLogic.sortData(d);
        return d;
    }

    private static void readTombstones(JSONObject j, java.util.HashMap<String, Long> into) {
        if (j == null) return;
        Iterator<String> it = j.keys();
        while (it.hasNext()) {
            String k = it.next();
            into.put(k, j.optLong(k, 0));
        }
    }

    private static JSONObject listToJson(SyncLogic.ListData l) throws Exception {
        JSONObject j = new JSONObject();
        j.put("id", l.id); j.put("name", l.name); j.put("mode", l.mode);
        j.put("resetMinutes", l.resetMinutes); j.put("manualResetAt", l.manualResetAt);
        j.put("updatedAt", l.updatedAt);
        j.put("orderKey", l.orderKey); j.put("orderUpdatedAt", l.orderUpdatedAt);
        JSONArray ta = new JSONArray();
        for (SyncLogic.TaskData t : l.tasks) {
            JSONObject tj = new JSONObject();
            tj.put("id", t.id); tj.put("name", t.name); tj.put("checkedAt", t.checkedAt);
            tj.put("checkUpdatedAt", t.checkUpdatedAt);
            tj.put("updatedAt", t.updatedAt);
            tj.put("orderKey", t.orderKey); tj.put("orderUpdatedAt", t.orderUpdatedAt);
            ta.put(tj);
        }
        j.put("tasks", ta);
        return j;
    }

    private static boolean isUuid(String id) {
        if (id == null) return false;
        try { UUID.fromString(id); return true; } catch (Exception e) { return false; }
    }

    private static SyncLogic.ListData listFromJson(JSONObject j) { return listFromJson(j, 0); }

    private static SyncLogic.ListData listFromJson(JSONObject j, int index) {
        SyncLogic.ListData l = new SyncLogic.ListData();
        l.id = j.optString("id", "");
        if (!isUuid(l.id)) l.id = newId();
        l.name = j.optString("name", "リスト");
        l.mode = "manual".equals(j.optString("mode", "auto")) ? "manual" : "auto";
        l.resetMinutes = j.optInt("resetMinutes", 4 * 60);
        if (l.resetMinutes < 0 || l.resetMinutes > 1439) l.resetMinutes = 4 * 60;
        l.manualResetAt = j.optLong("manualResetAt", 0);
        l.updatedAt = j.optLong("updatedAt", 0);
        l.orderKey = j.optLong("orderKey", 0);
        if (l.orderKey == 0) l.orderKey = (index + 1) * SyncLogic.ORDER_STEP;
        l.orderUpdatedAt = j.optLong("orderUpdatedAt", 0);
        JSONArray ta = j.optJSONArray("tasks");
        if (ta != null) for (int i = 0; i < ta.length(); i++) {
            JSONObject tj = ta.optJSONObject(i);
            if (tj == null) continue;
            SyncLogic.TaskData t = new SyncLogic.TaskData();
            t.id = tj.optString("id", "");
            if (!isUuid(t.id)) t.id = newId();
            t.name = tj.optString("name", "");
            t.checkedAt = tj.optLong("checkedAt", 0);
            t.checkUpdatedAt = tj.optLong("checkUpdatedAt", t.checkedAt);
            t.updatedAt = tj.optLong("updatedAt", 0);
            t.orderKey = tj.optLong("orderKey", 0);
            if (t.orderKey == 0) t.orderKey = (i + 1) * SyncLogic.ORDER_STEP;
            t.orderUpdatedAt = tj.optLong("orderUpdatedAt", 0);
            if (!t.name.isEmpty()) l.tasks.add(t);
        }
        return l;
    }

    private static String newId() { return UUID.randomUUID().toString(); }
    private SyncLogic.ListData current() {
        for (SyncLogic.ListData l : data.lists) if (l.id.equals(currentId)) return l;
        return data.lists.isEmpty() ? null : data.lists.get(0);
    }

    private boolean isDone(SyncLogic.ListData l, SyncLogic.TaskData t, long now) {
        if ("manual".equals(l.mode)) return PeriodLogic.isDoneManual(t.checkedAt, l.manualResetAt);
        return PeriodLogic.isDoneAuto(t.checkedAt, now, l.resetMinutes, l.manualResetAt, TimeZone.getDefault());
    }


    // ---------- sync (SAF JSON file) ----------
    private Uri syncUri() {
        String s = prefs().getString("syncUri", null);
        return s == null ? null : Uri.parse(s);
    }

    private String syncFileName() {
        String name = prefs().getString("syncFileName", null);
        if (name != null && !name.isEmpty()) return name;
        Uri uri = syncUri();
        return uri == null ? null : queryDisplayName(uri);
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) {
                    String name = c.getString(i);
                    if (name != null && !name.isEmpty()) return name;
                }
            }
        } catch (Exception ignored) {}
        String seg = uri.getLastPathSegment();
        return seg != null && !seg.isEmpty() ? seg : "同期ファイル";
    }

    private static String formatSyncTime(long millis) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.JAPAN).format(new Date(millis));
    }

    private void recordSyncOk() {
        prefs().edit().putLong("lastSyncAt", System.currentTimeMillis())
            .remove("lastSyncError").apply();
        ReportLog.log(this, "sync ok");
    }

    private void recordSyncError(Exception e) {
        // レポートには例外クラス名だけ残す (メッセージは URI を含みうるため)
        ReportLog.log(this, "sync error: " + e.getClass().getSimpleName());
        String msg = e.getMessage();
        if (msg == null || msg.isEmpty()) msg = e.getClass().getSimpleName();
        if (msg.length() > 80) msg = msg.substring(0, 80);
        prefs().edit().putString("lastSyncError",
            formatSyncTime(System.currentTimeMillis()) + " " + msg).apply();
    }

    /** 状態行2: 最終同期時刻、失敗時は理由を時刻つきで出す。 */
    private String lastSyncLine() {
        String err = prefs().getString("lastSyncError", null);
        if (err != null && !err.isEmpty()) return "最終同期：失敗（" + err + "）";
        long at = prefs().getLong("lastSyncAt", 0);
        if (at <= 0) return "最終同期：まだ同期していません";
        return "最終同期：" + formatSyncTime(at);
    }

    private void writeSyncFile() {
        final Uri uri = syncUri();
        if (uri == null) return;
        if (syncBusy) { syncWritePending = true; return; }
        syncBusy = true;
        final String json;
        try {
            json = dataToJson(data).toString();
        } catch (Exception e) {
            syncBusy = false;
            recordSyncError(e);
            return;
        }
        new Thread(() -> {
            try (OutputStream os = getContentResolver().openOutputStream(uri, "wt")) {
                if (os == null) throw new java.io.IOException("ファイルを開けませんでした");
                os.write(json.getBytes(StandardCharsets.UTF_8));
                recordSyncOk();
            } catch (Exception e) {
                // Drive 側がオフライン等でもローカル動作は続ける。失敗は状態行に残す
                recordSyncError(e);
            } finally {
                syncBusy = false;
                if (syncWritePending) {
                    syncWritePending = false;
                    handler.post(this::writeSyncFile);
                }
            }
        }).start();
    }

    private void syncFromFile() { syncFromFile(false); }

    /** 起動/復帰/手動: 同期ファイルを読み、差分があればマージして取り込む。 */
    private void syncFromFile(final boolean manual) {
        final Uri uri = syncUri();
        if (uri == null || syncBusy) return;
        syncBusy = true;
        new Thread(() -> {
            String text = null;
            Exception error = null;
            try {
                StringBuilder sb = new StringBuilder();
                try (InputStream is = getContentResolver().openInputStream(uri);
                     BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                text = sb.toString();
            } catch (Exception e) {
                error = e;
            }
            final String fileText = text;
            final Exception readError = error;
            handler.post(() -> {
                syncBusy = false;
                if (readError != null) {
                    recordSyncError(readError);
                    if (manual) render();
                    return;
                }
                if (fileText == null || fileText.trim().isEmpty()) {
                    writeSyncFile(); // 空ファイルには現状を書き込む
                    if (manual) render();
                    return;
                }
                try {
                    SyncLogic.Data remote = dataFromJson(new JSONObject(fileText));
                    SyncLogic.Data merged = SyncLogic.merge(data, remote);
                    boolean changed = !SyncLogic.equalsData(merged, data);
                    if (changed) {
                        data = merged;
                        ensureDefaultList();
                        save();
                        syncKnownPeriods();
                    }
                    recordSyncOk();
                    // マージ結果がリモートと違う場合は書き戻して伝播させる
                    if (!SyncLogic.equalsData(merged, remote)) writeSyncFile();
                    if (changed || manual) render();
                } catch (Exception e) {
                    recordSyncError(e);
                    if (manual) render();
                }
            });
        }).start();
    }

    /** 並べ替え後: orderKey を振り直して並び順の更新時刻を進める。 */
    private void renumberLists() {
        long now = System.currentTimeMillis();
        for (int i = 0; i < data.lists.size(); i++) {
            data.lists.get(i).orderKey = (i + 1) * SyncLogic.ORDER_STEP;
            data.lists.get(i).orderUpdatedAt = now;
        }
    }

    private void renumberTasks(SyncLogic.ListData l) {
        long now = System.currentTimeMillis();
        for (int i = 0; i < l.tasks.size(); i++) {
            l.tasks.get(i).orderKey = (i + 1) * SyncLogic.ORDER_STEP;
            l.tasks.get(i).orderUpdatedAt = now;
        }
    }

    // ---------- reset crossing detection ----------
    private void syncKnownPeriods() {
        knownPeriods.clear();
        long now = System.currentTimeMillis();
        for (SyncLogic.ListData l : data.lists) if ("auto".equals(l.mode))
            knownPeriods.put(l.id, PeriodLogic.periodStart(now, l.resetMinutes, TimeZone.getDefault()));
    }

    /** 期間が切り替わっていたら UI を更新しバナーを出す。戻り値: 切り替わりがあったか。 */
    private boolean checkCrossing(boolean animate) {
        long now = System.currentTimeMillis();
        SyncLogic.ListData crossed = null;
        for (SyncLogic.ListData l : data.lists) {
            if (!"auto".equals(l.mode)) continue;
            long ps = PeriodLogic.periodStart(now, l.resetMinutes, TimeZone.getDefault());
            Long known = knownPeriods.get(l.id);
            if (known == null) { knownPeriods.put(l.id, ps); continue; }
            if (known.longValue() != ps) { knownPeriods.put(l.id, ps); crossed = l; }
        }
        if (crossed != null && contentBox != null) {
            render();
            showBanner("『" + crossed.name + "』をリセットしました");
            if (animate && contentBox != null) {
                contentBox.setAlpha(0.25f); contentBox.setTranslationY(12f);
                contentBox.animate().alpha(1f).translationY(0f).setDuration(450).start();
            }
            return true;
        }
        return false;
    }

    private void showBanner(String msg) {
        if (banner == null) return;
        banner.setText(msg);
        banner.setVisibility(View.VISIBLE);
        banner.setAlpha(0f); banner.setTranslationY(-16f);
        banner.animate().alpha(1f).translationY(0f).setDuration(300).start();
        handler.postDelayed(() -> {
            if (banner != null) banner.animate().alpha(0f).setDuration(400)
                .withEndAction(() -> { if (banner != null) banner.setVisibility(View.GONE); }).start();
        }, 3600);
    }

    private void updateCountdown() {
        if (countdownView == null) return;
        SyncLogic.ListData l = current();
        if (l == null || !"auto".equals(l.mode)) return;
        long now = System.currentTimeMillis();
        long next = PeriodLogic.nextReset(now, l.resetMinutes, TimeZone.getDefault());
        long diff = Math.max(0, next - now);
        long h = diff / 3600000, m = (diff % 3600000) / 60000;
        countdownView.setText("次回リセット " + fmtTime(l.resetMinutes) + "（あと " + h + "時間" + m + "分）");
    }

    private static String fmtTime(int minutes) {
        return String.format("%02d:%02d", minutes / 60, minutes % 60);
    }

    // ---------- UI ----------
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    private void buildUi() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        // targetSdk 35+ edge-to-edge: keep content clear of system bars.
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(0, insets.getSystemWindowInsetTop(), 0,
                    insets.getSystemWindowInsetBottom());
            return insets;
        });

        // flat white header with a teal accent bar (Material 3-like)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(Color.WHITE);
        header.setPadding(dp(18), dp(16), dp(18), dp(14));
        View accent = new View(this);
        accent.setBackground(roundRect(PRIMARY, 3));
        header.addView(accent, new LinearLayout.LayoutParams(dp(5), dp(30)));
        TextView title = new TextView(this);
        title.setText("デイリーチェックリスト");
        title.setTextSize(21); title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(TEXT_DARK);
        title.setPadding(dp(12), 0, 0, 0);
        header.addView(title);
        root.addView(header);
        // flat 1dp divider under the header
        View headerDivider = new View(this);
        headerDivider.setBackgroundColor(BORDER);
        root.addView(headerDivider, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        banner = new TextView(this);
        banner.setTextSize(15); banner.setTypeface(Typeface.DEFAULT_BOLD);
        banner.setTextColor(Color.WHITE); banner.setGravity(Gravity.CENTER);
        banner.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable bd = new GradientDrawable();
        bd.setColor(Color.rgb(255, 143, 0)); bd.setCornerRadius(dp(14));
        banner.setBackground(bd); banner.setVisibility(View.GONE);
        flatten(banner);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.setMargins(dp(12), dp(8), dp(12), 0);
        root.addView(banner, blp);

        ScrollView scroll = new ScrollView(this);
        contentBox = new LinearLayout(this);
        contentBox.setOrientation(LinearLayout.VERTICAL);
        contentBox.setPadding(dp(16), dp(14), dp(16), dp(24));
        scroll.addView(contentBox);
        root.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // version footer (v1.4, dynamic since v1.5): always visible at the very bottom of the
        // screen so the installed version can be read off a screenshot.
        TextView versionFooter = new TextView(this);
        String versionName = "";
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            versionName = pi.versionName == null ? "" : pi.versionName;
        } catch (Exception ignored) {}
        versionFooter.setText("DailyChecklist v" + versionName);
        versionFooter.setTextSize(11);
        versionFooter.setTextColor(TEXT_MUTED);
        versionFooter.setGravity(Gravity.CENTER);
        versionFooter.setPadding(0, dp(6), 0, dp(8));
        root.addView(versionFooter);
        setContentView(root);
    }

    // ---------- styling helpers (framework APIs only) ----------
    /** Kills every shadow source on a view (v1.3 root-cause fix).
     *  The app theme is android:Theme.Material.Light, whose button style
     *  (Widget.Material.Button) installs a StateListAnimator
     *  (@anim/button_state_list_anim_material) that animates a plain
     *  Button instance to elevation = @dimen/button_elevation_material
     *  (2dp) in its enabled base state — regardless of any custom background
     *  and regardless of the app never calling setElevation. That is why the
     *  v1.2 "remove all setElevation" pass changed nothing: there was nothing
     *  of the app's own left to remove; the elevation comes from the theme.
     *  The shadow is then drawn from the background drawable's outline, so it
     *  hugs the rounded pill/card edges. Nulling the animator and zeroing
     *  elevation/translationZ is the only reliable way to get a truly flat
     *  bordered look. Applied to every control and bordered container.
     *
     *  v1.4: even with flatten() applied to every Button factory, a soft
     *  shadow crescent still appeared along the bottom/right edges of
     *  ENABLED pill buttons on some devices, while
     *  disabled chips stayed flat. Rather than keep fighting the Button
     *  class (whose theme style, state list animators and vendor overlays
     *  can reintroduce elevation in device-specific ways), v1.4 removes
     *  android.widget.Button from the app's UI entirely: every tappable
     *  pill/chip is now a plain clickable TextView (see btn / smallBtn /
     *  tabChip below). A TextView has no Button theme style, no default
     *  elevation and no StateListAnimator, so there is no shadow source
     *  left to suppress. flatten() is still applied everywhere as
     *  belt-and-braces. */
    private static void flatten(View v) {
        v.setStateListAnimator(null);
        v.setElevation(0f);
        v.setTranslationZ(0f);
    }

    private GradientDrawable roundRect(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color); g.setCornerRadius(dp((int) radiusDp));
        return g;
    }
    /** Flat card definition (v1.2): white fill + 1dp light border + rounded
     *  corners — replaces the old raised card look. */
    private GradientDrawable flatCard(float radiusDp) {
        GradientDrawable g = roundRect(CARD, radiusDp);
        g.setStroke(dp(1), BORDER);
        return g;
    }
    private Drawable rippleBg(int color, float radiusDp, int strokeColor) {
        GradientDrawable g = roundRect(color, radiusDp);
        if (strokeColor != 0) g.setStroke(dp(1), strokeColor);
        int ripple = (color == Color.WHITE || color == CHIP_BG)
            ? Color.argb(38, 0, 0, 0) : Color.argb(64, 255, 255, 255);
        return new RippleDrawable(ColorStateList.valueOf(ripple), g, null);
    }

    /** Tappable pill control. Deliberately a TextView, NOT a Button (v1.4):
     *  a TextView carries no Widget.Material.Button theme style, no default
     *  elevation and no StateListAnimator, so the soft drop-shadow crescent
     *  that kept appearing on enabled Buttons cannot occur at all.
     *  Click handling is identical (setOnClickListener makes it clickable);
     *  setEnabled(false) still blocks clicks, and callers apply the same
     *  muted alpha treatment for the disabled look as before. */
    private TextView btn(String text, boolean primary) {
        TextView b = new TextView(this);
        flatten(b);
        b.setText(text); b.setTextSize(14);
        b.setAllCaps(false);
        b.setGravity(Gravity.CENTER);
        b.setMinWidth(0); b.setMinHeight(dp(46));
        b.setPadding(dp(20), dp(10), dp(20), dp(10));
        if (primary) {
            b.setTextColor(Color.WHITE); b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setBackground(rippleBg(PRIMARY, 23, 0));
        } else {
            b.setTextColor(TEXT_DARK);
            b.setBackground(rippleBg(Color.WHITE, 23, BORDER));
        }
        return b;
    }

    /** Compact pill chip used for the second-line task controls — fixed small size,
     *  so it can never steal width from the task title. TextView-based (v1.4),
     *  see btn() for why. */
    private TextView smallBtn(String text) { return smallBtn(text, false); }
    private TextView smallBtn(String text, boolean danger) {
        TextView b = new TextView(this);
        flatten(b);
        b.setText(text); b.setTextSize(13);
        b.setAllCaps(false);
        b.setGravity(Gravity.CENTER);
        b.setMinWidth(0); b.setMinHeight(0);
        b.setPadding(dp(14), dp(7), dp(14), dp(7));
        b.setTextColor(danger ? DANGER : Color.rgb(55, 71, 79));
        b.setBackground(rippleBg(CHIP_BG, 18, BORDER));
        return b;
    }

    /** List tab chip. TextView-based (v1.4), see btn() for why. */
    private TextView tabChip(String text, boolean selected) {
        TextView b = new TextView(this);
        flatten(b);
        b.setText(text); b.setTextSize(14);
        b.setAllCaps(false);
        b.setGravity(Gravity.CENTER);
        b.setMinWidth(0); b.setMinHeight(dp(40));
        b.setPadding(dp(18), dp(8), dp(18), dp(8));
        if (selected) {
            b.setTextColor(Color.WHITE); b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setBackground(rippleBg(PRIMARY, 20, 0));
        } else {
            b.setTextColor(TEXT_DARK);
            b.setBackground(rippleBg(Color.WHITE, 20, BORDER));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(8), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private void render() {
        if (contentBox == null) return;
        contentBox.removeAllViews();
        SyncLogic.ListData cur = current();
        if (cur == null) return;
        long now = System.currentTimeMillis();

        // --- tabs row ---
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setGravity(Gravity.CENTER_VERTICAL);
        HorizontalScrollView hscroll = new HorizontalScrollView(this);
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        for (SyncLogic.ListData l : data.lists) {
            TextView tb = tabChip(l.name, l.id.equals(cur.id));
            tb.setOnClickListener(v -> { currentId = l.id; settingsOpen = false; save(); render(); });
            tabs.addView(tb);
        }
        TextView addList = tabChip("＋ リスト追加", false);
        addList.setOnClickListener(v -> promptAddList());
        tabs.addView(addList);
        hscroll.setHorizontalScrollBarEnabled(false);
        hscroll.addView(tabs);
        tabRow.addView(hscroll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView settingsBtn = btn("リストの設定", false);
        settingsBtn.setMinHeight(dp(40));
        settingsBtn.setOnClickListener(v -> { settingsOpen = !settingsOpen; render(); });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.setMargins(dp(8), 0, 0, 0);
        tabRow.addView(settingsBtn, slp);
        contentBox.addView(tabRow);

        // --- settings panel (タブのすぐ下) ---
        settingsPanel = buildSettingsPanel(cur);
        settingsPanel.setVisibility(settingsOpen ? View.VISIBLE : View.GONE);
        contentBox.addView(settingsPanel);

        // --- progress ---
        int done = 0;
        for (SyncLogic.TaskData t : cur.tasks) if (isDone(cur, t, now)) done++;
        int total = cur.tasks.size(), remain = total - done;
        TextView prog = new TextView(this);
        prog.setTextSize(17); prog.setTypeface(Typeface.DEFAULT_BOLD);
        prog.setTextColor(TEXT_DARK);
        prog.setPadding(0, dp(16), 0, dp(8));
        prog.setText(total == 0 ? "タスクがありません。下から追加してください"
            : remain == 0 ? "全部できました 🎉（" + done + "/" + total + "）"
            : "あと " + remain + " 件（" + done + "/" + total + " 完了）");
        contentBox.addView(prog);

        // rounded custom progress bar (track + teal fill by weight)
        LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackground(roundRect(TRACK, 5));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(10));
        track.setLayoutParams(tlp);
        if (total > 0 && done > 0) {
            View fill = new View(this);
            fill.setBackground(roundRect(PRIMARY, 5));
            track.addView(fill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, done));
        }
        if (total > 0 && done < total) {
            View rest = new View(this);
            track.addView(rest, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, total - done));
        }
        contentBox.addView(track);

        countdownView = new TextView(this);
        countdownView.setTextSize(13); countdownView.setTextColor(TEXT_MUTED);
        countdownView.setPadding(0, dp(4), 0, dp(2));
        if ("manual".equals(cur.mode)) countdownView.setText("手動リセットモード（自動では消えません）");
        contentBox.addView(countdownView);
        updateCountdown();

        if ("manual".equals(cur.mode)) {
            TextView mr = btn("今すぐリセット", true);
            mr.setOnClickListener(v -> confirmManualReset(cur));
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mlp.setMargins(0, dp(6), 0, dp(2));
            contentBox.addView(mr, mlp);
        }

        // --- tasks ---
        for (int i = 0; i < cur.tasks.size(); i++) {
            final SyncLogic.TaskData t = cur.tasks.get(i);
            final int idx = i;
            boolean d = isDone(cur, t, now);
            // Two-line card: line 1 is checkbox + title ONLY, so the title always
            // gets the full card width (weight=1) and can never be squeezed into a
            // narrow column (the v1.0 vertical-text bug). Controls live on line 2.
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(16), dp(12), dp(16), dp(12));
            card.setBackground(flatCard(20));
            flatten(card);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.setMargins(0, dp(10), 0, 0);
            card.setLayoutParams(clp);

            LinearLayout line1 = new LinearLayout(this);
            line1.setOrientation(LinearLayout.HORIZONTAL);
            line1.setGravity(Gravity.CENTER_VERTICAL);

            CheckBox cb = new CheckBox(this);
            cb.setChecked(d); cb.setScaleX(1.4f); cb.setScaleY(1.4f);
            cb.setOnClickListener(v -> toggleTask(cur, t));
            line1.addView(cb, new LinearLayout.LayoutParams(dp(48), dp(48)));

            TextView name = new TextView(this);
            name.setText(t.name); name.setTextSize(18);
            name.setTextColor(TEXT_DARK);
            name.setPadding(dp(10), dp(6), 0, dp(6));
            if (d) { name.setPaintFlags(name.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG); name.setTextColor(TEXT_MUTED); }
            name.setOnClickListener(v -> toggleTask(cur, t));
            // weight=1 over the whole remaining width of line 1 — no siblings compete.
            line1.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(line1);

            LinearLayout line2 = new LinearLayout(this);
            line2.setOrientation(LinearLayout.HORIZONTAL);
            line2.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams l2lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            l2lp.setMargins(0, dp(6), 0, 0);
            line2.setLayoutParams(l2lp);
            TextView up = smallBtn("↑ 上へ"); up.setEnabled(idx > 0); up.setAlpha(idx > 0 ? 1f : 0.35f);
            up.setOnClickListener(v -> { cur.tasks.remove(idx); cur.tasks.add(idx - 1, t); renumberTasks(cur); persist(); render(); });
            TextView down = smallBtn("↓ 下へ"); down.setEnabled(idx < cur.tasks.size() - 1); down.setAlpha(idx < cur.tasks.size() - 1 ? 1f : 0.35f);
            down.setOnClickListener(v -> { cur.tasks.remove(idx); cur.tasks.add(idx + 1, t); renumberTasks(cur); persist(); render(); });
            TextView edit = smallBtn("編集");
            edit.setOnClickListener(v -> promptRenameTask(cur, t));
            TextView del = smallBtn("削除", true);
            del.setOnClickListener(v -> confirmDeleteTask(cur, t));
            line2.addView(up);
            LinearLayout.LayoutParams chipGap = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            chipGap.setMargins(dp(8), 0, 0, 0);
            line2.addView(down, chipGap);
            line2.addView(edit, chipGap);
            line2.addView(del, chipGap);
            card.addView(line2);
            contentBox.addView(card);
        }

        // --- add task ---
        LinearLayout addRow = new LinearLayout(this);
        addRow.setOrientation(LinearLayout.HORIZONTAL);
        addRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.setMargins(0, dp(18), 0, 0);
        addRow.setLayoutParams(alp);
        EditText input = new EditText(this);
        input.setHint("新しいタスク"); input.setTextSize(16); input.setSingleLine(true);
        input.setTextColor(TEXT_DARK);
        GradientDrawable ib = roundRect(Color.WHITE, 14); ib.setStroke(dp(1), BORDER);
        input.setBackground(ib);
        flatten(input);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        input.setMinHeight(dp(48));
        addRow.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView add = btn("追加", true);
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        addLp.setMargins(dp(10), 0, 0, 0);
        add.setLayoutParams(addLp);
        add.setOnClickListener(v -> {
            String s = input.getText().toString().trim();
            if (s.isEmpty()) { Toast.makeText(this, "タスク名を入力してください", Toast.LENGTH_SHORT).show(); return; }
            long nowMs = System.currentTimeMillis();
            SyncLogic.TaskData t = new SyncLogic.TaskData();
            t.id = newId(); t.name = s; t.checkedAt = 0; t.checkUpdatedAt = nowMs;
            t.updatedAt = nowMs;
            t.orderKey = SyncLogic.nextTaskOrderKey(cur); t.orderUpdatedAt = nowMs;
            cur.tasks.add(t); persist(); render();
        });
        addRow.addView(add);
        contentBox.addView(addRow);

        // --- export / import ---
        LinearLayout ioRow = new LinearLayout(this);
        ioRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.setMargins(0, dp(22), 0, 0);
        ioRow.setLayoutParams(ilp);
        TextView exp = btn("エクスポート", false);
        exp.setOnClickListener(v -> startExport());
        TextView imp = btn("インポート", false);
        imp.setOnClickListener(v -> startImport());
        ioRow.addView(exp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams impLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        impLp.setMargins(dp(10), 0, 0, 0);
        ioRow.addView(imp, impLp);
        contentBox.addView(ioRow);

        // --- sync card (v1.5): 設定画面が無いアプリなので、メイン画面下部の
        // エクスポート/インポートの近くに置く (他アプリと共通の同期カード仕様)
        contentBox.addView(syncCard());

        // --- 診断カード (v1.8): 同期カードへの同居をやめ独立させる
        // (統一仕様 2026-12-20)。共有シートは撤去し Firestore へ即送信。
        contentBox.addView(diagnosticsCard());

        TextView note = new TextView(this);
        note.setTextSize(12); note.setTextColor(TEXT_MUTED);
        note.setPadding(0, dp(10), 0, 0);
        note.setText("同期ファイルを設定しない場合、データはこの端末内にだけ保存されます（Web版とは同期しません）。");
        contentBox.addView(note);
    }


    /** 同期カード (全アプリ共通仕様)。ボタンは TextView ベース (v1.4 の影対策)。 */
    private LinearLayout syncCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(16));
        card.setBackground(flatCard(20));
        flatten(card);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMargins(0, dp(14), 0, 0);
        card.setLayoutParams(clp);

        TextView head = new TextView(this);
        head.setText("同期");
        head.setTextSize(16);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setTextColor(TEXT_DARK);
        card.addView(head);

        Uri uri = syncUri();
        TextView status1 = new TextView(this);
        status1.setTextSize(13);
        status1.setTextColor(TEXT_MUTED);
        status1.setPadding(0, dp(6), 0, 0);
        status1.setText(uri == null ? "同期ファイル：未設定" : "同期ファイル：" + syncFileName());
        card.addView(status1);

        TextView status2 = new TextView(this);
        status2.setTextSize(13);
        status2.setTextColor(TEXT_MUTED);
        status2.setPadding(0, dp(2), 0, 0);
        status2.setText(lastSyncLine());
        card.addView(status2);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.setMargins(0, dp(10), 0, 0);
        row.setLayoutParams(rlp);
        TextView pick = btn("同期ファイルを選ぶ", false);
        pick.setOnClickListener(v -> new AlertDialog.Builder(this)
            .setTitle("同期ファイル")
            .setItems(new CharSequence[]{"既存のファイルを選ぶ", "新しく作る"}, (d, which) -> {
                if (which == 0) {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/json");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    startActivityForResult(i, REQ_SYNC_OPEN);
                } else {
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/json");
                    i.putExtra(Intent.EXTRA_TITLE, "daily-checklist-sync.json");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    startActivityForResult(i, REQ_SYNC_CREATE);
                }
            })
            .setNegativeButton("キャンセル", null)
            .show());
        TextView now = btn("今すぐ同期する", false);
        if (uri == null) {
            now.setAlpha(0.4f);
            now.setClickable(false);
        } else {
            now.setOnClickListener(v -> syncFromFile(true));
        }
        row.addView(pick, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nlp.setMargins(dp(10), 0, 0, 0);
        row.addView(now, nlp);
        card.addView(row);

        TextView note = new TextView(this);
        note.setTextSize(12);
        note.setTextColor(TEXT_MUTED);
        note.setPadding(0, dp(10), 0, 0);
        note.setText("1台目で同期ファイルを作り、2台目では同じファイルを選んでください。変更は自動で同期されます。");
        card.addView(note);
        return card;
    }

    /** レポート用の同期状態行。設定有無と最終同期の時刻・結果だけを出し、
     * 同期ファイル名・パス・例外メッセージ (URI を含みうる) は出さない。 */
    private String reportSyncLine() {
        if (syncUri() == null) return "not configured";
        String err = prefs().getString("lastSyncError", null);
        if (err != null && !err.isEmpty()) {
            // lastSyncError は "yyyy-MM-dd HH:mm <message>" 形式。時刻だけ使う
            String when = err.length() >= 16 ? err.substring(0, 16) : "";
            return "configured, last result: failed at " + when;
        }
        long at = prefs().getLong("lastSyncAt", 0);
        if (at <= 0) return "configured, not synced yet";
        return "configured, last sync: " + formatSyncTime(at);
    }

    // ---------- 診断レポート送信 (v1.8, 統一仕様 2026-12-20) ----------
    // ボタン1つで即送信 (プレビューなし)。本文は従来の共有本文と同じで、
    // リスト名・タスク名・同期ファイル名は含めない。失敗時は同じ本文を
    // 再送待ちとして保持し「再送」ボタンで送り直す (共有シートへの
    // フォールバックなし)。クラッシュ記録は次回起動時に自動送信する。

    /** 診断カード。同期カードと同じフラット白カード＋細い薄グレー枠。 */
    private LinearLayout diagnosticsCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(16));
        card.setBackground(flatCard(20));
        flatten(card);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.setMargins(0, dp(14), 0, 0);
        card.setLayoutParams(clp);

        TextView head = new TextView(this);
        head.setText("診断");
        head.setTextSize(16);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setTextColor(TEXT_DARK);
        card.addView(head);

        diagStatusView = new TextView(this);
        diagStatusView.setTextSize(13);
        diagStatusView.setTextColor(TEXT_MUTED);
        diagStatusView.setPadding(0, dp(6), 0, 0);
        card.addView(diagStatusView);

        diagCrashView = new TextView(this);
        diagCrashView.setTextSize(13);
        diagCrashView.setTextColor(TEXT_MUTED);
        diagCrashView.setPadding(0, dp(2), 0, 0);
        card.addView(diagCrashView);

        diagSendBtn = btn("レポートを送信", false);
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sendLp.setMargins(0, dp(10), 0, 0);
        diagSendBtn.setLayoutParams(sendLp);
        diagSendBtn.setOnClickListener(v -> {
            String crashSnapshot = ReportLog.crashText(this);
            String body = ReportLog.buildReport(this, data, reportSyncLine());
            sendReport("manual", body, crashSnapshot);
        });
        card.addView(diagSendBtn);

        diagRetryBtn = btn("再送", false);
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        retryLp.setMargins(0, dp(10), 0, 0);
        diagRetryBtn.setLayoutParams(retryLp);
        diagRetryBtn.setOnClickListener(v -> {
            String body = ReportLog.pendingBody(this);
            String kind = prefs().getString("pendingReportKind", "manual");
            String snapshot = prefs().getString("pendingCrashSnapshot", "");
            if (!body.isEmpty()) sendReport(kind, body, snapshot);
        });
        card.addView(diagRetryBtn);

        refreshDiagnosticsCard();
        return card;
    }

    /** 状態行: 最終送信時刻と結果、未送信クラッシュ記録の有無。再送は
     * 再送待ち本文があるときだけ出す。 */
    private void refreshDiagnosticsCard() {
        if (diagStatusView == null) return;
        long at = prefs().getLong("lastReportAt", 0);
        if (reportSending) {
            diagStatusView.setText("送信中…");
        } else if (at <= 0) {
            diagStatusView.setText("最終送信：まだ送信していません");
        } else if (prefs().getBoolean("lastReportOk", false)) {
            diagStatusView.setText("最終送信：" + formatSyncTime(at) + " 成功");
        } else {
            String msg = prefs().getString("lastReportMsg", "");
            diagStatusView.setText("最終送信：" + formatSyncTime(at)
                + " 失敗" + (msg == null || msg.isEmpty() ? "" : "（" + msg + "）"));
        }
        diagCrashView.setText("未送信クラッシュ記録："
            + (ReportLog.hasCrash(this) ? "あり" : "なし"));
        boolean pending = !ReportLog.pendingBody(this).isEmpty();
        diagRetryBtn.setVisibility(pending ? View.VISIBLE : View.GONE);
        diagSendBtn.setAlpha(reportSending ? 0.4f : 1f);
        diagSendBtn.setClickable(!reportSending);
        diagRetryBtn.setAlpha(reportSending ? 0.4f : 1f);
        diagRetryBtn.setClickable(!reportSending);
    }

    /** 本文をそのまま送る。成功したら再送待ちと、本文に含めた
     * クラッシュ記録を取り除く。失敗したら同じ本文を再送待ちに残す。 */
    private void sendReport(String kind, String body, String crashSnapshot) {
        if (reportSending) return;
        reportSending = true;
        refreshDiagnosticsCard();
        new Thread(() -> ReportSender.send(this, kind, body, (ok, message) ->
            handler.post(() -> {
                reportSending = false;
                prefs().edit()
                    .putLong("lastReportAt", System.currentTimeMillis())
                    .putBoolean("lastReportOk", ok)
                    .putString("lastReportMsg", ok ? "" : message)
                    .apply();
                if (ok) {
                    ReportLog.clearPending(this);
                    prefs().edit().remove("pendingReportKind")
                        .remove("pendingCrashSnapshot").apply();
                    ReportLog.removeCrashPrefix(this, crashSnapshot);
                } else {
                    ReportLog.savePending(this, body);
                    prefs().edit().putString("pendingReportKind", kind)
                        .putString("pendingCrashSnapshot",
                            crashSnapshot == null ? "" : crashSnapshot)
                        .apply();
                }
                refreshDiagnosticsCard();
                Toast.makeText(this, ok ? message
                    : message + "。「再送」で送り直せます",
                    Toast.LENGTH_LONG).show();
            }))).start();
    }

    /** 起動時: 未送信クラッシュ記録を自動送信する (kind=crash)。
     * 再送待ちがクラッシュなら同じ本文を、再送待ちが手動レポートなら
     * それが解決するまで待つ (手動本文にもクラッシュが含まれるため)。
     * 失敗したら再送待ちとして残り、診断カードの「再送」で送れる。 */
    private void maybeAutoSendCrash() {
        if (crashAutoSendAttempted) return;
        crashAutoSendAttempted = true;
        String pending = ReportLog.pendingBody(this);
        if (!pending.isEmpty()) {
            if ("crash".equals(prefs().getString("pendingReportKind", ""))) {
                sendReport("crash", pending,
                    prefs().getString("pendingCrashSnapshot", ""));
            }
            return;
        }
        String crashSnapshot = ReportLog.crashText(this);
        if (crashSnapshot.isEmpty()) return;
        String body = ReportLog.buildReport(this, data, reportSyncLine());
        sendReport("crash", body, crashSnapshot);
    }

    private LinearLayout buildSettingsPanel(SyncLogic.ListData cur) {
        LinearLayout p = new LinearLayout(this);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setPadding(dp(16), dp(14), dp(16), dp(16));
        p.setBackground(flatCard(20));
        flatten(p);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.setMargins(0, dp(10), 0, dp(4));
        p.setLayoutParams(plp);

        TextView head = new TextView(this);
        head.setText("リストの設定"); head.setTextSize(16); head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setTextColor(TEXT_DARK);
        head.setPadding(0, 0, 0, dp(6));
        p.addView(head);

        // rename
        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setOrientation(LinearLayout.HORIZONTAL); nameRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText nameInput = new EditText(this);
        nameInput.setText(cur.name); nameInput.setTextSize(15); nameInput.setSingleLine(true);
        nameRow.addView(nameInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView saveName = smallBtn("名前を保存");
        saveName.setOnClickListener(v -> {
            String s = nameInput.getText().toString().trim();
            if (s.isEmpty()) { Toast.makeText(this, "リスト名を入力してください", Toast.LENGTH_SHORT).show(); return; }
            cur.name = s; cur.updatedAt = System.currentTimeMillis(); persist(); render();
            Toast.makeText(this, "名前を変更しました", Toast.LENGTH_SHORT).show();
        });
        nameRow.addView(saveName);
        p.addView(nameRow);

        // move left/right
        int pos = data.lists.indexOf(cur);
        LinearLayout moveRow = new LinearLayout(this);
        moveRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView left = smallBtn("← 左へ"); left.setEnabled(pos > 0);
        left.setOnClickListener(v -> { data.lists.remove(cur); data.lists.add(pos - 1, cur); renumberLists(); persist(); render(); });
        TextView right = smallBtn("右へ →"); right.setEnabled(pos < data.lists.size() - 1);
        right.setOnClickListener(v -> { data.lists.remove(cur); data.lists.add(pos + 1, cur); renumberLists(); persist(); render(); });
        moveRow.addView(left); moveRow.addView(right);
        p.addView(moveRow);

        // reset mode
        RadioGroup rg = new RadioGroup(this);
        rg.setOrientation(RadioGroup.HORIZONTAL);
        RadioButton auto = new RadioButton(this); auto.setText("自動リセット"); auto.setId(1);
        RadioButton manual = new RadioButton(this); manual.setText("手動リセット"); manual.setId(2);
        rg.addView(auto); rg.addView(manual);
        rg.check("manual".equals(cur.mode) ? 2 : 1);
        rg.setOnCheckedChangeListener((g, id) -> {
            cur.mode = (id == 2) ? "manual" : "auto";
            cur.updatedAt = System.currentTimeMillis();
            persist(); syncKnownPeriods(); render();
        });
        p.addView(rg);

        // reset time
        TextView timeBtn = btn("リセット時刻: " + fmtTime(cur.resetMinutes), false);
        timeBtn.setEnabled("auto".equals(cur.mode));
        timeBtn.setOnClickListener(v -> new TimePickerDialog(this,
            (view, h, m) -> { cur.resetMinutes = h * 60 + m; cur.updatedAt = System.currentTimeMillis(); persist(); syncKnownPeriods(); render(); },
            cur.resetMinutes / 60, cur.resetMinutes % 60, true).show());
        p.addView(timeBtn);

        if ("manual".equals(cur.mode)) {
            TextView mr = btn("今すぐリセット", true);
            mr.setOnClickListener(v -> confirmManualReset(cur));
            p.addView(mr);
        }

        TextView delList = btn("このリストを削除", false);
        delList.setTextColor(DANGER);
        delList.setOnClickListener(v -> confirmDeleteList(cur));
        p.addView(delList);
        return p;
    }

    // ---------- actions ----------
    private void toggleTask(SyncLogic.ListData l, SyncLogic.TaskData t) {
        long now = System.currentTimeMillis();
        t.checkedAt = isDone(l, t, now) ? 0 : now;
        t.checkUpdatedAt = now;
        persist(); render();
    }

    private void confirmManualReset(SyncLogic.ListData l) {
        new AlertDialog.Builder(this)
            .setTitle("リセットしますか？")
            .setMessage("『" + l.name + "』のチェックを全部外します。")
            .setPositiveButton("リセット", (d, w) -> {
                long now = System.currentTimeMillis();
                l.manualResetAt = now;
                l.updatedAt = now;
                for (SyncLogic.TaskData t : l.tasks) { t.checkedAt = 0; t.checkUpdatedAt = now; }
                persist(); render(); showBanner("『" + l.name + "』をリセットしました");
            })
            .setNegativeButton("キャンセル", null).show();
    }

    private void promptAddList() {
        EditText input = new EditText(this);
        input.setHint("リスト名"); input.setSingleLine(true);
        new AlertDialog.Builder(this).setTitle("リストを追加")
            .setView(input)
            .setPositiveButton("追加", (d, w) -> {
                String s = input.getText().toString().trim();
                if (s.isEmpty()) s = "新しいリスト";
                long now = System.currentTimeMillis();
                SyncLogic.ListData l = new SyncLogic.ListData();
                l.id = newId(); l.name = s; l.mode = "auto"; l.resetMinutes = 4 * 60;
                l.updatedAt = now;
                l.orderKey = SyncLogic.nextListOrderKey(data); l.orderUpdatedAt = now;
                data.lists.add(l); currentId = l.id; persist(); syncKnownPeriods(); render();
            })
            .setNegativeButton("キャンセル", null).show();
    }

    private void promptRenameTask(SyncLogic.ListData l, SyncLogic.TaskData t) {
        EditText input = new EditText(this);
        input.setText(t.name); input.setSingleLine(true);
        new AlertDialog.Builder(this).setTitle("タスク名を変更")
            .setView(input)
            .setPositiveButton("保存", (d, w) -> {
                String s = input.getText().toString().trim();
                if (!s.isEmpty()) { t.name = s; t.updatedAt = System.currentTimeMillis(); persist(); render(); }
            })
            .setNegativeButton("キャンセル", null).show();
    }

    private void confirmDeleteTask(SyncLogic.ListData l, SyncLogic.TaskData t) {
        new AlertDialog.Builder(this).setTitle("タスクを削除")
            .setMessage("「" + t.name + "」を削除しますか？")
            .setPositiveButton("削除", (d, w) -> {
                l.tasks.remove(t);
                data.taskTombstones.put(t.id, System.currentTimeMillis());
                persist(); render();
            })
            .setNegativeButton("キャンセル", null).show();
    }

    private void confirmDeleteList(SyncLogic.ListData l) {
        if (data.lists.size() <= 1) {
            Toast.makeText(this, "最後のリストは削除できません", Toast.LENGTH_SHORT).show(); return;
        }
        new AlertDialog.Builder(this).setTitle("リストを削除")
            .setMessage("『" + l.name + "』とそのタスクを削除しますか？")
            .setPositiveButton("削除", (d, w) -> {
                long now = System.currentTimeMillis();
                data.lists.remove(l);
                data.listTombstones.put(l.id, now);
                for (SyncLogic.TaskData t : l.tasks) data.taskTombstones.put(t.id, now);
                if (l.id.equals(currentId)) currentId = data.lists.get(0).id;
                settingsOpen = false; persist(); syncKnownPeriods(); render();
            })
            .setNegativeButton("キャンセル", null).show();
    }

    // ---------- export / import (SAF) ----------
    private void startExport() {
        try {
            JSONObject rootJ = dataToJson(data);
            rootJ.put("exportedAt", System.currentTimeMillis());
            pendingExport = rootJ.toString(2);
        } catch (Exception e) {
            Toast.makeText(this, "エクスポート用データの作成に失敗しました", Toast.LENGTH_LONG).show(); return;
        }
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        i.putExtra(Intent.EXTRA_TITLE, "daily-checklist-export.json");
        startActivityForResult(i, REQ_EXPORT);
    }

    private void startImport() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_IMPORT);
    }

    @Override protected void onActivityResult(int req, int res, Intent intentData) {
        super.onActivityResult(req, res, intentData);
        if (res != RESULT_OK || intentData == null || intentData.getData() == null) return;
        Uri uri = intentData.getData();
        if (req == REQ_SYNC_OPEN || req == REQ_SYNC_CREATE) {
            try {
                getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {}
            prefs().edit().putString("syncUri", uri.toString())
                .putString("syncFileName", queryDisplayName(uri))
                .remove("lastSyncError").apply();
            Toast.makeText(this, "同期ファイルを設定しました", Toast.LENGTH_SHORT).show();
            render();
            if (req == REQ_SYNC_CREATE) {
                writeSyncFile();
            } else {
                syncFromFile();
            }
        } else if (req == REQ_EXPORT) {
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                os.write(pendingExport.getBytes(StandardCharsets.UTF_8));
                Toast.makeText(this, "エクスポートしました", Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "エクスポートに失敗しました", Toast.LENGTH_LONG).show();
            }
        } else if (req == REQ_IMPORT) {
            try {
                StringBuilder sb = new StringBuilder();
                try (InputStream is = getContentResolver().openInputStream(uri);
                     BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String line; while ((line = br.readLine()) != null) sb.append(line);
                }
                JSONArray arr;
                String text = sb.toString().trim();
                if (text.startsWith("[")) arr = new JSONArray(text);
                else arr = new JSONObject(text).getJSONArray("lists");
                if (arr.length() == 0) throw new Exception("empty");
                int added = 0;
                long now = System.currentTimeMillis();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject j = arr.getJSONObject(i);
                    if (!j.has("name") || !j.has("tasks")) throw new Exception("bad list");
                    SyncLogic.ListData l = listFromJson(j);
                    l.id = newId(); // 既存と衝突させず新規リストとして追加
                    l.updatedAt = now;
                    l.orderKey = SyncLogic.nextListOrderKey(data); l.orderUpdatedAt = now;
                    for (int k = 0; k < l.tasks.size(); k++) {
                        SyncLogic.TaskData t = l.tasks.get(k);
                        t.id = newId();
                        t.updatedAt = now;
                        t.checkUpdatedAt = now;
                        t.orderKey = (k + 1) * SyncLogic.ORDER_STEP;
                        t.orderUpdatedAt = now;
                    }
                    data.lists.add(l); added++;
                }
                persist(); syncKnownPeriods(); render();
                Toast.makeText(this, added + " 件のリストをインポートしました", Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(this, "インポートに失敗しました：ファイル形式が正しくありません", Toast.LENGTH_LONG).show();
            }
        }
    }
}
