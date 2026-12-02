package me.aleksilassila.litematica.printer.printer.zxy.inventory;

import java.util.HashSet;
import me.aleksilassila.litematica.printer.I18n;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.mixin.printer.litematica.InventoryUtilsAccessor;
import me.aleksilassila.litematica.printer.utils.BlockUtils;
import me.aleksilassila.litematica.printer.utils.EatUtils;
import me.aleksilassila.litematica.printer.utils.HandRestockShulkerCompat;
import me.aleksilassila.litematica.printer.utils.MessageUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity.AnimationStatus;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;

public class InventoryUtils {
   private static final int AUTOMATED_QUICK_SHULKER_SCREEN_PROTECTION_TIMEOUT_TICKS = 40;
   private static final long QUICK_SHULKER_SEARCH_TIMEOUT_NANOS = 1000000000L;
   private static final long QUICK_SHULKER_OPEN_TIMEOUT_NANOS = 3000000000L;
   private static final int QUICK_SHULKER_FULL_BACKOFF_TICKS = 100;
   private static final long QUICK_SHULKER_OPEN_RETRY_INTERVAL_NANOS = 500000000L;
   private static final int QUICK_SHULKER_OPEN_MAX_ATTEMPTS = 3;
   private static final int QUICK_SHULKER_OPEN_FAIL_BACKOFF_TICKS = 40;
   private static int shulkerCooldown = 0;
   private static int quickShulkerOpenAttempts;
   private static long quickShulkerNextAttemptNanos;
   private static int quickShulkerOpenFailBackoffTicks;
   private static long quickShulkerSearchDeadlineNanos;
   private static long quickShulkerOpenDeadlineNanos;
   private static int quickShulkerFullBackoffTicks;
   private static int automatedQuickShulkerScreenProtectionTimeout;
   private static boolean automatedQuickShulkerScreenProtection;
   private static boolean automatedQuickShulkerOpened;
   private static boolean preserveAutomatedQuickShulkerScreenOnClose;
   private static Screen protectedScreen;
   private static final Minecraft client = Minecraft.getInstance();
   public static HashSet<Item> lastNeedItemList = new HashSet<>();
   public static boolean isOpenHandler = false;
   static int shulkerBoxSlot = -1;
   private static int quickShulkerEmptySlots;
   private static boolean quickShulkerHasNonShulkerItem;

   public static boolean isInventory(Level var0, BlockPos var1) {
      return fi.dy.masa.malilib.util.InventoryUtils.getInventory(var0, var1) != null;
   }

   public static boolean canOpenInv(BlockPos var0) {
      if (client.level != null) {
         BlockState var1 = client.level.getBlockState(var0);
         BlockEntity var2 = client.level.getBlockEntity(var0);
         boolean var3 = isInventory(client.level, var0);

         try {
            if (var3 && var1.getMenuProvider(client.level, var0) == null) {
               return false;
            } else {
               if (var2 instanceof ShulkerBoxBlockEntity var4
                  && !client.level
                     .noCollision(
                        Shulker.getProgressDeltaAabb(1.0F, (Direction)var1.getValue(BlockStateProperties.FACING), 0.0F, 0.5F, Vec3.atBottomCenterOf(var0))
                           .move(var0)
                           .deflate(1.0E-6)
                     )
                  && var4.getAnimationStatus() == AnimationStatus.CLOSED) {
                  return false;
               }

               return var3;
            }
         } catch (Exception var5) {
            return false;
         }
      } else {
         return false;
      }
   }

   public static void addQuickShulkerDemand(Item var0) {
      if (lastNeedItemList.isEmpty() && Configs.Core.QUICK_SHULKER.getBooleanValue()) {
         quickShulkerSearchDeadlineNanos = System.nanoTime() + 1000000000L;
      }

      lastNeedItemList.add(var0);
   }

   public static boolean shouldSuppressContainerScreen() {
      LocalPlayer var0 = client.player;
      return automatedQuickShulkerScreenProtection && var0 != null && isOpenHandler
         ? automatedQuickShulkerScreenProtectionTimeout > 0 || !var0.containerMenu.equals(var0.inventoryMenu)
         : false;
   }

   public static void beginAutomatedQuickShulkerScreenProtection() {
      automatedQuickShulkerScreenProtection = true;
      automatedQuickShulkerOpened = false;
      automatedQuickShulkerScreenProtectionTimeout = 40;
      preserveAutomatedQuickShulkerScreenOnClose = false;
      protectedScreen = client.gui.screen();
   }

   public static boolean shouldPreserveAutomatedQuickShulkerScreenOnClose(Screen var0) {
      if (automatedQuickShulkerScreenProtection && preserveAutomatedQuickShulkerScreenOnClose && var0 == null) {
         preserveAutomatedQuickShulkerScreenOnClose = false;
         automatedQuickShulkerScreenProtection = false;
         automatedQuickShulkerScreenProtectionTimeout = 0;
         protectedScreen = null;
         return true;
      } else {
         return false;
      }
   }

   public static void closeAutomatedQuickShulkerContainer(LocalPlayer var0) {
      if (!automatedQuickShulkerOpened) {
         clearAutomatedQuickShulkerScreenProtection();
      } else if (!automatedQuickShulkerScreenProtection) {
         var0.closeContainer();
         automatedQuickShulkerOpened = false;
      } else {
         preserveAutomatedQuickShulkerScreenOnClose = protectedScreen != null;
         var0.closeContainer();
         automatedQuickShulkerScreenProtection = false;
         automatedQuickShulkerOpened = false;
         automatedQuickShulkerScreenProtectionTimeout = 0;
         preserveAutomatedQuickShulkerScreenOnClose = false;
         protectedScreen = null;
      }
   }

   public static void clearAutomatedQuickShulkerScreenProtection() {
      automatedQuickShulkerScreenProtection = false;
      automatedQuickShulkerOpened = false;
      automatedQuickShulkerScreenProtectionTimeout = 0;
      preserveAutomatedQuickShulkerScreenOnClose = false;
      protectedScreen = null;
   }

   public static boolean switchItem() {
      if (quickShulkerFullBackoffTicks <= 0 && quickShulkerOpenFailBackoffTicks <= 0) {
         if (!lastNeedItemList.isEmpty() && !isOpenHandler) {
            LocalPlayer var0 = client.player;
            if (!var0.containerMenu.equals(var0.inventoryMenu)) {
               return false;
            }

            if (Configs.Core.QUICK_SHULKER.getBooleanValue() && openShulker(lastNeedItemList)) {
               return true;
            }
         }

         return false;
      } else {
         return false;
      }
   }

   public static void switchInv() {
      LocalPlayer var0 = Minecraft.getInstance().player;
      AbstractContainerMenu var1 = var0.containerMenu;
      if (!var1.equals(var0.inventoryMenu)) {
         NonNullList var2 = var1.slots;
         int var3 = Configs.Core.QUICK_SHULKER_MAX_STACKS.getIntegerValue();
         int var4 = quickShulkerEmptySlots > 0 ? Math.min(var3, quickShulkerEmptySlots) : (quickShulkerHasNonShulkerItem ? 1 : 0);
         if (var4 == 0) {
            MessageUtils.setOverlayMessage(I18n.INVENTORY_BACKPACK_FULL.getName());
            quickShulkerFullBackoffTicks = 100;
            finishQuickShulkerTransfer(var0);
         } else {
            int var5 = 0;

            for (Item var7 : lastNeedItemList) {
               for (int var8 = 0; var8 < ((Slot)var2.get(0)).container.getContainerSize() && var5 < var4; var8++) {
                  ItemStack var9 = ((Slot)var2.get(var8)).getItem();
                  if (var9.getItem().equals(var7)) {
                     try {
                        if (quickShulkerEmptySlots > 0) {
                           client.gameMode.handleContainerInput(var1.containerId, var8, 0, ContainerInput.QUICK_MOVE, var0);
                           var5++;
                        } else {
                           if (InventoryUtilsAccessor.getPICK_BLOCKABLE_SLOTS().isEmpty()) {
                              break;
                           }

                           int var10 = quickShulkerSwapTargetSlot(var0);
                           if (var10 == -1) {
                              MessageUtils.setOverlayMessage(I18n.INVENTORY_BACKPACK_FULL.getName());
                              quickShulkerFullBackoffTicks = 100;
                              break;
                           }

                           fi.dy.masa.malilib.util.InventoryUtils.swapSlots(var1, var8, var10);
                           me.aleksilassila.litematica.printer.utils.InventoryUtils.setSelectedSlot(var0.getInventory(), var10);
                           var5++;
                        }
                     } catch (Exception var11) {
                        System.out.println("切换物品异常");
                     }
                  }
               }
            }

            finishQuickShulkerTransfer(var0);
         }
      }
   }

   private static int quickShulkerSwapTargetSlot(LocalPlayer var0) {
      Inventory var1 = var0.getInventory();
      int var2 = me.aleksilassila.litematica.printer.utils.InventoryUtils.getSelectedSlot(var1);
      if (isQuickShulkerSwapCandidate(var1, var2)) {
         return var2;
      } else {
         for (int var3 = 0; var3 < 9; var3++) {
            if (var3 != var2 && isQuickShulkerSwapCandidate(var1, var3)) {
               return var3;
            }
         }

         return -1;
      }
   }

   private static boolean isQuickShulkerSwapCandidate(Inventory var0, int var1) {
      if (var1 >= 0 && var1 <= 8) {
         ItemStack var2 = var0.getItem(var1);
         return !var2.isEmpty() && !BuiltInRegistries.ITEM.getKey(var2.getItem()).toString().contains("shulker_box");
      } else {
         return false;
      }
   }

   private static void finishQuickShulkerTransfer(LocalPlayer var0) {
      shulkerBoxSlot = -1;
      quickShulkerEmptySlots = 0;
      quickShulkerHasNonShulkerItem = false;
      lastNeedItemList = new HashSet<>();
      quickShulkerSearchDeadlineNanos = 0L;
      quickShulkerOpenDeadlineNanos = 0L;
      quickShulkerOpenAttempts = 0;
      quickShulkerNextAttemptNanos = 0L;
      isOpenHandler = false;
      HandRestockShulkerCompat.onQuickShulkerTransferFinished(var0);
      AbstractContainerMenu var1 = var0.containerMenu;
      if (!var1.equals(var0.inventoryMenu)) {
         closeAutomatedQuickShulkerContainer(var0);
      } else {
         clearAutomatedQuickShulkerScreenProtection();
      }
   }

   private static void snapshotQuickShulkerInventory(Inventory var0) {
      quickShulkerEmptySlots = 0;
      quickShulkerHasNonShulkerItem = false;

      for (int var1 = 0; var1 < Math.min(36, var0.getContainerSize()); var1++) {
         ItemStack var2 = var0.getItem(var1);
         if (var2.isEmpty()) {
            quickShulkerEmptySlots++;
         } else if (!BuiltInRegistries.ITEM.getKey(var2.getItem()).toString().contains("shulker_box")) {
            quickShulkerHasNonShulkerItem = true;
         }
      }
   }

   private static boolean openShulker(HashSet<Item> var0) {
      if (shulkerCooldown > 0) {
         return false;
      } else {
         LocalPlayer var1 = client.player;
         if (var1 == null || client.gameMode == null) {
            return false;
         } else if (!var1.containerMenu.equals(var1.inventoryMenu)) {
            return false;
         } else if (!var1.containerMenu.getCarried().isEmpty()) {
            flushCarriedItem(var1);
            return false;
         } else {
            int var2 = findShulkerSlotContaining(var0);
            if (var2 < 0) {
               return false;
            } else {
               try {
                  quickShulkerOpenAttempts = 1;
                  quickShulkerOpenDeadlineNanos = System.nanoTime() + 3000000000L;
                  return sendOpenShulkerClick(var1, ((Slot)var1.inventoryMenu.slots.get(var2)).getItem(), var2);
               } catch (Exception var4) {
                  return false;
               }
            }
         }
      }
   }

   private static boolean flushCarriedItem(LocalPlayer var0) {
      InventoryMenu var1 = var0.inventoryMenu;
      if (var1.getCarried().isEmpty()) {
         return true;
      } else if (client.gameMode == null) {
         return false;
      } else if (shulkerBoxSlot >= 9 && shulkerBoxSlot < var1.slots.size() && ((Slot)var1.slots.get(shulkerBoxSlot)).getItem().isEmpty()) {
         client.gameMode.handleContainerInput(var1.containerId, shulkerBoxSlot, 0, ContainerInput.PICKUP, var0);
         return true;
      } else {
         for (int var2 = 9; var2 < 45 && var2 < var1.slots.size(); var2++) {
            if (((Slot)var1.slots.get(var2)).getItem().isEmpty()) {
               client.gameMode.handleContainerInput(var1.containerId, var2, 0, ContainerInput.PICKUP, var0);
               return true;
            }
         }

         return false;
      }
   }

   private static int findShulkerSlotContaining(HashSet<Item> var0) {
      LocalPlayer var1 = client.player;
      if (var1 != null && var1.inventoryMenu != null) {
         InventoryMenu var2 = var1.inventoryMenu;

         for (int var3 = 9; var3 < var2.slots.size(); var3++) {
            ItemStack var4 = ((Slot)var2.slots.get(var3)).getItem();
            if (isQuickShulkerOpenTarget(var4)) {
               NonNullList var5 = fi.dy.masa.malilib.util.InventoryUtils.getStoredItems(var4, -1);
               if (var5.stream().anyMatch(var1x -> var0.contains(((ItemStack)var1x).getItem()))) {
                  return var3;
               }
            }
         }

         return -1;
      } else {
         return -1;
      }
   }

   private static boolean isQuickShulkerOpenTarget(ItemStack var0) {
      return !var0.isEmpty() && var0.getCount() == 1 && BuiltInRegistries.ITEM.getKey(var0.getItem()).toString().contains("shulker_box");
   }

   private static boolean sendOpenShulkerClick(LocalPlayer var0, ItemStack var1, int var2) {
      shulkerBoxSlot = var2;
      snapshotQuickShulkerInventory(var0.getInventory());
      BlockUtils.openShulker(var1, var2);
      automatedQuickShulkerOpened = true;
      isOpenHandler = true;
      shulkerCooldown = Configs.Core.QUICK_SHULKER_COOLDOWN.getIntegerValue();
      quickShulkerNextAttemptNanos = System.nanoTime() + 500000000L;
      return true;
   }

   private static void retryQuickShulkerOpenIfNeeded() {
      if (isOpenHandler && quickShulkerOpenDeadlineNanos != 0L && !lastNeedItemList.isEmpty()) {
         if (quickShulkerOpenAttempts < 3 && System.nanoTime() >= quickShulkerNextAttemptNanos) {
            LocalPlayer var0 = client.player;
            if (var0 != null && client.gameMode != null) {
               if (var0.containerMenu.equals(var0.inventoryMenu)) {
                  if (!var0.containerMenu.getCarried().isEmpty()) {
                     flushCarriedItem(var0);
                  } else {
                     int var1 = findShulkerSlotContaining(lastNeedItemList);
                     if (var1 >= 0) {
                        quickShulkerOpenAttempts++;

                        try {
                           sendOpenShulkerClick(var0, ((Slot)var0.inventoryMenu.slots.get(var1)).getItem(), var1);
                        } catch (Exception var3) {
                        }
                     }
                  }
               }
            }
         }
      }
   }

   private static void abandonExpiredQuickShulkerSearch() {
      if (quickShulkerSearchDeadlineNanos != 0L && !isOpenHandler && System.nanoTime() >= quickShulkerSearchDeadlineNanos) {
         LocalPlayer var0 = client.player;
         if (var0 != null) {
            finishQuickShulkerTransfer(var0);
         } else {
            lastNeedItemList = new HashSet<>();
            quickShulkerSearchDeadlineNanos = 0L;
            quickShulkerOpenDeadlineNanos = 0L;
            shulkerBoxSlot = -1;
            quickShulkerEmptySlots = 0;
            quickShulkerHasNonShulkerItem = false;
            isOpenHandler = false;
            clearAutomatedQuickShulkerScreenProtection();
         }
      }
   }

   private static void abandonFailedQuickShulkerOpen() {
      if (isOpenHandler && quickShulkerOpenDeadlineNanos != 0L && System.nanoTime() >= quickShulkerOpenDeadlineNanos) {
         LocalPlayer var0 = client.player;
         if (var0 != null) {
            if (!var0.containerMenu.equals(var0.inventoryMenu)) {
               switchInv();
               return;
            }

            MessageUtils.setOverlayMessage(I18n.INVENTORY_SHULKER_OPEN_FAILED.getName());
            flushCarriedItem(var0);
            quickShulkerOpenFailBackoffTicks = 40;
            finishQuickShulkerTransfer(var0);
         } else {
            lastNeedItemList = new HashSet<>();
            quickShulkerSearchDeadlineNanos = 0L;
            quickShulkerOpenDeadlineNanos = 0L;
            shulkerBoxSlot = -1;
            quickShulkerEmptySlots = 0;
            quickShulkerHasNonShulkerItem = false;
            isOpenHandler = false;
            clearAutomatedQuickShulkerScreenProtection();
         }
      }
   }

   public static void tick() {
      abandonFailedQuickShulkerOpen();
      if (quickShulkerFullBackoffTicks > 0) {
         quickShulkerFullBackoffTicks--;
      }

      if (quickShulkerOpenFailBackoffTicks > 0) {
         quickShulkerOpenFailBackoffTicks--;
      }

      if (!EatUtils.isBusy()) {
         if (client.player != null) {
            HandRestockShulkerCompat.clientTick(client.player);
         }

         retryQuickShulkerOpenIfNeeded();
         abandonExpiredQuickShulkerSearch();
         if (shulkerCooldown > 0) {
            shulkerCooldown--;
         }

         if (automatedQuickShulkerScreenProtectionTimeout > 0 && --automatedQuickShulkerScreenProtectionTimeout == 0) {
            clearAutomatedQuickShulkerScreenProtection();
         }
      }
   }
}
