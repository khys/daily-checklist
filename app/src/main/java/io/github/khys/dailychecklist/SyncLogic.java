package io.github.khys.dailychecklist;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 同期マージの純粋ロジック (JVMテスト可能、Android API / org.json 非依存)。
 *
 * データモデル (v1.5):
 * - リスト/タスクは UUID で識別し、2台分の集合を union する。
 * - リストのメタデータ (name/mode/resetMinutes/manualResetAt) とタスク名は
 *   updatedAt が新しい方が勝つ。並び順は orderKey + orderUpdatedAt で別管理し、
 *   orderUpdatedAt が新しい方の orderKey を採用する (週末交換タスクと同じ方式)。
 * - チェック状態は checkedAt (チェックした時刻、0=未チェック) と
 *   checkUpdatedAt (チェック状態が最後に変わった時刻。手動で外した場合や
 *   手動リセットも含む) の組で持ち、checkUpdatedAt が新しい方を採用する。
 *   これにより「Aでチェック → Bで外す」のような競合でも、後から行われた
 *   操作が勝つ。自動リセット判定 (PeriodLogic) はマージ後の checkedAt に
 *   対して従来どおり働く。
 * - 削除は tombstone (削除した ID → 削除時刻) で伝播する。tombstone の時刻が
 *   対象レコードの最終更新 (updatedAt / checkUpdatedAt / orderUpdatedAt の最大)
 *   以上なら削除が勝ち、それより後に編集されていたらレコードが残る。
 * - tombstone 自体も union し、時刻は新しい方を残す。
 */
public final class SyncLogic {
    private SyncLogic() {}

    public static final long ORDER_STEP = 1024L;

    public static class TaskData {
        public String id;
        public String name;
        public long checkedAt;      // チェックした時刻 (0 = 未チェック)
        public long checkUpdatedAt; // チェック状態の最終変更時刻
        public long updatedAt;      // 名前の最終更新時刻
        public long orderKey;       // 並び順キー (小さい方が先)
        public long orderUpdatedAt; // orderKey の最終更新時刻

        public TaskData copy() {
            TaskData t = new TaskData();
            t.id = id; t.name = name;
            t.checkedAt = checkedAt; t.checkUpdatedAt = checkUpdatedAt;
            t.updatedAt = updatedAt;
            t.orderKey = orderKey; t.orderUpdatedAt = orderUpdatedAt;
            return t;
        }
        long lastTouch() {
            return Math.max(updatedAt, Math.max(checkUpdatedAt, orderUpdatedAt));
        }
    }

    public static class ListData {
        public String id;
        public String name;
        public String mode; // "auto" | "manual"
        public int resetMinutes = 4 * 60;
        public long manualResetAt;
        public long updatedAt;      // name/mode/resetMinutes/manualResetAt の最終更新
        public long orderKey;
        public long orderUpdatedAt;
        public ArrayList<TaskData> tasks = new ArrayList<>();

        public ListData copy() {
            ListData l = new ListData();
            l.id = id; l.name = name; l.mode = mode;
            l.resetMinutes = resetMinutes; l.manualResetAt = manualResetAt;
            l.updatedAt = updatedAt;
            l.orderKey = orderKey; l.orderUpdatedAt = orderUpdatedAt;
            for (TaskData t : tasks) l.tasks.add(t.copy());
            return l;
        }
        long lastTouch() { return Math.max(updatedAt, orderUpdatedAt); }
    }

    public static class Data {
        public ArrayList<ListData> lists = new ArrayList<>();
        public HashMap<String, Long> listTombstones = new HashMap<>();
        public HashMap<String, Long> taskTombstones = new HashMap<>();

        public Data copy() {
            Data d = new Data();
            for (ListData l : lists) d.lists.add(l.copy());
            d.listTombstones.putAll(listTombstones);
            d.taskTombstones.putAll(taskTombstones);
            return d;
        }
    }

    private static final Comparator<ListData> LIST_ORDER = (a, b) -> {
        if (a.orderKey != b.orderKey) return a.orderKey < b.orderKey ? -1 : 1;
        return a.id.compareTo(b.id);
    };
    private static final Comparator<TaskData> TASK_ORDER = (a, b) -> {
        if (a.orderKey != b.orderKey) return a.orderKey < b.orderKey ? -1 : 1;
        return a.id.compareTo(b.id);
    };

    /** 並び順キーで整列する (マージ後・読み込み後の正規化)。 */
    public static void sortData(Data d) {
        Collections.sort(d.lists, LIST_ORDER);
        for (ListData l : d.lists) Collections.sort(l.tasks, TASK_ORDER);
    }

    private static HashMap<String, Long> mergeTombstones(
            HashMap<String, Long> a, HashMap<String, Long> b) {
        HashMap<String, Long> out = new HashMap<>(a);
        for (Map.Entry<String, Long> e : b.entrySet()) {
            Long cur = out.get(e.getKey());
            if (cur == null || e.getValue() > cur) out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    /** 同一 ID のタスク2件をマージする (フィールドごとに新しい方が勝つ)。 */
    private static TaskData mergeTask(TaskData a, TaskData b) {
        TaskData out = a.copy();
        if (b.updatedAt > a.updatedAt) {
            out.name = b.name;
            out.updatedAt = b.updatedAt;
        }
        if (b.checkUpdatedAt > a.checkUpdatedAt) {
            out.checkedAt = b.checkedAt;
            out.checkUpdatedAt = b.checkUpdatedAt;
        }
        if (b.orderUpdatedAt > a.orderUpdatedAt) {
            out.orderKey = b.orderKey;
            out.orderUpdatedAt = b.orderUpdatedAt;
        }
        return out;
    }

    /** 同一 ID のリスト2件をマージする (タスクは ID union)。 */
    private static ListData mergeList(ListData a, ListData b) {
        ListData out = a.copy();
        if (b.updatedAt > a.updatedAt) {
            out.name = b.name;
            out.mode = b.mode;
            out.resetMinutes = b.resetMinutes;
            out.manualResetAt = b.manualResetAt;
            out.updatedAt = b.updatedAt;
        }
        if (b.orderUpdatedAt > a.orderUpdatedAt) {
            out.orderKey = b.orderKey;
            out.orderUpdatedAt = b.orderUpdatedAt;
        }
        LinkedHashMap<String, TaskData> byId = new LinkedHashMap<>();
        for (TaskData t : a.tasks) byId.put(t.id, t.copy());
        for (TaskData t : b.tasks) {
            TaskData cur = byId.get(t.id);
            byId.put(t.id, cur == null ? t.copy() : mergeTask(cur, t));
        }
        out.tasks = new ArrayList<>(byId.values());
        return out;
    }

    /**
     * 2つの状態をマージする。入力は変更しない。
     * リスト/タスクは UUID union、競合は各タイムスタンプの新しい方が勝ち、
     * tombstone が対象の最終更新以上なら削除が勝つ。
     */
    public static Data merge(Data a, Data b) {
        Data out = new Data();
        out.listTombstones = mergeTombstones(a.listTombstones, b.listTombstones);
        out.taskTombstones = mergeTombstones(a.taskTombstones, b.taskTombstones);

        LinkedHashMap<String, ListData> byId = new LinkedHashMap<>();
        for (ListData l : a.lists) byId.put(l.id, l.copy());
        for (ListData l : b.lists) {
            ListData cur = byId.get(l.id);
            byId.put(l.id, cur == null ? l.copy() : mergeList(cur, l));
        }

        for (ListData l : byId.values()) {
            // タスクの tombstone 適用
            ArrayList<TaskData> kept = new ArrayList<>();
            for (TaskData t : l.tasks) {
                Long del = out.taskTombstones.get(t.id);
                if (del != null && del >= t.lastTouch()) continue;
                kept.add(t);
            }
            l.tasks = kept;
            // リストの tombstone 適用
            Long del = out.listTombstones.get(l.id);
            if (del != null && del >= l.lastTouch()) continue;
            out.lists.add(l);
        }
        sortData(out);
        return out;
    }

    /** 2つの状態が等しいか (同期ファイルの差分検出用)。順序は orderKey で正規化して比べる。 */
    public static boolean equalsData(Data a, Data b) {
        if (!a.listTombstones.equals(b.listTombstones)) return false;
        if (!a.taskTombstones.equals(b.taskTombstones)) return false;
        Data x = a.copy(), y = b.copy();
        sortData(x); sortData(y);
        if (x.lists.size() != y.lists.size()) return false;
        for (int i = 0; i < x.lists.size(); i++) {
            ListData p = x.lists.get(i), q = y.lists.get(i);
            if (!p.id.equals(q.id) || !eq(p.name, q.name) || !eq(p.mode, q.mode)
                || p.resetMinutes != q.resetMinutes || p.manualResetAt != q.manualResetAt
                || p.updatedAt != q.updatedAt || p.orderKey != q.orderKey
                || p.orderUpdatedAt != q.orderUpdatedAt) return false;
            if (p.tasks.size() != q.tasks.size()) return false;
            for (int k = 0; k < p.tasks.size(); k++) {
                TaskData s = p.tasks.get(k), t = q.tasks.get(k);
                if (!s.id.equals(t.id) || !eq(s.name, t.name)
                    || s.checkedAt != t.checkedAt || s.checkUpdatedAt != t.checkUpdatedAt
                    || s.updatedAt != t.updatedAt || s.orderKey != t.orderKey
                    || s.orderUpdatedAt != t.orderUpdatedAt) return false;
            }
        }
        return true;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** 次に末尾へ追加するリストの orderKey。 */
    public static long nextListOrderKey(Data d) {
        long max = 0;
        for (ListData l : d.lists) max = Math.max(max, l.orderKey);
        return max + ORDER_STEP;
    }

    /** 次に末尾へ追加するタスクの orderKey。 */
    public static long nextTaskOrderKey(ListData l) {
        long max = 0;
        for (TaskData t : l.tasks) max = Math.max(max, t.orderKey);
        return max + ORDER_STEP;
    }
}
