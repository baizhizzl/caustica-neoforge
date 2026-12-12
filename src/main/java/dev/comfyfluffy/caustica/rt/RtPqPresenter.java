package dev.comfyfluffy.caustica.rt;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.pipeline.RtSdrPresentPipeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkMemoryBarrier2;

/** A PQ-only surface still needs color conversion when RT is unavailable or shut down. */
public final class RtPqPresenter implements AutoCloseable {
    private final VulkanDevice device;
    private RtSdrPresentPipeline pipeline;
    private RtImage scratch;

    public RtPqPresenter(VulkanDevice device) {
        this.device = device;
    }

    static long sampler() {
        return ((VulkanGpuSampler) RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)).vkSampler();
    }

    public void presentSdr(VulkanCommandEncoder enc, long swapchainImage, int width, int height,
                           long sdrView, long acquireSem, long presentSem) {
        if (pipeline == null) pipeline = RtSdrPresentPipeline.create(device.vkDevice());
        if (scratch == null || scratch.width != width || scratch.height != height) {
            RtImage next = RtContext.allocateStorageImage(device.vkDevice(), device.vma(), width, height,
                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT, "SDR to PQ");
            try {
                // Rebinding waits for the old descriptor's submissions before the previous view is freed.
                pipeline.setImages(next.view, sdrView, sampler());
            } catch (Throwable failure) {
                next.destroy();
                throw failure;
            }
            if (scratch != null) scratch.destroy();
            scratch = next;
        } else {
            pipeline.setImages(scratch.view, sdrView, sampler());
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();
            // Every pixel is overwritten. Order the discard after the previous blit and expose GUI writes.
            VkImageMemoryBarrier2.Buffer discard = VkImageMemoryBarrier2.calloc(1, stack).sType$Default()
                    .srcStageMask(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT)
                    .dstStageMask(VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(scratch.image);
            discard.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            VkMemoryBarrier2.Buffer pre = VkMemoryBarrier2.calloc(1, stack).sType$Default()
                    .srcStageMask(VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT).srcAccessMask(VK10.VK_ACCESS_MEMORY_WRITE_BIT)
                    .dstStageMask(VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT).dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, VkDependencyInfo.calloc(stack).sType$Default()
                    .pMemoryBarriers(pre).pImageMemoryBarriers(discard));
            pipeline.dispatch(cmd, width, height, CausticaConfig.Rt.Hdr.uiNits());
            blit(enc, cmd, stack, scratch, swapchainImage, width, height, acquireSem, presentSem);
        }
    }

    @Override
    public void close() {
        if (pipeline == null && scratch == null) return;
        RtContext.waitIdle(device.vkDevice());
        if (pipeline != null) pipeline.destroy();
        if (scratch != null) scratch.destroy();
        pipeline = null;
        scratch = null;
    }

    /** Both PQ paths submit exactly one acquire wait, Y-flipped blit and present signal. */
    static void blit(VulkanCommandEncoder enc, VkCommandBuffer cmd, MemoryStack stack, RtImage src,
                     long swapchainImage, int swapW, int swapH, long acquireSem, long presentSem) {
        // Swapchain UNDEFINED -> TRANSFER_DST: srcStageMask chains with the acquireSem wait stage.
        VkImageMemoryBarrier2.Buffer toDst = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
        toDst.get(0).srcStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                .srcAccessMask(0L)
                .dstStageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_TRANSFER_BIT_KHR)
                .dstAccessMask(KHRSynchronization2.VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
        toDst.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
        VkMemoryBarrier2.Buffer srcVis = VkMemoryBarrier2.calloc(1, stack).sType$Default();
        srcVis.get(0).srcStageMask(VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT).srcAccessMask(VK10.VK_ACCESS_MEMORY_WRITE_BIT)
                .dstStageMask(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT).dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT);
        VkDependencyInfo dep1 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toDst).pMemoryBarriers(srcVis);
        KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep1);

        // Blit PQ (GENERAL) -> swapchain (TRANSFER_DST), Y-flipped like vanilla.
        VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
        region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).srcOffsets(1).set(src.width, src.height, 1); // srcOffsets[0] = (0,0,0) from calloc
        region.get(0).dstOffsets(0).set(0, swapH, 0);
        region.get(0).dstOffsets(1).set(swapW, 0, 1);
        VK10.vkCmdBlitImage(cmd, src.image, VK10.VK_IMAGE_LAYOUT_GENERAL, swapchainImage,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region, VK10.VK_FILTER_NEAREST);

        // Swapchain TRANSFER_DST -> PRESENT_SRC_KHR.
        VkImageMemoryBarrier2.Buffer toPresent = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
        toPresent.get(0).srcStageMask(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT).srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstStageMask(VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT).dstAccessMask(0L)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR)
                .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
        toPresent.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
        VkMemoryBarrier2.Buffer mem2 = VkMemoryBarrier2.calloc(1, stack).sType$Default();
        mem2.get(0).srcStageMask(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT).srcAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                .dstStageMask(VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT).dstAccessMask(VK10.VK_ACCESS_MEMORY_READ_BIT | VK10.VK_ACCESS_MEMORY_WRITE_BIT);
        VkDependencyInfo dep2 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toPresent).pMemoryBarriers(mem2);
        KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep2);

        if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkEndCommandBuffer(PQ present) failed");
        }
        enc.waitSemaphore(acquireSem, 0L, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
        enc.execute(cmd);
        enc.signalSemaphore(presentSem, 0L, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT);
    }
}
