// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.host;

import io.github.wjiangzhi.zakobakadsl.model.ServerState;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SlpProbeTest {

    @Test
    void parsesHostAndPort() {
        Optional<SlpProbe.Target> target = SlpProbe.Target.parse("127.0.0.1:25565");
        assertTrue(target.isPresent());
        assertEquals("127.0.0.1", target.get().host());
        assertEquals(25565, target.get().port());
    }

    @Test
    void acceptsIpv6InBrackets() {
        Optional<SlpProbe.Target> target = SlpProbe.Target.parse("[::1]:25566");
        assertTrue(target.isPresent());
        assertEquals("::1", target.get().host());
        assertEquals(25566, target.get().port());
    }

    @Test
    void rejectsMalformedAddresses() {
        assertTrue(SlpProbe.Target.parse("example.org").isEmpty());
        assertTrue(SlpProbe.Target.parse("example.org:").isEmpty());
        assertTrue(SlpProbe.Target.parse("example.org:0").isEmpty());
        assertTrue(SlpProbe.Target.parse("example.org:99999").isEmpty());
        assertTrue(SlpProbe.Target.parse(":25565").isEmpty());
        assertTrue(SlpProbe.Target.parse("example.org:abc").isEmpty());
        assertTrue(SlpProbe.Target.parse("::1").isEmpty());
        assertTrue(SlpProbe.Target.parse("2001:db8::1").isEmpty());
        assertTrue(SlpProbe.Target.parse("[::1]").isEmpty());
        assertTrue(SlpProbe.Target.parse("[]:25565").isEmpty());
    }

    @Test
    void disabledOrMalformedConfigurationYieldsNoProbe() {
        assertTrue(SlpProbe.create("", 5_000).isEmpty());
        assertTrue(SlpProbe.create("broken", 5_000).isEmpty());
        assertTrue(SlpProbe.create("::1", 5_000).isEmpty());
        assertTrue(SlpProbe.create("127.0.0.1:25565", 5_000).isPresent());
    }

    @Test
    void extractsOnlineCountFromPlayersObjectIgnoringMotdAndNestedFields() throws IOException {
        String json = """
            {
              "version": { "name": "1.20.4", "protocol": 765 },
              "description": {
                "text": "Welcome! \\"online\\": 999 and \\"players\\": {\\"online\\": 888} trailing\\\\",
                "players": { "online": 777 }
              },
              "players": {
                "max": 20,
                "sample": [
                  { "name": "evil \\"online\\": 666", "online": 555 }
                ],
                "online": 12
              }
            }
            """;
        assertEquals(12, SlpProbe.extractOnlineCount(json));
        assertThrows(IOException.class, () -> SlpProbe.extractOnlineCount("{\"description\":\"\\\"online\\\": 3\"}"));
    }

    @Test
    void probesLoopbackAndUsesMonotonicClockForCacheStaleness() throws Exception {
        String payloadJson = "{\"description\":{\"text\":\"\\\"online\\\": 99\"},\"players\":{\"max\":10,\"online\":4}}";
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread responder = new Thread(() -> {
                try (Socket client = server.accept()) {
                    DataInputStream in = new DataInputStream(client.getInputStream());
                    int handshakeLen = readVarInt(in);
                    in.skipNBytes(handshakeLen);
                    int statusReqLen = readVarInt(in);
                    in.skipNBytes(statusReqLen);

                    byte[] jsonBytes = payloadJson.getBytes(StandardCharsets.UTF_8);
                    ByteArrayOutputStream body = new ByteArrayOutputStream();
                    writeVarInt(body, 0);
                    writeVarInt(body, jsonBytes.length);
                    body.write(jsonBytes);

                    ByteArrayOutputStream packet = new ByteArrayOutputStream();
                    writeVarInt(packet, body.size());
                    body.writeTo(packet);

                    OutputStream out = client.getOutputStream();
                    out.write(packet.toByteArray());
                    out.flush();
                } catch (IOException ignored) {
                }
            }, "test-slp-server");
            responder.setDaemon(true);
            responder.start();

            // 刻意从负数/零附近的 nanoTime 开始，验证不依赖正数时间戳或墙上时钟
            AtomicLong nanos = new AtomicLong(-5_000_000_000L);
            SlpProbe.Target target = new SlpProbe.Target("127.0.0.1", server.getLocalPort());
            try (SlpProbe probe = new SlpProbe(target, 1_000L, nanos::get)) {
                assertFalse(probe.read().available());
                probe.probeOnce();

                ServerState fresh = probe.read();
                assertTrue(fresh.available());
                assertEquals(4, fresh.onlineCount());

                nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(3_000L));
                assertTrue(probe.read().available(), "exact 3x interval is still valid");

                nanos.addAndGet(1L);
                assertFalse(probe.read().available(), "past 3x interval must expire");
            }
            responder.join(2_000L);
        }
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
        throw new IOException("varint too long");
    }
}
