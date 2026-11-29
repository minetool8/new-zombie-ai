package com.example.zombieai.client;

import com.example.zombieai.net.RisePacket;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;

import java.util.HashMap;
import java.util.Map;

/**
 * Get-up of a revived zombie, part by part. Side view of the body in the "L frame": y up, z BACK (the zombie looks to -z).
 * A part's angle a is how far its top leans backwards (0 = upright, 90 = lying on its back, feet towards -z).
 * Every part stays attached: hips -> torso (neck) -> head / shoulders -> arms, the legs hang from the hips and the feet
 * stay planted while the legs swing up.
 * Stages: 1 legs kick and push the hips up, torso drags on the ground like a ragdoll  2 torso follows (limp head and arms)
 * 3 arms and head wake up and take control.
 */
public final class RiseClient {
    private RiseClient() {}

    private static final class Rise { long start; int total; }
    private static final Map<Integer, Rise> MAP = new HashMap<>();

    public static final float LEG = 0.75F, TORSO = 0.75F, SHOULDER = 0.625F, GROUND = 0.13F;

    public static void accept(RisePacket p) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        Rise r = new Rise();
        r.start = mc.level.getGameTime();
        r.total = Math.max(40, p.ticks - 4);
        if (MAP.size() > 64) MAP.clear();
        MAP.put(p.entityId, r);
    }

    /** Age in ticks of the running rise, or -1. */
    public static float time(LivingEntity e, float partial) {
        Rise r = MAP.get(e.getId());
        if (r == null) return -1.0F;
        float t = (e.level().getGameTime() - r.start) + partial;
        if (t >= r.total) { MAP.remove(e.getId()); return -1.0F; }
        return Math.max(0.0F, t);
    }

    /** The pose: everything in meters / degrees, L frame. Index 0 = right side, 1 = left side. */
    public static final class Out {
        public float hipY, hipZ, shift;
        public float torso, head, headYaw, headRoll, neckY, neckZ;
        public final float[] leg = new float[2], arm = new float[2];
        public final float[] shoulderY = new float[2], shoulderZ = new float[2];
        public float headLift;
    }

    private static float sm(float u) { u = Mth.clamp(u, 0.0F, 1.0F); return u * u * (3.0F - 2.0F * u); }
    private static float c01(float u) { return Mth.clamp(u, 0.0F, 1.0F); }
    private static float rad(float d) { return d * Mth.DEG_TO_RAD; }
    private static float acosDeg(float v) { return (float) Math.toDegrees(Math.acos(Mth.clamp(v, -1.0F, 1.0F))); }

    /** Average angle of the legs: pelvis thrust, then the legs push the hips up over the planted feet. */
    private static float legAvg(float t) {
        float a = 90.0F - 20.0F * sm((t - 10.0F) / 30.0F);
        a -= 70.0F * sm((t - 40.0F) / 55.0F);
        a -= 3.0F * Mth.sin(Mth.PI * c01((t - 82.0F) / 24.0F));
        return a;
    }

    private static float hipY(float t) { float a = rad(legAvg(t)); return LEG * Mth.cos(a) + 0.125F * Mth.sin(Math.max(0.0F, a)); }

    /** Torso: drags on the ground behind the rising hips, then swings up (lurching forward) and straightens. */
    private static float torso(float t) {
        float drag = acosDeg((GROUND - hipY(t)) / TORSO);
        float a = Mth.lerp(sm((t - 70.0F) / 42.0F), drag, 0.0F);
        return a - 14.0F * Mth.sin(Mth.PI * c01((t - 96.0F) / 32.0F));
    }

    public static Out pose(float t) {
        Out o = new Out();
        float la = legAvg(t);
        o.hipY = hipY(t);
        o.shift = -LEG * (Mth.clamp(la, 0.0F, 90.0F) / 90.0F);   // feet slide in from where they lay to under the hips
        o.hipZ = LEG * Mth.sin(rad(la)) + o.shift;
        float k = sm((t - 12.0F) / 8.0F) * (1.0F - sm((t - 38.0F) / 10.0F));   // kicking while the body is still down
        o.leg[0] = la + 14.0F * Mth.sin(t * 0.55F) * k;
        o.leg[1] = la + 12.0F * Mth.sin(t * 0.50F + 1.3F) * k;

        o.torso = torso(t);
        float tr = rad(o.torso);
        o.neckY = o.hipY + TORSO * Mth.cos(tr);
        o.neckZ = o.hipZ + TORSO * Mth.sin(tr);

        // arms: loose, hanging (they cannot go through the ground), lagging behind the torso, then they wake up
        float lag = 0.9F * (o.torso - torso(t - 6.0F));
        float sy = o.hipY + SHOULDER * Mth.cos(tr);
        float sz = o.hipZ + SHOULDER * Mth.sin(tr);
        float hang = Math.max(acosDeg((sy - GROUND) / LEG), lag);
        for (int i = 0; i < 2; i++) {
            float sway = 7.0F * Mth.sin(0.33F * t + i * 2.0F) * sm((t - 70.0F) / 20.0F);
            float h = Math.max(acosDeg((sy - GROUND) / LEG), hang + sway + (i == 0 ? 0.0F : 3.0F));
            float u = sm((t - (112.0F + i * 5.0F)) / 28.0F);
            o.arm[i] = Mth.lerp(u, h, 80.0F) + 12.0F * Mth.sin(Mth.PI * u);
            o.shoulderY[i] = sy;
            o.shoulderZ[i] = sz;
        }

        // head: follows the torso late and limply (turned up off the ground), then looks around and takes control
        float cmax = acosDeg((0.26F - o.neckY) / 0.25F);
        float h = Math.min(torso(t - 7.0F), cmax);
        float uh = sm((t - 110.0F) / 30.0F);
        o.head = Mth.lerp(uh, h, 0.0F);
        float env = Mth.sin(Mth.PI * c01((t - 108.0F) / 36.0F));
        o.headYaw = 6.0F * Mth.sin(0.2F * t) * (1.0F - uh) + 28.0F * env * Mth.sin(0.45F * (t - 108.0F));
        o.headRoll = 8.0F * Mth.sin(0.25F * t) * sm((t - 60.0F) / 10.0F) * (1.0F - sm((t - 108.0F) / 10.0F));
        return o;
    }
}
