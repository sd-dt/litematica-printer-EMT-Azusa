package me.aleksilassila.litematica.printer.printer.zxy.utils;

import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.selection.AreaSelection;
import fi.dy.masa.litematica.selection.Box;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.Map.Entry;
import me.aleksilassila.litematica.printer.I18n;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.printer.PrinterBox;
import me.aleksilassila.litematica.printer.printer.zxy.inventory.InventoryUtils;
import me.aleksilassila.litematica.printer.utils.EatUtils;
import me.aleksilassila.litematica.printer.utils.MessageUtils;
import me.aleksilassila.litematica.printer.utils.ModUtils;
import me.aleksilassila.litematica.printer.utils.PinYinSearchUtils;
import me.aleksilassila.litematica.printer.utils.PlayerUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ServerboundContainerSlotStateChangedPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CrafterMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity.AnimationStatus;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.HitResult.Type;

public class ZxyUtils {
   private static final Minecraft client = Minecraft.getInstance();
   public static String syncInventoryId = "syncInventory";
   public static LinkedHashSet<BlockPos> syncPosList = new LinkedHashSet<>();
   public static ArrayList<ItemStack> targetBlockInv;
   public static boolean[] targetDisabledSlots;
   static boolean syncDeferred = false;
   public static int num = 0;
   static BlockPos blockPos = null;
   static final Map<BlockPos, Integer> syncFailCount = new HashMap<>();
   static int syncFailNumTime = 0;
   static int packetBudget = 0;
   static long packetBudgetTick = Long.MIN_VALUE;
   static Set<BlockPos> highlightPosList = new LinkedHashSet<>();
   static Map<ItemStack, Integer> targetItemsCount = new HashMap<>();
   static Map<ItemStack, Integer> playerItemsCount = new HashMap<>();

   private static void getReadyColor() {
      HighlightBlockRenderer.createHighlightBlockList(syncInventoryId, Configs.Special.SYNC_INVENTORY_COLOR);
      highlightPosList = HighlightBlockRenderer.getHighlightBlockPosList(syncInventoryId);
   }

   public static void startOrOffSyncInventory() {
      getReadyColor();
      if (client.hitResult != null && client.hitResult.getType() == Type.BLOCK && syncPosList.isEmpty()) {
         BlockPos var0 = ((BlockHitResult)client.hitResult).getBlockPos();
         BlockState var1 = client.level.getBlockState(var0);
         Block var2 = null;
         if (client.level != null) {
            var2 = client.level.getBlockState(var0).getBlock();
            BlockEntity var3 = client.level.getBlockEntity(var0);
            boolean var4 = InventoryUtils.isInventory(client.level, var0);

            try {
               label73: {
                  label55:
                  if (!var4 || var1.getMenuProvider(client.level, var0) != null) {
                     if (var3 instanceof ShulkerBoxBlockEntity var5
                        && !client.level
                           .noCollision(
                              Shulker.getProgressDeltaAabb(1.0F, (Direction)var1.getValue(ShulkerBoxBlock.FACING), 0.0F, 0.5F, Vec3.atBottomCenterOf(var0))
                                 .move(var0)
                                 .deflate(1.0E-6)
                           )
                        && var5.getAnimationStatus() == AnimationStatus.CLOSED) {
                        break label55;
                     }

                     if (!var4) {
                        MessageUtils.setOverlayMessage(I18n.INVENTORY_SYNC_NOT_CONTAINER.getName());
                        return;
                     }
                     break label73;
                  }

                  MessageUtils.setOverlayMessage(I18n.INVENTORY_SYNC_CONTAINER_CANNOT_OPEN.getName());
               }
            } catch (Exception var6) {
               MessageUtils.setOverlayMessage(I18n.INVENTORY_SYNC_NOT_CONTAINER.getName());
               return;
            }
         }

         String var7 = BuiltInRegistries.BLOCK.getKey(var2).toString();
         syncPosList.addAll(filterBlocksByName(var7));
         if (!syncPosList.isEmpty()) {
            if (client.player == null) {
               return;
            }

            client.player.closeContainer();
            if (!openInv(var0, false)) {
               syncPosList = new LinkedHashSet<>();
               return;
            }

            highlightPosList.addAll(syncPosList);
            ModUtils.closeScreen++;
            num = 1;
            MessageUtils.addMessage(I18n.INVENTORY_SYNC_TEMPLATE_HINT.getName());
         }
      } else if (!syncPosList.isEmpty()) {
         syncPosList.forEach(highlightPosList::remove);
         syncPosList = new LinkedHashSet<>();
         if (client.player != null) {
            client.player.clientSideCloseContainer();
         }

         num = 0;
         MessageUtils.setOverlayMessage(I18n.INVENTORY_SYNC_CANCELLED.getName());
      }
   }

   public static boolean openInv(BlockPos var0, boolean var1) {
      if (client.player != null && !PlayerUtils.canInteracted(var0)) {
         if (!var1) {
            MessageUtils.setOverlayMessage(I18n.INVENTORY_SYNC_TOO_FAR.getName());
         }

         return false;
      } else if (client.gameMode != null) {
         client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND, new BlockHitResult(Vec3.atCenterOf(var0), Direction.DOWN, var0, false));
         return true;
      } else {
         return false;
      }
   }

   public static void itemsCount(Map<ItemStack, Integer> var0, ItemStack var1) {
      Optional var2 = var0.entrySet().stream().filter(var1x -> ItemStack.isSameItemSameComponents((ItemStack)var1x.getKey(), var1)).findFirst();
      if (var2.isPresent()) {
         Integer var3 = (Integer)((Entry)var2.get()).getValue();
         var3 = var3 + var1.getCount();
         var0.put((ItemStack)((Entry)var2.get()).getKey(), var3);
      } else {
         var0.put(var1, var1.getCount());
      }
   }

   public static void syncInv() {
      ensurePacketBudget();
      switch (num) {
         case 1:
            if (!syncDeferred) {
               syncDeferred = true;
               return;
            }

            syncDeferred = false;
            targetBlockInv = new ArrayList<>();
            targetItemsCount = new HashMap<>();
            targetDisabledSlots = null;
            if (client.player != null && !client.player.containerMenu.equals(client.player.inventoryMenu)) {
               if (client.player.containerMenu instanceof CrafterMenu var20 && Configs.Special.SYNC_INVENTORY_CRAFTER.getBooleanValue()) {
                  boolean[] var23 = new boolean[9];

                  for (int var25 = 0; var25 < var23.length; var25++) {
                     var23[var25] = var20.isSlotDisabled(var25);
                  }

                  targetDisabledSlots = var23;
               }

               for (int var21 = 0; var21 < ((Slot)client.player.containerMenu.slots.get(0)).container.getContainerSize(); var21++) {
                  ItemStack var24 = ((Slot)client.player.containerMenu.slots.get(var21)).getItem().copy();
                  itemsCount(targetItemsCount, var24);
                  targetBlockInv.add(var24);
               }

               client.player.closeContainer();
               num = 2;
            } else {
               syncPosList.forEach(highlightPosList::remove);
               syncPosList = new LinkedHashSet<>();
               num = 0;
            }
            break;
         case 2:
            if (client.player == null) {
               return;
            }

            playerItemsCount = new HashMap<>();
            MessageUtils.setOverlayMessage(I18n.INVENTORY_SYNC_REMAINING.getName(syncPosList.size()));
            if (!client.player.containerMenu.equals(client.player.inventoryMenu)) {
               return;
            }

            NonNullList var0 = client.player.inventoryMenu.slots;
            var0.forEach(var0x -> itemsCount(playerItemsCount, ((net.minecraft.world.inventory.Slot)var0x).getItem()));
            if (Configs.Special.SYNC_INVENTORY_CHECK.getBooleanValue()
               && !targetItemsCount.entrySet()
                  .stream()
                  .allMatch(
                     var0x -> playerItemsCount.entrySet()
                           .stream()
                           .anyMatch(var1x -> ItemStack.isSameItemSameComponents(var1x.getKey(), var0x.getKey()) && var0x.getValue() <= var1x.getValue())
                  )) {
               return;
            }

            ArrayList var1 = new ArrayList();
            Iterator var2 = syncPosList.iterator();

            while (var2.hasNext()) {
               BlockPos var26 = (BlockPos)var2.next();
               if (openInv(var26, true)) {
                  syncFailCount.remove(var26);
                  ModUtils.closeScreen++;
                  blockPos = var26;
                  num = 3;
                  break;
               }

               var2.remove();
               if (client.player != null && !PlayerUtils.canInteracted(var26)) {
                  var1.add(var26);
               } else {
                  int var27 = syncFailCount.getOrDefault(var26, 0) + 1;
                  if (var27 >= 5) {
                     syncFailCount.remove(var26);
                     highlightPosList.remove(var26);
                     MessageUtils.setOverlayMessage(I18n.INVENTORY_SYNC_CONTAINER_CANNOT_OPEN.getName());
                  } else {
                     syncFailCount.put(var26, var27);
                     var1.add(var26);
                  }
               }
            }

            syncPosList.addAll(var1);
            if (syncPosList.isEmpty()) {
               num = 0;
               MessageUtils.setOverlayMessage(I18n.INVENTORY_SYNC_COMPLETE.getName());
            }
            break;
         case 3:
            if (!syncDeferred) {
               syncDeferred = true;
               return;
            }

            syncDeferred = false;
            AbstractContainerMenu var3 = client.player.containerMenu;
            if (var3.equals(client.player.inventoryMenu)) {
               return;
            }

            int var4;
            CrafterMenu var5;
            label224: {
               var4 = Math.min(targetBlockInv.size(), ((Slot)var3.slots.get(0)).container.getContainerSize());
               if (var3 instanceof CrafterMenu var6 && targetDisabledSlots != null) {
                  var5 = var6;
                  break label224;
               }

               var5 = null;
            }

            CrafterMenu var28 = var5;
            if (var5 != null && packetBudget <= 0) {
               deferRestOfPass();
               return;
            }

            if (var5 != null) {
               for (int var7 = 0; var7 < 9; var7++) {
                  boolean var8 = targetDisabledSlots[var7];
                  if (!var8 && var28.isSlotDisabled(var7)) {
                     setCrafterSlotState(var28, var7, true);
                  } else if (var8 && !var28.isSlotDisabled(var7) && !((Slot)var3.slots.get(var7)).getItem().isEmpty()) {
                     syncClick(var3.containerId, var7, 1, ContainerInput.THROW);
                  }
               }

               for (int var29 = 0; var29 < 9; var29++) {
                  if (targetDisabledSlots[var29] && !var28.isSlotDisabled(var29)) {
                     setCrafterSlotState(var28, var29, false);
                  }
               }
            }

            int var30 = 0;

            for (int var31 = 0; var31 < var4; var31++) {
               if (packetBudget <= 0) {
                  deferRestOfPass();
                  return;
               }

               ItemStack var9 = ((Slot)var3.slots.get(var31)).getItem();
               ItemStack var10 = targetBlockInv.get(var31).copy();
               int var11 = var9.getCount();
               int var12 = var10.getCount();
               boolean var13 = ItemStack.isSameItemSameComponents(var9, var10.copy()) && !var9.isEmpty();
               if (!ItemStack.isSameItemSameComponents(var9, var10) || var11 != var12) {
                  if (var13) {
                     while (var11 > var12) {
                        if (packetBudget <= 0) {
                           deferRestOfPass();
                           return;
                        }

                        syncClick(var3.containerId, var31, 0, ContainerInput.THROW);
                        var11--;
                     }
                  } else {
                     if (packetBudget <= 0) {
                        deferRestOfPass();
                        return;
                     }

                     syncClick(var3.containerId, var31, 1, ContainerInput.THROW);
                     var30++;
                  }

                  boolean var14 = false;

                  for (int var15 = var4; var15 < var3.slots.size(); var15++) {
                     ItemStack var16 = ((Slot)var3.slots.get(var15)).getItem();
                     ItemStack var17 = ((Slot)var3.slots.get(var31)).getItem();
                     var11 = var17.getCount();
                     boolean var18 = var14 = ItemStack.isSameItemSameComponents(var10, var16);
                     if (var18 && !var16.isEmpty()) {
                        if (packetBudget <= 0) {
                           deferRestOfPass();
                           return;
                        }

                        int var19 = var16.getCount();
                        syncClick(var3.containerId, var15, 0, ContainerInput.PICKUP);

                        while (var11 < var12 && var19 > 0) {
                           syncClick(var3.containerId, var31, 1, ContainerInput.PICKUP);
                           var11++;
                           var19--;
                        }

                        syncClick(var3.containerId, var15, 0, ContainerInput.PICKUP);
                     }

                     if (var11 != var12) {
                        var30++;
                     }
                  }

                  if (!var14) {
                     var30++;
                  }
               }
            }

            if (blockPos != null) {
               if (var30 == 0) {
                  syncPosList.remove(blockPos);
                  highlightPosList.remove(blockPos);
                  syncFailCount.remove(blockPos);
               } else {
                  int var32 = syncFailCount.getOrDefault(blockPos, 0) + 1;
                  if (var32 >= 5) {
                     syncFailCount.remove(blockPos);
                     syncPosList.remove(blockPos);
                     highlightPosList.remove(blockPos);
                     MessageUtils.setOverlayMessage(I18n.INVENTORY_SYNC_CONTAINER_CANNOT_OPEN.getName());
                  } else {
                     syncFailCount.put(blockPos, var32);
                     syncPosList.remove(blockPos);
                     syncPosList.add(blockPos);
                  }
               }

               blockPos = null;
            }

            syncFailNumTime = 0;
            client.player.closeContainer();
            num = 2;
      }
   }

   private static void setCrafterSlotState(CrafterMenu var0, int var1, boolean var2) {
      if (client.player != null) {
         var0.setSlotState(var1, var2);
         client.player.connection.send(new ServerboundContainerSlotStateChangedPacket(var1, var0.containerId, var2));
      }
   }

   private static void ensurePacketBudget() {
      long var0 = client.level == null ? 0L : client.level.getGameTime();
      if (var0 != packetBudgetTick) {
         packetBudgetTick = var0;
         packetBudget = Math.max(1, Configs.Special.SYNC_PACKET_LIMIT.getIntegerValue());
      }
   }

   private static void syncClick(int var0, int var1, int var2, ContainerInput var3) {
      client.gameMode.handleContainerInput(var0, var1, var2, var3, client.player);
      packetBudget--;
   }

   private static void deferRestOfPass() {
      syncDeferred = true;
      syncFailNumTime = 0;
   }

   public static void tick() {
      if (!EatUtils.isBusy()) {
         if (syncDeferred) {
            if (num != 1 && num != 3) {
               syncDeferred = false;
            } else {
               syncInv();
            }
         }

         if (num == 2) {
            syncInv();
         }

         if (num == 3) {
            syncFailNumTime++;
            if (syncFailNumTime >= 40) {
               syncFailNumTime = 0;
               if (client.player != null) {
                  client.player.closeContainer();
               }

               if (blockPos != null) {
                  int var0 = syncFailCount.getOrDefault(blockPos, 0) + 1;
                  if (var0 >= 5) {
                     syncFailCount.remove(blockPos);
                     syncPosList.remove(blockPos);
                     highlightPosList.remove(blockPos);
                     MessageUtils.setOverlayMessage(I18n.INVENTORY_SYNC_CONTAINER_CANNOT_OPEN.getName());
                  } else {
                     syncFailCount.put(blockPos, var0);
                     syncPosList.remove(blockPos);
                     syncPosList.add(blockPos);
                  }

                  blockPos = null;
               }

               num = 2;
            }
         }

         if (num == 0 && !InventoryUtils.isOpenHandler && ModUtils.closeScreen > 0) {
            ModUtils.closeScreen--;
         }
      }
   }

   public static void switchPlayerInvToHotbarAir(int var0) {
      if (client.player != null) {
         LocalPlayer var1 = client.player;
         AbstractContainerMenu var2 = var1.containerMenu;
         NonNullList var3 = var2.slots;

         for (int var4 = var2.equals(var1.inventoryMenu) ? 9 : 0; var4 < var3.size(); var4++) {
            if (((Slot)var3.get(var4)).getItem().isEmpty() && ((Slot)var3.get(var4)).container instanceof Inventory) {
               fi.dy.masa.malilib.util.InventoryUtils.swapSlots(var2, var4, var0);
               return;
            }
         }
      }
   }

   public static Collection<BlockPos> filterBlocksByName(String var0) {
      LinkedHashSet var1 = new LinkedHashSet();
      if (client.level == null) {
         return var1;
      } else {
         AreaSelection var2 = DataManager.getSelectionManager().getCurrentSelection();
         if (var2 == null) {
            return var1;
         } else {
            for (Box var4 : var2.getAllSubRegionBoxes()) {
               if (var4.getPos1() != null && var4.getPos2() != null) {
                  PrinterBox var5 = new PrinterBox(var4.getPos1(), var4.getPos2());

                  for (int var6 = var5.minX >> 4; var6 <= var5.maxX >> 4; var6++) {
                     for (int var7 = var5.minZ >> 4; var7 <= var5.maxZ >> 4; var7++) {
                        LevelChunk var8 = (LevelChunk)client.level.getChunk(var6, var7, ChunkStatus.FULL, false);
                        if (var8 != null) {
                           for (BlockPos var10 : var8.getBlockEntities().keySet()) {
                              if (var5.contains(var10)) {
                                 BlockState var11 = var8.getBlockState(var10);
                                 if (PinYinSearchUtils.matchName(var0, var11)
                                    && (!(var11.getBlock() instanceof ChestBlock) || var11.getValue(ChestBlock.TYPE) != ChestType.RIGHT)) {
                                    var1.add(var10);
                                 }
                              }
                           }
                        }
                     }
                  }
               }
            }

            return var1;
         }
      }
   }
}
