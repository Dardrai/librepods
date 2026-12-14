# LibrePods documentation

Start with [feature availability](../README.md#feature-availability) to check
your platform and model. For setup, choose [Android](../android/README.md)
or [Linux](../linux/README.md).

## Using the app

| I want to… | Guide |
| --- | --- |
| Check my phone and AirPods | [Android versions and root requirements](../android/README.md#direct-bluetooth-compatibility) · [AirPods models](../android/README.md#supported-airpods) |
| Update both earbuds or just the case | [Check for updates and verify the installed versions](../android/README.md#airpods-firmware-updates) |
| Check charge cycles or request a full charge | [Battery Health](../android/README.md#battery-health) · [Temporary full charge](../android/README.md#temporary-full-charge) |
| Change what a squeeze or swipe does in one app | [Stem controls](stem-controls.md) · [App rules](stem-controls.md#app-rules) · [Camera shutter](stem-controls.md#camera-and-diagnostics) |
| Change how music responds when I speak | [Conversation Awareness](../android/README.md#conversation-awareness) |
| Compare an audiogram with my saved settings | [Back up the original](../android/README.md#back-up-hearing-settings) · [Import a preview](../android/README.md#preview-an-audiogram) |
| Play music with a smaller receiver buffer | [Check AAC-ELD support](../android/AAC-ELD-XPOSED.md#what-you-need) · [Set up Game Mode](../android/GAME-MODE.md#direct-bluetooth-setup) |
| Recover distorted audio after switching devices | [Recovery controls](../android/GAME-MODE.md#if-the-switch-or-playback-fails) · [Compare playback reports](../android/README.md#investigate-a-playback-glitch) |
| Use the AirPods microphone during stereo playback | [Recorder and calls](../android/README.md#recorder-and-calls) · [Experimental call setup](../android/HQ-COMMUNICATION.md#set-up-a-call) |
| Inspect motion, stem pressure or ear contact | [Live signals](../android/README.md#live-signals) · [Sensor discovery](protocol/sensors.md#discovery) |

## Understanding the protocol

Start with the [Android protocol reference](../android/PROTOCOL.md).
An AACP opcode identifies a message. A control identifier names a setting
inside a message. A sensor report ID belongs to a separately discovered
service. Check the enclosing protocol before looking up a number.

| Topic | Reference |
| --- | --- |
| Connection and identity | [AACP opcodes](opcodes.md) · [Device information](device-info.md) · [Pro 2 packet examples](AAP%20Definitions.md) |
| Settings and gestures | [Control IDs](control_commands.md) · [Active host](../android/PROTOCOL.md#host-list-and-audio-ownership) · [Primary earbud](../android/PROTOCOL.md#primary-bud-and-coordinated-handover) |
| Case and firmware | [Battery advertisements](protocol/case.md#battery-advertisements) · [Model numbers and signing](protocol/case.md#firmware-families) · [Transfer order](protocol/case.md#asset-direction) |
| Hearing | [Fitting records and restore checks](protocol/hearing.md#backup-and-restore) · [Room noise](protocol/hearing.md#spl0-ambient-noise) · [Seal scores](protocol/hearing.md#acoustic-seal-check) |
| Sensors | [Discovery and forwarding](protocol/sensors.md) · [Motion and heart rate](protocol/sensors.md#motion-and-heart-rate) · [Shared sensor formats](../android/SENSOR-PROTOCOL.md) |
| Audio | [Encoder and packets](../android/AAC-ELD-XPOSED.md#codec-and-packet-reference) · [Buffer recovery](../android/GAME-MODE.md#returning-to-game-mode) · [Receiver reports](protocol/telemetry.md) |

## Checking a claim

The [Pro 3 research archive](airpods-pro3-9b47/README.md) records observations
from firmware 9B47. Its [evidence levels](airpods-pro3-9b47/README.md#evidence-levels)
distinguish live exchanges from firmware analysis and offline replay.
For example, parsing an Apple package verifies the image layout. Confirming
an update requires reading the active build from the device after reconnecting.

For code changes, see [Android builds and checks](../android/README.md#development-builds),
[native encoder checks](../android/tools/native-owned-fdk-tests/README.md)
and [Linux tests](../linux/README.md#run-the-tests).
