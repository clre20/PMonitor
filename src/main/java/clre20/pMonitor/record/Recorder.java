package clre20.pMonitor.record;

import clre20.pMonitor.net.ClientState;
import clre20.pMonitor.nms.Nms;
import clre20.pMonitor.nms.PacketClasses;
import clre20.pMonitor.nms.PacketFields;
import clre20.pMonitor.nms.Ref;
import clre20.pMonitor.util.Log;
import clre20.pMonitor.util.Perf;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 錄製一位玩家的一個檔案（一個分段）。
 * <ul>
 *   <li>網路執行緒：{@link #capture} 把送往玩家的封包直接編碼到目前的區塊緩衝</li>
 *   <li>玩家所在的執行緒：{@link #tick} 每 tick 補上玩家自己的動作、有移動的實體位置與 tick 標記</li>
 *   <li>寫檔執行緒：壓縮與寫入，全部錄製共用（{@link WriterPool}）</li>
 * </ul>
 * 前兩者都在 {@link ClientState} 的鎖內進行，每次只持有極短的時間。
 * 伺服器上的實體與區塊完全不讀取（只有玩家在錄製前就已經收到的區塊例外），所以同時錄很多人也不會拖慢 tick。
 */
public final class Recorder {

    public enum StopReason { MANUAL, QUIT, SHUTDOWN, SPLIT, STORAGE, ERROR }

    /** 緩衝超過這個大小就交給寫檔執行緒。 */
    private static final int BLOCK_SIZE = 64 * 1024;
    /** 每隔幾個 tick 至少交一次；每隔幾次同步到磁碟（當機最多遺失約 5 秒）。 */
    private static final int BLOCK_TICKS = 20;
    private static final int SYNC_BLOCKS = 5;
    /** 等待寫入的資料超過這個量（磁碟跟不上）就暫停錄製，降下來再繼續。 */
    private static final long MAX_BACKLOG = Math.max(2L, Long.getLong("pmonitor.maxBacklogMb", 48L)) * 1024 * 1024;
    private static final long RESUME_BACKLOG = Math.min(2L * 1024 * 1024, MAX_BACKLOG / 4);
    /** 全部錄製合計的上限：很多人同時錄、硬碟又跟不上時，由積最多的先暫停。 */
    private static final long MAX_TOTAL_BACKLOG = Math.max(64L * 1024 * 1024, Math.min(256L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 32));
    private static final AtomicLong TOTAL_BACKLOG = new AtomicLong();
    private static final int TAB_LIST_TICKS = 20;
    /** 一個 tick 內移動超過這個距離（格）就是傳送，在時間軸加上標記。 */
    private static final double TELEPORT_DISTANCE = 64;
    /** 補產生區塊時，全部錄製合計每 50 毫秒最多用這麼多時間（毫秒）。 */
    private static final long CHUNK_BUDGET_NANOS = Math.max(1L, Long.getLong("pmonitor.chunkBudgetMs", 2L)) * 1_000_000L;
    /** 補產生區塊最多等這麼多 tick，之後略過剩下的。 */
    private static final int CHUNK_MAX_TICKS = 20 * 120;

    private static final AtomicLong BUDGET_SLOT = new AtomicLong();
    private static final AtomicLong BUDGET_USED = new AtomicLong();

    private record BlockKey(long pos) {
    }

    private record BlockEntityKey(long pos) {
    }

    private record SectionKey(long section, long positions) {
    }

    private record LightKey(long masks) {
    }

    private interface IoTask {
        void run() throws IOException;
    }

    /** 等待補齊區塊的快照。 */
    private static final class PendingSnapshot {
        final SnapshotBuilder.Data data;
        /** 快照完成前收到的內容，依序排在快照後面。 */
        final List<Runnable> held = new ArrayList<>();
        int next;
        int ticks;

        PendingSnapshot(SnapshotBuilder.Data data) {
            this.data = data;
        }
    }

    private final Logger logger;
    private final Nms nms;
    private final UUID uuid;
    private final String playerName;
    private final ClientState state;
    private final RecordingFile file;
    private final FlashbackWriter writer;
    private final WriterPool.Serial io;
    private final AtomicReference<Throwable> error = new AtomicReference<>();
    private final AtomicLong backlog = new AtomicLong();
    private final long startMillis = System.currentTimeMillis();

    // 以下都在 state 的鎖內存取
    private ByteBuf block = Unpooled.buffer(BLOCK_SIZE / 2);
    private int blockTicks;
    private int blocks;
    private final Map<Long, ChunkImage> images = new Long2ObjectOpenHashMap<>();
    private PendingSnapshot pending;
    /** 檔案裡已經有段落，內容可以接在後面。 */
    private boolean segmentOpen;
    private boolean accepting;
    private boolean suspended;
    /** 還沒寫入的 Tab 列表頁首頁尾：計分板插件每秒更新好幾次，文字又長，每秒只寫最新的一次。 */
    private Object tabList;
    private int tabListTicks;
    /** 暫停過，前後內容不連續：下一段播放時必須套用快照。 */
    private boolean gap;
    private boolean overrun;
    private boolean started;
    private boolean stopped;
    private volatile int ticks;
    private int segmentTicks;
    private int segmentLimit;

    // 玩家本身的上一次狀態
    private final Object[] lastEquipment;
    private final Object[] lastHotbar = new Object[9];
    private final double[] lastSelf = {Double.NaN, 0, 0, 0, 0, 0};
    private boolean lastSelfGround;
    private int lastInventory = -1;
    private int lastHeldSlot = -1;
    private int[] lastDestroy = {0, 0, 0, -1};
    private boolean wasSwinging;
    private int lastSwingTime;
    private boolean resetLocal;
    private Object lastLevel;
    private String lastDimension;
    /** 上一次記錄時所在的位置與維度，用來判斷傳送。 */
    private final double[] lastPlace = new double[3];
    private String lastPlaceDimension;

    public Recorder(Logger logger, Player player, ClientState state, RecordingFile file, WriterPool pool, int compressionLevel) throws IOException {
        this.logger = logger;
        this.nms = Nms.get();
        this.uuid = player.getUniqueId();
        this.playerName = player.getName();
        this.state = state;
        this.file = file;
        this.writer = new FlashbackWriter(file.workDir(), file.displayName(), file.mcVersion(), file.worldName(),
            file.dataVersion(), file.protocolVersion(), compressionLevel);
        this.lastEquipment = new Object[this.nms.equipmentSlots().length];
        this.io = pool.serial();
        file.writeInfo(RecordingFile.Status.RECORDING, 0, this.startMillis, this.startMillis);
    }

    // ================================================================ 開始

    /** 在玩家所在的執行緒開始錄製。玩家必須已經進入遊戲。 */
    public void start(Player player) {
        synchronized (this.state) {
            this.accepting = true;
            this.state.attach(this);
            // 大家同時進服時，讓每個人換段的時間錯開
            this.segmentLimit = FlashbackFormat.TICKS_PER_SEGMENT - Math.floorMod(this.uuid.hashCode(), Math.max(1, FlashbackFormat.TICKS_PER_SEGMENT / 5));
            this.started = true;
            snapshot(player);
        }
        advance(player);
    }

    /**
     * 接續前一個檔案（自動分段）：前一個檔案停止，已知的區塊直接沿用，不必請伺服器重新產生。
     *
     * @return 前一個檔案存檔完成的 future
     */
    public CompletableFuture<RecordingFile> continueFrom(Recorder previous, Player player) {
        synchronized (this.state) {
            List<ChunkImage[]> carried = new ArrayList<>();
            CompletableFuture<RecordingFile> saved = previous.stop(StopReason.SPLIT);
            for (Map.Entry<Long, ChunkImage> e : previous.images.entrySet()) {
                if (!e.getValue().rebuild) {
                    ChunkImage copy = e.getValue().copy();
                    this.images.put(e.getKey(), copy);
                    carried.add(new ChunkImage[]{e.getValue(), copy});
                }
            }
            this.io.waitFor(saved);
            submit(() -> {
                RecordingFile before = saved.isCompletedExceptionally() ? null : saved.getNow(null);
                if (before == null) {
                    return;
                }
                Map<Integer, List<ChunkImage>> wanted = new HashMap<>();
                for (ChunkImage[] c : carried) {
                    if (c[0].index >= 0) {
                        wanted.computeIfAbsent(c[0].index, k -> new ArrayList<>()).add(c[1]);
                    }
                }
                this.writer.importChunks(before.zipFile(), wanted);
            }, 0);
            start(player);
            return saved;
        }
    }

    // ================================================================ 快照

    /** 開始一個新段落（需持有鎖，在玩家所在的執行緒）。 */
    private void snapshot(Player player) {
        flushBlock();
        SnapshotBuilder.Data data = SnapshotBuilder.collect(this.nms, player, this.state, this.images);
        this.state.clearMoved();
        this.tabList = null; // 快照裡已經是最新的
        initLocal(player);
        this.segmentTicks = 0;
        this.pending = new PendingSnapshot(data);
        if (data.missing.length == 0) {
            completeSnapshot();
        }
    }

    /** 補產生缺少的區塊：每次只用一點時間，分散到之後的 tick（玩家所在的執行緒，不持有鎖）。 */
    private void advance(Player player) {
        PendingSnapshot ps;
        synchronized (this.state) {
            ps = this.pending;
        }
        if (ps == null) {
            return;
        }
        long[] missing = ps.data.missing;
        boolean give = ++ps.ticks > CHUNK_MAX_TICKS;
        Object level = this.nms.level(this.nms.handle(player));
        boolean sameWorld = ps.data.dimension.equals(this.nms.dimensionId(level));
        while (!give && sameWorld && ps.next < missing.length && budget()) {
            long key = missing[ps.next++];
            long t0 = System.nanoTime();
            Object packet = null;
            try {
                packet = this.nms.chunkPacket(level, PacketFields.keyX(key), PacketFields.keyZ(key));
            } catch (Throwable t) {
                this.logger.log(Level.FINE, clre20.pMonitor.config.ConsoleText.t("rec-snapshot-failed"), t);
            }
            BUDGET_USED.addAndGet(System.nanoTime() - t0);
            if (packet == null) {
                continue;
            }
            synchronized (this.state) {
                ChunkImage known = this.images.get(key);
                if (!this.state.hasChunk(key) || known != null && !known.rebuild) {
                    // 等待期間玩家已經離開，或伺服器剛好送來新的
                    continue;
                }
                ChunkImage image = new ChunkImage();
                this.images.put(key, image);
                ps.data.chunks.add(new SnapshotBuilder.ChunkRef(key, image, new byte[0][]));
                Object chunk = packet;
                Object codec = this.state.playCodec();
                direct(() -> image.index = this.writer.storeChunk(this.nms.encode(codec, chunk)), 0);
            }
        }
        if (give || !sameWorld || ps.next >= missing.length) {
            synchronized (this.state) {
                if (this.pending == ps) {
                    if (sameWorld) {
                        completeSnapshot();
                    } else if (settleSnapshot()) {
                        // 已經換世界：下一個 tick 用新世界重新換段
                        this.segmentTicks = this.segmentLimit;
                    }
                }
            }
        }
    }

    /** 全部錄製共用的時間額度。 */
    private static boolean budget() {
        long slot = System.nanoTime() / 50_000_000L;
        long old = BUDGET_SLOT.get();
        if (old != slot && BUDGET_SLOT.compareAndSet(old, slot)) {
            BUDGET_USED.set(0);
        }
        return BUDGET_USED.get() < CHUNK_BUDGET_NANOS;
    }

    /** 寫出快照，接著是等待期間暫存的內容（需持有鎖）。 */
    private void completeSnapshot() {
        PendingSnapshot ps = this.pending;
        this.pending = null;
        Object codec = this.state.playCodec();
        boolean force = this.gap && this.segmentOpen;
        this.gap = false;
        this.segmentOpen = true;
        submit(() -> {
            this.writer.endSegment();
            this.file.writeInfo(RecordingFile.Status.RECORDING, this.writer.totalTicks(), this.startMillis, System.currentTimeMillis());
            this.writer.beginSegment(SnapshotBuilder.encode(this.nms, codec, ps.data), force);
            this.writer.actions(SnapshotBuilder.encodeAfter(this.nms, codec, ps.data), 0);
        }, 0);
        for (Runnable r : ps.held) {
            this.io.execute(r);
        }
    }

    /**
     * 等不到區塊補齊就得結束（停止、暫停、換世界）：有前一段時放棄這次快照，內容接在前一段後面，
     * 才不會留下缺區塊的段落；沒有前一段時只能用現有的內容開始（需持有鎖）。
     *
     * @return true 表示快照已放棄
     */
    private boolean settleSnapshot() {
        PendingSnapshot ps = this.pending;
        if (ps == null) {
            return false;
        }
        if (!this.segmentOpen || ps.next >= ps.data.missing.length) {
            completeSnapshot();
            return false;
        }
        this.pending = null;
        for (Runnable r : ps.held) {
            this.io.execute(r);
        }
        return true;
    }

    // ================================================================ 擷取（網路執行緒，持有 ClientState 鎖）

    public void capture(Object packet, PacketClasses.Info info, Object codec) {
        if (!this.accepting || this.suspended || codec == null) {
            return;
        }
        switch (info.kind()) {
            case WRITE -> {
                if (info.op() == PacketClasses.Op.TAB_LIST) {
                    this.tabList = packet;
                    return;
                }
                if (info.op() == PacketClasses.Op.RESPAWN) {
                    this.resetLocal = true;
                }
                int start = this.block.writerIndex();
                if (write(codec, packet) && info.change() != PacketClasses.BlockChange.NONE) {
                    // 動作編號 1 位元組 + 長度 4 位元組之後就是封包內容
                    try {
                        remember(info.change(), start + 5);
                    } catch (RuntimeException e) {
                        // 內容看不懂就不能沿用已知的區塊，下次快照全部改用伺服器現況
                        packetFailed(packet, e);
                        this.images.values().forEach(ChunkImage::markRebuild);
                    }
                }
            }
            case CHUNK -> {
                byte[] data;
                try {
                    data = this.nms.encode(codec, packet);
                } catch (Throwable t) {
                    packetFailed(packet, t);
                    return;
                }
                ChunkImage image = new ChunkImage();
                this.images.put(this.nms.fields.chunkKey(packet), image);
                flushBlock();
                submit(() -> image.index = this.writer.chunk(data), data.length);
            }
            case PLAYER_CHAT -> {
                Object converted;
                try {
                    converted = this.nms.convertPlayerChat(packet);
                } catch (Throwable t) {
                    packetFailed(packet, t);
                    return;
                }
                if (converted != null) {
                    write(codec, converted);
                }
            }
            default -> {
            }
        }
        if (this.block.writerIndex() >= BLOCK_SIZE) {
            flushBlock();
        }
    }

    private boolean write(Object codec, Object packet) {
        int mark = this.block.writerIndex();
        try {
            int length = SnapshotBuilder.begin(this.block, FlashbackFormat.GAME_PACKET);
            this.nms.encodeTo(codec, this.block, packet);
            SnapshotBuilder.end(this.block, length);
            return true;
        } catch (Throwable t) {
            this.block.writerIndex(mark);
            packetFailed(packet, t);
            return false;
        }
    }

    /** 單一封包編碼失敗不影響錄製。 */
    private void packetFailed(Object packet, Throwable t) {
        if (this.logger.isLoggable(Level.FINE)) {
            this.logger.log(Level.FINE, clre20.pMonitor.config.ConsoleText.t("rec-packet-failed", "packet", packet.getClass().getSimpleName()), t);
        }
    }

    /** 記下區塊的變化，下一次快照直接引用（直接讀剛編碼好的封包內容，不必再解析物件）。 */
    private void remember(PacketClasses.BlockChange change, int start) {
        ByteBuf in = this.block.slice(start, this.block.writerIndex() - start);
        FlashbackFormat.readVarInt(in);
        long chunk;
        Object key;
        switch (change) {
            case BLOCK, BLOCK_ENTITY -> {
                long pos = in.readLong();
                chunk = PacketFields.key((int) (pos >> 38) >> 4, (int) (pos << 26 >> 38) >> 4);
                key = change == PacketClasses.BlockChange.BLOCK ? new BlockKey(pos) : new BlockEntityKey(pos);
            }
            case SECTION -> {
                long section = in.readLong();
                chunk = PacketFields.key((int) (section >> 42), (int) (section << 22 >> 42));
                long hash = 1;
                for (int n = FlashbackFormat.readVarInt(in); n > 0; n--) {
                    hash = hash * 0x9E3779B97F4A7C15L + (readVarLong(in) & 0xFFF) + 1;
                }
                key = new SectionKey(section, hash);
            }
            case LIGHT -> {
                chunk = PacketFields.key(FlashbackFormat.readVarInt(in), FlashbackFormat.readVarInt(in));
                key = new LightKey(lightSections(in));
            }
            default -> {
                // 生態域：很少發生，直接改用伺服器現況
                for (int n = FlashbackFormat.readVarInt(in); n > 0; n--) {
                    ChunkImage image = this.images.get(in.readLong());
                    if (image != null) {
                        image.markRebuild();
                    }
                    in.skipBytes(FlashbackFormat.readVarInt(in));
                }
                return;
            }
        }
        ChunkImage image = this.images.get(chunk);
        if (image != null) {
            byte[] data = new byte[this.block.writerIndex() - start];
            this.block.getBytes(start, data);
            image.add(key, data);
        }
    }

    /** 位元集合的單位：26.x 是位元組，更早的版本是 long。第一次遇到時由內容判斷。 */
    private static volatile int bitSetUnit;

    /** 這個光照封包更新了哪些區段（四個位元集合的雜湊）；相同區段的新封包會取代舊的。 */
    private static long lightSections(ByteBuf in) {
        int start = in.readerIndex();
        int known = bitSetUnit;
        for (int unit : known != 0 ? new int[]{known} : new int[]{1, 8}) {
            in.readerIndex(start);
            try {
                long hash = 1;
                for (int mask = 0; mask < 4; mask++) {
                    for (int n = FlashbackFormat.readVarInt(in) * unit; n > 0; n--) {
                        hash = hash * 0x9E3779B97F4A7C15L + in.readByte() + 1;
                    }
                    hash = hash * 31 + mask;
                }
                for (int layer = 0; layer < 2; layer++) {
                    for (int n = FlashbackFormat.readVarInt(in); n > 0; n--) {
                        in.skipBytes(FlashbackFormat.readVarInt(in));
                    }
                }
                if (!in.isReadable()) {
                    bitSetUnit = unit;
                    return hash;
                }
            } catch (IndexOutOfBoundsException | IllegalArgumentException | IllegalStateException e) {
                // 單位不對，換另一種
            }
        }
        throw new IllegalStateException("light");
    }

    private static long readVarLong(ByteBuf in) {
        long value = 0;
        int shift = 0;
        byte b;
        do {
            b = in.readByte();
            value |= (long) (b & 0x7F) << shift;
            shift += 7;
        } while ((b & 0x80) != 0 && shift < 70);
        return value;
    }

    /** 玩家的客戶端丟掉了這個區塊（持有鎖時由 ClientState 呼叫）。 */
    public void forgetChunk(long key) {
        this.images.remove(key);
    }

    public void forgetAllChunks() {
        this.images.clear();
    }

    // ================================================================ 每 tick（玩家所在的執行緒）

    /** @return false 表示錄製已因錯誤中止。 */
    public boolean tick(Player player) {
        long t0 = System.nanoTime();
        try {
            return tick0(player);
        } finally {
            Perf.tick(System.nanoTime() - t0);
        }
    }

    private boolean tick0(Player player) {
        synchronized (this.state) {
            if (!this.started || this.stopped) {
                return true;
            }
            if (this.error.get() != null) {
                return false;
            }
            // 玩家重新進入設定階段（例如伺服器要求重新設定）、或磁碟跟不上：暫停，之後重建快照
            boolean playing = this.state.isPlaying();
            if (!playing || overrun()) {
                suspend();
                return true;
            }
            if (this.suspended) {
                this.suspended = false;
                snapshot(player);
            }
        }
        advance(player);
        synchronized (this.state) {
            if (this.stopped || this.suspended) {
                return true;
            }
            try {
                writeLocal(player);
                writePositions(player);
                if (++this.tabListTicks >= TAB_LIST_TICKS && this.tabList != null) {
                    write(this.state.playCodec(), this.tabList);
                    this.tabList = null;
                    this.tabListTicks = 0;
                }
            } catch (Throwable t) {
                this.logger.log(Level.FINE, clre20.pMonitor.config.ConsoleText.t("rec-action-failed"), t);
            }
            FlashbackFormat.writeVarInt(this.block, FlashbackFormat.NEXT_TICK);
            this.block.writeInt(0);
            this.ticks++;
            this.segmentTicks++;
            if (++this.blockTicks >= BLOCK_TICKS || this.block.writerIndex() >= BLOCK_SIZE) {
                flushBlock();
            }
            if (this.segmentTicks >= this.segmentLimit && this.pending == null) {
                this.segmentLimit = FlashbackFormat.TICKS_PER_SEGMENT;
                snapshot(player);
            }
        }
        return true;
    }

    /** 等待寫入的資料是否太多；暫停中則要等降到夠低才算恢復。 */
    private boolean overrun() {
        long waiting = this.backlog.get();
        if (this.overrun) {
            this.overrun = waiting > RESUME_BACKLOG;
        } else if (waiting > MAX_BACKLOG || waiting > RESUME_BACKLOG && TOTAL_BACKLOG.get() > MAX_TOTAL_BACKLOG) {
            this.overrun = true;
            Log.warn("write-overrun", "player", this.playerName, "size", waiting / (1024 * 1024));
        }
        return this.overrun;
    }

    private void suspend() {
        if (this.suspended) {
            return;
        }
        settleSnapshot();
        flushBlock();
        this.suspended = true;
        this.gap = true;
        // 暫停期間的區塊變化沒有記錄，恢復時改用伺服器現況
        this.images.clear();
    }

    /** 把目前的緩衝交給寫檔執行緒（需持有鎖）。 */
    private void flushBlock() {
        int size = this.block.readableBytes();
        int n = this.blockTicks;
        if (size == 0) {
            return;
        }
        ByteBuf out = this.block;
        this.block = Unpooled.buffer(Math.max(4096, Math.min(BLOCK_SIZE, size + size / 4)));
        this.blockTicks = 0;
        boolean sync = ++this.blocks % SYNC_BLOCKS == 0;
        submit(() -> {
            this.writer.actions(out, n);
            if (sync) {
                this.writer.sync();
            }
        }, size);
    }

    // ================================================================ 玩家本身

    private void initLocal(Player player) {
        Object sp = this.nms.handle(player);
        Object[] slots = this.nms.equipmentSlots();
        for (int i = 0; i < slots.length; i++) {
            this.lastEquipment[i] = this.nms.copyItem(this.nms.itemBySlot(sp, slots[i]));
        }
        for (int i = 0; i < 9; i++) {
            this.lastHotbar[i] = this.nms.copyItem(this.nms.hotbarItem(sp, i));
        }
        this.lastInventory = this.nms.inventoryChanges(sp);
        this.lastHeldSlot = player.getInventory().getHeldItemSlot();
        this.lastDestroy = this.nms.destroyProgress(sp);
        int[] swing = this.nms.swing().state(sp);
        this.wasSwinging = swing[0] != 0;
        this.lastSwingTime = swing[1];
        this.lastSelf[0] = Double.NaN;
        this.resetLocal = false;
    }

    private void writeLocal(Player player) {
        Object sp = this.nms.handle(player);
        Object codec = this.state.playCodec();
        int selfId = this.nms.entityId(sp);
        if (this.resetLocal) {
            // 重生後 Flashback 會重建玩家實體，裝備與快捷欄要重送
            this.resetLocal = false;
            java.util.Arrays.fill(this.lastEquipment, null);
            java.util.Arrays.fill(this.lastHotbar, null);
            this.lastHeldSlot = -1;
            this.lastInventory = -1;
            this.lastSelf[0] = Double.NaN;
        }

        int held = player.getInventory().getHeldItemSlot();
        int inventory = this.nms.inventoryChanges(sp);
        // 有變動才逐格比對；另外每秒比對一次，涵蓋沒有計數的改法（例如插件直接改物品內容）
        if (inventory != this.lastInventory || held != this.lastHeldSlot || (this.ticks + selfId) % 20 == 0) {
            this.lastInventory = inventory;
            writeItems(sp, codec, selfId);
        }
        if (held != this.lastHeldSlot) {
            this.lastHeldSlot = held;
            write(codec, this.nms.heldSlotPacket(held));
        }

        // 挖掘進度（伺服器只送給其他玩家）
        int[] destroy = this.nms.destroyProgress(sp);
        boolean destroyChanged = destroy[3] != this.lastDestroy[3]
            || (destroy[3] >= 0 && (destroy[0] != this.lastDestroy[0] || destroy[1] != this.lastDestroy[1] || destroy[2] != this.lastDestroy[2]));
        if (destroyChanged) {
            int[] pos = destroy[3] >= 0 ? destroy : this.lastDestroy;
            write(codec, this.nms.blockDestructionPacket(selfId, pos[0], pos[1], pos[2], destroy[3]));
            this.lastDestroy = destroy;
        }

        // 揮手（伺服器只送給其他玩家）
        int[] swing = this.nms.swing().state(sp);
        boolean swinging = swing[0] != 0;
        if (swinging && (!this.wasSwinging || this.lastSwingTime > swing[1])) {
            Object pk = this.nms.swing().packet(sp, selfId);
            if (pk != null) {
                write(codec, pk);
            }
        }
        this.wasSwinging = swinging;
        this.lastSwingTime = swing[1];
    }

    private void writeItems(Object sp, Object codec, int selfId) {
        // 裝備（伺服器不會把自己的裝備變化送給自己）
        Object[] slots = this.nms.equipmentSlots();
        List<Object[]> changed = null;
        for (int i = 0; i < slots.length; i++) {
            Object item = this.nms.itemBySlot(sp, slots[i]);
            if (this.lastEquipment[i] == null || !this.nms.itemsMatch(this.lastEquipment[i], item)) {
                Object copy = this.nms.copyItem(item);
                this.lastEquipment[i] = copy;
                if (changed == null) {
                    changed = new ArrayList<>();
                }
                changed.add(new Object[]{slots[i], copy});
            }
        }
        if (changed != null) {
            write(codec, this.nms.equipmentPacket(selfId, changed));
        }
        // 快捷欄（回放時的第一人稱畫面）
        for (int i = 0; i < 9; i++) {
            Object item = this.nms.hotbarItem(sp, i);
            if (this.lastHotbar[i] == null || !this.nms.itemsMatch(this.lastHotbar[i], item)) {
                Object copy = this.nms.copyItem(item);
                this.lastHotbar[i] = copy;
                write(codec, this.nms.playerInventoryPacket(i, copy));
            }
        }
    }

    /** 方塊被這位玩家破壞（玩家所在的執行緒，由事件呼叫）。 */
    public void onBlockBreak(Block block) {
        effect(() -> this.nms.blockBreakEffect(block), "rec-break-failed");
    }

    /** 這位玩家放置了方塊（玩家所在的執行緒，由事件呼叫）。 */
    public void onBlockPlace(Block block) {
        effect(() -> this.nms.blockPlaceSound(block, ThreadLocalRandom.current().nextLong()), "rec-place-failed");
    }

    private void effect(java.util.function.Supplier<Object> packet, String errorKey) {
        synchronized (this.state) {
            if (!this.started || this.stopped || this.suspended) {
                return;
            }
            try {
                write(this.state.playCodec(), packet.get());
            } catch (Throwable t) {
                this.logger.log(Level.FINE, clre20.pMonitor.config.ConsoleText.t(errorKey), t);
            }
        }
    }

    // ================================================================ 實體位置

    /**
     * 寫入有變動的位置。其他實體用送給玩家的封包推算（跟 Flashback 自己錄影時相同，就是客戶端看到的位置），
     * 只有玩家本人要讀伺服器。
     */
    private void writePositions(Player player) {
        Object sp = this.nms.handle(player);
        Object level = this.nms.level(sp);
        if (level != this.lastLevel) {
            this.lastLevel = level;
            this.lastDimension = this.nms.dimensionId(level);
        }
        String dimension = this.state.dimension() == null ? this.lastDimension : this.state.dimension();
        // 玩家剛換維度，換維度的封包還沒送出：等客戶端也換過去再記錄自己的位置
        boolean self = this.lastDimension.equals(dimension) && selfMoved(sp);
        List<ClientState.EntityState> moved = this.state.movedEntities();
        int count = self ? 1 : 0;
        for (int i = 0; i < moved.size(); i++) {
            if (!moved.get(i).isRemoved()) {
                count++;
            }
        }
        if (count > 0) {
            int length = SnapshotBuilder.begin(this.block, FlashbackFormat.MOVE_ENTITIES);
            SnapshotBuilder.moveHeader(this.block, dimension, count);
            if (self) {
                SnapshotBuilder.moveEntry(this.block, this.nms.entityId(sp), this.lastSelf, this.lastSelfGround);
            }
            for (int i = 0; i < moved.size(); i++) {
                ClientState.EntityState e = moved.get(i);
                if (!e.isRemoved()) {
                    SnapshotBuilder.moveEntry(this.block, e.id, e.pos, e.onGround);
                }
            }
            SnapshotBuilder.end(this.block, length);
        }
        this.state.clearMoved();
        if (self) {
            markTeleport(player, level);
        }
    }

    /**
     * 傳送或換世界時在時間軸加上標記：Flashback 的自由鏡頭不會跟著同世界的傳送，點標記就能跳到玩家的新位置。
     */
    private void markTeleport(Player player, Object level) {
        double dx = this.lastSelf[0] - this.lastPlace[0];
        double dy = this.lastSelf[1] - this.lastPlace[1];
        double dz = this.lastSelf[2] - this.lastPlace[2];
        String before = this.lastPlaceDimension;
        this.lastPlaceDimension = this.lastDimension;
        System.arraycopy(this.lastSelf, 0, this.lastPlace, 0, 3);
        if (before == null || before.equals(this.lastDimension) && dx * dx + dy * dy + dz * dz < TELEPORT_DISTANCE * TELEPORT_DISTANCE) {
            return;
        }
        String world = before.equals(this.lastDimension) ? null : player.getWorld().getName();
        String text = clre20.pMonitor.config.ConsoleText.text(world == null ? "marker.teleport" : "marker.world", "world", world,
            "x", (int) Math.floor(this.lastPlace[0]), "y", (int) Math.floor(this.lastPlace[1]), "z", (int) Math.floor(this.lastPlace[2]));
        FlashbackWriter.Marker marker = new FlashbackWriter.Marker((float) this.lastPlace[0],
            (float) (this.lastPlace[1] + player.getEyeHeight()), (float) this.lastPlace[2], this.nms.dimensionKey(level), text);
        flushBlock();
        submit(() -> this.writer.mark(marker), 0);
    }

    private boolean selfMoved(Object sp) {
        double[] last = this.lastSelf;
        double x = this.nms.x(sp);
        double y = this.nms.y(sp);
        double z = this.nms.z(sp);
        float yRot = this.nms.yRot(sp);
        float xRot = this.nms.xRot(sp);
        float headRot = this.nms.headRot(sp);
        boolean onGround = this.nms.onGround(sp);
        if (last[0] == x && last[1] == y && last[2] == z && last[3] == yRot && last[4] == xRot && last[5] == headRot
            && this.lastSelfGround == onGround) {
            return false;
        }
        last[0] = x;
        last[1] = y;
        last[2] = z;
        last[3] = yRot;
        last[4] = xRot;
        last[5] = headRot;
        this.lastSelfGround = onGround;
        return true;
    }

    // ================================================================ 結束

    /** 停止錄製並在背景完成存檔；回傳的 future 完成時檔案已組成 zip。可以在任何執行緒呼叫。 */
    public CompletableFuture<RecordingFile> stop(StopReason reason) {
        CompletableFuture<RecordingFile> future = new CompletableFuture<>();
        synchronized (this.state) {
            if (this.stopped) {
                return CompletableFuture.completedFuture(this.file);
            }
            settleSnapshot();
            if (this.started && !this.suspended) {
                flushBlock();
            }
            this.stopped = true;
            this.accepting = false;
            this.state.detach(this);
        }
        long end = System.currentTimeMillis();
        this.io.execute(() -> {
            long t0 = System.nanoTime();
            long packed = this.writer.bytesWritten();
            try {
                boolean failed = reason == StopReason.ERROR || this.error.get() != null;
                if (this.error.get() != null) {
                    // 寫檔中途出錯：能救多少算多少
                    this.writer.abort();
                    if (Recovery.recover(this.file.workDir(), this.logger) == null) {
                        throw this.error.get();
                    }
                } else {
                    this.writer.endSegment();
                    byte[] info = this.file.info(failed ? RecordingFile.Status.INTERRUPTED : RecordingFile.Status.COMPLETED,
                        this.writer.totalTicks(), this.startMillis, end);
                    this.file.finish(this.writer.finish(info));
                }
                future.complete(this.file);
            } catch (Throwable t) {
                this.writer.abort();
                Log.severe("save-failed", t, "file", this.file.workDir().getFileName());
                future.completeExceptionally(t);
            } finally {
                Perf.PACKED.add(Math.max(0, this.writer.bytesWritten() - packed));
                Perf.WRITER.add(System.nanoTime() - t0);
            }
        });
        return future;
    }

    /** 依序寫檔；快照還沒完成時先暫存（需持有鎖）。 */
    private void submit(IoTask task, long bytes) {
        Runnable r = io(task, bytes);
        if (this.pending != null) {
            this.pending.held.add(r);
        } else {
            this.io.execute(r);
        }
    }

    /** 不等快照，立刻排進寫檔工作。 */
    private void direct(IoTask task, long bytes) {
        this.io.execute(io(task, bytes));
    }

    private Runnable io(IoTask task, long bytes) {
        this.backlog.addAndGet(bytes);
        TOTAL_BACKLOG.addAndGet(bytes);
        return () -> {
            long t0 = System.nanoTime();
            long raw = this.writer.rawBytes();
            long packed = this.writer.bytesWritten();
            try {
                if (this.error.get() == null) {
                    task.run();
                }
            } catch (Throwable t) {
                if (this.error.compareAndSet(null, t)) {
                    Log.severe("write-failed", t, "player", this.playerName, "error", Ref.rootMessage(t));
                }
            } finally {
                this.backlog.addAndGet(-bytes);
                TOTAL_BACKLOG.addAndGet(-bytes);
                Perf.RAW.add(Math.max(0, this.writer.rawBytes() - raw));
                Perf.PACKED.add(Math.max(0, this.writer.bytesWritten() - packed));
                Perf.WRITER.add(System.nanoTime() - t0);
            }
        };
    }

    // ================================================================ 狀態

    public UUID uuid() {
        return this.uuid;
    }

    public String playerName() {
        return this.playerName;
    }

    public RecordingFile file() {
        return this.file;
    }

    public long startMillis() {
        return this.startMillis;
    }

    public int ticks() {
        return this.ticks;
    }

    public long bytesWritten() {
        return this.writer.bytesWritten();
    }

    /** 未壓縮的總大小。 */
    public long rawBytes() {
        return this.writer.rawBytes();
    }

    /** 扣掉開頭快照後的錄製內容大小，未壓縮（用來判斷是否要依容量分段）。 */
    public long contentBytes() {
        return this.writer.contentBytes();
    }

    /** 等待寫入的資料量。 */
    public long backlogBytes() {
        return this.backlog.get();
    }

    public Throwable error() {
        return this.error.get();
    }

    public Path workDir() {
        return this.file.workDir();
    }
}
