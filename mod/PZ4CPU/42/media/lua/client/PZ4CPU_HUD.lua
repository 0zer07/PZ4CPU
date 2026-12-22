-- PZ4CPU Live Performance Monitor HUD & CSV Benchmark Recorder
-- Default hotkeys: F7 (Toggle HUD), Home (Toggle CSV Benchmark) — both rebindable in Mod Options.
-- Zero per-frame Lua overhead when hidden. Compatible with Isometric & Viewpoint 3D mode.

require "ISUI/ISUIElement"

local PZ4CPU_HUD = ISUIElement:derive("PZ4CPU_HUD")
local hudInstance = nil
local cachedLines = {}
local lastRefreshMs = 0
local REFRESH_INTERVAL_MS = 250

local function hasJavaBridge()
    return PZ4CPU ~= nil and type(PZ4CPU.getDashboardText) == "function"
end

local function keyLabel(code, fallback)
    if code == nil or code <= 0 then return "Unbound" end
    if getKeyName then
        local ok, name = pcall(getKeyName, code)
        if ok and name and name ~= "" then
            return tostring(name)
        end
    end
    return fallback
end

local function splitLines(str)
    local out = {}
    if not str then return out end
    for line in string.gmatch(str .. "\n", "(.-)\n") do
        if line ~= "" then
            out[#out + 1] = line
        end
    end
    return out
end

function PZ4CPU_HUD:new(x, y, width, height)
    local o = ISUIElement:new(x, y, width, height)
    setmetatable(o, self)
    self.__index = self
    o.x = x
    o.y = y
    o.width = width
    o.height = height
    o.anchorLeft = true
    o.anchorTop = true
    o.background = false
    -- Build 42 ISUIElement API: defer consume-mouse flag until instantiate() creates javaObject
    if o.setWantKeyEvents then o:setWantKeyEvents(false) end
    if o.setWantMouseEvents then o:setWantMouseEvents(false) else o.wantMouseEvents = false end
    return o
end

function PZ4CPU_HUD:prerender()
    if not hasJavaBridge() then return end

    local now = getTimestampMs()
    if (now - lastRefreshMs) >= REFRESH_INTERVAL_MS or #cachedLines == 0 then
        lastRefreshMs = now
        local text = PZ4CPU.getDashboardText()
        cachedLines = splitLines(text)
        local hudKey = (PZ4CPU_GetHudKey and PZ4CPU_GetHudKey()) or (Keyboard and Keyboard.KEY_F7) or 65
        local benchKey = (PZ4CPU_GetBenchKey and PZ4CPU_GetBenchKey()) or (Keyboard and Keyboard.KEY_HOME) or 199
        local hudName = keyLabel(hudKey, "F7")
        local benchName = keyLabel(benchKey, "HOME")
        if PZ4CPU.isBenchmarkRecording() then
            cachedLines[#cachedLines + 1] = "[REC] CSV Benchmark Recording Active (" .. benchName .. " to stop)"
        end
        cachedLines[#cachedLines + 1] = "Hotkeys: [" .. hudName .. "] Toggle HUD | [" .. benchName .. "] CSV Benchmark (Rebindable in Mod Options)"
    end

    local font = UIFont.Code or UIFont.Small
    local tm = getTextManager()
    local lineH = tm:getFontHeight(font) + 2
    local padX = 12
    local padY = 10
    local maxW = 380

    for i = 1, #cachedLines do
        local w = tm:MeasureStringX(font, cachedLines[i])
        if w + padX * 2 > maxW then
            maxW = w + padX * 2
        end
    end

    local boxH = (#cachedLines * lineH) + padY * 2
    self:setWidth(maxW)
    self:setHeight(boxH)

    -- Translucent dark backdrop + subtle cyan-slate border
    self:drawRect(0, 0, maxW, boxH, 0.80, 0.05, 0.07, 0.10)
    self:drawRectBorder(0, 0, maxW, boxH, 0.88, 0.25, 0.72, 0.92)

    local y = padY
    for i = 1, #cachedLines do
        local line = cachedLines[i]
        local r, g, b = 0.88, 0.92, 0.96
        if i == 1 then
            r, g, b = 0.35, 0.85, 1.0
        elseif string.find(line, "%[REC%]") then
            r, g, b = 1.0, 0.35, 0.35
        elseif string.find(line, "TRIPPED") then
            r, g, b = 1.0, 0.55, 0.25
        elseif string.find(line, "Top Spike") then
            r, g, b = 1.0, 0.68, 0.36
        elseif string.find(line, "Active Limiter:") or string.find(line, "Phases:") then
            r, g, b = 1.0, 0.88, 0.45
        elseif string.find(line, "Worker ") then
            r, g, b = 0.55, 0.95, 0.65
        elseif string.find(line, "Hotkeys:") then
            r, g, b = 0.62, 0.68, 0.76
        end
        self:drawText(line, padX, y, r, g, b, 1.0, font)
        y = y + lineH
    end
end

local function ensureHud()
    if hudInstance == nil or (hudInstance.isRemoved and hudInstance:isRemoved()) then
        hudInstance = PZ4CPU_HUD:new(16, 16, 440, 290)
        hudInstance:initialise()
        hudInstance:instantiate()
        if hudInstance.setCapture then
            hudInstance:setCapture(false)
        end
        if hudInstance.javaObject and hudInstance.javaObject.setAlwaysOnTop then
            hudInstance.javaObject:setAlwaysOnTop(true)
        end
        hudInstance:addToUIManager()
        hudInstance:setVisible(false)
    end
    return hudInstance
end

local function syncHudVisibility()
    if not hasJavaBridge() then return end
    local hud = ensureHud()
    local vis = PZ4CPU.isHudVisible()
    hud:setVisible(vis)
    if vis then
        if hud.bringToTop then hud:bringToTop() end
        lastRefreshMs = 0
    end
end

function PZ4CPU_SyncHudVisibility()
    if hudInstance ~= nil and not (hudInstance.isRemoved and hudInstance:isRemoved()) then
        syncHudVisibility()
    end
end

local function onKeyPressed(key)
    if not hasJavaBridge() or key == nil or key <= 0 then return end
    local hudKey = (PZ4CPU_GetHudKey and PZ4CPU_GetHudKey()) or (Keyboard and Keyboard.KEY_F7) or 65
    local benchKey = (PZ4CPU_GetBenchKey and PZ4CPU_GetBenchKey()) or (Keyboard and Keyboard.KEY_HOME) or 199

    if hudKey > 0 and key == hudKey then
        local vis = PZ4CPU.toggleHud()
        local hud = ensureHud()
        hud:setVisible(vis)
        if vis and hud.bringToTop then hud:bringToTop() end
        lastRefreshMs = 0
    elseif benchKey > 0 and key == benchKey then
        local started = PZ4CPU.toggleBenchmark("ingame")
        lastRefreshMs = 0
        local player = getSpecificPlayer(0)
        if player then
            local benchName = keyLabel(benchKey, "HOME")
            if started then
                player:Say("PZ4CPU Benchmark Recording STARTED (" .. benchName .. " to stop)")
            else
                player:Say("PZ4CPU Benchmark SAVED to Zomboid/pz4cpu-benchmarks/")
            end
        end
    end
end

local function onGameStart()
    syncHudVisibility()
end

Events.OnGameStart.Add(onGameStart)
Events.OnKeyPressed.Add(onKeyPressed)
