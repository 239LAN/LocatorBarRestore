/*
 * LocatorBarRestore - 在 Folia 26.3 上恢复定位条（Locator Bar）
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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.bukkit.entity.Player;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 26.3 (Mojang mappings) 的 waypoint 桥接层。
 *
 * 全部走反射访问 net.minecraft.*：插件类加载器不直接链接 NMS，
 * 版本升级时最坏是功能失效 + 一条日志，而不是 NoSuchMethodError 把插件打死。
 *
 * 用到的真实签名（26.3 build 30 反编译确认）：
 *   ClientboundTrackedWaypointPacket.addWaypointPosition(UUID, Waypoint.Icon, Vec3i)
 *   ClientboundTrackedWaypointPacket.updateWaypointPosition(UUID, Waypoint.Icon, Vec3i)
 *   ClientboundTrackedWaypointPacket.removeWaypoint(UUID)
 *   Waypoint.Icon#style (ResourceKey<WaypointStyleAsset>), #color (Optional<Integer>)
 *   ServerPlayer#connection -> ServerCommonPacketListenerImpl#send(Packet)
 */
final class WaypointBridge {

    private final Logger log;

    private final Class<?> packetClass;
    private final Class<?> packetBaseClass;
    private final Class<?> iconClass;
    private final Class<?> vec3iClass;
    private final Class<?> trackedClass;
    private final Class<?> styleAssetsClass;
    private final Class<?> operationClass;
    private final Class<?> streamCodecClass;

    private final Constructor<?> iconCtor;
    private final Constructor<?> vec3iCtor;
    private final Field styleField;
    private final Field colorField;

    private final Method addPosition;
    private final Method updatePosition;
    private final Method removeWaypoint;
    private final Method createStyleId;
    private final Object defaultStyle;

    private Method getHandle;
    private Field connectionField;
    private Method sendMethod;

    private int failures;
    private long lastWarnAt;

    private WaypointBridge(Logger log) throws Exception {
        this.log = log;

        packetClass     = Class.forName("net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket");
        packetBaseClass = Class.forName("net.minecraft.network.protocol.Packet");
        iconClass       = Class.forName("net.minecraft.world.waypoints.Waypoint$Icon");
        vec3iClass      = Class.forName("net.minecraft.core.Vec3i");
        trackedClass    = Class.forName("net.minecraft.world.waypoints.TrackedWaypoint");
        styleAssetsClass= Class.forName("net.minecraft.world.waypoints.WaypointStyleAssets");
        operationClass  = Class.forName("net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket$Operation");
        streamCodecClass= Class.forName("net.minecraft.network.codec.StreamCodec");

        iconCtor     = iconClass.getConstructor();
        vec3iCtor    = vec3iClass.getConstructor(int.class, int.class, int.class);
        styleField   = iconClass.getField("style");
        colorField   = iconClass.getField("color");

        addPosition    = packetClass.getMethod("addWaypointPosition", UUID.class, iconClass, vec3iClass);
        updatePosition = packetClass.getMethod("updateWaypointPosition", UUID.class, iconClass, vec3iClass);
        removeWaypoint = packetClass.getMethod("removeWaypoint", UUID.class);
        createStyleId  = styleAssetsClass.getMethod("createId", String.class);
        defaultStyle   = styleAssetsClass.getField("DEFAULT").get(null);
    }

    static WaypointBridge create(Logger log) throws Exception {
        return new WaypointBridge(log);
    }

    // ---------------------------------------------------------------- 发包

    void track(Player viewer, UUID target, String style, Integer rgb, int x, int y, int z) {
        try {
            Object packet = addPosition.invoke(null, target, icon(style, rgb), vec3iCtor.newInstance(x, y, z));
            send(viewer, packet);
        } catch (Throwable t) {
            warn("track", t);
        }
    }

    void update(Player viewer, UUID target, String style, Integer rgb, int x, int y, int z) {
        try {
            Object packet = updatePosition.invoke(null, target, icon(style, rgb), vec3iCtor.newInstance(x, y, z));
            send(viewer, packet);
        } catch (Throwable t) {
            warn("update", t);
        }
    }

    void untrack(Player viewer, UUID target) {
        try {
            send(viewer, removeWaypoint.invoke(null, target));
        } catch (Throwable t) {
            warn("untrack", t);
        }
    }

    private void send(Player player, Object packet) throws Exception {
        if (sendMethod == null) {
            getHandle = player.getClass().getMethod("getHandle");
            Object handle = getHandle.invoke(player);
            connectionField = handle.getClass().getField("connection");
            Object conn = connectionField.get(handle);
            sendMethod = conn.getClass().getMethod("send", packetBaseClass);
        }
        Object handle = getHandle.invoke(player);
        Object conn = connectionField.get(handle);
        sendMethod.invoke(conn, packet);
    }

    private Object icon(String style, Integer rgb) throws Exception {
        Object icon = iconCtor.newInstance();
        styleField.set(icon, styleKey(style));
        colorField.set(icon, rgb == null ? Optional.<Integer>empty() : Optional.of(rgb & 0xFFFFFF));
        return icon;
    }

    private Object styleKey(String style) throws Exception {
        if (style == null || style.isBlank() || "minecraft:default".equals(style)) {
            return defaultStyle;
        }
        return createStyleId.invoke(null, style);
    }

    // ---------------------------------------------------------------- 自检

    /** 用真实 NMS 类构造三个包并按服务端编码器序列化，返回可读的十六进制。 */
    List<String> selfTest() throws Exception {
        List<String> out = new ArrayList<>();
        UUID id = UUID.nameUUIDFromBytes("locatorbar:selftest".getBytes());

        Object icon = icon("minecraft:default", 0x00FF00);
        Object add    = addPosition.invoke(null, id, icon, vec3iCtor.newInstance(0, 64, 0));
        Object upd    = updatePosition.invoke(null, id, icon, vec3iCtor.newInstance(16, 70, -32));
        Object remove = removeWaypoint.invoke(null, id);

        out.add("packet  = " + add.getClass().getName());
        out.add("icon    = style=" + styleField.get(icon) + " color=" + colorField.get(icon));
        out.add("TRACK   = " + hexOf(add));
        out.add("UPDATE  = " + hexOf(upd));
        out.add("UNTRACK = " + hexOf(remove));
        return out;
    }

    private String hexOf(Object packet) throws Exception {
        Object operation = packetClass.getMethod("operation").invoke(packet);
        Object waypoint  = packetClass.getMethod("waypoint").invoke(packet);

        // Operation 是包级私有类，public 字段也要先 setAccessible 才能跨包读
        java.lang.reflect.Field opField = operationClass.getField("STREAM_CODEC");
        opField.setAccessible(true);
        Object opCodec = opField.get(null);
        Object wpCodec = trackedClass.getField("STREAM_CODEC").get(null);

        String opHex = encode(opCodec, operation);
        String wpHex = encode(wpCodec, waypoint);
        return opHex + " " + wpHex;
    }

    private String encode(Object codec, Object value) throws Exception {
        Method encode = streamCodecClass.getMethod("encode", Object.class, Object.class);
        ByteBuf buf = Unpooled.buffer();
        try {
            encode.invoke(codec, buf, value);
            byte[] bytes = new byte[buf.readableBytes()];
            buf.readBytes(bytes);
            return HexFormat.of().formatHex(bytes) + " (" + bytes.length + "B)";
        } finally {
            buf.release();
        }
    }

    // ---------------------------------------------------------------- 日志

    private void warn(String stage, Throwable t) {
        failures++;
        long now = System.currentTimeMillis();
        if (now - lastWarnAt > 10_000L) {
            lastWarnAt = now;
            log.log(Level.WARNING, "waypoint 发包失败(" + stage + ")，累计 " + failures + " 次", t);
        }
    }
}
