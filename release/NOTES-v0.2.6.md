# BandMusic v0.2.6 — 直连传歌（原生模块通道）

interconnect 真机 ping 无 pong 多轮未解，传歌切换到原生桥模块通道：手机直连手环（SPP+密钥认证，与一键安装同会话），经 CanopusConnect 把歌曲分片发给手环常驻蓝牙音频模块，模块直接写入 BandMusic 音乐目录，打开应用即可看到歌曲。不用表盘。

## 下载
- `band-music-phone-0.2.6.apk` — 手机端（SHA256 f5e3e378b2529647d98348c8bc314dd8cc760e99b0d59c663516200682cf3a81）
- `band-music-0.2.5.rpk` — 手环端（已内嵌进手机 App 一键安装；SHA256 3238294de803c6fceb0a4825a2415ab9fd7216a971be286abc9a15eaeb351119）

## 使用
1. 覆盖安装手机 App，点「一键安装到手环」更新手环端与耳机功能组件（新版模块含传歌接收；装完在管理器启用/激活，重启后先点 Run）。
2. 选歌后点「直连传歌（推荐）」。需退出小米运动健康（直连会话互斥），保持手环靠近。
3. 传完打开手环 BandMusic，歌曲直接出现在歌单。

## 实现
- 原生模块新增 CanopusConnect 接收：BEGIN/DATA/END 分片、累积 ack、go-back-N 重传、断点续传、CRC32 校验、落盘+bandmusic-import.json 合并；JS 桥新增 transferState，歌单页自动刷新导入。
- 手机新增 CPC2/connect 客户端：QUERY_DEVICE 协商分片/窗口（大帧 chunk 2016）、窗口流控、3 秒无进展重发。
- interconnect 保留为兜底。协议见 native fork docs/transfer-protocol.md。

## 说明
仅适配固件 3.101.043。真机全链路尚未验证：L2 0x43 帧收发、大帧吞吐、落盘目录真实路径。若失败请反馈手机日志原文。
