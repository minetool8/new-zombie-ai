package com.example.zombieai.ai;

import com.example.zombieai.ModSounds;
import com.example.zombieai.config.ZombieAIConfig;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.Goal;

import java.util.EnumSet;

/**
 * The scream, in three parts:
 *  1. HOLD (2 s): the zombie stands still, back leaned backwards (client render hook), shivering (Minecraft's own
 *     freezing shake), head thrown up to the sky.
 *  2. SCREAM: the custom scream sound (several copies stacked = loud); the head whips around under the sky, the
 *     body stays locked in place (only the head moves). The zombies around are called.
 *  3. HOLD (2 s): it stays in the pose, then walks / runs on.
 * Only head rotation, the freeze shake and the sound are touched; walk, arm and attack animations are vanilla.
 * Highest priority (0) so nothing interrupts it.
 */
public class ScreamGoal extends Goal {
    private final Mob mob;
    private final PerceptionGoal perception;

    private float lockYaw;
    private double jyaw;
    private double jh = 8.0;

    public ScreamGoal(Mob mob, PerceptionGoal perception) {
        this.mob = mob;
        this.perception = perception;
        setFlags(EnumSet.of(Flag.MOVE, Flag.LOOK));
    }

    @Override public boolean canUse() { return perception.isScreaming(); }
    @Override public boolean canContinueToUse() { return perception.isScreaming(); }
    @Override public boolean requiresUpdateEveryTick() { return true; }

    @Override
    public void start() {
        mob.getNavigation().stop();
        lockYaw = mob.yBodyRot;
        jyaw = 0.0;
        jh = 9.0;
    }

    @Override
    public void tick() {
        int e = perception.screamElapsed();
        int screamStart = PerceptionGoal.SCREAM_PRE;
        int screamEnd = perception.screamTotal() - PerceptionGoal.SCREAM_POST;
        RandomSource r = mob.getRandom();
        mob.getNavigation().stop();

        // Shiver (vanilla freezing shake; the value is above anything powder snow gives, which marks the scream
        // pose for the client's lean). Body locked: only the head may turn.
        mob.setTicksFrozen(200);
        mob.setYRot(lockYaw);
        mob.yRotO = lockYaw;
        mob.yBodyRot = lockYaw;
        mob.yBodyRotO = lockYaw;

        boolean screaming = e >= screamStart && e < screamEnd;
        if (screaming && e % 2 == 0) {
            jyaw = Math.toRadians((r.nextDouble() - 0.5) * 70.0);   // stays inside the head's range: body never follows
            jh = 5.0 + r.nextDouble() * 6.0;
        } else if (!screaming) {
            jyaw = 0.0;
            jh = 9.0;
        }
        double a = Math.toRadians(lockYaw) + jyaw;
        double tx = mob.getX() - Math.sin(a) * 2.0;
        double tz = mob.getZ() + Math.cos(a) * 2.0;
        mob.getLookControl().setLookAt(tx, mob.getEyeY() + jh, tz, 70.0F, 70.0F);

        if (e == screamStart) {
            float vol = ZombieAIConfig.SCREAM_VOLUME.get().floatValue();
            int layers = ZombieAIConfig.SCREAM_LAYERS.get();
            // Stacked copies add up (one sound is capped at 100%); a tiny pitch spread keeps them from cancelling out.
            if (ZombieAIConfig.SCREAM_PLAY_ALL.get()) {
                for (var snd : ModSounds.SCREAMS) {
                    layer(snd.get(), vol, Math.max(1, layers / 2));
                }
            } else {
                layer(ModSounds.SCREAMS.get(perception.screamVariant()).get(), vol, layers);
            }
            perception.callPack();   // every zombie in the radius hears it
        }
        perception.screamStep();
    }

    private void layer(net.minecraft.sounds.SoundEvent sound, float vol, int copies) {
        for (int i = 0; i < copies; i++) {
            float pitch = 1.0F + (i - copies / 2.0F) * 0.008F;
            mob.level().playSound(null, mob.getX(), mob.getY(), mob.getZ(), sound, SoundSource.HOSTILE, vol, pitch);
        }
    }

    @Override
    public void stop() {
        mob.setTicksFrozen(0);   // shivering ends, the lean ends
    }
}
