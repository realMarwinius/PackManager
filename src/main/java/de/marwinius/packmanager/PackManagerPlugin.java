package de.marwinius.packmanager;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Merges the resource packs of all plugins (and your own) into one pack and sends that to the players. */
public final class PackManagerPlugin extends JavaPlugin implements Listener {

    private PackService service;
    private boolean serverLoaded;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        service = new PackService(this);
        service.enable();
        getServer().getPluginManager().registerEvents(this, this);
        PacksCommand command = new PacksCommand(this, service);
        getCommand("packs").setExecutor(command);
        getCommand("packs").setTabCompleter(command);
    }

    @Override
    public void onDisable() {
        if (service != null) service.disable();
    }

    /** All plugins are loaded now, so all their packs can be found. */
    @EventHandler
    public void onServerLoad(ServerLoadEvent e) {
        serverLoaded = true;
        service.rebuildSoon("server start", 0);
    }

    @EventHandler
    public void onPluginEnable(PluginEnableEvent e) {
        if (serverLoaded && e.getPlugin() != this) service.rebuildSoon(e.getPlugin().getName() + " was loaded", 2);
    }

    @EventHandler
    public void onPluginDisable(PluginDisableEvent e) {
        if (serverLoaded && e.getPlugin() != this && !getServer().isStopping()) {
            service.rebuildSoon(e.getPlugin().getName() + " was unloaded", 2);
        }
    }

    /** First of all plugins, so no pack of another plugin slips through. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent e) {
        service.join(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        service.quit(e.getPlayer());
    }
}
