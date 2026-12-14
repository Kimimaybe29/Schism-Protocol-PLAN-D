package io.github.kimimaybe29.schismd;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

final class LoopbackVerify {
    private static final int HOLD_SECONDS = 12;
    private static final int MINIMUM_SECONDS = 300;
    private static final String HOST = Worker.LOOPBACK_HOST, GUEST = Worker.LOOPBACK_WORKER;

    static void run(ClientGameTestContext c) {
        c.runOnClient(mc -> {
            if (!HOST.equals(mc.getUser().getName()))
                throw new AssertionError("The development profile must be " + HOST);
            var title = new TitleScreen();
            ConnectScreen.startConnecting(title, mc, new ServerAddress("127.0.0.1", 25565),
                new ServerData("Local PLAN D", Worker.LOOPBACK_ENDPOINT, ServerData.Type.OTHER), false, null);
        });
        c.waitFor(mc -> {
            if (mc.gui.screen() instanceof DisconnectedScreen) throw new AssertionError("Connection rejected by the local server");
            return Worker.approvedTcpHost(mc) && mc.player != null && mc.level != null && mc.gui.screen() == null;
        }, 700);
        command(c, "start");
        c.waitFor(mc -> {
            if (PlanD.worker == null) throw new AssertionError("Worker did not join: " + PlanD.status());
            return PlanD.worker.ready() && bothListed(mc) && Control.projection(mc) != null;
        }, 500);

        var fault = new AtomicReference<String>();
        var level = c.computeOnClient(mc -> mc.level.dimension());
        var armed = new java.util.concurrent.atomic.AtomicBoolean(true);
        var ticks = new java.util.concurrent.atomic.AtomicInteger();
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (!armed.get()) return;
            ticks.incrementAndGet();
            if (!stable(mc, level)) fault.compareAndSet(null, PlanD.status());
        });
        long start = System.nanoTime();
        PlanD.LOG.info("D_TCP JOIN host={} worker={} endpoint={} dimension={} workerCompression={}",
            HOST, GUEST, Worker.LOOPBACK_ENDPOINT, level.identifier().getPath(),
            c.computeOnClient(mc -> worker().compressionThreshold()));
        try {
            if (Boolean.getBoolean("schismd.loopbackSmoke")) {
                switchOnce(c, true, true);
                switchOnce(c, false, false);
                PlanD.LOG.info("D_TCP SMOKE PASS; this is not a natural-world soak");
            } else {
                try {
                    perform(c, start, level, fault, ticks);
                } finally {
                    if (Control.active()) switchOnce(c, false, false);
                }
            }
        } finally {
            armed.set(false);
            if (c.computeOnClient(mc -> PlanD.worker != null && mc.getConnection() != null)) command(c, "stop");
            c.waitFor(mc -> mc.player != null && mc.getConnection().getLocalGameProfile().name().equals(HOST)
                && !listed(mc, GUEST) && mc.getCameraEntity() == mc.player, 120);
            PlanD.LOG.info("D_TCP STOP host still connected after worker logout");
            c.runOnClient(mc -> mc.disconnect(new TitleScreen(), false));
            c.waitFor(mc -> mc.getConnection() == null && mc.gui.screen() instanceof TitleScreen, 200);
        }
    }

    private static void perform(ClientGameTestContext c, long start, ResourceKey<Level> level,
                                AtomicReference<String> fault, java.util.concurrent.atomic.AtomicInteger ticks) {
        // Let both naturally spawn. No terrain edits, teleports, server commands, or replayed key taps.
        switchOnce(c, true, true);
        Vec3 firstWorker = c.computeOnClient(mc -> worker().position());
        phase(c, true, false, null, fault);
        exercise(c, true);
        phase(c, true, true, firstWorker, fault);

        switchOnce(c, false, false);
        Vec3 firstHost = c.computeOnClient(mc -> mc.player.position());
        phase(c, false, false, null, fault);
        exercise(c, false);
        phase(c, false, true, firstHost, fault);

        int count = c.computeOnClient(mc -> Control.switches);
        boolean next = true;
        while (elapsed(start) < MINIMUM_SECONDS) {
            double until = Math.min(MINIMUM_SECONDS, elapsed(start) + 8);
            c.waitFor(mc -> {
                check(fault);
                return elapsed(start) >= until;
            }, 500);
            switchOnce(c, next, false);
            next = !next;
            count = c.computeOnClient(mc -> Control.switches);
            PlanD.LOG.info("D_TCP SWITCH count={} selected={} elapsed={}", count, next ? HOST : GUEST, elapsed(start));
        }
        check(fault);
        double seconds = elapsed(start);
        if (seconds < MINIMUM_SECONDS || count < 16 || ticks.get() < 1000
                || !c.computeOnClient(mc -> stable(mc, level)))
            throw new AssertionError("Not a completed loopback soak");
        PlanD.LOG.info("D_TCP SOAK PASS duration={} clientTicks={} switches={} twoListed=true", seconds, ticks.get(), count);
    }

    private static void phase(ClientGameTestContext c, boolean guest, boolean back, Vec3 destination,
                              AtomicReference<String> fault) {
        var input = c.getInput();
        java.util.function.Function<net.minecraft.client.Options, net.minecraft.client.KeyMapping> key =
            o -> back ? o.keyDown : o.keyUp;
        Vec3 p0 = c.computeOnClient(mc -> own(mc, guest));
        float heading = c.computeOnClient(mc -> {
            Vec3 target = destination != null ? destination : own(mc, !guest);
            Vec3 delta = target.subtract(p0);
            if (destination == null) delta = delta.reverse();
            return delta.horizontalDistanceSqr() < .1 ? 0f
                : (float) Math.toDegrees(Math.atan2(-delta.x, delta.z)) + (back ? 180f : 0f);
        });
        float intended = heading + (back ? 180 : 0);
        var guide = c.computeOnClient(mc -> {
            var w = worker();
            return new WalkProbe.Guide(WalkProbe.route(guest ? w.terrain() : mc.level,
                guest ? w.terrain()::hasChunk : mc.level::hasChunk, p0, own(mc, !guest), intended, destination));
        });
        PlanD.LOG.info("D_TCP ROUTE who={} key={} start={} endpoint={} waypoints={}",
            guest ? GUEST : HOST, back ? "S" : "W", p0, guide.endpoint(), guide.waypointCount());
        var local = new WalkProbe.Track(p0);
        var serverTrack = new WalkProbe.Track[1];
        boolean jumping = false;
        int stall = 0;
        Vec3 last = p0;
        long heldAt = System.nanoTime();
        input.holdKey(key);
        try {
            do {
                check(fault);
                float desired = heading;
                boolean useRoute = guide.waypointCount() > 0 && stall < 3;
                var steer = c.computeOnClient(mc -> {
                    if (Control.active() != guest || !key.apply(mc.options).isDown())
                        throw new AssertionError("continuous key released or went to wrong player");
                    Vec3 p = own(mc, guest), other = own(mc, !guest);
                    if (useRoute) return guide.steer(p, back, desired);
                    float goal = desired;
                    if (back && destination != null && p.horizontal().distanceTo(destination.horizontal()) > 1) {
                        Vec3 d = destination.subtract(p);
                        goal = (float) Math.toDegrees(Math.atan2(-d.x, d.z)) + 180;
                    }
                    var w = worker();
                    return WalkProbe.choose(guest ? w.terrain() : mc.level,
                        guest ? w.terrain()::hasChunk : mc.level::hasChunk, p, other, goal, back);
                });
                heading = steer.yaw();
                float yaw = heading;
                c.runOnClient(mc -> aim(mc, guest, yaw, 0));
                if (jumping) {
                    input.releaseKey(o -> o.keyJump);
                    jumping = false;
                } else if (steer.jump() && c.computeOnClient(mc -> grounded(mc, guest))) {
                    input.holdKey(o -> o.keyJump);
                    jumping = true;
                }
                c.waitTicks(3);
                Vec3 now = c.computeOnClient(mc -> own(mc, guest));
                stall = now.horizontal().distanceTo(last.horizontal()) < .06 ? stall + 1 : 0;
                last = now;
                local.accept(now);
                Vec3 remote = c.computeOnClient(mc -> remote(mc, guest));
                if (remote != null) {
                    if (serverTrack[0] == null) serverTrack[0] = new WalkProbe.Track(remote);
                    else serverTrack[0].accept(remote);
                }
            } while (elapsed(heldAt) < HOLD_SECONDS);
        } finally {
            if (jumping) input.releaseKey(o -> o.keyJump);
            input.releaseKey(key);
        }
        PlanD.LOG.info("D_TCP HOLD who={} key={} wall={} local [{}] peer_server_view [{}]",
            guest ? GUEST : HOST, back ? "S" : "W", elapsed(heldAt), local.summary(),
            serverTrack[0] == null ? "not visible" : serverTrack[0].summary());
    }

    private static void exercise(ClientGameTestContext c, boolean guest) {
        var input = c.getInput();
        String name = guest ? GUEST : HOST;
        var base = c.computeOnClient(mc -> own(mc, guest));
        var sawJump = new java.util.concurrent.atomic.AtomicBoolean();
        input.holdKey(o -> o.keyJump);
        try {
            for (int i = 0; i < 12; i++) {
                c.waitTick();
                if (c.computeOnClient(mc -> own(mc, guest).y) > base.y + 0.2) sawJump.set(true);
            }
        } finally { input.releaseKey(o -> o.keyJump); }
        c.waitTicks(16);
        PlanD.LOG.info("D_TCP JUMP who={} riseOverPointTwo={}", name, sawJump.get());
        tryBreak(c, guest);
        if (guest) {
            input.pressKey(o -> o.keyInventory);
            c.waitFor(mc -> mc.gui.screen() instanceof Control.InventoryView, 80);
            input.pressKey(InputConstants.KEY_ESCAPE);
            c.waitFor(mc -> mc.gui.screen() == null, 80);
            PlanD.LOG.info("D_TCP GUI worker packet-backed inventory opened; readOnly=true");
        }
    }

    private static void tryBreak(ClientGameTestContext c, boolean guest) {
        String name = guest ? GUEST : HOST;
        // Only touch harmless natural ground after walking away from login, never construction blocks.
        c.runOnClient(mc -> aim(mc, guest, 0, 90));
        c.waitTicks(3);
        BlockPos target = c.computeOnClient(mc -> {
            BlockPos p;
            if (guest) p = worker().targetBlock();
            else if (mc.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK)
                p = hit.getBlockPos();
            else return null;
            if (p == null || p.getY() < 45 || !WalkProbe.disposableNatural(mc.level.getBlockState(p))) return null;
            for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) {
                var q = p.offset(dx, 0, dz);
                if (mc.level.getBlockEntity(q) != null || mc.level.getBlockEntity(q.above()) != null) return null;
                var under = mc.level.getBlockState(q);
                if (!under.isAir() && !WalkProbe.disposableNatural(under)
                        && !under.is(net.minecraft.world.level.block.Blocks.STONE)
                        && !under.is(net.minecraft.world.level.block.Blocks.GRAVEL)) return null;
            }
            return p.immutable();
        });
        if (target == null) {
            PlanD.LOG.warn("D_TCP BREAK who={} skipped; no permitted natural target", name);
            return;
        }
        var before = c.computeOnClient(mc -> mc.level.getBlockState(target));
        if (!c.computeOnClient(mc -> worker().terrain().getBlockState(target) == before)) {
            PlanD.LOG.warn("D_TCP BREAK who={} skipped; peers did not share the same loaded block", name);
            return;
        }
        var input = c.getInput();
        input.holdMouse(InputConstants.MOUSE_BUTTON_LEFT);
        boolean peerSawChanged = false;
        try {
            for (int i = 0; i < 45; i++) {
                c.waitTick();
                if (c.computeOnClient(mc -> mc.level.getBlockState(target) != before
                        || worker().terrain().getBlockState(target) != before)) break;
                if (!c.computeOnClient(mc -> {
                    BlockPos at = guest ? worker().targetBlock()
                        : mc.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK ? hit.getBlockPos() : null;
                    return target.equals(at);
                })) break;
            }
        } finally { input.releaseMouse(InputConstants.MOUSE_BUTTON_LEFT); }
        c.waitTicks(4);
        peerSawChanged = c.computeOnClient(mc -> mc.level.getBlockState(target) != before
            && worker().terrain().getBlockState(target) != before);
        PlanD.LOG.info("D_TCP BREAK who={} target={} before={} appearedChangedOnBothClients={}", name, target,
            before.getBlock().builtInRegistryHolder().key().identifier().getPath(), peerSawChanged);
    }

    private static boolean grounded(Minecraft mc, boolean guest) {
        return guest ? worker().grounded() : mc.player.onGround();
    }

    private static Vec3 own(Minecraft mc, boolean guest) {
        return guest ? worker().position() : mc.player.position();
    }

    private static Vec3 remote(Minecraft mc, boolean guest) {
        var entity = Control.projection(mc);
        return guest ? (entity == null ? null : entity.position()) : worker().hostServerPosition();
    }

    private static void aim(Minecraft mc, boolean guest, float yaw, float pitch) {
        if (guest) {
            worker().aim(yaw, pitch);
            var projection = Control.projection(mc);
            if (projection != null) worker().orientProjection(projection);
        } else {
            mc.player.setYRot(yaw);
            mc.player.setXRot(pitch);
        }
    }

    private static void switchOnce(ClientGameTestContext c, boolean guest, boolean f6) {
        var input = c.getInput();
        if (f6) {
            input.pressKey(InputConstants.KEY_F6);
            c.waitFor(mc -> mc.gui.screen() instanceof Control.Selection, 120);
            input.pressKey(InputConstants.KEY_RETURN);
        } else input.pressKey(InputConstants.KEY_Z);
        c.waitFor(mc -> Control.active() == guest && Control.lastHudSwitch == Control.switches
            && (guest ? GUEST : HOST).equals(Control.lastHud)
            && mc.getCameraEntity() != null && mc.getCameraEntity() == (guest ? Control.projection(mc) : mc.player), 120);
    }

    private static Worker worker() { return PlanD.requireWorker(); }
    private static boolean listed(Minecraft mc, String name) {
        var main = mc.getConnection();
        return main != null && main.getOnlinePlayers().stream().anyMatch(p -> p.getProfile().name().equals(name));
    }
    private static boolean bothListed(Minecraft mc) { return listed(mc, HOST) && listed(mc, GUEST); }
    private static boolean stable(Minecraft mc, ResourceKey<Level> level) {
        return Worker.approvedTcpHost(mc) && mc.player != null && mc.player.isAlive() && mc.level != null
            && level.equals(mc.level.dimension()) && PlanD.worker != null && worker().ready() && worker().health() > 0
            && level.equals(worker().dimension()) && bothListed(mc);
    }
    private static void check(AtomicReference<String> fault) {
        if (fault.get() != null) throw new AssertionError("Interrupted 2-player session: " + fault.get());
    }
    private static double elapsed(long start) { return (System.nanoTime() - start) / 1e9; }

    private static void command(ClientGameTestContext c, String action) {
        c.runOnClient(mc -> {
            try {
                var source = (FabricClientCommandSource) mc.getConnection().getSuggestionsProvider();
                if (ClientCommands.getActiveDispatcher().execute("schismd " + action, source) != 1)
                    throw new AssertionError("Command failed: " + action + "; " + PlanD.status());
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException ex) {
                throw new AssertionError(ex);
            }
        });
    }
}
