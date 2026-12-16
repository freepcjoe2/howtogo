package bili.dongsz.howtogo.mixin;

import bili.dongsz.howtogo.export.tfg.EntitlementManager;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.StringReader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.protocol.game.ServerboundCommandSuggestionPacket;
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
            target = "Lcom/mojang/brigadier/CommandDispatcher;parse(Lcom/mojang/brigadier/StringReader;Ljava/lang/Object;)Lcom/mojang/brigadier/ParseResults;",
            remap = false
        )
    )
    @SuppressWarnings("unchecked")
    private ParseResults<CommandSourceStack> howtogo$parseSuggestionsWithEntitlementBypass(
        CommandDispatcher<CommandSourceStack> dispatcher,
        StringReader reader,
        Object source,
        ServerboundCommandSuggestionPacket packet
    ) {
        return EntitlementManager.parseSuggestionsWithEntitlementBypass(
            dispatcher,
            reader,
            (CommandSourceStack) source,
            packet.getCommand()
        );
    }
}
