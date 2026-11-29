package dev.neilb.realmbridge.mixin;

import dev.neilb.realmbridge.EntityDataGuard;
import net.minecraft.network.syncher.SyncedDataHolder;
import net.minecraft.network.syncher.SynchedEntityData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import java.util.List;

/**
 * Vanilla drops the whole connection ("Network Protocol Error") when one entity
 * data field arrives with the wrong type. The Bedrock bridge occasionally sends
 * one (it maps hundreds of Bedrock fields by hand), so skip that single field
 * instead of kicking the player.
 */
@Mixin(SynchedEntityData.class)
public abstract class SynchedEntityDataMixin {

    @Shadow @Final private SyncedDataHolder entity;
    @Shadow @Final private SynchedEntityData.DataItem<?>[] itemsById;

    @ModifyVariable(method = "assignValues", at = @At("HEAD"), argsOnly = true, require = 0)
    private List<SynchedEntityData.DataValue<?>> realmbridge$skipMismatched(final List<SynchedEntityData.DataValue<?>> values) {
        return EntityDataGuard.filter(this.entity, this.itemsById, values);
    }

}
