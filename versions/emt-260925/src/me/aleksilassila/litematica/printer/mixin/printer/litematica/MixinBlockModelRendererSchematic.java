package me.aleksilassila.litematica.printer.mixin.printer.litematica;

import fi.dy.masa.litematica.render.schematic.BlockModelRendererSchematic;
import me.aleksilassila.litematica.printer.printer.RenderOnlyBlockCache;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 「仅渲染方块」遮面钩子（§41-7）。
 * 被过滤掉的方块原来仍算遮挡，列表内方块朝列表外那一面被剔除 → 出现空洞。
 * 现在 shouldRenderModelSide 返回后补一刀：邻居不在列表内就不算遮挡。
 */
@Mixin(value = BlockModelRendererSchematic.class, remap = false)
public class MixinBlockModelRendererSchematic {
   @Inject(method = {"shouldRenderModelSide"}, at = {@At("RETURN")}, cancellable = true)
   private void printer$renderFaceIfNeighborHidden(
      BlockAndTintGetter blockAndTintGetter,
      BlockState blockState,
      BlockPos blockPos,
      Direction direction,
      BlockPos blockPos2,
      CallbackInfoReturnable<Boolean> callbackInfoReturnable
   ) {
      if (!callbackInfoReturnable.getReturnValueZ()
         && !RenderOnlyBlockCache.shouldRender(blockAndTintGetter.getBlockState(blockPos2))) {
         callbackInfoReturnable.setReturnValue(true);
      }
   }
}
