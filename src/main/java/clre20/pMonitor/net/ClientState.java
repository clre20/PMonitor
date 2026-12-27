package clre20.pMonitor.net;

import clre20.pMonitor.util.Log;
import clre20.pMonitor.nms.Nms;
import clre20.pMonitor.nms.PacketClasses;
import clre20.pMonitor.nms.PacketFields;
import clre20.pMonitor.nms.Ref;
import clre20.pMonitor.record.Recorder;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * 某位玩家「客戶端目前看到的狀態」的快取，由送往該玩家的封包推算。
 * <p>
 * 用途：玩家已經在線上時隨時開始錄製，或每 5 分鐘建立一次 Flashback 快照時，
 * 需要知道客戶端已經有哪些區塊、實體、計分板、王者血條、玩家列表等。
 * <p>
 * 所有方法都在 {@code synchronized(this)} 下執行：Netty 執行緒更新、主執行緒讀取。
 */
public final class ClientState {

    private volatile UUID uuid;
    private final Logger logger;
    /** 插件在玩家進服之後才掛上攔截器：快取不完整，快照時要用伺服器現況補齊。 */
    private boolean lateJoin;

    // 連線狀態
    private Object playCodec;
    private Object loginPacket;
    private Object spawnInfo;
    private String dimension;
    private int selfId = -1;
    private boolean configuring;

    // 世界
    private final LongLinkedOpenHashSet chunks = new LongLinkedOpenHashSet();
    private final Int2ObjectLinkedOpenHashMap<EntityState> entities = new Int2ObjectLinkedOpenHashMap<>();
    /** 上次寫入 tick 之後有移動的實體。 */
    private final ArrayList<EntityState> moved = new ArrayList<>();

    // 介面
    private final LinkedHashMap<UUID, LinkedHashMap<Class<?>, Object>> bossBars = new LinkedHashMap<>();
    private Object tabList;
    private final LinkedHashMap<UUID, Object> playerInfo = new LinkedHashMap<>();

    // 計分板
    private final LinkedHashMap<String, Object[]> objectives = new LinkedHashMap<>();
    private final LinkedHashMap<Object, Object> displaySlots = new LinkedHashMap<>();
    private final LinkedHashMap<String, LinkedHashMap<String, Object>> scores = new LinkedHashMap<>();
    private final LinkedHashMap<String, TeamState> teams = new LinkedHashMap<>();

    // 環境
    private Object time;
    private Object difficulty;
    private Object spawnPosition;
    private Object serverData;
    private Object initBorder;
    private final List<Object> borderOps = new ArrayList<>();
    private final LinkedHashMap<String, Object> gameEvents = new LinkedHashMap<>();
    private final LinkedHashMap<UUID, Object> resourcePacks = new LinkedHashMap<>();

    // 玩家本身
    private Object health;
    private Object experience;
    private final LinkedHashMap<Object, Object> selfEffects = new LinkedHashMap<>();

    // 地圖
    private final LinkedHashMap<Object, MapState> maps = new LinkedHashMap<>();

    /** 正在錄製這位玩家的錄製器（沒有則為 null）。 */
    private volatile Recorder recorder;
    private boolean warned;

    public ClientState(Logger logger) {
        this.logger = logger;
    }

    public UUID uuid() {
        return this.uuid;
    }

    public void bind(UUID uuid) {
        this.uuid = uuid;
    }

    public synchronized void markLateJoin() {
        this.lateJoin = true;
    }

    public boolean isLateJoin() {
        return this.lateJoin;
    }

    // ================================================================ 封包進入點（Netty 執行緒）

    /**
     * @param play true = 遊戲階段；false = 設定階段（其他階段不會呼叫）
     */
    public synchronized void onOutbound(Object packet, Object protocolInfo, boolean play) {
        Nms nms = Nms.get();
        if (!play) {
            this.configuring = true;
            // 伺服器資源包（server.properties 的 resource-pack）通常在設定階段送出
            try {
                switch (nms.packets.info(packet.getClass()).op()) {
                    case PACK_PUSH -> this.resourcePacks.put(nms.fields.packPushId(packet), packet);
                    case PACK_POP -> popPack(nms.fields.packPopId(packet));
                    default -> {
                    }
                }
            } catch (Throwable ignored) {
            }
            return;
        }
        if (this.playCodec == null) {
            this.playCodec = nms.codecOf(protocolInfo);
        }
        handle(nms, packet);
    }

    private void popPack(Optional<?> id) {
        if (id.isEmpty()) {
            this.resourcePacks.clear();
        } else {
            this.resourcePacks.remove((UUID) id.get());
        }
    }

    private void handle(Nms nms, Object packet) {
        PacketClasses.Info info = nms.packets.info(packet.getClass());
        if (info.op() == PacketClasses.Op.BUNDLE) {
            for (Object sub : nms.fields.subPackets(packet)) {
                handle(nms, sub);
            }
            return;
        }
        if (info.op() != PacketClasses.Op.NONE) {
            try {
                update(nms, info.op(), packet);
            } catch (Throwable t) {
                if (!this.warned) {
                    this.warned = true;
                    Log.warn("state-error", "type", packet.getClass().getSimpleName(), "error", Ref.rootMessage(t));
                }
            }
        }
        Recorder r = this.recorder;
        if (r != null) {
            r.capture(packet, info, this.playCodec);
        }
    }

    /** 實體位置有變：下一次寫入 tick 時記錄。 */
    private void moved(EntityState e) {
        if (!e.moved) {
            e.moved = true;
            this.moved.add(e);
        }
    }

    private void update(Nms nms, PacketClasses.Op op, Object pk) {
        PacketFields f = nms.fields;
        switch (op) {
            case MOVE -> {
                EntityState e = this.entities.get(f.moveId(pk));
                if (e != null) {
                    e.onGround = f.applyMove(pk, e.pos);
                    moved(e);
                }
            }
            case ROTATE_HEAD -> {
                EntityState e = this.entities.get(f.headId(pk));
                if (e != null) {
                    e.pos[5] = f.headRot(pk);
                    moved(e);
                }
            }
            case POSITION_SYNC -> {
                EntityState e = this.entities.get(f.syncId(pk));
                if (e != null) {
                    double[] s = f.syncPosition(pk);
                    System.arraycopy(s, 0, e.pos, 0, 5);
                    e.onGround = f.syncOnGround(pk);
                    moved(e);
                }
            }
            case MOTION -> {
                EntityState e = this.entities.get(f.motionId(pk));
                if (e != null) {
                    e.motion = pk;
                }
            }
            case ENTITY_DATA -> {
                EntityState e = this.entities.get(f.dataEntity(pk));
                if (e != null) {
                    for (Object v : f.dataItems(pk)) {
                        e.data.put(f.dataValueId(v), v);
                    }
                }
            }
            case TELEPORT -> {
                EntityState e = this.entities.get(f.teleportId(pk));
                if (e != null) {
                    f.applyTeleport(pk, e.pos);
                    e.pos[5] = e.pos[3];
                    e.onGround = f.teleportOnGround(pk);
                    moved(e);
                }
            }
            case ADD_ENTITY -> {
                EntityState e = new EntityState(f.addId(pk), pk, f.addPosition(pk));
                this.entities.put(e.id, e);
            }
            case REMOVE_ENTITIES -> {
                for (int id : f.removeIds(pk)) {
                    EntityState e = this.entities.remove(id);
                    if (e != null) {
                        e.removed = true;
                    }
                }
            }
            case EQUIPMENT -> {
                EntityState e = this.entities.get(f.equipEntity(pk));
                if (e != null) {
                    for (Object[] si : f.equipSlots(pk)) {
                        e.equipment.put(si[0], si[1]);
                    }
                }
            }
            case ATTRIBUTES -> {
                EntityState e = this.entities.get(f.attributesEntity(pk));
                if (e != null) {
                    // 相同屬性組合的新封包取代舊的
                    Object key = f.attributeKeys(pk);
                    e.attributes.remove(key);
                    e.attributes.put(key, pk);
                }
            }
            case PASSENGERS -> {
                EntityState e = this.entities.get(f.passengersVehicle(pk));
                if (e != null) {
                    e.passengers = pk;
                }
            }
            case LINK -> {
                EntityState e = this.entities.get(f.linkSource(pk));
                if (e != null) {
                    e.link = pk;
                }
            }
            case CHUNK -> this.chunks.add(f.chunkKey(pk));
            case FORGET_CHUNK -> {
                long key = f.forgetKey(pk);
                this.chunks.remove(key);
                Recorder r = this.recorder;
                if (r != null) {
                    r.forgetChunk(key);
                }
            }
            case LOGIN -> {
                this.loginPacket = pk;
                this.selfId = f.loginPlayerId(pk);
                this.configuring = false;
                resetAll();
                this.spawnInfo = Ref.component(pk, "commonPlayerSpawnInfo");
                this.dimension = nms.resourceKeyId(f.spawnInfoDimension(this.spawnInfo));
            }
            case RESPAWN -> {
                this.spawnInfo = f.respawnSpawnInfo(pk);
                String dim = nms.resourceKeyId(f.spawnInfoDimension(this.spawnInfo));
                if (!dim.equals(this.dimension)) {
                    this.chunks.clear();
                    clearEntities();
                    this.maps.clear();
                    Recorder r = this.recorder;
                    if (r != null) {
                        r.forgetAllChunks();
                    }
                }
                this.dimension = dim;
            }
            case START_CONFIGURATION -> this.configuring = true;
            case BOSS -> {
                UUID id = f.bossId(pk);
                if (f.isBossRemove(pk)) {
                    this.bossBars.remove(id);
                } else if (f.isBossAdd(pk)) {
                    LinkedHashMap<Class<?>, Object> ops = new LinkedHashMap<>();
                    ops.put(f.bossOperation(pk).getClass(), pk);
                    this.bossBars.put(id, ops);
                } else {
                    LinkedHashMap<Class<?>, Object> ops = this.bossBars.get(id);
                    if (ops != null) {
                        ops.put(f.bossOperation(pk).getClass(), pk);
                    }
                }
            }
            case TAB_LIST -> this.tabList = pk;
            case INFO_UPDATE -> {
                Set<?> actions = f.infoActions(pk);
                boolean add = false;
                for (Object a : actions) {
                    if (((Enum<?>) a).name().equals("ADD_PLAYER")) {
                        add = true;
                    }
                }
                for (Object entry : f.infoEntries(pk)) {
                    UUID id = f.entryProfileId(entry);
                    Object old = this.playerInfo.get(id);
                    if (add || old == null) {
                        this.playerInfo.put(id, entry);
                    } else {
                        this.playerInfo.put(id, f.mergeEntry(old, entry, actions));
                    }
                }
            }
            case INFO_REMOVE -> {
                for (Object id : f.infoRemoveIds(pk)) {
                    this.playerInfo.remove((UUID) id);
                }
            }
            case TEAM -> updateTeam(f, pk);
            case OBJECTIVE -> {
                String name = f.objectiveName(pk);
                int method = f.objectiveMethod(pk);
                if (method == 0) {
                    this.objectives.put(name, new Object[]{pk, null});
                } else if (method == 1) {
                    this.objectives.remove(name);
                    this.scores.remove(name);
                    this.displaySlots.values().removeIf(d -> name.equals(f.displayObjective(d)));
                } else {
                    Object[] o = this.objectives.get(name);
                    if (o != null) {
                        o[1] = pk;
                    }
                }
            }
            case DISPLAY_OBJECTIVE -> this.displaySlots.put(f.displaySlot(pk), pk);
            case SCORE -> this.scores.computeIfAbsent(f.scoreObjective(pk), k -> new LinkedHashMap<>()).put(f.scoreOwner(pk), pk);
            case RESET_SCORE -> {
                String obj = f.resetObjective(pk);
                String owner = f.resetOwner(pk);
                if (obj == null) {
                    for (LinkedHashMap<String, Object> m : this.scores.values()) {
                        m.remove(owner);
                    }
                } else {
                    LinkedHashMap<String, Object> m = this.scores.get(obj);
                    if (m != null) {
                        m.remove(owner);
                    }
                }
            }
            case TIME -> this.time = pk;
            case DIFFICULTY -> this.difficulty = pk;
            case DEFAULT_SPAWN -> this.spawnPosition = pk;
            case SERVER_DATA -> this.serverData = pk;
            case INIT_BORDER -> {
                this.initBorder = pk;
                this.borderOps.clear();
            }
            case BORDER -> {
                if (this.borderOps.size() > 64) {
                    this.borderOps.remove(0);
                }
                this.borderOps.add(pk);
            }
            case GAME_EVENT -> {
                String name = f.gameEventName(pk);
                if (name != null) {
                    if (name.equals("START_RAINING") || name.equals("STOP_RAINING")) {
                        name = "RAIN";
                    }
                    this.gameEvents.put(name, pk);
                }
            }
            case PACK_PUSH -> this.resourcePacks.put(f.packPushId(pk), pk);
            case PACK_POP -> popPack(f.packPopId(pk));
            case HEALTH -> this.health = pk;
            case EXPERIENCE -> this.experience = pk;
            case UPDATE_EFFECT -> {
                if (f.effectEntity(pk) == this.selfId) {
                    this.selfEffects.put(f.effectHolder(pk), pk);
                }
            }
            case REMOVE_EFFECT -> {
                if (f.removeEffectEntity(pk) == this.selfId) {
                    this.selfEffects.remove(f.removeEffectHolder(pk));
                }
            }
            case MAP -> updateMap(pk);
            default -> {
            }
        }
    }

    private void clearEntities() {
        for (EntityState e : this.entities.values()) {
            e.removed = true;
        }
        this.entities.clear();
    }

    /** 取出上次之後有移動的實體（需在 synchronized 區塊內呼叫，用完要 {@link #clearMoved()}）。 */
    public List<EntityState> movedEntities() {
        return this.moved;
    }

    public void clearMoved() {
        for (EntityState e : this.moved) {
            e.moved = false;
        }
        this.moved.clear();
    }

    private void updateTeam(PacketFields f, Object pk) {
        String name = f.teamName(pk);
        int method = f.teamMethod(pk);
        switch (method) {
            case 0 -> {
                TeamState t = new TeamState();
                t.parameters = f.teamParameters(pk);
                for (Object player : f.teamPlayers(pk)) {
                    t.members.add((String) player);
                }
                this.teams.put(name, t);
            }
            case 1 -> this.teams.remove(name);
            case 2 -> {
                TeamState t = this.teams.get(name);
                if (t != null) {
                    t.parameters = f.teamParameters(pk);
                }
            }
            case 3 -> {
                TeamState t = this.teams.get(name);
                if (t != null) {
                    for (Object player : f.teamPlayers(pk)) {
                        t.members.add((String) player);
                    }
                }
            }
            case 4 -> {
                TeamState t = this.teams.get(name);
                if (t != null) {
                    for (Object player : f.teamPlayers(pk)) {
                        t.members.remove((String) player);
                    }
                }
            }
            default -> {
            }
        }
    }

    private void updateMap(Object pk) {
        Object id = Ref.component(pk, "mapId");
        MapState m = this.maps.computeIfAbsent(id, k -> new MapState());
        m.scale = Ref.component(pk, "scale");
        m.locked = Ref.component(pk, "locked");
        Optional<?> decorations = (Optional<?>) Ref.component(pk, "decorations");
        if (decorations.isPresent()) {
            m.decorations = decorations;
        }
        Optional<?> patch = (Optional<?>) Ref.component(pk, "colorPatch");
        if (patch.isPresent()) {
            Object pt = patch.get();
            m.patchClass = pt.getClass();
            int sx = (int) Ref.component(pt, "startX");
            int sy = (int) Ref.component(pt, "startY");
            int w = (int) Ref.component(pt, "width");
            int h = (int) Ref.component(pt, "height");
            byte[] colors = (byte[]) Ref.component(pt, "mapColors");
            if (m.colors == null) {
                m.colors = new byte[128 * 128];
            }
            for (int dx = 0; dx < w; dx++) {
                for (int dy = 0; dy < h; dy++) {
                    int x = sx + dx;
                    int y = sy + dy;
                    if (x < 128 && y < 128) {
                        m.colors[x + y * 128] = colors[dx + dy * w];
                    }
                }
            }
        }
        m.packetClass = pk.getClass();
    }

    private void resetAll() {
        this.chunks.clear();
        clearEntities();
        Recorder r = this.recorder;
        if (r != null) {
            r.forgetAllChunks();
        }
        this.bossBars.clear();
        this.tabList = null;
        this.playerInfo.clear();
        this.objectives.clear();
        this.displaySlots.clear();
        this.scores.clear();
        this.teams.clear();
        this.selfEffects.clear();
        this.maps.clear();
        this.borderOps.clear();
        this.initBorder = null;
        this.gameEvents.clear();
        // 資源包不清除：設定階段送的資源包在進入遊戲後仍然有效
    }

    /** 插件中途載入時，用伺服器現況填入區塊與實體（需在 synchronized 區塊內呼叫）。 */
    public void seed(List<Long> chunkKeys, List<int[]> entityIds, Nms nms, Object level) {
        for (long k : chunkKeys) {
            this.chunks.add(k);
        }
        for (int[] id : entityIds) {
            if (!this.entities.containsKey(id[0])) {
                Object real = nms.entityById(level, id[0]);
                double[] pos = real == null ? new double[6]
                    : new double[]{nms.x(real), nms.y(real), nms.z(real), nms.yRot(real), nms.xRot(real), nms.headRot(real)};
                this.entities.put(id[0], new EntityState(id[0], null, pos));
            }
        }
    }

    // ================================================================ 錄製器連結

    public Recorder recorder() {
        return this.recorder;
    }

    /** 在持有鎖的情況下掛上錄製器：之後的封包都會送進錄製器，保證不會跟快照重複或遺漏。 */
    public synchronized void attach(Recorder recorder) {
        this.recorder = recorder;
        clearMoved();
    }

    public synchronized void detach(Recorder recorder) {
        if (this.recorder == recorder) {
            this.recorder = null;
        }
    }

    // ================================================================ 快照讀取（主執行緒，需在 synchronized 區塊內呼叫）

    public boolean isPlaying() {
        return this.playCodec != null && (this.loginPacket != null || this.lateJoin) && !this.configuring;
    }

    public Object playCodec() {
        return this.playCodec;
    }

    public Object loginPacket() {
        return this.loginPacket;
    }

    public int selfId() {
        return this.selfId;
    }

    public String dimension() {
        return this.dimension;
    }

    public long[] chunkKeys() {
        return this.chunks.toLongArray();
    }

    public List<EntityState> entityStates() {
        return new ArrayList<>(this.entities.values());
    }

    public boolean hasChunk(long key) {
        return this.chunks.contains(key);
    }

    /** 介面類封包（玩家列表、王者血條、計分板、環境）依建立快照所需的順序輸出。 */
    public List<Object> interfacePackets(Nms nms) {
        PacketFields f = nms.fields;
        List<Object> out = new ArrayList<>();
        if (!this.playerInfo.isEmpty()) {
            out.add(f.buildPlayerInfo(new ArrayList<>(this.playerInfo.values())));
        }
        if (this.tabList != null) {
            out.add(this.tabList);
        }
        for (LinkedHashMap<Class<?>, Object> ops : this.bossBars.values()) {
            out.addAll(ops.values());
        }
        for (Map.Entry<String, TeamState> e : this.teams.entrySet()) {
            out.add(f.buildTeamAdd(e.getKey(), e.getValue().parameters, e.getValue().members));
        }
        for (Object[] o : this.objectives.values()) {
            out.add(o[0]);
            if (o[1] != null) {
                out.add(o[1]);
            }
        }
        out.addAll(this.displaySlots.values());
        for (Map.Entry<String, LinkedHashMap<String, Object>> e : this.scores.entrySet()) {
            if (this.objectives.containsKey(e.getKey())) {
                out.addAll(e.getValue().values());
            }
        }
        return out;
    }

    public List<Object> environmentPackets() {
        List<Object> out = new ArrayList<>();
        if (this.serverData != null) {
            out.add(this.serverData);
        }
        if (this.difficulty != null) {
            out.add(this.difficulty);
        }
        if (this.initBorder != null) {
            out.add(this.initBorder);
            out.addAll(this.borderOps);
        }
        if (this.time != null) {
            out.add(this.time);
        }
        if (this.spawnPosition != null) {
            out.add(this.spawnPosition);
        }
        out.addAll(this.gameEvents.values());
        return out;
    }

    public List<Object> resourcePackPackets() {
        return new ArrayList<>(this.resourcePacks.values());
    }

    public List<Object> selfStatusPackets() {
        List<Object> out = new ArrayList<>();
        if (this.health != null) {
            out.add(this.health);
        }
        if (this.experience != null) {
            out.add(this.experience);
        }
        out.addAll(this.selfEffects.values());
        return out;
    }

    public List<Object> mapPackets() {
        List<Object> out = new ArrayList<>();
        for (Map.Entry<Object, MapState> e : this.maps.entrySet()) {
            MapState m = e.getValue();
            try {
                Map<String, Object> values = new HashMap<>();
                values.put("mapId", e.getKey());
                values.put("scale", m.scale);
                values.put("locked", m.locked);
                values.put("decorations", m.decorations == null ? Optional.empty() : m.decorations);
                if (m.colors != null && m.patchClass != null) {
                    Map<String, Object> patch = new HashMap<>();
                    patch.put("startX", 0);
                    patch.put("startY", 0);
                    patch.put("width", 128);
                    patch.put("height", 128);
                    patch.put("mapColors", m.colors.clone());
                    values.put("colorPatch", Optional.of(Ref.buildRecord(m.patchClass, patch)));
                } else {
                    values.put("colorPatch", Optional.empty());
                }
                out.add(Ref.buildRecord(m.packetClass, values));
            } catch (Throwable ignored) {
                // 地圖資料只是輔助，失敗就略過
            }
        }
        return out;
    }

    // ================================================================ 內部資料

    /** 客戶端看得到的一個實體。 */
    public static final class EntityState {
        public final int id;
        public final Object addPacket;
        /** {x, y, z, yRot, xRot, headRot} */
        public final double[] pos;
        public boolean onGround;
        boolean moved;
        public final LinkedHashMap<Integer, Object> data = new LinkedHashMap<>();
        public final LinkedHashMap<Object, Object> equipment = new LinkedHashMap<>();
        public final LinkedHashMap<Object, Object> attributes = new LinkedHashMap<>();
        public Object passengers;
        public Object motion;
        public Object link;
        boolean removed;

        public boolean isRemoved() {
            return this.removed;
        }

        EntityState(int id, Object addPacket, double[] pos) {
            this.id = id;
            this.addPacket = addPacket;
            this.pos = pos;
        }

        public List<Object[]> equipmentList() {
            List<Object[]> out = new ArrayList<>();
            for (Map.Entry<Object, Object> e : this.equipment.entrySet()) {
                out.add(new Object[]{e.getKey(), e.getValue()});
            }
            return out;
        }

        public Collection<Object> dataValues() {
            return new ArrayList<>(this.data.values());
        }
    }

    private static final class TeamState {
        Optional<?> parameters = Optional.empty();
        final LinkedHashSet<String> members = new LinkedHashSet<>();
    }

    private static final class MapState {
        Object scale;
        Object locked;
        Optional<?> decorations;
        byte[] colors;
        Class<?> patchClass;
        Class<?> packetClass;
    }
}
