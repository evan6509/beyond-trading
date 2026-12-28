package com.beyondtrading.server;

import org.bukkit.Server;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;

class Tasks {
    final Plugin plugin;

    Tasks(Plugin plugin) {
        this.plugin = plugin;
    }

    static Tasks create(Plugin plugin) {
        try {
            Server.class.getMethod("isOwnedByCurrentRegion", Entity.class);
        } catch (NoSuchMethodException spigot) {
            return new Tasks(plugin);
        }
        try {
            return Class.forName(Tasks.class.getPackageName() + ".RegionTasks").asSubclass(Tasks.class)
                    .getDeclaredConstructor(Plugin.class).newInstance(plugin);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot initialize entity scheduling", e);
        }
    }

    boolean owns(Entity entity) {
        return true; // Spigot events, commands and synchronous scheduler
    }

    // Can be submitted by a model worker. Retirement handlers only touch plugin state.
    final void player(Player player, Runnable run, Runnable retired) {
        if (!plugin.isEnabled()) {
            retired.run();
            return;
        }
        try {
            enqueue(player, () -> {
                if (plugin.isEnabled() && owns(player) && player.isOnline()) run.run();
                else retired.run();
            }, retired);
        } catch (IllegalPluginAccessException disabled) {
            retired.run();
        }
    }

    void enqueue(Player player, Runnable run, Runnable retired) {
        plugin.getServer().getScheduler().runTask(plugin, run);
    }
}
