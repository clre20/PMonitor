package clre20.pMonitor.ui;

import clre20.pMonitor.util.Log;
import clre20.pMonitor.util.Tasks;
import clre20.pMonitor.PMonitor;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 介面事件：一律取消物品移動，只處理左鍵；Esc 關閉時回到上一層。 */
public final class Menus implements Listener {

    private final PMonitor plugin;
    /** 正開著介面的玩家（關閉後最晚 1 秒、離線時立刻移除）。 */
    private final Set<UUID> viewers = ConcurrentHashMap.newKeySet();

    public Menus(PMonitor plugin) {
        this.plugin = plugin;
    }

    public void openMain(Player player) {
        new MainMenu(this.plugin, player).open();
    }

    public void sound(Player player, Sound sound) {
        if (this.plugin.config().soundsEnabled && sound != null) {
            player.playSound(player.getLocation(), sound, 0.6f, 1.0f);
        }
    }

    /** 每秒重畫開著的介面（更新錄製時間、頭顱外觀等）。 */
    public void refreshOpen() {
        for (UUID id : this.viewers) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) {
                this.viewers.remove(id);
                continue;
            }
            Tasks.player(this.plugin, p, () -> {
                if (p.getOpenInventory().getTopInventory().getHolder(false) instanceof Menu menu) {
                    try {
                        menu.render();
                    } catch (Throwable t) {
                        Log.warn("gui-error", "error", String.valueOf(t));
                    }
                } else {
                    this.viewers.remove(id);
                }
            });
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent event) {
        if (event.getInventory().getHolder(false) instanceof Menu && event.getPlayer() instanceof Player p) {
            this.viewers.add(p.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        this.viewers.remove(event.getPlayer().getUniqueId());
    }

    public void closeAll() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getOpenInventory().getTopInventory().getHolder(false) instanceof Menu) {
                p.closeInventory();
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onClick(InventoryClickEvent event) {
        Inventory top = event.getView().getTopInventory();
        if (!(top.getHolder(false) instanceof Menu menu)) {
            return;
        }
        // 任何點擊都不能拿走或放入物品
        event.setCancelled(true);
        if (event.getClick() != ClickType.LEFT) {
            return;
        }
        if (event.getClickedInventory() != top) {
            return;
        }
        int slot = event.getRawSlot();
        if (slot < 0 || slot >= top.getSize()) {
            return;
        }
        if (!(event.getWhoClicked() instanceof Player p)) {
            return;
        }
        Tasks.player(this.plugin, p, () -> {
            if (p.getOpenInventory().getTopInventory() == top) {
                try {
                    menu.click(slot);
                } catch (Throwable t) {
                    Log.warn("gui-error", "error", String.valueOf(t));
                }
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof Menu) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (!(event.getInventory().getHolder(false) instanceof Menu menu)) {
            return;
        }
        if (event.getReason() != InventoryCloseEvent.Reason.PLAYER) {
            return;
        }
        Player player = (Player) event.getPlayer();
        if (menu.parent() == null || this.plugin.chatInput().isWaiting(player)) {
            return;
        }
        // Esc = 回上一層
        Tasks.player(this.plugin, player, () -> {
            if (player.isOnline() && !(player.getOpenInventory().getTopInventory().getHolder(false) instanceof Menu)) {
                menu.parent().open();
            }
        });
    }
}
