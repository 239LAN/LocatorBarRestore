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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 1.21.6 – 26.3 的 waypoint 桥接层。
 *
 * 全部走反射访问 net.minecraft.*：插件类加载器不直接链接 NMS，
 * 版本升级时最坏是功能失效 + 一条日志，而不是 NoSuchMethodError 把插件打死。
 *
 * 各版本差异都收敛在本类里，按"多候选 + 探测"的方式解析：
 *
 *   1. Icon 构造
 *      1.21.6 – 1.21.11：Waypoint$Icon 有 <init>(ResourceKey, Optional) 构造器，
 *                        style / color 字段私有（旧写法 getField 会抛 NoSuchField）。
 *      26.1 – 26.3     ：字段改为 public，另有 <init>()，也可走"无参构造 + 写字段"。
 *      两种写法都进候选，用默认样式 + 颜色做构造探测，谁成功用谁。
 *
 *   2. 数据包工厂
 *      1.21.6 – 26.3 都保留：
 *        ClientboundTrackedWaypointPacket.addWaypointPosition(UUID, Icon, Vec3i)
 *        ClientboundTrackedWaypointPacket.updateWaypointPosition(UUID, Icon, Vec3i)
 *        ClientboundTrackedWaypointPacket.removeWaypoint(UUID)
 *      未来版本若改名，退回"TrackedWaypoint.setPosition/empty + (Operation, TrackedWaypoint)
 *      构造器"的规范构造路径。
 *
 *   3. 图标样式
 *      WaypointStyleAssets.DEFAULT / createId(String) 在 1.21.6 – 26.3 均存在；
 *      再退回 ResourceKey.create(ROOT_ID, ResourceLocation.parse(style))。
 *
 *   4. 发包
 *      Player#getHandle -> ServerPlayer.connection -> send(Packet)。
 *      字段按名字从类层级里找，send 方法按"参数可接收 Packet"匹配。
 *
 * 图标颜色的字节宽度（3 字节 RGB / 4 字节整型）由服务端自己的 StreamCodec 决定，
 * 插件只构造 Icon 对象、不手写协议字节，因此跨版本不需要区分编码宽度。
 */
final class WaypointBridge {

    /** 静态包工厂候选名（按优先级） */
    private static final String[] ADD_NAMES = {"addWaypointPosition", "createAdd", "addWaypoint"};
    private static final String[] UPDATE_NAMES = {"updateWaypointPosition", "createUpdate", "updateWaypoint"};
    private static final String[] REMOVE_NAMES = {"removeWaypoint", "createRemove", "untrackWaypoint"};

    private final Logger log;
    private final String serverVersion;

    private final Class<?> packetClass;
    private final Class<?> packetBaseClass;
    private final Class<?> iconClass;
    private final Class<?> vec3iClass;
    private final Class<?> trackedClass;
    private final Class<?> styleAssetsClass;
    private final Class<?> operationClass;
    private final Class<?> streamCodecClass;

    private final Constructor<?> vec3iCtor;

    private final Method createStyleId;
    private final Object defaultStyle;
    private final IconMaker iconMaker;

    // 工厂路径
    private final Method addPosition;
    private final Method updatePosition;
    private final Method removeWaypoint;
    private final Class<?> addIdType;
    private final Class<?> updateIdType;
    private final Class<?> removeIdType;

    // 规范构造路径（工厂缺失时启用）
    private final Constructor<?> packetCtor;
    private final Object opTrack;
    private final Object opUpdate;
    private final Object opUntrack;
    private final Method trackedSetPosition;
    private final Method trackedEmpty;
    private final Class<?> trackedSetIdType;
    private final Class<?> trackedEmptyIdType;

    private volatile SendHandle sendHandle;
    private volatile Class<?> sendHandleOwner;

    private final java.util.Set<String> warnedOnce = ConcurrentHashMap.newKeySet();
    private int failures;
    private long lastWarnAt;

    // ---------------------------------------------------------------- 解析

    private WaypointBridge(Logger log) throws Exception {
        this.log = log;
        this.serverVersion = minecraftVersion();

        packetClass      = Class.forName("net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket");
        packetBaseClass  = Class.forName("net.minecraft.network.protocol.Packet");
        iconClass        = Class.forName("net.minecraft.world.waypoints.Waypoint$Icon");
        vec3iClass       = Class.forName("net.minecraft.core.Vec3i");
        trackedClass     = Class.forName("net.minecraft.world.waypoints.TrackedWaypoint");
        styleAssetsClass = Class.forName("net.minecraft.world.waypoints.WaypointStyleAssets");
        operationClass   = Class.forName("net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket$Operation");
        streamCodecClass = Class.forName("net.minecraft.network.codec.StreamCodec");

        vec3iCtor = vec3iClass.getDeclaredConstructor(int.class, int.class, int.class);
        vec3iCtor.setAccessible(true);

        createStyleId = findCreateId();
        defaultStyle = findDefaultStyle();
        iconMaker = pickIconMaker();

        PacketMethod add = findPacketMethod(ADD_NAMES, true);
        PacketMethod update = findPacketMethod(UPDATE_NAMES, true);
        PacketMethod remove = findPacketMethod(REMOVE_NAMES, false);

        Method a = null, u = null, r = null;
        Class<?> aid = null, uid = null, rid = null;
        Constructor<?> ctor = null;
        Object track = null, upd = null, untrack = null;
        Method setPos = null, empty = null;
        Class<?> setPosId = null, emptyId = null;

        if (add != null && update != null && remove != null) {
            a = add.method;
            u = update.method;
            r = remove.method;
            aid = add.idType;
            uid = update.idType;
            rid = remove.idType;
        } else {
            // 规范构造：Operation + TrackedWaypoint
            ctor = findConstructor(packetClass, operationClass, trackedClass);
            track = operationConstant("TRACK");
            upd = operationConstant("UPDATE");
            untrack = operationConstant("UNTRACK");
            setPos = findTrackedFactory(3);
            empty = findTrackedFactory(1);
            if (ctor != null && setPos != null && empty != null) {
                setPosId = setPos.getParameterTypes()[0];
                emptyId = empty.getParameterTypes()[0];
                ctor.setAccessible(true);
                setPos.setAccessible(true);
                empty.setAccessible(true);
            } else {
                throw new IllegalStateException("找不到可用的 waypoint 包构造方式："
                        + "factory=" + (add != null) + "/" + (update != null) + "/" + (remove != null)
                        + " canonical=" + (ctor != null) + "/" + (setPos != null) + "/" + (empty != null));
            }
        }

        addPosition = a;
        updatePosition = u;
        removeWaypoint = r;
        addIdType = aid;
        updateIdType = uid;
        removeIdType = rid;

        packetCtor = ctor;
        opTrack = track;
        opUpdate = upd;
        opUntrack = untrack;
        trackedSetPosition = setPos;
        trackedEmpty = empty;
        trackedSetIdType = setPosId;
        trackedEmptyIdType = emptyId;
    }

    static WaypointBridge create(Logger log) throws Exception {
        return new WaypointBridge(log);
    }

    // ---------------------------------------------------------------- 发包

    void track(Player viewer, UUID target, String style, Integer rgb, int x, int y, int z) {
        try {
            send(viewer, packetTrack(target, icon(style, rgb), x, y, z));
        } catch (Throwable t) {
            warn("track", t);
        }
    }

    void update(Player viewer, UUID target, String style, Integer rgb, int x, int y, int z) {
        try {
            send(viewer, packetUpdate(target, icon(style, rgb), x, y, z));
        } catch (Throwable t) {
            warn("update", t);
        }
    }

    void untrack(Player viewer, UUID target) {
        try {
            send(viewer, packetUntrack(target));
        } catch (Throwable t) {
            warn("untrack", t);
        }
    }

    private Object packetTrack(UUID target, Object icon, int x, int y, int z) throws Exception {
        Object vec = vec3iCtor.newInstance(x, y, z);
        if (addPosition != null) {
            return addPosition.invoke(null, idArg(addIdType, target), icon, vec);
        }
        Object waypoint = trackedSetPosition.invoke(null, idArg(trackedSetIdType, target), icon, vec);
        return packetCtor.newInstance(opTrack, waypoint);
    }

    private Object packetUpdate(UUID target, Object icon, int x, int y, int z) throws Exception {
        Object vec = vec3iCtor.newInstance(x, y, z);
        if (updatePosition != null) {
            return updatePosition.invoke(null, idArg(updateIdType, target), icon, vec);
        }
        Object waypoint = trackedSetPosition.invoke(null, idArg(trackedSetIdType, target), icon, vec);
        return packetCtor.newInstance(opUpdate, waypoint);
    }

    private Object packetUntrack(UUID target) throws Exception {
        if (removeWaypoint != null) {
            return removeWaypoint.invoke(null, idArg(removeIdType, target));
        }
        Object waypoint = trackedEmpty.invoke(null, idArg(trackedEmptyIdType, target));
        return packetCtor.newInstance(opUntrack, waypoint);
    }

    private static Object idArg(Class<?> type, UUID id) {
        return type == String.class ? id.toString() : id;
    }

    private void send(Player player, Object packet) throws Exception {
        SendHandle h = sendHandle;
        if (h == null || sendHandleOwner != player.getClass()) {
            h = resolveSend(player, packetBaseClass);
            sendHandle = h;
            sendHandleOwner = player.getClass();
        }
        Object handle = h.getHandle.invoke(player);
        Object connection = h.connection.get(handle);
        h.send.invoke(connection, packet);
    }

    private static SendHandle resolveSend(Player player, Class<?> packetBase) throws Exception {
        Method getHandle = player.getClass().getMethod("getHandle");
        Object handle = getHandle.invoke(player);

        Field connection = findField(handle.getClass(), "connection");
        if (connection == null) {
            throw new NoSuchFieldException("ServerPlayer.connection");
        }
        connection.setAccessible(true);

        Object conn = connection.get(handle);
        Method send = findSend(conn.getClass(), packetBase);
        if (send == null) {
            throw new NoSuchMethodException("ServerGamePacketListenerImpl.send(Packet)");
        }
        send.setAccessible(true);
        return new SendHandle(getHandle, connection, send);
    }

    private static Method findSend(Class<?> owner, Class<?> packetBase) {
        for (Method m : owner.getMethods()) {
            if (!"send".equals(m.getName())) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 1 && p[0].isAssignableFrom(packetBase)) {
                return m;
            }
        }
        // 有些版本的重载参数是 Packet 的具体子类，退一步按"能接收 Packet 实例"匹配
        for (Method m : owner.getMethods()) {
            if (!"send".equals(m.getName())) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 1 && packetBase.isAssignableFrom(p[0])) {
                return m;
            }
        }
        return null;
    }

    private Object icon(String style, Integer rgb) throws Exception {
        return iconMaker.make(styleKey(style), rgb == null ? null : (rgb & 0xFFFFFF));
    }

    private Object styleKey(String style) throws Exception {
        if (style == null || style.isBlank() || "minecraft:default".equals(style)) {
            return defaultStyle;
        }
        String path = style;
        String namespace = "minecraft";
        int sep = style.indexOf(':');
        if (sep >= 0) {
            namespace = style.substring(0, sep);
            path = style.substring(sep + 1);
        }
        if (createStyleId != null && "minecraft".equals(namespace)) {
            try {
                return createStyleId.invoke(null, path);
            } catch (Throwable t) {
                warnOnce("style:" + style, "createId 失败，改用 ResourceKey.create: " + t);
            }
        }
        return resourceKey(style);
    }

    private Object resourceKey(String style) {
        try {
            Class<?> rk = Class.forName("net.minecraft.resources.ResourceKey");
            Class<?> rl = Class.forName("net.minecraft.resources.ResourceLocation");
            Object rootId = readStatic(styleAssetsClass, "ROOT_ID");
            Object location = rl.getMethod("parse", String.class).invoke(null, style);
            return rk.getMethod("create", rk, rl).invoke(null, rootId, location);
        } catch (Throwable t) {
            warnOnce("style-fallback", "无法构造自定义样式 " + style + "，退回默认样式: " + t);
            return defaultStyle;
        }
    }

    // ---------------------------------------------------------------- 解析细节

    private Method findCreateId() {
        for (Method m : styleAssetsClass.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            if (!"createId".equals(m.getName())) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 1 && p[0] == String.class) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private Object findDefaultStyle() throws Exception {
        Object v = readStaticOrNull(styleAssetsClass, "DEFAULT");
        if (v != null) {
            return v;
        }
        if (createStyleId != null) {
            return createStyleId.invoke(null, "default");
        }
        throw new IllegalStateException("WaypointStyleAssets 缺少 DEFAULT");
    }

    private IconMaker pickIconMaker() throws Exception {
        Throwable last = null;

        // 候选 1：<init>(ResourceKey, Optional/OptionalInt/Integer/int)
        for (Constructor<?> c : iconClass.getDeclaredConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length != 2 || !p[0].isAssignableFrom(defaultStyle.getClass())) {
                continue;
            }
            ColorKind kind = colorKind(p[1]);
            if (kind == null) {
                continue;
            }
            c.setAccessible(true);
            String desc = "ctor(" + simpleName(p[0]) + "," + simpleName(p[1]) + ")";
            IconMaker maker = new IconMaker() {
                @Override
                public Object make(Object style, Integer rgb) throws Exception {
                    return c.newInstance(style, colorValue(kind, rgb));
                }

                @Override
                public String describe() {
                    return desc;
                }
            };
            try {
                if (maker.make(defaultStyle, 0x00FF00) != null) {
                    return maker;
                }
            } catch (Throwable t) {
                last = t;
            }
        }

        // 候选 2：无参构造 + 写 style / color 字段（1.21.6 起字段私有，必须 setAccessible）
        Constructor<?> noArg = findConstructor(iconClass);
        Field styleField = findField(iconClass, "style");
        if (noArg != null && styleField != null) {
            noArg.setAccessible(true);
            styleField.setAccessible(true);
            Field colorField = findField(iconClass, "color");
            if (colorField != null) {
                colorField.setAccessible(true);
            }
            IconMaker maker = new IconMaker() {
                @Override
                public Object make(Object style, Integer rgb) throws Exception {
                    Object icon = noArg.newInstance();
                    styleField.set(icon, style);
                    if (colorField != null) {
                        ColorKind kind = colorKind(colorField.getType());
                        if (kind != null && (rgb != null || kind == ColorKind.OPTIONAL || kind == ColorKind.OPTIONAL_INT)) {
                            colorField.set(icon, colorValue(kind, rgb));
                        } else if (kind == null) {
                            colorField.set(icon, rgb);
                        }
                    }
                    return icon;
                }

                @Override
                public String describe() {
                    return "no-arg+fields(style,color)";
                }
            };
            try {
                if (maker.make(defaultStyle, 0x00FF00) != null) {
                    return maker;
                }
            } catch (Throwable t) {
                last = t;
            }
        }

        throw new IllegalStateException("无法构造 Waypoint$Icon（本次服务端结构不在适配列表中）", last);
    }

    private PacketMethod findPacketMethod(String[] names, boolean withPosition) {
        for (Method m : packetClass.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() != packetClass) {
                continue;
            }
            if (!Arrays.asList(names).contains(m.getName())) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (withPosition) {
                if (p.length == 3 && isIdType(p[0]) && p[1].isAssignableFrom(iconClass) && p[2] == vec3iClass) {
                    m.setAccessible(true);
                    return new PacketMethod(m, p[0]);
                }
            } else if (p.length == 1 && isIdType(p[0])) {
                m.setAccessible(true);
                return new PacketMethod(m, p[0]);
            }
        }
        return null;
    }

    /** 找 TrackedWaypoint 的静态构造：3 参数 -> (id, Icon, Vec3i)；1 参数 -> empty(id) */
    private Method findTrackedFactory(int arity) {
        for (Method m : trackedClass.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() != trackedClass) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (arity == 3) {
                if (p.length == 3 && isIdType(p[0]) && p[1].isAssignableFrom(iconClass) && p[2] == vec3iClass) {
                    return m;
                }
            } else if (arity == 1) {
                if (p.length == 1 && isIdType(p[0])
                        && ("empty".equals(m.getName()) || "createEmpty".equals(m.getName()))) {
                    return m;
                }
            }
        }
        return null;
    }

    private Object operationConstant(String name) throws Exception {
        for (Field f : operationClass.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getName().equals(name)) {
                f.setAccessible(true);
                return f.get(null);
            }
        }
        throw new NoSuchFieldException(operationClass.getName() + "." + name);
    }

    private static Constructor<?> findConstructor(Class<?> owner, Class<?>... params) {
        try {
            return owner.getDeclaredConstructor(params);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static boolean isIdType(Class<?> type) {
        return type == UUID.class || type == String.class;
    }

    private static Object readStatic(Class<?> owner, String name) throws Exception {
        Object v = readStaticOrNull(owner, name);
        if (v == null) {
            throw new NoSuchFieldException(owner.getName() + "." + name);
        }
        return v;
    }

    private static Object readStaticOrNull(Class<?> owner, String name) {
        Field f = findField(owner, name);
        if (f == null) {
            return null;
        }
        try {
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Field findField(Class<?> owner, String name) {
        for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // 继续找父类
            }
        }
        return null;
    }

    private static String simpleName(Class<?> c) {
        return c.getSimpleName();
    }

    private static String minecraftVersion() {
        try {
            return Bukkit.getMinecraftVersion();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    // ---------------------------------------------------------------- 自检

    /** 用真实 NMS 类构造三个包，并按服务端自己的编码器序列化，返回可读的十六进制。 */
    List<String> selfTest() throws Exception {
        List<String> out = new ArrayList<>();
        UUID id = UUID.nameUUIDFromBytes("locatorbar:selftest".getBytes(StandardCharsets.UTF_8));

        Object icon = icon("minecraft:default", 0x00FF00);
        Object add = packetTrack(id, icon, 0, 64, 0);
        Object upd = packetUpdate(id, icon, 16, 70, -32);
        Object remove = packetUntrack(id);

        out.add("server  = " + serverVersion + " / " + safeBukkitVersion());
        out.add("bridge  = " + describe());
        out.add("icon    = " + iconSummary(icon));
        out.add("ICON    = " + hexOfCodec(readStaticOrNull(iconClass, "STREAM_CODEC"), icon));
        out.add("TRACK   = " + hexOfPacket(add));
        out.add("UPDATE  = " + hexOfPacket(upd));
        out.add("UNTRACK = " + hexOfPacket(remove));
        return out;
    }

    String describe() {
        String packet;
        if (addPosition != null) {
            packet = "factory(" + addPosition.getName() + ")";
        } else {
            packet = "canonical(" + packetCtor.getDeclaringClass().getSimpleName() + ")";
        }
        return "mc=" + serverVersion + " icon=" + iconMaker.describe() + " packet=" + packet;
    }

    private String iconSummary(Object icon) {
        String style = String.valueOf(readAccessor(icon, "style"));
        String color = String.valueOf(readAccessor(icon, "color"));
        return "style=" + style + " color=" + color;
    }

    private Object readAccessor(Object icon, String name) {
        try {
            for (Method m : iconClass.getMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == 0) {
                    return m.invoke(icon);
                }
            }
            Field f = findField(iconClass, name);
            if (f != null) {
                f.setAccessible(true);
                return f.get(icon);
            }
        } catch (Throwable ignored) {
            // 读不到就返回 null，自检不因展示失败而中断
        }
        return null;
    }

    private String hexOfPacket(Object packet) {
        String s = hexOfCodec(readStaticOrNull(packetClass, "STREAM_CODEC"), packet);
        if (s != null) {
            return s;
        }
        // 退回：operation 与 waypoint 各自编码（26.3 旧路径）
        Object opCodec = readStaticOrNull(operationClass, "STREAM_CODEC");
        Object wpCodec = readStaticOrNull(trackedClass, "STREAM_CODEC");
        if (opCodec != null && wpCodec != null) {
            try {
                Object operation = zeroArg(packet, "operation");
                Object waypoint = zeroArg(packet, "waypoint");
                String a = hexOfCodec(opCodec, operation);
                String b = hexOfCodec(wpCodec, waypoint);
                if (a != null && b != null) {
                    return a + " " + b;
                }
            } catch (Throwable ignored) {
                // 落到下面
            }
        }
        return "<编码器不可用>";
    }

    private Object zeroArg(Object target, String name) throws Exception {
        for (Method m : target.getClass().getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == 0) {
                m.setAccessible(true);
                return m.invoke(target);
            }
        }
        throw new NoSuchMethodException(name);
    }

    private String hexOfCodec(Object codec, Object value) {
        if (codec == null || value == null) {
            return null;
        }
        try {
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
        } catch (Throwable t) {
            return null;
        }
    }

    private static String safeBukkitVersion() {
        try {
            return Bukkit.getBukkitVersion();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    // ---------------------------------------------------------------- 工具

    private enum ColorKind { OPTIONAL, OPTIONAL_INT, INTEGER, INT }

    private interface IconMaker {
        Object make(Object style, Integer rgb) throws Exception;

        String describe();
    }

    private record PacketMethod(Method method, Class<?> idType) {
    }

    private record SendHandle(Method getHandle, Field connection, Method send) {
    }

    private static ColorKind colorKind(Class<?> type) {
        if (type == Optional.class) {
            return ColorKind.OPTIONAL;
        }
        if (type == OptionalInt.class) {
            return ColorKind.OPTIONAL_INT;
        }
        if (type == Integer.class) {
            return ColorKind.INTEGER;
        }
        if (type == int.class) {
            return ColorKind.INT;
        }
        return null;
    }

    private static Object colorValue(ColorKind kind, Integer rgb) {
        return switch (kind) {
            case OPTIONAL -> rgb == null ? Optional.empty() : Optional.of(rgb);
            case OPTIONAL_INT -> rgb == null ? OptionalInt.empty() : OptionalInt.of(rgb);
            case INTEGER -> rgb;
            case INT -> rgb == null ? -1 : rgb;
        };
    }

    // ---------------------------------------------------------------- 日志

    private void warnOnce(String key, String message) {
        if (warnedOnce.add(key)) {
            log.warning(message);
        }
    }

    private void warn(String stage, Throwable t) {
        failures++;
        long now = System.currentTimeMillis();
        if (now - lastWarnAt > 10_000L) {
            lastWarnAt = now;
            log.log(Level.WARNING, "waypoint 发包失败(" + stage + ")，累计 " + failures + " 次", t);
        }
    }
}
