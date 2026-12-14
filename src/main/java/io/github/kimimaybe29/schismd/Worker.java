package io.github.kimimaybe29.schismd;

import net.minecraft.client.Minecraft;
import net.minecraft.core.Direction;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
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

import io.github.kimimaybe29.schismd.mixins.MoveEntityId;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Locale;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * A second, windowless protocol client. It shares the host's registry definitions but not
 * its camera, controls, player, chunks, position or netty connection. All state mutations
 * occur during END_CLIENT_TICK; the netty callbacks only enqueue received packets.
 */
final class Worker {
    static final String NAME = "SchismWorkerD";
    static final String LOOPBACK_HOST = "SchismD1";
    static final String LOOPBACK_WORKER = "SchismD2";
    static final String LOOPBACK_ENDPOINT = "127.0.0.1:25565";
    private final String name;
    private final boolean tcp;
    private volatile int compressionThreshold = -1;
    private final int hostEntity;
    private final VecDeltaCodec hostMonitor = new VecDeltaCodec();
    private boolean hostMonitored;
    private long hostUpdates;
    private ResourceKey<Level> dimension;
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
    private final ItemStack[] inventory = new ItemStack[36];
    private int slot, food = 20, actionSequence, attackDelay;
    private boolean creative, jumpWasDown;
    private Input sentInput = Input.EMPTY;
    private BlockPos breaking;
    private Direction breakFace;
    private float breakProgress;

    static boolean literalLoopback(SocketAddress addr) {
        return addr instanceof InetSocketAddress inet && inet.getPort() == 25565
            && inet.getAddress() != null && inet.getAddress().getHostAddress().equals("127.0.0.1");
    }

    static boolean approvedTcpHost(Minecraft client) {
        var main = client.getConnection();
        return main != null && client.getSingleplayerServer() == null
            && main.getServerData() != null && LOOPBACK_ENDPOINT.equals(main.getServerData().ip)
            && literalLoopback(main.getConnection().getRemoteAddress())
            && LOOPBACK_HOST.equals(main.getLocalGameProfile().name())
            && LOOPBACK_HOST.equals(client.getUser().getName());
    }

    static Worker open(Minecraft client) {
        var main = client.getConnection();
        if (main == null || client.player == null || client.level == null)
            throw new IllegalStateException("join a supported world first");
        var integrated = client.getSingleplayerServer();
        boolean tcp = !main.getConnection().isMemoryConnection();
        if (tcp ? !approvedTcpHost(client) : integrated == null || integrated.isPublished())
            throw new IllegalStateException("only private integrated worlds or offline SchismD1 at literal " + LOOPBACK_ENDPOINT);
        String name = tcp ? LOOPBACK_WORKER : NAME;
        if (main.getOnlinePlayers().stream().anyMatch(p -> name.equalsIgnoreCase(p.getProfile().name())))
            throw new IllegalStateException("worker name already connected");
        var worker = new Worker(main.getConnection(), client.level.registryAccess(), tcp, name, client.player.getId());
        try {
            worker.link.initiateServerboundPlayConnection(tcp ? "127.0.0.1" : "local", tcp ? 25565 : 0,
                worker.listener(ClientLoginPacketListener.class));
            var id = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
            worker.link.send(new ServerboundHelloPacket(name, id));
            return worker;
        } catch (RuntimeException error) {
            worker.close("startup failed");
            throw error;
        }
    }

    private Worker(Connection owner, RegistryAccess registries, boolean tcp, String name, int hostEntity) {
        this.owner = owner;
        this.registries = registries;
        this.tcp = tcp;
        this.name = name;
        this.hostEntity = hostEntity;
        terrain = new Terrain(registries);
        Arrays.fill(inventory, ItemStack.EMPTY);
        if (tcp) {
            // A separate normal vanilla TCP connection, no secrets or shared channel.
            link = Connection.connectToServer(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 25565),
                net.minecraft.server.network.EventLoopGroupHolder.remote(false), null);
        } else {
            link = Connection.connectToLocalServer(owner.getRemoteAddress());
        }
    }

    /** Each listener implements only the packet callbacks, leaving protocol defaults intact.
     * Ignore rendering, sounds, menus and other packets outside this narrow movement client.
     */
    private <L extends PacketListener> L listener(Class<L> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
            if (method.isDefault()) return InvocationHandler.invokeDefault(self, method, args);
            if (args != null && args.length == 1 && args[0] instanceof Packet<?> packet) {
                if (packet instanceof ClientboundLoginCompressionPacket p && tcp) {
                    // The next frame may already be compressed: switch before the decoder advances.
                    link.setupCompression(p.getCompressionThreshold(), false);
                    compressionThreshold = p.getCompressionThreshold();
                } else if (packet instanceof ClientboundHelloPacket && tcp) {
                    // Never respond with authentication material, and let the owner tick close safely.
                    failure = "online authentication required; offline worker refuses";
                } else if (!inbox.offer(packet)) failure = "inbound packet budget exceeded";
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
            case ClientboundLoginFinishedPacket p -> {
                if (!name.equals(p.gameProfile().name())) {
                    failure = "unexpected profile from server";
                    return;
                }
                link.setupInboundProtocol(ConfigurationProtocols.CLIENTBOUND, listener(ClientConfigurationPacketListener.class));
                link.send(ServerboundLoginAcknowledgedPacket.INSTANCE);
                link.setupOutboundProtocol(ConfigurationProtocols.SERVERBOUND);
                link.send(new ServerboundClientInformationPacket(ClientInformation.createDefault()));
            }
            case ClientboundSelectKnownPacks p -> link.send(new ServerboundSelectKnownPacks(tcp
                ? p.knownPacks().stream().filter(net.minecraft.server.packs.repository.KnownPack::isVanilla).toList()
                : p.knownPacks()));
            case ClientboundResourcePackPushPacket p -> {
                link.send(new ServerboundResourcePackPacket(p.id(), ServerboundResourcePackPacket.Action.DECLINED));
                if (p.required()) failure = "required resource pack unsupported for the headless worker";
            }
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
                if (tcp && p.onlineMode()) {
                    failure = "online-mode server is not supported";
                    return;
                }
                entityId = p.playerId();
                terrain.reset(p.commonPlayerSpawnInfo());
                dimension = p.commonPlayerSpawnInfo().dimension();
                creative = p.commonPlayerSpawnInfo().gameType() == GameType.CREATIVE;
                playing = true;
                PlanD.LOG.info("PLAN D login: {} entity={} separateLink={} transport={} compression={}", name, entityId, link != owner, tcp ? "tcp" : "memory", compressionThreshold);
            }
            case ClientboundRespawnPacket p -> {
                terrain.reset(p.commonPlayerSpawnInfo());
                dimension = p.commonPlayerSpawnInfo().dimension();
                creative = p.commonPlayerSpawnInfo().gameType() == GameType.CREATIVE;
                positioned = loaded = onGround = false;
                releaseControls();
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
            case ClientboundAddEntityPacket p -> {
                if (p.getId() == hostEntity) seenHost(new Vec3(p.getX(), p.getY(), p.getZ()));
            }
            case ClientboundMoveEntityPacket p -> {
                if (hostMonitored && p.hasPosition() && ((MoveEntityId) p).schismEntityId() == hostEntity)
                    seenHost(p.getPositionDelta().decode(hostMonitor).endPosition());
            }
            case ClientboundEntityPositionSyncPacket p -> {
                if (p.id() == hostEntity) seenHost(p.position().endPosition());
            }
            case ClientboundTeleportEntityPacket p -> {
                if (hostMonitored && p.id() == hostEntity) {
                    var current = new PositionMoveRotation(hostMonitor.getBase(), Vec3.ZERO, 0, 0);
                    seenHost(PositionMoveRotation.calculateAbsolute(current, p.change(), p.relatives()).position());
                }
            }
            case ClientboundRemoveEntitiesPacket p -> {
                if (p.entityIds().contains(hostEntity)) hostMonitored = false;
            }
            case ClientboundLevelChunkWithLightPacket p -> terrain.load(p);
            case ClientboundForgetLevelChunkPacket p -> terrain.forget(p.pos());
            case ClientboundBlockUpdatePacket p -> terrain.update(p.getPos(), p.getBlockState());
            case ClientboundSectionBlocksUpdatePacket p -> p.runUpdates(terrain::update);
            case ClientboundChunkBatchFinishedPacket ignored -> link.send(new ServerboundChunkBatchReceivedPacket(4f));
            case ClientboundSetEntityMotionPacket p -> { if (p.id() == entityId) velocity = p.movement(); }
            case ClientboundContainerSetContentPacket p -> {
                if (p.containerId() == 0) for (int i = 9; i < Math.min(p.items().size(), 45); i++)
                    inventory[menuToInventory(i)] = p.items().get(i).copy();
            }
            case ClientboundContainerSetSlotPacket p -> {
                int i = p.getSlot();
                if (p.getContainerId() == 0 && i >= 9 && i < 45)
                    inventory[menuToInventory(i)] = p.getItem().copy();
            }
            case ClientboundSetPlayerInventoryPacket p -> {
                if (p.slot() >= 0 && p.slot() < 36) inventory[p.slot()] = p.contents().copy();
            }
            case ClientboundSetHeldSlotPacket p -> {
                if (p.slot() >= 0 && p.slot() < 9) slot = p.slot();
            }
            case ClientboundSetHealthPacket p -> {
                food = p.getFood();
                health = p.getHealth();
                if (health <= 0) failure = "worker died";
            }
            default -> { }
        }
    }

    String tick(Minecraft client) {
        var server = client.getSingleplayerServer();
        if (client.getConnection() == null || client.getConnection().getConnection() != owner
                || (tcp ? !approvedTcpHost(client) : server == null || server.isPublished())) return "host world closed or changed";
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
            if (positioned) {
                boolean controlled = Control.active() && client.gui.screen() == null;
                move(client, controlled);
                mine(controlled && client.options.keyAttack.isDown());
            }
            link.send(ServerboundClientTickEndPacket.INSTANCE);
        }
        return failure;
    }

    void order(PlanD.Heading direction, int ticks) {
        if (direction != null && !loaded) throw new IllegalStateException("not ready for movement");
        heading = direction;
        remaining = ticks;
    }

    private void move(Minecraft mc, boolean controlled) {
        double x = position.x, y = position.y, z = position.z;
        var body = new AABB(x - .3, y, z - .3, x + .3, y + 1.8, z + .3);
        var opt = mc.options;
        var control = controlled
            ? new Input(opt.keyUp.isDown(), opt.keyDown.isDown(), opt.keyLeft.isDown(), opt.keyRight.isDown(),
                opt.keyJump.isDown(), opt.keyShift.isDown(), opt.keySprint.isDown())
            : Input.EMPTY;
        if (!control.equals(sentInput)) {
            sentInput = control;
            link.send(new ServerboundPlayerInputPacket(control));
        }
        double forward = (control.forward() ? 1 : 0) - (control.backward() ? 1 : 0);
        double sideways = (control.left() ? 1 : 0) - (control.right() ? 1 : 0);
        Vec3 intended = new Vec3(sideways, 0, forward).normalize().yRot(-yaw * Mth.DEG_TO_RAD);
        double speed = control.shift() ? .062 : control.sprint() ? .26 : .19;
        if (!onGround) speed *= .75;
        if (control.jump() && !jumpWasDown && onGround) velocity = velocity.with(Direction.Axis.Y, .42);
        jumpWasDown = control.jump();
        double dx = velocity.x + intended.x * speed + (remaining > 0 ? heading.dx * .12 : 0);
        double dy = onGround && velocity.y == 0 ? -.0784 : velocity.y;
        double dz = velocity.z + intended.z * speed + (remaining > 0 ? heading.dz * .12 : 0);
        // This viewport only projects entities inside the host's streamed area.
        if (controlled && mc.player != null && new Vec3(x + dx, mc.player.getY(), z + dz)
                .distanceToSqr(mc.player.position()) > (tcp ? 56 * 56 : 32 * 32)) dx = dz = 0;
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
        velocity = new Vec3(wall ? 0 : velocity.x * drag, dy == ry ? Math.max(-3.92, (dy - .08) * .98) : 0, wall ? 0 : velocity.z * drag);
        if (remaining > 0 && --remaining == 0) heading = null;
        steps++;
        link.send(new ServerboundMovePlayerPacket.PosRot(position.x, position.y, position.z, yaw, pitch, onGround, wall));
    }

    private static int menuToInventory(int i) { return i >= 36 ? i - 36 : i; }

    void turn(double dx, double dy) {
        yaw = Mth.wrapDegrees(yaw + (float) dx * .15f);
        pitch = Mth.clamp(pitch + (float) dy * .15f, -90f, 90f);
    }

    void orientProjection(Entity e) {
        e.setYRot(yaw); e.setXRot(pitch);
        e.yRotO = yaw; e.xRotO = pitch;
    }

    void selectSlot(int index) {
        if (index == slot || !loaded) return;
        abortBreak();
        slot = index;
        link.send(new ServerboundSetCarriedItemPacket(index));
    }

    void releaseControls() {
        if (link.isConnected() && loaded) {
            abortBreak();
            if (!sentInput.equals(Input.EMPTY)) link.send(new ServerboundPlayerInputPacket(Input.EMPTY));
        }
        sentInput = Input.EMPTY;
        jumpWasDown = false;
        breaking = null;
        breakProgress = 0;
    }

    private void action(ServerboundPlayerActionPacket.Action action, BlockPos pos, Direction face) {
        link.send(new ServerboundPlayerActionPacket(action, pos, face, ++actionSequence));
    }

    private void abortBreak() {
        if (breaking == null) return;
        action(ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK, breaking, breakFace);
        breaking = null;
        breakProgress = 0;
    }

    private void mine(boolean held) {
        if (!loaded || !held) {
            if (breaking != null) abortBreak();
            attackDelay = 0;
            return;
        }
        if (attackDelay > 0) { attackDelay--; return; }
        BlockHitResult hit = targetHit();
        if (hit.getType() != HitResult.Type.BLOCK) { abortBreak(); return; }
        BlockPos pos = hit.getBlockPos();
        var state = terrain.getBlockState(pos);
        float hardness = state.getDestroySpeed(terrain, pos);
        if (hardness < 0 || state.isAir()) { abortBreak(); return; }
        if (!pos.equals(breaking)) {
            abortBreak();
            action(ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, pos, hit.getDirection());
            if (creative || hardness == 0) { attackDelay = 5; return; }
            breaking = pos.immutable();
            breakFace = hit.getDirection();
        }
        ItemStack tool = inventory[slot];
        boolean proper = !state.requiresCorrectToolForDrops() || tool.isCorrectToolForDrops(state);
        breakProgress += tool.getDestroySpeed(state) / hardness / (proper ? 30 : 100) / (onGround ? 1 : 5);
        if (breakProgress >= 1) {
            action(ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, breaking, breakFace);
            breaking = null;
            breakProgress = 0;
            attackDelay = 5;
        }
    }

    private BlockHitResult targetHit() {
        Vec3 eye = position.add(0, 1.62, 0);
        return terrain.clip(new ClipContext(eye, eye.add(Vec3.directionFromRotation(pitch, yaw).scale(4.5)),
            ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, CollisionContext.empty()));
    }

    BlockPos targetBlock() {
        BlockHitResult hit = targetHit();
        return hit.getType() == HitResult.Type.BLOCK ? hit.getBlockPos() : null;
    }

    private void seenHost(Vec3 pos) {
        hostMonitor.setBase(pos);
        hostMonitored = true;
        hostUpdates++;
    }

    Vec3 hostServerPosition() { return hostMonitored ? hostMonitor.getBase() : null; }
    long hostUpdates() { return hostUpdates; }
    ResourceKey<Level> dimension() { return dimension; }
    Terrain terrain() { return terrain; }
    void aim(float y, float x) {
        yaw = Mth.wrapDegrees(y);
        pitch = Mth.clamp(x, -90f, 90f);
    }

    String name() { return name; }
    int compressionThreshold() { return compressionThreshold; }
    int entityId() { return entityId; }
    int selectedSlot() { return slot; }
    ItemStack item(int index) { return inventory[index]; }
    float health() { return health; }
    int food() { return food; }
    float progress() { return Math.min(1, breakProgress); }
    boolean ready() { return loaded && failure == null; }
    boolean grounded() { return onGround; }
    int steps() { return steps; }
    Vec3 position() { return position; }
    String status() {
        return String.format(Locale.ROOT, "%s %s (%.2f, %.2f, %.2f) ground=%s hp=%.1f chunks=%d ticks=%d task=%s/%d",
            name, loaded ? "live" : playing ? "loading terrain" : "connecting",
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
