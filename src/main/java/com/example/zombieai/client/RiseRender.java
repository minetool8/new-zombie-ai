package com.example.zombieai.client;

import com.example.zombieai.ZombieAIMod;
import com.example.zombieai.ai.ZombieScale;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Husk;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/** Draws a getting-up zombie part by part (replaces its normal render while the rise runs). */
@Mod.EventBusSubscriber(modid = ZombieAIMod.MODID, value = Dist.CLIENT)
public final class RiseRender {
    private RiseRender() {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void pre(RenderLivingEvent.Pre<?, ?> ev) {
        LivingEntity e = ev.getEntity();
        if (!ZombieScale.applies(e)) return;
        float pt = ev.getPartialTick();
        float t = RiseClient.time(e, pt);
        if (t < 0.0F) return;
        if (!(ev.getRenderer().getModel() instanceof HumanoidModel<?> m)) return;
        try {
            RiseClient.Out o = RiseClient.pose(t);
            ResourceLocation tex = ((EntityRenderer) ev.getRenderer()).getTextureLocation(e);
            VertexConsumer vc = ev.getMultiBufferSource().getBuffer(RenderType.entityCutoutNoCull(tex));
            int light = ev.getPackedLight();
            int overlay = LivingEntityRenderer.getOverlayCoords(e, 0.0F);
            float yaw = Mth.rotLerp(pt, e.yBodyRotO, e.yBodyRot);
            float s = ZombieScale.of(e);
            PoseStack ps = ev.getPoseStack();
            ps.pushPose();
            ps.scale(s, s, s);
            if (e instanceof Husk) ps.scale(1.0625F, 1.0625F, 1.0625F);
            ps.mulPose(Axis.YP.rotationDegrees(180.0F - yaw));
            ps.translate(0.0F, 0.0F, o.shift);   // L frame: y up, z back, the zombie looks to -z

            part(ps, vc, light, overlay, m.rightLeg, 0.119F, o.hipY, o.hipZ - o.shift, o.leg[0], 0, 0);
            part(ps, vc, light, overlay, m.leftLeg, -0.119F, o.hipY, o.hipZ - o.shift, o.leg[1], 0, 0);
            part(ps, vc, light, overlay, m.body, 0.0F, o.neckY, o.neckZ - o.shift, o.torso, 0, 0);
            part(ps, vc, light, overlay, m.rightArm, 0.3125F, o.shoulderY[0], o.shoulderZ[0] - o.shift, o.arm[0], 0, 0);
            part(ps, vc, light, overlay, m.leftArm, -0.3125F, o.shoulderY[1], o.shoulderZ[1] - o.shift, o.arm[1], 0, 0);
            float hy = o.neckY, hz = o.neckZ - o.shift;
            part(ps, vc, light, overlay, m.head, 0.0F, hy, hz, o.head, o.headYaw, o.headRoll);
            part(ps, vc, light, overlay, m.hat, 0.0F, hy, hz, o.head, o.headYaw, o.headRoll);
            ps.popPose();
            ev.setCanceled(true);   // the normal render (and PixelGore's draw, when it respects this) is skipped
        } catch (RuntimeException ex) {
            ZombieAIMod.LOGGER.warn("Rise render failed: {}", ex.toString());
        }
    }

    /** Draws one model part with its pivot at (x, y, z) of the L frame, leaning back by a degrees. */
    private static void part(PoseStack ps, VertexConsumer vc, int light, int overlay, ModelPart p,
                             float x, float y, float z, float a, float yawDeg, float rollDeg) {
        p.resetPose();
        p.setPos(0.0F, 0.0F, 0.0F);
        p.setRotation(0.0F, 0.0F, 0.0F);
        ps.pushPose();
        ps.translate(x, y, z);
        ps.mulPose(Axis.ZP.rotationDegrees(rollDeg));
        ps.mulPose(Axis.XP.rotationDegrees(a));
        ps.mulPose(Axis.YP.rotationDegrees(yawDeg));
        ps.scale(-1.0F, -1.0F, 1.0F);   // model space: x flipped, y down
        p.render(ps, vc, light, overlay);
        ps.popPose();
        p.resetPose();
    }
}
