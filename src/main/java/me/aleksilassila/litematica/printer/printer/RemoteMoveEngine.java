//#if MC >= 12111
package me.aleksilassila.litematica.printer.printer;

import me.aleksilassila.litematica.printer.utils.minecraft.NetworkUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Port of SlimefunHelper's MovTasks / TpInteract teleport.
 *
 * <p>A route is generated with the same logic: a direct move is used when the
 * server accepts it (horizontal error below 0.25 blocks), otherwise the player
 * rises, moves horizontally and drops down. Moves are split into at most 9.8
 * block steps, filler status packets are added so the server move budget
 * accepts the sequence, and the client position is kept in sync.</p>
 */
public final class RemoteMoveEngine {
    private static final double MAX_STEP = 9.8D;
    private static final double SERVER_STEP = 9.9D;
    private static final int TOKEN_LIMIT = 20;
    private static final double FALL_EPSILON = 9.0E-8D;
    private static final double[] SEARCH_HEIGHTS = {
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10,
            -1, -2, -3, -4, -5, -6, -7, -8, -9, -10
    };

    private RemoteMoveEngine() {
    }

    public static <T> T executeTp(
            Minecraft minecraft,
            Vec3 target,
            Supplier<T> action,
            T fallback,
            @Nullable List<Vec3> renderPath
    ) {
        LocalPlayer player = minecraft.player;
        ClientLevel level = minecraft.level;
        if (player == null || level == null) {
            return fallback;
        }
        Vec3 current = player.position();
        List<Vec3> outbound = generateTpSequence(level, player, current, target);
        if (outbound.isEmpty()) {
            return fallback;
        }
        List<Vec3> inbound = generateTpSequence(level, player, target, current);
        if (inbound.isEmpty()) {
            return fallback;
        }
        T result = fallback;
        try {
            sendSequence(player, outbound, renderPath);
            result = action.get();
        } finally {
            sendSequence(player, inbound, renderPath);
            clearFallDebt(player, current);
        }
        return result;
    }

    public static List<Vec3> generateTpSequence(
            ClientLevel level,
            LocalPlayer player,
            Vec3 current,
            Vec3 target
    ) {
        if (!level.noCollision(player, player.getBoundingBox().move(target.subtract(current)))) {
            return List.of();
        }
        Vec3 movement = target.subtract(current);
        Vec3 simulated = simulateMovement(level, player, current, movement);
        if (validMovementAsServer(movement, simulated)) {
            return List.of(current, target);
        }
        Vec3 horizontal = new Vec3(movement.x, 0.0D, movement.z);
        double height = findClearHeight(level, player, current, horizontal);
        if (Double.isNaN(height)) {
            return List.of(current, target);
        }
        Vec3 up = current.add(0.0D, height, 0.0D);
        Vec3 across = up.add(horizontal);
        return List.of(current, up, across, target);
    }

    private static Vec3 simulateMovement(ClientLevel level, LocalPlayer player, Vec3 from, Vec3 movement) {
        AABB box = player.getBoundingBox().move(from.subtract(player.position()));
        if (level.noCollision(player, box.move(movement))) {
            return movement;
        }
        return Vec3.ZERO;
    }

    private static boolean validMovementAsServer(Vec3 expect, Vec3 simulated) {
        double dx = expect.x - simulated.x;
        double dz = expect.z - simulated.z;
        return dx * dx + dz * dz < 0.0625D;
    }

    private static double findClearHeight(ClientLevel level, LocalPlayer player, Vec3 current, Vec3 horizontal) {
        AABB baseBox = player.getBoundingBox();
        Vec3 basePos = player.position();
        for (double height : SEARCH_HEIGHTS) {
            Vec3 up = current.add(0.0D, height, 0.0D);
            Vec3 across = up.add(horizontal);
            if (level.noCollision(player, baseBox.move(up.subtract(basePos)))
                    && level.noCollision(player, baseBox.move(across.subtract(basePos)))) {
                return height;
            }
        }
        return Double.NaN;
    }

    public static void sendSequence(LocalPlayer player, List<Vec3> sequence, @Nullable List<Vec3> renderPath) {
        if (sequence.size() < 2) {
            return;
        }
        List<Vec3> points = new ArrayList<>();
        Vec3 previous = sequence.get(0);
        for (int i = 1; i < sequence.size(); i++) {
            Vec3 next = sequence.get(i);
            double distance = previous.distanceTo(next);
            int steps = Math.max(1, (int) Math.ceil(distance / MAX_STEP));
            for (int step = 1; step <= steps; step++) {
                points.add(previous.add(next.subtract(previous).scale((double) step / steps)));
            }
            previous = next;
        }
        Vec3 tickFirst = player.position();
        double maxDistance = 0.0D;
        Vec3 last = tickFirst;
        for (Vec3 point : points) {
            maxDistance = Math.max(maxDistance, Math.max(point.distanceTo(last), point.distanceTo(tickFirst)));
            last = point;
        }
        int packetCount = points.size();
        int needed = (int) Math.ceil(maxDistance / SERVER_STEP) - packetCount;
        int fillers = Math.max(0, Math.min(needed, TOKEN_LIMIT - packetCount));
        for (int i = 0; i < fillers; i++) {
            NetworkUtils.sendPacket(new ServerboundMovePlayerPacket.StatusOnly(true, false));
        }
        for (Vec3 point : points) {
            NetworkUtils.sendPacket(new ServerboundMovePlayerPacket.Pos(
                    point.x, point.y, point.z, true, false));
            player.setPos(point.x, point.y, point.z);
            if (renderPath != null) {
                renderPath.add(point);
            }
        }
    }

    public static void clearFallDebt(LocalPlayer player, Vec3 originalPos) {
        player.fallDistance = 0.0F;
        player.setPos(originalPos.x, originalPos.y, originalPos.z);
        NetworkUtils.sendPacket(new ServerboundMovePlayerPacket.Pos(
                originalPos.x, originalPos.y + FALL_EPSILON, originalPos.z, true, false));
    }
}
//#endif
