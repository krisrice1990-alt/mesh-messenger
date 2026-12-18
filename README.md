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
- **No login, no PIN.** Type a username once; it is stamped on your outgoing messages so people know who is messaging. The username is display only and is stored on the phone.
- Message queue with honest delivery states, notifications, and text-to-speech read-aloud.
- Connection step log on the Chat screen showing exactly what it tried and why it failed.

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
