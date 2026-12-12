// Composites the sRGB-authored, premultiplied UI over the PQ/BT.2020 HDR world in linear nits.
import bindings;
import display_color;
import gui_blend_math;

struct PresentPush {
    float uiNits;
    uint mode;
};
[[vk::push_constant]] PresentPush pc;

static const uint GUI_BLEND_MODE_MASK = 0xffu;
static const uint GUI_BLEND_SINGLE_PASS_FLAG = 0x100u;

[shader("compute")]
[numthreads(16, 16, 1)]
void main(uint3 tid : SV_DispatchThreadID) {
    uint width, height;
    outputImage.GetDimensions(width, height);
    if (tid.x >= width || tid.y >= height) return;

    int2 pix = int2(tid.xy);
    uint mode = pc.mode & GUI_BLEND_MODE_MASK;
    bool singlePass = (pc.mode & GUI_BLEND_SINGLE_PASS_FLAG) != 0u;
    float4 ui = sourceImage.Load(int3(pix, 0));
    if (mode == GUI_BLEND_RESOLVE) {
        float coverage = coverageImage.Load(int3(pix, 0)).r;
        resolvedUiImage[pix] = resolveGuiUi(ui.rgb, outputImage[pix].rgb, 0.0, coverage);
        return;
    }
    if ((mode == GUI_BLEND_OVER && ui.a <= 0.0)
            || (mode == GUI_BLEND_MULTIPLY && all(ui.rgb == float3(1.0)))
            || (mode == GUI_BLEND_INVERT && all(ui.rgb == float3(0.0)))
            || ((mode == GUI_BLEND_ADD || mode == GUI_BLEND_MAX) && all(ui.rgb == float3(0.0)))) {
        if (singlePass) {
            resolvedUiImage[pix] = float4(0.0);
        }
        return;
    }
    float3 worldPq = outputImage[pix].rgb;
    float3 worldNits2020 = pqDecode(worldPq);
    float3 blended;
    if (mode == GUI_BLEND_OVER) {
        float3 straight = ui.a > 0.0 ? saturate(ui.rgb / ui.a) : float3(0.0);
        float3 uiNits2020 = mul(BT709_TO_BT2020, srgbDecode(straight) * pc.uiNits);
        blended = worldNits2020 * (1.0 - ui.a) + uiNits2020 * ui.a;
    } else {
        // Evaluate effects directly in linear BT.2020 so out-of-BT.709 HDR world colors are not clipped.
        // Multiply masks are sRGB-encoded transmittance; invert masks hold linear coverage; add/max hold HDR nits.
        float3 mask709 = (mode == GUI_BLEND_ADD || mode == GUI_BLEND_MAX)
                ? srgbDecode(saturate(ui.rgb)) * pc.uiNits
                : (mode == GUI_BLEND_MULTIPLY ? srgbDecode(saturate(ui.rgb)) : saturate(ui.rgb));
        float3 mask2020 = mul(BT709_TO_BT2020, mask709);
        blended = max(compositeGuiEffect(worldNits2020, mask2020, pc.uiNits, mode), 0.0);
    }
    float3 resultPq = saturate(pqEncode(blended));
    if (singlePass) {
        resolvedUiImage[pix] = resolveGuiUi(worldPq, resultPq, ui.a, 0.0);
    }
    outputImage[pix] = float4(resultPq, 1.0);
}
