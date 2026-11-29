package com.example.zombieai.ai;

import com.example.zombieai.ZombieAIMod;
import com.example.zombieai.config.ZombieAIConfig;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraftforge.fml.ModList;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Random;

/**
 * PixelGore compat (reflection only, the mod runs without it): zombie bodies slowly grow back, but only up to
 * {@code bodyHealMaxFraction} (80%) of the damage they took: ceiling = lowest voxel count + 0.8 * (full - lowest).
 * PixelGore itself only regenerates players.
 */
public final class BodyHeal {
    private BodyHeal() {}

    /** Detected by its classes, not by a guessed mod id (the id of the jar is not known to be "pixelgore"). */
    public static final boolean PIXELGORE = detect();
    private static String failReason = "";

    private static boolean detect() {
        try {
            Class.forName("com.pixelg.gore.body.BodyState", false, BodyHeal.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return ModList.get().isLoaded("pixelgore");
        }
    }

    /** One line for the test command: is the PixelGore link working? */
    public static String statusText() {
        if (!PIXELGORE) return "PixelGore NOT found (classes com.pixelg.gore.* missing)";
        if (!init()) return "PixelGore found but its API did not match: " + failReason;
        return "PixelGore API OK";
    }
    public static final String K_FULL = "zombieai_vfull";
    public static final String K_LOW = "zombieai_vlow";
    private static final Random RANDOM = new Random();

    private static boolean failed;
    private static boolean ready;
    private static Method get, regenerate, grid, count, save, load, syncMob, syncCorpse;
    private static Field lastDamage, corpseBody;
    private static Object[] parts;
    public static Class<?> corpseClass;

    private static boolean init() {
        if (failed) return false;
        if (ready) return true;
        try {
            Class<?> cap = Class.forName("com.pixelg.gore.body.BodyCapability");
            Class<?> state = Class.forName("com.pixelg.gore.body.BodyState");
            Class<?> part = Class.forName("com.pixelg.gore.body.BodyPart");
            Class<?> net = Class.forName("com.pixelg.gore.network.GoreNetwork");
            corpseClass = Class.forName("com.pixelg.gore.entity.CorpseEntity");
            get = cap.getMethod("get", Entity.class);
            regenerate = state.getMethod("regenerate", int.class, Random.class);
            grid = state.getMethod("grid", part);
            count = Class.forName("com.pixelg.gore.body.VoxelGrid").getMethod("count");
            save = state.getMethod("save");
            load = state.getMethod("load", CompoundTag.class);
            lastDamage = state.getField("lastDamageTime");
            parts = part.getEnumConstants();
            syncMob = net.getMethod("syncToTrackers", net.minecraft.world.entity.LivingEntity.class, state);
            syncCorpse = net.getMethod("syncCorpseToTrackers", corpseClass);
            corpseBody = corpseClass.getDeclaredField("body");
            corpseBody.setAccessible(true);
            ready = true;
            return true;
        } catch (ReflectiveOperationException | LinkageError e) {
            failed = true;
            failReason = e.toString();
            ZombieAIMod.LOGGER.warn("PixelGore body healing / undread revival is off (API not found): {}", e.toString());
            return false;
        }
    }

    public static boolean available() { return PIXELGORE && init(); }

    public static Object bodyOf(Entity e) throws ReflectiveOperationException { return get.invoke(null, e); }
    public static Object corpseBody(Entity corpse) throws ReflectiveOperationException { return corpseBody.get(corpse); }
    public static CompoundTag saveBody(Object body) throws ReflectiveOperationException { return (CompoundTag) save.invoke(body); }
    public static void loadBody(Object body, CompoundTag t) throws ReflectiveOperationException { load.invoke(body, t); }
    public static void syncMob(Mob m, Object body) throws ReflectiveOperationException { syncMob.invoke(null, m, body); }
    public static void syncCorpse(Entity c) throws ReflectiveOperationException { syncCorpse.invoke(null, c); }

    public static int count(Object body) throws ReflectiveOperationException {
        int n = 0;
        for (Object p : parts) {
            Object g = grid.invoke(body, p);
            if (g != null) n += (Integer) count.invoke(g);   // a part without a grid counts as empty
        }
        return n;
    }

    /** Grows back up to {@code want} voxels, never above the 80% ceiling. @return voxels grown */
    public static int healLimited(Object body, int want, int full, int low) throws ReflectiveOperationException {
        int ceiling = ceiling(full, low);
        int n = Math.min(want, ceiling - count(body));
        return n > 0 ? (Integer) regenerate.invoke(body, n, RANDOM) : 0;
    }

    public static int ceiling(int full, int low) {
        return low + (int) (ZombieAIConfig.BODY_HEAL_MAX_FRACTION.get() * Math.max(0, full - low));
    }

    public static int corpseVoxelsPerStep() {
        return Math.max(1, (int) Math.round(ZombieAIConfig.UNDREAD_CORPSE_HEAL_VOXELS_PER_SECOND.get() / 2.0));
    }

    public static int voxelsPerStep() {
        return Math.max(1, (int) Math.round(ZombieAIConfig.BODY_HEAL_VOXELS_PER_SECOND.get() / 2.0));
    }

    /** Called every tick on the server for zombies / husks; works every 10th tick. */
    public static void tick(Mob mob) {
        if (!PIXELGORE || !ZombieAIConfig.BODY_HEAL_ENABLED.get() || !mob.isAlive()) return;
        if ((mob.tickCount + mob.getId()) % 10 != 0 || !init()) return;
        try {
            Object body = bodyOf(mob);
            if (body == null) return;
            CompoundTag d = mob.getPersistentData();
            int cur = count(body);
            int full = Math.max(d.getInt(K_FULL), cur);
            int low = d.contains(K_LOW) ? Math.min(d.getInt(K_LOW), cur) : cur;
            d.putInt(K_FULL, full);
            d.putInt(K_LOW, low);
            long last = lastDamage.getLong(body);
            if (last != 0L && mob.level().getGameTime() - last < ZombieAIConfig.BODY_HEAL_DELAY_SECONDS.get() * 20L) return;
            healLimited(body, voxelsPerStep(), full, low);   // marks the body dirty; PixelGore syncs it
        } catch (ReflectiveOperationException | RuntimeException e) {
            failed = true;
            ZombieAIMod.LOGGER.warn("PixelGore body healing stopped: {}", e.toString());
        }
    }
}
