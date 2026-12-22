package com.meshmessenger.app;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

// MLG1 locked-group wire protocol, exactly as the node-network
// server integration defines it (docs/PROTOCOL.md there):
// MLG1:<base85(header || nonce || ChaCha20-Poly1305 ciphertext+tag)>
// Pure Java, no dependencies: platform ChaCha20-Poly1305 needs
// API 28 and this app supports API 26, so the AEAD, HKDF-SHA256
// and base85 are implemented here and proven against independent
// test vectors in tests/LockedChecks.java.
public final class Mlg1 {
    private Mlg1() {
    }

    public static final String PREFIX = "MLG1:";
    public static final int KIND_UPLINK = 1;
    public static final int KIND_DOWNLINK = 2;
    public static final int KIND_KEY_UPDATE = 3;
    public static final int MAX_PLAINTEXT = 114;
    public static final int MAX_DOWNLINK_TEXT = 108;

    public static final class Envelope {
        public int kind;
        public byte[] groupTag;
        public int memberId;
        public int epoch;
        public long counter;
        public byte[] nonce;
        public byte[] ciphertext; // includes 16-byte Poly1305 tag
        public byte[] header;
    }

    public static boolean isEnvelopeText(String text) {
        return text != null && text.startsWith(PREFIX);
    }

    // ---- keys ----------------------------------------------------

    static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            byte[] realSalt = salt == null ? new byte[32] : salt;
            mac.init(new SecretKeySpec(realSalt, "HmacSHA256"));
            byte[] prk = mac.doFinal(ikm);
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            mac.update(info);
            mac.update((byte) 1);
            return mac.doFinal(); // 32 bytes, one expand block
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] concat(byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) {
            len += p.length;
        }
        byte[] out = new byte[len];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    private static byte[] u16(int v) {
        return new byte[]{(byte) (v >> 8), (byte) v};
    }

    public static byte[] uplinkKey(byte[] groupKey, byte[] memberSecret,
                                   byte[] groupTag, int memberId, int epoch) {
        return hkdf(memberSecret, groupKey, concat(
                "mlg1/uplink/".getBytes(StandardCharsets.UTF_8),
                groupTag, u16(memberId), u16(epoch)));
    }

    public static byte[] downlinkKey(byte[] groupKey, byte[] groupTag,
                                     int epoch) {
        return hkdf(groupKey, null, concat(
                "mlg1/downlink/".getBytes(StandardCharsets.UTF_8),
                groupTag, u16(epoch)));
    }

    public static byte[] keyUpdateKey(byte[] memberSecret, byte[] groupTag,
                                      int memberId, int epoch) {
        return hkdf(memberSecret, null, concat(
                "mlg1/key-update/".getBytes(StandardCharsets.UTF_8),
                groupTag, u16(memberId), u16(epoch)));
    }

    // ---- seal / open ----------------------------------------------

    private static byte[] header(int kind, byte[] groupTag, int memberId,
                                 int epoch, long counter) {
        byte[] h = new byte[14];
        h[0] = 1;
        h[1] = (byte) kind;
        System.arraycopy(groupTag, 0, h, 2, 4);
        h[6] = (byte) (memberId >> 8);
        h[7] = (byte) memberId;
        h[8] = (byte) (epoch >> 8);
        h[9] = (byte) epoch;
        h[10] = (byte) (counter >> 24);
        h[11] = (byte) (counter >> 16);
        h[12] = (byte) (counter >> 8);
        h[13] = (byte) counter;
        return h;
    }

    public static String seal(int kind, byte[] groupTag, int memberId,
                              int epoch, long counter, byte[] key,
                              byte[] plaintext) {
        byte[] nonce = new byte[12];
        new SecureRandom().nextBytes(nonce);
        return sealWithNonce(kind, groupTag, memberId, epoch, counter,
                key, plaintext, nonce);
    }

    static String sealWithNonce(int kind, byte[] groupTag, int memberId,
                                int epoch, long counter, byte[] key,
                                byte[] plaintext, byte[] nonce) {
        if (groupTag == null || groupTag.length != 4) {
            throw new IllegalArgumentException("group_tag must be 4 bytes");
        }
        if (plaintext.length > MAX_PLAINTEXT) {
            throw new IllegalArgumentException("message too long: "
                    + plaintext.length + " bytes, max " + MAX_PLAINTEXT);
        }
        byte[] header = header(kind, groupTag, memberId, epoch, counter);
        byte[] ct = aeadEncrypt(key, nonce, plaintext, header);
        return PREFIX + b85Encode(concat(header, nonce, ct));
    }

    public static String sealUplink(byte[] groupKey, byte[] memberSecret,
                                    byte[] groupTag, int memberId, int epoch,
                                    long counter, String text) {
        byte[] plain = text.getBytes(StandardCharsets.UTF_8);
        if (plain.length > MAX_PLAINTEXT) {
            throw new IllegalArgumentException("message too long: "
                    + plain.length + " bytes, max " + MAX_PLAINTEXT
                    + " bytes in one locked message");
        }
        return seal(KIND_UPLINK, groupTag, memberId, epoch, counter,
                uplinkKey(groupKey, memberSecret, groupTag, memberId, epoch),
                plain);
    }

    // Returns null when the text is not an MLG1 envelope at all;
    // throws IllegalArgumentException when it claims to be one but
    // is malformed.
    public static Envelope parse(String text) {
        if (!isEnvelopeText(text)) {
            return null;
        }
        byte[] raw = b85Decode(text.substring(PREFIX.length()));
        if (raw.length < 14 + 12 + 16) {
            throw new IllegalArgumentException("envelope too short");
        }
        if (raw[0] != 1) {
            throw new IllegalArgumentException("unsupported envelope version");
        }
        int kind = raw[1] & 0xff;
        if (kind < 1 || kind > 3) {
            throw new IllegalArgumentException("unknown envelope kind");
        }
        Envelope e = new Envelope();
        e.kind = kind;
        e.groupTag = Arrays.copyOfRange(raw, 2, 6);
        e.memberId = ((raw[6] & 0xff) << 8) | (raw[7] & 0xff);
        e.epoch = ((raw[8] & 0xff) << 8) | (raw[9] & 0xff);
        e.counter = ((long) (raw[10] & 0xff) << 24)
                | ((long) (raw[11] & 0xff) << 16)
                | ((long) (raw[12] & 0xff) << 8) | (raw[13] & 0xff);
        e.header = Arrays.copyOfRange(raw, 0, 14);
        e.nonce = Arrays.copyOfRange(raw, 14, 26);
        e.ciphertext = Arrays.copyOfRange(raw, 26, raw.length);
        return e;
    }

    // Returns plaintext, or null when authentication fails.
    public static byte[] open(Envelope e, byte[] key) {
        return aeadDecrypt(key, e.nonce, e.ciphertext, e.header);
    }

    public static final class Downlink {
        public int senderMemberId;
        public long timestamp;
        public String text = "";
    }

    public static Downlink openDownlink(Envelope e, byte[] groupKey) {
        if (e.kind != KIND_DOWNLINK) {
            return null;
        }
        byte[] plain = open(e, downlinkKey(groupKey, e.groupTag, e.epoch));
        if (plain == null || plain.length < 6) {
            return null;
        }
        Downlink d = new Downlink();
        d.senderMemberId = ((plain[0] & 0xff) << 8) | (plain[1] & 0xff);
        d.timestamp = ((long) (plain[2] & 0xff) << 24)
                | ((long) (plain[3] & 0xff) << 16)
                | ((long) (plain[4] & 0xff) << 8) | (plain[5] & 0xff);
        d.text = new String(plain, 6, plain.length - 6,
                StandardCharsets.UTF_8);
        return d;
    }

    public static byte[] openKeyUpdate(Envelope e, byte[] memberSecret) {
        if (e.kind != KIND_KEY_UPDATE) {
            return null;
        }
        byte[] plain = open(e, keyUpdateKey(memberSecret, e.groupTag,
                e.memberId, e.epoch));
        return plain != null && plain.length == 32 ? plain : null;
    }

    // ---- provisioning bundle ---------------------------------------

    public static final class Bundle {
        public byte[] groupTag;
        public String groupTagHex = "";
        public String groupName = "";
        public int epoch;
        public byte[] groupKey;
        public int memberId;
        public String memberName = "";
        public byte[] memberSecret;
    }

    // Validates a pasted provisioning bundle. Returns null and fills
    // error[0] with a plain reason. Secrets are never put in errors.
    public static Bundle parseBundle(String json, String[] error) {
        String s = json == null ? "" : json.trim();
        if (!"mlg1-provisioning".equals(
                NodeServerLogic.jsonString(s, "format"))) {
            error[0] = "That is not a locked-group provisioning bundle.";
            return null;
        }
        Bundle b = new Bundle();
        b.groupTagHex = NodeServerLogic.jsonString(s, "group_tag")
                .toLowerCase(java.util.Locale.ROOT);
        b.groupTag = hexDecode(b.groupTagHex);
        b.groupName = NodeServerLogic.jsonString(s, "group_name");
        b.epoch = (int) NodeServerLogic.jsonLong(s, "epoch", 0);
        b.memberId = (int) NodeServerLogic.jsonLong(s, "member_id", 0);
        b.memberName = NodeServerLogic.jsonString(s, "member_name");
        try {
            b.groupKey = Base64.getDecoder().decode(
                    NodeServerLogic.jsonString(s, "group_key"));
            b.memberSecret = Base64.getDecoder().decode(
                    NodeServerLogic.jsonString(s, "member_secret"));
        } catch (IllegalArgumentException e) {
            error[0] = "That bundle's keys are damaged. Ask for a fresh bundle.";
            return null;
        }
        if (b.groupTag == null || b.groupTag.length != 4
                || b.groupName.isEmpty() || b.epoch < 1 || b.epoch > 0xffff
                || b.memberId < 1 || b.memberId > 0xffff
                || b.groupKey.length != 32 || b.memberSecret.length != 32) {
            error[0] = "That bundle is incomplete or damaged. "
                    + "Ask for a fresh bundle.";
            return null;
        }
        error[0] = "";
        return b;
    }

    public static String hexEncode(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) {
            out.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
        }
        return out.toString();
    }

    public static byte[] hexDecode(String hex) {
        if (hex == null || hex.length() % 2 != 0) {
            return null;
        }
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    // ---- base85 (Python b85 alphabet) -------------------------------

    private static final String B85 =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
            + "abcdefghijklmnopqrstuvwxyz!#$%&()*+-;<=>?@^_`{|}~";

    public static String b85Encode(byte[] data) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < data.length) {
            int remaining = data.length - i;
            long value = 0;
            for (int j = 0; j < 4; j++) {
                value = (value << 8) | (j < remaining ? data[i + j] & 0xff : 0);
            }
            char[] chars = new char[5];
            for (int j = 4; j >= 0; j--) {
                chars[j] = B85.charAt((int) (value % 85));
                value /= 85;
            }
            int take = remaining >= 4 ? 5 : remaining + 1;
            out.append(chars, 0, take);
            i += 4;
        }
        return out.toString();
    }

    public static byte[] b85Decode(String s) {
        if (s.length() % 5 == 1) {
            throw new IllegalArgumentException("invalid base85 length");
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int i = 0;
        while (i < s.length()) {
            int remaining = s.length() - i;
            int take = Math.min(5, remaining);
            long value = 0;
            for (int j = 0; j < 5; j++) {
                int digit = j < take ? B85.indexOf(s.charAt(i + j)) : 84;
                if (digit < 0) {
                    throw new IllegalArgumentException("invalid base85");
                }
                value = value * 85 + digit;
            }
            if (value > 0xffffffffL) {
                throw new IllegalArgumentException("invalid base85 value");
            }
            int bytes = take == 5 ? 4 : take - 1;
            for (int j = 0; j < bytes; j++) {
                out.write((int) (value >> (24 - 8 * j)) & 0xff);
            }
            i += 5;
        }
        return out.toByteArray();
    }

    // ---- ChaCha20-Poly1305 (RFC 8439) ------------------------------

    private static int rotl(int v, int n) {
        return (v << n) | (v >>> (32 - n));
    }

    private static void quarterRound(int[] x, int a, int b, int c, int d) {
        x[a] += x[b]; x[d] = rotl(x[d] ^ x[a], 16);
        x[c] += x[d]; x[b] = rotl(x[b] ^ x[c], 12);
        x[a] += x[b]; x[d] = rotl(x[d] ^ x[a], 8);
        x[c] += x[d]; x[b] = rotl(x[b] ^ x[c], 7);
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    private static byte[] chachaBlock(byte[] key, byte[] nonce, int counter) {
        int[] state = new int[16];
        state[0] = 0x61707865;
        state[1] = 0x3320646e;
        state[2] = 0x79622d32;
        state[3] = 0x6b206574;
        for (int i = 0; i < 8; i++) {
            state[4 + i] = le32(key, i * 4);
        }
        state[12] = counter;
        for (int i = 0; i < 3; i++) {
            state[13 + i] = le32(nonce, i * 4);
        }
        int[] x = state.clone();
        for (int round = 0; round < 10; round++) {
            quarterRound(x, 0, 4, 8, 12);
            quarterRound(x, 1, 5, 9, 13);
            quarterRound(x, 2, 6, 10, 14);
            quarterRound(x, 3, 7, 11, 15);
            quarterRound(x, 0, 5, 10, 15);
            quarterRound(x, 1, 6, 11, 12);
            quarterRound(x, 2, 7, 8, 13);
            quarterRound(x, 3, 4, 9, 14);
        }
        byte[] out = new byte[64];
        for (int i = 0; i < 16; i++) {
            int v = x[i] + state[i];
            out[i * 4] = (byte) v;
            out[i * 4 + 1] = (byte) (v >> 8);
            out[i * 4 + 2] = (byte) (v >> 16);
            out[i * 4 + 3] = (byte) (v >> 24);
        }
        return out;
    }

    private static byte[] chacha20(byte[] key, byte[] nonce, int counter,
                                   byte[] input) {
        byte[] out = new byte[input.length];
        int off = 0;
        int ctr = counter;
        while (off < input.length) {
            byte[] block = chachaBlock(key, nonce, ctr++);
            int take = Math.min(64, input.length - off);
            for (int i = 0; i < take; i++) {
                out[off + i] = (byte) (input[off + i] ^ block[i]);
            }
            off += take;
        }
        return out;
    }

    private static final BigInteger POLY_P =
            BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5));

    private static byte[] poly1305(byte[] msg, byte[] key32) {
        byte[] rBytes = Arrays.copyOfRange(key32, 0, 16);
        rBytes[3] &= 15;
        rBytes[7] &= 15;
        rBytes[11] &= 15;
        rBytes[15] &= 15;
        rBytes[4] &= (byte) 252;
        rBytes[8] &= (byte) 252;
        rBytes[12] &= (byte) 252;
        BigInteger r = new BigInteger(1, reversed(rBytes));
        BigInteger s = new BigInteger(1,
                reversed(Arrays.copyOfRange(key32, 16, 32)));
        BigInteger acc = BigInteger.ZERO;
        int off = 0;
        while (off < msg.length) {
            int take = Math.min(16, msg.length - off);
            byte[] block = Arrays.copyOfRange(msg, off, off + take);
            BigInteger n = new BigInteger(1, reversed(block))
                    .add(BigInteger.ONE.shiftLeft(8 * take));
            acc = acc.add(n).multiply(r).mod(POLY_P);
            off += take;
        }
        BigInteger tag = acc.add(s).mod(BigInteger.ONE.shiftLeft(128));
        byte[] tagBytes = tag.toByteArray();
        byte[] out = new byte[16];
        for (int i = 0; i < tagBytes.length && i < 16; i++) {
            out[i] = tagBytes[tagBytes.length - 1 - i];
        }
        return out;
    }

    private static byte[] reversed(byte[] b) {
        byte[] out = new byte[b.length];
        for (int i = 0; i < b.length; i++) {
            out[i] = b[b.length - 1 - i];
        }
        return out;
    }

    private static byte[] aeadMacData(byte[] aad, byte[] ciphertext) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(aad, 0, aad.length);
        for (int i = aad.length % 16; i != 0 && i < 16; i++) {
            out.write(0);
        }
        out.write(ciphertext, 0, ciphertext.length);
        for (int i = ciphertext.length % 16; i != 0 && i < 16; i++) {
            out.write(0);
        }
        for (int i = 0; i < 8; i++) {
            out.write((int) (((long) aad.length >> (8 * i)) & 0xff));
        }
        for (int i = 0; i < 8; i++) {
            out.write((int) (((long) ciphertext.length >> (8 * i)) & 0xff));
        }
        return out.toByteArray();
    }

    static byte[] aeadEncrypt(byte[] key, byte[] nonce, byte[] plaintext,
                              byte[] aad) {
        byte[] polyKey = Arrays.copyOf(chachaBlock(key, nonce, 0), 32);
        byte[] ciphertext = chacha20(key, nonce, 1, plaintext);
        byte[] tag = poly1305(aeadMacData(aad, ciphertext), polyKey);
        return concat(ciphertext, tag);
    }

    static byte[] aeadDecrypt(byte[] key, byte[] nonce,
                              byte[] ciphertextAndTag, byte[] aad) {
        if (ciphertextAndTag.length < 16) {
            return null;
        }
        byte[] ciphertext = Arrays.copyOf(
                ciphertextAndTag, ciphertextAndTag.length - 16);
        byte[] tag = Arrays.copyOfRange(ciphertextAndTag,
                ciphertextAndTag.length - 16, ciphertextAndTag.length);
        byte[] polyKey = Arrays.copyOf(chachaBlock(key, nonce, 0), 32);
        byte[] expected = poly1305(aeadMacData(aad, ciphertext), polyKey);
        if (!MessageDigest.isEqual(expected, tag)) {
            return null;
        }
        return chacha20(key, nonce, 1, ciphertext);
    }
}
