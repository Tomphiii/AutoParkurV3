package cz.autoparkour.parkour;

import cz.autoparkour.config.ParkourConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;

/**
 * Plně autonomní AI řadič parkouru (v3):
 * - Per-frame pružinové natáčení kamery (60-240+ FPS, lidský plynulý pohyb).
 * - Plynulé řetězení skoků (Chain Momentum) s Mid-Air Lookahead bez zbytečného brzdění.
 * - Fázově přesný rozběh + dynamická 45° Air-Strafe podpora pro 3b+1y a 4b skoky.
 */
public class ParkourController {

    public enum State {
        OFF("VYPNUTO", 0xFF7D8596),
        SCANNING("HLEDÁ BLOK...", 0xFF9EA8BC),
        WALK_TO_EDGE("PŘESUN", 0xFF38BDF8),
        RUNWAY_ALIGN("ROZBĚH POZICE", 0xFFF59E0B),
        RUNWAY_SPRINT("SPRINT", 0xFFFACC15),
        CHAIN_FLOW("ŘETĚZENÍ!", 0xFF22D3EE),
        JUMP_TRIGGER("ODRAZ!", 0xFF4ADE80),
        AIR_MPC("LET (MPC)", 0xFF34D399),
        LANDING_STABILIZE("BRZDA", 0xFFF472B6);

        private final String label;
        private final int color;

        State(String label, int color) {
            this.label = label;
            this.color = color;
        }

        public String label() {
            return label;
        }

        public int color() {
            return color;
        }
    }

    private final ParkourConfig config;
    private final WorldTracker tracker = new WorldTracker();

    private State state = State.OFF;
    private LandingScanner.JumpTarget activeTarget = null;
    private LandingScanner.LookaheadPreview lookahead = null;
    private BlockPos alignedForTarget = null;
    private BlockPos lockedTargetPos = null;

    private boolean wasOnGround = true;
    private int airTicks = 0;
    private int alignTicks = 0;
    private int sprintTicks = 0;
    private int stabilizeTicks = 0;
    private int jumpCooldownTicks = 0;
    private int rescanCooldown = 0;

    private boolean hasCameraGoal = false;
    private float goalYaw = 0.0f;
    private float goalPitch = 8.0f;
    private long lastFrameNanos = 0L;

    private double lastActualSpeed = 0.0;
    private double lastClearance = 0.0;
    private int bestStreak = 0;
    private long sessionStartMs = 0L;
    private Vec3 prevPos = null;

    private boolean modUp = false;
    private boolean modDown = false;
    private boolean modLeft = false;
    private boolean modRight = false;
    private boolean modJump = false;
    private boolean modShift = false;
    private boolean modSprint = false;

    public ParkourController(ParkourConfig config) {
        this.config = config;
    }

    public State getState() { return state; }
    public LandingScanner.JumpTarget getActiveTarget() { return activeTarget; }
    public LandingScanner.LookaheadPreview getLookahead() { return lookahead; }
    public double getLastActualSpeed() { return lastActualSpeed; }
    public double getLastClearance() { return lastClearance; }
    public int getJumpStreak() { return tracker.getSuccessfulJumps(); }
    public int getBestStreak() { return bestStreak; }

    public double getJumpsPerMinute() {
        int j = tracker.getSuccessfulJumps();
        if (j <= 0 || sessionStartMs == 0L) return 0.0;
        double mins = Math.max(0.05, (System.currentTimeMillis() - sessionStartMs) / 60000.0);
        return j / mins;
    }

    public boolean isModUp() { return modUp; }
    public boolean isModDown() { return modDown; }
    public boolean isModLeft() { return modLeft; }
    public boolean isModRight() { return modRight; }
    public boolean isModJump() { return modJump; }
    public boolean isModShift() { return modShift; }
    public boolean isModSprint() { return modSprint; }

    public void onToggle(Minecraft mc, boolean enabled) {
        if (!enabled) {
            releaseAllModKeys(mc);
            hasCameraGoal = false;
            state = State.OFF;
            activeTarget = null;
            lookahead = null;
            alignedForTarget = null;
            lockedTargetPos = null;
        } else {
            tracker.reset();
            sessionStartMs = System.currentTimeMillis();
            alignedForTarget = null;
            lockedTargetPos = null;
            lookahead = null;
            hasCameraGoal = false;
            alignTicks = 0;
            sprintTicks = 0;
            stabilizeTicks = 0;
            state = State.SCANNING;
        }
    }

    public void onRenderFrame(Minecraft mc) {
        long now = System.nanoTime();
        if (lastFrameNanos == 0L) {
            lastFrameNanos = now;
            return;
        }
        double dt = (now - lastFrameNanos) * 1e-9;
        lastFrameNanos = now;
        if (dt <= 0.0 || dt > 0.1) dt = 0.016;

        LocalPlayer player = mc.player;
        if (!config.enabled || config.mode != ParkourConfig.Mode.AUTO_PILOT
                || !hasCameraGoal || player == null || mc.gui.screen() != null) {
            return;
        }

        double alpha = 1.0 - Math.exp(-config.cameraSmoothness * dt);

        float diffYaw = PhysicsEngine.angleDelta(player.getYRot(), goalYaw);
        if (Math.abs(diffYaw) > 0.05f) {
            player.setYRot(player.getYRot() + (float) (diffYaw * alpha));
        }

        if (config.autoPitch) {
            float diffPitch = goalPitch - player.getXRot();
            if (Math.abs(diffPitch) > 0.05f) {
                float nextPitch = player.getXRot() + (float) (diffPitch * alpha * 0.75);
                player.setXRot(Mth.clamp(nextPitch, -89.0f, 89.0f));
            }
        }
    }

    public void onStartClientTick(Minecraft mc) {
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;

        if (!config.enabled || player == null || level == null || mc.gui.screen() != null) {
            releaseAllModKeys(mc);
            hasCameraGoal = false;
            state = config.enabled ? State.SCANNING : State.OFF;
            activeTarget = null;
            lookahead = null;
            prevPos = null;
            return;
        }

        if (player.isInWater() || player.isInLava() || player.onClimbable()
                || player.isFallFlying() || player.getAbilities().flying || player.isPassenger()) {
            releaseAllModKeys(mc);
            hasCameraGoal = false;
            state = State.SCANNING;
            activeTarget = null;
            lookahead = null;
            prevPos = player.position();
            return;
        }

        Vec3 curPos = player.position();
        if (prevPos != null) {
            lastActualSpeed = Math.hypot(curPos.x - prevPos.x, curPos.z - prevPos.z);
        } else {
            lastActualSpeed = Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z);
        }
        prevPos = curPos;

        tracker.update(level, player);
        if (tracker.getSuccessfulJumps() > bestStreak) {
            bestStreak = tracker.getSuccessfulJumps();
        }
        if (tracker.getSuccessfulJumps() == 0 && sessionStartMs == 0L) {
            sessionStartMs = System.currentTimeMillis();
        }

        if (jumpCooldownTicks > 0) jumpCooldownTicks--;
        if (rescanCooldown > 0) rescanCooldown--;

        setKeyJump(mc, false);

        boolean onGround = player.onGround();

        if (onGround && !wasOnGround) {
            airTicks = 0;
            sprintTicks = 0;
            alignTicks = 0;
            alignedForTarget = null;
            lockedTargetPos = null;

            BlockPos landedOn = tracker.findSupportingBlock(level, player);
            if (landedOn != null) {
                tracker.onJumpLanded(player, landedOn);
                if (tracker.getSuccessfulJumps() > bestStreak) {
                    bestStreak = tracker.getSuccessfulJumps();
                }
            }

            activeTarget = LandingScanner.findBestTarget(level, player, config, tracker).orElse(null);
            if (activeTarget != null) {
                lockedTargetPos = activeTarget.blockPos();
                lastClearance = activeTarget.plan().edgeClearance();
                lookahead = LandingScanner.findLookaheadFrom(level, player, config, tracker, activeTarget).orElse(null);
            } else {
                lookahead = null;
            }

            if (config.airBrake && shouldStabilizeLanding(level, player)) {
                stabilizeTicks = 2;
            }
        }

        wasOnGround = onGround;

        if (config.mode == ParkourConfig.Mode.EDGE_ASSIST) {
            hasCameraGoal = false;
            handleEdgeAssist(mc, level, player, onGround);
        } else {
            handleAutoPilot(mc, level, player, onGround);
        }
    }

    private void handleAutoPilot(Minecraft mc, ClientLevel level, LocalPlayer player, boolean onGround) {
        if (!onGround) {
            airTicks++;
            state = State.AIR_MPC;
            setKeyShift(mc, false);

            if (activeTarget != null) {
                if (airTicks == 2 || (airTicks % 4 == 0 && lookahead == null)) {
                    lookahead = LandingScanner.findLookaheadFrom(level, player, config, tracker, activeTarget).orElse(null);
                }

                boolean willChain = isSmoothChainAhead(activeTarget, lookahead);

                TrajectoryPlanner.AirControl ctrl = TrajectoryPlanner.computeBestAirControl(
                        level, player,
                        activeTarget.blockPos(),
                        activeTarget.landingCenter(),
                        activeTarget.isolatedPillar(),
                        willChain,
                        activeTarget.plan(),
                        airTicks
                );

                if (ctrl.landsOnTarget()) {
                    lastClearance = ctrl.predictedClearance();
                }

                Vec3 lookPoint = activeTarget.landingCenter();
                if (willChain && lookahead != null && airTicks >= 7) {
                    lookPoint = lookahead.landingCenter();
                }
                setCameraGoal(player, ctrl.yawDeg(), lookPoint);
                applyMoveKeys(mc, player, ctrl.forward(), ctrl.strafe(), ctrl.sprint(), false);
            } else {
                applyMoveKeys(mc, player, 1, 0, config.autoSprint, false);
            }
            return;
        }

        if (stabilizeTicks > 0) {
            stabilizeTicks--;
            state = State.LANDING_STABILIZE;
            applySafeBrake(mc, player);
            if (activeTarget == null) {
                activeTarget = LandingScanner.findBestTarget(level, player, config, tracker).orElse(null);
                if (activeTarget != null) {
                    lockedTargetPos = activeTarget.blockPos();
                    lastClearance = activeTarget.plan().edgeClearance();
                    if (!shouldStabilizeLanding(level, player)) {
                        stabilizeTicks = 0;
                    }
                }
            }
            return;
        }

        boolean inFinalSprint = ((state == State.RUNWAY_SPRINT || state == State.CHAIN_FLOW)
                && activeTarget != null && sprintTicks < 14);

        if (!inFinalSprint && (activeTarget == null || rescanCooldown == 0 || !isTargetStillValid(level, activeTarget))) {
            Optional<LandingScanner.JumpTarget> found = LandingScanner.findBestTarget(level, player, config, tracker);
            if (found.isPresent()) {
                LandingScanner.JumpTarget next = found.get();
                if (lockedTargetPos == null || !lockedTargetPos.equals(next.blockPos())) {
                    alignedForTarget = null;
                    alignTicks = 0;
                    sprintTicks = 0;
                    lockedTargetPos = next.blockPos();
                }
                activeTarget = next;
                lastClearance = next.plan().edgeClearance();
                lookahead = LandingScanner.findLookaheadFrom(level, player, config, tracker, next).orElse(null);
                rescanCooldown = 2;
            } else {
                activeTarget = null;
                lookahead = null;
                lockedTargetPos = null;
                rescanCooldown = 0;
            }
        }

        if (activeTarget == null) {
            state = State.SCANNING;
            hasCameraGoal = false;
            Vec3 v = player.getDeltaMovement();
            if (Math.hypot(v.x, v.z) > 0.03) {
                applySafeBrake(mc, player);
            } else {
                releaseAllModKeys(mc);
            }
            return;
        }

        TrajectoryPlanner.JumpPlan plan = activeTarget.plan();
        Vec3 playerPos = player.position();

        double distToTakeoffEdge = Math.hypot(
                playerPos.x - activeTarget.takeoffEdge().x,
                playerPos.z - activeTarget.takeoffEdge().z
        );
        double distToRunwayStart = Math.hypot(
                playerPos.x - plan.runwayStartPos().x,
                playerPos.z - plan.runwayStartPos().z
        );

        boolean alreadyAligned = activeTarget.blockPos().equals(alignedForTarget);

        if (distToTakeoffEdge > 1.85 && distToRunwayStart > 1.55 && !alreadyAligned) {
            state = State.WALK_TO_EDGE;
            Vec3 waypoint = plan.needRunwayAlign() ? plan.runwayStartPos() : activeTarget.takeoffEdge();
            float walkYaw = PhysicsEngine.yawTo(playerPos, waypoint);
            setCameraGoal(player, walkYaw, activeTarget.landingCenter());

            PhysicsEngine.SimState nextStep = PhysicsEngine.predictNextGroundTick(level, player, true, walkYaw);
            if (!nextStep.onGround()) {
                alignedForTarget = activeTarget.blockPos();
                executeSprintAndJump(mc, level, player, activeTarget);
            } else {
                float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), walkYaw));
                boolean sprintWalk = distToTakeoffEdge > 2.2 && yawErr < 28.0f;
                applyMoveKeys(mc, player, yawErr < 45.0f ? 1 : 0, 0, sprintWalk, false);
            }
            return;
        }

        if (config.runwayOptimizer && plan.needRunwayAlign() && !alreadyAligned) {
            state = State.RUNWAY_ALIGN;
            alignTicks++;

            setCameraGoal(player, plan.takeoffYaw(), activeTarget.landingCenter());

            Vec3 targetStart = plan.runwayStartPos();
            double dx = targetStart.x - playerPos.x;
            double dz = targetStart.z - playerPos.z;
            double errDist = Math.hypot(dx, dz);

            float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), plan.takeoffYaw()));

            if ((errDist <= 0.09 && yawErr <= 7.0f) || alignTicks >= 15) {
                alignedForTarget = activeTarget.blockPos();
                alignTicks = 0;
                sprintTicks = 0;
                executeSprintAndJump(mc, level, player, activeTarget);
                return;
            }

            double rad = Math.toRadians(player.getYRot());
            double fwdX = -Math.sin(rad);
            double fwdZ = Math.cos(rad);
            double leftX = Math.cos(rad);
            double leftZ = Math.sin(rad);

            double localFwd = dx * fwdX + dz * fwdZ;
            double localLeft = dx * leftX + dz * leftZ;

            int cmdFwd = localFwd > 0.025 ? 1 : (localFwd < -0.025 ? -1 : 0);
            int cmdStr = localLeft > 0.025 ? 1 : (localLeft < -0.025 ? -1 : 0);

            PhysicsEngine.SimState probe = PhysicsEngine.stepTick(
                    level, player, PhysicsEngine.fromPlayer(player),
                    new PhysicsEngine.TickInput(cmdFwd, cmdStr, false, false, false, player.getYRot())
            );
            boolean needSneak = !probe.onGround() || errDist < 0.24;

            applyMoveKeys(mc, player, cmdFwd, cmdStr, false, needSneak);
            return;
        }

        executeSprintAndJump(mc, level, player, activeTarget);
    }

    private void executeSprintAndJump(
            Minecraft mc,
            ClientLevel level,
            LocalPlayer player,
            LandingScanner.JumpTarget target
    ) {
        TrajectoryPlanner.JumpPlan plan = target.plan();
        float aimYaw = (plan.neoSide() != 0)
                ? plan.takeoffYaw()
                : PhysicsEngine.yawTo(player.position(), target.landingCenter());

        setCameraGoal(player, aimYaw, target.landingCenter());
        float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), aimYaw));

        if (yawErr > 26.0f) {
            state = State.RUNWAY_ALIGN;
            applySafeBrake(mc, player);
            return;
        }

        if (plan.strategy() == TrajectoryPlanner.Strategy.STEP_UP) {
            applyMoveKeys(mc, player, 1, 0, false, false);
            if (jumpCooldownTicks == 0) {
                triggerJump(mc, player, false);
            }
            return;
        }

        boolean useSprint = plan.useSprint() && config.autoSprint && PhysicsEngine.canSprint(player);
        state = (plan.strategy() == TrajectoryPlanner.Strategy.CHAIN_SPRINT)
                ? State.CHAIN_FLOW
                : State.RUNWAY_SPRINT;
        sprintTicks++;

        PhysicsEngine.SimState nextGround = PhysicsEngine.predictNextGroundTick(level, player, useSprint, aimYaw);
        boolean mustJumpNow = !nextGround.onGround() || nextGround.hitWall();

        if (mustJumpNow && plan.requireMaxEdge() && useSprint && sprintTicks >= 4) {
            PhysicsEngine.SimState nextWalk = PhysicsEngine.predictNextGroundTick(level, player, false, aimYaw);
            if (nextWalk.onGround() && !nextWalk.hitWall()) {
                double distCur = Math.hypot(player.getX() - target.takeoffEdge().x, player.getZ() - target.takeoffEdge().z);
                double distWalk = Math.hypot(nextWalk.x() - target.takeoffEdge().x, nextWalk.z() - target.takeoffEdge().z);
                if (distCur > 0.14 && distWalk < distCur - 0.05) {
                    applyMoveKeys(mc, player, 1, 0, false, false);
                    return;
                }
            }
        }

        applyMoveKeys(mc, player, 1, 0, useSprint, false);

        boolean canJumpEarly = false;
        if (!mustJumpNow && !plan.requireMaxEdge() && sprintTicks >= 1) {
            PhysicsEngine.SimState cur = PhysicsEngine.fromPlayer(player);
            PhysicsEngine.SimState afterJump = PhysicsEngine.stepTick(
                    level, player, cur,
                    useSprint ? PhysicsEngine.TickInput.sprintJump(aimYaw) : PhysicsEngine.TickInput.walkJump(aimYaw)
            );
            if (quickJumpHasClearance(level, player, afterJump, target.blockPos(), target.landingCenter(), useSprint, 0.24)) {
                canJumpEarly = true;
            }
        }

        if ((mustJumpNow || canJumpEarly) && jumpCooldownTicks == 0) {
            if (yawErr <= 12.0f) {
                player.setYRot(aimYaw);
            }
            triggerJump(mc, player, useSprint);
            sprintTicks = 0;
        }
    }

    private boolean quickJumpHasClearance(
            ClientLevel level,
            LocalPlayer player,
            PhysicsEngine.SimState afterJumpTick,
            BlockPos targetBlock,
            Vec3 targetCenter,
            boolean sprint,
            double minClearance
    ) {
        PhysicsEngine.SimState s = afterJumpTick;
        for (int t = 1; t <= 20; t++) {
            if (s.landedThisTick() || s.onGround()) {
                double clr = PhysicsEngine.getLandingEdgeClearance(level, player, s.x(), s.y(), s.z(), targetBlock);
                return clr >= minClearance;
            }
            if (s.y() < targetCenter.y - 4.0) return false;
            float yaw = PhysicsEngine.yawTo(s.x(), s.z(), targetCenter.x, targetCenter.z);
            s = PhysicsEngine.stepTick(level, player, s,
                    sprint ? PhysicsEngine.TickInput.sprintForward(yaw) : PhysicsEngine.TickInput.walkForward(yaw));
        }
        return false;
    }

    private boolean isSmoothChainAhead(
            LandingScanner.JumpTarget currentTarget,
            LandingScanner.LookaheadPreview nextPreview
    ) {
        if (currentTarget == null || nextPreview == null) return false;
        float turn = Math.abs(PhysicsEngine.angleDelta(currentTarget.yawToTarget(), nextPreview.yawFromCurrentTarget()));
        return turn <= 52.0f;
    }

    private void handleEdgeAssist(Minecraft mc, ClientLevel level, LocalPlayer player, boolean onGround) {
        setKeyUp(mc, false);
        setKeyDown(mc, false);
        setKeyLeft(mc, false);
        setKeyRight(mc, false);

        if (!onGround) {
            airTicks++;
            state = State.AIR_MPC;
            setKeyShift(mc, false);
            return;
        }

        if (stabilizeTicks > 0) {
            stabilizeTicks--;
            state = State.LANDING_STABILIZE;
            setKeySprint(mc, false);
            setKeyShift(mc, true);
            if (stabilizeTicks == 0) setKeyShift(mc, false);
            return;
        } else {
            setKeyShift(mc, false);
        }

        boolean movingForward = mc.options.keyUp.isDown() && !mc.options.keyShift.isDown();
        if (!movingForward) {
            setKeySprint(mc, false);
            state = State.SCANNING;
            return;
        }

        boolean sprint = config.autoSprint && PhysicsEngine.canSprint(player);
        if (sprint) {
            player.setSprinting(true);
            setKeySprint(mc, true);
        }

        PhysicsEngine.SimState nextGround = PhysicsEngine.predictNextGroundTick(level, player, sprint, player.getYRot());
        if ((!nextGround.onGround() || nextGround.hitWall()) && jumpCooldownTicks == 0) {
            triggerJump(mc, player, sprint);
            return;
        }

        state = State.RUNWAY_SPRINT;
    }

    private boolean isTargetStillValid(ClientLevel level, LandingScanner.JumpTarget target) {
        if (Double.isNaN(PhysicsEngine.getBlockTopY(level, target.blockPos()))) {
            return false;
        }
        return !tracker.isRecentlyVisited(target.blockPos()) || tracker.isNewlySpawned(target.blockPos());
    }

    private boolean shouldStabilizeLanding(ClientLevel level, LocalPlayer player) {
        Vec3 v = player.getDeltaMovement();
        if (Math.hypot(v.x, v.z) < 0.09) {
            return false;
        }
        if (config.mode == ParkourConfig.Mode.AUTO_PILOT && activeTarget != null) {
            TrajectoryPlanner.JumpPlan p = activeTarget.plan();
            float yawDiff = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), p.takeoffYaw()));
            if (!p.needRunwayAlign() && yawDiff < 50.0f) {
                return false;
            }
        }
        return !PhysicsEngine.isSupportedAt(
                level, player,
                player.getX() + v.x * 2.4,
                player.getY(),
                player.getZ() + v.z * 2.4
        );
    }

    private void applySafeBrake(Minecraft mc, LocalPlayer player) {
        Vec3 v = player.getDeltaMovement();
        double speed = Math.hypot(v.x, v.z);
        int cmdFwd = 0;
        int cmdStr = 0;
        if (speed > 0.04) {
            double rad = Math.toRadians(player.getYRot());
            double fwdX = -Math.sin(rad);
            double fwdZ = Math.cos(rad);
            double leftX = Math.cos(rad);
            double leftZ = Math.sin(rad);
            double velFwd = v.x * fwdX + v.z * fwdZ;
            double velLeft = v.x * leftX + v.z * leftZ;
            if (velFwd > 0.03) cmdFwd = -1;
            else if (velFwd < -0.03) cmdFwd = 1;
            if (velLeft > 0.03) cmdStr = -1;
            else if (velLeft < -0.03) cmdStr = 1;
        }
        applyMoveKeys(mc, player, cmdFwd, cmdStr, false, true);
    }

    private void triggerJump(Minecraft mc, LocalPlayer player, boolean sprint) {
        if (sprint && PhysicsEngine.canSprint(player)) {
            player.setSprinting(true);
            setKeySprint(mc, true);
        }
        setKeyShift(mc, false);
        setKeyJump(mc, true);
        jumpCooldownTicks = 3;
        state = State.JUMP_TRIGGER;
    }

    private void setCameraGoal(LocalPlayer player, float targetYaw, Vec3 lookTarget) {
        this.goalYaw = targetYaw;
        if (config.autoPitch && lookTarget != null) {
            Vec3 eye = new Vec3(player.getX(), player.getY() + 1.62, player.getZ());
            this.goalPitch = Mth.clamp(PhysicsEngine.pitchTo(eye, lookTarget), -16.0f, 36.0f);
        } else {
            this.goalPitch = player.getXRot();
        }
        this.hasCameraGoal = true;
    }

    private void applyMoveKeys(
            Minecraft mc,
            LocalPlayer player,
            int forward,
            int strafe,
            boolean sprint,
            boolean sneak
    ) {
        setKeyUp(mc, forward > 0);
        setKeyDown(mc, forward < 0);
        setKeyLeft(mc, strafe > 0);
        setKeyRight(mc, strafe < 0);
        setKeyShift(mc, sneak);

        boolean wantSprint = sprint && forward > 0 && !sneak && PhysicsEngine.canSprint(player);
        setKeySprint(mc, wantSprint);
        if (wantSprint) {
            player.setSprinting(true);
        }
    }

    private void setKeyUp(Minecraft mc, boolean down) {
        if (down) { mc.options.keyUp.setDown(true); modUp = true; }
        else if (modUp) { mc.options.keyUp.setDown(false); modUp = false; }
    }

    private void setKeyDown(Minecraft mc, boolean down) {
        if (down) { mc.options.keyDown.setDown(true); modDown = true; }
        else if (modDown) { mc.options.keyDown.setDown(false); modDown = false; }
    }

    private void setKeyLeft(Minecraft mc, boolean down) {
        if (down) { mc.options.keyLeft.setDown(true); modLeft = true; }
        else if (modLeft) { mc.options.keyLeft.setDown(false); modLeft = false; }
    }

    private void setKeyRight(Minecraft mc, boolean down) {
        if (down) { mc.options.keyRight.setDown(true); modRight = true; }
        else if (modRight) { mc.options.keyRight.setDown(false); modRight = false; }
    }

    private void setKeyJump(Minecraft mc, boolean down) {
        if (down) { mc.options.keyJump.setDown(true); modJump = true; }
        else if (modJump) { mc.options.keyJump.setDown(false); modJump = false; }
    }

    private void setKeyShift(Minecraft mc, boolean down) {
        if (down) { mc.options.keyShift.setDown(true); modShift = true; }
        else if (modShift) { mc.options.keyShift.setDown(false); modShift = false; }
    }

    private void setKeySprint(Minecraft mc, boolean down) {
        if (down) { mc.options.keySprint.setDown(true); modSprint = true; }
        else if (modSprint) { mc.options.keySprint.setDown(false); modSprint = false; }
    }

    public void releaseAllModKeys(Minecraft mc) {
        setKeyUp(mc, false);
        setKeyDown(mc, false);
        setKeyLeft(mc, false);
        setKeyRight(mc, false);
        setKeyJump(mc, false);
        setKeyShift(mc, false);
        setKeySprint(mc, false);
        stabilizeTicks = 0;
        alignTicks = 0;
        sprintTicks = 0;
    }
}
