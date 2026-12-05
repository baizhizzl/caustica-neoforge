package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Forwards in-place chunk data and biome packet replacements to {@link RtTerrain} so resident RT sections
 * rebuild when already-loaded chunks are overwritten without firing per-block dirty callbacks.
 */
@Mixin(ClientChunkCache.class)
public class ClientChunkCacheMixin {
    @Inject(method = "replaceWithPacketData(IILnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;)Lnet/minecraft/world/level/chunk/LevelChunk;",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/ClientChunkCache$Storage;refreshEmptySections(Lnet/minecraft/world/level/chunk/LevelChunk;)V",
                    shift = At.Shift.AFTER))
    private void caustica$onChunkReplaced(int x, int z, ClientboundLevelChunkPacketData data,
            CallbackInfoReturnable<LevelChunk> cir) {
        RtTerrain.markChunkReplaced(x, z);
    }

    @Inject(method = "replaceBiomes(IILnet/minecraft/network/FriendlyByteBuf;)V",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/LevelChunk;replaceBiomes(Lnet/minecraft/network/FriendlyByteBuf;)V",
                    shift = At.Shift.AFTER))
    private void caustica$onChunkBiomesReplaced(int x, int z, FriendlyByteBuf buffer, CallbackInfo ci) {
        RtTerrain.markChunkBiomesReplaced(x, z);
    }
}
