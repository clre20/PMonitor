package clre20.pMonitor.record;

import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 所有錄製共用的寫檔執行緒：固定 1～4 條、低優先權。
 * 同一個錄製的工作用 {@link Serial} 依序執行，不同錄製可以同時進行。
 */
public final class WriterPool {

    private final ThreadPoolExecutor pool;

    public WriterPool(int threads) {
        AtomicInteger n = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "PMonitor-Writer-" + n.incrementAndGet());
            // 關服時會等錄製存檔完成，不能是 daemon
            t.setDaemon(false);
            t.setPriority(Thread.MIN_PRIORITY + 1);
            return t;
        });
        this.pool.allowCoreThreadTimeOut(true);
    }

    /** 設定值 0 = 自動：每 4 個可用核心 1 條，最多 2 條。 */
    public static int threads(int configured) {
        if (configured > 0) {
            return Math.min(4, configured);
        }
        return Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() / 4));
    }

    public void resize(int threads) {
        if (threads > this.pool.getMaximumPoolSize()) {
            this.pool.setMaximumPoolSize(threads);
            this.pool.setCorePoolSize(threads);
        } else {
            this.pool.setCorePoolSize(threads);
            this.pool.setMaximumPoolSize(threads);
        }
    }

    public Serial serial() {
        return new Serial();
    }

    public void shutdown() {
        this.pool.shutdown();
    }

    /** 依序執行的工作佇列；一次最多做一小批就讓出執行緒，避免某個錄製佔住全部。 */
    public final class Serial {

        private static final int BATCH = 64;

        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        private boolean running;
        private boolean held;

        public void execute(Runnable task) {
            synchronized (this.tasks) {
                this.tasks.add(task);
                if (this.running || this.held) {
                    return;
                }
                this.running = true;
            }
            submit();
        }

        /** 等另一個工作完成後才開始執行（接續前一個檔案時使用）。 */
        public void waitFor(CompletableFuture<?> before) {
            synchronized (this.tasks) {
                this.held = true;
            }
            before.whenComplete((r, t) -> {
                synchronized (this.tasks) {
                    this.held = false;
                    if (this.running || this.tasks.isEmpty()) {
                        return;
                    }
                    this.running = true;
                }
                submit();
            });
        }

        private void submit() {
            WriterPool.this.pool.execute(this::drain);
        }

        private void drain() {
            for (int i = 0; ; i++) {
                Runnable next;
                synchronized (this.tasks) {
                    if (this.held || this.tasks.isEmpty()) {
                        this.running = false;
                        return;
                    }
                    if (i >= BATCH) {
                        break;
                    }
                    next = this.tasks.poll();
                }
                next.run();
            }
            submit();
        }
    }
}
