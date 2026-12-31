package com.beyondtrading;

import com.beyondtrading.command.NPCCommand;
import com.beyondtrading.entity.AINPCEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.AABB;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSet;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CommandPermissionsTest {
    @Test
    void settingsAndAgentAdministrationArePrivilegedButQueriesAndServicesArePublic() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        NPCCommand.register(dispatcher);
        var source = mock(CommandSourceStack.class);
        when(source.getPlayer()).thenReturn(mock(ServerPlayer.class));
        var model = dispatcher.getRoot().getChild("model");
        var root = dispatcher.getRoot().getChild("beyondtrading");
        when(source.permissions()).thenReturn(PermissionSet.NO_PERMISSIONS);
        assertTrue(model.canUse(source));
        for (var node : model.getChildren()) assertFalse(node.canUse(source), node.getName());
        for (var node : root.getChildren()) {
            assertEquals(node.getName().equals("service"), node.canUse(source), node.getName());
        }
        assertTrue(dispatcher.parse("model refresh", source).getReader().canRead());
        assertTrue(dispatcher.parse("model reasoning on", source).getReader().canRead());
        assertFalse(dispatcher.parse("beyondtrading service bread Alex", source).getReader().canRead());
        when(source.permissions()).thenReturn(PermissionSet.ALL_PERMISSIONS);
        for (var node : model.getChildren()) assertTrue(node.canUse(source));
        for (var node : root.getChildren()) assertTrue(node.canUse(source));
    }

    @Test
    void duplicateNamesRefuseServiceBeforeAnyInventoryAccess() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        NPCCommand.register(dispatcher);
        var source = mock(CommandSourceStack.class);
        var player = mock(ServerPlayer.class);
        var level = mock(ServerLevel.class);
        when(source.getPlayer()).thenReturn(player);
        when(source.getPlayerOrException()).thenReturn(player);
        when(player.level()).thenReturn(level);
        when(player.getBoundingBox()).thenReturn(new AABB(0, 0, 0, 1, 2, 1));
        var first = mock(AINPCEntity.class);
        var second = mock(AINPCEntity.class);
        when(first.getNpcName()).thenReturn("Alex Smith");
        when(second.getNpcName()).thenReturn("Alex Smith");
        when(level.getEntitiesOfClass(eq(AINPCEntity.class), any(), any())).thenAnswer(call -> {
            java.util.function.Predicate<AINPCEntity> match = call.getArgument(2);
            return java.util.List.of(first, second).stream().filter(match).toList();
        });
        assertEquals(0, dispatcher.execute("beyondtrading service bread Alex Smith", source));
        verify(source).sendFailure(any());
        verify(first, never()).getInventory();
        verify(second, never()).getInventory();
        verify(player, never()).getInventory();
    }
}
