package com.convallyria.forcepack.sponge.listener;

import com.convallyria.forcepack.api.check.SpoofCheck;
import com.convallyria.forcepack.api.player.ForcePackPlayer;
import com.convallyria.forcepack.api.resourcepack.ResourcePack;
import com.convallyria.forcepack.api.schedule.PlatformScheduler;
import com.convallyria.forcepack.api.utils.ClientVersion;
import com.convallyria.forcepack.sponge.ForcePackSponge;
import com.convallyria.forcepack.sponge.event.ForcePackReloadEvent;
import com.convallyria.forcepack.sponge.event.MultiVersionResourcePackStatusEvent;
import com.convallyria.forcepack.sponge.player.ForcePackSpongePlayer;
import com.convallyria.forcepack.sponge.resourcepack.SpongeResourcePack;
import com.convallyria.forcepack.sponge.util.ProtocolUtil;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackStatus;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.api.Sponge;
import org.spongepowered.api.command.exception.CommandException;
import org.spongepowered.api.entity.living.player.server.ServerPlayer;
import org.spongepowered.api.event.Cause;
import org.spongepowered.api.event.EventContext;
import org.spongepowered.api.event.Listener;
import org.spongepowered.api.event.entity.living.player.ResourcePackStatusEvent;
import org.spongepowered.api.event.network.ServerSideConnectionEvent;
import org.spongepowered.api.network.ServerSideConnection;
import org.spongepowered.api.profile.GameProfile;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.serialize.SerializationException;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

public class ResourcePackListener {

    private final ForcePackSponge plugin;

    private final Map<UUID, Long> sentAccept = new ConcurrentHashMap<>();

    public ResourcePackListener(final ForcePackSponge plugin) {
        this.plugin = plugin;
    }

    @Listener
    public void onStatus(MultiVersionResourcePackStatusEvent event) {
        final GameProfile player = event.getProfile();

        final ForcePackSpongePlayer forcePackPlayer = plugin.getForcePackPlayer(player.uniqueId()).orElse(null);
        if (forcePackPlayer == null) {
            // Player isn't valid - wasn't added at auth
            return;
        }

        final UUID packId = event.getID();

        if (plugin.temporaryExemptedPlayers.remove(player.uniqueId())) {
            plugin.log("Ignoring player " + player.name() + " as they have a one-off exemption.");
            return;
        }

        final ResourcePackStatus status = event.getStatus();
        plugin.log(player.name() + " sent status: " + status);

        final boolean velocityMode = getConfig().node("velocity-mode").getBoolean();
        if (!velocityMode && tryValidateHacks(player, event, status)) return;

        // If we did not set this resource pack, ignore
        if (!event.isProxy() && !plugin.isWaitingFor(player.uniqueId(), packId)) {
            plugin.log("Ignoring resource pack " + packId + " because it wasn't set by ForcePack.");
            return;
        } else if (event.isProxy()) {
            plugin.log("Resource pack with id " + packId + " sent by proxy. Removal state: " + event.isProxyRemove());
        }

        // Only remove from waiting if they actually loaded the resource pack, rather than any status
        // Declined/failed is valid and should be allowed, server owner decides whether they get kicked
        if (status != ResourcePackStatus.ACCEPTED && status != ResourcePackStatus.DOWNLOADED) {
            if (event.isProxy()) {
                if (event.isProxyRemove()) {
                    plugin.removeFromWaiting(player.uniqueId());
                }
            } else {
                plugin.processWaitingResourcePack(player.uniqueId(), packId);
            }
        }

        try {
            for (String cmd : getConfig().node("Server", "Actions", status.name(), "Commands").getList(String.class, new ArrayList<>())) {
                ensureMainThread(() -> {
                    try {
                        Sponge.server().commandManager().process(cmd.replace("[player]", player.name().orElseThrow()));
                    } catch (CommandException e) {
                        throw new RuntimeException(e);
                    }
                });
            }
        } catch (SerializationException e) {
            throw new RuntimeException(e);
        }

        // Don't execute kicks - handled by proxy
        if (velocityMode) {
            ensureMainThread(() -> this.callSpongeEvent(event));
            return;
        }

        final boolean kick = getConfig().node("Server", "Actions", status.name(), "kick").getBoolean();

        switch (status) {
            case ACCEPTED: {
                sentAccept.put(player.uniqueId(), System.currentTimeMillis());
                break;
            }

            case DECLINED: {
                if (kick) {
                    event.getConnection().close(Component.translatable("forcepack.declined"));
                } else {
                    ensureMainThread(() -> {
                        Sponge.server().player(player.uuid()).ifPresent(playerObject -> {
                            playerObject.sendMessage(Component.translatable("forcepack.declined"));
                        });
                    });
                }

                sentAccept.remove(player.uniqueId());
                break;
            }

            case DISCARDED:
            case INVALID_URL:
            case FAILED_RELOAD:
            case FAILED_DOWNLOAD: {
                if (kick) {
                    event.getConnection().close(Component.translatable("forcepack.download_failed"));
                } else {
                    ensureMainThread(() -> {
                        Sponge.server().player(player.uuid()).ifPresent(playerObject -> {
                            playerObject.sendMessage(Component.translatable("forcepack.download_failed"));
                        });
                    });
                }

                sentAccept.remove(player.uniqueId());
                break;
            }

            case SUCCESSFULLY_LOADED: {
                if (kick) {
                    event.getConnection().close(Component.translatable("forcepack.accepted"));
                } else {
                    ensureMainThread(() -> {
                        Sponge.server().player(player.uuid()).ifPresent(playerObject -> {
                            playerObject.sendMessage(Component.translatable("forcepack.accepted"));
                            boolean sendTitle = plugin.getConfig().node("send-loading-title").getBoolean();
                            if (sendTitle) playerObject.clearTitle();
                        });
                    });
                }
                break;
            }
        }
    }

    private boolean tryValidateHacks(GameProfile player, MultiVersionResourcePackStatusEvent event, ResourcePackStatus status) {
        final boolean tryPrevent = getConfig().node("try-to-stop-fake-accept-hacks").getBoolean(true);
        if (!tryPrevent) return false;

        final ForcePackPlayer forcePackPlayer = plugin.getForcePackPlayer(player.uniqueId()).orElse(null);
        if (forcePackPlayer == null) {
            plugin.log("Not checking " + player.name() + " because they are not in waiting.");
            return false;
        }

        boolean hasFailed = false;
        for (SpoofCheck check : forcePackPlayer.getChecks()) {
            final SpoofCheck.CheckStatus checkStatus = check.receiveStatus(status.name(), plugin::log);
            hasFailed = checkStatus == SpoofCheck.CheckStatus.FAILED;
            if (checkStatus == SpoofCheck.CheckStatus.CANCEL) {
                plugin.log("Cancelling status " + status + " as a check requested it.");
                event.setCancelled(true);
                return true;
            }
        }

        if (hasFailed) {
            plugin.log("Kicking player " + player.name() + " because they failed a check.");
            event.getConnection().close(Component.translatable("forcepack.download_failed"));
        }

        return hasFailed;
    }

    private void callSpongeEvent(MultiVersionResourcePackStatusEvent event) {
        // Velocity doesn't correctly pass things to the backend server
        // Call sponge event manually for other plugins to handle status events
        final Optional<ServerPlayer> player = Sponge.server().player(event.getProfile().uuid());

        // Can the ID be null? I'm not sure, let's just pass a random ID to avoid errors if this happens.
        // I doubt another plugin is using it anyway.
        Sponge.eventManager().post(new ResourcePackStatusEvent() {
            @Override
            public ServerSideConnection connection() {
                return event.getConnection();
            }

            @Override
            public GameProfile profile() {
                return event.getProfile();
            }

            @Override
            public Optional<ServerPlayer> player() {
                return player;
            }

            @Override
            public ResourcePackInfo pack() {
                return new ResourcePackInfo() {
                    @Override
                    public @NotNull UUID id() {
                        return event.getID() == null ? UUID.randomUUID() : event.getID();
                    }

                    @Override
                    public @NotNull URI uri() {
                        return URI.create("forcepack://proxy");
                    }

                    @Override
                    public @NotNull String hash() {
                        return "forcepack-proxy";
                    }
                };
            }

            @Override
            public ResourcePackStatus status() {
                return event.getStatus();
            }

            @Override
            public Cause cause() {
                return Cause.of(EventContext.empty(), plugin);
            }
        });
    }

    @Listener
    public void onAuth(ServerSideConnectionEvent.Auth event) {
        final GameProfile profile = event.profile();

        if (ForcePackSpongePlayer.profileIsValid(plugin, profile)) {
            final ForcePackSpongePlayer player = plugin.addToWaiting(profile.uniqueId(), Set.of());
            player.setConnection(event.connection());
        }
    }

    @Listener
    public void onConfig(ServerSideConnectionEvent.Configuration event) {
        final GameProfile profile = event.profile();
        final ForcePackSpongePlayer player = plugin.getForcePackPlayer(profile.uniqueId()).orElse(null);
        if (player == null) {
            // Player isn't valid - wasn't added at auth
            return;
        }

        // Track connection so we can close it during config phase
        player.setConnection(event.connection());
    }

    @Listener
    public void onPlayerJoin(ServerSideConnectionEvent.Join event) {
        final ServerPlayer player = event.player();

        final ForcePackSpongePlayer forcePackPlayer = plugin.getForcePackPlayer(player.uniqueId()).orElse(null);
        if (forcePackPlayer == null) {
            // Player isn't valid - wasn't added at auth
            return;
        }

        forcePackPlayer.setConnection(event.connection());

        final boolean velocityMode = getConfig().node("velocity-mode").getBoolean();
        if (velocityMode) {
            // Nothing to do on our end, wait for proxy.
            return;
        }

        final Set<ResourcePack> packs = plugin.getPacksForVersion(player.uniqueId());
        if (packs.isEmpty()) {
            plugin.log("Warning: Packs for player " + player.name() + " are empty.");
            // Nothing to do
            plugin.removeFromWaiting(player.uniqueId());
            return;
        }

        // Send resource packs.
        // TODO: Support configuration phase for Sponge-only setup.
        final int version = ProtocolUtil.getProtocolVersion(player.uniqueId());
        final int maxSize = ClientVersion.getMaxSizeForVersion(version);
        final boolean forceSend = getConfig().node("Server", "force-invalid-size").getBoolean();
        final List<ResourcePack> toSend = new ArrayList<>(packs.size());
        for (ResourcePack pack : packs) {
            plugin.log("Sending pack " + pack.getUUID() + " to player " + player.name());
            if (!forceSend && pack.getSize() > maxSize) {
                if (plugin.debug()) plugin.getLogger().info("Not sending pack to {} because of excessive size for version {} ({}MB, {}MB).", player.name(), version, pack.getSize(), maxSize);
                continue;
            }

            toSend.add(pack);
        }

        if (toSend.isEmpty()) {
            // Nothing to wait for, they were added at auth
            plugin.removeFromWaiting(player.uniqueId());
            return;
        }

        // Track what we are sending, otherwise the player's responses are ignored and they are never removed from waiting
        plugin.addToWaiting(player.uniqueId(), Set.copyOf(toSend));

        // One task for all packs, so the first configured pack ends up on top (see SpongeResourcePack#sendInOrder)
        plugin.getScheduler().executeOnMain(() -> this.runSetPackTask(player, toSend, version));
    }

    @Listener
    public void onReload(ForcePackReloadEvent event) {
        for (ServerPlayer onlinePlayer : Sponge.server().onlinePlayers()) {
            if (plugin.isWaiting(onlinePlayer.uniqueId())) continue;
            sentAccept.remove(onlinePlayer.uniqueId());
        }
    }

    private void runSetPackTask(ServerPlayer player, List<ResourcePack> packs, int version) {
        final UUID uuid = player.uniqueId();
        AtomicReference<PlatformScheduler.ForcePackTask> task = new AtomicReference<>();
        Runnable packTask = () -> {
            if (plugin.isWaiting(uuid)) {
                plugin.log("Sent resource pack(s) to player");
                SpongeResourcePack.sendInOrder(plugin, uuid, packs);
            }

            boolean sendTitle = plugin.getConfig().node("send-loading-title").getBoolean();
            if (sendTitle && sentAccept.containsKey(uuid)) {
                player.showTitle(Title.title(
                        Component.translatable("forcepack.download_start_title"),
                        Component.translatable("forcepack.download_start_subtitle"),
                        Title.Times.times(Duration.ZERO, Duration.ofMillis(30 * 50), Duration.ofMillis(10 * 50))));
            }

            final PlatformScheduler.ForcePackTask acquired = task.get();
            if (acquired != null && !plugin.isWaiting(uuid) && !sentAccept.containsKey(uuid)) {
                acquired.cancel();
            }
        };

        if (getConfig().node("Server", "Update GUI").getBoolean() && version <= 340) { // 340 is 1.12
            task.set(plugin.getScheduler().executeRepeating(packTask, 0L, getConfig().node("Server", "Update GUI Speed").getInt(20)));
        } else {
            packTask.run();
        }
    }

    @Listener
    public void onQuit(ServerSideConnectionEvent.Disconnect event) {
        event.profile().ifPresent(profile -> {
            plugin.removeFromWaiting(profile.uniqueId());
            sentAccept.remove(profile.uniqueId());
        });
    }

    private void ensureMainThread(Runnable runnable) {
        plugin.getScheduler().executeOnMain(runnable);
    }

    private ConfigurationNode getConfig() {
        return plugin.getConfig();
    }
}
