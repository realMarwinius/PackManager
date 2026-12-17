package de.marwinius.packmanager;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** /packs [list|reload|send] */
final class PacksCommand implements TabExecutor {

    private static final MiniMessage MM = MiniMessage.miniMessage();

    private final PackManagerPlugin plugin;
    private final PackService service;

    PacksCommand(PackManagerPlugin plugin, PackService service) {
        this.plugin = plugin;
        this.service = service;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        switch (args.length == 0 ? "list" : args[0].toLowerCase(Locale.ROOT)) {
            case "list" -> list(sender);
            case "reload" -> {
                tell(sender, "<gray>Rebuilding the pack...");
                service.reload(() -> {
                    if (sender instanceof Player p) p.getScheduler().run(plugin, t -> list(sender), null);
                    else list(sender);
                });
            }
            case "send" -> send(sender, args);
            default -> tell(sender, "<gray>/packs <white>list</white> | <white>reload</white> | <white>send [player|all]</white>");
        }
        return true;
    }

    private void list(CommandSender sender) {
        PackService.Build b = service.build();
        if (b == null) {
            tell(sender, "<gray>The pack is still being built.");
            return;
        }
        if (b.sha1() == null) {
            tell(sender, "<gray>No packs found. Put zips into <white>plugins/PackManager/packs</white>.");
            return;
        }
        tell(sender, "<gray>" + b.parts().size() + " packs merged: <white>" + b.files() + "</white> files, <white>"
                + size(b.bytes()) + "</white>. Top pack wins.");
        tell(sender, service.address() == null ? "<gray>Nobody has downloaded it yet." : "<gray>Download works from <white>" + service.address());
        for (PackService.Part p : b.parts()) {
            sender.sendMessage(MM.deserialize("<dark_gray>- <aqua><name></aqua> <gray><files> files",
                            Placeholder.unparsed("name", p.name()), Placeholder.unparsed("files", String.valueOf(p.files())))
                    .hoverEvent(HoverEvent.showText(Component.text(p.origin()))));
        }
        for (String name : b.disabled()) {
            sender.sendMessage(MM.deserialize("<dark_gray>- <name> (disabled)", Placeholder.unparsed("name", name)));
        }
        if (!b.conflicts().isEmpty()) {
            tell(sender, "<yellow>" + b.conflicts().size() + " files exist in more than one pack, details are in the console.");
        }
    }

    private void send(CommandSender sender, String[] args) {
        if (args.length > 1 && args[1].equalsIgnoreCase("all")) {
            int n = 0;
            for (Player p : Bukkit.getOnlinePlayers()) if (service.send(p)) n++;
            tell(sender, "<gray>Sent the pack to <white>" + n + "</white> players.");
            return;
        }
        Player target = args.length > 1 ? Bukkit.getPlayerExact(args[1]) : sender instanceof Player p ? p : null;
        if (target == null) {
            tell(sender, "<red>Player not found.");
        } else if (service.send(target)) {
            tell(sender, "<gray>Sent the pack to <white>" + target.getName() + "</white>.");
        } else {
            tell(sender, "<red>There is no pack to send to " + target.getName() + ".");
        }
    }

    private static String size(long bytes) {
        return bytes < 1024 * 1024 ? bytes / 1024 + " KB" : String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
    }

    private static void tell(CommandSender to, String message) {
        to.sendMessage(MM.deserialize("<#00c1ff><bold>PACKS</bold></#00c1ff> <dark_gray>|</dark_gray> " + message));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) out.addAll(List.of("list", "reload", "send"));
        if (args.length == 2 && args[0].equalsIgnoreCase("send")) {
            out.add("all");
            Bukkit.getOnlinePlayers().forEach(p -> out.add(p.getName()));
        }
        String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(s -> !s.toLowerCase(Locale.ROOT).startsWith(typed));
        return out;
    }
}
