# Player Remote

Minimal phone remote for **VLC** and **KMPlayer** on a Windows PC, **VLC** on Linux, and video apps on an **Android TV or tablet**.

<p align="center">
  <img src="docs/screenshots/phone.png" width="30%" alt="Android app: play, seek, previous, next, fullscreen and volume buttons">
  <img src="docs/screenshots/phone-advanced.png" width="30%" alt="Advanced mode: subtitle, audio and speed buttons, each showing its key">
  <img src="docs/screenshots/web.png" width="30%" alt="Web remote for iPhone and browsers, connected to a TV">
</p>
<p align="center"><em>Android app · Advanced mode · Web remote for iPhone and browsers (connected to a TV)</em></p>

<details>
<summary><b>More screenshots: connecting a phone to a PC or TV</b></summary>

**On a PC:** scan the QR code or type the pairing code.

<img src="docs/screenshots/connect.png" alt="Pairing page on the PC with a QR code and a pairing code">

**On an Android TV or tablet:** the Player Remote TV app.

<img src="docs/screenshots/tv.png" alt="Player Remote TV app with a QR code, a pairing code and settings">

</details>

| Phone | Connection | On the PC or TV |
|---|---|---|
| Android 9+, firmware has the Bluetooth keyboard (HID device) profile | Bluetooth: phone acts as a keyboard with media keys | None |
| Any other Android 9+ phone | Bluetooth or Wi‑Fi to the receiver | Receiver (Windows, Linux or Android TV) |
| **iPhone**, or any phone or tablet with a browser | Wi‑Fi: web remote served by the receiver | Receiver (Windows, Linux or Android TV) |

The app picks the Bluetooth mode automatically. The connect list shows both Bluetooth and Wi‑Fi PCs.

## Download

Get the app and the receiver for your PC from [Releases](https://github.com/mahdi76911/player-remote/releases/latest):

- **`PlayerRemote.apk`**: the Android app. Allow "Install unknown apps" for your browser or file manager when asked.
- **`PlayerRemote.exe`**: the receiver for Windows. No installer; put it anywhere and run it. It isn't code-signed, so Windows SmartScreen may say "Windows protected your PC". Click **More info → Run anyway**.
- **`player-remote_1.2.0_all.deb`**: the receiver for Ubuntu, Debian, Mint and similar. See [Linux](#linux).
- **`PlayerRemoteTV.apk`**: the receiver for Android TVs, TV boxes and tablets (Android 6+). See [Android TV and tablet](#android-tv-and-tablet).

iPhone needs nothing to download. It uses the web remote served by the receiver.

## The PC receiver

On Windows, run `PlayerRemote.exe`. A blue icon appears in the tray. Right-click it for these options:

- **Connect a phone…** opens a page with a **QR code** (for iPhone and browsers) and the **pairing code** (for the Android app's Wi‑Fi mode).
- **Allow through Windows Firewall…** lets phones on your network reach the PC. Windows asks once for admin permission.
- **Start with Windows**.

Everything over Wi‑Fi requires the pairing code. The connect page can make a new code, which un-pairs all phones.

| Port | Used for |
|---|---|
| TCP 8765 | Web remote (iPhone / browser) |
| TCP 8766 | Android app over Wi‑Fi |
| UDP 8767 | Android app finding the PC |

The phone and PC must be on the same network. With no router, turn on Windows **Mobile hotspot** and connect the phone to it.

## Linux

```bash
sudo apt install ./player-remote_1.2.0_all.deb
```

Open **Player Remote** from your apps menu. It shows the page with the QR code and pairing code; open it again any time to get back to that page. The tray icon has **Start at login** and **Exit**. If your desktop has no tray (plain GNOME), right-click the app's icon → **Stop Player Remote**.

- Works on X11 and Wayland. It presses keys through a virtual keyboard, so the package lets the user logged in at the screen use `/dev/uinput` (Steam does the same).
- If you use the `ufw` firewall: `sudo ufw allow PlayerRemote`.
- Letter shortcuts assume a QWERTY-style layout. On others (e.g. AZERTY), change them with **Edit keys**.

## Android TV and tablet

Install `PlayerRemoteTV.apk` on the TV or tablet and open **Player Remote TV**. It shows a QR code for iPhone and browsers, and the pairing code for the Android app. After that it runs in the background and starts with the device; you can turn that off in the app.

Android doesn't let apps press keys in other apps, so this receiver uses media controls. They work with VLC and most video and music apps:

| Works | Doesn't work |
|---|---|
| Play/pause, seek, previous/next, stop, volume, mute | Subtitles, audio delay, speed, aspect ratio, snapshot, fullscreen, menus |

**Exact seeking (optional):** normally the video app decides how far a seek jumps. For exact 10-second and 1-minute jumps, select **Exact seeking** in the app and allow notification access. Android requires that permission for this; the app doesn't read notifications. On Android 13+, you may first have to open the app's info page → ⋮ → **Allow restricted settings**. If your TV has no such setting, use `adb shell cmd notification allow_listener com.btremote.tv/com.btremote.tv.SeekAccess`.

## Setup

**iPhone (or any browser):** on the PC, open **Connect a phone…**. Scan the QR code with the iPhone camera. In Safari, tap **Share → Add to Home Screen**.

**Android app over Wi‑Fi:** tap the top bar → **PCNAME · Wi‑Fi** → enter the pairing code once.

**Android app over Bluetooth:** pair the phone and PC once (in the app: top bar → **Pair a new PC (Bluetooth)**, then on the PC: **Settings → Bluetooth & devices → Add device**). Then pick **PCNAME · Bluetooth**.

The Android app reconnects to the last PC by itself whenever you open it.

## Controls

| Button | VLC | KMPlayer |
|---|---|---|
| Play / Pause | Space | Space |
| Seek back / forward (hold to repeat) | Alt+← / Alt+→ (10 s) | ← / → (5 s) |
| Previous / Next | P / N | Page Up / Page Down |
| Fullscreen | F | Enter |
| **PC** volume −, mute, + (hold to repeat) | Windows media keys | Windows media keys |
| **Player** volume −, mute, + (hold to repeat) | Ctrl+↓ · M · Ctrl+↑ | ↓ · M · ↑ |

The phone's own volume buttons also change the PC volume while the app is open and connected. To change the Player volume keys, go to Advanced → **Edit keys**; they're listed at the top.

### Advanced mode

Tap the sliders button next to the player switch. You get extra controls, each showing its key:

| Group | VLC | KMPlayer |
|---|---|---|
| Subtitle delay − / + (hold to repeat) | G / H | [ / ] |
| Subtitle track · on/off | V · – | – · Alt+X |
| Audio delay − / + · audio track | J / K · B | not set |
| Speed slower · normal · faster | [ · = · ] | X · Z · C |
| Big jump back / forward | Ctrl+← / Ctrl+→ (1 min) | Ctrl+← / Ctrl+→ (30 s) |
| Prev · Stop · Next · Fullscreen | P · S · N · F | PgUp · – · PgDn · Enter |
| Aspect ratio · Snapshot | A · Shift+S | – · Ctrl+E |

Not every default is confirmed for every player version. To change one, tap **Edit keys**, tap the button, and type the shortcut, e.g. `Alt+L` or `]`. Each player keeps its own key settings. "–" means there's no default; tap the button to set one.

Where key changes are saved: the Android app keeps them on the phone. The web remote saves them on the PC (`%APPDATA%\BTRemote\settings.txt`, or `~/.config/player-remote/` on Linux), so every browser sees the same keys.

Keystrokes go to the window that has focus, so click the player window once before you start.

## Security

- **Wi‑Fi:** every command needs the 8-character pairing code (about a trillion combinations). After 10 wrong codes, that device is blocked for a minute. The QR code page and "new code" only work on the PC itself.
- **Firewall:** the allow rule only covers `PlayerRemote.exe`. Your router blocks the internet from reaching it unless you set up port forwarding.
- **Bluetooth:** only devices paired with the PC can connect.
- **Limits:** Wi‑Fi traffic isn't encrypted, so someone on the same network who records it could see the code. Anyone with the code can press almost any key on your PC, not just player keys (on Android TV, only media controls). Use it on networks you trust; on public Wi‑Fi, exit the receiver, and make a new code if you already used it there.
- **Revoking access:** make a new pairing code on the connect page. Every phone then has to pair again.

## Troubleshooting

**Windows:** the receiver writes a log to `%TEMP%\PlayerRemote.log`. It records the status and every command it receives.

**Linux:** run `player-remote --quit`, then `player-remote` in a terminal to see its messages.

## Build

```bash
./build_apk.sh                    # Both APKs: Linux or Git Bash, SDK build-tools 30.0.3 + JDK 11 or 17, no internet
pc-receiver\build_receiver.cmd    # Windows receiver: uses the C# compiler built into Windows
linux-receiver/build_deb.sh       # Linux receiver: needs only dpkg-deb
```

The Gradle files are for opening the project in Android Studio. Gradle needs to reach `dl.google.com` to download its dependencies.

## License

[MIT](LICENSE). The QR code generator in `pc-receiver/web/qrcode.js` is © 2009 Kazuhiko Arase, also MIT.
