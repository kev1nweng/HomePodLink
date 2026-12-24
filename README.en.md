# HomePodLink

**[简体中文](README.md) / English**

Find and control a HomePod from an Android phone, and cast the phone's audio to it, much like on an iPhone. Remote control needs no root; casting needs the companion [Vector](https://github.com/JingMatrix/Vector) (LSPosed) module.

> Only tested with a HomePod mini (27.2.1) and a Nothing Phone (3) on Nothing OS 5.0 (Android 17). The module uses system internals, so other phones may only partly work. Stereo pairs and multiple HomePods are untested.

## Features

With the app alone:

- Finds the HomePod when you join its Wi-Fi network, with nothing to set up
- Shows what the HomePod is playing in the system media card and in the app, with play, pause, skip and seek
- Volume keys control the HomePod

With the Vector module:

- Casts the phone's media audio to the HomePod, never calls or the microphone
- Lists the HomePod in the system media output switcher: pick it to cast, pick the phone to stop
- Lists the HomePod in Apple Music's own cast menu (experimental)
- While casting, the volume keys control the HomePod in every app
- While casting, notification sounds on the phone do not lower the HomePod's volume
- Stays connected to the HomePod while a VPN is on, with nothing to set up in the VPN app
- No permanent notification

There is also an experimental [A/V sync module](hal-patch/README.md) (in Chinese) that delays video to match the casting latency. It supports a single system build for now.

## Requirements

- Android 14 or later
- Speaker access in the Home app set to "Anyone on the Same Network"
- For casting: root and Vector (libxposed API 101+)

## Install

1. Download `HomePodLink-<version>.apk` from [Releases](https://github.com/kev1nweng/HomePodLink/releases) and install it, open it once and allow local network access.
2. To cast, install `HomePodLink-Vector-<version>.apk`, enable it in Vector with System UI and System Framework in its scope, then reboot.
3. For video in sync, check whether the [A/V sync module](hal-patch/README.md) supports your system build.

> The app and the module must be signed with the same key, or the module rejects the app's requests: take both from Releases, or build both yourself.

## Limitations

- Casting sends all of the phone's media audio; a single app can't be cast on its own.
- Casting lags by about 0.7 seconds. Games and key sounds can't be aligned, and video only can if the player reads the system's audio timestamps.
- The Cast buttons inside YouTube, Netflix and similar apps only support Google Cast devices. Pick the HomePod in the system media output switcher instead.
- The protocol is reverse engineered, so a HomePod software update may break it.

## Build from source

You need JDK 17+ and Android SDK 37.

```sh
./gradlew :app:assembleDebug :vector:assembleDebug
./gradlew :core:test
```

For release signing, create `keystore.properties` in the root folder (ignored by Git) with `storeFile`, `storePassword`, `keyAlias` and `keyPassword`, then run `./gradlew assembleRelease`.

The protocol can also be debugged from a computer, without a phone:

```sh
./gradlew :core:installDist
core/build/install/core/bin/core <HomePod IP> 7000 info|watch|play|pause|next|prev|vol N|seek N
core/build/install/core/bin/core <HomePod IP> 7000 cast <seconds> <volume 0-100> [silence|tone] [latency ms]
```

## How it works

- `core/`: the protocol in plain Kotlin/JVM with no third-party dependencies. Remote control uses AirPlay 2's remote control channel and MRP; casting uses AirPlay 2 realtime audio.
- `app/`: discovery, service, media card and UI. `RouteProvider` serves Apple Music's cast menu.
- `vector/`: the Vector module, which only accepts requests from an app signed with the same key.
  - `Capture` captures media audio inside System UI and pipes it to the app.
  - `Routes` adds the HomePod to the system media output switcher.
  - `VolumeKeys` hands the volume keys to the HomePod while casting, from the system framework.
  - `Ducking` keeps notifications from lowering the cast audio, from the system framework.
  - `VpnBypass` keeps VPNs from taking over HomePodLink, from the system framework. Other apps are unaffected.
  - `KeepAlive` keeps the app running by binding its service from System UI.
- `hal-patch/`: the A/V sync patch.

## Credits

- [pyatv](https://github.com/postlund/pyatv) (MIT): the protocol in `core/` is ported from it ([license](THIRD_PARTY.md))
- Ideas from [HomePodBridge](https://github.com/OneUI-Mods/HomePodBridge) and [HyperAirPlay](https://github.com/lux032/HyperAirPlay)

## License

[Apache-2.0](LICENSE). Unofficial and not affiliated with Apple. HomePod, AirPlay and Apple Music are trademarks of Apple Inc.
