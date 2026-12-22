# Mesh Messenger

Android messaging app for Meshtastic through Home Assistant.

## How it connects

- **Home Assistant TCP proxy, automatic.** Open the app on the same Wi-Fi as Home Assistant and it finds Home Assistant by itself (saved address, mDNS, `homeassistant.local`, then a subnet scan for the Home Assistant web port) and connects to the Meshtastic TCP proxy on port 4403. No button tap needed.
- Direct Wi-Fi/Bluetooth device connection is manual only, when you pick a device yourself.
- Once connected it latches and stays connected until a real drop, then it looks again.

Enable the proxy once in Home Assistant: **Settings → Devices & services → Meshtastic gateway → Configure → Meshtastic TCP Proxy → Enable TCP Proxy, port 4403 → Submit.**

> Security: the TCP proxy has no authentication. Anyone who can reach it can use the gateway. Keep it on a trusted local network and never port-forward port 4403 to the internet.

## Features

- Separate chats like the integration's Mesh Chat: a conversation list with **Channels** and **Direct messages** sections, search, last-message previews, and unread markers. Tap a row to open that chat.
- Node map: nodes that report a position are plotted on OpenStreetMap tiles, with a list fallback for nodes without GPS. Tap a node for last heard, hops, battery, and signal details, or jump straight to its separate chat.
- **Username stamp.** Type a username once; it is stamped on your outgoing plain messages so people know who is messaging. The username is display only and is stored on the phone.
- **Emergency block.** Plain `EMERGENCY: ` messages on the public channel file in their own Emergency block (prefix removed, not duplicated in the public chat) and show as **Unverified** — anyone can type the prefix. A warning shows **Verified** only in server emergency history when the server record itself says verified. Sending from the Emergency block goes plain on the public channel and is unverified.
- **Locked groups.** Separate from the at-home connection above: log in to the node-network server (Settings → Locked groups) with a full username and password, any characters, over https only — no login means no connection to that server, no server groups, no server history, and no sending through the server. After login the server shows only your own locked groups; tap one to read its history and send to it through the server (108 bytes max that way), or open public / emergency server history. Locked group messages are also locked in the app (MLG1) with keys from a provisioning bundle the admin gives you; paste the bundle in the app. Locked messages over the mesh are 114 bytes max and travel on the private transport channel you pick in the app.
- **Private chat.** After server login, request a private locked chat by exact username or email (no list of people; the server never confirms whether an account exists). The other person accepts or declines, either side can block or end it, and requests expire after 7 days. The request list shows who each request is from or to (the server sends the direction and the other person's name, never their email). It is a locked group of two with its own history; location attach works there too. Save your own lookup details in the app so people can find you: the username must match your Home Assistant login username exactly (you cannot claim a different username), and saving an email emails you a one-time verification token — the email is not active for private-chat lookup or recovery until you type that token in the app and tap **Verify email**. No token or it expired (one hour, works once)? Type your email in the box, then **Email me a new token** saves the details again and emails a new one — with the email box blank it emails nothing and says so.
- **Forgot password / username.** On the Locked groups screen, using the https server address: the server emails recovery instructions to the address on file and answers the same either way. A reset token lasts one hour and works once; new passwords are 10+ characters, any characters.
- **Roles.** Your role in each group (head, deputy, or worker) shows from the server. Workers get chats only; heads and deputies run their own group on the server setup page, which the app can open.
- **Location attach.** Tap 📍 in a chat or locked group to attach your current coordinates to that message. It only happens on that tap, counts toward the byte limit, and sends only when you tap Send. No permission or no fix attaches and sends nothing.
- Message queue with honest delivery states, notifications, and text-to-speech read-aloud.
- Connection step log on the Chat screen showing exactly what it tried and why it failed.

## Version 1.29

Presence check-in: while logged in to the node-network server, the
app quietly says "I'm here" on login, when you come back to the app,
and every 2 minutes. That is all it sends — no location, no message
content. It lets the server skip relaying locked chat back over the
mesh when everybody in the group is online reading off the server;
if anyone has not checked in recently (offline, app closed, radio
only), the server relays over the mesh like before, so field
members still get it without internet. Check-in stops on logout
and fails silently offline. Source only in this change — no APK,
original signing key is not on the build machine. Not live-proven
yet.

## Version 1.28

Email verification in the app (token entry + Verify email, resend by
saving lookup details again with your email typed in the box — a
blank email box emails no token and the app says so plainly) and
plain username wording: the lookup username must match your Home
Assistant login username exactly. Source
only in this change — no APK is included, because the original signing
key is not on the build machine and a new key would not install over
the existing app. Not live-proven yet.

## Build

No Gradle and no external dependencies. `build.sh` uses the Android SDK build tools directly (aapt2, javac, d8, zipalign, apksigner) and generates a local signing keystore on first build. Never commit the keystore or `signing.properties`.

Requirements: JDK 17 and Android SDK platform 34 / build-tools 34.0.0, with `ANDROID_HOME` set (the script sources `~/Android/env.sh` if present in the author's setup; adjust for your machine).

## Notes

- History in the app is what the phone itself has seen through the proxy; there is no backfill from Home Assistant.
- Map tiles need internet once to cache; markers still plot offline.

## Support

If Mesh Messenger is useful to you, you can support development via PayPal: [paypal.me/ricearoni420](https://paypal.me/ricearoni420)

## License

MIT — see [LICENSE](LICENSE).
