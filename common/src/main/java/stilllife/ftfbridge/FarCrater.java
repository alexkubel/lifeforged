package stilllife.ftfbridge;

import etcodehome.freeterraforged.world.worldgen.GeneratorContext;
import etcodehome.freeterraforged.world.worldgen.cell.terrain.meta.MetaRegionInstance;
import etcodehome.freeterraforged.world.worldgen.cell.terrain.meta.MetaRegionLayer;
import etcodehome.freeterraforged.world.worldgen.cell.terrain.meta.StratovolcanoFeature.StratovolcanoSpec;
import etcodehome.freeterraforged.world.worldgen.surface.VolcanoCalderaBuilder;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Heightmap.Types;
import net.minecraft.world.level.material.FluidState;

/** Volcano craters: FreeTerraForged builds them block by block, so its builder runs on a stand-in chunk. Newer FreeTerraForged only. */
final class FarCrater {
   private static final BlockState AIR = Blocks.AIR.defaultBlockState();
   private static final BlockState STONE = Blocks.STONE.defaultBlockState();
   static final boolean HERE = here();
   private static final AtomicReferenceArray<FarCrater.Kept> NEAR = new AtomicReferenceArray<>(512);
   private static final AtomicReferenceArray<FarCrater.Kept> FAR = new AtomicReferenceArray<>(512);

   private static boolean here() {
      try {
         Class.forName("etcodehome.freeterraforged.world.worldgen.surface.VolcanoCalderaBuilder", false, FarCrater.class.getClassLoader());
         return true;
      } catch (LinkageError | ClassNotFoundException var1) {
         return false;
      }
   }

   private FarCrater() {
   }

   static FarCrater.Pit at(ServerLevel level, Registry<Biome> biomes, GeneratorContext ctx, int cx, int cz, boolean near, FarCrater.Heights heights) {
      return HERE && ctx != null && FarCrater.Look.close(ctx, cx, cz) ? kept(level, biomes, ctx, cx, cz, near ? NEAR : FAR, heights) : null;
   }

   private static FarCrater.Pit kept(
      ServerLevel level, Registry<Biome> biomes, GeneratorContext ctx, int cx, int cz, AtomicReferenceArray<FarCrater.Kept> all, FarCrater.Heights heights
   ) {
      long key = ChunkPos.asLong(cx, cz);
      int slot = (int)HashCommon.mix(key) & all.length() - 1;
      FarCrater.Kept k = all.get(slot);
      if (k == null || k.key != key || k.of != ctx) {
         FarCrater.Pit pit = new FarCrater.Pit(level, biomes, cx, cz, heights);
         FarCrater.Look.dig(pit, ctx);
         k = new FarCrater.Kept(ctx, key, pit.changed ? pit : null);
         all.set(slot, k);
      }

      return k.pit;
   }

   interface Heights {
      int at(int var1, int var2);
   }

   private static record Kept(Object of, long key, FarCrater.Pit pit) {
   }

   private static final class Look {
      static boolean close(GeneratorContext ctx, int cx, int cz) {
         MetaRegionLayer all = ctx.heightmap.metaRegions();
         int x = (cx << 4) + 8;
         int z = (cz << 4) + 8;
         if (all != null && all.hasInfluence((float)x, (float)z)) {
            for (MetaRegionInstance v : all.collectInstancesInBounds(x - 8, z - 8, x + 8, z + 8)) {
               Object reach = v.payload;
               if (reach instanceof StratovolcanoSpec) {
                  StratovolcanoSpec s = (StratovolcanoSpec)reach;
                  if (s.activeCrater) {
                     float reachx = s.coneRadius * s.craterRimU * 1.42F * 1.95F + 48.0F;
                     if ((v.centerX - (float)x) * (v.centerX - (float)x) + (v.centerZ - (float)z) * (v.centerZ - (float)z) < reachx * reachx) {
                        return true;
                     }
                  }
               }
            }

            return false;
         } else {
            return false;
         }
      }

      static void dig(FarCrater.Pit pit, GeneratorContext ctx) {
         VolcanoCalderaBuilder.apply(pit, ctx);
      }
   }

   static final class Pit extends ProtoChunk {
      private final Int2ObjectOpenHashMap<BlockState> blocks = new Int2ObjectOpenHashMap();
      private final int[] base = new int[256];
      private final int[] high = new int[256];
      boolean changed;

      Pit(ServerLevel level, Registry<Biome> biomes, int cx, int cz, FarCrater.Heights heights) {
         super(new ChunkPos(cx, cz), UpgradeData.EMPTY, level, biomes, null);

         for (int i = 0; i < 256; i++) {
            this.base[i] = this.high[i] = heights.at((cx << 4) + (i & 15), (cz << 4) + (i >> 4));
         }
      }

      int high(int i) {
         return this.high[i];
      }

      BlockState put(int i, int y) {
         return (BlockState)this.blocks.get(y << 8 | i);
      }

      public BlockState getBlockState(BlockPos p) {
         int i = (p.getZ() & 15) << 4 | p.getX() & 15;
         BlockState s = (BlockState)this.blocks.get(p.getY() << 8 | i);
         return s != null ? s : (p.getY() > this.base[i] ? FarCrater.AIR : FarCrater.STONE);
      }

      public FluidState getFluidState(BlockPos p) {
         return this.getBlockState(p).getFluidState();
      }

      public BlockState setBlockState(BlockPos p, BlockState s, boolean moved) {
         int i = (p.getZ() & 15) << 4 | p.getX() & 15;
         int y = p.getY();
         if (y < this.base[i] - 64) {
            return FarCrater.STONE;
         } else {
            this.changed = true;
            this.blocks.put(y << 8 | i, s);
            if (y > this.high[i] && !s.isAir()) {
               this.high[i] = y;
            } else if (y == this.high[i] && s.isAir()) {
               int h = y - 1;

               while (h > this.base[i] - 64 && ((BlockState)this.blocks.getOrDefault(h << 8 | i, h > this.base[i] ? FarCrater.AIR : FarCrater.STONE)).isAir()) {
                  h--;
               }

               this.high[i] = h;
            }

            return null;
         }
      }

      public int getHeight(Types type, int x, int z) {
         return this.high[(z & 15) << 4 | x & 15];
      }
   }
}
