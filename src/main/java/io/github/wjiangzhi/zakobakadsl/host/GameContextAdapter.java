// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.host;

import io.github.wjiangzhi.zakobakadsl.model.ServerEventType;
import io.github.wjiangzhi.zakobakadsl.model.ServerState;
import io.github.wjiangzhi.zakobakadsl.util.Log;
import io.github.zct_studio.barusikozako.api.GameContext;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 把宿主的 {@link GameContext} 适配成状态端口。
 *
 * <p>五个读取方法直接调用；服务器事件回调是可选的：宿主若提供
 * {@code subscribeServerEvents(listener)}，这里用动态代理注册，宿主未提供时静默退回
 * “由调度器轮询人数并自行判定边沿”，两者都能得到正确的 {@code server.empty} /
 * {@code server.occupied}。
 *
 * <p>本类只在宿主交付了 GameContext 之后才会被加载，旧宿主不会触及这里的类型。
 */
public final class GameContextAdapter implements ServerStateService.Port, AutoCloseable {
    private static final String SUBSCRIBE_METHOD = "subscribeServerEvents";

    private final GameContext context;
    private Object subscription;

    public GameContextAdapter(GameContext context) {
        this.context = context;
    }

    @Override
    public ServerState read() {
        return new ServerState(true, context.getOnlinePlayerCount(), context.isDedicatedServer(),
            context.isWorldLoaded());
    }

    /**
     * 尝试注册宿主事件回调。
     *
     * @return 是否成功注册（false 表示需要依赖轮询判定边沿）
     */
    public boolean subscribeEvents(Consumer<ServerEventType> sink) {
        Method method = findSubscribeMethod();
        if (method == null) return false;
        Class<?> listenerType = method.getParameterTypes()[0];
        if (!listenerType.isInterface()) return false;
        Object listener = Proxy.newProxyInstance(listenerType.getClassLoader(), new Class<?>[]{listenerType},
            (proxy, invoked, args) -> {
                switch (invoked.getName()) {
                    case "onServerStarted" -> sink.accept(ServerEventType.SERVER_STARTED);
                    case "onServerEmpty" -> sink.accept(ServerEventType.SERVER_EMPTY);
                    case "onServerOccupied" -> sink.accept(ServerEventType.SERVER_OCCUPIED);
                    case "toString" -> {
                        return "ZakoBakADSL server event listener";
                    }
                    case "hashCode" -> {
                        return System.identityHashCode(proxy);
                    }
                    case "equals" -> {
                        return proxy == (args == null || args.length == 0 ? null : args[0]);
                    }
                    default -> {
                        return defaultValue(invoked.getReturnType());
                    }
                }
                return null;
            });
        try {
            Object result = method.invoke(context, listener);
            if (result instanceof AutoCloseable closeable) subscription = closeable;
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            Log.warn("The host rejected the server event listener; falling back to polling: {0}",
                failure.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 在公共接口上解析订阅方法。
     *
     * <p>宿主的实现类通常是不可访问的内部类（例如适配层里的私有实现），直接反射该类的方法
     * 会在调用时抛出 {@code IllegalAccessException}；改为解析同签名的接口方法，可见性检查
     * 针对公开接口进行，调用才能成功。
     */
    private Method findSubscribeMethod() {
        try {
            for (Method candidate : context.getClass().getMethods()) {
                if (!candidate.getName().equals(SUBSCRIBE_METHOD) || candidate.getParameterCount() != 1) continue;
                Method onInterface = interfaceMethod(context.getClass(), candidate);
                if (onInterface != null) return onInterface;
                Method onPublicClass = publicClassMethod(context.getClass(), candidate);
                if (onPublicClass != null) return onPublicClass;
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 宿主实现不可反射时按“不支持事件回调”处理
        }
        return null;
    }

    private static Method interfaceMethod(Class<?> root, Method candidate) {
        Set<Class<?>> visited = new HashSet<>();
        ArrayDeque<Class<?>> queue = new ArrayDeque<>();
        for (Class<?> current = root; current != null; current = current.getSuperclass()) {
            for (Class<?> iface : current.getInterfaces()) {
                if (visited.add(iface)) queue.add(iface);
            }
        }
        while (!queue.isEmpty()) {
            Class<?> iface = queue.poll();
            if (Modifier.isPublic(iface.getModifiers())) {
                try {
                    return iface.getMethod(candidate.getName(), candidate.getParameterTypes());
                } catch (NoSuchMethodException | RuntimeException ignored) {
                    // 继续遍历父接口
                }
            }
            for (Class<?> parent : iface.getInterfaces()) {
                if (visited.add(parent)) queue.add(parent);
            }
        }
        return null;
    }

    private static Method publicClassMethod(Class<?> root, Method candidate) {
        for (Class<?> current = root; current != null; current = current.getSuperclass()) {
            if (!Modifier.isPublic(current.getModifiers())) continue;
            try {
                Method declared = current.getMethod(candidate.getName(), candidate.getParameterTypes());
                if (Modifier.isPublic(declared.getDeclaringClass().getModifiers())) return declared;
            } catch (NoSuchMethodException | RuntimeException ignored) {
                // 继续向上查找公开父类
            }
        }
        return null;
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return (char) 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return 0;
    }

    @Override
    public void close() {
        Object current = subscription;
        subscription = null;
        if (current instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // 注销失败不影响退出
            }
        }
    }
}
