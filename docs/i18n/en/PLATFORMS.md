# Platforms and installation

HentaiPark started as an app just for Android phones. **The Android phone app is still the only version I recommend for everyday use.** It’s the only one whose layout and interactions I’ve tested and fine-tuned on real devices. The Android tablet experience and every other client are still prototypes.

<a id="android"></a>

## Android phones

Install the APK on Android 7.0 or later. Most phones use `arm64-v8a`.

## Android tablets

Tablets use the same APKs as phones. Pick the one for your device’s architecture. The tablet layout and controls are still being tested.

<a id="ios"></a>

## iPhone

iOS 15 or later is required. Sign the IPA before installation. Files marked `unsigned` need to be re-signed. Installation depends on the provisioning profile. Use the same bundle ID and signing identity when upgrading to retain access to data and Keychain items. There is no in-app installation of updates.

iOS may suspend long downloads, recordings or translations in the background. Keep the app open for long tasks. Subscription checks are scheduled by the system; force-quitting can stop them. Offline HLS stays as a playlist with segments. HTML games require iOS 17 or later for isolated saves. Compatible Flash games can try a same-origin Ruffle player supplied by the site (not yet tested on device); virtual keys may not reach cross-origin frames. The app lock hides the app-switcher preview. Screenshot blocking, volume-key page turns and manual refresh-rate selection are unavailable. Some sites may require verification that cannot be completed on iOS; playback and downloads depend on supported formats.

### Installing via sideloading

Install [Sideloadly](https://sideloadly.io/) on your computer. Windows also requires the desktop versions of iTunes and iCloud. Uninstall any Microsoft Store editions first, then install both components using the Apple links in the Windows download section on the Sideloadly website.

Before using signing tools, confirm they come from official or trusted sources; the free Apple ID steps below ask for your Apple ID and password.

1. Download the IPA whose file name contains `unsigned` to the computer.
2. Connect the iPhone with a cable and choose to trust the computer on the phone.
3. Open Sideloadly, select the IPA, enter your Apple ID (an email-form Apple ID is recommended), click Start, enter your password when prompted, and wait for installation to complete.
4. On the iPhone, trust the developer certificate under Settings → General → VPN & Device Management (Profiles & Device Management on older versions).
5. On iOS 16 or later, turn on Developer Mode under Settings → Privacy & Security → Developer Mode, then follow the prompt to restart and confirm.

Apps signed with a free Apple ID usually expire after 7 days and must be re-signed with the same Apple ID. Keep the same signing identity when reinstalling over an existing app to keep your data. Some sites need a network connection that can reach the original site.

Other installation methods:

- [TrollStore](https://github.com/opa334/TrollStore): only works on supported system versions. Download the IPA on the phone and use Share → TrollStore to install without re-signing.
- A paid certificate or Apple Developer account: sign and install on the phone using a certificate with a tool such as Feather or ESign. Availability depends on the certificate's validity period. Use only tools from trusted sources.

## iPad

On iPadOS 15 or later, use the same IPA as on iPhone. See the [iPhone section](#ios) for signing, background tasks and supported media formats.

## macOS

The universal preview ZIP for macOS 12 and later supports Apple silicon and Intel. It is ad hoc signed and has not been notarized by Apple.

The app uses the `com.hentaipark.hentaiPark.site-storage` keychain item to protect site sign-ins. After an update to the ad hoc build, macOS may ask for access again. If you trust the installed app, you can choose “Always Allow” in the system prompt. Deleting this item may make existing encrypted data unreadable.

## Windows

For Windows, choose the x64 or ARM64 installer or portable ZIP for your device. Portable ZIPs can be extracted and run directly. Files marked `unsigned` are not signed. Windows backups include reading notes, Tavern assets and conversations. Site sessions are optional. Keep the original file and check the restored passages and conversations. The app needs Microsoft Edge WebView2 on the system. Without it no site can load, and a notice at the bottom of the window explains why and offers a download button.

## Linux

The GTK preview supports browsing, reading and downloads. It uses GStreamer for playback and WebKitGTK for site sign-in. Only a locally built `.deb` on Ubuntu 26.04 x86_64 has been tested. Other distributions, architectures and full desktop feature parity remain unverified. See [build instructions and limits](../../linux/DEVELOPMENT.md).

## Web

You can [host it yourself](../../../clients/web/DEPLOYMENT.md) for one user. Remote access requires an instance credential. Use HTTPS or connect over HTTP on a trusted private network. Clients do not sync automatically. Web supports JSON and `.parkbak`. The shared .parkbak sections carry collections, history, progress, notes, subscription targets, Tavern resources and conversations, shared settings and optional site sessions. Check the restore report for platform-specific items. Check collections and progress after import; save downloaded media separately.

<a id="updates"></a>

## App and plugin updates

Check for app updates in Settings → About and review plugin updates in site management. Startup checks are optional. Android and Linux hand verified packages to the system. Windows opens the installer or updates and restarts a writable portable copy, preserving `data`. On iPhone and iPad, share or export the IPA and sign it again. For `/Applications/HentaiPark.app`, macOS can open an unsigned PKG. Use the ZIP elsewhere or if the system blocks installation. Web can request an upgrade when the [host task](../../../clients/web/DEPLOYMENT.md#从-web-请求-docker-升级) is configured. Otherwise the administrator updates the instance.
