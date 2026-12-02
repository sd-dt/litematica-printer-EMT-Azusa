package me.aleksilassila.litematica.printer.printer.verifier;

import com.google.common.collect.HashMultimap;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.UnmodifiableIterator;
import fi.dy.masa.litematica.config.Configs.Generic;
import fi.dy.masa.litematica.config.Configs.InfoOverlays;
import fi.dy.masa.litematica.config.Configs.Visuals;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.schematic.placement.SubRegionPlacement.RequiredEnabled;
import fi.dy.masa.litematica.schematic.verifier.SchematicVerifier;
import fi.dy.masa.litematica.schematic.verifier.SchematicVerifier.BlockMismatch;
import fi.dy.masa.litematica.schematic.verifier.SchematicVerifier.MismatchRenderPos;
import fi.dy.masa.litematica.schematic.verifier.SchematicVerifier.MismatchType;
import fi.dy.masa.litematica.selection.Box;
import fi.dy.masa.litematica.util.BlockInfoListType;
import fi.dy.masa.litematica.util.IgnoreBlockRegistry;
import fi.dy.masa.litematica.util.ItemUtils;
import fi.dy.masa.litematica.util.PositionUtils;
import fi.dy.masa.litematica.util.WorldUtils;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.gui.Message.MessageType;
import fi.dy.masa.malilib.interfaces.ICompletionListener;
import fi.dy.masa.malilib.util.StringUtils;
import fi.dy.masa.malilib.util.game.BlockUtils;
import fi.dy.masa.malilib.util.position.IntBoundingBox;
import fi.dy.masa.malilib.util.position.LayerRange;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntIterator;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import me.aleksilassila.litematica.printer.Reference;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.BlockPos.MutableBlockPos;
import net.minecraft.core.Direction.Axis;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.apache.commons.lang3.tuple.Pair;
import org.jetbrains.annotations.Nullable;

public class OptimizedSchematicVerifier extends SchematicVerifier implements VerifierDataView {
   private static final long SNAPSHOT_BUDGET_NS = 3000000L;
   private static final long RECHECK_BUDGET_NS = 1500000L;
   private static final int JOB_QUEUE_CAPACITY = 32;
   private static final int NEAREST_OVERSAMPLE = 2;
   private static final BlockState AIR = Blocks.AIR.defaultBlockState();
   private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
   private final List<OptimizedSchematicVerifier.Entry> entries = new ArrayList<>();
   private final Map<OptimizedSchematicVerifier.Entry, Integer> entryIndex = new HashMap<>();
   private final Int2IntOpenHashMap entryCounts = new Int2IntOpenHashMap();
   private final IntOpenHashSet ignoredEntries = new IntOpenHashSet();
   private final HashSet<Pair<BlockState, BlockState>> ignoredPairs = new HashSet<>();
   private final int[] typeEffective = new int[MismatchType.values().length];
   private final Long2ObjectOpenHashMap<OptimizedSchematicVerifier.ChunkData> byChunk = new Long2ObjectOpenHashMap();
   private final Long2IntOpenHashMap mismatchByPos = new Long2IntOpenHashMap();
   private final Object2IntOpenHashMap<BlockState> correctStateCounts = new Object2IntOpenHashMap();
   private int correctStatesCount;
   private int schematicBlocks;
   private int clientBlocks;
   private final Set<MismatchType> selectedCategories = new HashSet<>();
   private final HashMultimap<MismatchType, BlockMismatch> selectedEntries = HashMultimap.create();
   private volatile List<MismatchRenderPos> mismatchPositionsForRender = new ArrayList<>();
   private volatile List<BlockPos> mismatchBlockPositionsForRender = new ArrayList<>();
   private final List<BlockPos>[] closestByType = new List[MismatchType.values().length];
   private final ArrayBlockingQueue<OptimizedSchematicVerifier.ChunkJob> jobQueue = new ArrayBlockingQueue<>(32);
   private final ConcurrentLinkedQueue<OptimizedSchematicVerifier.ChunkJob> overflowJobs = new ConcurrentLinkedQueue<>();
   private final LongOpenHashSet pendingChunks = new LongOpenHashSet();
   private int totalChunks;
   private volatile boolean scanStarted;
   private volatile boolean scanActive;
   private volatile boolean scanDone;
   private volatile boolean allDispatched;
   private volatile boolean workerRunning;
   private volatile Thread scanWorker;
   private volatile int scanSerial;
   private volatile long[] pendingSnapshot = new long[0];
   private volatile int renderMinY;
   private volatile int renderMaxY;
   @Nullable
   private ClientLevel worldClient;
   @Nullable
   private WorldSchematic worldSchematic;
   @Nullable
   private SchematicPlacement schematicPlacement;
   @Nullable
   private IgnoreBlockRegistry ignoreRegistry;
   @Nullable
   private UUID ownerHashId;
   @Nullable
   private ResourceKey<Level> boundDimension;
   private volatile boolean geometryDirty;
   private final LongOpenHashSet recheckQueue = new LongOpenHashSet();
   private final LongOpenHashSet deferredRechecks = new LongOpenHashSet();
   private static final long DEFERRED_RETRY_BUDGET_NS = 500000L;
   private long lastDeferredRetryGameTime = 0L;
   private boolean overlayRefreshPending;
   private long lastOverlayRefreshGameTime = 0L;
   private final Set<BlockState> iconStatesSchematic = ConcurrentHashMap.newKeySet();
   private final Set<BlockState> iconStatesClient = ConcurrentHashMap.newKeySet();
   private int areaMinX = Integer.MIN_VALUE;
   private int areaMaxX = Integer.MAX_VALUE;
   private int areaMinZ = Integer.MIN_VALUE;
   private int areaMaxZ = Integer.MAX_VALUE;
   private volatile int[][] schematicBoxes = new int[0][];

   public OptimizedSchematicVerifier() {
      for (int var1 = 0; var1 < this.closestByType.length; var1++) {
         this.closestByType[var1] = new ArrayList<>();
      }
   }

   public void startVerification(ClientLevel var1, WorldSchematic var2, SchematicPlacement var3, ICompletionListener var4) {
      UUID var5 = var3.getHashId();
      this.ownerHashId = var5;
      super.startVerification(var1, var2, var3, var4);
      this.worldClient = var1;
      this.boundDimension = var1.dimension();
      this.worldSchematic = var2;
      this.schematicPlacement = var3;
      this.ignoreRegistry = new IgnoreBlockRegistry();
      OptimizedSchematicVerifier.BlockUtilsWarmup.warmup();
      this.lock.writeLock().lock();

      try {
         this.pendingChunks.clear();

         for (ChunkPos var7 : var3.getTouchedChunks(RequiredEnabled.ANY)) {
            this.pendingChunks.add(chunkPosToLong(var7));
         }

         this.totalChunks = this.pendingChunks.size();
      } finally {
         this.lock.writeLock().unlock();
      }

      this.recomputeAreaBounds();
      this.recomputeSchematicBoxes();
      this.recomputeRenderExtent();
      this.rebuildPendingSnapshot();
      this.scanDone = false;
      this.allDispatched = false;
      this.scanSerial++;
      this.scanStarted = true;
      this.scanActive = true;
      this.startWorker();
      this.updateRequiredChunksStringList();
      this.ownerHashId = var5;
      VerifierRegistry.put(this.ownerHashId, this);
   }

   public void resume() {
      if (this.scanStarted && !this.finished) {
         this.scanActive = true;
         if (this.scanWorker == null) {
            this.startWorker();
         }
      }
   }

   public void stopVerification() {
      this.scanActive = false;
      this.stopWorker();
   }

   public void reset() {
      this.stopWorker();
      this.scanSerial++;
      VerifierRegistry.remove(this.ownerHashId);
      this.ownerHashId = null;
      super.reset();
      this.lock.writeLock().lock();

      try {
         this.entries.clear();
         this.entryIndex.clear();
         this.entryCounts.clear();
         this.ignoredEntries.clear();
         Arrays.fill(this.typeEffective, 0);
         this.byChunk.clear();
         this.mismatchByPos.clear();
         this.correctStateCounts.clear();
         this.recheckQueue.clear();
         this.deferredRechecks.clear();
         this.jobQueue.clear();
         this.overflowJobs.clear();
         this.iconStatesSchematic.clear();
         this.iconStatesClient.clear();
         this.pendingChunks.clear();
         this.pendingSnapshot = new long[0];
         this.schematicBoxes = new int[0][];
         this.selectedCategories.clear();
         this.selectedEntries.clear();
         this.mismatchPositionsForRender = new ArrayList<>();
         this.mismatchBlockPositionsForRender = new ArrayList<>();

         for (List var4 : this.closestByType) {
            var4.clear();
         }

         this.infoHudLines.clear();
      } finally {
         this.lock.writeLock().unlock();
      }

      this.correctStatesCount = 0;
      this.schematicBlocks = 0;
      this.clientBlocks = 0;
      this.totalChunks = 0;
      this.worldClient = null;
      this.worldSchematic = null;
      this.schematicPlacement = null;
      this.ignoreRegistry = null;
      this.boundDimension = null;
      this.scanStarted = false;
      this.scanActive = false;
      this.scanDone = false;
      this.allDispatched = false;
   }

   private void recomputeAreaBounds() {
      int var1 = Integer.MAX_VALUE;
      int var2 = Integer.MIN_VALUE;
      int var3 = Integer.MAX_VALUE;
      int var4 = Integer.MIN_VALUE;
      LongIterator var5 = this.pendingChunks.iterator();

      while (var5.hasNext()) {
         long var6 = var5.nextLong();
         var1 = Math.min(var1, chunkX(var6));
         var2 = Math.max(var2, chunkX(var6));
         var3 = Math.min(var3, chunkZ(var6));
         var4 = Math.max(var4, chunkZ(var6));
      }

      if (var1 > var2) {
         this.areaMinX = Integer.MIN_VALUE;
         this.areaMaxX = Integer.MAX_VALUE;
         this.areaMinZ = Integer.MIN_VALUE;
         this.areaMaxZ = Integer.MAX_VALUE;
      } else {
         this.areaMinX = (var1 << 4) - 16;
         this.areaMaxX = (var2 << 4) + 31;
         this.areaMinZ = (var3 << 4) - 16;
         this.areaMaxZ = (var4 << 4) + 31;
      }
   }

   private void recomputeRenderExtent() {
      int var1 = Integer.MAX_VALUE;
      int var2 = Integer.MIN_VALUE;
      UnmodifiableIterator var3 = this.schematicPlacement.getSubRegionBoxes(RequiredEnabled.ANY).values().iterator();

      while (var3.hasNext()) {
         Box var4 = (Box)var3.next();
         var1 = Math.min(var1, Math.min(var4.getPos1().getY(), var4.getPos2().getY()));
         var2 = Math.max(var2, Math.max(var4.getPos1().getY(), var4.getPos2().getY()));
      }

      if (var1 > var2) {
         this.renderMinY = this.worldClient != null ? this.worldClient.getMinY() : -64;
         this.renderMaxY = this.worldClient != null ? this.worldClient.getMaxY() : 320;
      } else {
         this.renderMinY = var1;
         this.renderMaxY = var2 + 1;
      }
   }

   private void rebuildPendingSnapshot() {
      long[] var1 = new long[this.pendingChunks.size()];
      int var2 = 0;
      LongIterator var3 = this.pendingChunks.iterator();

      while (var3.hasNext()) {
         var1[var2++] = var3.nextLong();
      }

      this.pendingSnapshot = var1;
   }

   private void recomputeSchematicBoxes() {
      ImmutableCollection var1 = this.schematicPlacement.getSubRegionBoxes(RequiredEnabled.ANY).values();
      int[][] var2 = new int[var1.size()][];
      int var3 = 0;
      UnmodifiableIterator var4 = var1.iterator();

      while (var4.hasNext()) {
         Box var5 = (Box)var4.next();
         BlockPos var6 = var5.getPos1();
         BlockPos var7 = var5.getPos2();
         var2[var3++] = new int[]{
            Math.min(var6.getX(), var7.getX()),
            Math.min(var6.getY(), var7.getY()),
            Math.min(var6.getZ(), var7.getZ()),
            Math.max(var6.getX(), var7.getX()),
            Math.max(var6.getY(), var7.getY()),
            Math.max(var6.getZ(), var7.getZ())
         };
      }

      this.schematicBoxes = var2;
   }

   private boolean inSchematicBoxes(int var1, int var2, int var3) {
      for (int[] var7 : this.schematicBoxes) {
         if (var1 >= var7[0] && var1 <= var7[3] && var2 >= var7[1] && var2 <= var7[4] && var3 >= var7[2] && var3 <= var7[5]) {
            return true;
         }
      }

      return false;
   }

   private void startWorker() {
      this.stopWorker();
      this.scanWorker = new Thread(this::workerLoop, "litematica-printer-schematic-verifier");
      this.scanWorker.setDaemon(true);
      this.workerRunning = true;
      this.scanWorker.start();
   }

   private void stopWorker() {
      this.workerRunning = false;
      Thread var1 = this.scanWorker;
      this.scanWorker = null;
      if (var1 != null) {
         var1.interrupt();
      }
   }

   public boolean isActive() {
      return this.scanActive;
   }

   public boolean isPaused() {
      return this.scanStarted && !this.scanActive && !this.finished;
   }

   public boolean isFinished() {
      return this.finished;
   }

   public int getTotalChunks() {
      return this.totalChunks;
   }

   public int getUnseenChunks() {
      return this.pendingChunks.size();
   }

   public long[] getPendingSnapshot() {
      return this.pendingSnapshot;
   }

   public boolean isScanStarted() {
      return this.scanStarted;
   }

   public int getRenderMinY() {
      return this.renderMinY;
   }

   public int getRenderMaxY() {
      return this.renderMaxY;
   }

   public int getSchematicTotalBlocks() {
      this.lock.readLock().lock();

      int var1;
      try {
         var1 = this.schematicBlocks;
      } finally {
         this.lock.readLock().unlock();
      }

      return var1;
   }

   public int getRealWorldTotalBlocks() {
      this.lock.readLock().lock();

      int var1;
      try {
         var1 = this.clientBlocks;
      } finally {
         this.lock.readLock().unlock();
      }

      return var1;
   }

   public int getCorrectStatesCount() {
      this.lock.readLock().lock();

      int var1;
      try {
         var1 = this.correctStatesCount;
      } finally {
         this.lock.readLock().unlock();
      }

      return var1;
   }

   public int getMissingBlocks() {
      return this.effectiveCount(MismatchType.MISSING);
   }

   public int getExtraBlocks() {
      return this.effectiveCount(MismatchType.EXTRA);
   }

   public int getMismatchedBlocks() {
      return this.effectiveCount(MismatchType.WRONG_BLOCK);
   }

   public int getMismatchedStates() {
      return this.effectiveCount(MismatchType.WRONG_STATE);
   }

   public int getDiffBlocks() {
      return this.effectiveCount(MismatchType.DIFF_BLOCK);
   }

   private int effectiveCount(MismatchType var1) {
      this.lock.readLock().lock();

      int var2;
      try {
         var2 = this.typeEffective[var1.ordinal()];
      } finally {
         this.lock.readLock().unlock();
      }

      return var2;
   }

   public Object2IntOpenHashMap<BlockState> getCorrectStates() {
      this.lock.readLock().lock();

      Object2IntOpenHashMap var1;
      try {
         var1 = new Object2IntOpenHashMap(this.correctStateCounts);
      } finally {
         this.lock.readLock().unlock();
      }

      return var1;
   }

   private static int packLocal(int var0, int var1, int var2) {
      return (var1 + 2048 & 8191) << 8 | (var2 & 15) << 4 | var0 & 15;
   }

   private static long chunkKey(int var0, int var1) {
      return packChunkPos(var0 >> 4, var1 >> 4);
   }

   private static long packChunkPos(int var0, int var1) {
      return (long)var1 << 32 | (long)var0 & 4294967295L;
   }

   static int chunkX(long var0) {
      return (int)var0;
   }

   static int chunkZ(long var0) {
      return (int)(var0 >> 32);
   }

   private static long toWorldPacked(long var0, int var2) {
      return BlockPos.asLong((chunkX(var0) << 4) + (var2 & 15), (var2 >> 8) - 2048, (chunkZ(var0) << 4) + (var2 >> 4 & 15));
   }

   private void record(MismatchType var1, BlockState var2, BlockState var3, int var4, int var5, int var6) {
      Pair var7 = Pair.of(var2, var3);
      OptimizedSchematicVerifier.Entry var8 = new OptimizedSchematicVerifier.Entry(var1, var7);
      Integer var9 = this.entryIndex.get(var8);
      int var10;
      if (var9 == null) {
         this.entries.add(var8);
         var10 = this.entries.size();
         this.entryIndex.put(var8, var10);
         this.entryCounts.put(var10, 0);
      } else {
         var10 = var9;
      }

      this.entryCounts.addTo(var10, 1);
      this.typeEffective[var1.ordinal()]++;
      long var11 = chunkKey(var4, var6);
      OptimizedSchematicVerifier.ChunkData var13 = (OptimizedSchematicVerifier.ChunkData)this.byChunk
         .computeIfAbsent(var11, var0 -> new OptimizedSchematicVerifier.ChunkData());
      int var14 = packLocal(var4, var5, var6);
      ((IntOpenHashSet)var13.byEntry.computeIfAbsent(var10, var0 -> new IntOpenHashSet())).add(var14);
      var13.reverse.put(var14, var10);
      this.mismatchByPos.put(BlockPos.asLong(var4, var5, var6), var10);
   }

   private int unrecord(long var1) {
      int var3 = this.mismatchByPos.remove(var1);
      if (var3 == 0) {
         return 0;
      } else {
         OptimizedSchematicVerifier.Entry var4 = this.entries.get(var3 - 1);
         int var5 = BlockPos.getX(var1);
         int var6 = BlockPos.getY(var1);
         int var7 = BlockPos.getZ(var1);
         OptimizedSchematicVerifier.ChunkData var8 = (OptimizedSchematicVerifier.ChunkData)this.byChunk.get(chunkKey(var5, var7));
         if (var8 != null) {
            int var9 = packLocal(var5, var6, var7);
            IntOpenHashSet var10 = (IntOpenHashSet)var8.byEntry.get(var3);
            if (var10 != null) {
               var10.rem(var9);
               if (var10.isEmpty()) {
                  var8.byEntry.remove(var3);
               }
            }

            var8.reverse.remove(var9);
         }

         int var11 = this.entryCounts.get(var3);
         if (var11 > 0) {
            this.entryCounts.put(var3, var11 - 1);
            if (!this.ignoredEntries.contains(var3)) {
               this.typeEffective[var4.type.ordinal()]--;
            }
         }

         return var3;
      }
   }

   @Nullable
   private MismatchType classify(BlockState var1, BlockState var2) {
      if (var1.isAir()) {
         if (Visuals.IGNORE_EXISTING_FLUIDS.getBooleanValue() && var2.liquid()) {
            return null;
         } else {
            return this.ignoreRegistry != null && this.ignoreRegistry.hasBlock(var2.getBlock()) ? null : MismatchType.EXTRA;
         }
      } else if (var2.isAir()) {
         return MismatchType.MISSING;
      } else if (var1.getBlock() != var2.getBlock()) {
         if (Generic.ENABLE_DIFFERENT_BLOCKS.getBooleanValue() && BlockUtils.isInSameGroup(var1, var2)) {
            return BlockUtils.matchPropertiesOnly(var1, var2) ? MismatchType.DIFF_BLOCK : MismatchType.WRONG_STATE;
         } else {
            return MismatchType.WRONG_BLOCK;
         }
      } else {
         return MismatchType.WRONG_STATE;
      }
   }

   private void checkStates(MutableBlockPos var1, BlockState var2, BlockState var3) {
      this.checkStates(var1, var2, var3, true);
   }

   private void checkStates(MutableBlockPos var1, BlockState var2, BlockState var3, boolean var4) {
      this.iconStatesSchematic.add(var2);
      this.iconStatesClient.add(var3);
      if (var3 == var2 || var3.isAir() && var2.isAir()) {
         if (var4) {
            this.correctStateCounts.addTo(var3, 1);
            if (!var2.isAir()) {
               this.correctStatesCount++;
            }
         }
      } else {
         Pair var5 = Pair.of(var2, var3);
         if (!this.ignoredPairs.contains(var5)) {
            MismatchType var6 = this.classify(var2, var3);
            if (var6 != null) {
               this.record(var6, var2, var3, var1.getX(), var1.getY(), var1.getZ());
            }
         }
      }
   }

   public boolean isBoundToCurrentDimension() {
      Minecraft var1 = Minecraft.getInstance();
      return this.boundDimension != null && var1.level != null && var1.level.dimension() == this.boundDimension;
   }

   public void rebindPlacement(SchematicPlacement var1) {
      this.schematicPlacement = var1;
      this.geometryDirty = true;
   }

   public boolean execute(ProfilerFiller var1) {
      if (!this.isBoundToCurrentDimension()) {
         return false;
      } else {
         Minecraft var2 = Minecraft.getInstance();
         if (this.worldClient != var2.level) {
            this.worldClient = var2.level;
         }

         if (this.geometryDirty) {
            this.geometryDirty = false;
            this.recomputeAreaBounds();
            this.recomputeSchematicBoxes();
            this.recomputeRenderExtent();
         }

         WorldSchematic var3 = SchematicWorldHandler.getSchematicWorld();
         if (var3 != null && this.worldSchematic != var3) {
            this.worldSchematic = var3;
         }

         if (this.scanStarted && this.scanActive && !this.scanDone) {
            this.dispatchSnapshots(System.nanoTime() + 3000000L);
         }

         if (this.finished || this.scanDone) {
            this.processRechecks(System.nanoTime() + 1500000L);
         }

         this.drainIconWarmups();
         if (this.scanDone && !this.finished && this.pendingChunks.isEmpty() && this.jobQueue.isEmpty() && this.overflowJobs.isEmpty()) {
            this.finished = true;
            this.scanStarted = false;
            this.scanActive = false;
            this.notifyListener();
         }

         if (this.scanStarted && !this.finished && (!this.selectedCategories.isEmpty() || !this.selectedEntries.isEmpty())) {
            long var4 = this.worldClient != null ? this.worldClient.getGameTime() : 0L;
            if (var4 >= this.lastOverlayRefreshGameTime + 20L) {
               this.updateMismatchOverlays();
               this.lastOverlayRefreshGameTime = var4;
            }
         }

         return false;
      }
   }

   private static long chunkPosToLong(ChunkPos var0) {
      return var0.pack();
   }

   private boolean neighborsLoaded(long var1) {
      for (int var3 = chunkX(var1) - 1; var3 <= chunkX(var1) + 1; var3++) {
         for (int var4 = chunkZ(var1) - 1; var4 <= chunkZ(var1) + 1; var4++) {
            if (this.worldClient == null || !WorldUtils.isClientChunkLoaded(this.worldClient, var3, var4)) {
               return false;
            }
         }
      }

      return true;
   }

   private void dispatchSnapshots(long var1) {
      while (!this.overflowJobs.isEmpty() && this.jobQueue.offer(this.overflowJobs.peek())) {
         this.overflowJobs.poll();
      }

      LongIterator var3 = this.pendingChunks.iterator();
      boolean var4 = false;

      while (var3.hasNext() && System.nanoTime() < var1) {
         long var5 = var3.nextLong();
         int var7 = chunkX(var5);
         int var8 = chunkZ(var5);
         if (this.neighborsLoaded(var5) && this.worldSchematic != null && this.worldSchematic.getChunkSource().hasChunk(var7, var8)) {
            ArrayList var9 = new ArrayList();
            UnmodifiableIterator var10 = this.schematicPlacement.getBoxesWithinChunk(var7, var8).values().iterator();

            while (var10.hasNext()) {
               IntBoundingBox var11 = (IntBoundingBox)var10.next();
               var9.add(this.clipToRenderLayers(var11));
            }

            OptimizedSchematicVerifier.SectionSnapshot var16 = copySections(this.worldClient.getChunk(var7, var8));
            OptimizedSchematicVerifier.SectionSnapshot var12 = copySections(this.worldSchematic.getChunk(var7, var8));

            for (IntBoundingBox var14 : (java.util.Collection<IntBoundingBox>)var9) {
               OptimizedSchematicVerifier.ChunkJob var15 = new OptimizedSchematicVerifier.ChunkJob(var14, var16, var12, this.scanSerial);
               if (!this.jobQueue.offer(var15)) {
                  this.overflowJobs.add(var15);
               }
            }

            var3.remove();
            var4 = true;
         }
      }

      if (var4) {
         this.updateRequiredChunksStringList();
         this.rebuildPendingSnapshot();
      }

      if (this.pendingChunks.isEmpty()) {
         this.allDispatched = true;
      }
   }

   private IntBoundingBox clipToRenderLayers(IntBoundingBox var1) {
      if (this.schematicPlacement.getSchematicVerifierType() != BlockInfoListType.RENDER_LAYERS) {
         return var1;
      } else {
         LayerRange var2 = DataManager.getRenderLayerRange();
         Axis var3 = var2.getAxis();
         int var4 = var3 == Axis.X ? Math.max(var1.minX(), var2.getMinLayerBoundary()) : var1.minX();
         int var5 = var3 == Axis.Y ? Math.max(var1.minY(), var2.getMinLayerBoundary()) : var1.minY();
         int var6 = var3 == Axis.Z ? Math.max(var1.minZ(), var2.getMinLayerBoundary()) : var1.minZ();
         int var7 = var3 == Axis.X ? Math.min(var1.maxX(), var2.getMaxLayerBoundary()) : var1.maxX();
         int var8 = var3 == Axis.Y ? Math.min(var1.maxY(), var2.getMaxLayerBoundary()) : var1.maxY();
         int var9 = var3 == Axis.Z ? Math.min(var1.maxZ(), var2.getMaxLayerBoundary()) : var1.maxZ();
         return new IntBoundingBox(var4, var5, var6, var7, var8, var9);
      }
   }

   private static OptimizedSchematicVerifier.SectionSnapshot copySections(ChunkAccess var0) {
      LevelChunkSection[] var1 = var0.getSections();
      LevelChunkSection[] var2 = new LevelChunkSection[var1.length];

      for (int var3 = 0; var3 < var1.length; var3++) {
         LevelChunkSection var4 = var1[var3];
         var2[var3] = var4 != null && !var4.hasOnlyAir() ? var4.copy() : null;
      }

      return new OptimizedSchematicVerifier.SectionSnapshot(var2, var0.getMinY());
   }

   private void workerLoop() {
      while (this.workerRunning) {
         OptimizedSchematicVerifier.ChunkJob var1;
         try {
            var1 = this.jobQueue.poll(100L, TimeUnit.MILLISECONDS);
         } catch (InterruptedException var4) {
            break;
         }

         if (var1 != null) {
            if (var1.serial == this.scanSerial) {
               try {
                  this.verifyJob(var1);
               } catch (Throwable var3) {
                  Reference.LOGGER.error("Schematic verifier job failed", var3);
               }

               if (!this.workerRunning && var1.nextY <= var1.box.maxY() && !this.jobQueue.offer(var1)) {
                  this.overflowJobs.add(var1);
               }
            }
         } else {
            if (!this.allDispatched || !this.overflowJobs.isEmpty()) {
               continue;
            }
            break;
         }
      }

      if (this.workerRunning && Thread.currentThread() == this.scanWorker) {
         if (this.allDispatched && this.overflowJobs.isEmpty() && this.jobQueue.isEmpty()) {
            this.scanDone = true;
         }

         this.workerRunning = false;
      }
   }

   private void verifyJob(OptimizedSchematicVerifier.ChunkJob var1) {
      IntBoundingBox var2 = var1.box;
      MutableBlockPos var3 = new MutableBlockPos();
      int var4 = var1.nextY;

      while (var4 <= var2.maxY()) {
         if (!this.workerRunning || Thread.currentThread() != this.scanWorker) {
            return;
         }

         int var5 = Math.min(var2.maxY(), var4 | 15);
         this.lock.writeLock().lock();

         try {
            for (int var6 = var4; var6 <= var5; var6++) {
               for (int var7 = var2.minZ(); var7 <= var2.maxZ(); var7++) {
                  for (int var8 = var2.minX(); var8 <= var2.maxX(); var8++) {
                     BlockState var9 = stateAt(var1.schematic, var8, var6, var7);
                     BlockState var10 = stateAt(var1.client, var8, var6, var7);
                     var3.set(var8, var6, var7);
                     this.checkStates(var3, var9, var10);
                     if (!var9.isAir()) {
                        this.schematicBlocks++;
                     }

                     if (!var10.isAir()) {
                        this.clientBlocks++;
                     }
                  }
               }
            }

            var1.nextY = var5 + 1;
         } finally {
            this.lock.writeLock().unlock();
         }

         var4 = var5 + 1;
      }
   }

   private static BlockState stateAt(OptimizedSchematicVerifier.SectionSnapshot var0, int var1, int var2, int var3) {
      int var4 = var2 - var0.minY >> 4;
      if (var4 >= 0 && var4 < var0.sections.length) {
         LevelChunkSection var5 = var0.sections[var4];
         return var5 == null ? AIR : var5.getBlockState(var1 & 15, var2 & 15, var3 & 15);
      } else {
         return AIR;
      }
   }

   public void markBlockChanged(BlockPos var1) {
      if (this.isBoundToCurrentDimension()) {
         int var2 = var1.getX();
         int var3 = var1.getZ();
         if (var2 >= this.areaMinX && var2 <= this.areaMaxX && var3 >= this.areaMinZ && var3 <= this.areaMaxZ) {
            this.recheckQueue.add(var1.asLong());
         }
      }
   }

   private void drainIconWarmups() {
      if (this.worldClient != null && this.worldSchematic != null) {
         Minecraft var1 = Minecraft.getInstance();
         if (var1.player != null) {
            BlockPos var2 = var1.player.blockPosition();
            int var3 = 512;

            for (Iterator var4 = this.iconStatesSchematic.iterator(); var4.hasNext() && var3 > 0; var3--) {
               BlockState var5 = (BlockState)var4.next();
               var4.remove();

               try {
                  ItemUtils.setItemForBlock(this.worldSchematic, var2, var5);
               } catch (Throwable var8) {
                  Reference.LOGGER.error("Schematic verifier icon warmup failed", var8);
               }
            }

            for (Iterator var9 = this.iconStatesClient.iterator(); var9.hasNext() && var3 > 0; var3--) {
               BlockState var10 = (BlockState)var9.next();
               var9.remove();

               try {
                  ItemUtils.setItemForBlock(this.worldClient, var2, var10);
               } catch (Throwable var7) {
                  Reference.LOGGER.error("Schematic verifier icon warmup failed", var7);
               }
            }
         }
      }
   }

   private void processRechecks(long var1) {
      if ((!this.recheckQueue.isEmpty() || !this.deferredRechecks.isEmpty()) && this.worldClient != null && this.worldSchematic != null) {
         ClientLevel var3 = this.worldClient;
         WorldSchematic var4 = this.worldSchematic;
         boolean var5 = false;
         if (this.drainRechecks(this.recheckQueue, var3, var4, var1, false)) {
            var5 = true;
         }

         if (!this.deferredRechecks.isEmpty()) {
            long var6 = var3.getGameTime();
            if (var6 >= this.lastDeferredRetryGameTime + 20L) {
               this.lastDeferredRetryGameTime = var6;
               if (this.drainRechecks(this.deferredRechecks, var3, var4, System.nanoTime() + 500000L, true)) {
                  var5 = true;
               }
            }
         }

         if (var5) {
            this.overlayRefreshPending = true;
         }

         if (this.overlayRefreshPending) {
            long var8 = var3.getGameTime();
            if (this.recheckQueue.isEmpty() && this.deferredRechecks.isEmpty() || var8 >= this.lastOverlayRefreshGameTime + 10L) {
               this.updateMismatchOverlays();
               this.overlayRefreshPending = false;
               this.lastOverlayRefreshGameTime = var8;
            }
         }
      }
   }

   private boolean drainRechecks(LongOpenHashSet var1, ClientLevel var2, WorldSchematic var3, long var4, boolean var6) {
      boolean var7 = false;
      LongIterator var8 = var1.iterator();

      while (var8.hasNext() && System.nanoTime() < var4) {
         long var9 = var8.nextLong();
         int var11 = BlockPos.getX(var9);
         int var12 = BlockPos.getY(var9);
         int var13 = BlockPos.getZ(var9);
         if (!this.inSchematicBoxes(var11, var12, var13)) {
            var8.remove();
         } else if (var2.hasChunk(var11 >> 4, var13 >> 4) && var3.hasChunk(var11 >> 4, var13 >> 4)) {
            BlockState var14 = var3.getBlockState(new BlockPos(var11, var12, var13));
            BlockState var15 = var2.getBlockState(new BlockPos(var11, var12, var13));
            this.lock.writeLock().lock();

            try {
               int var16 = this.unrecord(var9);
               if (var16 != 0 && !var15.isAir() && ((BlockState)this.entries.get(var16 - 1).pair.getRight()).isAir()) {
                  this.clientBlocks++;
               }

               MutableBlockPos var17 = new MutableBlockPos();
               var17.set(var11, var12, var13);
               this.checkStates(var17, var14, var15, var16 != 0);
            } finally {
               this.lock.writeLock().unlock();
            }

            var8.remove();
            var7 = true;
         } else if (var11 < this.areaMinX || var11 > this.areaMaxX || var13 < this.areaMinZ || var13 > this.areaMaxZ) {
            var8.remove();
         } else if (!var6) {
            var8.remove();
            this.deferredRechecks.add(var9);
         }
      }

      return var7;
   }

   public void ignoreStateMismatch(BlockMismatch var1) {
      this.ignoreStateMismatch(var1, true);
   }

   private void ignoreStateMismatch(BlockMismatch var1, boolean var2) {
      Pair var3 = Pair.of(var1.stateExpected(), var1.stateFound());
      this.lock.writeLock().lock();

      try {
         if (this.ignoredPairs.add(var3)) {
            Integer var4 = this.entryIndex.get(new OptimizedSchematicVerifier.Entry(var1.mismatchType(), var3));
            if (var4 != null) {
               this.ignoredEntries.add(var4);
               this.typeEffective[var1.mismatchType().ordinal()] -= this.entryCounts.get(var4);
            }

            this.selectedEntries.remove(var1.mismatchType(), var1);
         }
      } finally {
         this.lock.writeLock().unlock();
      }

      if (var2) {
         this.updateMismatchOverlays();
      }
   }

   public void addIgnoredStateMismatches(Collection<BlockMismatch> var1) {
      for (BlockMismatch var3 : var1) {
         this.ignoreStateMismatch(var3, false);
      }

      this.updateMismatchOverlays();
   }

   public void resetIgnoredStateMismatches() {
      this.lock.writeLock().lock();

      try {
         IntIterator var1 = this.ignoredEntries.iterator();

         while (var1.hasNext()) {
            int var2 = var1.nextInt();
            OptimizedSchematicVerifier.Entry var3 = this.entries.get(var2 - 1);
            this.typeEffective[var3.type.ordinal()] += this.entryCounts.get(var2);
         }

         this.ignoredPairs.clear();
         this.ignoredEntries.clear();
      } finally {
         this.lock.writeLock().unlock();
      }
   }

   public Set<Pair<BlockState, BlockState>> getIgnoredMismatches() {
      this.lock.readLock().lock();

      HashSet var1;
      try {
         var1 = new HashSet<>(this.ignoredPairs);
      } finally {
         this.lock.readLock().unlock();
      }

      return var1;
   }

   public List<BlockMismatch> getMismatchOverviewFor(MismatchType var1) {
      ArrayList var2 = new ArrayList();
      if (var1 == MismatchType.ALL) {
         return this.getMismatchOverviewCombined();
      } else {
         this.lock.readLock().lock();

         try {
            this.addCountFor(var1, var2);
         } finally {
            this.lock.readLock().unlock();
         }

         return var2;
      }
   }

   public List<BlockMismatch> getMismatchOverviewCombined() {
      ArrayList var1 = new ArrayList();
      this.lock.readLock().lock();

      try {
         this.addCountFor(MismatchType.MISSING, var1);
         this.addCountFor(MismatchType.EXTRA, var1);
         this.addCountFor(MismatchType.WRONG_BLOCK, var1);
         this.addCountFor(MismatchType.WRONG_STATE, var1);
         this.addCountFor(MismatchType.DIFF_BLOCK, var1);
      } finally {
         this.lock.readLock().unlock();
      }

      var1.sort(Comparator.naturalOrder());
      return var1;
   }

   private void addCountFor(MismatchType var1, List<BlockMismatch> var2) {
      for (int var3 = 0; var3 < this.entries.size(); var3++) {
         OptimizedSchematicVerifier.Entry var4 = this.entries.get(var3);
         int var5 = this.entryCounts.get(var3 + 1);
         if (var4.type == var1 && var5 > 0 && !this.ignoredEntries.contains(var3 + 1)) {
            var2.add(new BlockMismatch(var4.type, (BlockState)var4.pair.getLeft(), (BlockState)var4.pair.getRight(), var5));
         }
      }
   }

   public List<Pair<BlockState, BlockState>> getIgnoredStateMismatchPairs(GuiBase var1) {
      this.lock.readLock().lock();

      ArrayList var2;
      try {
         var2 = new ArrayList<>(this.ignoredPairs);
      } finally {
         this.lock.readLock().unlock();
      }

      try {
         ((java.util.List<Pair<BlockState, BlockState>>)var2).sort((var0, var1x) -> {
            String var2x = BuiltInRegistries.BLOCK.getKey(var0.getLeft().getBlock()).toString();
            String var3 = BuiltInRegistries.BLOCK.getKey(var1x.getLeft().getBlock()).toString();
            int var4 = var2x.compareTo(var3);
            if (var4 != 0) {
               return var4;
            } else {
               var2x = BuiltInRegistries.BLOCK.getKey(var0.getRight().getBlock()).toString();
               var3 = BuiltInRegistries.BLOCK.getKey(var1x.getRight().getBlock()).toString();
               return var2x.compareTo(var3);
            }
         });
      } catch (Exception var6) {
         var1.addMessage(MessageType.ERROR, "litematica.error.generic.failed_to_sort_list_of_ignored_states", new Object[0]);
      }

      return var2;
   }

   @Nullable
   public BlockMismatch getMismatchForPosition(BlockPos var1) {
      this.lock.readLock().lock();

      BlockMismatch var5;
      try {
         int var3 = this.mismatchByPos.get(var1.asLong());
         if (var3 == 0 || this.ignoredEntries.contains(var3)) {
            Object var2 = null;
            return (BlockMismatch)var2;
         }

         OptimizedSchematicVerifier.Entry var4 = this.entries.get(var3 - 1);
         var5 = new BlockMismatch(var4.type, (BlockState)var4.pair.getLeft(), (BlockState)var4.pair.getRight(), 1);
      } finally {
         this.lock.readLock().unlock();
      }

      return var5;
   }

   public boolean probeMismatch(BlockPos var1, BlockState var2, BlockState var3) {
      this.lock.readLock().lock();

      boolean var9;
      try {
         int var5 = this.mismatchByPos.get(var1.asLong());
         if (var3 == var2 || var3.isAir() && var2.isAir()) {
            return var5 != 0;
         }

         Pair var6 = Pair.of(var2, var3);
         if (this.ignoredPairs.contains(var6)) {
            return var5 != 0;
         }

         MismatchType var7 = this.classify(var2, var3);
         if (var7 == null) {
            return var5 != 0;
         }

         if (var5 == 0) {
            return true;
         }

         OptimizedSchematicVerifier.Entry var8 = this.entries.get(var5 - 1);
         var9 = var8.type != var7 || !var8.pair.equals(var6);
      } finally {
         this.lock.readLock().unlock();
      }

      return var9;
   }

   public void toggleMismatchCategorySelected(MismatchType var1) {
      if (var1 != MismatchType.CORRECT_STATE) {
         if (this.selectedCategories.contains(var1)) {
            this.selectedCategories.remove(var1);
         } else {
            this.selectedCategories.add(var1);
            this.selectedEntries.removeAll(var1);
         }

         this.updateMismatchOverlays();
      }
   }

   public void toggleMismatchEntrySelected(BlockMismatch var1) {
      MismatchType var2 = var1.mismatchType();
      if (this.selectedEntries.containsValue(var1)) {
         this.selectedEntries.remove(var2, var1);
      } else {
         this.selectedCategories.remove(var2);
         this.selectedEntries.put(var2, var1);
      }

      this.updateMismatchOverlays();
   }

   public boolean isMismatchCategorySelected(MismatchType var1) {
      return this.selectedCategories.contains(var1);
   }

   public boolean isMismatchEntrySelected(BlockMismatch var1) {
      return this.selectedEntries.containsValue(var1);
   }

   public List<MismatchRenderPos> getSelectedMismatchPositionsForRender() {
      return this.mismatchPositionsForRender;
   }

   public List<BlockPos> getSelectedMismatchBlockPositionsForRender() {
      return this.mismatchBlockPositionsForRender;
   }

   public void updateRequiredChunksStringList() {
      ArrayList var1 = new ArrayList(this.pendingChunks.size());
      LongIterator var2 = this.pendingChunks.iterator();

      while (var2.hasNext()) {
         long var3 = var2.nextLong();
         var1.add(new ChunkPos(chunkX(var3), chunkZ(var3)));
      }

      this.updateInfoHudLinesPendingChunks(var1);
   }

   private void updateMismatchOverlays() {
      LocalPlayer var1 = Minecraft.getInstance().player;
      if (var1 != null) {
         int var2 = InfoOverlays.VERIFIER_ERROR_HIGHLIGHT_MAX_POSITIONS.getIntegerValue();
         BlockPos var3 = var1.blockPosition();
         this.updateClosestPositions(var3, var2);
         this.combineClosestPositions(var3, var2);
         if (this.selectedCategories.size() == 1 && this.selectedEntries.isEmpty()) {
            MismatchType var4 = this.mismatchPositionsForRender.isEmpty() ? null : this.mismatchPositionsForRender.get(0).type();
            this.updateMismatchPositionStringList(var4, this.mismatchPositionsForRender);
         } else {
            this.updateMismatchPositionStringList(null, this.mismatchPositionsForRender);
         }
      }
   }

   private void updateClosestPositions(BlockPos var1, int var2) {
      this.lock.readLock().lock();

      ArrayList var3;
      try {
         var3 = new ArrayList(this.byChunk.long2ObjectEntrySet());
      } finally {
         this.lock.readLock().unlock();
      }

      double var4 = (double)var1.getX() + 0.5;
      double var6 = (double)var1.getZ() + 0.5;
      var3.sort((var0x, var1x) -> {
         long key0 = ((it.unimi.dsi.fastutil.longs.Long2ObjectMap.Entry<?>)var0x).getLongKey();
         long key1 = ((it.unimi.dsi.fastutil.longs.Long2ObjectMap.Entry<?>)var1x).getLongKey();
         double dx0 = (double)(chunkX(key0) * 16 + 8) - var4;
         double dz0 = (double)(chunkZ(key0) * 16 + 8) - var6;
         double dx1 = (double)(chunkX(key1) * 16 + 8) - var4;
         double dz1 = (double)(chunkZ(key1) * 16 + 8) - var6;
         return Double.compare(dx0 * dx0 + dz0 * dz0, dx1 * dx1 + dz1 * dz1);
      });
      this.selectNearest(MismatchType.DIFF_BLOCK, var3, var1, var2, this.closestByType[MismatchType.DIFF_BLOCK.ordinal()]);
      this.selectNearest(MismatchType.WRONG_BLOCK, var3, var1, var2, this.closestByType[MismatchType.WRONG_BLOCK.ordinal()]);
      this.selectNearest(MismatchType.WRONG_STATE, var3, var1, var2, this.closestByType[MismatchType.WRONG_STATE.ordinal()]);
      this.selectNearest(MismatchType.EXTRA, var3, var1, var2, this.closestByType[MismatchType.EXTRA.ordinal()]);
      this.selectNearest(MismatchType.MISSING, var3, var1, var2, this.closestByType[MismatchType.MISSING.ordinal()]);
   }

   private void selectNearest(
      MismatchType var1,
      List<it.unimi.dsi.fastutil.longs.Long2ObjectMap.Entry<OptimizedSchematicVerifier.ChunkData>> var2,
      BlockPos var3,
      int var4,
      List<BlockPos> var5
   ) {
      var5.clear();
      HashSet var6 = null;
      if (!this.selectedCategories.contains(var1)) {
         var6 = new HashSet();

         for (BlockMismatch var8 : this.selectedEntries.get(var1)) {
            var6.add(Pair.of(var8.stateExpected(), var8.stateFound()));
         }
      }

      ArrayList var19 = new ArrayList(Math.min(var4 * 2 + 1, 4096));
      this.lock.readLock().lock();

      try {
         int var20 = var4 * 2;

         label122:
         for (it.unimi.dsi.fastutil.longs.Long2ObjectMap.Entry var10 : var2) {
            OptimizedSchematicVerifier.ChunkData var11 = (OptimizedSchematicVerifier.ChunkData)this.byChunk.get(var10.getLongKey());
            if (var11 != null) {
               ObjectIterator var12 = var11.byEntry.int2ObjectEntrySet().iterator();

               while (var12.hasNext()) {
                  it.unimi.dsi.fastutil.ints.Int2ObjectMap.Entry var13 = (it.unimi.dsi.fastutil.ints.Int2ObjectMap.Entry)var12.next();
                  OptimizedSchematicVerifier.Entry var14 = this.entries.get(var13.getIntKey() - 1);
                  if (var14.type == var1 && !this.ignoredEntries.contains(var13.getIntKey()) && (var6 == null || var6.contains(var14.pair))) {
                     IntIterator var15 = ((IntOpenHashSet)var13.getValue()).iterator();

                     while (var15.hasNext()) {
                        var19.add(BlockPos.of(toWorldPacked(var10.getLongKey(), var15.nextInt())));
                        if (var19.size() >= var20) {
                           break label122;
                        }
                     }
                  }
               }
            }
         }
      } finally {
         this.lock.readLock().unlock();
      }

      PositionUtils.BLOCK_POS_COMPARATOR.setReferencePosition(var3);
      PositionUtils.BLOCK_POS_COMPARATOR.setClosestFirst(true);
      var19.sort(PositionUtils.BLOCK_POS_COMPARATOR);
      int var21 = Math.min(var4, var19.size());

      for (int var22 = 0; var22 < var21; var22++) {
         var5.add((BlockPos)var19.get(var22));
      }
   }

   private void combineClosestPositions(BlockPos var1, int var2) {
      ArrayList var3 = new ArrayList();
      this.getMismatchRenderPositionFor(MismatchType.WRONG_BLOCK, var3);
      this.getMismatchRenderPositionFor(MismatchType.DIFF_BLOCK, var3);
      this.getMismatchRenderPositionFor(MismatchType.WRONG_STATE, var3);
      this.getMismatchRenderPositionFor(MismatchType.EXTRA, var3);
      this.getMismatchRenderPositionFor(MismatchType.MISSING, var3);
      var3.sort(new OptimizedSchematicVerifier.RenderPosComparator(var1, true));
      int var4 = Math.min(var2, var3.size());
      ArrayList var5 = new ArrayList(var4);
      ArrayList var6 = new ArrayList(var4);

      for (int var7 = 0; var7 < var4; var7++) {
         MismatchRenderPos var8 = (MismatchRenderPos)var3.get(var7);
         var5.add(var8);
         var6.add(var8.pos());
      }

      this.mismatchBlockPositionsForRender = var6;
      this.mismatchPositionsForRender = var5;
   }

   private void getMismatchRenderPositionFor(MismatchType var1, List<MismatchRenderPos> var2) {
      for (BlockPos var4 : this.closestByType[var1.ordinal()]) {
         var2.add(new MismatchRenderPos(var1, var4));
      }
   }

   private void updateMismatchPositionStringList(@Nullable MismatchType var1, List<MismatchRenderPos> var2) {
      this.infoHudLines.clear();
      if (!var2.isEmpty()) {
         String var3 = GuiBase.TXT_RST;
         if (var1 != null) {
            this.infoHudLines.add(String.format("%s%s%s", var1.getFormattingCode(), var1.getDisplayname(), var3));
         } else {
            String var4 = StringUtils.translate("litematica.gui.title.schematic_verifier_errors", new Object[0]);
            this.infoHudLines.add(String.format("%s%s%s", GuiBase.TXT_BOLD, var4, var3));
         }

         int var9 = Math.min(var2.size(), InfoOverlays.INFO_HUD_MAX_LINES.getIntegerValue());

         for (int var5 = 0; var5 < var9; var5++) {
            MismatchRenderPos var6 = (MismatchRenderPos)var2.get(var5);
            BlockPos var7 = var6.pos();
            String var8 = var6.type().getColorCode();
            this.infoHudLines.add(String.format("%sx: %5d, y: %3d, z: %5d%s", var8, var7.getX(), var7.getY(), var7.getZ(), var3));
         }
      }
   }

   @Override
   public boolean forEachMismatch(MismatchType var1, VerifierDataView.MismatchVisitor var2) {
      this.lock.readLock().lock();

      try {
         ObjectIterator var3 = this.byChunk.long2ObjectEntrySet().iterator();

         while (var3.hasNext()) {
            it.unimi.dsi.fastutil.longs.Long2ObjectMap.Entry var4 = (it.unimi.dsi.fastutil.longs.Long2ObjectMap.Entry)var3.next();
            OptimizedSchematicVerifier.ChunkData var5 = (OptimizedSchematicVerifier.ChunkData)var4.getValue();
            ObjectIterator var6 = var5.byEntry.int2ObjectEntrySet().iterator();

            while (var6.hasNext()) {
               it.unimi.dsi.fastutil.ints.Int2ObjectMap.Entry var7 = (it.unimi.dsi.fastutil.ints.Int2ObjectMap.Entry)var6.next();
               int var8 = var7.getIntKey();
               OptimizedSchematicVerifier.Entry var9 = this.entries.get(var8 - 1);
               if (var9.type == var1 && !this.ignoredEntries.contains(var8)) {
                  IntIterator var10 = ((IntOpenHashSet)var7.getValue()).iterator();

                  while (var10.hasNext()) {
                     if (!var2.accept(var9.pair, toWorldPacked(var4.getLongKey(), var10.nextInt()))) {
                        return false;
                     }
                  }
               }
            }
         }

         return true;
      } finally {
         this.lock.readLock().unlock();
      }
   }

   @Override
   public Set<MismatchType> getSelectedMismatchTypes() {
      this.lock.readLock().lock();

      HashSet var1;
      try {
         var1 = new HashSet<>(this.selectedCategories);
      } finally {
         this.lock.readLock().unlock();
      }

      return var1;
   }

   @Override
   public HashMultimap<MismatchType, BlockMismatch> getSelectedMismatchEntries() {
      this.lock.readLock().lock();

      HashMultimap var1;
      try {
         HashMultimap var2 = HashMultimap.create();
         var2.putAll(this.selectedEntries);
         var1 = var2;
      } finally {
         this.lock.readLock().unlock();
      }

      return var1;
   }

   private static final class BlockUtilsWarmup {
      private static boolean warmed;

      static void warmup() {
         if (!warmed) {
            warmed = true;
            BlockState var0 = Blocks.STONE.defaultBlockState();
            BlockUtils.isInSameGroup(var0, var0);
            BlockUtils.matchPropertiesOnly(var0, var0);
         }
      }
   }

   private static final class ChunkData {
      final Int2ObjectOpenHashMap<IntOpenHashSet> byEntry = new Int2ObjectOpenHashMap();
      final Int2IntOpenHashMap reverse = new Int2IntOpenHashMap();
   }

   private static final class ChunkJob {
      final IntBoundingBox box;
      final OptimizedSchematicVerifier.SectionSnapshot client;
      final OptimizedSchematicVerifier.SectionSnapshot schematic;
      final int serial;
      int nextY;

      ChunkJob(IntBoundingBox var1, OptimizedSchematicVerifier.SectionSnapshot var2, OptimizedSchematicVerifier.SectionSnapshot var3, int var4) {
         this.box = var1;
         this.client = var2;
         this.schematic = var3;
         this.serial = var4;
         this.nextY = var1.minY();
      }
   }

   private static final class Entry {
      final MismatchType type;
      final Pair<BlockState, BlockState> pair;

      Entry(MismatchType var1, Pair<BlockState, BlockState> var2) {
         this.type = var1;
         this.pair = var2;
      }

      @Override
      public boolean equals(Object var1) {
         if (this == var1) {
            return true;
         } else {
            return var1 instanceof OptimizedSchematicVerifier.Entry var2 ? this.type == var2.type && this.pair.equals(var2.pair) : false;
         }
      }

      @Override
      public int hashCode() {
         int var1 = this.type.hashCode();
         return 31 * var1 + this.pair.hashCode();
      }
   }

   private static final class RenderPosComparator implements Comparator<MismatchRenderPos> {
      private final BlockPos posReference;
      private final boolean closestFirst;

      RenderPosComparator(BlockPos var1, boolean var2) {
         this.posReference = var1;
         this.closestFirst = var2;
      }

      public int compare(MismatchRenderPos var1, MismatchRenderPos var2) {
         double var3 = var1.pos().distSqr(this.posReference);
         double var5 = var2.pos().distSqr(this.posReference);
         if (var3 == var5) {
            return 0;
         } else {
            return var3 < var5 == this.closestFirst ? -1 : 1;
         }
      }
   }

   private static record SectionSnapshot(@Nullable LevelChunkSection[] sections, int minY) {
   }
}
