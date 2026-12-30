package stilllife.ftfbridge;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;

/** BiomeManager.getBiome, faster: where the eight biomes around are one and the same, there is nothing to blur. */
public final class Blur {
   private static final int KEPT = 1024;
   private final LevelReader level;
   private final BiomeManager manager;
   private final long[] keys = new long[1024];
   private final Object[] is = new Object[1024];
   private static final Object MIXED = new Object();

   public Blur(LevelReader level) {
      this.level = level;
      this.manager = level.getBiomeManager();
   }

   public Holder<Biome> at(BlockPos p) {
      int x = p.getX() - 2 >> 2;
      int y = p.getY() - 2 >> 2;
      int z = p.getZ() - 2 >> 2;
      long key = BlockPos.asLong(x, y, z);
      int slot = (y & 15) << 6 | (z & 7) << 3 | x & 7;
      Object b = this.is[slot];
      if (b == null || this.keys[slot] != key) {
         b = this.level.getNoiseBiome(x, y, z);

         for (int i = 1; i < 8 && b != MIXED; i++) {
            if (this.level.getNoiseBiome(x + (i & 1), y + (i >> 1 & 1), z + (i >> 2)) != b) {
               b = MIXED;
            }
         }

         this.keys[slot] = key;
         this.is[slot] = b;
      }

      return b == MIXED ? this.manager.getBiome(p) : (Holder)b;
   }
}
