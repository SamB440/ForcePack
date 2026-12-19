package com.convallyria.forcepack.sponge.resourcepack;

import com.convallyria.forcepack.api.resourcepack.ResourcePack;
import com.convallyria.forcepack.api.resourcepack.ResourcePackVersion;
import com.convallyria.forcepack.sponge.ForcePackSponge;
import com.convallyria.forcepack.sponge.util.ProtocolUtil;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerResourcePackSend;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.spongepowered.api.Sponge;
import org.spongepowered.api.entity.living.player.server.ServerPlayer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public final class SpongeResourcePack extends ResourcePack {

    private final ForcePackSponge spongePlugin;

    public SpongeResourcePack(final ForcePackSponge plugin, String url, String hash, int size, @Nullable ResourcePackVersion packVersion) {
        this(plugin, "Sponge", url, hash, size, packVersion);
    }

    public SpongeResourcePack(final ForcePackSponge plugin, String server, String url, String hash, int size, @Nullable ResourcePackVersion packVersion) {
        super(plugin, server, url, hash, size, packVersion);
        this.spongePlugin = plugin;
    }

    @Override
    public void setResourcePack(UUID uuid) {
        sendInOrder(spongePlugin, uuid, List.of(this));
    }

    /**
     * Sends {@code packs}, given in configured order, so that the first ends up at the top of the player's resource pack
     * list and the last at the bottom, applying {@code delay-pack-sending-by} once for the whole batch.
     * <p>
     * The client stacks server packs in the order it receives them (the last one received ends up on top), so the packs are
     * sent last to first, one after another from a single task. Scheduling a task per pack would leave the order up to how
     * the scheduler orders tasks due on the same tick, which isn't guaranteed.
     */
    public static void sendInOrder(ForcePackSponge plugin, UUID uuid, Collection<ResourcePack> packs) {
        if (packs.isEmpty()) return;

        final List<ResourcePack> sendOrder = new ArrayList<>(packs);
        Collections.reverse(sendOrder);
        final Runnable send = () -> {
            for (ResourcePack pack : sendOrder) {
                if (pack instanceof SpongeResourcePack) {
                    ((SpongeResourcePack) pack).sendNow(uuid);
                } else {
                    pack.setResourcePack(uuid);
                }
            }
        };

        final int delay = plugin.getConfig().node("delay-pack-sending-by").getInt(0);
        if (delay > 0) {
            plugin.getScheduler().executeDelayed(send, delay);
        } else {
            send.run();
        }
    }

    /**
     * Sends this pack immediately, ignoring {@code delay-pack-sending-by}.
     */
    public void sendNow(UUID uuid) {
        final ServerPlayer player = Sponge.server().player(uuid).orElse(null);
        if (player == null) return; // Either the player disconnected or this is an NPC

        spongePlugin.getForcePackPlayer(uuid).ifPresent(forcePackPlayer -> {
            forcePackPlayer.getChecks().forEach(check -> check.sendPack(this));
        });

        WrapperPlayServerResourcePackSend send = new WrapperPlayServerResourcePackSend(getUUID(), url, getHash(),
                spongePlugin.getConfig().node("use-new-force-pack-screen").getBoolean(true),
                Component.join(JoinConfiguration.newlines(), Component.translatable("forcepack.prompt_text")));

        ProtocolUtil.sendPacketBypassingVia(uuid, send);
    }
}
