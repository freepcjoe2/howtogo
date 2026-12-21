package bili.dongsz.howtogo.mixin;

import bili.dongsz.howtogo.export.tfg.TfgOnlineBridge;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PlayerList.class)
public abstract class PlayerListMixin {

    @Inject(
        method = "broadcastChatMessage(Lnet/minecraft/network/chat/PlayerChatMessage;Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/network/chat/ChatType$Bound;)V",
        at = @At("TAIL")
    )
    private void howtogo$onBroadcastCommandChat(
        PlayerChatMessage message,
        CommandSourceStack source,
        ChatType.Bound boundChatType,
        CallbackInfo ci
    ) {
        TfgOnlineBridge.onBroadcastCommandChat(message, source, boundChatType);
    }
}
