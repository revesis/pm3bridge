# usbwire-android

Android app (shown as **USB Bridge**) that exports **any** OTG-attached USB
device (directly or behind a hub) from a **non-rooted** phone over
[usbwire](https://github.com/revesis/usbwire) (a QUIC USB/IP transport), so a
Linux box on the LAN attaches it via `vhci` and the remote kernel loads whatever
driver matches it (`cdc-acm` → `/dev/ttyACM0`, `usbhid` → a mouse/keyboard,
`usb-storage` → a disk, ...). No root on the phone.

Open the app, tap **Refresh device list**, pick the device you want, allow USB,
and it is exported. A Proxmark3 is just one example device; the picker lists
everything the phone can see. (Isochronous devices — most webcams/USB audio —
won't work over usbip; interrupt/bulk/control devices do.)

> Package `com.revesis.usbwire` (`versionName` 1.2). Formerly `pm3bridge` /
> `com.pm3.bridge` — a Proxmark3-only bridge; now device-agnostic. The new
> `applicationId` installs as a fresh app (no in-place upgrade from a
> `com.pm3.bridge` build).

## How it works

```
remote app  ->  kernel driver  ->  vhci  ->  usbwire-client (QUIC)
   -> WiFi ->  phone usbwire-server  ->  UsbManager fd  ->  USB device (OTG/hub)
```

The app lists `UsbManager.getDeviceList()` and, for the device you tap, opens it
with the Android USB Host API (`UsbManager`, no root), gets its usbdevfs fd from
`UsbDeviceConnection.getFileDescriptor()`, writes that device's `vid:pid` into
`export` in `config.json`, and runs the usbwire server **in-process** via JNI
(`Native.startServer(fd, stateDir, listen)`), which exports it with
`usbwire-server --from-fd`. One device at a time (the native entry point takes a
single fd); restart the app to switch devices.

The JNI method is `org.usbwire.Native.startServer`, bound at load time by the
lib's `JNI_OnLoad` via `RegisterNatives` (no mangled `Java_*` export). That
class name is the only Java name baked into `libusbwire_server.so`, so it lives
in a stable, library-owned package: the app's `applicationId` and its own
classes (`com.revesis.usbwire.*`) can be renamed freely without rebuilding the
native lib. Don't move or rename `org.usbwire.Native` without matching
`crates/server/src/jni.rs` in the usbwire tree.

## Build

Requires Android SDK (API 34, build-tools 34) and the prebuilt native lib.

**Workflow:** develop anywhere; build the APK in a container on the build host.

```
./build.sh                 # docker build + gradle assembleDebug (no host SDK)
#  -> app/build/outputs/apk/debug/app-debug.apk
```

`build.sh` builds the image in `docker/` (JDK 21 + Android SDK 34 + Gradle 8.9)
and runs Gradle inside it with the repo mounted, so nothing is installed on the
host. It uses **podman or docker** automatically (override with
`CONTAINER_ENGINE=docker ./build.sh`). The prebuilt `libusbwire_server.so`
(arm64-v8a) is committed, so the build only packages it.

The native lib itself comes from the [usbwire](https://github.com/revesis/usbwire)
tree (v0.6.0+, on `main`); a prebuilt one also ships in each usbwire release
(`usbwire-<ver>-android-arm64.tar.gz`):

```
cargo build --release -p usbwire-server --target aarch64-linux-android
# copy target/.../libusbwire_server.so -> app/src/main/jniLibs/arm64-v8a/
```

Rebuild and recommit it when the usbwire server changes.

## Use

1. Phone: plug the device in via OTG (a powered hub works, and hub-downstream
   devices are listed too), open **USB Bridge**, tap **Refresh device list**,
   tap the device you want, and allow USB. It shows `listening on 0.0.0.0:7443`
   and `opened <vid>:<pid> fd=...`.
2. On a Linux box that can route to the phone (with `usbip` loaded), attach the
   same `vid:pid` the app reported — here the Iceman/clone PM3 as an example:
   ```
   usbwire-client serve --server <phone-ip>:7443 --dev 9ac4:4b8f \
       --attach --trust-server --no-early-ack --no-push
   # cdc device     -> proxmark3 /dev/ttyACM0 -c "hw status"
   # mass storage   -> a new /dev/sd*, then mount it
   # usb-ethernet   -> a new network interface
   ```

The device picker handles any device at runtime — no code change needed. The
`<usb-device>` entries in `res/xml/device_filter.xml` only control the optional
*auto-launch on plug-in*; add your own VID/PID there to have a specific dongle
open the app automatically.

## Limitations

Two classes of device cannot be bridged, and neither is fixable in this app:

**USB HID input devices (mouse, keyboard, and their wireless receivers) — not
on a non-rooted phone.** Stock Android (Samsung especially) does not expose HID
input devices to the USB Host API at all: the kernel input stack claims them on
plug-in and they never appear in `UsbManager.getDeviceList()`, so the app cannot
see or open them. This is a deliberate anti-"BadUSB" measure, not a bug here.

> Measured on a Samsung SM-S9420 (Android): an ELECOM Bridge G1000 receiver
> (`056e:01a9`, a composite HID — 2 mouse + 2 keyboard interfaces) was live in
> the kernel (`/dev/input/event11..18`, "physical keyboard connected"), yet
> `dumpsys usb` host_manager had **no** record of it — while a mass-storage
> stick (`090c:1000`) and a USB-Ethernet adapter (`0b95:1790`) on the same port
> *were* registered and exportable. Exporting HID would need **root** (open the
> raw `/dev/bus/usb/...` node and `USBDEVFS_DISCONNECT` the kernel driver
> yourself), which this non-root design cannot do.

**Isochronous devices (most webcams and USB audio) — not over usbip.** usbip
(and thus usbwire) does not carry isochronous transfers, so these either fail to
start or stream unusably. Interrupt, bulk and control transfers are fine.

**What does work:** anything the Android system does not itself claim and that
uses interrupt/bulk/control transfers — USB mass storage, CDC/serial (e.g.
Proxmark3), USB-Ethernet, card readers, and most vendor-specific dongles. These
enumerate on the remote host via `vhci` and are driven as if locally attached
(verified: a flash drive exported from the phone mounts as a local `vfat` disk).

## License

[MIT](LICENSE). The bundled `libusbwire_server.so` is built from
[usbwire](https://github.com/revesis/usbwire), which is `MIT OR Apache-2.0`.
