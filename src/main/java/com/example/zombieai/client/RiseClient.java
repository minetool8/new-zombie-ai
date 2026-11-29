package com.example.zombieai.client;

import com.example.zombieai.net.RisePacket;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;

import java.util.HashMap;
import java.util.Map;

/** Client side: the get-up pose of a revived zombie (lying on its back, shudders, props up, stands). */
public final class RiseClient {
    private RiseClient() {}

    private static final class Rise { long start; int total; }
    private static final Map<Integer, Rise> MAP = new HashMap<>();

    public static void accept(RisePacket p) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        Rise r = new Rise();
        r.start = mc.level.getGameTime();
        r.total = Math.max(10, p.ticks);
        if (MAP.size() > 64) MAP.clear();
        MAP.put(p.entityId, r);
    }

    private static float smooth(float u) {
        u = Mth.clamp(u, 0.0F, 1.0F);
        return u * u * (3.0F - 2.0F * u);
    }

    /** {pitchBack degrees, lift in blocks, roll degrees} or null when this entity is not rising. */
    public static float[] pose(LivingEntity e, float partial) {
        Rise r = MAP.get(e.getId());
        if (r == null) return null;
        float t = (e.level().getGameTime() - r.start) + partial;
        if (t >= r.total) { MAP.remove(e.getId()); return null; }
        if (t < 0.0F) t = 0.0F;
        float f = t / r.total;
        float pitch, roll = 0.0F;
        if (f < 0.20F) {                       // lying, twitching
            pitch = 90.0F;
            float k = f / 0.20F;
            roll = Mth.sin(t * 1.7F) * 4.0F * k;
            pitch += Mth.sin(t * 2.3F) * 1.5F * k;
        } else if (f < 0.65F) {                // props up to a slouch
            float u = smooth((f - 0.20F) / 0.45F);
            pitch = 90.0F - 60.0F * u;
            roll = Mth.sin(t * 0.9F) * 3.0F * (1.0F - u);
        } else {                               // stands, with a small lurch
            float u = smooth((f - 0.65F) / 0.35F);
            pitch = 30.0F * (1.0F - u) - Mth.sin(u * Mth.PI) * 6.0F;
        }
        float lift = 0.14F * Mth.sin(Math.max(0.0F, pitch) * Mth.DEG_TO_RAD);
        return new float[]{pitch, lift, roll};
    }
}
