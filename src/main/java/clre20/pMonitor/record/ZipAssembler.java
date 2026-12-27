package clre20.pMonitor.record;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/** 把已經壓縮好的檔案直接組成 zip（只搬資料，不重新壓縮）。 */
final class ZipAssembler {

    /** 單一檔案與整個 zip 的上限（一般 zip 格式是 4 GB，錄製會在這之前自動分段）。 */
    static final long MAX_SIZE = 0xFFFFFFFFL - 1;

    /** 已壓縮的內容；file 為 null 時 data 是未壓縮的小檔。 */
    record Entry(String name, Path file, long crc, long rawSize, long packedSize, byte[] data) {
        Entry(String name, Path file, long crc, long rawSize, long packedSize) {
            this(name, file, crc, rawSize, packedSize, null);
        }

        static Entry stored(String name, byte[] data) {
            CRC32 crc = new CRC32();
            crc.update(data);
            return new Entry(name, null, crc.getValue(), data.length, data.length, data);
        }

        int method() {
            return this.data == null ? 8 : 0;
        }
    }

    private ZipAssembler() {
    }

    static void write(Path target, List<Entry> entries) throws IOException {
        LocalDateTime now = LocalDateTime.now();
        int time = now.getHour() << 11 | now.getMinute() << 5 | now.getSecond() / 2;
        int date = Math.max(0, now.getYear() - 1980) << 9 | now.getMonthValue() << 5 | now.getDayOfMonth();
        List<Long> offsets = new ArrayList<>();
        try (FileChannel out = FileChannel.open(target, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            for (Entry e : entries) {
                long offset = out.position();
                if (e.rawSize > MAX_SIZE || e.packedSize > MAX_SIZE || offset > MAX_SIZE) {
                    throw new IOException("zip > 4 GB: " + e.name);
                }
                offsets.add(offset);
                byte[] name = e.name.getBytes(StandardCharsets.UTF_8);
                ByteBuffer h = buffer(30 + name.length);
                h.putInt(0x04034b50).putShort((short) 20).putShort((short) 0x800).putShort((short) e.method())
                    .putShort((short) time).putShort((short) date).putInt((int) e.crc).putInt((int) e.packedSize).putInt((int) e.rawSize)
                    .putShort((short) name.length).putShort((short) 0).put(name);
                put(out, h);
                if (e.data != null) {
                    put(out, ByteBuffer.wrap(e.data).position(e.data.length));
                    continue;
                }
                try (FileChannel in = FileChannel.open(e.file, StandardOpenOption.READ)) {
                    if (in.size() != e.packedSize) {
                        throw new IOException("size mismatch: " + e.name);
                    }
                    long pos = 0;
                    while (pos < e.packedSize) {
                        long n = in.transferTo(pos, e.packedSize - pos, out);
                        if (n <= 0) {
                            throw new IOException("short read: " + e.name);
                        }
                        pos += n;
                    }
                }
            }
            long start = out.position();
            for (int i = 0; i < entries.size(); i++) {
                Entry e = entries.get(i);
                byte[] name = e.name.getBytes(StandardCharsets.UTF_8);
                ByteBuffer c = buffer(46 + name.length);
                c.putInt(0x02014b50).putShort((short) 20).putShort((short) 20).putShort((short) 0x800).putShort((short) e.method())
                    .putShort((short) time).putShort((short) date).putInt((int) e.crc).putInt((int) e.packedSize).putInt((int) e.rawSize)
                    .putShort((short) name.length).putShort((short) 0).putShort((short) 0).putShort((short) 0).putShort((short) 0)
                    .putInt(0).putInt((int) (long) offsets.get(i)).put(name);
                put(out, c);
            }
            long end = out.position();
            if (end > MAX_SIZE || entries.size() > 0xFFFE) {
                throw new IOException("zip > 4 GB");
            }
            ByteBuffer e = buffer(22);
            e.putInt(0x06054b50).putShort((short) 0).putShort((short) 0).putShort((short) entries.size()).putShort((short) entries.size())
                .putInt((int) (end - start)).putInt((int) start).putShort((short) 0);
            put(out, e);
        }
    }

    private static ByteBuffer buffer(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void put(FileChannel out, ByteBuffer b) throws IOException {
        b.flip();
        while (b.hasRemaining()) {
            out.write(b);
        }
    }
}
