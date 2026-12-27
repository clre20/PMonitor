package clre20.pMonitor.record;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * 邊寫邊壓縮的檔案（raw deflate，跟 zip 內的格式相同）。
 * 結束錄製時可以直接把內容搬進 zip，不必再壓縮一次；磁碟上也從來不會有未壓縮的內容。
 * {@link #sync()} 之後的內容即使程序被強制終止也讀得回來。
 */
final class PackedFile {

    /** 工作資料夾裡壓縮檔的副檔名。 */
    static final String SUFFIX = ".z";

    private final String entryName;
    private final Path path;
    private final FileChannel channel;
    private final Deflater deflater;
    private final CRC32 crc = new CRC32();
    private final byte[] out = new byte[16 * 1024];
    private int outSize;
    private long rawSize;
    private long packedSize;
    private boolean dirty;
    private boolean finished;

    PackedFile(Path path, String entryName, int level) throws IOException {
        this.path = path;
        this.entryName = entryName;
        this.channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        this.deflater = new Deflater(level, true);
    }

    void write(byte[] data, int offset, int length) throws IOException {
        if (length <= 0) {
            return;
        }
        this.crc.update(data, offset, length);
        this.rawSize += length;
        this.dirty = true;
        this.deflater.setInput(data, offset, length);
        pump(Deflater.NO_FLUSH);
    }

    private void pump(int flush) throws IOException {
        while (true) {
            if (this.outSize == this.out.length) {
                writeOut();
            }
            int n = this.deflater.deflate(this.out, this.outSize, this.out.length - this.outSize, flush);
            this.outSize += n;
            if (n == 0 || this.outSize < this.out.length) {
                return;
            }
        }
    }

    private void writeOut() throws IOException {
        ByteBuffer bb = ByteBuffer.wrap(this.out, 0, this.outSize);
        while (bb.hasRemaining()) {
            this.packedSize += this.channel.write(bb);
        }
        this.outSize = 0;
    }

    /** 把目前為止的內容都寫進檔案。 */
    void sync() throws IOException {
        if (!this.dirty || this.finished) {
            return;
        }
        this.dirty = false;
        pump(Deflater.SYNC_FLUSH);
        writeOut();
    }

    void finish() throws IOException {
        if (this.finished) {
            return;
        }
        this.finished = true;
        try {
            this.deflater.finish();
            while (!this.deflater.finished()) {
                if (this.outSize == this.out.length) {
                    writeOut();
                }
                this.outSize += this.deflater.deflate(this.out, this.outSize, this.out.length - this.outSize);
            }
            writeOut();
        } finally {
            this.deflater.end();
            this.channel.close();
        }
    }

    /** 發生錯誤時釋放資源（檔案留給下次啟動修復）。 */
    void abort() {
        if (this.finished) {
            return;
        }
        this.finished = true;
        this.deflater.end();
        try {
            this.channel.close();
        } catch (IOException ignored) {
        }
    }

    ZipAssembler.Entry entry() {
        return new ZipAssembler.Entry(this.entryName, this.path, this.crc.getValue(), this.rawSize, this.packedSize);
    }

    long rawSize() {
        return this.rawSize;
    }

    long packedSize() {
        return this.packedSize + this.outSize;
    }
}
