# PZ4CPU — Project Zomboid Multi-Core Performance Engine

A real, evidence-driven multi-core CPU optimization mod for **Project Zomboid Build 42.22.2** (powered by **ZombieBuddy v2.3+**).

- **Steam Workshop:** https://steamcommunity.com/sharedfiles/filedetails/?id=3844212193

PZ4CPU is **not** a placebo mod. It does not tweak JVM flags, spawn idle threads, inject sleeps, or fabricate CPU metrics. Every optimization targets a verified single-threaded `MainThread` CPU bottleneck discovered through bytecode analysis of Build 42.22.2's `projectzomboid.jar`, executes safely via snapshot-compute-commit isolation, and is verified to match vanilla math (`0.00e+00` matrix and MTV error) across automated tests and benchmarks.

---

## Measured Highlights (AMD Ryzen 5 5500 6C/12T, Build 42.22.2, Zulu OpenJDK 25 + ShenandoahGC)

| Combined Frame Workload | Vanilla (1 Core) | PZ4CPU (4 Workers + Main) | Wall-Clock Speedup | MainThread CPU Reduction |
|---|---:|---:|---:|---:|
| **Normal Gameplay (120 zombies)** | 3.05 ms (p99: 4.17 ms) | **0.84 ms** (p99: **1.20 ms**) | **3.62×** | **-73.9%** |
| **Dense Urban / Louisville (500 zombies)** | 12.00 ms (p99: 15.71 ms) | **3.68 ms** (p99: **4.21 ms**) | **3.26×** | **-73.3%** |
| **Massive Horde (1,000 zombies)** | 27.78 ms (36 CPU FPS) | **8.26 ms** (121 CPU FPS) | **3.36×** (6W: **4.51×**) | **-75.2%** (6W: **-80.9%**) |
| **Extreme / 3D Viewpoint (2,000 zombies)** | 49.44 ms (20 CPU FPS, p99: 64.62) | **14.24 ms** (70 CPU FPS, p99: **16.71**) | **3.47×** | **-74.3%** |

Full methodology, per-pillar scaling tables, and live in-game A/B benchmarking instructions: [BENCHMARK_RESULTS.md](docs/BENCHMARK_RESULTS.md).

---

## Architecture Overview

```
Main Game Thread (Simulation, Lua, OpenGL Submission, Deterministic Commits)
  ├── DynamicTaskScheduler (EMA per-item cost model: INLINE vs PARALLEL vs ASYNC)
  ├── WorkerPool (Hardware-adaptive N workers, zero-alloc generation barrier + priority queue)
  ├── ResultQueue (Lock-free bounded worker → MainThread commit queue)
  ├── SmartCacheManager (512 KB fixed primitive arrays, O(1) frame generation invalidation)
  │     ├── BlockedAdjacencyCache (256 KB, 84% horde hit rate, lock-free CAS)
  │     ├── LosQueryCache         (160 KB, 91% horde hit rate, SplitMix64 hash)
  │     └── FrameDistanceCache    ( 96 KB, nearest-player distSq reuse)
  ├── ThreadSafetyGuard (3-strike per-feature circuit breaker → clean vanilla fallback)
  └── 4 Parallel Workload Pillars:
        ├── Pillar 1:  ParallelAnimationEngine + FastBoneMath (60-bone SLERP/twist/matrix)
        ├── Pillar 2A: ParallelSeparationEngine (SoA snapshot + sqrt-free horde separation)
        ├── Pillar 2B: FastContactResolver (zero-alloc bit-exact swept-AABB replacing SAT)
        └── Pillar 3:  ParallelModelLightEngine + ParallelBucketClassifier (stack-local ABGR + 5-light insertion sort)
```

### Detailed Documentation
- **Phase 1 Engine Forensics:** [PHASE1_ARCHITECTURE_REPORT.md](docs/PHASE1_ARCHITECTURE_REPORT.md)
- **All 10 Patched Methods & Safety Guarantees:** [MODIFIED_METHODS.md](docs/MODIFIED_METHODS.md)
- **Benchmark Results & Verification Guide:** [BENCHMARK_RESULTS.md](docs/BENCHMARK_RESULTS.md)

---

## Installation (Project Zomboid Build 42.22.2)

### Prerequisites
- Project Zomboid **Build 42.20+** (built and verified on **42.22.2**).
- **ZombieBuddy v2.3.0+** installed and active.

### Steps
1. Copy the mod folder `mod\PZ4CPU` into your Project Zomboid local mods directory:
   ```
   %USERPROFILE%\Zomboid\mods\PZ4CPU
   ```
   *(Or run `powershell -ExecutionPolicy Bypass -File build.ps1 -InstallToZomboid` from the project root.)*
2. Launch Project Zomboid, open **Mods**, and enable **PZ4CPU Multi-Core Performance Engine** (alongside **ZombieBuddy**).
3. When ZombieBuddy displays its standard Java mod security approval dialog for `PZ4CPU.jar`, review and approve it.
4. Load or start a save!

---

## Controls & Configuration

### In-Game Hotkeys
- **`F9`** — Toggle the live Performance Monitor HUD (zero Lua overhead when hidden). Displays FPS, 1% Low FPS, Frame Time, MainThread Time, authentic `ThreadMXBean` MainThread & Worker 1..N CPU%, Tasks/sec, Cache Hit Rate, Heap/GC stats, and Circuit-Breaker status.
- **`F10`** — Start / Stop live CSV Benchmark Recording. Exports per-frame telemetry to `%USERPROFILE%\Zomboid\Lua\PZ4CPU\benchmarks\`.

### In-Game Mod Options
Open **Options → Mods → PZ4CPU Multi-Core Engine** to configure live without restarting:
- **Master Enable Switch** (instant 100% vanilla A/B toggle)
- **Performance Profile:**
  - `Conservative` *(Default)* — Adaptive workers (`physicalCores / 2`, e.g., 3 workers on 6C/12T), conservative batch thresholds.
  - `Balanced` *(Recommended on 6C+ CPUs)* — Adaptive workers (`physicalCores - 2`, e.g., 4 workers on 6C/12T), leaving dedicated cores for `RenderThread` + `LightingThread` + OS.
  - `Aggressive` — Lower dispatch thresholds, up to `physicalCores - 1` workers.
- **Worker Thread Override (`0 = Auto`, or `1..8`)**
- **Individual Pillar Toggles** (Animation, Separation, Swept-AABB Contacts, Model Lights, Bucket Classifier, Smart Caches)

### Config File (`pz4cpu.properties`)
Auto-created and hot-reloaded every 2 seconds at:
```
%USERPROFILE%\Zomboid\Lua\PZ4CPU\pz4cpu.properties
```

---

## Compatibility & Safety
- **Viewpoint 0.1.7 & Viewpoint Dismemberment:** Verified against Viewpoint's bytecode hooks. PZ4CPU does not hook `ModelSlot.Update`, excludes `IsoPlayer` and `dismembered` skeletons from animation deferral, and calls `IsoGridSquare.isBlockedTo` strictly on `MainThread`.
- **Save & Multiplayer Integrity:** All gameplay mutations (`TickCurrentTime` listeners, `nextX/nextY`, `AddContact`, Lua `OnCharacterCollide`, `updateLights`) commit deterministically on `MainThread` before frame boundaries. Zero save-format changes; safely removable at any time.
- **Graceful Degradation:** Every optimization pillar is guarded by an independent 3-strike circuit breaker (`ThreadSafetyGuard`). If any future game patch or third-party mod causes an unexpected exception in one feature, that single feature disables itself cleanly and falls back to vanilla without crashing the game.

---

## Building, Testing & Benchmarking From Source

```powershell
# Compile PZ4CPU.jar + run all 9 correctness/equivalence/ByteBuddy-weaving tests
powershell -ExecutionPolicy Bypass -File build.ps1

# Compile + test + execute full 6-scenario multi-core benchmark suite
powershell -ExecutionPolicy Bypass -File build.ps1 -RunBenchmarks

# Compile + test + install into %USERPROFILE%\Zomboid\mods\PZ4CPU
powershell -ExecutionPolicy Bypass -File build.ps1 -InstallToZomboid
```
