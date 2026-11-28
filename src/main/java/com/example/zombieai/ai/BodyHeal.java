package com.example.zombieai.ai;

import com.example.zombieai.config.ZombieAIConfig;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraftforge.fml.ModList;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Random;

/**
 * PixelGore compat: the body has no health, so what PixelGore breaks off a zombie slowly grows back.
 * PixelGore only regenerates players; this calls its own BodyState.regenerate() for zombies / husks a few seconds
 * after the last wound. Reflection only, so the mod builds and runs without PixelGore.
 */
public final class BodyHeal {
    private BodyHeal() {}

    public static final boolean PIXELGORE = ModList.get().isLoaded("pixelgore");
    private static final Random RANDOM = new Random();

    private static boolean failed;
    private static Method get;          // BodyCapability.get(Entity) -> BodyState
    private static Method regenerate;   // BodyState.regenerate(int, Random) -> int
    private static Field lastDamage;    // BodyState.lastDamageTime (long)

    private static boolean init() {
        if (failed) return false;
        if (get != null) return true;
        try {
            Class<?> cap = Class.forName("com.pixelg.gore.body.BodyCapability");
            Class<?> state = Class.forName("com.pixelg.gore.body.BodyState");
            get = cap.getMethod("get", Entity.class);
            regenerate = state.getMethod("regenerate", int.class, Random.class);
            lastDamage = state.getField("lastDamageTime");
            return true;
        } catch (ReflectiveOperationException | LinkageError e) {
            failed = true;
            com.example.zombieai.ZombieAIMod.LOGGER.warn("PixelGore body healing is off (API not found): {}", e.toString());
            return false;
        }
    }

    /** Called every tick on the server for zombies / husks; works every 10th tick. */
    public static void tick(Mob mob) {
        if (!PIXELGORE || !ZombieAIConfig.BODY_HEAL_ENABLED.get() || !mob.isAlive()) return;
        if ((mob.tickCount + mob.getId()) % 10 != 0 || !init()) return;
        try {
            Object body = get.invoke(null, mob);
            if (body == null) return;
            long last = lastDamage.getLong(body);
            long wait = ZombieAIConfig.BODY_HEAL_DELAY_SECONDS.get() * 20L;
            if (last != 0L && mob.level().getGameTime() - last < wait) return;   // still being shot at
            int voxels = Math.max(1, (int) Math.round(ZombieAIConfig.BODY_HEAL_VOXELS_PER_SECOND.get() / 2.0));
            regenerate.invoke(body, voxels, RANDOM);   // marks the body dirty itself; PixelGore syncs it to clients
        } catch (ReflectiveOperationException | RuntimeException e) {
            failed = true;
            com.example.zombieai.ZombieAIMod.LOGGER.warn("PixelGore body healing stopped: {}", e.toString());
        }
    }
}
