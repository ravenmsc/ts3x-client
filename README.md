# TS3X Client

An Android voice client for **TeamSpeak 3 and TeamSpeak 6** servers, built with Jetpack Compose.

**Release: 0.12.0 (560)** · **Android 8.0+ (API 26)** · `com.morsen.ts3xclient`

TS3X Client is an independent project and is not an official TeamSpeak product. TeamSpeak names and trademarks belong to their respective owners.

[Open the interactive TS3X Client UI Guide](https://ravenmsc.github.io/ts3x-client/?lang=en)

## Features

- Connect to TS3 and TS6 servers through a single interface, with saved server profiles, passwords and identities.
- Enter `host:port` directly in the Host field. Supports DNS, SRV and TSDNS resolution; a port included in the address takes precedence over the Port field.
- Browse channels and participants with avatars, country flags, and server and channel group icons. Participants are also displayed in joinable spacer channels. The green server header moves at half the list scroll speed and reappears when scrolling toward the top; its subtle outline and downward shadow give it visual separation from the list. Opaque channel details and audio controls float over the list without a surrounding background panel. Ordinary channels have rounded cards even without a banner; nested cards use 12 dp indentation steps (limited to one third of the viewport width) and consistent text padding. Participant cards use a lighter green gradient for contrast with channel cards.
- Voice communication, microphone mute, output mute, Push-to-Talk, a voice transmission indicator and individual participant volume controls. Audio routes are refreshed while connected when wired, USB or Bluetooth devices connect or disconnect; input and output selections can be changed without restarting the app. Choose **Bluetooth headset (calls)** for the headset microphone, or **Bluetooth audio (stereo)** for A2DP playback using a local microphone.
- Microphone processing settings: noise suppression, acoustic echo cancellation and automatic gain control where supported by Android and the active audio route.
- Background voice sessions with a persistent notification and audio controls.
- Camera streaming, screen sharing and full-screen stream viewing on TS6 servers that advertise `STREAM_P2P`. Start or stop sharing from the bottom dock, and open a participant’s stream with the button beside their role icons. Tap the video to hide or show the overlay controls without changing the video size. An animated live indicator shows the viewer count in full-screen mode and a small badge next to the participant’s stream icon when at least one viewer is present.
- Server monitoring, background checks and notifications. When monitoring is enabled, the app checks background restrictions and offers the relevant battery settings.
- Channel chat and private messaging within the connected server, incoming and outgoing bubbles, unread private-message badges, BBCode text formatting, image previews and attachment information.
- Channel descriptions and banners: tap once to view details, or twice to join the channel.
- Upload, crop and remove your avatar; view server avatars and available myTeamSpeak account avatars of other participants.
- AFK status with a custom message, connection information, poke, group management, kick and ban actions, subject to server permissions.
- Support for `ts3x://server/add?...` invitations and supported `tmspk.gg` links, local QR generation and camera scanning. Share Link opens the Android share sheet; scanned links are reviewed before importing. Saved passwords are included only when explicitly selected.
- A dismissible bottom panel on the saved-server screen when a newer stable GitHub release is available. It opens the release page rather than installing an APK automatically. In Beta, open Settings on the saved-server screen and select **Test update notification** under diagnostics to preview the panel locally without a published release. A preview never opens a download or changes the dismissal state of a real release.
- Image and metadata caching, diagnostic data export and crash reports.
- English by default, with manual language selection in Settings.

## Getting Started

1. Install a signed APK from a trusted source, or build the app yourself.
2. On first launch, grant microphone and notification permissions to enable voice communication and background notifications.
3. Add a server using its hostname or `host:port`, your nickname and a password if required.
4. Connect and select a channel. Double-tap a channel to join it.
5. For background voice sessions and monitoring, allow unrestricted background operation in your device's battery settings. Setting names vary by device.

## Compatibility and Limitations

User, avatar and group management depend on server permissions. TS6 support covers connections to voice servers and compatible client commands; the app does not implement the full official client ecosystem.

myTeamSpeak sign-in, global chats, communities and downloading cloud attachments using only a `file_id` are not implemented. Attachment information may be displayed without a download option. Account avatars use available URLs from server metadata and do not require account sign-in.

Server and external image availability depend on routing, DNS, network restrictions and server configuration. Some connection statistics may be unavailable if the server or transport does not provide them.

### Audio routing

**System default** automatically selects available external audio devices (preferring a compatible headset communication route when both input and output are automatic). Choose a specific output to override automatic routing. If a selected device disconnects, the app falls back to an available route and resolves its saved device identity when it reconnects. On classic Bluetooth, headset microphone use generally requires the HFP/SCO profile, which may reduce playback to mono. Select **Bluetooth audio (stereo)** for music-quality playback with the phone microphone or another local input. For simultaneous high-quality headset playback and headset microphone use, Android and the hardware must support an appropriate LE Audio configuration. Opus voice remains mono; stereo Opus music retains its left/right channels on supported routes. Voice processing support and actual Bluetooth routing are subject to Android/OEM audio policy.

To report audio problems without a crash, reproduce the problem, open Settings → Diagnostics → **Share audio diagnostics**, and share the resulting text. It contains device model, Android/app version and recent route/capture events (audio device types and transient IDs, but no audio samples or Bluetooth addresses). The report can also help diagnose routes that the device did not accept.

## Screen Sharing

Screen sharing uses native TS6 P2P signalling and WebRTC. It requires a server advertising the `STREAM_P2P` capability; TS3 servers do not support these commands. The server relays signalling, while encrypted media travels between the publisher and viewers. Google’s public STUN service (`stun.l.google.com:19302`) helps discover a reachable network address; no hosted video relay or TURN credentials are bundled. Networks that block direct P2P traffic can prevent a stream from connecting.

The Android system asks for screen-capture consent for every screen broadcast. Camera broadcasts require camera permission and, when microphone audio is enabled, microphone permission. A persistent notification provides a Stop sharing action. Capture ends when permission is revoked, the server disconnects, or the publisher changes channel. It is never resumed automatically after a restart. Screen contents may include notifications and other private information; choose a single application in the Android picker when available.

TS3X accepts up to four viewers from the publisher’s current channel and closes their media connections when they leave it. A user must join the publisher’s channel to watch a stream. The full-screen viewer fits the entire video frame into the available space, preserving its aspect ratio with black bars when needed. Tap the viewer to hide or show its overlay controls; the video keeps its position and scale underneath the translucent top bar and bottom dock. The live counter stays at the bottom right and moves above the dock when controls are visible. Counts are based on TS6 server notifications and periodically refreshed stream information (a dash indicates an unavailable count). Android system bars stay hidden while viewing and can be temporarily revealed by an edge swipe. The bottom dock orders the controls as Screen Share, microphone mute/unmute, Push-to-Talk (or the voice activity meter), and settings. Closing the full-screen viewer keeps the voice connection active. Before each broadcast, the setup dialog offers segmented controls for the video source and quality. Camera mode supports the front or rear camera, 480p/720p/1080p and optional microphone audio. When enabled, microphone audio is routed exclusively to the broadcast: the voice channel is muted and its previous mute state is restored when sharing stops. Screen mode offers entire-display or single-application capture (Android 14+; select the app in the Android consent dialog), three combined presets (480p + 128 kbit/s, 720p + 256 kbit/s, 1080p + 320 kbit/s) and optional system sound. The video presets cap the bitrate at 1, 2.5 and 5 Mbit/s respectively, at up to 30 fps; the camera microphone uses up to 96 kbit/s. Quality defaults to 720p, with audio off for each broadcast. The actual resolution, bitrate and frame rate depend on hardware, source aspect ratio, Opus encoder and network conditions. System sound uses the same screen-capture consent on Android 10 or later; only permitted media/game playback from other apps in the same user profile is included, in mono. Apps may prohibit capture, and Android may restrict simultaneous recording. Audio capture covers permitted playback across apps even when video is limited to one app. Voice chat remains separate in screen mode or when camera microphone audio is disabled. Both camera and screen use the existing TS6 screen-stream signalling mode. Incoming stream audio is played when present and follows output mute. Native TS6 P2P behaviour can vary between beta versions.

## Building

Requirements: **JDK 17**, Android SDK **API 35**, Android SDK Build Tools **34.0.0**, and access to the dependency repositories. The project includes **Gradle Wrapper 8.9**. Android Gradle Plugin (8.7.3) and Kotlin (2.0.21) are pinned in `build.gradle.kts`. The transport dependencies are pinned in `ts3j/build.gradle.kts`: Bouncy Castle (1.87), dnsjava (3.7.1), Apache Commons Lang 3 (3.20.0), and ini4j (0.5.1).

Open the project root in Android Studio, configure the Android SDK and run Gradle Sync. The local SDK path is stored in `local.properties`, which is excluded from the repository and source archives. For command-line builds, you can set `ANDROID_HOME` instead.

Windows PowerShell:

```powershell
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :protocol:test :ts3j:test :app:lintDebug
.\gradlew.bat :app:assembleRelease
```

Linux / macOS:

```bash
./gradlew :app:assembleDebug
./gradlew :protocol:test :ts3j:test :app:lintDebug
./gradlew :app:assembleRelease
```

The debug APK is generated in `app/build/outputs/apk/debug/`. The release APK is generated in `app/build/outputs/apk/release/` and remains **unsigned** unless you configure signing. For distribution, use **Build → Generate Signed App Bundle / APK** in Android Studio with your own signing key. Keep the key for future updates; do not commit keys or passwords to Git.

### Beta builds alongside the release

The debug variant is a separately installable test app. Android Studio's default `debug` build and `assembleDebug` produce the Beta APK automatically.

| | Release | Beta (debug) |
| --- | --- | --- |
| App name | TS3X Client | TS3X Client Beta |
| Application ID | `com.morsen.ts3xclient` | `com.morsen.ts3xclient.beta` |
| Version | 0.12.0 (560) | 0.12.0-beta (560) |
| Signing | Owner's release key | Local Android debug key |

With USB debugging enabled, select the `debug` variant in Android Studio and click Run, or use `.\gradlew.bat :app:installDebug` on Windows (`./gradlew :app:installDebug` on Linux/macOS). This installs Beta without updating or removing Release. The two apps have separate settings, saved identities, caches, servers and permissions; configure Beta independently. Both register the same invitation link formats, so Android may ask which app to open. Test microphone and audio focus with only one active voice session at a time.

To update an installed Beta without losing its data, sign the new Beta APK with the same debug key. A CI runner or another computer may generate a different debug key; Android will reject an update signed with a different key. Keep a stable local debug key for ongoing testing. Do not use Beta's debug key for production releases.

## Testing

Unit tests are located in `protocol/src/test`, `ts3j/src/test` and `app/src/test`. Tests that require a live server are skipped by default. Local network tests use loopback and do not contact public servers.

For additional integration testing, use `tools/run_protocol_integration.py` with a separately installed official TS3 or TS6 server. Read the license of the corresponding server before running it. Use `--help` to view the available options.

The GitHub Actions workflow runs unit tests, Android lint, a signed debug/Beta APK build and an unsigned release APK build on pushes to `main` or `dev`, pull requests, manual runs and published GitHub Releases. The APK names are derived from the actual build metadata; Beta's version and application ID and the release tag are validated before the files are uploaded.

### Publishing a release

1. Merge the release changes into `main` after CI passes.
2. Create a GitHub Release with tag `v0.12.0` targeting the merged commit. Add the release notes and publish it.
3. The **Android checks** workflow builds and tests that tagged revision, then attaches these two APKs to the release automatically:
   - `TS3X-Client-0.12.0-560-unsigned.apk` — unsigned production APK for signing; cannot be installed as-is.
   - `TS3X-Client-0.12.0-560-beta.apk` — debug-signed Beta APK for side-by-side testing.
4. Sign a production APK with the existing release key and upload it separately (for example, `TS3X-Client-0.12.0-560.apk`). The workflow does not access the release key or replace that asset.

The publication job requests only the required repository write permission via the built-in `GITHUB_TOKEN`. A retry uploads only missing CI-named assets, preserving existing files. If immutable releases are enabled, create and push the matching tag first, create a draft release using that tag, and run **Android checks** manually against the tag (or use `gh workflow run android.yml --ref v0.12.0`). Wait for both assets, upload the owner-signed release APK, and only then publish the draft. The published-release run skips already attached assets. The debug key on a clean runner may differ between builds.

For future versions, update `versionName` and `versionCode` in `app/build.gradle.kts`, the README, and the guide. The artifact names update automatically. The tag must match `v<versionName>`.

## Project Structure

| Directory | Purpose |
| --- | --- |
| `app/` | Android application, Compose UI, audio, services and settings |
| `protocol/` | Shared protocol logic, address resolution, files, avatars and tests |
| `ts3j/` | Bundled TeamSpeak transport with local fixes |
| `tools/` | Local integration testing and CI APK packaging tools |
| `docs/` | Interactive user guide ([index.html](docs/index.html)) |
| `.github/workflows/` | GitHub Actions checks and builds |

## Diagnostics and Data

Server profiles, identities and the selected avatar are stored on the device. QR codes are generated and scanned locally; camera permission is requested when scanning an invitation or starting a camera broadcast. The app checks public GitHub release metadata without sending saved server profiles or identities. Voice communication uses the microphone, and an active voice session runs through a foreground service. Android backup is disabled in the application manifest.

Screen-capture consent is kept in memory and is not stored in profiles or replayed. P2P peers can learn each other’s network addresses. SDP and ICE payloads are not written to the screen-sharing diagnostics.

Review logs and reports before sharing them: server addresses, usernames, messages and other information may be private. An invitation containing a password includes connection credentials; Base64 encoding is not encryption. Share such links only with the intended participants.

## License

The original TS3X Client code is licensed under the **Apache License 2.0**. See [LICENSE](LICENSE) for the full terms and [NOTICE](NOTICE) for attribution and third-party notices.

The license permits use, modification and distribution under its terms, including preservation of applicable notices and identification of changes. The software is provided without warranties. The full LICENSE text governs its use.

The bundled [ts3j](https://github.com/Manevolent/ts3j) module is based on revision `db57d60c989e399626aa16d921390f5033e6cdeb`, includes modifications for TS3X Client, and retains its upstream license in `ts3j/LICENSE`. Provenance and local changes are documented in `ts3j/UPSTREAM.properties`. Third-party licenses and notices remain applicable and are not replaced by the application's license. Dependencies obtained through Gradle remain subject to their respective owners' license terms.

## Contributing

When reporting a bug, include the application and Android versions, the server version, steps to reproduce the issue, and a log with private information removed. Prepare changes in separate branches and submit them through pull requests. Dependabot proposes weekly Gradle and GitHub Actions updates against `dev`; review and test them before merging. Application versions are changed explicitly in `app/build.gradle.kts`; releases are tagged after merging into `main`.
