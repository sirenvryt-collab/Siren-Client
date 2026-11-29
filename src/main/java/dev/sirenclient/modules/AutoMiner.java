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
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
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
 * Pattern: it keeps one preferred direction (the way you face when enabling) and runs straight until something is
 * in the way (lava, unbreakable block, hole, bedrock, or an old tunnel it dug earlier). Then it side-steps at least
 * 6 blocks toward the side with less already-mined ground and resumes the SAME heading (no U-turns). After a set
 * number of side-steps it ramps up (or down) to the next layer, so the whole Y range gets covered. The range starts
 * at Y -59, the layer above the highest layer bedrock can generate on (Y -60), and runs 10 layers up to Y -50 by
 * default.
 *
 * Ghost blocks: on many servers the middle block of the 3x3 sometimes stays on the server while the client shows
 * air (the other 8 break fine). If the bot pushes forward into what the client thinks is open space but doesn't
 * move, it strafes into the left or right column of the tunnel (which really is open), walks past the ghost
 * block, and then moves back to the lane centre.
 *
 * Gravel/sand: while a falling block is in the air near the tunnel the bot waits for it to land, then mines it like
 * any other block. A target that keeps refilling with gravel doesn't count as "stuck" (up to a long limit), and is
 * never mistaken for a ghost block.
 *
 * Safety: never mines a plane whose neighbourhood contains lava, never steps onto a missing floor, stops when hurt,
 * on fire, when a player comes close, when the pickaxe is nearly broken, or when a base shows up.
 */
public class AutoMiner extends Module {
    private enum Phase { LANE, CONNECTOR, RAMP }

    private static final int REACH = 3;           // mine at most this many planes ahead
    private static final int STUCK_LIMIT = 200;   // ticks without progress before a leg is abandoned
    private static final int BLOCKED_LIMIT = 6;   // consecutive blocked legs before giving up
    private static final int AVOID_AHEAD = 9;     // how far ahead to look for old tunnels
    private static final int GHOST_TICKS = 10;    // ticks pushing into "air" without moving before it counts as a ghost block
    private static final int BYPASS_LIMIT = 140;  // ticks allowed to get around a ghost block
    private static final int FALL_WAIT_MAX = 100; // max ticks to wait for falling gravel/sand to land
    private static final int GRAVEL_LIMIT = 1200; // max ticks spent re-mining a gravel column at one spot

    private Phase phase = Phase.LANE;
    private Direction heading = Direction.NORTH;
    private Direction preferred = Direction.NORTH; // the one direction we try to keep going in
    private Direction dodgeSide = null;
    private int legLat, legLen, lane;
    private BlockPos legStart = BlockPos.ZERO;
    private int[] floors = new int[0];
    private int floorIdx, floorDir = 1, targetFloor, rampDy;
    private int stuck, mismatch, ticks, blockedStreak;
    private Vec3 lastPos = Vec3.ZERO;
    private BlockPos lastTarget;
    private ClientLevel levelRef;
    private final Set<Long> knownBase = new HashSet<>();
    private String status = "off";

    // memory of tunnels already dug (3x3 footprints, per 3-tall layer band)
    private final Set<Long> mined = new HashSet<>();
    private BlockPos lastMarked = BlockPos.ZERO;
    private int avoidSuppress, avoidStreak, connectorTries;

    // ghost block / gravel handling
    private boolean bypassing, walkedLastTick;
    private int bypassLat, bypassUntil, bypassTicks, ghostTicks, ghostCount;
    private int fallWait, gravelTicks;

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

    /**
     * Floors (Y of the bottom row of each 3-tall tunnel) that together cover low..high.
     * Anchored on the Y you start at, so the first layer needs no ramp.
     */
    private static int[] buildFloors(int low, int high, int start) {
        TreeSet<Integer> f = new TreeSet<>();
        f.add(start);
        int top = start;
        for (int y = start + 3; y + 2 <= high; y += 3) { f.add(y); top = y; }
        if (top + 2 < high) f.add(high - 2);
        int bot = start;
        for (int y = start - 3; y >= low; y -= 3) { f.add(y); bot = y; }
        if (bot > low) f.add(low);
        int[] out = new int[f.size()];
        int i = 0;
        for (int v : f) out[i++] = v;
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
        floors = buildFloors(low, high, y);
        floorIdx = 0;
        for (int i = 0; i < floors.length; i++) if (floors[i] == y) floorIdx = i;
        floorDir = floorIdx < floors.length - 1 ? 1 : -1;
        targetFloor = y;
        if (mc.level != levelRef) mined.clear(); // keep memory across toggles in the same world
        levelRef = mc.level;
        heading = Direction.fromYRot(p.getYRot());
        preferred = heading;
        dodgeSide = null; avoidSuppress = 0; avoidStreak = 0; connectorTries = 0;
        lane = 0; stuck = 0; mismatch = 0; ticks = 0; blockedStreak = 0;
        lastMarked = BlockPos.ZERO;
        lastPos = p.position();
        lastTarget = null;
        bypassing = false; walkedLastTick = false;
        bypassTicks = 0; ghostTicks = 0; ghostCount = 0; fallWait = 0; gravelTicks = 0;
        pauseTicks = 0; wanderTimer = 0; wanderYaw = wanderPitch = glanceYaw = glancePitch = 0f;
        nextPause = schedulePause();

        // BaseFinder does the actual finding; make sure it is running, and remember what it already knows.
        if (!SirenClient.modules.base.isEnabled()) SirenClient.modules.base.toggle();
        knownBase.clear();
        for (Hit h : SirenClient.modules.base.values()) knownBase.add(ChunkScanModule.key(h.x() >> 4, h.z() >> 4));

        startLeg(p, Phase.LANE, laneLen());
        status = "starting";
        msg("Started at Y " + y + ", heading " + heading.getName() + ". Layers: " + Arrays.toString(floors));
    }

    @Override
    public void onDisable() {
        releaseKeys(Minecraft.getInstance());
        bypassing = false;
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

    // ---------- mined-area memory ----------
    private static long mineKey(int x, int z, int y) {
        int band = Math.floorDiv(y, 3) + 100;
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (band & 0xFFF);
    }

    /** Remember the 3x3 footprint we're digging. */
    private void mark(LocalPlayer p) {
        BlockPos b = p.blockPosition();
        if (b.equals(lastMarked)) return;
        lastMarked = b;
        for (int dx = -1; dx <= 1; dx++)
            for (int dz = -1; dz <= 1; dz++)
                mined.add(mineKey(b.getX() + dx, b.getZ() + dz, b.getY()));
    }

    /** Is there an old tunnel in the strip ahead (same layer)? */
    private boolean minedAhead(Player p, int fy) {
        for (int d = 3; d <= AVOID_AHEAD; d++)
            for (int lat = -2; lat <= 2; lat++) {
                BlockPos c = cell(p, d, lat, fy);
                if (mined.contains(mineKey(c.getX(), c.getZ(), fy))) return true;
            }
        return false;
    }

    /** How much already-mined ground lies off to one side of the preferred heading. */
    private int minedToward(Player p, Direction side, int fy) {
        int n = 0;
        for (int i = 3; i <= 14; i++)
            for (int j = -2; j <= 2; j++) {
                int x = p.getBlockX() + side.getStepX() * i + preferred.getStepX() * j;
                int z = p.getBlockZ() + side.getStepZ() * i + preferred.getStepZ() * j;
                if (mined.contains(mineKey(x, z, fy))) n++;
            }
        return n;
    }

    /** Sidestep toward whichever side has less already-mined ground. */
    private Direction pickSide(Player p, int fy) {
        Direction l = preferred.getCounterClockWise(), r = preferred.getClockWise();
        int sl = minedToward(p, l, fy), sr = minedToward(p, r, fy);
        if (sl < sr) return l;
        if (sr < sl) return r;
        return dodgeSide != null ? dodgeSide : r;
    }

    // ---------- legs ----------
    /** Lanes run until something is in the way. Config.minerLane > 0 still acts as a max length. */
    private int laneLen() { return Config.minerLane > 0 ? Config.minerLane : 100000; }

    private void startLeg(LocalPlayer p, Phase ph, int len) {
        phase = ph;
        legLen = len;
        legStart = p.blockPosition();
        legLat = heading.getAxis() == Direction.Axis.X ? p.getBlockZ() : p.getBlockX();
        stuck = 0; mismatch = 0; lastTarget = null;
        bypassing = false; bypassTicks = 0; ghostTicks = 0; gravelTicks = 0;
    }

    private void startRamp(LocalPlayer p, int dy) {
        rampDy = dy;
        startLeg(p, Phase.RAMP, 0);
    }

    /** Shift sideways, then resume the preferred heading (no U-turn). */
    private void beginDodge(LocalPlayer p) {
        dodgeSide = pickSide(p, p.getBlockY());
        heading = dodgeSide;
        connectorTries = 0;
        startLeg(p, Phase.CONNECTOR, Math.max(6, Config.minerSpacing)); // >= 6 keeps lanes clear of old tunnels
    }

    private void beginLayerChange(LocalPlayer p) {
        int n = floorIdx + floorDir;
        if (n < 0 || n >= floors.length) { floorDir = -floorDir; n = floorIdx + floorDir; }
        floorIdx = n;
        targetFloor = floors[n];
        lane = 0;
        heading = preferred;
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
                } else beginDodge(p);
            }
            case CONNECTOR -> {
                heading = preferred;
                startLeg(p, Phase.LANE, laneLen());
            }
            default -> { }
        }
    }

    private void blocked(LocalPlayer p, String why) {
        releaseKeys(Minecraft.getInstance());
        bypassing = false;
        if (++blockedStreak > BLOCKED_LIMIT) { stop("Boxed in: " + why); return; }
        msg(why);
        switch (phase) {
            case LANE -> legDone(p, why);
            case CONNECTOR -> {
                if (connectorTries++ == 0 && dodgeSide != null) { // try the other side once
                    dodgeSide = dodgeSide.getOpposite();
                    heading = dodgeSide;
                    startLeg(p, Phase.CONNECTOR, Math.max(6, Config.minerSpacing));
                } else if (Config.minerCycle && floors.length > 1) beginLayerChange(p);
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

    private static boolean isGravity(ClientLevel lv, BlockPos pos) {
        return lv.getBlockState(pos).getBlock() instanceof FallingBlock;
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

    // ---------- ghost blocks & gravel ----------
    /** Is gravel/sand currently falling anywhere around the tunnel near us? */
    private static boolean fallingNear(ClientLevel lv, Player p) {
        AABB box = p.getBoundingBox().inflate(4.0, 5.0, 4.0);
        return !lv.getEntitiesOfClass(FallingBlockEntity.class, box).isEmpty();
    }

    /** Can we stand in column lat, k planes ahead: 2 open blocks, solid floor, no gravel hanging in it. */
    private boolean sideOpen(ClientLevel lv, Player p, int lat, int k, int standY) {
        BlockPos a = cell(p, k, lat, standY), b = cell(p, k, lat, standY + 1), f = cell(p, k, lat, standY - 1);
        return passable(lv, a) && passable(lv, b) && !passable(lv, f) && !isGravity(lv, cell(p, k, lat, standY + 2));
    }

    /**
     * The client thinks the way ahead is open but we can't move: the middle block is a ghost block.
     * Pick a side column of the tunnel (those 8 blocks break fine) and walk around it.
     */
    private boolean startBypass(ClientLevel lv, LocalPlayer p, int standY, int along, double off) {
        BlockPos ghost = cell(p, 1, 0, standY + 1);
        int first = off >= 0 ? 1 : -1; // prefer the side we're already leaning toward
        for (int lat : new int[]{first, -first}) {
            if (sideOpen(lv, p, lat, 1, standY) && sideOpen(lv, p, lat, 2, standY)) {
                bypassing = true;
                bypassLat = lat;
                bypassUntil = along + 2; // ghost plane is along+1; done once our feet are one plane past it
                bypassTicks = 0;
                ghostCount++;
                msg("Ghost block near " + coords(ghost) + " (client shows air, server doesn't) - walking around it on the "
                        + (lat > 0 ? "right" : "left") + ".");
                return true;
            }
        }
        return false;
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
        if (mc.screen != null) { releaseKeys(mc); walkedLastTick = false; status = "paused (menu open)"; return; }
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

        mark(p);
        if (phase == Phase.RAMP && fy == targetFloor) { // back to straight-line mining
            heading = preferred;
            startLeg(p, Phase.LANE, laneLen());
        }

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

        // --- gravel/sand falling in front: wait for it to land, then mine it like any other block ---
        if (fallingNear(lv, p)) {
            if (++fallWait < FALL_WAIT_MAX) {
                releaseKeys(mc);
                walkedLastTick = false;
                ghostTicks = 0;
                stuck = 0;
                lastPos = p.position();
                if (ticks % 10 == 0) status = "waiting for falling gravel | Y " + fy + " | " + heading.getName();
                return;
            }
        } else fallWait = 0;

        // --- avoid ground we've already dug ---
        if (avoidSuppress > 0) avoidSuppress--;
        if (phase == Phase.LANE && !bypassing) {
            if (along >= 20) avoidStreak = 0;
            if (avoidSuppress == 0 && ticks % 4 == 0 && minedAhead(p, fy)) {
                if (++avoidStreak > 3) { // can't get around it (e.g. a crossing tunnel): just cut through
                    avoidSuppress = 400;
                    avoidStreak = 0;
                } else {
                    releaseKeys(mc);
                    bar("Mined area ahead, side-stepping");
                    beginDodge(p);
                    return;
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
            BlockState floorState = lv.getBlockState(floorPos);
            if (floorState.getCollisionShape(lv, floorPos).isEmpty()) {
                blocked(p, "Hole ahead (no floor: " + Config.name(floorState.getBlock()) + " at " + coords(floorPos) + ")");
                return;
            }
            if (lavaDepth <= 1 + buffer) { blocked(p, "Lava ahead"); return; }
            walk = true;
            jump = phase == Phase.RAMP && rampDy > 0;
        }

        boolean human = Config.minerHuman;

        // --- short breaks (and an occasional glance around) ---
        boolean paused = false;
        if (human && Config.minerPause > 0 && !bypassing) {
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

        // --- where are we relative to the lane centre? (positive = right of centre) ---
        Direction right = heading.getClockWise();
        double off = heading.getAxis() == Direction.Axis.X
                ? (p.getZ() - (legLat + 0.5)) * right.getStepZ()
                : (p.getX() - (legLat + 0.5)) * right.getStepX();

        // --- stuck detection (not while taking a break) ---
        Vec3 pos = p.position();
        double movedAlong = (pos.x - lastPos.x) * heading.getStepX() + (pos.z - lastPos.z) * heading.getStepZ();
        boolean gravelTarget = target != null && isGravity(lv, target);
        if (gravelTarget) {
            // a gravel column refilling the same spot isn't "stuck", but don't loop on it forever
            stuck = 0;
            if (++gravelTicks > GRAVEL_LIMIT) { blocked(p, "Gravel keeps falling at " + coords(target)); return; }
        } else {
            gravelTicks = 0;
            if (!paused && pos.distanceToSqr(lastPos) < 1.0E-4 && Objects.equals(target, lastTarget)) stuck++;
            else if (!paused) stuck = 0;
        }
        lastPos = pos;
        lastTarget = target;
        if (stuck > STUCK_LIMIT) { blocked(p, "Stuck"); return; }

        // --- ghost block detection / bypass ---
        if (!bypassing) {
            // The client says the next plane is open and we're holding forward, yet we don't move and we're
            // colliding with something. Gravel can't cause this (it's visible client-side, and falling gravel is
            // handled above), so it's a ghost block left behind by the 3x3 pickaxe.
            boolean pushing = walk && walkedLastTick && !paused && fallWait == 0;
            if (pushing && movedAlong < 0.01 && p.horizontalCollision) ghostTicks++;
            else ghostTicks = 0;
            if (ghostTicks >= GHOST_TICKS) {
                ghostTicks = 0;
                if (!startBypass(lv, p, standY, along, off)) {
                    blocked(p, "Ghost block ahead and no room to walk around it");
                    return;
                }
            }
        } else {
            bypassTicks++;
            if (along >= bypassUntil) {
                bypassing = false;
                bar("Past the ghost block, back to the lane centre");
            } else if (bypassTicks > BYPASS_LIMIT) {
                blocked(p, "Couldn't get around the ghost block");
                return;
            } else if (!sideOpen(lv, p, bypassLat, 1, standY)) {
                blocked(p, "Ghost block: side path is closed");
                return;
            }
        }
        if (stuck > 30 && walk && !bypassing) jump = true;

        // --- aim: yaw locked to the lane so the 3x3 stays a vertical wall ---
        // Pitch is aimed at the middle of the wall at a FIXED nominal distance (2 blocks) instead of at whichever
        // block is being mined, otherwise the camera hops up and down every time a block breaks or you step forward.
        Vec3 eye = p.getEyePosition();
        float goalPitch = Mth.clamp((float) -Math.toDegrees(Math.atan2(rowBase + 1.5 - eye.y, 2.0)), -90f, 90f);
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

        // --- attack only when the crosshair is on the middle block (so the 3x3 is centred) ---
        // Never while walking around a ghost block: we're off-centre, so the 3x3 would be cut in the wrong place.
        boolean attack = false;
        if (target != null && act && !bypassing) {
            HitResult hr = mc.hitResult;
            boolean on = hr instanceof BlockHitResult bhr && hr.getType() == HitResult.Type.BLOCK
                    && bhr.getBlockPos().equals(target);
            mismatch = on ? 0 : mismatch + 1;
            attack = on || mismatch > 10;
        }

        // --- movement: lane centre normally, a side column while bypassing a ghost block ---
        double want = bypassing ? bypassLat : 0.0;
        double err = off - want;
        double dead = bypassing ? 0.15 : 0.3;
        boolean walkKey;
        boolean jumpKey;
        if (bypassing) {
            // only step forward once we're fully clear of the ghost column (player is 0.6 wide)
            boolean clear = off * bypassLat >= 0.8;
            walkKey = clear && act;
            jumpKey = clear && act && phase == Phase.RAMP && rampDy > 0;
        } else {
            walkKey = walk && act;
            jumpKey = jump && act;
        }

        mc.options.keyUp.setDown(walkKey);
        mc.options.keyJump.setDown(jumpKey);
        mc.options.keyLeft.setDown(!paused && err > dead);
        mc.options.keyRight.setDown(!paused && err < -dead);
        mc.options.keyAttack.setDown(attack);
        walkedLastTick = walkKey;

        if (ticks % 10 == 0) {
            String what = switch (phase) {
                case LANE -> "mining lane " + (lane + 1) + "/" + Math.max(1, Config.minerLanes);
                case CONNECTOR -> "side-stepping";
                case RAMP -> "changing layer to Y " + targetFloor;
            };
            if (bypassing) what = "walking around ghost block";
            status = (paused ? "taking a break" : what) + " | Y " + fy + " | " + heading.getName()
                    + (ghostCount > 0 ? " | ghosts: " + ghostCount : "");
        }
    }
}
