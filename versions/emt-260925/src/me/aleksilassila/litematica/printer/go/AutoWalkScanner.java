package me.aleksilassila.litematica.printer.go;

import com.google.common.collect.ArrayListMultimap;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.schematic.verifier.SchematicVerifier;
import fi.dy.masa.litematica.schematic.verifier.SchematicVerifier.MismatchType;
import fi.dy.masa.malilib.util.position.LayerRange;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import me.aleksilassila.litematica.printer.Reference;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.BlockMatchResult;
import me.aleksilassila.litematica.printer.enums.SectionScanOrderType;
import me.aleksilassila.litematica.printer.enums.SelectionType;
import me.aleksilassila.litematica.printer.handler.ClientPlayerTickManager;
import me.aleksilassila.litematica.printer.mixin.printer.litematica.SchematicVerifierAccessor;
import me.aleksilassila.litematica.printer.printer.ScanWhitelistCache;
import me.aleksilassila.litematica.printer.printer.SchematicStateCache;
import me.aleksilassila.litematica.printer.printer.verifier.VerifierDataView;
import me.aleksilassila.litematica.printer.utils.BlockStateUtils;
import me.aleksilassila.litematica.printer.utils.ConfigUtils;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.BlockPos.MutableBlockPos;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.commons.lang3.tuple.Pair;
import org.jetbrains.annotations.Nullable;

public final class AutoWalkScanner {
   public static final AutoWalkScanner INSTANCE = new AutoWalkScanner();
   private static final long UNREACHABLE_COOLDOWN_TICKS = 200L;
   private static final double PRINTER_REACH_SQ = 20.25;
   private static final long DONE_RECHECK_INTERVAL_TICKS = 100L;
   private static final long MULTI_FALLBACK_TICKS = 200L;
   private static final int SCAN_GATE_MAX_LAYERS = 4;
   private static final long FIND_CACHE_TICKS = 100L;
   private final Minecraft mc = Minecraft.getInstance();
   private volatile AutoWalkScanner.State state = AutoWalkScanner.State.IDLE;
   @Nullable
   private BlockPos cursorSection;
   private final ArrayDeque<BlockPos> sectionQueue = new ArrayDeque<>();
   private final LongOpenHashSet visitedSections = new LongOpenHashSet();
   private final Long2LongOpenHashMap unreachableCooldown = new Long2LongOpenHashMap();
   private long selectionSig;
   private static final int SCAN_WORKER_COUNT = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() - 2));
   private static final int SCAN_MAX_INFLIGHT = SCAN_WORKER_COUNT * 2;
   @Nullable
   private ExecutorService scanPool;
   private final ConcurrentLinkedQueue<AutoWalkScanner.SectionScanResult> scanResults = new ConcurrentLinkedQueue<>();
   private int pendingScans;
   private int scanSerial;
   private final LongOpenHashSet areaCandidates = new LongOpenHashSet();
   private int reachablePoolCount;
   private final LongOpenHashSet reachableKeys = new LongOpenHashSet();
   private final LongOpenHashSet areaExtraCandidates = new LongOpenHashSet();
   private int extraReachableCount;
   private final LongOpenHashSet extraReachableKeys = new LongOpenHashSet();
   @Nullable
   private BlockPos areaCenterSection;
   private int layerScanning = -1;
   @Nullable
   private Long2ObjectOpenHashMap<BlockPos> legGoalCells;
   @Nullable
   private GoPathfinder.Goal legGoalSet;
   private long multiFallbackTick;
   private volatile List<BlockPos> dispatchedCandidates = List.of();
   @Nullable
   private volatile BlockPos selectedTarget;
   @Nullable
   private ArrayList<BlockPos> findSections;
   private int findIndex;
   @Nullable
   private ArrayList<BlockPos> findSectionsCache;
   private long findSectionsCachePlayer = Long.MIN_VALUE;
   private long findSectionsCacheTick = Long.MIN_VALUE;
   @Nullable
   private volatile BlockPos target;
   private long revisionAtDone = -1L;
   private long nextDoneRecheckTick = -1L;
   private boolean suspendedByManual;
   private boolean verifierPollNeeded;

   public List<BlockPos> getDispatchedCandidates() {
      return this.dispatchedCandidates;
   }

   @Nullable
   public BlockPos getSelectedTarget() {
      return this.selectedTarget;
   }

   private AutoWalkScanner() {
   }

   @Nullable
   public BlockPos getWaitingTarget() {
      return this.state == AutoWalkScanner.State.ARRIVED_WAITING ? this.target : null;
   }

   public void tick() {
      if (!this.conditionsMet()) {
         this.deactivate();
      } else {
         LocalPlayer var1 = this.mc.player;
         if (var1 != null && !GhastFlyer.isEscapingTier2()) {
            if (GoManager.INSTANCE.isManualActive()) {
               if (!this.suspendedByManual) {
                  this.suspendedByManual = true;
                  if (GoManager.INSTANCE.isAutoActive()) {
                     GoManager.INSTANCE.stop(null);
                  }
               }
            } else {
               if (this.suspendedByManual) {
                  this.suspendedByManual = false;
                  if (this.state == AutoWalkScanner.State.DRIVING && this.target != null) {
                     GoManager.INSTANCE.autoDispatch(this.target);
                  } else if (this.state == AutoWalkScanner.State.DRIVING && this.legGoalSet != null) {
                     GoManager.INSTANCE.autoDispatchMulti(this.legGoalSet, this.legGoalCells);
                  }
               }

               switch (this.state) {
                  case IDLE:
                     this.activate();
                     break;
                  case SCANNING:
                     this.tickScan();
                     break;
                  case DRIVING:
                     this.tickDriving();
                     break;
                  case ARRIVED_WAITING:
                     this.tickWaiting();
                     break;
                  case DONE:
                     this.tickDone();
               }
            }
         }
      }
   }

   private void activate() {
      this.visitedSections.clear();
      this.sectionQueue.clear();
      this.unreachableCooldown.clear();
      this.areaCandidates.clear();
      this.reachablePoolCount = 0;
      this.reachableKeys.clear();
      this.areaCenterSection = null;
      this.layerScanning = -1;
      this.findSections = null;
      this.findIndex = 0;
      this.suspendedByManual = false;
      this.scanSerial++;
      this.pendingScans = 0;
      this.scanResults.clear();
      this.cursorSection = this.playerSectionBase();
      this.findCenterStep();
   }

   private void tickScan() {
      ClientLevel var1 = this.mc.level;
      if (var1 == null) {
         this.state = AutoWalkScanner.State.IDLE;
      } else {
         long var2 = this.selectionSig();
         if (var2 != this.selectionSig) {
            this.selectionSig = var2;
            this.visitedSections.clear();
         }

         if ((!Configs.Go.GHAST_PATHFIND.getBooleanValue() || GhastRideState.canFly(this.mc.player)) && !GoManager.INSTANCE.isAutoActive()) {
            if (this.verifierPollNeeded) {
               this.verifierPollNeeded = false;
               if (this.tryDispatchVerifierTarget(var1)) {
                  return;
               }
            }

            this.drainScanResults(var1);
            this.pumpScan(var1);
         }
      }
   }

   private void pumpScan(ClientLevel var1) {
      if (this.state == AutoWalkScanner.State.SCANNING) {
         if (!multiTargetMode()) {
            if (this.pendingScans <= 0 && !this.submitNextSerialSection(var1)) {
               this.findCenterStep();
            }
         } else {
            boolean var2 = this.pendingScans == 0
               && this.layerScanning >= 0
               && (this.sectionQueue.isEmpty() || this.sectionLayer(this.sectionQueue.peek()) > this.layerScanning);
            if (var2) {
               if (this.poolDispatch(var1, false)) {
                  return;
               }

               if (this.layerScanning >= 4 && this.poolDispatch(var1, true)) {
                  return;
               }
            }

            while (!this.sectionQueue.isEmpty() && this.pendingScans < SCAN_MAX_INFLIGHT) {
               BlockPos var3 = this.sectionQueue.peek();
               int var4 = this.sectionLayer(var3);
               if (var4 > this.layerScanning && this.layerScanning >= 0 && this.pendingScans > 0) {
                  return;
               }

               this.sectionQueue.poll();
               if (this.isChunkVisible(var3.getX() >> 4, var3.getZ() >> 4)
                  && this.visitedSections.add(sectionKey(var3))
                  && SchematicStateCache.INSTANCE.intersectsSchematic(var3, var3.offset(15, 15, 15))) {
                  this.cursorSection = var3;
                  this.layerScanning = var4;
                  this.submitSection(var1, var3, var4);
               }
            }

            if (this.sectionQueue.isEmpty() && this.pendingScans == 0) {
               this.findCenterStep();
            }
         }
      }
   }

   private static boolean multiTargetMode() {
      return Configs.Go.PATH_NEAREST_TARGET.getBooleanValue();
   }

   private boolean submitNextSerialSection(ClientLevel var1) {
      while (!this.sectionQueue.isEmpty()) {
         BlockPos var2 = this.sectionQueue.poll();
         if (this.isChunkVisible(var2.getX() >> 4, var2.getZ() >> 4)
            && this.visitedSections.add(sectionKey(var2))
            && SchematicStateCache.INSTANCE.intersectsSchematic(var2, var2.offset(15, 15, 15))) {
            this.cursorSection = var2;
            this.layerScanning = this.sectionLayer(var2);
            this.submitSection(var1, var2, this.layerScanning);
            return true;
         }
      }

      return false;
   }

   private void submitSection(ClientLevel var1, BlockPos var2, int var3) {
      List<SchematicStateCache.RegionPlanEntry> var4 = SchematicStateCache.INSTANCE.planSection(var2);
      this.enqueueNeighbors(var2);
      if (!var4.isEmpty()) {
         if (this.scanPool == null) {
            this.scanPool = Executors.newFixedThreadPool(SCAN_WORKER_COUNT, var0 -> {
               Thread var1x = new Thread(var0, "litematica-printer-scan");
               var1x.setDaemon(true);
               var1x.setPriority(4);
               return var1x;
            });
         }

         AutoWalkScanner.SectionScanResult var5 = new AutoWalkScanner.SectionScanResult(this.scanSerial, var2, var3);
         boolean var6 = extraScanEnabled();
         this.pendingScans++;

         try {
            this.scanPool.execute(() -> {
               try {
                  MutableBlockPos var5x = new MutableBlockPos();

                  for (SchematicStateCache.RegionPlanEntry var7 : var4) {
                     for (int var8x = var7.minY; var8x <= var7.maxY; var8x++) {
                        for (int var9 = var7.minZ; var9 <= var7.maxZ; var9++) {
                           for (int var10 = var7.minX; var10 <= var7.maxX; var10++) {
                              BlockState var11 = var7.stateAt(var10, var8x, var9);
                              if (var11 != null && !var11.isAir()) {
                                 if (BlockStateUtils.isColumnLoaded(var1, var10 >> 4, var9 >> 4)) {
                                    BlockState var18 = var1.getBlockState(var5x.set(var10, var8x, var9));
                                    if (!BlockMatchResult.isCorrect(var11, var18)) {
                                       var5.positions.add(BlockPos.asLong(var10, var8x, var9));
                                       var5.expected.add(var11);
                                    }
                                 }
                              } else if (var6 && var11 != null && BlockStateUtils.isColumnLoaded(var1, var10 >> 4, var9 >> 4)) {
                                 BlockState var12 = var1.getBlockState(var5x.set(var10, var8x, var9));
                                 if (!var12.isAir() && !(var12.getBlock() instanceof LiquidBlock)) {
                                    var5.extraPositions.add(BlockPos.asLong(var10, var8x, var9));
                                 }
                              }
                           }
                        }
                     }
                  }
               } catch (Throwable var16) {
                  Reference.LOGGER.warn("[扫描寻路] 子区块后台扫描异常（按无候选处理）", var16);
               } finally {
                  this.scanResults.add(var5);
               }
            });
         } catch (Throwable var8) {
            this.pendingScans = Math.max(0, this.pendingScans - 1);
            Reference.LOGGER.warn("[扫描寻路] 子区块扫描任务投递失败（已回滚在飞计数）", var8);
         }
      }
   }

   private void drainScanResults(ClientLevel var1) {
      AutoWalkScanner.SectionScanResult var2;
      while ((var2 = this.scanResults.poll()) != null) {
         if (var2.serial == this.scanSerial) {
            this.pendingScans = Math.max(0, this.pendingScans - 1);
            this.mergeScanResult(var1, var2);
         }
      }
   }

   private void mergeScanResult(ClientLevel var1, AutoWalkScanner.SectionScanResult var2) {
      ScanWhitelistCache.WALK.beginScanBatch();
      boolean var3 = this.ghastFlying(this.mc.player);
      long var4 = ClientPlayerTickManager.getCurrentHandlerTime();
      boolean var6 = multiTargetMode();
      ArrayList var7 = var6 ? null : new ArrayList();
      ArrayList var8 = !var6 && !var2.extraPositions.isEmpty() && extraScanEnabled() ? new ArrayList() : null;
      if (!extraScanEnabled() && !this.areaExtraCandidates.isEmpty()) {
         this.areaExtraCandidates.clear();
         this.extraReachableKeys.clear();
         this.extraReachableCount = 0;
      }

      boolean var9 = wrongBlockScanEnabled();

      for (int var10 = 0; var10 < var2.positions.size(); var10++) {
         BlockState var11 = var2.expected.get(var10);
         long var12 = var2.positions.getLong(var10);
         BlockPos var14 = BlockPos.of(var12);
         BlockState var15 = SchematicStateCache.INSTANCE.getSchematicState(var14);
         if (var15 != null && !var15.isAir() && var15.equals(var11)) {
            BlockState var16 = var1.getBlockState(var14);
            if (!var11.getBlock().equals(var16.getBlock())) {
               BlockMatchResult var17 = BlockMatchResult.compare(var11, var16);
               if (var17 == BlockMatchResult.WRONG_BLOCK ? var9 : var17 == BlockMatchResult.MISSING && ScanWhitelistCache.WALK.isWhitelistedFast(var11)) {
                  SchematicStateCache.INSTANCE.reconcileVerdict(var14, var11, var16);
                  if (this.selectionAllows(var14)) {
                     if (!var6) {
                        if (this.unreachableCooldown.get(var12) <= var4 && !this.targetCompleted(var14)) {
                           var7.add(var14);
                        }
                     } else if (this.areaCandidates.add(var12)
                        && this.unreachableCooldown.get(var12) <= var4
                        && reachableAt(var1, var14, var3)
                        && this.reachableKeys.add(var12)) {
                        this.reachablePoolCount++;
                     }
                  }
               }
            }
         }
      }

      if (!var2.extraPositions.isEmpty() && extraScanEnabled()) {
         for (int var18 = 0; var18 < var2.extraPositions.size(); var18++) {
            long var20 = var2.extraPositions.getLong(var18);
            if (this.areaExtraCandidates.add(var20)) {
               if (var1.getBlockState(BlockPos.of(var20)).isAir()) {
                  this.areaExtraCandidates.remove(var20);
               } else if (this.unreachableCooldown.get(var20) <= var4 && reachableAt(var1, BlockPos.of(var20), var3) && this.extraReachableKeys.add(var20)) {
                  this.extraReachableCount++;
               }
            }
         }
      }

      if (var8 != null) {
         for (int var19 = 0; var19 < var2.extraPositions.size(); var19++) {
            long var21 = var2.extraPositions.getLong(var19);
            BlockPos var13 = BlockPos.of(var21);
            if (!var1.getBlockState(var13).isAir() && this.unreachableCooldown.get(var21) <= var4) {
               var8.add(var13);
            }
         }
      }

      if (var7 != null) {
         this.dispatchSerialNearest(var8 != null && !var8.isEmpty() ? var8 : var7);
      }
   }

   private boolean poolDispatch(ClientLevel var1, boolean var2) {
      if (var1 != null && !this.areaCandidates.isEmpty()) {
         int var3 = Configs.Go.PATH_TARGET_CANDIDATE_LIMIT.getIntegerValue();
         if (!var2 && this.reachablePoolCount < var3 && this.extraReachableCount == 0) {
            return false;
         } else {
            long var4 = ClientPlayerTickManager.getCurrentHandlerTime();
            boolean var6 = this.ghastFlying(this.mc.player);
            ArrayList var7 = new ArrayList(this.areaCandidates.size());
            LongArrayList var8 = new LongArrayList();
            LongIterator var9 = this.areaCandidates.iterator();

            while (var9.hasNext()) {
               long var10 = var9.next();
               if (this.unreachableCooldown.get(var10) <= var4) {
                  BlockPos var12 = BlockPos.of(var10);
                  if (this.targetCompleted(var12)) {
                     var8.add(var10);
                  } else {
                     if (reachableAt(var1, var12, var6) && this.reachableKeys.add(var10)) {
                        this.reachablePoolCount++;
                     }

                     if (this.selectionAllows(var12)) {
                        var7.add(var12);
                     }
                  }
               }
            }

            this.areaCandidates.removeAll(var8);

            for (int var13 = 0; var13 < var8.size(); var13++) {
               if (this.reachableKeys.remove(var8.getLong(var13))) {
                  this.reachablePoolCount = Math.max(0, this.reachablePoolCount - 1);
               }
            }

            this.filterStandSpot(var1, var7);
            ArrayList var14 = this.collectExtraCandidates(var1, var4, var6);
            if (var14 != null && !var14.isEmpty()) {
               this.filterStandSpot(var1, var14);
               if (!var14.isEmpty()) {
                  LocalPlayer var15 = this.mc.player;
                  if (var15 != null) {
                     var14.sort(Comparator.comparingDouble((BlockPos var1x) -> straightDist(var1x, var15)));
                  }

                  this.dispatchCandidates(var14);
                  return true;
               }
            }

            if (var7.isEmpty()) {
               return false;
            } else {
               LocalPlayer var11 = this.mc.player;
               if (var11 != null) {
                  var7.sort(Comparator.comparingDouble((BlockPos var1x) -> straightDist(var1x, var11)));
               }

               this.dispatchCandidates(var7);
               return true;
            }
         }
      } else {
         return false;
      }
   }

   @Nullable
   private ArrayList<BlockPos> collectExtraCandidates(ClientLevel var1, long var2, boolean var4) {
      if (this.areaExtraCandidates.isEmpty()) {
         return null;
      } else if (!extraScanEnabled()) {
         this.areaExtraCandidates.clear();
         this.extraReachableKeys.clear();
         this.extraReachableCount = 0;
         return null;
      } else {
         ArrayList var5 = new ArrayList();
         LongArrayList var6 = new LongArrayList();
         LongIterator var7 = this.areaExtraCandidates.iterator();

         while (var7.hasNext()) {
            long var8 = var7.next();
            BlockPos var10 = BlockPos.of(var8);
            if (var1.getBlockState(var10).isAir()) {
               var6.add(var8);
            } else if (this.unreachableCooldown.get(var8) <= var2) {
               if (reachableAt(var1, var10, var4) && this.extraReachableKeys.add(var8)) {
                  this.extraReachableCount++;
               }

               if (this.selectionAllows(var10)) {
                  var5.add(var10);
               }
            }
         }

         if (!var6.isEmpty()) {
            this.areaExtraCandidates.removeAll(var6);

            for (int var11 = 0; var11 < var6.size(); var11++) {
               if (this.extraReachableKeys.remove(var6.getLong(var11))) {
                  this.extraReachableCount = Math.max(0, this.extraReachableCount - 1);
               }
            }
         }

         return var5;
      }
   }

   private static boolean extraScanEnabled() {
      return Configs.Go.GO_SCAN_EXTRA_BLOCKS.getBooleanValue() && Configs.Print.BREAK_EXTRA_BLOCK.getBooleanValue();
   }

   private static boolean wrongBlockScanEnabled() {
      return Configs.Go.GO_SCAN_WRONG_BLOCKS.getBooleanValue() && Configs.Print.BREAK_WRONG_BLOCK.getBooleanValue();
   }

   private void dispatchCandidates(ArrayList<BlockPos> var1) {
      LocalPlayer var2 = this.mc.player;
      long var3 = ClientPlayerTickManager.getCurrentHandlerTime();
      if (!multiTargetMode()) {
         this.dispatchedCandidates = List.of();
         this.selectedTarget = null;
         this.dispatchSingleNearest(var1, "「最短路径优先」关闭");
      } else {
         this.dispatchedCandidates = List.copyOf(var1);
         this.selectedTarget = null;
         if (var1.size() >= 2 && var3 >= this.multiFallbackTick) {
            int var5 = Configs.Go.PATH_TARGET_CANDIDATE_LIMIT.getIntegerValue();
            boolean var6 = Configs.Go.GHAST_PATHFIND.getBooleanValue() && GhastRideState.canFly(var2);
            Object var7;
            Long2ObjectOpenHashMap var8;
            if (var6) {
               GhastGoal.HoverGoalSet var9 = GhastGoal.hoverGoalSet(
                  var1, var5, var2.blockPosition(), GoManager.INSTANCE.ghastHoverRadius(), GoManager.INSTANCE.eyeOffset()
               );
               var7 = var9;
               var8 = var9.cellToTarget();
            } else {
               GoPathfinder.GoalSet var10 = GoPathfinder.goalSet(var1, var5, var2.blockPosition());
               var7 = var10;
               var8 = var10.cellToTarget();
            }

            this.legGoalSet = (GoPathfinder.Goal)var7;
            this.legGoalCells = var8;
            this.target = null;
            GoManager.INSTANCE.autoDispatchMulti((GoPathfinder.Goal)var7, var8);
            this.state = AutoWalkScanner.State.DRIVING;
            this.sectionQueue.clear();
         } else {
            this.dispatchSingleNearest(var1, var1.size() < 2 ? "候选不足 2 个" : "多目标失败后的回退期（剩余 " + (this.multiFallbackTick - var3) + " tick）");
         }
      }
   }

   private void dispatchSingleNearest(ArrayList<BlockPos> var1, String var2) {
      LocalPlayer var3 = this.mc.player;
      BlockPos var4 = null;
      double var5 = Double.MAX_VALUE;

      for (BlockPos var8 : var1) {
         double var9 = (double)var8.getX() + 0.5 - var3.getX();
         double var11 = (double)var8.getY() + 0.5 - var3.getY();
         double var13 = (double)var8.getZ() + 0.5 - var3.getZ();
         double var15 = var9 * var9 + var11 * var11 + var13 * var13;
         if (var15 < var5) {
            var5 = var15;
            var4 = var8;
         }
      }

      this.legGoalSet = null;
      this.legGoalCells = null;
      this.target = var4;
      this.selectedTarget = var4;
      GoManager.INSTANCE.autoDispatch(var4);
      this.state = AutoWalkScanner.State.DRIVING;
      this.sectionQueue.clear();
   }

   private void dispatchSerialNearest(ArrayList<BlockPos> var1) {
      if (!var1.isEmpty()) {
         this.dispatchSingleNearest(var1, "子区块内直线最近（关闭「最短路径优先」）");
      }
   }

   private static double straightDist(BlockPos var0, LocalPlayer var1) {
      double var2 = (double)var0.getX() + 0.5 - var1.getX();
      double var4 = (double)var0.getY() + 0.5 - var1.getY();
      double var6 = (double)var0.getZ() + 0.5 - var1.getZ();
      return Math.sqrt(var2 * var2 + var4 * var4 + var6 * var6);
   }

   private void tickDriving() {
      BlockPos var1 = this.target;
      if (var1 == null && this.legGoalCells == null) {
         this.enterScanning();
      } else {
         if (this.legGoalCells != null) {
            BlockPos var2 = GoManager.INSTANCE.getMultiGoalCurrentTarget();
            if (var2 != null) {
               this.selectedTarget = var2;
            }
         }

         if (var1 != null && this.targetCompleted(var1)) {
            this.onTargetDone();
         } else if (!GoManager.INSTANCE.isActive()) {
            if (this.legGoalCells != null) {
               BlockPos var11 = GoManager.INSTANCE.getReachedGoalCell();
               BlockPos var3 = var11 != null ? (BlockPos)this.legGoalCells.get(var11.asLong()) : null;
               this.legGoalCells = null;
               this.legGoalSet = null;
               if (var3 == null) {
                  this.multiFallbackTick = ClientPlayerTickManager.getCurrentHandlerTime() + 200L;
                  this.enterScanning();
                  return;
               }

               this.target = var3;
               this.selectedTarget = var3;
               var1 = var3;
            }

            LocalPlayer var12 = this.mc.player;
            if (var12 != null) {
               double var13 = (double)var1.getX() + 0.5 - var12.getX();
               double var5 = (double)var1.getY() + 0.5 - var12.getEyeY();
               double var7 = (double)var1.getZ() + 0.5 - var12.getZ();
               double var9 = var13 * var13 + var5 * var5 + var7 * var7;
               if (var9 <= 20.25) {
                  this.state = AutoWalkScanner.State.ARRIVED_WAITING;
                  return;
               }
            }

            this.unreachableCooldown.put(var1.asLong(), ClientPlayerTickManager.getCurrentHandlerTime() + 200L);
            this.target = null;
            this.enterScanning();
         }
      }
   }

   private void tickWaiting() {
      BlockPos var1 = this.target;
      if (var1 == null) {
         this.enterScanning();
      } else if (GhastShiftBlacklist.contains(this.mc.player, var1)) {
         this.unreachableCooldown.put(var1.asLong(), ClientPlayerTickManager.getCurrentHandlerTime() + 200L);
         this.target = null;
         this.enterScanning();
      } else if (!this.selectionAllows(var1)) {
         this.unreachableCooldown.put(var1.asLong(), ClientPlayerTickManager.getCurrentHandlerTime() + 200L);
         this.target = null;
         this.enterScanning();
      } else if (this.targetCompleted(var1)) {
         this.onTargetDone();
      }
   }

   private void tickDone() {
      LocalPlayer var1 = this.mc.player;
      if (var1 == null || this.cursorSection == null) {
         this.state = AutoWalkScanner.State.IDLE;
      } else if (!this.inSameSectionAsPlayer(this.cursorSection)) {
         this.activate();
      } else {
         long var2 = ClientPlayerTickManager.getCurrentHandlerTime();
         if (var2 >= this.nextDoneRecheckTick) {
            if (SchematicStateCache.INSTANCE.getRevision() != this.revisionAtDone) {
               this.activate();
               return;
            }

            ClientLevel var4 = this.mc.level;
            if (var4 != null) {
               ArrayList var5 = new ArrayList();
               this.collectVerifierCandidates(var4, var5);
               if (!var5.isEmpty()) {
                  this.activate();
               }
            }
         }
      }
   }

   private void appendConfiguredDirections(ArrayList<int[]> var1) {
      SectionScanOrderType var2 = (SectionScanOrderType)Configs.Go.PRINT_SCAN_SECTION_ORDER.getOptionListValue();
      boolean var3 = Configs.Go.PRINT_SCAN_X_REVERSE.getBooleanValue();
      boolean var4 = Configs.Go.PRINT_SCAN_Y_REVERSE.getBooleanValue();
      boolean var5 = Configs.Go.PRINT_SCAN_Z_REVERSE.getBooleanValue();

      for (SectionScanOrderType.Axis var9 : var2.axis) {
         boolean var10 = var9 == SectionScanOrderType.Axis.X ? var3 : (var9 == SectionScanOrderType.Axis.Y ? var4 : var5);
         int[] var11 = var10 ? new int[]{-1, 1} : new int[]{1, -1};

         for (int var15 : var11) {
            var1.add(new int[]{var9.dx * var15, var9.dy * var15, var9.dz * var15});
         }
      }
   }

   private void enqueueNeighbors(@Nullable BlockPos var1) {
      if (var1 != null) {
         int var2 = var1.getX() >> 4;
         int var3 = var1.getY() >> 4;
         int var4 = var1.getZ() >> 4;
         ArrayList var5 = new ArrayList(6);
         this.appendConfiguredDirections(var5);

         for (int[] var7 : (java.util.List<int[]>)var5) {
            int var8 = var2 + var7[0];
            int var9 = var3 + var7[1];
            int var10 = var4 + var7[2];
            if (this.isChunkVisible(var8, var10)) {
               BlockPos var11 = new BlockPos(var8 << 4, var9 << 4, var10 << 4);
               if (SchematicStateCache.INSTANCE.intersectsSchematic(var11, var11.offset(15, 15, 15))) {
                  this.sectionQueue.addLast(var11);
               } else {
                  this.visitedSections.add(sectionKey(var8, var9, var10));
               }
            }
         }
      }
   }

   private int sectionLayer(@Nullable BlockPos var1) {
      BlockPos var2 = this.areaCenterSection;
      return var2 != null && var1 != null
         ? Math.abs((var1.getX() >> 4) - (var2.getX() >> 4))
            + Math.abs((var1.getY() >> 4) - (var2.getY() >> 4))
            + Math.abs((var1.getZ() >> 4) - (var2.getZ() >> 4))
         : 0;
   }

   private void findCenterStep() {
      ClientLevel var1 = this.mc.level;
      LocalPlayer var2 = this.mc.player;
      if (var1 != null && var2 != null) {
         if (this.findSections == null) {
            long var3 = this.playerSectionBase().asLong();
            long var5 = ClientPlayerTickManager.getCurrentHandlerTime();
            if (this.findSectionsCache != null && var3 == this.findSectionsCachePlayer && var5 - this.findSectionsCacheTick < 100L) {
               this.findSections = this.findSectionsCache;
               this.findIndex = 0;
            } else {
               this.findSections = new ArrayList<>();
               SchematicStateCache.INSTANCE.collectIntersectingSections(this.findSections::add);
               double var7 = var2.getX();
               double var9 = var2.getY();
               double var11 = var2.getZ();
               this.findSections.sort((var6, var7x) -> {
                  double var8 = Math.max((double)var6.getX(), Math.min(var7, (double)(var6.getX() + 15)));
                  double var10 = Math.max((double)var6.getY(), Math.min(var9, (double)(var6.getY() + 15)));
                  double var12 = Math.max((double)var6.getZ(), Math.min(var11, (double)(var6.getZ() + 15)));
                  double var14x = Math.max((double)var7x.getX(), Math.min(var7, (double)(var7x.getX() + 15)));
                  double var16 = Math.max((double)var7x.getY(), Math.min(var9, (double)(var7x.getY() + 15)));
                  double var18 = Math.max((double)var7x.getZ(), Math.min(var11, (double)(var7x.getZ() + 15)));
                  double var20 = (var7 - var8) * (var7 - var8) + (var9 - var10) * (var9 - var10) + (var11 - var12) * (var11 - var12);
                  double var22 = (var7 - var14x) * (var7 - var14x) + (var9 - var16) * (var9 - var16) + (var11 - var18) * (var11 - var18);
                  return Double.compare(var20, var22);
               });
               this.findSectionsCache = this.findSections;
               this.findSectionsCachePlayer = var3;
               this.findSectionsCacheTick = var5;
               this.findIndex = 0;
            }
         }

         while (this.findIndex < this.findSections.size()) {
            BlockPos var13 = this.findSections.get(this.findIndex);
            this.findIndex++;
            int var4 = var13.getX() >> 4;
            int var14 = var13.getZ() >> 4;
            if (BlockStateUtils.isColumnLoaded(var1, var4, var14)
               && this.isChunkVisible(var4, var14)
               && !this.visitedSections.contains(sectionKey(var4, var13.getY() >> 4, var14))) {
               this.visitedSections.add(sectionKey(var4, var13.getY() >> 4, var14));
               this.cursorSection = var13;
               this.areaCenterSection = var13;
               this.layerScanning = 0;
               this.submitSection(var1, var13, 0);
               this.verifierPollNeeded = true;
               this.state = AutoWalkScanner.State.SCANNING;
               return;
            }
         }

         if (this.pendingScans <= 0 && (!multiTargetMode() || !this.poolDispatch(var1, true))) {
            this.findSections = null;
            this.revisionAtDone = SchematicStateCache.INSTANCE.getRevision();
            this.nextDoneRecheckTick = ClientPlayerTickManager.getCurrentHandlerTime() + 100L;
            this.state = AutoWalkScanner.State.DONE;
         }
      } else {
         this.state = AutoWalkScanner.State.IDLE;
      }
   }

   private void enterScanning() {
      this.areaCandidates.clear();
      this.reachableKeys.clear();
      this.reachablePoolCount = 0;
      this.areaExtraCandidates.clear();
      this.extraReachableKeys.clear();
      this.extraReachableCount = 0;
      this.visitedSections.clear();
      this.sectionQueue.clear();
      this.areaCenterSection = null;
      this.layerScanning = -1;
      this.findSections = null;
      this.findIndex = 0;
      this.scanSerial++;
      this.pendingScans = 0;
      this.scanResults.clear();
      this.dispatchedCandidates = List.of();
      this.verifierPollNeeded = true;
      this.state = AutoWalkScanner.State.SCANNING;
   }

   private boolean tryDispatchVerifierTarget(ClientLevel var1) {
      ArrayList var2 = new ArrayList();
      this.collectVerifierCandidates(var1, var2);
      if (multiTargetMode()) {
         this.filterStandSpot(var1, var2);
      }

      if (var2.isEmpty()) {
         return false;
      } else {
         this.dispatchCandidates(var2);
         return true;
      }
   }

   private boolean ghastFlying(@Nullable LocalPlayer var1) {
      return Configs.Go.GHAST_PATHFIND.getBooleanValue() && GhastRideState.canFly(var1);
   }

   private void filterStandSpot(ClientLevel var1, ArrayList<BlockPos> var2) {
      if (var1 != null && !var2.isEmpty()) {
         boolean var3 = this.ghastFlying(this.mc.player);
         GhastPathfinder.BoxSpec var4 = var3 ? GoManager.INSTANCE.currentBoxSpec() : null;
         var2.removeIf(var3x -> var3 ? !GhastPathfinder.hasHoverSpot(var1, var3x, var4) : !GoPathfinder.hasStandableNeighbor(var1, var3x));
      }
   }

   private static boolean reachableAt(ClientLevel var0, BlockPos var1, boolean var2) {
      return var2 ? GhastPathfinder.hasHoverSpot(var0, var1, GoManager.INSTANCE.currentBoxSpec()) : GoPathfinder.hasStandableNeighbor(var0, var1);
   }

   private void collectVerifierCandidates(ClientLevel var1, ArrayList<BlockPos> var2) {
      long var3 = ClientPlayerTickManager.getCurrentHandlerTime();
      MutableBlockPos var5 = new MutableBlockPos();

      for (SchematicPlacement var7 : DataManager.getSchematicPlacementManager().getAllSchematicsPlacements()) {
         SchematicVerifier var8 = var7.getSchematicVerifier();
         if (var8 != null && var8.isFinished()) {
            if (var8 instanceof VerifierDataView var9) {
               var9.forEachMismatch(MismatchType.MISSING, (var6, var7x) -> {
                  if (!ScanWhitelistCache.WALK.isWhitelisted((BlockState)var6.getLeft())) {
                     return true;
                  } else {
                     var5.set(BlockPos.getX(var7x), BlockPos.getY(var7x), BlockPos.getZ(var7x));
                     if (this.candidateUsable(var1, var3, var5)) {
                        var2.add(var5.immutable());
                     }

                     return true;
                  }
               });
            } else {
               ArrayListMultimap var10 = ((SchematicVerifierAccessor)var8).printer$getMissingBlocksPositions();
               if (var10 != null && !var10.isEmpty()) {
                  for (Object var12o : var10.keySet()) { Pair<BlockState, BlockPos> var12 = (Pair<BlockState, BlockPos>)var12o;
                     if (ScanWhitelistCache.WALK.isWhitelisted((BlockState)var12.getLeft())) {
                        for (BlockPos var14 : (java.util.Collection<BlockPos>)var10.get(var12)) {
                           if (this.candidateUsable(var1, var3, var14)) {
                              var2.add(var14.immutable());
                           }
                        }
                     }
                  }
               }
            }
         }
      }
   }

   private boolean candidateUsable(ClientLevel var1, long var2, BlockPos var4) {
      if (!BlockStateUtils.isColumnLoaded(var1, var4.getX() >> 4, var4.getZ() >> 4) || !this.isChunkVisible(var4.getX() >> 4, var4.getZ() >> 4)) {
         return false;
      } else if (this.unreachableCooldown.get(var4.asLong()) > var2) {
         return false;
      } else if (GhastShiftBlacklist.contains(this.mc.player, var4)) {
         return false;
      } else {
         return !this.selectionAllows(var4) ? false : !this.targetCompleted(var4);
      }
   }

   private boolean selectionAllows(BlockPos var1) {
      return PlayerUtils.isPositionInSelectionRange(this.mc.player, var1, Configs.Print.PRINT_SELECTION_TYPE);
   }

   private long selectionSig() {
      long var1 = Configs.Print.PRINT_SELECTION_TYPE.getOptionListValue() instanceof SelectionType var3 ? (long)var3.ordinal() : -1L;
      LayerRange var5 = DataManager.getRenderLayerRange();
      return (var1 & 15L) << 56
         | (long)(var5.getAxis().ordinal() & 15) << 52
         | ((long)var5.getMinLayerBoundary() & 1048575L) << 20
         | (long)var5.getMaxLayerBoundary() & 1048575L;
   }

   private boolean targetCompleted(BlockPos var1) {
      ClientLevel var2 = this.mc.level;
      if (var2 == null) {
         return true;
      } else {
         BlockState var3 = SchematicStateCache.INSTANCE.getSchematicState(var1);
         return var3 == null ? true : BlockMatchResult.compare(var3, var2.getBlockState(var1)) == BlockMatchResult.CORRECT;
      }
   }

   private void onTargetDone() {
      this.target = null;
      this.enterScanning();
   }

   private boolean conditionsMet() {
      LocalPlayer var1 = this.mc.player;
      if (var1 != null && this.mc.level != null && !var1.isDeadOrDying()) {
         return !Configs.Go.PRINT_SCAN_AUTOWALK.getBooleanValue() ? false : this.printModeActive();
      } else {
         return false;
      }
   }

   private boolean printModeActive() {
      return ConfigUtils.isPrintModeActive();
   }

   private void deactivate() {
      if (GoManager.INSTANCE.isAutoActive()) {
         GoManager.INSTANCE.stop(null);
      }

      this.state = AutoWalkScanner.State.IDLE;
      this.target = null;
      this.legGoalCells = null;
      this.legGoalSet = null;
      this.dispatchedCandidates = List.of();
      this.selectedTarget = null;
      this.areaCandidates.clear();
      this.reachablePoolCount = 0;
      this.reachableKeys.clear();
      this.areaExtraCandidates.clear();
      this.extraReachableKeys.clear();
      this.extraReachableCount = 0;
      this.areaCenterSection = null;
      this.layerScanning = -1;
      this.scanSerial++;
      this.pendingScans = 0;
      this.scanResults.clear();
      this.sectionQueue.clear();
      this.cursorSection = null;
      this.visitedSections.clear();
      this.unreachableCooldown.clear();
      this.suspendedByManual = false;
   }

   private BlockPos playerSectionBase() {
      BlockPos var1 = this.mc.player.blockPosition();
      return new BlockPos(var1.getX() & -16, var1.getY() & -16, var1.getZ() & -16);
   }

   private boolean inSameSectionAsPlayer(BlockPos var1) {
      BlockPos var2 = this.mc.player.blockPosition();
      return var2.getX() >> 4 == var1.getX() >> 4 && var2.getY() >> 4 == var1.getY() >> 4 && var2.getZ() >> 4 == var1.getZ() >> 4;
   }

   private boolean isChunkVisible(int var1, int var2) {
      LocalPlayer var3 = this.mc.player;
      if (var3 == null) {
         return false;
      } else {
         int var4 = (Integer)this.mc.options.renderDistance().get();
         int var5 = var1 - (var3.getBlockX() >> 4);
         int var6 = var2 - (var3.getBlockZ() >> 4);
         return var5 * var5 + var6 * var6 <= var4 * var4;
      }
   }

   private static long sectionKey(BlockPos var0) {
      return sectionKey(var0.getX() >> 4, var0.getY() >> 4, var0.getZ() >> 4);
   }

   private static long sectionKey(int var0, int var1, int var2) {
      return BlockPos.asLong(var0, var1, var2);
   }

   private static final class SectionScanResult {
      final int serial;
      final BlockPos section;
      final int layer;
      final LongArrayList positions = new LongArrayList();
      final ArrayList<BlockState> expected = new ArrayList<>();
      final LongArrayList extraPositions = new LongArrayList();

      SectionScanResult(int var1, BlockPos var2, int var3) {
         this.serial = var1;
         this.section = var2;
         this.layer = var3;
      }
   }

   private static enum State {
      IDLE,
      SCANNING,
      DRIVING,
      ARRIVED_WAITING,
      DONE;
   }
}
