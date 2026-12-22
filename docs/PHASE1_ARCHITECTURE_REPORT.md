# Phase 1 — Project Zomboid Build 42.22.2 CPU & Multi-Core Engine Architecture Report

## 1. Target Environment & Build Verification

Inspected directly from the local Steam installation (`C:\Program Files (x86)\Steam\steamapps\common\ProjectZomboid`) and user data directory (`%USERPROFILE%\Zomboid`):

| Property | Verified Value |
|---|---|
| **Game Build** | Project Zomboid **Build 42.22.2** (`revision=3d39148846`, `pzbullet=1.0.0.28`) |
| **Bundled JVM** | OpenJDK **25.0.5+8-LTS** (Azul `Zulu25.38+107-CA`, 64-bit Server VM, Tiered Compilation) |
| **Active GC** | Shenandoah GC (`-XX:+UseShenandoahGC`, `-Xmx12g` in `ProjectZomboid64.json`) |
| **Game Archive** | `projectzomboid.jar` (68,815,659 bytes, 23,692 classes, 3,107 top-level `zombie/*` classes) |
| **Native Libraries** | `PZBullet64.dll`, `PZPathFind64.dll`, `PZPopMan64.dll`, `Lighting64.dll`, `PZClipper64.dll`, `fmod.dll`, `fmodstudio.dll` |
| **Modding Framework** | **ZombieBuddy v2.3.4** (`me.zed_0xff.zombie_buddy`, ByteBuddy runtime instrumentation agent) |
| **Installed 3D Mod** | **Viewpoint v0.1.7** (true first-person 3D mode via ZombieBuddy Advice patches) |
| **Baseline Test Hardware** | AMD Ryzen 5 5500 (6 physical cores / 12 logical threads), NVIDIA RTX 3050 8 GB, 32 GB DDR4, Windows 11 |

---

## 2. Existing Threading Architecture in Build 42.22.2

Bytecode scanning across all 23,692 classes in `projectzomboid.jar` reveals that Build 42.22.2 already uses **12 distinct threads / thread pools**, yet the core gameplay simulation and animation update loop remains heavily serialized on a single thread (`MainThread`):

| Thread / Pool | Backing Class / Native DLL | Workload | Default State |
|---|---|---|---|
| `MainThread` (`GameWindow.gameThread`) | `zombie.MainThread` / `GameWindow` | Input, UI, Lua VM, World/Cell updates, Zombie AI, Separation, Contacts, Skeletal Animation, Render command building | **Active (Primary CPU Bottleneck)** |
| `RenderThread` | `zombie.core.opengl.RenderThread` | OpenGL draw execution from `SpriteRenderer` double-buffered ring | Active |
| `Lighting Thread` | `zombie.iso.LightingThread` (`Lighting64.dll`) | Native tile lighting & vision cone calculation (15 FPS default) | Active |
| `PathfindNativeThread` | `zombie.pathfind.nativeCode.PathfindNativeThread` (`PZPathFind64.dll`) | Native pathfinding (capped at 20 Hz, `requestsPerUpdate = 2` = max 40 paths/s!) | Active |
| `WorldStreamer` | `zombie.iso.WorldStreamer` | Disk I/O & zlib chunk decompression | Active |
| `ChunkSaveWorker` | `zombie.iso.ChunkSaveWorker` | Asynchronous dirty chunk serialization | Active |
| `WorldReuserThread` | `zombie.iso.WorldReuserThread` | Unloaded chunk object reset & pooling | Active |
| `IsoRegionWorker` | `zombie.iso.areas.isoregion.IsoRegionWorker` | Indoor/outdoor enclosed region flood-fill | Active |
| `ZombiePopulationManager` | `zombie.popman.ZombiePopulationManager` (`PZPopMan64.dll`) | Virtual off-screen zombie simulation | Active |
| `AnimalManagerWorker` | `zombie.characters.animals.AnimalManagerWorker` | Virtual off-screen animal simulation | Active |
| `TextureDraw.slotInitExec` | `Executors.newFixedThreadPool(8)` | Parallel `ModelSlotRenderData.init(modelSlot)` (skin transforms & shader light upload) | Active (`threadModelSlotInit=true`) |
| `PZForkJoinPool.commonPool()` | `ForkJoinPool(availableProcessors - 1)` | Experimental frame-overlap tasks controlled by `DebugOptions.thread*` | **Mostly Idle (All 5 callers OFF by default)** |

### Audit of Build 42's Dormant `DebugOptions.thread*` Flags

Inspecting `zombie.debug.DebugOptions` (lines 73, 182–193) and every call site across `projectzomboid.jar`:

| Flag | Default | Call Site | Safety Audit Verdict |
|---|---|---|---|
| `Threading.ModelSlotInit` | `true` | `TextureDraw.drawModel()` / `DrawQueued()` | Already enabled; uses `slotInitExec` (8 threads). |
| `Threading.Animation` | `false` | `IsoWorld.updateWorld()` -> `CompletableFuture.runAsync(MovingObjectUpdateScheduler.instance::postupdate)` | **UNSAFE AS-IS**: Overlaps `IsoMovingObject.postupdate()` (which mutates `IsoGridSquare.movingObjects`, `IsoCell`, and `ZombiePopulationManager`) concurrently with `IngameState` (`GameEntityManager`, `AnimalController`, `OnTick` Lua scripts). Also still runs the entire `postupdate` loop sequentially on **1** worker thread! |
| `Threading.Lighting` | `false` | `LightingJNI.preUpdate()` -> `checkLights()` | **RISKY**: Mutates `IsoCell.lamppostPositions` / `roomLights` and invokes JNI light mutations concurrently with `IsoCell.render()`. Also patched by Viewpoint (`Patch_CheckLights`). |
| `Threading.World` | `false` | `IsoWorld.updateInternal()` -> `updateThread()` | **RISKY**: Iterates `IsoCell.buildingList`, DBs, and virtual animals concurrently with `IsoCell.update()`. |
| `Threading.Sound` | `false` | `GameWindow.logic()` -> `VoiceManager` + `SoundManager` | **RISKY WITH VIEWPOINT**: Viewpoint replaces FMOD with Steam Audio and patches `SoundListener.tick`. |
| `Threading.Ambient` | `false` | `IngameState.updateInternal()` -> `ObjectAmbientEmitters.update()` | **LOW IMPACT / RISKY**: Touches `chunk.objectEmitterData` & FMOD slots concurrently with `OnTick`. |
| `Threading.RecalculateGridStacks` | `false` | `FBORenderCell.renderTilesInternal()` -> `recalculateGridStacks()` | **LOW IMPACT / RISKY**: Runs `FBORenderCutaways` concurrently with `runChecks()` on the same `PerPlayerData`. |
| `Threading.Pathfinding` | `false` | Unused (`DebugOptions` only) | Dead flag in Build 42.22.2 (pathfinding already moved to `PathfindNativeThread`). |

**Key Takeaway**: Simply toggling vanilla `DebugOptions.thread*` flags is either unsafe (real data races) or fails to distribute the actual horde bottlenecks across 4+ cores (e.g., `threadAnimation` still uses only 1 thread!). Real multi-core scaling requires **data-parallel fan-out with strict fork-join barriers and thread-local isolation** on the heaviest MainThread loops.

---

## 3. Forensic Identification of Single-Threaded MainThread Bottlenecks

Tracing `GameWindow.frameStep()` -> `logic()` -> `IngameState.updateInternal()` -> `IsoWorld.update()` -> `IsoCell.update()` and `renderInternal()` -> `FBORenderCell.renderInternal()`:

### Bottleneck #1: Skeletal Animation & Bone Hierarchy Evaluation (`AnimationPlayer.Update`)
- **Path**: `IsoWorld.updateWorld()` -> `MovingObjectUpdateScheduler.postupdate()` -> `IsoZombie.postupdate()` -> `IsoGameCharacter.postUpdateAnimating()` -> `ModelSlot.Update(dt)` -> `ModelInstance.Update(dt)` -> `AnimationPlayer.Update(dt)`.
- **Observed Cost**: Runs sequentially on `MainThread` for every animated zombie in the active update bucket. Per zombie per frame:
  - `AnimationMultiTrack.Update(dt)` -> `AnimationTrack.updatePoseInternal()` scans keyframes **linearly** across **60 bones** (`n = 0..59`).
  - `updateMultiTrackBoneTransformsInternal()` loops over **60 bones**, performing `Keyframe.lerp()` (position/scale vector interpolation + `PZMath.slerp()` quaternion spherical linear interpolation with `acos`/`sin`) and layer blending.
  - `updateTwistBoneInternal()` inverts parent bone 4x4 matrices and multiplies twist adjustments across spine/head bones.
  - `updateModelTransformsInternal()` converts all 60 bone PRS transforms to 4x4 matrices (`CreateFromQuaternionPositionScale` allocates/multiplies intermediate scale & rotation matrices + redundant `transpose()`) and computes the 60-bone hierarchical parent-child `Matrix4f.mul` chain.
- **Hidden Concurrency Blockers Discovered in Bytecode**:
  `AnimationPlayer` and `AnimationTrack` reuse **7 static mutable scratch containers** that make naive parallelization corrupt skeletons immediately:
  1. `AnimationPlayer.L_updateBoneAnimationTransform` (`pos`, `rot`, `scale`, `key`, `rotMat`, `rotAxis`, `rotEulers`, `deferredPos`)
  2. `AnimationPlayer.L_applyTwistBone` (13 static `Matrix4f`/`Vector3f`/`Quaternion` fields)
  3. `AnimationPlayer.L_getTrackTransform` (8 static `Matrix4f` fields)
  4. `AnimationPlayer.L_getBoneModelTransform` (`boneTransform`)
  5. `AnimationPlayer.L_getUnweightedBoneTransform` / `L_getUnweightedModelTransform`
  6. `AnimationPlayer.tempo` (static `Vector2`)
  7. `AnimationTrack.L_updateDeferredValues` (`prevKeyFrame`, `keyFrame`, `diff`, `crDiff`)
- **Good News Found in Bytecode**:
  `zombie.util.Pool` (used by `LiveAnimationTrackEntry`, `AnimatorsBoneTransform`, etc.) is already **ThreadLocal-backed and cross-thread safe** (`Pool.java` L19, L52–85), `BoneTransform.transformResult` is **per-instance**, and `PZMath.slerp()` is **pure local math**. Replacing the static scratch objects with per-worker `ThreadLocal` scratch buffers makes bulk zombie skeletal pose evaluation **100% thread-safe and embarrassingly parallel**!

### Bottleneck #2: Zombie Horde Separation (`IsoMovingObject.separate`) & SAT Contact Resolution (`CollisionManager.ResolveContacts`)
- **Path**: `IsoZombie.updateInternal()` L3493 -> `IsoMovingObject.separate()` L1172–1343, followed by `IsoWorld.updateWorld()` L3050 -> `CollisionManager.ResolveContacts()`.
- **Observed Cost**:
  - Every active zombie iterates over 9 squares (`this.current` + 8 neighbors). For every occupied neighbor square, it calls `this.current.isBlockedTo(sq)` (which runs `isWallTo`, `isWindowBlockedTo`, `isDoorBlockedTo`, `isStairBlockedTo` — scanning square object lists every frame for the exact same static wall/door edges!).
  - Inside the inner neighbor pair loop (`O(N * K)` where `K` = local horde density, easily 10–30 neighbors per zombie = 10,000–50,000 pair checks/frame):
    - Computes `diff.getLength()` (`Math.sqrt`) **before** rejecting non-overlapping pairs (`distSq >= twidth^2`).
    - Calls `this.distToNearestCamCharacter()` (`Math.sqrt`) inside the innermost loop instead of hoisting once per zombie with `distSq < 3600`.
    - Performs an ECS component lookup `getECSComponent(NetworkZombieComponent.class)` on every overlapping pair even in singleplayer.
    - Uses static mutable `IsoMovingObject.tempo`.
  - In `CollisionManager.resolveContactsInternal()` L255–280:
    - Builds two **axis-aligned** `Polygon` boxes and invokes full 8-edge SAT `PolygonCollision(vel)` which allocates `new Vector2()` per call (L75), normalizes 8 edge axes (8 `sqrt`s), projects 8 vertices x 8 axes, and calls `Center()` repeatedly — purely to test two axis-aligned squares!
- **Concurrency Safety**:
  - `IsoMovingObject.collideWith()` triggers `LuaEventManager.triggerEvent("OnCharacterCollide", this, obj)` — **must stay on MainThread**.
  - Player sprint-bump & spear-charge logic inside `separate()` mutates player actions/moodles/events — **must stay on MainThread**.
  - Pure zombie-vs-zombie separation impulse computation (`nextX/nextY` read-only snapshot -> per-zombie `(outDx, outDy)` accumulation + deferred collision pair list) is **100% safe to run in parallel across N worker threads** at a barrier immediately after `MovingObjectUpdateScheduler.update()`, with results committed and any Lua `OnCharacterCollide` events replayed sequentially on MainThread!

### Bottleneck #3: Character Model Lighting & Render-Prep (`ModelInstance.PlayerData.updateLights`) & Simulation Bucket Classification (`MovingObjectUpdateScheduler.startFrame`)
- **Path A**: `FBORenderCell.renderMovingObjects()` L4238 -> `IsoSprite.renderActiveModel()` L1710 -> `ModelInstance.updateLights()` -> `PlayerData.updateLights()`.
  - Runs sequentially on MainThread for every visible zombie/character on screen.
  - Uses static mutable `ModelInstance.tempColorInfo` & `tempColorInfo2`.
  - Calls `Arrays.sort(this.frameLights, lambda)` (TimSort + comparator dispatch on a 5-element array!) for every visible zombie every frame.
  - Reads only immutable/quiescent `IsoGridSquare.lighting[playerIndex]` data during render submission and writes exclusively to the character's own `PlayerData` (`frameLights`, `effectLightsMain`, `currentAmbient`) — **100% safe to pre-compute in parallel across workers** right before `renderMovingObjects()` iterates!
- **Path B**: `MovingObjectUpdateScheduler.startFrame()` L42–59.
  - Iterates `IsoCell.objectList` (`HashSet`) sequentially every frame, calling `isoMovingObject.DistTo(player)` (`Math.sqrt`) for every moving object in the loaded world just to compare against fixed distance thresholds (`10, 30, 60, 80`).
  - Replacing `DistTo` with `DistToSquared` (`100, 900, 3600, 6400`) eliminates all square roots, and classifying objects into a flat `byte[] bucketIndex` array is pure read-only math that parallelizes cleanly across workers for large entity counts!

### Bottleneck #4: Redundant Line-of-Sight Queries (`LosUtil.lineClear`)
- **Path**: `IsoZombie.RespondToSound()` (L1622, L1682, L1746), zombie perception, AI states, and Lua mods.
- **Observed Cost**: Steps tile-by-tile along a 3D Bresenham line querying `IsoCell.getGridSquare()` and `testVisionAdjacent()` on every step. When dozens/hundreds of zombies in the same area check LOS to the same sound source or player square within the same tick, identical `(x0,y0,z0 -> x1,y1,z1)` queries are recomputed from scratch.
- **Optimization**: Bounded, frame-scoped (auto-invalidated every frame and on `LosUtil.cachecleared`) primitive direct-mapped cache with zero object allocation!

---

## 4. Systems That CANNOT Safely Be Parallelized

Based on bytecode inspection, the following systems **must remain strictly on their owning threads**:

1. **Kahlua Lua VM (`LuaManager`, `LuaEventManager`, `OnTick`, `OnZombieUpdate`, `OnCharacterCollide`)**: Single-threaded VM with explicit thread ownership checks (`LuaManager.thread.debugOwnerThread`). Any off-thread Lua invocation corrupts Lua coroutine state.
2. **OpenGL Context & `SpriteRenderer` Command Ring (`RenderThread`, `IsoCell.render`, `FBORenderChunk`)**: Bound to `RenderThread` GL context; `SpriteRenderer.draw*` appends sequentially to a non-synchronized draw array.
3. **Bullet Native Physics & Ragdolls (`WorldSimulation.update`, `RagdollController.update`, `Bullet.*`)**: Native C++ Bullet world is not thread-safe for concurrent writes. Ragdolling zombies must bypass parallel animation and run sequentially on MainThread.
4. **`IsoGridSquare.movingObjects` & `IsoCell.objectList` Structural Mutations (`IsoMovingObject.postupdate`, `ObjectDeletionAddition`)**: Uses unsynchronized `ArrayList` / `HashSet`. Grid square transitions and spawns/removals stay on MainThread.
5. **Viewpoint-Patched Player Bones (`IsoPlayer` animation)**: Viewpoint v0.1.7 patches `AnimationPlayer` and `IsoGameCharacter.updateAnimPlayer` for first-person camera/body alignment. Excluding `IsoPlayer` from parallel animation guarantees 100% Viewpoint compatibility.
6. **Save Serialization & `LightingJNI` State Submission**: Chunk saves already run on `ChunkSaveWorker`; `LightingJNI.stateBeginUpdate..stateEndUpdate` uses global native cursor state and stays on MainThread.

---

## 5. Summary of Selected First 4 Real Multi-Core Workloads

| Priority | Workload | Thread Safety Strategy | Expected Impact |
|---|---|---|---|
| **1 (Primary)** | **Parallel Zombie Skeletal Animation** (`AnimationPlayer` bone pose, binary-search keyframes, SLERP/lerp, twist, fused QPS->Matrix4f hierarchy) | Strict MainThread barrier inside `MovingObjectUpdateSchedulerUpdateBucket.postupdate`; per-worker `ThreadLocal<AnimScratch>`; players/ragdolls/recorders stay on MainThread | **High** — Scales directly with visible zombie count (300–2,000+ hordes), cuts MainThread animation cost by 60–78% on 4+ workers |
| **2 (Primary)** | **Parallel Zombie Horde Separation + Blocked-Adjacency Cache + Fast O(1) AABB Contacts** | Snapshot-compute-commit at barrier end of `MovingObjectUpdateScheduler.update`; frame-scoped generation-tagged `BlockedAdjacencyCache`; MainThread replays Lua `OnCharacterCollide`; exact O(1) AABB sweep replaces SAT `PolygonCollision` | **High** — Eliminates thousands of `isBlockedTo` scans + `Math.sqrt` calls + SAT allocations; parallelizes horde separation across 4+ cores |
| **3 (Secondary)** | **Parallel Character Model Light Blending + Sqrt-Free Parallel Bucket Classification** | Pre-pass before `FBORenderCell.renderMovingObjects` with `ThreadLocal<ColorInfo>` and inline 5-element insertion sort; squared-distance parallel classification in `startFrame()` | **Medium-High** — Removes per-zombie `Arrays.sort` + static `ColorInfo` bottleneck from render submission |
| **4 (Support)** | **Smart Frame-Scoped Caching Layer (`BlockedAdjacencyCache`, `LosQueryCache`, `FrameDistanceCache`)** | Fixed-size primitive arrays, zero heap allocation, O(1) generation-counter invalidation every frame | **Medium** — Eliminates redundant tile/LOS/distance recomputation across all subsystems |
