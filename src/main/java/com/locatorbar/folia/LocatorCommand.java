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

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class LocatorCommand implements CommandExecutor, TabCompleter {

    static final String AUTHOR = "239LAN_";
    static final String REPO_URL = "https://github.com/239LAN/LocatorBarRestore";

    private final LocatorBarPlugin plugin;

    LocatorCommand(LocatorBarPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("locatorbar.admin")) {
            sender.sendMessage(Component.text("没有权限。", NamedTextColor.RED));
            return true;
        }

        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "status" -> {
                sender.sendMessage(Component.text("观察者 -> 目标 关系数: " + plugin.trackedCount(), NamedTextColor.AQUA));
                sender.sendMessage(Component.text("配置: " + plugin.describe(), NamedTextColor.GRAY));
            }
            case "diag" -> {
                for (String line : plugin.diagnostics()) {
                    sender.sendMessage(Component.text(line, NamedTextColor.GRAY));
                }
            }
            case "reload" -> {
                PluginConfig before = plugin.reloadSettings();
                sender.sendMessage(Component.text("配置已重载。", NamedTextColor.GREEN));
                sender.sendMessage(Component.text("旧: " + summary(before), NamedTextColor.DARK_GRAY));
                sender.sendMessage(Component.text("新: " + summary(plugin.config()), NamedTextColor.GRAY));
            }
            case "about" -> sendAbout(sender);
            case "toggle" -> {
                Player target;
                if (args.length >= 2) {
                    target = plugin.getServer().getPlayerExact(args[1]);
                } else if (sender instanceof Player p) {
                    target = p;
                } else {
                    sender.sendMessage(Component.text("控制台请指定玩家: /locatorbar toggle <玩家>"));
                    return true;
                }
                if (target == null) {
                    sender.sendMessage(Component.text("玩家不在线。", NamedTextColor.RED));
                    return true;
                }
                boolean hidden = plugin.toggleHidden(target.getUniqueId());
                sender.sendMessage(Component.text(target.getName()
                        + (hidden ? " 已从他人定位条隐藏" : " 已恢复显示"),
                        hidden ? NamedTextColor.YELLOW : NamedTextColor.GREEN));
            }
            default -> sendHelp(sender, label);
        }
        return true;
    }

    private static String summary(PluginConfig c) {
        return "enabled=" + c.enabled
                + " range=" + c.range
                + " period=" + c.intervalTicks + "t"
                + " color=" + c.colorMode.name().toLowerCase(Locale.ROOT);
    }

    private void sendHelp(CommandSender sender, String label) {
        sender.sendMessage(Component.text("LocatorBarRestore 用法:", NamedTextColor.AQUA));
        sender.sendMessage(Component.text("/" + label + " status        运行状态", NamedTextColor.GRAY));
        sender.sendMessage(Component.text("/" + label + " diag          协议自检", NamedTextColor.GRAY));
        sender.sendMessage(Component.text("/" + label + " reload        重载配置", NamedTextColor.GRAY));
        sender.sendMessage(Component.text("/" + label + " about         版本与仓库", NamedTextColor.GRAY));
        sender.sendMessage(Component.text("/" + label + " toggle [玩家] 隐藏/恢复某人", NamedTextColor.GRAY));
    }

    private void sendAbout(CommandSender sender) {
        String version = plugin.getPluginMeta().getVersion();

        Component repo = Component.text(REPO_URL, NamedTextColor.AQUA)
                .clickEvent(ClickEvent.openUrl(REPO_URL))
                .hoverEvent(HoverEvent.showText(Component.text("在浏览器中打开")));

        sender.sendMessage(Component.text("LocatorBarRestore", NamedTextColor.AQUA)
                .append(Component.text(" v" + version, NamedTextColor.WHITE)));
        sender.sendMessage(Component.text("作者   ", NamedTextColor.GRAY)
                .append(Component.text(AUTHOR, NamedTextColor.WHITE)));
        sender.sendMessage(Component.text("仓库   ", NamedTextColor.GRAY).append(repo));
        sender.sendMessage(Component.text("许可   ", NamedTextColor.GRAY)
                .append(Component.text("GNU AGPL-3.0", NamedTextColor.WHITE)));
        sender.sendMessage(Component.text("服务端 ", NamedTextColor.GRAY)
                .append(Component.text("Folia " + plugin.getServer().getMinecraftVersion()
                        + "（" + plugin.getServer().getBukkitVersion() + "）", NamedTextColor.WHITE)));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> subs = new ArrayList<>(List.of("status", "diag", "reload", "about", "toggle"));
            subs.removeIf(s -> !s.startsWith(args[0].toLowerCase(Locale.ROOT)));
            return subs;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("toggle")) {
            List<String> names = new ArrayList<>();
            for (Player p : plugin.getServer().getOnlinePlayers()) {
                names.add(p.getName());
            }
            return names;
        }
        return List.of();
    }
}
