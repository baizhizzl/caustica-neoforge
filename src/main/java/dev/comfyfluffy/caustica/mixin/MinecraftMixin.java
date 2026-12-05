package dev.comfyfluffy.caustica.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;

import dev.comfyfluffy.caustica.client.CausticaClient;
import dev.comfyfluffy.caustica.rt.RtReflex;

import net.minecraft.client.Minecraft;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Coordinates client shutdown teardown and NVIDIA Reflex per-frame pacing/simulation markers on
 * {@link Minecraft}.
 *
 * <p>{@link Minecraft#close()} runs after disconnect/progress screens finish rendering and before
 * Minecraft closes the window surface and destroys the Vulkan device, so RT, overlay, and NGX resources
 * are torn down at its HEAD.
 *
 * <p>The Reflex per-frame sleep call runs at {@link Minecraft#runTick} HEAD (right after
 * {@code RenderSystem.pollEvents()}), with SIMULATION_START/END bracketing tick/extract work before
 * {@code renderFrame}; RENDERSUBMIT/PRESENT markers are emitted from {@code GameRendererMixin} and
 * {@code VulkanGpuSurfaceMixin}.
 */
@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
	@Inject(method = "close", at = @At("HEAD"))
	private void caustica$shutdownRtBeforeRendererShutdown(CallbackInfo ci) {
		CausticaClient.shutdownOnClose();
	}

	@Inject(method = "runTick", at = @At("HEAD"))
	private void caustica$reflexSleepAndSimStart(boolean advanceGameTime, CallbackInfo ci) {
		VulkanDevice device = caustica$reflexDevice();
		long swapchain = RtReflex.INSTANCE.appliedSwapchain();
		if (device == null || swapchain == 0L) {
			return;
		}
		RtReflex.INSTANCE.sleep(device.vkDevice(), swapchain);
		RtReflex.INSTANCE.marker(device.vkDevice(), swapchain, RtReflex.MARKER_SIMULATION_START,
				RtReflex.INSTANCE.currentSimFrameId());
	}

	@Inject(method = "runTick",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;renderFrame(Z)V"))
	private void caustica$reflexSimEnd(boolean advanceGameTime, CallbackInfo ci) {
		VulkanDevice device = caustica$reflexDevice();
		long swapchain = RtReflex.INSTANCE.appliedSwapchain();
		if (device == null || swapchain == 0L) {
			return;
		}
		RtReflex.INSTANCE.marker(device.vkDevice(), swapchain, RtReflex.MARKER_SIMULATION_END,
				RtReflex.INSTANCE.currentSimFrameId());
	}

	private static VulkanDevice caustica$reflexDevice() {
		if (CausticaClient.isShuttingDown() || !RtReflex.enabled()) {
			return null;
		}
		return ((GpuDeviceAccessor) RenderSystem.getDevice()).caustica$getBackend() instanceof VulkanDevice device
				? device : null;
	}
}
