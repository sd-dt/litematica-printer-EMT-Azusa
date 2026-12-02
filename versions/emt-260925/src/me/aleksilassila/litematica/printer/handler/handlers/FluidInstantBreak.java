package me.aleksilassila.litematica.printer.handler.handlers;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.printer.ActionManager;
import me.aleksilassila.litematica.printer.printer.action.Action;
import me.aleksilassila.litematica.printer.utils.BreakUtils;
import me.aleksilassila.litematica.printer.utils.InventoryUtils;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SculkVeinBlock;
import net.minecraft.world.level.block.SimpleWaterloggedBlock;
import net.minecraft.world.level.block.VegetationBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;

public final class FluidInstantBreak {
   private static final int DY_MIN = -3;
   private static final int MAX_ATTACKS_PER_TICK = 16;
   private static final int MAX_FILLS_PER_TICK = 8;
   private static List<Item> cleaningItems = List.of();
   private static Set<Block> cleaningBlocks = Set.of();
   private static List<String> lastFillBlocks = List.of();

   private FluidInstantBreak() {
   }

   static void tick(FluidHandler var0) {
      if (var0.world() != null && var0.player() != null) {
         refreshCleaningItems(var0);
         if (cleaningItems.isEmpty()) {
            FluidHandler.diag("秒破排流体：没有可用的清理方块，跳过");
         } else if (!BreakUtils.INSTANCE.hasActiveDestroyTarget()) {
            int var1 = tickAttacks(var0);
            tickFills(var0);
            if (var1 > 0 && Configs.Core.DEBUG_OUTPUT.getBooleanValue()) {
               FluidHandler.diag("秒破排流体：本 tick 秒破 " + var1 + " 格");
            }
         }
      }
   }

   private static int tickAttacks(FluidHandler var0) {
      int var1 = 0;
      BlockPos var2 = var0.player().blockPosition();
      int var3 = FluidHandler.scanRange(var0);

      for (int var4 = var3; var4 >= -3 && var1 < 16; var4--) {
         for (int var5 = -var3; var5 <= var3 && var1 < 16; var5++) {
            for (int var6 = -var3; var6 <= var3 && var1 < 16; var6++) {
               BlockPos var7 = var2.offset(var5, var4, var6);
               if (!var0.isOnCooldown("instantBreak", var7) && shouldAttackBlock(var0, var7)) {
                  attack(var0, var7);
                  var1++;
               }
            }
         }
      }

      return var1;
   }

   private static boolean shouldAttackBlock(FluidHandler var0, BlockPos var1) {
      BlockState var2 = var0.world().getBlockState(var1);
      if (var2.isAir()) {
         return false;
      } else if (!PlayerUtils.canInteracted(var1)) {
         return false;
      } else if (!var0.isWithinWorkRange(var1)) {
         return false;
      } else if (PlayerUtils.getDestroyProgress(var0.player(), var2) < 1.0F) {
         return false;
      } else if (var2.canBeReplaced() && isContainingLiquid(var2)) {
         return true;
      } else if (!cleaningBlocks.contains(var2.getBlock())) {
         return false;
      } else {
         for (Direction var6 : Direction.values()) {
            if (isContainingLiquid(var0.world().getBlockState(var1.relative(var6)))) {
               return false;
            }
         }

         return true;
      }
   }

   private static void attack(FluidHandler var0, BlockPos var1) {
      BlockState var2 = var0.world().getBlockState(var1);
      BreakUtils.autoSwitchToolIfEnabled(var1, var2);
      BreakUtils.INSTANCE.addForced(var1);
      var0.setCooldown("instantBreak", var1, 10);
      FluidHandler.diag("秒破 @" + var1.toShortString() + " 方块=" + var2.getBlock());
   }

   private static void tickFills(FluidHandler var0) {
      int var1 = 0;
      BlockPos var2 = var0.player().blockPosition();
      int var3 = FluidHandler.scanRange(var0);

      for (int var4 = var3; var4 >= -3 && var1 < 8; var4--) {
         for (int var5 = -var3; var5 <= var3 && var1 < 8; var5++) {
            for (int var6 = -var3; var6 <= var3 && var1 < 8; var6++) {
               BlockPos var7 = var2.offset(var5, var4, var6);
               if (!var0.isOnCooldown("instantFill", var7)) {
                  BlockState var8 = var0.world().getBlockState(var7);
                  if (isAllowedReplaceableLiquid(var0, var8) && PlayerUtils.canInteracted(var7) && var0.isWithinWorkRange(var7)) {
                     if (!InventoryUtils.switchToItems(var0.player(), cleaningItems.toArray(new Item[0]))) {
                        FluidHandler.diag("秒破排流体：背包里没有清理方块 " + cleaningItems);
                        return;
                     }

                     Action var9 = FluidHandler.createFillAction(var0, var7);
                     ActionManager.INSTANCE.setNeedWaitModifyLookFromAction(var9.getNeedWaitModifyLook());
                     if (ActionManager.INSTANCE.sendQueue(var0.player()).isWaiting()) {
                        break;
                     }

                     var0.setCooldown("instantFill", var7, 10);
                     var1++;
                  }
               }
            }
         }
      }
   }

   private static boolean isAllowedReplaceableLiquid(FluidHandler var0, BlockState var1) {
      if ((var1.canBeReplaced() || var1.getBlock() instanceof SculkVeinBlock) && var1.getFluidState().getAmount() != 0) {
         return !var0.fluids.contains(var1.getFluidState().getType())
            ? false
            : Configs.Fluid.FILL_FLOWING_FLUID.getBooleanValue() || var1.getFluidState().isSource();
      } else {
         return false;
      }
   }

   private static boolean isContainingLiquid(BlockState var0) {
      return var0.getFluidState().getAmount() != 0;
   }

   private static void refreshCleaningItems(FluidHandler var0) {
      List var1 = var0.fillBlocks;
      if (cleaningItems.isEmpty() || !var1.equals(lastFillBlocks)) {
         lastFillBlocks = new ArrayList<>(var1);
         ArrayList var2 = new ArrayList();
         HashSet var3 = new HashSet();

         for (Item var5 : var0.fillItems) {
            Block var6 = Block.byItem(var5);
            if (var6 != null && isDefaultCleaningBlock(var6.defaultBlockState())) {
               var2.add(var5);
               var3.add(var6);
            }
         }

         if (var2.isEmpty()) {
            for (Block var8 : BuiltInRegistries.BLOCK) {
               if (isDefaultCleaningBlock(var8.defaultBlockState()) && !var8.asItem().getDefaultInstance().isEmpty()) {
                  var2.add(var8.asItem());
                  var3.add(var8);
               }
            }

            FluidHandler.diag("秒破排流体：用户填充列表无硬度0方块，使用注册表默认清理方块 " + (var2.isEmpty() ? 0 : var2.size()) + " 个");
         }

         cleaningItems = List.copyOf(var2);
         cleaningBlocks = Set.copyOf(var3);
      }
   }

   private static boolean isDefaultCleaningBlock(BlockState var0) {
      if (var0.getBlock().defaultDestroyTime() != 0.0F) {
         return false;
      } else if (var0.isAir()) {
         return false;
      } else if (var0.getFluidState().getAmount() != 0) {
         return false;
      } else if (canAnyBucketPlaceAt(var0)) {
         return false;
      } else {
         return var0.getBlock() instanceof SimpleWaterloggedBlock ? false : !(var0.getBlock() instanceof VegetationBlock);
      }
   }

   private static boolean canAnyBucketPlaceAt(BlockState var0) {
      if (var0.getBlock() instanceof SimpleWaterloggedBlock) {
         return false;
      } else {
         for (Fluid var2 : BuiltInRegistries.FLUID) {
            if (var2 != Fluids.EMPTY && var0.canBeReplaced(var2)) {
               return true;
            }
         }

         return false;
      }
   }
}
