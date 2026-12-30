package stilllife.ftfbridge;

import etcodehome.freeterraforged.world.worldgen.feature.ScreeFeature.Config;
import etcodehome.freeterraforged.world.worldgen.feature.ScreeFeature;
import etcodehome.freeterraforged.world.worldgen.runtime.TerraForgedChunkGenerator;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos.MutableBlockPos;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap.Types;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.material.FluidState;

/** A stand-in for the region around one chunk, so the erosion feature can run on ground that is only known by its height. */
final class FarStand extends WorldGenRegion {
   static final int OVER = 6;
   static final int HELD = 58;
   private static final BlockState AIR = Blocks.AIR.defaultBlockState();
   private static final BlockState STONE = Blocks.STONE.defaultBlockState();
   private static final BlockState WATER = Blocks.WATER.defaultBlockState();
   private final FarStand.Land land;
   private final FarStand.Stand center;
   private final FarStand.Stand[] around = new FarStand.Stand[25];
   private final int cx;
   private final int cz;
   private final Registry<Biome> biomes;
   final Blur blur = new Blur(this);

   FarStand(ServerLevel level, Registry<Biome> biomes, FarStand.Land land, int cx, int cz) {
      this(level, biomes, land, new FarStand.Stand(level, biomes, land, cx, cz));
   }

   private FarStand(ServerLevel level, Registry<Biome> biomes, FarStand.Land land, FarStand.Stand center) {
      super(level, null, ChunkPyramid.GENERATION_PYRAMID.getStepTo(ChunkStatus.SURFACE), center);
      this.land = land;
      this.biomes = biomes;
      this.center = center;
      this.cx = center.getPos().x;
      this.cz = center.getPos().z;
      center.hold();
   }

   public Holder<Biome> getBiome(BlockPos p) {
      return this.blur.at(p);
   }

   FarStand.Stand center() {
      return this.center;
   }

   void erode(TerraForgedChunkGenerator gen, List<ConfiguredFeature<?, ?>> passes) {
      for (ConfiguredFeature<?, ?> f : passes) {
         f.place(this, gen, RandomSource.create(0L), new BlockPos(this.cx << 4, this.getMinBuildHeight(), this.cz << 4));
      }
   }

   static List<ConfiguredFeature<?, ?>> passes(ServerLevel level) {
      return level.registryAccess()
         .registryOrThrow(Registries.CONFIGURED_FEATURE)
         .stream()
         .filter(f -> f.config() instanceof Config && f.feature() instanceof ScreeFeature)
         .limit(1L)
         .toList();
   }

   int bed(int x, int z) {
      FarStand.Stand s = this.stand(x >> 4, z >> 4);
      int i = (z & 15) << 4 | x & 15;
      int y = s.solid(i) + 6;
      if (s.top(i) > y && y - 58 > this.getMinBuildHeight()) {
         MutableBlockPos p = new MutableBlockPos();

         for (int low = y - 58; y > low; y--) {
            if (FtfTerrain.isTerrain(s.getBlockState(p.set(x, y, z)), this, p)) {
               return y;
            }
         }

         return Integer.MIN_VALUE;
      } else {
         return Integer.MIN_VALUE;
      }
   }

   private FarStand.Stand stand(int x, int z) {
      if (x == this.cx && z == this.cz) {
         return this.center;
      } else {
         int i = x - this.cx + 2;
         int j = z - this.cz + 2;
         if (i >= 0 && j >= 0 && i <= 4 && j <= 4) {
            FarStand.Stand s = this.around[j * 5 + i];
            if (s == null) {
               this.around[j * 5 + i] = s = new FarStand.Stand(this.getLevel(), this.biomes, this.land, x, z);
            }

            return s;
         } else {
            return new FarStand.Stand(this.getLevel(), this.biomes, this.land, x, z);
         }
      }
   }

   public ChunkAccess getChunk(int x, int z) {
      return this.stand(x, z);
   }

   public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean must) {
      return this.stand(x, z);
   }

   public boolean hasChunk(int x, int z) {
      return true;
   }

   public BlockState getBlockState(BlockPos p) {
      return this.stand(p.getX() >> 4, p.getZ() >> 4).getBlockState(p);
   }

   public FluidState getFluidState(BlockPos p) {
      return this.getBlockState(p).getFluidState();
   }

   public BlockEntity getBlockEntity(BlockPos p) {
      return null;
   }

   public boolean ensureCanWrite(BlockPos p) {
      return true;
   }

   public boolean setBlock(BlockPos p, BlockState s, int flags, int left) {
      this.stand(p.getX() >> 4, p.getZ() >> 4).setBlockState(p, s, false);
      return true;
   }

   public boolean isStateAtPosition(BlockPos p, Predicate<BlockState> test) {
      return test.test(this.getBlockState(p));
   }

   public int getHeight(Types type, int x, int z) {
      return this.stand(x >> 4, z >> 4).getHeight(type, x & 15, z & 15) + 1;
   }

   public Holder<Biome> getNoiseBiome(int qx, int qy, int qz) {
      return this.land.biome(qx, qy, qz);
   }

   public Holder<Biome> getUncachedNoiseBiome(int qx, int qy, int qz) {
      return this.land.biome(qx, qy, qz);
   }

   interface Land {
      int solid(int var1, int var2);

      int top(int var1, int var2);

      Holder<Biome> biome(int var1, int var2, int var3);
   }

   static final class Stand extends ProtoChunk {
      private final FarStand.Land land;
      private final int[] solid = new int[256];
      private final int[] top = new int[256];
      private BlockState[][] held;

      Stand(ServerLevel level, Registry<Biome> biomes, FarStand.Land land, int cx, int cz) {
         super(new ChunkPos(cx, cz), UpgradeData.EMPTY, level, biomes, null);
         this.land = land;
         Arrays.fill(this.solid, Integer.MIN_VALUE);
      }

      private void know(int i) {
         if (this.solid[i] == Integer.MIN_VALUE) {
            int x = this.getPos().getMinBlockX() + (i & 15);
            int z = this.getPos().getMinBlockZ() + (i >> 4);
            this.top[i] = this.land.top(x, z);
            this.solid[i] = this.land.solid(x, z);
         }
      }

      int solid(int i) {
         this.know(i);
         return this.solid[i];
      }

      int top(int i) {
         this.know(i);
         return this.top[i];
      }

      void hold() {
         this.held = new BlockState[256][];

         for (int i = 0; i < 256; i++) {
            this.know(i);
            BlockState[] c = new BlockState[58];

            for (int k = 0; k < 58; k++) {
               c[k] = this.bare(i, this.solid[i] + 6 - k);
            }

            this.held[i] = c;
         }
      }

      BlockState[] held(int i) {
         return this.held[i];
      }

      private BlockState bare(int i, int y) {
         return y > this.top[i] ? FarStand.AIR : (y > this.solid[i] ? FarStand.WATER : FarStand.STONE);
      }

      public BlockState getBlockState(BlockPos p) {
         int i = (p.getZ() & 15) << 4 | p.getX() & 15;
         this.know(i);
         if (this.held != null) {
            int k = this.solid[i] + 6 - p.getY();
            if (k >= 0 && k < 58) {
               return this.held[i][k];
            }
         }

         return this.bare(i, p.getY());
      }

      public FluidState getFluidState(BlockPos p) {
         return this.getBlockState(p).getFluidState();
      }

      public BlockState setBlockState(BlockPos p, BlockState s, boolean moved) {
         int i = (p.getZ() & 15) << 4 | p.getX() & 15;
         if (this.held != null) {
            int k = this.solid[i] + 6 - p.getY();
            if (k >= 0 && k < 58) {
               BlockState old = this.held[i][k];
               this.held[i][k] = s;
               return old;
            }
         }

         return null;
      }

      public int getHeight(Types type, int x, int z) {
         int i = (z & 15) << 4 | x & 15;
         this.know(i);
         return type.isOpaque().test(FarStand.WATER) ? this.top[i] : this.solid[i];
      }

      public Holder<Biome> getNoiseBiome(int qx, int qy, int qz) {
         return this.land.biome(qx, qy, qz);
      }

      public ChunkStatus getPersistedStatus() {
         return ChunkStatus.SURFACE;
      }
   }
}
