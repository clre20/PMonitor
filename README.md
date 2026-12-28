# PMonitor

PMonitor 在伺服器端錄下指定玩家收到的所有畫面資料，存成 [Flashback](https://modrinth.com/mod/flashback) 的回放檔。被錄的玩家不需要安裝任何東西，也不會察覺（預設不通知）。管理員把檔案放進自己電腦的 Flashback，就能用自由鏡頭從任何角度查看、慢動作播放，或直接輸出影片。

適合用來調查作弊、還原糾紛現場、錄製活動或宣傳影片。

> **版本檢查提示**：若伺服器有安裝 [HttpHub](https://github.com/clre20/HttpHub)，本插件自動由 HttpHub 集中處理版本檢查與管理員登入通知，避免各插件自開連線與背景執行緒。

## 功能特色

**完整的回放**
- 玩家動作、手持物品與裝備、挖掘裂痕、方塊變化、聊天、生物、盔甲座與名牌、天氣與時間、標題、王者血條、計分板、Tab 列表、藥水效果、地圖畫
- 死亡重生、切換維度、跨世界傳送（支援 Multiverse 等多世界插件）都不會中斷
- 每 5 分鐘自動建立快照，Flashback 可以快速跳到任何時間點
- 玩家傳送或換世界時，時間軸會自動加上標記，點一下就跳到玩家的新位置

**隨時開始錄製**
- 玩家已經在線上也能立即開始，不需要重新進服
- 離線玩家可以設定「下次進服錄製」（只錄一次）或「每次進服自動錄製」
- 也可以一次開啟「全部自動錄製」：所有玩家進服就錄、離線存檔，不必一個一個設定
- 多位玩家可以同時錄製，各自產生獨立的檔案

**箱子介面**
- `/cpm` 開啟管理介面：玩家列表（含離線玩家，線上排前面）、搜尋、篩選
- 點選玩家即可開始／停止錄製、設定自動錄製、查看該玩家的錄製檔
- 錄製檔列表依時間排序，顯示長度、大小、版本、狀態，可在介面中刪除
- 只接受左鍵，防止誤觸與物品被拿走；Esc 回上一層

**安全存檔**
- 單一檔案超過 2 小時或 1 GB 自動切成新檔，錄製不中斷
- 正常關服時會等所有錄製存檔完成才關閉伺服器
- 當機或強制終止後，下次啟動自動修復未完成的錄製（通常只遺失最後約 1 秒）

**容量管理**
- 兩段式容量上限：超過提醒值（預設 5 GB）通知 OP 等級 2 以上的管理員並照常錄製；超過強停值（預設 10 GB）時所有錄製正確存檔後停止
- 刪除舊檔讓容量降回上限以下後，自動恢復錄製原本被停止的玩家
- 長時間自動錄製可以改成 `storage.when-full: delete-oldest`：容量滿時從最舊的錄製檔開始刪除，不停止錄製
- 超過保留天數（預設 30 天）的錄製檔自動刪除

**效能**
- 實測 30 人同時錄製：主執行緒約 0.1% 核心，寫檔執行緒約 7% 核心
- 位置與方塊變化直接取自伺服器送出的封包，不在主執行緒掃描實體或區塊
- 每 5 分鐘的快照沿用已錄到的區塊，不會重新產生，換段時沒有明顯卡頓
- Tab 列表的頁首頁尾每秒最多記錄一次（取最新內容）
- 所有錄製共用 1～2 條低優先權的寫檔執行緒，邊錄邊壓縮；磁碟來不及寫時會暫停錄製，不會拖慢伺服器或吃光記憶體
- `/cpm perf` 或主介面隨時查看目前花費

**相容性**
- 支援 Folia 與 [Foliage](https://github.com/clre20/Foliage) 等區域多執行緒核心
- 已測試 ViaVersion/ViaBackwards、Geyser/Floodgate（基岩版玩家）、Velocity、Multiverse-Core、PacketEvents 與 Paper 反礦透
- 不需要任何前置插件，下載功能需要另外安裝 [HttpHub](https://github.com/clre20/HttpHub)（所有插件共用一個 HTTP 端口）

**其他**
- 下載連結（預設關閉）：透過 HttpHub 的端口提供 `/pmonitor/d/...` 下載網址，只發給有權限的管理員，預設 10 分鐘內有效
- 啟動時在背景檢查 GitHub 新版本，`/cpm version` 隨時查看；有新版時管理員登入 3 秒後收到提醒（只提示，不自動下載）
- 所有訊息、介面文字、主控台文字都在 `messages.yml`；設定檔缺少的項目會在啟動與重載時自動補上，保留原本的值

## 指令與權限

主指令 `/pmonitor`，縮寫 `/cpm`。所有權限預設只有 OP 擁有。

| 指令 | 說明 | 權限 |
|---|---|---|
| `/cpm` | 開啟管理介面 | `pmonitor.use` |
| `/cpm help` | 指令說明 | `pmonitor.help` |
| `/cpm version` | 版本與檢查更新 | `pmonitor.version` |
| `/cpm start <玩家>` | 開始錄製；玩家離線時改為下次進服錄製 | `pmonitor.start` |
| `/cpm stop <玩家\|all>` | 停止錄製並存檔；沒在錄時取消待命或關閉自動錄製；`all` = 停止目前全部錄製 | `pmonitor.stop` |
| `/cpm auto <玩家\|all> [on\|off]` | 切換每次進服自動錄製；`all` = 所有玩家 | `pmonitor.auto` |
| `/cpm perf` | 錄製花費的效能 | `pmonitor.status` |
| `/cpm status` | 錄製中與待命的玩家、目前容量 | `pmonitor.status` |
| `/cpm list [玩家]` | 錄製檔列表 | `pmonitor.list` |
| `/cpm download <檔名>` | 取得下載連結（需開啟下載並安裝 HttpHub） | `pmonitor.download` |
| `/cpm delete <檔名>` | 刪除錄製檔（玩家需在 30 秒內再輸入一次確認） | `pmonitor.delete` |
| `/cpm reload` | 重新載入設定 | `pmonitor.reload` |

| 其他權限 | 說明 |
|---|---|
| `pmonitor.admin` | 以上全部權限 |
| `pmonitor.status` | 同時接收錄製相關通知（開始失敗、自動分段等） |
| `pmonitor.version` | 有新版本時，登入 3 秒後收到提醒 |

## 使用方式

**錄製一位玩家**
1. 輸入 `/cpm`，點選玩家的頭顱
2. 點「開始錄製」，要結束時再點一次「停止錄製」
3. 錄製檔存在 `plugins/PMonitor/recordings/<玩家 UUID>/<玩家>_<日期時間>.zip`

**持續監看可疑玩家**
1. `/cpm` → 點選玩家 → 開啟「每次進服自動錄製」
2. 之後該玩家每次上線都會自動錄製，離線時自動存檔

**所有玩家都自動錄製**
1. `/cpm` → 點「全部自動錄製」（或 `/cpm auto all on`），目前在線的玩家也會立即開始錄
2. 依硬碟空間調整 `storage.stop-size-gb`，並把 `storage.when-full` 設為 `delete-oldest`

**用 Flashback 觀看並輸出 mp4**
1. 在電腦上安裝 [Fabric](https://fabricmc.net/use/installer/)，**Minecraft 版本要和伺服器相同**
2. 把 [Flashback](https://modrinth.com/mod/flashback) 和 [Fabric API](https://modrinth.com/mod/fabric-api) 放進 `.minecraft/mods/`
3. 把錄製檔（`.zip`，不用解壓縮）放進 `.minecraft/flashback/replays/`
4. 啟動遊戲 → 標題畫面的 Flashback 按鈕 → 選擇回放
5. 自由飛行、調整速度、設定鏡頭關鍵幀，用 Flashback 的匯出功能輸出 mp4

## 設定（config.yml）

| 設定 | 預設 | 說明 |
|---|---|---|
| `recording.notify-player` | `false` | 開始／停止錄製時是否通知被錄的玩家 |
| `recording.max-duration-minutes` | `120` | 單檔最長時間，超過自動切檔 |
| `recording.max-file-size-mb` | `1024` | 單檔最大容量（未壓縮），超過自動切檔 |
| `recording.auto-record-all` | `false` | 所有玩家每次進服都自動錄製 |
| `storage.warn-size-gb` | `5` | 總容量提醒值 |
| `storage.stop-size-gb` | `10` | 總容量上限 |
| `storage.when-full` | `stop` | 到達上限時：`stop` 停止錄製，`delete-oldest` 刪除最舊的錄製檔並繼續錄 |
| `storage.retention-days` | `30` | 保留天數 |
| `storage.warn-op-level` | `2` | 收到容量提醒的 OP 等級 |
| `performance.writer-threads` | `0` | 寫檔執行緒數（所有錄製共用），0 = 自動，最多 4 |
| `performance.compression-level` | `3` | 壓縮等級 1～9，越高檔案越小、寫檔執行緒越忙 |
| `download.enabled` | `false` | 是否開啟下載連結（需要 HttpHub） |
| `download.link-expire-minutes` | `10` | 下載連結有效時間 |
| `update-checker.check-on-startup` | `true` | 啟動時檢查更新 |
| `update-checker.notify-on-join` | `true` | 有新版時提醒登入的管理員 |
| `chat-input.timeout` | `60` | 聊天室輸入的等待秒數 |
| `chat-input.cancel-word` | `取消` | 輸入這個字取消 |
| `sounds.*` | | 介面音效開關與點擊、成功、失敗音效 |

容量、時間類的數值設 `0` 代表不限制。修改後執行 `/cpm reload`。

## 需求與注意事項

- Paper 1.21.11（Java 21 以上）或 Paper 26.1～26.3（Java 25）
- 回放檔需用與伺服器**相同 Minecraft 版本**的 Flashback 開啟
- 錄製檔一般約每人每分鐘 0.6～2 MB，不斷傳送、飛行探索新區塊時可達 4 MB；錄製中就已壓縮，不需要額外的暫存空間
- 被錄玩家自己的腳步聲、吃東西等音效不會出現在回放中（伺服器不會送給本人）
- 伺服器 TPS 低於 20 時，回放長度會比實際時間短
- 基岩版玩家在回放中顯示預設皮膚
- Flashback 的自由鏡頭不會跟著同世界的傳送（例如 RTP、回家），看起來像玩家消失了，其實內容都有錄到。要全程跟著玩家，請在上方選單「玩家列表」按「旁觀」；只想過去看，點時間軸上的紫色傳送標記。玩家列表找不到基岩版玩家時，勾選「包含 NPC」

---

# PMonitor
PMonitor records, on the server side, everything a chosen player receives and saves it as a [Flashback](https://modrinth.com/mod/flashback) replay. The recorded player needs nothing installed and is not notified by default. Drop the file into Flashback on your own PC to watch from any angle with a free camera, play in slow motion, or export a video.

Great for investigating cheaters, reconstructing disputes, and capturing events or trailers.

> The in-game interface and messages are in Traditional Chinese. Every message can be translated in `messages.yml`.

> **Update Checker**: When [HttpHub](https://github.com/clre20/HttpHub) is installed, update checks and admin join notices are handled centrally by HttpHub, so each plugin doesn't open its own connections and background threads.

## Features

**Complete replays**
- Player movement, held items and armor, block-breaking progress, block changes, chat, mobs, armor stands and name tags, weather and time, titles, boss bars, scoreboards, tab list, potion effects, maps
- Survives death and respawn, dimension changes and cross-world teleports (works with Multiverse and similar plugins)
- A snapshot every 5 minutes lets Flashback jump to any point quickly
- Teleports and world changes are marked on the timeline; click a marker to jump to the player's new position

**Start any time**
- Start recording a player who is already online, no rejoin needed
- For offline players: "record next join" (once) or "auto-record every join"
- Or turn on "auto-record everyone": every player is recorded from join to quit without setting them up one by one
- Record several players at once, each to its own file

**Chest GUI**
- `/cpm` opens the manager: player list including offline players, search and filter
- Click a player to start/stop recording, toggle auto-record, or browse their recordings
- Recordings are listed by time with length, size, version and status, and can be deleted from the GUI
- Left-click only to prevent misclicks and item theft; Esc goes back

**Safe saving**
- Files longer than 2 hours or larger than 1 GB are split automatically without interrupting the recording
- On a normal shutdown the server waits until every recording is saved
- After a crash or forced kill, unfinished recordings are repaired on the next start (usually losing only the last second)

**Storage management**
- Two-tier limit: above the warning size (default 5 GB) OPs of level 2+ are notified and recording continues; above the stop size (default 10 GB) all recordings are saved properly and stopped
- Once old files are deleted and usage drops below the limit, the stopped players are recorded again automatically
- For long-term automatic recording set `storage.when-full: delete-oldest`: the oldest recordings are deleted when the limit is reached and recording goes on
- Recordings older than the retention period (default 30 days) are deleted automatically

**Performance**
- Measured with 30 players recorded at once: about 0.1% of a core on the main thread, about 7% of a core for writing
- Positions and block changes come straight from the packets the server sends; entities and chunks are never scanned on the main thread
- The snapshot every 5 minutes reuses chunks that are already recorded, so there is no noticeable spike
- The tab list header and footer are recorded at most once per second (latest content)
- All recordings share 1–2 low-priority writer threads and are compressed while recording; if the disk can't keep up, recording pauses instead of slowing the server or filling memory
- `/cpm perf` or the main menu shows the current cost at any time

**Compatibility**
- Supports Folia and other regionised servers such as [Foliage](https://github.com/clre20/Foliage)
- Tested with ViaVersion/ViaBackwards, Geyser/Floodgate (Bedrock players), Velocity, Multiverse-Core, PacketEvents and Paper anti-xray
- No dependencies; downloads require [HttpHub](https://github.com/clre20/HttpHub) (one shared HTTP port for all plugins)

**More**
- Download links (off by default): served on HttpHub's port at `/pmonitor/d/...`, issued only to admins, valid for 10 minutes by default
- Checks GitHub for new versions in the background on startup; `/cpm version` any time; admins get a reminder 3 seconds after joining when an update exists (notification only)
- All messages, GUI text and console text live in `messages.yml`; missing config keys are filled in on startup and reload, keeping your values

## Commands & Permissions

Main command `/pmonitor`, alias `/cpm`. All permissions default to OP only.

| Command | Description | Permission |
|---|---|---|
| `/cpm` | Open the manager GUI | `pmonitor.use` |
| `/cpm help` | Command list | `pmonitor.help` |
| `/cpm version` | Version and update check | `pmonitor.version` |
| `/cpm start <player>` | Start recording; for offline players, record on next join | `pmonitor.start` |
| `/cpm stop <player\|all>` | Stop and save; if not recording, cancel the pending or auto recording; `all` = stop every current recording | `pmonitor.stop` |
| `/cpm auto <player\|all> [on\|off]` | Toggle auto-record on every join; `all` = every player | `pmonitor.auto` |
| `/cpm perf` | Performance cost of recording | `pmonitor.status` |
| `/cpm status` | Players being recorded or pending, current storage usage | `pmonitor.status` |
| `/cpm list [player]` | List recordings | `pmonitor.list` |
| `/cpm download <file>` | Get a download link (downloads enabled + HttpHub installed) | `pmonitor.download` |
| `/cpm delete <file>` | Delete a recording (players must repeat the command within 30 s to confirm) | `pmonitor.delete` |
| `/cpm reload` | Reload config | `pmonitor.reload` |

| Other permissions | Description |
|---|---|
| `pmonitor.admin` | All of the above |
| `pmonitor.status` | Also receive recording notifications (start failures, auto-split, etc.) |
| `pmonitor.version` | Get an update reminder 3 seconds after joining |

## How to use

**Record a player**
1. Run `/cpm` and click the player's head
2. Click "Start recording"; click again to stop
3. Recordings are saved to `plugins/PMonitor/recordings/<player UUID>/<player>_<date-time>.zip`

**Keep watching a suspicious player**
1. `/cpm` → click the player → turn on "Auto-record every join"
2. The player is recorded every time they join and the file is saved when they leave

**Record everyone automatically**
1. `/cpm` → click "auto-record everyone" (or `/cpm auto all on`); players already online start recording immediately
2. Set `storage.stop-size-gb` to fit your disk and `storage.when-full` to `delete-oldest`

**Watch in Flashback and export mp4**
1. Install [Fabric](https://fabricmc.net/use/installer/) on your PC — **same Minecraft version as the server**
2. Put [Flashback](https://modrinth.com/mod/flashback) and [Fabric API](https://modrinth.com/mod/fabric-api) in `.minecraft/mods/`
3. Put the recording (`.zip`, no need to extract) in `.minecraft/flashback/replays/`
4. Launch the game → Flashback button on the title screen → pick the replay
5. Fly around, change speed, set camera keyframes and export mp4 with Flashback

## Configuration

| Key | Default | Description |
|---|---|---|
| `recording.notify-player` | `false` | Notify the recorded player on start/stop |
| `recording.max-duration-minutes` | `120` | Max length per file before splitting |
| `recording.max-file-size-mb` | `1024` | Max uncompressed size per file before splitting |
| `recording.auto-record-all` | `false` | Record every player on every join |
| `storage.warn-size-gb` | `5` | Total storage warning size |
| `storage.stop-size-gb` | `10` | Total storage limit |
| `storage.when-full` | `stop` | At the limit: `stop` recording, or `delete-oldest` recordings and keep recording |
| `storage.retention-days` | `30` | Days to keep recordings |
| `storage.warn-op-level` | `2` | OP level that receives storage warnings |
| `performance.writer-threads` | `0` | Writer threads shared by all recordings, 0 = automatic, max 4 |
| `performance.compression-level` | `3` | Compression 1–9; higher means smaller files and busier writer threads |
| `download.enabled` | `false` | Enable download links (requires HttpHub) |
| `download.link-expire-minutes` | `10` | How long a download link stays valid |
| `update-checker.check-on-startup` | `true` | Check for updates on startup |
| `update-checker.notify-on-join` | `true` | Remind admins on join when an update exists |
| `chat-input.timeout` | `60` | Seconds to wait for chat input |
| `chat-input.cancel-word` | `取消` | Word that cancels chat input |
| `sounds.*` | | GUI sounds on/off and the click, success and fail sounds |

`0` means unlimited for size and time limits. Run `/cpm reload` after editing.

## Requirements & notes

- Paper 1.21.11 (Java 21+) or Paper 26.1–26.3 (Java 25)
- Open replays with Flashback on the **same Minecraft version** as the server
- Recordings are typically 0.6–2 MB per player per minute, up to 4 MB while constantly teleporting or flying through new terrain; they are compressed while recording, so no extra temporary space is needed
- The recorded player's own footsteps and eating sounds are not in the replay (the server never sends them to that player)
- If the server runs below 20 TPS, the replay is shorter than real time
- Bedrock players appear with the default skin in replays
- Flashback's free camera does not follow same-world teleports (e.g. RTP, /home), so the player seems to vanish although everything is recorded. To stay with the player, press "Spectate" in Flashback's "Player List"; to just go there, click the purple teleport marker on the timeline. If a Bedrock player is missing from the list, tick "Include NPCs"
