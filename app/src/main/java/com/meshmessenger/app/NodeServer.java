package com.meshmessenger.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

// Node-network server session: secure login to the Home Assistant
// server on the node network, for locked groups. Separate from the
// at-home connection in Direct (multiple people at home sharing
// that home's own Home Assistant) — nothing here touches it, its
// settings, or its automatic connection. Network steps start
// from the user tapping Log in, Connect, a group, or Log out on
// the node-network screen, with one quiet exception the user
// asked for: while logged in, a presence check-in ("I'm here",
// no location, no content) every 2 minutes, so the server only
// relays locked chat over the mesh when a member is not online.
// It stops on logout and fails silently offline.
public final class NodeServer {
    public interface Callback {
        void onStatus(String message);
        void onGroups(List<NodeServerLogic.Group> groups, String message);
        void onHistory(String key, List<NodeServerLogic.Record> records,
                       String message);
        void onSent(String groupTag, boolean sent, String message);
        void onPrivateRequests(
                java.util.List<NodeServerLogic.PrivateRequest> requests,
                String ownUserId, String message);
        void onActionResult(String action, boolean ok, String message,
                            String bundleJson, String groupTag);
        void onRecovery(String message);
    }

    private final SharedPreferences prefs;
    private volatile boolean busy = false;
    private final Handler presenceHandler =
            new Handler(Looper.getMainLooper());
    private volatile boolean presenceRunning = false;
    private volatile boolean checkInBusy = false;
    private volatile long lastCheckInMs = 0;
    private final Runnable presenceTick = new Runnable() {
        @Override public void run() {
            if (!presenceRunning) {
                return;
            }
            if (!loggedIn()) {
                stopPresence();
                return;
            }
            checkInQuiet();
            presenceHandler.postDelayed(this,
                    NodeServerLogic.CHECK_IN_INTERVAL_MS);
        }
    };

    public NodeServer(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(NodeServerLogic.PREFS_NAME, 0);
    }

    public String savedServer() {
        return this.prefs.getString("server", "");
    }

    public String savedUsername() {
        return this.prefs.getString("username", "");
    }

    public boolean loggedIn() {
        return !this.prefs.getString("refresh", "").isEmpty()
                && !savedServer().isEmpty();
    }

    public boolean busy() {
        return this.busy;
    }

    private NodeServerLogic.Server savedParsed() {
        String[] error = {""};
        return NodeServerLogic.parseServer(savedServer(), error);
    }

    public void login(String serverRaw, String username, final String password,
                      final Callback cb) {
        if (this.busy) {
            cb.onStatus("Already working — wait for that to finish.");
            return;
        }
        String[] error = {""};
        final NodeServerLogic.Server server =
                NodeServerLogic.parseServer(serverRaw, error);
        if (server == null) {
            cb.onStatus(error[0]);
            return;
        }
        final String user = username == null ? "" : username.trim();
        if (user.isEmpty()) {
            cb.onStatus("Type your username for the node-network server.");
            return;
        }
        if (password == null || password.isEmpty()) {
            cb.onStatus("Type your password for the node-network server.");
            return;
        }
        this.busy = true;
        cb.onStatus("Logging in to the node-network server…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String flowJson = post(server.base + "/auth/login_flow",
                            NodeServerLogic.loginStartBody(server),
                            "application/json");
                    String flowId = NodeServerLogic.jsonString(flowJson, "flow_id");
                    if (flowId.isEmpty()) {
                        throw new Failure("The server did not start a login. "
                                + "Check the server address.");
                    }
                    String submitJson = post(
                            server.base + "/auth/login_flow/" + flowId,
                            NodeServerLogic.loginSubmitBody(server, user, password),
                            "application/json");
                    if (NodeServerLogic.loginStep(submitJson)
                            != NodeServerLogic.STEP_DONE) {
                        throw new Failure(NodeServerLogic.loginErrorMessage(
                                200, submitJson));
                    }
                    String code = NodeServerLogic.jsonString(submitJson, "result");
                    if (code.isEmpty()) {
                        throw new Failure("Login did not finish. Try again.");
                    }
                    String tokenJson = post(server.base + "/auth/token",
                            NodeServerLogic.tokenExchangeBody(server, code),
                            "application/x-www-form-urlencoded");
                    storeTokens(server, user, tokenJson);
                    startPresence();
                    cb.onStatus("Logged in as " + user
                            + ". Asking the server for your locked groups…");
                    myGroups(server, cb);
                } catch (Failure f) {
                    cb.onStatus(f.getMessage());
                } catch (HttpFailure h) {
                    cb.onStatus(NodeServerLogic.loginErrorMessage(h.code, h.body));
                } catch (Exception e) {
                    cb.onStatus("Could not reach the node-network server. "
                            + "Check the address and your connection, then try again.");
                } finally {
                    NodeServer.this.busy = false;
                }
            }
        }, "node-server-login").start();
    }

    // Manual Connect with a saved session. Never called automatically.
    public void connectSaved(final Callback cb) {
        if (this.busy) {
            cb.onStatus("Already working — wait for that to finish.");
            return;
        }
        final NodeServerLogic.Server server = savedParsed();
        if (server == null || !loggedIn()) {
            cb.onStatus("Log in first — there is no saved node-network session.");
            return;
        }
        this.busy = true;
        cb.onStatus("Connecting to the node-network server…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    startPresence();
                    myGroups(server, cb);
                } catch (Failure f) {
                    cb.onStatus(f.getMessage());
                } catch (Exception e) {
                    cb.onStatus("Could not reach the node-network server. "
                            + "Check your connection, then tap Connect again.");
                } finally {
                    NodeServer.this.busy = false;
                }
            }
        }, "node-server-connect").start();
    }

    // History for an own group tag, "public", or "emergency".
    // No login means no server connection and no history.
    public void loadHistory(final String key, final Callback cb) {
        if (this.busy) {
            cb.onStatus("Already working — wait for that to finish.");
            return;
        }
        final NodeServerLogic.Server server = savedParsed();
        if (server == null || !loggedIn()) {
            cb.onHistory(key, null,
                    "Log in first — no server history without login.");
            return;
        }
        if (!NodeServerLogic.isServerHistoryKey(key)) {
            cb.onHistory(key, null, "That is not a history the server has.");
            return;
        }
        this.busy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String token = freshAccessToken(server);
                    String reply = websocketCommand(server, token,
                            NodeServerLogic.wsHistory(2, key), 2);
                    if (NodeServerLogic.wsSuccess(reply)) {
                        cb.onHistory(key,
                                NodeServerLogic.parseHistory(reply), "");
                    } else {
                        cb.onHistory(key, null, NodeServerLogic
                                .wsErrorMessage(reply,
                                        "The server did not return that history."));
                    }
                } catch (Failure f) {
                    cb.onHistory(key, null, f.getMessage());
                } catch (Exception e) {
                    cb.onHistory(key, null,
                            "Could not reach the node-network server.");
                } finally {
                    NodeServer.this.busy = false;
                }
            }
        }, "node-server-history").start();
    }

    // Send one message to an own locked group through the
    // server (send_group_message). Only from the user tapping
    // send; no login means no connection and nothing sent.
    public void sendGroupMessage(final String groupTag, final String text,
                                 final Callback cb) {
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) {
            cb.onSent(groupTag, false, "Type a message first.");
            return;
        }
        if (Logic.utf8Bytes(trimmed)
                > NodeServerLogic.MAX_SERVER_TEXT_BYTES) {
            cb.onSent(groupTag, false,
                    "Too long for one locked message through the server: "
                    + Logic.utf8Bytes(trimmed) + " bytes, max "
                    + NodeServerLogic.MAX_SERVER_TEXT_BYTES
                    + " bytes. Shorten it. Nothing was sent.");
            return;
        }
        if (this.busy) {
            cb.onSent(groupTag, false,
                    "Already working — wait for that to finish.");
            return;
        }
        final NodeServerLogic.Server server = savedParsed();
        if (server == null || !loggedIn()) {
            cb.onSent(groupTag, false,
                    "Log in first — nothing is sent through the "
                    + "server without login.");
            return;
        }
        this.busy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String token = freshAccessToken(server);
                    String reply = websocketCommand(server, token,
                            NodeServerLogic.wsSendGroupMessage(
                                    3, groupTag, trimmed), 3);
                    if (NodeServerLogic.wsSent(reply)) {
                        cb.onSent(groupTag, true,
                                "Sent through the server to that "
                                + "locked group.");
                    } else if (NodeServerLogic.wsSuccess(reply)) {
                        cb.onSent(groupTag, false,
                                "The server did not confirm sending, "
                                + "so treat it as not sent.");
                    } else {
                        cb.onSent(groupTag, false, NodeServerLogic
                                .wsErrorMessage(reply,
                                        "The server did not send that message."));
                    }
                } catch (Failure f) {
                    cb.onSent(groupTag, false, f.getMessage());
                } catch (Exception e) {
                    cb.onSent(groupTag, false,
                            "Could not reach the node-network server, "
                            + "so nothing was sent through it.");
                } finally {
                    NodeServer.this.busy = false;
                }
            }
        }, "node-server-send").start();
    }

    // ---- v0.3 actions: private chat, contact, roles ----
    // All require login and a user tap. Role checks are the
    // server's; a refusal comes back plain, nothing is faked.
    private interface ActionReply {
        void handle(String reply) throws Exception;
    }

    private void runAction(final String action, final String command,
                           final int commandId, final Callback cb,
                           final ActionReply replyHandler) {
        if (this.busy) {
            cb.onActionResult(action, false,
                    "Already working — wait for that to finish.", "", "");
            return;
        }
        final NodeServerLogic.Server server = savedParsed();
        if (server == null || !loggedIn()) {
            cb.onActionResult(action, false,
                    "Log in first — no server connection without login.",
                    "", "");
            return;
        }
        this.busy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String token = freshAccessToken(server);
                    String reply = websocketCommand(server, token,
                            command, commandId);
                    if (!NodeServerLogic.wsSuccess(reply)) {
                        boolean contactAction =
                                "set_my_contact".equals(action)
                                || "verify_email".equals(action);
                        cb.onActionResult(action, false,
                                contactAction
                                        ? NodeServerLogic
                                                .contactErrorMessage(reply,
                                                        "The server said"
                                                        + " no to that.")
                                        : NodeServerLogic.wsErrorMessage(
                                                reply,
                                                "The server said no"
                                                + " to that."),
                                "", "");
                        return;
                    }
                    replyHandler.handle(reply);
                } catch (Failure f) {
                    cb.onActionResult(action, false, f.getMessage(), "", "");
                } catch (Exception e) {
                    cb.onActionResult(action, false,
                            "Could not reach the node-network server.",
                            "", "");
                } finally {
                    NodeServer.this.busy = false;
                }
            }
        }, "node-server-action").start();
    }

    public void setMyContact(String email, String username,
                             String displayName, final Callback cb) {
        final String e = email == null ? "" : email.trim();
        final String u = username == null ? "" : username.trim();
        if (!e.isEmpty() && !NodeServerLogic.validContactEmail(e)) {
            cb.onActionResult("set_my_contact", false,
                    "That email does not look right. Nothing was saved.",
                    "", "");
            return;
        }
        if (!u.isEmpty() && !NodeServerLogic.validContactUsername(u)) {
            cb.onActionResult("set_my_contact", false,
                    "Username must be 3-64 letters, numbers, dots, "
                    + "dashes, or underscores, and must match your "
                    + "Home Assistant login username exactly. "
                    + "Nothing was saved.", "", "");
            return;
        }
        runAction("set_my_contact",
                NodeServerLogic.wsSetMyContact(4, e, u, displayName), 4, cb,
                new ActionReply() {
                    @Override public void handle(String reply) {
                        // Server state decides what is active: a
                        // pending email is NOT findable and does
                        // not route recovery until verify_email.
                        cb.onActionResult("set_my_contact", true,
                                NodeServerLogic.contactSavedMessage(
                                        NodeServerLogic
                                                .parseContactState(reply),
                                        e, u),
                                "", "");
                    }
                });
    }

    // Verify the pending email with the one-time token the
    // server emailed (integration verify_email {token}). No
    // separate resend action exists: saving lookup details
    // again with the same email emails a new token.
    public void verifyEmail(String token, final Callback cb) {
        String t = token == null ? "" : token.trim();
        if (t.isEmpty()) {
            cb.onActionResult("verify_email", false,
                    "Type the verification token from the email "
                    + "first. Your email is not active until it "
                    + "is verified.", "", "");
            return;
        }
        runAction("verify_email",
                NodeServerLogic.wsVerifyEmail(4, t), 4, cb,
                new ActionReply() {
                    @Override public void handle(String reply) {
                        NodeServerLogic.ContactState state =
                                NodeServerLogic.parseContactState(reply);
                        boolean verified = state.emailVerified
                                && !state.email.isEmpty();
                        cb.onActionResult("verify_email", verified,
                                NodeServerLogic.verifyEmailMessage(state),
                                "", "");
                    }
                });
    }

    public void privateRequest(String lookup, final Callback cb) {
        String look = lookup == null ? "" : lookup.trim();
        if (look.isEmpty()) {
            cb.onActionResult("private_request", false,
                    "Type their exact username or email first.", "", "");
            return;
        }
        runAction("private_request",
                NodeServerLogic.wsPrivateRequest(4, look), 4, cb,
                new ActionReply() {
                    @Override public void handle(String reply) {
                        // Generic either way, exactly as the server
                        // answers: existence is never confirmed.
                        cb.onActionResult("private_request", true,
                                "If that account is registered, your "
                                + "private chat request is on its way. "
                                + "Requests expire after 7 days.",
                                "", "");
                    }
                });
    }

    public void blockUser(String lookup, final Callback cb) {
        String look = lookup == null ? "" : lookup.trim();
        if (look.isEmpty()) {
            cb.onActionResult("block", false,
                    "Type their exact username or email first.", "", "");
            return;
        }
        runAction("block", NodeServerLogic.wsBlock(4, look), 4, cb,
                new ActionReply() {
                    @Override public void handle(String reply) {
                        cb.onActionResult("block", true,
                                "If that account is registered, it is "
                                + "now blocked. Pending requests between "
                                + "you are declined.", "", "");
                    }
                });
    }

    public void loadPrivateRequests(final Callback cb) {
        if (this.busy) {
            cb.onPrivateRequests(null, "",
                    "Already working — wait for that to finish.");
            return;
        }
        final NodeServerLogic.Server server = savedParsed();
        if (server == null || !loggedIn()) {
            cb.onPrivateRequests(null, "",
                    "Log in first — no private chat requests without login.");
            return;
        }
        this.busy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String token = freshAccessToken(server);
                    String me = websocketCommand(server, token,
                            NodeServerLogic.wsMe(4), 4);
                    String ownId = NodeServerLogic.wsSuccess(me)
                            ? NodeServerLogic.parseMeUserId(me) : "";
                    String reply = websocketCommand(server, token,
                            NodeServerLogic.wsPrivateRequests(5), 5);
                    if (NodeServerLogic.wsSuccess(reply)) {
                        cb.onPrivateRequests(
                                NodeServerLogic.parsePrivateRequests(reply),
                                ownId, "");
                    } else {
                        cb.onPrivateRequests(null, ownId,
                                NodeServerLogic.wsErrorMessage(reply,
                                        "The server did not return "
                                        + "private chat requests."));
                    }
                } catch (Failure f) {
                    cb.onPrivateRequests(null, "", f.getMessage());
                } catch (Exception e) {
                    cb.onPrivateRequests(null, "",
                            "Could not reach the node-network server.");
                } finally {
                    NodeServer.this.busy = false;
                }
            }
        }, "node-server-private-requests").start();
    }

    public void privateRespond(String requestId, final boolean accept,
                               final Callback cb) {
        runAction("private_respond",
                NodeServerLogic.wsPrivateRespond(4, requestId, accept),
                4, cb, new ActionReply() {
                    @Override public void handle(String reply) {
                        String bundle = NodeServerLogic.extractJsonObject(
                                reply, "provisioning_bundle");
                        String tag = NodeServerLogic.jsonString(
                                reply, "group_tag");
                        cb.onActionResult("private_respond", true,
                                accept ? "Private chat accepted. It is a "
                                        + "locked chat for two; its keys "
                                        + "are being saved on this phone."
                                        : "Private chat request declined.",
                                bundle, tag);
                    }
                });
    }

    public void privateClaim(String groupTag, final Callback cb) {
        runAction("private_claim",
                NodeServerLogic.wsPrivateClaim(4, groupTag), 4, cb,
                new ActionReply() {
                    @Override public void handle(String reply) {
                        String bundle = NodeServerLogic.extractJsonObject(
                                reply, "provisioning_bundle");
                        cb.onActionResult("private_claim",
                                !bundle.isEmpty(),
                                bundle.isEmpty()
                                        ? "The server did not return keys "
                                                + "for that private chat."
                                        : "Private chat keys are being "
                                                + "saved on this phone.",
                                bundle, "");
                    }
                });
    }

    public void endPrivate(String groupTag, final Callback cb) {
        runAction("end_private",
                NodeServerLogic.wsEndPrivate(4, groupTag), 4, cb,
                new ActionReply() {
                    @Override public void handle(String reply) {
                        cb.onActionResult("end_private", true,
                                "Private chat ended on the server. "
                                + "Its keys were rotated away.", "", "");
                    }
                });
    }

    // ---- v0.3 account recovery (public, HTTPS only) ----
    // No login: these are the server's public forgot-password /
    // forgot-username endpoints. Answers stay generic.
    public void recover(String serverRaw, final String kind,
                        final String identifier, final Callback cb) {
        String[] error = {""};
        final NodeServerLogic.Server server =
                NodeServerLogic.parseServer(serverRaw, error);
        if (server == null) {
            cb.onRecovery(error[0]);
            return;
        }
        if (identifier == null || identifier.trim().isEmpty()) {
            cb.onRecovery("Type your email or username first.");
            return;
        }
        if (this.busy) {
            cb.onRecovery("Already working — wait for that to finish.");
            return;
        }
        this.busy = true;
        cb.onRecovery("Asking the server…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    long tokenAt = System.currentTimeMillis();
                    String tokenJson = get(
                            NodeServerLogic.formTokenPath(server));
                    String formToken =
                            NodeServerLogic.jsonString(tokenJson, "token");
                    // Server bot check: the form must take at
                    // least 3 seconds, as on the setup page.
                    long wait = 3300L
                            - (System.currentTimeMillis() - tokenAt);
                    if (wait > 0) {
                        Thread.sleep(wait);
                    }
                    String reply = post(NodeServerLogic.recoverPath(server),
                            NodeServerLogic.recoverBody(
                                    kind, identifier, formToken),
                            "application/json");
                    String message =
                            NodeServerLogic.jsonString(reply, "message");
                    cb.onRecovery(message.isEmpty()
                            ? "If that account is registered, recovery "
                                    + "instructions are on their way."
                            : message);
                } catch (HttpFailure h) {
                    String message =
                            NodeServerLogic.jsonString(h.body, "message");
                    cb.onRecovery(message.isEmpty()
                            ? "The server did not answer that. Check the "
                                    + "server address and try again."
                            : message);
                } catch (Exception e) {
                    cb.onRecovery("Could not reach the node-network "
                            + "server. Check the https address and "
                            + "your connection, then try again.");
                } finally {
                    NodeServer.this.busy = false;
                }
            }
        }, "node-server-recover").start();
    }

    public void resetPassword(String serverRaw, final String token,
                              final String newPassword,
                              final Callback cb) {
        String[] error = {""};
        final NodeServerLogic.Server server =
                NodeServerLogic.parseServer(serverRaw, error);
        if (server == null) {
            cb.onRecovery(error[0]);
            return;
        }
        if (token == null || token.trim().isEmpty()) {
            cb.onRecovery("Paste the reset token from the email first.");
            return;
        }
        if (newPassword == null || newPassword.length() < 10) {
            cb.onRecovery("New password must be at least 10 characters. "
                    + "Any characters work.");
            return;
        }
        if (this.busy) {
            cb.onRecovery("Already working — wait for that to finish.");
            return;
        }
        this.busy = true;
        cb.onRecovery("Setting the new password…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String reply = post(
                            NodeServerLogic.resetPasswordPath(server),
                            NodeServerLogic.resetPasswordBody(
                                    token, newPassword),
                            "application/json");
                    boolean reset = reply.contains("\"reset\":true")
                            || reply.contains("\"reset\": true");
                    String limit =
                            NodeServerLogic.jsonString(reply, "limit");
                    cb.onRecovery(reset
                            ? "Password set. Log in with the new password."
                            : "The server could not set that password."
                                    + (limit.isEmpty() ? ""
                                            : " " + limit));
                } catch (HttpFailure h) {
                    String err =
                            NodeServerLogic.jsonString(h.body, "error");
                    cb.onRecovery(err.isEmpty()
                            ? "The server did not set that password. "
                                    + "The token may be used or expired; "
                                    + "ask for a new one."
                            : "The server said no: " + err);
                } catch (Exception e) {
                    cb.onRecovery("Could not reach the node-network "
                            + "server. Nothing was changed.");
                } finally {
                    NodeServer.this.busy = false;
                }
            }
        }, "node-server-reset").start();
    }

    // ---- presence check-in ("I'm here" only) ----
    // Starts on login / Connect / app resume while logged in,
    // repeats every 2 minutes, stops on logout. No location, no
    // content, no wake lock: if the phone sleeps or is offline
    // the check-in just does not happen and the server relays
    // over the mesh, the safe side.
    public void startPresence() {
        if (!loggedIn()) {
            return;
        }
        if (!presenceRunning) {
            presenceRunning = true;
            presenceHandler.removeCallbacks(presenceTick);
            presenceHandler.post(presenceTick);
        } else if (NodeServerLogic.checkInDue(true, lastCheckInMs,
                System.currentTimeMillis())) {
            checkInQuiet();
        }
    }

    // App came to the foreground: check in now if due, and make
    // sure the interval is running again after sleep/background.
    public void onForeground() {
        startPresence();
    }

    public void stopPresence() {
        presenceRunning = false;
        presenceHandler.removeCallbacks(presenceTick);
    }

    private void checkInQuiet() {
        final NodeServerLogic.Server server = savedParsed();
        if (server == null || !loggedIn() || checkInBusy) {
            return;
        }
        checkInBusy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String token = freshAccessToken(server);
                    String reply = websocketCommand(server, token,
                            NodeServerLogic.wsCheckIn(5), 5);
                    if (NodeServerLogic.wsSuccess(reply)) {
                        lastCheckInMs = System.currentTimeMillis();
                    }
                } catch (Exception ignored) {
                    // Offline or expired: say nothing. No check-in
                    // recorded server-side means mesh relay, safe.
                } finally {
                    checkInBusy = false;
                }
            }
        }, "node-server-check-in").start();
    }

    // Clears only the node-network session. Home settings untouched.
    public void logout(final Callback cb) {
        stopPresence();
        final NodeServerLogic.Server server = savedParsed();
        final String refresh = this.prefs.getString("refresh", "");
        this.prefs.edit().clear().apply();
        cb.onStatus("Logged out of the node-network server.");
        if (server != null && !refresh.isEmpty()) {
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        post(server.base + "/auth/token",
                                NodeServerLogic.revokeBody(refresh),
                                "application/x-www-form-urlencoded");
                    } catch (Exception ignored) {
                        // Local session is already cleared either way.
                    }
                }
            }, "node-server-logout").start();
        }
    }

    // Own groups only (my_groups): a normal logged-in member
    // sees the locked groups they belong to, nothing else.
    private void myGroups(NodeServerLogic.Server server, Callback cb)
            throws Exception {
        String token = freshAccessToken(server);
        String reply = websocketCommand(server, token,
                NodeServerLogic.wsMyGroups(1), 1);
        if (NodeServerLogic.wsSuccess(reply)) {
            List<NodeServerLogic.Group> groups =
                    NodeServerLogic.parseGroups(reply);
            cb.onGroups(groups, groups.isEmpty()
                    ? "Logged in. This account has no locked groups yet. "
                      + "Public and emergency history below still work."
                    : "Logged in. Tap one of your locked groups to read "
                      + "its history and send through the server, or "
                      + "open public / emergency history.");
        } else {
            cb.onGroups(null, NodeServerLogic.wsErrorMessage(reply,
                    NodeServerLogic.DENIED_MESSAGE));
        }
    }

    private void storeTokens(NodeServerLogic.Server server, String user,
                             String tokenJson) throws Failure {
        String access = NodeServerLogic.jsonString(tokenJson, "access_token");
        String refresh = NodeServerLogic.jsonString(tokenJson, "refresh_token");
        long expiresIn = NodeServerLogic.jsonLong(tokenJson, "expires_in", 1800);
        if (access.isEmpty()) {
            throw new Failure("Login did not finish. Try again.");
        }
        SharedPreferences.Editor e = this.prefs.edit()
                .putString("server", server.base)
                .putString("username", user)
                .putString("access", access)
                .putLong("expiresAt",
                        System.currentTimeMillis() + expiresIn * 1000L);
        if (!refresh.isEmpty()) {
            e.putString("refresh", refresh);
        }
        e.apply();
    }

    private String freshAccessToken(NodeServerLogic.Server server)
            throws Exception {
        String access = this.prefs.getString("access", "");
        long expiresAt = this.prefs.getLong("expiresAt", 0);
        if (!access.isEmpty()
                && !NodeServerLogic.tokenExpired(
                        expiresAt, System.currentTimeMillis())) {
            return access;
        }
        String refresh = this.prefs.getString("refresh", "");
        if (refresh.isEmpty()) {
            throw new Failure("Your node-network login has expired. Log in again.");
        }
        String tokenJson;
        try {
            tokenJson = post(server.base + "/auth/token",
                    NodeServerLogic.refreshBody(server, refresh),
                    "application/x-www-form-urlencoded");
        } catch (HttpFailure h) {
            if (h.code == 400 || h.code == 401) {
                this.prefs.edit().clear().apply();
                throw new Failure(
                        "Your node-network login is no longer valid. Log in again.");
            }
            throw h;
        }
        storeTokens(server, savedUsername(), tokenJson);
        return this.prefs.getString("access", "");
    }

    private static final class Failure extends Exception {
        Failure(String message) { super(message); }
    }

    private static final class HttpFailure extends Exception {
        final int code;
        final String body;
        HttpFailure(int code, String body) {
            super("http " + code);
            this.code = code;
            this.body = body;
        }
    }

    private String get(String url) throws IOException, HttpFailure {
        HttpsURLConnection conn =
                (HttpsURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept", "application/json");
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300
                ? conn.getInputStream() : conn.getErrorStream();
        String text = in == null ? "" : readAll(in);
        conn.disconnect();
        if (code < 200 || code >= 300) {
            throw new HttpFailure(code, text);
        }
        return text;
    }

    private String post(String url, String body, String contentType)
            throws IOException, HttpFailure {
        HttpsURLConnection conn =
                (HttpsURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", contentType);
        conn.setRequestProperty("Accept", "application/json");
        conn.setDoOutput(true);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        OutputStream out = conn.getOutputStream();
        out.write(bytes);
        out.close();
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300
                ? conn.getInputStream() : conn.getErrorStream();
        String text = in == null ? "" : readAll(in);
        conn.disconnect();
        if (code < 200 || code >= 300) {
            throw new HttpFailure(code, text);
        }
        return text;
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int n;
        while ((n = in.read(chunk)) > 0) {
            buf.write(chunk, 0, n);
            if (buf.size() > 1024 * 1024) {
                break;
            }
        }
        in.close();
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    // One authenticated websocket command over WSS. The server is
    // only ever contacted here after a login, from a user tap.
    private String websocketCommand(NodeServerLogic.Server server,
                                    String accessToken, String command,
                                    int commandId) throws Exception {
        SSLSocketFactory factory =
                (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket socket = (SSLSocket) factory.createSocket();
        try {
            socket.connect(new InetSocketAddress(server.host, server.port),
                    15000);
            SSLParameters params = socket.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            if (Build.VERSION.SDK_INT >= 24) {
                try {
                    params.setServerNames(java.util.Collections
                            .<javax.net.ssl.SNIServerName>singletonList(
                                    new SNIHostName(server.host)));
                } catch (IllegalArgumentException ignored) {
                    // IP literal: hostname check still applies.
                }
            }
            socket.setSSLParameters(params);
            socket.setSoTimeout(20000);
            socket.startHandshake();

            OutputStream out = socket.getOutputStream();
            BufferedInputStream in =
                    new BufferedInputStream(socket.getInputStream());
            byte[] keyBytes = new byte[16];
            new SecureRandom().nextBytes(keyBytes);
            String key = android.util.Base64.encodeToString(
                    keyBytes, android.util.Base64.NO_WRAP);
            String hostHeader = server.host.contains(":")
                    ? "[" + server.host + "]" : server.host;
            if (server.port != 443) {
                hostHeader += ":" + server.port;
            }
            String handshake = "GET " + server.websocketPath() + " HTTP/1.1\r\n"
                    + "Host: " + hostHeader + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            out.write(handshake.getBytes(StandardCharsets.UTF_8));
            out.flush();
            String headers = readHeaders(in);
            if (!headers.contains(" 101")) {
                throw new Failure("The server refused the secure connection.");
            }
            // auth_required -> auth -> auth_ok / auth_invalid
            String first = readTextFrame(in, out);
            if (first == null || !first.contains("auth_required")) {
                throw new Failure("The server did not ask for login as expected.");
            }
            writeTextFrame(out, NodeServerLogic.wsAuth(accessToken));
            String authReply = readTextFrame(in, out);
            if (authReply == null || !authReply.contains("auth_ok")) {
                this.prefs.edit().remove("access").putLong("expiresAt", 0).apply();
                throw new Failure(
                        "The server rejected the saved login. Log in again.");
            }
            writeTextFrame(out, command);
            for (int i = 0; i < 20; i++) {
                String msg = readTextFrame(in, out);
                if (msg == null) {
                    break;
                }
                if (NodeServerLogic.jsonLong(msg, "id", -1) == commandId) {
                    return msg;
                }
            }
            throw new Failure("The server did not answer. Try again.");
        } finally {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    private static String readHeaders(BufferedInputStream in)
            throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int matched = 0;
        int b;
        while ((b = in.read()) >= 0) {
            buf.write(b);
            if ((matched == 0 || matched == 2) && b == '\r') {
                matched++;
            } else if ((matched == 1 || matched == 3) && b == '\n') {
                matched++;
                if (matched == 4) {
                    break;
                }
            } else {
                matched = 0;
            }
            if (buf.size() > 16384) {
                break;
            }
        }
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void writeTextFrame(OutputStream out, String text)
            throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x81);
        if (payload.length < 126) {
            frame.write(0x80 | payload.length);
        } else if (payload.length < 65536) {
            frame.write(0x80 | 126);
            frame.write((payload.length >> 8) & 0xff);
            frame.write(payload.length & 0xff);
        } else {
            frame.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) {
                frame.write((int) ((payload.length >> (8 * i)) & 0xff));
            }
        }
        byte[] mask = new byte[4];
        new SecureRandom().nextBytes(mask);
        frame.write(mask);
        for (int i = 0; i < payload.length; i++) {
            frame.write(payload[i] ^ mask[i % 4]);
        }
        out.write(frame.toByteArray());
        out.flush();
    }

    private static void writePong(OutputStream out, byte[] payload)
            throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x8a);
        frame.write(0x80 | Math.min(payload.length, 125));
        byte[] mask = new byte[4];
        new SecureRandom().nextBytes(mask);
        frame.write(mask);
        for (int i = 0; i < Math.min(payload.length, 125); i++) {
            frame.write(payload[i] ^ mask[i % 4]);
        }
        out.write(frame.toByteArray());
        out.flush();
    }

    // Returns one complete text message, or null on close/EOF.
    private static String readTextFrame(BufferedInputStream in,
                                        OutputStream out) throws IOException {
        ByteArrayOutputStream assembled = new ByteArrayOutputStream();
        while (true) {
            int b0 = in.read();
            if (b0 < 0) {
                return null;
            }
            int b1 = in.read();
            if (b1 < 0) {
                return null;
            }
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0f;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7f;
            if (len == 126) {
                len = ((long) readByte(in) << 8) | readByte(in);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    len = (len << 8) | readByte(in);
                }
            }
            if (len > 4 * 1024 * 1024) {
                throw new IOException("websocket frame too large");
            }
            byte[] mask = new byte[4];
            if (masked) {
                readFully(in, mask);
            }
            byte[] payload = new byte[(int) len];
            readFully(in, payload);
            if (masked) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i % 4];
                }
            }
            if (opcode == 9) {
                writePong(out, payload);
                continue;
            }
            if (opcode == 8) {
                return null;
            }
            if (opcode == 1 || opcode == 0) {
                assembled.write(payload);
                if (fin) {
                    return new String(assembled.toByteArray(),
                            StandardCharsets.UTF_8);
                }
            }
            // Other opcodes (pong, binary) are ignored.
        }
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) {
            throw new IOException("unexpected end of stream");
        }
        return b;
    }

    private static void readFully(InputStream in, byte[] buf)
            throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) {
                throw new IOException("unexpected end of stream");
            }
            off += n;
        }
    }
}
