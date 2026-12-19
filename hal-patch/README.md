# 音画同步模块（实验性）

投放有约 0.7 秒延迟，但系统的内录通道（r_submix）不会把它告诉播放器。这个补丁让它在 44.1 kHz 时多报 670 毫秒，读取系统时间戳的播放器就会相应推迟画面。

> **会修改系统音频库，有失声或无法开机的风险。** 请先准备好救砖手段。

## 支持的系统

只支持 sha256 为 `module/stock.sha256` 的 `/vendor/lib64/libaudioserviceexampleimpl.so`，来自 Nothing Phone (3) 的 Nothing OS 5.0。补丁地址是写死的，其他版本会被脚本和模块拒绝，需要重新分析。

仓库不包含这个库，也请不要分发它或打包好的模块：它是厂商的专有文件。

## 生成和安装

需要 `clang` 和 `python3`。已装过本模块的，要先停用并重启，否则取出的是打过补丁的库。

    adb pull /vendor/lib64/libaudioserviceexampleimpl.so
    ./build.sh libaudioserviceexampleimpl.so [毫秒，默认 670]

在 KernelSU 中安装 `build/homepodlink-avsync.zip` 并重启。其他 root 方案未测试。

## 保护措施

- 系统库哈希不符时不挂载，例如系统更新后。
- 上次带补丁启动没有完成时，自动停用。
- 音频服务没有正常启动，或 10 分钟内重启 3 次时，换回原库并停用。
- 手动停用：`touch /data/adb/homepodlink_avsync/disable` 后重启。日志在同目录的 `log`。

## 其他文件

- `cave.s`：补丁代码。`patch.py`：写入补丁。
- `Lag.java`：用 `app_process` 运行，读取播放器看到的延迟。实测原始为 45 毫秒，补丁后为 715 毫秒；外放 165 毫秒，不受影响。
