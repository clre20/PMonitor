package clre20.pMonitor.record;

import java.util.LinkedHashMap;

/**
 * 客戶端上的一個區塊：錄製檔裡的哪一份區塊資料，加上之後收到的變化。
 * 建立快照時直接引用，不必請伺服器重新產生區塊封包。除了 index 以外都在 ClientState 的鎖內存取。
 */
final class ChunkImage {

    private static final int MAX_BYTES = 48 * 1024;
    private static final int MAX_UPDATES = 1024;

    /** 區塊快取裡的編號，由寫檔執行緒填入；-1 = 沒有內容。 */
    int index = -1;
    /** 變化太多：下次快照改用伺服器現況重新產生，之前不再累積。 */
    boolean rebuild;
    private LinkedHashMap<Object, byte[]> updates;
    private int bytes;

    /** 相同位置的新變化會取代舊的，並排到最後（後面的變化蓋過前面的）。 */
    void add(Object key, byte[] packet) {
        if (this.rebuild) {
            return;
        }
        if (this.updates == null) {
            this.updates = new LinkedHashMap<>();
        }
        byte[] old = this.updates.remove(key);
        this.updates.put(key, packet);
        this.bytes += packet.length - (old == null ? 0 : old.length);
        if (this.bytes > MAX_BYTES || this.updates.size() > MAX_UPDATES) {
            markRebuild();
        }
    }

    void markRebuild() {
        this.rebuild = true;
        this.updates = null;
        this.bytes = 0;
    }

    byte[][] updates() {
        return this.updates == null ? new byte[0][] : this.updates.values().toArray(new byte[0][]);
    }

    /** 接續到下一個檔案用的複本。 */
    ChunkImage copy() {
        ChunkImage c = new ChunkImage();
        c.rebuild = this.rebuild;
        c.bytes = this.bytes;
        c.updates = this.updates == null ? null : new LinkedHashMap<>(this.updates);
        return c;
    }
}
