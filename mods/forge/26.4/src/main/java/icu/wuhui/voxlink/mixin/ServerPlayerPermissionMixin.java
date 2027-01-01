package icu.wuhui.voxlink.mixin;

import icu.wuhui.voxlink.command.LanPermissionBridge;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerPlayer.class)
public abstract class ServerPlayerPermissionMixin {
   @Inject(method = "permissions", at = @At("RETURN"), cancellable = true, require = 0)
   private void voxlink$markLanHost(CallbackInfoReturnable<PermissionSet> cir) {
      ServerPlayer self = (ServerPlayer)(Object)this;
      PermissionSet base = cir.getReturnValue();
      PermissionSet marked = LanPermissionBridge.markIfLanHost(self, base);
      if (marked != base) {
         cir.setReturnValue(marked);
      }
   }
}
