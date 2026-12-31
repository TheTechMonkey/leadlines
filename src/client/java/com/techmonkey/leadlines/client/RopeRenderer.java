package com.techmonkey.leadlines.client;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.model.object.leash.LeashKnotModel;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;

import net.fabricmc.fabric.api.client.rendering.v1.level.LevelSubmitContext;

import com.techmonkey.leadlines.PendingRope;
import com.techmonkey.leadlines.Rope;
import com.techmonkey.leadlines.RopeEnd;
import com.techmonkey.leadlines.Ropes;

/**
 * Draws every rope and knot in the level. Ropes use vanilla's lead drawing in short pieces so
 * they hang in a curve (sagging by their slack setting); knots use the vanilla lead knot model.
 * Chains hang in the same curve, drawn like the chain block (two crossed strips of its texture)
 * so resource packs apply, with two loops of chain around the knot.
 * Each end is lit by the air in front of the block it's tied to, not the inside of the block.
 */
public final class RopeRenderer {
    private static final Identifier KNOT_TEXTURE = Identifier.withDefaultNamespace("textures/entity/lead_knot/lead_knot.png");
    /** Pieces a rope is drawn in, so it can hang in a curve. */
    private static final int SEGMENTS = 12;
    /** Don't draw ropes farther away than this. */
    private static final double MAX_RENDER_DISTANCE = 192.0;

    /** Chain pieces per block: each is half the chain texture, so the links keep their shape in a curve. */
    private static final int CHAIN_PIECES_PER_BLOCK = 2;
    /** Half the width of a chain strip (the chain block's is 3 pixels wide). */
    private static final double CHAIN_HALF_WIDTH = 1.5 / 16.0;
    private static final float CHAIN_STRIP_U = 3.0F / 16.0F;
    /** Loops around a chain knot: just outside a fence post, one above the other. */
    private static final double CHAIN_LOOP_HALF_SIZE = 0.17;
    private static final double[] CHAIN_LOOP_HEIGHTS = {-0.1, 0.1};
    /** How much a chain sags while it runs to a player's hand. */
    private static final float HELD_CHAIN_SAG = 0.06F;

    private static final Map<Item, RenderType> CHAIN_RENDER_TYPES = new HashMap<>();
    private static LeashKnotModel knotModel;
    private static final EntityRenderState KNOT_STATE = new EntityRenderState();

    private RopeRenderer() {
    }

    /** A knot is drawn once for leads and once per kind of chain tied to it. */
    private record DrawnKnot(Vec3 point, Item item) {
    }

    public static void render(LevelSubmitContext context) {
        Minecraft minecraft = Minecraft.getInstance();
        ClientLevel level = minecraft.level;
        if (level == null) {
            return;
        }
        Vec3 camera = context.levelState().cameraRenderState.pos;
        float partialTicks = context.levelState().worldPartialTicks;
        PoseStack poseStack = context.poseStack();
        SubmitNodeCollector collector = context.submitNodeCollector();
        double maxDistanceSqr = MAX_RENDER_DISTANCE * MAX_RENDER_DISTANCE;

        Set<DrawnKnot> knotsDrawn = new HashSet<>();
        for (Rope rope : Ropes.network(level).ropes()) {
            Vec3 middle = rope.a().point().lerp(rope.b().point(), 0.5);
            if (middle.distanceToSqr(camera) > maxDistanceSqr) {
                continue;
            }
            float sag = Ropes.SLACK_SAG[Math.floorMod(rope.slack(), Ropes.SLACK_SAG.length)];
            if (rope.item() == Items.LEAD) {
                submitRope(collector, poseStack, level, camera, rope.a().point(), rope.a().lightProbe(), rope.b().point(), rope.b().lightProbe(), sag);
            } else {
                submitChain(collector, poseStack, level, camera, rope.a().point(), rope.a().lightProbe(), rope.b().point(), rope.b().lightProbe(), sag, rope.item());
            }
            for (RopeEnd end : new RopeEnd[] {rope.a(), rope.b()}) {
                if (knotsDrawn.add(new DrawnKnot(end.point(), rope.item()))) {
                    submitKnot(collector, poseStack, level, camera, end, rope.item());
                }
            }
        }

        // Ropes players are stringing run from the knot to their hand, hanging like a held lead.
        for (Player player : level.players()) {
            PendingRope pending = Ropes.pending(player);
            if (pending == null || !pending.dimension().equals(level.dimension())
                    || pending.from().point().distanceToSqr(camera) > maxDistanceSqr) {
                continue;
            }
            RopeEnd from = pending.from();
            Vec3 hand = player.getRopeHoldPosition(partialTicks);
            Vec3 eyes = player.getEyePosition(partialTicks);
            if (pending.item() == Items.LEAD) {
                submitHeldRope(collector, poseStack, level, camera, from, hand, eyes);
            } else {
                submitChain(collector, poseStack, level, camera, from.point(), from.lightProbe(), hand, eyes, HELD_CHAIN_SAG, pending.item());
            }
            if (knotsDrawn.add(new DrawnKnot(from.point(), pending.item()))) {
                submitKnot(collector, poseStack, level, camera, from, pending.item());
            }
        }
    }

    private static void submitRope(SubmitNodeCollector collector, PoseStack poseStack, ClientLevel level, Vec3 camera,
            Vec3 start, Vec3 startProbe, Vec3 end, Vec3 endProbe, float sagFraction) {
        BlockPos startLightPos = BlockPos.containing(startProbe);
        BlockPos endLightPos = BlockPos.containing(endProbe);
        int startBlockLight = level.getBrightness(LightLayer.BLOCK, startLightPos);
        int startSkyLight = level.getBrightness(LightLayer.SKY, startLightPos);
        int endBlockLight = level.getBrightness(LightLayer.BLOCK, endLightPos);
        int endSkyLight = level.getBrightness(LightLayer.SKY, endLightPos);
        double sag = sagFraction * start.distanceTo(end);

        Vec3 previous = start;
        for (int i = 1; i <= SEGMENTS; i++) {
            double t = (double) i / SEGMENTS;
            double t0 = (double) (i - 1) / SEGMENTS;
            Vec3 point = start.lerp(end, t).subtract(0.0, sag * 4.0 * t * (1.0 - t), 0.0);
            EntityRenderState.LeashState piece = new EntityRenderState.LeashState();
            piece.start = previous;
            piece.end = point;
            piece.offset = previous.subtract(camera);
            piece.startBlockLight = (int) Math.round(startBlockLight + (endBlockLight - startBlockLight) * t0);
            piece.endBlockLight = (int) Math.round(startBlockLight + (endBlockLight - startBlockLight) * t);
            piece.startSkyLight = (int) Math.round(startSkyLight + (endSkyLight - startSkyLight) * t0);
            piece.endSkyLight = (int) Math.round(startSkyLight + (endSkyLight - startSkyLight) * t);
            piece.slack = false;
            collector.submitLeash(poseStack, piece);
            previous = point;
        }
    }

    private static void submitHeldRope(SubmitNodeCollector collector, PoseStack poseStack, ClientLevel level, Vec3 camera,
            RopeEnd from, Vec3 hand, Vec3 holderEyes) {
        BlockPos startLightPos = BlockPos.containing(from.lightProbe());
        BlockPos endLightPos = BlockPos.containing(holderEyes);
        EntityRenderState.LeashState leash = new EntityRenderState.LeashState();
        leash.start = from.point();
        leash.end = hand;
        leash.offset = from.point().subtract(camera);
        leash.startBlockLight = level.getBrightness(LightLayer.BLOCK, startLightPos);
        leash.startSkyLight = level.getBrightness(LightLayer.SKY, startLightPos);
        leash.endBlockLight = level.getBrightness(LightLayer.BLOCK, endLightPos);
        leash.endSkyLight = level.getBrightness(LightLayer.SKY, endLightPos);
        leash.slack = true;
        collector.submitLeash(poseStack, leash);
    }

    private static void submitKnot(SubmitNodeCollector collector, PoseStack poseStack, ClientLevel level, Vec3 camera, RopeEnd knot, Item item) {
        if (item != Items.LEAD) {
            submitChainKnot(collector, poseStack, level, camera, knot, item);
            return;
        }
        if (knotModel == null) {
            knotModel = new LeashKnotModel(Minecraft.getInstance().getEntityModels().bakeLayer(ModelLayers.LEASH_KNOT));
        }
        BlockPos lightPos = BlockPos.containing(knot.lightProbe());
        int light = LightCoordsUtil.pack(level.getBrightness(LightLayer.BLOCK, lightPos), level.getBrightness(LightLayer.SKY, lightPos));
        Vec3 point = knot.point();
        poseStack.pushPose();
        // The knot model is drawn from the knot's base, like the vanilla knot entity.
        poseStack.translate(point.x - camera.x, point.y - 0.25 - camera.y, point.z - camera.z);
        poseStack.scale(-1.0F, -1.0F, 1.0F);
        collector.submitModel(knotModel, KNOT_STATE, poseStack, KNOT_TEXTURE, light, OverlayTexture.NO_OVERLAY, 0);
        poseStack.popPose();
    }

    /** The chain's own block texture; waxed copper chains look like the unwaxed ones. */
    private static RenderType chainRenderType(Item item) {
        return CHAIN_RENDER_TYPES.computeIfAbsent(item, chain -> {
            Identifier id = BuiltInRegistries.ITEM.getKey(chain);
            String name = id.getPath().startsWith("waxed_") ? id.getPath().substring("waxed_".length()) : id.getPath();
            return RenderTypes.entityCutoutCull(id.withPath("textures/block/" + name + ".png"));
        });
    }

    private static void submitChain(SubmitNodeCollector collector, PoseStack poseStack, ClientLevel level, Vec3 camera,
            Vec3 start, Vec3 startProbe, Vec3 end, Vec3 endProbe, float sagFraction, Item item) {
        double length = start.distanceTo(end);
        if (length < 1.0E-3) {
            return;
        }
        BlockPos startLightPos = BlockPos.containing(startProbe);
        BlockPos endLightPos = BlockPos.containing(endProbe);
        int startBlockLight = level.getBrightness(LightLayer.BLOCK, startLightPos);
        int startSkyLight = level.getBrightness(LightLayer.SKY, startLightPos);
        int endBlockLight = level.getBrightness(LightLayer.BLOCK, endLightPos);
        int endSkyLight = level.getBrightness(LightLayer.SKY, endLightPos);

        Vec3 span = end.subtract(start);
        double sag = sagFraction * length;
        // The whole chain hangs in one upright plane, so its sideways direction never changes.
        Vec3 side = new Vec3(-span.z, 0.0, span.x);
        side = side.lengthSqr() < 1.0E-6 ? new Vec3(1.0, 0.0, 0.0) : side.normalize();
        int pieces = Math.max(1, (int) Math.round(length * CHAIN_PIECES_PER_BLOCK));
        Vec3[] points = new Vec3[pieces + 1];
        Vec3[] firstEdge = new Vec3[pieces + 1];
        Vec3[] secondEdge = new Vec3[pieces + 1];
        int[] lights = new int[pieces + 1];
        for (int i = 0; i <= pieces; i++) {
            double t = (double) i / pieces;
            points[i] = start.lerp(end, t).subtract(0.0, sag * 4.0 * t * (1.0 - t), 0.0).subtract(camera);
            Vec3 along = span.subtract(0.0, sag * 4.0 * (1.0 - 2.0 * t), 0.0).normalize();
            Vec3 up = side.cross(along).normalize();
            firstEdge[i] = side.add(up).normalize().scale(CHAIN_HALF_WIDTH);
            secondEdge[i] = side.subtract(up).normalize().scale(CHAIN_HALF_WIDTH);
            lights[i] = LightCoordsUtil.pack((int) Math.round(startBlockLight + (endBlockLight - startBlockLight) * t),
                    (int) Math.round(startSkyLight + (endSkyLight - startSkyLight) * t));
        }
        collector.submitCustomGeometry(poseStack, chainRenderType(item), (pose, consumer) -> {
            for (int i = 0; i < pieces; i++) {
                float v0 = (float) (i % CHAIN_PIECES_PER_BLOCK) / CHAIN_PIECES_PER_BLOCK;
                float v1 = v0 + 1.0F / CHAIN_PIECES_PER_BLOCK;
                strip(consumer, pose, points[i], points[i + 1], firstEdge[i], firstEdge[i + 1], 0.0F, v0, v1, lights[i], lights[i + 1]);
                strip(consumer, pose, points[i], points[i + 1], secondEdge[i], secondEdge[i + 1], CHAIN_STRIP_U, v0, v1, lights[i], lights[i + 1]);
            }
        });
    }

    /** Two square loops of chain around the knot, like it's wrapped around a post. */
    private static void submitChainKnot(SubmitNodeCollector collector, PoseStack poseStack, ClientLevel level, Vec3 camera, RopeEnd knot, Item item) {
        BlockPos lightPos = BlockPos.containing(knot.lightProbe());
        int light = LightCoordsUtil.pack(level.getBrightness(LightLayer.BLOCK, lightPos), level.getBrightness(LightLayer.SKY, lightPos));
        Vec3 center = knot.point().subtract(camera);
        Vec3 edge = new Vec3(0.0, CHAIN_HALF_WIDTH, 0.0);
        collector.submitCustomGeometry(poseStack, chainRenderType(item), (pose, consumer) -> {
            for (int loop = 0; loop < CHAIN_LOOP_HEIGHTS.length; loop++) {
                Vec3 middle = center.add(0.0, CHAIN_LOOP_HEIGHTS[loop], 0.0);
                float u = loop * CHAIN_STRIP_U;
                double[][] corners = {{-1, -1}, {1, -1}, {1, 1}, {-1, 1}, {-1, -1}};
                for (int i = 0; i < 4; i++) {
                    Vec3 from = middle.add(corners[i][0] * CHAIN_LOOP_HALF_SIZE, 0.0, corners[i][1] * CHAIN_LOOP_HALF_SIZE);
                    Vec3 to = middle.add(corners[i + 1][0] * CHAIN_LOOP_HALF_SIZE, 0.0, corners[i + 1][1] * CHAIN_LOOP_HALF_SIZE);
                    strip(consumer, pose, from, to, edge, edge, u, 0.0F, (float) (2.0 * CHAIN_LOOP_HALF_SIZE), light, light);
                }
            }
        });
    }

    /**
     * One flat piece of chain, drawn once for each side so both are lit as if facing up, like the
     * chain block. (A single two-sided piece gets a nearly black back.)
     */
    private static void strip(VertexConsumer consumer, PoseStack.Pose pose, Vec3 from, Vec3 to, Vec3 fromEdge, Vec3 toEdge,
            float u, float v0, float v1, int fromLight, int toLight) {
        float u1 = u + CHAIN_STRIP_U;
        vertex(consumer, pose, from.subtract(fromEdge), u, v0, fromLight);
        vertex(consumer, pose, from.add(fromEdge), u1, v0, fromLight);
        vertex(consumer, pose, to.add(toEdge), u1, v1, toLight);
        vertex(consumer, pose, to.subtract(toEdge), u, v1, toLight);

        vertex(consumer, pose, to.subtract(toEdge), u, v1, toLight);
        vertex(consumer, pose, to.add(toEdge), u1, v1, toLight);
        vertex(consumer, pose, from.add(fromEdge), u1, v0, fromLight);
        vertex(consumer, pose, from.subtract(fromEdge), u, v0, fromLight);
    }

    private static void vertex(VertexConsumer consumer, PoseStack.Pose pose, Vec3 position, float u, float v, int light) {
        consumer.addVertex(pose, (float) position.x, (float) position.y, (float) position.z)
                .setColor(-1)
                .setUv(u, v)
                .setOverlay(OverlayTexture.NO_OVERLAY)
                .setLight(light)
                .setNormal(pose, 0.0F, 1.0F, 0.0F);
    }
}
