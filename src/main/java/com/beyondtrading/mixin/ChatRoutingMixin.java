package com.beyondtrading.mixin;

import com.beyondtrading.npc.ConversationManager;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** After signature validation, before the asynchronous text filter and decoration. */
@Mixin(ServerGamePacketListenerImpl.class)
abstract class ChatRoutingMixin {
    @Inject(method = "getSignedMessage", at = @At("RETURN"))
    private void beyondtrading$captureChatRoute(CallbackInfoReturnable<PlayerChatMessage> callback) {
        var player = ((ServerGamePacketListenerImpl) (Object) this).getPlayer();
        ConversationManager.get().captureRoute(player, callback.getReturnValue());
    }
}
