# 无 AstroBox 一键安装方案（调研）

目标：手机端 BandMusic App 全程绕开 AstroBox，完成
「装 Canopus 框架安装器表盘 → 点 Run → 装蓝牙音频模块安装器表盘 → 启用模块 →
装 BandMusic rpk → 应用内耳机扫描连接」。

本文只调研 + 给可执行方案，不含代码改动。协议细节均注明来源文件，未核实处明确标注。

## 结论先行

**可行，且不需要实现 Canopus 主机端协议（CPC2/L2）。** 关键事实：

1. minstall 已在真机验证「经典蓝牙 SPP + AuthKey 认证 + WearPacket/MASS 上传」
   直装表盘 `.bin`/`.face` 与快应用 `.rpk`，且有 Android 实现可参照
   （`minstall/README.md`、`minstall/src-tauri/src/protocol/`、
   `minstall/src-tauri/gen/android/.../BleRfcomm.kt`、`AuthkeyReader.kt`）。
   把这套协议移植进 BandMusic 手机端，即可自己下发两个安装器表盘和 rpk。
2. Canopus 框架安装器与蓝牙音频模块安装器都是普通 Lua 表盘
   （`native/Canopus/watchfaces/canopus-installer-prod/xiaomi-band-10-pro/`、
   `native/Canopus-Module-BluetoothAudio/watchfaces/bluetooth-audio-prod/xiaomi-band-10-pro/`），
   打包成小米表盘 `.bin` 后与普通表盘无区别，minstall 协议可直接装。
3. 模块安装器表盘**打开即自动安装**（无按钮，见下 §3），框架安装器需用户点一次 Run，
   模块装完默认禁用、需在手环 Canopus 管理器里启用/立即激活。这些手环点按无法由手机端代劳，
   但都可做成手机端分步引导 + 状态确认的「一键流程」。

主要卡点（详见 §5）：

- **打包工具不在本机工作区**：表盘打包用 Facetory 的 `package_lua_watchface`
  （外部仓库，需拉取构建，版本须含 Lua 布局修复 commit `d8e1741`），或官方 GUI 表盘工具。
- **安装器 `.bin` 资源尚未构建**：两个安装器目录当前只有 `main.lua`，
  Supervisor/模块载荷 `.bin` 被 gitignore，需先跑各自构建脚本生成。
- **应用内耳机扫描依赖 JS 桥模块**：原版 BluetoothAudio 无 `canopus.btaudio` Feature，
  带桥 fork 尚未构建（`docs/native-bridge.md` 待办）。在此之前耳机连接只能用模块自带
  原生「耳机」应用，BandMusic 耳机页会降级显示引导。
- **开机自启（固化启动）目前只能经 AstroBox 确认**（ADR-CAN-012）；绕开 AstroBox 的代价是
  每次重启手环后用户需打开框架安装器表盘点一次 Run。可接受，但要在 UX 上说清。

注：任务描述说手机端是 Kotlin，实际 `phone/` 是 **Java**（单 Activity 程序化 UI，
无 AndroidX，见 `phone/README.md`）。下文按 Java 移植设计；若决定引入 Kotlin 亦可，
协议层与语言无关。

---

## 1. minstall 协议：如何经蓝牙下发，哪些可移植

来源：`minstall/src-tauri/src/protocol/{consts,encoding,auth,watchface,quickapp,install_file}.rs`，
注释标明数值来自其 `docs/protocol-notes.md` 真机验证（该文件不在当前工作区副本中，
以代码与 README 为准）。

### 1.1 传输层：经典蓝牙 SPP，非 BLE

- Band 10 Pro V2 协议走经典蓝牙 SPP（RFCOMM ch5），标准 SPP UUID
  `00001101-0000-1000-8000-00805f9b34fb`（`protocol/consts.rs`）。
  注意固件 SDP 同时报小米自有通道 6 与标准 SPP 5，必须走 5，走 6 认证阶段会被断链
  （`native/Canopus/docs/progress.md` 模拟器记录；minstall 用 SPP UUID 建连，真机已验证）。
- Android 建连就是公开 API：`device.createRfcommSocketToServiceRecord(SPP_UUID)` 后
  `socket.connect()`，用 `socket.inputStream/outputStream` 读写即可
  （`BleRfcomm.kt:openSocket`）。minstall 之所以反射取 fd，是因为它的协议层在 Rust 里；
  BandMusic 协议层写 Java 时**不需要 fd 反射**，直接用流，更简单也更稳。
- 占用冲突：小米运动健康占用 RFCOMM 时连接会失败。minstall 的对策是反射 `removeBond`
  解除配对顶掉占用方再重新配对（`BleRfcomm.kt:tryConnect`）——有副作用
  （系统配对被解除、需用户确认重新配对），BandMusic 里应先提示用户退出官方 App，
  把「顶掉」做成需用户确认的兜底动作，不要默认自动执行。
- V2 帧格式：`preamble A5 A5 | type(低 nibble) | seq u8 | payload_len u16LE |
  crc16 u16LE | payload`，CRC 为 CRC-16/ARC（`protocol/encoding.rs`）。
  type：1=ACK、2=SESSION_CONFIG、3=DATA。DATA payload 首字节低 nibble 为 channel
  （1=PROTOBUF、2=DATA/MASS 明文、5=ACTIVITY），次字节 opCode（1=明文、2=加密）。
  收到 DATA 帧必须回 ACK（同 seq）；字节流需累积器切帧 + 非法前缀重同步
  （`V2Accumulator`，含「保留非 ACK 帧给后续等待」的 requeue 细节，移植时照抄语义）。

### 1.2 认证：AuthKey 握手

来源 `protocol/auth.rs` + `encoding.rs` 认证算法段。流程：

1. 发 V1 Hello 固定帧（11 字节，`consts.rs:V1_HELLO`）；
2. 发 SESSION_CONFIG（START_SESSION，seq=0，TLV 参数照抄 `build_session_config`），
   等 SESSION_CONFIG 应答（payload[0]=2）；
3. 发 PhoneNonce（明文 PROTOBUF，seq=0）：`Command{type=1, subtype=26, auth{phoneNonce=30}}`；
4. 等 WatchNonce（type=1, subtype=26，含 watchNonce + HMAC），用 AuthKey 派生会话：
   `intermediate = HMAC-SHA256(key=phoneNonce||watchNonce, msg=authkey)`，
   再以 `"miwear-auth"` + counter 做 HKDF 式扩展得 64B：
   decKey[0..16]、encKey[16..32]、decNonce[32..36]、encNonce[36..40]；
   用 decKey 验证 watch HMAC（`HMAC(decKey, watchNonce||phoneNonce)`），
   失败即 AuthKey 不对；
5. 发 AuthStep3（明文，seq=1，subtype=27）：`encryptedNonces = HMAC(encKey,
   phoneNonce||watchNonce)`，`encryptedDeviceInfo = AES-128-CCM(encKey,
   nonce=encNonce4||0*4||counter u32LE, macBits=32)` 加密的 AuthDeviceInfo
   （字段照抄 `encode_auth_device_info`，phoneName/region 用本机值即可）；
6. 等 subtype=27 或 5 即认证完成；之后 seq 从 2 起递增（u8 回绕）。
   认证后的 PROTOBUF 通道用 AES-128-CTR 加密，**key 同时作 IV**（legacy quirk，
   `encrypt_v2/decrypt_v2`，收发各用 encKey/decKey）。

AuthKey 本身：32 位 hex（16 字节），与手环绑定状态关联。获取方式
（`minstall/README.md` + `AuthkeyReader.kt`，真机验证）：

- 前提：手环已用小米运动健康绑定（未绑定认证返回 NO_BOUND，`consts.rs` 错误码 4）；
  重新绑定后 AuthKey 变化，需重新提取。
- 官方 App 导出日志：我的 → 关于 → 连点 App 图标导出，日志 zip 在
  `Download/wearablelog/`，取 `XiaomiFit.main.log` 等日志中**最后一次**出现的
  `"encryptKey": "32hex"`（与 `"token"` 同值；`"authKey"` 恒为 null 勿用）。
- minstall Android 自动读：剪贴板 32-hex，或扫描上述目录（需
  `MANAGE_EXTERNAL_STORAGE`「所有文件访问」权限）；保存用 Android Keystore
  AES-GCM 加密存 SharedPreferences。

对 BandMusic 的取舍：这是全流程唯一「不优雅」的输入。建议三档：
① Keystore 已存 → 直接用；② 用户粘贴/剪贴板检测（需用户先按引导导出并复制）；
③ 可选的日志自动扫描（重权限，单独开关并说明用途）。首次引导页把导出步骤图文写清。
AuthKey 是敏感凭据：只存 Keystore 加密存储，不进日志、不上传。

### 1.3 表盘安装（WearPacket + MASS）

来源 `protocol/watchface.rs:push` + `encoding.rs` WearPacket 段。认证后：

1. 解析表盘 bin：头部 magic `5A A5`，表盘 ID 在 offset `0x28` 起 null 结尾 ASCII，
   须为纯数字（1–32 位）；名称 offset `0x68`（或 i18n 表）。ID 可改写头部
   （`replace_watchface_id`），minstall 前端允许用户编辑 ID 后再装。
2. 发加密 WearPacket `WatchFace PREPARE_INSTALL`（type=4, id=4，
   prepare_info{id, size, version_code=65536}），等 prepare_status=0；
3. 发加密 WearPacket `Mass PREPARE`（type=22, id=0，**payload oneof 字段号 24**，
   prepare_request{data_type=16, data_id=MD5(文件), data_length}），
   等 prepare_status=0，取设备返回的 `expected_slice_length`（真机 12288）；
4. MASS 分片上传（明文 channel=2, op=1）：待传流 =
   `[0x00, data_type=16, MD5 16B, len u32LE, 文件字节, CRC32 u32LE]`，
   按 `slice_length-6` 切片，每片帧 payload = `[2, 1, total u16LE, cur u16LE(从1起), fragment]`。
   批量窗口默认 18 片一批，**逐批等最后一片的 ACK** 才发下一批（不等会丢数据损坏表盘；
   真机约 18KB/s 量级，2.4MB 表盘 BATCH=2 时 140s、BATCH=18 约 30s，`consts.rs` 注释）。
   安装器表盘约 317KB（`native/Canopus/docs/progress.md` 记录的资源包大小），
   预计十几秒量级（估算，需真机实测）。
5. 等 InstallResult（type=4, id=5，code 2=SUCCESS / 3=INSTALL_USED）：
   手环经常不推，只短等 10s；未收到则查已装表盘列表
   （`GET_INSTALLED_LIST` type=4, id=0，响应解析见 `parse_watchface_list`）
   兜底确认；仍未见则报「已传输，请在手环确认」，不阻塞流程。

注意：minstall **没有实现「设为当前表盘」**（代码中无 setWatchface）。
AstroBox 桥有该操作（`progress.md` 模拟器记录 `setWatchface` 成功），
说明协议上存在，但字段细节不在本工作区。方案上先按「用户在手环上手动切换到
安装器表盘」设计；若后续从 AstroBox-NG-Module-Core 开源协议核实 setWatchface
帧格式，可再自动化这一步（列为可选增强，不要臆造字段）。

### 1.4 rpk 快应用安装

来源 `protocol/quickapp.rs:push`。与表盘同构，差异：

- 先按内容识别文件（`install_file.rs`）：magic `5A A5` → 表盘；否则按 ZIP 解析
  `manifest.json`（package/name/versionName/versionCode/deviceTypeList 含 "watch"）→ rpk。
- PREPARE：WearPacket type=20（THIRDPARTY_APP）, id=1，payload 字段 22，
  install{package, version_code=114514（AstroBox 同款非零标记，非 manifest 的
  versionCode）, package_size}；
- Mass PREPARE 与分片同表盘，但 data_type=64；
- 结果：type=20, id=2，code=0 为成功；未收到则查已装快应用列表
  （type=20, id=0，解析见 `parse_quick_app_packages`）兜底。

BandMusic rpk 包名 `com.firefly.bandmusic`（`band/src/manifest.json`），
现成产物 `release/band-music-0.2.0.rpk`（约 26KB），上传很快。

### 1.5 移植到手机端（Java）的清单

协议层是纯字节逻辑、无平台依赖，逐文件对应移植即可：

| minstall 源 | BandMusic 新增（建议包 `com.firefly.bandmusic.install`） | 说明 |
|---|---|---|
| `protocol/consts.rs` | `WearConsts.java` | 常量照抄，注明来源 |
| `protocol/encoding.rs` | `WearEncoding.java` | V2 帧/累积器、protobuf varint 手写编解码、CRC16、HMAC、AES-CTR、AES-CCM、WearPacket/Command 编码与解析 |
| `protocol/auth.rs` | `WearAuth.java` | 握手状态机，返回 Session{encKey,decKey,encNonce,seq} |
| `protocol/watchface.rs` | `WatchfaceInstaller.java` | ID 解析/改写、MASS 分片、push、列表查询（MD5/CRC32 用 `MessageDigest`/`java.util.zip.CRC32`） |
| `protocol/quickapp.rs` + `install_file.rs` | `QuickAppInstaller.java` | manifest 解析用 `org.json` + `java.util.zip.ZipFile` |
| `BleRfcomm.kt`（连接部分） | `SppConnection.java` | `createRfcommSocketToServiceRecord` + 流读写线程 + 写锁；不需要 fd 反射 |
| `AuthkeyReader.kt` | `AuthkeyStore.java` | 剪贴板/日志扫描/Keystore 保存，逻辑可近乎直译 |

加密原语在 Java/Android 的对应：HMAC-SHA256 → `Mac.getInstance("HmacSHA256")`；
AES-128-CTR → `Cipher.getInstance("AES/CTR/NoPadding")`，IV=key；
AES-128-CCM（仅 AuthStep3 用一次，tag 4B）→ Android 上 `AES/CCM/NoPadding`
的可用性需在目标机型实测，**不要假设**；稳妥做法是基于 `AES/ECB/NoPadding`
手写 CCM（约 80 行，含 golden 向量测试），避免引入 BouncyCastle 依赖。
`encoding.rs` 测试里有现成 golden 字节（session payload、PhoneNonce/WatchNonce/
AuthStep3 命令、DeviceInfo、CCM/CTR 输出、CRC 向量），移植时把它们做成
单元测试逐项对齐，这是防协议抄错的关键。

权限：`phone/app/src/main/AndroidManifest.xml` 当前无任何权限。需新增
`BLUETOOTH_CONNECT`（Android 12+ 运行时权限）、`BLUETOOTH_SCAN`（扫描选设备；
若让用户从已配对列表选，可不扫描）、旧版 `BLUETOOTH`/`BLUETOOTH_ADMIN`
（maxSdk 30）；日志扫描档才需 `MANAGE_EXTERNAL_STORAGE`。设备选择优先列已配对
设备（手环必然已与官方 App 配对过），免扫描、少权限。

与现有通道的关系：手机端现有传歌走小米穿戴 SDK interconnect（经小米运动健康转发，
`XiaomiWearTransport.java`）。安装通道是独立的 SPP 直连，两者不要同时占用：
安装流程期间提示退出/暂停官方 App，装完恢复传歌通道。包名/签名不变，
interconnect 前提（同包名同签名）不受影响。

---

## 2. 表盘包格式：安装器目录如何打包，minstall 能否直接装

### 2.1 两个安装器的源目录与载荷

**框架安装器** `native/Canopus/watchfaces/canopus-installer-prod/xiaomi-band-10-pro/`
（336×480、LVGL v9）：当前只有 `main.lua`（由 `scripts/build_band10_pro_installer.py`
从 `src/main.lua` + `common/installer_ui.lua` 生成）与 README。
打包需要的根目录文件（`native/Canopus/scripts/emu/ui_pages.py:package_installer` 给出确切清单）：

```
main.lua
manager_icon.bin
canopus_i18n.bin
status_idle.bin / status_ok.bin / status_warn.bin / status_err.bin
canopus_supervisor-xiaomi-band-10-pro-<固件版本>.bin   （可多版本并存）
canopus_boot-xiaomi-band-10-pro-<固件版本>.bin         （若存在）
preview.png                                            （打包时补）
```

`.bin` 资源被 gitignore、fresh checkout 没有（`canopus-installer-prod/README.md`）。
生成方式：`CANOPUS_TARGET=xiaomi-band-10-pro-3.101.043 bash scripts/build_canopus_supervisor.sh`
（每个固件版本各跑一次，产物按完整 target ID 拷入该目录；UI 资源由
`build_band10_pro_installer.py` 的 `write_assets` 生成）。
表盘打开时读 `ro.build.version` 选对应 Supervisor 资源，无匹配版本只显示
「Firmware version not supported」、不出现按钮——所以打包时应把目标固件
（.036 与 .043）都打进去，或按用户固件分发对应包。

**模块安装器** `native/Canopus-Module-BluetoothAudio/watchfaces/bluetooth-audio-prod/xiaomi-band-10-pro/`：
当前只有生成的 `main.lua`。构建：
`scripts/build-install-watchface-prod.sh xiaomi-band-10-pro`
（内部：cargo fmt/test → 每 target `build-install-payload.sh` →
Canopus `scripts/build_module_installer_prod.py` 生成目录 → luac 校验）。
产物目录根部应含 `main.lua` + 全部 `.bin`：`bluetooth-audio-<target>.bin`（模块 ELF）、
`bluetooth-audio-<target>.cmi.bin`（256B CMI1 签名收据）、`appicon_headphones.bin`
（文件名见该目录 `main.lua` 的 CONFIG 与 install() 读取逻辑）；
`docs/`、`build/` 不参与打包（`bluetooth-audio-prod/docs/README.md`、
`native/Canopus/docs/module-installer-io.md`）。
模块 ELF 上限 262144B（main.lua CONFIG.max_size），两固件版本同包时表盘约 0.5MB+。

### 2.2 打包成可安装表盘文件

工具链（已核实来源 `native/Canopus/docs/mirage-emulator.md`、
`scripts/emu/emu_config.py`、`scripts/emu/ui_pages.py`）：

- **Facetory** 仓库的 Rust 示例 `package_lua_watchface`：
  `cargo build --example package_lua_watchface` 后
  `package_lua_watchface <源目录: main.lua + .bin + preview.png> --name N
  --package-id <12位> --width 336 --height 480 -o out.bin`。
  必须用含 Lua 布局修复的版本（commit `d8e1741` 起，旧版只把 main.lua 当 File
  资源塞入、Lua 界面不出现）；没有 preview.png 会警告「可能无法选中」。
  模拟器脚本里框架安装器用的 `--name Canopus --package-id 000000000031`。
  Facetory 不在本工作区，需另行拉取（其仓库地址未在本地文档中给出，
  需向 Canopus 上游确认；本地文档只给了作者机器路径与 `FACETORY_PACKAGER` 环境变量约定）。
- 备选：官方 GUI「小米表盘工具.app」（`mirage-emulator.md` 提及作者日常用它打包
  Lua 表盘），适合一次性手工打包，不适合进 CI。

产物是标准小米表盘 `.bin`（magic `5A A5`、头部含数字 ID），不是 `.face` 容器问题：
minstall 对 `.bin`/`.face` 一视同仁、按内容识别（`install_file.rs`）。
**签名/ID 要求**：本地证据未见表盘包签名校验——minstall 可任意改写头部 ID 后安装
（`replace_watchface_id` + 前端可编辑 ID），ID 只要是 1–32 位数字。
打包时 `--package-id` 建议给两个安装器分配**固定且互不相同**的 12 位数字 ID
（框架可沿用脚本里的 `000000000031`，模块另取一个），避免与用户已有表盘 ID
冲突导致覆盖；安装前可用 `GET_INSTALLED_LIST` 检查冲突，冲突时改写头部 ID 再装
（改写后 PREPARE 用的 ID 必须与头部一致，minstall 流程天然如此）。
此结论需真机最终确认（见 §5 清单）。

**minstall 能否直接装**：能。打包产物就是它日常安装的表盘 bin；
BandMusic 手机端移植的也是同一协议。换言之，验证路径可以先行：
手工打包两个安装器 `.bin` → 用现有 minstall Android 版装到真机 → 点 Run /
切到模块表盘 → 管理器启用 → 全程不碰 AstroBox，先证明链路，再把协议移植进 BandMusic。

### 2.3 产物如何进手机 App

把三个待装文件作为 assets 打进 APK：框架安装器 `.bin`、模块安装器 `.bin`、
BandMusic `.rpk`（或 rpk 随版本更新单独下发，但离线一键应内置）。
注意许可证：Canopus 框架与安装器为 AGPL-3.0（模块豁免不覆盖 Supervisor/安装器，
见 `native/Canopus/README.md`），BluetoothAudio 为 AGPL-3.0；
把其构建产物随 BandMusic 分发前需处理许可证合规（附源码/声明），
与 `docs/native-bridge.md` 里 fork 桥模块的 AGPL 决策一并定。

---

## 3. 手机端「一键安装」流程设计

设计原则：手机端做状态机分步引导，每步「自动传输 → 提示手环点按 → 手机确认后继续」；
每阶段独立建连+认证（断开重连成本低），避免用户在手环操作期间 SPP 长连接状态不明、
也天然适配重启。已装状态用列表查询（表盘 ID 列表 / 快应用包名列表）做幂等判断，
可断点续做、可重复点。

| # | 步骤 | 自动 / 手动 | 说明与来源 |
|---|---|---|---|
| 0 | 前置检查：选已配对的手环、填/读 AuthKey、提示退出小米运动健康 | 手动（首次） | AuthKey 见 §1.2；之后 Keystore 复用 |
| 1 | 连接 SPP + 认证，查已装表盘/快应用列表、存储空间 | 自动 | §1.2/1.3；顺带确认固件相关信息（注：协议层无固件版本查询的已核实方法，版本匹配靠安装器表盘自身判断） |
| 2 | 上传框架安装器表盘 `.bin`，等 InstallResult/列表确认 | 自动 | §1.3；断开连接 |
| 3 | 提示：在手环上切换到 Canopus 安装器表盘，点 **Run** | **手动点按** | Run 一次性锁定：首点即锁，失败/部分加载后必须重启手环再重试（`xiaomi-band-10-pro/README.md`）。Run 加载 Supervisor、恢复已启用模块的 boot intent、注册 Manager 到应用列表 |
| 4 | 用户在手机点「已点 Run」→ 重连认证 → 上传模块安装器表盘 `.bin` | 自动 | 同 §1.3 |
| 5 | 提示：切换到 Bluetooth Audio 安装器表盘（**打开即自动安装**，等显示「安装完成，默认禁用」） | **手动切换 + 等待** | 该表盘无安装按钮，`main.lua` 末尾 `runner.start(install)` 创建即跑；它校验固件精确版本、写 inbox、经 `/dev/canopus` 提交 CPC2 INSTALL。Supervisor 未运行会报「请先运行 Canopus 框架安装表盘」 |
| 6 | 提示：打开手环应用列表里的 Canopus 管理器 → 模块 → **启用** → **立即激活**（或启用后重启手环再点 Run） | **手动点按** | 安装默认禁用是设计（`module-installer-io.md`）；管理器有 Enable（下次重启启用）与 Activate Now 两档（`manager/ui/canopus_i18n.c`；模拟器流程 enable→activate now 见 `scripts/emu/ui_pages.py`） |
| 7 | 重连认证 → 上传 BandMusic `.rpk`，列表确认包名 | 自动 | §1.4；可与第 4 步同会话连装（先装 rpk 再提示切表盘），减少一次建连——但注意切表盘时机由用户控制，顺序做成可配置即可 |
| 8 | 提示：打开手环 BandMusic → 耳机页 → 搜索耳机（耳机进配对模式）→ 点按连接 | **手动点按** | 依赖带 `canopus.btaudio` 桥的模块（未构建，见卡点）；无桥时改引导打开模块原生「耳机」应用配对，BandMusic 耳机页降级文案需同步改掉 AstroBox 字样（`band/src/pages/index/index.ux` 现文案仍写 AstroBox） |
| 9 | 日常重启后：打开框架安装器表盘点 Run（恢复 Supervisor + 已启用模块），再进 BandMusic 连耳机 | **手动点按** | Supervisor 不开机自启；固化启动（pinned start）目前只能在 AstroBox Canopus 页确认后由 Supervisor 改写启动脚本（ADR-CAN-012、`canopus-installer-prod/README.md`），绕开 AstroBox 即放弃固化，或后续实现主机协议再议 |

能自动化的：建连、认证、三个文件的上传与确认、已装状态检测、失败重试、
进度显示。必须用户在手环点按的：切换表盘（×2）、点 Run、管理器启用/激活、
耳机配对选择、每次重启后的 Run。手机端无法代劳这些的原因是协议层没有
setWatchface/远程点击的已核实实现（setWatchface 存在于 AstroBox 桥，
字段未核实，列为可选增强）。

失败与恢复要点（写进状态机）：

- 认证失败：区分 AuthKey 错误（HMAC 校验失败）/ 未绑定（NO_BOUND）/ RFCOMM 被占用
  （连接失败），分别给引导，不要笼统报错。
- Run 失败或 Supervisor 部分加载：提示重启手环后从第 3 步重试，**不要**在同一
  开机周期重复点 Run（一次性锁定 + 原生注册不可重放）。
- 模块表盘报固件不支持：说明当前固件不在 .036/.043 内，停在此步并提示，
  不要尝试其它版本载荷（精确固件匹配是硬约束）。
- 上传中断：MASS 无断点续传语义（已核实代码中没有），整文件重传；
  文件都不大，可接受。表盘 ID 已存在时 InstallResult 可能回 INSTALL_USED(3)，
  按成功处理；同 ID 覆盖更新的行为需真机确认（升级安装器时相关）。
- 模块更新：同 token 更高版本装入非活动代、需重启+Run 切换
  （`module-installer-io.md` 更新与回滚节），状态机要能提示这条路径。

---

## 4. 实施顺序（建议）

1. **先手工验证链路（不写 BandMusic 代码）**：构建 Supervisor 资源
   （.036/.043）→ 拉 Facetory 打包框架安装器 `.bin`；构建模块安装器载荷 →
   打包模块 `.bin`；用现有 minstall Android 版依次装入真机，走完 §3 第 3/5/6 步，
   确认管理器启用后耳机应用可配对。此步同时验证 ID/签名结论与固件匹配。
2. **协议移植**：按 §1.5 清单把协议层译成 Java，先过 golden 向量单测，
   再接 SPP 流与权限，做出独立的「安装」页（设备选择、AuthKey 输入/保存、
   三个文件一键装、进度与分步引导），assets 内置两个安装器 `.bin` 与 rpk。
3. **状态机与文案**：幂等检测、失败恢复提示、手环端耳机页降级文案去 AstroBox 化、
   README 安装章节改写为无 AstroBox 流程。
4. **桥模块**（与 `docs/native-bridge.md` 合并推进）：fork BluetoothAudio 加
   `canopus.btaudio` Feature 后，模块安装器换成带桥版本，第 8 步才真正
   「应用内扫描连接」；在此之前用原生耳机应用兜底并如实标注。
5. 可选增强：核实 AstroBox-NG-Module-Core 的 setWatchface 与 Canopus 主机协议，
   评估自动化切表盘/固化启动；不做也不影响主流程。

---

## 5. 卡点与未核实清单

1. **Facetory 来源**：本地文档未给仓库地址，只有工具名与用法；需确认上游仓库
   与许可，并固定含 `d8e1741` 修复的版本。官方 GUI 表盘工具可作手工兜底。
2. **安装器载荷未构建**：Supervisor `.bin`、模块 `.bin`/`.cmi.bin` 当前都不存在，
   构建需要 Rust nightly + clang/lld 等工具链（模块 README），且本机沙箱
   网络/工具链条件需单独确认。
3. **JS 桥未构建**：`canopus.btaudio` Feature 仅应用侧封装就绪
   （`band/src/utils/headset.js`），模块侧 fork 未做；ADR-CAN-014 的 Feature
   注册只有模拟器验证。应用内耳机扫描在桥落地前不可用。
4. **固化启动依赖 AstroBox**：绕开后每次重启需手动 Run。是否接受、或后续实现
   主机协议做 pinning，需 Firefly 拍板。
5. **真机未验证项**（沿用 README 清单并新增）：打包产物经 minstall 协议装入后
   Lua 界面是否正常启动（模拟器曾有只显示预览图的问题，靠 Facetory 修复）；
   表盘 ID 冲突/覆盖语义；AES-CCM 在目标 Android 机型的可用性（或手写实现对拍）；
   `@system.audio` 是否经模块输出到耳机；模块在 .043 上启用/激活/配对全链路。
6. **许可证**：随 APK 分发 Canopus Supervisor/安装器与 BluetoothAudio 产物
   涉及 AGPL-3.0 合规，需与桥模块的开源方式一并决定。
7. **AuthKey 获取体验**：首次必须经官方 App 导出日志（或粘贴），无法完全
   自动化；「所有文件访问」权限较重，建议默认不申请、作可选档。

## 来源索引

- minstall：`src-tauri/src/protocol/{consts,encoding,auth,watchface,quickapp,install_file}.rs`、
  `src-tauri/src/commands.rs`、`src-tauri/gen/android/app/src/main/java/com/minstall/app/{BleRfcomm,AuthkeyReader}.kt`、`README.md`
- Canopus：`native/Canopus/README.md`、`watchfaces/canopus-installer-prod/{README.md,xiaomi-band-10-pro/README.md}`、
  `scripts/emu/{ui_pages.py,emu_config.py}`、`docs/{mirage-emulator.md,module-installer-io.md,progress.md}`、
  `adr/ADR-CAN-012-pinned-start.md`、`manager/ui/canopus_i18n.c`
- BluetoothAudio：`scripts/build-install-watchface-prod.sh`、
  `watchfaces/bluetooth-audio-prod/{docs/README.md,xiaomi-band-10-pro/main.lua}`、`README.md`
- BandMusic：`README.md`、`phone/README.md`、`phone/app/src/main/AndroidManifest.xml`、
  `band/src/manifest.json`、`band/src/pages/index/index.ux`、`docs/native-bridge.md`
