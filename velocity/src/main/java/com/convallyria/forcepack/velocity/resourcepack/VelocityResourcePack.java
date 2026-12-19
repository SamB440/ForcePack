package com.convallyria.forcepack.velocity.resourcepack;

import com.convallyria.forcepack.api.resourcepack.ResourcePack;
import com.convallyria.forcepack.api.resourcepack.ResourcePackVersion;
import com.convallyria.forcepack.velocity.ForcePackVelocity;
import com.convallyria.forcepack.velocity.config.VelocityConfig;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.player.ResourcePackInfo;
import net.kyori.adventure.text.Component;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class VelocityResourcePack extends ResourcePack {

    private final ForcePackVelocity velocityPlugin;
    private final String server;
    private final @Nullable String group;

    public VelocityResourcePack(final ForcePackVelocity plugin, final String server, String url, String hash, int size, @Nullable String group, @Nullable ResourcePackVersion version) {
        super(plugin, server, url, hash, size, version);
        this.velocityPlugin = plugin;
        this.server = server;
        this.group = group;
    }

    public @Nullable String getGroup() {
        return group;
    }

    @Override
    public void setResourcePack(UUID uuid) {
        final int delay = velocityPlugin.getConfig().getInt("delay-pack-sending-by");
        if (delay > 0) {
            velocityPlugin.getScheduler().executeDelayed(() -> sendNow(uuid), delay);
        } else {
            sendNow(uuid);
        }
    }

    /**
     * Sends this pack immediately, ignoring {@code delay-pack-sending-by}.
     * <p>
     * Use this when sending several packs in sequence: the client stacks packs in the order it receives them,
     * so each pack must not be put on its own scheduler task (Velocity runs tasks concurrently on a thread pool).
     *
     * @return whether the pack was sent; false if the player is offline or the global pack excludes their server
     */
    public boolean sendNow(UUID uuid) {
        final Player player = velocityPlugin.getServer().getPlayer(uuid).orElse(null);
        if (player == null) return false;

        ResourcePackInfo.Builder infoBuilder = velocityPlugin.getServer()
                .createResourcePackBuilder(getURL())
                .setHash(getHashSum())
                .setId(this.uuid)
                .setShouldForce(velocityPlugin.getConfig().getBoolean("use-new-force-pack-screen", true));

        final VelocityConfig serverConfig;
        if (server.contains(ForcePackVelocity.GLOBAL_SERVER_NAME)) {
            serverConfig = velocityPlugin.getConfig().getConfig("global-pack");
            final List<String> excluded = serverConfig.getStringList("exclude");
            final Optional<ServerConnection> currentServer = player.getCurrentServer()
                    .or(() -> velocityPlugin.getPackHandler().getConfigurationPhaseServer(player));
            if (currentServer.isPresent()) {
                if (excluded.contains(currentServer.get().getServerInfo().getName())) return false;
            } else {
                velocityPlugin.log("Unable to check global resource pack exclusion list as player is not in a server!?");
            }
        } else {
            if (group != null) {
                serverConfig = velocityPlugin.getConfig().getConfig("groups").getConfig(group);
            } else {
                serverConfig = velocityPlugin.getConfig().getConfig("servers").getConfig(server);
            }
        }

        if (serverConfig != null) {
            final String promptText = serverConfig.getConfig("resourcepack").getString("prompt");
            if (promptText != null) {
                final Component promptComponent = velocityPlugin.getMiniMessage().deserialize(promptText);
                infoBuilder = infoBuilder.setPrompt(promptComponent);
            }
        }

        final ResourcePackInfo built = infoBuilder.build();
        player.sendResourcePackOffer(built);
        if (group != null) {
            velocityPlugin.log("Sending resource pack %s to %s", group, player.getUsername());
        } else {
            velocityPlugin.log("Sending resource pack to %s", player.getUsername());
        }
        return true;
    }
}
