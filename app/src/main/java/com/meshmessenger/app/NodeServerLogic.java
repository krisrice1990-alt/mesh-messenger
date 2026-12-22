package com.meshmessenger.app;

import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

// Pure logic for the NODE-NETWORK server login (locked groups).
// This is a separate connection from the at-home Home Assistant
// connection in Direct: that one is for multiple people at home
// sharing that home's own Home Assistant and is left alone. This
// one is for everybody else, who do not have their own Home
// Assistant, logging in to the Home Assistant server on the node
// network. Secure only: HTTPS/WSS, full username + password with
// any characters, never the unauthenticated TCP proxy port 4403.
public final class NodeServerLogic {
    private NodeServerLogic() {
    }

    // Separate storage namespace: logging out of the node-network
    // server must never touch home-connection settings.
    public static final String PREFS_NAME = "meshmessenger_node_server";

    public static final class Server {
        public final String base; // https://host[:port][/path], no trailing /
        public final String host;
        public final int port; // explicit port, or 443

        Server(String base, String host, int port) {
            this.base = base;
            this.host = host;
            this.port = port;
        }

        public String clientId() {
            // HA IndieAuth: client_id is a URL and redirect_uri must
            // share its origin. The server's own base satisfies both.
            return this.base + "/";
        }

        public String websocketPath() {
            URI uri = URI.create(this.base);
            String path = uri.getPath() == null ? "" : uri.getPath();
            return path + "/api/websocket";
        }
    }

    // Returns null and fills error[0] when refused. HTTPS only, for
    // every address including LAN ones: the password never travels
    // over plain HTTP. A bare host gets https:// in front of it.
    public static Server parseServer(String raw, String[] error) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            error[0] = "Type the node-network server address first.";
            return null;
        }
        if (s.contains(" ") || s.contains("\t") || s.contains("\n")) {
            error[0] = "The server address cannot contain spaces.";
            return null;
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("ws://")) {
            error[0] = "Refused: that address is not secure. "
                    + "Use the server's https:// address — your password "
                    + "is never sent over plain http.";
            return null;
        }
        if (!lower.startsWith("https://")) {
            if (s.contains("://")) {
                error[0] = "Refused: use the server's https:// address.";
                return null;
            }
            s = "https://" + s;
        }
        URI uri;
        try {
            uri = URI.create(s);
        } catch (IllegalArgumentException e) {
            error[0] = "That server address is not valid.";
            return null;
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getHost().isEmpty()) {
            error[0] = "That server address is not valid. Use https:// followed by the server name.";
            return null;
        }
        if (uri.getUserInfo() != null) {
            error[0] = "Do not put a username or password in the server address. "
                    + "Type them in the boxes below.";
            return null;
        }
        if (uri.getQuery() != null || uri.getFragment() != null) {
            error[0] = "The server address cannot contain ? or # parts.";
            return null;
        }
        int port = uri.getPort();
        if (port == 4403) {
            error[0] = "Refused: port 4403 is the unauthenticated radio proxy, "
                    + "not the secure server login. Use the server's https:// address.";
            return null;
        }
        if (port != -1 && (port < 1 || port > 65535)) {
            error[0] = "That server port is not valid.";
            return null;
        }
        String path = uri.getPath() == null ? "" : uri.getPath();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        String host = uri.getHost();
        String hostPart = host.contains(":") ? "[" + host + "]" : host;
        String base = "https://" + hostPart + (port == -1 ? "" : ":" + port) + path;
        error[0] = "";
        return new Server(base, host, port == -1 ? 443 : port);
    }

    public static String jsonEscape(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                default:
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.toString();
    }

    // Password is passed through exactly: any characters, spaces
    // included, never trimmed.
    public static String loginStartBody(Server server) {
        String cid = jsonEscape(server.clientId());
        return "{\"client_id\":\"" + cid + "\",\"handler\":[\"homeassistant\",null],"
                + "\"redirect_uri\":\"" + cid + "\"}";
    }

    public static String loginSubmitBody(Server server, String username, String password) {
        return "{\"client_id\":\"" + jsonEscape(server.clientId())
                + "\",\"username\":\"" + jsonEscape(username)
                + "\",\"password\":\"" + jsonEscape(password) + "\"}";
    }

    public static String formEncode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s;
        }
    }

    public static String tokenExchangeBody(Server server, String code) {
        return "grant_type=authorization_code&code=" + formEncode(code)
                + "&client_id=" + formEncode(server.clientId());
    }

    public static String refreshBody(Server server, String refreshToken) {
        return "grant_type=refresh_token&refresh_token=" + formEncode(refreshToken)
                + "&client_id=" + formEncode(server.clientId());
    }

    public static String revokeBody(String refreshToken) {
        return "token=" + formEncode(refreshToken) + "&action=revoke";
    }

    // First string value for "key" in a JSON object/array text, or "".
    public static String jsonString(String json, String key) {
        if (json == null) {
            return "";
        }
        String needle = "\"" + key + "\"";
        int from = 0;
        while (true) {
            int at = json.indexOf(needle, from);
            if (at < 0) {
                return "";
            }
            int colon = json.indexOf(':', at + needle.length());
            if (colon < 0) {
                return "";
            }
            int i = colon + 1;
            while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
                i++;
            }
            if (i < json.length() && json.charAt(i) == '"') {
                return readJsonString(json, i);
            }
            from = at + needle.length();
        }
    }

    public static long jsonLong(String json, String key, long fallback) {
        if (json == null) {
            return fallback;
        }
        String needle = "\"" + key + "\"";
        int at = json.indexOf(needle);
        if (at < 0) {
            return fallback;
        }
        int colon = json.indexOf(':', at + needle.length());
        if (colon < 0) {
            return fallback;
        }
        int i = colon + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        int start = i;
        if (i < json.length() && json.charAt(i) == '-') {
            i++;
        }
        while (i < json.length() && Character.isDigit(json.charAt(i))) {
            i++;
        }
        if (i == start) {
            return fallback;
        }
        try {
            return Long.parseLong(json.substring(start, i));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static String readJsonString(String json, int quoteAt) {
        StringBuilder out = new StringBuilder();
        int i = quoteAt + 1;
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '"') {
                break;
            }
            if (c == '\\' && i + 1 < json.length()) {
                char e = json.charAt(i + 1);
                switch (e) {
                    case 'n': out.append('\n'); i += 2; break;
                    case 'r': out.append('\r'); i += 2; break;
                    case 't': out.append('\t'); i += 2; break;
                    case 'b': out.append('\b'); i += 2; break;
                    case 'f': out.append('\f'); i += 2; break;
                    case 'u':
                        if (i + 5 < json.length()) {
                            try {
                                out.append((char) Integer.parseInt(
                                        json.substring(i + 2, i + 6), 16));
                            } catch (NumberFormatException ex) {
                                out.append('?');
                            }
                            i += 6;
                        } else {
                            i = json.length();
                        }
                        break;
                    default: out.append(e); i += 2; break;
                }
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    // Login-flow step classification.
    public static final int STEP_FORM = 1;
    public static final int STEP_DONE = 2;
    public static final int STEP_INVALID = 3;
    public static final int STEP_OTHER = 4;

    public static int loginStep(String json) {
        String type = jsonString(json, "type");
        if ("create_entry".equals(type)) {
            return STEP_DONE;
        }
        if ("form".equals(type)) {
            String base = jsonString(json, "base");
            if ("invalid_auth".equals(base) || "invalid_username".equals(base)
                    || "invalid_password".equals(base)) {
                return STEP_INVALID;
            }
            return STEP_FORM;
        }
        return STEP_OTHER;
    }

    public static String loginErrorMessage(int httpCode, String json) {
        if (httpCode == 403 || httpCode == 429) {
            return "The server is refusing logins for now (too many wrong tries "
                    + "can lock an address out). Wait a while, then try again.";
        }
        if (loginStep(json) == STEP_INVALID || httpCode == 401) {
            return "Wrong username or password.";
        }
        String step = jsonString(json, "step_id");
        if (!step.isEmpty() && !"init".equals(step)) {
            return "This account needs an extra sign-in step ("
                    + step + ") that this app does not do yet.";
        }
        return "Login did not finish. Check the server address and try again.";
    }

    public static boolean tokenExpired(long expiresAtMs, long nowMs) {
        // Refresh a minute early so a connect never races expiry.
        return expiresAtMs <= 0 || nowMs >= expiresAtMs - 60000L;
    }

    // Websocket command builders, exactly as the integration's
    // websocket_api.py defines them today:
    //   meshtastic_locked_groups/my_groups          (own groups)
    //   meshtastic_locked_groups/history  {key}     (own group tag,
    //                                                "public", or
    //                                                "emergency")
    //   meshtastic_locked_groups/send_group_message
    //                                     {group_tag, text}
    // Listing every group (list_groups) is admin-only there and
    // is not used by this app any more: a normal logged-in member
    // sees and sends to only their own groups.
    public static final int MAX_SERVER_TEXT_BYTES = 108;

    public static String wsAuth(String accessToken) {
        return "{\"type\":\"auth\",\"access_token\":\""
                + jsonEscape(accessToken) + "\"}";
    }

    public static String wsMyGroups(int id) {
        return "{\"id\":" + id
                + ",\"type\":\"meshtastic_locked_groups/my_groups\"}";
    }

    public static String wsHistory(int id, String key) {
        return "{\"id\":" + id + ",\"type\":\"meshtastic_locked_groups/history\","
                + "\"key\":\"" + jsonEscape(key == null ? "" : key) + "\"}";
    }

    public static String wsSendGroupMessage(int id, String groupTag,
                                            String text) {
        return "{\"id\":" + id
                + ",\"type\":\"meshtastic_locked_groups/send_group_message\","
                + "\"group_tag\":\"" + jsonEscape(groupTag == null ? "" : groupTag)
                + "\",\"text\":\"" + jsonEscape(text == null ? "" : text)
                + "\"}";
    }

    // History keys the server accepts from a logged-in member:
    // "public", "emergency", or an own group tag (8 hex chars).
    public static boolean isServerHistoryKey(String key) {
        if ("public".equals(key) || "emergency".equals(key)) {
            return true;
        }
        if (key == null || key.length() != 8) {
            return false;
        }
        for (int i = 0; i < key.length(); i++) {
            if (Character.digit(key.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    public static boolean wsSuccess(String json) {
        return json != null && (json.contains("\"success\":true")
                || json.contains("\"success\": true"));
    }

    public static String wsErrorCode(String json) {
        return json == null || wsSuccess(json) ? "" : jsonString(json, "code");
    }

    public static boolean wsDenied(String json) {
        if (json == null || wsSuccess(json)) {
            return false;
        }
        String code = wsErrorCode(json);
        String message = jsonString(json, "message").toLowerCase(Locale.ROOT);
        return "unauthorized".equals(code) || "not_admin".equals(code)
                || message.contains("admin") || message.contains("unauthorized")
                || message.contains("not a member")
                || message.contains("not allowed");
    }

    // Plain words for a server refusal. Nothing is faked: a
    // denied request shows as denied, with no groups/history.
    public static String wsErrorMessage(String json, String fallback) {
        String code = wsErrorCode(json);
        String message = jsonString(json, "message");
        if ("unauthorized".equals(code) || "not_admin".equals(code)) {
            return "The server said no: this account is not a member "
                    + "of that group, so nothing was shown or sent.";
        }
        if ("unknown_group".equals(code) || "unknown_history".equals(code)) {
            return "The server does not know that group.";
        }
        if ("not_loaded".equals(code)) {
            return "The locked-groups part is not loaded on the server.";
        }
        if ("empty".equals(code)) {
            return "Type a message first.";
        }
        if ("send_failed".equals(code)) {
            return "The server could not send that message."
                    + (message.isEmpty() ? "" : " " + message);
        }
        if (!message.isEmpty()) {
            return "The server said no: " + message;
        }
        return fallback;
    }

    public static boolean wsSent(String json) {
        return wsSuccess(json) && (json.contains("\"sent\":true")
                || json.contains("\"sent\": true"));
    }

    public static final String DENIED_MESSAGE =
            "The server said no to that request for this account. "
            + "No locked groups, history, or sending are available "
            + "to it for that group.";

    public static final class Group {
        public String tag = "";
        public String name = "";
        public String bodyId = "";
        public String bodyName = "";
        // "group" or "private" (locked group of two), as sent.
        public String kind = "";
        public int epoch;
        // Own member id from my_groups (0 when the server did
        // not carry one).
        public int memberId;
        // Role only when the server response actually carries
        // one ("role" / "my_role"); empty means show nothing.
        // Today's my_groups carries no role, so this stays empty.
        public String role = "";
        public final java.util.Map<Integer, String> memberNames =
                new java.util.LinkedHashMap<>();
    }

    // Groups from a my_groups result:
    // [{"group_tag":..,"name":..,"epoch":..,"member_id":..},..]
    // (An admin list_groups shape with a members array is still
    // parsed for member names, but this app does not call it.)
    public static List<Group> parseGroups(String json) {
        List<Group> out = new ArrayList<>();
        if (json == null) {
            return out;
        }
        int from = 0;
        while (true) {
            int at = json.indexOf("\"group_tag\"", from);
            if (at < 0) {
                break;
            }
            int next = json.indexOf("\"group_tag\"", at + 11);
            String slice = next < 0 ? json.substring(at)
                    : json.substring(at, next);
            Group g = new Group();
            g.tag = jsonString(slice, "group_tag");
            g.name = jsonString(slice, "name");
            g.bodyId = jsonString(slice, "body_id");
            g.bodyName = jsonString(slice, "body_name");
            g.kind = jsonString(slice, "kind");
            g.epoch = (int) jsonLong(slice, "epoch", 0);
            g.role = jsonString(slice, "my_role");
            if (g.role.isEmpty()) {
                g.role = jsonString(slice, "role");
            }
            if (slice.contains("\"members\"")) {
                int mFrom = 0;
                while (true) {
                    int mAt = slice.indexOf("\"member_id\"", mFrom);
                    if (mAt < 0) {
                        break;
                    }
                    String mSlice = slice.substring(mAt);
                    int memberId = (int) jsonLong(mSlice, "member_id", 0);
                    String memberName = jsonString(mSlice, "name");
                    if (memberId > 0 && !memberName.isEmpty()) {
                        g.memberNames.put(memberId, memberName);
                    }
                    mFrom = mAt + 11;
                }
            } else {
                g.memberId = (int) jsonLong(slice, "member_id", 0);
            }
            if (!g.tag.isEmpty()) {
                out.add(g);
            }
            from = at + 11;
        }
        return out;
    }

    public static final class Record {
        public long ts;
        // Locked-group records carry the server-verified sender
        // member id; public/emergency records carry from_node.
        public long senderMemberId;
        public long fromNode;
        public String direction = "";
        public String text = "";
        // Emergency records: verified only when the server
        // history record itself says so. hasVerified separates
        // "server said false" from "server said nothing"; both
        // display as unverified, never as verified.
        public boolean hasVerified;
        public boolean verified;
        // Role only when the record actually carries one.
        public String role = "";
    }

    // History records for a group tag, "public", or "emergency":
    // [{"ts":..,"sender_member_id":..,"text":..},..] or
    // [{"ts":..,"from_node":..,"text":..,"verified":..},..]
    public static List<Record> parseHistory(String json) {
        List<Record> out = new ArrayList<>();
        if (json == null) {
            return out;
        }
        int recordsAt = json.indexOf("\"records\"");
        String body = recordsAt < 0 ? json : json.substring(recordsAt);
        for (String obj : LockedBook.splitObjects(body, "\"text\"")) {
            if (!obj.contains("\"ts\"")) {
                continue;
            }
            Record r = new Record();
            r.ts = jsonLong(obj, "ts", 0);
            r.senderMemberId = jsonLong(obj, "sender_member_id", 0);
            r.fromNode = jsonLong(obj, "from_node", 0);
            r.direction = jsonString(obj, "direction");
            r.text = jsonString(obj, "text");
            r.role = jsonString(obj, "my_role");
            if (r.role.isEmpty()) {
                r.role = jsonString(obj, "role");
            }
            if (obj.contains("\"verified\":true")
                    || obj.contains("\"verified\": true")) {
                r.hasVerified = true;
                r.verified = true;
            } else if (obj.contains("\"verified\":false")
                    || obj.contains("\"verified\": false")) {
                r.hasVerified = true;
                r.verified = false;
            }
            out.add(r);
        }
        return out;
    }

    // ---- v0.3 action command (roles / private chat / contact) ----
    // websocket_api.py: meshtastic_locked_groups/action
    // {action: str, data: dict}; dispatch.py re-checks roles
    // server-side. The app only asks; it holds no authority.
    public static String wsAction(int id, String action, String dataJson) {
        return "{\"id\":" + id
                + ",\"type\":\"meshtastic_locked_groups/action\""
                + ",\"action\":\"" + jsonEscape(action) + "\""
                + ",\"data\":" + (dataJson == null || dataJson.isEmpty()
                        ? "{}" : dataJson) + "}";
    }

    private static String dataString(String key, String value) {
        return "{\"" + key + "\":\""
                + jsonEscape(value == null ? "" : value) + "\"}";
    }

    public static String wsMe(int id) {
        return wsAction(id, "me", "{}");
    }

    // Presence check-in: "I'm here" only. No location, no content.
    // The server stamps its own clock; fresh for 5 minutes there,
    // so checking in every 2 minutes leaves two missed rounds of
    // slack. It lets the server skip the mesh relay for locked
    // chat when every other member is online reading off HA.
    public static final long CHECK_IN_INTERVAL_MS = 120000L;

    public static String wsCheckIn(int id) {
        return wsAction(id, "check_in", "{}");
    }

    // Pure trigger rule: check in only while logged in, when never
    // checked in or the interval has passed. Logout / logged-out
    // always means no check-in, whatever the clock says.
    public static boolean checkInDue(boolean loggedIn,
                                     long lastCheckInMs, long nowMs) {
        if (!loggedIn) {
            return false;
        }
        return lastCheckInMs <= 0
                || nowMs - lastCheckInMs >= CHECK_IN_INTERVAL_MS;
    }

    public static String wsSetMyContact(int id, String email,
                                        String username,
                                        String displayName) {
        return wsAction(id, "set_my_contact",
                "{\"email\":\"" + jsonEscape(email == null ? "" : email)
                + "\",\"username\":\""
                + jsonEscape(username == null ? "" : username)
                + "\",\"display_name\":\""
                + jsonEscape(displayName == null ? "" : displayName)
                + "\"}");
    }

    // Integration dispatch.py: verify_email {token}. The token was
    // emailed by set_my_contact; it is hashed server-side, works
    // once, lasts one hour, and is bound to that email + account.
    // Until it is entered the email is pending_email on the server:
    // not findable for private chat and not used for recovery.
    public static String wsVerifyEmail(int id, String token) {
        return wsAction(id, "verify_email",
                dataString("token", token == null ? "" : token.trim()));
    }

    // Own contact state from a set_my_contact / verify_email reply:
    // result.account {username, email, display_name,
    // username_verified, email_verified, pending_email}, plus
    // email_verification_sent / limit on set_my_contact.
    // email is the VERIFIED email only; pendingEmail is not active.
    public static final class ContactState {
        public boolean hasAccount;
        public String username = "";
        public String email = "";
        public String pendingEmail = "";
        public boolean usernameVerified;
        public boolean emailVerified;
        public boolean hasVerificationSent;
        public boolean verificationSent;
        public String limit = "";
    }

    private static boolean jsonBool(String json, String key) {
        return json != null && (json.contains("\"" + key + "\":true")
                || json.contains("\"" + key + "\": true"));
    }

    public static ContactState parseContactState(String json) {
        ContactState state = new ContactState();
        if (json == null) {
            return state;
        }
        String account = extractJsonObject(json, "account");
        if (!account.isEmpty()) {
            state.hasAccount = true;
            state.username = jsonString(account, "username");
            state.email = jsonString(account, "email");
            state.pendingEmail = jsonString(account, "pending_email");
            state.usernameVerified = jsonBool(account,
                    "username_verified");
            state.emailVerified = jsonBool(account, "email_verified");
        }
        if (json.contains("\"email_verification_sent\"")) {
            state.hasVerificationSent = true;
            state.verificationSent = jsonBool(json,
                    "email_verification_sent");
        }
        state.limit = jsonString(json, "limit");
        return state;
    }

    // Resend guard: the email box is not prefilled, and saving
    // with a blank email emails no token (the server keeps any
    // pending email). Returns the plain message to show instead
    // of calling the server, or "" when resend may proceed.
    public static String resendTokenGuardMessage(String email) {
        if (email == null || email.trim().isEmpty()) {
            return "Type your email above first, then tap"
                    + " \"Email me a new token\". No token was"
                    + " emailed.";
        }
        return "";
    }

    // Save guard for the both-blank case only: saving an email
    // alone or a username alone is fine, saving neither saves
    // nothing and must not claim it did.
    public static String saveContactGuardMessage(String email,
                                                 String username) {
        boolean noEmail = email == null || email.trim().isEmpty();
        boolean noUsername = username == null
                || username.trim().isEmpty();
        if (noEmail && noUsername) {
            return "Type your email or your Home Assistant login"
                    + " username above first. Nothing was saved,"
                    + " and no token was emailed.";
        }
        return "";
    }

    // Plain words after Save lookup details. Never claims the
    // email or username is active before the server says so.
    public static String contactSavedMessage(ContactState state,
                                             String enteredEmail,
                                             String enteredUsername) {
        StringBuilder out = new StringBuilder("Lookup details saved.");
        if (state != null && !state.pendingEmail.isEmpty()) {
            out.append(" Your email is NOT active yet: people cannot")
                    .append(" find you by it and recovery email cannot")
                    .append(" use it until you verify it.");
            if (state.hasVerificationSent && state.verificationSent) {
                out.append(" A one-time verification token was")
                        .append(" emailed to ").append(state.pendingEmail)
                        .append(". Type it in the verification box")
                        .append(" below within one hour, then tap")
                        .append(" Verify email.");
            } else if (!state.limit.isEmpty()) {
                out.append(" ").append(state.limit)
                        .append(". Save your lookup details again")
                        .append(" later to email a new token.");
            } else {
                // No token was sent on this save (for example the
                // email box was blank, so the server kept the
                // pending email and emailed nothing). Never imply
                // a token is on its way.
                out.append(" No new token was emailed just now.")
                        .append(" Type your email above, then tap")
                        .append(" \"Email me a new token\" to get a new")
                        .append(" one, then type that token below")
                        .append(" within one hour and tap Verify email.");
            }
        } else if (state != null && state.emailVerified
                && !state.email.isEmpty()) {
            out.append(" Your email ").append(state.email)
                    .append(" is verified and active for private-chat")
                    .append(" lookup and recovery.");
        } else if (enteredEmail != null && !enteredEmail.trim().isEmpty()) {
            out.append(" If a verification token was emailed to ")
                    .append(enteredEmail.trim())
                    .append(", type it below within one hour and tap")
                    .append(" Verify email. The email is not active")
                    .append(" for lookup or recovery until verified.");
        }
        if (state != null && state.usernameVerified
                && !state.username.isEmpty()) {
            out.append(" Username ").append(state.username)
                    .append(" matches your Home Assistant login and")
                    .append(" is active for lookup.");
        } else if (enteredUsername != null
                && !enteredUsername.trim().isEmpty()) {
            out.append(" Username is only active if it matches your")
                    .append(" Home Assistant login username exactly;")
                    .append(" you cannot claim a different username.");
        }
        return out.toString();
    }

    public static String verifyEmailMessage(ContactState state) {
        if (state != null && state.emailVerified
                && !state.email.isEmpty()) {
            return "Email verified: " + state.email
                    + " is now active. People can find you by that"
                    + " exact email for private chat, and recovery"
                    + " email can reach you.";
        }
        if (state != null && !state.pendingEmail.isEmpty()) {
            return "Email is still not verified, so it is not active"
                    + " for lookup or recovery yet. Type the token"
                    + " from the email, or save your lookup details"
                    + " again to email a new token.";
        }
        return "The server did not confirm verification, so treat"
                + " the email as not active yet.";
    }

    // Plain words for contact/verify refusals, from the server's
    // own messages (integration __init__.py set_my_contact /
    // verify_email). Unknown refusals fall through plainly.
    public static String contactErrorMessage(String json,
                                             String fallback) {
        String message = jsonString(json, "message")
                .toLowerCase(Locale.ROOT);
        if (message.contains("username must match")) {
            return "Not saved: the username must match your Home"
                    + " Assistant login username exactly. You cannot"
                    + " claim a different username.";
        }
        if (message.contains("verification token invalid")
                || message.contains("token invalid or expired")) {
            return "That verification token is wrong or expired."
                    + " Tokens last one hour and work once. Save"
                    + " your lookup details again to email a new"
                    + " token, then type the new one.";
        }
        if (message.contains("too many attempts")) {
            return "Too many verification tries. Wait a while,"
                    + " then try again.";
        }
        if (message.contains("already registered")) {
            return "Not saved: that username or email is already"
                    + " registered to another account.";
        }
        if (message.contains("invalid email")) {
            return "Not saved: that email does not look right.";
        }
        if (message.contains("invalid username")) {
            return "Not saved: username must be 3-64 letters,"
                    + " numbers, dots, dashes, or underscores, and"
                    + " must match your Home Assistant login"
                    + " username exactly.";
        }
        return wsErrorMessage(json, fallback);
    }

    // Exact username/email lookup only. The server answers the
    // same either way; it never confirms the account exists.
    public static String wsPrivateRequest(int id, String lookup) {
        return wsAction(id, "private_request", dataString("lookup", lookup));
    }

    public static String wsPrivateRequests(int id) {
        return wsAction(id, "private_requests", "{}");
    }

    public static String wsPrivateRespond(int id, String requestId,
                                          boolean accept) {
        return wsAction(id, "private_respond",
                "{\"request_id\":\""
                + jsonEscape(requestId == null ? "" : requestId)
                + "\",\"accept\":" + accept + "}");
    }

    public static String wsPrivateClaim(int id, String groupTag) {
        return wsAction(id, "private_claim",
                dataString("group_tag", groupTag));
    }

    public static String wsBlock(int id, String lookup) {
        return wsAction(id, "block", dataString("lookup", lookup));
    }

    public static String wsEndPrivate(int id, String groupTag) {
        return wsAction(id, "end_private",
                dataString("group_tag", groupTag));
    }

    public static final class PrivateRequest {
        public String id = "";
        public String fromUserId = "";
        public String toUserId = "";
        public String status = "";
        public long createdAt;
        public String groupTag = "";
        // Added by integration v0.3.1; empty from older servers.
        // direction is "incoming" / "outgoing" for the signed-in
        // user; displayName/username name the other party.
        public String direction = "";
        public String displayName = "";
        public String username = "";

        public String otherName() {
            return !displayName.isEmpty() ? displayName : username;
        }

        public boolean isIncoming(String ownUserId) {
            if ("incoming".equals(direction)) {
                return true;
            }
            if ("outgoing".equals(direction)) {
                return false;
            }
            return ownUserId != null && !ownUserId.isEmpty()
                    && ownUserId.equals(toUserId);
        }

        public boolean isOutgoing(String ownUserId) {
            if ("outgoing".equals(direction)) {
                return true;
            }
            if ("incoming".equals(direction)) {
                return false;
            }
            return ownUserId != null && !ownUserId.isEmpty()
                    && ownUserId.equals(fromUserId);
        }

        // Accept/Decline only on a pending incoming request.
        // Older servers send no direction: then fall back to the
        // own user id, and if that is unknown too keep the old
        // behaviour (show the buttons; the server still refuses
        // anyone who is not the recipient).
        public boolean canRespond(String ownUserId) {
            if (!"pending".equals(status)) {
                return false;
            }
            if (!direction.isEmpty()) {
                return "incoming".equals(direction);
            }
            if (ownUserId == null || ownUserId.isEmpty()) {
                return true;
            }
            return ownUserId.equals(toUserId);
        }
    }

    // {"requests":[{id,from_user_id,to_user_id,status,
    //               created_at,group_tag,direction,
    //               display_name,username},..]}
    // direction/display_name/username are absent from older
    // servers; they parse as "" and the old behaviour applies.
    public static List<PrivateRequest> parsePrivateRequests(String json) {
        List<PrivateRequest> out = new ArrayList<>();
        if (json == null) {
            return out;
        }
        int at = json.indexOf("\"requests\"");
        String body = at < 0 ? json : json.substring(at);
        for (String obj : LockedBook.splitObjects(body, "\"from_user_id\"")) {
            PrivateRequest r = new PrivateRequest();
            r.id = jsonString(obj, "id");
            r.fromUserId = jsonString(obj, "from_user_id");
            r.toUserId = jsonString(obj, "to_user_id");
            r.status = jsonString(obj, "status");
            r.createdAt = jsonLong(obj, "created_at", 0);
            r.groupTag = jsonString(obj, "group_tag");
            r.direction = jsonString(obj, "direction");
            r.displayName = jsonString(obj, "display_name");
            r.username = jsonString(obj, "username");
            if (!r.id.isEmpty()) {
                out.add(r);
            }
        }
        return out;
    }

    // Own user id from an action "me" result account, or "".
    // (Older servers' private requests carry user ids only, so
    // without this the app cannot tell incoming from outgoing
    // and says so; v0.3.1+ sends direction and the other name.)
    public static String parseMeUserId(String json) {
        if (json == null) {
            return "";
        }
        int at = json.lastIndexOf("\"account\"");
        if (at < 0) {
            return "";
        }
        String tail = json.substring(at);
        if (tail.contains("\"account\":null")
                || tail.contains("\"account\": null")) {
            return "";
        }
        return jsonString(tail, "user_id");
    }

    // Balanced {...} object stored under "key", or "".
    public static String extractJsonObject(String json, String key) {
        if (json == null) {
            return "";
        }
        int at = json.indexOf("\"" + key + "\"");
        if (at < 0) {
            return "";
        }
        int start = json.indexOf('{', at);
        if (start < 0) {
            return "";
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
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
                    return json.substring(start, i + 1);
                }
            }
        }
        return "";
    }

    public static String actionStatus(String json) {
        return jsonString(json, "status");
    }

    // Contact validation mirrors access.py exactly.
    public static boolean validContactEmail(String email) {
        String e = email == null ? "" : email.trim();
        int at = e.indexOf('@');
        return at > 0 && at == e.lastIndexOf('@')
                && e.indexOf('.', at) > at + 1
                && !e.contains(" ") && !e.endsWith(".");
    }

    public static boolean validContactUsername(String username) {
        String u = username == null ? "" : username.trim();
        if (u.length() < 3 || u.length() > 64) {
            return false;
        }
        for (int i = 0; i < u.length(); i++) {
            char c = u.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '_' && c != '.'
                    && c != '-') {
                return false;
            }
        }
        return true;
    }

    // ---- v0.3 account recovery (public HTTPS endpoints) ----
    // http_views.py: GET  /api/meshtastic_locked_groups/form_token
    //                POST /api/meshtastic_locked_groups/recover
    //                     {kind, identifier, website, form_token}
    //                POST /api/meshtastic_locked_groups/reset_password
    //                     {token, new_password}
    // Answers are generic: they never confirm an account exists.
    public static String formTokenPath(Server server) {
        return server.base + "/api/meshtastic_locked_groups/form_token";
    }

    public static String recoverPath(Server server) {
        return server.base + "/api/meshtastic_locked_groups/recover";
    }

    public static String resetPasswordPath(Server server) {
        return server.base
                + "/api/meshtastic_locked_groups/reset_password";
    }

    public static String setupPageUrl(Server server) {
        return server.base + "/api/meshtastic_locked_groups/setup";
    }

    public static String recoverBody(String kind, String identifier,
                                     String formToken) {
        return "{\"kind\":\""
                + jsonEscape("username".equals(kind) ? "username"
                        : "password")
                + "\",\"identifier\":\""
                + jsonEscape(identifier == null ? "" : identifier.trim())
                + "\",\"website\":\"\",\"form_token\":\""
                + jsonEscape(formToken == null ? "" : formToken) + "\"}";
    }

    // New password passed through exactly, any characters.
    public static String resetPasswordBody(String token,
                                           String newPassword) {
        return "{\"token\":\""
                + jsonEscape(token == null ? "" : token.trim())
                + "\",\"new_password\":\""
                + jsonEscape(newPassword == null ? "" : newPassword)
                + "\"}";
    }
}
