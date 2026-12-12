package cz.autoparkour.parkour;

import cz.autoparkour.config.ParkourConfig;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;

/**
 * 3D PlatformGraph & Lookahead Scanner (v3).
 * Podporuje sken z aktuální pozice hráče i prediktivní Lookahead z příštího bloku (během letu!).
 */
public final class LandingScanner {

    public record JumpTarget(
            BlockPos blockPos,
            Vec3 landingCenter,
            BlockPos takeoffBlock,
            Vec3 takeoffEdge,
            double centerDistance,
            double estimatedGap,
            double deltaY,
            float yawToTarget,
            boolean isHardJump,
            boolean isolatedPillar,
            boolean newlySpawned,
            TrajectoryPlanner.JumpPlan plan,
            double score
    ) {
        public String shortLabel() {
            String gapStr = String.format("%.1fb", Math.max(0.0, estimatedGap));
            if (Math.abs(deltaY) >= 0.25) {
                String sign = deltaY > 0 ? "+" : "";
                return gapStr + " " + sign + String.format("%.1fy", deltaY);
            }
            return gapStr;
        }
    }

    public record LookaheadPreview(
            BlockPos blockPos,
            Vec3 landingCenter,
            double estimatedGap,
            double deltaY,
            float yawFromCurrentTarget
    ) {
        public String shortLabel() {
            String gapStr = String.format("%.1fb", Math.max(0.0, estimatedGap));
            if (Math.abs(deltaY) >= 0.25) {
                String sign = deltaY > 0 ? "+" : "";
                return gapStr + " " + sign + String.format("%.1fy", deltaY);
            }
            return gapStr;
        }
    }

    private record RawCandidate(
            BlockPos blockPos,
            Vec3 landingCenter,
            BlockPos takeoffBlock,
            Vec3 takeoffEdge,
            double centerDist,
            double estimatedGap,
            double deltaY,
            float yawToTarget,
            boolean newlySpawned,
            boolean isolatedPillar,
            double preScore
    ) {}

    private LandingScanner() {}

    public static Optional<JumpTarget> findBestTarget(
            ClientLevel level,
            LocalPlayer player,
            ParkourConfig config,
            WorldTracker tracker
    ) {
        Vec3 playerPos = player.position();
        BlockPos startBlock = tracker.findSupportingBlock(level, player);
        if (startBlock == null) {
            startBlock = BlockPos.containing(playerPos.x, playerPos.y - 0.1, playerPos.z);
        }

        Set<BlockPos> currentPlatform = floodFillCurrentPlatform(level, player, startBlock, playerPos.y);

        int px = Mth.floor(playerPos.x);
        int py = Mth.floor(playerPos.y - 0.05);
        int pz = Mth.floor(playerPos.z);

        int radius = Mth.ceil(config.scanRadius);
        int maxUp = 1;
        MobEffectInstance jumpBoost = player.getEffect(MobEffects.JUMP_BOOST);
        if (jumpBoost != null) {
            maxUp += (jumpBoost.getAmplifier() + 1);
        }

        float referenceYaw = tracker.hasFlowYaw() ? tracker.getFlowYaw() : player.getYRot();
        float playerYaw = player.getYRot();

        List<RawCandidate> candidates = new ArrayList<>(36);

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                double horizFromPlayer = Math.hypot(dx, dz);
                if (horizFromPlayer < 0.9 || horizFromPlayer > config.scanRadius + 0.6) {
                    continue;
                }

                for (int dy = maxUp; dy >= -5; dy--) {
                    BlockPos candidate = new BlockPos(px + dx, py + dy, pz + dz);

                    if (currentPlatform.contains(candidate)) {
                        continue;
                    }

                    Vec3 targetCenter = PhysicsEngine.getBlockLandingCenter(level, candidate);
                    if (targetCenter == null) {
                        continue;
                    }

                    double deltaY = targetCenter.y - playerPos.y;
                    double maxReachY = 1.25 + (jumpBoost != null ? 0.65 * (jumpBoost.getAmplifier() + 1) : 0.0);
                    if (deltaY > maxReachY || deltaY < -5.5) {
                        continue;
                    }

                    if (config.avoidHazards && (PhysicsEngine.isHazardousBlock(level, candidate)
                            || PhysicsEngine.isHazardousBlock(level, candidate.above()))) {
                        continue;
                    }

                    double hw = player.getBbWidth() * 0.5 - 0.02;
                    AABB standBox = new AABB(
                            targetCenter.x - hw, targetCenter.y + 0.02, targetCenter.z - hw,
                            targetCenter.x + hw, targetCenter.y + player.getBbHeight(), targetCenter.z + hw
                    );
                    if (!level.noCollision(player, standBox)) {
                        continue;
                    }

                    BlockPos takeoffBlock = findClosestPlatformBlock(currentPlatform, targetCenter, startBlock);
                    Vec3 takeoffBlockCenter = PhysicsEngine.getBlockLandingCenter(level, takeoffBlock);
                    if (takeoffBlockCenter == null) {
                        takeoffBlockCenter = new Vec3(takeoffBlock.getX() + 0.5, playerPos.y, takeoffBlock.getZ() + 0.5);
                    }

                    double distFromTakeoff = Math.hypot(
                            targetCenter.x - takeoffBlockCenter.x,
                            targetCenter.z - takeoffBlockCenter.z
                    );

                    double maxHorizReach = deltaY >= 0.5 ? 5.25 : (deltaY <= -1.0 ? 6.4 : 5.75);
                    if (distFromTakeoff > maxHorizReach) {
                        continue;
                    }

                    boolean hasGap = hasAirGapBetween(level, takeoffBlockCenter, targetCenter);
                    if (!hasGap && Math.abs(deltaY) < 0.35) {
                        continue;
                    }

                    boolean newlySpawned = tracker.isNewlySpawned(candidate);
                    boolean visited = tracker.isRecentlyVisited(candidate);

                    float yawToTarget = PhysicsEngine.yawTo(takeoffBlockCenter, targetCenter);
                    float yawDiffLook = Math.abs(PhysicsEngine.angleDelta(playerYaw, yawToTarget));
                    float yawDiffFlow = Math.abs(PhysicsEngine.angleDelta(referenceYaw, yawToTarget));

                    if (!config.omnidirectionalScan && !newlySpawned && yawDiffLook > 75.0f) {
                        continue;
                    }

                    if (visited && !newlySpawned) {
                        continue;
                    }

                    Vec3 takeoffEdge = TrajectoryPlanner.findBestEdgeOnPlatform(level, player, takeoffBlockCenter, targetCenter);
                    double estimatedGap = Math.max(0.0, distFromTakeoff - 1.0);
                    boolean isolated = isIsolatedPlatform(level, candidate);

                    double preScore = 100.0;
                    if (newlySpawned) {
                        long age = tracker.getNewBlockAge(candidate);
                        preScore += 340.0 - Math.min(80.0, age * 0.5);
                    }
                    preScore -= yawDiffFlow * 0.65;
                    preScore -= yawDiffLook * 0.40;
                    preScore -= Math.abs(distFromTakeoff - 3.2) * 4.5;
                    if (deltaY >= 0.4) preScore += 22.0;
                    if (deltaY < -1.5) preScore -= Math.abs(deltaY) * 14.0;
                    double walkDist = Math.hypot(takeoffBlockCenter.x - playerPos.x, takeoffBlockCenter.z - playerPos.z);
                    preScore -= walkDist * 6.0;
                    if (isolated) preScore += 16.0;

                    candidates.add(new RawCandidate(
                            candidate, targetCenter, takeoffBlock, takeoffEdge,
                            distFromTakeoff, estimatedGap, deltaY, yawToTarget,
                            newlySpawned, isolated, preScore
                    ));
                }
            }
        }

        if (candidates.isEmpty()) {
            return Optional.empty();
        }

        candidates.sort(Comparator.comparingDouble(RawCandidate::preScore).reversed());

        int limit = Math.min(12, candidates.size());
        JumpTarget bestVerified = null;

        for (int i = 0; i < limit; i++) {
            RawCandidate c = candidates.get(i);
            TrajectoryPlanner.JumpPlan plan = TrajectoryPlanner.planJump(
                    level, player, c.blockPos, c.landingCenter, c.takeoffEdge,
                    config.neoJumps, config.runwayOptimizer, config.strafe45Boost
            );
            if (plan == null || !plan.verified()) {
                continue;
            }

            boolean isHard = (c.deltaY >= 0.45 && c.estimatedGap >= 2.15)
                    || c.estimatedGap >= 3.05
                    || plan.strategy() == TrajectoryPlanner.Strategy.RUNWAY_PHASE
                    || plan.strategy() == TrajectoryPlanner.Strategy.STRAFE45_RUNWAY
                    || plan.neoSide() != 0;

            double finalScore = c.preScore + Math.min(0.4, plan.edgeClearance()) * 45.0;
            if (plan.neoSide() != 0) {
                finalScore -= 12.0;
            }

            JumpTarget jt = new JumpTarget(
                    c.blockPos, c.landingCenter, c.takeoffBlock, c.takeoffEdge,
                    c.centerDist, c.estimatedGap, c.deltaY, c.yawToTarget,
                    isHard, c.isolatedPillar, c.newlySpawned, plan, finalScore
            );

            if (bestVerified == null || jt.score() > bestVerified.score()) {
                bestVerified = jt;
            }

            if (c.newlySpawned && plan.edgeClearance() > 0.05) {
                return Optional.of(jt);
            }
        }

        return Optional.ofNullable(bestVerified);
    }

    public static Optional<LookaheadPreview> findLookaheadFrom(
            ClientLevel level,
            LocalPlayer player,
            ParkourConfig config,
            WorldTracker tracker,
            JumpTarget currentTarget
    ) {
        Vec3 origin = currentTarget.landingCenter();
        int ox = currentTarget.blockPos().getX();
        int oy = currentTarget.blockPos().getY();
        int oz = currentTarget.blockPos().getZ();
        float incomingYaw = currentTarget.yawToTarget();

        LookaheadPreview best = null;
        double bestScore = -1e9;

        for (int dx = -5; dx <= 5; dx++) {
            for (int dz = -5; dz <= 5; dz++) {
                double dist = Math.hypot(dx, dz);
                if (dist < 1.8 || dist > 5.2) continue;

                for (int dy = 1; dy >= -3; dy--) {
                    BlockPos cand = new BlockPos(ox + dx, oy + dy, oz + dz);
                    if (cand.equals(currentTarget.blockPos())) continue;
                    if (tracker.isRecentlyVisited(cand) && !tracker.isNewlySpawned(cand)) continue;

                    Vec3 center = PhysicsEngine.getBlockLandingCenter(level, cand);
                    if (center == null) continue;
                    double deltaY = center.y - origin.y;
                    if (deltaY > 1.25 || deltaY < -3.5) continue;
                    if (config.avoidHazards && PhysicsEngine.isHazardousBlock(level, cand)) continue;
                    if (!PhysicsEngine.hasSpaceAt(level, player, center.x, center.y + 0.02, center.z)) continue;
                    if (!hasAirGapBetween(level, origin, center) && Math.abs(deltaY) < 0.4) continue;

                    float yaw = PhysicsEngine.yawTo(origin, center);
                    float turn = Math.abs(PhysicsEngine.angleDelta(incomingYaw, yaw));
                    if (turn > 110.0f && !tracker.isNewlySpawned(cand)) continue;

                    double score = 100.0 - turn * 0.9 - Math.abs(dist - 3.0) * 6.0
                            + (tracker.isNewlySpawned(cand) ? 200.0 : 0.0)
                            + (deltaY >= 0.4 ? 15.0 : 0.0);

                    if (score > bestScore) {
                        bestScore = score;
                        best = new LookaheadPreview(cand, center, Math.max(0.0, dist - 1.0), deltaY, yaw);
                    }
                }
            }
        }
        return Optional.ofNullable(best);
    }

    private static Set<BlockPos> floodFillCurrentPlatform(
            ClientLevel level,
            LocalPlayer player,
            BlockPos startBlock,
            double playerY
    ) {
        Set<BlockPos> result = new HashSet<>();
        Queue<BlockPos> queue = new ArrayDeque<>();
        result.add(startBlock.immutable());
        queue.add(startBlock.immutable());

        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

        while (!queue.isEmpty() && result.size() < 40) {
            BlockPos cur = queue.poll();
            for (int[] d : dirs) {
                BlockPos next = cur.offset(d[0], 0, d[1]);
                if (result.contains(next)) continue;
                if (Math.abs(next.getX() - startBlock.getX()) > 4 || Math.abs(next.getZ() - startBlock.getZ()) > 4) {
                    continue;
                }
                Vec3 center = PhysicsEngine.getBlockLandingCenter(level, next);
                if (center == null) continue;
                if (Math.abs(center.y - playerY) > 0.45) continue;
                if (!PhysicsEngine.hasSpaceAt(level, player, center.x, center.y + 0.02, center.z)) continue;

                result.add(next);
                queue.add(next);
            }
        }
        return result;
    }

    private static BlockPos findClosestPlatformBlock(Set<BlockPos> platform, Vec3 targetCenter, BlockPos fallback) {
        BlockPos best = fallback;
        double bestDistSq = Double.MAX_VALUE;
        for (BlockPos p : platform) {
            double dx = (p.getX() + 0.5) - targetCenter.x;
            double dz = (p.getZ() + 0.5) - targetCenter.z;
            double dSq = dx * dx + dz * dz;
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                best = p;
            }
        }
        return best;
    }

    private static boolean hasAirGapBetween(ClientLevel level, Vec3 from, Vec3 to) {
        int steps = 7;
        for (int i = 1; i < steps; i++) {
            double t = (double) i / steps;
            double sx = Mth.lerp(t, from.x, to.x);
            double sz = Mth.lerp(t, from.z, to.z);
            double sy = from.y - 0.15;
            BlockPos check = BlockPos.containing(sx, sy, sz);
            if (Double.isNaN(PhysicsEngine.getBlockTopY(level, check))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isIsolatedPlatform(ClientLevel level, BlockPos pos) {
        int solidNeighbors = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                if (!Double.isNaN(PhysicsEngine.getBlockTopY(level, pos.offset(dx, 0, dz)))) {
                    solidNeighbors++;
                }
            }
        }
        return solidNeighbors <= 2;
    }
}
