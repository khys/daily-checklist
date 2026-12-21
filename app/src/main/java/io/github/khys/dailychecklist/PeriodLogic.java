package io.github.khys.dailychecklist;

import java.util.Calendar;
import java.util.TimeZone;

/**
 * リセット期間の計算 (純粋ロジック、JVMテスト可能)。
 *
 * 自動リセットの「完了」判定は日付キーではなく時刻で行う:
 * チェックした時刻 checkedAt が、現在のリセット期間
 * [直近のリセット時刻, 次のリセット時刻) の内側にある場合だけ完了とする。
 * これにより、リセット時刻を変更しても過去のチェックが復活しない
 * (Web版で実際に起きた不具合の再発防止)。
 */
public final class PeriodLogic {
    private PeriodLogic() {}

    /** nowMillis 時点で、resetMinutes (0..1439, ローカル時刻) の直近の発生時刻を返す。 */
    public static long periodStart(long nowMillis, int resetMinutes, TimeZone tz) {
        Calendar cal = Calendar.getInstance(tz);
        cal.setTimeInMillis(nowMillis);
        cal.set(Calendar.HOUR_OF_DAY, resetMinutes / 60);
        cal.set(Calendar.MINUTE, resetMinutes % 60);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        if (cal.getTimeInMillis() > nowMillis) {
            cal.add(Calendar.DAY_OF_YEAR, -1);
        }
        return cal.getTimeInMillis();
    }

    /** 次のリセット発生時刻を返す。 */
    public static long nextReset(long nowMillis, int resetMinutes, TimeZone tz) {
        long start = periodStart(nowMillis, resetMinutes, tz);
        Calendar cal = Calendar.getInstance(tz);
        cal.setTimeInMillis(start);
        cal.add(Calendar.DAY_OF_YEAR, 1);
        return cal.getTimeInMillis();
    }

    /**
     * 自動モードで「完了」かどうか。
     * checkedAt==0 は未チェック。manualResetAt より前のチェックも無効。
     */
    public static boolean isDoneAuto(long checkedAt, long nowMillis, int resetMinutes,
                                     long manualResetAt, TimeZone tz) {
        if (checkedAt <= 0) return false;
        if (checkedAt <= manualResetAt) return false;
        return checkedAt >= periodStart(nowMillis, resetMinutes, tz);
    }

    /** 手動モードで「完了」かどうか。最後の手動リセットより後のチェックだけ有効。 */
    public static boolean isDoneManual(long checkedAt, long manualResetAt) {
        return checkedAt > 0 && checkedAt > manualResetAt;
    }
}
