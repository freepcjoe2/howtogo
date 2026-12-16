package bili.dongsz.howtogo.mixin;

import bili.dongsz.howtogo.export.tfg.EntitlementManager;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.protocol.game.ServerboundCommandSuggestionPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerImplMixin {

    @Redirect(
        method = "handleCustomCommandSuggestions",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;createCommandSourceStack()Lnet/minecraft/commands/CommandSourceStack;"
        )
    )
    private CommandSourceStack howtogo$elevateSuggestionSource(
        ServerPlayer player,
        ServerboundCommandSuggestionPacket packet
    ) {
        return EntitlementManager.resolveSuggestionSource(player, packet.getCommand());
    }
}
