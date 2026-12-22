package com.meshmessenger.app;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// The phone's locked-group book: provisioned groups (keys included),
// their message blocks, uplink counters, replay window and waiting
// uplinks. Pure Java so it is unit-testable; LockedStore encrypts
// the serialized book with an Android KeyStore key before it ever
// touches storage, so group keys and member secrets are never
// stored or logged in plain text.
public final class LockedBook {
    public static final class Message {
        public long ts;
        public int senderMemberId;
        public String text = "";
        public boolean outgoing;
        public String status = "";
    }

    public static final class Group {
        public String tagHex = "";
        public String name = "";
        public int epoch;
        public byte[] groupKey;
        public int memberId;
        public String memberName = "";
        public byte[] memberSecret;
        public long nextCounter = 1;
        public long maxSeenDownlink = 0;
        public final List<Long> seenDownlinks = new ArrayList<>();
        public final List<Message> messages = new ArrayList<>();
        public final Map<Integer, String> memberNames = new LinkedHashMap<>();
        public String notice = "";
    }

    public static final class Pending {
        public String tagHex = "";
        public String envelope = "";
        public String text = "";
        public long ts;
    }

    public final Map<String, Group> groups = new LinkedHashMap<>();
    public final List<Pending> pending = new ArrayList<>();
    // Private transport channel slot on the connected radio.
    // -1 = not picked yet (blank default, no baked channel).
    public int transportChannel = -1;

    public Group importBundle(Mlg1.Bundle b) {
        Group g = this.groups.get(b.groupTagHex);
        if (g == null) {
            g = new Group();
            g.tagHex = b.groupTagHex;
            this.groups.put(b.groupTagHex, g);
        }
        g.name = b.groupName;
        g.epoch = b.epoch;
        g.groupKey = b.groupKey;
        g.memberId = b.memberId;
        g.memberName = b.memberName;
        g.memberSecret = b.memberSecret;
        g.notice = "";
        if (!b.memberName.isEmpty()) {
            g.memberNames.put(b.memberId, b.memberName);
        }
        return g;
    }

    public void removeGroup(String tagHex) {
        this.groups.remove(tagHex);
        this.pending.removeIf(p -> p.tagHex.equals(tagHex));
    }

    // Seals one locked message and files the local copy. The counter
    // is taken from the group and advanced here; the caller must
    // persist the book before the envelope goes on the radio, so a
    // restart can never reuse a counter.
    public Pending sealOutgoing(Group g, String text, long nowSeconds) {
        byte[] plain = text.getBytes(StandardCharsets.UTF_8);
        if (plain.length == 0) {
            throw new IllegalArgumentException("Type a message first.");
        }
        if (plain.length > Mlg1.MAX_PLAINTEXT) {
            throw new IllegalArgumentException("Too long for one locked "
                    + "message: " + plain.length + " bytes, max "
                    + Mlg1.MAX_PLAINTEXT + " bytes. Shorten it.");
        }
        long counter = g.nextCounter;
        g.nextCounter = counter + 1;
        String envelope = Mlg1.sealUplink(g.groupKey, g.memberSecret,
                Mlg1.hexDecode(g.tagHex), g.memberId, g.epoch, counter, text);
        Message m = new Message();
        m.ts = nowSeconds;
        m.senderMemberId = g.memberId;
        m.text = text;
        m.outgoing = true;
        m.status = "waiting";
        g.messages.add(m);
        Pending p = new Pending();
        p.tagHex = g.tagHex;
        p.envelope = envelope;
        p.text = text;
        p.ts = nowSeconds;
        this.pending.add(p);
        return p;
    }

    public void markPendingSent(Pending p) {
        this.pending.remove(p);
        Group g = this.groups.get(p.tagHex);
        if (g != null) {
            for (int i = g.messages.size() - 1; i >= 0; i--) {
                Message m = g.messages.get(i);
                if (m.outgoing && "waiting".equals(m.status)
                        && m.text.equals(p.text)) {
                    m.status = "sent to radio";
                    break;
                }
            }
        }
    }

    public enum Incoming {
        FILED, OWN_RELAY, DUPLICATE, IGNORED, KEY_UPDATED, NOTICE
    }

    // Handles one MLG1 envelope heard on the mesh. Raw envelope text
    // is never filed anywhere; uplinks and other groups are ignored,
    // downlinks open only for provisioned groups at the current
    // epoch, key updates rotate this phone's group key.
    public Incoming onEnvelope(String text, long nowSeconds) {
        Mlg1.Envelope e;
        try {
            e = Mlg1.parse(text);
        } catch (IllegalArgumentException bad) {
            return Incoming.IGNORED;
        }
        if (e == null) {
            return Incoming.IGNORED;
        }
        Group g = this.groups.get(Mlg1.hexEncode(e.groupTag));
        if (g == null) {
            return Incoming.IGNORED; // not one of this person's groups
        }
        if (e.kind == Mlg1.KIND_UPLINK) {
            return Incoming.IGNORED; // members read the server downlink
        }
        if (e.kind == Mlg1.KIND_KEY_UPDATE) {
            if (e.memberId != g.memberId || e.epoch <= g.epoch) {
                return Incoming.IGNORED;
            }
            byte[] newKey = Mlg1.openKeyUpdate(e, g.memberSecret);
            if (newKey == null) {
                return Incoming.IGNORED;
            }
            g.groupKey = newKey;
            g.epoch = e.epoch;
            g.notice = "Group key updated by the server (epoch "
                    + e.epoch + ").";
            return Incoming.KEY_UPDATED;
        }
        // Downlink.
        if (e.epoch > g.epoch) {
            g.notice = "A locked message arrived with a newer group key "
                    + "than this phone has. This phone missed a key "
                    + "update — ask the admin to re-send it or "
                    + "re-provision this phone.";
            return Incoming.NOTICE;
        }
        if (e.epoch < g.epoch) {
            return Incoming.IGNORED; // old epoch, rejected
        }
        if (g.seenDownlinks.contains(e.counter)
                || (g.maxSeenDownlink > 0
                        && e.counter < g.maxSeenDownlink - 128)) {
            return Incoming.DUPLICATE; // replay / ancient duplicate
        }
        Mlg1.Downlink d = Mlg1.openDownlink(e, g.groupKey);
        if (d == null) {
            return Incoming.IGNORED; // failed authentication
        }
        g.seenDownlinks.add(e.counter);
        if (g.seenDownlinks.size() > 256) {
            g.seenDownlinks.remove(0);
        }
        g.maxSeenDownlink = Math.max(g.maxSeenDownlink, e.counter);
        if (d.senderMemberId == g.memberId) {
            for (int i = g.messages.size() - 1; i >= 0; i--) {
                Message m = g.messages.get(i);
                if (m.outgoing && m.text.equals(d.text)) {
                    m.status = "relayed by server";
                    return Incoming.OWN_RELAY;
                }
            }
        }
        Message m = new Message();
        m.ts = d.timestamp > 0 ? d.timestamp : nowSeconds;
        m.senderMemberId = d.senderMemberId;
        m.text = d.text;
        m.outgoing = d.senderMemberId == g.memberId;
        m.status = m.outgoing ? "relayed by server" : "received";
        g.messages.add(m);
        return Incoming.FILED;
    }

    public String senderLabel(Group g, Message m) {
        if (m.outgoing) {
            return "You";
        }
        String name = g.memberNames.get(m.senderMemberId);
        return name == null || name.isEmpty()
                ? "Member " + m.senderMemberId : name;
    }

    // ---- serialization (encrypted by LockedStore before storage) --

    public String serialize() {
        StringBuilder out = new StringBuilder();
        out.append("{\"transport\":").append(this.transportChannel)
                .append(",\"groups\":[");
        boolean firstGroup = true;
        for (Group g : this.groups.values()) {
            if (!firstGroup) {
                out.append(',');
            }
            firstGroup = false;
            out.append("{\"tag\":\"").append(g.tagHex)
                    .append("\",\"name\":\"")
                    .append(NodeServerLogic.jsonEscape(g.name))
                    .append("\",\"epoch\":").append(g.epoch)
                    .append(",\"group_key\":\"")
                    .append(Base64.getEncoder().encodeToString(g.groupKey))
                    .append("\",\"member_id\":").append(g.memberId)
                    .append(",\"member_name\":\"")
                    .append(NodeServerLogic.jsonEscape(g.memberName))
                    .append("\",\"member_secret\":\"")
                    .append(Base64.getEncoder()
                            .encodeToString(g.memberSecret))
                    .append("\",\"next_counter\":").append(g.nextCounter)
                    .append(",\"max_seen\":").append(g.maxSeenDownlink)
                    .append(",\"seen\":\"");
            for (int i = 0; i < g.seenDownlinks.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(g.seenDownlinks.get(i));
            }
            out.append("\",\"notice\":\"")
                    .append(NodeServerLogic.jsonEscape(g.notice))
                    .append("\",\"member_names\":\"");
            boolean firstName = true;
            for (Map.Entry<Integer, String> e : g.memberNames.entrySet()) {
                if (!firstName) {
                    out.append('\n');
                }
                firstName = false;
                out.append(e.getKey()).append('\t')
                        .append(e.getValue().replace('\t', ' ')
                                .replace('\n', ' '));
            }
            out.append("\",\"messages\":[");
            boolean firstMsg = true;
            for (Message m : g.messages) {
                if (!firstMsg) {
                    out.append(',');
                }
                firstMsg = false;
                out.append("{\"ts\":").append(m.ts)
                        .append(",\"sender\":").append(m.senderMemberId)
                        .append(",\"out\":").append(m.outgoing ? 1 : 0)
                        .append(",\"status\":\"")
                        .append(NodeServerLogic.jsonEscape(m.status))
                        .append("\",\"text\":\"")
                        .append(NodeServerLogic.jsonEscape(m.text))
                        .append("\"}");
            }
            out.append("]}");
        }
        out.append("],\"pending\":[");
        boolean firstPending = true;
        for (Pending p : this.pending) {
            if (!firstPending) {
                out.append(',');
            }
            firstPending = false;
            out.append("{\"tag\":\"").append(p.tagHex)
                    .append("\",\"ts\":").append(p.ts)
                    .append(",\"envelope\":\"")
                    .append(NodeServerLogic.jsonEscape(p.envelope))
                    .append("\",\"text\":\"")
                    .append(NodeServerLogic.jsonEscape(p.text))
                    .append("\"}");
        }
        out.append("]}");
        return out.toString();
    }

    // Tolerant load: a damaged book loads as empty rather than
    // crashing the app; groups can be re-provisioned.
    public static LockedBook deserialize(String json) {
        LockedBook book = new LockedBook();
        if (json == null || json.isEmpty()) {
            return book;
        }
        try {
            book.transportChannel =
                    (int) NodeServerLogic.jsonLong(json, "transport", -1);
            for (String obj : splitObjects(json, "\"tag\"")) {
                // Pending entries also carry "tag"; they are parsed
                // below from the pending section only.
                if (!obj.contains("\"group_key\"")) {
                    continue;
                }
                Group g = new Group();
                g.tagHex = NodeServerLogic.jsonString(obj, "tag");
                g.name = NodeServerLogic.jsonString(obj, "name");
                g.epoch = (int) NodeServerLogic.jsonLong(obj, "epoch", 0);
                g.groupKey = Base64.getDecoder().decode(
                        NodeServerLogic.jsonString(obj, "group_key"));
                g.memberId = (int) NodeServerLogic.jsonLong(
                        obj, "member_id", 0);
                g.memberName = NodeServerLogic.jsonString(obj, "member_name");
                g.memberSecret = Base64.getDecoder().decode(
                        NodeServerLogic.jsonString(obj, "member_secret"));
                g.nextCounter = Math.max(1,
                        NodeServerLogic.jsonLong(obj, "next_counter", 1));
                g.maxSeenDownlink =
                        NodeServerLogic.jsonLong(obj, "max_seen", 0);
                String seen = NodeServerLogic.jsonString(obj, "seen");
                if (!seen.isEmpty()) {
                    for (String part : seen.split(",")) {
                        try {
                            g.seenDownlinks.add(Long.parseLong(part.trim()));
                        } catch (NumberFormatException ignored) { }
                    }
                }
                g.notice = NodeServerLogic.jsonString(obj, "notice");
                String names = NodeServerLogic.jsonString(obj, "member_names");
                if (!names.isEmpty()) {
                    for (String line : names.split("\n")) {
                        int tab = line.indexOf('\t');
                        if (tab > 0) {
                            try {
                                g.memberNames.put(Integer.parseInt(
                                        line.substring(0, tab)),
                                        line.substring(tab + 1));
                            } catch (NumberFormatException ignored) { }
                        }
                    }
                }
                for (String msgObj : splitObjects(obj, "\"sender\"")) {
                    Message m = new Message();
                    m.ts = NodeServerLogic.jsonLong(msgObj, "ts", 0);
                    m.senderMemberId = (int) NodeServerLogic.jsonLong(
                            msgObj, "sender", 0);
                    m.outgoing = NodeServerLogic.jsonLong(msgObj, "out", 0) == 1;
                    m.status = NodeServerLogic.jsonString(msgObj, "status");
                    m.text = NodeServerLogic.jsonString(msgObj, "text");
                    g.messages.add(m);
                }
                if (g.tagHex.length() == 8 && g.groupKey.length == 32
                        && g.memberSecret.length == 32) {
                    book.groups.put(g.tagHex, g);
                }
            }
            int pendingAt = json.indexOf("\"pending\"");
            if (pendingAt >= 0) {
                for (String obj : splitObjects(
                        json.substring(pendingAt), "\"envelope\"")) {
                    Pending p = new Pending();
                    p.tagHex = NodeServerLogic.jsonString(obj, "tag");
                    p.ts = NodeServerLogic.jsonLong(obj, "ts", 0);
                    p.envelope = NodeServerLogic.jsonString(obj, "envelope");
                    p.text = NodeServerLogic.jsonString(obj, "text");
                    if (!p.envelope.isEmpty()
                            && book.groups.containsKey(p.tagHex)) {
                        book.pending.add(p);
                    }
                }
            }
        } catch (Exception e) {
            return new LockedBook();
        }
        return book;
    }

    // Splits out {...} objects that contain the marker key, at any
    // nesting level, respecting JSON strings.
    static List<String> splitObjects(String json, String marker) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < json.length()) {
            int at = json.indexOf(marker, i);
            if (at < 0) {
                break;
            }
            int start = json.lastIndexOf('{', at);
            if (start < 0) {
                break;
            }
            int depth = 0;
            boolean inString = false;
            boolean escaped = false;
            int end = -1;
            for (int j = start; j < json.length(); j++) {
                char c = json.charAt(j);
                if (inString) {
                    if (escaped) {
                        escaped = false;
                    } else if (c == '\\') {
                        escaped = true;
                    } else if (c == '"') {
                        inString = false;
                    }
                } else if (c == '"') {
                    inString = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        end = j;
                        break;
                    }
                }
            }
            if (end < 0) {
                break;
            }
            out.add(json.substring(start, end + 1));
            i = end + 1;
        }
        return out;
    }
}
