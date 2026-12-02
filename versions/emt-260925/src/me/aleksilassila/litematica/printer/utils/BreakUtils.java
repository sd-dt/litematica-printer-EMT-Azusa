package me.aleksilassila.litematica.printer.utils;

import fi.dy.masa.malilib.config.IConfigOptionListEntry;
import fi.dy.masa.malilib.util.restrictions.UsageRestriction.ListType;
import fi.dy.masa.tweakeroo.config.Configs.Lists;
import fi.dy.masa.tweakeroo.tweaks.PlacementTweaks;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.Map.Entry;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.enums.ExcavateListMode;
import me.aleksilassila.litematica.printer.enums.FluidAvoidStrategyType;
import me.aleksilassila.litematica.printer.mixin_extension.BlockBreakResult;
import me.aleksilassila.litematica.printer.mixin_extension.MultiPlayerGameModeExtension;
import me.aleksilassila.litematica.printer.printer.SchematicBlockContext;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DragonEggBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.HitResult.Type;
import org.jetbrains.annotations.Nullable;

@Environment(EnvType.CLIENT)
public class BreakUtils {
   public static final Minecraft client = Minecraft.getInstance();
   public static final BreakUtils INSTANCE = new BreakUtils();
   private final Queue<BlockPos> breakQueue = new LinkedList<>();
   private final Set<Long> forcedBreaks = new HashSet<>();
   private boolean instantMineSuppressed;
   private final Set<BlockPos> queuedBreaks = new HashSet<>();
   private final Map<BlockPos, Long> deferredBreaks = new LinkedHashMap<>();
   private static final int DEFERRED_BREAK_MAX_WAIT_TICKS = 60;
   private final Map<BlockPos, Integer> recentlyBroken = new HashMap<>();
   private final Map<BlockPos, Integer> pendingBroken = new HashMap<>();
   private BlockPos breakPos;
   private boolean forceDelayedDestroy;
   private int externalDestroyLockTicks;
   private static final Set<Block> fluidAvoidBlocks = Collections.newSetFromMap(new IdentityHashMap<>());
   private static List<String> fluidListSnapshot = List.of();
   private static FluidAvoidStrategyType fluidStrategySnapshot;
   private static boolean fluidMatcherInitialized;
   private static int fluidMatchModeRevision = -1;
   private static long lastPlayerMineGameTime = -1L;

   private BreakUtils() {
   }

   public static boolean canBreakBlock(BlockPos var0) {
      ClientLevel var1 = LitematicaUtils.client.level;
      LocalPlayer var2 = LitematicaUtils.client.player;
      if (var1 != null && var2 != null && LitematicaUtils.client.gameMode != null) {
         BlockState var3 = var1.getBlockState(var0);
         if (Configs.Mine.BREAK_CHECK_HARDNESS.getBooleanValue() && var3.getBlock().defaultDestroyTime() < 0.0F) {
            return false;
         } else if (Configs.Mine.BREAK_AVOID_FLUID.getBooleanValue() && isFluidProtected(var0, var1)) {
            return false;
         } else {
            return Configs.Mine.BREAK_AVOID_SUPPORT.getBooleanValue() && isSupportProtected(var0, var1)
               ? false
               : !var3.isAir()
                  && !var3.is(Blocks.AIR)
                  && !var3.is(Blocks.CAVE_AIR)
                  && !var3.is(Blocks.VOID_AIR)
                  && !(var3.getBlock() instanceof LiquidBlock)
                  && !var2.blockActionRestricted(LitematicaUtils.client.level, var0, LitematicaUtils.client.gameMode.getPlayerMode());
         }
      } else {
         return false;
      }
   }

   private static void ensureFluidAvoidMatcher() {
      List var0 = List.copyOf(Configs.Mine.BREAK_FLUID_LIST.getStrings());
      FluidAvoidStrategyType var1 = (FluidAvoidStrategyType)Configs.Mine.BREAK_FLUID_STRATEGY.getOptionListValue();
      int var2 = PinYinSearchUtils.getMatchModeRevision();
      if (fluidMatcherInitialized && var2 == fluidMatchModeRevision && fluidListSnapshot.equals(var0)) {
         fluidStrategySnapshot = var1;
      } else {
         fluidAvoidBlocks.clear();

         for (Block var4 : BuiltInRegistries.BLOCK) {
            BlockState var5 = var4.defaultBlockState();
            boolean var6 = var0.stream().anyMatch(var1x -> PinYinSearchUtils.matchBlockName((String)var1x, var5));
            Item var7 = var4.asItem();
            if (!var6 && var7 != Items.AIR) {
               var6 = var0.stream().anyMatch(var1x -> PinYinSearchUtils.matchItemName((String)var1x, new ItemStack(var7)));
            }

            if (var6) {
               fluidAvoidBlocks.add(var4);
            }
         }

         fluidListSnapshot = var0;
         fluidStrategySnapshot = var1;
         fluidMatchModeRevision = var2;
         fluidMatcherInitialized = true;
      }
   }

   private static boolean isConfiguredFluid(BlockState var0) {
      if (var0 == null) {
         return false;
      } else {
         return fluidAvoidBlocks.contains(var0.getBlock())
            ? true
            : !var0.getFluidState().isEmpty() && fluidAvoidBlocks.contains(var0.getFluidState().createLegacyBlock().getBlock());
      }
   }

   private static boolean isGravityBlock(BlockState var0) {
      if (var0 != null && !var0.isAir()) {
         Block var1 = var0.getBlock();
         return var1 instanceof FallingBlock || var1 instanceof AnvilBlock || var1 instanceof DragonEggBlock;
      } else {
         return false;
      }
   }

   private static int avoidScanRadius() {
      int var0 = Configs.Core.CHECK_PLAYER_INTERACTION_RANGE.getBooleanValue() ? (int)PlayerUtils.getInteractionRange(5.0) : ConfigUtils.getWorkRange();
      return var0 + 2;
   }

   private static boolean isFluidProtected(BlockPos var0, ClientLevel var1) {
      LocalPlayer var2 = LitematicaUtils.client.player;
      if (var2 == null) {
         return false;
      } else {
         ensureFluidAvoidMatcher();
         return !isConfiguredFluid(var1.getBlockState(var0.relative(Direction.UP)))
               && !isConfiguredFluid(var1.getBlockState(var0.relative(Direction.EAST)))
               && !isConfiguredFluid(var1.getBlockState(var0.relative(Direction.WEST)))
               && !isConfiguredFluid(var1.getBlockState(var0.relative(Direction.NORTH)))
               && !isConfiguredFluid(var1.getBlockState(var0.relative(Direction.SOUTH)))
            ? fluidStrategySnapshot == FluidAvoidStrategyType.SIX_FACES && isConfiguredFluid(var1.getBlockState(var0.relative(Direction.DOWN)))
            : true;
      }
   }

   private static boolean isSupportProtected(BlockPos var0, ClientLevel var1) {
      return isGravityBlock(var1.getBlockState(var0.relative(Direction.UP)));
   }

   public static boolean breakRestriction(BlockState var0) {
      return breakRestriction(LitematicaUtils.client.level, null, var0);
   }

   public static boolean breakRestriction(@Nullable ClientLevel var0, @Nullable BlockPos var1, BlockState var2) {
      if (Configs.Mine.BREAK_LIMITER.getOptionListValue().equals(ExcavateListMode.TWEAKEROO)) {
         if (!ModUtils.isTweakerooLoaded()) {
            return false;
         } else {
            ListType var4 = PlacementTweaks.BLOCK_TYPE_BREAK_RESTRICTION.getListType();
            if (var4 == ListType.BLACKLIST) {
               return Lists.BLOCK_TYPE_BREAK_RESTRICTION_BLACKLIST.getStrings().stream().noneMatch(var3x -> matchesRule(var3x, var0, var1, var2));
            } else {
               return var4 == ListType.WHITELIST
                  ? Lists.BLOCK_TYPE_BREAK_RESTRICTION_WHITELIST.getStrings().stream().anyMatch(var3x -> matchesRule(var3x, var0, var1, var2))
                  : true;
            }
         }
      } else {
         IConfigOptionListEntry var3 = Configs.Mine.BREAK_LIMIT.getOptionListValue();
         if (var3 == ListType.BLACKLIST) {
            return Configs.Mine.BREAK_BLACKLIST.getStrings().stream().noneMatch(var3x -> matchesRule(var3x, var0, var1, var2));
         } else {
            return var3 == ListType.WHITELIST
               ? Configs.Mine.BREAK_WHITELIST.getStrings().stream().anyMatch(var3x -> matchesRule(var3x, var0, var1, var2))
               : true;
         }
      }
   }

   public static boolean matchesRule(String var0, @Nullable ClientLevel var1, @Nullable BlockPos var2, BlockState var3) {
      BlockNbtRule var4 = BlockNbtRule.parse(var0);
      return PinYinSearchUtils.matchBlockName(var4.blockMatcher(), var3) && var4.matchesState(var3);
   }

   public static boolean autoSwitchToolIfEnabled(@Nullable BlockPos var0, @Nullable BlockState var1) {
      if (!Configs.Core.AUTO_TOOL_SWITCH.getBooleanValue()) {
         return false;
      } else {
         BlockPos var2 = INSTANCE.breakPos;
         return var2 != null && !var2.equals(var0) ? false : trySwitchToEffectiveTool(var0, var1);
      }
   }

   public static boolean trySwitchToEffectiveTool(BlockPos var0, BlockState var1) {
      if (var0 != null && var1 != null && !var1.isAir() && !(var1.getBlock() instanceof LiquidBlock)) {
         LocalPlayer var2 = client.player;
         if (!Configs.Core.AUTO_TOOL_SWITCH.getBooleanValue()) {
            boolean var4 = ModUtils.isTweakerooLoaded() && ModUtils.isToolSwitchEnabled();
            if (var2 != null
               && var4
               && ToolSelectionUtils.prefersSilkTouchForDrops(var1)
               && (!isToolAllowedByDurabilityProtection(var2.getMainHandItem()) || !ToolSelectionUtils.hasSilkTouch(var2.getMainHandItem()))
               && InventoryUtils.hasUsableSilkTouchTool(var2)) {
               return InventoryUtils.switchToBestTool(var2, var1);
            } else if (var4) {
               ModUtils.trySwitchToEffectiveTool(var0);
               return protectCurrentToolBeforeBreak(var1);
            } else {
               return false;
            }
         } else if (var2 == null) {
            return false;
         } else {
            boolean var3 = InventoryUtils.switchToBestTool(var2, var1);
            if (!var3) {
               InventoryUtils.requestToolFromShulker(var1);
            }

            return var3 || protectCurrentToolBeforeBreak(var1);
         }
      } else {
         return false;
      }
   }

   public static boolean isToolAllowedByDurabilityProtection(ItemStack var0) {
      return !ModUtils.isToolTooDamagedForBreaking(var0);
   }

   public static boolean isRecoveryToolReadyForBreak(BlockState var0) {
      LocalPlayer var1 = client.player;
      if (var1 != null && !var1.getAbilities().instabuild && ToolSelectionUtils.prefersSilkTouchForDrops(var0)) {
         boolean var2 = Configs.Core.AUTO_TOOL_SWITCH.getBooleanValue() || ModUtils.isTweakerooLoaded() && ModUtils.isToolSwitchEnabled();
         if (!var2) {
            return true;
         } else {
            return isToolAllowedByDurabilityProtection(var1.getMainHandItem()) && ToolSelectionUtils.hasSilkTouch(var1.getMainHandItem())
               ? true
               : !InventoryUtils.hasUsableSilkTouchTool(var1);
         }
      } else {
         return true;
      }
   }

   public static int getCurrentToolSafeBreakBudget() {
      LocalPlayer var0 = client.player;
      return var0 != null && !var0.getAbilities().instabuild ? ModUtils.getSafeBreakBudget(var0.getMainHandItem()) : Integer.MAX_VALUE;
   }

   public static boolean protectCurrentToolBeforeBreak() {
      return protectCurrentToolBeforeBreak(null);
   }

   public static boolean protectCurrentToolBeforeBreak(@Nullable BlockState var0) {
      LocalPlayer var1 = client.player;
      if (var1 == null || var1.getAbilities().instabuild) {
         return true;
      } else if (isToolAllowedByDurabilityProtection(var1.getMainHandItem())) {
         return true;
      } else {
         ModUtils.trySwapCurrentToolIfNearlyBroken();
         if (isToolAllowedByDurabilityProtection(var1.getMainHandItem())) {
            return true;
         } else {
            return var0 != null && InventoryUtils.switchToBestTool(var1, var0) ? isToolAllowedByDurabilityProtection(var1.getMainHandItem()) : false;
         }
      }
   }

   public void addForced(BlockPos var1) {
      if (var1 != null) {
         BlockPos var2 = var1.immutable();
         this.forcedBreaks.add(var2.asLong());
         this.add(var2);
      }
   }

   public boolean isInstantMineSuppressed() {
      return this.instantMineSuppressed;
   }

   private static boolean shouldSuppressInstantMineFor(BlockState var0) {
      LocalPlayer var1 = client.player;
      if (var1 == null || var0 == null) {
         return false;
      } else if (var1.getAbilities().instabuild) {
         return false;
      } else {
         ItemStack var2 = var1.getMainHandItem();
         return var2.isEmpty() || !var2.isCorrectToolForDrops(var0);
      }
   }

   private boolean canBreakQueued(BlockPos var1) {
      return var1 != null && this.forcedBreaks.contains(var1.asLong()) ? canBreakForced(var1) : canBreakBlock(var1);
   }

   private static boolean canBreakForced(BlockPos var0) {
      ClientLevel var1 = LitematicaUtils.client.level;
      LocalPlayer var2 = LitematicaUtils.client.player;
      if (var1 != null && var2 != null && LitematicaUtils.client.gameMode != null) {
         BlockState var3 = var1.getBlockState(var0);
         return !var3.isAir()
            && !var3.is(Blocks.AIR)
            && !var3.is(Blocks.CAVE_AIR)
            && !var3.is(Blocks.VOID_AIR)
            && !(var3.getBlock() instanceof LiquidBlock)
            && !var2.blockActionRestricted(var1, var0, LitematicaUtils.client.gameMode.getPlayerMode());
      } else {
         return false;
      }
   }

   public void add(BlockPos var1) {
      if (var1 != null) {
         BlockPos var2 = var1.immutable();
         if (!var2.equals(this.breakPos) && !this.recentlyBroken.containsKey(var2) && !this.pendingBroken.containsKey(var2) && this.queuedBreaks.add(var2)) {
            this.breakQueue.add(var2);
         }
      }
   }

   public void add(SchematicBlockContext var1) {
      if (var1 != null) {
         this.add(var1.blockPos);
      }
   }

   public void addDeferred(SchematicBlockContext var1) {
      if (var1 != null) {
         this.addDeferred(var1.blockPos);
      }
   }

   public void addDeferred(BlockPos var1) {
      if (var1 != null) {
         BlockPos var2 = var1.immutable();
         if (!var2.equals(this.breakPos)
            && !this.queuedBreaks.contains(var2)
            && !this.recentlyBroken.containsKey(var2)
            && !this.pendingBroken.containsKey(var2)
            && !this.deferredBreaks.containsKey(var2)) {
            this.deferredBreaks.put(var2, client.level == null ? 0L : client.level.getGameTime());
         }
      }
   }

   public void promoteDeferredBreaks(boolean var1) {
      if (!this.deferredBreaks.isEmpty()) {
         if (!ConfigUtils.isPrinterEnable()) {
            this.deferredBreaks.clear();
         } else {
            long var2 = client.level == null ? 0L : client.level.getGameTime();
            Iterator var4 = this.deferredBreaks.entrySet().iterator();

            while (var4.hasNext()) {
               Entry var5 = (Entry)var4.next();
               if (var1 || var2 - (Long)var5.getValue() >= 60L) {
                  var4.remove();
                  this.add((BlockPos)var5.getKey());
               }
            }
         }
      }
   }

   private void tickRecentlyBroken() {
      this.tickBreakMarkerMap(this.recentlyBroken);
      this.tickBreakMarkerMap(this.pendingBroken);
   }

   private void tickBreakMarkerMap(Map<BlockPos, Integer> var1) {
      if (!var1.isEmpty()) {
         Iterator var2 = var1.entrySet().iterator();

         while (var2.hasNext()) {
            Entry var3 = (Entry)var2.next();
            int var4 = (Integer)var3.getValue() - 1;
            if (var4 <= 0) {
               var2.remove();
            } else {
               var3.setValue(var4);
            }
         }
      }
   }

   public void preprocess() {
      this.tickRecentlyBroken();
      if (this.externalDestroyLockTicks > 0) {
         this.externalDestroyLockTicks--;
      }

      if (!ConfigUtils.isPrinterEnable()) {
         if (!this.breakQueue.isEmpty()) {
            this.breakQueue.clear();
            this.queuedBreaks.clear();
         }

         if (!this.deferredBreaks.isEmpty()) {
            this.deferredBreaks.clear();
         }

         if (this.breakPos != null) {
            this.breakPos = null;
         }

         if (!this.recentlyBroken.isEmpty()) {
            this.recentlyBroken.clear();
         }

         if (!this.pendingBroken.isEmpty()) {
            this.pendingBroken.clear();
         }

         this.externalDestroyLockTicks = 0;
         this.forceDelayedDestroy = false;
      }
   }

   public void resetRuntime() {
      this.breakQueue.clear();
      this.queuedBreaks.clear();
      this.deferredBreaks.clear();
      this.recentlyBroken.clear();
      this.pendingBroken.clear();
      this.breakPos = null;
      this.forceDelayedDestroy = false;
      this.externalDestroyLockTicks = 0;
   }

   public boolean isNeedHandle() {
      return !this.breakQueue.isEmpty() || this.breakPos != null;
   }

   private static boolean isStillWrongForPrint(BlockPos var0) {
      ClientLevel var1 = client.level;
      if (var1 == null) {
         return false;
      } else if (!LitematicaUtils.isPositionWithinRange(var0)) {
         return false;
      } else {
         BlockState var2 = LitematicaUtils.getSchematicBlockState(var0);
         return var2 != null && !var2.equals(var1.getBlockState(var0));
      }
   }

   public static boolean isPlayerMining() {
      LocalPlayer var0 = client.player;
      ClientLevel var1 = client.level;
      if (var0 != null && var1 != null && !var0.getAbilities().instabuild && !var0.isSpectator()) {
         boolean var2 = client.options.keyAttack.isDown() && client.hitResult != null && client.hitResult.getType() == Type.BLOCK;
         if (var2) {
            lastPlayerMineGameTime = var1.getGameTime();
         }

         long var3 = var1.getGameTime() - lastPlayerMineGameTime;
         return var3 >= 0L && var3 <= 1L;
      } else {
         return false;
      }
   }

   public void onTick() {
      LocalPlayer var1 = client.player;
      ClientLevel var2 = client.level;
      if (var1 != null && var2 != null && (!Configs.Mine.BREAK_NON_BLOCKING.getBooleanValue() || !isPlayerMining()) && this.externalDestroyLockTicks <= 0) {
         if (this.breakPos != null) {
            boolean var6 = this.forcedBreaks.contains(this.breakPos.asLong());
            if (this.canBreakQueued(this.breakPos) && (var6 || isStillWrongForPrint(this.breakPos))) {
               this.instantMineSuppressed = this.forcedBreaks.contains(this.breakPos.asLong())
                  && shouldSuppressInstantMineFor(var2.getBlockState(this.breakPos));
               BlockBreakResult var7 = this.continueDestroyBlock(this.breakPos, Direction.DOWN);
               this.instantMineSuppressed = false;
               if (var7 == BlockBreakResult.IN_PROGRESS) {
                  return;
               }

               if (var7 == BlockBreakResult.COMPLETED || var7 == BlockBreakResult.COMPLETED_WAIT) {
                  this.markRecentlyBroken(this.breakPos);
                  if (var7 == BlockBreakResult.COMPLETED_WAIT) {
                     this.markPendingBroken(this.breakPos, ConfigUtils.getBreakCooldown());
                  }

                  this.forcedBreaks.remove(this.breakPos.asLong());
               }

               this.breakPos = null;
               this.forceDelayedDestroy = false;
               this.onTick();
               return;
            }

            this.forcedBreaks.remove(this.breakPos.asLong());
            this.breakPos = null;
            this.forceDelayedDestroy = false;
            this.onTick();
            return;
         }

         while (!this.breakQueue.isEmpty()) {
            BlockPos var3 = this.breakQueue.poll();
            this.queuedBreaks.remove(var3);
            if (var3 != null) {
               boolean var4 = this.forcedBreaks.contains(var3.asLong());
               if (PlayerUtils.canInteracted(var3)
                  && this.canBreakQueued(var3)
                  && breakRestriction(var2, var3, var2.getBlockState(var3))
                  && (var4 || isStillWrongForPrint(var3))) {
                  this.instantMineSuppressed = this.forcedBreaks.contains(var3.asLong());
                  BlockBreakResult var5 = this.continueDestroyBlock(var3, Direction.DOWN);
                  this.instantMineSuppressed = false;
                  if (var5 == BlockBreakResult.IN_PROGRESS) {
                     this.breakPos = var3;
                     return;
                  }

                  if (var5 != BlockBreakResult.COMPLETED && var5 != BlockBreakResult.COMPLETED_WAIT) {
                     if (var5 == BlockBreakResult.ABORTED) {
                        this.add(var3);
                        return;
                     }
                  } else {
                     this.markRecentlyBroken(var3);
                     if (var5 == BlockBreakResult.COMPLETED_WAIT) {
                        this.markPendingBroken(var3, ConfigUtils.getBreakCooldown());
                     }

                     this.forcedBreaks.remove(var3.asLong());
                  }
               } else {
                  this.forcedBreaks.remove(var3.asLong());
               }
            }
         }
      }
   }

   public boolean hasActiveDestroyTarget() {
      return this.breakPos != null;
   }

   public boolean isDestroyingPos(@Nullable BlockPos var1) {
      return var1 != null && var1.equals(this.breakPos);
   }

   public void suppressQueuedBreaks(int var1) {
      this.externalDestroyLockTicks = Math.max(this.externalDestroyLockTicks, var1);
   }

   public void markRecentlyBroken(BlockPos var1) {
      if (var1 != null) {
         this.recentlyBroken.put(var1.immutable(), 2);
      }
   }

   public void markPendingBroken(BlockPos var1, int var2) {
      if (var1 != null) {
         this.pendingBroken.put(var1.immutable(), Math.max(var2, 1));
      }
   }

   public void confirmServerBlockUpdate(BlockPos var1) {
      if (var1 != null) {
         this.recentlyBroken.remove(var1);
         this.pendingBroken.remove(var1);
      }
   }

   public void clearPendingBroken(BlockPos var1) {
      if (var1 != null) {
         this.pendingBroken.remove(var1);
      }
   }

   public boolean isRecentlyBroken(BlockPos var1) {
      return var1 != null && (this.recentlyBroken.containsKey(var1) || this.pendingBroken.containsKey(var1));
   }

   public BlockBreakResult continueDestroyBlock(BlockPos var1, Direction var2, boolean var3, boolean var4) {
      MultiPlayerGameModeExtension var5 = (MultiPlayerGameModeExtension)client.gameMode;
      if (var5 != null && var1 != null && var2 != null) {
         BlockBreakResult var6 = var5.litematica_printer$continueDestroyBlock(var3, var1, var2, this.forceDelayedDestroy);
         if (var4 && var6 == BlockBreakResult.IN_PROGRESS) {
            this.breakPos = var1;
         }

         if (var6 != BlockBreakResult.IN_PROGRESS) {
            this.forceDelayedDestroy = false;
         }

         return var6;
      } else {
         return BlockBreakResult.FAILED;
      }
   }

   public BlockBreakResult continueDestroyBlock(BlockPos var1, Direction var2, boolean var3) {
      return this.continueDestroyBlock(var1, var2, var3, true);
   }

   public BlockBreakResult continueDestroyBlock(BlockPos var1, Direction var2) {
      return this.continueDestroyBlock(var1, var2, true);
   }

   public BlockBreakResult continueDestroyBlock(BlockPos var1) {
      return this.continueDestroyBlock(var1, Direction.DOWN);
   }

   public BlockBreakResult continueDestroyBlockForMine(BlockPos var1, Direction var2) {
      return this.continueDestroyBlockForMine(var1, var2, true);
   }

   public BlockBreakResult continueDestroyBlockForMine(BlockPos var1, Direction var2, boolean var3) {
      MultiPlayerGameModeExtension var4 = (MultiPlayerGameModeExtension)client.gameMode;
      return var4 == null ? BlockBreakResult.FAILED : var4.litematica_printer$continueDestroyBlockForMine(var1, var2, var3);
   }

   public BlockBreakResult continueDestroyBlockForMine(BlockPos var1) {
      return this.continueDestroyBlockForMine(var1, Direction.DOWN);
   }

   public boolean isPendingDelayedDestroy(BlockPos var1) {
      MultiPlayerGameModeExtension var2 = (MultiPlayerGameModeExtension)client.gameMode;
      return var2 != null && var2.litematica_printer$isPendingDelayedDestroy(var1);
   }

   public BlockBreakResult continueDestroyBlockWithoutTracking(BlockPos var1, Direction var2) {
      return this.continueDestroyBlock(var1, var2, true, false);
   }

   public BlockBreakResult continueDestroyBlockWithoutTracking(BlockPos var1) {
      return this.continueDestroyBlockWithoutTracking(var1, Direction.DOWN);
   }

   public BlockBreakResult continueDestroyBlockWithoutToolSwitch(BlockPos var1, Direction var2, boolean var3) {
      MultiPlayerGameModeExtension var4 = (MultiPlayerGameModeExtension)client.gameMode;
      if (var4 == null) {
         return BlockBreakResult.FAILED;
      } else {
         BlockBreakResult var5 = var4.litematica_printer$continueDestroyBlock(true, var1, var2, this.forceDelayedDestroy, false);
         if (var3 && var5 == BlockBreakResult.IN_PROGRESS) {
            this.breakPos = var1;
         }

         if (var5 != BlockBreakResult.IN_PROGRESS) {
            this.forceDelayedDestroy = false;
         }

         return var5;
      }
   }

   public BlockBreakResult continueDestroyBlockWithoutToolSwitch(BlockPos var1, Direction var2) {
      return this.continueDestroyBlockWithoutToolSwitch(var1, var2, true);
   }
}
