package com.convallyria.forcepack.velocity.handler;

import com.convallyria.forcepack.api.permission.Permissions;
import com.convallyria.forcepack.api.player.ForcePackPlayer;
import com.convallyria.forcepack.api.resourcepack.ResourcePack;
import com.convallyria.forcepack.api.utils.ClientVersion;
import com.convallyria.forcepack.api.utils.GeyserUtil;
import com.convallyria.forcepack.velocity.ForcePackVelocity;
import com.convallyria.forcepack.velocity.config.VelocityConfig;
import com.convallyria.forcepack.velocity.player.ForcePackVelocityPlayer;
import com.convallyria.forcepack.velocity.resourcepack.VelocityResourcePack;
import com.velocitypowered.api.event.EventTask;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.player.ResourcePackInfo;
import com.velocitypowered.api.proxy.server.ServerInfo;
import com.velocitypowered.api.scheduler.ScheduledTask;
import com.velocitypowered.api.scheduler.Scheduler;
import net.kyori.adventure.resource.ResourcePackStatus;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class PackHandler {

    public static final MinecraftChannelIdentifier FORCEPACK_STATUS_IDENTIFIER = MinecraftChannelIdentifier.create("forcepack", "status");

    private final ForcePackVelocity plugin;
    private final Map<UUID, ForcePackPlayer> waiting;
    private final Map<UUID, Set<PendingResourcePackSend>> pendingTasks;
    /**
     * For each player, the IDs of the packs we have pushed to them, in the order we pushed them (oldest first).
     * <p>
     * The client stacks server packs in the order it receives them, with a re-pushed pack moving to the top, so this is the
     * order of the client's pack stack. Velocity only exposes the applied packs as an unordered collection, so we have to
     * track it ourselves. Packs in here aren't necessarily applied (they may have failed or been declined); check that separately.
     */
    private final Map<UUID, List<UUID>> sentOrder;

    private final Map<UUID, CompletableFuture<Void>> configurationPhaseCompletions;
    private final Map<UUID, ServerConnection> configurationPhaseServers;
    private final Set<UUID> configurationPhaseHandled;

    public PackHandler(final ForcePackVelocity plugin) {
        this.plugin = plugin;
        this.waiting = new ConcurrentHashMap<>();
        this.pendingTasks = new ConcurrentHashMap<>();
        this.sentOrder = new ConcurrentHashMap<>();
        this.configurationPhaseCompletions = new ConcurrentHashMap<>();
        this.configurationPhaseServers = new ConcurrentHashMap<>();
        this.configurationPhaseHandled = ConcurrentHashMap.newKeySet();
        plugin.getServer().getEventManager().register(plugin, DisconnectEvent.class, this::onDisconnect);
    }

    public EventTask handleConfigurationPhase(final Player player, final ServerConnection server) {
        final UUID uuid = player.getUniqueId();
        configurationPhaseHandled.add(uuid);

        if (plugin.temporaryExemptedPlayers.remove(uuid)) {
            plugin.log("Ignoring player " + player.getUsername() + " as they have a one-off exemption.");
            return null;
        }

        configurationPhaseServers.put(uuid, server);
        setPack(player, server);

        if (!isWaiting(player)) {
            // No pack needs to be applied, allow the configuration phase to continue immediately.
            configurationPhaseServers.remove(uuid);
            return null;
        }

        final CompletableFuture<Void> future = new CompletableFuture<>();
        configurationPhaseCompletions.put(uuid, future);
        plugin.log("Holding configuration phase for %s until their resource pack(s) are resolved.", player.getUsername());
        return EventTask.resumeWhenComplete(future);
    }

    public boolean takeConfigurationPhaseHandled(final Player player) {
        return configurationPhaseHandled.remove(player.getUniqueId());
    }

    public Optional<ServerConnection> getConfigurationPhaseServer(final Player player) {
        return Optional.ofNullable(configurationPhaseServers.get(player.getUniqueId()));
    }

    private void completeConfigurationPhase(final UUID uuid) {
        configurationPhaseServers.remove(uuid);
        final CompletableFuture<Void> future = configurationPhaseCompletions.remove(uuid);
        if (future != null) {
            future.complete(null);
        }
    }

    private void discardConfigurationPhase(final UUID uuid) {
        configurationPhaseServers.remove(uuid);
        configurationPhaseCompletions.remove(uuid);
    }

    public void processWaitingResourcePack(Player player, UUID packId) {
        final UUID playerId = player.getUniqueId();
        // If the player is on a version older than 1.20.3, they can only have one resource pack.
        if (player.getProtocolVersion().getProtocol() < ProtocolVersion.MINECRAFT_1_20_3.getProtocol()) {
            removeFromWaiting(player, true);
            return;
        }

        final ForcePackPlayer newPlayer = waiting.computeIfPresent(playerId, (a, forcePackPlayer) -> {
            forcePackPlayer.getWaitingPacks().removeIf(pack -> pack.getUUID().equals(packId));
            return forcePackPlayer;
        });

        if (newPlayer == null || newPlayer.getWaitingPacks().isEmpty()) {
            removeFromWaiting(player, true);
        }
    }

    public boolean isWaiting(Player player) {
        return waiting.containsKey(player.getUniqueId());
    }

    public boolean isWaitingFor(Player player, @Nullable UUID packId) {
        if (!isWaiting(player)) return false;

        // If the player is on a version older than 1.20.3, they can only have one resource pack.
        if (player.getProtocolVersion().getProtocol() < ProtocolVersion.MINECRAFT_1_20_3.getProtocol() || packId == null) {
            return true;
        }

        final ForcePackPlayer forcePackPlayer = waiting.get(player.getUniqueId());
        final Set<ResourcePack> waitingPacks = forcePackPlayer.getWaitingPacks();
        return waitingPacks.stream().anyMatch(pack -> pack.getUUID().equals(packId));
    }

    private void onDisconnect(DisconnectEvent event) {
        removeFromWaiting(event.getPlayer(), false);
        final Set<PendingResourcePackSend> pending = pendingTasks.remove(event.getPlayer().getUniqueId());
        if (pending != null) {
            pending.forEach(send -> send.getTask().cancel());
        }
        sentOrder.remove(event.getPlayer().getUniqueId());
        configurationPhaseHandled.remove(event.getPlayer().getUniqueId());
    }

    private void recordSent(Player player, UUID packId) {
        sentOrder.compute(player.getUniqueId(), (u, order) -> {
            final List<UUID> updated = order == null ? new ArrayList<>() : new ArrayList<>(order);
            updated.remove(packId); // A re-pushed pack moves to the top of the client's stack
            updated.add(packId);
            return List.copyOf(updated);
        });
    }

    private void recordRemoved(Player player, UUID packId) {
        sentOrder.computeIfPresent(player.getUniqueId(), (u, order) -> {
            final List<UUID> updated = new ArrayList<>(order);
            updated.remove(packId);
            return updated.isEmpty() ? null : List.copyOf(updated);
        });
    }

    /**
     * Counts how many of {@code wanted} (in send order, bottom of the stack first), from the start, the client already has
     * applied in exactly that order at the bottom of its server pack stack. Those packs can stay where they are; every pack
     * after them has to be (re)sent, in order, so that it ends up above them.
     * <p>
     * Velocity's applied packs are unordered, so the client's stack order comes from {@link #sentOrder}. An applied pack
     * we have no record of sending is treated as out of place.
     */
    private int countPacksInPlace(Player player, List<ResourcePack> wanted) {
        final Collection<ResourcePackInfo> applied = player.getAppliedResourcePacks();
        if (player.getProtocolVersion().getProtocol() < ProtocolVersion.MINECRAFT_1_20_3.getProtocol()) {
            // Only one pack can be applied, so there is no order to keep
            int count = 0;
            while (count < wanted.size() && isApplied(applied, wanted.get(count))) count++;
            return count;
        }

        final Map<UUID, ResourcePack> wantedById = new HashMap<>();
        for (ResourcePack pack : wanted) {
            wantedById.put(pack.getUUID(), pack);
        }

        // The wanted packs the client has applied, from the bottom of its stack up
        final List<UUID> clientStack = new ArrayList<>();
        for (UUID id : sentOrder.getOrDefault(player.getUniqueId(), List.of())) {
            final ResourcePack pack = wantedById.get(id);
            if (pack != null && isApplied(applied, pack)) {
                clientStack.add(id);
            }
        }

        int count = 0;
        while (count < wanted.size() && count < clientStack.size() && clientStack.get(count).equals(wanted.get(count).getUUID())) {
            count++;
        }
        return count;
    }

    private static boolean isApplied(Collection<ResourcePackInfo> applied, ResourcePack pack) {
        for (ResourcePackInfo info : applied) {
            if (Arrays.equals(info.getHash(), pack.getHashSum())) return true;
        }
        return false;
    }

    private static boolean isApplied(Collection<ResourcePackInfo> applied, List<ResourcePack> anyOf) {
        for (ResourcePack pack : anyOf) {
            if (isApplied(applied, pack)) return true;
        }
        return false;
    }

    private void removeFromWaiting(Player player, boolean resumeConfigurationPhase) {
        waiting.remove(player.getUniqueId());
        if (resumeConfigurationPhase) {
            completeConfigurationPhase(player.getUniqueId());
        } else {
            discardConfigurationPhase(player.getUniqueId());
        }
    }

    private void addToWaiting(Player player, @NonNull ResourcePack pack) {
        waiting.compute(player.getUniqueId(), (a, existing) -> {
            ForcePackPlayer newPlayer = existing != null ? existing : new ForcePackVelocityPlayer(plugin, player.getUniqueId());
            newPlayer.getWaitingPacks().add(pack);
            return newPlayer;
        });
    }

    public void setPack(final Player player, final ServerConnection server) {
        // The player connected to a new server
        // Therefore, any pending resource pack sends from the last server should be cancelled
        final Set<PendingResourcePackSend> pending = pendingTasks.remove(player.getUniqueId());
        if (pending != null) {
            for (PendingResourcePackSend pendingResourcePackSend : pending) {
                pendingResourcePackSend.getTask().cancel();
                for (ResourcePack resourcePack : pendingResourcePackSend.getResourcePacks()) {
                    processWaitingResourcePack(player, resourcePack.getUUID());
                    plugin.log("Cancelled a pending resource pack send due to server switch for " + player.getUsername() + ", " + resourcePack);
                }
            }
        }

        boolean geyser = plugin.getConfig().getBoolean("geyser") && GeyserUtil.isBedrockPlayer(player.getUniqueId());
        boolean canBypass = player.hasPermission(Permissions.BYPASS) && plugin.getConfig().getBoolean("bypass-permission");
        plugin.log(player.getUsername() + "'s exemptions: geyser, " + geyser + ". permission, " + canBypass + ".");
        if (canBypass || geyser) {
            // Player is exempt from resource packs
            return;
        }

        // Find whether the config contains this server
        final ServerInfo serverInfo = server.getServerInfo();
        final ProtocolVersion protocolVersion = player.getProtocolVersion();
        final int protocol = protocolVersion.getProtocol();
        plugin.getPacksByServerAndVersion(serverInfo.getName(), protocolVersion).ifPresentOrElse(resourcePacks -> {
            final boolean forceApply = protocol != ProtocolVersion.MINECRAFT_1_20_2.getProtocol() && plugin.getConfig().getBoolean("force-constant-download", false);
            if (protocol >= ProtocolVersion.MINECRAFT_1_20_3.getProtocol()) {
                // Get all packs the player has applied and remove any not on this server!
                player.getAppliedResourcePacks().stream().filter(pack -> forceApply || resourcePacks.stream().noneMatch(pack2 -> pack2.getUUID().equals(pack.getId()))).forEach(toRemove -> {
                    plugin.log("Removing resource pack %s from %s", toRemove.getId(), player.getUsername());
                    player.removeResourcePacks(toRemove.getId());
                    recordRemoved(player, toRemove.getId());
                });
            }

            final int maxSize = ClientVersion.getMaxSizeForVersion(protocol);
            final boolean forceSend = plugin.getConfig().getBoolean("force-invalid-size", false);

            // The packs this server should have, in configured order
            final List<ResourcePack> configured = resourcePacks.stream().filter(pack -> {
                if (!forceSend && pack.getSize() > maxSize) {
                    plugin.log(String.format("Not sending pack %s to %s because of excessive size for version %d (%dMB, %dMB).", pack.getUUID().toString(), player.getUsername(), protocol, pack.getSize(), maxSize));
                    return false;
                }

                return true;
            }).toList();

            // The first configured pack goes at the top of the player's resource pack list. The client puts the last pack
            // it receives on top, so the packs are sent in reverse: wanted is in send order, bottom of the stack first.
            final List<ResourcePack> wanted = new ArrayList<>(configured);
            Collections.reverse(wanted);

            if (player.getAppliedResourcePacks().isEmpty()) {
                plugin.log("Player %s doesn't have any applied resource packs!", player.getUsername());
            }

            // Packs already applied in the right order at the bottom of the client's stack can stay. Everything after the
            // first missing or out-of-place pack is (re)sent in order, otherwise newly sent packs would end up above packs
            // that belong above them (e.g. moving from a server with [A] to one with [A, B] would put B on top of A).
            final int inPlace = forceApply ? 0 : countPacksInPlace(player, wanted); // force = all packs are sent
            for (ResourcePack pack : wanted.subList(0, inPlace)) {
                plugin.log("Not applying already applied pack '" + pack.getUUID().toString() + "' to player " + player.getUsername() + ".");
                server.sendPluginMessage(FORCEPACK_STATUS_IDENTIFIER, (pack.getUUID().toString() + ";SUCCESSFULLY_LOADED;true").getBytes(StandardCharsets.UTF_8));
                plugin.log("Sent player '%s' plugin message downstream to '%s' for status '%s'", player.getUsername(), serverInfo.getName(), ResourcePackStatus.SUCCESSFULLY_LOADED.name());
            }

            final List<ResourcePack> toApply = wanted.subList(inPlace, wanted.size());
            if (!toApply.isEmpty()) {
                this.runSetPackTask(player, toApply, protocol);
            }
        }, () -> {
            // 1.20.3+ allows us to simply clear all their applied resource packs!
            if (protocol >= ProtocolVersion.MINECRAFT_1_20_3.getProtocol()) {
                player.clearResourcePacks();
                sentOrder.remove(player.getUniqueId());
                plugin.log("Removing all resource packs from %s", player.getUsername());
                return;
            }

            final ResourcePackInfo appliedResourcePack = player.getAppliedResourcePack();
            // This server doesn't have a pack set - send unload pack if enabled and if they already have one
            if (appliedResourcePack == null && protocol != ProtocolVersion.MINECRAFT_1_20_2.getProtocol()) {
                plugin.log("%s doesn't have a resource pack applied, not sending unload.", player.getUsername());
                return;
            }

            final VelocityConfig unloadPack = plugin.getConfig().getConfig("unload-pack");
            final boolean enableUnload = unloadPack.getBoolean("enable");
            if (!enableUnload) {
                plugin.log("Unload pack is disabled, not sending for server %s, user %s.", serverInfo.getName(), player.getUsername());
                return;
            }

            final List<String> excluded = unloadPack.getStringList("exclude");
            if (excluded.contains(serverInfo.getName())) return;

            plugin.getPacksByServerAndVersion(ForcePackVelocity.EMPTY_SERVER_NAME, player.getProtocolVersion()).ifPresent(packs -> {
                // This can only return 1 pack since at this point the player is <= 1.20.2
                for (ResourcePack empty : packs) {
                    // If their current applied resource pack is the unloaded one, don't send it again
                    // Checking URL rather than hash should be fine... it's simpler and should be unique.
                    if (appliedResourcePack == null || appliedResourcePack.getUrl().equals(empty.getURL())) return;

                    empty.setResourcePack(player.getUniqueId());
                }
            });
        });
    }

    /**
     * Sends all {@code resourcePacks} to the player in list order, from a single scheduled task.
     * <p>
     * The client stacks server packs in the order it receives them (the last one received ends up on top).
     * Velocity's scheduler runs each task on its own thread from a pool, so scheduling one task per pack
     * makes the send order, and therefore the pack order on the client, a race between threads.
     */
    private void runSetPackTask(Player player, List<ResourcePack> resourcePacks, int protocol) {
        // There is a bug in velocity when connecting to another server, where the prompt screen
        // will be forcefully closed by the server if we don't delay it for a second.
        // delay-pack-sending-by is applied here, once for the whole batch, rather than per pack in
        // VelocityResourcePack#setResourcePack, so that it can't reorder the packs either.
        final long extraDelayMs = Math.max(0, plugin.getConfig().getInt("delay-pack-sending-by")) * 50L;
        // Prevent escaping out for clients on <= 1.12 by re-sending the pack until it is applied
        final boolean repeat = plugin.getConfig().getBoolean("update-gui", true) && protocol <= 340;
        AtomicReference<ScheduledTask> task = new AtomicReference<>();
        AtomicReference<PendingResourcePackSend> pendingSend = new AtomicReference<>();
        final Scheduler.TaskBuilder builder = plugin.getServer().getScheduler().buildTask(plugin, () -> {
            // Stop re-sending once the pack has been applied. Only for the repeating task: on 1.20.3+ the batch can
            // deliberately contain applied packs that are being re-sent to put them back in order.
            if (repeat && isApplied(player.getAppliedResourcePacks(), resourcePacks)) {
                if (task.get() != null) task.get().cancel();
            }

            final Set<PendingResourcePackSend> pendingSends = pendingTasks.get(player.getUniqueId());
            if (pendingSends == null) {
                // Player disconnected or switched server, the send was cancelled while this task was already queued
                if (task.get() != null) task.get().cancel();
                return;
            }

            pendingSends.remove(pendingSend.get());
            if (protocol >= ProtocolVersion.MINECRAFT_1_20_3.getProtocol()) {
                // Some of these packs may already be on the client, just in the wrong place in its stack, or still be
                // pending from a previous server. Remove them first so that they are pushed again now, in order, and land
                // on top. Velocity would otherwise refuse an applied pack, or hold a pending one back until the client
                // answers the earlier push. Removing a pack the client doesn't have does nothing. The client keeps
                // downloaded packs cached by hash, so a re-sent pack isn't downloaded again.
                for (ResourcePack resourcePack : resourcePacks) {
                    player.removeResourcePacks(resourcePack.getUUID());
                }
            }

            for (ResourcePack resourcePack : resourcePacks) {
                plugin.log("Applying resource pack " + resourcePack.getUUID().toString() + " to " + player.getUsername() + ".");
                try {
                    if (((VelocityResourcePack) resourcePack).sendNow(player.getUniqueId())) {
                        recordSent(player, resourcePack.getUUID());
                    }
                } catch (IllegalStateException e) {
                    // Velocity throws if a pack with this hash is already applied. On 1.20.3+ the packs were removed
                    // above, so this is mostly the <= 1.12 repeating send after the pack was applied. Either way, don't
                    // let it stop the remaining packs being sent.
                    plugin.log("Not sending resource pack %s to %s: %s", resourcePack.getUUID().toString(), player.getUsername(), e.getMessage());
                }
            }
        }).delay(1000L + extraDelayMs, TimeUnit.MILLISECONDS);

        if (repeat) {
            final long speed = plugin.getConfig().getLong("update-gui-speed", 1000);
            builder.repeat(speed, TimeUnit.MILLISECONDS);
        }

        for (ResourcePack resourcePack : resourcePacks) {
            addToWaiting(player, resourcePack);
        }

        final ScheduledTask scheduledTask = builder.schedule();
        final PendingResourcePackSend pendingResourcePackSend = new PendingResourcePackSend(scheduledTask, resourcePacks);
        pendingSend.set(pendingResourcePackSend);
        pendingTasks.compute(player.getUniqueId(), (u, pending) -> {
            if (pending == null) {
                pending = ConcurrentHashMap.newKeySet(4);
            }

            pending.add(pendingResourcePackSend);
            return pending;
        });
        task.set(scheduledTask);
        plugin.log("Added pending resource pack(s) to " + player.getUsername() + ": " + resourcePacks);
    }

    private static class PendingResourcePackSend {

        private final ScheduledTask task;
        private final List<ResourcePack> resourcePacks;

        public PendingResourcePackSend(ScheduledTask task, List<ResourcePack> resourcePacks) {
            this.task = task;
            this.resourcePacks = resourcePacks;
        }

        public ScheduledTask getTask() {
            return task;
        }

        public List<ResourcePack> getResourcePacks() {
            return resourcePacks;
        }
    }

    public Optional<ForcePackPlayer> getForcePackPlayer(Player player) {
        return Optional.ofNullable(waiting.get(player.getUniqueId()));
    }
}
