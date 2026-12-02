package me.aleksilassila.litematica.printer.go;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import me.aleksilassila.litematica.printer.config.Configs;
import me.aleksilassila.litematica.printer.handler.ClientPlayerTickManager;
import me.aleksilassila.litematica.printer.printer.SchematicStateCache;
import me.aleksilassila.litematica.printer.printer.zxy.inventory.InventoryUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.BlockPos.MutableBlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.animal.happyghast.HappyGhast;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

public final class GoManager {
   public static final GoManager INSTANCE = new GoManager();
   private static final ExecutorService CALC_EXECUTOR = Executors.newSingleThreadExecutor(var0 -> {
      Thread var1 = new Thread(var0, "litematica-printer-go-calc");
      var1.setDaemon(true);
      return var1;
   });
   private static final long STUCK_CHECK_INTERVAL_TICKS = 20L;
   private static final double STUCK_MIN_MOVE_SQ = 0.0625;
   private static final int MAX_STUCK_REPATHS = 4;
   private static final int MAX_REPATHS = 60;
   private static final long TARGET_CHECK_INTERVAL_TICKS = 20L;
   private static final double TARGET_REROUTE_DISTANCE_SQ = 16.0;
   private static final long DEVIATION_CHECK_INTERVAL_TICKS = 1L;
   private static final int GHAST_OBSTACLE_PAD = 4;
   private static final int GHAST_OBSTACLE_RANGE = 16;
   private static final int GHAST_OBSTACLE_MULTI_CANDIDATES = 32;
   private static final double GHAST_WAYPOINT_ARRIVE_SQ = 6.25;
   private static final double GHAST_CORRIDOR_RADIUS = 3.0;
   private static final long GHAST_OBSTACLE_MIN_REBUILD_TICKS = 100L;
   @Nullable
   private LongOpenHashSet ghastObstacleCache;
   private long ghastObstacleRevision = Long.MIN_VALUE;
   private long ghastObstacleFrom = Long.MIN_VALUE;
   private long ghastObstacleTo = Long.MIN_VALUE;
   private long ghastObstacleBuiltTick = Long.MIN_VALUE;
   private long waypointKey = Long.MIN_VALUE;
   private long waypointStartTick = -1L;
   private double waypointAnchorX;
   private double waypointAnchorY;
   private double waypointAnchorZ;
   private final Minecraft mc = Minecraft.getInstance();
   private volatile boolean active;
   private volatile boolean calculating;
   private volatile long calcSerial;
   private volatile GoManager.DriveMode driveMode = GoManager.DriveMode.NONE;
   private volatile GoPathfinder.Goal activeGoal;
   private volatile BlockPos goal;
   private volatile UUID liveTargetId;
   private volatile List<BlockPos> path = List.of();
   @Nullable
   private volatile Long2ObjectOpenHashMap<BlockPos> multiGoalCells;
   @Nullable
   private int[] multiGoalBounds;
   private long multiGoalBoundsKey = Long.MIN_VALUE;
   @Nullable
   private volatile BlockPos reachedGoalCell;
   private int waypointIndex;
   private boolean pathReachedGoal;
   private float bestDistToGoal = Float.MAX_VALUE;
   private int repaths;
   private int stuckRepaths;
   private long nextStuckCheckTick = -1L;
   private double stuckRefX;
   private double stuckRefY;
   private double stuckRefZ;
   private long nextTargetCheckTick = -1L;
   private long nextDeviationCheckTick = -1L;

   @Nullable
   public BlockPos getMultiGoalCurrentTarget() {
      Long2ObjectOpenHashMap var1 = this.multiGoalCells;
      List var2 = this.path;
      return var1 != null && !var2.isEmpty() ? (BlockPos)var1.get(((BlockPos)var2.get(var2.size() - 1)).asLong()) : null;
   }

   private GoManager() {
   }

   public boolean isActive() {
      return this.active;
   }

   @Nullable
   public BlockPos getGoal() {
      return this.goal;
   }

   public List<BlockPos> getPath() {
      return this.path;
   }

   public int getWaypointIndex() {
      return this.waypointIndex;
   }

   @Nullable
   public BlockPos getWaypoint() {
      List var1 = this.path;
      return this.waypointIndex < var1.size() ? (BlockPos)var1.get(this.waypointIndex) : null;
   }

   public void go(BlockPos var1) {
      if (this.mc.player != null && this.mc.level != null) {
         this.begin(var1, null, GoManager.DriveMode.MANUAL, this.goalFor(var1, true, true), "§a[寻路] 目标: " + var1.getX() + " " + var1.getY() + " " + var1.getZ());
      }
   }

   public void go(AbstractClientPlayer var1) {
      if (this.mc.player != null && this.mc.level != null) {
         BlockPos var2 = var1.blockPosition();
         this.begin(var2, var1.getUUID(), GoManager.DriveMode.MANUAL, this.goalFor(var2, true, true), "§a[寻路] 跟随玩家: " + var1.getName().getString());
      }
   }

   public void autoDispatch(BlockPos var1) {
      if (this.mc.player != null && this.mc.level != null) {
         this.multiGoalCells = null;
         this.begin(var1, null, GoManager.DriveMode.AUTO, this.autoGoal(var1), null);
      }
   }

   private GoPathfinder.Goal goalFor(BlockPos var1, boolean var2, boolean var3) {
      if (canGhastFly(this.mc.player, var3)) {
         return GhastGoal.hoverGoal(var1, this.ghastHoverRadius(), this.eyeOffset());
      } else {
         return var2 ? GoPathfinder.blockGoal(var1) : GoPathfinder.adjacentGoal(var1);
      }
   }

   @Nullable
   public GhastGoal.EyeOffset eyeOffset() {
      LocalPlayer var1 = this.mc.player;
      if (var1 == null) {
         return null;
      } else {
         HappyGhast var2 = GhastRideState.riddenGhast(var1);
         if (var2 == null) {
            return null;
         } else {
            Vec3 var3 = var1.getEyePosition();
            return new GhastGoal.EyeOffset(var3.x - var2.getX(), var3.y - var2.getY(), var3.z - var2.getZ());
         }
      }
   }

   private GoPathfinder.Goal autoGoal(BlockPos var1) {
      return this.goalFor(var1, false, false);
   }

   public void autoDispatchMulti(GoPathfinder.Goal var1, Long2ObjectOpenHashMap<BlockPos> var2) {
      if (this.mc.player != null && this.mc.level != null) {
         this.multiGoalCells = var2;
         this.computeMultiGoalBounds(var2);
         this.begin(null, null, GoManager.DriveMode.AUTO, var1, null);
      }
   }

   private void computeMultiGoalBounds(Long2ObjectOpenHashMap<BlockPos> var1) {
      if (var1 != null && !var1.isEmpty()) {
         LongOpenHashSet var2 = new LongOpenHashSet(256);
         ArrayList var3 = new ArrayList(256);
         ObjectIterator var4 = var1.values().iterator();

         while (var4.hasNext()) {
            BlockPos var5 = (BlockPos)var4.next();
            if (var2.add(var5.asLong())) {
               var3.add(var5);
            }
         }

         Entity var18 = this.navEntity();
         BlockPos var6 = var18 != null ? var18.blockPosition() : (this.mc.player != null ? this.mc.player.blockPosition() : null);
         if (var6 != null) {
            var3.sort(Comparator.comparingDouble((BlockPos var1x) -> var1x.distSqr(var6)));
         }

         int var7 = Math.min(var3.size(), 32);
         int var8 = Integer.MAX_VALUE;
         int var9 = Integer.MAX_VALUE;
         int var10 = Integer.MAX_VALUE;
         int var11 = Integer.MIN_VALUE;
         int var12 = Integer.MIN_VALUE;
         int var13 = Integer.MIN_VALUE;
         long var14 = 1125899906842597L;

         for (int var16 = 0; var16 < var7; var16++) {
            BlockPos var17 = (BlockPos)var3.get(var16);
            var8 = Math.min(var8, var17.getX());
            var9 = Math.min(var9, var17.getY());
            var10 = Math.min(var10, var17.getZ());
            var11 = Math.max(var11, var17.getX());
            var12 = Math.max(var12, var17.getY());
            var13 = Math.max(var13, var17.getZ());
            var14 = var14 * 31L + var17.asLong();
         }

         this.multiGoalBounds = new int[]{var8, var9, var10, var11, var12, var13};
         this.multiGoalBoundsKey = var14;
      } else {
         this.multiGoalBounds = null;
         this.multiGoalBoundsKey = Long.MIN_VALUE;
      }
   }

   @Nullable
   public BlockPos getReachedGoalCell() {
      return this.reachedGoalCell;
   }

   public boolean isManualActive() {
      return this.active && this.driveMode == GoManager.DriveMode.MANUAL;
   }

   public boolean isAutoActive() {
      return this.active && this.driveMode == GoManager.DriveMode.AUTO;
   }

   public void stop(@Nullable String var1) {
      boolean var2 = this.active;
      this.active = false;
      this.calcSerial++;
      this.calculating = false;
      this.driveMode = GoManager.DriveMode.NONE;
      this.activeGoal = null;
      this.path = List.of();
      this.waypointIndex = 0;
      this.liveTargetId = null;
      this.multiGoalCells = null;
      this.multiGoalBounds = null;
      this.multiGoalBoundsKey = Long.MIN_VALUE;
      if (var2 && var1 != null) {
         this.msg("§e[寻路] " + var1);
      }
   }

   public void tick() {
      if (this.active) {
         LocalPlayer var1 = this.mc.player;
         ClientLevel var2 = this.mc.level;
         if (var1 != null && var2 != null && !var1.isDeadOrDying()) {
            long var3 = ClientPlayerTickManager.getCurrentHandlerTime();
            if (this.liveTargetId != null && var3 >= this.nextTargetCheckTick) {
               this.nextTargetCheckTick = var3 + 20L;
               AbstractClientPlayer var5 = this.findPlayer(this.liveTargetId);
               if (var5 == null) {
                  this.stop("目标玩家已不在世界中");
                  return;
               }

               BlockPos var6 = var5.blockPosition();
               BlockPos var7 = this.goal;
               if (!var6.equals(var7)) {
                  this.goal = var6;
                  this.activeGoal = this.goalFor(var6, true, true);
                  double var8 = (double)var6.getX() + 0.5 - var1.getX();
                  double var10 = (double)var6.getZ() + 0.5 - var1.getZ();
                  if (!this.calculating && var8 * var8 + var10 * var10 > 16.0) {
                     this.requestPath(this.navEntity() != null ? this.navEntity().blockPosition() : var1.blockPosition());
                  }
               }
            }

            Entity var26 = this.navEntity();
            if (var26 != null) {
               GoPathfinder.Goal var27 = this.activeGoal;
               boolean var28 = var27 != null && var27.isInGoal(var26.getBlockX(), var26.getBlockY(), var26.getBlockZ());
               if (!var28 && this.isGhastFlying() && this.pathReachedGoal && !this.path.isEmpty()) {
                  var28 = GhastFlyer.isSettledAt(var26, this.path.get(this.path.size() - 1));
               }

               if (var28) {
                  if (this.driveMode == GoManager.DriveMode.AUTO) {
                     if (this.multiGoalCells != null) {
                        this.reachedGoalCell = this.path.isEmpty() ? var26.blockPosition().immutable() : this.path.get(this.path.size() - 1);
                     }

                     this.stopInternal();
                  } else {
                     this.stop("已到达目标附近");
                  }
               } else {
                  this.advanceWaypoints(var26);
                  this.tickWaypointTimeout(var26, var3);
                  if (this.nextDeviationCheckTick < 0L) {
                     this.nextDeviationCheckTick = var3 + 1L;
                  } else if (var3 >= this.nextDeviationCheckTick && !this.calculating) {
                     this.nextDeviationCheckTick = var3 + 1L;
                     if (!this.isGhastFlying() && Configs.Go.GO_DEVIATION_STOP.getBooleanValue()) {
                        int var29 = Configs.Go.GO_DEVIATION_DISTANCE.getIntegerValue();
                        double var9 = sq((double)var29);
                        boolean var11 = var1.onGround() || var1.isInWater();
                        boolean var12 = !var11 && !GoExecutor.isSelfJumpAirborne();
                        if (var11 || var12) {
                           double var13 = Double.MAX_VALUE;
                           List var15 = this.path;

                           for (int var16 = Math.max(this.waypointIndex - 1, 0); var16 < var15.size(); var16++) {
                              BlockPos var17 = (BlockPos)var15.get(var16);
                              double var18 = (double)var17.getX() + 0.5 - var1.getX();
                              double var20 = (double)var17.getZ() + 0.5 - var1.getZ();
                              double var22 = var18 * var18 + var20 * var20;
                              if (!var12) {
                                 double var24 = (double)var17.getY() + 0.5 - var1.getY();
                                 var22 += var24 * var24;
                              }

                              if (var22 < var13) {
                                 var13 = var22;
                                 if (var22 <= var9) {
                                    break;
                                 }
                              }
                           }

                           if (var13 > var9) {
                              this.stop("已远离路径超过 " + var29 + " 格，已停止寻路");
                              return;
                           }
                        }
                     }
                  }

                  if (this.waypointIndex >= this.path.size()) {
                     if (!this.calculating) {
                        if (this.repaths >= 60) {
                           this.stop(this.driveMode == GoManager.DriveMode.AUTO ? null : "多次重算仍未到达，已停止");
                           return;
                        }

                        this.requestPath(var26.blockPosition());
                     }
                  } else {
                     boolean var30 = pausedByContainerUi(var1);
                     if (var30) {
                        this.stuckRefX = var26.getX();
                        this.stuckRefY = var26.getY();
                        this.stuckRefZ = var26.getZ();
                        this.nextStuckCheckTick = var3 + 20L;
                     } else if (this.nextStuckCheckTick < 0L) {
                        this.stuckRefX = var26.getX();
                        this.stuckRefY = var26.getY();
                        this.stuckRefZ = var26.getZ();
                        this.nextStuckCheckTick = var3 + 20L;
                     } else if (var3 >= this.nextStuckCheckTick) {
                        double var31 = sq(var26.getX() - this.stuckRefX) + sq(var26.getZ() - this.stuckRefZ);
                        if (this.isGhastFlying()) {
                           var31 += sq(var26.getY() - this.stuckRefY);
                        }

                        if (var31 > 4.0) {
                           this.stuckRepaths = 0;
                        }

                        if (var31 < 0.0625 && (this.isGhastFlying() || var1.onGround()) && !this.calculating && !GhastFlyer.isEscaping()) {
                           this.stuckRepaths++;
                           if (this.stuckRepaths >= 4) {
                              this.stop(this.driveMode == GoManager.DriveMode.AUTO ? null : "反复卡住，已停止寻路");
                              return;
                           }

                           if (!this.isGhastFlying() || !GhastFlyer.tryEscape(var1)) {
                              this.requestPath(var26.blockPosition());
                           }
                        }

                        this.stuckRefX = var26.getX();
                        this.stuckRefY = var26.getY();
                        this.stuckRefZ = var26.getZ();
                        this.nextStuckCheckTick = var3 + 20L;
                     }
                  }
               }
            }
         } else {
            GoExecutor.resetViewRestore();
            this.active = false;
            this.calcSerial++;
            this.calculating = false;
            this.driveMode = GoManager.DriveMode.NONE;
            this.activeGoal = null;
            this.path = List.of();
            this.multiGoalCells = null;
            this.reachedGoalCell = null;
         }
      }
   }

   private void advanceWaypoints(Entity var1) {
      List var2 = this.path;
      boolean var3 = this.isGhastFlying();

      while (this.waypointIndex < var2.size()) {
         BlockPos var4 = (BlockPos)var2.get(this.waypointIndex);
         if (var3) {
            if (this.waypointIndex >= var2.size() - 1) {
               break;
            }

            double var11 = (double)var4.getX() + 0.5 - var1.getX();
            double var7 = (double)var4.getY() + 0.5 - var1.getY();
            double var9 = (double)var4.getZ() + 0.5 - var1.getZ();
            if (var11 * var11 + var7 * var7 + var9 * var9 > 6.25
               && !this.ghastPassedWaypoint(var1, var4, this.waypointIndex + 1 < var2.size() ? (BlockPos)var2.get(this.waypointIndex + 1) : null)) {
               break;
            }

            this.waypointIndex++;
         } else {
            double var5 = sq((double)var4.getX() + 0.5 - var1.getX()) + sq((double)var4.getZ() + 0.5 - var1.getZ());
            if (var5 > 0.2025 && !this.passedWaypoint(var1, var4, this.waypointIndex + 1 < var2.size() ? (BlockPos)var2.get(this.waypointIndex + 1) : null)
               || var1.getY() < (double)var4.getY() - 0.2
               || var1.getY() > (double)var4.getY() + 1.2) {
               break;
            }

            this.waypointIndex++;
         }
      }
   }

   private boolean ghastPassedWaypoint(Entity var1, BlockPos var2, @Nullable BlockPos var3) {
      if (var3 == null) {
         return false;
      } else {
         double var4 = (double)(var3.getX() - var2.getX());
         double var6 = (double)(var3.getY() - var2.getY());
         double var8 = (double)(var3.getZ() - var2.getZ());
         double var10 = Math.sqrt(var4 * var4 + var6 * var6 + var8 * var8);
         if (var10 < 0.001) {
            return false;
         } else {
            double var12 = var1.getX() - ((double)var2.getX() + 0.5);
            double var14 = var1.getY() - (double)var2.getY();
            double var16 = var1.getZ() - ((double)var2.getZ() + 0.5);
            if (var12 * var4 + var14 * var6 + var16 * var8 <= 0.0) {
               return false;
            } else {
               double var18 = var14 * var8 - var16 * var6;
               double var20 = var16 * var4 - var12 * var8;
               double var22 = var12 * var6 - var14 * var4;
               double var24 = Math.sqrt(var18 * var18 + var20 * var20 + var22 * var22) / var10;
               return var24 <= 3.0;
            }
         }
      }
   }

   private boolean passedWaypoint(Entity var1, BlockPos var2, @Nullable BlockPos var3) {
      if (var3 != null && var3.getY() == var2.getY()) {
         int var4 = Integer.compare(var3.getX(), var2.getX());
         int var5 = Integer.compare(var3.getZ(), var2.getZ());
         if (var4 == 0 && var5 == 0) {
            return false;
         } else {
            double var6 = var1.getX() - ((double)var2.getX() + 0.5);
            double var8 = var1.getZ() - ((double)var2.getZ() + 0.5);
            if (var6 * (double)var4 + var8 * (double)var5 <= 0.0) {
               return false;
            } else {
               double var10 = Math.sqrt((double)var4 * (double)var4 + (double)var5 * (double)var5);
               return Math.abs(var6 * (double)var5 - var8 * (double)var4) / var10 <= 0.9;
            }
         }
      } else {
         return false;
      }
   }

   private void tickWaypointTimeout(Entity var1, long var2) {
      boolean var4 = this.isGhastFlying();
      List var5 = this.path;
      if (!var5.isEmpty() && this.waypointIndex < var5.size() && !this.calculating && (!var4 || !GhastFlyer.isEscaping())) {
         BlockPos var6 = (BlockPos)var5.get(this.waypointIndex);
         long var7 = var6.asLong() * 31L + (long)this.waypointIndex;
         double var9 = var4 ? Configs.Go.GO_GHAST_WAYPOINT_TIMEOUT.getDoubleValue() : Configs.Go.GO_WAYPOINT_TIMEOUT.getDoubleValue();
         LocalPlayer var11 = this.mc.player;
         if (var7 == this.waypointKey && !(var9 <= 0.0) && (var11 == null || !pausedByContainerUi(var11))) {
            double var12 = (double)var6.getX() + 0.5 - this.waypointAnchorX;
            double var14 = (double)var6.getY() + 0.5 - this.waypointAnchorY;
            double var16 = (double)var6.getZ() + 0.5 - this.waypointAnchorZ;
            double var18 = Math.sqrt(var12 * var12 + var14 * var14 + var16 * var16);
            long var20 = (long)Math.ceil(Math.max(var18, 1.0) * var9);
            if (var2 - this.waypointStartTick > var20) {
               this.abandonRoute();
            }
         } else {
            this.waypointKey = var7;
            this.waypointStartTick = var2;
            this.waypointAnchorX = var1.getX();
            this.waypointAnchorY = var1.getY();
            this.waypointAnchorZ = var1.getZ();
         }
      } else {
         this.waypointKey = Long.MIN_VALUE;
      }
   }

   private static boolean pausedByContainerUi(LocalPlayer var0) {
      return GoExecutor.isContainerUiOpen(var0) || InventoryUtils.isOpenHandler;
   }

   private void begin(@Nullable BlockPos var1, @Nullable UUID var2, GoManager.DriveMode var3, GoPathfinder.Goal var4, @Nullable String var5) {
      this.active = true;
      this.calcSerial++;
      this.calculating = false;
      this.driveMode = var3;
      this.activeGoal = var4;
      this.goal = var1;
      this.liveTargetId = var2;
      this.path = List.of();
      this.reachedGoalCell = null;
      this.waypointIndex = 0;
      this.pathReachedGoal = false;
      this.waypointKey = Long.MIN_VALUE;
      this.bestDistToGoal = Float.MAX_VALUE;
      this.repaths = 0;
      this.stuckRepaths = 0;
      this.nextStuckCheckTick = -1L;
      this.nextTargetCheckTick = -1L;
      this.nextDeviationCheckTick = -1L;
      GoExecutor.resetViewRestore();
      if (var5 != null) {
         this.msg(var5);
      }

      if (this.mc.player != null) {
         this.requestPath(this.navEntity() != null ? this.navEntity().blockPosition() : this.mc.player.blockPosition());
      }
   }

   private void stopInternal() {
      this.stop(null);
   }

   public void onEscapeSucceeded() {
      if (this.active) {
         this.abandonRoute();
      }
   }

   private void abandonRoute() {
      if (this.driveMode == GoManager.DriveMode.AUTO) {
         this.stopInternal();
      } else {
         this.calcSerial++;
         this.calculating = false;
         this.bestDistToGoal = Float.MAX_VALUE;
         this.repaths = 0;
         this.path = List.of();
         this.waypointIndex = 0;
         this.pathReachedGoal = false;
         Entity var1 = this.navEntity();
         if (var1 != null) {
            this.requestPath(var1.blockPosition());
         }
      }
   }

   private void requestPath(BlockPos var1) {
      if (!this.calculating && this.mc.level != null) {
         this.calculating = true;
         long var2 = ++this.calcSerial;
         ClientLevel var4 = this.mc.level;
         GoPathfinder.Goal var5 = this.activeGoal;
         if (var5 == null) {
            this.calculating = false;
         } else {
            long var6 = (long)Configs.Go.GO_TIME_LIMIT.getIntegerValue();
            int var8 = Configs.Go.GO_MAX_FALL.getIntegerValue();
            int var9 = Configs.Go.GO_COST_LIMIT_FACTOR.getIntegerValue();
            GhastPathfinder.BoxSpec var10 = null;
            LongOpenHashSet var11 = null;
            if (this.isGhastFlying()) {
               var10 = this.currentBoxSpec();
               if (var10 != null) {
                  var11 = this.ghastObstacles(var1);
               }
            }

            GhastPathfinder.BoxSpec var12 = var10;
            LongOpenHashSet var13 = var11;
            CALC_EXECUTOR.execute(() -> {
               GoPathfinder.Result var12x = null;

               try {
                  if (var12 != null) {
                     var12x = GhastPathfinder.findPath(var4, var1, var5, var12, var13, var6, var9, () -> var2 != this.calcSerial);
                  } else {
                     var12x = GoPathfinder.findPath(var4, var1, var5, var6, var8, var9, () -> var2 != this.calcSerial);
                  }
               } catch (Throwable var14) {
               }

               GoPathfinder.Result var13x = var12x;
               Minecraft.getInstance().execute(() -> this.onPathResult(var2, var13x));
            });
         }
      }
   }

   static boolean canGhastFly(@Nullable LocalPlayer var0, boolean var1) {
      return var0 != null
         && Configs.Go.GHAST_PATHFIND.getBooleanValue()
         && (var1 || Configs.Go.PRINT_SCAN_AUTOWALK.getBooleanValue())
         && GhastRideState.canFly(var0);
   }

   boolean isGhastFlying() {
      return canGhastFly(this.mc.player, this.isManualActive());
   }

   @Nullable
   private Entity navEntity() {
      LocalPlayer var1 = this.mc.player;
      if (var1 == null) {
         return null;
      } else {
         if (this.isGhastFlying()) {
            HappyGhast var2 = GhastRideState.riddenGhast(var1);
            if (var2 != null) {
               return var2;
            }
         }

         return var1;
      }
   }

   @Nullable
   public Vec3 navPosition() {
      Entity var1 = this.navEntity();
      return var1 == null ? null : var1.position();
   }

   @Nullable
   GhastPathfinder.BoxSpec currentBoxSpec() {
      LocalPlayer var1 = this.mc.player;
      if (var1 == null) {
         return null;
      } else {
         HappyGhast var2 = GhastRideState.riddenGhast(var1);
         return var2 == null ? null : GhastPathfinder.BoxSpec.of(var2, var1);
      }
   }

   private LongOpenHashSet ghastObstacles(BlockPos var1) {
      BlockPos var2 = this.goal;
      int[] var3 = this.multiGoalBounds;
      long var4 = BlockPos.asLong(var1.getX() >> 4, var1.getY() >> 4, var1.getZ() >> 4);
      long var6;
      if (var2 != null) {
         var6 = BlockPos.asLong(var2.getX() >> 4, var2.getY() >> 4, var2.getZ() >> 4);
      } else if (var3 != null) {
         var6 = this.multiGoalBoundsKey;
      } else {
         var6 = Long.MIN_VALUE;
      }

      long var8 = ClientPlayerTickManager.getCurrentHandlerTime();
      long var10 = SchematicStateCache.INSTANCE.getRevision();
      boolean var12 = this.ghastObstacleCache != null && var4 == this.ghastObstacleFrom && var6 == this.ghastObstacleTo;
      if (!var12 || var10 != this.ghastObstacleRevision && var8 - this.ghastObstacleBuiltTick >= 100L) {
         int var13 = var1.getX();
         int var14 = var1.getX();
         int var15 = var1.getY();
         int var16 = var1.getY();
         int var17 = var1.getZ();
         int var18 = var1.getZ();
         if (var2 != null) {
            var13 = Math.min(var13, var2.getX());
            var14 = Math.max(var14, var2.getX());
            var15 = Math.min(var15, var2.getY());
            var16 = Math.max(var16, var2.getY());
            var17 = Math.min(var17, var2.getZ());
            var18 = Math.max(var18, var2.getZ());
         } else if (var3 != null) {
            var13 = Math.min(var13, var3[0]);
            var15 = Math.min(var15, var3[1]);
            var17 = Math.min(var17, var3[2]);
            var14 = Math.max(var14, var3[3]);
            var16 = Math.max(var16, var3[4]);
            var18 = Math.max(var18, var3[5]);
         } else {
            var13 -= 16;
            var14 += 16;
            var15 -= 16;
            var16 += 16;
            var17 -= 16;
            var18 += 16;
         }

         int var19 = var13 - 4 >> 4;
         int var20 = var14 + 4 >> 4;
         int var21 = var15 - 4 >> 4;
         int var22 = var16 + 4 >> 4;
         int var23 = var17 - 4 >> 4;
         int var24 = var18 + 4 >> 4;
         LongOpenHashSet var25 = new LongOpenHashSet();
         MutableBlockPos var26 = new MutableBlockPos();
         MutableBlockPos var27 = new MutableBlockPos();

         for (int var28 = var19; var28 <= var20; var28++) {
            for (int var29 = var23; var29 <= var24; var29++) {
               for (int var30 = var21; var30 <= var22; var30++) {
                  var27.set(var28 << 4, var30 << 4, var29 << 4);
                  if (SchematicStateCache.INSTANCE.intersectsSchematic(var27, var27.offset(15, 15, 15))) {
                     for (int var31 = var28 << 4; var31 < (var28 << 4) + 16; var31++) {
                        for (int var32 = var30 << 4; var32 < (var30 << 4) + 16; var32++) {
                           for (int var33 = var29 << 4; var33 < (var29 << 4) + 16; var33++) {
                              BlockState var34 = SchematicStateCache.INSTANCE.getSchematicState(var26.set(var31, var32, var33));
                              if (var34 != null && !var34.isAir()) {
                                 var25.add(BlockPos.asLong(var31, var32, var33));
                              }
                           }
                        }
                     }
                  }
               }
            }
         }

         this.ghastObstacleCache = var25;
         this.ghastObstacleRevision = var10;
         this.ghastObstacleFrom = var4;
         this.ghastObstacleTo = var6;
         this.ghastObstacleBuiltTick = var8;
         return var25;
      } else {
         return this.ghastObstacleCache;
      }
   }

   public int ghastHoverRadius() {
      GhastPathfinder.BoxSpec var1 = this.currentBoxSpec();
      return var1 != null ? GhastGoal.radius(var1.halfWidth()) : 3;
   }

   private void onPathResult(long var1, @Nullable GoPathfinder.Result var3) {
      if (this.active && var1 == this.calcSerial) {
         this.calculating = false;
         if (var3 == null) {
            this.stop(this.driveMode == GoManager.DriveMode.AUTO ? null : "未找到可行路径");
         } else if (var3.reachedGoal) {
            this.bestDistToGoal = 0.0F;
            this.stuckRepaths = 0;
            this.path = var3.positions;
            this.waypointIndex = 0;
            this.waypointKey = Long.MIN_VALUE;
            this.pathReachedGoal = true;
         } else if (var3.distanceToGoal >= this.bestDistToGoal - 0.5F) {
            this.stop(this.driveMode == GoManager.DriveMode.AUTO ? null : String.format("已走到离目标最近的位置（约 %.1f 格）", var3.distanceToGoal));
         } else {
            this.bestDistToGoal = var3.distanceToGoal;
            this.repaths++;
            this.path = var3.positions;
            this.waypointIndex = 0;
            this.waypointKey = Long.MIN_VALUE;
            this.pathReachedGoal = var3.distanceToGoal < 6.0F;
         }
      }
   }

   @Nullable
   private AbstractClientPlayer findPlayer(UUID var1) {
      if (this.mc.level == null) {
         return null;
      } else {
         for (AbstractClientPlayer var3 : this.mc.level.players()) {
            if (var3.getUUID().equals(var1)) {
               return var3;
            }
         }

         return null;
      }
   }

   @Nullable
   public AbstractClientPlayer findPlayerByName(String var1) {
      if (this.mc.level == null) {
         return null;
      } else {
         UUID var2 = this.mc.player != null ? this.mc.player.getUUID() : null;
         AbstractClientPlayer var3 = null;
         String var4 = var1.toLowerCase();

         for (AbstractClientPlayer var6 : this.mc.level.players()) {
            if (!var6.getUUID().equals(var2)) {
               String var7 = var6.getName().getString();
               if (var7.equalsIgnoreCase(var1)) {
                  return var6;
               }

               if (var7.toLowerCase().startsWith(var4)) {
                  if (var3 != null) {
                     return null;
                  }

                  var3 = var6;
               }
            }
         }

         return var3;
      }
   }

   private static double sq(double var0) {
      return var0 * var0;
   }

   private void msg(String var1) {
      LocalPlayer var2 = this.mc.player;
      if (var2 != null) {
         var2.sendSystemMessage(Component.literal(var1));
      }
   }

   private static enum DriveMode {
      NONE,
      MANUAL,
      AUTO;
   }
}
