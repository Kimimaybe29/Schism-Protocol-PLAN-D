package io.github.kimimaybe29.schismd;

import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** Runs only on explicit development GameTest launch, never in the user's game. */
public final class Verify implements FabricClientGameTest {
    private static void run(ClientGameTestContext context, String action) {
        context.runOnClient(client -> {
            try {
                var source = (FabricClientCommandSource) client.getConnection().getSuggestionsProvider();
                if (ClientCommands.getActiveDispatcher().execute("schismd " + action, source) != 1)
                    throw new AssertionError("Command failed: " + action + "; state=" + PlanD.status());
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException error) {
                throw new AssertionError(error);
            }
        });
    }

    @Override public void runTest(ClientGameTestContext context) {
        if (!FabricLoader.getInstance().isDevelopmentEnvironment() || !Boolean.getBoolean("schismd.selftest")) return;
        try (var world = context.worldBuilder().create()) {
            var server = world.getServer();
            world.getConnection().waitForChunksDownload();
            var original = context.computeOnClient(mc -> mc.player.getUUID());
            run(context, "start");
            context.waitFor(mc -> {
                if (PlanD.worker == null) throw new AssertionError(PlanD.status());
                return PlanD.worker.ready();
            }, 600);
            var start = server.computeOnServer(s -> {
                var p = s.getPlayerList().getPlayerByName(Worker.NAME);
                var host = s.getPlayerList().getPlayer(original);
                if (p == null || host == null || s.getPlayerList().getPlayers().size() != 2
                        || p == host || p.connection == host.connection || p.getUUID().equals(host.getUUID()))
                    throw new AssertionError("No distinct live server player");
                int x = p.getBlockX(), z = p.getBlockZ();
                for (int i = -2; i <= 7; i++) {
                    for (int k = -2; k <= 2; k++) {
                        p.level().setBlockAndUpdate(new BlockPos(x + i, 239, z + k), Blocks.STONE.defaultBlockState());
                    }
                }
                p.connection.teleport(x + .5, 242, z + .5, 0, 0);
                return new Vec3(x + .5, 242, z + .5);
            });
            PlanD.LOG.info("D_TEST two distinct server players, two connections, worker teleport={}", start);
            context.waitFor(mc -> {
                var w = PlanD.requireWorker();
                return w.grounded() && Math.abs(w.position().y - 240) < 1e-5;
            }, 120);
            server.waitFor(s -> {
                var p = s.getPlayerList().getPlayerByName(Worker.NAME);
                return p != null && Math.abs(p.getY() - 240) < 1e-5 && p.onGround();
            }, 80);
            int before = context.computeOnClient(mc -> PlanD.requireWorker().steps());
            run(context, "east 20");
            context.waitTicks(25);
            var delta = server.computeOnServer(s -> {
                var p = s.getPlayerList().getPlayerByName(Worker.NAME);
                if (p == null || Math.abs(p.getY() - 240) > 1e-5) throw new AssertionError("lost landing");
                return p.getX() - start.x;
            });
            if (delta < 2 || delta > 2.6) throw new AssertionError("server dx=" + delta);
            context.runOnClient(mc -> {
                if (!original.equals(mc.player.getUUID()) || PlanD.requireWorker().steps() < before + 20)
                    throw new AssertionError("host or worker stalled");
                PlanD.LOG.info("D_TEST server landing 242 -> 240, dx={}, {}", delta, PlanD.status());
            });
            run(context, "stop");
            server.waitFor(s -> s.getPlayerList().getPlayers().size() == 1 && s.getPlayerList().getPlayer(original) != null, 100);
            context.waitTicks(5);
            context.runOnClient(mc -> {
                if (mc.player == null || !mc.player.getUUID().equals(original) || PlanD.worker != null)
                    throw new AssertionError("host did not survive worker shutdown");
            });
            PlanD.LOG.info("D_TEST PASS: disconnect left host connected");
        }
    }
}
