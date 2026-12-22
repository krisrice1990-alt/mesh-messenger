package com.meshmessenger.app;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

// MLG1 locked-messaging checks. Envelope vectors were generated
// independently of this Java code: OpenSSL ChaCha20-Poly1305 +
// stdlib HKDF-SHA256/base85, constructed exactly as the server
// integration's protocol.py defines (fixed keys/nonce below).
public final class LockedChecks {
    private static int passed = 0;

    private static void check(String name, boolean ok) {
        if (!ok) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
        System.out.println("ok - " + name);
    }

    private static byte[] range(int from, int to) {
        byte[] out = new byte[to - from];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (from + i);
        }
        return out;
    }

    private static String hex(byte[] b) {
        return Mlg1.hexEncode(b);
    }

    public static void main(String[] args) {
        byte[] groupKey = range(0, 32);
        byte[] memberSecret = range(32, 64);
        byte[] tag = Mlg1.hexDecode("a1b2c3d4");
        byte[] nonce = range(0, 12);

        // Key derivation vectors.
        check("uplink key vector", hex(Mlg1.uplinkKey(
                groupKey, memberSecret, tag, 7, 2)).equals(
                "5d06f5f97c599ef3438495c56a600f63fc2e039ffb0a71e9ff5e2b2b9ce4534d"));
        check("downlink key vector", hex(Mlg1.downlinkKey(
                groupKey, tag, 2)).equals(
                "f9039f1f8ba3e2218c5d63cab7b13deabcd9ce5294a1bc80278c2744f6a71227"));
        check("key-update key vector", hex(Mlg1.keyUpdateKey(
                memberSecret, tag, 7, 3)).equals(
                "7afee0d61ce8ca35820c8673007c774ffb392e966db79bd0e3198953fa9ec94b"));

        // Envelope vectors, byte-exact.
        String uplink = Mlg1.sealWithNonce(Mlg1.KIND_UPLINK, tag, 7, 2, 42,
                Mlg1.uplinkKey(groupKey, memberSecret, tag, 7, 2),
                "Bridge is out".getBytes(StandardCharsets.UTF_8), nonce);
        check("uplink envelope vector", uplink.equals(
                "MLG1:0Rf@1!_)u=00IC204e|h0s{mE1_uZU3JWkY9EFBu7Q?IRsT8m>(Al&eDW@<pP1$q?5o@v"));
        byte[] downPlain = new byte[6 + 12];
        downPlain[1] = 7;
        long ts = 1700000000L;
        downPlain[2] = (byte) (ts >> 24);
        downPlain[3] = (byte) (ts >> 16);
        downPlain[4] = (byte) (ts >> 8);
        downPlain[5] = (byte) ts;
        System.arraycopy("Plow leaving".getBytes(StandardCharsets.UTF_8),
                0, downPlain, 6, 12);
        String downlink = Mlg1.sealWithNonce(Mlg1.KIND_DOWNLINK, tag, 0, 2, 99,
                Mlg1.downlinkKey(groupKey, tag, 2), downPlain, nonce);
        check("downlink envelope vector", downlink.equals(
                "MLG1:0Ro}2!_)u(00IC20Am0F0s{mE1_uZU3JYjQ?8E>419n#tZ%RJBMl8J<Fso9dI{ly&6Qqmd8}iZn"));
        String keyUpdate = Mlg1.sealWithNonce(Mlg1.KIND_KEY_UPDATE, tag, 7, 3, 5,
                Mlg1.keyUpdateKey(memberSecret, tag, 7, 3),
                range(64, 96), nonce);
        check("key-update envelope vector", keyUpdate.equals(
                "MLG1:0Ry43!_)u=00RI300jU60s{mE1_uZU3JZQFUGXwejc2c;f;#XwR<*r6#I0|Vh>Nrd(rfA?k>jZAaA8Xh>0tPAuYGQv=;8"));
        check("base85 vector", Mlg1.b85Encode(
                "hello world!".getBytes(StandardCharsets.UTF_8))
                .equals("Xk~0{Zy<MXa%^NF"));
        check("base85 roundtrip all lengths", base85Roundtrip());

        // Open paths + wrong key fails.
        Mlg1.Envelope parsedDown = Mlg1.parse(downlink);
        Mlg1.Downlink opened = Mlg1.openDownlink(parsedDown, groupKey);
        check("downlink opens with verified sender", opened != null
                && opened.senderMemberId == 7
                && opened.timestamp == ts
                && "Plow leaving".equals(opened.text));
        check("downlink wrong group key fails",
                Mlg1.openDownlink(parsedDown, range(64, 96)) == null);
        check("key update opens", Arrays.equals(
                Mlg1.openKeyUpdate(Mlg1.parse(keyUpdate), memberSecret),
                range(64, 96)));
        check("key update wrong secret fails",
                Mlg1.openKeyUpdate(Mlg1.parse(keyUpdate), groupKey) == null);
        String tampered = uplink.substring(0, uplink.length() - 2) + "AA";
        check("tampered envelope fails", Mlg1.open(Mlg1.parse(tampered),
                Mlg1.uplinkKey(groupKey, memberSecret, tag, 7, 2)) == null);
        check("plain text is not an envelope",
                Mlg1.parse("hello mesh") == null
                && !Mlg1.isEnvelopeText("hello mesh"));

        // Byte limits, bytes not characters.
        check("114-byte uplink fits", sealOk(groupKey, memberSecret, tag,
                repeat("x", 114)));
        check("115-byte uplink refused", !sealOk(groupKey, memberSecret,
                tag, repeat("x", 115)));
        check("multibyte counted as bytes", !sealOk(groupKey, memberSecret,
                tag, repeat("é", 58))); // 116 bytes

        // Bundle import validation.
        String[] error = {""};
        String bundleJson = "{\"format\":\"mlg1-provisioning\","
                + "\"group_tag\":\"a1b2c3d4\",\"group_name\":\"Rescue\","
                + "\"epoch\":2,\"group_key\":"
                + "\"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=\","
                + "\"member_id\":7,\"member_name\":\"Member Seven\","
                + "\"member_secret\":"
                + "\"ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=\"}";
        Mlg1.Bundle bundle = Mlg1.parseBundle(bundleJson, error);
        check("bundle imports", bundle != null
                && "Rescue".equals(bundle.groupName)
                && bundle.memberId == 7 && bundle.epoch == 2);
        check("bad bundle rejected plainly",
                Mlg1.parseBundle("{\"format\":\"nope\"}", error) == null
                && error[0].contains("not a locked-group"));
        check("damaged bundle keys rejected",
                Mlg1.parseBundle(bundleJson.replace(
                        "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
                        "AAAA"), error) == null);
        check("bundle error carries no secret",
                !error[0].contains("ICEi"));

        // Book: filing, replay, counter persistence, key update.
        LockedBook book = new LockedBook();
        LockedBook.Group group = book.importBundle(bundle);
        book.transportChannel = 1;
        LockedBook.Pending pending = book.sealOutgoing(
                group, "Bridge is out", 1700000100L);
        check("outgoing sealed as uplink envelope",
                Mlg1.isEnvelopeText(pending.envelope)
                && pending.envelope.length() <= 200);
        check("counter advanced", group.nextCounter == 2);
        String saved = book.serialize();
        LockedBook restored = LockedBook.deserialize(saved);
        check("counter persists across restart",
                restored.groups.get("a1b2c3d4").nextCounter == 2);
        check("pending persists across restart",
                restored.pending.size() == 1
                && restored.pending.get(0).envelope.equals(pending.envelope));
        check("transport channel persists",
                restored.transportChannel == 1);
        LockedBook.Pending second = restored.sealOutgoing(
                restored.groups.get("a1b2c3d4"), "second", 1700000200L);
        check("counter never reused after restart",
                Mlg1.parse(second.envelope).counter == 2
                && Mlg1.parse(pending.envelope).counter == 1);

        check("downlink filed in right block",
                book.onEnvelope(downlink, 1700000300L)
                        == LockedBook.Incoming.FILED
                && group.messages.size() == 2);
        check("duplicate downlink dropped",
                book.onEnvelope(downlink, 1700000301L)
                        == LockedBook.Incoming.DUPLICATE
                && group.messages.size() == 2);
        check("uplink ignored by members",
                book.onEnvelope(uplink, 1700000302L)
                        == LockedBook.Incoming.IGNORED);
        String otherGroup = Mlg1.seal(Mlg1.KIND_DOWNLINK,
                Mlg1.hexDecode("ffffffff"), 0, 2, 1,
                Mlg1.downlinkKey(groupKey,
                        Mlg1.hexDecode("ffffffff"), 2), downPlain);
        check("other group ignored",
                book.onEnvelope(otherGroup, 1700000303L)
                        == LockedBook.Incoming.IGNORED);
        check("key update rotates epoch and key",
                book.onEnvelope(keyUpdate, 1700000304L)
                        == LockedBook.Incoming.KEY_UPDATED
                && group.epoch == 3
                && Arrays.equals(group.groupKey, range(64, 96)));
        check("old-epoch downlink rejected after rotation",
                book.onEnvelope(downlink, 1700000305L)
                        == LockedBook.Incoming.IGNORED);
        // Missed rotation: newer-epoch downlink gives plain notice.
        LockedBook book2 = new LockedBook();
        LockedBook.Group group2 = book2.importBundle(bundle);
        String futureDown = Mlg1.seal(Mlg1.KIND_DOWNLINK, tag, 0, 5, 1,
                Mlg1.downlinkKey(groupKey, tag, 5), downPlain);
        check("missed rotation plain notice",
                book2.onEnvelope(futureDown, 1700000400L)
                        == LockedBook.Incoming.NOTICE
                && group2.notice.contains("missed a key update"));
        check("raw envelope never filed as message text",
                !group.messages.toString().contains("MLG1:")
                && group.messages.get(1).text.equals("Plow leaving"));

        System.out.println("LockedChecks: " + passed + " passed");
    }

    private static boolean base85Roundtrip() {
        for (int len = 0; len <= 64; len++) {
            byte[] data = range(0, len);
            if (!Arrays.equals(Mlg1.b85Decode(Mlg1.b85Encode(data)), data)) {
                return false;
            }
        }
        return true;
    }

    private static boolean sealOk(byte[] gk, byte[] ms, byte[] tag,
                                  String text) {
        try {
            String env = Mlg1.sealUplink(gk, ms, tag, 7, 2, 1, text);
            return env.length() <= 200;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String repeat(String s, int n) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < n; i++) {
            out.append(s);
        }
        return out.toString();
    }
}
