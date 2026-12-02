package me.aleksilassila.litematica.printer.handler.handlers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.concurrent.atomic.AtomicReference;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.PrintModeType;
import me.aleksilassila.litematica.printer.handler.ClientPlayerTickHandler;
import me.aleksilassila.litematica.printer.printer.ActionManager;
import me.aleksilassila.litematica.printer.printer.action.Action;
import me.aleksilassila.litematica.printer.utils.BreakUtils;
import me.aleksilassila.litematica.printer.utils.ConfigUtils;
import me.aleksilassila.litematica.printer.utils.InventoryUtils;
import me.aleksilassila.litematica.printer.utils.MessageUtils;
import me.aleksilassila.litematica.printer.utils.PinYinSearchUtils;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class FluidHandler extends ClientPlayerTickHandler {
   public static final String NAME = "fluid";
   private static final Logger LOGGER = LoggerFactory.getLogger("litematica-printer/fluid-diag");
   private static final Map<String, Long> diagLast = new HashMap<>();
   private static final Direction[] HORIZONTAL = new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST};
   private static final int NEIGHBOUR_WAIT_TICKS = 2;
   private static final int MAX_REMOVALS_PER_TICK = 8;
   private final Map<Long, FluidHandler.CoverBlock> simplePlaced = new HashMap<>();
   private final Map<Long, FluidHandler.PendingRemoval> simplePending = new HashMap<>();
   @Nullable
   private ClientLevel trackedLevel;
   private boolean holdIterationThisTick;
   private boolean warnedBothModes;
   List<String> fillBlocks = new ArrayList<>();
   int fillBlockMatchModeRevision = -1;
   List<Item> fillItems = new ArrayList<>();
   private List<Item> simpleFillItems = List.of();
   List<String> fluidBlocks = new ArrayList<>();
   int fluidBlockMatchModeRevision = -1;
   List<Fluid> fluids = List.of();
   private boolean fluidWorkPending;

   static void diag(String var0) {
      if (Configs.Core.DEBUG_OUTPUT.getBooleanValue()) {
         String var1 = var0.length() > 24 ? var0.substring(0, 24) : var0;
         long var2 = System.currentTimeMillis();
         Long var4 = diagLast.get(var1);
         if (var4 == null || var2 - var4 >= 500L) {
            diagLast.put(var1, var2);
            LOGGER.info("[fluid-simple] " + var0);
         }
      }
   }

   private static int removalsPerTick() {
      int var0 = Configs.Mine.BREAK_BLOCKS_PER_TICK.getIntegerValue();
      return var0 <= 0 ? 32 : Math.max(16, var0);
   }

   public FluidHandler() {
      super("fluid", PrintModeType.FLUID, Configs.Core.FLUID, Configs.Fluid.FLUID_SELECTION_TYPE, true);
   }

   ClientLevel world() {
      return this.level;
   }

   LocalPlayer player() {
      return this.player;
   }

   @Override
   protected int getTickInterval() {
      return 1;
   }

   @Override
   protected int getMaxExecutions() {
      return Configs.Print.PLACE_BLOCKS_PER_TICK.getIntegerValue();
   }

   @Override
   protected int rangeHorizontalMargin() {
      return 1;
   }

   @Override
   protected void preprocess() {
      if (this.level != this.trackedLevel) {
         this.trackedLevel = this.level;
         this.simplePlaced.clear();
         this.simplePending.clear();
         this.holdIterationThisTick = false;
      }

      List var1 = Configs.Fluid.FLUID_REPLACE_BLOCK_LIST.getStrings();
      int var2 = PinYinSearchUtils.getMatchModeRevision();
      if (var2 != this.fillBlockMatchModeRevision || !var1.equals(this.fillBlocks)) {
         this.fillBlockMatchModeRevision = var2;
         this.fillBlocks = new ArrayList<>(var1);
         this.fillItems = new ArrayList<>();

         for (String var4 : this.fillBlocks) {
            List var5 = BuiltInRegistries.ITEM.stream().filter(var1x -> PinYinSearchUtils.matchName(var4, new ItemStack(var1x))).toList();
            if (var5.size() <= 32) {
               this.fillItems.addAll(var5);
            }
         }
      }

      List var8 = Configs.Fluid.FLUID_LIST.getStrings();
      if (var2 != this.fluidBlockMatchModeRevision || !var8.equals(this.fluidBlocks)) {
         this.fluidBlockMatchModeRevision = var2;
         this.fluidBlocks = new ArrayList<>(var8);
         this.fluids = new ArrayList<>();

         for (String var11 : this.fluidBlocks) {
            List var6 = BuiltInRegistries.FLUID
               .stream()
               .filter(var1x -> PinYinSearchUtils.matchName(var11, var1x.defaultFluidState().createLegacyBlock()))
               .toList();
            this.fluids.addAll(var6);
         }
      }

      ArrayList var10 = new ArrayList();

      for (Item var14 : this.fillItems) {
         Block var7 = Block.byItem(var14);
         if (var7 != null && !(var7 instanceof FallingBlock) && !(var7 instanceof LiquidBlock)) {
            var10.add(var14);
         }
      }

      this.simpleFillItems = var10.isEmpty() ? new ArrayList<>(this.fillItems) : var10;
      diag(
         "simpleFillItems="
            + this.simpleFillItems.size()
            + " (回退="
            + var10.isEmpty()
            + ") 清单="
            + this.fillBlocks
            + " 简单模式="
            + Configs.Fluid.FLUID_SIMPLE_MODE.getBooleanValue()
            + " 秒破模式="
            + Configs.Fluid.FLUID_INSTANT_BREAK_MODE.getBooleanValue()
      );
      boolean var13 = Configs.Fluid.FLUID_SIMPLE_MODE.getBooleanValue();
      boolean var15 = Configs.Fluid.FLUID_INSTANT_BREAK_MODE.getBooleanValue();
      this.updateFluidWorkPending();
      if (var15 && var13 && !this.warnedBothModes) {
         this.warnedBothModes = true;
         MessageUtils.setOverlayMessage("排流体：秒破方块排流体与更好的排流体同时开启，正在按【秒破方块排流体】执行");
      }

      if (var15) {
         this.simplePlaced.clear();
         this.simplePending.clear();
         this.holdIterationThisTick = false;
         FluidInstantBreak.tick(this);
      } else if (var13) {
         this.holdIterationThisTick = false;
         this.tickSimpleRemovals();
         this.tickSimplePlacements();
      } else {
         FluidDrainBase.tickScan(this);
      }
   }

   static int scanRange(FluidHandler var0) {
      int var1 = Configs.Fluid.FLUID_SCAN_MARGIN.getIntegerValue();
      return Math.max(1, ConfigUtils.getWorkRange() + var1);
   }

   static Direction findFillSide(FluidHandler var0, BlockPos var1) {
      return new Action().setRequiresSupport().getValidSide(var0.world(), var1);
   }

   static Action createFillAction(FluidHandler var0, BlockPos var1) {
      Action var2 = new Action().setActionSource(ActionManager.ActionSource.FLUID);
      Direction var3 = findFillSide(var0, var1);
      if (var3 == null) {
         return var2.queueAction(var1, Direction.UP, false, var0.player());
      } else {
         var2.setRequiresSupport();
         return var2.queueAction(var1, var3, false, var0.player());
      }
   }

   public void clearRuntimeState() {
      this.simplePlaced.clear();
      this.simplePending.clear();
      this.holdIterationThisTick = false;
      this.fluidWorkPending = false;
      this.warnedBothModes = false;
   }

   public boolean hasPendingFluidWork() {
      return ConfigUtils.isFluidMode() && this.fluidWorkPending;
   }

   private void updateFluidWorkPending() {
      if (ConfigUtils.isFluidMode() && Configs.Core.MINE.getBooleanValue()) {
         if (this.simplePending.isEmpty() && this.simplePlaced.isEmpty()) {
            if (Configs.Fluid.FLUID_SIMPLE_MODE.getBooleanValue() && this.simpleFillItems.isEmpty()) {
               this.fluidWorkPending = false;
            } else {
               int var1 = scanRange(this);
               BlockPos var2 = this.player.blockPosition();

               for (int var3 = var1; var3 >= -3; var3--) {
                  if (isTickBudgetExhausted()) {
                     return;
                  }

                  for (int var4 = -var1; var4 <= var1; var4++) {
                     for (int var5 = -var1; var5 <= var1; var5++) {
                        BlockPos var6 = var2.offset(var4, var3, var5);
                        if (FluidDrainBase.matchesFluid(this, var6) && this.isWithinWorkRange(var6) && PlayerUtils.canInteracted(var6)) {
                           this.fluidWorkPending = true;
                           return;
                        }
                     }
                  }
               }

               this.fluidWorkPending = false;
            }
         } else {
            this.fluidWorkPending = true;
         }
      } else {
         this.fluidWorkPending = false;
      }
   }

   private void tickSimplePlacements() {
      if (this.level != null && this.player != null && !this.simpleFillItems.isEmpty()) {
         BlockPos var1 = this.player.blockPosition();
         int var2 = scanRange(this);

         for (int var3 = var2; var3 >= -3; var3--) {
            if (isTickBudgetExhausted()) {
               return;
            }

            for (int var4 = -var2; var4 <= var2; var4++) {
               for (int var5 = -var2; var5 <= var2; var5++) {
                  BlockPos var6 = var1.offset(var4, var3, var5);
                  if (!this.isOnCooldown(var6)) {
                     FluidState var7 = this.level.getBlockState(var6).getFluidState();
                     if (!var7.isEmpty()
                        && this.fluids.contains(var7.getType())
                        && (Configs.Fluid.FILL_FLOWING_FLUID.getBooleanValue() || var7.isSource())
                        && PlayerUtils.canInteracted(var6)
                        && this.isWithinWorkRange(var6)) {
                        AtomicReference var8 = new AtomicReference<>(false);
                        this.executeSimpleRemoval(var6, var8);
                        if (Boolean.TRUE.equals(var8.get()) || this.holdIterationThisTick) {
                           return;
                        }
                     }
                  }
               }
            }
         }
      }
   }

   private void tickSimpleRemovals() {
      if (this.level != null && this.player != null) {
         long var1 = this.level.getGameTime();
         int var3 = removalsPerTick();
         int var4 = 0;
         boolean var5 = true;
         if (!this.simplePlaced.isEmpty()) {
            ArrayList var6 = new ArrayList(this.simplePlaced.entrySet());
            var6.sort((var0, var1x) -> Integer.compare(BlockPos.of((Long)((java.util.Map.Entry)var1x).getKey()).getY(), BlockPos.of((Long)((java.util.Map.Entry)var0).getKey()).getY()));

            for (Object var8o : var6) { java.util.Map.Entry var8 = (java.util.Map.Entry)var8o;
               if (var4 >= var3 || !var5) {
                  break;
               }

               Long var9 = (Long)var8.getKey();
               FluidHandler.CoverBlock var10 = this.simplePlaced.get(var9);
               if (var10 != null) {
                  BlockPos var11 = BlockPos.of(var9);
                  long var12 = var1 - var10.placedAt;
                  if (var12 >= 1L
                     && (this.isLocallySafeToRemove(var11) || var12 >= 2L)
                     && PlayerUtils.canInteracted(var11)
                     && (!BreakUtils.INSTANCE.hasActiveDestroyTarget() || BreakUtils.INSTANCE.isDestroyingPos(var11))) {
                     var5 = this.isInstantBreakable(var11);
                     this.simplePlaced.remove(var9);
                     this.queueRemoval(var11, var1, null, var10.block);
                     var4++;
                  }
               }
            }
         }

         if (!this.simplePending.isEmpty() && var4 < var3 && var5) {
            ArrayList var15 = new ArrayList(this.simplePending.entrySet());
            var15.sort((var0, var1x) -> Integer.compare(BlockPos.of((Long)((java.util.Map.Entry)var1x).getKey()).getY(), BlockPos.of((Long)((java.util.Map.Entry)var0).getKey()).getY()));

            for (Object var17o : var15) { java.util.Map.Entry var17 = (java.util.Map.Entry)var17o;
               if (var4 >= var3 || !var5) {
                  break;
               }

               Long var18 = (Long)var17.getKey();
               if (this.simplePending.containsKey(var18)) {
                  BlockPos var19 = BlockPos.of(var18);
                  FluidHandler.PendingRemoval var20 = (FluidHandler.PendingRemoval)var17.getValue();
                  if (this.isCoverBlockGone(var19, var20.expectedBlock)) {
                     this.simplePending.remove(var18);
                  } else {
                     boolean var21 = PlayerUtils.canInteracted(var19);
                     if (!var21 || !BreakUtils.INSTANCE.hasActiveDestroyTarget() || BreakUtils.INSTANCE.isDestroyingPos(var19)) {
                        long var13 = var21 ? 1L : Math.min(40L + 20L * (long)var20.attempts, 200L);
                        if (var1 - var20.queuedAt >= var13) {
                           var5 = this.isInstantBreakable(var19);
                           this.queueRemoval(var19, var1, var20, var20.expectedBlock);
                           var4++;
                        }
                     }
                  }
               }
            }
         }

         if (var4 > 0 && Configs.Core.DEBUG_OUTPUT.getBooleanValue()) {
            diag("放出 " + var4 + " 格待挖；placed=" + this.simplePlaced.size() + " pending=" + this.simplePending.size());
         }
      }
   }

   private boolean isInstantBreakable(BlockPos var1) {
      if (this.level != null && this.player != null) {
         BlockState var2 = this.level.getBlockState(var1);
         return var2.isAir() ? true : PlayerUtils.getDestroyProgress(this.player, var2) >= 1.0F;
      } else {
         return false;
      }
   }

   @Override
   protected boolean canIterate() {
      return !this.fillItems.isEmpty() && !this.fluidBlocks.isEmpty();
   }

   @Override
   protected void executeIteration(BlockPos var1, AtomicReference<Boolean> var2) {
      if (!this.holdIterationThisTick) {
         boolean var3 = Configs.Fluid.FLUID_INSTANT_BREAK_MODE.getBooleanValue();
         if (!var3) {
            boolean var4 = Configs.Fluid.FLUID_SIMPLE_MODE.getBooleanValue();
            FluidState var5 = this.level.getBlockState(var1).getFluidState();
            long var6 = var1.asLong();
            if (this.fluids.contains(var5.getType())) {
               if (var4) {
                  this.executeSimpleRemoval(var1, var2);
               } else if (FluidDrainBase.matchesFluid(this, var1)) {
                  FluidDrainBase.tryPlace(this, var1, var2);
               }
            } else {
               if (var4 && (this.simplePlaced.containsKey(var6) || this.simplePending.containsKey(var6))) {
                  this.executeSimpleRemoval(var1, var2);
               }
            }
         }
      }
   }

   private void executeSimpleRemoval(BlockPos var1, AtomicReference<Boolean> var2) {
      if (this.simpleFillItems.isEmpty()) {
         diag("跳过：填充物列表为空");
      } else {
         long var3 = var1.asLong();
         long var5 = this.level.getGameTime();
         FluidHandler.PendingRemoval var7 = this.simplePending.get(var3);
         if (var7 != null) {
            diag("fluid-diag2 已入队，等待挖掉 @" + var1.toShortString());
            if (this.isCoverBlockGone(var1, var7.expectedBlock)) {
               diag("填充块已消失 @" + var1.toShortString());
               this.simplePending.remove(var3);
            } else {
               long var12 = Math.min(4L + 4L * (long)var7.attempts, 40L);
               if (var5 - var7.queuedAt >= var12) {
                  this.queueRemoval(var1, var5, var7, var7.expectedBlock);
                  this.setCooldown(var1, 2);
                  var2.set(true);
               } else {
                  this.setCooldown(var1, 1);
               }
            }
         } else {
            FluidHandler.CoverBlock var8 = this.simplePlaced.get(var3);
            if (var8 == null) {
               if (!Configs.Fluid.FILL_FLOWING_FLUID.getBooleanValue() && !this.isSource(var1)) {
                  diag("fluid-diag2 跳过：不是水源（包含流动液体=关）@" + var1.toShortString() + " source=无");
               } else if (BreakUtils.INSTANCE.hasActiveDestroyTarget() && !this.simpleFillItems.contains(this.player.getMainHandItem().getItem())) {
                  this.setCooldown(var1, 2);
               } else if (!InventoryUtils.switchToItems(this.player, this.simpleFillItems.toArray(new Item[0]))) {
                  diag("跳过：切物品失败（背包里没有：" + this.simpleFillItems + "）");
               } else if (!PlayerUtils.canInteracted(var1)) {
                  diag("跳过：超出交互距离 @" + var1.toShortString());
                  this.setCooldown(var1, 10);
               } else {
                  Action var9 = createFillAction(this, var1);
                  ActionManager.INSTANCE.setNeedWaitModifyLookFromAction(var9.getNeedWaitModifyLook());
                  Item var10 = this.player.getMainHandItem().getItem();
                  ActionManager.SendResult var11 = ActionManager.INSTANCE.sendQueue(this.player);
                  if (var11.isWaiting()) {
                     diag("fluid-diag2 放置已发出但等待服务器回包 @" + var1.toShortString());
                     var2.set(true);
                  } else if (!var11.isSent()) {
                     diag("fluid-diag2 放置未发送 result=" + var11 + " @" + var1.toShortString());
                     this.setCooldown(var1, 4);
                  } else {
                     diag("已发出放置点击 @" + var1.toShortString() + " 物品=" + this.player.getMainHandItem());
                     this.simplePlaced.put(var3, new FluidHandler.CoverBlock(var5, Block.byItem(var10)));
                     this.setCooldown(var1, 1);
                  }
               }
            } else {
               diag("fluid-diag2 已铺过，等待可挖 @" + var1.toShortString());
               if (var5 - var8.placedAt < 1L || !this.isLocallySafeToRemove(var1) && var5 - var8.placedAt < 2L) {
                  this.setCooldown(var1, 1);
               } else {
                  this.simplePlaced.remove(var3);
                  this.queueRemoval(var1, var5, null, var8.block);
                  this.setCooldown(var1, 1);
                  var2.set(true);
               }
            }
         }
      }
   }

   private void queueRemoval(BlockPos var1, long var2, FluidHandler.PendingRemoval var4, Block var5) {
      BlockState var6 = this.level.getBlockState(var1);
      BreakUtils.autoSwitchToolIfEnabled(var1, var6);
      diag("交给破坏队列 @" + var1.toShortString() + " 状态=" + var6.getBlock());
      BreakUtils.INSTANCE.addForced(var1);
      this.holdIterationThisTick = true;
      if (var4 == null) {
         this.simplePending.put(var1.asLong(), new FluidHandler.PendingRemoval(var2, var5));
      } else {
         var4.queuedAt = var2;
         var4.attempts++;
      }
   }

   private boolean isHoldingFillItem() {
      if (this.player != null && !this.simpleFillItems.isEmpty()) {
         Item var1 = this.player.getMainHandItem().getItem();
         return this.simpleFillItems.contains(var1) ? true : this.simpleFillItems.contains(this.player.getOffhandItem().getItem());
      } else {
         return false;
      }
   }

   private boolean isCoverBlockGone(BlockPos var1, @Nullable Block var2) {
      BlockState var3 = this.level.getBlockState(var1);
      return var2 != null
         ? var3.getBlock() != var2
         : var3.isAir() || var3.getBlock() instanceof LiquidBlock || !this.simpleFillItems.contains(var3.getBlock().asItem());
   }

   private boolean isLocallySafeToRemove(BlockPos var1) {
      if (this.isSource(var1)) {
         return false;
      } else {
         for (Direction var5 : HORIZONTAL) {
            if (this.isSource(var1.relative(var5))) {
               return false;
            }
         }

         return true;
      }
   }

   private boolean isSource(BlockPos var1) {
      return this.level.getBlockState(var1).getFluidState().isSource();
   }

   private static final class CoverBlock {
      private final long placedAt;
      private final Block block;

      private CoverBlock(long var1, Block var3) {
         this.placedAt = var1;
         this.block = var3;
      }
   }

   private static final class PendingRemoval {
      private long queuedAt;
      private int attempts;
      @Nullable
      private final Block expectedBlock;

      private PendingRemoval(long var1, @Nullable Block var3) {
         this.queuedAt = var1;
         this.attempts = 1;
         this.expectedBlock = var3;
      }
   }
}
