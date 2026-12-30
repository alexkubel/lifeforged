package stilllife.ftfbridge.mixin;

import etcodehome.freeterraforged.world.worldgen.runtime.UnifiedBiomeSource;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import stilllife.ftfbridge.FarGround;
import stilllife.ftfbridge.StillLifeClimateBridge;

/**
 * The biome search that places strongholds when a world loads: 128 areas far from each other. With exact terrain heights
 * every area is eroded for it, which kept new worlds at 0% for a minute or more. Optional: without it that wait is back.
 */
@Mixin(value = UnifiedBiomeSource.class, remap = false)
abstract class UnifiedBiomeSourceMixin {
   /** The body of resolveHorizontal's parallel loop, whatever number the compiler gave it. */
   private static final String SEARCH = "name=/^lambda\\$resolveHorizontal\\$\\d+$/";

   /** Distant ground asks for the same biomes again and again. Nothing is kept on other threads. */
   @Inject(method = "getNoiseBiome", at = @At("HEAD"), cancellable = true, remap = true, require = 0)
   private void stilllife$kept(int x, int y, int z, Climate.Sampler sampler, CallbackInfoReturnable<Holder<Biome>> cir) {
      Holder<Biome> biome = FarGround.keptBiome(x, y, z);
      if (biome != null) {
         cir.setReturnValue(biome);
      }
   }

   @Inject(method = "getNoiseBiome", at = @At("RETURN"), remap = true, require = 0)
   private void stilllife$keep(int x, int y, int z, Climate.Sampler sampler, CallbackInfoReturnable<Holder<Biome>> cir) {
      FarGround.keepBiome(x, y, z, cir.getReturnValue());
   }

   @Inject(method = SEARCH, at = @At("HEAD"), remap = false, require = 0)
   private static void stilllife$quickSearch(CallbackInfo ci) {
      StillLifeClimateBridge.quickSearch(true);
   }

   @Inject(method = SEARCH, at = @At("RETURN"), remap = false, require = 0)
   private static void stilllife$exactAgain(CallbackInfo ci) {
      StillLifeClimateBridge.quickSearch(false);
   }
}
