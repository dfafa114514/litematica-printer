//#if MC >= 12111
package me.aleksilassila.litematica.printer.printer;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.integration.quickshulker.QuickShulkerClicks;
import me.aleksilassila.litematica.printer.utils.mods.LitematicaUtils;
import me.aleksilassila.litematica.printer.utils.minecraft.MessageUtils;
import me.aleksilassila.litematica.printer.utils.minecraft.NetworkUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Client side remote container cache and fetcher.
 *
 * <p>When the printer reports a missing material the fetcher walks the container
 * positions from the schematic, teleports next to each one with the long range
 * placement route, opens it and either takes the item or caches the contents and
 * continues. One stack is taken per container so the material is spread across
 * the containers. Position packets are capped at 20 per tick; longer routes
 * continue on the next tick. Turning the option off clears the cache.</p>
 */
public final class RemoteContainerFetcher {
    private enum Phase { IDLE, OUTBOUND, OPENING, WAIT_CONTENT, CLICK_WAIT, INBOUND }

    private static final int MAX_PACKETS_PER_TICK = 20;
    private static final int CONTENT_WAIT_TICKS = 2;
    private static final int CONTENT_TIMEOUT_TICKS = 10;
    private static final int CLICK_WAIT_TICKS = 2;
    private static final long NOT_FOUND_COOLDOWN_TICKS = 400L;

    private static final Map<BlockPos, List<ItemStack>> cached = new HashMap<>();
    private static final Map<Item, Long> notFoundUntil = new HashMap<>();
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
    @Nullable
    private static Item pendingFetchItem;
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
            case IDLE -> {
                if (pendingFetchItem != null) {
                    Item item = pendingFetchItem;
                    pendingFetchItem = null;
                    startFetch(item, player, level);
                }
            }
            case OUTBOUND -> sendOutbound(player);
            case OPENING -> openContainer(minecraft, player);
            case WAIT_CONTENT -> waitContent(player);
            case CLICK_WAIT -> waitClick(player);
            case INBOUND -> sendInbound(player);
        }
    }

    /**
     * Called by the missing-material tracker. The next idle tick starts a fetch
     * that checks the schematic containers for the item.
     */
    public static void onMissing(@Nullable Item item) {
        if (item == null || !Configs.Special.REMOTE_FETCH.getBooleanValue() || fetching) {
            return;
        }
        Long until = notFoundUntil.get(item);
        if (until != null && currentTick() < until) {
            return;
        }
        pendingFetchItem = item;
    }

    public static Map<BlockPos, List<ItemStack>> cachedContainers() {
        return Collections.unmodifiableMap(cached);
    }

    public static void clear() {
        cached.clear();
        notFoundUntil.clear();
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
        pendingFetchItem = null;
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

    private static void startFetch(Item item, LocalPlayer player, ClientLevel level) {
        if (candidates == null || candidates.isEmpty()) {
            candidates = scanContainers(level);
            if (candidates.isEmpty()) {
                MessageUtils.setOverlayMessage(Component.literal("远程取物: 未找到选区或投影中的容器"));
                return;
            }
        }
        int range = Configs.Special.REMOTE_FETCH_RANGE.getIntegerValue();
        double rangeSqr = (double) range * range;
        boolean layerMode = Configs.Special.REMOTE_FETCH_LAYER.getBooleanValue();
        int playerY = player.blockPosition().getY();
        List<BlockPos> targets = new ArrayList<>();
        for (BlockPos pos : candidates) {
            if (layerMode && Math.abs(pos.getY() - playerY) > 1) {
                continue;
            }
            if (pos.distToCenterSqr(player.position()) > rangeSqr) {
                continue;
            }
            targets.add(pos);
        }
        targets.sort(Comparator.comparingDouble(pos -> pos.distToCenterSqr(player.position())));
        if (targets.isEmpty()) {
            MessageUtils.setOverlayMessage(Component.literal(
                    "远程取物: 范围内没有容器（范围 " + range + "）"));
            return;
        }
        MessageUtils.setOverlayMessage(Component.literal(
                "远程取物: 查找 " + new ItemStack(item).getHoverName().getString()));
        fetching = true;
        fetchItem = item;
        fetchTargets = List.copyOf(targets);
        fetchIndex = 0;
        if (!startTarget(fetchTargets.get(0), player)) {
            nextFetchTarget(player);
        }
    }

    private static boolean startTarget(BlockPos pos, LocalPlayer player) {
        RemotePlacementHelper.TeleportPlan plan = RemotePlacementHelper.planFor(pos);
        if (plan == null) {
            return false;
        }
        target = pos;
        returnPos = player.position();
        outboundPoints = RemotePlacementHelper.packetPoints(plan.path());
        inboundPoints = outboundPoints.size() > 1
                ? RemotePlacementHelper.reversePoints(outboundPoints)
                : List.of();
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
                    point.x, point.y, point.z, true, false));
            player.setPos(point.x, point.y, point.z);
            sent++;
        }
        if (outboundIndex >= outboundPoints.size()) {
            phase = Phase.OPENING;
        }
    }

    private static void openContainer(Minecraft minecraft, LocalPlayer player) {
        if (target == null || minecraft.gameMode == null) {
            if (fetching) {
                nextFetchTarget(player);
            } else {
                beginReturn();
            }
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
            if (fetching) {
                nextFetchTarget(player);
            } else {
                if (target != null) {
                    cached.put(target, List.of());
                }
                beginReturn();
            }
        }
    }

    private static int containerSize(AbstractContainerMenu menu) {
        if (menu.slots.isEmpty()) {
            return 0;
        }
        return Math.min(menu.slots.size(), menu.slots.get(0).container.getContainerSize());
    }

    private static void cacheMenu(AbstractContainerMenu menu) {
        int size = containerSize(menu);
        List<ItemStack> contents = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            contents.add(menu.slots.get(i).getItem().copy());
        }
        if (target != null) {
            cached.put(target, contents);
        }
    }

    private static void fetchFromMenu(AbstractContainerMenu menu, LocalPlayer player) {
        cacheMenu(menu);
        if (inventoryFull(player)) {
            player.closeContainer();
            finishFetch(false);
            return;
        }
        int size = containerSize(menu);
        int slot = -1;
        for (int i = 0; i < size; i++) {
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
            finishFetch(false);
            return;
        }
        fetchIndex++;
        while (fetchIndex < fetchTargets.size()) {
            if (startTarget(fetchTargets.get(fetchIndex), player)) {
                return;
            }
            fetchIndex++;
        }
        finishFetch(true);
    }

    private static void finishFetch(boolean notFound) {
        if (notFound && fetchItem != null && !hasFetchedItem()) {
            notFoundUntil.put(fetchItem, currentTick() + NOT_FOUND_COOLDOWN_TICKS);
        }
        fetching = false;
        fetchItem = null;
        fetchTargets = List.of();
        fetchIndex = 0;
        beginReturn();
    }

    private static boolean hasFetchedItem() {
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null || fetchItem == null) {
            return false;
        }
        Inventory inventory = player.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (!stack.isEmpty() && stack.is(fetchItem)) {
                return true;
            }
        }
        return false;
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
                    point.x, point.y, point.z, true, false));
            player.setPos(point.x, point.y, point.z);
            sent++;
        }
        if (inboundIndex >= inboundPoints.size()) {
            player.fallDistance = 0.0F;
            player.setPos(returnPos.x, returnPos.y, returnPos.z);
            NetworkUtils.sendPacket(new ServerboundMovePlayerPacket.Pos(
                    returnPos.x, returnPos.y + 9.0E-8D, returnPos.z, true, false));
            phase = Phase.IDLE;
            target = null;
        }
    }

    private static long currentTick() {
        ClientLevel level = Minecraft.getInstance().level;
        return level == null ? 0L : level.getGameTime();
    }

    private static boolean inventoryFull(LocalPlayer player) {
        return player.getInventory().getFreeSlot() == -1;
    }

    /**
     * Container positions come from the schematic, not the live client world, so
     * the selection can be scanned even when the client chunks are not loaded.
     */
    private static List<BlockPos> scanContainers(ClientLevel level) {
        Level schematic = SchematicWorldHandler.getSchematicWorld();
        List<PrinterBox> boxes = new ArrayList<>();
        boxes.addAll(LitematicaUtils.createSelection1Boxes());
        boxes.addAll(LitematicaUtils.createSchematicPlacementBoxes());
        if (boxes.isEmpty()) {
            return List.of();
        }
        Set<BlockPos> found = new LinkedHashSet<>();
        for (PrinterBox box : boxes) {
            for (BlockPos pos : box) {
                BlockPos immutable = pos.immutable();
                // The live world is checked first: placed containers are what we
                // actually open. The schematic covers containers that are part of
                // the projection but not placed yet.
                if (isContainer(level.getBlockState(immutable))) {
                    found.add(immutable);
                    continue;
                }
                if (schematic != null && isContainer(schematic.getBlockState(immutable))) {
                    found.add(immutable);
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
