package com.pz4cpu;

import com.pz4cpu.workloads.anim.AnimReflectionBridge;
import org.lwjgl.util.vector.Matrix4f;
import org.lwjgl.util.vector.Quaternion;
import org.lwjgl.util.vector.Vector3f;
import zombie.core.skinnedmodel.advancedanimation.AnimBoneWeight;
import zombie.core.skinnedmodel.animation.AnimationClip;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.animation.AnimationTrack;
import zombie.core.skinnedmodel.animation.AnimatorsBoneTransform;
import zombie.core.skinnedmodel.animation.BoneAxis;
import zombie.core.skinnedmodel.animation.Keyframe;
import zombie.core.skinnedmodel.model.SkinningData;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Random;

/**
 * Constructs realistic 60-bone Project Zomboid Build 42.22.2 {@link SkinningData},
 * {@link AnimationClip}, and {@link AnimationPlayer} instances (no OpenGL/native DLLs required)
 * for bit-exact equivalence verification and multi-core benchmarking.
 */
public final class SyntheticSkeletonFactory {

    public static final int NUM_BONES = 60;
    public static final int KEYFRAMES_PER_BONE = 25;
    public static final float CLIP_DURATION = 1.2F;

    private SyntheticSkeletonFactory() {}

    public static final class Rig {
        public final SkinningData skinningData;
        public final AnimationClip walkClip;
        public final AnimationClip lungeClip;
        public final List<AnimBoneWeight> upperBodyWeights;

        public Rig(SkinningData skinningData, AnimationClip walkClip, AnimationClip lungeClip, List<AnimBoneWeight> upperBodyWeights) {
            this.skinningData = skinningData;
            this.walkClip = walkClip;
            this.lungeClip = lungeClip;
            this.upperBodyWeights = upperBodyWeights;
        }
    }

    public static Rig createZombieRig(long seed) {
        Random rng = new Random(seed);

        HashMap<String, Integer> boneIndices = new HashMap<>(NUM_BONES * 2);
        List<Integer> hierarchy = new ArrayList<>(NUM_BONES);
        List<Matrix4f> bindPose = new ArrayList<>(NUM_BONES);
        List<Matrix4f> invBindPose = new ArrayList<>(NUM_BONES);
        List<Matrix4f> boneOffset = new ArrayList<>(NUM_BONES);

        // Realistic 60-bone humanoid zombie hierarchy
        String[] boneNames = new String[NUM_BONES];
        int[] parents = new int[NUM_BONES];
        boneNames[0] = "Bip01";           parents[0] = -1;
        boneNames[1] = "Bip01_Pelvis";    parents[1] = 0;
        boneNames[2] = "Bip01_Spine";     parents[2] = 1;
        boneNames[3] = "Bip01_Spine1";    parents[3] = 2;
        boneNames[4] = "Bip01_Neck";      parents[4] = 3;
        boneNames[5] = "Bip01_Head";      parents[5] = 4;
        for (int i = 6; i < NUM_BONES; i++) {
            // Distribute limbs (left arm 6..20, right arm 21..35, left leg 36..47, right leg 48..59)
            boneNames[i] = "Bip01_Bone_" + i;
            if (i == 6 || i == 21) {
                parents[i] = 3; // attach arms to Spine1
            } else if (i == 36 || i == 48) {
                parents[i] = 1; // attach legs to Pelvis
            } else {
                parents[i] = i - 1;
            }
        }

        for (int i = 0; i < NUM_BONES; i++) {
            boneIndices.put(boneNames[i], i);
            hierarchy.add(parents[i]);
            Matrix4f bp = new Matrix4f();
            bp.setIdentity();
            bp.m03 = (rng.nextFloat() - 0.5F) * 0.2F;
            bp.m13 = 0.1F + rng.nextFloat() * 0.15F;
            bp.m23 = (rng.nextFloat() - 0.5F) * 0.2F;
            bindPose.add(bp);
            Matrix4f inv = new Matrix4f();
            Matrix4f.invert(bp, inv);
            invBindPose.add(inv);
            Matrix4f off = new Matrix4f();
            off.setIdentity();
            boneOffset.add(off);
        }

        AnimationClip walkClip = buildClip("ZombieWalk", boneNames, rng);
        AnimationClip lungeClip = buildClip("ZombieLunge", boneNames, rng);

        HashMap<String, AnimationClip> clips = new HashMap<>();
        clips.put(walkClip.name, walkClip);
        clips.put(lungeClip.name, lungeClip);

        SkinningData skinningData = new SkinningData(clips, bindPose, invBindPose, boneOffset, hierarchy, boneIndices);

        List<AnimBoneWeight> upperWeights = new ArrayList<>();
        upperWeights.add(new AnimBoneWeight("Bip01_Spine", 0.75F));

        return new Rig(skinningData, walkClip, lungeClip, upperWeights);
    }

    private static AnimationClip buildClip(String name, String[] boneNames, Random rng) {
        List<Keyframe> keyframes = new ArrayList<>(NUM_BONES * KEYFRAMES_PER_BONE);
        for (int b = 0; b < NUM_BONES; b++) {
            float phase = rng.nextFloat() * 6.283185F;
            float amp = 0.25F + rng.nextFloat() * 0.35F;
            for (int k = 0; k < KEYFRAMES_PER_BONE; k++) {
                float t = (CLIP_DURATION * k) / (KEYFRAMES_PER_BONE - 1);
                float angle = (float) Math.sin(phase + t * 5.2F) * amp;
                Quaternion q = randomAxisAngleQuat(
                    (b % 3 == 0) ? 1.0F : 0.2F,
                    (b % 3 == 1) ? 1.0F : 0.3F,
                    (b % 3 == 2) ? 1.0F : 0.4F,
                    angle
                );
                Vector3f pos = new Vector3f(
                    b == 0 ? t * 0.65F : (float) Math.cos(phase + t) * 0.04F,
                    0.08F + (float) Math.sin(phase + t * 2.0F) * 0.02F,
                    b == 0 ? t * 0.35F : (float) Math.sin(phase + t) * 0.04F
                );
                Vector3f scale = new Vector3f(1.0F, 1.0F, 1.0F);
                Keyframe kf = new Keyframe(pos, q, scale);
                kf.bone = b;
                kf.boneName = boneNames[b];
                kf.time = t;
                keyframes.add(kf);
            }
        }
        return new AnimationClip(CLIP_DURATION, keyframes, name, false);
    }

    private static Quaternion randomAxisAngleQuat(float ax, float ay, float az, float rad) {
        float invLen = 1.0F / (float) Math.sqrt(ax * ax + ay * ay + az * az);
        float half = rad * 0.5F;
        float s = (float) Math.sin(half);
        Quaternion q = new Quaternion(ax * invLen * s, ay * invLen * s, az * invLen * s, (float) Math.cos(half));
        q.normalise();
        return q;
    }

    public static AnimationPlayer[] createIdenticalPlayers(Rig rig, int count, long seed) throws Exception {
        AnimReflectionBridge.ensureInitialized();
        Constructor<AnimationPlayer> ctor = AnimationPlayer.class.getDeclaredConstructor();
        ctor.setAccessible(true);

        Field fSkinningData = AnimationPlayer.class.getDeclaredField("skinningData");
        fSkinningData.setAccessible(true);
        Field fModelTransforms = AnimationPlayer.class.getDeclaredField("modelTransforms");
        fModelTransforms.setAccessible(true);
        Field fBoneTransforms = AnimationPlayer.class.getDeclaredField("boneTransforms");
        fBoneTransforms.setAccessible(true);
        Field fNeedFirst = AnimationPlayer.class.getDeclaredField("boneTransformsNeedFirstFrame");
        fNeedFirst.setAccessible(true);

        Random rng = new Random(seed);
        AnimationPlayer[] players = new AnimationPlayer[count];

        for (int i = 0; i < count; i++) {
            AnimationPlayer ap = ctor.newInstance();
            fSkinningData.set(ap, rig.skinningData);

            Matrix4f[] mt = new Matrix4f[NUM_BONES];
            AnimatorsBoneTransform[] bt = new AnimatorsBoneTransform[NUM_BONES];
            for (int b = 0; b < NUM_BONES; b++) {
                mt[b] = new Matrix4f();
                bt[b] = AnimatorsBoneTransform.alloc();
                bt[b].setIdentity();
            }
            fModelTransforms.set(ap, mt);
            fBoneTransforms.set(ap, bt);
            fNeedFirst.setBoolean(ap, true);

            ap.setTwistBones("Bip01_Spine", "Bip01_Spine1");
            ap.setCounterRotationBone("Bip01");
            ap.setTargetAngle(rng.nextFloat() * 6.283185F - 3.14159F);
            ap.setAngle(rng.nextFloat() * 6.283185F - 3.14159F);

            // Track 0: full-body walk cycle
            AnimationTrack t0 = AnimationTrack.alloc();
            t0.startClip(rig.walkClip, true, 1.0F);
            t0.setCurrentTimeValue(rng.nextFloat() * CLIP_DURATION);
            t0.setBlendWeight(0.85F);
            t0.priority = 0;
            t0.setDeferredBone(rig.skinningData.getBone("Bip01"), BoneAxis.Y);
            t0.setUseDeferredMovement(true);
            t0.setUseDeferredRotation(false);
            ap.getMultiTrack().addTrack(t0);

            // Track 1: upper-body lunge blend with bone weights (realistic Build 42 layered zombie)
            AnimationTrack t1 = AnimationTrack.alloc();
            t1.startClip(rig.lungeClip, true, 1.0F);
            t1.setCurrentTimeValue(rng.nextFloat() * CLIP_DURATION);
            t1.setBlendWeight(0.55F);
            t1.priority = 1;
            t1.setBoneWeights(rig.upperBodyWeights);
            t1.setUseDeferredMovement(false);
            ap.getMultiTrack().addTrack(t1);

            players[i] = ap;
        }
        return players;
    }
}
