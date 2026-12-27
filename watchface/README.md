# Lua 表盘：探针 + 载歌

interconnect 通道不通后，改用 **Lua 表盘携带音乐**：手机端把歌曲打进一个
小米 v2 表盘 `.bin`，手环切到该表盘时 Lua 自动把歌曲释放到 BandMusic
快应用的音乐目录并写 `bandmusic-import.json`，快应用打开时合并进歌单
（band 端 `importCarrier`，见 `band/src/utils/library.js`）。

前提未知点：快应用 `internal://files` 在真实文件系统中的位置未验证。
Band 10 Pro 快应用包根据 Canopus 文档为 `/data/app/`，故先发探针表盘
确认，再收窄载歌表盘的候选目录。

## 两个表盘

| 目录 | package-id | 用途 |
|---|---|---|
| `probe/` | `000000000041` | 探针：打开自动探测，分页显示，点按翻页，拍照反馈 |
| `carrier/` | `000000000042` | 载歌模板：手机端填 CONFIG + 打包歌曲资源后安装，打开自动释放 |
| `cleanup/` | `000000000043` | 清理：删除全部中间产物（见下） |

### 清理表盘 `cleanup/main.lua`

产物 `release/bandmusic-cleanup.bin`。用 minstall/手机直装后切到该表盘：
清单分页点按翻完 → 点按武装 → 再点按确认删除 → 逐项显示
已删除/不存在/失败并汇总。删除范围（路径依据项目代码）：

- `/data/canopus`（Canopus 框架/模块数据，官方安装器清理同此命令）
- `/data/canopus_btaudio_peer.bin/.tmp`、`/data/canopus_btaudio_volume.bin/.tmp`
  （耳机配对/音量，native peer_store/volume_store）
- `/data/app/com.firefly.bandmusic`、
  `/data/quickapp/app/com.firefly.bandmusic`（快应用数据候选路径）
- `/data/bandmusic`（音乐候选目录）、探针/安装器临时文件

不删系统与其他应用数据。表盘本体（安装器 31/32、探针 41、载歌 42、
清理 43）运行时不删自己：删完在表盘管理手动移除，应用列表卸载
BandMusic 与 Canopus 管理器/耳机应用（若有），最后重启手环确认
耳机模块不再激活。真机未验证。

package-id 为 12 位数字，表盘在手环上以此区分；两个 id 专用于本项目，
不要与其它表盘复用（同 id 会互相覆盖）。

### 探针 `probe/main.lua`

打开自动执行，首页汇总、后页明细，点按任意处翻页（循环）：

- `SCRIPT_PATH` 值 + 能否读回自身 `main.lua`（验证资源目录）；
- shell 自检：`os.execute("echo ... > /data/bm-probe-ls.txt")` 重定向读回；
  shell 不可用时降级显示原因，其余探测（io.open 写测）照常；
- `getprop ro.build.version` / `ro.build.customer_version`；
- `df /data`（首页摘要 + 明细全文）；
- `ls` 明细（截断到每处 40 行）：`/data`、`/data/app`、
  `/data/app/com.firefly.bandmusic` 及其 `files`、`data` 子目录、
  `/data/quickapp`、`/data/quickapp/app`；
- 四个候选音乐目录逐个写测：逐级 `mkdir`（mkdir -p 等价）+ 写
  `bm-probe.txt` + 读回校验，首页标 `[OK]/[FAIL]`，明细给失败原因与
  每级 mkdir 结果。探针文件保留在目录中作为证据，快应用不会误读它。

候选目录（探针与载歌共用同一组）：

1. A `/data/app/com.firefly.bandmusic/files/music`
2. B `/data/app/com.firefly.bandmusic/data/music`
3. C `/data/quickapp/app/com.firefly.bandmusic/files/music`
4. D `/data/bandmusic/music`（兜底：若只有它可写，快应用需另想办法读）

判读：哪个候选 `[OK]` 且 `ls /data/app/com.firefly.bandmusic` 能看到
快应用的真实子目录结构，哪个就是 `internal://files/music` 的落点；
若 A/B 都 OK，看 `files/` 与 `data/` 谁已有快应用写过的文件。

### 载歌模板 `carrier/main.lua`

顶部 `BM-CONFIG-BEGIN` / `BM-CONFIG-END` 之间是手机端生成时替换的
占位 CONFIG，模板本身 `SONGS = {}`，直接打包打开会提示未填充：

```lua
local SONGS = {
  { id = "...", file = "<id>.mp3", res = "song0.bin", size = 1234567, title = "..." },
  -- ...
}
local IMPORT_JSON = "[{\"id\":...,\"title\":...,\"file\":\"<id>.mp3\",...}]"
```

- `res`：表盘内资源名，歌曲原始字节以该名作为 `*.bin` 资源打包
  （打包器只收 `main.lua` + `*.bin` + `preview.png`）；
- `file`：释放到音乐目录后的文件名，须与 `IMPORT_JSON` 里的 `file` 一致；
- `size`：字节数，拷贝后校验（写出字节数 + 落盘大小 seek 校验）；
- `IMPORT_JSON`：`bandmusic-import.json` 完整内容，条目字段与 band 端
  `normalizeSong` 一致：`id,title,artist,album,file,size,durationMs,ext`。
  手机端须按 Lua 字符串规则转义（等价 `%q`），或内容不含 `]]` 时用
  长括号字符串。

打开自动释放：对四个候选目录逐个逐级建目录，逐首从
`SCRIPT_PATH .. res` 以 64KB 分块拷贝（每 256KB 刷新进度），校验大小，
任一首成功即写 `bandmusic-import.json` 并读回校验（band 端按文件实际
存在与否合并，写全量 JSON 安全）。首首写不进的目录跳过其余歌曲。
完成页逐目录报 `[OK]/[FAIL] n/N 首` 与失败原因；有任一目录成功则提示
「打开 BandMusic 即可看到歌曲」。重复打开会覆盖重写，幂等。

探针确认唯一正确目录后，应把 `CANDIDATES` 收窄到该目录，避免往错误
位置写多份歌曲占空间（尤其 D 兜底目录快应用读不到，纯浪费）。

## 打包

打包器 `scripts/package_lua_watchface.py`（小米 v2 容器，magic `5A A5`）；
源目录须含 `main.lua` + `preview.png`（336x480）+ 任意 `*.bin` 资源。

```bash
cd ~/workspace/projects/band-music

# 预览图（改图后重跑）
python3 watchface/make_previews.py

# 探针 → release/
python3 scripts/package_lua_watchface.py watchface/probe \
    --name "BandMusic Probe" --package-id 000000000041 \
    --width 336 --height 480 -o release/bandmusic-probe.bin

# 载歌（手机端生成目录 carrier-gen/：填好 CONFIG 的 main.lua +
# song0.bin... + preview.png 后同理，id 用 000000000042）
python3 scripts/package_lua_watchface.py <carrier-gen-dir> \
    --name "BandMusic Songs" --package-id 000000000042 \
    --width 336 --height 480 -o <out>.bin

# 结构校验 + Lua 括号/关键字平衡 + 载歌假歌打包测试（/tmp）
python3 scripts/test_watchface_pack.py
```

安装方式与社区 Lua 表盘相同（现有表盘安装通道），本项目未在真机验证。

## 未验证点（真机待确认）

- 本打包器产出的 `.bin` 能否被 Band 10 Pro 固件接受并启动 Lua
  （容器格式为独立实现，社区安装器用的是 Facetory 工具）；
- `SCRIPT_PATH` 的实际值与尾随斜杠（代码按社区安装器用法直接拼接
  资源名，并显示原值供核对）；
- `os.execute` 在表盘 Lua 环境是否可用、返回值约定、重定向与
  `ls/df/getprop/mkdir` 命令是否存在（探针首页 shell 行即答）；
- `internal://files` 真实路径（探针的四个候选写测 + ls 明细即答）；
- `lvgl.EVENT.CLICKED` + `onevent`、 `FLAG.EVENT_BUBBLE`、MiSans-Regular
  16px 字体、Label 多行显示与折行（代码已做 pcall 降级与手动折行，
  但点击翻页与排版需真机拍照确认）；
- 大文件（数 MB）分块拷贝的速度、表盘停留期间是否被系统回收、
  释放后快应用 `audio.src` 能否播放该目录文件。
