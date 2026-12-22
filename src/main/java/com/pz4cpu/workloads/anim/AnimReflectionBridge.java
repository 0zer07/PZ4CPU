package com.pz4cpu.workloads.anim;

import org.joml.Vector3f;
import org.lwjgl.util.vector.Matrix4f;
import org.lwjgl.util.vector.Quaternion;
import zombie.core.skinnedmodel.animation.AnimationBoneBinding;
import zombie.core.skinnedmodel.animation.AnimationBoneBindingPair;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.animation.AnimationTrack;
import zombie.core.skinnedmodel.animation.BoneAxis;
import zombie.core.skinnedmodel.animation.BoneTransform;
import zombie.core.skinnedmodel.animation.Keyframe;
import zombie.core.skinnedmodel.animation.LiveAnimationTrackEntries;
import zombie.core.skinnedmodel.model.SkinningBone;
import zombie.core.skinnedmodel.model.SkinningData;
import zombie.iso.Vector2;
import zombie.util.list.IntMap;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Pre-bound MethodHandle / VarHandle bridge for Project Zomboid Build 42.22.2 animation internals.
 *
 * Resolved ONCE at startup and verified against the running game classes. If a future game patch
 * renames or alters any private member, {@link #isReady()} cleanly reports {@code false} and the
 * engine falls back to vanilla single-threaded animation with zero errors.
 */
public final class AnimReflectionBridge {

    private static volatile boolean initialized = false;
    private static volatile boolean ready = false;
    private static volatile String initError = null;

    // AnimationPlayer fields
    public static VarHandle AP_modelTransforms;
    public static VarHandle AP_skinningData;
    public static VarHandle AP_boneTransformsNeedFirstFrame;
    public static VarHandle AP_boneTransformsTimeDelta;
    public static VarHandle AP_reparentedBoneBindings;
    public static VarHandle AP_twistBones;
    public static VarHandle AP_counterRotationBone;
    public static VarHandle AP_liveAnimationTrackEntries;
    public static VarHandle AP_deferredMovement;
    public static VarHandle AP_deferredMovementLock;
    public static VarHandle AP_deferredMovementAccum;
    public static VarHandle AP_deferredMovementAccumLock;
    public static VarHandle AP_deferredRotationWeight;
    public static VarHandle AP_deferredAngleDelta;
    public static VarHandle AP_targetGrapplePos;
    public static VarHandle AP_characterAllowsTwist;
    public static VarHandle AP_shoulderTwistAngle;
    public static VarHandle AP_shoulderTwistWeight;
    public static VarHandle AP_sharedSkeleAnimationRepo;
    public static VarHandle AP_angle;
    public static VarHandle AP_targetAngle;
    public static VarHandle AP_twistAngle;
    public static VarHandle AP_targetTwistAngle;
    public static VarHandle AP_maxTwistAngle;
    public static VarHandle AP_excessTwist;

    // AnimationTrack fields & TickCurrentTime handle
    public static VarHandle AT_pose;
    public static VarHandle AT_deferredPoseSpan;
    public static VarHandle AT_poseAdjustments;
    public static VarHandle AT_deferredBone;
    public static VarHandle AT_deferredBoneAxis;
    public static VarHandle AT_useDeferredMovement;
    public static VarHandle AT_useDeferredRotation;
    public static VarHandle AT_deferredRotationScale;
    public static VarHandle AT_deferredMotion;
    public static MethodHandle AT_tickCurrentTime;

    // AnimationTrack$KeyframeSpan fields
    public static VarHandle KS_from;
    public static VarHandle KS_to;
    public static VarHandle KS_fromIdx;
    public static VarHandle KS_toIdx;

    // AnimationTrack$DeferredMotionData fields
    public static VarHandle DM_targetDeferredRotation;
    public static VarHandle DM_prevDeferredRotation;
    public static VarHandle DM_targetDeferredRotationQ;
    public static VarHandle DM_targetDeferredPosition;
    public static VarHandle DM_prevDeferredMovement;
    public static VarHandle DM_targetDeferredMovement;
    public static VarHandle DM_deferredRotationDiff;
    public static VarHandle DM_deferredMovementDiff;
    public static VarHandle DM_counterRotatedMovementDiff;

    // BoneTransform fields (for fused QPS->Matrix4f direct validation)
    public static VarHandle BT_matrixValid;
    public static VarHandle BT_matrix;
    public static VarHandle BT_prsValid;
    public static VarHandle BT_pos;
    public static VarHandle BT_rot;
    public static VarHandle BT_scale;

    // Optional Viewpoint 0.1.7 SkeletonPort bridge (yield cleanly if Viewpoint's own SimPool handles zombie skeletons)
    private static VarHandle VP_skeletonPortOn;

    private AnimReflectionBridge() {}

    public static synchronized boolean ensureInitialized() {
        if (initialized) {
            return ready;
        }
        initialized = true;
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();

            MethodHandles.Lookup apL = MethodHandles.privateLookupIn(AnimationPlayer.class, lookup);
            AP_modelTransforms = apL.findVarHandle(AnimationPlayer.class, "modelTransforms", Matrix4f[].class);
            AP_skinningData = apL.findVarHandle(AnimationPlayer.class, "skinningData", SkinningData.class);
            AP_boneTransformsNeedFirstFrame = apL.findVarHandle(AnimationPlayer.class, "boneTransformsNeedFirstFrame", boolean.class);
            AP_boneTransformsTimeDelta = apL.findVarHandle(AnimationPlayer.class, "boneTransformsTimeDelta", float.class);
            AP_reparentedBoneBindings = apL.findVarHandle(AnimationPlayer.class, "reparentedBoneBindings", ArrayList.class);
            AP_twistBones = apL.findVarHandle(AnimationPlayer.class, "twistBones", List.class);
            AP_counterRotationBone = apL.findVarHandle(AnimationPlayer.class, "counterRotationBone", AnimationBoneBinding.class);
            AP_liveAnimationTrackEntries = apL.findVarHandle(AnimationPlayer.class, "liveAnimationTrackEntries", LiveAnimationTrackEntries.class);
            AP_deferredMovement = apL.findVarHandle(AnimationPlayer.class, "deferredMovement", Vector2.class);
            AP_deferredMovementLock = apL.findVarHandle(AnimationPlayer.class, "deferredMovementLock", Object.class);
            AP_deferredMovementAccum = apL.findVarHandle(AnimationPlayer.class, "deferredMovementAccum", Vector2.class);
            AP_deferredMovementAccumLock = apL.findVarHandle(AnimationPlayer.class, "deferredMovementAccumLock", Object.class);
            AP_deferredRotationWeight = apL.findVarHandle(AnimationPlayer.class, "deferredRotationWeight", float.class);
            AP_deferredAngleDelta = apL.findVarHandle(AnimationPlayer.class, "deferredAngleDelta", float.class);
            AP_targetGrapplePos = apL.findVarHandle(AnimationPlayer.class, "targetGrapplePos", Vector3f.class);
            AP_characterAllowsTwist = apL.findVarHandle(AnimationPlayer.class, "characterAllowsTwist", boolean.class);
            AP_shoulderTwistAngle = apL.findVarHandle(AnimationPlayer.class, "shoulderTwistAngle", float.class);
            AP_shoulderTwistWeight = apL.findVarHandle(AnimationPlayer.class, "shoulderTwistWeight", float.class);
            AP_sharedSkeleAnimationRepo = unreflectField(apL, AnimationPlayer.class, "sharedSkeleAnimationRepo");
            AP_angle = apL.findVarHandle(AnimationPlayer.class, "angle", float.class);
            AP_targetAngle = apL.findVarHandle(AnimationPlayer.class, "targetAngle", float.class);
            AP_twistAngle = apL.findVarHandle(AnimationPlayer.class, "twistAngle", float.class);
            AP_targetTwistAngle = apL.findVarHandle(AnimationPlayer.class, "targetTwistAngle", float.class);
            AP_maxTwistAngle = apL.findVarHandle(AnimationPlayer.class, "maxTwistAngle", float.class);
            AP_excessTwist = apL.findVarHandle(AnimationPlayer.class, "excessTwist", float.class);

            MethodHandles.Lookup atL = MethodHandles.privateLookupIn(AnimationTrack.class, lookup);
            Class<?> keyframeSpanCls = Class.forName("zombie.core.skinnedmodel.animation.AnimationTrack$KeyframeSpan");
            Class<?> deferredMotionCls = Class.forName("zombie.core.skinnedmodel.animation.AnimationTrack$DeferredMotionData");

            AT_pose = unreflectField(atL, AnimationTrack.class, "pose");
            AT_deferredPoseSpan = unreflectField(atL, AnimationTrack.class, "deferredPoseSpan");
            AT_poseAdjustments = atL.findVarHandle(AnimationTrack.class, "poseAdjustments", IntMap.class);
            AT_deferredBone = atL.findVarHandle(AnimationTrack.class, "deferredBone", SkinningBone.class);
            AT_deferredBoneAxis = atL.findVarHandle(AnimationTrack.class, "deferredBoneAxis", BoneAxis.class);
            AT_useDeferredMovement = atL.findVarHandle(AnimationTrack.class, "useDeferredMovement", boolean.class);
            AT_useDeferredRotation = atL.findVarHandle(AnimationTrack.class, "useDeferredRotation", boolean.class);
            AT_deferredRotationScale = atL.findVarHandle(AnimationTrack.class, "deferredRotationScale", float.class);
            AT_deferredMotion = unreflectField(atL, AnimationTrack.class, "deferredMotion");

            Method tickMethod = AnimationTrack.class.getDeclaredMethod("TickCurrentTime", float.class);
            tickMethod.setAccessible(true);
            AT_tickCurrentTime = lookup.unreflect(tickMethod);

            MethodHandles.Lookup ksL = MethodHandles.privateLookupIn(keyframeSpanCls, lookup);
            KS_from = ksL.findVarHandle(keyframeSpanCls, "from", Keyframe.class);
            KS_to = ksL.findVarHandle(keyframeSpanCls, "to", Keyframe.class);
            KS_fromIdx = ksL.findVarHandle(keyframeSpanCls, "fromIdx", int.class);
            KS_toIdx = ksL.findVarHandle(keyframeSpanCls, "toIdx", int.class);

            MethodHandles.Lookup dmL = MethodHandles.privateLookupIn(deferredMotionCls, lookup);
            DM_targetDeferredRotation = dmL.findVarHandle(deferredMotionCls, "targetDeferredRotation", float.class);
            DM_prevDeferredRotation = dmL.findVarHandle(deferredMotionCls, "prevDeferredRotation", float.class);
            DM_targetDeferredRotationQ = dmL.findVarHandle(deferredMotionCls, "targetDeferredRotationQ", Quaternion.class);
            DM_targetDeferredPosition = dmL.findVarHandle(deferredMotionCls, "targetDeferredPosition", org.lwjgl.util.vector.Vector3f.class);
            DM_prevDeferredMovement = dmL.findVarHandle(deferredMotionCls, "prevDeferredMovement", Vector2.class);
            DM_targetDeferredMovement = dmL.findVarHandle(deferredMotionCls, "targetDeferredMovement", Vector2.class);
            DM_deferredRotationDiff = dmL.findVarHandle(deferredMotionCls, "deferredRotationDiff", float.class);
            DM_deferredMovementDiff = dmL.findVarHandle(deferredMotionCls, "deferredMovementDiff", Vector2.class);
            DM_counterRotatedMovementDiff = dmL.findVarHandle(deferredMotionCls, "counterRotatedMovementDiff", Vector2.class);

            MethodHandles.Lookup btL = MethodHandles.privateLookupIn(BoneTransform.class, lookup);
            BT_matrixValid = btL.findVarHandle(BoneTransform.class, "matrixValid", boolean.class);
            BT_matrix = btL.findVarHandle(BoneTransform.class, "matrix", Matrix4f.class);
            BT_prsValid = btL.findVarHandle(BoneTransform.class, "prsValid", boolean.class);
            BT_pos = btL.findVarHandle(BoneTransform.class, "pos", org.lwjgl.util.vector.Vector3f.class);
            BT_rot = btL.findVarHandle(BoneTransform.class, "rot", Quaternion.class);
            BT_scale = btL.findVarHandle(BoneTransform.class, "scale", org.lwjgl.util.vector.Vector3f.class);

            // Optional Viewpoint SkeletonPort detection (never required)
            try {
                Class<?> vpPort = Class.forName("viewpoint.sim.SkeletonPort");
                MethodHandles.Lookup vpL = MethodHandles.privateLookupIn(vpPort, lookup);
                VP_skeletonPortOn = unreflectField(vpL, vpPort, "on");
            } catch (Throwable ignored) {
                VP_skeletonPortOn = null;
            }

            ready = true;
            return true;
        } catch (Throwable t) {
            initError = t.getClass().getSimpleName() + ": " + t.getMessage();
            System.err.println("[PZ4CPU] AnimReflectionBridge init failed (falling back to vanilla animation): " + initError);
            ready = false;
            return false;
        }
    }

    private static VarHandle unreflectField(MethodHandles.Lookup l, Class<?> cls, String name) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        return l.unreflectVarHandle(f);
    }

    public static boolean isReady() {
        return ready;
    }

    public static String getInitError() {
        return initError;
    }

    @SuppressWarnings("unchecked")
    public static ArrayList<AnimationBoneBindingPair> getReparentedBindings(AnimationPlayer ap) {
        return (ArrayList<AnimationBoneBindingPair>) AP_reparentedBoneBindings.get(ap);
    }

    public static boolean isViewpointSkeletonPortActive() {
        VarHandle h = VP_skeletonPortOn;
        if (h == null) return false;
        try {
            return (boolean) h.get();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    public static List<AnimationBoneBinding> getTwistBones(AnimationPlayer ap) {
        return (List<AnimationBoneBinding>) AP_twistBones.get(ap);
    }
}
