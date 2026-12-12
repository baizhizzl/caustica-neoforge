package dev.comfyfluffy.caustica.rt;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;

import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg;

import it.unimi.dsi.fastutil.longs.LongList;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;

import java.nio.IntBuffer;
import java.nio.LongBuffer;

/**
 * DLSS Frame Generation present engine. Shows more than one image per rendered frame: the
 * generated frame(s), then the real frame.
 *
 * <p>It hooks Minecraft's frame tail (Minecraft.java: {@code blitFromTexture} → {@code encoder.submit()} →
 * {@code present()}). At {@code blitFromTexture} TAIL it acquires extra swapchain image(s) and records a
 * Y-flipped blit into <em>Minecraft's own command encoder</em> (the persistent singleton), so MC's
 * once-per-frame {@code submit()} flushes our work in the same {@code vkQueueSubmit} that signals the real
 * frame. Sharing that submit ensures the generated-frame present semaphores are signaled before use.
 * Then at {@code present()} HEAD we present the extra
 * image(s) before MC presents the real one, giving display order generated-then-real.
 *
 * <p>The generated frame is {@link RtDlssFg}'s real DLSSG-interpolated output (via
 * {@link RtComposite#fgInterpolate}). Debug and missing-world frames skip generation; a failed
 * interpolation still blits the real frame into the acquired image. Called from both present paths — the normal SDR
 * {@code blitFromTexture} TAIL, and (via {@code hdrBackbuffer=true}) explicitly from inside the HDR present
 * hook, since the HDR/PQ path cancels {@code blitFromTexture} at HEAD and never reaches the TAIL inject.
 * Gated by {@code caustica.rt.fg} (default off).
 */
public final class RtFramePresenter {
    public static final RtFramePresenter INSTANCE = new RtFramePresenter(new RtFgBatch());

    private static final long ACQUIRE_TIMEOUT_NS = 5_000_000_000L;

    private static final long LOG_INTERVAL_NS = 1_000_000_000L;

    private long[] acquireSemaphores = new long[0];
    private int acquireCursor;
    private boolean failed;

    private final RtFgBatch batch;

    // Present-rate diagnostics: real vs generated vkQueuePresentKHR calls per second, independent of MC's own
    // fps counter (which only counts rendered/simulated frames, not our extra presents).
    private long logWindowStartNs;
    private int realFramesInWindow;
    private int generatedFramesInWindow;
    private int interpOkInWindow;
    private int interpFallbackInWindow;

    RtFramePresenter(RtFgBatch batch) {
        this.batch = batch;
    }

    /** Whether FG extra-present should run this frame (enabled, available, in a world). */
    public boolean isActive() {
        return !failed && !batch.needsRecovery() && RtDlssFg.enabled()
                && RtComposite.INSTANCE.canGenerateFrame() && RtDlssFg.INSTANCE.isAvailable()
                && RtDlssFg.INSTANCE.effectiveMultiFrameCount() > 0;
    }

    /** Re-arm extra-frame presentation after an explicit recovery action. */
    public void resetFailureLatch() {
        failed = false;
    }

    public boolean needsSwapchainRecovery() {
        return batch.needsRecovery();
    }

    /** Do not drop live ownership at configure/close HEAD. Retire the pool with its swapchain. */
    public void invalidateSwapchain() {
        batch.finish();
    }

    /**
     * Normally the encoder already owns every acquire wait. If registering the wait itself
     * failed, drain that one signal once, on the same graphics/present queue, before the surface
     * waits for the queue and destroys the old swapchain. No present signal exists for that image.
     */
    public void drainOrphanedAcquire(VkQueue graphics) {
        long sem = batch.unconsumedAcquire();
        if (sem == 0L) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSubmitInfo wait = VkSubmitInfo.calloc(stack).sType$Default()
                    .waitSemaphoreCount(1)
                    .pWaitSemaphores(stack.longs(sem))
                    .pWaitDstStageMask(stack.ints(VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT));
            // Surface hooks run on the render thread. Also serialize with RT's private submissions
            // and device-wide idle calls for as long as its device context exists.
            RtContext ctx = RtContext.currentOrNull();
            synchronized (ctx == null ? this : ctx.deviceQueueHostLock()) {
                RtContext.check(VK10.vkQueueSubmit(graphics, wait, 0L), "vkQueueSubmit(FG acquire drain)");
            }
        }
        batch.waitQueued();
    }

    /** Called only at destroySwapchain RETURN after the surface's queue-idle boundary. */
    public void swapchainRetired(VulkanDevice device) {
        if (!batch.needsRecovery()) return;
        if (batch.unconsumedAcquire() != 0L) {
            throw new IllegalStateException("Cannot retire FG pool before the acquire wait");
        }
        releasePool(device);
        batch.retired();
        RtDlssFg.INSTANCE.requestHistoryReset();
    }

    /**
     * Acquire {@code generatedCount} extra swapchain images and record a Y-flipped blit of {@code srcImage}
     * (the final rendered frame, GENERAL layout) into each, using Minecraft's command encoder {@code enc} so
     * the work rides MC's next {@code submit()}. The presents happen later in {@link #flushPendingPresents}.
     * Blits DLSSG's real interpolated output, or a duplicate of the real frame when the swapchain
     * and source extents transiently differ mid-resize.
     * Each swapchain image is acquired before recording interpolation so that if DLSSG fails mid-batch, the
     * acquired image is still blitted from {@code srcImage} and presented cleanly without leaking swapchain
     * ownership or acquire semaphores.
     *
     * @param hdrBackbuffer whether {@code backbufferView}/{@code srcImage} is the PQ HDR backbuffer
     *     ({@link RtComposite#hdrBackbufferView()}, already UI-composited) rather than the SDR main target —
     *     selects DLSSG's HDR backbuffer format/flag in {@link RtComposite#fgInterpolate}.
     */
    public void prepareExtraFrames(VulkanCommandEncoder enc, VulkanDevice device, long swapchain,
            LongList swapchainImages, long[] presentSemaphores, int swapW, int swapH,
            long backbufferView, long srcImage, int srcW, int srcH, int generatedCount, boolean hdrBackbuffer) {
        if (failed || batch.needsRecovery() || swapchain == 0L || srcImage == 0L || generatedCount <= 0
                || swapW <= 0 || swapH <= 0 || srcW <= 0 || srcH <= 0) {
            return;
        }
        try {
            // Keep enough binary acquire semaphores across multi-frame-in-flight batches (up to 4x-6x MFG)
            // so the ring cursor cannot wrap onto a semaphore still pending on the graphics queue.
            int minSemaphores = Math.max(swapchainImages.size() + 1, generatedCount * 4 + 2);
            if (!batch.begin(swapchain)) return;
            ensureCapacity(device, minSemaphores);
            boolean extentsMatch = swapW == srcW && swapH == srcH;
            if (!extentsMatch) {
                RtDlssFg.INSTANCE.requestHistoryReset();
            }
            for (int i = 0; i < generatedCount; i++) {
                long acquireSem = acquireSemaphores[acquireCursor];
                acquireCursor = (acquireCursor + 1) % acquireSemaphores.length;

                int imageIndex;
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    IntBuffer pIndex = stack.callocInt(1);
                    int r = KHRSwapchain.vkAcquireNextImageKHR(device.vkDevice(), swapchain, ACQUIRE_TIMEOUT_NS, acquireSem, 0L, pIndex);
                    if (r != VK10.VK_SUCCESS && r != KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                        RtDlssFg.INSTANCE.requestHistoryReset();
                        if (r != VK10.VK_TIMEOUT && r != VK10.VK_NOT_READY) {
                            batch.quarantine();
                            if (r != KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
                                RtContext.check(r, "vkAcquireNextImageKHR(FG)");
                            }
                        }
                        return; // the queued prefix still has valid present signals
                    }
                    imageIndex = pIndex.get(0);
                    batch.acquired(imageIndex, acquireSem);
                }

                RtImage interp = null;
                boolean abortRemaining = false;
                if (extentsMatch && !failed) {
                    try {
                        interp = RtComposite.INSTANCE.fgInterpolate(enc, backbufferView, srcImage,
                                swapW, swapH, i + 1, generatedCount, hdrBackbuffer);
                    } catch (Throwable t) {
                        failed = true;
                        abortRemaining = true;
                        CausticaMod.LOGGER.error("DLSS-FG present-record failed; frame generation disabled", t);
                    }
                }
                if (interp != null) {
                    interpOkInWindow++;
                } else {
                    interpFallbackInWindow++;
                }
                long blitSrc = interp != null ? interp.image : srcImage;
                int copyW = Math.min(swapW, interp != null ? interp.width : srcW);
                int copyH = Math.min(swapH, interp != null ? interp.height : srcH);

                long dstImage = swapchainImages.getLong(imageIndex);
                long presentSem = presentSemaphores[imageIndex];
                // Leave interpolation ahead of the swapchain wait. RenderPearl appends the wait
                // as the final operation; once accepted it survives a discarded blit in MC's submit.
                enc.waitSemaphore(acquireSem, 0L, KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
                batch.waitQueued();
                recordBlit(enc, blitSrc, dstImage, copyW, copyH, presentSem);
                batch.queued(presentSem);
                if (abortRemaining) {
                    break;
                }
            }
        } catch (Throwable t) {
            batch.quarantine();
            failed = true;
            CausticaMod.LOGGER.error("DLSS-FG present-record failed; frame generation disabled", t);
        }
    }

    /** Flush only the fully queued prefix before MC presents the real frame. */
    public void flushPendingPresents(long swapchain, VkQueue presentQueue) {
        int presentedThisFrame = 0;
        try {
            if (presentQueue != null && batch.canPresent(swapchain)) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    while (batch.canPresent(swapchain)) {
                        VkPresentInfoKHR present = VkPresentInfoKHR.calloc(stack).sType$Default();
                        present.pWaitSemaphores(stack.longs(batch.signal()));
                        present.swapchainCount(1);
                        present.pSwapchains(stack.longs(swapchain));
                        present.pImageIndices(stack.ints(batch.image()));
                        int result = KHRSwapchain.vkQueuePresentKHR(presentQueue, present);
                        if (result != VK10.VK_SUCCESS && result != KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                            if (result == VK10.VK_ERROR_DEVICE_LOST) {
                                VulkanDiagnostics.reportDeviceLost(presentQueue.getDevice(),
                                        "vkQueuePresentKHR(generated frame)");
                                failed = true;
                            }
                            CausticaMod.LOGGER.warn("DLSS-FG present returned {}; retiring swapchain", result);
                            break;
                        }
                        batch.presented();
                        presentedThisFrame++;
                    }
                }
            }
        } catch (Throwable t) {
            failed = true;
            batch.quarantine();
            CausticaMod.LOGGER.error("DLSS-FG present failed; frame generation disabled", t);
        } finally {
            batch.finish();
        }
        if (RtDlssFg.enabled()) {
            logPresentRate(presentedThisFrame);
        }
    }

    /**
     * Tracks real vs generated {@code vkQueuePresentKHR} calls per second, separate from MC's own fps
     * counter — that counter only reflects simulated/rendered frames (blitFromTexture calls), so it does
     * not reflect extra presents from frame generation. Logged only when {@code caustica.rt.fg} is enabled.
     */
    private void logPresentRate(int generatedThisFrame) {
        realFramesInWindow++;
        generatedFramesInWindow += generatedThisFrame;
        long now = System.nanoTime();
        if (logWindowStartNs == 0L) {
            logWindowStartNs = now;
            return;
        }
        long elapsed = now - logWindowStartNs;
        if (elapsed < LOG_INTERVAL_NS) {
            return;
        }
        double seconds = elapsed / 1.0e9;
        double realFps = realFramesInWindow / seconds;
        double totalFps = (realFramesInWindow + generatedFramesInWindow) / seconds;
        CausticaMod.LOGGER.info(
                "[FG present-rate] real={} gen={} realFps={} totalPresentFps={} configuredMultiFrameCount={} "
                        + "interpOk={} interpFallbackDuplicate={}",
                realFramesInWindow, generatedFramesInWindow,
                String.format("%.1f", realFps), String.format("%.1f", totalFps),
                RtDlssFg.INSTANCE.effectiveMultiFrameCount(), interpOkInWindow, interpFallbackInWindow);
        logWindowStartNs = now;
        realFramesInWindow = 0;
        generatedFramesInWindow = 0;
        interpOkInWindow = 0;
        interpFallbackInWindow = 0;
    }

    private void recordBlit(VulkanCommandEncoder enc, long srcImage, long dstImage, int copyW, int copyH,
            long presentSem) {
        VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Swapchain UNDEFINED -> TRANSFER_DST: srcStageMask chains with the acquireSem wait stage.
            VkImageMemoryBarrier2.Buffer toDst = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toDst.get(0).srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                    .srcAccessMask(0L)
                    .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                    .dstAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(dstImage);
            toDst.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            // Make the source's prior writes visible to the blit read — the world render (duplicate path) or
            // the DLSSG evaluate that wrote the interp image earlier in this same submit (interp path).
            VkMemoryBarrier2.Buffer srcVis = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            srcVis.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(4096L).dstAccessMask(2048L);
            VkDependencyInfo dep1 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toDst).pMemoryBarriers(srcVis);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep1);

            // Blit final frame (GENERAL) -> swapchain (TRANSFER_DST), Y-flipped like vanilla.
            VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
            region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).srcOffsets(1).set(copyW, copyH, 1); // srcOffsets[0] = (0,0,0) from calloc
            region.get(0).dstOffsets(0).set(0, copyH, 0);
            region.get(0).dstOffsets(1).set(copyW, 0, 1);
            VK10.vkCmdBlitImage(cmd, srcImage, VK10.VK_IMAGE_LAYOUT_GENERAL, dstImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region, VK10.VK_FILTER_NEAREST);

            // Swapchain TRANSFER_DST -> PRESENT_SRC_KHR (1000001002).
            VkImageMemoryBarrier2.Buffer toPresent = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toPresent.get(0).srcStageMask(4096L).srcAccessMask(4096L).dstStageMask(65536L).dstAccessMask(0L)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(1000001002)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(dstImage);
            toPresent.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer mem2 = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            mem2.get(0).srcStageMask(4096L).srcAccessMask(2048L).dstStageMask(65536L).dstAccessMask(98304L);
            VkDependencyInfo dep2 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toPresent).pMemoryBarriers(mem2);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep2);
        }
        if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkEndCommandBuffer(fg blit) failed");
        }
        // Its acquire wait is already registered, even on the interpolation fallback path.
        enc.execute(cmd);
        enc.signalSemaphore(presentSem, 0L, 4096L);
    }

    private void ensureCapacity(VulkanDevice device, int semaphoreCount) {
        if (acquireSemaphores.length >= semaphoreCount) {
            return;
        }
        if (acquireSemaphores.length > 0) {
            RtContext.waitIdle(device.vkDevice());
        }
        long[] next = new long[semaphoreCount];
        int created = 0;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSemaphoreCreateInfo sci = VkSemaphoreCreateInfo.calloc(stack).sType$Default();
            LongBuffer p = stack.mallocLong(1);
            for (int i = 0; i < semaphoreCount; i++) {
                if (VK10.vkCreateSemaphore(device.vkDevice(), sci, null, p) != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("vkCreateSemaphore(fg acquire) failed");
                }
                next[i] = p.get(0);
                created = i + 1;
            }
        } catch (Throwable t) {
            for (int i = 0; i < created; i++) {
                VK10.vkDestroySemaphore(device.vkDevice(), next[i], null);
            }
            throw t;
        }
        releasePool(device);
        acquireSemaphores = next;
        acquireCursor = 0;
    }

    /** Destroy the acquire-semaphore pool (device teardown). */
    public void destroy(VulkanDevice device) {
        if (acquireSemaphores.length > 0) {
            drainOrphanedAcquire(device.graphicsQueue().vkQueue());
            RtContext.waitIdle(device.vkDevice());
            releasePool(device);
        }
        batch.retired();
    }

    private void releasePool(VulkanDevice device) {
        for (long sem : acquireSemaphores) {
            if (sem != 0L) {
                VK10.vkDestroySemaphore(device.vkDevice(), sem, null);
            }
        }
        acquireSemaphores = new long[0];
        acquireCursor = 0;
    }
}
