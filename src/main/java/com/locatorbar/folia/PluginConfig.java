/*
 * LocatorBarRestore - 在 Folia 1.21.6 – 26.3 上恢复定位条（Locator Bar）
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

import org.bukkit.configuration.file.FileConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * 全部可配置项的强类型视图。
 * 加载时一次性校验：非法值退回安全默认并在日志里点名，不让坏配置把主循环跑坏。
 */
final class PluginConfig {

    enum ColorMode { HASH, FIXED, TEAM }

    boolean enabled;

    int range;
    long intervalTicks;
    boolean sameWorldOnly;

    boolean showSpectators;
    boolean hideSneaking;
    boolean hideInvisible;
    boolean hideHeadItem;

    ColorMode colorMode;
    int fixedColor;
    final List<Integer> palette = new ArrayList<>();

    String style;
    boolean debug;

    private PluginConfig() {
    }

    static PluginConfig load(FileConfiguration cfg, Logger log) {
        PluginConfig c = new PluginConfig();

        c.enabled         = cfg.getBoolean("enabled", true);
        c.range           = clamp(cfg.getInt("tracking.range", 256), 8, 4096);
        c.intervalTicks   = clamp(cfg.getInt("tracking.update-interval-ticks", 10), 1, 200);
        c.sameWorldOnly   = cfg.getBoolean("tracking.same-world-only", true);

        c.showSpectators  = cfg.getBoolean("visibility.show-spectators", false);
        c.hideSneaking    = cfg.getBoolean("visibility.hide-sneaking", true);
        c.hideInvisible   = cfg.getBoolean("visibility.hide-invisible", true);
        c.hideHeadItem    = cfg.getBoolean("visibility.hide-head-item", true);

        String mode = String.valueOf(cfg.getString("waypoint.color-mode", "hash")).toUpperCase(Locale.ROOT);
        try {
            c.colorMode = ColorMode.valueOf(mode);
        } catch (IllegalArgumentException e) {
            log.warning("waypoint.color-mode 无效: " + mode + "，回退 hash（可选 hash / fixed / team）");
            c.colorMode = ColorMode.HASH;
        }

        c.fixedColor = parseColor(cfg.getString("waypoint.fixed-color", "#3AB3DA"), 0x3AB3DA, log);
        for (String s : cfg.getStringList("waypoint.colors")) {
            c.palette.add(parseColor(s, 0x3AB3DA, log));
        }
        if (c.palette.isEmpty()) {
            c.palette.addAll(List.of(0x3AB3DA, 0xF9801D, 0x80C71F, 0xC74EBD, 0xEDE619, 0xFC7812));
        }

        c.style = cfg.getString("waypoint.style", "minecraft:default");
        if (c.style == null || c.style.isBlank()) {
            c.style = "minecraft:default";
        }

        c.debug = cfg.getBoolean("debug", false);
        return c;
    }

    /**
     * fixed 模式固定色；hash 模式按目标 UUID 分配；team 模式由调用方传入队伍色，
     * 没有队伍时退回 hash。传入 teamColor 为 null 表示无队伍。
     */
    int colorFor(UUID targetId, Integer teamColor) {
        return switch (colorMode) {
            case FIXED -> fixedColor;
            case TEAM -> teamColor != null ? teamColor
                    : palette.get(Math.floorMod(targetId.hashCode(), palette.size()));
            case HASH -> palette.get(Math.floorMod(targetId.hashCode(), palette.size()));
        };
    }

    Map<String, Object> snapshot() {
        return Map.ofEntries(
                Map.entry("enabled", enabled),
                Map.entry("tracking.range", range),
                Map.entry("tracking.update-interval-ticks", intervalTicks),
                Map.entry("tracking.same-world-only", sameWorldOnly),
                Map.entry("visibility.show-spectators", showSpectators),
                Map.entry("visibility.hide-sneaking", hideSneaking),
                Map.entry("visibility.hide-invisible", hideInvisible),
                Map.entry("visibility.hide-head-item", hideHeadItem),
                Map.entry("waypoint.color-mode", colorMode.name().toLowerCase(Locale.ROOT)),
                Map.entry("waypoint.fixed-color", String.format("#%06X", fixedColor)),
                Map.entry("waypoint.colors", palette.stream().map(v -> String.format("#%06X", v)).toList()),
                Map.entry("waypoint.style", style),
                Map.entry("debug", debug)
        );
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static int parseColor(String raw, int fallback, Logger log) {
        if (raw == null) {
            return fallback;
        }
        String s = raw.trim().replace("#", "").replace("0x", "").replace("0X", "");
        try {
            return Integer.parseInt(s, 16) & 0xFFFFFF;
        } catch (NumberFormatException e) {
            log.warning("无效颜色: " + raw + "，使用 #" + String.format("%06X", fallback));
            return fallback;
        }
    }
}
