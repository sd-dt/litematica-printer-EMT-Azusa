package me.aleksilassila.litematica.printer.handler;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.malilib.config.options.ConfigBoolean;
import fi.dy.masa.malilib.config.options.ConfigOptionList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import lombok.Generated;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.IterationOrderType;
import me.aleksilassila.litematica.printer.enums.MineSelectionType;
import me.aleksilassila.litematica.printer.enums.PrintModeType;
import me.aleksilassila.litematica.printer.enums.WorkingModeType;
import me.aleksilassila.litematica.printer.go.GhastFlyer;
import me.aleksilassila.litematica.printer.printer.ActionManager;
import me.aleksilassila.litematica.printer.printer.BlockPosCooldownManager;
import me.aleksilassila.litematica.printer.printer.PrinterBox;
import me.aleksilassila.litematica.printer.printer.SchematicStateCache;
import me.aleksilassila.litematica.printer.utils.ConfigUtils;
import me.aleksilassila.litematica.printer.utils.LitematicaUtils;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.HitResult.Type;
import org.jetbrains.annotations.Nullable;

public abstract class ClientPlayerTickHandler extends ConfigUtils {
   @Nullable
   public final AtomicReference<PrinterBox> boxRef;
   private final String id;
   @Nullable
   private final PrintModeType printMode;
   @Nullable
   private final ConfigBoolean enableConfig;
   @Nullable
   private final ConfigOptionList selectionType;
   private final AtomicReference<Boolean> skipIteration = new AtomicReference<>(false);
   private final Queue<GuiBlockInfo> guiQueue = new ConcurrentLinkedQueue<>();
   private Iterator<BlockPos> cachedIterator = null;
   @Nullable
   private PrinterBox cachedIteratorBox = null;
   private static final int TRAVERSAL_STARVE_LIMIT_TICKS = 10;
   private int traversalStarveTicks = 0;
   private int lastSweptY = Integer.MIN_VALUE;
   private int expandRange = -1;
   private static final int MAX_IDLE_BACKOFF_TICKS = 10;
   private static final double REBUILD_MOVE_DISTANCE = 0.4;
   private boolean playerMovedThisTick;
   private int idleBackoffTicks = 1;
   private long nextScanAllowedAt = -1L;
   private long lastSeenCacheRevision = -1L;
   private final Map<String, String> cooldownTypeCache = new HashMap<>();
   protected Minecraft mc;
   protected ClientLevel level;
   protected LocalPlayer player;
   protected ClientPacketListener connection;
   protected MultiPlayerGameMode gameMode;
   protected GameType gameType;
   @Nullable
   protected HitResult hitResult;
   @Nullable
   protected BlockHitResult blockHitResult;
   @Nullable
   private PrinterBox lastBox;
   @Nullable
   private BlockPos lastPos;
   @Nullable
   private BlockPos prevPlayerBlockPos = null;
   private boolean lastExecuteConsumedQuota = true;
   private boolean lastIterationIdle = false;
   private long lastTickTime = -1L;
   private int renderIndex = 0;
   private int guiCacheTicks;
   private static long tickBudgetDeadlineNanos;
   private static long tickBudgetTick = Long.MIN_VALUE;

   protected ClientPlayerTickHandler(String var1, @Nullable PrintModeType var2, @Nullable ConfigBoolean var3, @Nullable ConfigOptionList var4, boolean var5) {
      this.id = var1;
      this.printMode = var2;
      this.enableConfig = var3;
      this.selectionType = var4;
      this.boxRef = var5 ? new AtomicReference<>() : null;
      this.updateVariables();
   }

   protected void updateVariables() {
      this.mc = Minecraft.getInstance();
      this.level = this.mc.level;
      this.player = this.mc.player;
      this.connection = this.mc.getConnection();
      this.gameMode = this.mc.gameMode;
      this.gameType = this.gameMode == null ? null : this.gameMode.getPlayerMode();
      this.hitResult = this.mc.hitResult;
      this.blockHitResult = this.hitResult != null && this.hitResult.getType() == Type.BLOCK ? (BlockHitResult)this.hitResult : null;
   }

   public void tick() {
      this.lastIterationIdle = false;
      if (this.guiCacheTicks > 0) {
         this.guiCacheTicks--;
      } else {
         this.guiQueue.clear();
         this.renderIndex = 0;
      }

      int var1 = this.getTickInterval();
      if (var1 > 0) {
         long var2 = ClientPlayerTickManager.getCurrentHandlerTime();
         if (this.lastTickTime != -1L && var2 - this.lastTickTime < (long)var1) {
            return;
         }

         this.lastTickTime = var2;
      }

      if (!isPrinterEnable()) {
         this.lastPos = null;
      } else if (!this.isConfigAllowed()) {
         this.lastPos = null;
      } else if (GhastFlyer.isEscapingTier2()) {
         this.lastPos = null;
      } else {
         this.updateVariables();
         if (this.mc != null && this.level != null && this.player != null && this.connection != null && this.gameMode != null && this.gameType != null) {
            this.updateBox();
            if (!this.idleBackoffEnabled() || !this.shouldSkipForIdleBackoff()) {
               beginTickBudget();
               this.preprocess();
               if (!this.iterateBlocks()) {
                  this.lastPos = null;
               }
            }
         } else {
            this.lastPos = null;
         }
      }
   }

   private void updateBox() {
      if (this.boxRef != null) {
         BlockPos var1 = new BlockPos(
            new Vec3i((int)Math.round(this.player.getX()), (int)Math.round(this.player.getEyeY()), (int)Math.round(this.player.getZ()))
         );
         PrinterBox var2 = this.boxRef.get();
         int var3 = Configs.Core.CHECK_PLAYER_INTERACTION_RANGE.getBooleanValue() ? (int)PlayerUtils.getInteractionRange(5.0) : getWorkRange();
         boolean var4 = Configs.Print.PRINT_FAST_DIRECTIONAL_PLACEMENT.getBooleanValue() && this.getPrintMode() == PrintModeType.PRINTER;
         boolean var5 = Configs.Core.MOVE_ADAPTIVE_ITERATION.getBooleanValue() && this.getPrintMode() == PrintModeType.MINE || var4;
         if (var4 && this.player.getDeltaMovement().length() * 20.0 < 14.0) {
            var5 = false;
         }

         byte var6 = -1;
         int var7 = 1;
         if (var5 && this.prevPlayerBlockPos != null) {
            int var8 = var1.getX() - this.prevPlayerBlockPos.getX();
            int var9 = var1.getY() - this.prevPlayerBlockPos.getY();
            int var10 = var1.getZ() - this.prevPlayerBlockPos.getZ();
            int var11 = Math.abs(var8);
            int var12 = Math.abs(var9);
            int var13 = Math.abs(var10);
            if (var11 >= var12 && var11 >= var13) {
               var6 = 0;
               var7 = var8 >= 0 ? 1 : -1;
            } else if (var12 >= var13) {
               var6 = 1;
               var7 = var9 >= 0 ? 1 : -1;
            } else {
               var6 = 2;
               var7 = var10 >= 0 ? 1 : -1;
            }

            if (var11 == 0 && var12 == 0 && var13 == 0) {
               var6 = -1;
            }
         }

         if (var4 && var5 && var6 < 0) {
            double var21 = this.player.getDeltaMovement().x;
            double var25 = this.player.getDeltaMovement().y;
            double var27 = this.player.getDeltaMovement().z;
            double var14 = Math.abs(var21);
            double var16 = Math.abs(var25);
            double var18 = Math.abs(var27);
            if (var14 >= var16 && var14 >= var18) {
               var6 = 0;
               var7 = var21 >= 0.0 ? 1 : -1;
            } else if (var16 >= var18) {
               var6 = 1;
               var7 = var25 >= 0.0 ? 1 : -1;
            } else {
               var6 = 2;
               var7 = var27 >= 0.0 ? 1 : -1;
            }
         }

         this.playerMovedThisTick = this.prevPlayerBlockPos != null && !this.prevPlayerBlockPos.equals(var1);
         this.prevPlayerBlockPos = var1;
         boolean var22 = var2 == null || !var2.equals(this.lastBox) || this.lastPos == null || this.expandRange != var3 || !this.lastPos.closerThan(var1, 0.4);
         if (var5 && var6 >= 0 && this.lastPos != null) {
            int var23 = var6 == 0 ? var1.getX() - this.lastPos.getX() : (var6 == 1 ? var1.getY() - this.lastPos.getY() : var1.getZ() - this.lastPos.getZ());
            if ((double)Math.abs(var23) > (double)var3 * 0.5) {
               var22 = true;
            }
         }

         if (var22) {
            this.lastPos = var1;
            this.expandRange = var3;
            if (var5 && var6 >= 0 && Configs.Core.MOTION_AHEAD.getIntegerValue() > 0) {
               var2 = this.buildMotionBox(var1, this.expandRange, var6, var7, Configs.Core.MOTION_AHEAD.getIntegerValue());
            } else {
               var2 = new PrinterBox(var1).expand(this.expandRange, this.expandRange, this.expandRange);
            }

            this.lastBox = var2;
            this.boxRef.set(var2);
            var2.iterationMode = (IterationOrderType)Configs.Core.ITERATION_ORDER.getOptionListValue();
            var2.xIncrement = !Configs.Core.X_REVERSE.getBooleanValue();
            var2.yIncrement = !Configs.Core.Y_REVERSE.getBooleanValue();
            var2.zIncrement = !Configs.Core.Z_REVERSE.getBooleanValue();
            if (var5 && var6 >= 0) {
               IterationOrderType.Axis var24 = var6 == 0 ? IterationOrderType.Axis.X : (var6 == 1 ? IterationOrderType.Axis.Y : IterationOrderType.Axis.Z);
               var2.iterationMode = IterationOrderType.primaryFirst(var2.iterationMode, var24);
               boolean var26 = var7 <= 0;
               if (var6 == 0) {
                  var2.xIncrement = var26;
               } else if (var6 == 1) {
                  var2.yIncrement = var26;
               } else {
                  var2.zIncrement = var26;
               }
            }

            this.cachedIterator = null;
            this.idleBackoffTicks = 1;
            this.nextScanAllowedAt = -1L;
         }
      }
   }

   private PrinterBox buildMotionBox(BlockPos var1, int var2, int var3, int var4, int var5) {
      int var6 = var1.getX();
      int var7 = var1.getY();
      int var8 = var1.getZ();
      int var9 = var6 - var2;
      int var10 = var6 + var2;
      int var11 = var7 - var2;
      int var12 = var7 + var2;
      int var13 = var8 - var2;
      int var14 = var8 + var2;
      if (var3 == 0) {
         if (var4 > 0) {
            var10 += var5;
         } else {
            var9 -= var5;
         }
      } else if (var3 == 1) {
         if (var4 > 0) {
            var12 += var5;
         } else {
            var11 -= var5;
         }
      } else if (var4 > 0) {
         var14 += var5;
      } else {
         var13 -= var5;
      }

      return new PrinterBox(var9, var11, var13, var10, var12, var14);
   }

   private boolean iterateBlocks() {
      if (this.boxRef != null && this.canExecute()) {
         PrinterBox var1 = this.boxRef.get();
         if (var1 != null && this.canIterate()) {
            if (this.cachedIterator == null || this.cachedIteratorBox == null || !this.cachedIteratorBox.equals(var1)) {
               this.cachedIterator = var1.iterator();
               this.cachedIteratorBox = var1;
               this.lastSweptY = Integer.MIN_VALUE;
            }

            int var2 = this.getMaxExecutions();
            int var3 = this.getIterationTimeLimit();
            boolean var4 = Configs.Core.DEBUG_OUTPUT.getBooleanValue();
            boolean var5 = this.isSchematicHandler();
            long var6 = getTickBudgetDeadlineNanos();
            byte var8 = 10;
            int var9 = 0;
            this.skipIteration.set(false);
            this.guiQueue.clear();
            this.renderIndex = 0;
            int var10 = 0;
            int var11 = 0;
            boolean var12 = false;
            boolean var13 = var2 > 0 && this.traversalStarveTicks >= 10;
            if (!var13) {
               var10 = this.processFastRetry(var2, this.skipIteration);
               if (this.skipIteration.get()) {
                  this.stopIteration(true);
                  return true;
               }
            }

            this.traversalStarveTicks = 0;
            var11 = var10;
            if (!var13 && (var2 <= 0 || var10 < var2)) {
               int var14 = this.processTargetedScan(var2 <= 0 ? -1 : var2 - var10, this.skipIteration);
               if (var14 > 0) {
                  var10 += var14;
                  var11 += var14;
               }

               if (this.skipIteration.get()) {
                  this.stopIteration(true);
                  return true;
               }
            }

            var12 = var10 > 0;
            if (var2 > 0 && var10 >= var2) {
               this.traversalStarveTicks++;
               this.stopIteration(true);
               return true;
            } else {
               while (this.cachedIterator.hasNext()) {
                  if (!this.skipIteration.get() && !ActionManager.INSTANCE.needWaitModifyLook) {
                     BlockPos var18 = this.cachedIterator.next();
                     if (var18 == null) {
                        continue;
                     }

                     if (var6 > 0L && var18.getY() != this.lastSweptY && this.lastSweptY != Integer.MIN_VALUE && System.nanoTime() >= var6) {
                        this.stopIteration(true);
                        return true;
                     }

                     this.lastSweptY = var18.getY();
                     if (var6 > 0L) {
                        if (++var9 % var8 == 0 && System.nanoTime() >= var6) {
                           this.stopIteration(true);
                           return true;
                        }
                     }

                     if (!PlayerUtils.canInteracted(var18) || !this.isWithinWorkRange(var18) || this.shouldSkipFromScan(var18)) {
                        continue;
                     }

                     if (var4) {
                        GuiBlockInfo var15 = var5
                           ? new GuiBlockInfo(this.level, SchematicWorldHandler.getSchematicWorld(), var18)
                           : new GuiBlockInfo(this.level, null, var18);
                        var15.interacted = true;
                        var15.posInSelectionRange = true;
                        var15.execute = !this.isOnCooldown(var18) && this.canProcessPos(var18);
                        this.addGuiInfo(var15);
                     }

                     if (this.isVerifiedNoWork(var18)) {
                        continue;
                     }

                     var11++;
                     if (this.isOnCooldown(var18) || !this.canProcessPos(var18)) {
                        continue;
                     }

                     this.lastExecuteConsumedQuota = true;
                     this.executeIteration(var18, this.skipIteration);
                     var12 |= this.lastExecuteConsumedQuota;
                     if (!this.skipIteration.get()) {
                        if (var2 <= 0 || !this.lastExecuteConsumedQuota || ++var10 < var2) {
                           continue;
                        }
                     }

                     this.stopIteration(true);
                     return true;
                  }

                  this.stopIteration(true);
                  return true;
               }

               this.cachedIterator = null;
               this.cachedIteratorBox = null;
               this.lastIterationIdle = !var12;
               this.stopIteration(false);
               if (this.idleBackoffEnabled()) {
                  if (this.playerMovedThisTick) {
                     this.idleBackoffTicks = 1;
                     this.nextScanAllowedAt = -1L;
                  } else {
                     this.idleBackoffTicks = var11 == 0 ? Math.min(this.idleBackoffTicks * 2, 10) : 1;
                     this.nextScanAllowedAt = ClientPlayerTickManager.getCurrentHandlerTime() + (long)this.idleBackoffTicks;
                  }
               }

               return false;
            }
         } else {
            return false;
         }
      } else {
         return false;
      }
   }

   protected void stopIteration(boolean var1) {
   }

   protected boolean isSchematicHandler() {
      return false;
   }

   protected boolean isVerifiedNoWork(BlockPos var1) {
      return false;
   }

   protected boolean shouldSkipFromScan(BlockPos var1) {
      return false;
   }

   protected boolean idleBackoffEnabled() {
      return false;
   }

   protected int processFastRetry(int var1, AtomicReference<Boolean> var2) {
      return 0;
   }

   protected boolean hasUrgentRetries() {
      return false;
   }

   public boolean wasIterationIdle() {
      return this.lastIterationIdle;
   }

   protected int processTargetedScan(int var1, AtomicReference<Boolean> var2) {
      return 0;
   }

   private boolean shouldSkipForIdleBackoff() {
      if (!this.hasUrgentRetries() && !this.playerMovedThisTick) {
         long var1 = SchematicStateCache.INSTANCE.getRevision();
         if (var1 != this.lastSeenCacheRevision) {
            this.lastSeenCacheRevision = var1;
            this.idleBackoffTicks = 1;
            this.nextScanAllowedAt = -1L;
            return false;
         } else {
            return this.nextScanAllowedAt > ClientPlayerTickManager.getCurrentHandlerTime();
         }
      } else {
         return false;
      }
   }

   private void addGuiInfo(GuiBlockInfo var1) {
      if (var1 != null) {
         this.guiQueue.add(var1);
         this.guiCacheTicks = 20;
      }
   }

   @Nullable
   public GuiBlockInfo nextGuiInfo() {
      if (this.guiQueue.isEmpty()) {
         return null;
      } else {
         GuiBlockInfo[] var1 = this.guiQueue.toArray(new GuiBlockInfo[0]);
         if (this.renderIndex >= var1.length) {
            this.renderIndex = 0;
            return var1[var1.length - 1];
         } else {
            return var1[this.renderIndex++];
         }
      }
   }

   @Nullable
   public GuiBlockInfo getLastGuiInfo() {
      if (this.guiQueue.isEmpty()) {
         return null;
      } else {
         GuiBlockInfo[] var1 = this.guiQueue.toArray(new GuiBlockInfo[0]);
         return var1[var1.length - 1];
      }
   }

   public void setGuiInfo(@Nullable GuiBlockInfo var1) {
      this.addGuiInfo(var1);
   }

   public int getGuiQueueSize() {
      return this.guiQueue.size();
   }

   private boolean isConfigAllowed() {
      if (!ConfigUtils.isPrinterEnable()) {
         return false;
      } else if (this.printMode != null && this.enableConfig != null) {
         WorkingModeType var1 = (WorkingModeType)Configs.Core.WORK_MODE.getOptionListValue();

         return switch (var1) {
            case SINGLE -> Configs.Core.WORK_MODE_TYPE.getOptionListValue().equals(this.printMode);
            case MULTI -> this.enableConfig.getBooleanValue();
         };
      } else {
         return this.enableConfig == null || this.enableConfig.getBooleanValue();
      }
   }

   protected int getTickInterval() {
      return -1;
   }

   protected int getMaxExecutions() {
      return -1;
   }

   protected int getIterationTimeLimit() {
      return Configs.Core.ITERATION_TIME_LIMIT.getIntegerValue();
   }

   private static void beginTickBudget() {
      long var0 = ClientPlayerTickManager.getCurrentHandlerTime();
      if (var0 != tickBudgetTick) {
         tickBudgetTick = var0;
         int var2 = Configs.Core.ITERATION_TIME_LIMIT.getIntegerValue();
         tickBudgetDeadlineNanos = var2 > 0 ? System.nanoTime() + (long)var2 * 1000000L : 0L;
      }
   }

   protected static long getTickBudgetDeadlineNanos() {
      return tickBudgetDeadlineNanos;
   }

   protected static boolean isTickBudgetExhausted() {
      return tickBudgetDeadlineNanos > 0L && System.nanoTime() >= tickBudgetDeadlineNanos;
   }

   protected void preprocess() {
   }

   protected boolean canExecute() {
      return true;
   }

   protected boolean canIterate() {
      return true;
   }

   public boolean canProcessPos(BlockPos var1) {
      return true;
   }

   protected void setExecuteConsumedQuota(boolean var1) {
      this.lastExecuteConsumedQuota = var1;
   }

   protected void executeIteration(BlockPos var1, AtomicReference<Boolean> var2) {
   }

   public boolean isOnCooldown(@Nullable BlockPos var1) {
      return this.level != null && var1 != null ? BlockPosCooldownManager.INSTANCE.isOnCooldown(this.level, this.id, var1) : true;
   }

   public boolean isOnCooldown(String var1, @Nullable BlockPos var2) {
      return this.level != null && var2 != null ? BlockPosCooldownManager.INSTANCE.isOnCooldown(this.level, this.cachedCooldownType(var1), var2) : true;
   }

   public void setCooldown(@Nullable BlockPos var1, int var2) {
      if (this.level != null && var1 != null && var2 >= 1) {
         BlockPosCooldownManager.INSTANCE.setCooldown(this.level, this.id, var1, var2);
      }
   }

   public void setCooldown(String var1, @Nullable BlockPos var2, int var3) {
      if (this.level != null && var2 != null && var3 >= 1) {
         BlockPosCooldownManager.INSTANCE.setCooldown(this.level, this.cachedCooldownType(var1), var2, var3);
      }
   }

   private String cachedCooldownType(String var1) {
      return this.cooldownTypeCache.computeIfAbsent(var1, var1x -> this.id + "_" + var1x);
   }

   protected Direction[] getPlayerOrderedByNearest() {
      return Direction.orderedByNearest(this.player);
   }

   protected Direction getPlayerPlacementDirection() {
      return Direction.orderedByNearest(this.player)[0].getOpposite();
   }

   protected boolean needsRangeCheck() {
      return true;
   }

   public boolean isWithinWorkRange(BlockPos var1) {
      if (!this.needsRangeCheck()) {
         return true;
      } else {
         boolean var2 = this.isSchematicHandler();
         boolean var3 = this.selectionType != null && this.selectionType.getOptionListValue() == MineSelectionType.PLANE_UNBOUNDED;
         return var3 || (var2 ? LitematicaUtils.isSchematicBlock(var1) : LitematicaUtils.isWithinSelection1ModeRange(var1, this.rangeHorizontalMargin()))
            ? this.selectionType == null || PlayerUtils.isPositionInSelectionRange(this.player, var1, this.selectionType)
            : false;
      }
   }

   protected int rangeHorizontalMargin() {
      return 0;
   }

   @Nullable
   @Generated
   public AtomicReference<PrinterBox> getBoxRef() {
      return this.boxRef;
   }

   @Generated
   public String getId() {
      return this.id;
   }

   @Nullable
   @Generated
   public PrintModeType getPrintMode() {
      return this.printMode;
   }

   @Nullable
   @Generated
   public ConfigBoolean getEnableConfig() {
      return this.enableConfig;
   }

   @Nullable
   @Generated
   public ConfigOptionList getSelectionType() {
      return this.selectionType;
   }

   @Generated
   public int getRenderIndex() {
      return this.renderIndex;
   }
}
