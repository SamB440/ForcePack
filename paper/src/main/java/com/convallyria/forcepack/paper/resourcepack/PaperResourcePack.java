package com.convallyria.forcepack.paper.resourcepack;

import com.convallyria.forcepack.api.resourcepack.ResourcePack;
import com.convallyria.forcepack.api.resourcepack.ResourcePackVersion;
import com.convallyria.forcepack.paper.ForcePackPaper;
import com.convallyria.forcepack.paper.translation.Translations;
import com.convallyria.forcepack.paper.util.ProtocolUtil;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerResourcePackSend;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public final class PaperResourcePack extends ResourcePack {

    private final ForcePackPaper paperPlugin;

    public PaperResourcePack(final ForcePackPaper plugin, String url, String hash, int size, @Nullable ResourcePackVersion packVersion) {
        this(plugin, Bukkit.getServer().getName(), url, hash, size, packVersion);
    }

    public PaperResourcePack(final ForcePackPaper plugin, String server, String url, String hash, int size, @Nullable ResourcePackVersion packVersion) {
        super(plugin, server, url, hash, size, packVersion);
        this.paperPlugin = plugin;
    }

    @Override
    public void setResourcePack(UUID uuid) {
        sendInOrder(paperPlugin, uuid, List.of(this));
    }

    /**
     * Sends {@code packs}, given in configured order, so that the first ends up at the top of the player's resource pack
     * list and the last at the bottom, applying {@code delay-pack-sending-by} once for the whole batch.
     * <p>
     * The client stacks server packs in the order it receives them (the last one received ends up on top), so the packs are
     * sent last to first, one after another from a single task. Scheduling a task per pack would leave the order up to how
     * the scheduler orders tasks due on the same tick, which neither Bukkit (ties broken on {@code System.nanoTime()}) nor
     * Folia guarantees.
     */
    public static void sendInOrder(ForcePackPaper plugin, UUID uuid, Collection<ResourcePack> packs) {
        if (packs.isEmpty()) return;

        final List<ResourcePack> sendOrder = new ArrayList<>(packs);
        Collections.reverse(sendOrder);
        final Runnable send = () -> {
            for (ResourcePack pack : sendOrder) {
                if (pack instanceof PaperResourcePack) {
                    ((PaperResourcePack) pack).sendNow(uuid);
                } else {
                    pack.setResourcePack(uuid);
                }
            }
        };

        final int delay = plugin.getConfig().getInt("delay-pack-sending-by", 0);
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
        final Player player = Bukkit.getPlayer(uuid);
        if (player == null) return; // Either the player disconnected or this is an NPC

        paperPlugin.getForcePackPlayer(uuid).ifPresent(forcePackPlayer -> {
            forcePackPlayer.getChecks().forEach(check -> check.sendPack(this));
        });

        WrapperPlayServerResourcePackSend send = new WrapperPlayServerResourcePackSend(getUUID(), url, getHash(),
                paperPlugin.getConfig().getBoolean("use-new-force-pack-screen", true),
                Component.join(JoinConfiguration.newlines(), Translations.PROMPT_TEXT.get()));

        ProtocolUtil.sendPacketBypassingVia(uuid, send);
    }
}
