import io.github.khys.dailychecklist.PeriodLogic;
import java.util.Calendar;
import java.util.TimeZone;

/** PeriodLogic のJVM検証。実行: ./run-tests.sh (javac + java) */
public class PeriodLogicTest {
    static final TimeZone JST = TimeZone.getTimeZone("Asia/Tokyo");
    static int passed = 0, failed = 0;

    static long t(int y, int mo, int d, int h, int mi) {
        Calendar c = Calendar.getInstance(JST);
        c.set(y, mo - 1, d, h, mi, 0); c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }

    public static void main(String[] args) {
        int r400 = 4 * 60;
        // 1) 通常: 04:00リセット、当日22:50のチェックは当日23:00時点で完了
        check("same-day check is done",
            PeriodLogic.isDoneAuto(t(2026,11,30,22,50), t(2026,11,30,23,0), r400, 0, JST));
        // 2) 翌日04:00を過ぎたら前日のチェックは未完了に戻る
        check("check expires after next 04:00",
            !PeriodLogic.isDoneAuto(t(2026,11,30,22,50), t(2026,12,1,4,0), r400, 0, JST));
        check("check still done at 03:59 next day",
            PeriodLogic.isDoneAuto(t(2026,11,30,22,50), t(2026,12,1,3,59), r400, 0, JST));
        // 3) 回帰テスト (Web版の不具合): リセット時刻を 04:00 -> 22:53 に変更した場合、
        //    22:50 のチェックは 22:53 を過ぎたら復活してはいけない (日付キー一致だけだと復活する)
        int r2253 = 22 * 60 + 53;
        check("regression: old check does NOT revive after reset-time change",
            !PeriodLogic.isDoneAuto(t(2026,11,30,22,50), t(2026,11,30,22,54), r2253, 0, JST));
        check("check after new reset time is done",
            PeriodLogic.isDoneAuto(t(2026,11,30,22,55), t(2026,11,30,23,30), r2253, 0, JST));
        // 4) periodStart / nextReset
        check("periodStart before today's reset = yesterday",
            PeriodLogic.periodStart(t(2026,12,1,3,0), r400, JST) == t(2026,11,30,4,0));
        check("periodStart after today's reset = today",
            PeriodLogic.periodStart(t(2026,12,1,5,0), r400, JST) == t(2026,12,1,4,0));
        check("nextReset from 22:50 = next day 04:00",
            PeriodLogic.nextReset(t(2026,11,30,22,50), r400, JST) == t(2026,12,1,4,0));
        // 5) 手動リセット: それより前のチェックは無効、後のチェックは有効
        long mr = t(2026,11,30,20,0);
        check("manual: check before manual reset invalid",
            !PeriodLogic.isDoneManual(t(2026,11,30,19,0), mr));
        check("manual: check after manual reset valid",
            PeriodLogic.isDoneManual(t(2026,11,30,21,0), mr));
        check("manual: unchecked is not done", !PeriodLogic.isDoneManual(0, mr));
        // 6) 自動モードでも手動リセット時刻より前のチェックは無効
        check("auto+manualResetAt: old check invalid",
            !PeriodLogic.isDoneAuto(t(2026,11,30,22,50), t(2026,11,30,23,0), r400, t(2026,11,30,22,55), JST));

        System.out.println("RESULT: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
