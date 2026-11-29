package com.example.zombieai.ai;

import com.example.zombieai.ZombieAIMod;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.EnumMap;
import java.util.Map;

/**
 * Gets PixelGore's own corpse ragdoll back on its feet. PixelGore syncs a ragdoll as one pose per body part
 * (translation x4096 + rotation x32767, a part mask). The lying pose is read from the corpse, the standing pose is
 * what a freshly built ragdoll of the same body looks like (no rotation, yaw of the zombie), and every tick the
 * parts are blended from one to the other and written back (into the physics model and into the synced data).
 * Reflection only: PixelGore is not a build dependency.
 */
public final class RagdollRise {
    private RagdollRise() {}

    private static boolean ready, failed;
    private static Field ragdollField;
    private static EntityDataAccessor<CompoundTag> poseAccessor;
    private static Constructor<?> ctor;
    private static Method transforms, tTrans, tRot, applyPose, yawRot, restYaw;

    public static final class Pose {
        int mask;
        final Vec3[] t = new Vec3[16];
        final Quaternionf[] q = new Quaternionf[16];
    }

    private static final int HEAD = 0, TORSO = 1, R_ARM = 2, L_ARM = 3, R_LEG = 4, L_LEG = 5;
    private static final int FACE_UP = 0, FACE_DOWN = 1, SIDE = 2;

    /** State of one rise: the poses, the joint anchors of the skeleton and the per-zombie random choices. */
    public static final class Rise {
        Pose lying, standing;
        long start;
        public float yaw;
        public double feetY;
        int variant;
        int total;                                  // ticks
        final Vec3[] anchorTorso = new Vec3[16];    // joint point of part i, in torso-local space
        final Vec3[] anchorPart = new Vec3[16];     // the same joint, in part-local space
        Quaternionf q0;                             // torso orientation the main rise starts from (after a roll)
        Quaternionf rTotal;                         // rotation from q0 to standing
        Vec3 pivot;                                 // hips: the torso swings up about this point
        Vec3 corr;                                  // what the swing alone misses of the standing position
        float rollEnd;                              // fraction of the time spent rolling over (side lying only)
        float[] keyT, keyE;                         // this zombie's own timing of the main rise
        final float[] delay = new float[16];        // when each part follows the torso
        final float[] twitch = new float[16];       // twitch strength per part
        float headFreq, headAmp, phase;
        boolean warned;
        boolean useLocal;                           // limbs follow the torso by their own offsets (skeleton data was not usable)
        final Vec3[] lyLocal = new Vec3[16], stLocal = new Vec3[16];
        Vec3 lastWritten;                           // torso position written last tick (to notice somebody overwriting it)
        int overwrites;
    }

    @SuppressWarnings("unchecked")
    private static boolean init() {
        if (failed) return false;
        if (ready) return true;
        try {
            Class<?> ce = BodyHeal.corpseClass;
            Class<?> rag = Class.forName("com.pixelg.gore.entity.CorpseRagdoll");
            Class<?> tr = Class.forName("com.pixelg.gore.entity.CorpseRagdoll$Transform");
            Class<?> body = Class.forName("com.pixelg.gore.body.BodyState");
            ragdollField = ce.getDeclaredField("articulatedRagdoll");
            ragdollField.setAccessible(true);
            Field acc = ce.getDeclaredField("RAGDOLL_PART_POSE");
            acc.setAccessible(true);
            poseAccessor = (EntityDataAccessor<CompoundTag>) acc.get(null);
            ctor = rag.getDeclaredConstructor(body, Vec3.class, Quaternionf.class, Vec3.class, double.class, boolean.class);
            ctor.setAccessible(true);
            transforms = rag.getDeclaredMethod("transforms");
            applyPose = rag.getDeclaredMethod("applyPose", CompoundTag.class, Vec3.class);
            tTrans = tr.getDeclaredMethod("translation");
            tRot = tr.getDeclaredMethod("rotation");
            yawRot = ce.getDeclaredMethod("yawRotation", float.class);
            restYaw = ce.getMethod("getRestYaw");
            for (Method m : new Method[]{transforms, applyPose, tTrans, tRot, yawRot}) m.setAccessible(true);
            ready = true;
            return true;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            failed = true;
            ZombieAIMod.LOGGER.warn("Undread get-up animation is off (PixelGore ragdoll API not found): {}", e.toString());
            return false;
        }
    }

    /** True when the corpse can be animated: its ragdoll exists on the server, or at least its synced pose has a torso. */
    public static boolean canAnimate(Entity corpse) {
        if (!BodyHeal.available() || !init()) return false;
        try {
            if (ragdollField.get(corpse) != null) return true;
            return decode(corpse.getEntityData().get(poseAccessor)).t[TORSO] != null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    /** Why the get-up animation cannot run (for the log). */
    public static String whyNot(Entity corpse) {
        if (!BodyHeal.available()) return "PixelGore link off";
        if (!init()) return "ragdoll API did not match (see earlier warning)";
        try {
            Object rag = ragdollField.get(corpse);
            CompoundTag tag = corpse.getEntityData().get(poseAccessor);
            Pose p = decode(tag);
            return "server ragdoll " + (rag == null ? "NULL" : "present") + ", synced pose mask=" + Integer.toHexString(p.mask)
                    + " torso=" + (p.t[TORSO] != null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return e.toString();
        }
    }

    private static Vec3 rot(Quaternionf q, Vec3 v) {
        org.joml.Vector3f f = new org.joml.Vector3f((float) v.x, (float) v.y, (float) v.z);
        q.transform(f);
        return new Vec3(f.x, f.y, f.z);
    }

    private static Quaternionf scaled(Quaternionf q, float k) {   // rotation q applied k times (k may be above 1)
        // Done by hand: JOML's AxisAngle4f(quaternion) gives a NaN axis when rounding pushes w just above 1.
        Quaternionf n = new Quaternionf(q).normalize();
        if (Float.isNaN(n.x) || Float.isNaN(n.y) || Float.isNaN(n.z) || Float.isNaN(n.w)) return new Quaternionf();
        if (n.w < 0) n.set(-n.x, -n.y, -n.z, -n.w);
        float w = Math.max(-1.0F, Math.min(1.0F, n.w));
        float s = (float) Math.sqrt(Math.max(0.0F, 1.0F - w * w));
        if (s < 1.0E-6F) return new Quaternionf();   // (almost) no rotation at all
        float half = (float) Math.acos(w) * k;       // half of the angle, times k
        float f = (float) Math.sin(half) / s;
        return new Quaternionf(n.x * f, n.y * f, n.z * f, (float) Math.cos(half));
    }

    private static boolean ok(Quaternionf q) {
        return q != null && Float.isFinite(q.x) && Float.isFinite(q.y) && Float.isFinite(q.z) && Float.isFinite(q.w)
                && q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w > 0.5F;
    }

    private static String fmt(Vec3 v) {
        return v == null ? "null" : String.format(java.util.Locale.ROOT, "(%.2f, %.2f, %.2f)", v.x, v.y, v.z);
    }

    private static boolean ok(Vec3 v) {
        return v != null && Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
    }

    private static float smooth(float u) {
        u = Math.max(0.0F, Math.min(1.0F, u));
        return u * u * (3.0F - 2.0F * u);
    }

    /** @return the rise, or null when this corpse cannot be animated (the zombie then gets up at once). */
    @SuppressWarnings("unchecked")
    public static Rise begin(Entity corpse, Object body, double groundY, long now) throws ReflectiveOperationException {
        Rise r = new Rise();
        r.start = now;
        r.feetY = groundY;
        r.yaw = (Float) restYaw.invoke(corpse);
        Vec3 origin = corpse.position();
        r.lying = decode(corpse.getEntityData().get(poseAccessor));
        Quaternionf yq = (Quaternionf) yawRot.invoke(null, r.yaw);
        Vec3 center = new Vec3(corpse.getX(), groundY + 0.98, corpse.getZ());   // PixelGore puts the corpse 0.98 above the feet
        Object standing = ctor.newInstance(body, center, yq, Vec3.ZERO, 0.0, false);
        Pose st = new Pose();
        for (Map.Entry<?, ?> en : ((EnumMap<?, ?>) transforms.invoke(standing)).entrySet()) {
            int i = ((Enum<?>) en.getKey()).ordinal();
            st.t[i] = ((Vec3) tTrans.invoke(en.getValue())).subtract(origin);
            st.q[i] = new Quaternionf((Quaternionf) tRot.invoke(en.getValue()));
            st.mask |= 1 << i;
        }
        r.standing = st;
        if (r.lying.t[TORSO] == null || st.t[TORSO] == null) {
            ZombieAIMod.LOGGER.info("[undread] no get-up animation: lying pose mask={} (torso {}), standing pose mask={} (torso {})",
                    Integer.toHexString(r.lying.mask), r.lying.t[TORSO] != null, Integer.toHexString(st.mask), st.t[TORSO] != null);
            return null;
        }

        // ---- skeleton: where every part is attached to the torso (PixelGore's own joints)
        Object rag = ragdollField.get(corpse);
        if (rag == null) rag = standing;   // the server has no ragdoll of its own: the freshly built one has the same skeleton
        Field segF = rag.getClass().getDeclaredField("segments");
        segF.setAccessible(true);
        Field joF = rag.getClass().getDeclaredField("joints");
        joF.setAccessible(true);
        Map<Object, Object> segs = (Map<Object, Object>) segF.get(rag);
        Class<?> jc = Class.forName("com.pixelg.gore.entity.CorpseRagdoll$Joint");
        Class<?> pc = Class.forName("com.pixelg.gore.entity.CorpseRagdoll$Particle");
        Class<?> sc = Class.forName("com.pixelg.gore.entity.CorpseRagdoll$Segment");
        Method ja = jc.getDeclaredMethod("a"), jb = jc.getDeclaredMethod("b");
        Field local = pc.getDeclaredField("local"), particles = sc.getDeclaredField("particles");
        ja.setAccessible(true); jb.setAccessible(true); local.setAccessible(true); particles.setAccessible(true);
        for (Object j : (java.util.List<?>) joF.get(rag)) {
            Object pa = ja.invoke(j), pb = jb.invoke(j);
            int ia = -1, ib = -1;
            for (Map.Entry<Object, Object> e : segs.entrySet()) {
                java.util.List<?> ps = (java.util.List<?>) particles.get(e.getValue());
                if (ps.contains(pa)) ia = ((Enum<?>) e.getKey()).ordinal();
                if (ps.contains(pb)) ib = ((Enum<?>) e.getKey()).ordinal();
            }
            if (ia == TORSO && ib >= 0 && ib != TORSO) { r.anchorTorso[ib] = (Vec3) local.get(pa); r.anchorPart[ib] = (Vec3) local.get(pb); }
            else if (ib == TORSO && ia >= 0 && ia != TORSO) { r.anchorTorso[ia] = (Vec3) local.get(pb); r.anchorPart[ia] = (Vec3) local.get(pa); }
        }

        // ---- are the joint anchors usable? In the standing pose they must put every part exactly where PixelGore has it
        double maxErr = 0.0;
        int anchored = 0;
        for (int i = 0; i < 16; i++) {
            if (i == TORSO || r.anchorTorso[i] == null || r.anchorPart[i] == null || st.t[i] == null || st.t[TORSO] == null) continue;
            Vec3 pred = st.t[TORSO].add(rot(st.q[TORSO], r.anchorTorso[i])).subtract(rot(st.q[i], r.anchorPart[i]));
            maxErr = Math.max(maxErr, pred.distanceTo(st.t[i]));
            anchored++;
        }
        boolean anchorsOk = anchored >= 3 && maxErr < 0.08;
        ZombieAIMod.LOGGER.info("[undread] skeleton: {} anchored parts, worst mismatch {} blocks -> {}", anchored,
                String.format(java.util.Locale.ROOT, "%.3f", maxErr), anchorsOk ? "using the joints" : "joints unusable, parts follow the torso by their offsets");
        if (!anchorsOk) {
            java.util.Arrays.fill(r.anchorTorso, null);
            java.util.Arrays.fill(r.anchorPart, null);
            r.useLocal = true;
            Quaternionf lInv = new Quaternionf(r.lying.q[TORSO]).invert();
            Quaternionf sInv = new Quaternionf(st.q[TORSO]).invert();
            for (int i = 0; i < 16; i++) {
                if (i == TORSO || r.lying.t[i] == null || st.t[i] == null) continue;
                r.lyLocal[i] = rot(lInv, r.lying.t[i].subtract(r.lying.t[TORSO]));
                r.stLocal[i] = rot(sInv, st.t[i].subtract(st.t[TORSO]));
            }
        }

        // ---- how it lies: front of the body (from the standing arms) in the lying pose
        java.util.Random rng = new java.util.Random(corpse.getUUID().getMostSignificantBits() ^ corpse.getUUID().getLeastSignificantBits());
        Quaternionf ql = r.lying.q[TORSO], qs = st.q[TORSO];
        Vec3 up = new Vec3(0, 1, 0);
        Vec3 side = st.t[L_ARM] != null && st.t[R_ARM] != null ? st.t[L_ARM].subtract(st.t[R_ARM]) : new Vec3(1, 0, 0);
        Vec3 frontStand = side.cross(up).normalize();
        Quaternionf qsInv = new Quaternionf(qs).invert();
        Vec3 frontLocal = rot(qsInv, frontStand);
        Vec3 spineStand = st.t[HEAD] != null ? st.t[HEAD].subtract(st.t[TORSO]) : up;
        Vec3 spineLocal = rot(qsInv, spineStand.normalize());
        Vec3 frontLying = rot(ql, frontLocal);
        Vec3 spineLying = rot(ql, spineLocal).normalize();
        r.variant = frontLying.y > 0.35 ? FACE_UP : frontLying.y < -0.35 ? FACE_DOWN : SIDE;

        r.q0 = new Quaternionf(ql);
        r.rollEnd = 0.0F;
        if (r.variant == SIDE) {   // first it rolls over onto its back (or belly), whichever is the shorter way
            double best = 0;
            double bestAbs = 9;
            for (Vec3 target : new Vec3[]{up, up.scale(-1)}) {
                Vec3 a = frontLying.subtract(spineLying.scale(frontLying.dot(spineLying)));
                Vec3 b = target.subtract(spineLying.scale(target.dot(spineLying)));
                double ang = Math.atan2(a.cross(b).dot(spineLying), a.dot(b));
                if (Math.abs(ang) < bestAbs) { bestAbs = Math.abs(ang); best = ang; }
            }
            ZombieAIMod.LOGGER.info("[undread] roll: front {} spine {} spineStand {} turn {} deg", fmt(frontLying), fmt(spineLying), fmt(spineStand), Math.round(Math.toDegrees(best)));
            if (ok(spineLying) && spineLying.lengthSqr() > 0.25 && Double.isFinite(best)) {
                Vec3 ax = spineLying.normalize();
                r.q0 = new Quaternionf().fromAxisAngleRad((float) ax.x, (float) ax.y, (float) ax.z, (float) best).mul(ql);
                r.rollEnd = 0.24F;
            } else {
                ZombieAIMod.LOGGER.warn("[undread] roll: the spine direction of the lying body could not be worked out, no roll");
            }
        }
        if (!ok(r.q0)) {
            ZombieAIMod.LOGGER.warn("[undread] rise math: roll target was invalid, using the lying rotation");
            r.q0 = new Quaternionf(ql);
            r.rollEnd = 0.0F;
        }
        r.rTotal = new Quaternionf(qs).mul(new Quaternionf(r.q0).invert());
        if (!ok(r.rTotal)) {
            ZombieAIMod.LOGGER.warn("[undread] rise math: total rotation was invalid, using none");
            r.rTotal = new Quaternionf();
        }
        // hips: where the legs join the torso
        Vec3 hipLocal = null;
        int n = 0;
        for (int i : new int[]{R_LEG, L_LEG}) if (r.anchorTorso[i] != null) { hipLocal = hipLocal == null ? r.anchorTorso[i] : hipLocal.add(r.anchorTorso[i]); n++; }
        hipLocal = n > 0 ? hipLocal.scale(1.0 / n) : spineLocal.scale(-0.6 * Math.max(0.3, spineStand.length()));   // about a torso half-height below its centre
        if (!ok(hipLocal) || hipLocal.length() > 1.0) {
            ZombieAIMod.LOGGER.warn("[undread] hip point {} blocks from the torso centre is not believable, using the spine", String.format(java.util.Locale.ROOT, "%.2f", ok(hipLocal) ? hipLocal.length() : -1.0));
            hipLocal = spineLocal.scale(-0.6 * Math.max(0.3, spineStand.length()));
        }
        Vec3 t0 = r.lying.t[TORSO];
        r.pivot = t0.add(rot(r.q0, hipLocal));
        Vec3 swungEnd = r.pivot.add(rot(r.rTotal, t0.subtract(r.pivot)));
        r.corr = st.t[TORSO].subtract(swungEnd);
        ZombieAIMod.LOGGER.info("[undread] swing about the hips: pivot {} blocks from the torso, end correction {} blocks",
                String.format(java.util.Locale.ROOT, "%.2f", r.pivot.distanceTo(t0)), String.format(java.util.Locale.ROOT, "%.2f", r.corr.length()));
        if (!ok(r.pivot) || !ok(r.corr)) {
            ZombieAIMod.LOGGER.warn("[undread] rise math: pivot/correction invalid, using the torso position");
            r.pivot = t0;
            r.corr = Vec3.ZERO;
        }

        // ---- this zombie's own timing: jittered keyframes of the main rise (progress of the torso, 1 = upright)
        float[][] base = r.variant == FACE_DOWN
                ? new float[][]{{0, 0}, {0.15F, 0.03F}, {0.30F, 0.16F}, {0.36F, 0.14F}, {0.52F, 0.45F}, {0.60F, 0.47F}, {0.82F, 0.96F}, {0.92F, 1.03F}, {1, 1}}
                : new float[][]{{0, 0}, {0.17F, 0.02F}, {0.33F, 0.26F}, {0.38F, 0.22F}, {0.55F, 0.60F}, {0.62F, 0.60F}, {0.84F, 0.98F}, {0.92F, 1.035F}, {1, 1}};
        r.keyT = new float[base.length];
        r.keyE = new float[base.length];
        for (int k = 0; k < base.length; k++) {
            boolean end = k == 0 || k == base.length - 1;
            r.keyT[k] = base[k][0] + (end ? 0 : (rng.nextFloat() - 0.5F) * 0.07F);
            r.keyE[k] = base[k][1] + (end ? 0 : (rng.nextFloat() - 0.5F) * 0.08F);
            if (k > 0 && r.keyT[k] <= r.keyT[k - 1]) r.keyT[k] = r.keyT[k - 1] + 0.01F;
        }
        float tail = r.keyT[base.length - 1];
        for (int k = 0; k < base.length; k++) r.keyT[k] /= tail;
        int baseTicks = com.example.zombieai.config.ZombieAIConfig.UNDREAD_GET_UP_SECONDS.get() * 20;
        r.total = Math.max(30, (int) (baseTicks * (0.8F + rng.nextFloat() * 0.45F)));
        boolean down = r.variant == FACE_DOWN;
        r.delay[R_ARM] = (down ? -0.10F : 0.05F) + (rng.nextFloat() - 0.5F) * 0.08F;
        r.delay[L_ARM] = (down ? -0.10F : 0.05F) + (rng.nextFloat() - 0.5F) * 0.08F;
        r.delay[R_LEG] = (down ? 0.08F : 0.20F) + (rng.nextFloat() - 0.5F) * 0.08F;
        r.delay[L_LEG] = (down ? 0.08F : 0.20F) + (rng.nextFloat() - 0.5F) * 0.08F;
        r.delay[HEAD] = 0.07F + (rng.nextFloat() - 0.5F) * 0.06F;
        for (int i = 0; i < 16; i++) r.twitch[i] = 0.6F + rng.nextFloat() * 1.0F;
        r.headFreq = 0.8F + rng.nextFloat() * 0.5F;
        r.headAmp = 0.8F + rng.nextFloat() * 0.5F;
        r.phase = rng.nextFloat() * 6.28F;
        ZombieAIMod.LOGGER.info("[undread] get-up animation starts: {} ticks, lying {}", r.total,
                r.variant == FACE_UP ? "face up" : r.variant == FACE_DOWN ? "face down" : "on its side");
        return r;
    }

    /** Progress curve of the main rise at time t (0..1): jittered keyframes, eased between them. */
    private static float curve(Rise r, float t) {
        if (t <= 0) return 0.0F;
        for (int k = 1; k < r.keyT.length; k++) {
            if (t <= r.keyT[k]) {
                float u = (t - r.keyT[k - 1]) / (r.keyT[k] - r.keyT[k - 1]);
                return r.keyE[k - 1] + (r.keyE[k] - r.keyE[k - 1]) * smooth(u);
            }
        }
        return 1.0F;
    }

    /**
     * One tick of the rise: the torso swings up about the hips (a sit-up from the back, an arch from the belly, after
     * rolling over first when it lies on its side), the limbs follow in their own time, every part stays attached to
     * the torso at PixelGore's joints, and twitches and head shaking sit on top. Returns true when done.
     */
    public static boolean step(net.minecraft.server.level.ServerLevel level, Entity corpse, Rise r, long now)
            throws ReflectiveOperationException {
        float age = now - r.start;
        if (r.lastWritten != null) {
            Pose cur = decode(corpse.getEntityData().get(poseAccessor));
            if (cur.t[TORSO] != null && cur.t[TORSO].distanceToSqr(r.lastWritten) > 1.0E-3) {
                if (++r.overwrites == 1) ZombieAIMod.LOGGER.info("[undread] PixelGore overwrites the corpse pose while it rises (its own physics fights the animation)");
            }
        }
        float t = Math.min(1.0F, age / r.total);
        float calm = t > 0.9F ? 1.0F - (t - 0.9F) * 6.0F : 1.0F;                 // the shaking eases off at the very end
        float spasm = (age % 37.0F) < 3.0F ? 2.2F : 1.0F;                        // sudden convulsions

        // ---- torso: roll over (if on its side), then swing up about the hips
        Quaternionf qT;
        Vec3 tT;
        float mt = r.rollEnd > 0 ? Math.max(0.0F, (t - r.rollEnd * 0.75F) / (1.0F - r.rollEnd * 0.75F)) : t;
        if (r.rollEnd > 0 && t < r.rollEnd) {
            float rp = smooth(t / r.rollEnd);
            qT = new Quaternionf(r.lying.q[TORSO]).slerp(r.q0, rp);
            tT = r.lying.t[TORSO];
        } else {
            float e = curve(r, mt);
            Quaternionf swing = scaled(r.rTotal, e);
            qT = new Quaternionf(swing).mul(r.q0);
            tT = r.pivot.add(rot(swing, r.lying.t[TORSO].subtract(r.pivot))).add(r.corr.scale(smooth(e)));
        }
        float ta = (0.9F + 0.2F * (float) Math.sin(age * 0.37F + r.phase)) * calm * spasm;   // the torso shudders too
        qT = new Quaternionf().rotationXYZ((float) Math.toRadians(2.2F * ta * Math.sin(age * 1.9F + r.phase)), 0.0F,
                (float) Math.toRadians(2.2F * ta * Math.sin(age * 2.4F))).mul(qT).normalize();

        float wEnd = smooth((t - 0.92F) / 0.08F);   // the last moments: exactly the standing pose
        Pose out = new Pose();
        for (int i = 0; i < 16; i++) {
            if (r.lying.t[i] == null || r.standing.t[i] == null) continue;
            Quaternionf q;
            Vec3 pos;
            if (i == TORSO) {
                q = qT;
                pos = tT;
            } else {
                // world rotation of the part: from how it lies to how it stands, in its own time
                float pt = r.rollEnd > 0 ? Math.max(0.0F, (t - r.rollEnd * 0.75F) / (1.0F - r.rollEnd * 0.75F)) : t;
                float pe = curve(r, Math.max(0.0F, Math.min(1.0F, pt - (i < 6 ? r.delay[i] : 0.1F))));
                pe += 0.03F * (float) Math.sin(age * 0.9F + i * 2.0F) * pe * (1.0F - pe) * 4.0F;   // stutter
                Quaternionf from = new Quaternionf(r.lying.q[i]);
                q = from.slerp(r.standing.q[i], Math.max(0.0F, Math.min(1.08F, pe))).normalize();
                if (i == HEAD) {
                    float a = (0.6F + 0.4F * (float) Math.pow(Math.sin(age * 0.5F * r.headFreq), 2)) * calm * spasm * r.headAmp;
                    q = new Quaternionf().rotationXYZ(
                            (float) Math.toRadians(13 * a * Math.sin(age * 2.9F * r.headFreq + r.phase)),
                            (float) Math.toRadians(26 * a * Math.sin(age * 2.6F * r.headFreq)),
                            (float) Math.toRadians(9 * a * Math.sin(age * 3.7F * r.headFreq + 2.0F))).mul(q).normalize();
                } else {
                    float a = (4.0F + 3.0F * (1.0F - Math.min(1.0F, pe))) * r.twitch[i] * calm * spasm;
                    q = new Quaternionf().rotationXYZ(
                            (float) Math.toRadians(a * Math.sin(age * 1.7F + i * 1.3F)),
                            (float) Math.toRadians(a * 0.6F * Math.sin(age * 2.3F + i * 2.1F)),
                            (float) Math.toRadians(a * Math.sin(age * 1.1F + i))).mul(q).normalize();
                }
                // position: the joint on the part sits exactly on the joint on the torso
                if (r.useLocal && r.lyLocal[i] != null && r.stLocal[i] != null) {
                    Vec3 loc = r.lyLocal[i].lerp(r.stLocal[i], smooth(pe));
                    pos = tT.add(rot(qT, loc));
                } else if (r.anchorTorso[i] != null && r.anchorPart[i] != null) {
                    pos = tT.add(rot(qT, r.anchorTorso[i])).subtract(rot(q, r.anchorPart[i]));
                } else {
                    pos = r.lying.t[i].lerp(r.standing.t[i], smooth(t));
                }
            }
            if (wEnd > 0) {
                pos = pos.lerp(r.standing.t[i], wEnd);
                q = new Quaternionf(q).slerp(r.standing.q[i], wEnd).normalize();
            }
            out.mask |= 1 << i;
            out.t[i] = pos;
            out.q[i] = q;
        }
        for (int i = 0; i < 16; i++) {   // never write a bad value: the client would draw nothing at all
            if (out.t[i] == null) continue;
            if (!ok(out.t[i]) || !ok(out.q[i])) {
                if (!r.warned) {
                    r.warned = true;
                    ZombieAIMod.LOGGER.warn("[undread] rise math produced an invalid value for part {} at {}%, using the lying pose for it", i, Math.round(t * 100.0F));
                }
                out.t[i] = r.lying.t[i];
                out.q[i] = new Quaternionf(r.lying.q[i]);
            }
        }
        // Keep every other key PixelGore put in its pose tag (a counter, flags ...): a tag with only the parts in it can be
        // taken as "no ragdoll" by the client, which would make the corpse vanish the moment the animation starts.
        CompoundTag orig = corpse.getEntityData().get(poseAccessor);
        CompoundTag tag = orig.copy();
        CompoundTag enc = encode(out);
        for (String k : enc.getAllKeys()) tag.put(k, enc.get(k));
        if (r.lastWritten == null) ZombieAIMod.LOGGER.info("[undread] corpse pose tag keys: {}", orig.getAllKeys());
        Object serverRag = ragdollField.get(corpse);
        if (serverRag != null) applyPose.invoke(serverRag, tag, corpse.position());
        corpse.getEntityData().set(poseAccessor, tag);
        corpse.setDeltaMovement(Vec3.ZERO);
        r.lastWritten = out.t[TORSO];
        if (((long) age) % 40 == 0 && out.t[TORSO] != null) {
            ZombieAIMod.LOGGER.info("[undread] rise {}%: torso offset ({}, {}, {}), server ragdoll {}, pose overwritten {}x",
                    Math.round(t * 100.0F), String.format(java.util.Locale.ROOT, "%.2f", out.t[TORSO].x), String.format(java.util.Locale.ROOT, "%.2f", out.t[TORSO].y),
                    String.format(java.util.Locale.ROOT, "%.2f", out.t[TORSO].z), serverRag != null ? "present" : "none", r.overwrites);
        }
        atmosphere(level, corpse, age, r.total, t);
        return t >= 1.0F;
    }

    /** Sounds and particles: a low groan as it starts, bones cracking, souls leaking away, a last groan as it stands. */
    private static void atmosphere(net.minecraft.server.level.ServerLevel level, Entity c, float age, int total, float t) {
        var rnd = level.random;
        double x = c.getX(), y = c.getY(), z = c.getZ();
        if (age < 1.0F) {
            level.playSound(null, x, y, z, net.minecraft.sounds.SoundEvents.ZOMBIE_AMBIENT, net.minecraft.sounds.SoundSource.HOSTILE, 1.4F, 0.5F);
            level.sendParticles(net.minecraft.core.particles.ParticleTypes.SOUL, x, y + 0.2, z, 6, 0.4, 0.1, 0.4, 0.02);
        }
        if (rnd.nextInt(9) == 0) {
            level.playSound(null, x, y, z, net.minecraft.sounds.SoundEvents.BONE_BLOCK_BREAK, net.minecraft.sounds.SoundSource.HOSTILE,
                    1.1F, 0.55F + rnd.nextFloat() * 0.4F);
        }
        if (rnd.nextInt(26) == 0) {
            level.playSound(null, x, y, z, net.minecraft.sounds.SoundEvents.ZOMBIE_HURT, net.minecraft.sounds.SoundSource.HOSTILE,
                    0.8F, 0.4F + rnd.nextFloat() * 0.15F);
        }
        if (rnd.nextInt(5) == 0) {
            level.sendParticles(net.minecraft.core.particles.ParticleTypes.SOUL, x, y + 0.3 + t, z, 1, 0.3, 0.2, 0.3, 0.01);
        }
        if (age >= total - 1) {
            level.playSound(null, x, y, z, net.minecraft.sounds.SoundEvents.ZOMBIE_AMBIENT, net.minecraft.sounds.SoundSource.HOSTILE, 1.6F, 0.45F);
            level.playSound(null, x, y, z, net.minecraft.sounds.SoundEvents.SOUL_ESCAPE, net.minecraft.sounds.SoundSource.HOSTILE, 1.0F, 0.6F);
        }
    }

    private static Pose decode(CompoundTag tag) {
        Pose p = new Pose();
        p.mask = tag.getInt("Mask");
        int[] d = tag.getIntArray("Data");
        int k = 0;
        for (int i = 0; i < 16; i++) {
            if ((p.mask & (1 << i)) == 0 || k + 7 > d.length) continue;
            p.t[i] = new Vec3(d[k] / 4096.0, d[k + 1] / 4096.0, d[k + 2] / 4096.0);
            p.q[i] = new Quaternionf(d[k + 3] / 32767.0F, d[k + 4] / 32767.0F, d[k + 5] / 32767.0F, d[k + 6] / 32767.0F).normalize();
            k += 7;
        }
        return p;
    }

    private static CompoundTag encode(Pose p) {
        int n = Integer.bitCount(p.mask);
        int[] d = new int[n * 7];
        int k = 0;
        for (int i = 0; i < 16; i++) {
            if ((p.mask & (1 << i)) == 0) continue;
            d[k++] = (int) Math.round(p.t[i].x * 4096.0);
            d[k++] = (int) Math.round(p.t[i].y * 4096.0);
            d[k++] = (int) Math.round(p.t[i].z * 4096.0);
            d[k++] = Math.round(p.q[i].x * 32767.0F);
            d[k++] = Math.round(p.q[i].y * 32767.0F);
            d[k++] = Math.round(p.q[i].z * 32767.0F);
            d[k++] = Math.round(p.q[i].w * 32767.0F);
        }
        CompoundTag tag = new CompoundTag();
        tag.putInt("Mask", p.mask);
        tag.putIntArray("Data", d);
        return tag;
    }
}
