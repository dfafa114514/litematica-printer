//#if MC >= 12111
package me.aleksilassila.litematica.printer.printer;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.utils.mods.LitematicaUtils;
import me.aleksilassila.litematica.printer.utils.minecraft.NetworkUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.BlastFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.BrewingStandBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CrafterBlock;
import net.minecraft.world.level.block.DispenserBlock;
import net.minecraft.world.level.block.DropperBlock;
import net.minecraft.world.level.block.FurnaceBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.SmokerBlock;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Client side remote container cache.
 *
 * <p>Scans the Litematica selection for containers, teleports next to each one
 * with the same route the long range placement uses, opens it, stores its
 * contents and closes it again. Position packets are capped at 20 per tick so a
 * long route is spread over several ticks. Turning the option off clears the
 * cache.</p>
 */
public final class RemoteContainerFetcher {
    private enum Phase { IDLE, OUTBOUND, OPENING, WAIT_CONTENT, INBOUND }

    private static final int MAX_PACKETS_PER_TICK = 20;
    private static final int CONTENT_WAIT_TICKS = 2;
    private static final int CONTENT_TIMEOUT_TICKS = 10;

    private static final Map<BlockPos, List<ItemStack>> cached = new HashMap<>();
    @Nullable
    private static List<BlockPos> candidates;
    private static Phase phase = Phase.IDLE;
    @Nullable
    private static BlockPos target;
    private static Vec3 returnPos = Vec3.ZERO;
    private static List<Vec3> outboundPoints = List.of();
    private static List<Vec3> inboundPoints = List.of();
    private static int outboundIndex;
    private static int inboundIndex;
    private static int waitTicks;

    private RemoteContainerFetcher() {
    }

    public static void tick(Minecraft minecraft) {
        if (!Configs.Special.REMOTE_FETCH.getBooleanValue()) {
            clear();
            return;
        }
        LocalPlayer player = minecraft.player;
        ClientLevel level = minecraft.level;
        if (player == null || level == null) {
            clear();
            return;
        }
        switch (phase) {
            case IDLE -> startNext(player, level);
            case OUTBOUND -> sendOutbound(player);
            case OPENING -> openContainer(minecraft, player);
            case WAIT_CONTENT -> waitContent(player);
            case INBOUND -> sendInbound(player);
        }
    }

    public static Map<BlockPos, List<ItemStack>> cachedContainers() {
        return Collections.unmodifiableMap(cached);
    }

    public static void clear() {
        cached.clear();
        candidates = null;
        phase = Phase.IDLE;
        target = null;
        outboundPoints = List.of();
        inboundPoints = List.of();
        outboundIndex = 0;
        inboundIndex = 0;
        waitTicks = 0;
    }

    private static void startNext(LocalPlayer player, ClientLevel level) {
        if (candidates == null) {
            candidates = scanContainers(level);
        }
        int range = Configs.Special.REMOTE_FETCH_RANGE.getIntegerValue();
        double rangeSqr = (double) range * range;
        boolean layerMode = Configs.Special.REMOTE_FETCH_LAYER.getBooleanValue();
        int playerY = player.blockPosition().getY();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos pos : candidates) {
            if (cached.containsKey(pos)) {
                continue;
            }
            if (layerMode && Math.abs(pos.getY() - playerY) > 1) {
                continue;
            }
            double dist = pos.distToCenterSqr(player.position());
            if (dist > rangeSqr) {
                continue;
            }
            if (dist < bestDist) {
                bestDist = dist;
                best = pos;
            }
        }
        if (best == null) {
            return;
        }
        RemotePlacementHelper.TeleportPlan plan = RemotePlacementHelper.planFor(best);
        if (plan == null) {
            cached.put(best, List.of());
            return;
        }
        target = best;
        returnPos = player.position();
        outboundPoints = RemotePlacementHelper.packetPoints(plan.path());
        inboundPoints = RemotePlacementHelper.reversePoints(outboundPoints);
        outboundIndex = 0;
        inboundIndex = 0;
        phase = Phase.OUTBOUND;
    }

    private static void sendOutbound(LocalPlayer player) {
        int sent = 0;
        while (outboundIndex < outboundPoints.size() && sent < MAX_PACKETS_PER_TICK) {
            Vec3 point = outboundPoints.get(outboundIndex++);
            NetworkUtils.sendPacket(new ServerboundMovePlayerPacket.Pos(
                    point.x, point.y, point.z, player.onGround(), player.horizontalCollision));
            sent++;
        }
        if (outboundIndex >= outboundPoints.size()) {
            phase = Phase.OPENING;
        }
    }

    private static void openContainer(Minecraft minecraft, LocalPlayer player) {
        if (target == null || minecraft.gameMode == null) {
            beginReturn();
            return;
        }
        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(target), Direction.UP, target, false);
        minecraft.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        waitTicks = 0;
        phase = Phase.WAIT_CONTENT;
    }

    private static void waitContent(LocalPlayer player) {
        waitTicks++;
        if (waitTicks < CONTENT_WAIT_TICKS) {
            return;
        }
        if (player.containerMenu != player.inventoryMenu) {
            List<ItemStack> contents = new ArrayList<>();
            for (ItemStack stack : player.containerMenu.getItems()) {
                contents.add(stack.copy());
            }
            if (target != null) {
                cached.put(target, contents);
            }
            player.closeContainer();
            beginReturn();
            return;
        }
        if (waitTicks > CONTENT_TIMEOUT_TICKS) {
            if (target != null) {
                cached.put(target, List.of());
            }
            beginReturn();
        }
    }

    private static void beginReturn() {
        phase = Phase.INBOUND;
        inboundIndex = 0;
    }

    private static void sendInbound(LocalPlayer player) {
        int sent = 0;
        while (inboundIndex < inboundPoints.size() && sent < MAX_PACKETS_PER_TICK) {
            Vec3 point = inboundPoints.get(inboundIndex++);
            NetworkUtils.sendPacket(new ServerboundMovePlayerPacket.Pos(
                    point.x, point.y, point.z, player.onGround(), player.horizontalCollision));
            sent++;
        }
        if (inboundIndex >= inboundPoints.size()) {
            NetworkUtils.sendPacket(new ServerboundMovePlayerPacket.Pos(
                    returnPos.x, returnPos.y, returnPos.z,
                    player.onGround(), player.horizontalCollision));
            phase = Phase.IDLE;
            target = null;
        }
    }

    /**
     * Container positions come from the schematic, not the live client world, so
     * the selection can be scanned even when the client chunks are not loaded.
     */
    private static List<BlockPos> scanContainers(ClientLevel level) {
        Level schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic == null) {
            return List.of();
        }
        Set<BlockPos> found = new LinkedHashSet<>();
        for (PrinterBox box : LitematicaUtils.createSelection1Boxes()) {
            for (BlockPos pos : box) {
                if (isContainer(schematic.getBlockState(pos))) {
                    found.add(pos.immutable());
                }
            }
        }
        return List.copyOf(found);
    }

    private static boolean isContainer(BlockState state) {
        Block block = state.getBlock();
        return block instanceof ChestBlock
                || block instanceof BarrelBlock
                || block instanceof ShulkerBoxBlock
                || block instanceof HopperBlock
                || block instanceof DispenserBlock
                || block instanceof DropperBlock
                || block instanceof FurnaceBlock
                || block instanceof BlastFurnaceBlock
                || block instanceof SmokerBlock
                || block instanceof BrewingStandBlock
                || block instanceof CrafterBlock;
    }
}
//#endif
