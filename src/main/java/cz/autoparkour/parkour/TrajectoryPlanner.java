package cz.autoparkour.parkour;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * MPC řešič v3 — fázově přesný pro 3b+1y a 4b, s podporou 45° Air-Strafe,
 * plynulého řetězení hybnosti (Chain), Neo-Jumpů a uzavřené smyčky ve vzduchu.
 */
public final class TrajectoryPlanner {

    public enum Strategy {
        STEP_UP("VÝSKOK +1Y"),
        WALK_JUMP("KRÁTKÝ"),
        CHAIN_SPRINT("ŘETĚZ!"),
        DIRECT_SPRINT("SPRINT"),
        RUNWAY_PHASE("ROZBĚH 3+1"),
        STRAFE45_RUNWAY("45° ROZBĚH"),
        NEO_LEFT("NEO VLEVO"),
        NEO_RIGHT("NEO VPRAVO");

        private final String label;

        Strategy(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public record JumpPlan(
            Strategy strategy,
            Vec3 runwayStartPos,
            Vec3 takeoffEdgePos,
            float takeoffYaw,
            boolean requireMaxEdge,
            boolean needRunwayAlign,
            boolean useSprint,
            boolean useStrafe45,
            int strafe45Side,       // +1 (A) nebo -1 (D)
            int neoSide,            // -1 vlevo, 0 rovně, +1 vpravo
            int neoOutTicks,
            float neoOutYawOffset,
            double edgeClearance,   // > 0.0 = jistý dopad (čím vyšší, tím bezpečnější)
            boolean verified
    ) {}

    public record AirControl(
            int forward,
            int strafe,
            boolean sprint,
            float yawDeg,
            boolean landsOnTarget,
            double predictedClearance
    ) {}

    private TrajectoryPlanner() {}

    public static JumpPlan planJump(
            ClientLevel level,
            LocalPlayer player,
            BlockPos targetBlock,
            Vec3 targetCenter,
            Vec3 takeoffAnchor,
            boolean allowNeo,
            boolean allowRunway,
            boolean allowStrafe45
    ) {
        Vec3 playerPos = player.position();
        double dy = targetCenter.y - playerPos.y;
        double horizDist = Math.hypot(targetCenter.x - playerPos.x, targetCenter.z - playerPos.z);
        float directYaw = PhysicsEngine.yawTo(takeoffAnchor, targetCenter);

        // 0. Sousední výskok +1y přímo u hráče
        if (horizDist <= 1.65 && dy >= 0.35 && dy <= 1.25) {
            PhysicsEngine.SimState s = PhysicsEngine.fromPlayer(player);
            double clr = simulateSimpleJumpClearance(level, player, s, directYaw, false, 14, targetBlock, targetCenter);
            if (clr > 0.02) {
                return new JumpPlan(
                        Strategy.STEP_UP, playerPos, takeoffAnchor, directYaw,
                        false, false, false, false, 0, 0, 0, 0f, clr, true
                );
            }
        }

        JumpPlan best = null;

        // 1. Plynulý přímý / řetězový sprint-skok ze STÁVAJÍCÍ pozice a rychlosti
        double distFromAnchor = Math.hypot(playerPos.x - takeoffAnchor.x, playerPos.z - takeoffAnchor.z);
        if (distFromAnchor <= 1.75) {
            PhysicsEngine.SimState cur = PhysicsEngine.fromPlayer(player);
            double clrDirect = simulateRunAndJumpClearance(
                    level, player, cur, directYaw, true, false, 0, targetBlock, targetCenter
            );
            boolean used45 = false;
            int s45Side = 0;

            if (allowStrafe45 && clrDirect < 0.14) {
                double clr45L = simulateRunAndJumpClearance(
                        level, player, cur, directYaw, true, true, 1, targetBlock, targetCenter
                );
                if (clr45L > clrDirect + 0.01) {
                    clrDirect = clr45L;
                    used45 = true;
                    s45Side = 1;
                }
            }

            if (clrDirect > 0.012) {
                boolean isChained = cur.horizontalSpeed() >= 0.165;
                boolean isHard = (dy >= 0.45 && horizDist >= 3.3) || horizDist >= 4.2 || clrDirect < 0.14;
                Strategy strat = isChained ? Strategy.CHAIN_SPRINT : Strategy.DIRECT_SPRINT;
                best = new JumpPlan(
                        strat, playerPos, takeoffAnchor, directYaw,
                        isHard, false, true, used45, s45Side, 0, 0, 0f, clrDirect, true
                );
            }
        }

        // 2. Krátký chůzový skok (jen pro krátké 1b-2b skoky, když sprint dává horší rezervu)
        if (horizDist <= 3.1 && dy <= 1.05 && (best == null || best.edgeClearance() < 0.25)) {
            PhysicsEngine.SimState cur = PhysicsEngine.fromPlayer(player);
            double clrWalk = simulateRunAndJumpClearance(
                    level, player, cur, directYaw, false, false, 0, targetBlock, targetCenter
            );
            if (clrWalk > 0.08 && (best == null || clrWalk > best.edgeClearance() + 0.12)) {
                best = new JumpPlan(
                        Strategy.WALK_JUMP, playerPos, takeoffAnchor, directYaw,
                        false, false, false, false, 0, 0, 0, 0f, clrWalk, true
                );
            }
        }

        // 3. Fázově přesný Runway Optimizer (řeší 3b+1y, 4b a diagonální těžké skoky z 1x1 bloku!)
        if (allowRunway && (best == null || best.edgeClearance() < 0.08)) {
            JumpPlan runwayPlan = planPhaseExactRunway(
                    level, player, targetBlock, targetCenter, takeoffAnchor, directYaw, allowStrafe45
            );
            if (runwayPlan != null) {
                if (best == null || runwayPlan.edgeClearance() > best.edgeClearance() + 0.025) {
                    best = runwayPlan;
                }
            }
        }

        // 4. Neo-Jump řešič (pokud přímou trajektorii blokuje zeď / sloup)
        if (best == null && allowNeo && horizDist <= 5.4) {
            JumpPlan neo = planNeoJump(level, player, targetBlock, targetCenter, takeoffAnchor, directYaw);
            if (neo != null) {
                best = neo;
            }
        }

        return best;
    }

    private static JumpPlan planPhaseExactRunway(
            ClientLevel level,
            LocalPlayer player,
            BlockPos targetBlock,
            Vec3 targetCenter,
            Vec3 takeoffAnchor,
            float directYaw,
            boolean allowStrafe45
    ) {
        double rad = Math.toRadians(directYaw);
        double dirX = -Math.sin(rad);
        double dirZ = Math.cos(rad);

        double maxBack = 0.0;
        for (double b = 0.05; b <= 2.30; b += 0.05) {
            double sx = takeoffAnchor.x - dirX * b;
            double sz = takeoffAnchor.z - dirZ * b;
            if (PhysicsEngine.isSupportedAt(level, player, sx, takeoffAnchor.y, sz)
                    && PhysicsEngine.hasSpaceAt(level, player, sx, takeoffAnchor.y, sz)) {
                maxBack = b;
            } else {
                break;
            }
        }

        if (maxBack < 0.45) {
            return null;
        }

        double safeMax = Math.max(0.35, maxBack - 0.05);
        Vec3 bestStart = null;
        double bestClearance = -1.0;
        boolean bestUses45 = false;

        int samples = 10;
        double span = Math.min(0.34, safeMax - 0.30);
        if (span < 0.05) span = 0.05;

        for (int i = 0; i < samples; i++) {
            double b = safeMax - (span * i) / (samples - 1);
            double sx = takeoffAnchor.x - dirX * b;
            double sz = takeoffAnchor.z - dirZ * b;
            if (!PhysicsEngine.isSupportedAt(level, player, sx, takeoffAnchor.y, sz)) {
                continue;
            }
            PhysicsEngine.SimState start = new PhysicsEngine.SimState(
                    sx, takeoffAnchor.y, sz, 0.0, 0.0, 0.0, true, false, false, false
            );

            double clr = simulateRunAndJumpClearance(
                    level, player, start, directYaw, true, false, 0, targetBlock, targetCenter
            );
            boolean u45 = false;

            if (allowStrafe45 && clr < 0.14) {
                double clr45 = simulateRunAndJumpClearance(
                        level, player, start, directYaw, true, true, 1, targetBlock, targetCenter
                );
                if (clr45 > clr + 0.006) {
                    clr = clr45;
                    u45 = true;
                }
            }

            if (clr > bestClearance) {
                bestClearance = clr;
                bestStart = new Vec3(sx, takeoffAnchor.y, sz);
                bestUses45 = u45;
            }

            if (bestClearance > 0.26 && !bestUses45) {
                break;
            }
        }

        if (bestStart != null && bestClearance > 0.008) {
            Vec3 p = player.position();
            double distToStart = Math.hypot(p.x - bestStart.x, p.z - bestStart.z);
            boolean needAlign = distToStart > 0.16;
            return new JumpPlan(
                    bestUses45 ? Strategy.STRAFE45_RUNWAY : Strategy.RUNWAY_PHASE,
                    bestStart,
                    takeoffAnchor,
                    directYaw,
                    true,
                    needAlign,
                    true,
                    bestUses45,
                    bestUses45 ? 1 : 0,
                    0, 0, 0f,
                    bestClearance,
                    true
            );
        }

        return null;
    }

    private static JumpPlan planNeoJump(
            ClientLevel level,
            LocalPlayer player,
            BlockPos targetBlock,
            Vec3 targetCenter,
            Vec3 takeoffAnchor,
            float directYaw
    ) {
        int[] sides = {-1, 1};
        float[] yawOffsets = {28.0f, 40.0f, 52.0f};
        int[] outTicksList = {3, 4, 5};

        JumpPlan bestNeo = null;

        for (int side : sides) {
            for (float yawOff : yawOffsets) {
                for (int outTicks : outTicksList) {
                    float signedOff = side * yawOff;
                    double clr = simulateNeoClearance(
                            level, player, takeoffAnchor, directYaw, signedOff, outTicks, targetBlock, targetCenter
                    );
                    if (clr > 0.015 && (bestNeo == null || clr > bestNeo.edgeClearance())) {
                        bestNeo = new JumpPlan(
                                side < 0 ? Strategy.NEO_LEFT : Strategy.NEO_RIGHT,
                                takeoffAnchor,
                                takeoffAnchor,
                                Mth.wrapDegrees(directYaw + signedOff),
                                true,
                                false,
                                true,
                                false,
                                0,
                                side,
                                outTicks,
                                signedOff,
                                clr,
                                true
                        );
                    }
                }
            }
        }
        return bestNeo;
    }

    private static double simulateRunAndJumpClearance(
            ClientLevel level,
            LocalPlayer player,
            PhysicsEngine.SimState startState,
            float yawDeg,
            boolean sprint,
            boolean useStrafe45,
            int strafe45Side,
            BlockPos targetBlock,
            Vec3 targetCenter
    ) {
        PhysicsEngine.SimState s = startState;
        PhysicsEngine.TickInput runInput = sprint
                ? PhysicsEngine.TickInput.sprintForward(yawDeg)
                : PhysicsEngine.TickInput.walkForward(yawDeg);

        double bestClr = -1.0;

        for (int groundTick = 0; groundTick < 14; groundTick++) {
            PhysicsEngine.SimState nextGround = PhysicsEngine.stepTick(level, player, s, runInput);
            boolean isEdgeTick = !nextGround.onGround() || nextGround.hitWall();

            if (isEdgeTick || groundTick == 0 || groundTick >= 3) {
                double clr = simulateAirClearance(
                        level, player, s, yawDeg, sprint, useStrafe45, strafe45Side, targetBlock, targetCenter
                );
                if (clr > bestClr) {
                    bestClr = clr;
                }
            }

            if (isEdgeTick) {
                break;
            }
            s = nextGround;
        }

        return bestClr;
    }

    private static double simulateAirClearance(
            ClientLevel level,
            LocalPlayer player,
            PhysicsEngine.SimState takeoffState,
            float yawDeg,
            boolean sprint,
            boolean useStrafe45,
            int strafe45Side,
            BlockPos targetBlock,
            Vec3 targetCenter
    ) {
        double bestClr = -1.0;
        int[] holdProfiles = useStrafe45 ? new int[]{20} : new int[]{20, 8, 5, 2};

        for (int holdTicks : holdProfiles) {
            PhysicsEngine.SimState s = PhysicsEngine.stepTick(
                    level, player, takeoffState,
                    sprint ? PhysicsEngine.TickInput.sprintJump(yawDeg) : PhysicsEngine.TickInput.walkJump(yawDeg)
            );

            for (int t = 1; t <= 22; t++) {
                if (s.landedThisTick() || s.onGround()) {
                    double clr = PhysicsEngine.getLandingEdgeClearance(
                            level, player, s.x(), s.y(), s.z(), targetBlock
                    );
                    if (clr > bestClr) {
                        bestClr = clr;
                    }
                    break;
                }
                if (s.y() < targetCenter.y - 4.5) {
                    break;
                }

                float aimYaw = PhysicsEngine.yawTo(s.x(), s.z(), targetCenter.x, targetCenter.z);
                PhysicsEngine.TickInput airIn;
                if (t <= holdTicks) {
                    if (useStrafe45 && sprint) {
                        airIn = PhysicsEngine.TickInput.strafe45Air(aimYaw, strafe45Side);
                    } else {
                        airIn = sprint
                                ? PhysicsEngine.TickInput.sprintForward(aimYaw)
                                : PhysicsEngine.TickInput.walkForward(aimYaw);
                    }
                } else {
                    double dist = Math.hypot(s.x() - targetCenter.x, s.z() - targetCenter.z);
                    if (dist < 0.45 && s.horizontalSpeed() > 0.14) {
                        airIn = new PhysicsEngine.TickInput(-1, 0, false, false, false, aimYaw);
                    } else {
                        airIn = PhysicsEngine.TickInput.idle(aimYaw);
                    }
                }
                s = PhysicsEngine.stepTick(level, player, s, airIn);
            }

            if (bestClr > 0.35) {
                break;
            }
        }

        return bestClr;
    }

    private static double simulateSimpleJumpClearance(
            ClientLevel level,
            LocalPlayer player,
            PhysicsEngine.SimState start,
            float yawDeg,
            boolean sprint,
            int maxTicks,
            BlockPos targetBlock,
            Vec3 targetCenter
    ) {
        PhysicsEngine.SimState s = PhysicsEngine.stepTick(
                level, player, start,
                sprint ? PhysicsEngine.TickInput.sprintJump(yawDeg) : PhysicsEngine.TickInput.walkJump(yawDeg)
        );
        for (int t = 1; t <= maxTicks; t++) {
            if (s.landedThisTick() || s.onGround()) {
                return PhysicsEngine.getLandingEdgeClearance(level, player, s.x(), s.y(), s.z(), targetBlock);
            }
            float aim = PhysicsEngine.yawTo(s.x(), s.z(), targetCenter.x, targetCenter.z);
            s = PhysicsEngine.stepTick(level, player, s, PhysicsEngine.TickInput.walkForward(aim));
        }
        return -1.0;
    }

    private static double simulateNeoClearance(
            ClientLevel level,
            LocalPlayer player,
            Vec3 edgePos,
            float directYaw,
            float signedYawOffset,
            int outTicks,
            BlockPos targetBlock,
            Vec3 targetCenter
    ) {
        float outYaw = Mth.wrapDegrees(directYaw + signedYawOffset);
        double rad = Math.toRadians(outYaw);
        double vx = -Math.sin(rad) * 0.135;
        double vz = Math.cos(rad) * 0.135;
        PhysicsEngine.SimState s = new PhysicsEngine.SimState(
                edgePos.x, edgePos.y, edgePos.z, vx, 0.0, vz, true, false, false, false
        );

        s = PhysicsEngine.stepTick(level, player, s, PhysicsEngine.TickInput.sprintJump(outYaw));

        for (int t = 1; t <= 22; t++) {
            if (s.landedThisTick() || s.onGround()) {
                return PhysicsEngine.getLandingEdgeClearance(level, player, s.x(), s.y(), s.z(), targetBlock);
            }
            if (s.y() < targetCenter.y - 4.0) {
                return -1.0;
            }
            float curYaw = (t <= outTicks) ? outYaw : PhysicsEngine.yawTo(s.x(), s.z(), targetCenter.x, targetCenter.z);
            s = PhysicsEngine.stepTick(level, player, s, PhysicsEngine.TickInput.sprintForward(curYaw));
        }
        return -1.0;
    }

    public static AirControl computeBestAirControl(
            ClientLevel level,
            LocalPlayer player,
            BlockPos targetBlock,
            Vec3 targetCenter,
            boolean isolatedPillar,
            boolean chainingNext,
            JumpPlan plan,
            int airTicks
    ) {
        PhysicsEngine.SimState current = PhysicsEngine.fromPlayer(player);
        float aimYaw = PhysicsEngine.yawTo(current.x(), current.z(), targetCenter.x, targetCenter.z);

        if (plan != null && plan.neoSide() != 0 && airTicks <= plan.neoOutTicks()) {
            return new AirControl(1, 0, true, plan.takeoffYaw(), false, 0.0);
        }

        double distToTarget = Math.hypot(current.x() - targetCenter.x, current.z() - targetCenter.z);
        if (plan != null && plan.useStrafe45() && distToTarget > 0.65 && airTicks <= 10) {
            float strafeYaw = Mth.wrapDegrees(aimYaw + plan.strafe45Side() * 45.0f);
            return new AirControl(1, plan.strafe45Side(), true, strafeYaw, true, plan.edgeClearance());
        }

        int[][] actions = {
                {1, 0, 1},   // W + Sprint
                {1, 0, 0},   // W
                {0, 0, 0},   // Coast
                {-1, 0, 0},  // S (vzdušná brzda)
                {1, 1, 1},   // W + A + Sprint
                {1, -1, 1},  // W + D + Sprint
                {0, 1, 0},   // A
                {0, -1, 0},  // D
                {-1, 1, 0},  // S + A
                {-1, -1, 0}  // S + D
        };

        AirControl bestCtrl = new AirControl(1, 0, true, aimYaw, false, -1.0);
        double bestScore = -1e9;

        for (int[] act : actions) {
            int fwd = act[0];
            int str = act[1];
            boolean spr = act[2] == 1;

            PhysicsEngine.TickInput firstStep = new PhysicsEngine.TickInput(fwd, str, false, spr, false, aimYaw);
            PhysicsEngine.SimState s = PhysicsEngine.stepTick(level, player, current, firstStep);

            boolean landedOnTarget = false;
            double clearance = -1.0;
            double minDistSq = Double.MAX_VALUE;
            double landSpeed = s.horizontalSpeed();
            boolean hitWall = s.hitWall();

            for (int t = 1; t <= 18; t++) {
                double dSq = (s.x() - targetCenter.x) * (s.x() - targetCenter.x)
                        + (s.z() - targetCenter.z) * (s.z() - targetCenter.z);
                if (dSq < minDistSq) minDistSq = dSq;

                if (s.onGround() || s.landedThisTick()) {
                    clearance = PhysicsEngine.getLandingEdgeClearance(level, player, s.x(), s.y(), s.z(), targetBlock);
                    landedOnTarget = clearance > 0.005;
                    landSpeed = s.horizontalSpeed();
                    break;
                }
                if (s.y() < targetCenter.y - 4.0) {
                    break;
                }

                float followYaw = PhysicsEngine.yawTo(s.x(), s.z(), targetCenter.x, targetCenter.z);
                int contFwd = (fwd < 0 && t > 2) ? 0 : fwd;
                int contStr = (t > 2) ? 0 : str;
                s = PhysicsEngine.stepTick(level, player, s,
                        new PhysicsEngine.TickInput(contFwd, contStr, false, spr && contFwd > 0, false, followYaw));
                if (s.hitWall()) hitWall = true;
            }

            double finalDist = Math.hypot(s.x() - targetCenter.x, s.z() - targetCenter.z);
            double score;
            if (landedOnTarget) {
                score = 1000.0 + clearance * 120.0 - finalDist * 30.0;
                if (chainingNext) {
                    score += landSpeed * 45.0;
                } else if (isolatedPillar) {
                    score -= landSpeed * 22.0;
                }
            } else {
                double yPenalty = Math.abs(s.y() - targetCenter.y) * 8.0;
                score = -finalDist * 28.0 - Math.sqrt(minDistSq) * 10.0 - yPenalty - (hitWall ? 35.0 : 0.0);
            }

            if (score > bestScore) {
                bestScore = score;
                bestCtrl = new AirControl(fwd, str, spr, aimYaw, landedOnTarget, clearance);
            }
        }

        return bestCtrl;
    }

    public static Vec3 findBestEdgeOnPlatform(
            ClientLevel level,
            LocalPlayer player,
            Vec3 anchorBlockCenter,
            Vec3 targetCenter
    ) {
        float yaw = PhysicsEngine.yawTo(anchorBlockCenter, targetCenter);
        double rad = Math.toRadians(yaw);
        double dirX = -Math.sin(rad);
        double dirZ = Math.cos(rad);

        double bestStep = 0.0;
        for (double step = 0.05; step <= 1.20; step += 0.05) {
            double nx = anchorBlockCenter.x + dirX * step;
            double nz = anchorBlockCenter.z + dirZ * step;
            if (!PhysicsEngine.hasSpaceAt(level, player, nx, anchorBlockCenter.y + 0.05, nz)) {
                break;
            }
            if (PhysicsEngine.isSupportedAt(level, player, nx, anchorBlockCenter.y, nz)) {
                bestStep = step;
            } else {
                break;
            }
        }
        return new Vec3(
                anchorBlockCenter.x + dirX * bestStep,
                anchorBlockCenter.y,
                anchorBlockCenter.z + dirZ * bestStep
        );
    }
}
