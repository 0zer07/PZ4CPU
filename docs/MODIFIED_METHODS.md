# PZ4CPU — Complete Registry of Modified / Patched Methods

> **Target Build:** Project Zomboid **Build 42.22.2** (`revision=3d39148846`, `projectzomboid.jar` 68.8 MB)  
> **Patch Framework:** ZombieBuddy `v2.3.4` (`@Patch` → ByteBuddy `Advice` in exact package `com.pz4cpu`)  
> **Chaining & Safety:** Every patch uses non-destructive ByteBuddy `Advice` (`@Patch.OnEnter` / `@Patch.OnExit`), stacks cleanly with other ZombieBuddy mods (including **Viewpoint 0.1.7** and **Viewpoint Dismemberment**), supports independent runtime toggle, and is isolated by a per-feature 3-strike circuit breaker (`ThreadSafetyGuard`) that reverts immediately to 100% vanilla execution on any unexpected error.

---

## Summary Table of All 14 Patched Methods

| # | Target Class | Target Method Signature | Patch Class (`com.pz4cpu.*`) | Hook Type | Pillar / Feature | Can Skip Vanilla? | Thread Execution | Circuit Breaker Feature |
|---|---|---|---|---|---|---|---|---|
| 1 | `zombie.GameWindow` | `private static void frameStep()` | `Patch_FrameLifecycle` | `@OnEnter` + `@OnExit` | Lifecycle & Telemetry | No | MainThread | N/A (Always safe) |
| 2 | `zombie.MovingObjectUpdateSchedulerUpdateBucket` | `public void postupdate(int)` | `Patch_MovingObjectPostUpdate` | `@OnEnter` + `@OnExit` | Pillar 1: Parallel Animation | No | MainThread + Workers (barrier) | `PARALLEL_ANIMATION` |
| 3 | `zombie.core.skinnedmodel.animation.AnimationPlayer` | `public void Update(float)` (`strictMatch=true`) | `Patch_AnimationPlayerUpdate` | `@OnEnter(skipOn=true)` | Pillar 1: Parallel Animation | Yes (eligible `IsoZombie` only; yields to Viewpoint `SkeletonPort` if active) | MainThread `TickCurrentTime`, Workers pose/matrix | `PARALLEL_ANIMATION` |
| 4 | `zombie.MovingObjectUpdateScheduler` | `public void startFrame()` | `Patch_MovingObjectStartFrame` | `@OnEnter(skipOn=true)` | Pillar 3B: Bucket Classifier | Yes (when enabled & healthy) | MainThread + Workers (barrier) | `PARALLEL_BUCKETS` |
| 5 | `zombie.MovingObjectUpdateScheduler` | `public void update()` | `Patch_MovingObjectUpdate` | `@OnEnter` + `@OnExit` | Pillar 2A: Parallel Separation | No | MainThread + Workers (barrier) | `PARALLEL_SEPARATION` |
| 6 | `zombie.iso.IsoMovingObject` | `public void separate()` | `Patch_ZombieSeparate` | `@OnEnter(skipOn=true)` | Pillar 2A: Parallel Separation | Yes (active `IsoZombie` only) | Deferred to barrier in #5 | `PARALLEL_SEPARATION` |
| 7 | `zombie.CollisionManager` | `public void ResolveContacts()` | `Patch_CollisionContacts` | `@OnEnter(skipOn=true)` | Pillar 2B: Swept-AABB Contacts | Yes (when enabled & healthy) | Inline (<1,500) / Workers (≥1,500) | `FAST_CONTACTS` |
| 8 | `zombie.iso.fboRenderChunk.FBORenderCell` | `private void renderMovingObjects()` | `Patch_RenderMovingObjects` | `@OnEnter` + `@OnExit` | Pillar 3A: Parallel Model Lights | No | MainThread + Workers (barrier) | `PARALLEL_MODEL_LIGHTS` |
| 9 | `zombie.core.skinnedmodel.model.ModelInstance` | `public void updateLights()` | `Patch_ModelInstanceUpdateLights` | `@OnEnter(skipOn=true)` | Pillar 3A: Parallel Model Lights | Yes (only if precomputed this pass) | MainThread O(1) stamp check | `PARALLEL_MODEL_LIGHTS` |
| 10 | `zombie.iso.LosUtil` | `public static TestResults lineClear(IsoCell, int, int, int, int, int, int, boolean, int)` (`strictMatch=true`) | `Patch_LosLineClear` | `@OnEnter(skipOn=true)` + `@OnExit` | Pillar 4: Adaptive LOS Cache | Yes (on same-frame hit; auto-bypasses when hit rate <15%) | MainThread only | `LOS_CACHE` |
| 11 | `zombie.iso.IsoChunkMap` | `public void update()` | `Patch_ChunkMapUpdate` | `@OnEnter` + `@OnExit` | Pillar 5: Chunk Stream Pacer & Phase Timer | No | MainThread only | `CHUNK_PACER` |
| 12 | `zombie.util.CappedConcurrentQueue` | `public T poll()` | `Patch_ChunkQueuePoll` | `@OnEnter(skipOn=true)` + `@OnExit` | Pillar 5: Chunk Stream Pacer | Yes (only `IsoChunk.loadGridSquare` inside #11 when Viewpoint `ChunkLoads` is inactive) | MainThread only | `CHUNK_PACER` |
| 13 | `zombie.iso.IsoCell` | `public void update()` | `Patch_CellUpdateTiming` | `@OnEnter` + `@OnExit` | MainThread Phase Profiler | No | MainThread only | N/A (Read-only timer) |
| 14 | `zombie.GameWindow` | `protected static void renderInternal()` | `Patch_GameRenderTiming` | `@OnEnter` + `@OnExit` | MainThread Phase Profiler | No | MainThread only | N/A (Read-only timer) |

*(Plus 1 Lua API class in `com.pz4cpu`: `PZ4CPULuaApi` annotated with `@Exposer.LuaClass(name = "PZ4CPU")` for live HUD telemetry, Mod Options, and CSV benchmark recording.)*

---

## Detailed Per-Method Specification

### 1. `zombie.GameWindow.frameStep()` — `Patch_FrameLifecycle`
- **Purpose:** Marks exact start and end of each MainThread game frame.
- **OnEnter:** Records frame start timestamp, triggers O(1) generation bump across `SmartCacheManager` (`BlockedAdjacencyCache`, `LosQueryCache`, `FrameDistanceCache`), checks `LosUtil.cachecleared` flags, drains any pending asynchronous `ResultQueue` callbacks on MainThread, and checks `pz4cpu.properties` mtime (every 2 seconds) for live hot-reload.
- **OnExit:** Computes frame duration, updates rolling FPS / 1% low / spike counters, samples authentic JVM `ThreadMXBean` CPU time every 250 ms, and emits CSV rows when `BenchmarkRecorder` (`F10`) is active.
- **Safety:** Never skips or alters `frameStep()` control flow.

### 2. `zombie.MovingObjectUpdateSchedulerUpdateBucket.postupdate(int)` — `Patch_MovingObjectPostUpdate`
- **Purpose:** Brackets the per-bucket `IsoMovingObject.postupdate()` loop so eligible zombie skeletal updates can be batched and evaluated in parallel before `postupdate(int)` returns.
- **OnEnter:** Calls `ParallelAnimationEngine.beginBucket()`.
- **OnExit:** Calls `ParallelAnimationEngine.flushBucket()`, blocking at the zero-allocation generation barrier until all worker slices finish computing bone matrices (`modelTransforms`, `boneTransforms`, `deferredMovement`, `angle`, `twistAngle`).
- **Safety:** Guarantees every zombie's skeleton is 100% complete before any subsequent render, attachment, ragdoll, or Lua code executes.

### 3. `zombie.core.skinnedmodel.animation.AnimationPlayer.Update(float)` — `Patch_AnimationPlayerUpdate`
- **Overload Matching:** Uses `strictMatch = true` with `@Patch.Argument(0) float deltaT` so ONLY the 1-arg `Update(float)` overload is patched (`Update()` 0-arg is untouched).
- **Behavior:**
  - Checks eligibility strictly: **ONLY standard `IsoZombie` instances** with `updateBones == true`, `parentPlayer == null`, `!isRecording()`, `dismembered.isEmpty()`, `isReady()`, `!isRagdolling()`, `sharedSkeleAnimationRepo == null`, empty `reparentedBoneBindings`, non-ragdoll tracks, no `trackTimeToVariable`, and no `poseAdjustments`.
  - All excluded entities (`IsoPlayer`, animals, vehicles, ragdolling/dismembered/reparented/recorded zombies) immediately return `false` and execute vanilla `AnimationPlayer.Update(float)` unmodified on MainThread.
  - For eligible zombies: executes `AnimationTrack.TickCurrentTime(deltaT)` **synchronously on MainThread** (preserving deterministic `IAnimListener` event dispatch order), appends `(ap, deltaT)` to the batch buffer, and returns `true` so `flushBucket()` computes the 60-bone pose/SLERP/twist/matrix math across worker threads via `FastBoneMath` (zero shared static scratch; `0.00e+00` verified matrix error vs vanilla).
- **Viewpoint 0.1.7 & Dismemberment Compatibility:** Viewpoint hooks `ModelSlot.Update` (NOT `AnimationPlayer.Update(float)`) and customizes player/dismembered bones. By keeping `ModelSlot.Update` untouched and excluding `IsoPlayer` + `dismembered` zombies, Viewpoint remains 100% intact.

### 4. `zombie.MovingObjectUpdateScheduler.startFrame()` — `Patch_MovingObjectStartFrame`
- **Purpose:** Replaces the single-threaded loop calling `IsoMovingObject.DistTo(player)` (which invokes `Math.sqrt` per entity per player) with `ParallelBucketClassifier`.
- **Behavior:** Reads local player positions once, computes minimum squared distance (`dx² + dy²`) without `Math.sqrt` (parallelized across workers when object count exceeds threshold), populates `FrameDistanceCache`, and writes exact vanilla `UpdateSchedulerSimulationLevel` buckets (`SIXTEENTH`, `EIGHTH`, `QUARTER`, `HALF`, `FULL`).
- **Fallback:** Returns `false` if disabled, unhealthy, or on server/multiplayer edge case (`!IsoPlayer.hasInstance()`), falling back to vanilla `startFrame()`.

### 5. `zombie.MovingObjectUpdateScheduler.update()` — `Patch_MovingObjectUpdate`
- **Purpose:** Brackets moving object updates so active zombie separation runs in a single snapshot-compute-commit multi-core barrier right before `CollisionManager.ResolveContacts()`.
- **OnEnter:** Calls `ParallelSeparationEngine.beginUpdate()`.
- **OnExit:** Calls `ParallelSeparationEngine.flushUpdate()`:
  1. **Snapshot Phase (MainThread):** Copies zombie positions/radii into flat SoA arrays and pre-warms each unique occupied tile's 8-direction `blockedMask` via `BlockedAdjacencyCache` (calling `IsoGridSquare.isBlockedTo` ONLY on MainThread — 100% compatible with Viewpoint's `Patch_BlockedTo`!).
  2. **Compute Phase (Workers + MainThread):** Evaluates pairwise separation across contiguous slices with sqrt-free early rejection (`distSq >= twidth²`), writing only to per-index output arrays and per-worker deferred contact/collision lists.
  3. **Commit Phase (MainThread):** Deterministically applies `nextX/nextY`, sets `wasSeparated`, invokes `CollisionManager.instance.AddContact(...)`, and dispatches Lua `OnCharacterCollide` events on MainThread.

### 6. `zombie.iso.IsoMovingObject.separate()` — `Patch_ZombieSeparate`
- **Behavior:** Only active, non-player `IsoZombie` instances inside an active `MovingObjectUpdateScheduler.update()` bracket defer into `ParallelSeparationEngine` and return `true`.
- **Excluded Entities:** `IsoPlayer`, `IsoAnimal`, `IsoPushableObject`, `BaseVehicle`, and any out-of-bracket callers return `false` and run vanilla `separate()` immediately on MainThread (preserving sprint bump, spear charge, tripping, and PvP logic).

### 7. `zombie.CollisionManager.ResolveContacts()` — `Patch_CollisionContacts`
- **Purpose:** Replaces vanilla `CollisionManager.PolygonCollision(vel)` (which builds two 4-edge `Polygon` objects, performs 8-edge SAT projection with 8 `normalize()` sqrts, and heap-allocates `new Vector2()` per contact pair) with `FastContactResolver.solveSweptAABB(...)`.
- **Behavior:** Preserves exact pushable-object connected-list impulse averaging on MainThread, computes mathematically bit-exact (`0.00e+00` MTV error across 20,000 test cases) zero-allocation swept-AABB resolution (inline when `< ~1,500` contacts, parallel across workers for massive contact bursts), and commits impulses + audio/manager hooks on MainThread.

### 8. `zombie.iso.fboRenderChunk.FBORenderCell.renderMovingObjects()` — `Patch_RenderMovingObjects`
- **Purpose:** Runs a parallel pre-pass (`ParallelModelLightEngine.precomputeVisibleModelLights()`) updating `ModelInstance.PlayerData` light blending, stack-local bilinear ABGR ambient interpolation (replacing `IsoGridSquare.interpolateLight`'s 7 static `Color` scratch fields!), and inline 5-element insertion sort (replacing `Arrays.sort(frameLights, lambda)`) for visible on-screen characters before sequential OpenGL render submission begins.
- **OnExit:** Clears the active pass flag (`endMovingObjectsPass()`).

### 9. `zombie.core.skinnedmodel.model.ModelInstance.updateLights()` — `Patch_ModelInstanceUpdateLights`
- **Purpose:** O(1) check against the identity-stamp table populated in #8 (`consumeIfAlreadyUpdated(self)`). If this `ModelInstance` was already light-updated during the current `renderMovingObjects()` pass, skips redundant MainThread recalculation (`return true`). Otherwise runs vanilla `updateLights()` unchanged (`return false`).

### 10. `zombie.iso.LosUtil.lineClear(IsoCell, int, int, int, int, int, int, boolean, int)` — `Patch_LosLineClear`
- **Overload Matching:** Uses `strictMatch = true` with `@Patch.Argument(0..8)` so ONLY the 9-arg implementation is hooked (the 8-arg overload delegates directly into the 9-arg overload and benefits automatically).
- **Behavior:**
  - `@OnEnter(skipOn = true)`: On MainThread, checks `LosQueryCache` (160 KB fixed primitive table, 64-bit SplitMix64 avalanche hash, invalidated O(1) every frame AND whenever `LosUtil.cachecleared` triggers). On cache hit, stores result in `@Patch.Local("pz4cpuCached")` and skips redundant 3D Bresenham traversal.
  - `@OnExit`: On cache hit, writes cached value to `@Patch.Return(readOnly = false)`; on cache miss, stores the freshly computed `LosUtil.TestResults` into `LosQueryCache`.
- **Thread Safety:** Strictly MainThread-only (`guard.isMainThread()` check); non-MainThread callers bypass the cache completely and execute vanilla `lineClear`.

---

## Non-Patched Private Access Bindings (`VarHandle` / `MethodHandle`)

To avoid invasive bytecode modifications to inner classes, two subsystems bind private Build 42.22.2 fields/methods once at startup via `MethodHandles.privateLookupIn` (and trip gracefully to vanilla fallback if any future PZ update renames a field):
- `AnimReflectionBridge`: `AnimationPlayer.{skinningData, boneTransforms, modelTransforms, twistBones, counterRotationBone, reparentedBoneBindings, sharedSkeleAnimationRepo, boneTransformsNeedFirstFrame, angle, targetAngle, twistAngle, targetTwistAngle, shoulderTwistAngle, shoulderTwistWeight, excessTwist, maxTwistAngle, characterAllowsTwist, deferredMovement, deferredMovementFromRagdoll, deferredAngleDelta, deferredRotationWeight, updateTrackEntries}` and `AnimationTrack.{pose, deferredPoseSpan, deferredMotion, poseAdjustments, isInitialAdjustmentCalculated, TickCurrentTime(float), updateKeyframes(...)}`.
- `ParallelModelLightEngine`: `ModelInstance.PlayerData.{frameLights, chosenLights, targetAmbient, pool}`.
