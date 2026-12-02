package me.aleksilassila.litematica.printer.printer;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;
import lombok.Generated;
import me.aleksilassila.litematica.printer.Reference;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.mixin_extension.MultiPlayerGameModeExtension;
import me.aleksilassila.litematica.printer.printer.action.Action;
import me.aleksilassila.litematica.printer.printer.action.ClickAction;
import me.aleksilassila.litematica.printer.utils.BlockUtils;
import me.aleksilassila.litematica.printer.utils.InventoryUtils;
import me.aleksilassila.litematica.printer.utils.PacketUtils;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public class ActionManager {
   public static final ActionManager INSTANCE = new ActionManager();
   private static final float LOOK_SETTLED_EPSILON_DEGREES = 1.0F;
   private static final double STALE_WAIT_MOVE_DISTANCE_SQR = 0.5625;
   private static final long PRINT_SIGN_EDIT_ARM_TIMEOUT_NANOS = 5000000000L;
   private static final long PRINT_SIGN_EDIT_RESPONSE_TIMEOUT_NANOS = 5000000000L;
   private static final long PRINT_SIGN_EDIT_PRUNE_INTERVAL_NANOS = 1000000000L;
   private static final long TASK_ANVIL_SCREEN_RESPONSE_TIMEOUT_NANOS = 5000000000L;
   private static final int MAX_PENDING_TASK_ANVIL_SCREENS = 64;
   private QueuedClick queuedClick;
   private final Map<Long, Long> pendingPrintSignEdits = new HashMap<>();
   private long nextPrintSignEditPruneNanos;
   private int pendingTaskAnvilScreens;
   private long taskAnvilScreenSuppressionDeadlineNanos;
   private long manualAnvilScreenAllowanceDeadlineNanos;
   public Vec3 hitModifier;
   public boolean useProtocol = false;
   @Nullable
   public PlayerLook look;
   public boolean needWaitModifyLook = false;
   private boolean waitForHorizontalLook = true;
   private boolean actionRequiresWaitModifyLook = false;
   private long lastQueuedLookTick = Long.MIN_VALUE;
   private float lastQueuedLookYaw;
   private float lastQueuedLookPitch;
   private boolean printerInteractionActive;
   private boolean easyPlaceProtocolActive;
   private boolean queuedDirectionalPlacement;
   private static final double FAST_DIRECTIONAL_SPEED_BLOCKS_PER_SECOND = 14.0;
   private static final double FAST_DIRECTIONAL_STALE_DISTANCE = 2.0;
   private ActionManager.ActionSource activeSource = ActionManager.ActionSource.GENERIC;
   private static final long RESERVE_PENDING_EXPIRE_TICKS = 20L;
   private final Map<Item, Integer> reservePendingConsumed = new HashMap<>();
   private final Map<Item, Integer> reserveLastSeenCount = new HashMap<>();
   private final Map<Item, Long> reservePendingLastMoveTick = new HashMap<>();
   @Nullable
   private Item reservedItem;
   private final Map<Long, ActionManager.UnconfirmedInAirClick> unconfirmedInAirClicks = new HashMap<>();

   private ActionManager() {
   }

   public boolean queueClick(@NotNull BlockPos var1, @NotNull Direction var2, @NotNull Vec3 var3, boolean var4) {
      return this.queueClick(var1, var2, var3, var4, 1);
   }

   public boolean queueClick(@NotNull BlockPos var1, @NotNull Direction var2, @NotNull Vec3 var3, boolean var4, int var5) {
      return this.queueClick(var1, var2, var3, var4, var5, null);
   }

   public boolean queueClick(@NotNull BlockPos var1, @NotNull Direction var2, @NotNull Vec3 var3, boolean var4, int var5, @Nullable Item[] var6) {
      return this.queueClick(var1, var2, var3, var4, var5, var6, ActionManager.ActionSource.GENERIC, false);
   }

   public boolean queueClick(
      @NotNull BlockPos var1,
      @NotNull Direction var2,
      @NotNull Vec3 var3,
      boolean var4,
      int var5,
      @Nullable Item[] var6,
      @NotNull ActionManager.ActionSource var7
   ) {
      return this.queueClick(var1, var2, var3, var4, var5, var6, var7, false);
   }

   public boolean queueClick(
      @NotNull BlockPos var1,
      @NotNull Direction var2,
      @NotNull Vec3 var3,
      boolean var4,
      int var5,
      @Nullable Item[] var6,
      @NotNull ActionManager.ActionSource var7,
      boolean var8
   ) {
      if (this.queuedClick != null) {
         return false;
      } else {
         this.queuedClick = new QueuedClick(var1, var2, var3, var4, var5, var7, var8);
         this.queuedClick.expectItems(var6);
         return true;
      }
   }

   public void useProtocolHitModifier(@NotNull Vec3 var1) {
      if (this.queuedClick != null) {
         this.queuedClick.useProtocolHit(var1);
      }
   }

   public boolean setQueueCompletionListener(@Nullable Consumer<ActionManager.SendResult> var1) {
      if (this.queuedClick == null) {
         return false;
      } else {
         this.queuedClick.onCompletion(var1);
         return true;
      }
   }

   public boolean setExpectedStackPredicate(@Nullable Predicate<ItemStack> var1) {
      if (this.queuedClick == null) {
         return false;
      } else {
         this.queuedClick.expectStack(var1);
         return true;
      }
   }

   public void setQueuedDirectionalPlacement(boolean var1) {
      this.queuedDirectionalPlacement = var1;
   }

   public ActionManager.SendResult sendQueue(@Nullable LocalPlayer var1) {
      QueuedClick var2 = this.queuedClick;
      if (var2 == null) {
         return ActionManager.SendResult.NO_QUEUED_ACTION;
      } else {
         if (this.useProtocol && this.hitModifier != null) {
            var2.useProtocolHit(this.hitModifier);
         }

         if (var1 == null) {
            return this.finish(var2, ActionManager.SendResult.NO_PLAYER);
         } else if (this.shouldDropStaleQueuedClick(var1, var2)) {
            return this.finish(var2, ActionManager.SendResult.STALE_POSITION);
         } else if (!var2.contextValid()) {
            return this.finish(var2, ActionManager.SendResult.STALE_POSITION);
         } else {
            if (this.look != null && this.shouldSendQueuedLook(this.look)) {
               PacketUtils.sendLookPacket(var1, this.look);
               this.recordQueuedLook(this.look);
            }

            if (this.shouldWaitForServerLook(var1, var2)) {
               this.needWaitModifyLook = true;
               return ActionManager.SendResult.WAITING_FOR_LOOK;
            } else {
               if (this.needWaitModifyLook) {
                  this.needWaitModifyLook = false;
               }

               InteractionHand var3 = InventoryUtils.placementHand(var1, var2.expectedItems, var2.expectedStackPredicate);
               if (!isHoldingExpectedItem(var1, var2, var3)) {
                  return this.finish(var2, ActionManager.SendResult.HELD_ITEM_CHANGED);
               } else {
                  int var4 = this.getReserveAllowance(var1, var2, var3);
                  if (var4 <= 0) {
                     return this.finish(var2, ActionManager.SendResult.RESERVE_LIMIT);
                  } else if (var2.requireReplaceableTarget
                     && Reference.MINECRAFT.level != null
                     && !BlockUtils.isReplaceable(Reference.MINECRAFT.level.getBlockState(var2.target))) {
                     return this.finish(var2, ActionManager.SendResult.INTERACTION_REJECTED);
                  } else {
                     Direction var5;
                     if (this.look == null) {
                        var5 = var2.side;
                     } else {
                        var5 = BlockUtils.getHorizontalDirection(this.look.yaw());
                     }

                     Vec3 var6;
                     if (!var2.useProtocol) {
                        Vec3 var7 = Vec3.atCenterOf(var2.target);
                        Vec3 var8 = Vec3.atLowerCornerOf(BlockUtils.getVector(var2.side)).scale(0.5);
                        Vec3 var9 = var2.hitModifier.yRot((var5.toYRot() + 90.0F) % 360.0F * (float) (Math.PI / 180.0)).scale(0.5);
                        var6 = var7.add(var8).add(var9);
                     } else {
                        var6 = var2.hitModifier;
                     }

                     boolean var21 = var1.isShiftKeyDown();
                     if (var2.useShift && !var21) {
                        this.setShift(var1, true);
                     } else if (!var2.useShift && var21) {
                        this.setShift(var1, false);
                     }

                     if (Reference.MINECRAFT.gameMode instanceof MultiPlayerGameModeExtension var22) {
                        boolean var24 = false;
                        this.printerInteractionActive = true;
                        this.easyPlaceProtocolActive = var2.useProtocol;
                        this.activeSource = var2.source;

                        try {
                           BlockHitResult var10 = new BlockHitResult(var6, var2.side, var2.target, false);
                           boolean var11 = !Configs.Print.PRINT_USE_PACKET.getBooleanValue();

                           for (int var12 = 0; var12 < var2.repeatCount; var12++) {
                              int var13 = this.getReserveAllowance(var1, var2, var3);
                              if (var13 <= 0) {
                                 break;
                              }

                              boolean var14 = useItemOnWithLook(var22, var11, var3, var10, var1, this.look) != InteractionResult.FAIL;
                              var24 |= var14;
                              if (var14) {
                                 this.armTaskAnvilScreenSuppression(var2);
                                 this.armPrintSignEditIfNeeded(var2);
                              }

                              if (var14 && var13 != Integer.MAX_VALUE) {
                                 Item var15 = this.reservedItem != null ? this.reservedItem : var1.getItemInHand(var3).getItem();
                                 this.reservePendingConsumed.merge(var15, 1, Integer::sum);
                                 this.reservePendingLastMoveTick.put(var15, Reference.MINECRAFT.level == null ? 0L : Reference.MINECRAFT.level.getGameTime());
                              }
                           }
                        } catch (RuntimeException var19) {
                           this.clearQueue();
                           throw var19;
                        } finally {
                           this.printerInteractionActive = false;
                           this.easyPlaceProtocolActive = false;
                           this.activeSource = ActionManager.ActionSource.GENERIC;
                           this.restoreShift(var1, var2, var21);
                        }

                        if (var24 && var2.requireReplaceableTarget) {
                           this.recordUnconfirmedInAirClick(var2.target);
                        }

                        return this.finish(var2, var24 ? ActionManager.SendResult.SENT : ActionManager.SendResult.INTERACTION_REJECTED);
                     } else {
                        this.restoreShift(var1, var2, var21);
                        return this.finish(var2, ActionManager.SendResult.NO_GAME_MODE);
                     }
                  }
               }
            }
         }
      }
   }

   private void armTaskAnvilScreenSuppression(QueuedClick var1) {
      if (!this.hasManualAnvilScreenAllowance()
         && (var1.source == ActionManager.ActionSource.PRINT || var1.source == ActionManager.ActionSource.FILL)
         && Reference.MINECRAFT.level != null
         && Reference.MINECRAFT.level.getBlockState(var1.target).getBlock() instanceof AnvilBlock) {
         this.pendingTaskAnvilScreens = Math.min(64, this.pendingTaskAnvilScreens + 1);
         this.taskAnvilScreenSuppressionDeadlineNanos = System.nanoTime() + 5000000000L;
      }
   }

   private void armPrintSignEditIfNeeded(QueuedClick var1) {
      if (var1.source == ActionManager.ActionSource.PRINT || var1.source == ActionManager.ActionSource.FILL) {
         ClientLevel var2 = Reference.MINECRAFT.level;
         if (var2 != null && var2.getBlockEntity(var1.target) instanceof SignBlockEntity) {
            this.armPrintSignEdit(var1.target);
         }
      }
   }

   public boolean consumeTaskAnvilScreenSuppression() {
      if (this.pendingTaskAnvilScreens <= 0) {
         return false;
      } else if (this.taskAnvilScreenSuppressionDeadlineNanos < System.nanoTime()) {
         this.clearTaskAnvilScreenSuppressions();
         return false;
      } else {
         this.pendingTaskAnvilScreens--;
         if (this.pendingTaskAnvilScreens == 0) {
            this.taskAnvilScreenSuppressionDeadlineNanos = 0L;
         }

         return true;
      }
   }

   public void prioritizeManualAnvilScreen() {
      this.clearTaskAnvilScreenSuppressions();
      this.manualAnvilScreenAllowanceDeadlineNanos = System.nanoTime() + 5000000000L;
   }

   public boolean consumeManualAnvilScreenAllowance() {
      if (!this.hasManualAnvilScreenAllowance()) {
         return false;
      } else {
         this.manualAnvilScreenAllowanceDeadlineNanos = 0L;
         return true;
      }
   }

   public void clearTaskAnvilScreenSuppressions() {
      this.pendingTaskAnvilScreens = 0;
      this.taskAnvilScreenSuppressionDeadlineNanos = 0L;
   }

   private boolean hasManualAnvilScreenAllowance() {
      if (this.manualAnvilScreenAllowanceDeadlineNanos == 0L) {
         return false;
      } else if (this.manualAnvilScreenAllowanceDeadlineNanos < System.nanoTime()) {
         this.manualAnvilScreenAllowanceDeadlineNanos = 0L;
         return false;
      } else {
         return true;
      }
   }

   private int getReserveAllowance(LocalPlayer var1, QueuedClick var2, InteractionHand var3) {
      if (!isHoldingExpectedItem(var1, var2, var3)) {
         this.reservedItem = null;
         return 0;
      } else {
         ItemStack var4 = var1.getItemInHand(var3);
         this.reservedItem = var4.isEmpty() ? null : var4.getItem();
         if (var2.source == ActionManager.ActionSource.PRINT && Configs.Print.PRINT_RESERVE_ITEMS.getBooleanValue()) {
            int var6 = Configs.Print.PRINT_RESERVE_ITEM_COUNT.getIntegerValue();
            if (var6 >= 0 && !PlayerUtils.getAbilities(var1).instabuild && !var4.isEmpty() && !var4.isDamageableItem()) {
               Predicate<ItemStack> var7 = var2.expectedStackPredicate != null ? var2.expectedStackPredicate : var1x -> var1x.is(var4.getItem());
               Item var8 = var4.getItem();
               int var9 = InventoryUtils.countMatchingAvailable(var1, var7, var3 == InteractionHand.OFF_HAND);
               int var10 = this.reserveLastSeenCount.getOrDefault(var8, var9);
               int var11 = this.reservePendingConsumed.getOrDefault(var8, 0);
               long var12 = this.reservePendingLastMoveTick.getOrDefault(var8, Long.MIN_VALUE);
               if (var9 > var10) {
                  var11 = 0;
               } else if (var9 < var10) {
                  var11 = Math.max(0, var11 - (var10 - var9));
               }

               if (var11 > 0 && var12 != Long.MIN_VALUE) {
                  long var14 = Reference.MINECRAFT.level == null ? 0L : Reference.MINECRAFT.level.getGameTime();
                  if (var14 - var12 > 20L) {
                     var11 = 0;
                  }
               }

               this.reservePendingConsumed.put(var8, var11);
               if (var11 == 0) {
                  this.reservePendingLastMoveTick.remove(var8);
               }

               this.reserveLastSeenCount.put(var8, var9);
               return Math.max(0, var9 - var6 - var11);
            } else {
               return Integer.MAX_VALUE;
            }
         } else {
            return Integer.MAX_VALUE;
         }
      }
   }

   private void restoreShift(LocalPlayer var1, QueuedClick var2, boolean var3) {
      if (var2.useShift && !var3) {
         this.setShift(var1, false);
      } else if (!var2.useShift && var3) {
         this.setShift(var1, true);
      }
   }

   private ActionManager.SendResult finish(QueuedClick var1, ActionManager.SendResult var2) {
      this.recordSent(var1, var2);
      Consumer var3 = var1.completionListener;
      this.clearQueue();
      if (var3 != null) {
         var3.accept(var2);
      }

      return var2;
   }

   public boolean isPrinterInteractionActive() {
      return this.printerInteractionActive;
   }

   public boolean isPrintInteractionActive() {
      return this.printerInteractionActive && this.activeSource == ActionManager.ActionSource.PRINT;
   }

   public boolean isEasyPlaceProtocolActive() {
      return this.printerInteractionActive && this.activeSource == ActionManager.ActionSource.PRINT && this.easyPlaceProtocolActive;
   }

   public boolean canUseInAirPlacement(BlockPos var1) {
      if (this.unconfirmedInAirClicks.isEmpty()) {
         return true;
      } else {
         ClientLevel var2 = Reference.MINECRAFT.level;
         long var3 = var2 == null ? Long.MIN_VALUE : var2.getGameTime();
         if (var3 != Long.MIN_VALUE) {
            this.pruneUnconfirmedInAirClicks(var3);
         }

         long var5 = var1.asLong();
         ActionManager.UnconfirmedInAirClick var7 = this.unconfirmedInAirClicks.get(var5);
         if (var7 != null && var2 != null) {
            BlockState var8 = var2.getBlockState(var1);
            if (var8 == var7.stateAtClick && var3 - var7.tick <= 40L) {
               return false;
            } else {
               this.unconfirmedInAirClicks.remove(var5);
               return true;
            }
         } else {
            return true;
         }
      }
   }

   private void recordUnconfirmedInAirClick(BlockPos var1) {
      ClientLevel var2 = Reference.MINECRAFT.level;
      if (var2 != null) {
         this.unconfirmedInAirClicks.put(var1.asLong(), new ActionManager.UnconfirmedInAirClick(var2.getBlockState(var1), var2.getGameTime()));
      }
   }

   private void pruneUnconfirmedInAirClicks(long var1) {
      if (this.unconfirmedInAirClicks.size() > 64) {
         this.unconfirmedInAirClicks.entrySet().removeIf(var2 -> var1 - var2.getValue().tick > 40L);
      }
   }

   public void armPrintSignEdit(BlockPos var1) {
      long var2 = System.nanoTime();
      this.pruneExpiredPrintSignEdits(var2);
      this.pendingPrintSignEdits.put(var1.asLong(), var2 + 5000000000L);
   }

   public void confirmPrintSignEditSent(BlockPos var1) {
      this.pendingPrintSignEdits.replace(var1.asLong(), System.nanoTime() + 5000000000L);
   }

   public void cancelPrintSignEdit(BlockPos var1) {
      this.pendingPrintSignEdits.remove(var1.asLong());
   }

   public boolean consumePrintSignEdit(BlockPos var1) {
      long var2 = System.nanoTime();
      Long var4 = this.pendingPrintSignEdits.remove(var1.asLong());
      return var4 != null && var4 >= var2;
   }

   private void pruneExpiredPrintSignEdits(long var1) {
      if (var1 >= this.nextPrintSignEditPruneNanos) {
         this.nextPrintSignEditPruneNanos = var1 + 1000000000L;
         this.pendingPrintSignEdits.entrySet().removeIf(var2 -> var2.getValue() < var1);
      }
   }

   public void setShift(LocalPlayer var1, boolean var2) {
      Input var3 = new Input(
         var1.input.keyPresses.forward(),
         var1.input.keyPresses.backward(),
         var1.input.keyPresses.left(),
         var1.input.keyPresses.right(),
         var1.input.keyPresses.jump(),
         var2,
         var1.input.keyPresses.sprint()
      );
      ServerboundPlayerInputPacket var4 = new ServerboundPlayerInputPacket(var3);
      var1.setShiftKeyDown(var2);
      PacketUtils.sendPacket(var4);
   }

   public void setWaitForHorizontalLook(boolean var1) {
      this.waitForHorizontalLook = var1;
   }

   public void setNeedWaitModifyLookFromAction(boolean var1) {
      this.actionRequiresWaitModifyLook = var1;
   }

   private boolean shouldWaitForServerLook(LocalPlayer var1, QueuedClick var2) {
      if (Configs.Print.PRINT_FAST_DIRECTIONAL_PLACEMENT.getBooleanValue() && this.queuedDirectionalPlacement) {
         return false;
      } else if ((this.waitForHorizontalLook || this.actionRequiresWaitModifyLook) && !var2.useProtocol && !this.needWaitModifyLook && this.look != null) {
         Direction var3 = BlockUtils.orderedByNearest(this.look.yaw(), this.look.pitch())[0];
         return var3.getAxis().isHorizontal() && !isPlayerLookSettled(var1, this.look);
      } else {
         return false;
      }
   }

   private boolean shouldDropStaleQueuedClick(LocalPlayer var1, QueuedClick var2) {
      if (this.needWaitModifyLook && var2.queuedPlayerPosition != null) {
         double var3 = var1.getDeltaMovement().length() * 20.0;
         double var5 = Configs.Print.PRINT_FAST_DIRECTIONAL_PLACEMENT.getBooleanValue() && this.queuedDirectionalPlacement && var3 > 14.0
            ? 2.0
            : Math.sqrt(0.5625);
         long var7 = Reference.MINECRAFT.level == null ? Long.MIN_VALUE : Reference.MINECRAFT.level.getGameTime();
         return var7 != Long.MIN_VALUE && var7 > var2.queuedTick ? var1.position().distanceToSqr(var2.queuedPlayerPosition) > var5 * var5 : false;
      } else {
         return false;
      }
   }

   private static boolean isHoldingExpectedItem(LocalPlayer var0, QueuedClick var1, InteractionHand var2) {
      ItemStack var3 = var0.getItemInHand(var2);
      if (var1.expectedStackPredicate != null && !var1.expectedStackPredicate.test(var3)) {
         return false;
      } else if (var1.expectedItems != null && var1.expectedItems.length != 0) {
         Item var4 = var3.getItem();

         for (Item var8 : var1.expectedItems) {
            if (var4.equals(var8)) {
               return true;
            }
         }

         return false;
      } else {
         return true;
      }
   }

   private static boolean isPlayerLookSettled(LocalPlayer var0, PlayerLook var1) {
      return Math.abs(Mth.wrapDegrees(var0.getYRot() - var1.yaw())) <= 1.0F && Math.abs(var0.getXRot() - var1.pitch()) <= 1.0F;
   }

   private boolean shouldSendQueuedLook(PlayerLook var1) {
      long var2 = Reference.MINECRAFT.level == null ? Long.MIN_VALUE : Reference.MINECRAFT.level.getGameTime();
      return var2 == Long.MIN_VALUE
         || var2 != this.lastQueuedLookTick
         || Math.abs(var1.yaw() - this.lastQueuedLookYaw) > 1.0E-4F
         || Math.abs(var1.pitch() - this.lastQueuedLookPitch) > 1.0E-4F;
   }

   private void recordQueuedLook(PlayerLook var1) {
      this.lastQueuedLookTick = Reference.MINECRAFT.level == null ? Long.MIN_VALUE : Reference.MINECRAFT.level.getGameTime();
      this.lastQueuedLookYaw = var1.yaw();
      this.lastQueuedLookPitch = var1.pitch();
   }

   public void clearQueue() {
      this.queuedClick = null;
      this.hitModifier = null;
      this.useProtocol = false;
      this.needWaitModifyLook = false;
      this.waitForHorizontalLook = true;
      this.actionRequiresWaitModifyLook = false;
      this.look = null;
      this.printerInteractionActive = false;
      this.easyPlaceProtocolActive = false;
      this.activeSource = ActionManager.ActionSource.GENERIC;
      this.queuedDirectionalPlacement = false;
   }

   public void resetRuntime() {
      this.clearQueue();
      this.pendingPrintSignEdits.clear();
      this.unconfirmedInAirClicks.clear();
      this.nextPrintSignEditPruneNanos = 0L;
      this.clearTaskAnvilScreenSuppressions();
      this.manualAnvilScreenAllowanceDeadlineNanos = 0L;
      this.reservePendingConsumed.clear();
      this.reserveLastSeenCount.clear();
      this.reservePendingLastMoveTick.clear();
      this.reservedItem = null;
      this.lastQueuedLookTick = Long.MIN_VALUE;
      this.lastQueuedLookYaw = 0.0F;
      this.lastQueuedLookPitch = 0.0F;
      PlacementPending.reset();
   }

   private static InteractionResult useItemOnWithLook(
      MultiPlayerGameModeExtension var0, boolean var1, InteractionHand var2, BlockHitResult var3, LocalPlayer var4, @Nullable PlayerLook var5
   ) {
      if (var1 && var5 != null) {
         float var6 = var4.getYRot();
         float var7 = var4.getXRot();

         InteractionResult var8;
         try {
            var4.setYRot(var5.yaw());
            var4.setXRot(var5.pitch());
            var8 = var0.litematica_printer$useItemOn(var1, var2, var3);
         } finally {
            var4.setYRot(var6);
            var4.setXRot(var7);
         }

         return var8;
      } else {
         return var0.litematica_printer$useItemOn(var1, var2, var3);
      }
   }

   public void trackPrint(BlockPos var1, Action var2) {
      QueuedClick var3 = this.queuedClick;
      ClientLevel var4 = Reference.MINECRAFT.level;
      if (var3 != null && var4 != null) {
         if (!(var2 instanceof ClickAction) || var4.getBlockState(var1).getBlock() instanceof SlabBlock) {
            var3.printPos = var1.immutable();
            var3.printBefore = var4.getBlockState(var1);
         }
      }
   }

   private void recordSent(QueuedClick var1, ActionManager.SendResult var2) {
      if (var2 == ActionManager.SendResult.SENT && var1.printPos != null && var1.printBefore != null) {
         ClientLevel var3 = Reference.MINECRAFT.level;
         if (var3 != null) {
            PlacementPending.begin(var3, var1.printPos.asLong(), var1.printBefore, currentLatencyMs());
         }
      }
   }

   private static int currentLatencyMs() {
      ClientPacketListener var0 = Reference.MINECRAFT.getConnection();
      LocalPlayer var1 = Reference.MINECRAFT.player;
      if (var0 != null && var1 != null) {
         PlayerInfo var2 = var0.getPlayerInfo(var1.getUUID());
         return var2 == null ? -1 : var2.getLatency();
      } else {
         return -1;
      }
   }

   @Generated
   public void setLook(@Nullable PlayerLook var1) {
      this.look = var1;
   }

   public static enum ActionSource {
      GENERIC,
      PRINT,
      FILL,
      FLUID;
   }

   public static enum SendResult {
      SENT,
      WAITING_FOR_LOOK,
      NO_QUEUED_ACTION,
      NO_PLAYER,
      STALE_POSITION,
      HELD_ITEM_CHANGED,
      RESERVE_LIMIT,
      NO_GAME_MODE,
      INTERACTION_REJECTED;

      public boolean isSent() {
         return this == SENT;
      }

      public boolean isWaiting() {
         return this == WAITING_FOR_LOOK;
      }
   }

   private static final class UnconfirmedInAirClick {
      final BlockState stateAtClick;
      final long tick;

      UnconfirmedInAirClick(BlockState var1, long var2) {
         this.stateAtClick = var1;
         this.tick = var2;
      }
   }
}
