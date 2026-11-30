package com.example.zombieai.client;

import com.example.zombieai.ai.RiseMath;
import com.example.zombieai.net.RisePacket;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;

import java.util.HashMap;
import java.util.Map;

/**
 * Get-up animations, part by part. Side view of the body in the "L frame" (origin = where the zombie stands, y up,
 * z BACK, the zombie looks to -z). A part's angle a is how far its top leans backwards (0 upright, 90 lying on its back,
 * -90 lying on its stomach). Everything is attached: hips -> torso (neck) -> head / shoulders -> arms; legs hang on the hips.
 * Variants: 0 normal, 1 stomach, 2 broken legs on the back, 3 broken legs on the stomach, 4 headshot fall + short get-up (see RiseMath).
 */
public final class RiseClient {
    private RiseClient() {}

    private static final class Rise { long start; int total, variant; double x, z; }
    private static final Map<Integer, Rise> MAP = new HashMap<>();

    public static final float LEG = 0.75F, TORSO = 0.75F, SHOULDER = 0.625F, GROUND = 0.13F;

    public static void accept(RisePacket p) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        Rise r = new Rise();
        r.start = mc.level.getGameTime();
        r.variant = Mth.clamp(p.variant, 0, 4);
        r.total = RiseMath.total(r.variant);
        var e = mc.level.getEntity(p.entityId);
        if (e != null) { r.x = e.getX(); r.z = e.getZ(); }
        if (MAP.size() > 64) MAP.clear();
        MAP.put(p.entityId, r);
    }

    public static final class Time {
        public float t;
        public int variant;
        public float moved;   // blocks the entity has really moved since the start (it crawls forward on the server)
    }

    /** The running rise of this entity, or null. Broken-leg get-ups hold their last pose until the crawl starts. */
    public static Time time(LivingEntity e, float partial) {
        Rise r = MAP.get(e.getId());
        if (r == null) return null;
        if (r.variant == RiseMath.HEADSHOT_FALL && e.isDeadOrDying()) { MAP.remove(e.getId()); return null; }
        float t = (e.level().getGameTime() - r.start) + partial;
        if (t >= r.total) {
            boolean hold = RiseMath.broken(r.variant) && e.getPose() != Pose.SWIMMING && t < r.total + 100;
            if (!hold) { MAP.remove(e.getId()); return null; }
            t = r.total - 0.01F;
        }
        Time o = new Time();
        o.t = Math.max(0.0F, t);
        o.variant = r.variant;
        o.moved = (float) Math.hypot(e.getX() - r.x, e.getZ() - r.z);
        return o;
    }

    /** Pose, meters / degrees, L frame. Index 0 = right side, 1 = left side. */
    public static final class Out {
        public float hipY, hipZ, torso, head, headYaw, headRoll, neckY, neckZ;
        public final float[] armRoll = new float[2];
        public final float[] leg = new float[2], arm = new float[2], armSplay = new float[2], legSplay = new float[2];
        public final float[] shoulderY = new float[2], shoulderZ = new float[2];
    }

    // ------------------------------------------------------------------------------------------ helpers
    static float sm(float u) { return RiseMath.sm(u); }
    static float c01(float u) { return Mth.clamp(u, 0.0F, 1.0F); }
    static float rad(float d) { return d * Mth.DEG_TO_RAD; }
    static float acosDeg(float v) { return (float) Math.toDegrees(Math.acos(Mth.clamp(v, -1.0F, 1.0F))); }

    /** Key frames time,value,time,value,... eased between (so the movement never snaps). */
    static float k(float t, float... kv) {
        if (t <= kv[0]) return kv[1];
        for (int i = 0; i + 3 < kv.length; i += 2) {
            if (t < kv[i + 2]) return Mth.lerp(sm((t - kv[i]) / (kv[i + 2] - kv[i])), kv[i + 1], kv[i + 3]);
        }
        return kv[kv.length - 1];
    }

    /** Arm angle that points the arm from the shoulder (sy, sz) towards the point (ey, ez). */
    private static float reach(float sy, float sz, float ey, float ez) {
        return (float) Math.toDegrees(Math.atan2(-(ez - sz), -(ey - sy)));
    }

    /** Hip height for legs at angle a with the feet on the ground. */
    static float hipFromLeg(float a) { return LEG * Mth.cos(rad(a)) + 0.125F * Mth.sin(rad(Math.abs(a))); }

    static void chain(Out o) {
        float tr = rad(o.torso);
        o.neckY = o.hipY + TORSO * Mth.cos(tr);
        o.neckZ = o.hipZ + TORSO * Mth.sin(tr);
        for (int i = 0; i < 2; i++) {
            o.shoulderY[i] = o.hipY + SHOULDER * Mth.cos(tr);
            o.shoulderZ[i] = o.hipZ + SHOULDER * Mth.sin(tr);
        }
    }

    static float headClamp(float a, float neckY) {
        float cmax = acosDeg((0.26F - neckY) / 0.25F);
        return a >= 0.0F ? Math.min(a, cmax) : -Math.min(-a, cmax);
    }

    /** A hanging arm: it lags behind the torso's movement and cannot go through the ground. */
    private static float hang(float sy, float lag, float sway) {
        return Math.max(acosDeg((sy - GROUND) / LEG), lag + sway);
    }

    public static Out pose(int variant, float t) {
        Out o;
        switch (variant) {
            case 1: o = stomach(t); break;
            case 2: o = brokenBack(t); break;
            case 3: o = brokenStomach(t); break;
            case 4: o = fallRecover(t); break;
            default: o = normal(t); break;
        }
        life(o, variant, t);
        return o;
    }

    /** A short shaky burst (decaying wobble) that repeats every 'period' ticks. */
    private static float pulse(float t, float period, float len, float off) {
        float u = ((t + off) % period) / len;
        return u >= 1.0F ? 0.0F : (1.0F - u) * (1.0F - u) * Mth.sin(u * Mth.PI * 4.0F);
    }

    /**
     * Secondary motion on top of the key frames so the body never looks rigid: loose arms sway, limbs and head twitch, the head
     * lolls. Only joints that cannot detach are touched (rotations about shoulders, hips and neck), never the spine.
     */
    private static void life(Out o, int v, float t) {
        float total = RiseMath.total(v);
        float a = sm(t / 16.0F) * (RiseMath.broken(v) ? 1.0F : 1.0F - sm((t - (total - 24.0F)) / 24.0F));
        for (int i = 0; i < 2; i++) {
            float sg = i == 0 ? 1.0F : -1.0F;
            o.armRoll[i] = sg * (4.0F * Mth.sin(0.21F * t + i * 2.4F) + 11.0F * pulse(t, 47.0F + 13.0F * i, 10.0F, 21.0F * i)) * a;
            o.armSplay[i] += sg * (5.0F * Mth.sin(0.17F * t + i * 1.3F) + 7.0F * pulse(t, 53.0F + 9.0F * i, 9.0F, 11.0F * i)) * a;
            o.legSplay[i] += sg * (2.5F * Mth.sin(0.15F * t + 1.9F * i) + 5.0F * pulse(t, 71.0F + 7.0F * i, 10.0F, 17.0F * i)) * a;
        }
        o.headYaw += (10.0F * pulse(t, 61.0F, 10.0F, 7.0F) + 3.0F * Mth.sin(0.13F * t)) * a;
        o.headRoll += (5.0F * pulse(t, 53.0F, 8.0F, 19.0F) + 4.0F * Mth.sin(0.19F * t + 0.8F)) * a;
    }

    // ------------------------------------------------------------------------------------------ variation 1 (unchanged)
    private static float legAvg(float t) {
        float a = 90.0F - 20.0F * sm((t - 10.0F) / 30.0F);
        a -= 70.0F * sm((t - 40.0F) / 55.0F);
        a -= 3.0F * Mth.sin(Mth.PI * c01((t - 82.0F) / 24.0F));
        return a;
    }

    private static float hipY1(float t) { float a = rad(legAvg(t)); return LEG * Mth.cos(a) + 0.125F * Mth.sin(Math.max(0.0F, a)); }

    private static float torso1(float t) {
        float drag = acosDeg((GROUND - hipY1(t)) / TORSO);
        float a = Mth.lerp(sm((t - 70.0F) / 42.0F), drag, 0.0F);
        return a - 14.0F * Mth.sin(Mth.PI * c01((t - 96.0F) / 32.0F));
    }

    private static Out normal(float t) {
        Out o = new Out();
        float la = legAvg(t);
        o.hipY = hipY1(t);
        o.hipZ = LEG * Mth.sin(rad(la)) - LEG * (Mth.clamp(la, 0.0F, 90.0F) / 90.0F);   // the feet slide in under the hips
        float kick = sm((t - 12.0F) / 8.0F) * (1.0F - sm((t - 38.0F) / 10.0F));
        o.leg[0] = la + 14.0F * Mth.sin(t * 0.55F) * kick;
        o.leg[1] = la + 12.0F * Mth.sin(t * 0.50F + 1.3F) * kick;
        o.torso = torso1(t);
        chain(o);
        float lag = 0.9F * (o.torso - torso1(t - 6.0F));
        float sy = o.shoulderY[0];
        for (int i = 0; i < 2; i++) {
            float sway = 7.0F * Mth.sin(0.33F * t + i * 2.0F) * sm((t - 70.0F) / 20.0F);
            float h = Math.max(acosDeg((sy - GROUND) / LEG), hang(sy, lag, sway) + (i == 0 ? 0.0F : 3.0F));
            float u = sm((t - (112.0F + i * 5.0F)) / 28.0F);
            o.arm[i] = Mth.lerp(u, h, 80.0F) + 12.0F * Mth.sin(Mth.PI * u);
        }
        float h = Math.min(torso1(t - 7.0F), acosDeg((0.26F - o.neckY) / 0.25F));
        float uh = sm((t - 110.0F) / 30.0F);
        o.head = Mth.lerp(uh, h, 0.0F);
        float env = Mth.sin(Mth.PI * c01((t - 108.0F) / 36.0F));
        o.headYaw = 6.0F * Mth.sin(0.2F * t) * (1.0F - uh) + 28.0F * env * Mth.sin(0.45F * (t - 108.0F));
        o.headRoll = 8.0F * Mth.sin(0.25F * t) * sm((t - 60.0F) / 10.0F) * (1.0F - sm((t - 108.0F) / 10.0F));
        return o;
    }

    // ------------------------------------------------------------------------------------------ variation 2: stomach
    private static float legs2(float t) { return k(t, 0, -90, 60, -90, 122, -52, 164, 0); }
    private static float torso2(float t) { return k(t, 0, -90, 16, -90, 72, -40, 114, -40, 164, 0); }

    private static Out stomach(float t) {
        Out o = new Out();
        float la = legs2(t);
        o.hipY = hipFromLeg(la);
        o.hipZ = 0.0F;
        float w = sm((t - 60.0F) / 30.0F) * (1.0F - sm((t - 150.0F) / 20.0F));   // loose legs swing about
        for (int i = 0; i < 2; i++) {
            o.leg[i] = legs2(t - 5.0F * i) + 7.0F * w * Mth.sin(0.23F * t + i * 2.1F);
            o.legSplay[i] = (i == 0 ? 1 : -1) * 8.0F * sm((t - 60.0F) / 30.0F) * (1.0F - sm((t - 140.0F) / 24.0F));
        }
        o.torso = torso2(t) + 4.0F * Mth.sin(0.17F * t) * sm((t - 30.0F) / 20.0F) * (1.0F - sm((t - 140.0F) / 30.0F))
                - 5.0F * Mth.sin(Mth.PI * c01((t - 152.0F) / 28.0F));
        chain(o);
        float sy = o.shoulderY[0], sz = o.shoulderZ[0];
        float lag = 0.9F * (o.torso - torso2(t - 6.0F));
        for (int i = 0; i < 2; i++) {
            float ti = t - 4.0F * i;
            float plant = sm((ti - 14.0F) / 16.0F) * (1.0F - sm((ti - 112.0F) / 22.0F));
            float ik = reach(sy, sz, 0.08F, -0.95F);
            float sway = 7.0F * Mth.sin(0.3F * t + i * 2.3F) * sm((t - 110.0F) / 20.0F) * (1.0F - sm((t - 170.0F) / 20.0F));
            float hg = hang(sy, lag, sway);
            float base = Mth.lerp(sm((ti - 96.0F) / 16.0F), 80.0F, hg);
            float a = Mth.lerp(plant, base, ik);
            float up = sm((t - (176.0F + 6.0F * i)) / 26.0F);   // the arms wake up after the head has started
            o.arm[i] = Mth.lerp(up, a, 80.0F) + 10.0F * Mth.sin(Mth.PI * up);
        }
        float hh = torso2(t - 8.0F) - 62.0F * sm((t - 14.0F) / 30.0F);   // the head hangs
        hh = headClamp(hh, o.neckY);
        float uh = sm((t - 164.0F) / 30.0F);
        o.head = Mth.lerp(uh, hh, 0.0F);
        o.headRoll = 7.0F * Mth.sin(0.21F * t) * sm((t - 40.0F) / 20.0F) * (1.0F - uh);
        o.headYaw = 7.0F * Mth.sin(0.17F * t + 1.0F) * (1.0F - uh) + 22.0F * Mth.sin(Mth.PI * c01((t - 164.0F) / 26.0F)) * Mth.sin(0.4F * (t - 164.0F));
        return o;
    }

    // ------------------------------------------------------------------------------------------ variation 3: broken legs, on the back
    private static float torso3(float t) { return k(t, 0, 90, 18, 90, 46, 76, 100, 50, 142, 14, 156, 14, 196, -48); }

    private static Out brokenBack(float t) {
        Out o = new Out();
        o.hipY = 0.125F;
        o.hipZ = 0.0F;
        float move = sm((t - 40.0F) / 30.0F);
        for (int i = 0; i < 2; i++) {   // the legs are dead weight: they only shift when the hips are moved
            o.leg[i] = 90.0F + 3.0F * Mth.sin(0.19F * t + i * 1.7F) * move * Math.min(1.0F, Math.abs(torso3(t) - torso3(t - 4.0F)) * 0.6F + 0.2F);
            o.legSplay[i] = (i == 0 ? 1 : -1) * (6.0F + 8.0F * sm((t - 100.0F) / 60.0F));
        }
        o.torso = torso3(t) + 2.0F * Mth.sin(0.21F * t) * move;
        chain(o);
        float sy = o.shoulderY[0], sz = o.shoulderZ[0];
        float search = sm((t - 8.0F) / 10.0F) * (1.0F - sm((t - 44.0F) / 10.0F));   // the hands feel about on the ground
        for (int i = 0; i < 2; i++) {
            float plant = sm((t - (46.0F + 4.0F * i)) / 16.0F);
            float ez = k(t, 0, 0.5F, 128, 0.5F, 176, -0.55F);
            float ey = 0.08F + 0.25F * Mth.sin(Mth.PI * c01((t - 128.0F) / 48.0F));
            float ik = reach(sy, sz, ey, ez + o.hipZ);
            float a = Mth.lerp(plant, 90.0F, ik);
            o.arm[i] = Math.max(a, Mth.lerp(plant, acosDeg((sy - GROUND) / LEG), -90.0F));   // never through the ground
            o.armSplay[i] = (i == 0 ? 1 : -1) * (30.0F * Mth.sin(0.28F * t + i * Mth.PI) * search + 8.0F * (1.0F - plant));
        }
        float hh = torso3(t - 8.0F) - 25.0F * sm((t - 60.0F) / 40.0F) - 30.0F * sm((t - 14.0F) / 30.0F) * (1.0F - sm((t - 60.0F) / 20.0F));
        o.head = headClamp(hh, o.neckY);
        o.headRoll = 8.0F * Mth.sin(0.23F * t) * sm((t - 20.0F) / 20.0F);
        o.headYaw = 12.0F * Mth.sin(0.15F * t + 0.7F) * sm((t - 150.0F) / 30.0F);
        return o;
    }

    // ------------------------------------------------------------------------------------------ variation 4: broken legs, on the stomach
    private static float legs4(float t) { return k(t, 0, -90, 96, -90, 126, -50, 144, -52, 156, -90); }
    private static float torso4(float t) { return k(t, 0, -90, 40, -90, 96, -42, 126, -20, 140, -24, 156, -80, 168, -72, 190, -56); }

    private static Out brokenStomach(float t) {
        Out o = new Out();
        float la = legs4(t);
        o.hipY = hipFromLeg(la);
        float dist = RiseMath.dist(3, t);
        o.hipZ = k(t, 0, 0, 96, 0, 126, -0.15F, 156, 0) - dist;
        for (int i = 0; i < 2; i++) {   // limp: follow the hips late, drag behind
            o.leg[i] = legs4(t - 5.0F * i) + 5.0F * Mth.sin(0.2F * t + i * 2.0F) * sm((t - 90.0F) / 20.0F);
            o.legSplay[i] = (i == 0 ? 1 : -1) * 7.0F * sm((t - 90.0F) / 40.0F);
        }
        float crawl = sm((t - 160.0F) / 15.0F);
        o.torso = torso4(t) + 3.0F * Mth.sin(0.3F * (t - 160.0F)) * crawl;
        chain(o);
        float sy = o.shoulderY[0], sz = o.shoulderZ[0];
        for (int i = 0; i < 2; i++) {
            float plant = sm((t - (12.0F + 5.0F * i)) / 20.0F);
            float p = (t - 170.0F) * 0.12F + i * Mth.PI;
            float ez = Mth.lerp(crawl, -0.9F, o.hipZ - 0.95F + 0.30F * Mth.sin(p));
            float ey = 0.08F + 0.2F * Math.max(0.0F, Mth.cos(p)) * crawl;
            float ik = reach(sy, sz, ey, ez);
            o.arm[i] = Mth.lerp(plant, 80.0F, ik);
        }
        float hh = headClamp(torso4(t - 9.0F) - 62.0F * sm((t - 14.0F) / 30.0F), o.neckY);
        float uh = sm((t - 190.0F) / 30.0F);   // only moves again once the upper body is stable
        o.head = Mth.lerp(uh, hh, -35.0F + 6.0F * Mth.sin(0.3F * (t - 190.0F)) * uh);
        o.headRoll = 7.0F * Mth.sin(0.2F * t) * (1.0F - uh);
        o.headYaw = 10.0F * Mth.sin(0.16F * t) * (1.0F - uh) + 16.0F * Mth.sin(0.35F * (t - 190.0F)) * uh;
        return o;
    }

    // ------------------------------------------------------------------------------------------ variation 5: headshot fall, then a short get-up
    private static final float FALL = 22.0F, RECOVER_SPEED = 1.25F;

    private static Out mix(Out a, Out b, float w) {
        Out o = new Out();
        o.hipY = Mth.lerp(w, a.hipY, b.hipY); o.hipZ = Mth.lerp(w, a.hipZ, b.hipZ);
        o.torso = Mth.lerp(w, a.torso, b.torso); o.head = Mth.lerp(w, a.head, b.head);
        o.headYaw = Mth.lerp(w, a.headYaw, b.headYaw); o.headRoll = Mth.lerp(w, a.headRoll, b.headRoll);
        o.neckY = Mth.lerp(w, a.neckY, b.neckY); o.neckZ = Mth.lerp(w, a.neckZ, b.neckZ);
        for (int i = 0; i < 2; i++) {
            o.leg[i] = Mth.lerp(w, a.leg[i], b.leg[i]); o.arm[i] = Mth.lerp(w, a.arm[i], b.arm[i]);
            o.armSplay[i] = Mth.lerp(w, a.armSplay[i], b.armSplay[i]); o.legSplay[i] = Mth.lerp(w, a.legSplay[i], b.legSplay[i]);
            o.armRoll[i] = Mth.lerp(w, a.armRoll[i], b.armRoll[i]);
            o.shoulderY[i] = Mth.lerp(w, a.shoulderY[i], b.shoulderY[i]); o.shoulderZ[i] = Mth.lerp(w, a.shoulderZ[i], b.shoulderZ[i]);
        }
        return o;
    }

    /** Knocked off balance: falls onto its back, then gets up with the normal get-up played a little faster (the head lags: it is the normal get-up's). */
    private static Out fallRecover(float t) {
        float u = 6.0F + (t - FALL) * RECOVER_SPEED;
        if (t >= FALL + 4.0F) return normal(u);
        Out f = falling(t);
        if (t < FALL - 4.0F) return f;
        return mix(f, normal(u), sm((t - (FALL - 4.0F)) / 8.0F));
    }

    private static Out falling(float t) {
        Out o = new Out();
        float u = c01(t / 16.0F);
        float th = 90.0F * u * u - 4.0F * Mth.sin(Mth.PI * c01((t - 16.0F) / 8.0F));   // gathers speed, small bounce on the ground
        float c = Mth.cos(rad(th)), s = Mth.sin(rad(th));
        o.hipY = LEG * c + 0.125F * s;
        o.hipZ = LEG * s - LEG * (Mth.clamp(th, 0.0F, 90.0F) / 90.0F);
        for (int i = 0; i < 2; i++) o.leg[i] = th + 3.0F * Mth.sin(0.6F * t + i * 1.4F) * sm((t - 4.0F) / 6.0F);
        float lag = c01((t - 2.0F) / 16.0F);
        o.torso = 90.0F * lag * lag;
        chain(o);
        for (int i = 0; i < 2; i++) {
            float out = i == 0 ? 1.0F : -1.0F;
            o.arm[i] = Mth.lerp(sm((t - 6.0F) / 16.0F), 80.0F + 60.0F * sm(t / 6.0F), 90.0F);   // thrown up, then falls along the body
            o.armSplay[i] = -out * 10.0F * sm(t / 6.0F) * (1.0F - sm((t - 10.0F) / 10.0F));
        }
        float hl = c01((t - 4.0F) / 16.0F);
        o.head = headClamp(90.0F * hl * hl, o.neckY);
        o.headRoll = 8.0F * Mth.sin(0.3F * t) * sm((t - 14.0F) / 8.0F);
        return o;
    }
}
