# Acorn 🌰

Rufus-like image writer for Android (USB OTG, no root): `.img`, `.iso`, `.img.gz`, `.zip` → USB drive / SD card.
After writing it remounts the `COREELEC` FAT32 partition, lets you pick a `.dtb` from `device_trees`
and copies it to the partition root as `dtb.img` (optionally also a `remote.conf`).

## Build (GitHub Actions)
Push the project to GitHub. The workflow `.github/workflows/build.yml` builds `Acorn-debug.apk`
(Actions → run → Artifacts). Pushing a tag like `v1.0.0` also attaches the APK to a GitHub Release.

## Build locally
Android Studio (Koala+) → Open → Run. Or: `gradle :app:assembleDebug` (Gradle 8.9, JDK 17).

## Structure
```
.github/workflows/build.yml
settings.gradle.kts · build.gradle.kts · gradle.properties
app/build.gradle.kts
app/src/main/AndroidManifest.xml
app/src/main/res/xml/usb_device_filter.xml
app/src/main/res/values{,-ru}/strings.xml     (EN / RU)
app/src/main/res/drawable/ic_acorn.xml        (logo) + mipmap-anydpi-v26/ic_launcher.xml
app/src/main/java/app/acorn/
  MainActivity.kt        – USB BroadcastReceiver, keep-screen-on, file picker
  AcornViewModel.kt      – whole flow: select → write → remount → DTB → finalize
  UsbStorage.kt          – libaums: devices, permission, capacity, FAT32 mount, dtb/remote install
  ImageWriter.kt         – streaming gzip/zip/raw → raw block writes, progress/speed/ETA
  CoreElecRepository.kt  – Retrofit (GitHub API) + Jsoup fallback, remotes list, downloads
  Models.kt · Util.kt
  ui/AcornApp.kt · ui/Theme.kt   – Compose Material 3
```
