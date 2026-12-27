-- BandMusic Carrier watchface template (package-id 000000000042)
-- 载歌表盘模板：打开自动把打包进表盘的歌曲资源（songN.bin）释放到
-- 手环快应用音乐目录，并写入 bandmusic-import.json；随后打开 BandMusic
-- 快应用即可在歌单看到歌曲（band 端 importCarrier 合并索引）。
--
-- 手机端生成载歌表盘时，只替换下面 BM-CONFIG-BEGIN/END 之间的内容，
-- 并把每首歌的原始音频字节作为 res 命名的 *.bin 资源一起打包。
-- 契约见 ../README.md。候选目录与探针表盘一致，逐个尝试、逐个汇报，
-- 探针确认 internal://files 真实位置后可收窄到唯一目录。

local lvgl = require("lvgl")

-- BM-CONFIG-BEGIN (phone-generated; replace everything between BEGIN and END)
-- SONGS[i] = { id=, file=, res="song0.bin", size=, title= }
--   id    歌曲 id（与 IMPORT_JSON 中一致）
--   file  释放到音乐目录后的文件名，如 "<id>.mp3"
--   res   表盘内资源名，如 "song0.bin"（打包时 *.bin 资源）
--   size  音频字节数（拷贝校验用）
--   title 歌名（仅界面显示）
-- IMPORT_JSON 是 bandmusic-import.json 的完整内容字符串：
--   [{"id":..,"title":..,"artist":..,"album":..,"file":..,"size":..,
--     "durationMs":..,"ext":..}, ...]
-- 手机端生成时须按 Lua 字符串规则转义（等价 %q），或在内容不含 "]]"
-- 时用长括号字符串。
local SONGS = {
}
local IMPORT_JSON = "[]"
-- BM-CONFIG-END

local CANDIDATES = {
    { label = "A app/files", dir = "/data/app/com.firefly.bandmusic/files/music" },
    { label = "B app/data",  dir = "/data/app/com.firefly.bandmusic/data/music" },
    { label = "C quickapp",  dir = "/data/quickapp/app/com.firefly.bandmusic/files/music" },
    { label = "D /data/bm",  dir = "/data/bandmusic/music" },
}
local IMPORT_NAME = "bandmusic-import.json"
local CHUNK = 65536          -- 64KB 分块拷贝
local CHUNKS_PER_TICK = 4    -- 每 256KB 让出一次刷新进度
local LINES_PER_PAGE = 17
local WRAP_UNITS = 36

-- ---------- 小工具（与探针表盘同源，表盘各自独立打包故复制） ----------
local function sanitize(s)
    s = tostring(s)
    s = s:gsub("\r\n", "\n"):gsub("\r", "\n"):gsub("\t", "  ")
    s = s:gsub("[\0-\8\11\12\14-\31\127]", "?")
    return s
end

local function wrap_line(line, out)
    local cur, cur_w = "", 0
    for ch in line:gmatch("[\0-\127\194-\244][\128-\191]*") do
        local w = (ch:byte(1) < 128) and 1 or 2
        if cur_w + w > WRAP_UNITS and cur ~= "" then
            out[#out + 1] = cur
            cur, cur_w = "", 0
        end
        cur, cur_w = cur .. ch, cur_w + w
    end
    out[#out + 1] = cur
end

local function append_lines(dst, text)
    for line in (sanitize(text) .. "\n"):gmatch("([^\n]*)\n") do
        wrap_line(line, dst)
    end
end

local function basename(name)
    return (tostring(name):gsub("[/\\]", "_"))
end

local function shell_run(cmd)
    if type(os) ~= "table" or type(os.execute) ~= "function" then
        return false
    end
    local ok, a = pcall(os.execute, cmd)
    return ok and (a == true or a == 0)
end

-- 逐级 mkdir（mkdir -p 等价物；已存在报错属正常，以写文件为准）
local function mkdir_p(dir)
    if type(os) ~= "table" or type(os.execute) ~= "function" then return false end
    local prefix = ""
    for part in dir:gmatch("[^/]+") do
        prefix = prefix .. "/" .. part
        shell_run("mkdir " .. prefix)
    end
    return true
end

local function write_all(path, data)
    local f, err = io.open(path, "wb")
    if not f then return false, err end
    local ok, result = pcall(f.write, f, data)
    local closed, close_result = pcall(f.close, f)
    if not ok or not result or (type(result) == "number" and result ~= #data)
        or not closed or not close_result then
        return false, "write/close failed"
    end
    return true
end

local function read_all(path)
    local f, err = io.open(path, "rb")
    if not f then return nil, err end
    local ok, data = pcall(f.read, f, "*a")
    pcall(f.close, f)
    if not ok or type(data) ~= "string" then return nil, tostring(data) end
    return data
end

-- 目标文件大小（seek end）；不支持 seek 时返回 nil，不作失败依据
local function file_size(path)
    local f = io.open(path, "rb")
    if not f then return nil end
    local ok, pos = pcall(f.seek, f, "end")
    pcall(f.close, f)
    if ok and type(pos) == "number" then return pos end
    return nil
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
    w = width, h = height, bg_color = 0x07111F,
    bg_opa = lvgl.OPA(100), border_width = 0,
})
local root = lvgl.Object(rootbase, {
    w = width, h = height, bg_color = 0x07111F, bg_opa = lvgl.OPA(100),
    border_width = 0, pad_all = 0, align = lvgl.ALIGN.CENTER,
})
local title = lvgl.Label(root, {
    text = "BandMusic 载歌", text_color = 0xFFFFFF, text_font = font(22),
    w = width - 24, h = 34,
    align = { type = lvgl.ALIGN.TOP_MID, x_ofs = 0, y_ofs = 14 },
})
local body = lvgl.Label(root, {
    text = "准备释放歌曲...", text_color = 0xBFD9FF, text_font = font(16),
    w = width - 24, h = height - 110,
    align = { type = lvgl.ALIGN.TOP_MID, x_ofs = 0, y_ofs = 54 },
})
local footer = lvgl.Label(root, {
    text = "", text_color = 0x8FA3BF, text_font = font(16),
    w = width - 24, h = 26,
    align = { type = lvgl.ALIGN.BOTTOM_MID, x_ofs = 0, y_ofs = -12 },
})

local pages, page_index, working = {}, 1, true
local function show_page(i)
    if #pages == 0 then return end
    page_index = ((i - 1) % #pages) + 1
    body:set { text = pages[page_index], text_color = 0xE8F1FF }
    footer:set { text = "第 " .. page_index .. "/" .. #pages .. " 页 · 点按翻页" }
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
    if working or #pages == 0 then return end
    show_page(page_index + 1)
end
local tap_bound = false
if lvgl.EVENT and lvgl.EVENT.CLICKED and root.onevent then
    tap_bound = pcall(root.onevent, root, lvgl.EVENT.CLICKED, on_tap)
end
if not tap_bound and root.onClicked then
    pcall(root.onClicked, root, on_tap)
end

-- ---------- 协程 checkpoint（参考 prod 安装器） ----------
local runner = {}
local function checkpoint(text) coroutine.yield(text) end

local function run_work(work, on_done)
    if type(lvgl.Timer) ~= "function" then
        local ok, result = pcall(work, function() end)
        on_done(ok, result)
        return
    end
    local task = coroutine.create(work)
    local timer, active = nil, true
    local function stop()
        active = false
        if timer then local old = timer timer = nil pcall(old.delete, old) end
    end
    local function advance()
        if not active then return end
        local ok, result = coroutine.resume(task, checkpoint)
        if not ok then
            stop(); on_done(false, tostring(result))
        elseif coroutine.status(task) == "dead" then
            stop(); on_done(true, result)
        else
            body:set { text = tostring(result), text_color = 0xBFD9FF }
            footer:set { text = "释放中，请勿切换表盘" }
        end
    end
    local ok, created = pcall(lvgl.Timer, {
        period = 50, repeat_count = -1, paused = true,
        cb = function()
            local tick_ok, message = pcall(advance)
            if not tick_ok then stop(); on_done(false, tostring(message)) end
        end,
    })
    if not ok or not created then
        local sync_ok, result = pcall(work, function() end)
        on_done(sync_ok, result)
        return
    end
    timer = created
    runner.cancel = function()
        stop()
        if coroutine.status(task) == "suspended"
            and type(coroutine.close) == "function" then
            pcall(coroutine.close, task)
        end
    end
    advance()
    if timer then pcall(timer.resume, timer) end
end
if lvgl.EVENT and lvgl.EVENT.DELETE and rootbase.onevent then
    pcall(rootbase.onevent, rootbase, lvgl.EVENT.DELETE, function()
        if runner.cancel then runner.cancel() end
    end)
end

-- ---------- 释放主体 ----------
-- 分块拷贝一首歌并校验大小。progress(written) 每 CHUNKS_PER_TICK 块回调。
-- 返回 ok, 原因, written。
local function copy_song(song, dest_dir, progress)
    local script_path = SCRIPT_PATH
    if type(script_path) ~= "string" or script_path == "" then
        return false, "SCRIPT_PATH 为空，找不到歌曲资源", 0
    end
    local src_path = script_path .. basename(song.res)
    local dst_path = dest_dir .. "/" .. basename(song.file)
    local src, src_err = io.open(src_path, "rb")
    if not src then
        return false, "资源打开失败 " .. tostring(song.res)
            .. ": " .. tostring(src_err), 0
    end
    local dst, dst_err = io.open(dst_path, "wb")
    if not dst then
        pcall(src.close, src)
        return false, "目标打开失败: " .. tostring(dst_err), 0
    end
    local written, chunks, fail = 0, 0, nil
    while true do
        local ok, data = pcall(src.read, src, CHUNK)
        if not ok then fail = "资源读取异常: " .. tostring(data) break end
        if data == nil or data == "" then break end
        local wok, wresult = pcall(dst.write, dst, data)
        if not wok or not wresult
            or (type(wresult) == "number" and wresult ~= #data) then
            fail = "写入失败（已写 " .. written .. " B）"
            break
        end
        written = written + #data
        chunks = chunks + 1
        if chunks % CHUNKS_PER_TICK == 0 then progress(written) end
    end
    pcall(src.close, src)
    local closed, close_result = pcall(dst.close, dst)
    if not fail and (not closed or not close_result) then
        fail = "目标关闭失败（数据可能未落盘）"
    end
    if fail then return false, fail, written end
    local expected = tonumber(song.size) or 0
    if expected > 0 and written ~= expected then
        return false, "大小不符: 写 " .. written .. " B, 期望 "
            .. expected .. " B", written
    end
    if written == 0 then
        return false, "资源为空: " .. tostring(song.res), 0
    end
    local on_disk = file_size(dst_path)
    if on_disk ~= nil and on_disk ~= written then
        return false, "落盘大小不符: 磁盘 " .. on_disk .. " B, 写 "
            .. written .. " B", written
    end
    return true, nil, written
end

local function release(cp)
    if #SONGS == 0 then
        return { "模板未填充歌曲。\n\n请在手机端生成载歌表盘"
            .. "（替换 CONFIG 并打包 songN.bin 资源）后再安装。" }
    end

    local total_bytes = 0
    for i = 1, #SONGS do total_bytes = total_bytes + (tonumber(SONGS[i].size) or 0) end

    local dir_results = {}
    local any_ok = false
    for ci = 1, #CANDIDATES do
        local cand = CANDIDATES[ci]
        cp("目录 " .. ci .. "/" .. #CANDIDATES .. " " .. cand.label
            .. "\n" .. cand.dir .. "\n建目录中...")
        mkdir_p(cand.dir)
        local ok_count, failures = 0, {}
        for si = 1, #SONGS do
            local song = SONGS[si]
            local function progress(written)
                local pct = ""
                local expected = tonumber(song.size) or 0
                if expected > 0 then
                    pct = " " .. math.floor(written * 100 / expected) .. "%"
                end
                cp("目录 " .. ci .. "/" .. #CANDIDATES .. " " .. cand.label
                    .. "\n歌曲 " .. si .. "/" .. #SONGS .. pct
                    .. "\n" .. tostring(song.title or song.file or song.id)
                    .. "\n" .. written .. " / " .. expected .. " B")
            end
            progress(0)
            local ok, reason = copy_song(song, cand.dir, progress)
            if ok then
                ok_count = ok_count + 1
            else
                failures[#failures + 1] = tostring(song.title or song.file)
                    .. ": " .. tostring(reason)
                -- 首首就写不进多半是目录不可写，跳过本目录剩余歌曲
                if si == 1 and ok_count == 0 then
                    failures[#failures + 1] = "（本目录不可写，跳过其余 "
                        .. (#SONGS - 1) .. " 首）"
                    break
                end
            end
        end

        local import_note = "未写 import（无歌曲成功）"
        if ok_count > 0 then
            cp("目录 " .. ci .. "/" .. #CANDIDATES .. " " .. cand.label
                .. "\n写 " .. IMPORT_NAME .. "...")
            local wrote, write_err = write_all(
                cand.dir .. "/" .. IMPORT_NAME, IMPORT_JSON)
            if wrote then
                local back = read_all(cand.dir .. "/" .. IMPORT_NAME)
                if back == IMPORT_JSON then
                    import_note = "import 已写并校验 (" .. #IMPORT_JSON .. " B)"
                else
                    import_note = "import 已写但读回不一致"
                end
            else
                import_note = "import 写失败: " .. tostring(write_err)
            end
        end

        local dir_ok = ok_count == #SONGS
        if ok_count > 0 then any_ok = true end
        dir_results[ci] = {
            label = cand.label, dir = cand.dir, ok = dir_ok,
            ok_count = ok_count, failures = failures,
            import_note = import_note,
        }
    end

    local lines = {}
    if any_ok then
        append_lines(lines, "释放完成！共 " .. #SONGS .. " 首, "
            .. total_bytes .. " B")
        append_lines(lines, "打开 BandMusic 即可看到歌曲")
    else
        append_lines(lines, "释放失败：所有候选目录都不可写")
        append_lines(lines, "请先装探针表盘确认目录，拍照反馈")
    end
    append_lines(lines, "")
    for ci = 1, #dir_results do
        local r = dir_results[ci]
        append_lines(lines, (r.ok and "[OK]   " or "[FAIL] ") .. r.label
            .. " " .. r.ok_count .. "/" .. #SONGS .. " 首")
        append_lines(lines, "  " .. r.dir)
        append_lines(lines, "  " .. r.import_note)
        for fi = 1, #r.failures do
            append_lines(lines, "  x " .. r.failures[fi])
        end
    end
    append_lines(lines, "")
    append_lines(lines, "歌曲:")
    for si = 1, #SONGS do
        append_lines(lines, " " .. si .. ". "
            .. tostring(SONGS[si].title or SONGS[si].file)
            .. " (" .. tostring(SONGS[si].size) .. " B)")
    end

    local result_pages = {}
    local i = 1
    while i <= #lines do
        local chunk = {}
        for j = i, math.min(i + LINES_PER_PAGE - 1, #lines) do
            chunk[#chunk + 1] = lines[j]
        end
        result_pages[#result_pages + 1] = table.concat(chunk, "\n")
        i = i + LINES_PER_PAGE
    end
    return result_pages
end

run_work(release, function(ok, result)
    working = false
    if ok and type(result) == "table" then
        pages = result
        show_page(1)
    else
        pages = { "释放异常:\n" .. tostring(result)
            .. "\n\n请拍照反馈此页。" }
        show_page(1)
    end
end)
