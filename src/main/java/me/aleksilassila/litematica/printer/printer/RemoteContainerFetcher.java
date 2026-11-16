//#if MC >= 12111
package me.aleksilassila.litematica.printer.printer;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.integration.quickshulker.QuickShulkerClicks;
import me.aleksilassila.litematica.printer.utils.mods.LitematicaUtils;
import me.aleksilassila.litematica.printer.utils.minecraft.NetworkUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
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
 * Client side remote container cache and fetcher.
 *
 * <p>Scans the Litematica selection for containers, teleports next to each one
 * with the long range placement route, opens it, caches its contents and closes
 * it again. When the printer reports a missing material the cached containers
 * are visited again and the item is quick-moved into the inventory. Position
 * packets are capped at 20 per tick; longer routes continue on the next tick.
 * Turning the option off clears the cache.</p>
 */
public final class RemoteContainerFetcher {
    private enum Phase { IDLE, OUTBOUND, OPENING, WAIT_CONTENT, CLICK_WAIT, INBOUND }

    private static final int MAX_PACKETS_PER_TICK = 20;
    private static final int CONTENT_WAIT_TICKS = 2;
    private static final int CONTENT_TIMEOUT_TICKS = 10;
    private static final int CLICK_WAIT_TICKS = 2;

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

    private static boolean fetching;
    @Nullable
    private static Item fetchItem;
    private static List<BlockPos> fetchTargets = List.of();
    private static int fetchIndex;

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
            case CLICK_WAIT -> waitClick(player);
            case INBOUND -> sendInbound(player);
        }
    }

    /**
     * Called by the missing-material tracker. Selects cached containers that hold
     * the item and starts a fetch cycle. Average distribution is achieved by
     * rotating through the containers one stack at a time.
     */
    public static void onMissing(@Nullable Item item) {
        if (item == null
                || !Configs.Special.REMOTE_FETCH.getBooleanValue()
                || fetching
                || phase != Phase.IDLE) {
            return;
        }
        List<BlockPos> targets = new ArrayList<>();
        int range = Configs.Special.REMOTE_FETCH_RANGE.getIntegerValue();
        double rangeSqr = (double) range * range;
        boolean layerMode = Configs.Special.REMOTE_FETCH_LAYER.getBooleanValue();
        Minecraft minecraft = Minecraft.getInstance();
        LocalPlayer player = minecraft.player;
        if (player == null) {
            return;
        }
        int playerY = player.blockPosition().getY();
        for (Map.Entry<BlockPos, List<ItemStack>> entry : cached.entrySet()) {
            if (!containsItem(entry.getValue(), item)) {
                continue;
            }
            BlockPos pos = entry.getKey();
            if (layerMode && Math.abs(pos.getY() - playerY) > 1) {
                continue;
            }
            if (pos.distToCenterSqr(player.position()) > rangeSqr) {
                continue;
            }
            targets.add(pos);
        }
        if (targets.isEmpty()) {
            return;
        }
        fetching = true;
        fetchItem = item;
        fetchTargets = List.copyOf(targets);
        fetchIndex = 0;
        if (!startTarget(fetchTargets.get(0), player)) {
            fetching = false;
            fetchItem = null;
            fetchTargets = List.of();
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
        fetching = false;
        fetchItem = null;
        fetchTargets = List.of();
        fetchIndex = 0;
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
        startTarget(best, player);
    }

    private static boolean startTarget(BlockPos pos, LocalPlayer player) {
        RemotePlacementHelper.TeleportPlan plan = RemotePlacementHelper.planFor(pos);
        if (plan == null) {
            cached.put(pos, List.of());
            return false;
        }
        target = pos;
        returnPos = player.position();
        outboundPoints = RemotePlacementHelper.packetPoints(plan.path());
        inboundPoints = RemotePlacementHelper.reversePoints(outboundPoints);
        outboundIndex = 0;
        inboundIndex = 0;
        waitTicks = 0;
        phase = Phase.OUTBOUND;
        return true;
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
        AbstractContainerMenu menu = player.containerMenu;
        if (menu != player.inventoryMenu) {
            if (fetching) {
                fetchFromMenu(menu, player);
            } else {
                cacheMenu(menu);
                player.closeContainer();
                beginReturn();
            }
            return;
        }
        if (waitTicks > CONTENT_TIMEOUT_TICKS) {
            if (target != null && !fetching) {
                cached.put(target, List.of());
            }
            if (fetching) {
                nextFetchTarget(player);
            } else {
                beginReturn();
            }
        }
    }

    private static void cacheMenu(AbstractContainerMenu menu) {
        List<ItemStack> contents = new ArrayList<>();
        for (ItemStack stack : menu.getItems()) {
            contents.add(stack.copy());
        }
        if (target != null) {
            cached.put(target, contents);
        }
    }

    private static void fetchFromMenu(AbstractContainerMenu menu, LocalPlayer player) {
        if (inventoryFull(player)) {
            player.closeContainer();
            finishFetch();
            return;
        }
        int containerSize = Math.min(menu.slots.size(), menu.slots.get(0).container.getContainerSize());
        int slot = -1;
        for (int i = 0; i < containerSize; i++) {
            ItemStack stack = menu.slots.get(i).getItem();
            if (!stack.isEmpty() && fetchItem != null && stack.is(fetchItem)) {
                slot = i;
                break;
            }
        }
        if (slot < 0) {
            player.closeContainer();
            nextFetchTarget(player);
            return;
        }
        QuickShulkerClicks.sendWithFullSync(menu, slot, 0, ContainerInput.QUICK_MOVE);
        waitTicks = 0;
        phase = Phase.CLICK_WAIT;
    }

    private static void waitClick(LocalPlayer player) {
        waitTicks++;
        if (waitTicks < CLICK_WAIT_TICKS) {
            return;
        }
        player.closeContainer();
        nextFetchTarget(player);
    }

    private static void nextFetchTarget(LocalPlayer player) {
        if (inventoryFull(player)) {
            finishFetch();
            return;
        }
        fetchIndex++;
        while (fetchIndex < fetchTargets.size()) {
            if (startTarget(fetchTargets.get(fetchIndex), player)) {
                return;
            }
            fetchIndex++;
        }
        finishFetch();
    }

    private static void finishFetch() {
        fetching = false;
        fetchItem = null;
        fetchTargets = List.of();
        fetchIndex = 0;
        beginReturn();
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

    private static boolean inventoryFull(LocalPlayer player) {
        return player.getInventory().getFreeSlot() == -1;
    }

    private static boolean containsItem(List<ItemStack> contents, Item item) {
        for (ItemStack stack : contents) {
            if (!stack.isEmpty() && stack.is(item)) {
                return true;
            }
        }
        return false;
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
