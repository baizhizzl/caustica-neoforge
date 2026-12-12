// Display transforms shared by the world, the HDR UI compositor and SDR embedding.
float srgbDecodeChannel(float code) {
    return code <= 0.04045 ? code / 12.92 : pow((code + 0.055) / 1.055, 2.4);
}

float srgbEncodeChannel(float linearValue) {
    return linearValue <= 0.0031308
            ? 12.92 * linearValue
            : 1.055 * pow(linearValue, 1.0 / 2.4) - 0.055;
}

public float3 srgbDecode(float3 code) {
    return float3(srgbDecodeChannel(code.r), srgbDecodeChannel(code.g), srgbDecodeChannel(code.b));
}

public float3 srgbEncode(float3 linearColor) {
    return float3(
            srgbEncodeChannel(linearColor.r),
            srgbEncodeChannel(linearColor.g),
            srgbEncodeChannel(linearColor.b));
}

// ST 2084 converts between absolute luminance in nits and normalized PQ code values.
static const float PQ_M1 = 0.1593017578125;
static const float PQ_M2 = 78.84375;
static const float PQ_C1 = 0.8359375;
static const float PQ_C2 = 18.8515625;
static const float PQ_C3 = 18.6875;

public float3 pqDecode(float3 code) {
    float3 p = pow(clamp(code, 0.0, 1.0), float3(1.0 / PQ_M2));
    float3 y = max((p - PQ_C1) / max(PQ_C2 - PQ_C3 * p, float3(1.0e-6)), float3(0.0));
    return pow(y, float3(1.0 / PQ_M1)) * 10000.0;
}

public float3 pqEncode(float3 nits) {
    float3 y = pow(max(nits, float3(0.0)) / 10000.0, float3(PQ_M1));
    return pow((PQ_C1 + PQ_C2 * y) / (1.0 + PQ_C3 * y), float3(PQ_M2));
}

public static const float3x3 BT709_TO_BT2020 = float3x3(
    0.6274039, 0.3292830, 0.0433131,
    0.0690973, 0.9195406, 0.0113612,
    0.0163916, 0.0880132, 0.8955953
);

// A stationary, achromatic offset avoids temporal shimmer and keeps neutral gradients neutral.
float interleavedNoise(int2 pix) {
    return frac(52.9829189 * frac(dot(float2(pix) + 0.5, float2(0.06711056, 0.00583715))));
}

public float3 ditherPq10Bit(float3 code, int2 pix) {
    // Taper at black and white to avoid bias from clipping. The offset is at most half a code step.
    float3 stepSize = min(float3(1.0 / 1023.0), 2.0 * min(code, 1.0 - code));
    return saturate(code + (interleavedNoise(pix) - 0.5) * stepSize);
}

public float3 ditherSdr8Bit(float3 sdrColor, int2 pix) {
    // The first shelf of the baked SDR LUT is a few millionths above black.
    if (all(sdrColor <= float3(1.0e-5))) return float3(0.0);
    // Uniform half-LSB dither gives stochastic rounding at the rgba8 store.
    // Stay inside both rounding ties so exact color codes remain stable.
    float offset = (interleavedNoise(pix) - 0.5) * (0.9999 / 255.0);
    return saturate(sdrColor + offset);
}

public float3 bilinearSrgb(float3 a, float3 b, float3 c, float3 d, float2 weight) {
    return lerp(lerp(srgbDecode(a), srgbDecode(b), weight.x),
                lerp(srgbDecode(c), srgbDecode(d), weight.x), weight.y);
}
