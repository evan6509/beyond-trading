package com.beyondtrading.server;

import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

final class RegionTasks extends Tasks {
    RegionTasks(Plugin plugin) {
        super(plugin);
    }

    @Override
    boolean owns(Entity entity) {
        return plugin.getServer().isOwnedByCurrentRegion(entity);
    }

    @Override
    void enqueue(Player player, Runnable run, Runnable retired) {
        // The entity scheduler follows teleports. A rejected submission gets no callback.
        if (!player.getScheduler().execute(plugin, run, retired, 1L)) retired.run();
    }
}
