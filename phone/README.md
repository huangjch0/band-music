# BandMusic 手机端（Android）

小米手环 10 Pro 独立音乐播放的手机端 App：选歌 → 分片 → 经 interconnect
传到手环快应用独立播放。包名 `com.firefly.bandmusic`（与手环快应用一致，
这是 interconnect 的前提）。Java 实现，单 Activity 程序化深色 UI，无 AndroidX
依赖。

## 当前状态（重要）

- ✅ SAF 多选音乐、元数据（title/artist/album/时长/码率）、队列与容量估算
- ✅ 完整传输协议与发送引擎（分片、逐片 ack、超时/ nack 重发、断点续传、
  串行队列、失败重试、查询手环已存/已用空间、从手环删除）
- ✅ 「模拟手环」模式（`LoopbackTransport`，内存模拟手环端 ack 逻辑）可
  本地验证队列/分片/续传
- ✅ **真机通道已接入**：集成官方小米穿戴第三方 SDK
  `xms-wearable-lib_1.4_release.aar`（官方 interconnect 文档附录 demo 包
  公开下载，无需申请；aar 不入库，下载与放置见 `app/libs/README.md`）。
  `XiaomiWearTransport` 实现：`getConnectedNodes` 找手环 →
  `requestPermission(DEVICE_MANAGER, NOTIFY)` 授权 → `addListener` 收
  ack/进度 → `sendMessage(nodeId, json UTF-8 bytes)` 分片发送；服务断开
  自动重连。前提：小米运动健康已绑定手环、两端同包名同签名。
- ❌ **转码未实现**：MP3/AAC/M4A 直传；FLAC/WAV/OGG 等会被标记为不支持，
  码率 >320 kbps 会警告。MediaCodec 转 AAC 管线（解码→PCM→AAC 编码→
  muxer，含采样率/声道转换与各厂商 codec 差异）成本高，当前只留了禁用
  的开关占位与 `AudioTranscoder` 桩，不要当作已实现。临时办法：先在电脑
  上转成 MP3/M4A 再导入。

## 协议（与手环端对称）

每条消息是一个 JSON 字符串：`{"app":"bandmusic","v":1,"type":...}`

手机 → 手环：

| type | 字段 |
|---|---|
| `hello` | — |
| `query` | `reqId` |
| `begin` | `id,title,artist,album,ext,size,chunks,chunkSize=6144,crc32(整文件),durationMs` |
| `chunk` | `id,seq,data(base64，原始 6144 字节),crc(本片 crc32)` |
| `end` | `id` |
| `abort` | `id`（手环保留已传部分，之后 `begin` 可续传） |
| `delete` | `id` |

手环 → 手机：

| type | 字段 |
|---|---|
| `hello_ack` | `songs:[{id,title,artist,size,complete}],usedBytes` |
| `state` | `reqId,songs,usedBytes` |
| `ack` | `id,next`（手环期望的下一片序号；`begin` 后即续传点） |
| `done` | `id,ok,error` |
| `nack` | `id,seq,error` |

歌曲 `id = hex(crc32(文件内容)) + "-" + size`，跨会话稳定：同一文件重新
选择后能与手环上的半成品匹配续传。发送引擎逐片等 ack，8 秒超时或收到
nack 则重发，每片最多 5 次；队列串行处理。

## 通道抽象

```java
interface BandTransport {
    void send(String json);
    void setListener(Listener listener); // onMessage / onConnectionChanged
    boolean isConnected();
}
```

- `XiaomiWearTransport`：官方 SDK 通道（xms-wearable-lib 1.4），
  连接/授权/监听/发送全流程，状态经 `onConnectionChanged` 回报 UI。
- `LoopbackTransport`：模拟手环，校验每片与整文件 crc32，支持续传点
  计算，UI 里切到「模拟手环（协议自测）」即可用。

## 构建

环境：JDK 17、Android SDK（platform android-36、build-tools 35.0.0）、
Gradle 8.14.3 wrapper、AGP 8.11.0。

签名：release 使用 `../../band-music.keystore`（alias `bandmusic`），密码
从同目录的 `band-music.keystore.password` 文件在构建时读取，不写进源码。

```bash
export JAVA_HOME=$HOME/workspace/toolchains/jdk17
export ANDROID_HOME=$HOME/Android/Sdk
export TMPDIR=$HOME/workspace/tmp
./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

受限网络沙箱（Java 进程的 TCP 被拦截、Gradle daemon 通信与在线拉依赖都
不可用）下的已验证构建方式：

1. 用 Python/curl（经出口代理）把 AGP 8.11.0 的依赖闭包预下载到本地
   Maven 仓库目录（注意 `repo.maven.apache.org` 经代理会断连，用
   `repo1.maven.org`；另需手动补 `aapt2` 的 `-linux.jar` classifier 与
   `bcutil-jdk18on`）；
2. `BANDMUSIC_LOCAL_MAVEN=<本地仓库路径>`，`build.gradle` 会优先从该
   文件仓库解析（不设置则走 google()/mavenCentral()）；
3. 让 Gradle in-process 运行而非 fork daemon：`gradle.properties` 的
   `org.gradle.jvmargs` 已与 Gradle daemon 默认值对齐，构建时给 launcher
   传同样的 `GRADLE_OPTS` 并加 `--no-daemon --offline`，且用已解压的
   Gradle 8.14.3 二进制直接调用（wrapper 本身也会尝试联网下载分发包）；
4. AGP 的 javac worker daemon 同样连不上，设 `BANDMUSIC_INPROCESS_JAVAC=1`
   改走进程内 `javax.tools` 编译（见 `app/build.gradle`，默认关闭）；
5. lint vital 依赖未预种子且同样用 worker，沙箱构建加 `-x lintVitalRelease`。

```bash
export JAVA_HOME=$HOME/workspace/toolchains/jdk17
export ANDROID_HOME=$HOME/Android/Sdk TMPDIR=$HOME/workspace/tmp
export GRADLE_USER_HOME=$HOME/workspace/tmp/gradle-home-bandmusic
export BANDMUSIC_LOCAL_MAVEN=$HOME/workspace/tmp/local-maven
export BANDMUSIC_INPROCESS_JAVAC=1
export GRADLE_OPTS="-XX:MaxMetaspaceSize=384m -XX:+HeapDumpOnOutOfMemoryError -Xms256m -Xmx512m -Dfile.encoding=UTF-8 -Duser.country=US -Duser.language=en"
$HOME/.gradle/wrapper/dists/gradle-8.14.3-bin/*/gradle-8.14.3/bin/gradle \
  --no-daemon --offline clean assembleRelease -x lintVitalRelease
```

## 文件清单

```
phone/
├── build.gradle / settings.gradle / gradle.properties
├── gradlew(.bat) / gradle/wrapper/        # Gradle 8.14.3
└── app/
    ├── build.gradle                       # 签名从外部 keystore+密码文件读
    └── src/main/
        ├── AndroidManifest.xml
        └── java/com/firefly/bandmusic/
            ├── MainActivity.java          # 程序化 UI + SAF 选歌
            ├── SongItem.java              # 元数据/状态/容量格式化
            ├── Protocol.java              # 协议常量与消息构造/解析
            ├── TransferEngine.java        # 串行发送引擎（ack/重试/续传）
            ├── BandTransport.java         # 通道接口
            ├── XiaomiWearTransport.java   # 官方 SDK 通道（已接入）
            ├── LoopbackTransport.java     # 模拟手环（协议自测）
            └── AudioTranscoder.java       # 转码占位（未实现）
```
