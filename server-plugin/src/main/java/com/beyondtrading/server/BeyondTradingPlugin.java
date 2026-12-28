package com.beyondtrading.server;

import java.util.List;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

public final class BeyondTradingPlugin extends JavaPlugin {
    private Conversations conversations;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        if (!getConfig().getBoolean("enabled", false)) return;
        try {
            var model = LocalModel.create(getConfig().getString("backend", "auto"),
                    getConfig().getString("api-key", ""), getConfig().getString("model", ""));
            conversations = new Conversations(Tasks.create(this), model);
            getServer().getPluginManager().registerEvents(conversations, this);
        } catch (IllegalArgumentException invalid) {
            getLogger().warning("Check backend and api-key in config.yml. Local chat is disabled.");
        }
    }

    @Override
    public void onDisable() {
        if (conversations != null) conversations.close();
        conversations = null;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (conversations == null) sender.sendMessage("Beyond Trading is disabled in config.yml.");
        else if (sender instanceof Player player) conversations.dispatch(player, command.getName(), args);
        else sender.sendMessage("Use this command in game.");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return List.of(); // do not suggest player names for model prompts
    }
}
