package bili.dongsz.howtogo.mixin;

import bili.dongsz.howtogo.export.tfg.EntitlementManager;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;
import java.util.function.Function;

@Mixin(Commands.class)
public abstract class CommandsMixin {

    @Redirect(
        method = "sendCommands",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraftforge/server/command/CommandHelper;mergeCommandNode(Lcom/mojang/brigadier/tree/CommandNode;Lcom/mojang/brigadier/tree/CommandNode;Ljava/util/Map;Ljava/lang/Object;Lcom/mojang/brigadier/Command;Ljava/util/function/Function;)V",
            remap = false
        )
    )
    private void howtogo$mergeEntitledCommands(
        CommandNode<CommandSourceStack> sourceNode,
        CommandNode<SharedSuggestionProvider> resultNode,
        Map<CommandNode<CommandSourceStack>, CommandNode<SharedSuggestionProvider>> map,
        Object source,
        Command<SharedSuggestionProvider> execute,
        Function<SuggestionProvider<CommandSourceStack>, SuggestionProvider<SharedSuggestionProvider>> makeAskServer
    ) {
        EntitlementManager.mergeEntitledRootNodes(
            sourceNode,
            resultNode,
            map,
            (CommandSourceStack) source,
            execute,
            makeAskServer
        );
    }

    @Inject(method = "performCommand", at = @At("HEAD"), cancellable = true)
    private void howtogo$interceptPerformCommand(
        ParseResults<CommandSourceStack> parseResults,
        String command,
        CallbackInfoReturnable<Integer> cir
    ) {
        Integer handled = EntitlementManager.tryHandlePerformCommand(
            (Commands) (Object) this,
            parseResults,
            command
        );
        if (handled != null) {
            cir.setReturnValue(handled);
        }
    }
}
