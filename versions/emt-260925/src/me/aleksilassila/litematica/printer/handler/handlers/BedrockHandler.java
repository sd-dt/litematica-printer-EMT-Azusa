package me.aleksilassila.litematica.printer.handler.handlers;

import java.util.concurrent.atomic.AtomicReference;
import me.aleksilassila.litematica.printer.I18n;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.PrintModeType;
import me.aleksilassila.litematica.printer.handler.ClientPlayerTickHandler;
import me.aleksilassila.litematica.printer.printer.bedrockUtils.BedrockTargets;
import me.aleksilassila.litematica.printer.printer.bedrockUtils.BreakingFlowController;
import me.aleksilassila.litematica.printer.utils.InventoryUtils;
import me.aleksilassila.litematica.printer.utils.MessageUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

public class BedrockHandler extends ClientPlayerTickHandler {
   public BedrockHandler() {
      super("bedrock", PrintModeType.BEDROCK, Configs.Hotkeys.BEDROCK, null, true);
   }

   @Override
   protected int getTickInterval() {
      return Configs.Mine.BREAK_INTERVAL.getIntegerValue();
   }

   @Override
   protected int getMaxExecutions() {
      return Configs.Mine.BREAK_BLOCKS_PER_TICK.getIntegerValue();
   }

   @Override
   protected boolean canExecute() {
      if (this.player.isCreative()) {
         MessageUtils.setOverlayMessage(I18n.BEDROCK_CREATIVE_MODE.getName());
         return false;
      } else {
         return true;
      }
   }

   @Override
   protected void preprocess() {
      BreakingFlowController.tick();
   }

   @Override
   protected void executeIteration(BlockPos var1, AtomicReference<Boolean> var2) {
      BlockState var3 = this.level.getBlockState(var1);
      if ((var3.is(Blocks.PISTON) || var3.is(Blocks.SLIME_BLOCK))
         && BreakingFlowController.isMachinePart(var1)
         && !BedrockTargets.isTarget(this.level.getBlockState(var1.below()))) {
         BreakingFlowController.addPosList(var1);
      } else if (var3.is(Blocks.PISTON_HEAD)) {
         InventoryUtils.switchToItems(this.player, new Item[]{Items.DIAMOND_PICKAXE});
         this.gameMode.useItemOn(this.player, InteractionHand.MAIN_HAND, new BlockHitResult(Vec3.atCenterOf(var1), Direction.UP, var1, false));
      }

      if (BedrockTargets.isTarget(var3)
         && !BedrockTargets.isTarget(this.level.getBlockState(var1.above()))
         && !BreakingFlowController.hasActiveMachineAbove(var1)) {
         BreakingFlowController.addBlockPosToList(var1);
      }

      this.setCooldown(var1, 5);
   }
}
