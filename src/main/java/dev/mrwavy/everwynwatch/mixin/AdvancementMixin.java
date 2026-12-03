package dev.mrwavy.everwynwatch.mixin;

import dev.mrwavy.everwynwatch.AdvancementWatch;
import net.minecraft.advancement.Advancement;
import net.minecraft.advancement.PlayerAdvancementTracker;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Tells AdvancementWatch the moment a player finishes an advancement, so it can note how (survival, creative, command). */
@Mixin(PlayerAdvancementTracker.class)
public abstract class AdvancementMixin {
    @Shadow private ServerPlayerEntity owner;

    @Shadow
    public abstract net.minecraft.advancement.AdvancementProgress getProgress(Advancement advancement);

    @Unique private boolean everwyn$wasDone;

    @Inject(method = "grantCriterion", at = @At("HEAD"))
    private void everwyn$before(Advancement advancement, String criterion, CallbackInfoReturnable<Boolean> cir) {
        try {
            everwyn$wasDone = getProgress(advancement).isDone();
        } catch (Throwable t) {
            everwyn$wasDone = true;
        }
    }

    @Inject(method = "grantCriterion", at = @At("RETURN"))
    private void everwyn$after(Advancement advancement, String criterion, CallbackInfoReturnable<Boolean> cir) {
        try {
            if (Boolean.TRUE.equals(cir.getReturnValue()) && !everwyn$wasDone && getProgress(advancement).isDone())
                AdvancementWatch.earned(owner, advancement);
        } catch (Throwable ignored) {
            // never break advancements
        }
    }
}
