package com.example.zombieai.ai;

import net.minecraft.util.Mth;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Husk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Where the zombie's body really is while it falls / gets up: the SAME pose the client draws ({@link RisePose}) turned
 * into world coordinates. Two things come out of it:
 *  - a hitbox that tightly wraps the animated body (used for projectile / melee / gun collision on both sides), and
 *  - capsules for the head, torso, arms and legs, so a hit is classified by the part of the animated body it touched
 *    (a head lying on the ground is still the head).
 * Pure math + Mob getters: usable on the server and on the client.
 */
public final class BodyBox {
    private BodyBox() {}

    public static final float HEAD_LEN = 0.5F, ARM_LEN = 0.75F;

    /** A point on the animated body and the zone (1 head, 0 body) it is in. */
    public record Contact(Vec3 pos, int zone) {}

    private static final java.util.Map<Mob, Body> CURRENT = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** The animated body this mob currently has (its hitbox follows it), or null while it stands / walks normally. */
    public static Body bodyOf(Mob mob) { return CURRENT.get(mob); }

    /** Makes the mob's real hitbox the animated body. Call every tick while the pose plays (server AND client). */
    public static void apply(Mob mob, int variant, float t, float moved) {
        Body b = of(mob, variant, t, moved);
        mob.setBoundingBox(b.box);
        CURRENT.put(mob, b);
    }

    /** The ordinary (symmetric) hitbox for where the mob stands, with the zombieai size scale. */
    public static AABB normalBox(Mob mob) {
        net.minecraft.world.entity.EntityDimensions d = mob.getDimensions(mob.getPose());
        if (ZombieScale.applies(mob)) d = d.scale(ZombieScale.of(mob));
        return d.makeBoundingBox(mob.position());
    }

    /** Back to the ordinary box before the mob is moved (Entity.move re-centres the position on the box). */
    public static void resetBox(Mob mob) {
        mob.setBoundingBox(normalBox(mob));
    }

    /** Back to the normal hitbox (the pose is over). */
    public static void clear(Mob mob) {
        if (CURRENT.remove(mob) != null) resetBox(mob);
    }

    /** Scale the model is drawn with (same as the client's pose draw). */
    public static float scaleOf(Mob mob) {
        return ZombieScale.of(mob) * (mob instanceof Husk ? 1.0625F : 1.0F);
    }

    /**
     * @param variant the get-up / fall variant playing
     * @param t       ticks into it
     * @param moved   blocks the zombie has really moved since the pose started (crawling get-ups move forward on the
     *                server; the pose is anchored to where it started)
     */
    public static Body of(Mob mob, int variant, float t, float moved) {
        RisePose.Out o = RisePose.pose(variant, t);
        float dz = variant == RiseMath.HEADSHOT_FALL ? 0.0F : moved;
        float sg = scaleOf(mob);
        double rad = Math.toRadians(mob.yBodyRot);
        double fx = -Math.sin(rad), fz = Math.cos(rad);        // the way it faces
        double rx = -Math.cos(rad), rz = -Math.sin(rad);       // its right hand
        double ox = mob.getX(), oy = mob.getY(), oz = mob.getZ();

        Body b = new Body();
        // L frame (x right, y up, z back) -> world
        java.util.function.BiFunction<double[], Double, Vec3> w = (p, unused) -> new Vec3(
                ox + sg * (p[0] * rx - p[2] * fx), oy + sg * p[1], oz + sg * (p[0] * rz - p[2] * fz));

        double[] hipC = {0.0, o.hipY, o.hipZ + dz};
        double[] neck = {0.0, o.neckY, o.neckZ + dz};
        double hr = Math.toRadians(o.head);
        double[] headTop = {0.0, o.neckY + HEAD_LEN * Math.cos(hr), o.neckZ + dz + HEAD_LEN * Math.sin(hr)};
        double rg = 1.0;   // radii are in model units; scaled below
        b.head = new Bone(w.apply(neck, 0.0), w.apply(headTop, 0.0), 0.27 * sg * rg);
        b.torso = new Bone(w.apply(hipC, 0.0), w.apply(neck, 0.0), 0.26 * sg * rg);
        for (int i = 0; i < 2; i++) {
            double side = i == 0 ? 1.0 : -1.0;
            double la = Math.toRadians(o.leg[i]);
            double[] hip = {side * 0.119, o.hipY, o.hipZ + dz};
            double[] foot = {side * 0.119, o.hipY - RisePose.LEG * Math.cos(la), o.hipZ + dz - RisePose.LEG * Math.sin(la)};
            b.legs[i] = new Bone(w.apply(hip, 0.0), w.apply(foot, 0.0), 0.15 * sg);
            double aa = Math.toRadians(o.arm[i]);
            double[] sh = {side * 0.3125, o.shoulderY[i], o.shoulderZ[i] + dz};
            double[] hand = {side * 0.3125, o.shoulderY[i] - ARM_LEN * Math.cos(aa), o.shoulderZ[i] + dz - ARM_LEN * Math.sin(aa)};
            b.arms[i] = new Bone(w.apply(sh, 0.0), w.apply(hand, 0.0), 0.15 * sg);
        }

        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        Bone[] all = {b.head, b.torso, b.arms[0], b.arms[1], b.legs[0], b.legs[1]};
        for (Bone bone : all) {
            for (Vec3 p : new Vec3[]{bone.a(), bone.b()}) {
                minX = Math.min(minX, p.x - bone.r()); maxX = Math.max(maxX, p.x + bone.r());
                minY = Math.min(minY, p.y - bone.r()); maxY = Math.max(maxY, p.y + bone.r());
                minZ = Math.min(minZ, p.z - bone.r()); maxZ = Math.max(maxZ, p.z + bone.r());
            }
        }
        minY = Math.max(minY, oy);                       // never below the floor it stands on
        maxY = Math.max(maxY, minY + 0.2);
        b.box = new AABB(minX, minY, minZ, maxX, maxY, maxZ);
        return b;
    }
}
