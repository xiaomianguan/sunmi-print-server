**English** | [简体中文](README.zh-CN.md)

<p><img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="Sunmi Print Server icon" width="96"></p>

# Sunmi Print Server

**Package:** `cc.wuersan008.smprintserver`

Android app for the Sunmi P1 (P1N, Android 6.0 / API 23) that exposes the terminal's built-in
thermal printer to **other** devices as a standard Bluetooth Serial Port Profile (SPP) ESC/POS
printer. A second phone/tablet running RawBT, Loyverse POS ("Other model" → Bluetooth) or any
generic ESC/POS app can pair with the P1 and print, while the app forwards the data to Sunmi's
built-in printer service (`woyou.aidlservice.jiuiv5`).

The UI is built with XML views and the legacy Material Design 1 support libraries
(`com.android.support:appcompat-v7:28.0.0`, `design:28.0.0`, `cardview-v7:28.0.0`).

## Features

- **Bluetooth SPP server** advertising the standard Serial Port Profile UUID
  `00001101-0000-1000-8000-00805F9B34FB` (service name `Sunmi Printer`), accepting connections
  from up to 8 clients at once (needed because SumUp keeps its JavaPOS link open while opening a
  second socket for real-time status polling). Jobs are queued in order on a single executor.
- **SumUp Business support (Bixolon SPP-R210 emulation)**. Reverse-engineering SumUp Business
  2.197.0 showed that its Android printer discovery is brand-specific:
  - Epson uses the Epson ePOS SDK's own discovery, Star and Bixolon use SumUp's Android
    Bluetooth scanner with a name/address allow-list. For Bixolon the name must start with
    `SPP-`, `SRP-`, `STP-`, `SLP-`, `BK3-`, `BK5-`, `XM7-`, `FEC-`, `SMB` or `BIXOLON`.
  - On connect SumUp's Bixolon JavaPOS driver validates the printer with `GS I C`
    (model), `GS I E` (code page) and `GS ( E 2 0 4 'P'` (Bluetooth module info), sends a
    256-byte Bixolon security blob, enables ASB (`GS a 1`), and polls `DLE EOT 2/4` on a second
    RFCOMM socket. Images are sent as Bixolon `BS C R` RLE blocks.
  - With **SumUp / Bixolon printer mode** enabled (default), the app advertises the adapter as
    `SPP-R210`, answers the handshake as an SPP-R210 (`_SPP-R210`, `_PC858`, `_BIXOLON`),
    discards the security blob, converts Bixolon RLE images to `GS v 0`, and serves the
    concurrent status-probe socket. The switch can restore the previous Bluetooth name at any
    time.
- **ESC/POS front-end (`EscPosProcessor`)** that protects the Sunmi parser from real-world clients:
  - splits input into complete commands and streams large jobs without breaking commands,
  - answers status queries itself: `DLE EOT 1..4`, `GS r 1/2`, `GS I n`, `GS ( H`, `ESC u/v`,
    `GS a` automatic status, `GS g 2`,
  - normalizes code pages (`ESC t` gets `FS .` automatically so Sunmi actually switches to
    single-byte mode) and UTF-8 modes (`FS C 8/0xFF`, RawBT's `ESC GS t`, `ESC 9`, `FS ( C`),
  - drops or converts commands Sunmi does not understand (page mode, print color, rotation,
    downloaded fonts, buzzer, drawer, etc.) so parameter bytes never print as garbage,
  - converts `ESC i/m` cuts to `GS V`, `GS l` to `GS L`,
  - converts `GS ( L` / `GS 8 L` raster graphics (function 112 + 50) and `GS *`/`GS /` downloaded
    bit images into `GS v 0` rasters understood by the Sunmi service.
- **Discoverability**
  - Rootless: calls the hidden-but-normal-permission `BluetoothAdapter.setScanMode(23, 0)` and
    `setDiscoverableTimeout(0)` via reflection (works on the P1's Android 6 ROM), keeping the
    terminal discoverable while the server runs. Falls back to the system "make discoverable"
    dialog if blocked.
  - Root mode: the root helper also requests discoverability.
- **Pairing**
  - Rootless: normal system pairing dialog on the P1 (tap **Pair**).
  - Root mode: automatic confirmation of "Just Works"/numeric-comparison SSP requests
    (variants 2 and 3). On the P1 daemon the confirmation is synchronous; the system pairing
    dialog is suppressed with `abortBroadcast()` only when the stack accepts it, and is shown
    as the fallback otherwise (the generic su route always leaves the dialog visible).
    Note: this ROM's `IBluetooth` inserts a vendor `setPasskeyEx` at transaction 35, so
    `setPairingConfirmation` is transaction **36**. The pairing receiver uses `goAsync()` so the
    daemon round trip runs off the main thread while the ordered broadcast is held; it aborts
    the broadcast only when the stack returned `true`, otherwise the Settings dialog is shown.
- **Foreground service** with ongoing notification (status + Stop action), partial wake lock,
  start on boot / restore after reboot and after package updates (`BOOT_COMPLETED`,
  `MY_PACKAGE_REPLACED`).
- **Material 1 UI**: Deep Orange primary / Teal accent palette, MD1 extended app bar (128dp
  with the title bottom-aligned at 24sp, collapsing smoothly into the 56dp toolbar title at
  20sp through a single `CollapsingToolbarLayout` title), header green when the server is
  enabled and red when disabled with a circular reveal colour transition radiating from the
  FAB, cards below the header, a start/stop FAB straddling the header/content edge (anchored to the app bar with
  the design library's `FloatingActionButton.Behavior`, so it rides the edge while collapsing
  and auto-hides with the app bar), switches, flat buttons, snackbars, monospace activity log
  ring buffer with copy/clear log buttons, test receipt button and the legacy launcher icon.
- **Simplified Chinese localization + in-app language switcher**: the last card on the screen
  offers **Follow system** (default), **English** and **简体中文**. Follow system uses
  Simplified Chinese for Chinese device locales and falls back to English for any other device
  language. The choice is persisted and applied to the whole UI, status lines, activity log
  entries, printer status names, notifications and the language card itself; switching
  recreates the activity in place. Simplified Chinese resources live in
  `app/src/main/res/values-zh-rCN/strings.xml`, English in `values/strings.xml`.
- Shows real adapter address (reads `Settings.Secure` `bluetooth_address` because
  `BluetoothAdapter.getAddress()` returns `02:00:00:00:00:00` to apps on Android 6), printer
  model/serial/firmware/service version and live counters.

## Root vs rootless

| Capability | Rootless | Root features on |
|---|---|---|
| SPP printer server | yes | yes |
| Forwarding to built-in printer | yes | yes |
| Status replies / ESC/POS filter | yes | yes |
| Discoverable indefinitely | yes on the P1 ROM (hidden API); otherwise 5-minute dialog | yes (helper) |
| Auto-confirm pairing dialogs | no (tap Pair on the P1) | yes (variants 2 and 3) |
| Start on boot / foreground service | yes | yes |

Root features are optional (off by default). Two root routes are implemented in `RootFeatures`:

1. **P1 root daemon route (used on this device).** The P1's existing root payload exposes an
   unauthenticated root command daemon on `127.0.0.1:34567`. The app deploys
   `assets/libsmprintroot.so` to `/data/local/libsmprintroot.so` through `toybox dd`, launches it
   with `LD_PRELOAD` (system_server domain, uid 0), and the native daemon listens on
   `127.0.0.1:34570` with a random per-probe token. It registers an `IBluetoothManager` callback
   through raw `/dev/binder` transactions to get `IBluetooth`, then calls `setScanMode(23, 0)`
   and `BluetoothDevice.setPairingConfirmation(true)` as uid 0.
2. **Generic su route (Magisk / SuperSU).** Looks for `su` in `PATH` and common paths, checks
   `su -c id`, then runs `RootHelper` via `app_process` from the APK for `discoverable` and
   `confirm <mac> <variant>`.

If neither route works the app reports it in the root status line and continues in rootless mode.

## Build

Prerequisites: JDK 17–24 (Gradle 8.14.3 does not support JDK 25), Android SDK with
platform/build-tools, and the NDK for the native root helper. The generated helper
(`app/src/main/assets/libsmprintroot.so`) is not tracked, so run `native/build.sh` once in a
fresh checkout before building the APK.

```sh
./build.sh                    # release APK (signed with the debug key)
./build.sh assembleDebug      # debug APK
native/build.sh               # build libsmprintroot.so into app/src/main/assets
```

Outputs:

- `app/build/outputs/apk/release/app-release.apk`
- `app/build/outputs/apk/debug/app-debug.apk`

Install with `adb install -r app/build/outputs/apk/release/app-release.apk`.

## Using it

1. Open **Sunmi Print Server** and tap the round start button. The terminal becomes
   discoverable and starts listening on SPP.
2. On the other phone/tablet, pair with the P1's Bluetooth name shown in the app. With
   **SumUp / Bixolon printer mode** on (default) this is `SPP-R210`; turn that option off to
   restore the previous name (normally `Sunmi P1`). On the P1 tap **Pair** if the dialog appears
   (or enable **Root enhancements** first to auto-confirm).
3. **RawBT:** add a Bluetooth printer / choose the paired P1 device (`SPP-R210` by default) and
   print. The generic ESC/POS driver works; images are supported via `GS v 0`, `ESC *`,
   `GS ( L` or `GS *`/`GS /`.
4. **Loyverse POS:** Settings → Printers → + → **Other model** → Interface **Bluetooth** →
   Search → select the P1 → paper width 58 mm → Print test.
5. **SumUp Business (Android):** leave **SumUp / Bixolon printer mode** on (default). The
   terminal advertises as `SPP-R210`; in SumUp open Printer → Add printer → Bluetooth and pick
   `SPP-R210`. Pair when prompted (the P1 pairing receiver auto-confirms in root mode). SumUp's
   Bixolon driver then prints text and images through the emulated SPP-R210.
6. The built-in **Print test receipt** button prints a sample (text, QR, Code 128 barcode, cut)
   through the same ESC/POS filter without Bluetooth.

## Notes / limitations

- The P1 has no cash-drawer connector; drawer commands are consumed and logged.
- Status replies reflect the Sunmi printer service state (polled every 2 s and after tasks), not
  per-job MCU completion; healthy replies use the Epson real-time skeleton `0x12` for `DLE EOT`.
- Several Bluetooth clients may be connected at once; this is required for SumUp's Bixolon
  status probe. The activity screen shows the most recently connected client.
- SumUp mode emulates a Bixolon SPP-R210 over standard ESC/POS; it is not a Star/Epson
  emulation. SumUp's Bixolon driver encodes text with code page PC858 (selected via `ESC t 19`)
  because the real SPP-R210 reports no Unicode mode; ASCII, `£` and `€` work, other scripts may
  be replaced by the driver as on the real printer.
- Command support in Sunmi's `sendRAWData()` is a subset of Epson ESC/POS; commands outside that
  subset are dropped or converted where practical (see `EscPosProcessor`).
- The P1 root-daemon route depends on this device's existing root payload (port 34567) and is
  only activated when **Root enhancements** is on. The app never needs root for normal printing.
- RFCOMM listener creation/SDP registration, discoverability, printer forwarding, status
  replies, boot restore, Bluetooth off/on recovery, the SumUp/Bixolon handshake emulation
  (tested with a byte-level harness covering `GS I`, `GS ( E`, security-blob discard, `DLE EOT`
  and RLE image conversion) and the P1 root binder path were verified on the connected P1.
  A real second physical Bluetooth device was not available in this environment, so end-to-end
  over-the-air pairing/RFCOMM with RawBT/Loyverse/SumUp from a second phone still needs a quick
  on-site check.

## Layout

```
app/src/main/java/cc/wuersan008/smprintserver/
  MainActivity.java            Material 1 UI (AppCompatActivity + XML views)
  PrintServerService.java      foreground service, notification, wake lock
  ServerEngine.java            process-wide state, Bluetooth receiver, pairing receiver, wiring
  BluetoothSppServer.java      RFCOMM listener + client threads (generation-safe)
  EscPosProcessor.java         streaming ESC/POS filter + status replies (pure Java)
  SunmiPrinterClient.java      raw Binder client for woyou.aidlservice.jiuiv5
  RootFeatures.java            optional root probe + generic su / P1 daemon bridge
  RootHelper.java              app_process entry point used by the generic su route
  Prefs.java, AppLocale.java, LogStore.java, BootReceiver.java, NotificationChannels.java
native/smprintroot.c           P1 root daemon (raw binder, LD_PRELOAD constructor)
app/src/main/assets/libsmprintroot.so   built native helper (generated by native/build.sh, not tracked)
app/src/main/res/values/strings.xml      English UI strings
app/src/main/res/values-zh-rCN/strings.xml   Simplified Chinese UI strings
```

## License

MIT © 523008.cc. See [LICENSE](LICENSE).
