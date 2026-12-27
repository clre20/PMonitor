package clre20.pMonitor.util;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import java.util.concurrent.TimeUnit;

/**
 * 排程的集中處。只用 Paper 的新排程 API：在 Paper 上就是主執行緒，
 * 在分區多執行緒的核心（Folia、Foliage）上則是玩家所在的區域，所以不會擋到其他區域。
 */
public final class Tasks {

    private Tasks() {
    }

    /** 背景執行緒。 */
    public static void async(Plugin plugin, Runnable run) {
        if (plugin.isEnabled()) {
            Bukkit.getAsyncScheduler().runNow(plugin, t -> run.run());
        }
    }

    /** 全域執行緒（不屬於任何玩家的工作）。 */
    public static void global(Plugin plugin, Runnable run) {
        if (plugin.isEnabled()) {
            Bukkit.getGlobalRegionScheduler().execute(plugin, run);
        }
    }

    public static void globalTimer(Plugin plugin, Runnable run, long delayTicks, long periodTicks) {
        Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, t -> run.run(), delayTicks, periodTicks);
    }

    /** 下一個 tick 在玩家所在的執行緒執行；玩家已離線就不執行。 */
    public static void player(Plugin plugin, Player player, Runnable run) {
        if (plugin.isEnabled()) {
            player.getScheduler().run(plugin, t -> run.run(), null);
        }
    }

    public static ScheduledTask playerLater(Plugin plugin, Player player, Runnable run, long delayTicks) {
        return player.getScheduler().runDelayed(plugin, t -> run.run(), null, Math.max(1, delayTicks));
    }

    public static ScheduledTask playerTimer(Plugin plugin, Player player, Runnable run, Runnable retired) {
        return player.getScheduler().runAtFixedRate(plugin, t -> run.run(), retired, 1L, 1L);
    }

    /** 現在這條執行緒能不能直接存取這位玩家。 */
    public static boolean owns(Player player) {
        return Bukkit.isOwnedByCurrentRegion(player);
    }

    /** 能直接存取就立刻執行，否則排到玩家所在的執行緒。 */
    public static void onPlayer(Plugin plugin, Player player, Runnable run) {
        if (owns(player)) {
            run.run();
        } else {
            player(plugin, player, run);
        }
    }

    public static void asyncTimer(Plugin plugin, Runnable run, long delay, long period, TimeUnit unit) {
        Bukkit.getAsyncScheduler().runAtFixedRate(plugin, t -> run.run(), delay, period, unit);
    }
}
