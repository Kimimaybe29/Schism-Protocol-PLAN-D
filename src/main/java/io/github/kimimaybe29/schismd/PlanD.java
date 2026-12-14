package io.github.kimimaybe29.schismd;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/** Commands are local to the visible Fabric client; the worker owns its own connection. */
public final class PlanD implements ClientModInitializer {
    static final Logger LOG = LoggerFactory.getLogger("SchismD");
    static Worker worker;
    private static String lastState = "stopped";

    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registry) -> {
            var command = LiteralArgumentBuilder.<FabricClientCommandSource>literal("schismd");
            for (String action : new String[]{"start", "status", "stop", "halt"}) {
                command.then(LiteralArgumentBuilder.<FabricClientCommandSource>literal(action)
                    .executes(ctx -> run(ctx.getSource(), action, 0)));
            }
            for (Heading heading : Heading.values()) {
                String name = heading.name().toLowerCase(Locale.ROOT);
                command.then(LiteralArgumentBuilder.<FabricClientCommandSource>literal(name)
                    .then(RequiredArgumentBuilder.<FabricClientCommandSource, Integer>argument(
                         "ticks", IntegerArgumentType.integer(1, 200))
                    .executes(ctx -> run(ctx.getSource(), name, IntegerArgumentType.getInteger(ctx, "ticks")))));
            }
            dispatcher.register(command);
        });
        ClientTickEvents.END_CLIENT_TICK.register(PlanD::tick);
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> stop("client stopping"));
        LOG.info("PLAN D controller initialized: /schismd start in a private integrated world");
    }

    private static int run(FabricClientCommandSource source, String action, int ticks) {
        try {
            switch (action) {
                case "start" -> start(Minecraft.getInstance());
                case "stop" -> stop("stopped");
                case "status" -> { }
                case "halt" -> requireWorker().order(null, 0);
                default -> requireWorker().order(Heading.valueOf(action.toUpperCase(Locale.ROOT)), ticks);
            }
            source.sendFeedback(Component.literal("Schism D: " + status()));
            return 1;
        } catch (RuntimeException ex) {
            source.sendError(Component.literal("Schism D: " + ex.getMessage()));
            return 0;
        }
    }

    static void start(Minecraft client) {
        if (worker != null) throw new IllegalStateException("already running");
        worker = Worker.open(client);
    }

    static String status() { return worker == null ? lastState : worker.status(); }

    static Worker requireWorker() {
        if (worker == null) throw new IllegalStateException("start the worker first");
        return worker;
    }

    static void stop(String reason) {
        Control.restore(Minecraft.getInstance());
        Worker old = worker;
        worker = null;
        lastState = reason;
        if (old != null) old.close(reason);
    }

    private static void tick(Minecraft client) {
        if (worker == null) return;
        try {
            String problem = worker.tick(client);
            Control.tick(client);
            if (problem != null) {
                LOG.warn("Worker ended: {}", problem);
                stop(problem);
            }
        } catch (RuntimeException ex) {
            LOG.error("Stopping worker after protocol/physics error", ex);
            stop("worker error: " + ex.getClass().getSimpleName());
        }
    }

    enum Heading {
        NORTH(0, -1), SOUTH(0, 1), EAST(1, 0), WEST(-1, 0);
        final int dx, dz;
        Heading(int dx, int dz) { this.dx = dx; this.dz = dz; }
    }
}
