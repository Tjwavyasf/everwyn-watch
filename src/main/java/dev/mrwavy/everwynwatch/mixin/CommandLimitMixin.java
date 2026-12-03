package dev.mrwavy.everwynwatch.mixin;

import com.mojang.brigadier.ParseResults;
import dev.mrwavy.everwynwatch.StaffLimits;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Daily creative/teleport limits for listed staff (see StaffLimits). Every player command passes through here. */
@Mixin(CommandManager.class)
public abstract class CommandLimitMixin {
    @Inject(method = "execute(Lcom/mojang/brigadier/ParseResults;Ljava/lang/String;)I", at = @At("HEAD"), cancellable = true)
    private void everwyn$staffLimits(ParseResults<ServerCommandSource> parse, String command, CallbackInfoReturnable<Integer> cir) {
        if (StaffLimits.blocked(parse, command)) cir.setReturnValue(0);
    }
}
