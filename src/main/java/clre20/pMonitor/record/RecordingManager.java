package clre20.pMonitor.record;

import clre20.pMonitor.util.Log;
import clre20.pMonitor.util.Tasks;
import clre20.pMonitor.PMonitor;
import clre20.pMonitor.data.PlayerDataStore;
import clre20.pMonitor.net.ClientState;
import clre20.pMonitor.nms.Nms;
import clre20.pMonitor.nms.Ref;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 管理所有錄製：開始、停止、待命、自動錄製、自動分段、關服存檔。
 * <p>
 * 每位被錄的玩家各有一個每 tick 的工作，在玩家所在的執行緒執行；這裡的集合都可以從任何執行緒存取。
 */
public final class RecordingManager {

    /** 等玩家完全進入遊戲最久多少 tick。 */
    private static final int WAIT_TICKS = 20 * 60;
    /** 單檔的絕對上限（未壓縮）：zip 與 Flashback 都不適合更大的檔案，不限容量時也會在這裡分段。 */
    private static final long HARD_LIMIT = 3_500L * 1024 * 1024;
    /** 依容量分段時，每段最短的錄製時間（1 分鐘）。 */
    private static final long MIN_SPLIT_TICKS = 20L * 60L;

    public enum StartResult { STARTED, WAITING, ARMED, ALREADY_RECORDING, ALREADY_ARMED, BLOCKED, UNAVAILABLE, FAILED }

    /** 等待玩家進入遊戲後才開始的錄製。 */
    private static final class Pending {
        int waited;
    }

    private final PMonitor plugin;
    private final Path recordingsDir;
    private final WriterPool pool;
    private final Map<UUID, Recorder> active = new ConcurrentHashMap<>();
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    /** 每位玩家每 tick 的工作。 */
    private final Map<UUID, ScheduledTask> timers = new ConcurrentHashMap<>();
    private final List<CompletableFuture<RecordingFile>> saving = new ArrayList<>();
    /** 因容量達上限而被停止、容量恢復後要自動繼續錄製的玩家。 */
    private final Set<UUID> storageStopped = ConcurrentHashMap.newKeySet();
    private volatile boolean storageBlocked;

    public RecordingManager(PMonitor plugin, Path recordingsDir) {
        this.plugin = plugin;
        this.recordingsDir = recordingsDir;
        this.pool = new WriterPool(WriterPool.threads(plugin.config().writerThreads));
    }

    /** /cpm reload */
    public void onReload() {
        this.pool.resize(WriterPool.threads(this.plugin.config().writerThreads));
    }

    // ================================================================ 查詢

    public boolean isRecording(UUID uuid) {
        return this.active.containsKey(uuid) || this.pending.containsKey(uuid);
    }

    public Recorder recorder(UUID uuid) {
        return this.active.get(uuid);
    }

    public boolean isWaiting(UUID uuid) {
        return this.pending.containsKey(uuid);
    }

    public Collection<Recorder> activeRecorders() {
        return new ArrayList<>(this.active.values());
    }

    public Set<UUID> pendingPlayers() {
        return new LinkedHashSet<>(this.pending.keySet());
    }

    public boolean isStorageBlocked() {
        return this.storageBlocked;
    }

    public boolean hasPendingSaves() {
        synchronized (this.saving) {
            return !this.saving.isEmpty();
        }
    }

    /** 等待寫入的資料量（全部錄製合計）。 */
    public long backlogBytes() {
        long total = 0;
        for (Recorder r : this.active.values()) {
            total += r.backlogBytes();
        }
        return total;
    }

    public long activeBytes() {
        long total = 0;
        for (Recorder r : this.active.values()) {
            total += r.bytesWritten();
        }
        return total;
    }

    // ================================================================ 開始

    /**
     * 開始錄製線上玩家；玩家尚未完全進入遊戲時會等待。
     *
     * @param onResult 結果；在玩家所在的執行緒呼叫（呼叫端就在那條執行緒時會立刻呼叫），可為 null
     */
    public void start(Player player, Consumer<StartResult> onResult) {
        Tasks.onPlayer(this.plugin, player, () -> {
            StartResult r = startNow(player);
            if (onResult != null) {
                onResult.accept(r);
            }
        });
    }

    private StartResult startNow(Player player) {
        if (!Nms.ready()) {
            return StartResult.UNAVAILABLE;
        }
        if (this.storageBlocked) {
            return StartResult.BLOCKED;
        }
        UUID uuid = player.getUniqueId();
        if (isRecording(uuid)) {
            return StartResult.ALREADY_RECORDING;
        }
        this.pending.put(uuid, new Pending());
        boolean started = tryStartPending(player);
        ensureTimer(player);
        if (started) {
            return StartResult.STARTED;
        }
        return this.pending.containsKey(uuid) ? StartResult.WAITING : StartResult.FAILED;
    }

    /** 確保這位玩家有每 tick 的工作；沒有東西要錄時會自己停掉。 */
    private void ensureTimer(Player player) {
        UUID uuid = player.getUniqueId();
        this.timers.computeIfAbsent(uuid, u -> Tasks.playerTimer(this.plugin, player, () -> tick(player), () -> this.timers.remove(u)));
    }

    /** 離線玩家：設定下次進服錄製。 */
    public StartResult arm(UUID uuid, String name) {
        PlayerDataStore.Entry e = this.plugin.playerData().getOrCreate(uuid, name);
        if (e.armed) {
            return StartResult.ALREADY_ARMED;
        }
        e.armed = true;
        this.plugin.playerData().save(e);
        return StartResult.ARMED;
    }

    public boolean disarm(UUID uuid) {
        PlayerDataStore.Entry e = this.plugin.playerData().get(uuid);
        if (e == null || !e.armed) {
            return false;
        }
        e.armed = false;
        this.plugin.playerData().save(e);
        return true;
    }

    private boolean tryStartPending(Player player) {
        UUID uuid = player.getUniqueId();
        Pending p = this.pending.get(uuid);
        if (p == null) {
            return false;
        }
        ClientState state = this.plugin.taps().state(uuid);
        if (state == null) {
            state = this.plugin.taps().bind(player);
        }
        boolean ready;
        if (state == null) {
            ready = false;
        } else {
            synchronized (state) {
                ready = state.isPlaying();
            }
        }
        if (!ready) {
            return false;
        }
        this.pending.remove(uuid);
        try {
            Recorder recorder = create(player, state, 1);
            recorder.start(player);
            this.active.put(uuid, recorder);
            PlayerDataStore.Entry e = this.plugin.playerData().getOrCreate(uuid, player.getName());
            if (e.armed) {
                e.armed = false;
                this.plugin.playerData().save(e);
            }
            if (this.plugin.config().notifyPlayer) {
                this.plugin.messages().send(player, "notify-start");
            }
            Log.info("record-start", "player", player.getName(), "file", recorder.file().baseName());
            return true;
        } catch (Throwable t) {
            Log.severe("record-start-failed", t, "player", player.getName(), "error", Ref.rootMessage(t));
            this.plugin.notifyAdmins("record-error", "player", player.getName(), "error", Ref.rootMessage(t));
            return false;
        }
    }

    private Recorder create(Player player, ClientState state, int part) throws java.io.IOException {
        RecordingFile file = RecordingFile.create(this.recordingsDir, player.getUniqueId(), player.getName(), part,
            worldName(), Bukkit.getMinecraftVersion(), dataVersion(), protocolVersion());
        return new Recorder(this.plugin.getLogger(), player, state, file, this.pool, this.plugin.config().compressionLevel);
    }

    // ================================================================ 停止

    /**
     * 停止錄製（或取消等待中的錄製）。
     *
     * @param onSaved 存檔完成後在主執行緒呼叫（可為 null）；失敗時傳入 null
     * @return 是否有東西被停止
     */
    public boolean stop(UUID uuid, Recorder.StopReason reason, Consumer<RecordingFile> onSaved) {
        boolean any = this.pending.remove(uuid) != null;
        Recorder r = this.active.remove(uuid);
        if (r == null) {
            return any;
        }
        track(r, r.stop(reason), onSaved);
        if (reason != Recorder.StopReason.SHUTDOWN && this.plugin.config().notifyPlayer) {
            Player p = Bukkit.getPlayer(uuid);
            if (p != null) {
                this.plugin.messages().send(p, "notify-stop");
            }
        }
        Log.info("record-stop", "player", r.playerName(), "reason", Log.text("reason." + reason.name().toLowerCase(java.util.Locale.ROOT)));
        return true;
    }

    /** 停止全部錄製與等待中的玩家，回傳人數。 */
    public int stopAll(Recorder.StopReason reason) {
        java.util.Set<UUID> all = new java.util.LinkedHashSet<>(this.pending.keySet());
        all.addAll(this.active.keySet());
        int count = 0;
        for (UUID uuid : all) {
            if (stop(uuid, reason, null)) {
                count++;
            }
        }
        return count;
    }

    /** 存檔完成後加入清單並重新計算容量。 */
    private void track(Recorder r, CompletableFuture<RecordingFile> future, Consumer<RecordingFile> onSaved) {
        synchronized (this.saving) {
            this.saving.add(future);
        }
        future.whenComplete((file, error) -> {
            synchronized (this.saving) {
                this.saving.remove(future);
            }
            if (error == null) {
                this.plugin.index().add(file.zipFile());
            }
            Tasks.global(this.plugin, () -> {
                if (error != null) {
                    this.plugin.notifyAdmins("record-save-failed", "player", r.playerName(), "error", Ref.rootMessage(error));
                }
                if (onSaved != null) {
                    onSaved.accept(error == null ? file : null);
                }
                this.plugin.storage().requestCheck();
            });
        });
    }

    // ================================================================ 事件

    public void onJoin(Player player) {
        PlayerDataStore.Entry e = this.plugin.playerData().getOrCreate(player.getUniqueId(), player.getName());
        e.name = player.getName();
        e.lastSeen = System.currentTimeMillis();
        this.plugin.playerData().save(e);
        if (!(e.armed || e.autoRecord || this.plugin.config().autoRecordAll) || !Nms.ready() || isRecording(player.getUniqueId())) {
            return;
        }
        if (this.storageBlocked) {
            // 容量恢復後自動補錄
            this.storageStopped.add(player.getUniqueId());
            return;
        }
        this.pending.put(player.getUniqueId(), new Pending());
        ensureTimer(player);
    }

    public void onQuit(Player player) {
        UUID uuid = player.getUniqueId();
        stop(uuid, Recorder.StopReason.QUIT, null);
        this.pending.remove(uuid);
        this.storageStopped.remove(uuid);
        ScheduledTask timer = this.timers.remove(uuid);
        if (timer != null) {
            timer.cancel();
        }
        PlayerDataStore.Entry e = this.plugin.playerData().get(uuid);
        if (e != null) {
            e.lastSeen = System.currentTimeMillis();
            this.plugin.playerData().save(e);
        }
    }

    // ================================================================ 每 tick

    /** 在玩家所在的執行緒，每 tick 一次。 */
    private void tick(Player player) {
        UUID uuid = player.getUniqueId();
        Pending p = this.pending.get(uuid);
        if (p != null && !tryStartPending(player) && ++p.waited > WAIT_TICKS && this.pending.remove(uuid) != null) {
            Log.warn("record-wait-timeout", "player", player.getName());
        }
        Recorder r = this.active.get(uuid);
        if (r == null) {
            if (!this.pending.containsKey(uuid)) {
                ScheduledTask timer = this.timers.remove(uuid);
                if (timer != null) {
                    timer.cancel();
                }
            }
            return;
        }
        boolean ok;
        try {
            ok = r.tick(player);
        } catch (Throwable t) {
            Log.severe("record-tick-failed", t, "player", player.getName());
            ok = false;
        }
        if (!ok) {
            Throwable err = r.error();
            stop(uuid, Recorder.StopReason.ERROR, null);
            this.plugin.notifyAdmins("record-error", "player", player.getName(), "error", err == null ? this.plugin.messages().plain("unknown-error") : Ref.rootMessage(err));
            return;
        }
        // 依容量分段時扣掉開頭快照（新檔一開始就要寫一份完整快照），並且每段至少錄 1 分鐘，
        // 避免上限設得比快照還小時不停地切檔
        long maxTicks = this.plugin.config().maxDurationMinutes * 60L * 20L;
        long maxBytes = this.plugin.config().maxFileSizeBytes;
        if ((maxTicks > 0 && r.ticks() >= maxTicks)
            || (r.ticks() >= MIN_SPLIT_TICKS && r.contentBytes() >= (maxBytes > 0 ? Math.min(maxBytes, HARD_LIMIT) : HARD_LIMIT))) {
            split(player, r);
        }
    }

    /** 換到下一個檔案，中間不漏任何封包。 */
    private void split(Player player, Recorder r) {
        UUID uuid = player.getUniqueId();
        ClientState state = this.plugin.taps().state(uuid);
        if (state == null || this.storageBlocked) {
            return;
        }
        int part = r.file().part() + 1;
        Recorder next;
        try {
            next = create(player, state, part);
        } catch (Throwable t) {
            Log.severe("record-start-failed", t, "player", player.getName(), "error", Ref.rootMessage(t));
            stop(uuid, Recorder.StopReason.ERROR, null);
            return;
        }
        CompletableFuture<RecordingFile> saved = next.continueFrom(r, player);
        track(r, saved, null);
        if (!this.active.replace(uuid, r, next)) {
            // 換檔的同時被管理員停止
            track(next, next.stop(Recorder.StopReason.MANUAL), null);
            return;
        }
        Log.info("record-stop", "player", r.playerName(), "reason", Log.text("reason.split"));
        this.plugin.notifyAdmins("record-split", "player", player.getName(), "part", part);
    }

    // ================================================================ 全部玩家自動錄製

    /** 開啟「全部玩家自動錄製」時，線上還沒在錄的玩家立刻開始。 */
    public void startAllOnline() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!isRecording(p.getUniqueId())) {
                start(p, null);
            }
        }
    }

    // ================================================================ 方塊效果

    public void onBlockBreak(Player player, org.bukkit.block.Block block) {
        Recorder r = this.active.get(player.getUniqueId());
        if (r != null) {
            r.onBlockBreak(block);
        }
    }

    public void onBlockPlace(Player player, org.bukkit.block.Block block) {
        Recorder r = this.active.get(player.getUniqueId());
        if (r != null) {
            r.onBlockPlace(block);
        }
    }

    // ================================================================ 容量

    /** 容量達到上限：所有錄製正確存檔後停止，並記下以便恢復。 */
    public List<String> blockForStorage() {
        this.storageBlocked = true;
        List<String> names = new ArrayList<>();
        for (Recorder r : new ArrayList<>(this.active.values())) {
            this.storageStopped.add(r.uuid());
            names.add(r.playerName());
            stop(r.uuid(), Recorder.StopReason.STORAGE, null);
        }
        for (UUID uuid : new ArrayList<>(this.pending.keySet())) {
            this.storageStopped.add(uuid);
            this.pending.remove(uuid);
        }
        return names;
    }

    /** 容量降回上限以下：恢復被停止的玩家（仍在線上者）。 */
    public List<String> unblockStorage() {
        this.storageBlocked = false;
        List<String> resumed = new ArrayList<>();
        for (UUID uuid : new ArrayList<>(this.storageStopped)) {
            Player p = Bukkit.getPlayer(uuid);
            if (p != null) {
                start(p, null);
                resumed.add(p.getName());
            }
        }
        this.storageStopped.clear();
        return resumed;
    }

    // ================================================================ 關服

    /** 停止所有錄製並等待存檔完成（關服時呼叫，會卡住直到完成）。 */
    public void shutdown() {
        this.pending.clear();
        List<Recorder> recorders = new ArrayList<>(this.active.values());
        if (!recorders.isEmpty()) {
            Log.info("shutdown-saving", "count", recorders.size());
        }
        for (ScheduledTask timer : this.timers.values()) {
            timer.cancel();
        }
        this.timers.clear();
        for (Recorder r : recorders) {
            stop(r.uuid(), Recorder.StopReason.SHUTDOWN, null);
        }
        List<CompletableFuture<RecordingFile>> futures;
        synchronized (this.saving) {
            futures = new ArrayList<>(this.saving);
        }
        long start = System.currentTimeMillis();
        for (CompletableFuture<RecordingFile> f : futures) {
            while (true) {
                try {
                    f.get(10, TimeUnit.SECONDS);
                    break;
                } catch (java.util.concurrent.TimeoutException e) {
                    Log.info("shutdown-waiting", "seconds", (System.currentTimeMillis() - start) / 1000);
                } catch (Exception e) {
                    break;
                }
            }
        }
        this.pool.shutdown();
        if (!futures.isEmpty()) {
            Log.info("shutdown-done");
        }
    }

    // ================================================================ 工具

    private static String worldName() {
        try {
            return net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(Bukkit.getServer().motd());
        } catch (Throwable t) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static int dataVersion() {
        try {
            return Bukkit.getUnsafe().getDataVersion();
        } catch (Throwable t) {
            return 0;
        }
    }

    @SuppressWarnings("deprecation")
    private static int protocolVersion() {
        try {
            return (int) Bukkit.getUnsafe().getClass().getMethod("getProtocolVersion").invoke(Bukkit.getUnsafe());
        } catch (Throwable t) {
            return 0;
        }
    }
}
