-- BandMusic Probe watchface (package-id 000000000041)
-- 打开自动探测 Lua 表盘环境：SCRIPT_PATH、shell(ls/df/getprop)、
-- 四个候选音乐目录的可写性。结果分页显示，点按屏幕翻页，拍照即可反馈。
-- 目的：确认 internal://files 在真实文件系统中的位置，再让载歌表盘
-- 把歌曲释放到正确目录。见 ../README.md。
--
-- 写法参考社区安装器 main.lua（Canopus BluetoothAudio prod, Band 10 Pro）：
-- lvgl=require("lvgl")、SCRIPT_PATH 指向表盘资源目录、io.open 读写、
-- os.execute + 重定向读回、Timer 协程 checkpoint、EVENT.CLICKED 点击。

local lvgl = require("lvgl")

local CANDIDATES = {
    { label = "A app/files", dir = "/data/app/com.firefly.bandmusic/files/music" },
    { label = "B app/data",  dir = "/data/app/com.firefly.bandmusic/data/music" },
    { label = "C quickapp",  dir = "/data/quickapp/app/com.firefly.bandmusic/files/music" },
    { label = "D /data/bm",  dir = "/data/bandmusic/music" },
}
local LS_TMP = "/data/bm-probe-ls.txt"
local PROP_TMP = "/data/bm-probe-prop.txt"
local PROBE_NAME = "bm-probe.txt"
local LINES_PER_PAGE = 17
local WRAP_UNITS = 36 -- 16px 字体下 336 宽约容 36 个半角单位

-- ---------- 小工具 ----------
local function sanitize(s)
    s = tostring(s)
    s = s:gsub("\r\n", "\n"):gsub("\r", "\n"):gsub("\t", "  ")
    s = s:gsub("[\0-\8\11\12\14-\31\127]", "?")
    return s
end

-- 按显示宽度折行（非 ASCII 按 2 单位），保留原有换行，长路径硬折。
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

local function wrap_text(text)
    local out = {}
    for line in (sanitize(text) .. "\n"):gmatch("([^\n]*)\n") do
        wrap_line(line, out)
    end
    return out
end

local function append_lines(dst, text)
    local lines = wrap_text(text)
    for i = 1, #lines do dst[#dst + 1] = lines[i] end
end

local function truncate(text, max_lines, max_chars)
    local cut = false
    if #text > max_chars then
        text, cut = text:sub(1, max_chars), true
    end
    local lines, n = {}, 0
    for line in (text .. "\n"):gmatch("([^\n]*)\n") do
        n = n + 1
        if n > max_lines then cut = true break end
        lines[#lines + 1] = line
    end
    if cut then lines[#lines + 1] = "...(截断)" end
    return table.concat(lines, "\n")
end

local function read_all(path)
    local f, err = io.open(path, "rb")
    if not f then return nil, err end
    local ok, data = pcall(f.read, f, "*a")
    pcall(f.close, f)
    if not ok or type(data) ~= "string" then return nil, tostring(data) end
    return data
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

-- ---------- shell ----------
local shell_ok = nil -- nil=未测 true/false
local shell_note = ""
local function shell_run(cmd)
    if type(os) ~= "table" or type(os.execute) ~= "function" then
        shell_ok, shell_note = false, "os.execute 不可用"
        return false
    end
    local ok, a, b, c = pcall(os.execute, cmd)
    if not ok then
        shell_ok, shell_note = false, "os.execute 异常: " .. tostring(a)
        return false
    end
    -- Lua 5.2+ 返回 true/nil,"exit",code；NuttX 旧式返回数字 0
    local success = (a == true or a == 0)
    if shell_ok == nil then
        shell_ok = true
        shell_note = "os.execute 返回 " .. tostring(a) .. "/" .. tostring(b)
            .. "/" .. tostring(c)
    end
    return success
end

-- 执行命令并把 stdout 重定向到 LS_TMP 再读回。失败返回 nil, 原因。
local function shell_capture(cmd)
    if not shell_run(cmd .. " > " .. LS_TMP) then
        -- 命令非零退出也可能已写出部分输出，继续尝试读回
        local data = read_all(LS_TMP)
        if data and data ~= "" then return data end
        return nil, shell_ok == false and shell_note
            or "命令失败且无输出（重定向目标 " .. LS_TMP .. " 可能不可写）"
    end
    local data, err = read_all(LS_TMP)
    if not data then return nil, "读回 " .. LS_TMP .. " 失败: " .. tostring(err) end
    return data
end

local function getprop(key)
    if not shell_run("getprop " .. key .. " > " .. PROP_TMP) then return nil end
    local value = read_all(PROP_TMP)
    if type(value) ~= "string" then return nil end
    value = value:match("^%s*(.-)%s*$")
    return value ~= "" and value or nil
end

-- 逐级 mkdir（mkdir -p 的等价物；已存在时报错属正常，以写文件为准）。
-- 返回每级 {path=, ok=} 列表；shell 不可用返回 nil。
local function mkdir_p(dir)
    if type(os) ~= "table" or type(os.execute) ~= "function" then return nil end
    local steps, prefix = {}, ""
    for part in dir:gmatch("[^/]+") do
        prefix = prefix .. "/" .. part
        steps[#steps + 1] = { path = prefix, ok = shell_run("mkdir " .. prefix) }
    end
    return steps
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
    text = "BandMusic 探针", text_color = 0xFFFFFF, text_font = font(22),
    w = width - 24, h = 34,
    align = { type = lvgl.ALIGN.TOP_MID, x_ofs = 0, y_ofs = 14 },
})
local body = lvgl.Label(root, {
    text = "探测中...", text_color = 0xBFD9FF, text_font = font(16),
    w = width - 24, h = height - 110,
    align = { type = lvgl.ALIGN.TOP_MID, x_ofs = 0, y_ofs = 54 },
})
local footer = lvgl.Label(root, {
    text = "", text_color = 0x8FA3BF, text_font = font(16),
    w = width - 24, h = 26,
    align = { type = lvgl.ALIGN.BOTTOM_MID, x_ofs = 0, y_ofs = -12 },
})

local pages, page_index, probing = {}, 1, true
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
    if probing or #pages == 0 then return end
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
        -- 无 Timer 时同步跑完（界面不会中途刷新，但结果照常分页）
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
            body:set { text = "探测中...\n" .. tostring(result),
                       text_color = 0xBFD9FF }
        end
    end
    local ok, created = pcall(lvgl.Timer, {
        period = 120, repeat_count = -1, paused = true,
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
    advance() -- 首次 resume 只发布第一个 checkpoint，让界面先画出来
    if timer then pcall(timer.resume, timer) end
end
if lvgl.EVENT and lvgl.EVENT.DELETE and rootbase.onevent then
    pcall(rootbase.onevent, rootbase, lvgl.EVENT.DELETE, function()
        if runner.cancel then runner.cancel() end
    end)
end

-- ---------- 探测主体 ----------
local function probe(cp)
    cp("SCRIPT_PATH")
    local script_path = SCRIPT_PATH
    local script_note
    if type(script_path) == "string" and script_path ~= "" then
        local data, err = read_all(script_path .. "main.lua")
        if data then
            script_note = "main.lua 可读, " .. #data .. " B"
        else
            script_note = "main.lua 读取失败: " .. tostring(err)
        end
    else
        script_note = "SCRIPT_PATH 为空/非字符串"
    end

    cp("shell 自检 (echo)")
    local echo_out, echo_err = shell_capture("echo bm-probe-ok")
    local shell_line
    if echo_out and echo_out:match("bm%-probe%-ok") then
        shell_line = "shell: OK (echo 重定向读回成功)"
    elseif shell_ok == false then
        shell_line = "shell: 不可用 (" .. shell_note .. ")"
    else
        shell_line = "shell: 异常 (" .. tostring(echo_err) .. ")"
    end

    cp("getprop")
    local fw_version = getprop("ro.build.version")
    local fw_build = getprop("ro.build.customer_version")

    cp("df /data")
    local df_out, df_err = shell_capture("df /data")
    local df_summary = "df: 无输出 (" .. tostring(df_err) .. ")"
    if df_out and df_out ~= "" then
        local picked = {}
        for line in (df_out .. "\n"):gmatch("([^\n]*)\n") do
            if line:match("%S") then picked[#picked + 1] = line end
        end
        if #picked > 0 then
            df_summary = "df: " .. picked[#picked]
            if #picked > 1 then
                df_summary = df_summary .. "\n  (" .. picked[1] .. ")"
            end
        end
    end

    local ls_targets = {
        "/data",
        "/data/app",
        "/data/app/com.firefly.bandmusic",
        "/data/app/com.firefly.bandmusic/files",
        "/data/app/com.firefly.bandmusic/data",
        "/data/quickapp",
        "/data/quickapp/app",
    }
    local ls_results = {}
    for i = 1, #ls_targets do
        cp("ls " .. ls_targets[i])
        local out, err = shell_capture("ls " .. ls_targets[i])
        ls_results[i] = { path = ls_targets[i], out = out, err = err }
    end

    local cand_results = {}
    for i = 1, #CANDIDATES do
        local cand = CANDIDATES[i]
        cp("写测 " .. cand.label)
        local steps = mkdir_p(cand.dir)
        local payload = "bandmusic-probe\n" .. cand.dir .. "\n"
        local probe_path = cand.dir .. "/" .. PROBE_NAME
        local wrote, write_err = write_all(probe_path, payload)
        local readback, read_err = nil, nil
        if wrote then readback, read_err = read_all(probe_path) end
        local ok = wrote and readback == payload
        local reason
        if ok then
            reason = "写入+读回校验通过（探针文件保留）"
        elseif not wrote then
            reason = "写失败: " .. tostring(write_err)
        else
            reason = "读回不一致/失败: " .. tostring(read_err)
        end
        cand_results[i] = {
            label = cand.label, dir = cand.dir, ok = ok,
            reason = reason, steps = steps,
        }
    end

    -- 首页汇总（须一屏放下：候选单行、全路径见明细页、长行截断）
    local function append_capped(dst, text, max_lines)
        local lines = wrap_text(text)
        for i = 1, math.min(#lines, max_lines) do
            dst[#dst + 1] = lines[i]
        end
        if #lines > max_lines then dst[#dst] = dst[#dst] .. "..." end
    end
    local summary = {}
    append_capped(summary, "SCRIPT_PATH: " .. tostring(script_path), 3)
    append_capped(summary, " " .. script_note, 2)
    append_capped(summary, shell_line, 2)
    if fw_version or fw_build then
        append_capped(summary, "固件: " .. tostring(fw_version)
            .. " / " .. tostring(fw_build), 2)
    end
    append_capped(summary, df_summary, 2)
    append_lines(summary, "候选目录写测:")
    for i = 1, #cand_results do
        local r = cand_results[i]
        append_lines(summary, (r.ok and "[OK]   " or "[FAIL] ")
            .. r.label .. " " .. r.dir:match("([^/]+/music)$"))
    end

    -- 明细页
    local detail = {}
    append_lines(detail, "== shell ==")
    append_lines(detail, shell_line)
    append_lines(detail, shell_note)
    append_lines(detail, "== df /data ==")
    append_lines(detail, df_out and truncate(df_out, 12, 1200)
        or ("无输出: " .. tostring(df_err)))
    for i = 1, #ls_results do
        local r = ls_results[i]
        append_lines(detail, "== ls " .. r.path .. " ==")
        if r.out and r.out ~= "" then
            append_lines(detail, truncate(r.out, 40, 1600))
        elseif r.out then
            append_lines(detail, "(空目录或无输出)")
        else
            append_lines(detail, "失败: " .. tostring(r.err))
        end
    end
    append_lines(detail, "== 候选目录明细 ==")
    for i = 1, #cand_results do
        local r = cand_results[i]
        append_lines(detail, (r.ok and "[OK] " or "[FAIL] ") .. r.label)
        append_lines(detail, " " .. r.dir)
        append_lines(detail, " " .. r.reason)
        if r.steps then
            for j = 1, #r.steps do
                append_lines(detail, " mkdir " .. r.steps[j].path .. ": "
                    .. (r.steps[j].ok and "ok" or "err(可能已存在)"))
            end
        else
            append_lines(detail, " mkdir: shell 不可用，未逐级建目录")
        end
    end

    local result_pages = { table.concat(summary, "\n") }
    local i = 1
    while i <= #detail do
        local chunk = {}
        for j = i, math.min(i + LINES_PER_PAGE - 1, #detail) do
            chunk[#chunk + 1] = detail[j]
        end
        result_pages[#result_pages + 1] = table.concat(chunk, "\n")
        i = i + LINES_PER_PAGE
    end
    return result_pages
end

run_work(probe, function(ok, result)
    probing = false
    if ok and type(result) == "table" then
        pages = result
        show_page(1)
    else
        pages = { "探测异常:\n" .. tostring(result)
            .. "\n\n请拍照反馈此页。" }
        show_page(1)
    end
end)
