package stilllife.ftfbridge;

import etcodehome.freeterraforged.world.worldgen.GeneratorContext;
import etcodehome.freeterraforged.world.worldgen.cell.Cell;
import etcodehome.freeterraforged.world.worldgen.cell.heightmap.Levels;
import etcodehome.freeterraforged.world.worldgen.cell.rivermap.ContinentalHydrology;
import etcodehome.freeterraforged.world.worldgen.densityfunction.CellSampler.LookupScope;
import etcodehome.freeterraforged.world.worldgen.densityfunction.CellSampler;
import etcodehome.freeterraforged.world.worldgen.feature.ColumnDecorator;
import etcodehome.freeterraforged.world.worldgen.feature.ScreeFeature.Config;
import etcodehome.freeterraforged.world.worldgen.feature.ScreeFeature;
import etcodehome.freeterraforged.world.worldgen.runtime.BiomeDecorationPlan;
import etcodehome.freeterraforged.world.worldgen.runtime.TerraForgedChunkGenerator;
import it.unimi.dsi.fastutil.HashCommon;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReferenceArray;
import net.minecraft.core.BlockPos.MutableBlockPos;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FeatureSorter.StepFeatureData;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Aquifer.FluidStatus;
import net.minecraft.world.level.levelgen.DensityFunctions.BeardifierMarker;
import net.minecraft.world.level.levelgen.Heightmap.Types;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules.Context;
import net.minecraft.world.level.levelgen.SurfaceRules.RuleSource;
import net.minecraft.world.level.levelgen.SurfaceRules.SurfaceRule;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.FossilFeature;
import net.minecraft.world.level.levelgen.feature.GeodeFeature;
import net.minecraft.world.level.levelgen.feature.MonsterRoomFeature;
import net.minecraft.world.level.levelgen.feature.SpringFeature;
import net.minecraft.world.level.levelgen.feature.UnderwaterMagmaFeature;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import net.minecraft.world.level.levelgen.placement.EnvironmentScanPlacement;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.SurfaceRelativeThresholdFilter;

/**
 * The ground as it will be, without generating chunks: height, water, and the blocks of the surface with FreeTerraForged's
 * erosion, the surface rules, snow and rock layers applied. For mods that draw land far beyond the loaded chunks.
 *
 * <p>Everything belongs to the calling thread: {@link #open} first, then {@link #at} (exact, a whole chunk at a time) or
 * {@link #sheet} and {@link #coarse} (one column out of many, for coarse detail), and {@link #end} when done.
 */
public final class FarGround {
   private static final int DEPTH = 2;
   private static final int DEEPEST = 48;
   private static final BlockState STONE = Blocks.STONE.defaultBlockState();
   private static final ThreadLocal<FarGround.Column> COLUMN = new ThreadLocal<>();
   private static final int ROCK = 1;
   private static final int SNOW = 2;
   private static final int DIRT = 3;
   private static final double SNOW_FROM = 0.0;
   private static final ThreadLocal<FarGround.Tile> TILE = ThreadLocal.withInitial(FarGround.Tile::new);
   private static final int BIOMES = 262144;
   private static final int COLUMNS = 65536;
   private static volatile FarGround.Kept kept;
   private static final AtomicReferenceArray<FarGround.Below> BELOW = new AtomicReferenceArray<>(16384);
   private static final ThreadLocal<FarGround.Shape> SHAPE = new ThreadLocal<>();

   private FarGround() {
   }

   /** Starts work on this thread. With exact, at() answers with real chunk ground. False if this is no FreeTerraForged world. */
   public static boolean open(ServerLevel level, TerraForgedChunkGenerator gen, RandomState random, boolean exact) {
      end();
      if (gen.generatorContext().isEmpty()) {
         return false;
      } else {
         FarGround.Column c = COLUMN.get();
         if (c == null || c.level != level || c.random != random || c.gen != gen) {
            COLUMN.set(new FarGround.Column(gen, level, random));
         }

         if (exact) {
            exact(gen);
            whole();
            return TILE.get().kept != null;
         } else {
            return true;
         }
      }
   }

   /** How far the highest point of a chunk is over the snow line, in blocks. */
   public static float snow(int cx, int cz) {
      long key = ChunkPos.asLong(cx, cz);
      int slot = (int)HashCommon.mix(key) & BELOW.length() - 1;
      FarGround.Below b = BELOW.get(slot);
      if (b == null || b.key != key) {
         float most = StillLifeClimateBridge.withoutErosion(() -> {
            GeneratorContext ctx = COLUMN.get() == null ? null : (GeneratorContext)COLUMN.get().gen.generatorContext().orElse(null);
            double d = ctx == null ? Double.NaN : Double.NEGATIVE_INFINITY;

            for (int i = 0; ctx != null && i < 5; i++) {
               int x = (cx << 4) + (i == 4 ? 8 : (i & 1) * 15);
               int z = (cz << 4) + (i == 4 ? 8 : (i >> 1) * 15);
               d = Math.max(d, StillLifeClimateBridge.snowLineDistance(x, (int)StillLifeClimateBridge.terrainHeight(ctx, x, z), z));
            }

            return Double.isNaN(d) ? Float.POSITIVE_INFINITY : (float)d;
         });
         if (most == Float.POSITIVE_INFINITY) {
            return most;
         }

         BELOW.set(slot, b = new FarGround.Below(key, most));
      }

      return b.blocks;
   }

   public static void forget() {
      for (int i = 0; i < BELOW.length(); i++) {
         BELOW.set(i, null);
      }
   }

   /** Structures that raise or lower the ground around them, for this thread. */
   public static void shape(FarGround.Shape shape) {
      SHAPE.set(shape);
   }

   static boolean shaped(int cx, int cz) {
      FarGround.Shape s = SHAPE.get();
      return s != null && s.shapes(cx, cz);
   }

   /** The exact ground of a column, null if open() was not called with exact. */
   public static FarGround.Ground at(int x, int z) {
      return groundAt(x, z);
   }

   /** The ground of a single column: no slopes from its neighbours, so much cheaper than at(). */
   public static FarGround.Ground coarse(int x, int z) {
      FarGround.Column c = COLUMN.get();
      return StillLifeClimateBridge.withoutErosion(() -> c.ground(0L, x, z, false));
   }

   /** Prepares n by n columns, step blocks apart, for coarse(): their cells are worked out together. */
   public static void sheet(int x0, int z0, int step, int n) {
      FarGround.Column c = COLUMN.get();
      GeneratorContext ctx = c != null ? (GeneratorContext)c.gen.generatorContext().orElse(null) : null;
      if (ctx != null) {
         c.step = step;
         Arrays.fill(c.biomesOf, null);
         FarCells.open(ctx, x0, z0, step, n);
         StillLifeClimateBridge.quickHeights(true);
      }
   }

   /** The rock that shows at a bare spot. */
   public static BlockState rockAt(int x, int y, int z) {
      FarGround.Column c = COLUMN.get();
      c.rock(x, z);
      return GroundCover.surfaceRock(c.level.getSeed(), x, y, z, STONE);
   }

   static FarGround.Ground groundAt(int x, int z) {
      FarGround.Tile t = TILE.get();
      if (t.kept == null) {
         return null;
      } else {
         int slot = (z & 63) << 6 | x & 63;
         long key = ChunkPos.asLong(x, z);
         FarGround.Ground g = t.window[slot];
         if (g == null || g.key != key || t.windowOf != t.kept || t.windowWhole != t.whole) {
            if (t.windowOf != t.kept || t.windowWhole != t.whole) {
               Arrays.fill(t.window, null);
               t.windowOf = t.kept;
               t.windowWhole = t.whole;
            }

            FarGround.Column c = column(t.kept);
            g = c == null ? null : c.known(t.kept, x, z);
            t.window[slot] = g;
         }

         return g;
      }
   }

   private static FarGround.Column column(FarGround.Kept k) {
      FarGround.Column c = COLUMN.get();
      return c != null && c.gen == k.generator ? c : null;
   }

   private static FarGround.Kept kept(Object generator) {
      FarGround.Kept k = kept;
      if (k == null || k.generator != generator) {
         synchronized (FarGround.class) {
            k = kept;
            if (k == null || k.generator != generator) {
               kept = k = new FarGround.Kept(generator);
            }
         }
      }

      return k;
   }

   public static void exact(TerraForgedChunkGenerator gen) {
      GeneratorContext ctx = (GeneratorContext)gen.generatorContext().orElse(null);
      if (ctx != null && ctx.filteredChunkCache != null) {
         FarGround.Tile t = TILE.get();
         t.exact = CellSampler.pushLookupOverride(ctx.lookup, (x, z, climate) -> {
            Cell[] cells = ctx.filteredChunkCache.getFilteredChunk(x >> 4, z >> 4);
            return cells == null ? null : cells[(z & 15) * 16 + (x & 15)];
         });
         t.kept = kept(gen);
      }
   }

   public static void whole() {
      TILE.get().whole = true;
   }

   /** Ends what open() or sheet() started on this thread. */
   public static void end() {
      FarCells.close();
      StillLifeClimateBridge.quickHeights(false);
      FarGround.Column c = COLUMN.get();
      if (c != null) {
         c.step = 0;
      }

      FarGround.Tile t = TILE.get();
      if (t.exact != null) {
         try {
            t.exact.close();
         } catch (RuntimeException var2) {
         }

         t.exact = null;
         t.kept = null;
         t.whole = false;
      }
   }

   public static Holder<Biome> keptBiome(int qx, int qy, int qz) {
      FarGround.Kept k = TILE.get().kept;
      if (k == null) {
         FarGround.Column c = COLUMN.get();
         return c != null && c.step > 0 ? c.biomeOf(BlockPos.asLong(qx, qy, qz)) : null;
      } else {
         long key = BlockPos.asLong(qx, qy, qz);
         FarGround.BiomeAt b = k.biomes.get((int)HashCommon.mix(key) & 262143);
         return b != null && b.key == key ? b.biome : null;
      }
   }

   public static void keepBiome(int qx, int qy, int qz, Holder<Biome> biome) {
      FarGround.Kept k = TILE.get().kept;
      if (k != null) {
         long key = BlockPos.asLong(qx, qy, qz);
         k.biomes.set((int)HashCommon.mix(key) & 262143, new FarGround.BiomeAt(key, biome));
      } else {
         FarGround.Column c = COLUMN.get();
         if (c != null && c.step > 0) {
            c.keep(BlockPos.asLong(qx, qy, qz), biome);
         }
      }
   }

   static Object featureSteps(Object generator) throws ReflectiveOperationException {
      Class<?> facet = Class.forName("etcodehome.freeterraforged.world.worldgen.runtime.WorldgenFacet", true, generator.getClass().getClassLoader());
      Method state = generator.getClass().getDeclaredMethod("requireState", facet);
      state.setAccessible(true);
      Object stage = state.invoke(generator, facet.getField("PLACED_FEATURES").get(null));
      Method plan = stage.getClass().getDeclaredMethod("biomeDecorationPlan");
      plan.setAccessible(true);
      return ((BiomeDecorationPlan)plan.invoke(stage)).featureSteps();
   }

   /** The features of each step. Those that only work underground have the index -1. */
   public static List<StepFeatureData> features(TerraForgedChunkGenerator gen) throws ReflectiveOperationException {
      return seen((List<?>)featureSteps(gen));
   }

   private static List<StepFeatureData> seen(List<?> steps) {
      List<StepFeatureData> out = new ArrayList<>();

      for (Object o : steps) {
         StepFeatureData step = (StepFeatureData)o;
         Set<PlacedFeature> buried = Collections.newSetFromMap(new IdentityHashMap<>());

         for (PlacedFeature f : step.features()) {
            if (buried(f)) {
               buried.add(f);
            }
         }

         out.add(new StepFeatureData(step.features(), fx -> buried.contains(fx) ? -1 : step.indexMapping().applyAsInt(fx)));
      }

      return out;
   }

   private static boolean buried(PlacedFeature placed) {
      ConfiguredFeature<?, ?> f = (ConfiguredFeature<?, ?>)placed.feature().value();
      if (!(f.config() instanceof OreConfiguration)
         && !(f.feature() instanceof GeodeFeature)
         && !(f.feature() instanceof MonsterRoomFeature)
         && !(f.feature() instanceof FossilFeature)
         && !(f.feature() instanceof SpringFeature)
         && !(f.feature() instanceof UnderwaterMagmaFeature)
         && !(f.feature() instanceof ScreeFeature)
         && !f.feature().getClass().getSimpleName().equals("RiverGasketFeature")) {
         boolean scan = false;
         boolean range = false;

         for (PlacementModifier m : placed.placement()) {
            if (m instanceof SurfaceRelativeThresholdFilter) {
               return true;
            }

            scan |= m instanceof EnvironmentScanPlacement;
            range |= m instanceof HeightRangePlacement;
         }

         return scan && range;
      } else {
         return true;
      }
   }

   private static record Below(long key, float blocks) {
   }

   private static record BiomeAt(long key, Holder<Biome> biome) {
   }

   private static record Chunk(long key, FarGround.Ground[] columns) {
   }

   private static final class Column {
      final TerraForgedChunkGenerator gen;
      final ServerLevel level;
      final RandomState random;
      final FarGround.Column.Around chunk;
      final Context context;
      final SurfaceRule rule;
      /** The biomes met so far in the tile of a sheet. */
      private final long[] biomesAt = new long[4096];
      @SuppressWarnings("unchecked")
      private final Holder<Biome>[] biomesOf = new Holder[4096];
      private final Config scree;
      int step;
      private final MutableBlockPos at = new MutableBlockPos();
      private final int snowPossible;
      private final Cell cell = new Cell();
      private long biomeKey = Long.MIN_VALUE;
      private int snowDeep = 1;
      private Holder<Biome> biome;
      private int steepX = Integer.MIN_VALUE;
      private int steepZ;
      private boolean steepIs;
      private Blur blurred;
      private FarStand.Stand stand;
      private long pitKey = Long.MIN_VALUE;
      private boolean pitNear;
      private FarCrater.Pit pit;
      private List<ConfiguredFeature<?, ?>> passes;
      private final FarStand.Land land = new FarStand.Land() {
         @Override
         public int solid(int x, int z) {
            FarCrater.Pit pit = Column.this.pit(x >> 4, z >> 4, true);
            if (pit != null) {
               return pit.high((z & 15) << 4 | x & 15);
            } else {
               int y = Column.this.bed(x, z);
               FarGround.Shape s = FarGround.SHAPE.get();
               return s == null ? y : s.solid(x, z, y);
            }
         }

         @Override
         public int top(int x, int z) {
            int solid = this.solid(x, z);
            int top = Column.this.gen.getBaseHeight(x, z, Types.WORLD_SURFACE_WG, Column.this.level, Column.this.random) - 1;
            return top > solid && FarGround.shaped(x >> 4, z >> 4) && Column.this.pit(x >> 4, z >> 4, true) == null && top <= Column.this.bed(x, z)
               ? solid
               : Math.max(solid, top);
         }

         @Override
         public Holder<Biome> biome(int qx, int qy, int qz) {
            return Column.this.gen.getBiomeSource().getNoiseBiome(qx, qy, qz, Column.this.random.sampler());
         }
      };

      Column(TerraForgedChunkGenerator gen, final ServerLevel level, RandomState random) {
         this.gen = gen;
         this.level = level;
         this.random = random;
         NoiseGeneratorSettings settings = (NoiseGeneratorSettings)gen.generatorSettings().value();
         Registry<Biome> biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
         this.chunk = new FarGround.Column.Around(biomes);
         FluidStatus none = new FluidStatus(level.getMinBuildHeight(), Blocks.AIR.defaultBlockState());
         NoiseChunk noise = new NoiseChunk(
            1, random, 0, 0, settings.noiseSettings().clampToHeightAccessor(level), BeardifierMarker.INSTANCE, settings, (px, py, pz) -> none, Blender.empty()
         ) {
            public int preliminarySurfaceLevel(int px, int pz) {
               return level.getMinBuildHeight();
            }
         };
         this.context = new Context(random.surfaceSystem(), random, this.chunk, noise, this::biomeAt, biomes, new WorldGenerationContext(gen, level));
         if (FarCrater.HERE) {
            this.steep();
         }

         RuleSource root = gen.plan().flatMap(p -> p.surface().root()).orElseGet(settings::surfaceRule);
         this.rule = (SurfaceRule)root.apply(this.context);
         this.snowPossible = level.getSeaLevel() + 110;
         this.scree = level.registryAccess()
            .registryOrThrow(Registries.CONFIGURED_FEATURE)
            .stream()
            .filter(f -> f.config() instanceof Config)
            .map(f -> (Config)f.config())
            .findFirst()
            .orElse(null);
      }

      private void steep() {
         try {
            Field f = Context.class.getDeclaredField("steep");
            f.setAccessible(true);
            Class<?> type = f.getType();
            f.set(
               this.context,
               Proxy.newProxyInstance(
                  type.getClassLoader(),
                  new Class[]{type},
                  (self, method, args) -> method.getName().equals("test")
                        ? this.steepAt(this.context.blockX, this.context.blockZ)
                        : (
                           method.getName().equals("hashCode")
                              ? System.identityHashCode(self)
                              : (method.getName().equals("equals") ? self == args[0] : "steep")
                        )
               )
            );
         } catch (RuntimeException | ReflectiveOperationException var3) {
            StillLifeFtfBridge.LOG.info("[{}] distant ground: slopes at chunk borders are not exact ({})", "stilllife_ftf_bridge", var3.toString());
         }
      }

      private boolean steepAt(int x, int z) {
         if (x != this.steepX || z != this.steepZ) {
            this.steepX = x;
            this.steepZ = z;
            this.steepIs = this.over(x, z + 1) >= this.over(x, z - 1) + 4 || this.over(x - 1, z) >= this.over(x + 1, z) + 4;
         }

         return this.steepIs;
      }

      private int over(int x, int z) {
         FarCrater.Pit pit = this.pit(x >> 4, z >> 4, FarGround.TILE.get().whole);
         return pit != null ? pit.high((z & 15) << 4 | x & 15) : this.gen.getBaseHeight(x, z, Types.WORLD_SURFACE_WG, this.level, this.random);
      }

      Holder<Biome> biomeOf(long key) {
         int slot = (int)HashCommon.mix(key) & this.biomesOf.length - 1;
         return this.biomesAt[slot] == key ? this.biomesOf[slot] : null;
      }

      void keep(long key, Holder<Biome> biome) {
         int slot = (int)HashCommon.mix(key) & this.biomesOf.length - 1;
         this.biomesAt[slot] = key;
         this.biomesOf[slot] = biome;
      }

      private Holder<Biome> biomeAt(BlockPos p) {
         if (this.blurred != null) {
            return this.blurred.at(p);
         } else {
            int qx = QuartPos.fromBlock(p.getX());
            int qy = QuartPos.fromBlock(p.getY());
            int qz = QuartPos.fromBlock(p.getZ());
            long key = BlockPos.asLong(qx, qy, qz);
            if (key != this.biomeKey || this.biome == null) {
               this.biome = this.gen.getBiomeSource().getNoiseBiome(qx, qy, qz, this.random.sampler());
               this.biomeKey = FarGround.TILE.get().kept == null ? key : Long.MIN_VALUE;
            }

            return this.biome;
         }
      }

      FarGround.Ground known(FarGround.Kept k, int x, int z) {
         if (FarGround.TILE.get().whole) {
            long at = ChunkPos.asLong(x >> 4, z >> 4);
            int s = (int)HashCommon.mix(at) & k.chunks.length() - 1;
            FarGround.Chunk c = k.chunks.get(s);
            if (c == null || c.key != at) {
               c = this.chunk(at, x >> 4, z >> 4);
               k.chunks.set(s, c);
            }

            return c.columns[(z & 15) << 4 | x & 15];
         } else {
            long key = ChunkPos.asLong(x, z);
            int slot = (int)HashCommon.mix(key) & 65535;
            FarGround.Ground g = k.grounds.get(slot);
            if (g == null || g.key != key) {
               g = this.ground(key, x, z, true);
               k.grounds.set(slot, g);
            }

            return g;
         }
      }

      private int bed(int x, int z) {
         return this.gen.getBaseHeight(x, z, Types.OCEAN_FLOOR_WG, this.level, this.random);
      }

      private FarCrater.Pit pit(int cx, int cz, boolean near) {
         if (!FarCrater.HERE) {
            return null;
         } else {
            long key = ChunkPos.asLong(cx, cz);
            if (key != this.pitKey || near != this.pitNear) {
               this.pit = FarCrater.at(
                  this.level,
                  this.level.registryAccess().registryOrThrow(Registries.BIOME),
                  (GeneratorContext)this.gen.generatorContext().orElse(null),
                  cx,
                  cz,
                  near,
                  this::bed
               );
               this.pitKey = key;
               this.pitNear = near;
            }

            return this.pit;
         }
      }

      private FarGround.Chunk chunk(long key, int cx, int cz) {
         if (this.passes == null) {
            this.passes = FarStand.passes(this.level);
         }

         FarStand region = new FarStand(this.level, this.level.registryAccess().registryOrThrow(Registries.BIOME), this.land, cx, cz);
         FarStand.Stand stand = region.center();
         int min = this.level.getMinBuildHeight();
         FarCrater.Pit pit = this.pit(cx, cz, true);
         if (pit != null) {
            for (int i = 0; i < 256; i++) {
               for (int k = 0; k < 58; k++) {
                  BlockState s = pit.put(i, stand.solid(i) + 6 - k);
                  if (s != null) {
                     stand.held(i)[k] = s;
                  }
               }
            }
         }

         this.blurred = region.blur;
         this.stand = stand;

         FarGround.Chunk var29;
         try {
            for (int i = 0; i < 256; i++) {
               int x = (cx << 4) + (i & 15);
               int z = (cz << 4) + (i >> 4);
               int y = stand.solid(i);
               int water = stand.top(i) > y ? stand.top(i) + 1 : Integer.MIN_VALUE;
               this.chunk.at(x, z);
               this.context.updateXZ(x, z);
               BlockState[] held = stand.held(i);
               int solid = y - min + 1;
               int depth = Math.min(Math.max(8, this.slopeDepth(x, y, z)), 52);

               for (int d = 0; d < depth && d < solid; d++) {
                  if (pit == null || held[6 + d] == FarGround.STONE) {
                     this.context.updateY(d + 1, solid - d, water, x, y - d, z);
                     BlockState s = this.rule.tryApply(x, y - d, z);
                     if (s != null) {
                        held[6 + d] = s;
                     }
                  }
               }
            }

            region.erode(this.gen, this.passes);
            FarGround.Ground[] out = new FarGround.Ground[256];

            for (int i = 0; i < 256; i++) {
               int x = (cx << 4) + (i & 15);
               int z = (cz << 4) + (i >> 4);
               int y = stand.solid(i);
               BlockState[] held = stand.held(i);
               int depth = Math.min(52, Math.max(6, this.slopeDepth(x, y, z)));
               BlockState[] under = Arrays.copyOfRange(held, 6, 6 + depth);
               BlockState[] drawn = under;
               boolean covered = under[0] != FarGround.STONE;

               for (int dx = 0; dx < depth; dx++) {
                  if (under[dx] == FarGround.STONE && (covered || dx >= 3)) {
                     Strata.Column rock = this.rock(x, z);
                     int r = rock == null ? 0 : DeepRock.rock(rock, y - dx, 0.0F, 0.0F);
                     if (r != 0) {
                        if (drawn == under) {
                           drawn = (BlockState[])under.clone();
                        }

                        drawn[dx] = GroundCover.rockBlock(r);
                     }
                  }
               }

               out[i] = new FarGround.Ground(ChunkPos.asLong(x, z), y, stand.top(i), under, drawn);
            }

            var29 = new FarGround.Chunk(key, out);
         } finally {
            this.blurred = null;
            this.stand = null;
         }

         return var29;
      }

      private FarGround.Ground ground(long key, int x, int z, boolean sides) {
         int min = this.level.getMinBuildHeight();
         int max = this.level.getMaxBuildHeight();
         int y = Math.min(max, this.gen.getBaseHeight(x, z, Types.OCEAN_FLOOR_WG, this.level, this.random) + 1) - 1;
         int top = Math.max(y, Math.min(max, this.gen.getBaseHeight(x, z, Types.WORLD_SURFACE_WG, this.level, this.random)) - 1);
         FarCrater.Pit pit = this.pit(x >> 4, z >> 4, sides);
         if (pit != null) {
            y = pit.high((z & 15) << 4 | x & 15);
            top = Math.max(y, top);
         }

         BlockState[] under = y < min ? new BlockState[0] : this.dress(x, y, z, top > y ? top + 1 : Integer.MIN_VALUE, sides);
         if (pit != null) {
            for (int d = 0; d < under.length; d++) {
               BlockState s = pit.put((z & 15) << 4 | x & 15, y - d);
               if (s != null && !s.isAir()) {
                  under[d] = s;
               }
            }
         }

         return new FarGround.Ground(key, y, top, under, under);
      }

      private BlockState[] dress(int x, int y, int z, int water, boolean sides) {
         int min = this.level.getMinBuildHeight();
         this.chunk.at(x, z);
         this.context.updateXZ(x, z);
         int solid = Math.min(64, y - min + 1);
         Holder<Biome> here = this.biomeAt(this.at.set(x, y, z));
         boolean dry = water == Integer.MIN_VALUE;
         int cover = dry ? this.cover(x, y, z, here) : 0;
         boolean covered = false;
         int depth = Math.min(solid, sides ? this.slopeDepth(x, y, z) : 2);
         BlockState[] under = new BlockState[depth];

         for (int d = 0; d < depth; d++) {
            int yy = y - d;
            this.context.updateY(d + 1, solid - d, water, x, yy, z);
            BlockState s = this.rule.tryApply(x, yy, z);
            if (s == null) {
               s = FarGround.STONE;
            }

            if (d == 0) {
               if (cover == 0 && dry && SnowCaps.isSnow(s) && this.bareOfSnow(x, y, z, here)) {
                  cover = 1;
               }

               covered = dry && s != FarGround.STONE && cover != 1;
            }

            if (cover == 1 || cover == 2 && d >= this.snowDeep || dry && !covered && cover != 2) {
               if (cover == 1 || s == FarGround.STONE || DeepRock.skin(s) || SnowCaps.isSnow(s)) {
                  this.rock(x, z);
                  s = GroundCover.surfaceRock(this.level.getSeed(), x, yy, z, FarGround.STONE);
               }
            } else if (cover == 2) {
               s = Blocks.SNOW_BLOCK.defaultBlockState();
            } else if (cover == 3 && d == 0 && s.is(Blocks.GRASS_BLOCK)) {
               s = Blocks.COARSE_DIRT.defaultBlockState();
            } else if (s == FarGround.STONE && (covered || d >= 3)) {
               Strata.Column rock = this.rock(x, z);
               int r = rock == null ? 0 : DeepRock.rock(rock, yy, 0.0F, 0.0F);
               if (r != 0) {
                  s = GroundCover.rockBlock(r);
               }
            }

            under[d] = s;
         }

         return under;
      }

      private int cover(int x, int y, int z, Holder<Biome> biome) {
         GeneratorContext ctx = (GeneratorContext)this.gen.generatorContext().orElse(null);
         if (ctx != null && this.level.dimension() == Level.OVERWORLD && !MountainSnow.seaBiome(biome) && !MountainSnow.glacier(biome)) {
            Cell cell = this.cell;
            cell.copyFrom(CellSampler.getCachedOrLookup(ctx.lookup, x, z, false));
            if (cell.gradient == 0.0F) {
               this.steepness(ctx, cell, x, z);
            }

            float steep = cell.gradient;
            boolean own = MountainSnow.keepsOwnSurface(biome);
            if (this.scree != null
               && ctx.screeNoises != null
               && !cell.terrain.isWetland()
               && !biome.is(Biomes.DESERT)
               && !biome.is(Biomes.BADLANDS)
               && !biome.is(Biomes.WOODED_BADLANDS)) {
               Levels levels = ctx.heightmap.levels();
               float height = cell.height + ctx.screeNoises.rand.compute((float)x, (float)z, 0) * this.scree.heightModifier();
               steep = cell.gradient + ctx.screeNoises.rand.compute((float)x, (float)z, 1) * this.scree.slopeModifier();
               float base = levels.water
                  + ContinentalHydrology.getComplexWaterHeight(cell.waterTable, cell.upliftVerticalScale, cell.continentSizeModifier, levels);
               float rockLine = ColumnDecorator.sampleNoise(
                  (float)x, (float)z, (float)this.scree.rockVar() / 255.0F, base + (float)this.scree.rockMin() / 255.0F
               );
               float dirtLine = ColumnDecorator.sampleNoise(
                  (float)x, (float)z, (float)this.scree.dirtVar() / 255.0F, base + (float)this.scree.dirtMin() / 255.0F
               );
               if (steep > this.scree.rockSteepness()) {
                  return 1;
               } else if (!own && this.snowy(x, y, z, biome)) {
                  return 2;
               } else if (!own && height > rockLine) {
                  return 1;
               } else {
                  return steep > this.scree.dirtSteepness() && height > dirtLine ? 3 : 0;
               }
            } else {
               return !own && this.snowy(x, y, z, biome) ? 2 : 0;
            }
         } else {
            return 0;
         }
      }

      private int slopeDepth(int x, int y, int z) {
         int low = y;

         for (int i = 0; i < 4; i++) {
            int nx = i == 0 ? x + 4 : (i == 1 ? x - 4 : x);
            int nz = i == 2 ? z + 4 : (i == 3 ? z - 4 : z);
            low = Math.min(low, this.gen.getBaseHeight(nx, nz, Types.OCEAN_FLOOR_WG, this.level, this.random));
         }

         return Math.min(48, Math.max(2, y - low + 2));
      }

      private void steepness(GeneratorContext ctx, Cell cell, int x, int z) {
         float a = this.heightAt(ctx, x + 1, z) - cell.height;
         float b = this.heightAt(ctx, x, z + 1) - cell.height;
         float total = 2.0F * (Math.abs(a) + Math.abs(b) + Math.abs(a + b) + Math.abs(a - b));
         cell.gradient = total * 18.75F;
      }

      private float heightAt(GeneratorContext ctx, int x, int z) {
         return Math.max(ctx.heightmap.levels().water, CellSampler.getCachedOrLookup(ctx.lookup, x, z, false).height);
      }

      private int snowGround(int x, int z) {
         FarGround.Kept k = FarGround.TILE.get().kept;
         if (k != null && MountainSnow.active(WorldLock.activeSettings())) {
            long key = ChunkPos.asLong(x >> 4, z >> 4);
            int slot = (int)HashCommon.mix(key) & k.snows.length() - 1;
            FarGround.Snow s = k.snows.get(slot);
            if (s == null || s.key != key) {
               s = new FarGround.Snow(key, this.snow(x >> 4, z >> 4));
               k.snows.set(slot, s);
            }

            return s.ground == null ? 0 : s.ground[(z & 15) * 16 + (x & 15)];
         } else {
            return -1;
         }
      }

      private byte[] snow(int cx, int cz) {
         GeneratorContext ctx = (GeneratorContext)this.gen.generatorContext().orElse(null);
         int mx = (cx << 4) + 8;
         int mz = (cz << 4) + 8;
         int my = this.gen.getBaseHeight(mx, mz, Types.OCEAN_FLOOR_WG, this.level, this.random);
         if (ctx != null
            && (
               !(StillLifeClimateBridge.snowLineDistance(mx, my, mz) < -220.0)
                  || !((double)StillLifeClimateBridge.seaLevelTemperature(mx, mz) > -0.40000001192092893)
            )) {
            long seed = this.level.getSeed();
            SnowField.Chunk field = SnowField.get(ctx, seed, cx, cz);
            if (field == null) {
               return null;
            } else {
               int x0 = cx << 4;
               int z0 = cz << 4;
               int[] heights = new int[484];

               for (int dz = 0; dz < 22; dz++) {
                  for (int dx = 0; dx < 22; dx++) {
                     heights[dz * 22 + dx] = this.gen.getBaseHeight(x0 + dx - 3, z0 + dz - 3, Types.OCEAN_FLOOR_WG, this.level, this.random);
                  }
               }

               boolean feather = NaturalSnow.active(WorldLock.activeSettings());
               byte[] out = new byte[256];

               for (int lz = 0; lz < 16; lz++) {
                  for (int lx = 0; lx < 16; lx++) {
                     int i = lz * 16 + lx;
                     int gx = lx + 3;
                     int gz = lz + 3;
                     int y = heights[gz * 22 + gx];
                     Holder<Biome> biome = this.biomeAt(this.at.set(x0 + lx, y, z0 + lz));
                     int face = SnowModel.face(heights, gx, gz);
                     if (MountainSnow.keepsOwnSurface(biome) && !MountainSnow.steepRock(face)) {
                        out[i] = -1;
                     } else {
                        double score = field.score(i, y);
                        if (!feather) {
                           out[i] = (byte)(score >= 0.0 ? 2 : 0);
                        } else {
                           float depth = field.depth(i, y);
                           int step = SnowModel.step(seed, x0 + lx, z0 + lz, heights, gx, gz, face, score, depth);
                           if (step == 1) {
                              out[i] = (byte)(2 + Math.max(0, Math.min(3, SnowModel.drop(heights, gx, gz) - 1)));
                           } else if (step == 0 && score >= 0.0 && SnowModel.snowGround(depth, face, SnowModel.ledge(seed, x0 + lx, z0 + lz))) {
                              out[i] = 2;
                           }
                        }
                     }
                  }
               }

               return out;
            }
         } else {
            return null;
         }
      }

      private boolean snowy(int x, int y, int z, Holder<Biome> biome) {
         int model = MountainSnow.waterBiome(biome) ? 0 : this.snowGround(x, z);
         this.snowDeep = Math.max(1, model);
         if (model != -1) {
            return model > 0;
         } else {
            return FarGround.TILE.get().kept != null
               ? false
               : MountainSnow.active(WorldLock.activeSettings())
                  && !MountainSnow.waterBiome(biome)
                  && (y > this.snowPossible || ((Biome)biome.value()).coldEnoughToSnow(this.at.set(x, y, z)))
                  && (this.step > 0 ? StillLifeClimateBridge.quickSnowLineDistance(x, y, z) : StillLifeClimateBridge.snowLineDistance(x, y, z)) > FarGround.SNOW_FROM;
         }
      }

      private boolean bareOfSnow(int x, int y, int z, Holder<Biome> biome) {
         return FarGround.TILE.get().kept != null
            ? !MountainSnow.glacier(biome) && !MountainSnow.waterBiome(biome) && this.snowGround(x, z) == 0
            : MountainSnow.active(WorldLock.activeSettings())
               && !MountainSnow.glacier(biome)
               && !MountainSnow.keepsOwnSurface(biome)
               && !MountainSnow.waterBiome(biome)
               && StillLifeClimateBridge.snowLineDistance(x, y, z) < -FarGround.SNOW_FROM - 60.0;
      }

      private Strata.Column rock(int x, int z) {
         if (GroundCover.deep() && this.level.dimension() == Level.OVERWORLD) {
            DeepRock.world(this.level.getSeaLevel(), this.level.getMaxBuildHeight());
            if (DeepRock.ctx == null) {
               DeepRock.ctx = (GeneratorContext)this.gen.generatorContext().orElse(null);
            }

            return DeepRock.ctx == null ? null : GroundCover.column(this.level.getSeed(), x, z);
         } else {
            return null;
         }
      }

      private final class Around extends ProtoChunk {
         private ChunkPos pos = ChunkPos.ZERO;

         Around(Registry<Biome> biomes) {
            super(ChunkPos.ZERO, UpgradeData.EMPTY, Column.this.level, biomes, null);
         }

         void at(int x, int z) {
            if (this.pos.x != x >> 4 || this.pos.z != z >> 4) {
               this.pos = new ChunkPos(x >> 4, z >> 4);
            }
         }

         public ChunkPos getPos() {
            return this.pos;
         }

         public int getHeight(Types type, int x, int z) {
            return Column.this.gen
                  .getBaseHeight(this.pos.getMinBlockX() + (x & 15), this.pos.getMinBlockZ() + (z & 15), type, Column.this.level, Column.this.random)
               - (type.isOpaque().test(Blocks.WATER.defaultBlockState()) ? 1 : 0);
         }

         public Cell[] freeterraforged$getOrCreateChunkCells(GeneratorContext context) {
            return null;
         }
      }
   }

   /** A column: y is its highest solid block, top the highest block with its water. under: its blocks downwards from y; drawn: the same with the rock layers that show. */
   public static record Ground(long key, int y, int top, BlockState[] under, BlockState[] drawn) {
   }

   private static final class Kept {
      final Object generator;
      final AtomicReferenceArray<FarGround.BiomeAt> biomes = new AtomicReferenceArray<>(262144);
      final AtomicReferenceArray<FarGround.Ground> grounds = new AtomicReferenceArray<>(65536);
      final AtomicReferenceArray<FarGround.Chunk> chunks = new AtomicReferenceArray<>(
         Runtime.getRuntime().maxMemory() > 8589934592L ? 16384 : (Runtime.getRuntime().maxMemory() > 3221225472L ? 4096 : 2048)
      );
      final AtomicReferenceArray<FarGround.Snow> snows = new AtomicReferenceArray<>(4096);

      Kept(Object generator) {
         this.generator = generator;
      }
   }

   public interface Shape {
      boolean shapes(int var1, int var2);

      int solid(int var1, int var2, int var3);
   }

   private static record Snow(long key, byte[] ground) {
   }

   private static final class Tile {
      boolean whole;
      final FarGround.Ground[] window = new FarGround.Ground[4096];
      FarGround.Kept windowOf;
      boolean windowWhole;
      LookupScope exact;
      FarGround.Kept kept;
   }
}
