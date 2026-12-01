# NX Beam

An Android app that sends **your own** game backups and homebrew from your phone to a **modded Nintendo Switch**.

| Switch app | USB cable | Wi-Fi |
|---|---|---|
| **Tinfoil** (and Awoo) | ✅ | ✅ push links, or browse the phone's server |
| **DBI** | ✅ "Install title from DBIbackend" | ✅ browse the phone's server as an HTTP source |
| **Goldleaf** | ✅ "Remote PC (via USB)" (experimental) | ❌ Goldleaf has no network install |

Files: `.nsp`, `.nsz`, `.xci`, `.xcz`, or any other file.

**This is the TEST version: everything is unlocked.** The paid version (unlocked with an activation code sold on your own website) comes later. The switch for it is `Licensing` in `TransferHub.kt`.

## Big games (40 GB and more)

- Files are streamed in 1 MB pieces straight from storage, so a 40 GB game never has to fit in memory. Sizes and positions use 64-bit numbers, so there's no 4 GB limit in the app.
- Before each transfer, the app checks that every file can still be opened and read to the end, and skips any that can't.
- Over Wi-Fi, the server supports `Range` requests, so Tinfoil and DBI can carry on from where they stopped instead of starting over.
- The phone stays awake (wake lock and Wi-Fi lock) for up to 24 hours during a transfer, and the notification keeps Android from closing the app.
- The screen shows speed and time left.
- About how long 40 GB takes: USB cable about 15–30 minutes; good 5 GHz Wi-Fi about 1–2 hours; 2.4 GHz Wi-Fi can take several hours. **Use USB for big games.**
- Make sure the Switch has enough free space (SD card or system memory) before you start. A 40 GB game needs a bit more than 40 GB free.

> For learning and for content you legally own. Never commit Nintendo keys (`prod.keys`), firmware, or game files to this repo. GitHub removes repos that contain them.

---

## Build the APK on GitHub (no PC needed)

1. Create a new repository on GitHub (for example `NXBeam`).
2. Upload **everything inside this folder**, including the hidden `.github` folder and `gradlew`.
   - On the GitHub website: **Add file → Upload files**, then drag in all the files and folders.
   - If the website hides the `.github` folder, create the file `.github/workflows/build.yml` with **Add file → Create new file** and paste in its contents.
3. Open the **Actions** tab. The **Build APK** job runs on its own (about 3 to 5 minutes).
4. Open the finished run, scroll to **Artifacts**, and download **NXBeam-apk**. It's a zip with `NXBeam.apk` inside.
5. Install the APK on your phone. Allow "install unknown apps" when Android asks.

**Optional:** create a tag like `v1.0.0` (Releases → Draft a new release → new tag). The APK is then attached to the Release.

You can also open the folder in **Android Studio** and press Run.

---

## How to use it

### 1. Add files
Tap **Add files** and pick your files. The list is saved. Tap a file to remove it.

### 2. USB cable
You need a **USB-C to USB-C** cable (or an OTG adapter), and your phone must support **USB OTG**. Most phones made since 2018 do.

1. On the Switch, open the installer's USB screen **first**:
   - **Tinfoil:** the USB install screen
   - **DBI:** `Install title from DBIbackend`
   - **Goldleaf:** `Remote PC (via USB)`
2. Connect the phone to the Switch.
3. In the app, choose Tinfoil, DBI or Goldleaf, then tap **Start USB** and allow USB access.
4. On the Switch, choose what to install.

**Easier next time:** the app remembers your installer. Once your files are added, just open the installer's USB screen on the Switch and plug in the phone. NX Beam opens and starts sending by itself. Tap "Always open NX Beam" when Android asks, so it doesn't ask again.

Goldleaf shows the phone as a drive called **Phone**. Goldleaf support is experimental because its USB protocol changes between versions (written for 0.10 / 1.x).

### 3. Wi-Fi
The phone and Switch must be on the same Wi-Fi network, or the Switch must be connected to the phone's hotspot.

1. Tap **Start Wi-Fi server**. The app shows an address like `http://192.168.1.20:8080/`.
2. Then choose one of these:
   - **Tinfoil (push):** open Tinfoil's network install screen, type the Switch's IP address in the app (Switch: *System Settings → Internet*), and tap **Send list to Tinfoil**.
   - **Tinfoil (browse):** add the address as a file browser location (protocol `http`, host = phone IP, port = `8080`).
   - **DBI:** add the address as a network source in `sdmc:/switch/DBI/dbi.config`, for example:
     ```
     [Network sources]
     Phone=ApacheHTTP|http://192.168.1.20:8080/
     ```
     Then open it in DBI and install. (Check DBI's own docs for your version's config format.)

Tap **Stop** when you're done. Transfers keep running with the screen off (look for the notification).

---

## How it works (for studying)

| File | What it does |
|---|---|
| `usb/UsbLink.kt` | Opens the Switch (USB ID `057E:3000`) as a USB host device and handles bulk reads and writes |
| `usb/TinfoilUsb.kt` | Tinfoil protocol: sends a `TUL0` file list, answers `TUC0` file-range requests |
| `usb/DbiUsb.kt` | DBI protocol: `DBI0` list / file-range / exit commands, the same as `dbibackend` |
| `usb/GoldleafUsb.kt` | Goldleaf protocol: 4 KB `GLCI` command blocks, `GLCO` replies, shows the phone as a read-only drive |
| `net/HttpFileServer.kt` | HTTP server with `Range` support and an Apache-style `Index of /` page |
| `net/TinfoilNetPush.kt` | Sends the download links to Tinfoil on TCP port 2000 |
| `TransferService.kt` | Foreground service so transfers survive screen-off |
| `MainActivity.kt` | The screen |

No extra libraries: only the Android SDK and Kotlin.

## Troubleshooting

- **"No Switch found on USB"**: the installer's USB screen must be open **before** you plug in. Try another cable; some cables only charge.
- **USB stops after a while**: turn off battery optimisation for NX Beam.
- **Tinfoil can't connect over Wi-Fi**: check both devices are on the same network and that the IP addresses are correct. Some routers block devices from talking to each other ("AP isolation"); the phone's hotspot avoids that.
- **Transfer stops when the screen turns off**: tap *Allow running in background* in the app, or go to Settings → Apps → NX Beam → Battery → Unrestricted.
