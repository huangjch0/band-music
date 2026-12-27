# 原生桥设计：canopus.btaudio JS Feature

目标：BandMusic 快应用内直接扫描/配对/连接蓝牙耳机，不再跳模块自带「耳机」应用。

## 背景（已核实来源）

- 官方快应用蓝牙 API 只有 BLE GATT，无经典蓝牙 A2DP 配对接口。
- `Searchstars/Canopus-Module-BluetoothAudio`（AGPL-3.0）在固件 L2CAP 栈上重建
  A2DP+AVDTP，自带原生「耳机」应用做扫描/配对/连接，给播放器原生字符设备
  `/dev/canopus_audio`（写 MP3 流、ioctl 控制、read 收 AVRCP 按键），无 JS Feature。
  支持手环 10 Pro 固件 3.101.036 / 3.101.043。扫描/配对/连接逻辑在
  `crates/bluetooth-audio-core`（discovery/controller/peer 等）与
  `crates/bluetooth-audio-device`（原生 UI 与 target 后端）。
- Canopus 框架本体已开源：`AstralSightStudios/Canopus` 含 `sdk/`（C/Rust）、
  `templates/`、`targets/`（含 xiaomi-band-10-pro-3.101.043 target pack 与符号表）、
  CLI（`canopus new/build/package`，crates.io `canopus-cli`）。BluetoothAudio 的
  Cargo 依赖已指向同级公开 Canopus 仓库的 `sdk/rust/*`，其 README 中「框架暂不开源、
  仅向 AstroBox 核心开发人员开放」的说法已过时。
- 快应用原生 Feature 注册有统一服务：Canopus ADR-CAN-014
  `CANOPUS_SVC_QUICKAPP` / `ctx->quickapp->register_feature`，目前仅 3.101.043
  实现（Mirage 模拟器验证，无真机验证）。`leset0ng/astrolink` 是现成示例：
  常驻原生模块注册 `canopus.astrolink` Feature，快应用 manifest 声明后用
  `$app_require$("@app-module/canopus.astrolink")` 加载。

## 方案

Fork BluetoothAudio（AGPL-3.0，fork 必须同协议开源；BandMusic 仓库目前无许可证，
引入 fork 代码前需决定仓库整体改 AGPL-3.0，或只把桥模块单独建仓 AGPL 开源、
BandMusic 应用侧仅按本文协议调用——后者不复制其代码，推荐）。

在 fork 中新增 QuickJS Feature 桥（参考 astrolink 的 `src/qjs/` 结构）：

- Feature 名：`canopus.btaudio`，常驻模块经 `ctx->quickapp->register_feature` 注册。
- JS API（与 `band/src/utils/headset.js` 已实现的应用侧封装对齐）：
  - `getState(null, {success, fail})`
  - `startScan(null, {success, fail})` / `stopScan(...)`
  - `connect({address}, {success, fail})`（未配对先配对再连接）
  - `reconnectLast(null, {success, fail})`
  - `disconnect(null, {success, fail})`
  - `onStateChange = function(snapshot)` 事件回调
  - snapshot: `{status, devices:[{address,name,rssi,bonded}],
    connectedName, connectedAddress, lastName, error}`
    status ∈ idle|scanning|pairing|connecting|connected|error
- 桥内部直接调用 core 的 discovery/controller 状态机，与原生「耳机」应用共用
  同一状态（避免两处状态不一致）；原生应用可保留作兜底。
- 音频路径：桥同时暴露播放控制转发到 `/dev/canopus_audio` 逻辑
  （或应用侧确认 `@system.audio` 是否经模块输出——真机验证项，未定）。

## 应用侧已完成（v0.2.0）

- `band/src/utils/headset.js`：Feature 加载（try/catch 懒加载）、状态订阅、
  scan/connect/reconnect/disconnect 封装，模块缺失时 `available:false` 降级。
- `band/src/manifest.json`：声明 `canopus.btaudio` Feature。
- 耳机页真 UI：状态行、搜索/停止、设备列表点按连接、连接上次耳机、断开；
  模块缺失时显示安装引导。

## 待办（需构建第三方代码）

1. Fork BluetoothAudio 并实现上述 qjs 桥（Rust，thumbv8m.main-none-eabi，
   nightly 工具链 + clang/lld）。
2. `canopus build --target xiaomi-band-10-pro-3.101.043` + `canopus package`
   产出 `.canopus` 模块，经 AstroBox/Canopus 管理器安装激活。
3. 真机联调：扫描列表、配对、连接、断开、重连、播放出声、AVRCP 按键。
4. ADR-CAN-014 的 Feature 注册仅模拟器验证过，真机行为是主要风险；
   备选是 astrolink 旧式自接管 vtable hook（与统一服务互斥，二选一）。
