package com.convallyria.forcepack.paper.command;

import com.convallyria.forcepack.api.permission.Permissions;
import com.convallyria.forcepack.api.resourcepack.ResourcePack;
import com.convallyria.forcepack.api.utils.GeyserUtil;
import com.convallyria.forcepack.paper.ForcePackPaper;
import com.convallyria.forcepack.paper.event.ForcePackReloadEvent;
import com.convallyria.forcepack.paper.resourcepack.PaperResourcePack;
import com.convallyria.forcepack.paper.translation.Translations;
import com.convallyria.forcepack.paper.util.ProtocolUtil;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerResourcePackRemove;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.incendo.cloud.annotations.Argument;
import org.incendo.cloud.annotations.Command;
import org.incendo.cloud.annotations.CommandDescription;
import org.incendo.cloud.annotations.Default;
import org.incendo.cloud.annotations.Permission;

import java.util.Set;
import java.util.UUID;

public class ForcePackCommand {

    private final ForcePackPaper plugin;

    public ForcePackCommand(final ForcePackPaper plugin) {
        this.plugin = plugin;
    }

    @CommandDescription("Default ForcePack command")
    @Command("forcepack")
    public void onDefault(CommandSender sender) {
        sender.sendMessage(ChatColor.GREEN + "ForcePack by SamB440. Type /forcepack help for help.");
    }

    @CommandDescription("Reloads the plugin config along with the resource pack")
    @Permission(Permissions.RELOAD)
    @Command("forcepack reload [send]")
    public void onReload(CommandSender sender,
                         @Argument(value = "send", description = "Whether to send the updated resource pack to players") @Default("true") boolean send) {
        sender.sendMessage(ChatColor.GREEN + "Reloading...");
        plugin.reloadConfig();
        plugin.reload();
        PacketEvents.getAPI().getSettings().debug(plugin.debug());
        Bukkit.getPluginManager().callEvent(new ForcePackReloadEvent());
        if (!plugin.velocityMode && send) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (plugin.isWaiting(player.getUniqueId())) continue;
                boolean geyser = plugin.getConfig().getBoolean("Server.geyser") && GeyserUtil.isBedrockPlayer(player.getUniqueId());
                boolean canBypass = player.hasPermission(Permissions.BYPASS) && plugin.getConfig().getBoolean("Server.bypass-permission");
                plugin.log(player.getName() + "'s exemptions: geyser, " + geyser + ". permission, " + canBypass + ".");
                if (geyser || canBypass) continue;

                Translations.RELOADING.send(player);

                final Set<ResourcePack> resourcePacks = plugin.getPacksForVersion(player.getUniqueId());
                plugin.addToWaiting(player.getUniqueId(), resourcePacks);
                if (ProtocolUtil.getProtocolVersion(player.getUniqueId()) >= 765) { // 1.20.3+
                    ProtocolUtil.sendPacketBypassingVia(player.getUniqueId(), new WrapperPlayServerResourcePackRemove((UUID) null));
                }
                PaperResourcePack.sendInOrder(plugin, player.getUniqueId(), resourcePacks);
            }
        }

        sender.sendMessage(ChatColor.GREEN + "Done!");
    }
}
