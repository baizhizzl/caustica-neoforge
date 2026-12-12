// Maps the display-res scene-linear ACEScg RT image to sRGB SDR and, when enabled, PQ/BT.2020 HDR,
// via baked ACES 2.0 display-transform LUTs (see tools/bake_display_lut.py). Tonemap seam: the path tracer and DLSS-RR use scene-linear
// ACEScg; exposure is applied from the compositor-owned 1x1 image right here, followed by contrast-adaptive
// luminance sharpening, bloom, the scene-referred ACES look (LMT), perceptual contrast/vibrance grading,
// and the shared ACES 2.0 output transform for each display.

import display_common;
import display_color;
import display_detail;
import bindings;

[[vk::push_constant]] DisplayPush pc;

// MUST exactly match SHAPER_LO_STOPS/SHAPER_HI_STOPS in tools/bake_display_lut.py -- these are the two
// halves of one shaper function, one run at bake time (Python), one at sample time (here); if they
// drift the LUT fetch reads the wrong shelf of the LUT everywhere, silently.
static const float LUT_SHAPER_LO_STOPS = -12.0;
static const float LUT_SHAPER_HI_STOPS = 12.0;
static const float MID_GREY_ACESCG = 0.18;

float3 shaperEncode(float3 linearColor) {
    float3 stops = log2(max(linearColor, float3(1.0e-6)));
    return clamp((stops - LUT_SHAPER_LO_STOPS) / (LUT_SHAPER_HI_STOPS - LUT_SHAPER_LO_STOPS), 0.0, 1.0);
}

// Edge-aligned LUT: texel 0's centre is uvw=0.0 and texel (lutSize-1)'s centre is uvw=1.0, but a
// sampler's normalized [0,1] domain spans texel *centres* at 0.5/N .. 1-0.5/N by default. Remap into
// that convention; RtToneLut's CLAMP_TO_EDGE then holds the boundary texel for any exposed value
// outside the shaper's +/-12 EV range instead of wrapping. toneLut/hdrToneLut share pc.lutSize;
// the independently sized lookLut passes pc.lookLutSize.
float3 lutTexCoord(float3 uvw, float size) {
    return uvw * ((size - 1.0) / size) + float3(0.5 / size);
}

float3 shaperDecode(float3 shaped) {
    return exp2(lerp(
            float3(LUT_SHAPER_LO_STOPS),
            float3(LUT_SHAPER_HI_STOPS),
            clamp(shaped, 0.0, 1.0)));
}

float3 sampleBloom(int2 outputPixel, uint outputWidth, uint outputHeight) {
    float2 uv = (float2(outputPixel) + 0.5) / float2(outputWidth, outputHeight);
    return bloomImage.SampleLevel(uv, 0.0).rgb;
}

float perceptualLuma(float3 exposedColor) {
    return sqrt(max(dot(exposedColor, DISPLAY_AP1_LUMA), 0.0));
}

// False for +/-Inf AND for NaN: an ordered float comparison against NaN is false, and the magnitude
// bound rejects infinities. (Do not use max() here, which may return the finite operand for a NaN pair.)
bool finiteColor(float3 v) {
    return abs(v.x) < 1.0e30 && abs(v.y) < 1.0e30 && abs(v.z) < 1.0e30;
}

// 16x16 workgroup tile plus a 1-pixel border for 5-tap cross sharpening. Stores perceptual sqrt-luma
// directly (-1.0 sentinel for NaN/Inf) so a 256-thread group issues 324 HDR reads instead of 1,280.
groupshared float tileLuma[18][18];

float sampleTileLuma(int2 coord, int maxX, int maxY, float exposure) {
    int2 clamped = clamp(coord, int2(0, 0), int2(maxX, maxY));
    float3 rawExposed = rtImage[clamped].rgb * exposure;
    if (!finiteColor(rawExposed)) {
        return -1.0;
    }
    return perceptualLuma(max(rawExposed, float3(0.0)));
}

// Contrast-adaptive 5-tap cross sharpening in perceptual sqrt-luminance space. Strictly clamped to the
// 5-tap neighbourhood min/max so DLSS-RR upscaled block textures gain crisp micro-detail with zero
// specular ringing or dark halos, while scaling RGB uniformly to preserve exact ACEScg chromaticity.
float3 sharpenExposedFromTile(uint2 localId, float3 centerExposed, float lC, float strength) {
    uint lx = localId.x + 1u;
    uint ly = localId.y + 1u;
    float lN = tileLuma[ly - 1u][lx];
    float lS = tileLuma[ly + 1u][lx];
    float lW = tileLuma[ly][lx - 1u];
    float lE = tileLuma[ly][lx + 1u];
    return centerExposed * sharpenScale(lC, float4(lN, lS, lW, lE), strength);
}

// Scene-referred filmic log-contrast (pivoted at 18% mid-grey with soft highlight shoulder) and
// luminance-preserving perceptual vibrance, shared identically by SDR and HDR10 PQ output transforms.
float3 gradeSceneAcesCg(float3 color, bool neutralContrast, bool neutralVibrance) {
    if (!finiteColor(color)) {
        return float3(0.0);
    }
    float3 graded = max(color, float3(0.0));
    if (!neutralContrast) {
        float y = dot(graded, DISPLAY_AP1_LUMA);
        if (y > 1.0e-6) {
            float stops = log2(y / MID_GREY_ACESCG);
            float delta = (pc.contrast - 1.0) / (1.0 + 0.06 * stops * stops);
            float yAdjusted = MID_GREY_ACESCG * exp2(stops * (1.0 + delta));
            graded *= yAdjusted / y;
            if (!finiteColor(graded)) {
                return float3(0.0);
            }
        }
    }
    if (!neutralVibrance) {
        graded = vibranceAcesCg(graded, pc.vibrance);
        if (!finiteColor(graded)) {
            return float3(0.0);
        }
    }
    return graded;
}

// Artistic gamma after the view/display transform. Apply the curve to display luminance and scale
// RGB uniformly instead of exponentiating each channel: this lifts shadows/midtones without pulling
// chromaticities toward white. The uniform scale is limited at the display boundary so saturated
// colors preserve their channel ratios instead of clipping individual channels.
static const float3 BT709_LUMA = float3(0.2126, 0.7152, 0.0722);
static const float3 BT2020_LUMA = float3(0.2627, 0.6780, 0.0593);

float3 luminanceGamma(float3 linearDisplayColor, float3 lumaCoefficients) {
    float3 color = clamp(linearDisplayColor, 0.0, 1.0);
    float luminance = dot(color, lumaCoefficients);
    if (luminance <= 0.0) {
        return color;
    }

    float adjustedLuminance = pow(luminance, clamp(pc.gamma, 0.1, 5.0));
    float scale = adjustedLuminance / luminance;
    float maxChannel = max(color.r, max(color.g, color.b));
    float gamutLimitedScale = 1.0 / max(maxChannel, 1.0e-8);
    return color * min(scale, gamutLimitedScale);
}

float3 displayGammaSdr(float3 displayColor) {
    float3 code = clamp(displayColor, 0.0, 1.0);
    if (abs(pc.gamma - 1.0) < 1.0e-6) {
        return code;
    }
    return clamp(srgbEncode(luminanceGamma(srgbDecode(code), BT709_LUMA)), 0.0, 1.0);
}

float3 displayGammaHdr(float3 pqColor) {
    if (abs(pc.gamma - 1.0) < 1.0e-6) {
        return clamp(pqColor, 0.0, 1.0);
    }
    float peak = max(pc.hdrPeakNits, 1.0);
    float3 normalizedNits = clamp(pqDecode(pqColor) / peak, 0.0, 1.0);
    float3 adjustedNits = peak * luminanceGamma(normalizedNits, BT2020_LUMA);
    return clamp(pqEncode(adjustedNits), 0.0, 1.0);
}

// The look LUT already returns log-shaped scene values in the exact domain
// required by BOTH output LUTs. Bypass exp2 -> log2 for neutral grading and
// share the final coordinates even when HDR and SDR are rendered together.
float3 displayCoordinates(float3 exposed, out bool black) {
    bool neutralContrast = abs(pc.contrast - 1.0) <= 1.0e-4;
    bool neutralVibrance = abs(pc.vibrance - 1.0) <= 1.0e-4;
    float3 shaped = shaperEncode(exposed);
    black = all(exposed <= float3(0.0));
    if (pc.lookEnabled != 0) {
        shaped = saturate(lookLut.SampleLevel(lutTexCoord(shaped, pc.lookLutSize), 0.0).rgb);
        // A look may intentionally lift scene black; preserve its authored floor.
        black = false;
    }
    if (!neutralContrast || !neutralVibrance) {
        // Without a look, grade the original unclipped scene, not a shaper round trip.
        float3 linear = pc.lookEnabled != 0 ? shaperDecode(shaped) : exposed;
        float3 graded = gradeSceneAcesCg(linear, neutralContrast, neutralVibrance);
        black = all(graded <= float3(0.0));
        shaped = shaperEncode(graded);
    }
    return lutTexCoord(shaped, pc.lutSize);
}

[shader("compute")]
[numthreads(16, 16, 1)]
void main(uint3 dispatchId : SV_DispatchThreadID, uint3 groupId : SV_GroupID,
          uint3 localId : SV_GroupThreadID, uint groupIndex : SV_GroupIndex) {
    uint w, h;
    outputImage.GetDimensions(w, h);
    if (w == 0u || h == 0u) {
        return;
    }

    int2 pix = int2(dispatchId.xy);
    int maxX = int(w) - 1;
    int maxY = int(h) - 1;
    bool inBounds = pix.x <= maxX && pix.y <= maxY;
    float rawExposure = exposureImage[int2(0, 0)];
    float exposure = (rawExposure > 0.0 && rawExposure < 1.0e30) ? rawExposure : 0.0;
    float strength = clamp(pc.sharpness, 0.0, 1.0);

    float3 baseExposed = float3(0.0);
    float centerLuma = -1.0;
    if (inBounds) {
        float3 rawExposed = rtImage[pix].rgb * exposure;
        if (finiteColor(rawExposed)) {
            baseExposed = max(rawExposed, float3(0.0));
            centerLuma = perceptualLuma(baseExposed);
        }
    }

    float3 exposedAcesCg = baseExposed;
    // Uniform push-constant branch: all 256 threads participate in the haloed tile load + barrier together.
    if (strength > 1.0e-4) {
        int2 tileOrigin = int2(groupId.xy) * 16 - int2(1, 1);
        tileLuma[localId.y + 1u][localId.x + 1u] = inBounds
                ? centerLuma
                : sampleTileLuma(pix, maxX, maxY, exposure);
        if (groupIndex < 68u) {
            uint tx;
            uint ty;
            if (groupIndex < 18u) {
                tx = groupIndex;
                ty = 0u;
            } else if (groupIndex < 36u) {
                tx = groupIndex - 18u;
                ty = 17u;
            } else if (groupIndex < 52u) {
                tx = 0u;
                ty = (groupIndex - 36u) + 1u;
            } else {
                tx = 17u;
                ty = (groupIndex - 52u) + 1u;
            }
            tileLuma[ty][tx] = sampleTileLuma(tileOrigin + int2(int(tx), int(ty)), maxX, maxY, exposure);
        }
        GroupMemoryBarrierWithGroupSync();
        if (inBounds && centerLuma >= 0.0) {
            exposedAcesCg = sharpenExposedFromTile(localId.xy, baseExposed, centerLuma, strength);
        }
    }

    if (!inBounds) {
        return;
    }

    if (pc.bloomStrength > 0.0) {
        float3 bloom = sampleBloom(pix, w, h);
        if (finiteColor(bloom)) {
            exposedAcesCg += max(bloom, float3(0.0)) * pc.bloomStrength;
        }
    }
    bool black;
    float3 coords = displayCoordinates(exposedAcesCg, black);
    float3 sdr = black ? float3(0.0)
            : ditherSdr8Bit(displayGammaSdr(toneLut.SampleLevel(coords, 0.0).rgb), pix);
    outputImage[pix] = float4(sdr, 1.0);

    if (pc.hdrEnabled != 0) {
        float3 pq = displayGammaHdr(hdrToneLut.SampleLevel(coords, 0.0).rgb);
        hdrImage[pix] = float4(ditherPq10Bit(pq, pix), 1.0);
    }
}
