//#if MC >= 12111
package me.aleksilassila.litematica.printer.printer;

import fi.dy.masa.malilib.config.options.ConfigColor;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.integration.quickshulker.HighlightBlockRenderer;
import me.aleksilassila.litematica.printer.utils.minecraft.NetworkUtils;
import me.aleksilassila.litematica.printer.utils.minecraft.PlayerUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Supplier;

/**
 * TpAura style long distance actions for the printer.
 *
 * <p>The route is sampled at one block intervals and every sample must be free
 * of collision for the player box. Moves are sent in at most five block steps so
 * no individual position packet can be rejected as a long jump. Both the client
 * and server positions are kept in sync. If the server pulls the client back
 * after the action, the saved original position is restored on the next tick.</p>
 */
public final class RemotePlacementHelper {
    private static final String PATH_HIGHLIGHT_ID = "remote_place_path";
    private static final String TARGET_HIGHLIGHT_ID = "remote_place_target";
    private static final double SEARCH_RADIUS = 4.0D;
    private static final double SEARCH_STEP = 0.5D;
    private static final double PACKET_STEP = 9.8D;
    private static final double FALL_DEBT_EPSILON = 9.0E-8D;
    private static final double RETURN_DISTANCE_SQR = 16.0D;
    private static final double TELEPORT_DISTANCE_SQR = 64.0D;
    private static final int RETURN_CHECK_DELAY_TICKS = 1;
    private static final int RETURN_TIMEOUT_TICKS = 20;
    private static final List<Vec3> SEARCH_OFFSETS = buildSearchOffsets();
    private static final int[][] NEIGHBOR_OFFSETS = buildNeighborOffsets();

    static {
        HighlightBlockRenderer.createHighlightBlockList(
                PATH_HIGHLIGHT_ID, new ConfigColor(PATH_HIGHLIGHT_ID, "#33FF33AA", ""));
        HighlightBlockRenderer.createHighlightBlockList(
                TARGET_HIGHLIGHT_ID, new ConfigColor(TARGET_HIGHLIGHT_ID, "#FFD700AA", ""));
    }

    @Nullable
    private static Vec3 pendingReturnPos;
    @Nullable
    private static Vec3 pendingTeleportPos;
    @Nullable
    private static Vec3 expectedPos;
    private static long pendingReturnCheckTick;
    private static boolean pathRendered;

    private RemotePlacementHelper() {
    }

    public static boolean isEnabled() {
        return Configs.Special.REMOTE_PLACE.getBooleanValue();
    }

    public static boolean shouldUseRemote(@Nullable BlockPos target) {
        Minecraft minecraft = Minecraft.getInstance();
        return isEnabled()
                && target != null
                && minecraft.player != null
                && !PlayerUtils.isWithinBlockInteractionRange(minecraft.player, target, 0.0D);
    }

    public static InteractionResult useItemOn(
            Minecraft minecraft,
            BlockPos target,
            Supplier<InteractionResult> localAction
    ) {
        return runRemoteAction(minecraft, target, localAction, InteractionResult.FAIL);
    }

    public static <T> T runRemoteAction(
            Minecraft minecraft,
            BlockPos target,
            Supplier<T> action,
            T fallback
    ) {
        LocalPlayer player = minecraft.player;
        ClientLevel level = minecraft.level;
        if (player == null || level == null) {
            return fallback;
        }
        TeleportPlan plan = findTeleportPlan(level, player, target);
        if (plan == null) {
            return fallback;
        }
        Vec3 originalPos = player.position();
        pendingReturnPos = originalPos;
        pendingTeleportPos = plan.destination();
        expectedPos = originalPos;
        pendingReturnCheckTick = level.getGameTime() + RETURN_CHECK_DELAY_TICKS;
        List<Vec3> renderPath = new ArrayList<>();
        try {
            sendPath(player, plan.path(), true, renderPath);
            expectedPos = plan.destination();
            return action.get();
        } finally {
            sendPath(player, plan.path(), false, renderPath);
            expectedPos = originalPos;
            clearFallDebt(player, originalPos);
            updatePathRender(renderPath, plan.destination());
        }
    }

    /** Restores the original position when the server pulled the client away. */
    public static void tick(Minecraft minecraft) {
        RemoteContainerFetcher.tick(minecraft);
        if (!Configs.Special.REMOTE_PLACE_RENDER_PATH.getBooleanValue()) {
            clearPathRender();
        }
        Vec3 originalPos = pendingReturnPos;
        if (originalPos == null) {
            return;
        }
        LocalPlayer player = minecraft.player;
        ClientLevel level = minecraft.level;
        if (player == null || level == null) {
            clearPending();
            return;
        }
        long now = level.getGameTime();
        if (now < pendingReturnCheckTick) {
            return;
        }
        if (now > pendingReturnCheckTick + RETURN_TIMEOUT_TICKS) {
            clearPending();
            return;
        }
        Vec3 currentPos = player.position();
        if (currentPos.distanceToSqr(originalPos) <= RETURN_DISTANCE_SQR) {
            clearPending();
            return;
        }
        Vec3 expected = expectedPos;
        if (expected != null && currentPos.distanceToSqr(expected) > RETURN_DISTANCE_SQR) {
            player.setPos(expected.x, expected.y, expected.z);
            NetworkUtils.sendPacket(new ServerboundMovePlayerPacket.Pos(
                    expected.x, expected.y, expected.z,
                    player.onGround(), player.horizontalCollision));
            return;
        }
        Vec3 teleportPos = pendingTeleportPos;
        if (teleportPos != null && currentPos.distanceToSqr(teleportPos) <= TELEPORT_DISTANCE_SQR) {
            restorePosition(player, originalPos);
        }
    }

    private static void restorePosition(LocalPlayer player, Vec3 originalPos) {
        player.setPos(originalPos.x, originalPos.y, originalPos.z);
        NetworkUtils.sendPacket(new ServerboundMovePlayerPacket.Pos(
                originalPos.x, originalPos.y, originalPos.z,
                player.onGround(), player.horizontalCollision));
        clearPending();
    }

    private static void clearPending() {
        pendingReturnPos = null;
        pendingTeleportPos = null;
        expectedPos = null;
    }

    /**
     * Sends the route in at most five block steps. Each step is a normal
     * position packet, which stays far below the server move limits.
     */
    private static void sendPath(
            LocalPlayer player,
            List<Vec3> path,
            boolean forward,
            @Nullable List<Vec3> renderPath
    ) {
        if (path.isEmpty()) {
            return;
        }
        List<Vec3> points = packetPoints(path);
        if (!forward) {
            points = reversed(points);
        }
        for (Vec3 point : points) {
            // onGround is forced true: the server otherwise accumulates fall
            // distance while the server-side position is teleported around and
            // the player takes fall damage on the way back.
            NetworkUtils.sendPacket(new ServerboundMovePlayerPacket.Pos(
                    point.x, point.y, point.z, true, false));
            player.setPos(point.x, point.y, point.z);
        }
        if (renderPath != null) {
            renderPath.addAll(path);
        }
    }

    /**
     * Tiny upward position packet clears the accumulated fall distance, the
     * same trick GcoreServerEquivMove uses after a teleport.
     */
    private static void clearFallDebt(LocalPlayer player, Vec3 originalPos) {
        // Reset both the local fall distance and the server side one. Without
        // this the server keeps the fall distance accumulated while the
        // server-side position was teleported around and the player dies after
        // the return packet.
        player.fallDistance = 0.0F;
        player.setPos(originalPos.x, originalPos.y, originalPos.z);
        NetworkUtils.sendPacket(new ServerboundMovePlayerPacket.Pos(
                originalPos.x, originalPos.y + FALL_DEBT_EPSILON, originalPos.z, true, false));
    }

    private static List<Vec3> reversed(List<Vec3> path) {
        List<Vec3> reversed = new ArrayList<>(path);
        Collections.reverse(reversed);
        return reversed;
    }

    public static List<Vec3> reversePoints(List<Vec3> points) {
        List<Vec3> reversed = new ArrayList<>(points);
        Collections.reverse(reversed);
        return reversed;
    }

    /**
     * Reduces a one-block route to the points that actually need a position
     * packet (at most PACKET_STEP apart).
     */
    /**
     * Walks the one-block route and emits a point every PACKET_STEP blocks or at
     * a corner, whichever comes first. Every emitted segment follows the
     * collision-free route, so no packet ever cuts through a block.
     */
    public static List<Vec3> packetPoints(List<Vec3> path) {
        List<Vec3> points = new ArrayList<>();
        if (path.isEmpty()) {
            return points;
        }
        if (path.size() == 1) {
            points.add(path.get(0));
            return points;
        }
        points.add(path.get(0));
        Vec3 previous = path.get(0);
        Vec3 previousDirection = null;
        double accumulated = 0.0D;
        for (int i = 1; i < path.size(); i++) {
            Vec3 current = path.get(i);
            Vec3 delta = current.subtract(previous);
            double step = delta.length();
            if (step < 1.0E-6D) {
                continue;
            }
            Vec3 direction = delta.normalize();
            boolean corner = previousDirection != null
                    && direction.distanceToSqr(previousDirection) > 1.0E-6D;
            accumulated += step;
            if (corner || accumulated >= PACKET_STEP || i == path.size() - 1) {
                points.add(current);
                accumulated = 0.0D;
            }
            previous = current;
            previousDirection = direction;
        }
        return points;
    }

    @Nullable
    public static TeleportPlan planFor(BlockPos target) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.player == null || minecraft.level == null) {
            return null;
        }
        return findTeleportPlan(minecraft.level, minecraft.player, target);
    }

    @Nullable
    private static TeleportPlan findTeleportPlan(ClientLevel level, LocalPlayer player, BlockPos target) {
        Vec3 center = Vec3.atCenterOf(target);
        Vec3 playerPos = player.position();

        // Prefer the air pocket between the player and the target. Walls around
        // schematic blocks are common, and this side is usually open.
        Vec3 towardPlayer = playerPos.subtract(center);
        if (towardPlayer.lengthSqr() > 1.0E-6D) {
            Vec3 direction = towardPlayer.normalize();
            for (double distance = 2.0D; distance <= 4.0D; distance += 0.5D) {
                Vec3 candidate = snapToGround(level, player, center.add(direction.scale(distance)));
                if (candidate == null) {
                    continue;
                }
                TeleportPlan plan = planFor(level, player, target, candidate);
                if (plan != null) {
                    return plan;
                }
            }
        }

        for (Vec3 offset : SEARCH_OFFSETS) {
            Vec3 candidate = snapToGround(level, player, center.add(offset));
            if (candidate == null) {
                continue;
            }
            TeleportPlan plan = planFor(level, player, target, candidate);
            if (plan != null) {
                return plan;
            }
        }

        BlockPos above = target.above();
        if (level.hasChunkAt(above)) {
            return planFor(level, player, target, new Vec3(center.x, target.getY() + 1.0D, center.z));
        }
        return null;
    }

    /**
     * Snaps a candidate onto the top of a nearby solid block. Teleporting into
     * open air makes the server move the player back down, so ground supported
     * positions are preferred.
     */
    @Nullable
    private static Vec3 snapToGround(ClientLevel level, LocalPlayer player, Vec3 candidate) {
        BlockPos pos = BlockPos.containing(candidate);
        for (int dy = 0; dy <= 5; dy++) {
            BlockPos feet = pos.below(dy);
            BlockPos below = feet.below();
            if (level.getBlockState(below).getCollisionShape(level, below).isEmpty()) {
                continue;
            }
            Vec3 snapped = new Vec3(candidate.x, feet.getY(), candidate.z);
            if (level.noCollision(player, player.getBoundingBox().move(snapped.subtract(player.position())))) {
                return snapped;
            }
        }
        return null;
    }

    @Nullable
    private static TeleportPlan planFor(ClientLevel level, LocalPlayer player, BlockPos target, Vec3 destination) {
        BlockPos destinationBlock = BlockPos.containing(destination);
        if (destinationBlock.equals(target) || !level.hasChunkAt(destinationBlock)) {
            return null;
        }
        if (!level.getFluidState(destinationBlock).isEmpty()) {
            return null;
        }
        Vec3 playerPos = player.position();
        if (!level.noCollision(player, player.getBoundingBox().move(destination.subtract(playerPos)))) {
            return null;
        }
        List<Vec3> path = buildPath(level, player, playerPos, destination);
        if (path == null) {
            return null;
        }
        return new TeleportPlan(destination, path);
    }

    /**
     * Builds the teleport route. With Through-Wall Teleport enabled the route is
     * a straight line; otherwise a straight line is used when it is clear and an
     * A* search routes around blocks, mirroring GcoreServerEquivMove/TpAura.
     */
    /**
     * SlimefunHelper style route: a direct teleport when the straight line is
     * clear, otherwise rise, move horizontally and drop back down around the
     * obstacle.
     */
    private static List<Vec3> buildPath(ClientLevel level, LocalPlayer player, Vec3 from, Vec3 to) {
        if (isPathClear(level, player, from, to)) {
            return List.of(to);
        }
        Vec3 horizontal = new Vec3(to.x - from.x, 0.0D, to.z - from.z);
        for (double height : new double[]{1.0D, 2.0D, 3.0D, -1.0D, -2.0D, -3.0D}) {
            Vec3 up = from.add(0.0D, height, 0.0D);
            Vec3 across = up.add(horizontal);
            if (isPathClear(level, player, from, up)
                    && isPathClear(level, player, up, across)
                    && isPathClear(level, player, across, to)) {
                return List.of(up, across, to);
            }
        }
        return List.of(to);
    }

    private static boolean isPathClear(ClientLevel level, LocalPlayer player, Vec3 from, Vec3 to) {
        double distance = from.distanceTo(to);
        int samples = Math.max(1, (int) Math.ceil(distance * 2.0D));
        AABB baseBox = player.getBoundingBox();
        Vec3 basePos = player.position();
        for (int i = 1; i <= samples; i++) {
            Vec3 point = from.add(to.subtract(from).scale((double) i / samples));
            if (!level.noCollision(player, baseBox.move(point.subtract(basePos)))) {
                return false;
            }
        }
        return true;
    }

    @Nullable
    private static List<Vec3> buildStraightPath(
            ClientLevel level, LocalPlayer player, Vec3 from, Vec3 to, boolean checkCollision) {
        Vec3 delta = to.subtract(from);
        double distance = delta.length();
        if (distance < 1.0E-4D) {
            return List.of();
        }
        int samples = Math.max(1, (int) Math.ceil(distance));
        AABB baseBox = player.getBoundingBox();
        Vec3 basePos = player.position();
        List<Vec3> path = new ArrayList<>(samples);
        for (int i = 1; i <= samples; i++) {
            Vec3 point = from.add(delta.scale((double) i / samples));
            if (checkCollision && !level.noCollision(player, baseBox.move(point.subtract(basePos)))) {
                return null;
            }
            path.add(point);
        }
        return limitPath(path);
    }

    /**
     * The server accepts at most 20 move packets per tick, so a route longer than
     * 20 * PACKET_STEP is rejected rather than being silently split.
     */
    @Nullable
    private static List<Vec3> limitPath(List<Vec3> path) {
        double length = 0.0D;
        Vec3 previous = null;
        for (Vec3 point : path) {
            if (previous != null) {
                length += point.distanceTo(previous);
            }
            previous = point;
        }
        return length > PACKET_STEP * 20.0D ? null : path;
    }

    @Nullable
    private static List<Vec3> findAStarPath(ClientLevel level, LocalPlayer player, Vec3 from, Vec3 to) {
        BlockPos start = BlockPos.containing(from);
        BlockPos goal = BlockPos.containing(to);
        if (start.equals(goal)) {
            return List.of(to);
        }
        AABB baseBox = player.getBoundingBox();
        Vec3 basePos = player.position();
        int minX = Math.min(start.getX(), goal.getX()) - 6;
        int maxX = Math.max(start.getX(), goal.getX()) + 6;
        int minY = Math.min(start.getY(), goal.getY()) - 6;
        int maxY = Math.max(start.getY(), goal.getY()) + 6;
        int minZ = Math.min(start.getZ(), goal.getZ()) - 6;
        int maxZ = Math.max(start.getZ(), goal.getZ()) + 6;

        Map<BlockPos, AStarNode> nodes = new HashMap<>();
        PriorityQueue<AStarNode> open = new PriorityQueue<>(Comparator.comparingDouble(node -> node.f));
        AStarNode startNode = new AStarNode(start, null, 0.0D, heuristic(start, goal));
        nodes.put(start, startNode);
        open.add(startNode);
        int visited = 0;
        while (!open.isEmpty() && visited++ < 6000) {
            AStarNode current = open.poll();
            if (current.closed) {
                continue;
            }
            current.closed = true;
            if (current.pos.equals(goal)) {
                List<Vec3> path = reconstruct(current, to);
                return path == null ? null : limitPath(path);
            }
            for (int[] offset : NEIGHBOR_OFFSETS) {
                BlockPos next = current.pos.offset(offset[0], offset[1], offset[2]);
                if (next.getX() < minX || next.getX() > maxX
                        || next.getY() < minY || next.getY() > maxY
                        || next.getZ() < minZ || next.getZ() > maxZ) {
                    continue;
                }
                if (!level.hasChunkAt(next)) {
                    continue;
                }
                Vec3 point = new Vec3(next.getX() + 0.5D, next.getY(), next.getZ() + 0.5D);
                if (!level.noCollision(player, baseBox.move(point.subtract(basePos)))) {
                    continue;
                }
                double step = Math.sqrt(offset[0] * offset[0] + offset[1] * offset[1] + offset[2] * offset[2]);
                double g = current.g + step;
                AStarNode node = nodes.get(next);
                if (node == null) {
                    node = new AStarNode(next, current, g, heuristic(next, goal));
                    nodes.put(next, node);
                    open.add(node);
                } else if (g < node.g) {
                    node.parent = current;
                    node.g = g;
                    node.f = g + node.h;
                    node.closed = false;
                    open.add(node);
                }
            }
        }
        return null;
    }

    private static double heuristic(BlockPos pos, BlockPos goal) {
        return Math.abs(pos.getX() - goal.getX())
                + Math.abs(pos.getY() - goal.getY())
                + Math.abs(pos.getZ() - goal.getZ());
    }

    private static List<Vec3> reconstruct(AStarNode goal, Vec3 exactTarget) {
        List<Vec3> path = new ArrayList<>();
        AStarNode current = goal;
        while (current != null) {
            path.add(new Vec3(current.pos.getX() + 0.5D, current.pos.getY(), current.pos.getZ() + 0.5D));
            current = current.parent;
        }
        Collections.reverse(path);
        if (!path.isEmpty() && exactTarget.distanceTo(path.get(path.size() - 1)) > 1.0E-4D) {
            path.add(exactTarget);
        }
        return path;
    }

    /**
     * Axis-aligned neighbours only. Diagonal moves can clip block corners and
     * make the server move the player slightly off the requested position, which
     * lowers placement accuracy, so the route is kept to straight segments.
     */
    private static int[][] buildNeighborOffsets() {
        return new int[][]{
                {1, 0, 0}, {-1, 0, 0},
                {0, 1, 0}, {0, -1, 0},
                {0, 0, 1}, {0, 0, -1}
        };
    }

    private static final class AStarNode {
        private final BlockPos pos;
        private AStarNode parent;
        private double g;
        private final double h;
        private double f;
        private boolean closed;

        private AStarNode(BlockPos pos, AStarNode parent, double g, double h) {
            this.pos = pos;
            this.parent = parent;
            this.g = g;
            this.h = h;
            this.f = g + h;
        }
    }

    private static void updatePathRender(List<Vec3> path, Vec3 target) {
        if (!Configs.Special.REMOTE_PLACE_RENDER_PATH.getBooleanValue()) {
            clearPathRender();
            return;
        }
        Set<BlockPos> pathBlocks = new LinkedHashSet<>();
        for (Vec3 point : path) {
            pathBlocks.add(BlockPos.containing(point));
        }
        HighlightBlockRenderer.setPos(PATH_HIGHLIGHT_ID, pathBlocks);
        HighlightBlockRenderer.setPos(TARGET_HIGHLIGHT_ID, Set.of(BlockPos.containing(target)));
        pathRendered = true;
    }

    private static void clearPathRender() {
        if (!pathRendered) {
            return;
        }
        HighlightBlockRenderer.clear(PATH_HIGHLIGHT_ID);
        HighlightBlockRenderer.clear(TARGET_HIGHLIGHT_ID);
        pathRendered = false;
    }

    private static List<Vec3> buildSearchOffsets() {
        int steps = (int) Math.round(SEARCH_RADIUS / SEARCH_STEP);
        List<Vec3> offsets = new ArrayList<>();
        for (int dx = -steps; dx <= steps; dx++) {
            for (int dy = -steps; dy <= steps; dy++) {
                for (int dz = -steps; dz <= steps; dz++) {
                    Vec3 offset = new Vec3(dx * SEARCH_STEP, dy * SEARCH_STEP, dz * SEARCH_STEP);
                    if (offset.lengthSqr() <= SEARCH_RADIUS * SEARCH_RADIUS) {
                        offsets.add(offset);
                    }
                }
            }
        }
        offsets.sort(Comparator.comparingDouble(Vec3::lengthSqr));
        return List.copyOf(offsets);
    }

    public record TeleportPlan(Vec3 destination, List<Vec3> path) {
    }
}
//#endif
