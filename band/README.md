# BandMusic 手环端（小米手环 10 Pro / Vela JS 快应用）

包名 `com.firefly.bandmusic`，屏幕设计宽 336（336×480），深色大字号单页多视图
（歌单 / 播放器 / 接收进度横幅 / 删除确认）。

> `deviceTypeList` 只写 `watch`：官方 manifest 文档说明可选值为
> watch/tv/car/phone 且目前仅支持 watch，手环与手表统一用 `watch`。

## 构建

```bash
export TMPDIR=~/workspace/tmp
npm install aiot-toolkit@2.0.5
npx aiot build     # debug 签名，产物 dist/*.rpk
npx aiot release   # 正式签名（sign/release），产物 dist/*.rpk
```

签名文件在 `sign/debug` 与 `sign/release`（private.pem / certificate.pem），
不要改动。按官方 interconnect 文档，手环快应用与手机 Android 应用的包名和
签名必须一致，手机端需用同一套签名。

## 结构

- `src/manifest.json` — features: system.audio / system.file /
  system.interconnect / system.prompt；`config.designWidth: 336`；
  `config.background.features: ["system.audio"]`（后台播放）。
  未用到 system.router / system.storage，故未声明（单页多视图切换，
  设置不持久化）。
- `src/app.ux` — onCreate 初始化 player + interconnect 监听（后台保活，
  按官方后台运行文档建议放在 app.ux 而非页面）。
- `src/pages/index/index.ux` — 歌单、播放器、接收进度、删除确认 UI。
- `src/utils/player.js` — @system.audio 单例：播放/暂停/上下首/音量/
  ±15 秒、顺序/列表循环/单曲循环/随机、ended 自动切歌、进度轮询、
  onplay/onpause 同步（蓝牙耳机按键触发）。
- `src/utils/transfer.js` — interconnect 接收协议单例（见下）。
- `src/utils/library.js` — index.json 读写、文件 API 封装、目录创建。
- `src/utils/codec.js` — 手写 CRC32（增量）与 base64 解码（不依赖 atob）。
- `src/Common/logo.png` — 192×192 图标。

## 存储布局（internal://files/music/）

- `index.json` — `[{id,title,artist,album,file,size,durationMs,ext}]`
- `<id>.<ext>` — 完整歌曲
- `<id>.<ext>.part` — 接收中的临时文件（断点续传）
- `<id>.meta.json` — begin 元数据（size/crc32/ext/chunkSize 等）

## 传输协议（JSON 字符串，app="bandmusic"，v=1）

手机 → 手环：`hello` / `query{reqId}` /
`begin{id,title,artist,album,ext,size,chunks,chunkSize,crc32,durationMs}` /
`chunk{id,seq,data(base64),crc(本片 crc32)}` / `end{id}` / `abort{id}` /
`delete{id}`

手环 → 手机：`hello_ack{songs:[{id,title,size}],usedBytes}` /
`state{reqId,songs,usedBytes}` / `ack{id,next}` / `done{id,ok,error?}` /
`nack{id,seq,error}`

规则：chunk 原始 6144 字节；逐片校验 crc32 后 append 写入 `.part` 并回
`ack{next:seq+1}`；重复片重发 ack（幂等）；乱序/坏 crc 回 nack。
begin 时若已有 meta 与本次一致（size+整文件 crc32+ext+chunkSize）且
`.part` 长度按 chunk 对齐，回 `ack{next:已收片数}` 断点续传，否则清掉
重来。end 时分段 readArrayBuffer 流式校验总大小+整文件 crc32，通过后
move 成正式文件、更新 index.json、回 `done ok:true`；失败回
`done ok:false` 并保留 `.part` 供续传。abort 保留 `.part`；delete 删
文件+索引并回 state（正在播放该曲时先停播）。

## 真机待验证点（Band 10 Pro）

1. `file.mkdir({uri:'internal://files/music', recursive:true})` 是否可用；
   已做兜底：首次写入失败时重试并写占位文件 `.keep` 建目录。
2. `internal://files/music/<file>` 作为 audio.src 是否可播；支持的格式
   （mp3/m4a/aac/flac/opus 等以固件为准）。
3. interconnect 单条消息长度上限：6144 字节原始数据 base64 后约 8.2KB
   JSON，确认不超限；手机端与手环端包名/签名一致性。
4. audio.loop=true 时是否还会触发 onended（已做 ended 手动重播兜底）。
5. 后台保活：退到后台/熄屏后播放与 ended 切歌是否持续；接收传输时
   若未在播放，应用退后台可能被系统停止（后台特性只声明了 audio）。
6. 蓝牙耳机按键触发的 onplay/onpause 是否如文档所述同步到应用；
   音量 audio.volume 是否映射到耳机音量。
7. list 组件滚动、longpress、点击冒泡（删除按钮已做防误触抑制）、
   动态 style 宽度（进度条）与 rgba 遮罩在真机的表现。
8. file.move 覆盖行为（已先 delete 目标再 move）、readArrayBuffer
   分段读取大文件、writeArrayBuffer append 的可靠性与速度。
9. app.ux 与页面是否共享同一 JS 模块实例（已做 init 幂等+页面
   onShow 重新绑定，两种情况都应工作）。
