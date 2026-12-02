package me.aleksilassila.litematica.printer.handler.handlers;

import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.Long2LongMap.Entry;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import lombok.Generated;
import me.aleksilassila.litematica.printer.I18n;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.BlockMatchResult;
import me.aleksilassila.litematica.printer.enums.PrintModeType;
import me.aleksilassila.litematica.printer.go.GhastRideState;
import me.aleksilassila.litematica.printer.go.GhastShiftBlacklist;
import me.aleksilassila.litematica.printer.guide.Guides;
import me.aleksilassila.litematica.printer.guide.guides.ShulkerPlacementGuard;
import me.aleksilassila.litematica.printer.handler.ClientPlayerTickHandler;
import me.aleksilassila.litematica.printer.handler.ClientPlayerTickManager;
import me.aleksilassila.litematica.printer.interfaces.Implementation;
import me.aleksilassila.litematica.printer.printer.ActionManager;
import me.aleksilassila.litematica.printer.printer.PlacementPending;
import me.aleksilassila.litematica.printer.printer.PrintTaskController;
import me.aleksilassila.litematica.printer.printer.PrinterBox;
import me.aleksilassila.litematica.printer.printer.ScanWhitelistCache;
import me.aleksilassila.litematica.printer.printer.SchematicBlockContext;
import me.aleksilassila.litematica.printer.printer.SchematicStateCache;
import me.aleksilassila.litematica.printer.printer.action.Action;
import me.aleksilassila.litematica.printer.printer.action.ClickAction;
import me.aleksilassila.litematica.printer.utils.BlockStateUtils;
import me.aleksilassila.litematica.printer.utils.BlockUtils;
import me.aleksilassila.litematica.printer.utils.BreakUtils;
import me.aleksilassila.litematica.printer.utils.CloudStoreUtils;
import me.aleksilassila.litematica.printer.utils.ConfigUtils;
import me.aleksilassila.litematica.printer.utils.InventoryUtils;
import me.aleksilassila.litematica.printer.utils.LitematicaUtils;
import me.aleksilassila.litematica.printer.utils.MessageUtils;
import me.aleksilassila.litematica.printer.utils.PacketSoundConfirmationTracker;
import me.aleksilassila.litematica.printer.utils.PinYinSearchUtils;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.ObserverBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

public class PrintHandler extends ClientPlayerTickHandler {
   public static final String NAME = "print";
   private boolean pistonNeedFix;
   private boolean printerMemorySync;
   private Action action;
   private boolean icePlacementTask;
   @Nullable
   private Item activePlacementItem;
   private long nextPlacementItemTick;
   private long lastActivePlacementTick;
   private SchematicBlockContext ctx;
   private final Long2LongOpenHashMap retryTable = new Long2LongOpenHashMap();
   private final Long2LongOpenHashMap pendingConfirm = new Long2LongOpenHashMap();
   private static final int CONFIRM_WINDOW_TICKS = 5;
   private PrintHandler.ExecuteOutcome lastOutcome = PrintHandler.ExecuteOutcome.DEFERRED;
   private static final int PENDING_SCAN_TTL_TICKS = 10;
   @Nullable
   private Item memoScanItem;
   private int memoScanBoxId;
   private long memoScanRevision = Long.MIN_VALUE;
   private long memoScanTick = Long.MIN_VALUE;
   private boolean memoScanResult;

   public PrintHandler() {
      super("print", PrintModeType.PRINTER, Configs.Core.PRINT, Configs.Print.PRINT_SELECTION_TYPE, true);
   }

   public SchematicBlockContext getContext() {
      return this.ctx;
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
   protected boolean isSchematicHandler() {
      return true;
   }

   @Override
   protected boolean isVerifiedNoWork(BlockPos var1) {
      return this.level != null && SchematicStateCache.INSTANCE.isVerifiedNoWork(var1, this.level);
   }

   @Override
   protected boolean shouldSkipFromScan(BlockPos var1) {
      if (ScanWhitelistCache.PRINT.active() && this.level != null) {
         BlockState var2 = SchematicStateCache.INSTANCE.getSchematicState(var1);
         return var2 != null && !ScanWhitelistCache.PRINT.isWhitelisted(var2);
      } else {
         return false;
      }
   }

   @Override
   protected boolean idleBackoffEnabled() {
      return true;
   }

   @Override
   protected boolean hasUrgentRetries() {
      return Configs.Print.PRINT_USE_PACKET.getBooleanValue() && !this.retryTable.isEmpty();
   }

   @Override
   protected int processTargetedScan(int var1, AtomicReference<Boolean> var2) {
      int var3 = this.processSphericalQueueScan(var1, var2);
      if ((Boolean)var2.get()) {
         return var3;
      } else {
         int var4 = var1 <= 0 ? -1 : var1 - var3;
         return var1 > 0 && var4 <= 0 ? var3 : var3 + this.processSameItemScan(var4, var2);
      }
   }

   private int processSphericalQueueScan(int var1, AtomicReference<Boolean> var2) {
      if (Configs.Print.SPHERICAL_PLACE.getBooleanValue() && this.level != null && this.player != null) {
         PrinterBox var3 = this.boxRef == null ? null : this.boxRef.get();
         if (var3 == null) {
            return 0;
         } else {
            List var4 = SchematicStateCache.INSTANCE.getPendingPositionsNearToFar(this.player.getX(), this.player.getY(), this.player.getZ());
            if (var4.isEmpty()) {
               return 0;
            } else {
               int var5 = 0;
               int var6 = var1 > 0 ? Math.max(var1 * 2, 16) : 64;
               int var7 = 0;
               long var8 = getTickBudgetDeadlineNanos();

               for (BlockPos var11 : (java.util.Collection<BlockPos>)var4) {
                  if ((Boolean)var2.get() || var1 > 0 && var5 >= var1 || var8 > 0L && var7 % 8 == 0 && System.nanoTime() >= var8) {
                     break;
                  }

                  if (var3.contains(var11) && PlayerUtils.canInteracted(var11) && !this.isOnCooldown(var11) && !this.isVerifiedNoWork(var11)) {
                     if (++var7 > var6) {
                        break;
                     }

                     if (this.canProcessPos(var11)) {
                        this.executeIteration(var11, var2);
                        if (this.lastOutcome == PrintHandler.ExecuteOutcome.PLACED) {
                           var5++;
                        }
                     }
                  }
               }

               return var5;
            }
         }
      } else {
         return 0;
      }
   }

   private int processSameItemScan(int var1, AtomicReference<Boolean> var2) {
      if (Configs.Print.PLACE_SAME_ITEM_FIRST.getBooleanValue() && this.activePlacementItem != null && this.level != null) {
         PrinterBox var3 = this.boxRef == null ? null : this.boxRef.get();
         if (var3 == null) {
            return 0;
         } else {
            Item var4 = this.activePlacementItem;
            int var5 = 0;
            int var6 = var1 > 0 ? Math.max(var1 * 2, 16) : 64;
            int var7 = 0;
            long var8 = getTickBudgetDeadlineNanos();

            for (BlockPos var11 : SchematicStateCache.INSTANCE.getPendingPositions(var4)) {
               if ((Boolean)var2.get() || var1 > 0 && var5 >= var1 || var8 > 0L && var7 % 8 == 0 && System.nanoTime() >= var8) {
                  break;
               }

               if (var3.contains(var11) && PlayerUtils.canInteracted(var11) && !this.isOnCooldown(var11) && !this.isVerifiedNoWork(var11)) {
                  if (++var7 > var6) {
                     break;
                  }

                  if (this.canProcessPos(var11)) {
                     this.executeIteration(var11, var2);
                     if (this.lastOutcome == PrintHandler.ExecuteOutcome.PLACED) {
                        var5++;
                     }
                  }
               }
            }

            return var5;
         }
      } else {
         return 0;
      }
   }

   @Override
   protected int processFastRetry(int var1, AtomicReference<Boolean> var2) {
      if (this.level != null && (!this.retryTable.isEmpty() || !this.pendingConfirm.isEmpty())) {
         if (!Configs.Print.PRINT_USE_PACKET.getBooleanValue()) {
            this.retryTable.clear();
            this.pendingConfirm.clear();
            return 0;
         } else {
            long var3 = ClientPlayerTickManager.getCurrentHandlerTime();
            int var5 = 0;
            ObjectIterator var6 = this.pendingConfirm.long2LongEntrySet().iterator();

            while (var6.hasNext()) {
               Entry var7 = (Entry)var6.next();
               long var8 = var7.getLongKey();
               BlockPos var10 = BlockPos.of(var8);
               if (this.isVerifiedNoWork(var10)) {
                  var6.remove();
               } else if (var3 >= var7.getLongValue()) {
                  long var11 = var7.getLongValue() - 5L;
                  var6.remove();
                  this.retryTable.put(var8, Math.max(var3, var11 + (long)Math.max(5, getPlaceCooldown())));
               }
            }

            if (this.retryTable.isEmpty()) {
               return var5;
            } else {
               LongArrayList var19 = new LongArrayList();
               ObjectIterator var20 = this.retryTable.long2LongEntrySet().iterator();

               while (var20.hasNext()) {
                  Entry var9 = (Entry)var20.next();
                  if (var3 >= var9.getLongValue()) {
                     var19.add(var9.getLongKey());
                  }
               }

               int var21 = var1 > 0 ? Math.max(var1 * 2, 16) : 64;
               int var22 = 0;
               long var23 = getTickBudgetDeadlineNanos();

               for (long var16 : var19.toLongArray()) {
                  if ((Boolean)var2.get() || var1 > 0 && var5 >= var1 || var23 > 0L && var22 % 8 == 0 && System.nanoTime() >= var23) {
                     break;
                  }

                  this.retryTable.remove(var16);
                  BlockPos var18 = BlockPos.of(var16);
                  if (!this.isVerifiedNoWork(var18) && PlayerUtils.canInteracted(var18)) {
                     if (++var22 > var21) {
                        break;
                     }

                     if (this.canProcessPos(var18)) {
                        this.executeIteration(var18, var2);
                        if (this.lastOutcome == PrintHandler.ExecuteOutcome.PLACED) {
                           var5++;
                        }

                        if ((Boolean)var2.get()) {
                           break;
                        }
                     }
                  }
               }

               return var5;
            }
         }
      } else {
         return 0;
      }
   }

   @Override
   public boolean canProcessPos(BlockPos var1) {
      if (client.level != null && PlacementPending.blocked(client.level, var1.asLong())) {
         return false;
      } else {
         if (!Configs.Print.PLACE_SAME_ITEM_FIRST.getBooleanValue()) {
            this.activePlacementItem = null;
            this.nextPlacementItemTick = 0L;
            this.lastActivePlacementTick = 0L;
         }

         WorldSchematic var2 = SchematicWorldHandler.getSchematicWorld();
         if (var2 == null) {
            return false;
         } else if (LitematicaUtils.getSchematicBlockState(var1) == null) {
            return false;
         } else {
            this.ctx = new SchematicBlockContext(client, this.level, var2, var1);
            if (PrintHandler.SkipListCache.isSkipped(this.ctx.requiredState)) {
               return false;
            } else if (!ScanWhitelistCache.PRINT.isWhitelisted(this.ctx.requiredState)) {
               return false;
            } else if (Configs.Print.PRINT_SKIP_SHULKER.getBooleanValue() && this.ctx.requiredState.getBlock() instanceof ShulkerBoxBlock) {
               return false;
            } else if (Configs.Print.PRINT_SHULKER_AFTER_ORDINARY.getBooleanValue()
               && this.ctx.requiredState.getBlock() instanceof ShulkerBoxBlock
               && PrintTaskController.INSTANCE.hasPendingOrdinaryInRange(true)) {
               return false;
            } else {
               Action var3 = PrintTaskController.INSTANCE.handle(this.ctx);
               if (var3 != null) {
                  this.action = var3;
                  this.icePlacementTask = true;
                  return true;
               } else {
                  this.icePlacementTask = false;
                  if (PrintTaskController.INSTANCE.isIcePlaced(var1) || PrintTaskController.INSTANCE.isWaitingWater(var1)) {
                     return false;
                  } else if (PrintTaskController.INSTANCE.isBreaking(var1)) {
                     this.action = new Action();
                     return true;
                  } else {
                     Action var4 = Guides.INSTANCE.buildAction(this.ctx).orElse(null);
                     if (var4 == null) {
                        if (Configs.Print.SAFELY_OBSERVER.getBooleanValue() && this.ctx.requiredState.getBlock() instanceof ObserverBlock) {
                           this.setCooldown(var1, ConfigUtils.getPlaceCooldown());
                        }

                        return false;
                     } else {
                        if (!(var4 instanceof ClickAction)) {
                           boolean var5 = true;

                           for (Item var9 : var4.getRequiredItems(this.ctx.requiredState.getBlock())) {
                              if (var9 != null && var9 != Items.AIR) {
                                 var5 = false;
                                 break;
                              }
                           }

                           if (var5) {
                              this.setCooldown(var1, ConfigUtils.getPlaceCooldown());
                              return false;
                           }
                        }

                        if (this.isPlacementImpossibleNow(var4)) {
                           this.setCooldown(var1, ConfigUtils.getPlaceCooldown());
                           return false;
                        } else {
                           Item var10 = this.getPlacementItem(var4);
                           if (var10 != null && !this.canPlaceItemNow(var10)) {
                              return false;
                           } else {
                              this.action = var4;
                              return true;
                           }
                        }
                     }
                  }
               }
            }
         }
      }
   }

   public void resetFastRetry() {
      this.retryTable.clear();
      this.pendingConfirm.clear();
      this.action = null;
      this.ctx = null;
      this.activePlacementItem = null;
      this.nextPlacementItemTick = 0L;
      this.lastActivePlacementTick = 0L;
      this.memoScanItem = null;
      this.memoScanRevision = Long.MIN_VALUE;
      this.memoScanTick = Long.MIN_VALUE;
   }

   @Override
   protected void executeIteration(BlockPos var1, AtomicReference<Boolean> var2) {
      PrintHandler.ExecuteOutcome var3 = this.doExecute(var1, var2);
      this.lastOutcome = var3;
      this.setExecuteConsumedQuota(var3 == PrintHandler.ExecuteOutcome.PLACED);
      if (Configs.Print.PRINT_USE_PACKET.getBooleanValue()) {
         long var4 = var1.asLong();
         long var6 = ClientPlayerTickManager.getCurrentHandlerTime();
         switch (var3) {
            case PLACED:
               this.retryTable.remove(var4);
               this.pendingConfirm.put(var4, var6 + 5L);
               break;
            case FAILED:
               this.pendingConfirm.remove(var4);
               this.retryTable.put(var4, var6 + (long)Math.max(1, getPlaceCooldown()));
               break;
            case DEFERRED:
               this.retryTable.remove(var4);
               this.pendingConfirm.remove(var4);
         }
      }
   }

   private PrintHandler.ExecuteOutcome doExecute(BlockPos var1, AtomicReference<Boolean> var2) {
      this.setCooldown(var1, ConfigUtils.getPlaceCooldown());
      if (PrintTaskController.INSTANCE.isBreaking(var1)) {
         BreakUtils.INSTANCE.add(var1);
         this.setCooldown(var1, ConfigUtils.getPlaceCooldown());
         return PrintHandler.ExecuteOutcome.DEFERRED;
      } else {
         if (Configs.Print.PRINT_ONLY_EMPTY_SHULKER.getBooleanValue() && this.ctx.requiredState.getBlock() instanceof ShulkerBoxBlock) {
            ShulkerPlacementGuard.GuardResult var3 = ShulkerPlacementGuard.INSTANCE.evaluate(this.ctx);
            switch (var3) {
               case WAIT_OTHER_BLOCKS:
               case WAIT_CLOSE:
               case WAIT_CONFIRM:
                  this.setCooldown(var1, ConfigUtils.getPlaceCooldown());
                  return PrintHandler.ExecuteOutcome.DEFERRED;
               case NO_EMPTY:
                  this.requestCloudStoreRefill(new Item[]{this.ctx.requiredState.getBlock().asItem()});
                  this.setCooldown(var1, ConfigUtils.getPlaceCooldown());
                  return PrintHandler.ExecuteOutcome.DEFERRED;
               case READY:
            }
         }

         if (Configs.Print.FALLING_CHECK.getBooleanValue() && this.ctx.requiredState.getBlock() instanceof FallingBlock) {
            BlockPos var11 = var1.below();
            if (FallingBlock.isFree(this.level.getBlockState(var11))) {
               MessageUtils.setOverlayMessage(I18n.BLOCK_NO_SUPPORT.getName(this.ctx.getRequiredBlockName().getString()));
               return PrintHandler.ExecuteOutcome.FAILED;
            }

            if (LitematicaUtils.getSchematicBlockState(var11) == null
               || !BlockStateUtils.statesEqualIgnoreProperties(this.level.getBlockState(var11), LitematicaUtils.getSchematicBlockState(var11))) {
               MessageUtils.setOverlayMessage(I18n.BLOCK_MISMATCH.getName(this.ctx.getRequiredBlockName().getString()));
               return PrintHandler.ExecuteOutcome.FAILED;
            }
         }

         if (this.isPlacementImpossibleNow(this.action)) {
            return PrintHandler.ExecuteOutcome.FAILED;
         } else {
            Item[] var12 = this.action.getRequiredItems(this.ctx.requiredState.getBlock());
            Item var4 = this.getPlacementItem(this.action);
            boolean var5 = Configs.Print.PRINT_ONLY_EMPTY_SHULKER.getBooleanValue()
               && this.ctx.requiredState.getBlock() instanceof ShulkerBoxBlock
               && ShulkerPlacementGuard.INSTANCE.isReady(var1);
            if (!var5
               && !isFreeHandClick(this.action, var12)
               && !InventoryUtils.isRequiredItemInHands(this.player, var12)
               && !InventoryUtils.switchToItems(this.player, var12)) {
               this.requestCloudStoreRefill(var12);
               return PrintHandler.ExecuteOutcome.FAILED;
            } else {
               Direction var6 = this.action.getValidSide(this.level, var1);
               if (var6 == null) {
                  return PrintHandler.ExecuteOutcome.FAILED;
               } else if (Configs.Print.PLACE_IN_AIR.getBooleanValue()
                  && !this.action.requiresSupport()
                  && !(this.action instanceof ClickAction)
                  && !BlockUtils.isReplaceable(this.level.getBlockState(var1))) {
                  return PrintHandler.ExecuteOutcome.FAILED;
               } else {
                  boolean var7 = GhastRideState.riddenGhast(this.player) != null;
                  if (GhastShiftBlacklist.contains(this.player, var1)) {
                     return PrintHandler.ExecuteOutcome.DEFERRED;
                  } else {
                     boolean var8;
                     if (this.action.getShift() == null) {
                        var8 = Implementation.isInteractive(this.level.getBlockState(var1.relative(var6)).getBlock()) && !(this.action instanceof ClickAction)
                           || Configs.Print.PRINT_FORCED_SNEAK.getBooleanValue() && !var7;
                     } else {
                        var8 = this.action.getShift();
                     }

                     if (var8 && var7) {
                        GhastShiftBlacklist.add(this.player, var1);
                        return PrintHandler.ExecuteOutcome.DEFERRED;
                     } else {
                        this.action.setActionSource(ActionManager.ActionSource.PRINT);
                        this.action.queueAction(var1, var6, var8, this.player, var12);
                        ActionManager.INSTANCE.trackPrint(var1, this.action);
                        if (this.icePlacementTask) {
                           ActionManager.INSTANCE.setQueueCompletionListener(var1x -> {
                              if (var1x.isSent()) {
                                 PrintTaskController.INSTANCE.onIcePlaceSent(var1);
                              }
                           });
                        }

                        Vec3 var9 = LitematicaUtils.usePrecisionPlacement(var1, this.ctx.requiredState);
                        if (var9 != null) {
                           ActionManager.INSTANCE.hitModifier = var9;
                           ActionManager.INSTANCE.useProtocol = true;
                        }

                        ActionManager.INSTANCE
                           .setQueuedDirectionalPlacement(Configs.Print.PRINT_FAST_DIRECTIONAL_PLACEMENT.getBooleanValue() && this.action.isDirectional());
                        ActionManager.INSTANCE.setLook(this.action.getPlayerLook());
                        ActionManager.INSTANCE.setNeedWaitModifyLookFromAction(this.action.getNeedWaitModifyLook());
                        ActionManager.INSTANCE.setWaitForHorizontalLook(this.action.isWaitForHorizontalLook());
                        ActionManager.SendResult var10 = ActionManager.INSTANCE.sendQueue(this.player);
                        if (var10.isSent() && Configs.Print.PRINT_USE_PACKET.getBooleanValue()) {
                           PacketSoundConfirmationTracker.trackPlacement(var1, this.ctx.requiredState);
                        }

                        if (var10.isSent() && var4 != null && Configs.Print.PLACE_SAME_ITEM_FIRST.getBooleanValue()) {
                           this.activePlacementItem = var4;
                           this.lastActivePlacementTick = this.level.getGameTime();
                        }

                        if (var10.isWaiting() || var10 == ActionManager.SendResult.RESERVE_LIMIT) {
                           var2.set(true);
                        }

                        if (this.action.getCooldownTicksOverride() >= 0) {
                           this.setCooldown(var1, this.action.getCooldownTicksOverride());
                        } else {
                           this.setCooldown(var1, ConfigUtils.getPlaceCooldown());
                        }

                        return var10.isSent() ? PrintHandler.ExecuteOutcome.PLACED : PrintHandler.ExecuteOutcome.FAILED;
                     }
                  }
               }
            }
         }
      }
   }

   @Nullable
   private Item getPlacementItem(Action var1) {
      Item var2 = this.ctx.requiredState.getBlock().asItem();
      if (var2 == Items.AIR) {
         return null;
      } else {
         Item[] var3 = var1.getRequiredItems(this.ctx.requiredState.getBlock());
         if (isFreeHandClick(var1, var3)) {
            return null;
         } else {
            for (Item var7 : var3) {
               if (var7 == var2) {
                  return var2;
               }
            }

            return null;
         }
      }
   }

   private boolean isPlacementImpossibleNow(Action var1) {
      if (this.level == null || this.ctx == null || var1 == null) {
         return true;
      } else {
         return Configs.Print.PLACE_IN_AIR.getBooleanValue()
               && !var1.requiresSupport()
               && !(var1 instanceof ClickAction)
               && !BlockUtils.isReplaceable(this.level.getBlockState(this.ctx.blockPos))
            ? true
            : var1.getValidSide(this.level, this.ctx.blockPos) == null;
      }
   }

   private boolean canPlaceItemNow(Item var1) {
      long var2 = this.level.getGameTime();
      if (var2 < this.nextPlacementItemTick) {
         return false;
      } else if (this.activePlacementItem != null && this.activePlacementItem != var1) {
         if (this.hasPendingPlacement(this.activePlacementItem)
            && var2 - this.lastActivePlacementTick <= Math.max((long)Configs.Print.ITEM_SWITCH_INTERVAL.getIntegerValue() * 5L, 1L)) {
            return false;
         } else {
            this.activePlacementItem = null;
            int var4 = Configs.Print.ITEM_SWITCH_INTERVAL.getIntegerValue();
            this.nextPlacementItemTick = var2 + (long)var4;
            return var4 == 0;
         }
      } else {
         return true;
      }
   }

   private boolean hasPendingPlacement(Item var1) {
      WorldSchematic var2 = SchematicWorldHandler.getSchematicWorld();
      PrinterBox var3 = this.boxRef == null ? null : this.boxRef.get();
      if (var2 != null && var3 != null) {
         int var4 = System.identityHashCode(var3);
         long var5 = this.level.getGameTime();
         long var7 = SchematicStateCache.INSTANCE.getRevision();
         if (this.memoScanItem == var1 && this.memoScanBoxId == var4 && this.memoScanRevision == var7 && var5 - this.memoScanTick < 10L) {
            return this.memoScanResult;
         } else {
            boolean var9 = false;

            for (BlockPos var11 : SchematicStateCache.INSTANCE.getPendingPositions(var1)) {
               if (var3.contains(var11) && PlayerUtils.canInteracted(var11)) {
                  BlockState var12 = LitematicaUtils.getSchematicBlockState(var11);
                  if (var12 != null
                     && var12.getBlock().asItem() == var1
                     && !BlockStateUtils.statesEqualIgnoreProperties(this.level.getBlockState(var11), var12)) {
                     var9 = true;
                     break;
                  }
               }
            }

            if (!var9) {
               for (BlockPos var14 : var3) {
                  if (PlayerUtils.canInteracted(var14) && LitematicaUtils.isSchematicBlock(var14)) {
                     BlockState var15 = LitematicaUtils.getSchematicBlockState(var14);
                     if (var15 != null
                        && var15.getBlock().asItem() == var1
                        && !BlockStateUtils.statesEqualIgnoreProperties(this.level.getBlockState(var14), var15)) {
                        var9 = true;
                        break;
                     }
                  }
               }
            }

            this.memoScanItem = var1;
            this.memoScanBoxId = var4;
            this.memoScanRevision = var7;
            this.memoScanTick = var5;
            this.memoScanResult = var9;
            return var9;
         }
      } else {
         return false;
      }
   }

   private static boolean isFreeHandClick(Action var0, Item[] var1) {
      if (!(var0 instanceof ClickAction)) {
         return false;
      } else if (var1 == null) {
         return true;
      } else {
         for (Item var5 : var1) {
            if (var5 != null && var5 != Items.AIR) {
               return false;
            }
         }

         return true;
      }
   }

   private Set<Item> collectMissingMaterials() {
      PrinterBox var1 = this.boxRef == null ? null : this.boxRef.get();
      if (var1 == null) {
         return new HashSet<>();
      } else if (InventoryUtils.hasRecentlyOpenedShulker(this.player)) {
         return new HashSet<>();
      } else {
         long var2 = getTickBudgetDeadlineNanos();
         HashSet var4 = new HashSet();
         int var5 = 0;

         for (BlockPos var7 : var1) {
            var5++;
            if (var5 > 20000 || var2 > 0L && var5 % 256 == 0 && System.nanoTime() >= var2) {
               break;
            }

            if (PlayerUtils.canInteracted(var7)
               && LitematicaUtils.isSchematicBlock(var7)
               && (this.getSelectionType() == null || PlayerUtils.isPositionInSelectionRange(this.player, var7, this.getSelectionType()))) {
               Item[] var8 = this.getRequiredItemsFor(var7);
               if (var8 != null) {
                  for (Item var12 : var8) {
                     if (var12 != null && var12 != Items.AIR) {
                        var4.add(var12);
                     }
                  }
               }
            }
         }

         HashSet var13 = new HashSet();

         for (Item var15 : (java.util.Collection<Item>)var4) {
            if (InventoryUtils.countAvailableIncludingShulkers(this.player, var15) == 0) {
               var13.add(var15);
            }
         }

         return var13;
      }
   }

   @Nullable
   private Item[] getRequiredItemsFor(BlockPos var1) {
      WorldSchematic var2 = SchematicWorldHandler.getSchematicWorld();
      if (var2 == null) {
         return null;
      } else {
         SchematicBlockContext var3 = new SchematicBlockContext(client, this.level, var2, var1);
         if (PrintHandler.SkipListCache.isSkipped(var3.requiredState)) {
            return null;
         } else if (Configs.Print.PRINT_SKIP_SHULKER.getBooleanValue() && var3.requiredState.getBlock() instanceof ShulkerBoxBlock) {
            return null;
         } else {
            BlockState var4 = var3.requiredState;
            if (!var4.isAir() && !(var4.getBlock() instanceof LiquidBlock)) {
               BlockMatchResult var5 = BlockMatchResult.compare(var3);
               return var5 != BlockMatchResult.MISSING && var5 != BlockMatchResult.WRONG_BLOCK ? null : new Item[]{var4.getBlock().asItem()};
            } else {
               return null;
            }
         }
      }
   }

   private void requestCloudStoreRefill(Item[] var1) {
      if (Configs.Special.PRINT_CLOUD_STORE_REFILL.getBooleanValue() && !CloudStoreUtils.isRefillInCooldown()) {
         Set var2 = this.collectMissingMaterials();
         if (var1 != null) {
            for (Item var6 : var1) {
               if (var6 != null
                  && var6 != Items.AIR
                  && InventoryUtils.countAvailableIncludingShulkers(this.player, var6) == 0
                  && !InventoryUtils.hasRecentlyOpenedShulker(this.player)) {
                  var2.add(var6);
               }
            }
         }

         if (!var2.isEmpty()) {
            CloudStoreUtils.tryRequestRefillMany(this.player, var2, Configs.Special.PRINT_CLOUD_STORE_REFILL_AMOUNT.getIntegerValue());
         }
      }
   }

   @Generated
   public boolean isPistonNeedFix() {
      return this.pistonNeedFix;
   }

   @Generated
   public void setPistonNeedFix(boolean var1) {
      this.pistonNeedFix = var1;
   }

   @Generated
   public boolean isPrinterMemorySync() {
      return this.printerMemorySync;
   }

   @Generated
   public void setPrinterMemorySync(boolean var1) {
      this.printerMemorySync = var1;
   }

   private static enum ExecuteOutcome {
      PLACED,
      FAILED,
      DEFERRED;
   }

   private static final class SkipListCache {
      private static List<String> source = List.of();
      private static boolean enabled;
      private static List<String> patterns = List.of();
      private static final Map<BlockState, Boolean> matchCache = new HashMap<>();
      private static int matchModeRevision = -1;

      static boolean isSkipped(BlockState var0) {
         boolean var1 = Configs.Print.PRINT_SKIP.getBooleanValue();
         List var2 = Configs.Print.PRINT_SKIP_LIST.getStrings();
         int var3 = PinYinSearchUtils.getMatchModeRevision();
         if (var1 != enabled || var3 != matchModeRevision || var2.size() != source.size() || !var2.equals(source)) {
            enabled = var1;
            matchModeRevision = var3;
            source = List.copyOf(var2);
            patterns = List.copyOf(var2);
            matchCache.clear();
         }

         return !var1 ? false : matchCache.computeIfAbsent(var0, var0x -> {
            for (String var2x : patterns) {
               if (PinYinSearchUtils.matchName(var2x, var0x)) {
                  return true;
               }
            }

            return false;
         });
      }
   }
}
