package com.github.catvod.spider;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.UUID;

/**
 * 央视频匿名取票 cKey 生成，移植自 ysp 的 YspCKey.kt（QQ TEA 8 字节反馈模式）。
 */
class YspCKey {

    static class Ticket {
        final String cKey;
        final String guid;
        final long timestamp;
        final String flowId;

        Ticket(String cKey, String guid, long timestamp, String flowId) {
            this.cKey = cKey;
            this.guid = guid;
            this.timestamp = timestamp;
            this.flowId = flowId;
        }
    }

    private static final byte[] CKEY_TEA_KEY = hex("59b2f7cf725ef43c34fdd7c123411ed3");
    private static final byte[] GUARD_TEA_KEY = hex("110DBEC10C23E7D2E56A1CAD6914EF1B");
    private static final byte[] CKEY_XOR = {(byte) 0x84, 0x2e, (byte) 0xed, 0x08, (byte) 0xf0, 0x66, (byte) 0xe6, (byte) 0xea, 0x48, (byte) 0xb4, (byte) 0xca, (byte) 0xa9, (byte) 0x91, (byte) 0xed, 0x6f, (byte) 0xf3};
    private static final byte[] GUARD_XOR = {(byte) 0xb3, (byte) 0xc9, 0x53, (byte) 0xa0, 0x69, 0x13, (byte) 0xad, 0x4d};
    private static final SecureRandom RANDOM = new SecureRandom();

    static Ticket create(String channelId) {
        long timestamp = System.currentTimeMillis() / 1000;
        String guid = hexLower(randomBytes(16));
        String uid = hexUpper(randomBytes(4));
        String flowId = UUID.randomUUID().toString().toUpperCase() + "_4330403";

        // guard
        ByteArrayOutputStream guardBody = new ByteArrayOutputStream();
        u32be(guardBody, (int) timestamp);
        lp(guardBody, tail5(guid));
        lp(guardBody, tail5("null"));
        lp(guardBody, tail5("null"));
        lp(guardBody, "-1");
        ByteArrayOutputStream plainOut = new ByteArrayOutputStream();
        lp(plainOut, guardBody.toByteArray());
        byte[] plain = plainOut.toByteArray();
        byte[] guardEnc = concat(teaPacket(plain, GUARD_TEA_KEY), u32beBytes(checksum(plain)));
        for (int i = 0; i < guardEnc.length; i++) guardEnc[i] ^= GUARD_XOR[i & 7];
        String guard = hexUpper(guardEnc);

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        write(body, hex("0000004200000004000004d2"));
        u32be(body, 4330403);
        u32be(body, 0);
        u32be(body, (int) timestamp);
        lp(body, "dcgh");
        lp(body, "_zj1A5Gh6QYcxWjIUGos2w==");
        lp(body, "V8.22.1035.3031");
        lp(body, channelId);
        lp(body, guid);
        u32be(body, 1);
        u32be(body, 1);
        lp(body, uid);
        lp(body, "nil");
        lp(body, "57eab0c4-2c58-44c6-8ae9-dd2757525dc5");
        lp(body, "nil");
        lp(body, "v0.1.000");
        lp(body, "com.cctv.yangshipin.app.iphone");
        lp(body, "4330403");
        lp(body, "ex_json_bus");
        lp(body, "ex_json_vs");
        lp(body, guard);
        byte[] bodyBytes = body.toByteArray();
        ByteArrayOutputStream packetOut = new ByteArrayOutputStream();
        u16be(packetOut, bodyBytes.length);
        write(packetOut, bodyBytes);
        byte[] packet = packetOut.toByteArray();
        int sum = checksum(packet);
        packet[18] = (byte) (sum >>> 24);
        packet[19] = (byte) (sum >>> 16);
        packet[20] = (byte) (sum >>> 8);
        packet[21] = (byte) sum;

        byte[] enc = concat(teaPacket(packet, CKEY_TEA_KEY), u32beBytes(checksum(packet)));
        for (int i = 0; i < enc.length; i++) enc[i] ^= CKEY_XOR[i & 15];
        String b64 = Base64.encodeToString(enc, Base64.NO_WRAP)
                .replace('+', '_').replace('/', '-').replaceAll("=+$", "");
        return new Ticket("--01" + b64, guid, timestamp, flowId);
    }

    private static byte[] teaPacket(byte[] input, byte[] key) {
        int padLen = (8 - ((input.length + 10) % 8)) % 8;
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        plain.write((RANDOM.nextInt(256) & 0xF8) | padLen);
        write(plain, randomBytes(padLen));
        write(plain, randomBytes(2));
        write(plain, input);
        write(plain, new byte[7]);
        byte[] data = plain.toByteArray();
        byte[] out = new byte[data.length];
        byte[] prevPlain = new byte[8];
        byte[] prevCipher = new byte[8];
        for (int off = 0; off < data.length; off += 8) {
            byte[] mixed = new byte[8];
            for (int i = 0; i < 8; i++) mixed[i] = (byte) (data[off + i] ^ prevCipher[i]);
            byte[] enc = teaBlock(mixed, key);
            byte[] cipher = new byte[8];
            for (int i = 0; i < 8; i++) cipher[i] = (byte) (enc[i] ^ prevPlain[i]);
            System.arraycopy(cipher, 0, out, off, 8);
            prevPlain = mixed;
            prevCipher = cipher;
        }
        return out;
    }

    private static byte[] teaBlock(byte[] block, byte[] key) {
        int y = u32beAt(block, 0);
        int z = u32beAt(block, 4);
        int k0 = u32beAt(key, 0), k1 = u32beAt(key, 4), k2 = u32beAt(key, 8), k3 = u32beAt(key, 12);
        int sum = 0;
        for (int i = 0; i < 16; i++) {
            sum += 0x9e3779b9;
            y += ((z << 4) + k0) ^ (z + sum) ^ ((z >>> 5) + k1);
            z += ((y << 4) + k2) ^ (y + sum) ^ ((y >>> 5) + k3);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        u32be(out, y);
        u32be(out, z);
        return out.toByteArray();
    }

    private static int checksum(byte[] buf) {
        int v = 0;
        for (byte b : buf) v = (0x83 * v + (b & 0xFF)) & 0x7FFFFFFF;
        return v;
    }

    private static String tail5(String s) {
        return s.length() >= 5 ? s.substring(s.length() - 5) : "";
    }

    private static void lp(ByteArrayOutputStream out, String s) {
        lp(out, s.getBytes(StandardCharsets.UTF_8));
    }

    private static void lp(ByteArrayOutputStream out, byte[] bytes) {
        u16be(out, bytes.length);
        write(out, bytes);
    }

    private static void u16be(ByteArrayOutputStream out, int v) {
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void u32be(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static byte[] u32beBytes(int v) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        u32be(out, v);
        return out.toByteArray();
    }

    private static int u32beAt(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 24) | ((buf[off + 1] & 0xFF) << 16) | ((buf[off + 2] & 0xFF) << 8) | (buf[off + 3] & 0xFF);
    }

    private static void write(ByteArrayOutputStream out, byte[] bytes) {
        out.write(bytes, 0, bytes.length);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] randomBytes(int n) {
        byte[] bytes = new byte[n];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String hexLower(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }

    private static String hexUpper(byte[] bytes) {
        return hexLower(bytes).toUpperCase();
    }
}
