package dev.mrwavy.everwynwatch.mixin;

import dev.mrwavy.everwynwatch.LedgerFix;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Ledger (1.3.x) loses whole batches of records when someone it has never seen acts (often a fake player
 * from another mod): it saves them without a name and its database refuses that. This hook sees each record
 * as Ledger queues it, so Everwyn can add the missing name first. Does nothing if Ledger isn't installed.
 */
@Pseudo
@Mixin(targets = "com.github.quiltservertools.ledger.database.ActionQueueService", remap = false)
public abstract class LedgerQueueMixin {
    @Inject(method = "addToQueue", at = @At("HEAD"), remap = false, require = 0)
    private void everwyn$rememberPlayer(@Coerce Object action, CallbackInfoReturnable<Boolean> cir) {
        LedgerFix.onQueued(action);
    }
}
