载歌表盘模板占位说明（构建时父 agent 处理）

把 watchface/carrier/main.lua 拷贝为本目录下的 main.lua 后随 APK 分发：
  phone/app/src/main/assets/carrier/main.lua

CarrierActivity 打包时读取 assets/carrier/main.lua，CarrierPacker 注入配置：
模板顶部的 BM-CONFIG-BEGIN / BM-CONFIG-END 两行之间被整体替换为
  local SONGS = {{id="…",file="<id>.<ext>",res="song0.bin",size=123,title="…"},…}
  local IMPORT_JSON = "[{\"id\":…,\"title\":…,\"artist\":…,\"album\":…,
                        \"file\":…,\"size\":…,\"durationMs\":…,\"ext\":…},…]"
（IMPORT_JSON 内容与快应用 library.js importCarrier() 读的
 bandmusic-import.json 一致；SONGS 的 res 是表盘内资源名，
 file 是释放到快应用 music/ 目录的目标文件名。）
兼容写法见 CarrierPacker 类注释（占位符 / 空占位 / 顶部前置注入）。

探针表盘另放：phone/app/src/main/assets/install/bandmusic-probe.bin
（主页「安装探针表盘」直装它；文件缺失时 App 会明确提示未放入安装包。）
