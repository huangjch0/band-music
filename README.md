# BandMusic — 小米手环 10 Pro 独立音乐播放

在小米手环 10 Pro 上独立播放本地音乐：歌曲传到手环后，脱离手机、连接蓝牙耳机即可播放，支持后台播放（按表冠回表盘有系统媒体卡片）。

两个应用，同一包名 `com.firefly.bandmusic`、同一签名（interconnect 通信的官方前提）：

| 文件 | 平台 | 说明 |
|---|---|---|
| `band-music-0.1.1.rpk` | 手环（Vela JS 快应用） | 歌单、播放、后台播放、接收传输 |
| `band-music-phone-0.1.0.apk` | 手机（Android） | 选歌、分片传输到手环 |

## 功能

**手环端**：歌单列表（标题/歌手/专辑/大小/时长）、点击播放、删除歌曲、总占用显示；播放页进度、上一首/下一首、±15 秒、音量；顺序 / 列表循环 / 单曲循环 / 随机四种模式，播完自动切歌；后台播放声明 + 媒体元数据；蓝牙耳机按键 play/pause 同步界面；分片接收（逐片 CRC32 校验、ack、断点续传）、接收进度显示。

**手机端**：SAF 多选音乐、读取元数据与码率、传输队列与进度、失败重试、断点续传、手环已存歌曲与已用空间查询、从手环删除；内置「模拟手环」模式可完整自测传输协议。

## 安装

- **手环 .rpk**：用 minstall、AstroBox 等工具蓝牙安装到手环（包名 `com.firefly.bandmusic`）；或小米运动健康 Debug → 第三方应用安装。
- **手机 .apk**：直接安装（Android 8.0+）。

## 使用与重要限制

1. **蓝牙耳机（需 Canopus 蓝牙音频模块）**：手环 10 Pro 系统本身不支持连接蓝牙耳机（无配对入口，Vela 快应用也只有 BLE API、无经典蓝牙 A2DP 接口）。社区 Canopus 模块 [Searchstars/Canopus-Module-BluetoothAudio](https://github.com/Searchstars/Canopus-Module-BluetoothAudio)（AGPL-3.0）在固件 L2CAP 栈上重建 A2DP，支持手环 10 Pro 固件 `3.101.036`（trusted）与 `3.101.043`（可构建，device gate pending）。使用：手机 AstroBox 安装 Canopus 管理器并激活 → 安装「蓝牙音频扩展」模块 → 重启手环后重新激活 Canopus（内核模块重启失效，每次重启都要重新激活）→ 打开手环桌面新增的「耳机」应用，耳机进配对模式搜索连接 → 回到本应用播放；以后点「连接上次耳机」重连。耳机连接由模块的「耳机」应用管理，本应用内有引导页，但快应用无法直接扫描耳机或读取连接状态。模块给第三方播放器的是原生 C ABI（`/dev/canopus_audio` 写 MP3 流），JS 快应用无法调用；本应用 `@system.audio` 播放是否经模块输出到耳机**需真机验证**，若不通则需原生播放器模块（如 Lyra Player）承接播放。固件级模块有风险：版本必须精确匹配，升级固件前先确认模块适配。
2. **手机→手环走官方通道**：手机端已集成小米穿戴第三方 SDK（`xms-wearable-lib 1.4`，官方 interconnect 文档附录的 demo 包公开下载，无需申请），经小米运动健康把消息转发到手环快应用。使用步骤：手机安装小米运动健康并绑定手环 → 手环安装并打开 BandMusic → 手机打开本 App，点「连接手环」，在弹窗中授予设备管理/通知权限 → 选歌传输。两端同包名 `com.firefly.bandmusic`、同签名是官方前提，已满足。另附 `astrobox-plugin/` 骨架作为备用通道（宿主接入待完成）；「模拟手环」模式可离线自测协议。
3. **格式**：直传 MP3 / AAC / M4A；FLAC/WAV 等需先在电脑转成 MP3/M4A（转码功能为占位，未实现）。建议 96–128 kbps：一首 4 分钟歌约 3–4 MB，手环可用空间有限，请按容量估算控制曲目数。
4. **传输时保持手环应用在前台**：后台特性只声明了音频播放，未播放时退后台接收可能被系统停止。

## 源码结构

- `band/` — 手环端 Vela 快应用（aiot-toolkit 2.0.5，`npm run release` 打包；签名 pem 放在 `band/sign/`，不入库）
- `phone/` — 手机端 Android（Java，Gradle 8.14.3 + AGP 8.11.0，集成小米穿戴 SDK 1.4；构建见 `phone/README.md`，SDK aar 放置见 `phone/app/libs/README.md`）
- `astrobox-plugin/` — AstroBox 插件骨架（协议实现已自测，宿主接入待完成）

签名：手机 apk 与手环 rpk 使用同一证书（SHA-256 指纹 `E7:64:18:DC:92:BD:F3:59:33:47:E1:BB:8C:71:1F:06:3F:9D:0F:AE:B7:06:56:D1:3E:E6:7F:62:9D:31:8B:37`）。自行构建需自备 keystore 并把 pem 放入 `band/sign/release|debug/`。

## 需真机验证清单

- [ ] rpk 在手环 10 Pro 固件上的安装与启动
- [ ] `internal://files/music/` 目录创建、写入与 audio.src 可播性、固件支持的音频格式
- [ ] 后台/熄屏播放保活、媒体卡片、播完自动切歌
- [ ] Canopus 蓝牙音频模块在固件 3.101.043 上安装/激活、「耳机」应用配对连接耳机
- [ ] 本应用 @system.audio 播放是否经模块输出到耳机（若否，需原生播放器模块）
- [ ] 蓝牙耳机按键 play/pause 同步、音量映射
- [ ] interconnect 单消息长度上限（当前分片 base64 后约 8.2 KB/条）与传输速度
- [ ] 官方 SDK 通道端到端传输：授权弹窗、sendMessage 分片、ack 回程、断点续传、传输速度
- [ ] 长列表滚动、长按删除等触控表现

## 协议

JSON 字符串消息，`app:"bandmusic", v:1`。手机→手环：`hello/query/begin/chunk/end/abort/delete`；手环→手机：`hello_ack/state/ack/done/nack`。分片原始 6144 字节 base64，逐片 CRC32 + ack，整文件 CRC32 校验，`.part` + meta 实现断点续传。详见 `band/README.md`。
