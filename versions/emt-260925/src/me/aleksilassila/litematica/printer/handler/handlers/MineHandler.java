package me.aleksilassila.litematica.printer.handler.handlers;

import fi.dy.masa.malilib.config.IConfigOptionListEntry;
import fi.dy.masa.malilib.util.restrictions.UsageRestriction.ListType;
import fi.dy.masa.tweakeroo.config.Configs.Lists;
import fi.dy.masa.tweakeroo.tweaks.PlacementTweaks;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.ExcavateListMode;
import me.aleksilassila.litematica.printer.enums.MineSelectionType;
import me.aleksilassila.litematica.printer.enums.PrintModeType;
import me.aleksilassila.litematica.printer.handler.ClientPlayerTickHandler;
import me.aleksilassila.litematica.printer.handler.ClientPlayerTickManager;
import me.aleksilassila.litematica.printer.mixin_extension.BlockBreakResult;
import me.aleksilassila.litematica.printer.printer.ActionManager;
import me.aleksilassila.litematica.printer.printer.BlockPosCooldownManager;
import me.aleksilassila.litematica.printer.utils.BreakUtils;
import me.aleksilassila.litematica.printer.utils.ConfigUtils;
import me.aleksilassila.litematica.printer.utils.LitematicaUtils;
import me.aleksilassila.litematica.printer.utils.MessageUtils;
import me.aleksilassila.litematica.printer.utils.ModUtils;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.BlockPos.MutableBlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

public class MineHandler extends ClientPlayerTickHandler {
   public static final String NAME = "mine";
   private final MineBreakExecutor analyzer = new MineBreakExecutor();
   private final MineToolSession toolSession = new MineToolSession();
   private final List<MineBreakExecutor.Target> candidates = new ArrayList<>();
   private boolean carryCandidates;
   @Nullable
   private BlockPos activeMinePos;
   private static boolean tweakerooMissingWarned;

   public MineHandler() {
      super("mine", PrintModeType.MINE, Configs.Core.MINE, Configs.Mine.MINE_SELECTION_TYPE, true);
   }

   @Override
   public boolean isWithinWorkRange(BlockPos var1) {
      if (Configs.Mine.MINE_SELECTION_TYPE.getOptionListValue() != MineSelectionType.LITEMATICA_RENDER_LAYER) {
         return super.isWithinWorkRange(var1);
      } else {
         BlockState var2 = LitematicaUtils.getSchematicBlockState(var1);
         return var2 != null && !var2.isAir() && LitematicaUtils.isPositionWithinRange(var1);
      }
   }

   @Override
   public void tick() {
      if (!ClientPlayerTickManager.FLUID.hasPendingFluidWork()) {
         super.tick();
      }
   }

   private boolean isParallelMode() {
      return Configs.Mine.BREAK_PARALLEL.getBooleanValue();
   }

   private static void warnTweakerooMissingOnce() {
      if (!tweakerooMissingWarned) {
         tweakerooMissingWarned = true;
         MessageUtils.setOverlayMessage("挖掘限制预设为 Tweakeroo，但未安装 Tweakeroo：本次不挖掘任何方块（防止限制被静默放行）");
      }
   }

   public static boolean mineRestriction(BlockState var0) {
      return mineRestriction(null, var0);
   }

   public static boolean mineRestriction(@Nullable BlockPos var0, BlockState var1) {
      if (!BreakUtils.breakRestriction(Minecraft.getInstance().level, var0, var1)) {
         return false;
      } else if (Configs.Mine.EXCAVATE_LIMITER.getOptionListValue().equals(ExcavateListMode.TWEAKEROO)) {
         if (!ModUtils.isTweakerooLoaded()) {
            warnTweakerooMissingOnce();
            return false;
         } else {
            ListType var3 = PlacementTweaks.BLOCK_TYPE_BREAK_RESTRICTION.getListType();
            if (var3 == ListType.BLACKLIST) {
               return Lists.BLOCK_TYPE_BREAK_RESTRICTION_BLACKLIST
                  .getStrings()
                  .stream()
                  .noneMatch(var2x -> BreakUtils.matchesRule(var2x, Minecraft.getInstance().level, var0, var1));
            } else {
               return var3 == ListType.WHITELIST
                  ? Lists.BLOCK_TYPE_BREAK_RESTRICTION_WHITELIST
                     .getStrings()
                     .stream()
                     .anyMatch(var2x -> BreakUtils.matchesRule(var2x, Minecraft.getInstance().level, var0, var1))
                  : true;
            }
         }
      } else {
         IConfigOptionListEntry var2 = Configs.Mine.EXCAVATE_LIMIT.getOptionListValue();
         if (var2 == ListType.BLACKLIST) {
            return Configs.Mine.EXCAVATE_BLACKLIST
               .getStrings()
               .stream()
               .noneMatch(var2x -> BreakUtils.matchesRule(var2x, Minecraft.getInstance().level, var0, var1));
         } else {
            return var2 == ListType.WHITELIST
               ? Configs.Mine.EXCAVATE_WHITELIST
                  .getStrings()
                  .stream()
                  .anyMatch(var2x -> BreakUtils.matchesRule(var2x, Minecraft.getInstance().level, var0, var1))
               : true;
         }
      }
   }

   @Override
   protected int getTickInterval() {
      return Configs.Mine.BREAK_INTERVAL.getIntegerValue();
   }

   @Override
   protected int getMaxExecutions() {
      return this.isParallelMode() ? 0 : Configs.Mine.BREAK_BLOCKS_PER_TICK.getIntegerValue();
   }

   @Override
   protected boolean canIterate() {
      if (Configs.Mine.BREAK_NON_BLOCKING.getBooleanValue() && BreakUtils.isPlayerMining()) {
         return false;
      } else {
         return !this.isParallelMode() ? true : this.activeMinePos == null && !BreakUtils.INSTANCE.hasActiveDestroyTarget();
      }
   }

   @Override
   protected void preprocess() {
      if (this.isParallelMode()) {
         if (!this.carryCandidates) {
            this.candidates.clear();
         }

         this.carryCandidates = false;
         this.analyzer.beginTick();
         this.toolSession.beginTick();
         this.continueActiveMineTarget();
      }
   }

   private static boolean isSuspiciousBlock(BlockState var0) {
      return var0.is(Blocks.SUSPICIOUS_SAND) || var0.is(Blocks.SUSPICIOUS_GRAVEL);
   }

   private boolean isArchaeologyProtected(BlockPos var1, BlockState var2) {
      if (!Configs.Mine.ARCHAEOLOGY_MODE.getBooleanValue()) {
         return false;
      } else if (isSuspiciousBlock(var2)) {
         return true;
      } else {
         int var3 = this.level.getMaxY();
         MutableBlockPos var4 = var1.mutable();

         while (var4.getY() < var3) {
            var4.move(Direction.UP);
            if (isSuspiciousBlock(this.level.getBlockState(var4))) {
               return true;
            }
         }

         return false;
      }
   }

   @Override
   public boolean canProcessPos(BlockPos var1) {
      if (Configs.Mine.BREAK_NON_BLOCKING.getBooleanValue() && BreakUtils.isPlayerMining()) {
         return false;
      } else if (!this.isOnCooldown(var1) && !BlockPosCooldownManager.INSTANCE.isOnCooldown(this.level, "fluid", var1)) {
         BlockState var2 = this.level.getBlockState(var1);
         return BreakUtils.canBreakBlock(var1) && mineRestriction(var1, var2) && !this.isArchaeologyProtected(var1, var2);
      } else {
         return false;
      }
   }

   @Override
   protected void executeIteration(BlockPos var1, AtomicReference<Boolean> var2) {
      if (this.isParallelMode()) {
         if (!BreakUtils.INSTANCE.isRecentlyBroken(var1) && !BreakUtils.INSTANCE.isPendingDelayedDestroy(var1)) {
            MineBreakExecutor.Target var3 = this.analyzer.analyze(var1);
            if (var3 != null) {
               this.candidates.add(var3);
            }
         }
      } else {
         if (BreakUtils.INSTANCE.hasActiveDestroyTarget() && !BreakUtils.INSTANCE.isDestroyingPos(var1)) {
            var2.set(true);
            return;
         }

         BlockBreakResult var4 = BreakUtils.INSTANCE.continueDestroyBlock(var1);
         if (var4 == BlockBreakResult.IN_PROGRESS) {
            BreakUtils.INSTANCE.suppressQueuedBreaks(2);
         }

         if (var4 == BlockBreakResult.IN_PROGRESS || var4 == BlockBreakResult.COMPLETED_WAIT) {
            var2.set(true);
         }

         this.setCooldown(var1, ConfigUtils.getBreakCooldown());
      }
   }

   @Override
   protected void stopIteration(boolean var1) {
      this.carryCandidates = var1;
      if (this.isParallelMode() && !var1) {
         if (!ActionManager.INSTANCE.needWaitModifyLook && this.activeMinePos == null && !this.candidates.isEmpty()) {
            this.candidates.sort(this.toolSession.comparator(this.player));
            MineBreakExecutor.Target var2 = this.candidates.get(0);
            MineBreakExecutor.Target var3 = this.toolSession.selectTarget(this.candidates, this.analyzer, this.player);
            this.executeToolSession(var3, MineToolSession.distanceScore(this.player, var2));
         }

         this.candidates.clear();
      }
   }

   private void continueActiveMineTarget() {
      BlockPos var1 = this.activeMinePos;
      if (var1 != null) {
         if (!this.canContinueActiveMineTarget(var1)) {
            this.activeMinePos = null;
         } else {
            if (BreakUtils.INSTANCE.hasActiveDestroyTarget() && !BreakUtils.INSTANCE.isDestroyingPos(var1)) {
               return;
            }

            BlockBreakResult var2 = BreakUtils.INSTANCE.continueDestroyBlockForMine(var1, Direction.DOWN, false);
            if (var2 == BlockBreakResult.IN_PROGRESS) {
               BreakUtils.INSTANCE.suppressQueuedBreaks(2);
               this.toolSession.consumeAction();
            } else if (var2 == BlockBreakResult.COMPLETED || var2 == BlockBreakResult.COMPLETED_WAIT) {
               this.toolSession.consumeAction();
            }

            this.toolSession.onTargetResolved(var2, var1);
            if (var2 != BlockBreakResult.IN_PROGRESS) {
               this.activeMinePos = null;
               this.setCooldown(var1, ConfigUtils.getBreakCooldown());
            }
         }
      }
   }

   private boolean canContinueActiveMineTarget(BlockPos var1) {
      if (var1 != null && PlayerUtils.canInteracted(var1) && BreakUtils.canBreakBlock(var1)) {
         BlockState var2 = this.level.getBlockState(var1);
         return mineRestriction(var1, var2) && !this.isArchaeologyProtected(var1, var2);
      } else {
         return false;
      }
   }

   private void executeToolSession(MineBreakExecutor.Target var1, double var2) {
      this.toolSession.startSession(var1);
      if (this.toolSession.ensureHandToolProtected(this.player, var1)) {
         BlockBreakResult var4 = this.executeSessionTarget(var1, !this.analyzer.isCurrentToolEffective(var1));
         if (!this.toolSession.shouldStop(var4, this.activeMinePos != null)) {
            for (MineBreakExecutor.Target var6 : this.candidates) {
               if (var6 != var1) {
                  if (!this.toolSession.hasInstantBudget()) {
                     break;
                  }

                  if (this.toolSession.matchesSessionTool(this.analyzer, var6)) {
                     if (!this.toolSession.isInsideFrontier(this.player, var6, var2) || !this.toolSession.ensureHandToolProtected(this.player, var6)) {
                        break;
                     }

                     var4 = this.executeSessionTarget(var6, false);
                     if (this.toolSession.shouldStop(var4, this.activeMinePos != null)) {
                        break;
                     }
                  }
               }
            }
         }
      }
   }

   private BlockBreakResult executeSessionTarget(MineBreakExecutor.Target var1, boolean var2) {
      boolean var3 = this.player != null && var1.shouldSwitchToRecoveryTool(this.player.getMainHandItem());
      BlockBreakResult var4 = this.executeMineTarget(var1, var2 || var3);
      if (var4 != BlockBreakResult.FAILED) {
         this.setCooldown(var1.pos(), ConfigUtils.getBreakCooldown());
      }

      if (var4 == BlockBreakResult.COMPLETED || var4 == BlockBreakResult.COMPLETED_WAIT) {
         this.toolSession.consumeInstantBudget();
      }

      if (var4 == BlockBreakResult.IN_PROGRESS || var4 == BlockBreakResult.COMPLETED || var4 == BlockBreakResult.COMPLETED_WAIT) {
         this.toolSession.consumeAction();
      }

      this.toolSession.onTargetResolved(var4, var1.pos());
      return var4;
   }

   private BlockBreakResult executeMineTarget(MineBreakExecutor.Target var1, boolean var2) {
      if (BreakUtils.INSTANCE.hasActiveDestroyTarget() && !BreakUtils.INSTANCE.isDestroyingPos(var1.pos())) {
         return BlockBreakResult.ABORTED;
      } else {
         BlockBreakResult var3 = BreakUtils.INSTANCE.continueDestroyBlockForMine(var1.pos(), Direction.DOWN, var2);
         if (var3 == BlockBreakResult.IN_PROGRESS) {
            BreakUtils.INSTANCE.suppressQueuedBreaks(2);
            this.activeMinePos = var1.pos();
         }

         return var3;
      }
   }
}
