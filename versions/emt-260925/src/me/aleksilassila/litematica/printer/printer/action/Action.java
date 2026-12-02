package me.aleksilassila.litematica.printer.printer.action;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.function.Predicate;
import lombok.Generated;
import me.aleksilassila.litematica.printer.Reference;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.DefaultPlaceDirectionType;
import me.aleksilassila.litematica.printer.interfaces.Implementation;
import me.aleksilassila.litematica.printer.printer.ActionManager;
import me.aleksilassila.litematica.printer.printer.PlayerLook;
import me.aleksilassila.litematica.printer.utils.BlockUtils;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Direction.Axis;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public class Action {
   private static final Direction[] DEFAULT_SIDE_ORDER = new Direction[]{
      Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN
   };
   protected Map<Direction, Vec3> sides;
   protected boolean customSides;
   @Nullable
   protected PlayerLook playerLook = null;
   @Nullable
   protected Item[] clickItems;
   protected boolean requiresSupport = false;
   protected boolean clickLiquidSupport = false;
   @Nullable
   protected Direction fixedSide = null;
   @Nullable
   protected Boolean shift = null;
   protected boolean consumeEffectiveExecution = true;
   protected int cooldownTicksOverride = -1;
   protected int clickRepeatCount = 1;
   protected Boolean needWaitModifyLook = false;
   protected boolean waitForHorizontalLook = true;
   @Nullable
   protected Predicate<ItemStack> requiredStackPredicate;
   @Nullable
   protected ItemStack requiredCreativeStack;
   protected ActionManager.ActionSource actionSource = ActionManager.ActionSource.GENERIC;

   public Action setActionSource(ActionManager.ActionSource var1) {
      this.actionSource = var1;
      return this;
   }

   public boolean isDirectional() {
      return this.playerLook != null || this.customSides || this.fixedSide != null;
   }

   public Action() {
      this.sides = createDefaultSides();
      this.customSides = false;
   }

   public Action setLookRotation(int var1) {
      this.playerLook = new PlayerLook(var1);
      return this;
   }

   public Action setLookRotation(int var1, float var2) {
      this.playerLook = new PlayerLook(BlockUtils.rotationToPlayerYaw(var1), var2);
      return this;
   }

   public Action setLookDirection(Direction var1) {
      this.playerLook = new PlayerLook(var1);
      return this;
   }

   public Action setLookDirection(Direction var1, Direction var2) {
      this.playerLook = new PlayerLook(var1, var2);
      return this;
   }

   public Action setNeedWaitModifyLook(boolean var1) {
      this.needWaitModifyLook = var1;
      return this;
   }

   public Action setNeedWaitModifyLook() {
      return this.setNeedWaitModifyLook(true);
   }

   public Action setWaitForHorizontalLook(boolean var1) {
      this.waitForHorizontalLook = var1;
      return this;
   }

   @Nullable
   public Item[] getRequiredItems(Block var1) {
      return this.clickItems == null ? new Item[]{var1.asItem()} : this.clickItems;
   }

   @NotNull
   public Map<Direction, Vec3> getSides() {
      if (this.sides == null) {
         this.sides = createDefaultSides();
      }

      return this.sides;
   }

   @NotNull
   protected List<Direction> getOrderedSides() {
      return new ArrayList<>(this.getSides().keySet());
   }

   public Action setSides(Axis... var1) {
      LinkedHashMap var2 = new LinkedHashMap();

      for (Axis var6 : var1) {
         for (Direction var10 : DEFAULT_SIDE_ORDER) {
            if (var10.getAxis() == var6) {
               var2.put(var10, new Vec3(0.0, 0.0, 0.0));
            }
         }
      }

      this.sides = var2;
      this.customSides = true;
      return this;
   }

   public Action setSides(Map<Direction, Vec3> var1) {
      this.sides = copySidesInDefaultOrder(var1);
      this.customSides = true;
      return this;
   }

   public Action setSides(Direction var1, Vec3 var2) {
      this.sides = new LinkedHashMap<>();
      this.sides.put(var1, var2);
      this.customSides = true;
      return this;
   }

   public Action setSides(Direction... var1) {
      LinkedHashMap var2 = new LinkedHashMap();

      for (Direction var6 : var1) {
         var2.put(var6, new Vec3(0.0, 0.0, 0.0));
      }

      this.sides = var2;
      this.customSides = true;
      return this;
   }

   @Nullable
   public Direction getValidSide(ClientLevel var1, BlockPos var2) {
      if (this.fixedSide != null) {
         return this.fixedSide;
      } else {
         if (!this.customSides && this.playerLook == null) {
            Direction var3 = getForcedDirection();
            if (var3 != null) {
               return var3;
            }
         }

         List var13 = this.getOrderedSides();
         if (Configs.Print.PLACE_IN_AIR.getBooleanValue() && !this.requiresSupport && ActionManager.INSTANCE.canUseInAirPlacement(var2)) {
            return var13.isEmpty() ? null : (Direction)var13.get(0);
         } else {
            Direction var4 = null;
            BlockState var5 = var1.getBlockState(var2);

            for (Direction var7 : (java.util.List<Direction>)var13) {
               BlockPos var8 = var2.relative(var7);
               BlockState var9 = var1.getBlockState(var8);
               boolean var10 = this.clickLiquidSupport && !var9.getFluidState().isEmpty();
               boolean var11 = BlockUtils.canBeClicked(var1, var8) || var10;
               boolean var12 = BlockUtils.isReplaceable(var9) && !var10;
               if (var11 && !var12) {
                  if (var4 == null) {
                     var4 = var7;
                  }

                  if (!Implementation.isInteractive(var9.getBlock()) && var5.canSurvive(var1, var2)) {
                     return var7;
                  }
               }
            }

            return var4;
         }
      }
   }

   @Nullable
   private static Direction getForcedDirection() {
      DefaultPlaceDirectionType var0 = (DefaultPlaceDirectionType)Configs.Print.PLACE_DEFAULT_DIRECTION.getOptionListValue();
      return var0 != null ? var0.toDirection() : null;
   }

   public Action setItem(Item var1) {
      return this.setItems(var1);
   }

   public Action setItems(Item... var1) {
      this.clickItems = var1;
      return this;
   }

   public Action setRequiresSupport(boolean var1) {
      this.requiresSupport = var1;
      return this;
   }

   public boolean requiresSupport() {
      return this.requiresSupport;
   }

   public Action setRequiresSupport() {
      return this.setRequiresSupport(true);
   }

   public Action setClickLiquidSupport(boolean var1) {
      this.clickLiquidSupport = var1;
      return this;
   }

   public Action setClickLiquidSupport() {
      return this.setClickLiquidSupport(true);
   }

   public Action setFixedSide(@Nullable Direction var1) {
      this.fixedSide = var1;
      return this;
   }

   public Action setShift(boolean var1) {
      this.shift = var1;
      return this;
   }

   public Action setShift() {
      return this.setShift(true);
   }

   public Action setRequiredStackPredicate(@Nullable Predicate<ItemStack> var1) {
      this.requiredStackPredicate = var1;
      return this;
   }

   public Action setRequiredCreativeStack(@Nullable ItemStack var1) {
      this.requiredCreativeStack = var1 == null ? null : var1.copy();
      return this;
   }

   public Action setConsumeEffectiveExecution(boolean var1) {
      this.consumeEffectiveExecution = var1;
      return this;
   }

   public Action setCooldownTicksOverride(int var1) {
      this.cooldownTicksOverride = var1;
      return this;
   }

   public Action setClickRepeatCount(int var1) {
      this.clickRepeatCount = Math.max(1, var1);
      return this;
   }

   public Action queueAction(@NotNull BlockPos var1, @NotNull Direction var2, boolean var3, @NotNull LocalPlayer var4) {
      return this.queueAction(var1, var2, var3, var4, null);
   }

   public Action queueAction(@NotNull BlockPos var1, @NotNull Direction var2, boolean var3, @NotNull LocalPlayer var4, @Nullable Item[] var5) {
      if (Configs.Print.PLACE_IN_AIR.getBooleanValue() && !this.requiresSupport && ActionManager.INSTANCE.canUseInAirPlacement(var1)) {
         ActionManager.INSTANCE
            .queueClick(var1, var2.getOpposite(), this.getSides().getOrDefault(var2, Vec3.ZERO), var3, this.clickRepeatCount, var5, this.actionSource, true);
      } else {
         BlockPos var6 = var1.relative(var2);
         if (canClickAdjacentNeighbor(var6)) {
            ActionManager.INSTANCE
               .queueClick(var6, var2.getOpposite(), this.getSides().getOrDefault(var2, Vec3.ZERO), var3, this.clickRepeatCount, var5, this.actionSource);
         }
      }

      if (this.requiredStackPredicate != null) {
         ActionManager.INSTANCE.setExpectedStackPredicate(this.requiredStackPredicate);
      }

      return this;
   }

   private static boolean canClickAdjacentNeighbor(BlockPos var0) {
      ClientLevel var1 = Reference.MINECRAFT.level;
      if (var1 == null) {
         return false;
      } else {
         BlockState var2 = var1.getBlockState(var0);
         return BlockUtils.canBeClicked(var1, var0) && !BlockUtils.isReplaceable(var2);
      }
   }

   @NotNull
   private static Map<Direction, Vec3> createDefaultSides() {
      LinkedHashMap var0 = new LinkedHashMap();

      for (Direction var4 : DEFAULT_SIDE_ORDER) {
         var0.put(var4, Vec3.ZERO);
      }

      return var0;
   }

   @NotNull
   private static Map<Direction, Vec3> copySidesInDefaultOrder(@NotNull Map<Direction, Vec3> var0) {
      LinkedHashMap var1 = new LinkedHashMap();

      for (Direction var5 : DEFAULT_SIDE_ORDER) {
         if (var0.containsKey(var5)) {
            var1.put(var5, (Vec3)var0.get(var5));
         }
      }

      for (Entry var7 : var0.entrySet()) {
         var1.putIfAbsent((Direction)var7.getKey(), (Vec3)var7.getValue());
      }

      return var1;
   }

   @Nullable
   @Generated
   public PlayerLook getPlayerLook() {
      return this.playerLook;
   }

   @Nullable
   @Generated
   public Boolean getShift() {
      return this.shift;
   }

   @Generated
   public boolean isConsumeEffectiveExecution() {
      return this.consumeEffectiveExecution;
   }

   @Generated
   public int getCooldownTicksOverride() {
      return this.cooldownTicksOverride;
   }

   @Generated
   public int getClickRepeatCount() {
      return this.clickRepeatCount;
   }

   @Generated
   public Boolean getNeedWaitModifyLook() {
      return this.needWaitModifyLook;
   }

   @Generated
   public boolean isWaitForHorizontalLook() {
      return this.waitForHorizontalLook;
   }

   @Nullable
   @Generated
   public Predicate<ItemStack> getRequiredStackPredicate() {
      return this.requiredStackPredicate;
   }

   @Nullable
   @Generated
   public ItemStack getRequiredCreativeStack() {
      return this.requiredCreativeStack;
   }

   @Generated
   public ActionManager.ActionSource getActionSource() {
      return this.actionSource;
   }
}
