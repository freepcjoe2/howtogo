package bili.dongsz.howtogo.mixin;

import bili.dongsz.howtogo.export.tfg.EntitlementManager;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerPlayer.class)
public abstract class ServerPlayerMixin {

    @Shadow
    @Final
    public MinecraftServer server;

    @Inject(method = "getPermissionLevel", at = @At("HEAD"), cancellable = true)
    private void howtogo$applyScopedPermissionLevel(CallbackInfoReturnable<Integer> cir) {
        ServerPlayer self = (ServerPlayer) (Object) this;
        Integer scoped = EntitlementManager.getScopedPermissionLevel(self);
        if (scoped != null) {
            int vanilla = this.server.getProfilePermissions(self.getGameProfile());
            cir.setReturnValue(Math.max(vanilla, scoped));
        }
    }
}
