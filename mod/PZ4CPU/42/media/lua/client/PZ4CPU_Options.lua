-- PZ4CPU Build 42 Mod Options Integration
-- Allows toggling every subsystem, adjusting worker threads, and rebinding HUD/Benchmark hotkeys.
-- NOTE: Never include bare '%' characters in labels/tooltips (Build 42 Translator calls String.format).

local function hasJavaBridge()
    return PZ4CPU ~= nil and type(PZ4CPU.isEnabled) == "function"
end

local MODE_NAMES = { "CONSERVATIVE", "BALANCED", "AGGRESSIVE" }

local function modeIndexFromName(name)
    for i = 1, #MODE_NAMES do
        if MODE_NAMES[i] == name then return i end
    end
    return 2
end

local DEFAULT_HUD_KEY = (Keyboard and Keyboard.KEY_F7) or 65
local DEFAULT_BENCH_KEY = (Keyboard and Keyboard.KEY_HOME) or 199

local optHudKeyRef = nil
local optBenchKeyRef = nil

function PZ4CPU_GetHudKey()
    if optHudKeyRef and optHudKeyRef.getValue then
        local v = tonumber(optHudKeyRef:getValue())
        if v ~= nil then return v end
    end
    return DEFAULT_HUD_KEY
end

function PZ4CPU_GetBenchKey()
    if optBenchKeyRef and optBenchKeyRef.getValue then
        local v = tonumber(optBenchKeyRef:getValue())
        if v ~= nil then return v end
    end
    return DEFAULT_BENCH_KEY
end

local function initModOptions()
    if not PZAPI or not PZAPI.ModOptions then return end

    local options = PZAPI.ModOptions:create("PZ4CPU", "PZ4CPU Multi-Core Engine")
    options:addTitle("PZ4CPU Multi-Core Performance Engine v1.1.1")
    options:addDescription("Safely parallelizes zombie skeletal animation, horde separation, model lighting, spatial caches, and smooth map chunk streaming. Hotkeys default to F7 (HUD) and Home (CSV Benchmark) and can be changed below.")
    options:addSeparator()

    local initEnabled    = hasJavaBridge() and PZ4CPU.isEnabled() or true
    local initWorkers    = 0
    local initModeIdx    = hasJavaBridge() and modeIndexFromName(PZ4CPU.getPerformanceMode()) or 2
    local initHud        = hasJavaBridge() and PZ4CPU.isHudVisible() or false
    local initAnim       = hasJavaBridge() and PZ4CPU.isParallelAnimation() or true
    local initSep        = hasJavaBridge() and PZ4CPU.isParallelSeparation() or true
    local initContacts   = hasJavaBridge() and PZ4CPU.isFastContactResolver() or true
    local initLights     = hasJavaBridge() and PZ4CPU.isParallelModelLights() or true
    local initBuckets    = hasJavaBridge() and PZ4CPU.isParallelBuckets() or true
    local initChunkPacer = hasJavaBridge() and PZ4CPU.isChunkStreamPacer and PZ4CPU.isChunkStreamPacer() or true
    local initCaches     = hasJavaBridge() and PZ4CPU.isSmartCaches() or true

    local optEnabled  = options:addTickBox("enabled", "Enable Multi-Core Engine (Master Switch)", initEnabled, "Disabling falls back cleanly to full vanilla execution.")
    local optMode     = options:addComboBox("perfMode", "Performance Profile", "Conservative uses fewer workers; Balanced and Aggressive engage workers more readily across cores.")
    optMode:addItem("Conservative (Stable Default)", initModeIdx == 1)
    optMode:addItem("Balanced (Recommended for 6C+ CPUs)", initModeIdx == 2)
    optMode:addItem("Aggressive (Max Throughput)", initModeIdx == 3)

    local optWorkers  = options:addSlider("workerThreads", "Worker Thread Override (0 = Auto)", 0, 8, 1, initWorkers, "0 automatically sizes the worker pool to your CPU. Non-zero forces a specific worker thread count (1-8).")
    local optHud      = options:addTickBox("hudVisible", "Show Telemetry Overlay", initHud, "Displays real MainThread and Worker CPU utilization, FPS, 1-percent lows, MainThread phase timings, top spike hotspot, and cache hits.")

    optHudKeyRef      = options:addKeyBind("hudToggleKey", "Telemetry HUD Toggle Key", DEFAULT_HUD_KEY, "Key to show or hide the PZ4CPU performance overlay (default F7, avoids Viewpoint F8-F11 keys).")
    optBenchKeyRef    = options:addKeyBind("benchToggleKey", "CSV Benchmark Record Key", DEFAULT_BENCH_KEY, "Key to start or stop recording CSV benchmark data to Zomboid/pz4cpu-benchmarks/ (default Home).")

    options:addSeparator()
    options:addTitle("Individual Optimization Modules")

    local optAnim       = options:addTickBox("parallelAnim", "Pillar 1: Parallel Zombie Skeletal Animation", initAnim, "Offloads 60-bone keyframe/SLERP/twist/matrix evaluation for active zombies to worker threads (yields automatically to Viewpoint SkeletonPort when active).")
    local optSep        = options:addTickBox("parallelSep", "Pillar 2A: Parallel Horde Separation Physics", initSep, "Computes pairwise zombie-zombie separation impulses across worker threads.")
    local optContacts   = options:addTickBox("fastContacts", "Pillar 2B: Zero-Allocation Swept-AABB Contacts", initContacts, "Replaces SAT polygon allocation in CollisionManager.ResolveContacts with exact swept-AABB math.")
    local optLights     = options:addTickBox("parallelLights", "Pillar 3A: Parallel Model Lighting Pre-Pass", initLights, "Computes character model lighting and 5-light sorting in parallel before render submission.")
    local optBuckets    = options:addTickBox("parallelBuckets", "Pillar 3B: Parallel Bucket Classification", initBuckets, "Sqrt-free distance classification in MovingObjectUpdateScheduler.startFrame.")
    local optChunkPacer = options:addTickBox("chunkStreamPacer", "Pillar 5: Adaptive Chunk Stream Pacer (Map Loading)", initChunkPacer, "Spreads heavy map chunk ingestion smoothly across frames with look-ahead priority to reduce driving/exploration stutters (yields automatically to Viewpoint in 3D mode).")
    local optCaches     = options:addTickBox("smartCaches", "Pillar 4: Smart Spatial Caches (Adjacency / LOS / Distance)", initCaches, "Bounded cross-frame wall adjacency cache plus adaptive LOS and distance caches.")

    options.apply = function(self)
        if not hasJavaBridge() then return end
        PZ4CPU.setEnabled(optEnabled:getValue())
        local mIdx = optMode:getValue()
        PZ4CPU.setPerformanceMode(MODE_NAMES[mIdx] or "BALANCED")
        PZ4CPU.setWorkerThreads(math.floor(optWorkers:getValue() + 0.5))
        PZ4CPU.setHudVisible(optHud:getValue())
        PZ4CPU.setParallelAnimation(optAnim:getValue())
        PZ4CPU.setParallelSeparation(optSep:getValue())
        PZ4CPU.setFastContactResolver(optContacts:getValue())
        PZ4CPU.setParallelModelLights(optLights:getValue())
        PZ4CPU.setParallelBuckets(optBuckets:getValue())
        if PZ4CPU.setChunkStreamPacer then
            PZ4CPU.setChunkStreamPacer(optChunkPacer:getValue())
        end
        PZ4CPU.setSmartCaches(optCaches:getValue())
        if PZ4CPU_SyncHudVisibility then
            PZ4CPU_SyncHudVisibility()
        end
    end
end

initModOptions()
