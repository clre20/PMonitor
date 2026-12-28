package clre20.pMonitor.record;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.netty.buffer.ByteBuf;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;

import java.io.IOException;
import java.io.InputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 把動作寫成 Flashback 回放檔（錄製中是工作資料夾，結束時組成 zip）。
 * <p>
 * 只能在錄製器的寫檔工作裡使用。內容邊寫邊壓縮（{@link PackedFile}），定期同步到磁碟，
 * 所以當機時最多只會遺失最後幾秒，並由 {@link Recovery} 在下次啟動時修復。
 */
public final class FlashbackWriter {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    static final String CHUNK_DIR = "level_chunk_caches";

    /** 時間軸標記的顏色（Flashback 換維度標記用的紫色）。 */
    private static final int MARKER_COLOUR = 0xAA00AA;
    /** 一個檔案最多幾個標記；這麼多 tick 內接連傳送只留最後一個。 */
    private static final int MAX_MARKERS = 500;
    private static final int MARKER_MERGE_TICKS = 40;

    /** 時間軸標記：點下去時鏡頭會移到這個位置。 */
    record Marker(float x, float y, float z, String dimension, String text) {
    }

    private final Path dir;
    private final int level;

    // metadata
    private final UUID replayId = UUID.randomUUID();
    private final String name;
    private final String versionString;
    private final String worldName;
    private final int dataVersion;
    private final int protocolVersion;
    private final LinkedHashMap<String, Integer> segments = new LinkedHashMap<>();
    /** 與前一段不連續（中間暫停過），連續播放時也要套用快照的段落。 */
    private final java.util.Set<String> forced = new java.util.HashSet<>();
    private int totalTicks;
    private final java.util.TreeMap<Integer, Marker> markers = new java.util.TreeMap<>();

    private final List<ZipAssembler.Entry> done = new ArrayList<>();
    private volatile long doneRaw;
    private volatile long donePacked;
    /** 第一個快照結束時已寫入的位元組數（-1 = 尚未完成）；分段判斷容量時扣掉這部分。 */
    private volatile long firstSnapshotBytes = -1;
    private volatile long rawTotal;
    private volatile long packedTotal;

    // 目前段落
    private PackedFile segment;
    private String segmentName;
    private int segmentTicks;

    // 區塊快取：內容雜湊前 64 位元 → (第 65～96 位元 << 32 | 編號)
    private final Long2LongOpenHashMap chunkIndex = new Long2LongOpenHashMap();
    private int chunkCount;
    private PackedFile chunkFile;
    private final MessageDigest digest;
    private final byte[] small = new byte[16];

    public FlashbackWriter(Path dir, String name, String versionString, String worldName, int dataVersion, int protocolVersion,
                           int compressionLevel) throws IOException {
        this.dir = dir;
        this.name = name;
        this.versionString = versionString;
        this.worldName = worldName;
        this.dataVersion = dataVersion;
        this.protocolVersion = protocolVersion;
        this.level = compressionLevel;
        this.chunkIndex.defaultReturnValue(-1L);
        Files.createDirectories(dir.resolve(CHUNK_DIR));
        try {
            this.digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    /** 扣掉開頭快照後的錄製內容大小（未壓縮）；開頭快照尚未寫完時為 0。 */
    public long contentBytes() {
        long first = this.firstSnapshotBytes;
        return first < 0 ? 0 : Math.max(0, this.rawTotal - first);
    }

    /** 磁碟上的大小（已壓縮）。 */
    public long bytesWritten() {
        return this.packedTotal;
    }

    /** 未壓縮的總大小。 */
    public long rawBytes() {
        return this.rawTotal;
    }

    public int totalTicks() {
        return this.totalTicks;
    }

    public boolean hasOpenSegment() {
        return this.segment != null;
    }

    private void count() {
        long raw = this.doneRaw;
        long packed = this.donePacked;
        if (this.segment != null) {
            raw += this.segment.rawSize();
            packed += this.segment.packedSize();
        }
        if (this.chunkFile != null) {
            raw += this.chunkFile.rawSize();
            packed += this.chunkFile.packedSize();
        }
        this.rawTotal = raw;
        this.packedTotal = packed;
    }

    private void close(PackedFile f) throws IOException {
        f.finish();
        this.done.add(f.entry());
        this.doneRaw += f.rawSize();
        this.donePacked += f.packedSize();
    }

    // ---------------------------------------------------------------- 段落

    /** 開始新的段落：檔頭與完整的快照內容。 */
    public void beginSegment(ByteBuf snapshot, boolean forceSnapshot) throws IOException {
        if (this.segment != null) {
            throw new IllegalStateException(clre20.pMonitor.config.ConsoleText.t("rec-chunk-open"));
        }
        this.segmentName = "c" + this.segments.size() + ".flashback";
        if (forceSnapshot) {
            this.forced.add(this.segmentName);
        }
        this.segment = new PackedFile(this.dir.resolve(this.segmentName + PackedFile.SUFFIX), this.segmentName, this.level);
        this.segmentTicks = 0;
        ByteBuf head = io.netty.buffer.Unpooled.buffer(256);
        FlashbackFormat.writeHeader(head);
        head.writeInt(snapshot.readableBytes());
        write(head);
        write(snapshot);
        this.segment.sync();
        count();
        if (this.firstSnapshotBytes < 0) {
            this.firstSnapshotBytes = this.rawTotal;
        }
    }

    /** 結束目前段落並更新 metadata.json。 */
    public void endSegment() throws IOException {
        if (this.segment == null) {
            return;
        }
        if (this.segmentTicks == 0) {
            // 避免長度為 0 的段落
            this.small[0] = FlashbackFormat.NEXT_TICK;
            this.small[1] = this.small[2] = this.small[3] = this.small[4] = 0;
            this.segment.write(this.small, 0, 5);
            this.segmentTicks++;
            this.totalTicks++;
        }
        if (this.chunkFile != null) {
            this.chunkFile.sync();
        }
        PackedFile f = this.segment;
        this.segment = null;
        close(f);
        this.segments.put(this.segmentName, this.segmentTicks);
        writeMetadata();
        count();
    }

    // ---------------------------------------------------------------- 內容

    private void write(ByteBuf data) throws IOException {
        this.segment.write(data.array(), data.arrayOffset() + data.readerIndex(), data.readableBytes());
    }

    /** 寫入一批已經排好格式的動作。 */
    public void actions(ByteBuf block, int ticks) throws IOException {
        write(block);
        this.segmentTicks += ticks;
        this.totalTicks += ticks;
        count();
    }

    /** 在下一個 tick（剛寫入的位置生效的時候）加上標記。 */
    void mark(Marker marker) {
        int tick = this.totalTicks + 1;
        Integer last = this.markers.isEmpty() ? null : this.markers.lastKey();
        if (last != null && tick - last <= MARKER_MERGE_TICKS) {
            this.markers.remove(last);
        } else if (this.markers.size() >= MAX_MARKERS) {
            return;
        }
        this.markers.put(tick, marker);
    }

    /** 存一份區塊封包並回傳編號；相同內容只存一次。 */
    public int storeChunk(byte[] encoded) throws IOException {
        this.digest.reset();
        ByteBuffer hash = ByteBuffer.wrap(this.digest.digest(encoded));
        long key = hash.getLong();
        int check = hash.getInt();
        long found = this.chunkIndex.get(key);
        if (found != -1L && (int) (found >>> 32) == check) {
            return (int) found;
        }
        int index = this.chunkCount++;
        this.chunkIndex.put(key, (long) check << 32 | index);
        if (index % FlashbackFormat.CHUNK_CACHE_SIZE == 0) {
            if (this.chunkFile != null) {
                PackedFile f = this.chunkFile;
                this.chunkFile = null;
                close(f);
            }
            String file = String.valueOf(index / FlashbackFormat.CHUNK_CACHE_SIZE);
            this.chunkFile = new PackedFile(this.dir.resolve(CHUNK_DIR).resolve(file + PackedFile.SUFFIX), CHUNK_DIR + "/" + file, this.level);
        }
        ByteBuffer.wrap(this.small).putInt(encoded.length);
        this.chunkFile.write(this.small, 0, 4);
        this.chunkFile.write(encoded, 0, encoded.length);
        return index;
    }

    /** 區塊封包：存進快取，段落裡只寫編號。 */
    public int chunk(byte[] encoded) throws IOException {
        int index = storeChunk(encoded);
        ByteBuf b = io.netty.buffer.Unpooled.buffer(16);
        FlashbackFormat.writeChunkRef(b, index);
        write(b);
        count();
        return index;
    }

    /** 接續前一個檔案：把還在用的區塊從前一個檔案搬過來。key 是前一個檔案的編號。 */
    public void importChunks(Path previousZip, Map<Integer, List<ChunkImage>> wanted) throws IOException {
        if (wanted.isEmpty()) {
            return;
        }
        int last = wanted.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1);
        try (ZipFile zip = new ZipFile(previousZip.toFile())) {
            for (int file = 0; file <= last / FlashbackFormat.CHUNK_CACHE_SIZE; file++) {
                ZipEntry entry = zip.getEntry(CHUNK_DIR + "/" + file);
                if (entry == null) {
                    continue;
                }
                try (InputStream raw = zip.getInputStream(entry); DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(raw, 1 << 16))) {
                    for (int i = file * FlashbackFormat.CHUNK_CACHE_SIZE; i <= last; i++) {
                        int length;
                        try {
                            length = in.readInt();
                        } catch (EOFException e) {
                            break;
                        }
                        List<ChunkImage> images = wanted.get(i);
                        if (images == null) {
                            in.skipNBytes(length);
                            continue;
                        }
                        int index = storeChunk(in.readNBytes(length));
                        for (ChunkImage image : images) {
                            image.index = index;
                        }
                    }
                }
            }
        }
        count();
    }

    /** 把目前的內容都送到磁碟（檔案系統快取）。 */
    public void sync() throws IOException {
        if (this.chunkFile != null) {
            this.chunkFile.sync();
        }
        if (this.segment != null) {
            this.segment.sync();
        }
        count();
    }

    // ---------------------------------------------------------------- 檔案

    private String metadata() {
        JsonObject meta = new JsonObject();
        meta.addProperty("uuid", this.replayId.toString());
        meta.addProperty("name", this.name);
        meta.addProperty("version_string", this.versionString);
        if (this.worldName != null) {
            meta.addProperty("world_name", this.worldName);
        }
        meta.addProperty("data_version", this.dataVersion);
        meta.addProperty("protocol_version", this.protocolVersion);
        meta.addProperty("total_ticks", this.totalTicks);
        JsonObject chunks = new JsonObject();
        for (Map.Entry<String, Integer> e : this.segments.entrySet()) {
            JsonObject c = new JsonObject();
            c.addProperty("duration", e.getValue());
            c.addProperty("forcePlaySnapshot", this.forced.contains(e.getKey()));
            chunks.add(e.getKey(), c);
        }
        meta.add("chunks", chunks);
        if (!this.markers.isEmpty()) {
            JsonObject list = new JsonObject();
            for (Map.Entry<Integer, Marker> e : this.markers.entrySet()) {
                Marker m = e.getValue();
                JsonArray at = new JsonArray();
                at.add(m.x());
                at.add(m.y());
                at.add(m.z());
                JsonObject position = new JsonObject();
                position.add("position", at);
                position.addProperty("dimension", m.dimension());
                JsonObject o = new JsonObject();
                o.addProperty("colour", MARKER_COLOUR);
                o.add("position", position);
                o.addProperty("description", m.text());
                list.add(String.valueOf(e.getKey()), o);
            }
            meta.add("markers", list);
        }
        return GSON.toJson(meta);
    }

    private void writeMetadata() throws IOException {
        Path tmp = this.dir.resolve("metadata.json.tmp");
        Files.writeString(tmp, metadata(), StandardCharsets.UTF_8);
        Files.move(tmp, this.dir.resolve("metadata.json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** 結束所有檔案，回傳 zip 要放的內容（metadata.json 排第一個）。 */
    List<ZipAssembler.Entry> finish(byte[] info) throws IOException {
        endSegment();
        if (this.chunkFile != null) {
            PackedFile f = this.chunkFile;
            this.chunkFile = null;
            close(f);
        }
        count();
        List<ZipAssembler.Entry> out = new ArrayList<>();
        out.add(ZipAssembler.Entry.stored("metadata.json", metadata().getBytes(StandardCharsets.UTF_8)));
        out.addAll(this.done);
        out.add(ZipAssembler.Entry.stored(RecordingFile.INFO_ENTRY, info));
        return out;
    }

    /** 發生錯誤：放掉檔案，留給下次啟動修復。 */
    public void abort() {
        if (this.segment != null) {
            this.segment.abort();
            this.segment = null;
        }
        if (this.chunkFile != null) {
            this.chunkFile.abort();
            this.chunkFile = null;
        }
    }
}
