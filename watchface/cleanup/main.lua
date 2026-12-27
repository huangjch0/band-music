-- BandMusic Cleanup watchface (package-id 000000000043)
-- 删除 band-music 项目装到手环的全部中间产物：
--   Canopus 框架/模块数据、蓝牙耳机配对与音量文件、
--   BandMusic 快应用数据与音乐、探针临时文件。
-- 流程：显示清单 -> 点按武装 -> 再点按确认删除 -> 逐项结果汇总。
-- 表盘本体（安装器/探针/载歌/清理表盘）运行时不删自己，
-- 删完后请在手环表盘管理里手动移除，并重启手环。
-- 写法参考 probe/main.lua 与 Canopus 官方安装器（rm -r /data/canopus）。

local lvgl = require("lvgl")

-- 待删清单：路径依据见 ../README.md「清理表盘」与项目代码。
local TARGETS = {
    { label = "Canopus框架/模块数据", path = "/data/canopus", dir = true },
    { label = "耳机配对记录", path = "/data/canopus_btaudio_peer.bin" },
    { label = "耳机配对临时", path = "/data/canopus_btaudio_peer.tmp" },
    { label = "耳机音量记录", path = "/data/canopus_btaudio_volume.bin" },
    { label = "耳机音量临时", path = "/data/canopus_btaudio_volume.tmp" },
    { label = "BandMusic应用数据A", path = "/data/app/com.firefly.bandmusic", dir = true },
    { label = "BandMusic应用数据B", path = "/data/quickapp/app/com.firefly.bandmusic", dir = true },
    { label = "BandMusic音乐目录", path = "/data/bandmusic", dir = true },
    { label = "探针临时1", path = "/data/bm-probe-ls.txt" },
    { label = "探针临时2", path = "/data/bm-probe-prop.txt" },
    { label = "安装器临时", path = "/data/canopus-installer-firmware-version.tmp" },
}
local LINES_PER_PAGE = 17

local function shell_run(cmd)
    if type(os) ~= "table" or type(os.execute) ~= "function" then
        return false
    end
    local ok, a = pcall(os.execute, cmd)
    if not ok then return false end
    return a == true or a == 0
end

local function exists(path)
    if shell_run("ls " .. path .. " > /dev/null") then return true end
    local f = io.open(path, "rb")
    if f then pcall(f.close, f) return true end
    return false
end

local function remove_target(t)
    if not exists(t.path) then return "不存在" end
    local ok
    if t.dir then
        ok = shell_run("rm -r " .. t.path)
    else
        ok = shell_run("rm " .. t.path)
        if not ok and type(os.remove) == "function" then
            ok = pcall(os.remove, t.path)
        end
    end
    if ok and not exists(t.path) then return "已删除" end
    if not exists(t.path) then return "已删除" end
    return "失败"
end

-- ---------- UI ----------
local width = (lvgl.HOR_RES and lvgl.HOR_RES()) or 336
local height = (lvgl.VER_RES and lvgl.VER_RES()) or 480

local function font(size)
    if type(lvgl.Font) ~= "function" then return nil end
    local ok, f = pcall(lvgl.Font, "MiSans-Regular", size)
    if ok then return f end
    return nil
end

local rootbase = lvgl.Object(nil, {
    w = width, h = height, bg_color = 0x1F0B0B,
    bg_opa = lvgl.OPA(100), border_width = 0,
})
local root = lvgl.Object(rootbase, {
    w = width, h = height, bg_color = 0x1F0B0B, bg_opa = lvgl.OPA(100),
    border_width = 0, pad_all = 0, align = lvgl.ALIGN.CENTER,
})
local title = lvgl.Label(root, {
    text = "BandMusic 清理", text_color = 0xFFFFFF, text_font = font(22),
    w = width - 24, h = 34,
    align = { type = lvgl.ALIGN.TOP_MID, x_ofs = 0, y_ofs = 14 },
})
local body = lvgl.Label(root, {
    text = "", text_color = 0xFFD9D9, text_font = font(16),
    w = width - 24, h = height - 110,
    align = { type = lvgl.ALIGN.TOP_MID, x_ofs = 0, y_ofs = 54 },
})
local footer = lvgl.Label(root, {
    text = "", text_color = 0xBF8F8F, text_font = font(16),
    w = width - 24, h = 26,
    align = { type = lvgl.ALIGN.BOTTOM_MID, x_ofs = 0, y_ofs = -12 },
})

local pages, page_index = {}, 1
local state = "list" -- list -> armed -> done
local function show_page(i)
    if #pages == 0 then return end
    page_index = ((i - 1) % #pages) + 1
    body:set { text = pages[page_index], text_color = 0xFFE8E8 }
    footer:set { text = "第 " .. page_index .. "/" .. #pages .. " 页" }
end
local function paginate(lines)
    pages, page_index = {}, 1
    local i = 1
    while i <= #lines do
        local chunk = {}
        for j = i, math.min(i + LINES_PER_PAGE - 1, #lines) do
            chunk[#chunk + 1] = lines[j]
        end
        pages[#pages + 1] = table.concat(chunk, "\n")
        i = i + LINES_PER_PAGE
    end
    if #pages == 0 then pages = { "" } end
    show_page(1)
end

local function show_list()
    local lines = { "将删除以下中间产物:", "" }
    for i = 1, #TARGETS do
        lines[#lines + 1] = i .. ". " .. TARGETS[i].label
        lines[#lines + 1] = "   " .. TARGETS[i].path
    end
    lines[#lines + 1] = ""
    lines[#lines + 1] = "不删系统与其他应用数据。"
    lines[#lines + 1] = "表盘本体需事后手动移除。"
    lines[#lines + 1] = ""
    lines[#lines + 1] = "点按屏幕继续"
    paginate(lines)
end

local function show_armed()
    paginate({
        "确认删除?",
        "",
        "Canopus 框架、耳机模块、",
        "BandMusic 数据与音乐",
        "将被全部删除, 不可恢复。",
        "",
        "再次点按屏幕执行删除",
        "切走表盘即取消",
    })
end

local function do_cleanup()
    state = "done"
    local lines = { "清理结果:", "" }
    local deleted, absent, failed = 0, 0, 0
    for i = 1, #TARGETS do
        local t = TARGETS[i]
        body:set { text = "删除中 " .. i .. "/" .. #TARGETS .. "\n" .. t.path }
        local result = remove_target(t)
        if result == "已删除" then deleted = deleted + 1
        elseif result == "不存在" then absent = absent + 1
        else failed = failed + 1 end
        lines[#lines + 1] = "[" .. result .. "] " .. t.label
    end
    lines[#lines + 1] = ""
    lines[#lines + 1] = "已删除 " .. deleted .. " · 不存在 " .. absent
        .. " · 失败 " .. failed
    lines[#lines + 1] = ""
    lines[#lines + 1] = "后续手动步骤:"
    lines[#lines + 1] = "1. 表盘管理移除: Canopus安装器、"
    lines[#lines + 1] = "   蓝牙音频安装器、探针、载歌、"
    lines[#lines + 1] = "   本清理表盘"
    lines[#lines + 1] = "2. 应用列表卸载 BandMusic 与"
    lines[#lines + 1] = "   Canopus 管理器/耳机应用(若有)"
    lines[#lines + 1] = "3. 重启手环, 确认耳机模块"
    lines[#lines + 1] = "   不再激活"
    lines[#lines + 1] = ""
    lines[#lines + 1] = "点按翻页"
    paginate(lines)
end

local function make_tappable(obj)
    if not lvgl.FLAG then return end
    if lvgl.FLAG.SCROLLABLE then pcall(obj.clear_flag, obj, lvgl.FLAG.SCROLLABLE) end
    if lvgl.FLAG.CLICKABLE then pcall(obj.add_flag, obj, lvgl.FLAG.CLICKABLE) end
    if lvgl.FLAG.EVENT_BUBBLE then pcall(obj.add_flag, obj, lvgl.FLAG.EVENT_BUBBLE) end
end
make_tappable(rootbase)
make_tappable(root)
make_tappable(title)
make_tappable(body)
make_tappable(footer)

local function on_tap()
    if state == "list" then
        if page_index < #pages then
            show_page(page_index + 1)
        else
            state = "armed"
            show_armed()
        end
    elseif state == "armed" then
        do_cleanup()
    else
        show_page(page_index + 1)
    end
end
local tap_bound = false
if lvgl.EVENT and lvgl.EVENT.CLICKED and root.onevent then
    tap_bound = pcall(root.onevent, root, lvgl.EVENT.CLICKED, on_tap)
end
if not tap_bound and root.onClicked then
    pcall(root.onClicked, root, on_tap)
end

show_list()
