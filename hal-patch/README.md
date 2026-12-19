# 音画同步模块（实验性）

投放有约 0.7 秒延迟，但系统的内录通道（r_submix）不会把它告诉播放器。这个 KernelSU 模块让它在 44.1 kHz 时多报 670 毫秒，读取系统时间戳的播放器就会相应推迟画面。

> **会替换系统音频库，有失声或无法开机的风险。** 请先准备好救砖手段。

## 支持的系统

只支持 sha256 为 `module/stock.sha256` 的 `/vendor/lib64/libaudioserviceexampleimpl.so`，来自 Nothing Phone (3) 的 Nothing OS 5.0。补丁地址是写死的，其他版本需要重新分析；安装时会核对，不符就中止，不改动系统。

## 安装

1. 从 [Releases](https://github.com/kev1nweng/HomePodLink/releases) 下载 `HomePodLink-AVSync-<版本>.zip`。
2. 在 KernelSU 中安装，然后重启。其他 root 方案未测试。

安装包里只有补丁，不含厂商文件：安装时会复制手机上的原库，打上补丁并核对结果，开机时再挂载到原位置。系统分区不会被改写。

## 保护措施

- 系统库哈希不符时不挂载，例如系统更新后。
- 上次带补丁启动没有完成时，自动停用。
- 音频服务没有正常启动，或 10 分钟内重启 3 次时，换回原库并停用。
- 手动停用：`touch /data/adb/homepodlink_avsync/disable` 后重启；重新安装模块会解除停用。日志在同目录的 `log`。

## 自己构建

需要 `clang` 和 `python3`。延迟不同时可以改毫秒数：

```sh
./build.sh [毫秒，默认 670]
```

- `cave.s`：补丁代码。`patch.py`：生成补丁表。`module/customize.sh`：在手机上写入补丁。
- `Lag.java`：用 `app_process` 运行，读取播放器看到的延迟。实测原始为 45 毫秒，补丁后为 715 毫秒；外放 165 毫秒，不受影响。
