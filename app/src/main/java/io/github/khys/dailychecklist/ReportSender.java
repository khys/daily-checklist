package io.github.khys.dailychecklist;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 診断レポートを Firestore へワンタップ送信する（全アプリ共通の標準形）。
 *
 * Firebase SDK は使わず REST のみ: 匿名認証で ID トークンを取り、
 * reports コレクションへ 1 ドキュメント create する。ルール側で
 * create のみ許可され、読み取りは所有者だけ。refreshToken は端末内に
 * 保存して匿名ユーザーを量産しない。
 *
 * PROJECT_ID / API_KEY は google-services.json 相当の公開情報で秘密では
 * ない（アクセス制御はセキュリティルール）。未設定の間は送信せず、
 * その旨を呼び出し側へ返す（無言失敗なし）。
 *
 */
public final class ReportSender {
    // 設定値は全アプリ共通（公開情報）。google-services.json は不要。
    static final String PROJECT_ID = "app-reports-khys";
    static final String API_KEY = "AIzaSyCVYct0SF0U1rK7D-N4POjRttATNYg4KeY";

    private static final String APP_NAME = "デイリーチェックリスト";
    private static final String PREFS = "report_sender";
    static final int BODY_MAX_CHARS = 600_000;
    private static final long EXPIRE_MS = 30L * 24 * 60 * 60 * 1000;

    public interface Callback {
        void onResult(boolean ok, String message);
    }

    private ReportSender() {
    }

    public static boolean configured() {
        return !PROJECT_ID.isEmpty() && !API_KEY.isEmpty();
    }

    /** バックグラウンドスレッドで呼ぶこと。結果は Callback で返す。 */
    public static void send(Context context, String kind, String body,
                            Callback callback) {
        Context app = context.getApplicationContext();
        if (!configured()) {
            ReportLog.log(app, "report send skipped: not configured");
            callback.onResult(false, "レポート送信は未設定です");
            return;
        }
        try {
            String[] auth = authenticate(app); // {idToken, uid}
            String payload = buildPayload(app.getPackageName(), APP_NAME,
                    versionName(app), versionCode(app), kind, auth[1],
                    trimBody(body), System.currentTimeMillis());
            int status = postJson(
                    "https://firestore.googleapis.com/v1/projects/" + PROJECT_ID
                            + "/databases/(default)/documents:commit",
                    payload, auth[0]);
            if (status >= 200 && status < 300) {
                ReportLog.log(app, "report " + "send ok kind=" + kind
                        + " chars=" + Math.min(body.length(), BODY_MAX_CHARS));
                callback.onResult(true, "レポートを送信しました");
            } else {
                ReportLog.log(app, "report " + "send failed http=" + status);
                callback.onResult(false, "送信に失敗しました (HTTP " + status + ")");
            }
        } catch (Exception e) {
            ReportLog.log(app, "report " + "send failed: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            callback.onResult(false, "送信に失敗しました: "
                    + e.getClass().getSimpleName());
        }
    }

    /** 匿名認証。保存済み refreshToken があれば更新、なければ新規。 */
    private static String[] authenticate(Context context) throws Exception {
        SharedPreferences prefs =
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String refresh = prefs.getString("refreshToken", null);
        if (refresh != null) {
            try {
                String resp = postForm(
                        "https://securetoken.googleapis.com/v1/token?key=" + API_KEY,
                        "grant_type=refresh_token&refresh_token=" + urlEnc(refresh));
                String idToken = jsonString(resp, "id_token");
                String uid = jsonString(resp, "user_id");
                String newRefresh = jsonString(resp, "refresh_token");
                if (idToken != null && uid != null) {
                    if (newRefresh != null) {
                        prefs.edit().putString("refreshToken", newRefresh).apply();
                    }
                    return new String[]{idToken, uid};
                }
            } catch (Exception ignored) {
                // 失効していたら新規の匿名認証へ落とす。
            }
        }
        String resp = postJsonForBody(
                "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key="
                        + API_KEY,
                "{\"returnSecureToken\":true}");
        String idToken = jsonString(resp, "idToken");
        String uid = jsonString(resp, "localId");
        String newRefresh = jsonString(resp, "refreshToken");
        if (idToken == null || uid == null) {
            throw new IllegalStateException("anonymous auth failed");
        }
        if (newRefresh != null) {
            prefs.edit().putString("refreshToken", newRefresh).apply();
        }
        return new String[]{idToken, uid};
    }

    // ---- 純ロジック（テスト対象） ----

    /** 本文を上限に収める（末尾保持、行境界で切る）。 */
    public static String trimBody(String body) {
        if (body == null) return "";
        if (body.length() <= BODY_MAX_CHARS) return body;
        String tail = body.substring(body.length() - BODY_MAX_CHARS);
        int nl = tail.indexOf('\n');
        return nl >= 0 ? tail.substring(nl + 1) : tail;
    }

    /**
     * Firestore REST commit 用 JSON。createdAt は端末時計に頼らず
     * サーバー時刻 (REQUEST_TIME) で入れる（ルールで request.time と
     * 一致を強制するため）。docId は呼び出し側で一意に作る。
     */
    public static String buildPayload(String app, String appName,
                                      String versionName, long versionCode,
                                      String kind, String uid, String body,
                                      long nowMs) {
        String expire = rfc3339(nowMs + EXPIRE_MS);
        StringBuilder sb = new StringBuilder(body.length() + 512);
        sb.append("{\"writes\":[{\"update\":{\"name\":\"projects/")
          .append(PROJECT_ID)
          .append("/databases/(default)/documents/reports/")
          .append(docId(nowMs, uid))
          .append("\",\"fields\":{");
        field(sb, "app", strVal(app)); sb.append(',');
        field(sb, "appName", strVal(appName)); sb.append(',');
        field(sb, "versionName", strVal(versionName)); sb.append(',');
        field(sb, "versionCode", "{\"integerValue\":\"" + versionCode + "\"}");
        sb.append(',');
        field(sb, "kind", strVal(kind)); sb.append(',');
        field(sb, "uid", strVal(uid)); sb.append(',');
        field(sb, "body", strVal(body)); sb.append(',');
        field(sb, "expireAt", "{\"timestampValue\":\"" + expire + "\"}");
        sb.append("}},\"updateTransforms\":[{\"fieldPath\":\"createdAt\","
                + "\"setToServerValue\":\"REQUEST_TIME\"}]}]}");
        return sb.toString();
    }

    static String docId(long nowMs, String uid) {
        String u = uid == null ? "" : uid.replaceAll("[^A-Za-z0-9]", "");
        if (u.length() > 8) u = u.substring(0, 8);
        return nowMs + "-" + u + "-"
                + Integer.toHexString((int) (Math.random() * 0xFFFFFF));
    }

    private static void field(StringBuilder sb, String name, String valueJson) {
        sb.append('"').append(name).append("\":").append(valueJson);
    }

    private static String strVal(String s) {
        return "{\"stringValue\":\"" + jsonEscape(s) + "\"}";
    }

    public static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    /** 応答 JSON から文字列フィールドを1つ拾う（簡易パーサ）。 */
    public static String jsonString(String json, String key) {
        if (json == null) return null;
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) return null;
        int colon = json.indexOf(':', i + needle.length());
        if (colon < 0) return null;
        int start = json.indexOf('"', colon);
        if (start < 0) return null;
        StringBuilder sb = new StringBuilder();
        for (int p = start + 1; p < json.length(); p++) {
            char c = json.charAt(p);
            if (c == '\\' && p + 1 < json.length()) {
                char n = json.charAt(++p);
                switch (n) {
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (p + 4 < json.length()) {
                            sb.append((char) Integer.parseInt(
                                    json.substring(p + 1, p + 5), 16));
                            p += 4;
                        }
                        break;
                    default: sb.append(n);
                }
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    static String rfc3339(long ms) {
        SimpleDateFormat f = new SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms));
    }

    // ---- HTTP ----

    private static int postJson(String url, String json, String bearer)
            throws Exception {
        HttpURLConnection conn = open(url, "application/json", bearer);
        writeBody(conn, json);
        int status = conn.getResponseCode();
        drain(conn, status);
        return status;
    }

    private static String postJsonForBody(String url, String json) throws Exception {
        HttpURLConnection conn = open(url, "application/json", null);
        writeBody(conn, json);
        return readBody(conn);
    }

    private static String postForm(String url, String form) throws Exception {
        HttpURLConnection conn = open(url,
                "application/x-www-form-urlencoded", null);
        writeBody(conn, form);
        return readBody(conn);
    }

    private static HttpURLConnection open(String url, String contentType,
                                          String bearer) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(15000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", contentType);
        if (bearer != null) {
            conn.setRequestProperty("Authorization", "Bearer " + bearer);
        }
        return conn;
    }

    private static void writeBody(HttpURLConnection conn, String body)
            throws Exception {
        try (OutputStream out = conn.getOutputStream()) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String readBody(HttpURLConnection conn) throws Exception {
        int status = conn.getResponseCode();
        InputStream in = status >= 200 && status < 300
                ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
        }
        if (status < 200 || status >= 300) {
            throw new IllegalStateException("HTTP " + status);
        }
        return sb.toString();
    }

    private static void drain(HttpURLConnection conn, int status) {
        try {
            InputStream in = status >= 200 && status < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            if (in != null) {
                byte[] buf = new byte[4096];
                while (in.read(buf) > 0) {
                    // discard
                }
                in.close();
            }
        } catch (Exception ignored) {
        }
    }

    private static String urlEnc(String s) throws Exception {
        return java.net.URLEncoder.encode(s, "UTF-8");
    }

    private static String versionName(Context context) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return info.versionName != null ? info.versionName : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static long versionCode(Context context) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28
                    ? info.getLongVersionCode() : info.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }
}
