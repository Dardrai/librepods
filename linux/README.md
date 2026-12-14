# LibrePods for Linux

The Linux desktop app shows AirPods battery levels in the system tray.
Use the tray menu to switch listening modes or toggle Conversation Awareness.
The included `librepods-ctl` utility lets you bind a listening mode to a
keyboard shortcut.

## Build and connect

Build the Qt app from source on Linux. It uses BlueZ for Bluetooth,
D-Bus for desktop integration, and the PulseAudio client library for volume
control. PipeWire users can use the PulseAudio compatibility service.

On Debian or Ubuntu, install the build tools and Qt 6 modules.

```sh
sudo apt install build-essential cmake ninja-build pkg-config libssl-dev libpulse-dev \
    qt6-base-dev qt6-declarative-dev qt6-connectivity-dev qt6-tools-dev qt6-tools-dev-tools \
    qml6-module-qtquick qml6-module-qtquick-controls qml6-module-qtqml-workerscript \
    qml6-module-qtquick-templates qml6-module-qtquick-window qml6-module-qtquick-layouts
```

Pair and connect your AirPods in the desktop Bluetooth settings. From the
repository root, build and start LibrePods in your desktop session.

```sh
cmake -S linux -B linux/build -G Ninja
cmake --build linux/build
./linux/build/librepods
```

Choose **Open** or **Settings** from the tray menu. The optional phone
address belongs to the older cross-device integration. Leave it empty for a
direct connection between your AirPods and Linux.

## Listening mode shortcuts

With LibrePods running, use one of these commands. When configuring a desktop
shortcut, give the full path to the executable.

```sh
./linux/build/librepods-ctl noise:anc
./linux/build/librepods-ctl noise:transparency
./linux/build/librepods-ctl noise:adaptive
./linux/build/librepods-ctl noise:off
```

The command sends a request to the desktop app. Check the tray menu for the
reported mode. Availability depends on your AirPods model and settings.

## If stem presses do not reach the media player

Use one integration for Bluetooth playback controls per desktop session.

For **PulseAudio with BlueZ’s MPRIS proxy**, run `mpris-proxy` in your desktop
session while using a player with MPRIS support.

For **WirePlumber 0.5 or later**, save the snippet below in
`~/.config/wireplumber/wireplumber.conf.d/51-bluez-avrcp.conf`. Restart
WirePlumber with `systemctl --user restart wireplumber`. This briefly
interrupts audio.

```conf
monitor.bluez.properties = {
  bluez5.dummy-avrcp-player = true
}
```

## Run the tests

The device state and single-instance tests use Qt. The conversation volume
test also needs `pulseaudio` and `pactl` (`pulseaudio-utils` on Debian or Ubuntu).
It starts a temporary server with a virtual output.

```sh
cmake -S linux -B linux/build -G Ninja -DBUILD_TESTING=ON
cmake --build linux/build
ctest --test-dir linux/build --output-on-failure
```
