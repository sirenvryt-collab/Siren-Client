package dev.sirenclient.modules;

import dev.sirenclient.Config;
import dev.sirenclient.SirenClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/**
 * Strip-mines the bottom layers of the overworld looking for bases.
 *
 * Built around a pickaxe that breaks a vertical 3x3 around the block you hit (even when looking down), so the
 * bot always aims at the middle block of the wall in front of it and walks forward through a 3-wide, 3-tall tunnel.
 *
 * Pattern: long lanes with a side-step between them (boustrophedon). After a set number of lanes it ramps up
 * (or down) to the next layer, so the whole Y range gets covered. The range starts at Y -59, the layer above the
 * highest layer bedrock can generate on (Y -60), and runs 10 layers up to Y -50 by default.
 *
 * Safety: never mines a plane whose neighbourhood contains lava, never steps onto a missing floor, stops when hurt,
 * on fire, when a player comes close, when the pickaxe is nearly broken, or when a base shows up.
 */
public class AutoMiner extends Module {
    private enum Phase { LANE, CONNECTOR, RAMP }

    private static final int REACH = 3;          // mine at most this many planes ahead
    private static final int STUCK_LIMIT = 200;  // ticks without progress before a leg is abandoned
    private static final int BLOCKED_LIMIT = 6;  // consecutive blocked legs before giving up

    private Phase phase = Phase.LANE;
    private Direction heading = Direction.NORTH;
    private int legLat, legLen, turnSign = 1, lane;
    private BlockPos legStart = BlockPos.ZERO;
    private int[] floors = new int[0];
    private int floorIdx, floorDir = 1, targetFloor, rampDy;
    private int stuck, mismatch, ticks, blockedStreak;
    private Vec3 lastPos = Vec3.ZERO;
    private BlockPos lastTarget;
    private ClientLevel levelRef;
    private final Set<Long> knownBase = new HashSet<>();
    private String status = "off";

    // "natural" movement state
    private final Random rng = new Random();
    private int pauseTicks, nextPause, wanderTimer;
    private float wanderYaw, wanderPitch, wanderTYaw, wanderTPitch, glanceYaw, glancePitch;

    public AutoMiner() {
        super("AutoMiner", "Strip-mines the bottom layers (3x3 pickaxe) to find bases");
    }

    public String status() { return status; }

    private static int low() { return Math.max(-59, Config.minerLow); }
    private static int high() { return Math.max(low() + 2, Config.minerHigh); }

    /** Floors (Y of the bottom row of each tunnel) that together cover low..high. */
    private static int[] buildFloors(int low, int high) {
        List<Integer> f = new ArrayList<>();
        for (int y = low; y + 2 <= high; y += 3) f.add(y);
        if (f.get(f.size() - 1) + 2 < high) f.add(high - 2);
        int[] out = new int[f.size()];
        for (int i = 0; i < out.length; i++) out[i] = f.get(i);
        return out;
    }

    // ---------- lifecycle ----------
    @Override
    public void onEnable() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null) { stop("Join a world first."); return; }
        if (mc.level.dimension() != Level.OVERWORLD) { stop("AutoMiner only works in the overworld."); return; }
        int low = low(), high = high();
        int y = p.getBlockY();
        if (y < low || y + 2 > high) {
            stop("Stand between Y " + low + " and Y " + (high - 2) + " first (you are at " + y + ").");
            return;
        }
        floors = buildFloors(low, high);
        floorIdx = 0;
        for (int i = 0; i < floors.length; i++)
            if (Math.abs(floors[i] - y) < Math.abs(floors[floorIdx] - y)) floorIdx = i;
        floorDir = floorIdx < floors.length - 1 ? 1 : -1;
        targetFloor = floors[floorIdx];
        levelRef = mc.level;
        heading = Direction.fromYRot(p.getYRot());
        turnSign = 1; lane = 0; stuck = 0; mismatch = 0; ticks = 0; blockedStreak = 0;
        lastPos = p.position();
        lastTarget = null;
        pauseTicks = 0; wanderTimer = 0; wanderYaw = wanderPitch = glanceYaw = glancePitch = 0f;
        nextPause = schedulePause();

        // BaseFinder does the actual finding; make sure it is running, and remember what it already knows.
        if (!SirenClient.modules.base.isEnabled()) SirenClient.modules.base.toggle();
        knownBase.clear();
        for (Hit h : SirenClient.modules.base.values()) knownBase.add(ChunkScanModule.key(h.x() >> 4, h.z() >> 4));

        if (y != targetFloor) startRamp(p, targetFloor > y ? 1 : -1);
        else startLeg(p, Phase.LANE, Config.minerLane);
        status = "starting";
        msg("Started at Y " + y + ", heading " + heading.getName() + ". Layers: " + Arrays.toString(floors));
    }

    @Override
    public void onDisable() {
        releaseKeys(Minecraft.getInstance());
        status = "off";
    }

    private void forceOff() { if (isEnabled()) toggle(); }

    private void stop(String why) {
        forceOff();
        status = "stopped: " + why;
        msg(why);
    }

    private static void msg(String s) {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p != null) p.displayClientMessage(Component.literal("[AutoMiner] " + s), false);
    }

    private static void bar(String s) {
        LocalPlayer p = Minecraft.getInstance().player;
        if (p != null) p.displayClientMessage(Component.literal("[AutoMiner] " + s), true);
    }

    private static void releaseKeys(Minecraft mc) {
        if (mc.options == null) return;
        mc.options.keyUp.setDown(false);
        mc.options.keyLeft.setDown(false);
        mc.options.keyRight.setDown(false);
        mc.options.keyJump.setDown(false);
        mc.options.keyAttack.setDown(false);
    }

    private static String coords(BlockPos b) { return b.getX() + " " + b.getY() + " " + b.getZ(); }

    /** Ticks until the next short break: around Config.minerPause seconds, randomised. */
    private int schedulePause() {
        int avg = Math.max(1, Config.minerPause) * 20;
        return (int) (avg * (0.5 + rng.nextDouble()));
    }

    /** Moves cur toward goal like a hand on a mouse: fast when far, slow when close, never instant. */
    private float approach(float cur, float goal, float maxStep, boolean wrap) {
        float d = wrap ? Mth.wrapDegrees(goal - cur) : goal - cur;
        float step = d * 0.35f;
        if (Math.abs(d) < 0.8f) step = d;
        else if (Math.abs(step) < 0.8f) step = Math.signum(d) * 0.8f;
        return cur + Mth.clamp(step, -maxStep, maxStep);
    }

    // ---------- legs ----------
    private void startLeg(LocalPlayer p, Phase ph, int len) {
        phase = ph;
        legLen = len;
        legStart = p.blockPosition();
        legLat = heading.getAxis() == Direction.Axis.X ? p.getBlockZ() : p.getBlockX();
        stuck = 0; mismatch = 0; lastTarget = null;
    }

    private void startRamp(LocalPlayer p, int dy) {
        rampDy = dy;
        startLeg(p, Phase.RAMP, 0);
    }

    private Direction turned() { return turnSign > 0 ? heading.getClockWise() : heading.getCounterClockWise(); }

    private void beginConnector(LocalPlayer p) {
        heading = turned();
        startLeg(p, Phase.CONNECTOR, Math.max(3, Config.minerSpacing));
    }

    private void beginLayerChange(LocalPlayer p) {
        int n = floorIdx + floorDir;
        if (n < 0 || n >= floors.length) { floorDir = -floorDir; n = floorIdx + floorDir; }
        floorIdx = n;
        targetFloor = floors[n];
        lane = 0;
        bar("Moving to layer Y " + targetFloor);
        startRamp(p, targetFloor > p.getBlockY() ? 1 : -1);
    }

    private void legDone(LocalPlayer p, String why) {
        switch (phase) {
            case LANE -> {
                lane++;
                bar("Lane " + lane + " done (" + why + ")");
                if (lane >= Math.max(1, Config.minerLanes)) {
                    if (Config.minerCycle && floors.length > 1) beginLayerChange(p);
                    else stop("Finished " + lane + " lanes.");
                } else beginConnector(p);
            }
            case CONNECTOR -> {
                heading = turned();
                turnSign = -turnSign;
                startLeg(p, Phase.LANE, Config.minerLane);
            }
            default -> { }
        }
    }

    private void blocked(LocalPlayer p, String why) {
        releaseKeys(Minecraft.getInstance());
        if (++blockedStreak > BLOCKED_LIMIT) { stop("Boxed in: " + why); return; }
        msg(why);
        switch (phase) {
            case LANE -> legDone(p, why);
            case CONNECTOR -> {
                if (Config.minerCycle && floors.length > 1) beginLayerChange(p);
                else stop(why + " - boxed in.");
            }
            case RAMP -> stop("Ramp blocked: " + why);
        }
    }

    // ---------- geometry ----------
    /** A block in the wall k planes ahead of the player, lat blocks to the right of the lane centre, at height y. */
    private BlockPos cell(Player p, int k, int lat, int y) {
        Direction r = heading.getClockWise();
        int x, z;
        if (heading.getAxis() == Direction.Axis.X) {
            x = p.getBlockX() + heading.getStepX() * k;
            z = legLat + r.getStepZ() * lat;
        } else {
            z = p.getBlockZ() + heading.getStepZ() * k;
            x = legLat + r.getStepX() * lat;
        }
        return new BlockPos(x, y, z);
    }

    private static boolean passable(ClientLevel lv, BlockPos pos) {
        return lv.getBlockState(pos).getCollisionShape(lv, pos).isEmpty();
    }

    private static boolean isLava(ClientLevel lv, BlockPos pos) {
        return lv.getBlockState(pos).is(Blocks.LAVA);
    }

    private static boolean lavaWithin(ClientLevel lv, BlockPos c, int r) {
        for (int dx = -r; dx <= r; dx++)
            for (int dy = -r; dy <= r; dy++)
                for (int dz = -r; dz <= r; dz++)
                    if (isLava(lv, c.offset(dx, dy, dz))) return true;
        return false;
    }

    /** Distance (in planes) to the nearest lava in the 5x5 shell around the tunnel, or max+1 if none. */
    private int lavaDepth(ClientLevel lv, Player p, int rowBase, int max) {
        for (int d = 1; d <= max; d++)
            for (int lat = -2; lat <= 2; lat++)
                for (int y = rowBase - 1; y <= rowBase + 3; y++)
                    if (isLava(lv, cell(p, d, lat, y))) return d;
        return max + 1;
    }

    private BlockPos baseBlockAhead(ClientLevel lv, Player p, int rowBase) {
        Map<Block, Integer> base = Config.lists.get("base");
        if (base == null || base.isEmpty()) return null;
        for (int d = 1; d <= REACH + 1; d++)
            for (int lat = -2; lat <= 2; lat++)
                for (int y = rowBase - 1; y <= rowBase + 3; y++) {
                    BlockPos c = cell(p, d, lat, y);
                    if (base.containsKey(lv.getBlockState(c).getBlock())) return c;
                }
        return null;
    }

    // ---------- main loop ----------
    @Override
    public void onTick() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer p = mc.player;
        ClientLevel lv = mc.level;
        if (p == null || lv == null) { forceOff(); return; }
        if (lv != levelRef) { stop("World changed."); return; }
        if (!p.isAlive()) { stop("You died."); return; }
        if (mc.screen != null) { releaseKeys(mc); status = "paused (menu open)"; return; }
        ticks++;

        // --- safety: player state ---
        if (p.isInLava()) { stop("In lava!"); return; }
        if (Config.minerStopHurt && (p.hurtTime > 0 || p.isOnFire())) { stop("Took damage or caught fire."); return; }
        if (Config.minerPlayer > 0) {
            double r2 = (double) Config.minerPlayer * Config.minerPlayer;
            for (Player o : lv.players())
                if (o != p && o.distanceToSqr(p) < r2) { stop("Player nearby: " + o.getName().getString()); return; }
        }

        // --- pickaxe slot ---
        int slot = Math.max(1, Math.min(9, Config.minerSlot)) - 1;
        if (p.getInventory().getSelectedSlot() != slot) p.getInventory().setSelectedSlot(slot);
        ItemStack held = p.getMainHandItem();
        if (held.isEmpty()) { stop("Hotbar slot " + (slot + 1) + " is empty (put the pickaxe there)."); return; }
        if (Config.minerDur > 0 && held.isDamageableItem()
                && held.getMaxDamage() - held.getDamageValue() <= Config.minerDur) {
            stop("Pickaxe durability is low.");
            return;
        }

        BlockPos feet = p.blockPosition();
        int fy = feet.getY();
        if (fy < low() || fy + 2 > high()) { stop("Left the Y range (now at " + fy + ")."); return; }
        if (phase == Phase.RAMP && fy == targetFloor) beginConnector(p);

        // --- progress along the current leg ---
        int along = (feet.getX() - legStart.getX()) * heading.getStepX()
                + (feet.getZ() - legStart.getZ()) * heading.getStepZ();
        if (along >= 2) blockedStreak = 0;
        if (phase != Phase.RAMP && along >= legLen) {
            legDone(p, "length reached");
            if (!isEnabled()) return;
            along = 0;
        }

        int rowBase = phase == Phase.RAMP ? fy + rampDy : fy; // bottom row of the tunnel being cut (and the Y we step to)
        int standY = rowBase;
        int buffer = Math.max(1, Config.minerLava);

        // --- safety: lava around us / ahead ---
        if (lavaWithin(lv, feet, 2)) { stop("Lava right next to you."); return; }
        int lavaDepth = lavaDepth(lv, p, rowBase, REACH + buffer + 2);

        // --- found a base? ---
        if (Config.minerStopBase) {
            if (ticks % 5 == 0) {
                BlockPos hit = baseBlockAhead(lv, p, rowBase);
                if (hit != null) {
                    stop("Player-made block ahead: " + Config.name(lv.getBlockState(hit).getBlock())
                            + " at " + coords(hit) + " (not broken).");
                    return;
                }
            }
            if (ticks % 10 == 0) {
                for (Hit h : SirenClient.modules.base.values()) {
                    if (knownBase.add(ChunkScanModule.key(h.x() >> 4, h.z() >> 4))) {
                        stop("BASE FOUND: " + h.score() + " pts near " + h.x() + " " + h.y() + " " + h.z() + ".");
                        return;
                    }
                }
            }
        }

        // --- pick the block to mine: nearest solid block of the wall's middle column ---
        int maxK = phase == Phase.RAMP ? REACH : Math.min(REACH, legLen - along);
        BlockPos target = null;
        int targetK = 0;
        search:
        for (int k = 1; k <= maxK; k++) {
            for (int dy : new int[]{1, 2, 0}) {
                BlockPos c = cell(p, k, 0, rowBase + dy);
                if (passable(lv, c)) continue;
                if (lv.getBlockState(c).getDestroySpeed(lv, c) < 0) { blocked(p, "Unbreakable block at " + coords(c)); return; }
                if (rowBase + dy - 1 < -59) { blocked(p, "Would hit bedrock"); return; }
                target = c;
                targetK = k;
                break search;
            }
        }
        if (target != null && lavaDepth <= targetK + 1 + buffer) { blocked(p, "Lava ahead"); return; }

        // --- can we walk forward? ---
        boolean walk = false, jump = false;
        BlockPos stand = cell(p, 1, 0, standY);
        if (passable(lv, stand) && passable(lv, cell(p, 1, 0, standY + 1)) && maxK > 0) {
            BlockPos floorPos = cell(p, 1, 0, standY - 1);
            if (lv.getBlockState(floorPos).getCollisionShape(lv, floorPos).isEmpty()) { blocked(p, "Hole ahead"); return; }
            if (lavaDepth <= 1 + buffer) { blocked(p, "Lava ahead"); return; }
            walk = true;
            jump = phase == Phase.RAMP && rampDy > 0;
        }

        boolean human = Config.minerHuman;

        // --- short breaks (and an occasional glance around) ---
        boolean paused = false;
        if (human && Config.minerPause > 0) {
            if (pauseTicks > 0) {
                pauseTicks--;
                paused = true;
                if (pauseTicks == 0) { glanceYaw = 0f; glancePitch = 0f; nextPause = schedulePause(); }
            } else if (--nextPause <= 0) {
                pauseTicks = rng.nextInt(100) < 6 ? 50 + rng.nextInt(50) : 8 + rng.nextInt(28);
                if (Config.minerGlance && rng.nextInt(100) < 60) {
                    glanceYaw = (rng.nextBoolean() ? 1 : -1) * (12f + rng.nextFloat() * 35f);
                    glancePitch = -8f + rng.nextFloat() * 24f;
                }
                paused = true;
            }
        }

        // --- stuck detection (not while taking a break) ---
        Vec3 pos = p.position();
        if (!paused && pos.distanceToSqr(lastPos) < 1.0E-4 && Objects.equals(target, lastTarget)) stuck++;
        else if (!paused) stuck = 0;
        lastPos = pos;
        lastTarget = target;
        if (stuck > STUCK_LIMIT) { blocked(p, "Stuck"); return; }
        if (stuck > 30 && walk) jump = true;

        // --- aim: yaw locked to the lane so the 3x3 stays a vertical wall ---
        BlockPos aim = target != null ? target : cell(p, 1, 0, rowBase + 1);
        Vec3 eye = p.getEyePosition();
        double ahead = Math.abs((aim.getX() + 0.5 - eye.x) * heading.getStepX()
                + (aim.getZ() + 0.5 - eye.z) * heading.getStepZ());
        float goalPitch = Mth.clamp((float) -Math.toDegrees(Math.atan2(aim.getY() + 0.5 - eye.y, Math.max(0.5, ahead))), -90f, 90f);
        float goalYaw = heading.toYRot();
        boolean aligned = true;
        if (human) {
            // slow random drift of the crosshair (well inside the target block), plus any glance
            if (--wanderTimer <= 0) {
                wanderTimer = 15 + rng.nextInt(25);
                wanderTYaw = (rng.nextFloat() - 0.5f) * 2.4f;
                wanderTPitch = (rng.nextFloat() - 0.5f) * 3.0f;
            }
            wanderYaw += (wanderTYaw - wanderYaw) * 0.08f;
            wanderPitch += (wanderTPitch - wanderPitch) * 0.08f;
            goalYaw += wanderYaw + glanceYaw;
            goalPitch = Mth.clamp(goalPitch + wanderPitch + glancePitch, -90f, 90f);
            float maxStep = Math.max(5, Config.minerTurn) * (0.8f + rng.nextFloat() * 0.4f);
            float ny = approach(p.getYRot(), goalYaw, maxStep, true);
            float np = approach(p.getXRot(), goalPitch, maxStep * 0.6f, false);
            p.setYRot(ny);
            p.setXRot(np);
            aligned = Math.abs(Mth.wrapDegrees(goalYaw - ny)) < 3.5f && Math.abs(goalPitch - np) < 5f;
        } else {
            p.setYRot(goalYaw);
            p.setXRot(goalPitch);
        }
        boolean act = !paused && aligned;

        // --- stay on the lane centre ---
        Direction right = heading.getClockWise();
        double off = heading.getAxis() == Direction.Axis.X
                ? (p.getZ() - (legLat + 0.5)) * right.getStepZ()
                : (p.getX() - (legLat + 0.5)) * right.getStepX();

        // --- attack only when the crosshair is on the middle block (so the 3x3 is centred) ---
        boolean attack = false;
        if (target != null && act) {
            HitResult hr = mc.hitResult;
            boolean on = hr instanceof BlockHitResult bhr && hr.getType() == HitResult.Type.BLOCK
                    && bhr.getBlockPos().equals(target);
            mismatch = on ? 0 : mismatch + 1;
            attack = on || mismatch > 10;
        }

        mc.options.keyUp.setDown(walk && act);
        mc.options.keyJump.setDown(jump && act);
        mc.options.keyLeft.setDown(!paused && off > 0.3);
        mc.options.keyRight.setDown(!paused && off < -0.3);
        mc.options.keyAttack.setDown(attack);

        if (ticks % 10 == 0) {
            String what = switch (phase) {
                case LANE -> "mining lane " + (lane + 1) + "/" + Math.max(1, Config.minerLanes);
                case CONNECTOR -> "side-stepping";
                case RAMP -> "changing layer to Y " + targetFloor;
            };
            status = (paused ? "taking a break" : what) + " | Y " + fy + " | " + heading.getName();
        }
    }
}
