> ## Documentation Index
> Fetch the complete documentation index at: https://docs.mentraglass.com/llms.txt
> Use this file to discover all available pages before exploring further.

# Mentra Bluetooth SDK

> Connect mobile and native macOS apps directly to Mentra Live over Bluetooth.

The Mentra Bluetooth SDK connects Android, iOS, macOS, and React Native apps to Mentra Live directly over Bluetooth. It provides scanning, pairing, device status, microphone audio, camera capture, speaker playback, streaming, Wi-Fi, and hardware events. See the [native macOS setup and platform differences](https://docs.mentraglass.com/bluetooth-sdk/macos.md) for AppKit, SwiftUI, and react-native-macos.

Use this SDK when your app owns the mobile experience and needs a direct phone-to-glasses connection.

## Packages

| Platform | Package | Import |
| - | - | - |
| Android | `com.mentraglass:bluetooth-sdk` | `import com.mentra.bluetoothsdk.*` |
| iOS / macOS | `MentraBluetoothSDK` Swift package | `import MentraBluetoothSDK` |
| React Native / Expo / react-native-macos | `@mentra/bluetooth-sdk` | `import BluetoothSdk from '@mentra/bluetooth-sdk'` |

## Quickstart

The fastest way to try the Mentra Bluetooth SDK is to run one of the complete
Android, iOS, or React Native example apps in the Mentra Bluetooth SDK Starter
Kit.

> [card] [Run an example app](https://docs.mentraglass.com/bluetooth-sdk/quickstart.md)
>
> Clone the starter kit, choose your platform, and connect to Mentra Live.

You can also [open the starter kit directly on GitHub](https://github.com/Mentra-Community/Mentra-Bluetooth-SDK-Starter-Kit).

## What You Can Build

* Native Android, iOS, macOS, or React Native apps that scan for and connect to Mentra Live.
* Apps that receive button, touch, swipe, head-up, battery, Wi-Fi, hotspot, stream, photo, audio, and SDK log events.
* Apps that control Mentra Live features such as gallery mode, camera settings, speaker playback, RGB LEDs, Wi-Fi, hotspot, microphone, camera, and streaming.
* Photo upload to your own webhook and RTMP, SRT, or WebRTC streaming to your own ingest endpoint. The starter kit also includes optional local demo helpers for trying these flows on a LAN.

## Requirements

* The Bluetooth SDK and Mentra Live glasses software must use the same release version. The latest matching pair is `3.4.1`.
* A physical Android phone, iPhone, or Mac for real Bluetooth testing.
* Android min SDK `28` or newer.
* iOS deployment target `15.1` or newer.
* Native macOS deployment target `13` or newer; the react-native-macos example requires `14` or newer.
* React Native / Expo apps must use a development build or production native build. Expo Go cannot load the native SDK.
* Bluetooth permissions, plus Android location permission where BLE scanning requires it.

> [!WARNING]
>
> Bluetooth connection alone does not confirm version compatibility. Before testing SDK features, [update Mentra Live to the glasses software matching your SDK version](https://docs.mentraglass.com/bluetooth-sdk/software-update.md). An app using Bluetooth SDK `3.4.1` must use the matching Mentra Live `3.4.1` software release.

## Next Steps

> [card] [Build from Scratch](https://docs.mentraglass.com/bluetooth-sdk/build-from-scratch.md)
>
> Add the SDK to your own Android, iOS, macOS, or React Native app.

> [card] [Update Mentra Live](https://docs.mentraglass.com/bluetooth-sdk/software-update.md)
>
> Install the glasses software that matches your Bluetooth SDK release.

> [card] [API Reference](https://docs.mentraglass.com/bluetooth-sdk/api-reference.md)
>
> Review lifecycle, commands, events, status fields, and Mentra Live behavior.

> [card] [Troubleshooting](https://docs.mentraglass.com/bluetooth-sdk/troubleshooting.md)
>
> Fix native build, permission, scan, stream, and Expo issues.


This documentation is built and hosted on [Mintlify](https://mintlify.com), a developer documentation platform.