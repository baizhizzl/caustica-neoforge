// Converts Minecraft's complete sRGB/BT.709 SDR frame to a PQ/BT.2020 image at paper white.
import bindings;
import display_color;

struct PresentPush {
    float uiNits;
};
[[vk::push_constant]] PresentPush pc;

[shader("compute")]
[numthreads(16, 16, 1)]
void main(uint3 tid : SV_DispatchThreadID) {
    uint width, height;
    outputImage.GetDimensions(width, height);
    if (tid.x >= width || tid.y >= height) return;

    uint srcWidth, srcHeight;
    sourceImage.GetDimensions(srcWidth, srcHeight);
    if (srcWidth == 0u || srcHeight == 0u) return;

    int2 pix = int2(tid.xy);
    float3 linear709;
    if (width == srcWidth && height == srcHeight) {
        linear709 = srgbDecode(sourceImage.Load(int3(pix, 0)).rgb);
    } else {
        // Interpolate in linear light at pixel centers. Clamp both taps independently at the edges.
        float2 pos = (float2(pix) + 0.5) * float2(srcWidth, srcHeight) / float2(width, height) - 0.5;
        int2 base = int2(floor(pos));
        int2 lo = max(base, int2(0));
        int2 hi = min(base + 1, int2(srcWidth, srcHeight) - 1);
        linear709 = bilinearSrgb(sourceImage.Load(int3(lo, 0)).rgb,
                sourceImage.Load(int3(hi.x, lo.y, 0)).rgb, sourceImage.Load(int3(lo.x, hi.y, 0)).rgb,
                sourceImage.Load(int3(hi, 0)).rgb, frac(pos));
    }
    float3 nits709 = linear709 * pc.uiNits;
    float3 nits2020 = mul(BT709_TO_BT2020, nits709);
    float3 pq = pqEncode(nits2020);
    outputImage[pix] = float4(pq, 1.0);
}
