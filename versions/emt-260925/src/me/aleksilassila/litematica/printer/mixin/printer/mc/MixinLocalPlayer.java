package me.aleksilassila.litematica.printer.mixin.printer.mc;

import com.mojang.authlib.GameProfile;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import java.util.Optional;
import me.aleksilassila.litematica.printer.handler.ClientPlayerTickManager;
import me.aleksilassila.litematica.printer.printer.ActionManager;
import me.aleksilassila.litematica.printer.printer.BlockPosCooldownManager;
import me.aleksilassila.litematica.printer.printer.RenderOnlyBlockCache;
import me.aleksilassila.litematica.printer.printer.zxy.inventory.InventoryUtils;
import me.aleksilassila.litematica.printer.printer.zxy.utils.ZxyUtils;
import me.aleksilassila.litematica.printer.utils.BreakUtils;
import me.aleksilassila.litematica.printer.utils.CloudStoreUtils;
import me.aleksilassila.litematica.printer.utils.ConfigUtils;
import me.aleksilassila.litematica.printer.utils.EatUtils;
import me.aleksilassila.litematica.printer.utils.HandRestockShulkerCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundSignUpdatePacket;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin({LocalPlayer.class})
public class MixinLocalPlayer extends AbstractClientPlayer {
   @Final
   @Shadow
   public ClientPacketListener connection;
   @Final
   @Shadow
   protected Minecraft minecraft;

   public MixinLocalPlayer(ClientLevel var1, GameProfile var2) {
      super(var1, var2);
   }

   @Inject(
      at = {@At("HEAD")},
      method = {"resetPos"}
   )
   public void init(CallbackInfo var1) {
      ConfigUtils.startAutoEnableSession();
   }

   @Inject(
      at = {@At("HEAD")},
      method = {"tick"}
   )
   public void tick(CallbackInfo var1) {
      ClientPlayerTickManager.updateTickHandlerTime();
      ClientPlayerTickManager.checkDimensionChange(this.minecraft.level);
      ConfigUtils.tickAutoEnable();
      RenderOnlyBlockCache.tickPendingReload();
      BlockPosCooldownManager.INSTANCE.tick();
      EatUtils.tick(this.minecraft);
      InventoryUtils.tick();
      ZxyUtils.tick();
      CloudStoreUtils.tickArrivalCheck(this.minecraft.player);
      BreakUtils.INSTANCE.preprocess();
      if (BreakUtils.INSTANCE.isNeedHandle() && !EatUtils.isBusy()) {
         BreakUtils.INSTANCE.onTick();
      } else {
         ClientPlayerTickManager.tick();
      }
   }

   @Inject(
      method = {"openTextEdit"},
      at = {@At("HEAD")},
      cancellable = true
   )
   public void openTextEdit(SignBlockEntity var1, boolean var2, CallbackInfo var3) {
      this.openEditSignScreen(var1, var2, var3);
   }

   public void openEditSignScreen(SignBlockEntity var1, boolean var2, CallbackInfo var3) {
      if (ActionManager.INSTANCE.consumePrintSignEdit(var1.getBlockPos())) {
         this.getTargetSignEntity(var1).ifPresentOrElse(var4 -> {
            String var5 = var4.getText(var2).getMessage(0, false).getString();
            String var6 = var4.getText(var2).getMessage(1, false).getString();
            String var7 = var4.getText(var2).getMessage(2, false).getString();
            String var8 = var4.getText(var2).getMessage(3, false).getString();
            ServerboundSignUpdatePacket var9 = new ServerboundSignUpdatePacket(var1.getBlockPos(), var2, var5, var6, var7, var8);
            this.connection.send(var9);
            ActionManager.INSTANCE.confirmPrintSignEditSent(var1.getBlockPos());
            var3.cancel();
         }, () -> ActionManager.INSTANCE.cancelPrintSignEdit(var1.getBlockPos()));
      }
   }

   @Unique
   private Optional<SignBlockEntity> getTargetSignEntity(SignBlockEntity var1) {
      WorldSchematic var2 = SchematicWorldHandler.getSchematicWorld();
      if (var1.getLevel() != null && var2 != null) {
         return var2.getBlockEntity(var1.getBlockPos()) instanceof SignBlockEntity var3 ? Optional.of(var3) : Optional.empty();
      } else {
         return Optional.empty();
      }
   }

   @Inject(
      method = {"drop"},
      at = {@At("HEAD")}
   )
   private void litematica_printer$markLocalDrop(boolean var1, CallbackInfoReturnable<Boolean> var2) {
      HandRestockShulkerCompat.markLocalDrop();
   }
}
