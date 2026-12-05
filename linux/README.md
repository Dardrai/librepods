# LibrePods on Linux

This Android fork includes the older Qt desktop app under `linux/`. The
upstream Rust rewrite lives on the [`linux/rust` branch](https://github.com/librepods-org/librepods/tree/linux/rust/linux-rust).
For the rewrite, use the [upstream Linux release](https://github.com/librepods-org/librepods/releases/tag/linux-v0.1.0)
or a successful [Rust workflow run](https://github.com/librepods-org/librepods/actions/workflows/ci-linux-rust.yml).
The upstream Linux release includes `librepods-x86_64.AppImage` and a
`librepods` executable.

## Build the Qt app

This checkout contains the Qt app and its `librepods-ctl` companion. Build
dependencies are a C++ compiler, CMake 3.16 or later, pkg-config, OpenSSL,
libpulse, and Qt 6 Quick, Widgets, Bluetooth, DBus and Linguist tools. Use
BlueZ and a compatible audio setup at runtime.

For example, on Debian or Ubuntu:

```sh
sudo apt install build-essential cmake ninja-build pkg-config libssl-dev libpulse-dev \
    qt6-base-dev qt6-declarative-dev qt6-connectivity-dev qt6-tools-dev qt6-tools-dev-tools \
    qml6-module-qtquick-controls qml6-module-qtqml-workerscript \
    qml6-module-qtquick-templates qml6-module-qtquick-window qml6-module-qtquick-layouts
```

From the repository root:

```sh
cmake -S linux -B linux/build -G Ninja
cmake --build linux/build
./linux/build/librepods
```

![Qt desktop app](imgs/main-app.png)

The tray menu provides battery status, listening modes, Conversation Awareness
and playback controls for supported AirPods. The Qt app's optional
`PHONE_MAC_ADDRESS` setting refers to its older Android integration.
Current [Android–PC audio switching](../android/README.md#link-ntpods-on-a-pc)
uses the NTPods companion protocol.

### CLI control

Run these commands while the Qt app is running:

```sh
./linux/build/librepods-ctl noise:anc
./linux/build/librepods-ctl noise:transparency
```

The other supported values are `noise:off` and `noise:adaptive`.

### Playback gestures

For WirePlumber 0.5 or later, enable BlueZ's dummy AVRCP player if stem presses
do not reach the media player. Save this under
`~/.config/wireplumber/wireplumber.conf.d/51-bluez-avrcp.conf` and restart
WirePlumber with `systemctl --user restart wireplumber`.

```conf
monitor.bluez.properties = {
  bluez5.dummy-avrcp-player = true
}
```

On a PulseAudio setup that uses BlueZ's MPRIS proxy, run `mpris-proxy`
from your desktop session. Use one AVRCP-to-player integration per session.

### Hearing Aid adjustments

The inherited prototype uses a separate Python 3 and PyQt5 tool. Pair the
AirPods in BlueZ and pass their Bluetooth MAC address:

```sh
python3 linux/hearing-aid-adjustments.py AA:BB:CC:DD:EE:FF
```

The tool reads and edits a saved fitting. Supply an existing audiogram to edit
it. The eight frequency fields run from 250 Hz to 8 kHz.

Some firmware requires an Apple Device ID for these ATT operations. The
older test setup used `DeviceID = bluetooth:004C:0000:0000` under `[General]`
in BlueZ's `/etc/bluetooth/main.conf`, followed by a Bluetooth service restart.
The change applies to the host. Record the original setting so you can restore
it and restart Bluetooth when finished. Firmware can cache the old identity,
and identity changes can affect connection stability.
