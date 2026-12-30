package stilllife.ftfbridge.mixin;

import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** How many noise cells there really are, one above the other: FreeTerraForged lowers the number to the height of the land. */
@Mixin(NoiseChunk.class)
public interface NoiseChunkAccessor {
   @Accessor("cellCountY")
   int stilllife$cellCountY();
}
