package com.meshmessenger.app;

import java.util.List;

// Plain-JVM checks for the node-network server login logic.
// The at-home connection logic is covered by UnitChecks and is
// unchanged by this work.
public final class NodeServerChecks {
    private static int passed = 0;

    private static void check(String name, boolean ok) {
        if (!ok) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
        System.out.println("ok - " + name);
    }

    public static void main(String[] args) {
        String[] error = {""};

        // Server address: https only, every address.
        NodeServerLogic.Server s = NodeServerLogic.parseServer(
                "https://node.example.org", error);
        check("https server accepted", s != null
                && "https://node.example.org".equals(s.base) && s.port == 443);
        check("bare host gets https", NodeServerLogic.parseServer(
                "node.example.org:8443/", error) != null
                && "https://node.example.org:8443".equals(
                        NodeServerLogic.parseServer(
                                "node.example.org:8443/", error).base));
        check("http refused (public)", NodeServerLogic.parseServer(
                "http://node.example.org", error) == null
                && error[0].contains("not secure"));
        check("http refused (LAN too)", NodeServerLogic.parseServer(
                "http://192.168.1.50:8123", error) == null);
        check("ws refused", NodeServerLogic.parseServer(
                "ws://node.example.org", error) == null);
        check("4403 proxy refused", NodeServerLogic.parseServer(
                "https://node.example.org:4403", error) == null
                && error[0].contains("4403"));
        check("credentials in address refused", NodeServerLogic.parseServer(
                "https://user:pass@node.example.org", error) == null);
        check("blank address refused, no baked default",
                NodeServerLogic.parseServer("", error) == null);
        check("websocket path derived", "/api/websocket".equals(s.websocketPath()));
        check("client_id is server origin",
                "https://node.example.org/".equals(s.clientId()));

        // Any-characters password preserved exactly, spaces included.
        String password = " p@ss w0rd!#$%^&*()_+-=[]{};':\"\\|,.<>/?`~ ";
        String body = NodeServerLogic.loginSubmitBody(s, "some user", password);
        check("password any characters preserved in JSON",
                password.equals(NodeServerLogic.jsonString(body, "password")));
        check("username preserved",
                "some user".equals(NodeServerLogic.jsonString(body, "username")));
        String form = NodeServerLogic.tokenExchangeBody(s, "code with +/=&");
        check("token form encodes code",
                form.contains("code=code+with+%2B%2F%3D%26")
                && form.startsWith("grant_type=authorization_code"));
        check("refresh form", NodeServerLogic.refreshBody(s, "r+t")
                .equals("grant_type=refresh_token&refresh_token=r%2Bt"
                        + "&client_id=https%3A%2F%2Fnode.example.org%2F"));

        // Login steps and plain errors.
        check("login form step", NodeServerLogic.loginStep(
                "{\"type\":\"form\",\"flow_id\":\"abc\",\"step_id\":\"init\"}")
                == NodeServerLogic.STEP_FORM);
        check("wrong password step", NodeServerLogic.loginStep(
                "{\"type\":\"form\",\"errors\":{\"base\":\"invalid_auth\"}}")
                == NodeServerLogic.STEP_INVALID);
        check("wrong password message", "Wrong username or password.".equals(
                NodeServerLogic.loginErrorMessage(200,
                        "{\"type\":\"form\",\"errors\":{\"base\":\"invalid_auth\"}}")));
        check("ban message", NodeServerLogic.loginErrorMessage(403, "")
                .contains("Wait a while"));
        check("done step", NodeServerLogic.loginStep(
                "{\"type\":\"create_entry\",\"result\":\"thecode\"}")
                == NodeServerLogic.STEP_DONE);

        // Token expiry / refresh timing.
        check("fresh token not expired",
                !NodeServerLogic.tokenExpired(1000000L, 0L));
        check("token near expiry refreshes",
                NodeServerLogic.tokenExpired(1000000L, 950000L));
        check("no token counts expired",
                NodeServerLogic.tokenExpired(0L, 0L));

        // Separate storage namespace from home settings.
        check("node session prefs separate from home prefs",
                "meshmessenger_node_server".equals(NodeServerLogic.PREFS_NAME)
                && !"meshmessenger".equals(NodeServerLogic.PREFS_NAME));

        // Websocket commands + denied handling.
        check("my groups command, not admin list_groups",
                NodeServerLogic.wsMyGroups(1)
                        .contains("meshtastic_locked_groups/my_groups")
                && !NodeServerLogic.wsMyGroups(1).contains("list_groups"));
        check("history command own group",
                NodeServerLogic.wsHistory(2, "abcd1234")
                        .contains("meshtastic_locked_groups/history")
                && NodeServerLogic.wsHistory(2, "abcd1234")
                        .contains("\"key\":\"abcd1234\""));
        check("history command public and emergency",
                NodeServerLogic.wsHistory(2, "public")
                        .contains("\"key\":\"public\"")
                && NodeServerLogic.wsHistory(2, "emergency")
                        .contains("\"key\":\"emergency\"")
                && NodeServerLogic.isServerHistoryKey("public")
                && NodeServerLogic.isServerHistoryKey("emergency")
                && NodeServerLogic.isServerHistoryKey("abcd1234")
                && !NodeServerLogic.isServerHistoryKey("all")
                && !NodeServerLogic.isServerHistoryKey(""));
        String sendCmd = NodeServerLogic.wsSendGroupMessage(
                3, "abcd1234", "hello \"there\"");
        check("send group message command",
                sendCmd.contains(
                        "meshtastic_locked_groups/send_group_message")
                && sendCmd.contains("\"group_tag\":\"abcd1234\"")
                && "hello \"there\"".equals(
                        NodeServerLogic.jsonString(sendCmd, "text")));
        String denied = "{\"id\":1,\"type\":\"result\",\"success\":false,"
                + "\"error\":{\"code\":\"unauthorized\","
                + "\"message\":\"Admin access required\"}}";
        check("denied detected", NodeServerLogic.wsDenied(denied)
                && !NodeServerLogic.wsSuccess(denied));
        check("denied message plain, no fake groups",
                NodeServerLogic.wsErrorMessage(denied, "fallback")
                        .contains("not a member of that group")
                && NodeServerLogic.DENIED_MESSAGE.contains("said no"));
        check("send denied plain, not sent",
                !NodeServerLogic.wsSent(denied)
                && NodeServerLogic.wsDenied(
                        "{\"success\":false,\"error\":{\"code\":"
                        + "\"unauthorized\",\"message\":"
                        + "\"not a member of this group\"}}"));
        check("send success parsed only when server says sent",
                NodeServerLogic.wsSent(
                        "{\"success\":true,\"result\":{\"sent\":true}}")
                && !NodeServerLogic.wsSent(
                        "{\"success\":true,\"result\":{}}"));
        check("server error codes plain",
                NodeServerLogic.wsErrorMessage(
                        "{\"success\":false,\"error\":{\"code\":"
                        + "\"unknown_group\",\"message\":\"x\"}}", "f")
                        .contains("does not know that group")
                && NodeServerLogic.wsErrorMessage(
                        "{\"success\":false,\"error\":{\"code\":"
                        + "\"not_loaded\",\"message\":\"x\"}}", "f")
                        .contains("not loaded"));

        // Group + history parsing.
        String groupsJson = "{\"id\":1,\"success\":true,\"result\":{\"groups\":["
                + "{\"group_tag\":\"aaaa1111\",\"name\":\"Rescue\","
                + "\"members\":[{\"member_id\":1,\"name\":\"Sam\"}]},"
                + "{\"group_tag\":\"bbbb2222\",\"name\":\"Public Works\"}]}}";
        List<NodeServerLogic.Group> groups =
                NodeServerLogic.parseGroups(groupsJson);
        check("groups parsed", groups.size() == 2
                && "Rescue".equals(groups.get(0).name)
                && "bbbb2222".equals(groups.get(1).tag));
        String myGroupsJson = "{\"id\":1,\"success\":true,\"result\":"
                + "{\"groups\":[{\"group_tag\":\"aaaa1111\","
                + "\"name\":\"Rescue\",\"epoch\":2,\"member_id\":7},"
                + "{\"group_tag\":\"bbbb2222\",\"name\":\"Roads\","
                + "\"epoch\":1,\"member_id\":3}]}}";
        List<NodeServerLogic.Group> myGroups =
                NodeServerLogic.parseGroups(myGroupsJson);
        check("my_groups parsed own groups only shape",
                myGroups.size() == 2
                && myGroups.get(0).memberId == 7
                && myGroups.get(0).epoch == 2
                && "Roads".equals(myGroups.get(1).name)
                && myGroups.get(1).memberId == 3
                && myGroups.get(0).memberNames.isEmpty());
        check("role empty when server carries none, shown only if carried",
                myGroups.get(0).role.isEmpty()
                && "head".equals(NodeServerLogic.parseGroups(
                        "{\"groups\":[{\"group_tag\":\"aaaa1111\","
                        + "\"name\":\"Rescue\",\"epoch\":1,"
                        + "\"member_id\":7,\"my_role\":\"head\"}]}")
                        .get(0).role));
        String historyJson = "{\"id\":2,\"success\":true,\"result\":{\"records\":["
                + "{\"ts\":1700000000,\"sender_member_id\":3,"
                + "\"text\":\"hello \\\"there\\\"\"}]}}";
        List<NodeServerLogic.Record> records =
                NodeServerLogic.parseHistory(historyJson);
        check("history parsed", records.size() == 1
                && records.get(0).senderMemberId == 3
                && "hello \"there\"".equals(records.get(0).text));


        String emergencyJson = "{\"id\":2,\"success\":true,\"result\":"
                + "{\"records\":["
                + "{\"ts\":1700000000,\"from_node\":123,\"text\":\"bridge out\","
                + "\"direction\":\"in\",\"verified\":true},"
                + "{\"ts\":1700000100,\"from_node\":456,\"text\":\"flood\","
                + "\"direction\":\"in\",\"verified\":false},"
                + "{\"ts\":1700000200,\"from_node\":null,\"text\":\"wind\","
                + "\"direction\":\"out\",\"verified\":true}]}}";
        List<NodeServerLogic.Record> emergency =
                NodeServerLogic.parseHistory(emergencyJson);
        check("emergency history verified flag parsed exactly",
                emergency.size() == 3
                && emergency.get(0).hasVerified
                && emergency.get(0).verified
                && emergency.get(0).fromNode == 123
                && emergency.get(1).hasVerified
                && !emergency.get(1).verified
                && emergency.get(2).verified);
        String publicJson = "{\"success\":true,\"result\":{\"records\":["
                + "{\"ts\":1700000000,\"from_node\":123,"
                + "\"text\":\"hello public\",\"direction\":\"in\"}]}}";
        List<NodeServerLogic.Record> publicRecords =
                NodeServerLogic.parseHistory(publicJson);
        check("public history parsed, no verified invented",
                publicRecords.size() == 1
                && "hello public".equals(publicRecords.get(0).text)
                && !publicRecords.get(0).hasVerified
                && !publicRecords.get(0).verified);
        check("history denied records empty, error plain",
                NodeServerLogic.parseHistory(denied).isEmpty()
                && NodeServerLogic.wsErrorMessage(denied, "f")
                        .contains("nothing was shown or sent"));


        // ---- v0.3 action / private chat / recovery ----
        check("my_groups role kind body parsed from server data",
                "head".equals(NodeServerLogic.parseGroups(
                        "{\"groups\":[{\"group_tag\":\"aaaa1111\","
                        + "\"name\":\"Rescue\",\"body_id\":\"b1\","
                        + "\"body_name\":\"Fire Dept\",\"kind\":\"group\","
                        + "\"epoch\":1,\"member_id\":7,"
                        + "\"my_role\":\"head\"}]}").get(0).role)
                && "private".equals(NodeServerLogic.parseGroups(
                        "{\"groups\":[{\"group_tag\":\"aaaa1111\","
                        + "\"name\":\"Private chat\",\"kind\":\"private\","
                        + "\"epoch\":1,\"member_id\":1,"
                        + "\"my_role\":\"worker\"}]}").get(0).kind));
        check("private request action exact lookup",
                NodeServerLogic.wsPrivateRequest(4, "sam@example.org")
                        .contains("meshtastic_locked_groups/action")
                && NodeServerLogic.wsPrivateRequest(4, "sam@example.org")
                        .contains("\"action\":\"private_request\"")
                && NodeServerLogic.wsPrivateRequest(4, "sam@example.org")
                        .contains("\"lookup\":\"sam@example.org\""));
        check("private respond accept decline builders",
                NodeServerLogic.wsPrivateRespond(4, "req1", true)
                        .contains("\"accept\":true")
                && NodeServerLogic.wsPrivateRespond(4, "req1", false)
                        .contains("\"accept\":false")
                && NodeServerLogic.wsBlock(4, "sam")
                        .contains("\"action\":\"block\"")
                && NodeServerLogic.wsEndPrivate(4, "aaaa1111")
                        .contains("\"action\":\"end_private\"")
                && NodeServerLogic.wsPrivateClaim(4, "aaaa1111")
                        .contains("\"action\":\"private_claim\"")
                && NodeServerLogic.wsPrivateRequests(4)
                        .contains("\"action\":\"private_requests\""));
        String requestsJson = "{\"success\":true,\"result\":{\"requests\":["
                + "{\"id\":\"r1\",\"from_user_id\":\"u1\","
                + "\"to_user_id\":\"u2\",\"status\":\"pending\","
                + "\"created_at\":1700000000,\"group_tag\":\"\"},"
                + "{\"id\":\"r2\",\"from_user_id\":\"u2\","
                + "\"to_user_id\":\"u1\",\"status\":\"accepted\","
                + "\"created_at\":1700000100,"
                + "\"group_tag\":\"aaaa1111\"}]}}";
        List<NodeServerLogic.PrivateRequest> requests =
                NodeServerLogic.parsePrivateRequests(requestsJson);
        check("private requests parsed",
                requests.size() == 2
                && "pending".equals(requests.get(0).status)
                && "u2".equals(requests.get(0).toUserId)
                && "aaaa1111".equals(requests.get(1).groupTag));
        // Old server payload (above): new fields absent, old
        // behaviour from own user id, buttons kept when unknown.
        check("old private requests payload still parses, fields empty",
                requests.get(0).direction.isEmpty()
                && requests.get(0).displayName.isEmpty()
                && requests.get(0).username.isEmpty()
                && requests.get(0).otherName().isEmpty());
        check("old payload direction from own user id",
                requests.get(0).isIncoming("u2")
                && requests.get(0).isOutgoing("u1")
                && !requests.get(0).isIncoming("")
                && !requests.get(0).isOutgoing(""));
        check("old payload accept only incoming pending, unknown kept",
                requests.get(0).canRespond("u2")
                && !requests.get(0).canRespond("u1")
                && requests.get(0).canRespond("")
                && !requests.get(1).canRespond("u1"));
        // New server payload: direction + other party's name.
        String namedJson = "{\"success\":true,\"result\":{\"requests\":["
                + "{\"id\":\"r3\",\"from_user_id\":\"u1\","
                + "\"to_user_id\":\"u2\",\"status\":\"pending\","
                + "\"created_at\":1700000200,\"group_tag\":\"\","
                + "\"direction\":\"incoming\","
                + "\"display_name\":\"Sam Trail\","
                + "\"username\":\"sam\"},"
                + "{\"id\":\"r4\",\"from_user_id\":\"u2\","
                + "\"to_user_id\":\"u3\",\"status\":\"pending\","
                + "\"created_at\":1700000300,\"group_tag\":\"\","
                + "\"direction\":\"outgoing\","
                + "\"display_name\":\"jo\",\"username\":\"jo\"}]}}";
        List<NodeServerLogic.PrivateRequest> named =
                NodeServerLogic.parsePrivateRequests(namedJson);
        check("private requests direction and name parsed",
                named.size() == 2
                && "incoming".equals(named.get(0).direction)
                && "Sam Trail".equals(named.get(0).otherName())
                && "sam".equals(named.get(0).username)
                && "outgoing".equals(named.get(1).direction)
                && "jo".equals(named.get(1).otherName()));
        check("server direction used when own user id empty",
                named.get(0).isIncoming("")
                && !named.get(0).isOutgoing("")
                && named.get(1).isOutgoing("")
                && !named.get(1).isIncoming(""));
        check("accept only on incoming pending with direction",
                named.get(0).canRespond("")
                && !named.get(1).canRespond(""));
        NodeServerLogic.PrivateRequest nameless =
                new NodeServerLogic.PrivateRequest();
        nameless.username = "onlyname";
        check("other name falls back to username",
                "onlyname".equals(nameless.otherName()));
        check("me user id parsed, null account empty",
                "u2".equals(NodeServerLogic.parseMeUserId(
                        "{\"success\":true,\"result\":{\"is_admin\":false,"
                        + "\"groups\":[],\"account\":{\"user_id\":\"u2\","
                        + "\"username\":\"sam\"}}}"))
                && NodeServerLogic.parseMeUserId(
                        "{\"result\":{\"account\":null}}").isEmpty());
        String bundleReply = "{\"success\":true,\"result\":"
                + "{\"status\":\"accepted\",\"group_tag\":\"aaaa1111\","
                + "\"provisioning_bundle\":{\"format\":\"mlg1-provisioning\","
                + "\"group_tag\":\"aaaa1111\",\"group_name\":\"Private\"}}}";
        check("provisioning bundle extracted balanced",
                NodeServerLogic.extractJsonObject(
                        bundleReply, "provisioning_bundle")
                        .contains("mlg1-provisioning")
                && "accepted".equals(
                        NodeServerLogic.actionStatus(bundleReply))
                && NodeServerLogic.extractJsonObject(
                        bundleReply, "missing").isEmpty());
        check("contact validation mirrors server",
                NodeServerLogic.validContactEmail("sam@example.org")
                && !NodeServerLogic.validContactEmail("sam@")
                && !NodeServerLogic.validContactEmail("a b@c.org")
                && NodeServerLogic.validContactUsername("sam_1")
                && !NodeServerLogic.validContactUsername("sa")
                && !NodeServerLogic.validContactUsername("sam smith"));
        NodeServerLogic.Server srv = NodeServerLogic.parseServer(
                "https://node.example.org", error);
        check("recovery paths https server only",
                "https://node.example.org/api/meshtastic_locked_groups/recover"
                        .equals(NodeServerLogic.recoverPath(srv))
                && NodeServerLogic.resetPasswordPath(srv)
                        .endsWith("/reset_password")
                && NodeServerLogic.formTokenPath(srv)
                        .endsWith("/form_token")
                && NodeServerLogic.setupPageUrl(srv).endsWith("/setup"));
        check("recover body kind identifier honeypot token",
                NodeServerLogic.recoverBody(
                        "username", " sam@example.org ", "tok")
                        .contains("\"kind\":\"username\"")
                && NodeServerLogic.recoverBody("password", "sam", "tok")
                        .contains("\"website\":\"\"")
                && NodeServerLogic.recoverBody("bogus", "sam", "tok")
                        .contains("\"kind\":\"password\""));
        String resetBody = NodeServerLogic.resetPasswordBody(
                "tok en", " p@ss word! ");
        check("reset body password any characters preserved",
                " p@ss word! ".equals(NodeServerLogic.jsonString(
                        resetBody, "new_password")));

        // ---- email verification + username wording (v1.28) ----
        // Integration contract: dispatch.py verify_email {token};
        // set_my_contact returns account + email_verification_sent.
        check("verify email action shape, token trimmed",
                NodeServerLogic.wsVerifyEmail(4, " tok123 ")
                        .contains("\"action\":\"verify_email\"")
                && NodeServerLogic.wsVerifyEmail(4, " tok123 ")
                        .contains("\"token\":\"tok123\"")
                && NodeServerLogic.wsVerifyEmail(4, null)
                        .contains("\"token\":\"\""));
        String pendingReply = "{\"success\":true,\"result\":{"
                + "\"account\":{\"user_id\":\"u1\","
                + "\"username\":\"sam\",\"email\":\"\","
                + "\"display_name\":\"Sam\","
                + "\"username_verified\":true,"
                + "\"email_verified\":false,"
                + "\"pending_email\":\"sam@example.org\"},"
                + "\"email_verification_sent\":true}}";
        NodeServerLogic.ContactState pending =
                NodeServerLogic.parseContactState(pendingReply);
        check("pending contact state parsed, email not verified",
                pending.hasAccount && pending.usernameVerified
                && !pending.emailVerified
                && pending.email.isEmpty()
                && "sam@example.org".equals(pending.pendingEmail)
                && pending.hasVerificationSent
                && pending.verificationSent);
        String pendingMsg = NodeServerLogic.contactSavedMessage(
                pending, "sam@example.org", "sam");
        check("pending message says not active, token emailed",
                pendingMsg.contains("NOT active yet")
                && pendingMsg.contains("cannot find you by it")
                && pendingMsg.contains("recovery email cannot use it")
                && pendingMsg.contains("token was emailed to"
                        + " sam@example.org")
                && pendingMsg.contains("within one hour")
                && pendingMsg.contains("Verify email")
                && pendingMsg.contains("matches your Home Assistant"
                        + " login"));
        String limitReply = "{\"success\":true,\"result\":{"
                + "\"account\":{\"user_id\":\"u1\","
                + "\"username\":\"sam\",\"email\":\"\","
                + "\"username_verified\":true,"
                + "\"email_verified\":false,"
                + "\"pending_email\":\"sam@example.org\"},"
                + "\"email_verification_sent\":false,"
                + "\"limit\":\"verification email not sent: no"
                + " notify service configured\"}}";
        check("no-notify limit surfaced, still not active",
                NodeServerLogic.contactSavedMessage(
                        NodeServerLogic.parseContactState(limitReply),
                        "sam@example.org", "sam")
                        .contains("no notify service configured")
                && NodeServerLogic.contactSavedMessage(
                        NodeServerLogic.parseContactState(limitReply),
                        "sam@example.org", "sam")
                        .contains("NOT active yet"));
        // Blank-email save/resend: server keeps the pending email
        // and sends nothing (no email_verification_sent field, or
        // false with no limit). The message must never imply a
        // token was just emailed.
        String noSentReply = "{\"success\":true,\"result\":{"
                + "\"account\":{\"user_id\":\"u1\","
                + "\"username\":\"sam\",\"email\":\"\","
                + "\"username_verified\":true,"
                + "\"email_verified\":false,"
                + "\"pending_email\":\"sam@example.org\"}}}";
        String noSentMsg = NodeServerLogic.contactSavedMessage(
                NodeServerLogic.parseContactState(noSentReply),
                "", "sam");
        check("pending but nothing sent never implies token sent",
                noSentMsg.contains("NOT active yet")
                && noSentMsg.contains("No new token was emailed"
                        + " just now")
                && noSentMsg.contains("Type your email above")
                && noSentMsg.contains("Email me a new token")
                && !noSentMsg.contains("Check that email")
                && !noSentMsg.contains("token was emailed to"));
        String sentFalseReply = noSentReply.replace("}}}",
                ",\"email_verification_sent\":false}}");
        check("pending sent=false no limit also honest",
                NodeServerLogic.contactSavedMessage(
                        NodeServerLogic.parseContactState(
                                sentFalseReply),
                        "", "sam")
                        .contains("No new token was emailed"
                                + " just now"));
        check("empty-email resend guard, no server call wording",
                NodeServerLogic.resendTokenGuardMessage("")
                        .contains("Type your email above first")
                && NodeServerLogic.resendTokenGuardMessage("  ")
                        .contains("No token was emailed")
                && NodeServerLogic.resendTokenGuardMessage(null)
                        .contains("Type your email above first")
                && NodeServerLogic.resendTokenGuardMessage(
                        "sam@example.org").isEmpty());
        check("save guard only when email and username blank",
                NodeServerLogic.saveContactGuardMessage("", "")
                        .contains("Nothing was saved")
                && NodeServerLogic.saveContactGuardMessage(
                        null, " ").contains("no token was emailed")
                && NodeServerLogic.saveContactGuardMessage(
                        "sam@example.org", "").isEmpty()
                && NodeServerLogic.saveContactGuardMessage(
                        "", "sam").isEmpty());
        String verifiedReply = "{\"success\":true,\"result\":{"
                + "\"verified\":true,\"account\":{"
                + "\"user_id\":\"u1\",\"username\":\"sam\","
                + "\"email\":\"sam@example.org\","
                + "\"username_verified\":true,"
                + "\"email_verified\":true,"
                + "\"pending_email\":\"\"}}}";
        NodeServerLogic.ContactState verified =
                NodeServerLogic.parseContactState(verifiedReply);
        check("verified state parsed pending cleared",
                verified.emailVerified
                && "sam@example.org".equals(verified.email)
                && verified.pendingEmail.isEmpty());
        check("verified message says active lookup and recovery",
                NodeServerLogic.verifyEmailMessage(verified)
                        .contains("Email verified")
                && NodeServerLogic.verifyEmailMessage(verified)
                        .contains("now active")
                && NodeServerLogic.contactSavedMessage(
                        verified, "sam@example.org", "sam")
                        .contains("verified and active"));
        check("still pending verify message not active, resend path",
                NodeServerLogic.verifyEmailMessage(pending)
                        .contains("still not verified")
                && NodeServerLogic.verifyEmailMessage(pending)
                        .contains("save your lookup details again"));
        check("unknown state never claims verified",
                NodeServerLogic.verifyEmailMessage(
                        NodeServerLogic.parseContactState("{}"))
                        .contains("did not confirm")
                && NodeServerLogic.contactSavedMessage(
                        NodeServerLogic.parseContactState("{}"),
                        "sam@example.org", "sam")
                        .contains("not active for lookup or recovery"
                                + " until verified"));
        check("wrong or expired token wording with resend",
                NodeServerLogic.contactErrorMessage(
                        "{\"success\":false,\"error\":{"
                        + "\"message\":\"verification token invalid"
                        + " or expired\"}}", "fallback")
                        .contains("wrong or expired")
                && NodeServerLogic.contactErrorMessage(
                        "{\"message\":\"verification token invalid"
                        + " or expired\"}", "fallback")
                        .contains("Save your lookup details again"));
        check("too many verify tries wording",
                NodeServerLogic.contactErrorMessage(
                        "{\"message\":\"too many attempts; wait\"}",
                        "fallback").contains("Too many"));
        check("username mismatch rejection plain, cannot claim",
                NodeServerLogic.contactErrorMessage(
                        "{\"message\":\"username must match your"
                        + " Home Assistant login\"}", "fallback")
                        .contains("must match your Home Assistant login"
                                + " username exactly")
                && NodeServerLogic.contactErrorMessage(
                        "{\"message\":\"username must match your"
                        + " Home Assistant login\"}", "fallback")
                        .contains("cannot claim a different username"));
        check("already registered and invalid wording plain",
                NodeServerLogic.contactErrorMessage(
                        "{\"message\":\"that username or email is"
                        + " already registered\"}", "fallback")
                        .contains("already registered to another account")
                && NodeServerLogic.contactErrorMessage(
                        "{\"message\":\"invalid email\"}", "fallback")
                        .contains("does not look right"));
        // Private requests still carry no email field to leak:
        // parser exposes name/username only, even if a stray
        // email key were present it is never read or shown.
        String strayEmail = "{\"success\":true,\"result\":{"
                + "\"requests\":[{\"id\":\"r9\","
                + "\"from_user_id\":\"u1\",\"to_user_id\":\"u2\","
                + "\"status\":\"pending\",\"created_at\":1,"
                + "\"group_tag\":\"\",\"direction\":\"incoming\","
                + "\"display_name\":\"Sam\",\"username\":\"sam\","
                + "\"email\":\"sam@example.org\"}]}}";
        List<NodeServerLogic.PrivateRequest> stray =
                NodeServerLogic.parsePrivateRequests(strayEmail);
        check("private request name only, email never surfaced",
                stray.size() == 1
                && "Sam".equals(stray.get(0).otherName())
                && !stray.get(0).otherName().contains("@")
                && !stray.get(0).username.contains("@"));

        // Presence check-in: "I'm here" only, no location/content.
        String checkIn = NodeServerLogic.wsCheckIn(5);
        check("check-in command shape, empty data",
                checkIn.contains("\"action\":\"check_in\"")
                && checkIn.contains("\"data\":{}")
                && !checkIn.contains("lat")
                && !checkIn.contains("location"));
        check("check-in interval is two minutes",
                NodeServerLogic.CHECK_IN_INTERVAL_MS == 120000L);
        check("check-in due on login, never when logged out",
                NodeServerLogic.checkInDue(true, 0, 1000)
                && !NodeServerLogic.checkInDue(false, 0, 1000)
                && !NodeServerLogic.checkInDue(false, 1000, 9999999));
        check("check-in not due inside interval, due at it",
                !NodeServerLogic.checkInDue(true, 1000, 1000 + 119999)
                && NodeServerLogic.checkInDue(true, 1000, 1000 + 120000)
                && NodeServerLogic.checkInDue(true, 1000, 1000 + 600000));

        System.out.println("NodeServerChecks: " + passed + " passed");
    }
}
