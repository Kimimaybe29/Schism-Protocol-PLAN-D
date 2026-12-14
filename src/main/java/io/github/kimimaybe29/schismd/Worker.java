package io.github.kimimaybe29.schismd;

import net.minecraft.client.Minecraft;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.*;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.*;
import net.minecraft.network.protocol.configuration.*;
import net.minecraft.network.protocol.cookie.*;
import net.minecraft.network.protocol.game.*;
import net.minecraft.network.protocol.login.*;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * A second, windowless protocol client. It shares the host's registry definitions but not
 * its camera, controls, player, chunks, position or netty connection. All state mutations
 * occur during END_CLIENT_TICK; the netty callbacks only enqueue received packets.
 */
final class Worker {
    static final String NAME = "SchismWorkerD";
    private final Connection owner;
    private final Connection link;
    private final RegistryAccess registries;
    private final Terrain terrain;
    private final ArrayBlockingQueue<Packet<?>> inbox = new ArrayBlockingQueue<>(8192);
    private volatile String failure;
    private boolean playing, positioned, loaded, onGround;
    private int entityId, ticks, steps, remaining;
    private float yaw, pitch, health = 20;
    private Vec3 position = Vec3.ZERO, velocity = Vec3.ZERO;
    private PlanD.Heading heading;

    static Worker open(Minecraft client) {
        var main = client.getConnection();
        var integrated = client.getSingleplayerServer();
        if (main == null || client.player == null || client.level == null || integrated == null
                || integrated.isPublished() || !main.getConnection().isMemoryConnection()) {
            throw new IllegalStateException("only a private, non-LAN integrated world is supported");
        }
        if (main.getOnlinePlayers().stream().anyMatch(p -> NAME.equalsIgnoreCase(p.getProfile().name()))) {
            throw new IllegalStateException("worker name already connected");
        }
        var worker = new Worker(main.getConnection(), client.level.registryAccess());
        try {
            worker.link.initiateServerboundPlayConnection("local", 0, worker.listener(ClientLoginPacketListener.class));
            var id = UUID.nameUUIDFromBytes(("OfflinePlayer:" + NAME).getBytes(StandardCharsets.UTF_8));
            worker.link.send(new ServerboundHelloPacket(NAME, id));
            return worker;
        } catch (RuntimeException error) {
            worker.close("startup failed");
            throw error;
        }
    }

    private Worker(Connection owner, RegistryAccess registries) {
        this.owner = owner;
        this.registries = registries;
        terrain = new Terrain(registries);
        // Reuse the *address* of the host's own integrated server, not the connection itself.
        link = Connection.connectToLocalServer(owner.getRemoteAddress());
    }

    /** Each listener implements only the packet callbacks, leaving protocol defaults intact.
     * Ignore rendering, sounds, menus and other packets outside this narrow movement client.
     */
    private <L extends PacketListener> L listener(Class<L> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
            if (method.isDefault()) return InvocationHandler.invokeDefault(self, method, args);
            if (args != null && args.length == 1 && args[0] instanceof Packet<?> packet) {
                if (!inbox.offer(packet)) failure = "inbound packet budget exceeded";
                return null;
            }
            return switch (method.getName()) {
                case "isAcceptingMessages" -> failure == null && link.isConnected();
                case "onDisconnect" -> {
                    failure = ((DisconnectionDetails) args[0]).reason().getString();
                    yield null;
                }
                case "hashCode" -> System.identityHashCode(self);
                case "equals" -> self == args[0];
                case "toString" -> "PlanD:" + type.getSimpleName();
                case "flow" -> PacketFlow.CLIENTBOUND;
                default -> throw new UnsupportedOperationException(method.toString());
            };
        }));
    }

    private void accept(Packet<?> packet) {
        switch (packet) {
            case ClientboundBundlePacket p -> p.subPackets().forEach(this::accept);
            case ClientboundLoginDisconnectPacket p -> failure = p.reason().getString();
            case ClientboundDisconnectPacket p -> failure = p.reason().getString();
            case ClientboundHelloPacket ignored -> failure = "authentication not supported";
            case ClientboundTransferPacket ignored -> failure = "external transfer refused";
            case ClientboundCodeOfConductPacket ignored -> failure = "manual agreement required";
            case ClientboundStartConfigurationPacket ignored -> failure = "server reconfiguration requires restart";
            case ClientboundCustomQueryPacket p -> link.send(new ServerboundCustomQueryAnswerPacket(p.transactionId(), null));
            case ClientboundCookieRequestPacket p -> link.send(new ServerboundCookieResponsePacket(p.key(), null));
            case ClientboundKeepAlivePacket p -> link.send(new ServerboundKeepAlivePacket(p.getId()));
            case ClientboundPingPacket p -> link.send(new ServerboundPongPacket(p.getId()));
            case ClientboundLoginFinishedPacket ignored -> {
                link.setupInboundProtocol(ConfigurationProtocols.CLIENTBOUND, listener(ClientConfigurationPacketListener.class));
                link.send(ServerboundLoginAcknowledgedPacket.INSTANCE);
                link.setupOutboundProtocol(ConfigurationProtocols.SERVERBOUND);
                link.send(new ServerboundClientInformationPacket(ClientInformation.createDefault()));
            }
            case ClientboundSelectKnownPacks p -> link.send(new ServerboundSelectKnownPacks(p.knownPacks()));
            case ClientboundFinishConfigurationPacket ignored -> {
                var buffers = RegistryFriendlyByteBuf.decorator(registries);
                link.setupInboundProtocol(GameProtocols.CLIENTBOUND_TEMPLATE.bind(buffers), listener(ClientGamePacketListener.class));
                link.send(ServerboundFinishConfigurationPacket.INSTANCE);
                link.setupOutboundProtocol(GameProtocols.SERVERBOUND_TEMPLATE.bind(buffers, new GameProtocols.Context() {
                    public boolean hasInfiniteMaterials() { return false; }
                    public boolean canUseCommandBlocks() { return false; }
                }));
            }
            case ClientboundLoginPacket p -> {
                entityId = p.playerId();
                terrain.reset(p.commonPlayerSpawnInfo());
                playing = true;
                PlanD.LOG.info("PLAN D login: {} entity={} separateLink={}", NAME, entityId, link != owner);
            }
            case ClientboundRespawnPacket p -> {
                terrain.reset(p.commonPlayerSpawnInfo());
                positioned = loaded = onGround = false;
                order(null, 0);
            }
            case ClientboundPlayerPositionPacket p -> {
                var current = new PositionMoveRotation(position, velocity, yaw, pitch);
                var next = PositionMoveRotation.calculateAbsolute(current, p.change(), p.relatives());
                position = next.position();
                velocity = next.deltaMovement();
                yaw = next.yRot();
                pitch = next.xRot();
                onGround = false;
                positioned = true;
                link.send(new ServerboundAcceptTeleportationPacket(p.id(), position.x, position.y, position.z, yaw, pitch));
            }
            case ClientboundLevelChunkWithLightPacket p -> terrain.load(p);
            case ClientboundForgetLevelChunkPacket p -> terrain.forget(p.pos());
            case ClientboundBlockUpdatePacket p -> terrain.update(p.getPos(), p.getBlockState());
            case ClientboundSectionBlocksUpdatePacket p -> p.runUpdates(terrain::update);
            case ClientboundChunkBatchFinishedPacket ignored -> link.send(new ServerboundChunkBatchReceivedPacket(4f));
            case ClientboundSetEntityMotionPacket p -> { if (p.id() == entityId) velocity = p.movement(); }
            case ClientboundSetHealthPacket p -> {
                health = p.getHealth();
                if (health <= 0) failure = "worker died";
            }
            default -> { }
        }
    }

    String tick(Minecraft client) {
        var server = client.getSingleplayerServer();
        if (server == null || server.isPublished() || client.getConnection() == null
                || client.getConnection().getConnection() != owner) return "host world closed or published";
        if (!link.isConnected()) {
            link.handleDisconnection();
            return failure == null ? "disconnected" : failure;
        }
        link.tick();
        for (int i = 0; i < 512 && failure == null; i++) {
            var packet = inbox.poll();
            if (packet == null) break;
            accept(packet);
        }
        if (failure != null || client.isPaused()) return failure;
        if (!loaded && ++ticks > 1200) return "login or terrain timeout";
        if (playing) {
            if (positioned) move();
            link.send(ServerboundClientTickEndPacket.INSTANCE);
        }
        return failure;
    }

    void order(PlanD.Heading direction, int ticks) {
        if (direction != null && !loaded) throw new IllegalStateException("not ready for movement");
        heading = direction;
        remaining = ticks;
    }

    private void move() {
        double x = position.x, y = position.y, z = position.z;
        var body = new AABB(x - .3, y, z - .3, x + .3, y + 1.8, z + .3);
        double dx = velocity.x + (remaining > 0 ? heading.dx * .12 : 0);
        double dy = Math.max(-3.92, (velocity.y - .08) * .98);
        double dz = velocity.z + (remaining > 0 ? heading.dz * .12 : 0);
        var blocks = terrain.shapes(body.expandTowards(dx, dy, dz));
        if (blocks == null) return;
        if (!loaded) {
            loaded = true;
            link.send(new ServerboundPlayerLoadedPacket());
        }
        double ry = Shapes.collide(Direction.Axis.Y, body, blocks, dy);
        body = body.move(0, ry, 0);
        double rx = Shapes.collide(Direction.Axis.X, body, blocks, dx);
        double rz = Shapes.collide(Direction.Axis.Z, body.move(rx, 0, 0), blocks, dz);
        onGround = dy < 0 && Math.abs(dy - ry) > 1e-7;
        boolean wall = Math.abs(rx - dx) > 1e-7 || Math.abs(rz - dz) > 1e-7;
        position = position.add(rx, ry, rz);
        double drag = onGround ? .546 : .91;
        velocity = new Vec3(wall ? 0 : velocity.x * drag, dy == ry ? dy : 0, wall ? 0 : velocity.z * drag);
        if (remaining > 0 && --remaining == 0) heading = null;
        steps++;
        link.send(new ServerboundMovePlayerPacket.Pos(position, onGround, wall));
    }

    boolean ready() { return loaded && failure == null; }
    boolean grounded() { return onGround; }
    int steps() { return steps; }
    Vec3 position() { return position; }
    String status() {
        return String.format(Locale.ROOT, "%s %s (%.2f, %.2f, %.2f) ground=%s hp=%.1f chunks=%d ticks=%d task=%s/%d",
            NAME, loaded ? "live" : playing ? "loading terrain" : "connecting",
            position.x, position.y, position.z, onGround, health, terrain.size(), steps,
            heading == null ? "idle" : heading, remaining);
    }

    void close(String reason) {
        failure = reason;
        if (link.isConnected()) link.disconnect(Component.literal(reason));
        inbox.clear();
        PlanD.LOG.info("PLAN D stopped: {}", reason);
    }
}
