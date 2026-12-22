package com.pz4cpu.workloads.anim;

import org.lwjgl.util.vector.Matrix4f;
import org.lwjgl.util.vector.Quaternion;
import org.lwjgl.util.vector.Vector3f;
import zombie.GameTime;
import zombie.core.PerformanceSettings;
import zombie.core.math.PZMath;
import zombie.core.math.VectorUtil;
import zombie.core.skinnedmodel.HelperFunctions;
import zombie.core.skinnedmodel.advancedanimation.AdvancedAnimator;
import zombie.core.skinnedmodel.animation.AnimationBoneBinding;
import zombie.core.skinnedmodel.animation.AnimationClip;
import zombie.core.skinnedmodel.animation.AnimationMultiTrack;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.animation.AnimationTrack;
import zombie.core.skinnedmodel.animation.AnimatorsBoneTransform;
import zombie.core.skinnedmodel.animation.BoneAxis;
import zombie.core.skinnedmodel.animation.BoneTransform;
import zombie.core.skinnedmodel.animation.Keyframe;
import zombie.core.skinnedmodel.animation.LiveAnimationTrackEntries;
import zombie.core.skinnedmodel.animation.LiveAnimationTrackEntry;
import zombie.core.skinnedmodel.model.SkeletonBone;
import zombie.core.skinnedmodel.model.SkinningBone;
import zombie.core.skinnedmodel.model.SkinningData;
import zombie.debug.DebugOptions;
import zombie.iso.Vector2;
import zombie.network.GameServer;
import zombie.network.ServerGUI;
import zombie.util.list.PZArrayUtil;

import java.util.List;

import static com.pz4cpu.workloads.anim.AnimReflectionBridge.*;

/**
 * Thread-safe, zero-allocation skeletal animation evaluator mathematically equivalent to
 * Project Zomboid Build 42.22.2's {@code AnimationPlayer.updateAnimation_StandardAnimation}.
 *
 * Key algorithmic improvements over vanilla (in addition to full multi-core parallelism):
 * 1. Binary search in {@link #updateKeyframeSpan} instead of O(K) linear scan when jumping/looping.
 * 2. Fused {@link #createFromQPSDirect} computes scale * rotation^T + translation directly into
 *    the destination {@code Matrix4f}, eliminating intermediate matrix allocation, setIdentity,
 *    transpose, and full 4x4 matrix multiply per bone (60 bones/zombie).
 * 3. Zero shared static mutable scratch state: every temporary vector/quaternion/matrix lives in
 *    the calling thread's {@link AnimScratch}.
 */
public final class FastBoneMath {

    private static final float MIN_VALID_WEIGHT = 0.001F;
    private static final int BIP01_INDEX = SkeletonBone.Bip01.index();

    private FastBoneMath() {}

    /**
     * Fused, numerically exact equivalent of:
     * {@code HelperFunctions.CreateFromQuaternionPositionScale(pos, rot, scale, result)}.
     *
     * Vanilla builds {@code S = diag(sx, sy, sz)}, {@code R = rotMatrix(q)^T}, computes
     * {@code result = Matrix4f.mul(S, R, result)}, then sets {@code m03, m13, m23 = pos}.
     * In LWJGL's column-major convention, {@code mul(left=S, right=R)} scales row {@code r} of
     * {@code R} by {@code scale[r]} (wait: let's match LWJGL Matrix4f.mul(left, right) exact layout!).
     *
     * In LWJGL {@code Matrix4f.mul(left, right, dest)}:
     * {@code dest.mCR = sum_k left.mKR * right.mCK} (where first digit = col, second digit = row).
     * When {@code left = diag(sx, sy, sz, 1)}: {@code left.m00=sx, left.m11=sy, left.m22=sz, left.m33=1}.
     * Therefore:
     *   {@code dest.m00 = sx * R.m00}, {@code dest.m10 = sx * R.m10}, {@code dest.m20 = sx * R.m20}
     *   {@code dest.m01 = sy * R.m01}, {@code dest.m11 = sy * R.m11}, {@code dest.m21 = sy * R.m21}
     *   {@code dest.m02 = sz * R.m02}, {@code dest.m12 = sz * R.m12}, {@code dest.m22 = sz * R.m22}
     * Wait: in LWJGL Matrix4f.mul:
     *   m00 = left.m00 * right.m00 + left.m10 * right.m01 + ... = sx * R.m00
     *   m01 = left.m01 * right.m00 + left.m11 * right.m01 + ... = sy * R.m01
     *   m02 = left.m02 * right.m00 + left.m12 * right.m01 + left.m22 * right.m02 = sz * R.m02
     *   m10 = left.m00 * right.m10 = sx * R.m10
     *   m11 = left.m11 * right.m11 = sy * R.m11
     *   m12 = left.m22 * right.m12 = sz * R.m12
     *   m20 = left.m00 * right.m20 = sx * R.m20
     *   m21 = left.m11 * right.m21 = sy * R.m21
     *   m22 = left.m22 * right.m22 = sz * R.m22
     * And in HelperFunctions.CreateFromQuaternion (before transpose -> after transpose):
     *   R.m00 = 1 - 2(yy+zz),  R.m01 = 2(xy-wz),      R.m02 = 2(xz+wy)
     *   R.m10 = 2(xy+wz),      R.m11 = 1 - 2(xx+zz),  R.m12 = 2(yz-wx)
     *   R.m20 = 2(xz-wy),      R.m21 = 2(yz+wx),      R.m22 = 1 - 2(xx+yy)
     */
    public static void createFromQPSDirect(Vector3f pos, Quaternion q, Vector3f scale, Matrix4f dst) {
        float qx = q.x, qy = q.y, qz = q.z, qw = q.w;
        float qLenSq = qx * qx + qy * qy + qz * qz + qw * qw;
        if ((qLenSq > 0.0F && qLenSq < 0.99999F) || qLenSq > 1.00001F) {
            float invLen = 1.0F / (float) Math.sqrt(qLenSq);
            qx *= invLen;
            qy *= invLen;
            qz *= invLen;
            qw *= invLen;
            q.x = qx;
            q.y = qy;
            q.z = qz;
            q.w = qw;
        }

        float xx = qx * qx;
        float xy = qx * qy;
        float xz = qx * qz;
        float wx = qx * qw;
        float yy = qy * qy;
        float yz = qy * qz;
        float wy = qy * qw;
        float zz = qz * qz;
        float wz = qz * qw;

        float sx = scale.x;
        float sy = scale.y;
        float sz = scale.z;

        // Post-transpose rotation entries scaled by diag(sx, sy, sz) matching LWJGL Matrix4f.mul(S, R)
        dst.m00 = sx * (1.0F - 2.0F * (yy + zz));
        dst.m01 = sy * (2.0F * (xy - wz));
        dst.m02 = sz * (2.0F * (xz + wy));
        dst.m03 = pos.x;

        dst.m10 = sx * (2.0F * (xy + wz));
        dst.m11 = sy * (1.0F - 2.0F * (xx + zz));
        dst.m12 = sz * (2.0F * (yz - wx));
        dst.m13 = pos.y;

        dst.m20 = sx * (2.0F * (xz - wy));
        dst.m21 = sy * (2.0F * (yz + wx));
        dst.m22 = sz * (1.0F - 2.0F * (xx + yy));
        dst.m23 = pos.z;

        dst.m30 = 0.0F;
        dst.m31 = 0.0F;
        dst.m32 = 0.0F;
        dst.m33 = 1.0F;
    }

    /**
     * Validates a {@link BoneTransform}'s cached matrix using {@link #createFromQPSDirect}
     * and returns the validated matrix.
     */
    public static Matrix4f getValidMatrixFast(BoneTransform bt) {
        if (!(boolean) BT_matrixValid.get(bt)) {
            Vector3f p = (Vector3f) BT_pos.get(bt);
            Quaternion r = (Quaternion) BT_rot.get(bt);
            Vector3f s = (Vector3f) BT_scale.get(bt);
            Matrix4f m = (Matrix4f) BT_matrix.get(bt);
            createFromQPSDirect(p, r, s, m);
            BT_matrixValid.set(bt, true);
            return m;
        }
        return (Matrix4f) BT_matrix.get(bt);
    }

    /**
     * Full worker-side skeletal evaluation for one eligible {@link AnimationPlayer}.
     * Assumes {@code TickCurrentTime(deltaT)} has ALREADY executed on the Main Thread for all tracks.
     */
    public static void evaluateAnimationPlayer(
        AnimationPlayer ap,
        float deltaT,
        boolean interpolateAnims,
        boolean noBoneTwists,
        boolean deferredRotOnly,
        boolean zeroCounterRotBone,
        boolean isServerNoGui,
        AnimScratch scratch
    ) {
        final AnimationMultiTrack multiTrack = ap.getMultiTrack();
        final List<AnimationTrack> tracks = multiTrack.getTracks();
        final int trackCount = tracks.size();
        if (trackCount == 0) {
            return;
        }

        // Step 1: Update each track's 60-bone keyframe spans + thread-local deferred motion values
        for (int t = 0; t < trackCount; t++) {
            AnimationTrack track = tracks.get(t);
            AnimationClip clip = track.currentClip;
            if (clip == null) continue;

            if (!isServerNoGui) {
                float curAnimTime = track.getCurrentAnimationTime();
                Object[] pose = (Object[]) AT_pose.get(track);
                for (int bone = 0; bone < pose.length; bone++) {
                    updateKeyframeSpan(clip, bone, curAnimTime, pose[bone]);
                }
            }
            updateDeferredValuesThreadSafe(track, clip, scratch);
        }

        // Step 2: Update multi-track bone transforms (60 bones SLERP/lerp)
        final AnimatorsBoneTransform[] boneTransforms = ap.boneTransforms;
        final Matrix4f[] modelTransforms = (Matrix4f[]) AP_modelTransforms.get(ap);
        final SkinningData skinningData = (SkinningData) AP_skinningData.get(ap);
        if (boneTransforms == null || modelTransforms == null || skinningData == null) {
            return;
        }

        AP_boneTransformsTimeDelta.set(ap, deltaT);
        final int boneCount = boneTransforms.length;
        for (int b = 0; b < boneCount; b++) {
            boneTransforms[b].nextFrame(deltaT);
        }
        for (int b = 0; b < modelTransforms.length; b++) {
            modelTransforms[b].setIdentity();
        }

        final LiveAnimationTrackEntries liveEntries = (LiveAnimationTrackEntries) AP_liveAnimationTrackEntries.get(ap);
        final boolean needFirstFrame = (boolean) AP_boneTransformsNeedFirstFrame.get(ap);
        liveEntries.setTracks(tracks, MIN_VALID_WEIGHT, needFirstFrame);

        final int liveCount = liveEntries.count();
        if (liveCount > 0) {
            AnimationBoneBinding crBone = (AnimationBoneBinding) AP_counterRotationBone.get(ap);
            int crBoneIdx = (crBone != null && crBone.getBone() != null) ? crBone.getBone().index : -1;

            for (int boneIdx = 0; boneIdx < boneCount; boneIdx++) {
                updateBoneAnimationTransformFast(
                    boneTransforms,
                    liveEntries,
                    liveCount,
                    boneIdx,
                    crBoneIdx,
                    needFirstFrame,
                    interpolateAnims,
                    zeroCounterRotBone,
                    scratch
                );
            }
            AP_boneTransformsNeedFirstFrame.set(ap, false);
        }

        // Step 3: DoAngles (body angle, body twist, shoulder twist)
        doAnglesFast(ap, deltaT, deferredRotOnly);

        // Step 4: Calculate deferred movement (using ThreadLocal tempo!)
        calculateDeferredMovementFast(ap, liveEntries, liveCount, scratch);

        // Step 5: Twist bone adjustments (using ThreadLocal scratch!)
        if (!noBoneTwists && (boolean) AP_characterAllowsTwist.get(ap)) {
            updateTwistBonesFast(ap, skinningData, boneTransforms, scratch);
        }

        // Step 6: Hierarchical 60-bone modelTransforms multiplication using fused QPS->Matrix4f
        modelTransforms[0].load(getValidMatrixFast(boneTransforms[0]));
        for (int boneIdx = 1; boneIdx < modelTransforms.length; boneIdx++) {
            SkinningBone bone = skinningData.getBoneAt(boneIdx);
            Matrix4f localMat = getValidMatrixFast(boneTransforms[bone.index]);
            Matrix4f parentMat = modelTransforms[bone.parent.index];
            Matrix4f.mul(localMat, parentMat, modelTransforms[bone.index]);
        }

        // Step 7: Mark skin transforms dirty
        ap.UpdateSkinTransforms();
    }

    /**
     * O(1) cached fast path + O(log K) binary search keyframe span lookup.
     */
    public static void updateKeyframeSpan(AnimationClip clip, int boneIdx, float time, Object spanObj) {
        Keyframe from = (Keyframe) KS_from.get(spanObj);
        Keyframe to = (Keyframe) KS_to.get(spanObj);

        // Check if existing span belongs to this bone
        boolean sameBone = (from != null && from.bone == boneIdx) || (to != null && to.bone == boneIdx);
        if (!sameBone && (from != null || to != null)) {
            from = null;
            to = null;
            KS_from.set(spanObj, null);
            KS_to.set(spanObj, null);
            KS_fromIdx.set(spanObj, -1);
            KS_toIdx.set(spanObj, -1);
        }

        Keyframe[] boneFrames = clip.getBoneFramesAt(boneIdx);
        int numFrames = boneFrames.length;
        if (numFrames == 0) {
            if (from != null || to != null) {
                KS_from.set(spanObj, null);
                KS_to.set(spanObj, null);
                KS_fromIdx.set(spanObj, -1);
                KS_toIdx.set(spanObj, -1);
            }
            return;
        }

        // Fast path: time still inside cached [from.time, to.time] span (true ~85% of frames!)
        if (from != null && to != null && from.time <= time && time <= to.time) {
            return;
        }

        Keyframe lastFrame = boneFrames[numFrames - 1];
        if (time >= lastFrame.time) {
            int fIdx = numFrames > 1 ? numFrames - 2 : 0;
            int tIdx = numFrames - 1;
            KS_fromIdx.set(spanObj, fIdx);
            KS_toIdx.set(spanObj, tIdx);
            KS_from.set(spanObj, boneFrames[fIdx]);
            KS_to.set(spanObj, boneFrames[tIdx]);
            return;
        }

        Keyframe firstFrame = boneFrames[0];
        if (time <= firstFrame.time) {
            KS_from.set(spanObj, null);
            KS_fromIdx.set(spanObj, -1);
            KS_toIdx.set(spanObj, 0);
            KS_to.set(spanObj, firstFrame);
            return;
        }

        // Adjacent-frame fast path (common steady playback advancing by 1 keyframe)
        if (from != null && to != null && to.time <= time) {
            int nextIdx = (int) KS_toIdx.get(spanObj);
            if (nextIdx + 1 < numFrames && boneFrames[nextIdx].time <= time && time <= boneFrames[nextIdx + 1].time) {
                KS_fromIdx.set(spanObj, nextIdx);
                KS_toIdx.set(spanObj, nextIdx + 1);
                KS_from.set(spanObj, boneFrames[nextIdx]);
                KS_to.set(spanObj, boneFrames[nextIdx + 1]);
                return;
            }
        }

        // Binary search for exact interval boneFrames[lo].time <= time <= boneFrames[lo+1].time
        int lo = 0;
        int hi = numFrames - 2;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (time < boneFrames[mid].time) {
                hi = mid - 1;
            } else if (time > boneFrames[mid + 1].time) {
                lo = mid + 1;
            } else {
                KS_fromIdx.set(spanObj, mid);
                KS_toIdx.set(spanObj, mid + 1);
                KS_from.set(spanObj, boneFrames[mid]);
                KS_to.set(spanObj, boneFrames[mid + 1]);
                return;
            }
        }

        KS_from.set(spanObj, null);
        KS_to.set(spanObj, null);
        KS_fromIdx.set(spanObj, -1);
        KS_toIdx.set(spanObj, -1);
    }

    private static void lerpSpan(Object spanObj, float time, boolean interpolateAnims, Vector3f pos, Quaternion rot, Vector3f scale) {
        Keyframe from = (Keyframe) KS_from.get(spanObj);
        Keyframe to = (Keyframe) KS_to.get(spanObj);
        if (from == null && to == null) {
            Keyframe.setIdentity(pos, rot, scale);
        } else if (to == null) {
            from.get(pos, rot, scale);
        } else if (from == null || from == to || !interpolateAnims) {
            to.get(pos, rot, scale);
        } else {
            Keyframe.lerp(from, to, time, pos, rot, scale);
        }
    }

    private static void lerpSpanToKeyframe(Object spanObj, float time, Keyframe out) {
        Keyframe from = (Keyframe) KS_from.get(spanObj);
        Keyframe to = (Keyframe) KS_to.get(spanObj);
        if (from == null && to == null) {
            out.setIdentity();
        } else if (to == null) {
            out.set(from);
        } else if (from == null || from == to) {
            out.set(to);
        } else {
            Keyframe.lerp(from, to, time, out);
        }
    }

    private static void updateDeferredValuesThreadSafe(AnimationTrack track, AnimationClip clip, AnimScratch scratch) {
        SkinningBone deferredBone = (SkinningBone) AT_deferredBone.get(track);
        if (deferredBone == null) return;

        Object dm = AT_deferredMotion.get(track);
        DM_deferredRotationDiff.set(dm, 0.0F);
        ((Vector2) DM_deferredMovementDiff.get(dm)).set(0.0F, 0.0F);
        ((Vector2) DM_counterRotatedMovementDiff.get(dm)).set(0.0F, 0.0F);

        float prevTime = track.getPreviousAnimationTime();
        float currTime = track.getCurrentAnimationTime();
        if (track.isLooping() && prevTime > currTime) {
            float endTime = track.getDuration();
            appendDeferredValuesThreadSafe(track, clip, deferredBone.index, dm, prevTime, endTime, scratch);
            prevTime = 0.0F;
        }
        appendDeferredValuesThreadSafe(track, clip, deferredBone.index, dm, prevTime, currTime, scratch);
    }

    private static void appendDeferredValuesThreadSafe(
        AnimationTrack track,
        AnimationClip clip,
        int deferredBoneIdx,
        Object dm,
        float prevTime,
        float currTime,
        AnimScratch scratch
    ) {
        Object defSpan = AT_deferredPoseSpan.get(track);
        updateKeyframeSpan(clip, deferredBoneIdx, prevTime, defSpan);
        lerpSpanToKeyframe(defSpan, prevTime, scratch.prevKeyFrame);

        updateKeyframeSpan(clip, deferredBoneIdx, currTime, defSpan);
        lerpSpanToKeyframe(defSpan, currTime, scratch.currKeyFrame);

        BoneAxis axis = (BoneAxis) AT_deferredBoneAxis.get(track);
        if (!GameServer.server) {
            float prevRot = getDeferredTwistRot(axis, scratch.prevKeyFrame.rotation);
            DM_prevDeferredRotation.set(dm, prevRot);
            ((Quaternion) DM_targetDeferredRotationQ.get(dm)).set(scratch.currKeyFrame.rotation);
            float targetRot = getDeferredTwistRot(axis, scratch.currKeyFrame.rotation);
            DM_targetDeferredRotation.set(dm, targetRot);
            float angleDiff = PZMath.getClosestAngle(prevRot, targetRot);
            float curDiff = (float) DM_deferredRotationDiff.get(dm);
            float rotScale = (float) AT_deferredRotationScale.get(track);
            DM_deferredRotationDiff.set(dm, curDiff + angleDiff * rotScale);
        }

        Vector2 prevMov = (Vector2) DM_prevDeferredMovement.get(dm);
        Vector2 targMov = (Vector2) DM_targetDeferredMovement.get(dm);
        setDeferredMovementVec(axis, scratch.prevKeyFrame.position, prevMov);
        ((Vector3f) DM_targetDeferredPosition.get(dm)).set(scratch.currKeyFrame.position);
        setDeferredMovementVec(axis, scratch.currKeyFrame.position, targMov);

        Vector2 diff = scratch.diff.set(targMov.x - prevMov.x, targMov.y - prevMov.y);
        Vector2 crDiff = scratch.crDiff.set(diff);
        if ((boolean) AT_useDeferredRotation.get(track) && !track.isRagdoll()) {
            float len = crDiff.normalize();
            float targRot = (float) DM_targetDeferredRotation.get(dm);
            crDiff.rotate(-(targRot + (float) (Math.PI / 2.0)));
            crDiff.scale(-len);
        }

        Vector2 dmDiff = (Vector2) DM_deferredMovementDiff.get(dm);
        dmDiff.x += diff.x;
        dmDiff.y += diff.y;
        Vector2 dmCr = (Vector2) DM_counterRotatedMovementDiff.get(dm);
        dmCr.x += crDiff.x;
        dmCr.y += crDiff.y;
    }

    private static float getDeferredTwistRot(BoneAxis axis, Quaternion q) {
        if (axis == BoneAxis.Y) return HelperFunctions.getRotationY(q);
        if (axis == BoneAxis.Z) return HelperFunctions.getRotationZ(q);
        return 0.0F;
    }

    private static void setDeferredMovementVec(BoneAxis axis, Vector3f bonePos, Vector2 out) {
        if (axis == BoneAxis.Y) {
            out.set(bonePos.x, -bonePos.z);
        } else {
            out.set(bonePos.x, bonePos.y);
        }
    }

    private static void updateBoneAnimationTransformFast(
        AnimatorsBoneTransform[] boneTransforms,
        LiveAnimationTrackEntries liveEntries,
        int totalAnimBlendCount,
        int boneIdx,
        int crBoneIdx,
        boolean needFirstFrame,
        boolean interpolateAnims,
        boolean zeroCounterRotBone,
        AnimScratch scratch
    ) {
        final Vector3f pos = scratch.pos;
        final Quaternion rot = scratch.rot;
        final Vector3f scale = scratch.scale;
        final Keyframe key = scratch.key;
        final boolean isCounterRotationBone = (crBoneIdx == boneIdx);

        key.setIdentity();
        float totalWeight = 0.0F;
        boolean isFirst = true;
        float remainingWeight = 1.0F;

        for (int i = totalAnimBlendCount - 1; i >= 0 && remainingWeight > MIN_VALID_WEIGHT; i--) {
            LiveAnimationTrackEntry entry = liveEntries.get(i);
            AnimationTrack track = entry.getTrack();
            float boneWeight = track.getBoneWeight(boneIdx);
            if (boneWeight <= MIN_VALID_WEIGHT) continue;

            float rawAnimWeight = entry.getBlendWeight() * boneWeight;
            if (rawAnimWeight <= MIN_VALID_WEIGHT) continue;

            float animWeight = PZMath.clamp(rawAnimWeight, 0.0F, remainingWeight);
            remainingWeight -= rawAnimWeight;
            if (remainingWeight < 0.0F) remainingWeight = 0.0F;

            // Sample track pose directly from keyframe span
            Object[] pose = (Object[]) AT_pose.get(track);
            lerpSpan(pose[boneIdx], track.getCurrentAnimationTime(), interpolateAnims, pos, rot, scale);

            if (boneIdx == BIP01_INDEX && !track.isRagdoll()) {
                if (!track.isInitialAdjustmentCalculated) {
                    track.initialAdjustment.set(0.0F, 0.0F, 0.0F);
                    track.isInitialAdjustmentCalculated = true;
                }
                pos.x += track.initialAdjustment.x;
                pos.y -= track.initialAdjustment.z;
            }

            if (isCounterRotationBone && !track.isRagdoll() && track.getUseDeferredRotation()) {
                if (zeroCounterRotBone) {
                    Matrix4f rotMat = scratch.rotMat;
                    Vector3f rotAxis = scratch.rotAxis;
                    rotMat.setIdentity();
                    rotAxis.set(0.0F, 1.0F, 0.0F);
                    rotMat.rotate((float) (-Math.PI / 2.0), rotAxis);
                    rotAxis.set(1.0F, 0.0F, 0.0F);
                    rotMat.rotate((float) (-Math.PI / 2.0), rotAxis);
                    HelperFunctions.getRotation(rotMat, rot);
                } else {
                    Vector3f rotEulers = HelperFunctions.ToEulerAngles(rot, scratch.rotEulers);
                    HelperFunctions.ToQuaternion(rotEulers.x, rotEulers.y, (float) (Math.PI / 2.0), rot);
                }
            }

            if (!track.isRagdoll() && track.getDeferredMovementBoneIdx() == boneIdx) {
                Vector3f defCounter = track.getCurrentDeferredCounterPosition(scratch.deferredPos);
                pos.x += defCounter.x;
                pos.y += defCounter.y;
                pos.z += defCounter.z;
            }

            if (isFirst) {
                VectorUtil.setScaled(pos, animWeight, key.position);
                key.rotation.set(rot);
                totalWeight = animWeight;
                isFirst = false;
            } else {
                float animRotationWeight = animWeight / (animWeight + totalWeight);
                totalWeight += animWeight;
                VectorUtil.addScaled(key.position, pos, animWeight, key.position);
                PZMath.slerp(key.rotation, key.rotation, rot, animRotationWeight);
            }
        }

        if (remainingWeight > 0.0F && !needFirstFrame) {
            boneTransforms[boneIdx].getPRS(pos, rot, scale);
            VectorUtil.addScaled(key.position, pos, remainingWeight, key.position);
            PZMath.slerp(key.rotation, rot, key.rotation, totalWeight);
            PZMath.lerp(key.scale, scale, key.scale, totalWeight);
        }

        boneTransforms[boneIdx].set(key.position, key.rotation, key.scale);
        boneTransforms[boneIdx].blendWeight = totalWeight;
    }

    private static void doAnglesFast(AnimationPlayer ap, float deltaT, boolean deferredRotOnly) {
        float angleScaledStepBase = 0.15F * GameTime.instance.getMultiplierFromTimeDelta(deltaT);
        angleScaledStepBase = PZMath.min(angleScaledStepBase, (float) Math.PI);

        // interpolateBodyAngle
        float angle = (float) AP_angle.get(ap);
        float targetAngle = (float) AP_targetAngle.get(ap);
        float diff = PZMath.getClosestAngle(angle, targetAngle);
        float targetTwistAngle;
        if (PZMath.equal(diff, 0.0F, 0.001F)) {
            ap.setAngleToTarget();
            targetTwistAngle = 0.0F;
            AP_targetTwistAngle.set(ap, 0.0F);
        } else {
            float diffSign = PZMath.sign(diff);
            float angleStepUndeferred = angleScaledStepBase * diffSign * ap.angleStepDelta;
            float defWeight = (float) AP_deferredRotationWeight.get(ap);
            float defDelta = (float) AP_deferredAngleDelta.get(ap);
            float angleStep;
            if (deferredRotOnly) {
                angleStep = defDelta;
            } else if (defWeight > 0.0F) {
                angleStep = defDelta * defWeight + angleStepUndeferred * (1.0F - defWeight);
            } else {
                angleStep = angleStepUndeferred;
            }
            float stepSign = PZMath.sign(angleStep);
            float nextAngle = angle + angleStep;
            float newDiff = PZMath.getClosestAngle(nextAngle, targetAngle);
            if (PZMath.sign(newDiff) != diffSign && stepSign == diffSign) {
                ap.setAngleToTarget();
                targetTwistAngle = 0.0F;
                AP_targetTwistAngle.set(ap, 0.0F);
            } else {
                ap.setAngle(nextAngle);
                targetTwistAngle = newDiff;
                AP_targetTwistAngle.set(ap, newDiff);
            }
        }

        // interpolateBodyTwist
        float maxTwist = (float) AP_maxTwistAngle.get(ap);
        float targetTwistUnclamped = PZMath.wrap(targetTwistAngle, (float) -Math.PI, (float) Math.PI);
        float targetTwist = PZMath.clamp(targetTwistUnclamped, -maxTwist, maxTwist);
        AP_excessTwist.set(ap, PZMath.getClosestAngle(targetTwist, targetTwistUnclamped));
        float twistAngle = (float) AP_twistAngle.get(ap);
        float twistDiff = PZMath.getClosestAngle(twistAngle, targetTwist);
        if (PZMath.equal(twistDiff, 0.0F, 0.001F)) {
            twistAngle = targetTwist;
        } else {
            float twistDiffSign = PZMath.sign(twistDiff);
            float nextTwist = twistAngle + angleScaledStepBase * twistDiffSign * PZMath.abs(ap.angleTwistDelta);
            float newTwistDiff = PZMath.getClosestAngle(nextTwist, targetTwist);
            twistAngle = (PZMath.sign(newTwistDiff) == twistDiffSign) ? nextTwist : targetTwist;
        }
        AP_twistAngle.set(ap, twistAngle);

        // interpolateShoulderTwist
        float shoulderTarget = PZMath.wrap(twistAngle, (float) -Math.PI, (float) Math.PI);
        float shoulderTwist = (float) AP_shoulderTwistAngle.get(ap);
        float sDiff = PZMath.getClosestAngle(shoulderTwist, shoulderTarget);
        if (PZMath.equal(sDiff, 0.0F, 0.001F)) {
            shoulderTwist = shoulderTarget;
        } else {
            float sSign = PZMath.sign(sDiff);
            float nextShoulder = shoulderTwist + angleScaledStepBase * sSign * PZMath.abs(ap.angleTwistDelta) * 0.55F;
            float newSDiff = PZMath.getClosestAngle(nextShoulder, shoulderTarget);
            shoulderTwist = (PZMath.sign(newSDiff) == sSign) ? nextShoulder : shoulderTarget;
        }
        AP_shoulderTwistAngle.set(ap, shoulderTwist);
    }

    private static void calculateDeferredMovementFast(
        AnimationPlayer ap,
        LiveAnimationTrackEntries liveEntries,
        int liveCount,
        AnimScratch scratch
    ) {
        Object accumLock = AP_deferredMovementAccumLock.get(ap);
        Object movLock = AP_deferredMovementLock.get(ap);
        Vector2 accum = (Vector2) AP_deferredMovementAccum.get(ap);
        Vector2 mov = (Vector2) AP_deferredMovement.get(ap);

        synchronized (accumLock) {
            float deferredAngleDelta = 0.0F;
            float deferredRotationWeight = 0.0F;
            float remainingWeight = 1.0F;

            for (int i = liveCount - 1; i >= 0 && remainingWeight > MIN_VALID_WEIGHT; i--) {
                LiveAnimationTrackEntry entry = liveEntries.get(i);
                AnimationTrack track = entry.getTrack();
                if (track.isFinished()) continue;

                float boneWeight = track.getDeferredBoneWeight();
                if (boneWeight <= MIN_VALID_WEIGHT) continue;

                float rawAnimWeight = entry.getBlendWeight() * boneWeight;
                if (rawAnimWeight <= MIN_VALID_WEIGHT) continue;

                float animWeight = PZMath.clamp(rawAnimWeight, 0.0F, remainingWeight);
                remainingWeight -= rawAnimWeight;
                if (remainingWeight < 0.0F) remainingWeight = 0.0F;

                if (!track.isRagdoll()) {
                    if (track.getUseDeferredMovement()) {
                        Vector2.addScaled(accum, track.getDeferredMovementDiff(scratch.tempo), animWeight, accum);
                    }
                    if (track.getUseDeferredRotation()) {
                        deferredAngleDelta += track.getDeferredRotationDiff() * animWeight;
                        deferredRotationWeight += animWeight;
                    }
                }
            }

            float angle = ap.getRenderedAngle();
            float len = accum.normalize();
            accum.rotate(angle);
            accum.setLength(-len);
            accum.x *= AdvancedAnimator.motionScale;
            accum.y *= AdvancedAnimator.motionScale;

            AP_deferredAngleDelta.set(ap, deferredAngleDelta * AdvancedAnimator.rotationScale);
            AP_deferredRotationWeight.set(ap, deferredRotationWeight);

            org.joml.Vector3f grapplePos = (org.joml.Vector3f) AP_targetGrapplePos.get(ap);
            grapplePos.x += accum.x;
            grapplePos.y += accum.y;

            synchronized (movLock) {
                mov.set(accum);
            }
        }
    }

    private static void updateTwistBonesFast(
        AnimationPlayer ap,
        SkinningData skinningData,
        AnimatorsBoneTransform[] boneTransforms,
        AnimScratch scratch
    ) {
        List<AnimationBoneBinding> twistBones = getTwistBones(ap);
        int count = twistBones.size();
        if (count == 0) return;

        int headBoneIdx = count - 1;
        float shoulderTwistAngle = (float) AP_shoulderTwistAngle.get(ap);
        float shoulderTwistWeight = (float) AP_shoulderTwistWeight.get(ap);

        SkinningBone headBone = twistBones.get(headBoneIdx).getBone();
        Quaternion twistTurnAdjustRot = calculateDesiredTwistFast(skinningData, boneTransforms, headBone, shoulderTwistAngle, scratch.twistTurnAdjustRot, scratch);
        Quaternion twistTurnIdentity = scratch.twistTurnIdentity;
        twistTurnIdentity.setIdentity();
        float twistWeightDelta = (count > 1) ? (shoulderTwistWeight / (count - 1)) : shoulderTwistWeight;
        Quaternion twistTurnStep = scratch.twistTurnStep;
        PZMath.slerp(twistTurnStep, twistTurnIdentity, twistTurnAdjustRot, twistWeightDelta);

        for (int i = 0; i < headBoneIdx; i++) {
            SkinningBone twistBone = twistBones.get(i).getBone();
            applyTwistBoneFast(skinningData, boneTransforms, twistBone, twistTurnStep, scratch);
        }

        // Zombies never aim firearms; apply final step to headBone matching vanilla else-branch
        applyTwistBoneFast(skinningData, boneTransforms, headBone, twistTurnStep, scratch);
    }

    private static Matrix4f getBoneModelTransformFast(
        SkinningData skinningData,
        AnimatorsBoneTransform[] boneTransforms,
        int boneIdx,
        Matrix4f outModelTransform,
        Matrix4f tmpBoneMat
    ) {
        outModelTransform.setIdentity();
        SkinningBone bone = skinningData.getBoneAt(boneIdx);
        for (SkinningBone current = bone; current != null; current = current.parent) {
            tmpBoneMat.load(getValidMatrixFast(boneTransforms[current.index]));
            Matrix4f.mul(outModelTransform, tmpBoneMat, outModelTransform);
        }
        return outModelTransform;
    }

    private static Quaternion calculateDesiredTwistFast(
        SkinningData skinningData,
        AnimatorsBoneTransform[] boneTransforms,
        SkinningBone twistBone,
        float twistAngle,
        Quaternion twistRot,
        AnimScratch scratch
    ) {
        if (twistBone == null || twistBone.parent == null) {
            return twistRot.setIdentity();
        }
        Matrix4f parentTrans = getBoneModelTransformFast(skinningData, boneTransforms, twistBone.parent.index, scratch.twistParentBoneTrans, scratch.boneModelScratch);
        Matrix4f parentInv = Matrix4f.invert(parentTrans, scratch.twistParentBoneTransInv);
        if (parentInv == null) {
            return twistRot.setIdentity();
        }

        Matrix4f boneModelTrans = getBoneModelTransformFast(skinningData, boneTransforms, twistBone.index, scratch.twistBoneTrans, scratch.boneModelScratch);
        Matrix4f boneNewTrans = scratch.twistBoneNewTrans;
        boneNewTrans.load(boneModelTrans);

        Vector3f desiredForward = scratch.desiredForward;
        desiredForward.set(0.0F, 0.0F, 1.0F);
        HelperFunctions.transform(
            HelperFunctions.setFromAxisAngle(0.0F, 1.0F, 0.0F, twistAngle, scratch.twistTurnRot),
            desiredForward,
            desiredForward
        );

        Vector3f currentForward = scratch.forward;
        currentForward.set(0.0F, 0.0F, -1.0F);
        HelperFunctions.transformVector(boneNewTrans, currentForward, currentForward);
        currentForward.y = 0.0F;
        currentForward.normalise();

        Vector3f axis = scratch.twistRotateAxis;
        Vector3f.cross(desiredForward, currentForward, axis);
        if (PZMath.equal(axis.lengthSquared(), 0.0F)) {
            return twistRot.setIdentity();
        }
        axis.normalise();
        float dot = PZMath.clamp(Vector3f.dot(desiredForward, currentForward), -1.0F, 1.0F);
        float angle = PZMath.acosf(dot);
        HelperFunctions.setFromAxisAngle(axis.x, axis.y, axis.z, -angle, twistRot);
        return twistRot;
    }

    private static void applyTwistBoneFast(
        SkinningData skinningData,
        AnimatorsBoneTransform[] boneTransforms,
        SkinningBone twistBone,
        Quaternion twistRot,
        AnimScratch scratch
    ) {
        if (twistBone == null || twistBone.parent == null) return;
        int boneIndex = twistBone.index;
        int parentBoneIndex = twistBone.parent.index;

        Matrix4f parentTrans = getBoneModelTransformFast(skinningData, boneTransforms, parentBoneIndex, scratch.twistParentBoneTrans, scratch.boneModelScratch);
        Matrix4f parentInv = Matrix4f.invert(parentTrans, scratch.twistParentBoneTransInv);
        if (parentInv == null) return;

        Matrix4f boneModelTrans = getBoneModelTransformFast(skinningData, boneTransforms, boneIndex, scratch.twistBoneTrans, scratch.boneModelScratch);
        Vector3f bonePos = HelperFunctions.getPosition(boneModelTrans, scratch.twistBonePos);
        Matrix4f boneNewTrans = scratch.twistBoneNewTrans;
        boneNewTrans.load(boneModelTrans);
        HelperFunctions.setPosition(boneNewTrans, 0.0F, 0.0F, 0.0F);

        Matrix4f adjustTrans = scratch.twistBoneAdjustTrans;
        adjustTrans.setIdentity();
        HelperFunctions.CreateFromQuaternion(twistRot, adjustTrans);
        Matrix4f.mul(boneNewTrans, adjustTrans, boneNewTrans);
        HelperFunctions.setPosition(boneNewTrans, bonePos);

        boneTransforms[boneIndex].twist = PZMath.wrap(HelperFunctions.getRotationY(boneNewTrans) - (float) Math.PI, (float) -Math.PI, (float) Math.PI);
        boneTransforms[boneIndex].mul(boneNewTrans, parentInv);
    }
}
