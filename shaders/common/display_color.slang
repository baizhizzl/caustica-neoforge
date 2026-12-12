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

// Shaped zero is the joint lower endpoint of the three LUT axes. The output
// transforms have small nonzero first texels that artistic gamma must not lift.
public bool displayBlackShelf(float3 shaped) {
    return all(shaped <= float3(0.0));
}

// Artistic gamma after the view/display transform. Apply the curve to display luminance and scale
// RGB uniformly instead of exponentiating each channel: this lifts shadows/midtones without pulling
// chromaticities toward white. The uniform scale is limited at the display boundary so saturated
// colors preserve their channel ratios instead of clipping individual channels.
static const float3 BT709_LUMA = float3(0.2126, 0.7152, 0.0722);
static const float3 BT2020_LUMA = float3(0.2627, 0.6780, 0.0593);

float3 luminanceGamma(float3 linearDisplayColor, float3 lumaCoefficients, float gamma) {
    float3 color = clamp(linearDisplayColor, 0.0, 1.0);
    float luminance = dot(color, lumaCoefficients);
    if (luminance <= 0.0) {
        return color;
    }

    float adjustedLuminance = pow(luminance, clamp(gamma, 0.1, 5.0));
    float scale = adjustedLuminance / luminance;
    float maxChannel = max(color.r, max(color.g, color.b));
    float gamutLimitedScale = 1.0 / max(maxChannel, 1.0e-8);
    return color * min(scale, gamutLimitedScale);
}

public float3 displayGammaSdr(float3 displayColor, float gamma, bool black) {
    if (black) return float3(0.0);
    float3 code = clamp(displayColor, 0.0, 1.0);
    if (abs(gamma - 1.0) < 1.0e-6) {
        return code;
    }
    return clamp(srgbEncode(luminanceGamma(srgbDecode(code), BT709_LUMA, gamma)), 0.0, 1.0);
}

public float3 displayGammaHdr(float3 pqColor, float gamma, float hdrPeakNits, bool black) {
    if (black) return float3(0.0);
    if (abs(gamma - 1.0) < 1.0e-6) {
        return clamp(pqColor, 0.0, 1.0);
    }
    float peak = max(hdrPeakNits, 1.0);
    float3 normalizedNits = clamp(pqDecode(pqColor) / peak, 0.0, 1.0);
    float3 adjustedNits = peak * luminanceGamma(normalizedNits, BT2020_LUMA, gamma);
    return clamp(pqEncode(adjustedNits), 0.0, 1.0);
}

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
    if (all(sdrColor <= float3(0.0))) return float3(0.0);
    // Uniform half-LSB dither gives stochastic rounding at the rgba8 store.
    // Stay just inside the rounding ties so exact codes remain unchanged.
    float offset = (interleavedNoise(pix) - 0.5) * (0.9999 / 255.0);
    return saturate(sdrColor + offset);
}

public float3 bilinearSrgb(float3 a, float3 b, float3 c, float3 d, float2 weight) {
    return lerp(lerp(srgbDecode(a), srgbDecode(b), weight.x),
                lerp(srgbDecode(c), srgbDecode(d), weight.x), weight.y);
}
