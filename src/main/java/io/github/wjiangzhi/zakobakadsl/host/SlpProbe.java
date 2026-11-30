// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.host;

import io.github.wjiangzhi.zakobakadsl.model.ServerState;
import io.github.wjiangzhi.zakobakadsl.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Server List Ping 回退：只在宿主没有提供 {@code GameContext} 且显式配置了地址时启用。
 *
 * <p>查询在独立的守护线程上周期性执行，读取端只取缓存，绝不阻塞调度线程。
 * 只解析在线人数；SLP 无法判断世界是否加载，因此一次成功响应即视为服务器已就绪。
 */
public final class SlpProbe implements ServerStateService.Port, AutoCloseable {
    private static final int TIMEOUT_MILLIS = 2_000;
    private static final int MAX_RESPONSE_BYTES = 1 << 20;

    private final Target target;
    private final long intervalMillis;
    private final LongSupplier nanoClock;
    private final ScheduledExecutorService worker;
    private volatile ServerState cached = ServerState.unavailable();
    private volatile long lastSuccessNanos;
    private volatile boolean hasSuccess;
    private volatile boolean reportedFailure;

    private SlpProbe(Target target, long intervalMillis) {
        this(target, intervalMillis, System::nanoTime);
    }

    SlpProbe(Target target, long intervalMillis, LongSupplier nanoClock) {
        this.target = target;
        this.intervalMillis = intervalMillis;
        this.nanoClock = nanoClock;
        this.worker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ZakoBakADSL SLP probe");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 解析 {@code host:port} 并创建探针。
     *
     * @return 配置为空时返回空值；格式非法时记录告警并返回空值
     */
    public static Optional<SlpProbe> create(String spec, long intervalMillis) {
        if (spec == null || spec.isBlank()) return Optional.empty();
        Optional<Target> target = Target.parse(spec.trim());
        if (target.isEmpty()) {
            Log.warn("server.slpFallback must look like host:port, found '" + spec + "'; the fallback is disabled");
            return Optional.empty();
        }
        return Optional.of(new SlpProbe(target.get(), Math.max(1_000L, intervalMillis)));
    }

    public void start() {
        worker.scheduleWithFixedDelay(this::probe, 0, intervalMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public ServerState read() {
        if (!hasSuccess) return ServerState.unavailable();
        long elapsedNanos = nanoClock.getAsLong() - lastSuccessNanos;
        if (elapsedNanos > TimeUnit.MILLISECONDS.toNanos(intervalMillis * 3)) {
            // 探针连续失败：状态过期即视为不可用，而不是沿用旧人数。
            return ServerState.unavailable();
        }
        return cached;
    }

    void probeOnce() {
        probe();
    }

    private void probe() {
        try {
            int online = queryOnline();
            cached = new ServerState(true, online, true, true);
            lastSuccessNanos = nanoClock.getAsLong();
            hasSuccess = true;
            reportedFailure = false;
        } catch (IOException | RuntimeException failure) {
            if (!reportedFailure) {
                reportedFailure = true;
                Log.warn("Server List Ping failed for {0}:{1}: {2}", target.host(), target.port(),
                    failure.getClass().getSimpleName());
            }
        }
    }

    private int queryOnline() throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(target.host(), target.port()), TIMEOUT_MILLIS);
            socket.setSoTimeout(TIMEOUT_MILLIS);
            OutputStream out = socket.getOutputStream();
            byte[] handshake = handshakePacket(target.host(), target.port());
            out.write(handshake);
            out.write(new byte[]{0x01, 0x00});
            out.flush();

            DataInputStream in = new DataInputStream(socket.getInputStream());
            int length = readVarInt(in);
            if (length <= 0 || length > MAX_RESPONSE_BYTES) {
                throw new IOException("invalid SLP response length: " + length);
            }
            int packetId = readVarInt(in);
            if (packetId != 0) throw new IOException("unexpected SLP packet id: " + packetId);
            int jsonLength = readVarInt(in);
            if (jsonLength < 0 || jsonLength > MAX_RESPONSE_BYTES) {
                throw new IOException("invalid SLP payload length: " + jsonLength);
            }
            byte[] payload = new byte[jsonLength];
            in.readFully(payload);
            return extractOnlineCount(new String(payload, StandardCharsets.UTF_8));
        }
    }

    /**
     * 从 SLP JSON 响应中提取顶层 {@code "players"} 对象内的 {@code "online"} 整数值。
     *
     * <p>跳过字符串转义与其它嵌套结构，避免 MOTD（{@code description}）或玩家样例中的
     * {@code "players"} / {@code "online"} 文本误匹配。
     */
    static int extractOnlineCount(String json) throws IOException {
        if (json == null) throw new IOException("SLP response is empty");
        JsonScanner scanner = new JsonScanner(json);
        scanner.skipWhitespace();
        scanner.expect('{');
        scanner.skipWhitespace();
        if (scanner.tryConsume('}')) throw new IOException("SLP response has no player count");
        while (true) {
            String key = scanner.readString();
            scanner.skipWhitespace();
            scanner.expect(':');
            scanner.skipWhitespace();
            if ("players".equals(key)) {
                return scanner.readPlayersOnline();
            }
            scanner.skipValue();
            scanner.skipWhitespace();
            if (scanner.tryConsume(',')) {
                scanner.skipWhitespace();
                continue;
            }
            scanner.expect('}');
            break;
        }
        throw new IOException("SLP response has no player count");
    }

    private static byte[] handshakePacket(String host, int port) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x00); // packet id
        writeVarInt(body, -1); // protocol version: -1 = "just asking for status"
        byte[] hostBytes = host.getBytes(StandardCharsets.UTF_8);
        writeVarInt(body, hostBytes.length);
        body.write(hostBytes);
        body.write((port >>> 8) & 0xFF);
        body.write(port & 0xFF);
        writeVarInt(body, 1); // next state: status

        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        writeVarInt(packet, body.size());
        body.writeTo(packet);
        return packet.toByteArray();
    }

    private static void writeVarInt(OutputStream out, int value) throws IOException {
        while (true) {
            int bits = value & 0x7F;
            value >>>= 7;
            if (value == 0) {
                out.write(bits);
                return;
            }
            out.write(bits | 0x80);
        }
    }

    private static int readVarInt(DataInputStream in) throws IOException {
        int result = 0;
        for (int shift = 0; shift < 32; shift += 7) {
            int bits = in.readUnsignedByte();
            result |= (bits & 0x7F) << shift;
            if ((bits & 0x80) == 0) return result;
        }
        throw new IOException("varint is too long");
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }

    private static final class JsonScanner {
        private final String text;
        private int pos;

        private JsonScanner(String text) {
            this.text = text;
        }

        private void skipWhitespace() {
            while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) pos++;
        }

        private boolean tryConsume(char expected) {
            if (pos < text.length() && text.charAt(pos) == expected) {
                pos++;
                return true;
            }
            return false;
        }

        private void expect(char expected) throws IOException {
            if (!tryConsume(expected)) {
                throw new IOException("expected '" + expected + "' in SLP JSON");
            }
        }

        private int readPlayersOnline() throws IOException {
            expect('{');
            skipWhitespace();
            if (tryConsume('}')) throw new IOException("SLP response has no player count");
            while (true) {
                String key = readString();
                skipWhitespace();
                expect(':');
                skipWhitespace();
                if ("online".equals(key)) {
                    return readNonNegativeInt();
                }
                skipValue();
                skipWhitespace();
                if (tryConsume(',')) {
                    skipWhitespace();
                    continue;
                }
                expect('}');
                break;
            }
            throw new IOException("SLP response has no player count");
        }

        private int readNonNegativeInt() throws IOException {
            int start = pos;
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c >= '0' && c <= '9') pos++;
                else break;
            }
            if (pos == start) throw new IOException("SLP online count is not a non-negative integer");
            if (pos < text.length()) {
                char next = text.charAt(pos);
                if (next == '.' || next == 'e' || next == 'E') {
                    throw new IOException("SLP online count is not an integer");
                }
            }
            try {
                return Integer.parseInt(text.substring(start, pos));
            } catch (NumberFormatException overflow) {
                throw new IOException("SLP online count overflows int", overflow);
            }
        }

        private String readString() throws IOException {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') return out.toString();
                if (c == '\\') {
                    if (pos >= text.length()) throw new IOException("unterminated escape in SLP JSON");
                    char esc = text.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> out.append(esc);
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case 'u' -> {
                            if (pos + 4 > text.length()) throw new IOException("invalid unicode escape in SLP JSON");
                            try {
                                int code = Integer.parseInt(text.substring(pos, pos + 4), 16);
                                out.append((char) code);
                                pos += 4;
                            } catch (NumberFormatException invalid) {
                                throw new IOException("invalid unicode escape in SLP JSON", invalid);
                            }
                        }
                        default -> out.append(esc);
                    }
                } else {
                    out.append(c);
                }
            }
            throw new IOException("unterminated string in SLP JSON");
        }

        private void skipString() throws IOException {
            expect('"');
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') return;
                if (c == '\\') {
                    if (pos >= text.length()) throw new IOException("unterminated escape in SLP JSON");
                    char esc = text.charAt(pos++);
                    if (esc == 'u') {
                        if (pos + 4 > text.length()) throw new IOException("invalid unicode escape in SLP JSON");
                        pos += 4;
                    }
                }
            }
            throw new IOException("unterminated string in SLP JSON");
        }

        private void skipValue() throws IOException {
            skipWhitespace();
            if (pos >= text.length()) throw new IOException("unexpected end of SLP JSON");
            char first = text.charAt(pos);
            if (first == '"') {
                skipString();
                return;
            }
            if (first == '{' || first == '[') {
                int depth = 0;
                while (pos < text.length()) {
                    char c = text.charAt(pos);
                    if (c == '"') {
                        skipString();
                        continue;
                    }
                    pos++;
                    if (c == '{' || c == '[') {
                        depth++;
                    } else if (c == '}' || c == ']') {
                        depth--;
                        if (depth == 0) return;
                        if (depth < 0) throw new IOException("mismatched bracket in SLP JSON");
                    }
                }
                throw new IOException("unterminated container in SLP JSON");
            }
            int start = pos;
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c == ',' || c == '}' || c == ']' || Character.isWhitespace(c)) break;
                pos++;
            }
            if (pos == start) throw new IOException("unexpected token in SLP JSON");
        }
    }

    /** {@code host:port}，IPv6 地址必须使用 {@code [host]:port} 方括号写法。 */
    public record Target(String host, int port) {
        public static Optional<Target> parse(String text) {
            if (text == null) return Optional.empty();
            String trimmed = text.trim();
            if (trimmed.isEmpty()) return Optional.empty();
            String host;
            String portPart;
            if (trimmed.startsWith("[")) {
                int close = trimmed.indexOf(']');
                if (close <= 1 || close + 1 >= trimmed.length() || trimmed.charAt(close + 1) != ':') {
                    return Optional.empty();
                }
                host = trimmed.substring(1, close).trim();
                portPart = trimmed.substring(close + 2).trim();
                if (host.indexOf('[') >= 0 || host.indexOf(']') >= 0) return Optional.empty();
            } else {
                if (trimmed.indexOf('[') >= 0 || trimmed.indexOf(']') >= 0) return Optional.empty();
                int firstColon = trimmed.indexOf(':');
                int lastColon = trimmed.lastIndexOf(':');
                // 未加方括号的 IPv6（如 ::1）含多个冒号，拒绝歧义解析
                if (firstColon <= 0 || firstColon != lastColon || lastColon == trimmed.length() - 1) {
                    return Optional.empty();
                }
                host = trimmed.substring(0, firstColon).trim();
                portPart = trimmed.substring(firstColon + 1).trim();
            }
            if (host.isEmpty() || containsWhitespace(host) || portPart.isEmpty()) return Optional.empty();
            try {
                int port = Integer.parseInt(portPart);
                if (port < 1 || port > 65_535) return Optional.empty();
                return Optional.of(new Target(host, port));
            } catch (NumberFormatException invalid) {
                return Optional.empty();
            }
        }

        private static boolean containsWhitespace(String text) {
            for (int i = 0; i < text.length(); i++) {
                if (Character.isWhitespace(text.charAt(i))) return true;
            }
            return false;
        }
    }
}
