package dev.comfyfluffy.caustica.mixin;

import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.device.SurfaceException;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.ngx.DlssSettings;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtDeviceBringup;
import dev.comfyfluffy.caustica.rt.RtFramePresenter;
import dev.comfyfluffy.caustica.rt.RtHdr;
import dev.comfyfluffy.caustica.rt.RtPqPresenter;
import dev.comfyfluffy.caustica.rt.RtReflex;
import it.unimi.dsi.fastutil.longs.LongList;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPresentIdKHR;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSurfaceFormatKHR;
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.lwjgl.vulkan.VkSwapchainLatencyCreateInfoNV;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.IntBuffer;
import java.nio.LongBuffer;

/**
 * HDR capability logging and PQ swapchain selection.
 *
 * <p>The {@link VulkanGpuSurface} constructor holds both the live {@code VkSurfaceKHR} and the physical
 * device, so we enumerate the surface's formats/color spaces there (once) for diagnostics.
 *
 * <p>When HDR is enabled and the surface advertises HDR10_ST2084 (paired with whatever pixel format the
 * surface offers for it), we steer Minecraft's swapchain to it. When HDR is disabled, configure selects
 * vanilla's native SDR pair. The options callback invalidates the surface configuration, so toggling HDR
 * reuses the same swapchain recreation path as resize.
 */
@Mixin(VulkanGpuSurface.class)
public abstract class VulkanGpuSurfaceMixin {
	private static final int VK_COLOR_SPACE_HDR10_ST2084_EXT = 1000104008;

	@Shadow
	@Final
	private VulkanDevice device;

	@Shadow
	@Final
	private long surface;

	@Shadow
	@Final
	private org.lwjgl.vulkan.VkQueue presentQueue;

	@Shadow
	private long swapchain;

	@Shadow
	private boolean swapchainSuboptimal;

	@Shadow
	@Final
	@Mutable
	private int swapchainImageFormat;

	@Shadow
	@Final
	private LongList swapchainImages;

	@Shadow
	private int currentImageIndex;

	@Shadow
	private int swapchainWidth;

	@Shadow
	private int swapchainHeight;

	@Shadow
	@Final
	private long[] acquireSemaphores;

	@Shadow
	private int currentAcquireSemaphore;

	@Shadow
	private long[] presentSemaphores;

	@Unique
	private int caustica$colorSpace = 0;

	@Unique
	private int caustica$fgSurfaceMinimumImages;

	@Unique
	private long caustica$metadataSwapchain;

	@Unique
	private int caustica$metadataPeakNits = -1;

	@Unique
	private boolean caustica$pqForcedFallback;

	@Unique
	private RtPqPresenter caustica$pqPresenter;

	@Inject(method = "<init>(Lcom/mojang/renderpearl/backend/vulkan/VulkanDevice;J)V", at = @At("TAIL"))
	private void caustica$logHdrCapabilities(VulkanDevice device, long windowHandle, CallbackInfo ci) {
		try {
			RtHdr.logSurfaceCapabilities(this.device.vkDevice().getPhysicalDevice(), this.surface, this.swapchainImageFormat);
		} catch (Throwable t) {
			// Diagnostics only — never let HDR logging break surface creation.
		}
	}

	/** Discover PQ capability during construction and select PQ only when HDR and RT are both active. */
	@Inject(method = "pickSwapchainSurfaceFormat", at = @At("HEAD"), cancellable = true)
	private void caustica$pickPqFormat(VkSurfaceFormatKHR.Buffer formats, CallbackInfoReturnable<VkSurfaceFormatKHR> cir) {
		VkSurfaceFormatKHR pq = caustica$findPq(formats);
		CausticaConfig.Rt.Hdr.setSwapchainPqAvailable(pq != null);
		this.caustica$colorSpace = 0;
		this.caustica$pqForcedFallback = false;
		CausticaConfig.Rt.Hdr.setSwapchainPqActive(false);
		CausticaConfig.Rt.Hdr.setSwapchainPqForcedFallback(false);
		if (caustica$pqWanted() && pq != null) {
			this.caustica$colorSpace = VK_COLOR_SPACE_HDR10_ST2084_EXT;
			CausticaMod.LOGGER.info("HDR: surface supports PQ (format={}, colorSpace=HDR10_ST2084); "
					+ "creating the initial swapchain in PQ", pq.format());
			cir.setReturnValue(pq);
		}
	}

	/** Clear swapchain-scoped state before surface teardown destroys the underlying swapchain. */
	@Inject(method = "close", at = @At("HEAD"))
	private void caustica$invalidateSwapchainStateOnClose(CallbackInfo ci) {
		caustica$invalidateSwapchainState();
		caustica$releasePqPresenter();
	}

	// Configure may be deferred while the window is iconified. Never acquire from a quarantined
	// chain even in that interval; Minecraft retries configuration at the next valid frame boundary.
	@Inject(method = "acquireNextTexture", at = @At("HEAD"))
	private void caustica$requireHealthySwapchain(CallbackInfo ci) throws SurfaceException {
		if (RtFramePresenter.INSTANCE.needsSwapchainRecovery()) {
			throw new SurfaceException("DLSS-FG batch requires swapchain recreation");
		}
	}

	@Inject(method = "destroySwapchain", at = @At("HEAD"))
	private void caustica$drainFgAcquire(CallbackInfo ci) {
		RtFramePresenter.INSTANCE.drainOrphanedAcquire(this.presentQueue);
	}

	// VulkanGpuSurface uses its graphics queue for presentation, waits it idle, then destroys
	// the swapchain and per-image present semaphores. Only now may we release our acquire pool.
	@Inject(method = "destroySwapchain", at = @At("RETURN"))
	private void caustica$retireFgPool(CallbackInfo ci) {
		RtFramePresenter.INSTANCE.swapchainRetired(this.device);
	}

	@Unique
	private void caustica$releasePqPresenter() {
		if (this.caustica$pqPresenter != null) {
			this.caustica$pqPresenter.close();
			this.caustica$pqPresenter = null;
		}
	}

	@Unique
	private void caustica$invalidateSwapchainState() {
		RtReflex.INSTANCE.invalidateSwapchain();
		RtFramePresenter.INSTANCE.invalidateSwapchain();
		this.caustica$metadataSwapchain = 0L;
		this.caustica$metadataPeakNits = -1;
		this.caustica$pqForcedFallback = false;
		CausticaConfig.Rt.Hdr.setSwapchainPqActive(false);
		CausticaConfig.Rt.Hdr.setSwapchainPqForcedFallback(false);
	}

	/**
	 * A framebuffer resize already recreates the swapchain through {@code configure}. Refresh the chosen
	 * (format,colorSpace) pair at that same boundary so the HDR option can use the identical path without
	 * recreating the window or Vulkan surface. Vanilla made swapchainImageFormat final because resize
	 * normally keeps it fixed; the mixin marks that field mutable specifically for this re-selection.
	 */
	@Inject(method = "configure", at = @At("HEAD"))
	private void caustica$refreshFormatForConfigure(GpuSurface.Configuration config, CallbackInfo ci) {
		// Invalidate before configure() destroys or replaces the existing swapchain handle.
		caustica$invalidateSwapchainState();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			IntBuffer count = stack.callocInt(1);
			int countResult = KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(
					this.device.vkDevice().getPhysicalDevice(), this.surface, count, null);
			if (countResult != VK10.VK_SUCCESS || count.get(0) <= 0) {
				CausticaMod.LOGGER.warn("HDR: failed to enumerate swapchain formats during recreation: {}",
						countResult);
				this.caustica$pqForcedFallback =
						this.caustica$colorSpace == VK_COLOR_SPACE_HDR10_ST2084_EXT && !caustica$pqWanted();
				return;
			}
			VkSurfaceFormatKHR.Buffer formats = VkSurfaceFormatKHR.calloc(count.get(0), stack);
			int formatsResult = KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(
					this.device.vkDevice().getPhysicalDevice(), this.surface, count, formats);
			if ((formatsResult != VK10.VK_SUCCESS && formatsResult != VK10.VK_INCOMPLETE) || count.get(0) <= 0) {
				CausticaMod.LOGGER.warn("HDR: failed to read swapchain formats during recreation: {}",
						formatsResult);
				this.caustica$pqForcedFallback =
						this.caustica$colorSpace == VK_COLOR_SPACE_HDR10_ST2084_EXT && !caustica$pqWanted();
				return;
			}
			formats.limit(Math.min(formats.capacity(), count.get(0)));

			VkSurfaceFormatKHR pq = caustica$findPq(formats);
			VkSurfaceFormatKHR sdr = caustica$findSdr(formats);
			CausticaConfig.Rt.Hdr.setSwapchainPqAvailable(pq != null);
			boolean usePq = caustica$pqWanted() && pq != null;
			if (!usePq && sdr == null && pq != null) {
				// Extremely unusual, but safer than destroying the only viable presentation path.
				CausticaMod.LOGGER.warn("HDR: surface exposes PQ but no compatible native-SDR format; "
						+ "keeping the PQ swapchain and embedding SDR content");
				usePq = true;
				this.caustica$pqForcedFallback = true;
			}
			if (usePq) {
				this.swapchainImageFormat = pq.format();
				this.caustica$colorSpace = VK_COLOR_SPACE_HDR10_ST2084_EXT;
			} else {
				if (sdr == null) {
					CausticaMod.LOGGER.warn("HDR: surface exposes no compatible SDR or PQ format during recreation");
					this.caustica$pqForcedFallback =
							this.caustica$colorSpace == VK_COLOR_SPACE_HDR10_ST2084_EXT && !caustica$pqWanted();
					return;
				}
				this.swapchainImageFormat = sdr.format();
				this.caustica$colorSpace = 0;
			}
			CausticaMod.LOGGER.info("HDR: recreating swapchain as {} (format={}, colorSpace={})",
					usePq ? "PQ" : "native SDR", this.swapchainImageFormat,
					usePq ? "HDR10_ST2084" : "SRGB_NONLINEAR");
		}
	}

	@Unique
	private static boolean caustica$pqWanted() {
		return CausticaConfig.Rt.Hdr.ENABLED.value()
				&& RtComposite.enabled()
				&& RtDeviceBringup.isRtReady()
				&& !RtComposite.INSTANCE.hasFailed();
	}

	@Unique
	private static VkSurfaceFormatKHR caustica$findPq(VkSurfaceFormatKHR.Buffer formats) {
		for (int i = 0; i < formats.limit(); i++) {
			VkSurfaceFormatKHR f = formats.get(i);
			if (f.colorSpace() == VK_COLOR_SPACE_HDR10_ST2084_EXT) {
				return f;
			}
		}
		return null;
	}

	@Unique
	private static VkSurfaceFormatKHR caustica$findSdr(VkSurfaceFormatKHR.Buffer formats) {
		for (int i = 0; i < formats.limit(); i++) {
			VkSurfaceFormatKHR f = formats.get(i);
			if (f.colorSpace() == 0 && (f.format() == 37 || f.format() == 44)) {
				return f;
			}
		}
		return null;
	}

	/** Replace the hardcoded {@code imageColorSpace(0)} with the PQ color space when one was selected. */
	@ModifyArg(method = "configure",
			at = @At(value = "INVOKE",
					target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;imageColorSpace(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;"),
			index = 0)
	private int caustica$overrideColorSpace(int original) {
		return this.caustica$colorSpace != 0 ? this.caustica$colorSpace : original;
	}

	/**
	 * Reserve enough swapchain images for the FG batch within surface limits. Chain Reflex latency state
	 * into pNext without disturbing any existing extension chain; restore pNext before leaving the stack scope.
	 */
	@Redirect(method = "configure",
			at = @At(value = "INVOKE",
					target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkCreateSwapchainKHR(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"))
	private int caustica$createSwapchainWithReflex(VkDevice device, VkSwapchainCreateInfoKHR pCreateInfo,
			VkAllocationCallbacks pAllocator, LongBuffer pSwapchain) {
		long origNext = pCreateInfo.pNext();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkSurfaceCapabilitiesKHR caps = VkSurfaceCapabilitiesKHR.calloc(stack);
			int result = KHRSurface.vkGetPhysicalDeviceSurfaceCapabilitiesKHR(device.getPhysicalDevice(),
					pCreateInfo.surface(), caps);
			if (result != VK10.VK_SUCCESS) {
				return result;
			}
			caustica$fgSurfaceMinimumImages = caps.minImageCount();
			RtDlssFg.INSTANCE.setSurfaceFrameLimits(caps.minImageCount(), caps.maxImageCount());
			if (RtDlssFg.enabled()) {
				// All generated images are acquired before MC submits or presents the real image.
				// Reserve the surface minimum as well, or a high MFG count can wait on its own batch.
				pCreateInfo.minImageCount(DlssSettings.requiredSwapchainImages(pCreateInfo.minImageCount(),
						caps.minImageCount(), caps.maxImageCount(), RtDlssFg.INSTANCE.plannedMultiFrameCount()));
			}
			if (RtDeviceBringup.reflexEnabled()) {
				VkSwapchainLatencyCreateInfoNV latency = VkSwapchainLatencyCreateInfoNV.calloc(stack).sType$Default();
				latency.pNext(origNext);
				latency.latencyModeEnable(true);
				pCreateInfo.pNext(latency.address());
			}
			return KHRSwapchain.vkCreateSwapchainKHR(device, pCreateInfo, pAllocator, pSwapchain);
		} finally {
			pCreateInfo.pNext(origNext);
		}
	}

	/**
	 * Publish active PQ swapchain state and reapply per-swapchain HDR metadata, FG image limits, and
	 * Reflex sleep-mode configuration once {@code configure()} has successfully created the swapchain.
	 */
	@Inject(method = "configure", at = @At("TAIL"))
	private void caustica$applySwapchainExtensionState(GpuSurface.Configuration config, CallbackInfo ci) {
		boolean pqActive = this.swapchain != 0L && this.caustica$colorSpace == VK_COLOR_SPACE_HDR10_ST2084_EXT;
		if (!pqActive) caustica$releasePqPresenter();
		CausticaConfig.Rt.Hdr.setSwapchainPqActive(pqActive);
		CausticaConfig.Rt.Hdr.setSwapchainPqForcedFallback(pqActive && this.caustica$pqForcedFallback);
		caustica$applyHdrMetadataIfNeeded();
		RtDlssFg.INSTANCE.setSwapchainFrameLimit(this.swapchainImages.size(), caustica$fgSurfaceMinimumImages);
		if (RtDeviceBringup.reflexEnabled()) {
			RtReflex.INSTANCE.applySleepMode(this.device.vkDevice(), this.swapchain);
		}
		// DLSS-FG diagnostic: MAILBOX/IMMEDIATE present modes let a later present silently replace/skip an
		// earlier queued-but-not-yet-scanned-out one, which would drop FG's generated frame before the
		// display ever shows it — even though our vkQueuePresentKHR call itself reports success. FIFO is the
		// only mode that guarantees every queued present gets its own vblank. Log once per (re)configure so
		// this is checkable without guessing at the in-game V-Sync setting.
		if (dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg.enabled()) {
			CausticaMod.LOGGER.info("DLSS-FG: swapchain present mode = {} (FIFO required for generated frames "
					+ "to actually display; MAILBOX/IMMEDIATE will silently drop them — enable V-Sync if not FIFO)",
					config.presentMode());
		}
	}

	/**
	 * Emit PRESENT_START/END markers around the real frame's present and, when
	 * {@code VK_KHR_present_id} is enabled, chain a {@code VkPresentIdKHR} onto it so the marker's
	 * {@code presentID} correlates with this exact present call. The FG-generated extra presents
	 * ({@link RtFramePresenter}) are deliberately NOT marked/present-id'd — Reflex paces/measures the real
	 * frame only. No-op passthrough unless Reflex has successfully applied sleep mode for this swapchain.
	 */
	@Redirect(method = "present",
			at = @At(value = "INVOKE",
					target = "Lorg/lwjgl/vulkan/KHRSwapchain;vkQueuePresentKHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkPresentInfoKHR;)I"))
	private int caustica$presentWithReflex(VkQueue queue, VkPresentInfoKHR presentInfo) {
		boolean reflexActive = RtReflex.enabled() && this.swapchain == RtReflex.INSTANCE.appliedSwapchain();
		if (!reflexActive) {
			return KHRSwapchain.vkQueuePresentKHR(queue, presentInfo);
		}
		VkDevice vkDevice = this.device.vkDevice();
		long presentId = RtReflex.INSTANCE.consumePresentId();
		RtReflex.INSTANCE.marker(vkDevice, this.swapchain, RtReflex.MARKER_RENDERSUBMIT_END, presentId);
		RtReflex.INSTANCE.marker(vkDevice, this.swapchain, RtReflex.MARKER_PRESENT_START, presentId);
		int result;
		if (RtDeviceBringup.presentIdEnabled()) {
			long origNext = presentInfo.pNext();
			try (MemoryStack stack = MemoryStack.stackPush()) {
				VkPresentIdKHR vkPresentId = VkPresentIdKHR.calloc(stack).sType$Default()
						.pNext(origNext)
						.swapchainCount(1)
						.pPresentIds(stack.longs(presentId));
				presentInfo.pNext(vkPresentId.address());
				result = KHRSwapchain.vkQueuePresentKHR(queue, presentInfo);
			} finally {
				presentInfo.pNext(origNext);
			}
		} else {
			result = KHRSwapchain.vkQueuePresentKHR(queue, presentInfo);
		}
		RtReflex.INSTANCE.marker(vkDevice, this.swapchain, RtReflex.MARKER_PRESENT_END, presentId);
		return result;
	}

	/**
	 * HDR present path. When the RT renderer has a fresh PQ image and the swapchain is PQ, composite the
	 * SDR-authored UI and blit the result directly into the swapchain instead of Minecraft's SDR main target.
	 *
	 * <p>Because this cancels {@code blitFromTexture} at HEAD, the normal {@code caustica$presentGeneratedFrames}
	 * TAIL inject below never runs on HDR frames — so DLSS-FG's extra-present step is invoked explicitly here,
	 * right after the real HDR frame is recorded, using the just-composited {@code hdrDisplayImage} (already
	 * UI-composited by {@code presentHdr}) as the interpolation source instead of the SDR main target.
	 */
	@Inject(method = "blitFromTexture", at = @At("HEAD"), cancellable = true)
	private void caustica$presentHdr(CommandEncoderBackend commandEncoder, GpuTextureView textureView, CallbackInfo ci) {
		// The mastering peak is a live option and selects a different baked ACES output LUT without forcing
		// swapchain recreation. Refresh the metadata once when that selected LUT changes.
		caustica$applyHdrMetadataIfNeeded();
		if (this.currentImageIndex < 0) return;
		RtComposite rt = RtComposite.INSTANCE;
		RtHdr.PresentPath path = rt.presentPath();
		if (path == RtHdr.PresentPath.NATIVE_SDR) return;
		VulkanCommandEncoder enc = (VulkanCommandEncoder) commandEncoder;
		long swapchainImage = this.swapchainImages.getLong(this.currentImageIndex);
		long acquireSem = this.acquireSemaphores[this.currentAcquireSemaphore];
		long presentSem = this.presentSemaphores[this.currentImageIndex];
		if (path == RtHdr.PresentPath.HDR_WORLD && rt.presentHdr(enc, swapchainImage, this.swapchainWidth,
				this.swapchainHeight, acquireSem, presentSem)) {
			caustica$presentGeneratedFramesHdr(enc, rt);
			ci.cancel();
			return;
		}
		long sdrView = caustica$vkImageView(textureView);
		if (sdrView == 0L) return;
		if (this.caustica$pqPresenter == null) {
			this.caustica$pqPresenter = new RtPqPresenter(this.device);
		}
		this.caustica$pqPresenter.presentSdr(enc, swapchainImage, this.swapchainWidth, this.swapchainHeight,
				sdrView, acquireSem, presentSem);
		ci.cancel();
	}

	@Unique
	private void caustica$applyHdrMetadataIfNeeded() {
		if (this.caustica$colorSpace != VK_COLOR_SPACE_HDR10_ST2084_EXT
				|| !RtHdr.metadataExtensionEnabled() || this.swapchain == 0L) {
			return;
		}
		int peakNits = CausticaConfig.Rt.Hdr.PEAK_NITS.value();
		if (this.caustica$metadataSwapchain == this.swapchain
				&& this.caustica$metadataPeakNits == peakNits) {
			return;
		}
		if (RtHdr.applyMasteringMetadata(this.device.vkDevice(), this.swapchain, peakNits)) {
			this.caustica$metadataSwapchain = this.swapchain;
			this.caustica$metadataPeakNits = peakNits;
		}
	}

	@Unique
	private static long caustica$vkImageView(GpuTextureView view) {
		return view instanceof com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView v ? v.vkImageView() : 0L;
	}

	/**
	 * DLSS Frame Generation on the native SDR present path: after Minecraft blits the real frame into its
	 * acquired swapchain image (but before {@code present()} shows it), prepare the generated frame(s) into
	 * additional swapchain images via {@link RtFramePresenter} so the display order is generated-then-real.
	 * HDR frames cancel {@code blitFromTexture} at HEAD and invoke {@link #caustica$presentGeneratedFramesHdr}.
	 */
	@Inject(method = "blitFromTexture", at = @At("TAIL"))
	private void caustica$presentGeneratedFrames(CommandEncoderBackend commandEncoder, GpuTextureView textureView, CallbackInfo ci) {
		if (this.currentImageIndex < 0 || !RtFramePresenter.INSTANCE.isActive()) {
			return;
		}
		long srcImage = textureView.texture() instanceof com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture t ? t.vkImage() : 0L;
		long srcView = caustica$vkImageView(textureView);
		if (srcImage == 0L) {
			return;
		}
		int generatedCount = dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg.INSTANCE.effectiveMultiFrameCount();
		RtFramePresenter.INSTANCE.prepareExtraFrames((VulkanCommandEncoder) commandEncoder, this.device,
				this.swapchain, this.swapchainImages, this.presentSemaphores,
				this.swapchainWidth, this.swapchainHeight,
				srcView, srcImage, textureView.getWidth(0), textureView.getHeight(0), generatedCount, false);
	}

	/**
	 * DLSS-FG on the HDR present path: same extra-present mechanism as {@link #caustica$presentGeneratedFrames},
	 * but sourced from the HDR backbuffer ({@link RtComposite#hdrBackbufferView()}/{@code hdrBackbufferImage()})
	 * since HDR frames never reach that TAIL inject (HEAD cancels {@code blitFromTexture} above). No-op if FG
	 * isn't active or the HDR backbuffer isn't available (shouldn't happen right after a successful
	 * {@code presentHdr} call, but mirrors the defensive {@code srcImage == 0L} check in the SDR path).
	 */
	@Unique
	private void caustica$presentGeneratedFramesHdr(VulkanCommandEncoder enc, RtComposite rt) {
		if (this.currentImageIndex < 0 || !RtFramePresenter.INSTANCE.isActive()) {
			return;
		}
		long hdrView = rt.hdrBackbufferView();
		long hdrImage = rt.hdrBackbufferImage();
		int hdrW = rt.hdrBackbufferWidth();
		int hdrH = rt.hdrBackbufferHeight();
		if (hdrImage == 0L || hdrW <= 0 || hdrH <= 0) {
			return;
		}
		int generatedCount = dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg.INSTANCE.effectiveMultiFrameCount();
		RtFramePresenter.INSTANCE.prepareExtraFrames(enc, this.device, this.swapchain, this.swapchainImages,
				this.presentSemaphores, this.swapchainWidth, this.swapchainHeight,
				hdrView, hdrImage, hdrW, hdrH, generatedCount, true);
	}

	// Present the FG-generated frame(s) acquired/recorded at blitFromTexture TAIL — at present() HEAD, after
	// Minecraft.java's encoder.submit() has flushed (so our present semaphores are signaled) and before MC
	// presents the real frame, giving display order generated-then-real.
	@Inject(method = "present", at = @At("HEAD"))
	private void caustica$flushGeneratedPresents(CallbackInfo ci) {
		RtFramePresenter.INSTANCE.flushPendingPresents(this.swapchain, this.presentQueue);
		if (RtFramePresenter.INSTANCE.needsSwapchainRecovery()) {
			// Present the real image normally, then ask Minecraft to configure before its next acquire.
			this.swapchainSuboptimal = true;
		}
	}
}
