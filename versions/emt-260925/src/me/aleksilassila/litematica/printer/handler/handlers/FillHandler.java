package me.aleksilassila.litematica.printer.handler.handlers;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import lombok.Generated;
import me.aleksilassila.litematica.printer.I18n;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.FillBlockModeType;
import me.aleksilassila.litematica.printer.enums.PrintModeType;
import me.aleksilassila.litematica.printer.handler.ClientPlayerTickHandler;
import me.aleksilassila.litematica.printer.printer.ActionManager;
import me.aleksilassila.litematica.printer.printer.action.Action;
import me.aleksilassila.litematica.printer.utils.ConfigUtils;
import me.aleksilassila.litematica.printer.utils.InventoryUtils;
import me.aleksilassila.litematica.printer.utils.MessageUtils;
import me.aleksilassila.litematica.printer.utils.PinYinSearchUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

public class FillHandler extends ClientPlayerTickHandler {
   public static final String NAME = "fill";
   private List<String> fillCacheBlocklist = new ArrayList<>();
   private int fillBlockMatchModeRevision = -1;
   private Item[] fillModeItemList = new Item[0];
   @Nullable
   private FillBlockModeType lastFillMode;

   public FillHandler() {
      super("fill", PrintModeType.FILL, Configs.Core.FILL, Configs.Fill.FILL_SELECTION_TYPE, true);
   }

   @Override
   protected int getTickInterval() {
      return Configs.Print.PLACE_INTERVAL.getIntegerValue();
   }

   @Override
   protected int getMaxExecutions() {
      return Configs.Print.PLACE_BLOCKS_PER_TICK.getIntegerValue();
   }

   @Override
   protected void preprocess() {
      FillBlockModeType var1 = (FillBlockModeType)Configs.Fill.FILL_BLOCK_MODE.getOptionListValue();
      if (var1 != this.lastFillMode) {
         this.lastFillMode = var1;
         this.fillBlockMatchModeRevision = -1;
         this.fillCacheBlocklist = new ArrayList<>();
      }

      switch (var1) {
         case BLOCKLIST:
            List var2 = Configs.Fill.FILL_BLOCK_LIST.getStrings();
            int var3 = PinYinSearchUtils.getMatchModeRevision();
            if (var3 != this.fillBlockMatchModeRevision || !var2.equals(this.fillCacheBlocklist)) {
               this.fillBlockMatchModeRevision = var3;
               this.fillCacheBlocklist = new ArrayList<>(var2);
               this.fillModeItemList = new Item[0];
               if (var2.isEmpty()) {
                  return;
               }

               ArrayList var7 = new ArrayList();

               for (String var6 : this.fillCacheBlocklist) {
                  var7.addAll(BuiltInRegistries.ITEM.stream().filter(var1x -> PinYinSearchUtils.matchName(var6, new ItemStack(var1x))).toList());
               }

               this.fillModeItemList = ((java.util.Collection<Item>)var7).toArray(new Item[0]);
            }
            break;
         case HANDHELD:
            if (Configs.Fill.FILL_BLOCK_MODE.getOptionListValue() == FillBlockModeType.HANDHELD) {
               ItemStack var4 = this.player.getMainHandItem();
               if (!var4.isEmpty() && var4.getCount() > 0) {
                  this.fillModeItemList = new Item[]{this.player.getMainHandItem().getItem()};
               } else {
                  this.fillModeItemList = new Item[0];
               }
            }
      }
   }

   @Override
   protected boolean canIterate() {
      return this.fillModeItemList.length > 0;
   }

   @Override
   public boolean canProcessPos(BlockPos var1) {
      if (Configs.Fill.FILL_BLOCK_MODE.getOptionListValue() != FillBlockModeType.HANDHELD) {
         return true;
      } else {
         ItemStack var2 = this.player.getMainHandItem();
         return !var2.isEmpty() && var2.getCount() > 0;
      }
   }

   private boolean isHoldingFillItem() {
      ItemStack var1 = this.player.getMainHandItem();
      if (var1.isEmpty()) {
         return false;
      } else {
         for (Item var5 : this.fillModeItemList) {
            if (var1.getItem().equals(var5)) {
               return true;
            }
         }

         return false;
      }
   }

   @Override
   protected void executeIteration(BlockPos var1, AtomicReference<Boolean> var2) {
      BlockState var3 = this.level.getBlockState(var1);
      if (var3.isAir()
         || var3.getBlock() instanceof LiquidBlock
         || Configs.Print.REPLACEABLE_LIST.getStrings().stream().anyMatch(var1x -> PinYinSearchUtils.matchName(var1x, var3))) {
         if (!this.isHoldingFillItem() && !InventoryUtils.switchToItems(this.player, this.fillModeItemList)) {
            return;
         }

         if (Configs.Print.FALLING_CHECK.getBooleanValue()
            && this.player.getMainHandItem().getItem() instanceof BlockItem var4
            && var4.getBlock() instanceof FallingBlock var5
            && FallingBlock.isFree(this.level.getBlockState(var1.below()))) {
            MessageUtils.setOverlayMessage(I18n.BLOCK_NO_SUPPORT.getName(var5.getName().getString()));
            return;
         }

         Action var7;
         if (ConfigUtils.getFillModeFacing() != null) {
            var7 = new Action()
               .setActionSource(ActionManager.ActionSource.FILL)
               .setLookDirection(ConfigUtils.getFillModeFacing().getOpposite())
               .queueAction(var1, ConfigUtils.getFillModeFacing(), false, this.player);
         } else {
            var7 = new Action().setActionSource(ActionManager.ActionSource.FILL).queueAction(var1, this.getPlayerPlacementDirection(), false, this.player);
         }

         ActionManager.INSTANCE.setLook(var7.getPlayerLook());
         ActionManager.INSTANCE.setNeedWaitModifyLookFromAction(var7.getNeedWaitModifyLook());
         ActionManager.INSTANCE.setWaitForHorizontalLook(false);
         if (ActionManager.INSTANCE.sendQueue(this.player).isWaiting()) {
            var2.set(true);
         } else {
            this.setCooldown(var1, ConfigUtils.getPlaceCooldown());
         }
      }
   }

   @Generated
   public Item[] getFillModeItemList() {
      return this.fillModeItemList;
   }
}
