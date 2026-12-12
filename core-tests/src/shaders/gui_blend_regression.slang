// CPU-callable probes of the helpers used by the actual HDR compositor shader.
import gui_blend_math;
import display_color;
import display_detail;

bool rgbNear(float3 actual, float3 expected, float tolerance = 1.0e-5) {
    return all(abs(actual - expected) <= tolerance);
}

bool validUi(float4 ui, float3 background, float3 result) {
    return ui.a >= 0.0 && ui.a <= 1.0
            && all(ui.rgb >= 0.0) && all(ui.rgb <= ui.a)
            && rgbNear(ui.rgb + (1.0 - ui.a) * background, result);
}

export __extern_cpp uint testVignetteAndCrosshair() {
    float3 scene = float3(0.8, 0.4, 0.7);
    float3 vignette = compositeGuiEffect(scene, float3(0.2, 0.8, 0.45), 1.0, GUI_BLEND_MULTIPLY);
    if (!rgbNear(vignette, float3(0.16, 0.32, 0.315))) return 1u;

    // White and partially colored crosshair texels must read the post-vignette scene.
    float3 inverted = compositeGuiEffect(vignette, float3(1.0, 0.0, 0.75), 1.0, GUI_BLEND_INVERT);
    if (!rgbNear(inverted, float3(0.84, 0.32, 0.5925))) return 2u;

    float3 hdr = compositeGuiEffect(float3(40.0, 160.0, 200.0), float3(1.0), 200.0, GUI_BLEND_INVERT);
    return rgbNear(hdr, float3(160.0, 40.0, 0.0)) ? 0u : 4u;
}

export __extern_cpp uint testOrderedClampAndMax() {
    float3 scene = float3(0.3, 0.8, 0.0);
    float3 added = saturate(compositeGuiEffect(scene, float3(0.6, 0.6, 0.3), 1.0, GUI_BLEND_ADD));
    if (!rgbNear(added, float3(0.9, 1.0, 0.3))) return 1u;
    float3 inverted = compositeGuiEffect(added, float3(1.0), 1.0, GUI_BLEND_INVERT);
    if (!rgbNear(inverted, float3(0.1, 0.0, 0.7))) return 2u;
    float3 finalColor = compositeGuiEffect(inverted, float3(0.0, 0.4, 0.6), 1.0, GUI_BLEND_MAX);
    return rgbNear(finalColor, float3(0.1, 0.4, 0.7)) ? 0u : 4u;
}

export __extern_cpp uint testUiReconstructsTranslucencyAndExtremes() {
    float3 scene = float3(0.0, 0.6, 1.0);
    float3 premultiplied = float3(0.315, 0.07, 0.21);
    float3 result = float3(0.315, 0.46, 0.86);
    float4 ui = resolveGuiUi(scene, result, 0.35, 0.0);
    if (!validUi(ui, scene, result)) return 1u;
    if (abs(ui.a - 0.35) > 1.0e-5) return 8u;
    if (!rgbNear(ui.rgb, premultiplied)) return 16u;
    if (any(resolveGuiUi(scene, scene, 0.0, 0.0) != 0.0)) return 2u;
    float4 covered = resolveGuiUi(scene, scene, 0.0, 0.6);
    if (abs(covered.a - 0.6) > 1.0e-5 || !rgbNear(covered.rgb, float3(0.6) * scene)) return 4u;

    scene = float3(0.0, 1.0, 0.5);
    result = float3(0.75, 0.25, 0.5);
    ui = resolveGuiUi(scene, result, 0.0, 0.0);
    return validUi(ui, scene, result) && abs(ui.a - 0.75) < 1.0e-5 ? 0u : 4u;
}

export __extern_cpp uint testUiReconstructsPqAfterLinearHdrCompositing() {
    // ST.2084 code values for world nits (0, 80, 1200) and an authored 40%-opaque
    // overlay of (200, 20, 0) nits. Reconstruction is in PQ, not linear nits.
    float3 scene = float3(0.000000731, 0.4858568, 0.7717115);
    float3 result = float3(0.4858568, 0.4511087, 0.7160714);
    float4 ui = resolveGuiUi(scene, result, 0.4, 0.0);
    if (!validUi(ui, scene, result)) return 1u;
    return ui.a > 0.48 && ui.a < 0.49 ? 0u : 2u;
}

export __extern_cpp uint testDisplayTransforms() {
    float3 code = pqEncode(float3(0.0, 100.0, 10000.0));
    if (!rgbNear(code, float3(0.0, 0.5080784, 1.0), 2.0e-5)) return 1u;
    if (!rgbNear(pqDecode(code), float3(0.0, 100.0, 10000.0), 0.02)) return 2u;
    float3 mid = bilinearSrgb(float3(0.0), float3(1.0), float3(1.0), float3(0.0), float2(0.5));
    if (!rgbNear(mid, float3(0.5))) return 4u;
    if (!rgbNear(mul(BT709_TO_BT2020, mid), mid)) return 8u;
    return rgbNear(srgbEncode(mid), float3(0.735357)) ? 0u : 16u;
}

export __extern_cpp uint testPqDither() {
    float total = 0.0;
    float amplitude = 0.0;
    for (int i = 0; i < 256; ++i) {
        int2 pos = int2(i % 16, i / 16);
        float3 v = ditherPq10Bit(float3(0.5), pos);
        if (any(v != v.xxx) || any(v != ditherPq10Bit(float3(0.5), pos))) return 1u;
        if (any(ditherPq10Bit(float3(0.0), pos) != 0.0)
                || any(ditherPq10Bit(float3(1.0), pos) != 1.0)) return 2u;
        total += v.x - 0.5;
        amplitude = max(amplitude, abs(v.x - 0.5));
    }
    if (amplitude < 0.0004 || amplitude > 0.5 / 1023.0 + 1.0e-7) return 4u;
    return abs(total / 256.0) < 0.00002 ? 0u : 8u;
}

export __extern_cpp uint testDisplayBlack(float look, float sdr, float pq500, float pq1000,
                                          float pq2000, float pq4000) {
    bool black = displayBlackShelf(float3(look));
    if (!black || !(sdr > 0.0 && pq1000 > 0.0)) return 1u;
    float pq[4] = { pq500, pq1000, pq2000, pq4000 };
    const float gamma[4] = { 0.1, 0.5, 1.0, 5.0 };
    for (int i = 0; i < 4; i++) {
        float3 code = displayGammaSdr(float3(sdr), gamma[i], black);
        if (any(ditherSdr8Bit(code, int2(i, 1)) != 0.0)) return 2u;
        for (int j = 0; j < 4; j++) {
            float3 hdr = displayGammaHdr(float3(pq[j]), gamma[i], float(500 << j), black);
            if (any(ditherPq10Bit(hdr, int2(i, j)) != 0.0)) return 4u;
        }
    }
    // An authored lift may be chromatic, even if two channels are still on the zero shelf.
    bool lifted = displayBlackShelf(float3(0.0, 0.01, 0.0));
    if (lifted || !rgbNear(displayGammaSdr(float3(0.25), 1.0, lifted), float3(0.25))) return 8u;
    if (!rgbNear(displayGammaHdr(float3(0.125), 1.0, 1000.0, lifted), float3(0.125))) return 16u;
    if (displayGammaSdr(float3(0.25), 0.5, lifted).x <= 0.25
            || displayGammaHdr(float3(0.125), 0.5, 1000.0, lifted).x <= 0.125) return 32u;
    return 0u;
}

export __extern_cpp uint testSdrDither() {
    float3 solid = float3(0.0, 81.0, 255.0);
    float total = 0.0;
    for (int i = 0; i < 1024; ++i) {
        int2 pos = int2(i % 32, i / 32);
        if (any(ditherSdr8Bit(float3(0.0), pos) != 0.0)) return 8u;
        if (any(round(ditherSdr8Bit(solid / 255.0, pos) * 255.0) != solid)) return 1u;
        float3 code = ditherSdr8Bit(float3(87.25 / 255.0), pos) * 255.0;
        if (any(code != code.xxx) || abs(code.x - 87.25) > 0.50001) return 2u;
        total += round(code.x);
    }
    return abs(total / 1024.0 - 87.25) < 0.01 ? 0u : 4u;
}

export __extern_cpp uint testSharpen() {
    float4 taps = float4(0.3, 0.4, 0.5, 0.6);
    if (sharpenScale(0.5, taps, 0.0) != 1.0) return 1u;
    if (abs(sharpenScale(0.5, taps, 0.001) - 1.0) > 0.0003) return 2u;
    if (sharpenScale(0.5, float4(-1.0, 0.4, 0.5, 0.6), 1.0) != 1.0) return 4u;
    if (abs(sharpenScale(0.00003, float4(0.00003), 1.0) - 1.0) > 1.0e-5) return 8u;
    float previous = 1.0;
    for (int i = 1; i <= 100; ++i) {
        float scale = sharpenScale(0.5, taps, float(i) / 100.0);
        if (!(scale >= previous && scale <= 1.44001)) return 16u;
        previous = scale;
    }
    return previous > 1.05 ? 0u : 32u;
}

export __extern_cpp uint testVibrance() {
    float3 colored = float3(0.95, 0.41, 0.01);
    float3 vivid = vibranceAcesCg(colored, 2.0);
    if (any(vivid < 0.0) || vivid.b > 1.0e-6 || vivid.r <= colored.r) return 1u;
    if (abs(dot(vivid - colored, DISPLAY_AP1_LUMA)) > 1.0e-5) return 2u;
    float hue = (vivid.r - vivid.g) / (vivid.r - vivid.b);
    if (abs(hue - (colored.r - colored.g) / (colored.r - colored.b)) > 1.0e-5) return 4u;
    if (!rgbNear(vibranceAcesCg(float3(1.0, 0.2, 0.0), 2.0), float3(1.0, 0.2, 0.0))) return 8u;
    return rgbNear(vibranceAcesCg(float3(0.0), 2.0), float3(0.0)) ? 0u : 16u;
}

export __extern_cpp uint testPairedTent() {
    // Compare all four basis impulses for each axis, not just a constant image.
    // A separable outer product then covers every source texel of the 2D kernel.
    for (int i = 0; i < 257; ++i) {
        float2 pos = float2(-0.5 + float(i) / 257.0, 3.0 + float(i) / 256.0);
        float2 a, b, w;
        pairedTent(pos, a, b, w);
        float2 f = frac(pos);
        float2 t = a - floor(pos) + 1.0;
        float2 u = b - floor(pos) - 1.0;
        if (any(abs((1.0 - w) * (1.0 - t) - (1.0 - f) * 0.25) > 1.0e-6)) return 1u;
        if (any(abs((1.0 - w) * t - (2.0 - f) * 0.25) > 1.0e-6)) return 2u;
        if (any(abs(w * (1.0 - u) - (1.0 + f) * 0.25) > 1.0e-6)) return 4u;
        if (any(abs(w * u - f * 0.25) > 1.0e-6)) return 8u;
    }
    return 0u;
}
