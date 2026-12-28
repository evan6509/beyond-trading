package com.beyondtrading.server;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.threadedregions.EntityScheduler.EntitySchedulerTickList;
import io.papermc.paper.threadedregions.scheduler.FoliaEntityScheduler;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.Server;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FoliaSchedulerTest {
    @Test void callbackFollowsPlayerButCannotReadVillagerLeftBehind() throws Exception {
        var craft = new CraftEntity();
        var first = new EntitySchedulerTickList();
        var second = new EntitySchedulerTickList();
        var plugin = mock(Plugin.class);
        var server = mock(Server.class);
        var player = mock(Player.class);
        var villager = mock(Villager.class);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getServer()).thenReturn(server);
        when(player.getScheduler()).thenReturn(new FoliaEntityScheduler(craft));
        when(server.isOwnedByCurrentRegion(player)).thenAnswer(c -> TickThread.isTickThreadFor(craft.getHandleRaw()));
        when(player.isOnline()).thenAnswer(c -> {
            TickThread.ensureTickThread(craft.getHandleRaw(), "Player read on wrong thread");
            return true;
        });
        var tasks = Tasks.create(plugin);
        assertInstanceOf(RegionTasks.class, tasks);
        var delivered = new AtomicInteger();
        var retired = new AtomicInteger();
        Runnable run = () -> {
            assertTrue(tasks.owns(player));
            assertFalse(tasks.owns(villager));
            delivered.incrementAndGet();
        };
        try (var a = Executors.newSingleThreadExecutor(); var b = Executors.newSingleThreadExecutor()) {
            a.submit(() -> {
                craft.getHandleRaw().owner = Thread.currentThread();
                craft.taskScheduler.registerTo(first);
            }).get();
            tasks.player(player, run, retired::incrementAndGet);
            assertEquals(1, first.getAllSchedulers().length);
            assertThrows(IllegalStateException.class, craft.taskScheduler::executeTick);
            b.submit(() -> {
                craft.getHandleRaw().owner = Thread.currentThread();
                craft.taskScheduler.registerTo(second);
                for (var task : second.getAllSchedulers()) task.executeTick();
            }).get();
            assertEquals(0, first.getAllSchedulers().length);
            assertEquals(1, delivered.get());
            tasks.player(player, run, retired::incrementAndGet);
            b.submit(() -> {
                craft.getHandleRaw().owner = null;
                craft.taskScheduler.retire();
            }).get();
            assertEquals(1, retired.get());
            tasks.player(player, run, retired::incrementAndGet);
            assertEquals(2, retired.get());
            assertEquals(1, delivered.get());
            verify(player, times(1)).isOnline();
            verify(server, never()).getScheduler();
        }
    }
}
