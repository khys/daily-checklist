import io.github.khys.dailychecklist.ReportSender;

/** ReportSender の純ロジックJVM検証 (v1.8)。実行: ./run-tests.sh
 * よく行く店ナビ FavNaviLogicTest のレポート部分を踏襲。 */
public class ReportSenderTest {
    static int passed = 0, failed = 0;

    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }

    public static void main(String[] args) {
        String payload = ReportSender.buildPayload(
                "io.github.khys.dailychecklist", "デイリーチェックリスト",
                "1.8", 9, "manual", "uid123", "line1\n\"quoted\"", 0L);
        check("report payload app", payload.contains(
                "\"app\":{\"stringValue\":\"io.github.khys.dailychecklist\"}"));
        check("report payload appName", payload.contains(
                "\"appName\":{\"stringValue\":\"デイリーチェックリスト\"}"));
        check("report payload versionCode", payload.contains(
                "\"versionCode\":{\"integerValue\":\"9\"}"));
        check("report payload kind crash", ReportSender.buildPayload(
                "io.github.khys.dailychecklist", "デイリーチェックリスト",
                "1.8", 9, "crash", "uid123", "body", 0L).contains(
                "\"kind\":{\"stringValue\":\"crash\"}"));
        check("report payload createdAt server time", payload.contains(
                "\"fieldPath\":\"createdAt\",\"setToServerValue\":\"REQUEST_TIME\""));
        check("report payload expireAt +30d", payload.contains(
                "\"expireAt\":{\"timestampValue\":\"1970-01-31T00:00:00.000Z\"}"));
        check("report payload body escaped", payload.contains(
                "line1\\n\\\"quoted\\\""));
        check("report jsonString", "abc".equals(ReportSender.jsonString(
                "{\"idToken\":\"abc\",\"localId\":\"u1\"}", "idToken")));
        check("report trimBody cap",
                ReportSender.trimBody("x".repeat(700000)).length() <= 600000);
        check("report configured", ReportSender.configured());

        System.out.println("ReportSenderTest: " + passed + " passed, "
                + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
