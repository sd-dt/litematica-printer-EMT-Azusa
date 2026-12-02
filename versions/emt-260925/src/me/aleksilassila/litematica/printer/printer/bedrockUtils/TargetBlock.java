package me.aleksilassila.litematica.printer.printer.bedrockUtils;

import java.util.ArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.piston.PistonBaseBlock;

public class TargetBlock {
   public static boolean switchPickaxe = false;
   private BlockPos blockPos;
   private BlockPos redstoneTorchBlockPos;
   private BlockPos pistonBlockPos;
   private ClientLevel world;
   private TargetBlock.Status status;
   private BlockPos slimeBlockPos;
   private int tickTimes;
   private boolean hasTried;
   private int stuckTicksCounter;
   public boolean pistonIsBreak = false;
   public ArrayList<BlockPos> temppos = new ArrayList<>();

   public TargetBlock(BlockPos var1, ClientLevel var2) {
      this.hasTried = false;
      this.stuckTicksCounter = 0;
      this.status = TargetBlock.Status.UNINITIALIZED;
      this.blockPos = var1;
      this.world = var2;
      this.pistonBlockPos = var1.above();
      this.redstoneTorchBlockPos = CheckingEnvironment.findNearbyFlatBlockToPlaceRedstoneTorch(this.world, this.blockPos);
      if (this.redstoneTorchBlockPos == null) {
         this.slimeBlockPos = CheckingEnvironment.findPossibleSlimeBlockPos(var2, var1);
         if (this.slimeBlockPos != null) {
            BlockPlacer.simpleBlockPlacement(this, this.slimeBlockPos, Blocks.SLIME_BLOCK);
            this.redstoneTorchBlockPos = this.slimeBlockPos.above();
         } else {
            this.status = TargetBlock.Status.FAILED;
         }
      }
   }

   public TargetBlock.Status tick() {
      this.tickTimes++;
      if (!this.pistonIsBreak) {
         this.updateStatus();
      }

      switch (this.status) {
         case FAILED:
            BreakingFlowController.addPosList(this.pistonBlockPos);
            BreakingFlowController.addPosList(this.pistonBlockPos.above());
            return TargetBlock.Status.FAILED;
         case UNINITIALIZED:
            InventoryManager.switchToItem(Blocks.PISTON);
            BlockPlacer.pistonPlacement(this.pistonBlockPos, Direction.UP);
            InventoryManager.switchToItem(Blocks.REDSTONE_TORCH);
            BlockPlacer.simpleBlockPlacement(this, this.redstoneTorchBlockPos, Blocks.REDSTONE_TORCH);
         case UNEXTENDED_WITH_POWER_SOURCE:
         case NEEDS_WAITING:
         default:
            break;
         case UNEXTENDED_WITHOUT_POWER_SOURCE:
            InventoryManager.switchToItem(Blocks.REDSTONE_TORCH);
            BlockPlacer.simpleBlockPlacement(this, this.redstoneTorchBlockPos, Blocks.REDSTONE_TORCH);
            break;
         case EXTENDED:
            Item var1 = Minecraft.getInstance().player.getMainHandItem().getItem();
            if ((var1.equals(Items.NETHERITE_PICKAXE) || var1.equals(Items.DIAMOND_PICKAXE)) && switchPickaxe) {
               for (BlockPos var3 : CheckingEnvironment.findNearbyRedstoneTorch(this.world, this.pistonBlockPos)) {
                  BlockBreaker.breakBlock(this.world, var3);
               }

               BlockBreaker.breakBlock(this.world, this.pistonBlockPos);

               for (int var4 = 1; var4 < 6; var4++) {
                  BreakingFlowController.addPosList(this.pistonBlockPos.above(var4));
               }

               BlockPlacer.pistonPlacement(this.pistonBlockPos, Direction.DOWN);
               this.hasTried = true;
            }
            break;
         case RETRACTING:
            return TargetBlock.Status.RETRACTING;
         case RETRACTED:
            BreakingFlowController.addPosList(this.pistonBlockPos);
            BreakingFlowController.addPosList(this.pistonBlockPos.above());
            if (this.slimeBlockPos != null) {
               BreakingFlowController.addPosList(this.slimeBlockPos);
            }

            return TargetBlock.Status.RETRACTED;
         case STUCK:
            BreakingFlowController.addPosList(this.pistonBlockPos);
            BreakingFlowController.addPosList(this.pistonBlockPos.above());
      }

      return null;
   }

   public BlockPos getBlockPos() {
      return this.blockPos;
   }

   public BlockPos geths() {
      return this.redstoneTorchBlockPos;
   }

   public BlockPos getnyk() {
      return this.slimeBlockPos;
   }

   public BlockPos getPistonPos() {
      return this.pistonBlockPos;
   }

   public ClientLevel getWorld() {
      return this.world;
   }

   public TargetBlock.Status getStatus() {
      return this.status;
   }

   private void updateStatus() {
      if (this.tickTimes > 40) {
         this.status = TargetBlock.Status.FAILED;
      } else {
         this.redstoneTorchBlockPos = CheckingEnvironment.findNearbyFlatBlockToPlaceRedstoneTorch(this.world, this.blockPos);
         if (this.redstoneTorchBlockPos == null) {
            this.slimeBlockPos = CheckingEnvironment.findPossibleSlimeBlockPos(this.world, this.blockPos);
            if (this.slimeBlockPos != null) {
               BlockPlacer.simpleBlockPlacement(this, this.slimeBlockPos, Blocks.SLIME_BLOCK);
               this.redstoneTorchBlockPos = this.slimeBlockPos.above();
            } else {
               this.status = TargetBlock.Status.FAILED;
               Messager.actionBar("bedrockminer.fail.place.redstonetorch");
            }
         } else if (!BedrockTargets.isTarget(this.world.getBlockState(this.blockPos)) && this.world.getBlockState(this.pistonBlockPos).is(Blocks.PISTON)) {
            this.status = TargetBlock.Status.RETRACTED;
         } else if (this.world.getBlockState(this.pistonBlockPos).is(Blocks.PISTON)
            && (Boolean)this.world.getBlockState(this.pistonBlockPos).getValue(PistonBaseBlock.EXTENDED)) {
            this.status = TargetBlock.Status.EXTENDED;
         } else if (this.world.getBlockState(this.pistonBlockPos).is(Blocks.MOVING_PISTON)) {
            this.status = TargetBlock.Status.RETRACTING;
         } else if (this.world.getBlockState(this.pistonBlockPos).is(Blocks.PISTON)
            && !(Boolean)this.world.getBlockState(this.pistonBlockPos).getValue(PistonBaseBlock.EXTENDED)
            && CheckingEnvironment.findNearbyRedstoneTorch(this.world, this.pistonBlockPos).size() != 0
            && BedrockTargets.isTarget(this.world.getBlockState(this.blockPos))) {
            this.status = TargetBlock.Status.UNEXTENDED_WITH_POWER_SOURCE;
         } else if (this.hasTried && this.world.getBlockState(this.pistonBlockPos).is(Blocks.PISTON) && this.stuckTicksCounter < 15) {
            this.status = TargetBlock.Status.NEEDS_WAITING;
            this.stuckTicksCounter++;
         } else if (this.world.getBlockState(this.pistonBlockPos).is(Blocks.PISTON)
            && this.world.getBlockState(this.pistonBlockPos).getValue(PistonBaseBlock.FACING) == Direction.DOWN
            && !(Boolean)this.world.getBlockState(this.pistonBlockPos).getValue(PistonBaseBlock.EXTENDED)
            && CheckingEnvironment.findNearbyRedstoneTorch(this.world, this.pistonBlockPos).size() != 0
            && BedrockTargets.isTarget(this.world.getBlockState(this.blockPos))) {
            this.status = TargetBlock.Status.STUCK;
            this.hasTried = false;
            this.stuckTicksCounter = 0;
         } else if (this.world.getBlockState(this.pistonBlockPos).is(Blocks.PISTON)
            && !(Boolean)this.world.getBlockState(this.pistonBlockPos).getValue(PistonBaseBlock.EXTENDED)
            && this.world.getBlockState(this.pistonBlockPos).getValue(PistonBaseBlock.FACING) == Direction.UP
            && CheckingEnvironment.findNearbyRedstoneTorch(this.world, this.pistonBlockPos).size() == 0
            && BedrockTargets.isTarget(this.world.getBlockState(this.blockPos))) {
            this.status = TargetBlock.Status.UNEXTENDED_WITHOUT_POWER_SOURCE;
         } else if (CheckingEnvironment.has2BlocksOfPlaceToPlacePiston(this.world, this.blockPos)) {
            this.status = TargetBlock.Status.UNINITIALIZED;
         } else if (!CheckingEnvironment.has2BlocksOfPlaceToPlacePiston(this.world, this.blockPos)) {
            this.status = TargetBlock.Status.FAILED;
            Messager.actionBar("bedrockminer.fail.place.piston");
         } else {
            this.status = TargetBlock.Status.FAILED;
         }
      }
   }

   static enum Status {
      FAILED,
      UNINITIALIZED,
      UNEXTENDED_WITH_POWER_SOURCE,
      UNEXTENDED_WITHOUT_POWER_SOURCE,
      EXTENDED,
      NEEDS_WAITING,
      RETRACTING,
      RETRACTED,
      STUCK;
   }
}
