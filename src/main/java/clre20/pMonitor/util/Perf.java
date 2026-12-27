package clre20.pMonitor.util;

import java.util.concurrent.atomic.LongAdder;

/** PMonitor 自己花掉的時間與寫入量（/cpm perf）。每 10 秒取一次，顯示最近 1 分鐘。 */
public final class Perf {

    /** 網路執行緒（抽樣估計，單位：奈秒）。 */
    public static final LongAdder NETWORK = new LongAdder();
    /** 玩家所在的執行緒（Paper 是主執行緒）。 */
    public static final LongAdder TICK = new LongAdder();
    /** 寫檔執行緒。 */
    public static final LongAdder WRITER = new LongAdder();
    /** 未壓縮／壓縮後的寫入量（位元組）。 */
    public static final LongAdder RAW = new LongAdder();
    public static final LongAdder PACKED = new LongAdder();

    private static final int SLOTS = 7;
    private static final long[][] HISTORY = new long[SLOTS][];
    private static int next;
    private static volatile long maxTick;
    private static volatile long lastMaxTick;

    private Perf() {
    }

    /** 最近 1 分鐘的平均。時間為每秒毫秒數。 */
    public record Snapshot(double tickMs, double networkMs, double writerMs, double rawPerSecond, double packedPerSecond,
                           double maxTickMs, double seconds) {
    }

    /** 記錄單一玩家單一 tick 的花費。 */
    public static void tick(long nanos) {
        TICK.add(nanos);
        if (nanos > maxTick) {
            maxTick = nanos;
        }
    }

    public static synchronized void sample() {
        HISTORY[next] = now();
        next = (next + 1) % SLOTS;
        if (next == 0) {
            lastMaxTick = maxTick;
            maxTick = 0;
        }
    }

    private static long[] now() {
        return new long[]{System.nanoTime(), TICK.sum(), NETWORK.sum(), WRITER.sum(), RAW.sum(), PACKED.sum()};
    }

    public static synchronized Snapshot snapshot() {
        long[] oldest = null;
        for (long[] h : HISTORY) {
            if (h != null && (oldest == null || h[0] < oldest[0])) {
                oldest = h;
            }
        }
        long[] n = now();
        if (oldest == null) {
            return new Snapshot(0, 0, 0, 0, 0, 0, 0);
        }
        double s = Math.max(0.001, (n[0] - oldest[0]) / 1e9);
        return new Snapshot((n[1] - oldest[1]) / 1e6 / s, (n[2] - oldest[2]) / 1e6 / s, (n[3] - oldest[3]) / 1e6 / s,
            (n[4] - oldest[4]) / s, (n[5] - oldest[5]) / s, Math.max(maxTick, lastMaxTick) / 1e6, s);
    }
}
