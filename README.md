# HomePodLink

**简体中文 / [English](README.en.md)**

在安卓手机上自动发现并控制 HomePod，还能把手机的声音投放过去，体验接近 iPhone。遥控不需要 root，投放需要配套的 [Vector](https://github.com/JingMatrix/Vector)（LSPosed）模块。

> 只在 HomePod mini（27.2.1）和 Nothing Phone (3)（Nothing OS 5.0，Android 17）上测试过。模块用到系统内部接口，其他机型可能部分功能不可用；立体声组合和多台 HomePod 未测试。

## 功能

只装 App：

- 连上 Wi-Fi 后自动发现 HomePod，不用手动添加
- 在系统媒体卡片和 App 中显示 HomePod 正在播放的内容，可以播放、暂停、切歌和拖动进度
- 音量键直接调节 HomePod

加上 Vector 模块：

- 把手机的媒体声音投放到 HomePod，不含通话和麦克风
- HomePod 出现在系统“媒体输出”列表中，选中就投放，选回本机就停止
- HomePod 出现在 Apple Music 自己的投放列表中（实验性）
- 投放期间，音量键在任何 App 里都调节 HomePod
- 投放期间，手机上的通知声不会压低 HomePod 的音量
- 开着 VPN 也能连接 HomePod，不用在 VPN 应用里单独设置
- 没有常驻通知

另有实验性的[音画同步模块](hal-patch/README.md)，让视频画面配合投放延迟，目前只支持一个系统版本。

## 系统要求

- Android 14 或更高版本
- 在“家庭”App 中把扬声器访问权限设为“同一网络上的任何人”
- 投放需要 root 和 Vector（libxposed API 101+）

## 安装

1. 从 [Releases](https://github.com/kev1nweng/HomePodLink/releases) 下载 `HomePodLink-<版本>.apk` 并安装，打开一次并允许访问本地网络。
2. 需要投放时，再安装 `HomePodLink-Vector-<版本>.apk`，在 Vector 中启用，作用域选“系统界面”和“系统框架”，然后重启手机。
3. 想让视频音画同步，再看[音画同步模块](hal-patch/README.md)是否支持你的系统。

> App 和模块必须用同一个密钥签名，否则模块会拒绝 App 的请求：请都从 Releases 下载，或都自己构建。

## 已知限制

- 投放的是整台手机的媒体声音，不能只投一个 App。
- 投放有约 0.7 秒延迟。游戏和按键音无法对齐；视频只有在播放器读取系统时间戳时才能对齐。
- YouTube、Netflix 等应用内的 Cast 按钮只支持 Google Cast 设备，请从系统“媒体输出”中选择 HomePod。
- 协议来自逆向工程，HomePod 系统更新后可能失效。

## 从源码构建

需要 JDK 17+ 和 Android SDK 37。

```sh
./gradlew :app:assembleDebug :vector:assembleDebug
./gradlew :core:test
```

正式签名：在根目录新建 `keystore.properties`（已被 Git 忽略），填写 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`，再运行 `./gradlew assembleRelease`。

不用手机也可以在电脑上调试协议：

```sh
./gradlew :core:installDist
core/build/install/core/bin/core <HomePod IP> 7000 info|watch|play|pause|next|prev|vol N|seek N
core/build/install/core/bin/core <HomePod IP> 7000 cast <秒> <音量 0-100> [silence|tone] [延迟毫秒]
```

## 原理

- `core/`：纯 Kotlin/JVM 协议实现，无第三方依赖。遥控走 AirPlay 2 的远程控制通道和 MRP；投放走 AirPlay 2 实时音频。
- `app/`：发现、服务、媒体卡片和界面。`RouteProvider` 负责 Apple Music 的投放列表。
- `vector/`：Vector 模块，只接受同签名 App 的请求。
  - `Capture`：在系统界面中采集媒体声音，通过管道交给 App。
  - `Routes`：把 HomePod 加进系统“媒体输出”列表。
  - `VolumeKeys`：在系统框架中把投放期间的音量键交给 HomePod。
  - `Ducking`：在系统框架中避免通知压低投放的声音。
  - `VpnBypass`：在系统框架中让 VPN 不接管 HomePodLink，其他应用不受影响。
  - `KeepAlive`：由系统界面绑定 App 的服务来保活。
- `hal-patch/`：音画同步补丁。

## 致谢

- [pyatv](https://github.com/postlund/pyatv)（MIT）：`core/` 的协议实现移植自它（[许可证](THIRD_PARTY.md)）
- 思路参考：[HomePodBridge](https://github.com/OneUI-Mods/HomePodBridge)、[HyperAirPlay](https://github.com/lux032/HyperAirPlay)

## 许可证

[Apache-2.0](LICENSE)。非官方项目，与 Apple 无关；HomePod、AirPlay 和 Apple Music 是 Apple Inc. 的商标。
