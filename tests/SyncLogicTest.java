import io.github.khys.dailychecklist.SyncLogic;

import java.util.UUID;

/** SyncLogic のJVM検証。実行: ./run-tests.sh (javac + java) */
public class SyncLogicTest {
    static int passed = 0, failed = 0;

    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }

    static String id() { return UUID.randomUUID().toString(); }

    static SyncLogic.TaskData task(String id, String name, long updatedAt, long orderKey) {
        SyncLogic.TaskData t = new SyncLogic.TaskData();
        t.id = id; t.name = name; t.updatedAt = updatedAt;
        t.orderKey = orderKey; t.orderUpdatedAt = updatedAt;
        return t;
    }

    static SyncLogic.ListData list(String id, String name, long updatedAt, long orderKey,
                                   SyncLogic.TaskData... tasks) {
        SyncLogic.ListData l = new SyncLogic.ListData();
        l.id = id; l.name = name; l.mode = "auto"; l.resetMinutes = 240;
        l.updatedAt = updatedAt; l.orderKey = orderKey; l.orderUpdatedAt = updatedAt;
        for (SyncLogic.TaskData t : tasks) l.tasks.add(t);
        return l;
    }

    static SyncLogic.Data data(SyncLogic.ListData... lists) {
        SyncLogic.Data d = new SyncLogic.Data();
        for (SyncLogic.ListData l : lists) d.lists.add(l);
        return d;
    }

    static SyncLogic.ListData findList(SyncLogic.Data d, String id) {
        for (SyncLogic.ListData l : d.lists) if (l.id.equals(id)) return l;
        return null;
    }

    static SyncLogic.TaskData findTask(SyncLogic.Data d, String listId, String taskId) {
        SyncLogic.ListData l = findList(d, listId);
        if (l == null) return null;
        for (SyncLogic.TaskData t : l.tasks) if (t.id.equals(taskId)) return t;
        return null;
    }

    public static void main(String[] args) {
        // 1. UUID union: 両側にしかないリスト/タスクが両方残る
        {
            String l1 = id(), l2 = id(), t1 = id(), t2 = id();
            SyncLogic.Data a = data(list(l1, "寝る前", 100, 1024, task(t1, "歯磨き", 100, 1024)));
            SyncLogic.Data b = data(list(l2, "朝", 100, 2048, task(t2, "洗顔", 100, 1024)));
            SyncLogic.Data m = SyncLogic.merge(a, b);
            check("union lists", m.lists.size() == 2
                && findTask(m, l1, t1) != null && findTask(m, l2, t2) != null);
            // 同一リスト内のタスク union
            SyncLogic.Data c = data(list(l1, "寝る前", 100, 1024, task(t2, "洗顔", 100, 2048)));
            SyncLogic.Data m2 = SyncLogic.merge(a, c);
            check("union tasks in same list", m2.lists.size() == 1
                && m2.lists.get(0).tasks.size() == 2);
        }

        // 2. updatedAt が新しい方が勝つ (リスト名/モード/リセット時刻、タスク名)
        {
            String l1 = id(), t1 = id();
            SyncLogic.ListData la = list(l1, "旧名", 100, 1024, task(t1, "旧タスク", 100, 1024));
            SyncLogic.ListData lb = list(l1, "新名", 200, 1024, task(t1, "新タスク", 200, 1024));
            lb.mode = "manual"; lb.resetMinutes = 300;
            SyncLogic.Data m = SyncLogic.merge(data(la), data(lb));
            SyncLogic.ListData ml = findList(m, l1);
            check("updatedAt wins list meta", "新名".equals(ml.name)
                && "manual".equals(ml.mode) && ml.resetMinutes == 300);
            check("updatedAt wins task name", "新タスク".equals(findTask(m, l1, t1).name));
            // 逆向きでも同じ結果 (古い方で上書きされない)
            SyncLogic.Data m2 = SyncLogic.merge(data(lb.copy()), data(la.copy()));
            check("updatedAt wins regardless of side",
                "新名".equals(findList(m2, l1).name));
        }

        // 3. 並び順: orderUpdatedAt が新しい方の orderKey が勝つ
        {
            String l1 = id(), l2 = id();
            SyncLogic.Data a = data(list(l1, "A", 100, 1024), list(l2, "B", 100, 2048));
            SyncLogic.ListData lb1 = list(l1, "A", 100, 2048);
            lb1.orderUpdatedAt = 500;
            SyncLogic.ListData lb2 = list(l2, "B", 100, 1024);
            lb2.orderUpdatedAt = 500;
            SyncLogic.Data m = SyncLogic.merge(a, data(lb1, lb2));
            check("order wins by orderUpdatedAt",
                m.lists.get(0).id.equals(l2) && m.lists.get(1).id.equals(l1));
        }

        // 4. tombstone: 削除が伝播する (タスク/リスト)
        {
            String l1 = id(), l2 = id(), t1 = id(), t2 = id();
            SyncLogic.Data a = data(
                list(l1, "寝る前", 100, 1024, task(t1, "歯磨き", 100, 1024), task(t2, "風呂", 100, 2048)),
                list(l2, "朝", 100, 2048));
            SyncLogic.Data b = data(list(l1, "寝る前", 100, 1024, task(t1, "歯磨き", 100, 1024)));
            b.taskTombstones.put(t2, 300L);
            b.listTombstones.put(l2, 300L);
            SyncLogic.Data m = SyncLogic.merge(a, b);
            check("tombstone deletes task", findTask(m, l1, t2) == null
                && findTask(m, l1, t1) != null);
            check("tombstone deletes list", findList(m, l2) == null && m.lists.size() == 1);
            check("tombstones are kept", m.taskTombstones.containsKey(t2)
                && m.listTombstones.containsKey(l2));
            // 削除より後に編集されていたらレコードが残る
            SyncLogic.Data c = data(list(l1, "寝る前", 100, 1024,
                task(t1, "歯磨き", 100, 1024), task(t2, "風呂(改)", 400, 2048)));
            SyncLogic.Data m2 = SyncLogic.merge(c, b);
            check("edit after delete resurrects task", findTask(m2, l1, t2) != null);
        }

        // 5. チェック状態マージ: checkUpdatedAt が新しい方が勝つ (両方向)
        {
            String l1 = id(), t1 = id();
            // A: 23:00 にチェック / B: 23:05 に外した → 未チェックが勝つ
            SyncLogic.TaskData ta = task(t1, "歯磨き", 100, 1024);
            ta.checkedAt = 2300; ta.checkUpdatedAt = 2300;
            SyncLogic.TaskData tb = task(t1, "歯磨き", 100, 1024);
            tb.checkedAt = 0; tb.checkUpdatedAt = 2305;
            SyncLogic.Data m = SyncLogic.merge(
                data(list(l1, "寝る前", 100, 1024, ta)),
                data(list(l1, "寝る前", 100, 1024, tb)));
            check("uncheck later wins", findTask(m, l1, t1).checkedAt == 0);
            // A: 23:00 に外した / B: 23:05 にチェック → チェックが勝つ
            SyncLogic.TaskData tc = task(t1, "歯磨き", 100, 1024);
            tc.checkedAt = 0; tc.checkUpdatedAt = 2300;
            SyncLogic.TaskData td = task(t1, "歯磨き", 100, 1024);
            td.checkedAt = 2305; td.checkUpdatedAt = 2305;
            SyncLogic.Data m2 = SyncLogic.merge(
                data(list(l1, "寝る前", 100, 1024, tc)),
                data(list(l1, "寝る前", 100, 1024, td)));
            check("check later wins", findTask(m2, l1, t1).checkedAt == 2305);
        }

        // 6. 手動リセットの伝播: checkedAt=0 + checkUpdatedAt=now が勝つ
        {
            String l1 = id(), t1 = id(), t2 = id();
            SyncLogic.TaskData ta1 = task(t1, "歯磨き", 100, 1024);
            ta1.checkedAt = 2000; ta1.checkUpdatedAt = 2000;
            SyncLogic.TaskData ta2 = task(t2, "風呂", 100, 2048);
            ta2.checkedAt = 2100; ta2.checkUpdatedAt = 2100;
            SyncLogic.ListData la = list(l1, "寝る前", 100, 1024, ta1, ta2);
            la.mode = "manual";
            // B で手動リセット (時刻 3000)
            SyncLogic.TaskData tb1 = task(t1, "歯磨き", 100, 1024);
            tb1.checkedAt = 0; tb1.checkUpdatedAt = 3000;
            SyncLogic.TaskData tb2 = task(t2, "風呂", 100, 2048);
            tb2.checkedAt = 0; tb2.checkUpdatedAt = 3000;
            SyncLogic.ListData lb = list(l1, "寝る前", 3000, 1024, tb1, tb2);
            lb.mode = "manual"; lb.manualResetAt = 3000;
            SyncLogic.Data m = SyncLogic.merge(data(la), data(lb));
            check("manual reset propagates",
                findTask(m, l1, t1).checkedAt == 0 && findTask(m, l1, t2).checkedAt == 0
                && findList(m, l1).manualResetAt == 3000);
            // リセット後に A で再チェックしたらそちらが勝つ
            SyncLogic.TaskData ta1b = task(t1, "歯磨き", 100, 1024);
            ta1b.checkedAt = 3100; ta1b.checkUpdatedAt = 3100;
            SyncLogic.Data m2 = SyncLogic.merge(
                data(list(l1, "寝る前", 100, 1024, ta1b)), data(lb.copy()));
            check("re-check after reset wins", findTask(m2, l1, t1).checkedAt == 3100);
        }

        // 7. 初回同期: ローカルに既存データ + 空ファイル → ローカルがそのまま残る
        {
            String l1 = id(), t1 = id();
            SyncLogic.TaskData t = task(t1, "歯磨き", 0, 1024);
            t.checkedAt = 2000; t.checkUpdatedAt = 2000;
            SyncLogic.Data local = data(list(l1, "寝る前", 0, 1024, t));
            SyncLogic.Data m = SyncLogic.merge(local, new SyncLogic.Data());
            check("first sync local + empty file keeps local",
                SyncLogic.equalsData(m, local));
        }

        // 8. 初回同期: 既存ファイル + 空ローカル → ファイルの内容が入る
        {
            String l1 = id(), t1 = id();
            SyncLogic.Data remote = data(list(l1, "寝る前", 100, 1024, task(t1, "歯磨き", 100, 1024)));
            SyncLogic.Data m = SyncLogic.merge(new SyncLogic.Data(), remote);
            check("first sync empty local + file takes file",
                SyncLogic.equalsData(m, remote));
        }

        // 9. 入力を破壊しない / equalsData
        {
            String l1 = id();
            SyncLogic.Data a = data(list(l1, "A", 100, 1024));
            SyncLogic.Data b = data(list(l1, "B", 200, 1024));
            SyncLogic.merge(a, b);
            check("merge does not mutate inputs", "A".equals(a.lists.get(0).name));
            check("equalsData detects difference", !SyncLogic.equalsData(a, b));
            check("equalsData same content", SyncLogic.equalsData(a, a.copy()));
        }

        System.out.println("SyncLogicTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
