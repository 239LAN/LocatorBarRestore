/*
 * LocatorBarRestore - 在 Folia 上恢复定位条（Locator Bar）
 * Copyright (C) 2026 239LAN_
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.locatorbar.folia;

import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Team;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * 在 Folia 1.21.6 – 26.3 上恢复定位条（Locator Bar）。
 *
 * Folia 摘掉了原版的 ServerWaypointManager（区域线程模型下不是线程安全的），
 * 所以 /gamerule locatorBar 直接不存在，waypoint_transmit_range 也不生效。
 * 但客户端渲染完全由 waypoint 包驱动，本插件绕过服务端管理器直接给每个观察者
 * 发 ClientboundTrackedWaypointPacket，定位条就回来了。
 *
 * Folia 线程模型来约束：
 *   - 每个玩家一个自己的区域任务，只读写自己的实体状态；
 *   - 别人的坐标通过 ConcurrentHashMap 快照交换，绝不跨区域读实体；
 *   - 每个 viewer 只给自己发包，绝不从 A 的区域线程给 B 发包。
 */
public final class LocatorBarPlugin extends JavaPlugin implements Listener {

    /**
     * 原版会隐藏定位条标记的头部装备。
     * 对应 waypoint_transmit_range_hide 修改器：南瓜与各类头颅。
     */
    private static final Set<Material> HIDING_HEADS = EnumSet.of(
            Material.CARVED_PUMPKIN,
            Material.SKELETON_SKULL,
            Material.WITHER_SKELETON_SKULL,
            Material.PLAYER_HEAD,
            Material.ZOMBIE_HEAD,
            Material.CREEPER_HEAD,
            Material.DRAGON_HEAD,
            Material.PIGLIN_HEAD);

    /** 每个玩家在自己的线程上写的坐标快照；at 为写入时刻（nanoTime），用于识别停更的条目 */
    private record Snapshot(UUID world, int x, int y, int z, Integer teamColor,
                            boolean sneaking, boolean invisible, boolean spectator,
                            boolean hidingHead, long at) {}

    /** 已经发给某个 viewer 的某个目标，用来算差量；color 参与比较，队伍色变化也能刷新 */
    private record Sent(int x, int y, int z, int color) {}

    private static final class ViewerState {
        /** 区域线程写、命令线程读，使用并发容器 */
        final Map<UUID, Sent> sent = new ConcurrentHashMap<>();
        /** 需要先撤掉客户端上全部标记再重建：配置重载、重生、换维度都会置位 */
        volatile boolean resync;
        /** 上一轮 tick 时所在的维度；用于兜住未触发事件的换维度 */
        UUID lastWorld;
    }

    private final Map<UUID, Snapshot> index = new ConcurrentHashMap<>();
    private final Map<UUID, ViewerState> viewers = new ConcurrentHashMap<>();
    /** 每个玩家自己的固定频率任务句柄；reload 改周期时要先 cancel 再重建。 */
    private final Map<UUID, io.papermc.paper.threadedregions.scheduler.ScheduledTask> tasks =
            new ConcurrentHashMap<>();
    /** 被 /locatorbar toggle 隐藏的目标；只影响他人视角，不影响本人定位条 */
    private final Set<UUID> hidden = ConcurrentHashMap.newKeySet();

    private WaypointBridge bridge;
    private volatile PluginConfig config;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        config = PluginConfig.load(getConfig(), getLogger());

        try {
            bridge = WaypointBridge.create(getLogger());
        } catch (Throwable t) {
            getLogger().log(Level.SEVERE, "无法解析服务端的 waypoint 内部类，插件停用（版本不匹配？）", t);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        getServer().getPluginManager().registerEvents(this, this);
        LocatorCommand executor = new LocatorCommand(this);
        var cmd = getCommand("locatorbar");
        if (cmd != null) {
            cmd.setExecutor(executor);
            cmd.setTabCompleter(executor);
        }

        for (Player p : Bukkit.getOnlinePlayers()) {
            startTracking(p);
        }

        getLogger().info("LocatorBarRestore 已启用 | " + describe() + " | " + bridge.describe());

        // 启动自检：用服务端自己的编码器真实序列化，日志里能直接看到字节
        if (config.debug) {
            try {
                for (String line : bridge.selfTest()) {
                    getLogger().info("[selftest] " + line);
                }
            } catch (Throwable t) {
                getLogger().log(Level.WARNING, "启动自检失败", t);
            }
        }
    }

    @Override
    public void onDisable() {
        for (var task : tasks.values()) {
            task.cancel();
        }
        tasks.clear();
        index.clear();
        viewers.clear();
        hidden.clear();
    }

    // ------------------------------------------------------------ 配置

    PluginConfig reloadSettings() {
        PluginConfig old = config;
        reloadConfig();
        config = PluginConfig.load(getConfig(), getLogger());
        // restartAll 会取消旧调度、给所有 viewer 置 resync，并按新周期重建
        restartAll();
        return old;
    }

    PluginConfig config() {
        return config;
    }

    String describe() {
        PluginConfig c = config;
        return "enabled=" + c.enabled
                + " range=" + c.range
                + " period=" + c.intervalTicks + "t"
                + " color=" + c.colorMode.name().toLowerCase()
                + " style=" + c.style;
    }

    // ------------------------------------------------------------ 主循环

    /** reload 后重建调度：周期可能变了，已发的点也要作废重发。 */
    void restartAll() {
        for (var task : tasks.values()) {
            task.cancel();
        }
        tasks.clear();
        for (ViewerState st : viewers.values()) {
            st.resync = true;
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            startTracking(p);
        }
    }

    /**
     * 启动某个玩家的周期任务。
     * 句柄被判 cancelled 时不能当成"已在运行"直接返回：玩家死亡后实体 retire 会把
     * 任务连带取消，此时快照会永久停在死亡位置，在别人屏幕上就是一个没有玩家的点。
     */
    void startTracking(Player player) {
        UUID id = player.getUniqueId();
        viewers.computeIfAbsent(id, k -> new ViewerState());
        var alive = tasks.get(id);
        if (alive != null) {
            if (!alive.isCancelled()) {
                return;
            }
            tasks.remove(id);
        }
        // Folia：跑在玩家自己的区域线程上，retired 传 null
        var task = player.getScheduler().runAtFixedRate(this, t -> tick(player), null,
                config.intervalTicks, config.intervalTicks);
        if (task != null) {
            tasks.put(id, task);
        }
    }

    private void tick(Player viewer) {
        if (!viewer.isOnline()) {
            return;
        }
        PluginConfig cfg = config;
        long now = System.nanoTime();

        UUID vid = viewer.getUniqueId();
        Location loc = viewer.getLocation();
        UUID wid = viewer.getWorld().getUID();
        int px = loc.getBlockX(), py = loc.getBlockY(), pz = loc.getBlockZ();
        boolean viewerSpectator = viewer.getGameMode() == GameMode.SPECTATOR;

        // 发布自己的快照：只有自己的区域线程会写这一条
        index.put(vid, new Snapshot(wid, px, py, pz, ownTeamColor(viewer),
                viewer.isSneaking(), viewer.isInvisible(), viewerSpectator,
                wearingHidingHead(viewer), now));

        ViewerState st = viewers.get(vid);
        if (st == null) {
            return;
        }

        // 换维度时客户端上的点会全部失效，但事件不一定在所有传送路径上都触发；
        // 这里再按维度变化兜一次，保证旧世界的点一定被撤掉。
        if (st.lastWorld != null && !st.lastWorld.equals(wid)) {
            st.resync = true;
        }
        st.lastWorld = wid;

        // 重载 / 重生 / 换维度后，客户端上仍记着上一轮的全部标记。
        // 必须先逐个撤掉再重建，否则这些标记会停在旧坐标上，成为没有对应玩家的孤儿点。
        if (st.resync) {
            st.resync = false;
            untrackAll(viewer, st);
        }

        // 总开关关掉 -> 把已发的都撤掉。被 toggle 隐藏的玩家只是不再向别人广播，
        // 本人仍然正常接收其他人的定位条。
        if (!cfg.enabled) {
            untrackAll(viewer, st);
            return;
        }

        Map<UUID, Sent> next = new HashMap<>(16);
        long r2 = (long) cfg.range * cfg.range;
        // 发布者任务停摆（实体 retire、所在区域长时间卡住）时，其快照会一直停在旧坐标。
        // 超过时限定为不存在，避免别人屏幕上留下一个不会移动的点。
        long intervalMs = cfg.intervalTicks * 50L;
        long staleNanos = Math.max(5_000L, intervalMs * 6) * 1_000_000L;

        for (Map.Entry<UUID, Snapshot> e : index.entrySet()) {
            UUID tid = e.getKey();
            if (tid.equals(vid) || hidden.contains(tid)) {
                continue;
            }
            Snapshot s = e.getValue();
            if (now - s.at() > staleNanos) {
                // 停更条目直接从索引里清掉，避免长期运行后无界增长
                index.remove(tid, s);
                continue;
            }
            if (cfg.sameWorldOnly && !s.world().equals(wid)) {
                continue;
            }
            // 原版：旁观者对普通玩家不可见，但旁观者之间互相可见
            if (s.spectator() && !cfg.showSpectators && !viewerSpectator) {
                continue;
            }
            if (s.invisible() && cfg.hideInvisible) {
                continue;
            }
            if (s.sneaking() && cfg.hideSneaking) {
                continue;
            }
            if (s.hidingHead() && cfg.hideHeadItem) {
                continue;
            }
            long dx = (long) s.x() - px;
            long dy = (long) s.y() - py;
            long dz = (long) s.z() - pz;
            if (dx * dx + dy * dy + dz * dz > r2) {
                continue;
            }
            next.put(tid, new Sent(s.x(), s.y(), s.z(), cfg.colorFor(tid, s.teamColor())));
        }

        // 差量：新增 track / 坐标或颜色变化 update
        for (Map.Entry<UUID, Sent> e : next.entrySet()) {
            UUID tid = e.getKey();
            Sent want = e.getValue();
            Sent had = st.sent.get(tid);
            if (had == null) {
                bridge.track(viewer, tid, cfg.style, want.color(), want.x(), want.y(), want.z());
                st.sent.put(tid, want);
            } else if (!had.equals(want)) {
                bridge.update(viewer, tid, cfg.style, want.color(), want.x(), want.y(), want.z());
                st.sent.put(tid, want);
            }
        }

        // 差量：出范围 / 换世界 / 下线 / 被隐藏 -> untrack
        List<UUID> gone = null;
        for (UUID tid : st.sent.keySet()) {
            if (!next.containsKey(tid)) {
                if (gone == null) {
                    gone = new ArrayList<>(4);
                }
                gone.add(tid);
            }
        }
        if (gone != null) {
            for (UUID tid : gone) {
                bridge.untrack(viewer, tid);
                st.sent.remove(tid);
            }
        }
    }

    private static boolean wearingHidingHead(Player player) {
        ItemStack helmet = player.getInventory().getHelmet();
        return helmet != null && HIDING_HEADS.contains(helmet.getType());
    }

    private static Integer ownTeamColor(Player player) {
        Team team = player.getScoreboard().getEntryTeam(player.getName());
        if (team == null) {
            return null;
        }
        TextColor color = team.color();
        return color == null ? null : color.value() & 0xFFFFFF;
    }

    private void untrackAll(Player viewer, ViewerState st) {
        for (UUID target : st.sent.keySet()) {
            bridge.untrack(viewer, target);
        }
        st.sent.clear();
    }

    // ------------------------------------------------------------ 事件

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        startTracking(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        var task = tasks.remove(id);
        if (task != null) {
            task.cancel();
        }
        index.remove(id);
        viewers.remove(id);
        // hidden 状态保留到服务端重启，玩家重新登录后仍然隐藏
        // 其他 viewer 的下一轮 diff 会自己发现目标消失并发 untrack
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        // 死亡时实体 retire 会连带取消周期任务，这里一并确认任务还在，否则该玩家的
        // 快照会永远停在死亡坐标上，在别人屏幕上就是一个位置没有人的点。
        startTracking(event.getPlayer());
        requestResync(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        startTracking(event.getPlayer());
        requestResync(event.getPlayer());
    }

    /**
     * 请求该玩家把客户端上的标记全部撤掉再重建。
     * 只清本地账本是不够的：客户端仍会继续绘制，直到收到对应 UNTRACK。
     * 真正的撤销动作放到玩家自己的区域任务里执行，避免跨线程发包。
     */
    private void requestResync(Player player) {
        ViewerState st = viewers.get(player.getUniqueId());
        if (st != null) {
            st.resync = true;
        }
    }

    // ------------------------------------------------------------ 对外

    boolean toggleHidden(UUID id) {
        if (hidden.remove(id)) {
            return false;
        }
        hidden.add(id);
        return true;
    }

    boolean isHidden(UUID id) {
        return hidden.contains(id);
    }

    int trackedCount() {
        int n = 0;
        for (ViewerState st : viewers.values()) {
            n += st.sent.size();
        }
        return n;
    }

    List<String> diagnostics() {
        List<String> out = new ArrayList<>();
        out.add("bridge = " + (bridge == null ? "未初始化" : bridge.describe()));
        out.add("config = " + describe());
        out.add("online = " + Bukkit.getOnlinePlayers().size()
                + "  index = " + index.size()
                + "  viewers = " + viewers.size()
                + "  links = " + trackedCount()
                + "  hidden = " + hidden.size());
        if (config().debug) {
            try {
                out.addAll(bridge.selfTest());
            } catch (Throwable t) {
                out.add("自检失败: " + t);
            }
        }
        return out;
    }
}
