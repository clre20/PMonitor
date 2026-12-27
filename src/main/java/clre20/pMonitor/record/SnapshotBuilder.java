package clre20.pMonitor.record;

import clre20.pMonitor.net.ClientState;
import clre20.pMonitor.nms.Nms;
import clre20.pMonitor.nms.PacketFields;
import clre20.pMonitor.nms.Ref;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 建立 Flashback 快照：把「客戶端此刻看到的一切」轉成一連串動作。
 * <p>
 * 分成兩半：{@link #collect} 在玩家所在的執行緒、持有 ClientState 鎖時抄下需要的東西（很快），
 * {@link #encode} 在寫檔執行緒把它們編碼成快照內容。
 */
final class SnapshotBuilder {

    /** 一個實體：新增封包、累積的狀態與目前位置。 */
    private record EntityCopy(int id, List<Object> spawn, List<Object> data, List<Object[]> equipment, List<Object> attributes,
                              Object motion, Object passengers, Object link, double[] pos, boolean onGround) {
    }

    /** 快照裡引用的區塊：image 的編號由寫檔執行緒填入；updates 是之後才收到的變化。 */
    record ChunkRef(long key, ChunkImage image, byte[][] updates) {
    }

    /** collect 的結果。 */
    static final class Data {
        final List<Object> packs = new ArrayList<>();
        final List<Object> game = new ArrayList<>();
        final List<Object> afterChunks = new ArrayList<>();
        final List<EntityCopy> entities = new ArrayList<>();
        final List<Object> maps = new ArrayList<>();
        /** Flashback 載入回放時，第一個快照裡的計分板、王者血條、Tab 標題等會遺失，所以快照後再當一般封包送一次。 */
        final List<Object> replayAfter = new ArrayList<>();
        final List<ChunkRef> chunks = new ArrayList<>();
        /** 沒有錄到內容、要請伺服器產生的區塊（由近到遠）。 */
        long[] missing = new long[0];
        byte[] localPlayer;
        Object login;
        String dimension;
    }

    private SnapshotBuilder() {
    }

    /** 在玩家所在的執行緒呼叫，並且必須持有 state 的鎖。 */
    static Data collect(Nms nms, Player player, ClientState state, Map<Long, ChunkImage> images) {
        Object sp = nms.handle(player);
        Object level = nms.level(sp);
        Data out = new Data();
        boolean late = state.isLateJoin();
        if (late && state.chunkKeys().length == 0) {
            seedFromServer(nms, player, sp, level, state);
        }
        int selfId = state.selfId() >= 0 ? state.selfId() : nms.entityId(sp);
        Object login = state.loginPacket();
        List<Object> interfacePackets = state.interfacePackets(nms);
        out.packs.addAll(state.resourcePackPackets());
        out.maps.addAll(state.mapPackets());
        out.dimension = state.dimension() == null ? nms.dimensionId(level) : state.dimension();

        // ---- 進入遊戲
        Object spawnInfo = nms.spawnInfo(sp);
        if (login != null) {
            Map<String, Object> o = new HashMap<>();
            o.put("playerId", selfId);
            o.put("commonPlayerSpawnInfo", spawnInfo);
            out.login = Ref.copyRecord(login, o);
        } else {
            out.login = nms.fallbackLogin(sp, spawnInfo);
        }
        out.localPlayer = createLocalPlayer(nms, sp);

        // 玩家本身的資料（實體資料、屬性、裝備；不含新增實體封包）
        List<Object> selfPairing = nms.pairingPackets(level, sp, selfId);
        if (selfPairing != null) {
            for (Object p : selfPairing) {
                flatten(nms, out.game, p, true);
            }
        }

        // ---- 介面與環境
        if (late && interfacePackets.isEmpty()) {
            interfacePackets = List.of(nms.playerInfoAllOnline());
        }
        for (Object p : interfacePackets) {
            out.game.add(p);
            if (p.getClass() != nms.packets.playerInfoUpdate) {
                out.replayAfter.add(p);
            }
        }
        out.game.addAll(state.environmentPackets());

        // ---- 區塊（由近到遠）
        int pcx = (int) Math.floor(nms.x(sp)) >> 4;
        int pcz = (int) Math.floor(nms.z(sp)) >> 4;
        List<Long> missing = new ArrayList<>();
        long[] keys = state.chunkKeys();
        it.unimi.dsi.fastutil.longs.LongArrays.quickSort(keys, (a, b) -> {
            int c = Integer.compare(distance(a, pcx, pcz), distance(b, pcx, pcz));
            return c != 0 ? c : Long.compare(a, b);
        });
        for (long key : keys) {
            ChunkImage image = images.get(key);
            if (image == null || image.rebuild) {
                missing.add(key);
            } else {
                out.chunks.add(new ChunkRef(key, image, image.updates()));
            }
        }
        out.missing = missing.stream().mapToLong(Long::longValue).toArray();

        // ---- 玩家狀態：血量、經驗、效果、快捷欄
        out.afterChunks.addAll(state.selfStatusPackets());
        out.afterChunks.add(nms.heldSlotPacket(player.getInventory().getHeldItemSlot()));
        for (int i = 0; i < 9; i++) {
            out.afterChunks.add(nms.playerInventoryPacket(i, nms.copyItem(nms.hotbarItem(sp, i))));
        }

        // ---- 實體
        Set<Integer> written = new HashSet<>();
        for (ClientState.EntityState e : state.entityStates()) {
            if (e.id == selfId || !written.add(e.id)) {
                continue;
            }
            List<Object> spawn = new ArrayList<>(1);
            if (e.addPacket != null) {
                spawn.add(e.addPacket);
            } else {
                // 插件中途載入，沒看到新增封包：跟伺服器要
                List<Object> pairing = nms.entityById(level, e.id) == null ? null : nms.pairingPackets(level, sp, e.id);
                if (pairing == null) {
                    continue;
                }
                for (Object p : pairing) {
                    flatten(nms, spawn, p, false);
                }
            }
            out.entities.add(new EntityCopy(e.id, spawn, new ArrayList<>(e.data.values()), e.equipmentList(),
                new ArrayList<>(e.attributes.values()), e.motion, e.passengers, e.link, e.pos.clone(), e.onGround));
        }
        return out;
    }

    private static int distance(long key, int cx, int cz) {
        int dx = PacketFields.keyX(key) - cx;
        int dz = PacketFields.keyZ(key) - cz;
        return dx * dx + dz * dz;
    }

    /** 把 collect 的結果編碼成快照內容（寫檔執行緒）。 */
    static ByteBuf encode(Nms nms, Object codec, Data d) {
        ByteBuf buf = Unpooled.buffer(512 * 1024);
        // ---- 設定階段：功能旗標、完整註冊表、標籤、資源包
        for (byte[] p : nms.configurationPackets()) {
            raw(buf, FlashbackFormat.CONFIGURATION_PACKET, p);
        }
        packet(nms, buf, FlashbackFormat.CONFIGURATION_PACKET, nms.configCodec(), nms.resourcePackPopAll());
        for (Object p : d.packs) {
            packet(nms, buf, FlashbackFormat.CONFIGURATION_PACKET, nms.configCodec(), p);
        }
        packet(nms, buf, FlashbackFormat.GAME_PACKET, codec, d.login);
        raw(buf, FlashbackFormat.CREATE_LOCAL_PLAYER, d.localPlayer);
        for (Object p : d.game) {
            packet(nms, buf, FlashbackFormat.GAME_PACKET, codec, p);
        }
        for (ChunkRef c : d.chunks) {
            if (c.image.index >= 0) {
                FlashbackFormat.writeChunkRef(buf, c.image.index);
            }
        }
        for (Object p : d.afterChunks) {
            packet(nms, buf, FlashbackFormat.GAME_PACKET, codec, p);
        }
        for (EntityCopy e : d.entities) {
            for (Object p : e.spawn) {
                packet(nms, buf, FlashbackFormat.GAME_PACKET, codec, p);
            }
            if (!e.data.isEmpty()) {
                packet(nms, buf, FlashbackFormat.GAME_PACKET, codec, nms.fields.buildEntityData(e.id, e.data));
            }
            for (Object p : e.attributes) {
                packet(nms, buf, FlashbackFormat.GAME_PACKET, codec, p);
            }
            if (!e.equipment.isEmpty()) {
                packet(nms, buf, FlashbackFormat.GAME_PACKET, codec, nms.equipmentPacket(e.id, e.equipment));
            }
            if (e.motion != null) {
                packet(nms, buf, FlashbackFormat.GAME_PACKET, codec, e.motion);
            }
        }
        if (!d.entities.isEmpty()) {
            int length = begin(buf, FlashbackFormat.MOVE_ENTITIES);
            moveHeader(buf, d.dimension, d.entities.size());
            for (EntityCopy e : d.entities) {
                moveEntry(buf, e.id, e.pos, e.onGround);
            }
            end(buf, length);
            // 騎乘與拴繩要等所有實體都存在才有效
            for (EntityCopy e : d.entities) {
                if (e.passengers != null) {
                    packet(nms, buf, FlashbackFormat.GAME_PACKET, codec, e.passengers);
                }
                if (e.link != null) {
                    packet(nms, buf, FlashbackFormat.GAME_PACKET, codec, e.link);
                }
            }
        }
        for (Object p : d.maps) {
            packet(nms, buf, FlashbackFormat.GAME_PACKET, codec, p);
        }
        return buf;
    }

    /** 快照之後要接著寫的動作：重送的介面封包、區塊之後的變化。 */
    static ByteBuf encodeAfter(Nms nms, Object codec, Data d) {
        ByteBuf buf = Unpooled.buffer(16 * 1024);
        for (Object p : d.replayAfter) {
            packet(nms, buf, FlashbackFormat.GAME_PACKET, codec, p);
        }
        for (ChunkRef c : d.chunks) {
            if (c.image.index >= 0) {
                for (byte[] u : c.updates) {
                    raw(buf, FlashbackFormat.GAME_PACKET, u);
                }
            }
        }
        return buf;
    }

    // ---------------------------------------------------------------- 動作格式

    /** 開始一個動作，回傳長度欄位的位置。 */
    static int begin(ByteBuf buf, int action) {
        FlashbackFormat.writeVarInt(buf, action);
        int at = buf.writerIndex();
        buf.writeInt(0);
        return at;
    }

    static void end(ByteBuf buf, int lengthIndex) {
        buf.setInt(lengthIndex, buf.writerIndex() - lengthIndex - 4);
    }

    static void raw(ByteBuf buf, int action, byte[] payload) {
        FlashbackFormat.writeVarInt(buf, action);
        buf.writeInt(payload.length);
        buf.writeBytes(payload);
    }

    /** 編碼一個封包；失敗時還原緩衝區，單一封包出錯不影響錄製。 */
    static boolean packet(Nms nms, ByteBuf buf, int action, Object codec, Object packet) {
        int mark = buf.writerIndex();
        try {
            int length = begin(buf, action);
            nms.encodeTo(codec, buf, packet);
            end(buf, length);
            return true;
        } catch (Throwable t) {
            buf.writerIndex(mark);
            return false;
        }
    }

    static void moveHeader(ByteBuf buf, String dimension, int count) {
        FlashbackFormat.writeVarInt(buf, 1);
        FlashbackFormat.writeString(buf, dimension);
        FlashbackFormat.writeVarInt(buf, count);
    }

    /** ActionMoveEntities 的一筆；pos 為 {x, y, z, yRot, xRot, headRot}。 */
    static void moveEntry(ByteBuf buf, int id, double[] pos, boolean onGround) {
        FlashbackFormat.writeVarInt(buf, id);
        buf.writeDouble(pos[0]);
        buf.writeDouble(pos[1]);
        buf.writeDouble(pos[2]);
        buf.writeFloat(wrap((float) pos[3]));
        buf.writeFloat(wrap((float) pos[4]));
        buf.writeFloat(wrap((float) pos[5]));
        buf.writeBoolean(onGround);
    }

    private static void flatten(Nms nms, List<Object> out, Object packet, boolean skipAddEntity) {
        if (packet.getClass() == nms.packets.bundle) {
            for (Object sub : nms.fields.subPackets(packet)) {
                flatten(nms, out, sub, skipAddEntity);
            }
            return;
        }
        if (!skipAddEntity || packet.getClass() != nms.packets.addEntity) {
            out.add(packet);
        }
    }

    /** 插件在玩家進服後才載入：用伺服器現況推估客戶端已有的區塊與實體。 */
    private static void seedFromServer(Nms nms, Player player, Object sp, Object level, ClientState state) {
        int radius = player.getClientViewDistance();
        int viewDistance = player.getWorld().getViewDistance();
        radius = Math.max(2, Math.min(radius, viewDistance));
        int cx = (int) Math.floor(nms.x(sp)) >> 4;
        int cz = (int) Math.floor(nms.z(sp)) >> 4;
        List<Long> chunks = new ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (nms.isChunkLoaded(level, cx + dx, cz + dz)) {
                    chunks.add(PacketFields.key(cx + dx, cz + dz));
                }
            }
        }
        List<int[]> ids = new ArrayList<>();
        for (int id : nms.trackedIdsSeenBy(level, sp)) {
            ids.add(new int[]{id});
        }
        state.seed(chunks, ids, nms, level);
    }

    /** ActionCreateLocalPlayer 的內容。 */
    private static byte[] createLocalPlayer(Nms nms, Object sp) {
        ByteBuf buf = Unpooled.buffer(512);
        FlashbackFormat.writeUuid(buf, (java.util.UUID) Ref.call(sp, "getUUID"));
        buf.writeDouble(nms.x(sp));
        buf.writeDouble(nms.y(sp));
        buf.writeDouble(nms.z(sp));
        buf.writeFloat(nms.xRot(sp));
        buf.writeFloat(nms.yRot(sp));
        buf.writeFloat(nms.headRot(sp));
        double[] v = nms.velocity(sp);
        buf.writeDouble(v[0]);
        buf.writeDouble(v[1]);
        buf.writeDouble(v[2]);
        nms.encodeGameProfile(buf, nms.gameProfile(sp));
        FlashbackFormat.writeVarInt(buf, nms.gameModeId(sp));
        byte[] out = new byte[buf.readableBytes()];
        buf.readBytes(out);
        return out;
    }

    /** 角度換算到 -180 ~ 180。 */
    static float wrap(float deg) {
        float d = deg % 360.0f;
        if (d >= 180.0f) {
            d -= 360.0f;
        }
        if (d < -180.0f) {
            d += 360.0f;
        }
        return d;
    }
}
