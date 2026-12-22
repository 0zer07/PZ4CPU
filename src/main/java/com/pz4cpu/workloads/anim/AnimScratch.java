package com.pz4cpu.workloads.anim;

import org.lwjgl.util.vector.Matrix4f;
import org.lwjgl.util.vector.Quaternion;
import org.lwjgl.util.vector.Vector3f;
import zombie.core.skinnedmodel.animation.Keyframe;
import zombie.iso.Vector2;

/**
 * Per-worker ThreadLocal scratch workspace for completely lock-free, allocation-free
 * parallel skeletal animation evaluation.
 *
 * Replaces all 7 shared static mutable scratch containers in vanilla {@code AnimationPlayer}
 * and {@code AnimationTrack} that prevented multi-threaded bone updates.
 */
public final class AnimScratch {

    public static final ThreadLocal<AnimScratch> LOCAL = ThreadLocal.withInitial(AnimScratch::new);

    // Replaces AnimationPlayer.L_updateBoneAnimationTransform
    public final Vector3f pos = new Vector3f();
    public final Quaternion rot = new Quaternion();
    public final Vector3f scale = new Vector3f();
    public final Keyframe key = new Keyframe(
        new Vector3f(0.0F, 0.0F, 0.0F),
        new Quaternion(0.0F, 0.0F, 0.0F, 1.0F),
        new Vector3f(1.0F, 1.0F, 1.0F)
    );
    public final Matrix4f rotMat = new Matrix4f();
    public final Vector3f rotAxis = new Vector3f(1.0F, 0.0F, 0.0F);
    public final Vector3f rotEulers = new Vector3f();
    public final Vector3f deferredPos = new Vector3f();

    // Replaces AnimationPlayer.tempo
    public final Vector2 tempo = new Vector2();

    // Replaces AnimationTrack.L_updateDeferredValues
    public final Keyframe prevKeyFrame = new Keyframe(
        new Vector3f(0.0F, 0.0F, 0.0F),
        new Quaternion(0.0F, 0.0F, 0.0F, 1.0F),
        new Vector3f(1.0F, 1.0F, 1.0F)
    );
    public final Keyframe currKeyFrame = new Keyframe(
        new Vector3f(0.0F, 0.0F, 0.0F),
        new Quaternion(0.0F, 0.0F, 0.0F, 1.0F),
        new Vector3f(1.0F, 1.0F, 1.0F)
    );
    public final Vector2 diff = new Vector2();
    public final Vector2 crDiff = new Vector2();

    // Replaces AnimationPlayer.L_applyTwistBone & L_getBoneModelTransform
    public final Matrix4f twistParentBoneTrans = new Matrix4f();
    public final Matrix4f twistParentBoneTransInv = new Matrix4f();
    public final Matrix4f twistBoneTrans = new Matrix4f();
    public final Vector3f twistBonePos = new Vector3f();
    public final Matrix4f twistBoneNewTrans = new Matrix4f();
    public final Matrix4f twistBoneAdjustTrans = new Matrix4f();
    public final Vector3f twistRotateAxis = new Vector3f();
    public final Vector3f forward = new Vector3f();
    public final Quaternion twistTurnRot = new Quaternion();
    public final Quaternion twistTurnAdjustRot = new Quaternion();
    public final Quaternion twistTurnStep = new Quaternion();
    public final Quaternion twistTurnIdentity = new Quaternion();
    public final Vector3f desiredForward = new Vector3f();
    public final Matrix4f boneModelScratch = new Matrix4f();
}
