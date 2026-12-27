# BandMusic AstroBox 插件（骨架，未打包验证）

在小米穿戴第三方 SDK 申请下来之前，AstroBox 插件是另一条可行的
interconnect 通道：插件运行在 AstroBox 宿主里，借宿主的 interconnect
能力与手环快应用 `com.firefly.bandmusic` 收发同样的 JSON 协议消息
（协议与手机 App 完全一致，手环端无感知）。

## 当前状态

- ✅ `protocol.js`：完整协议实现（crc32、稳定 id、6144 字节分片、base64、
  逐片等 ack、8 秒超时/nack 重发最多 5 次、`begin` 后按 `ack.next`
  断点续传、串行队列）。已用 Node + 内存模拟手环自测通过（分片、整文件
  crc 校验、已完成歌曲的 begin 续传点、query/state）。
- ⚠️ `index.js`：宿主接入骨架。AstroBox V5 文档中已知的锚点：
  接收 interconnect 消息需 `register_interconnect_recv` 权限，入站消息
  以 `interconnect-message` 事件到达。宿主发送 API、事件载荷形状、插件
  生命周期/导出形式、模块加载方式都标注了 `TODO(host)`，需按当前
  AstroBox V5 插件文档逐项核对后填入——这里没有编造宿主 API。
- ⚠️ `manifest.json`：草案。字段命名与必填项需按 V5 文档核对（文件内
  `_comment`/`_todo` 已标注）。
- ❌ **未打包、未在真 AstroBox 里安装验证**，也没有文件选择/队列 UI
  （`index.js` 里列了待办）。

## 待办（接入顺序）

1. 按 AstroBox V5 插件文档核对 `manifest.json` 字段与权限声明
   （除 `register_interconnect_recv` 外是否还需发送/文件相关权限）。
2. 在 `index.js` 的 `createHostTransport` 里接宿主 interconnect 发送
   API（目标包名 `com.firefly.bandmusic`）与 `interconnect-message`
   事件订阅，确认载荷是字符串还是对象。
3. 确认插件入口/生命周期与模块加载方式，调整 `require('./protocol.js')`。
4. 做文件选择（MP3/AAC/M4A）+ 元数据（JS 标签解析或退回文件名）+
   队列/进度/手环已存列表 UI，接到 `BandMusicSender.sendQueue`。
5. 打包并在真机 AstroBox + 手环 10 Pro 上验证 hello/query 与一首歌的
   完整传输、断点续传、删除。

## 文件

```
astrobox-plugin/
├── manifest.json   # 草案（待按 V5 文档核对）
├── protocol.js     # 协议 + 分片发送器（完整，已自测）
├── index.js        # 宿主接入骨架（TODO(host) 待填）
└── README.md
```
