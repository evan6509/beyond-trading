package com.beyondtrading.server;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.UnsafeValues;
import org.bukkit.command.CommandSender;
import org.bukkit.event.Listener;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPluginLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SpigotLoaderTest {
    @Test void defaultOffAndOptInLifecycle(@TempDir Path directory) throws Exception {
        var server = mock(Server.class);
        var manager = mock(PluginManager.class);
        var unsafe = mock(UnsafeValues.class);
        when(server.getLogger()).thenReturn(Logger.getAnonymousLogger());
        when(server.getPluginManager()).thenReturn(manager);
        when(server.getUnsafe()).thenReturn(unsafe);
        when(unsafe.processClass(any(), anyString(), any())).thenAnswer(call -> call.getArgument(2));
        Bukkit.setServer(server);
        var jar = Files.copy(Path.of(System.getProperty("pluginJar")), directory.resolve("BeyondTrading.jar"));
        var loader = new JavaPluginLoader(server);
        var plugin = loader.loadPlugin(jar.toFile());
        assertNotSame(getClass().getClassLoader(), plugin.getClass().getClassLoader());
        loader.enablePlugin(plugin);
        assertTrue(plugin.isEnabled());
        assertTrue(Files.exists(plugin.getDataFolder().toPath().resolve("config.yml")));
        verify(manager, never()).registerEvents(any(), any());
        var sender = mock(CommandSender.class);
        plugin.onCommand(sender, null, "bt", new String[]{"on"});
        verify(sender).sendMessage(contains("disabled"));
        loader.disablePlugin(plugin);
        plugin.getConfig().set("enabled", true);
        plugin.saveConfig();
        plugin = loader.loadPlugin(jar.toFile());
        loader.enablePlugin(plugin);
        verify(manager).registerEvents(any(Listener.class), eq(plugin));
        loader.disablePlugin(plugin);
        assertFalse(plugin.isEnabled());
    }
}
