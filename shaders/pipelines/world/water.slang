// Water surface: the wave spectrum (with its analytic time derivative), the normal perturbation it
// drives, and the chromatic wave-refraction caustic term that differentiates the same field. Depends on core.


// Animated surface waves — a directional wave spectrum, gradient-only (the surface stays geometrically
// flat; only the normal tilts). Three things make it read as water rather than animated glass:
//  * Sharp-crested profile: each component is h = a·exp(S·(sin φ − 1)) — peaked crests, wide flat
//    troughs (pure sines look like rolling jelly). Still C∞ smooth with an exact analytic gradient.
//  * Period-quantized deep-water dispersion ω ≈ √(g·k): long swell strides past (λ=14 m → ~4.7 m/s) while short
//    chop flutters nearly in place — wrong relative speeds are the biggest tell of fake water.
//  * Wind + meander: headings spread around a fixed wind direction (tight for the swell, wide for the
//    chop), and the largest components' phase is modulated along their crest (chain-ruled into the
//    gradient) so wavefronts wander instead of ruling straight periodic lines across the sea.
// The domain is world-anchored (see applyWaterWaves) so the pattern is pinned in world space, and the
// caustics differentiate this same field, so they stay in sync with the visible ripples.

import world_common;
import world_core;

public static const float WATER_WAVE_STRENGTH = 0.3;  // slope scale (higher = choppier glints / more broken reflections)
public static const int   WAVE_COUNT = 10;            // λ = 14 m … 0.38 m (each octave 1.5× shorter)
public static const float WAVE_MEANDER = 1.1;         // crest phase-wobble amplitude (rad) on the long components
public float waterWaveLodWeight(float wavelength, float footprint) {
    float cyclesPerPixel = max(footprint, 0.0) / max(wavelength, 1.0e-4);
    return 1.0 - smoothstep(0.25, 0.5, cyclesPerPixel);
}

// Keep the integer anchor separate until the hit is reduced to a nearby 64-block cell.
// Adding the full 0..4095 anchor to a fractional hit first would quantize the short waves.
public struct WaterDomain {
    public float2 cellPhase;
    public float2 localPhase;
};

public WaterDomain waterDomainAt(float2 hitXZ, float2 anchor) {
    float2 anchorCell = round(anchor / 64.0);
    float2 local = hitXZ + (anchor - anchorCell * 64.0);
    float2 cell = round(local / 64.0);
    WaterDomain domain;
    domain.cellPhase = (cell + anchorCell) / 64.0;
    domain.localPhase = (local - cell * 64.0) / 4096.0;
    return domain;
}

// One walk of the wave spectrum, shared by every consumer so the spectrum constants exist once. WITH_DT
// is a generic so the derivative terms are compiled out entirely for callers that only want the
// gradient — the trigonometry is shared, but the chain-rule work is not free.
public void waterWaveSpectrum<let WITH_DT : int>(WaterDomain p, float t, float footprint,
                                          out float2 grad, out float2 gradDt) {
    // RtComposite wraps X/Z every 4096 blocks and time every 3600 seconds.
    // Quantize each original wave vector to the nearest integer turns per tile;
    // round 0.8 * sqrt(g*k) to EVEN turns/hour so the half-speed meander also
    // loops. The meander vector is independently rounded from 0.4 * (-kz, kx).
    // Keep the actual quantized derivatives, including the lateral modulation.
    const float TAU = 6.283185307179586;
    const float3 TURNS[WAVE_COUNT] = {
        float3(259, 135, -962), float3(430, 87, -1178), float3(635, 175, -1442),
        float3(742, 651, -1766), float3(1435, -367, -2164), float3(1539, 1602, -2650),
        float3(3138, 1121, -3246), float3(4790, -1429, -3976), float3(1544, 7338, -4868),
        float3(9513, -6000, -5964)
    };
    const float2 MEANDER[4] = {
        float2(-54, 104), float2(-35, 172), float2(-70, 254), float2(-260, 297)
    };
    const float Q[WAVE_COUNT] = { 0.030, 0.035, 0.042, 0.050, 0.060, 0.065, 0.065, 0.058, 0.048, 0.038 };
    // 4096 / length(TURNS[i].xy), precomputed to keep sqrt out of the loop.
    const float LAMBDA[WAVE_COUNT] = {
        14.02394367, 9.33640222, 6.21856455, 4.14953193, 2.76535027,
        1.84382487, 1.22921084, 0.81942716, 0.54622958, 0.36418290
    };

    // Spatial cells are 1/64 of a tile; clock cells are 1/16 of an hour.
    // Reduce these exact binary fractions before adding the small residual.
    float clockCell = round(t / 225.0);
    float3 cellPhase = float3(p.cellPhase, clockCell / 16.0);
    float3 localPhase = float3(p.localPhase, (t - clockCell * 225.0) / 3600.0);
    grad = float2(0.0, 0.0);
    gradDt = float2(0.0, 0.0);
    for (int i = 0; i < WAVE_COUNT; i++) {
        float lodWeight = waterWaveLodWeight(LAMBDA[i], footprint);
        if (lodWeight <= 0.0) break;
        float3 turns = TURNS[i];
        float ph = TAU * (frac(dot(turns, cellPhase)) + dot(turns, localPhase))
                + 1.7 * float(i) * float(i);
        float2 dph = turns.xy * (TAU / 4096.0);
        float phDt = turns.z * (TAU / 3600.0);     // per real second, speed already baked in
        float2 dphDt = float2(0.0);
        if (i < 4) {
            float3 meander = float3(MEANDER[i], -0.5 * turns.z);
            float wph = TAU * (frac(dot(meander, cellPhase)) + dot(meander, localPhase));
            float2 dw = meander.xy * (TAU / 4096.0);
            float wobble = WAVE_MEANDER * sin(wph);
            float slope = WAVE_MEANDER * cos(wph);
            ph += wobble;
            dph += slope * dw;
            if (WITH_DT != 0) {
                float wphDt = meander.z * (TAU / 3600.0);
                phDt += slope * wphDt;
                dphDt = (-wobble * wphDt) * dw;
            }
        }
        float S = 1.2 + 0.12 * float(i); // crest sharpness: the short chop is choppier
        float sinPh = sin(ph);
        float cosPh = cos(ph);
        float e = exp(S * (sinPh - 1.0));
        // a = Q/k; ∇h = a·S·cos φ·e^{S(sin φ−1)}·∇φ
        float amplitude = lodWeight * (Q[i] * LAMBDA[i] / TAU) * S;
        grad += amplitude * cosPh * e * dph;
        if (WITH_DT != 0) {
            // ∂/∂t of the term above, chain-ruled through φ and ∇φ.
            gradDt += amplitude * e
                    * (phDt * (-sinPh + S * cosPh * cosPh) * dph + cosPh * dphDt);
        }
    }
    grad *= WATER_WAVE_STRENGTH;
    gradDt *= WATER_WAVE_STRENGTH;
}

public float2 waterWaveGrad(WaterDomain p, float t, float footprint) {
    float2 grad, gradDt;
    waterWaveSpectrum<0>(p, t, footprint, grad, gradDt);
    return grad;
}

public float2 waterWaveGrad(WaterDomain p, float t) {
    return waterWaveGrad(p, t, 0.0);
}

// The caller supplies an adjacent, unwrapped previous phase (possibly negative
// at the hour boundary). A local derivative suffices for short frame intervals,
// but fast ripples can rotate through several radians during a long frame.
public void waterWaveGradTemporal(WaterDomain p, float currentT, float previousT, float footprint,
                                  out float2 currentGrad, out float2 previousGrad) {
    float dt = currentT - previousT;
    float2 gradDt;
    waterWaveSpectrum<1>(p, currentT, footprint, currentGrad, gradDt);
    if (dt > 0.020) {
        previousGrad = waterWaveGrad(p, previousT, footprint);
    } else {
        previousGrad = currentGrad - dt * gradDt;
    }
}

// Perturb a (near-)horizontal water surface normal by the wave field. Flowing side faces (|n.y| small)
// keep their flat geometric normal. The domain uses the same world anchor as the caustic field.
// `nGeo` is already oriented toward the viewer, so the
// down-viewed underside (n.y < 0) takes the mirrored slope (-up).
public float3 applyWaterWaves(float3 nGeo, WaterDomain domain, float t, float footprint) {
    if (abs(nGeo.y) < 0.5) return nGeo;
    float2 grad = waterWaveGrad(domain, t, footprint);
    float3 up = normalize(float3(-grad.x, 1.0, -grad.y));
    return nGeo.y >= 0.0 ? up : -up;
}

// Keep a wave-perturbed water normal facing the viewer and reflecting strictly above the geometric
// surface plane so grazing air-side reflections never cross underwater while keeping airMedium().
public float3 clampWaterWaveNormal(float3 nWave, float3 nGeo, float3 rd) {
    float3 vdir = -rd;
    float ndv = dot(nGeo, vdir);
    if (ndv <= 1.0e-4) {
        return nGeo;
    }
    float minRefl = min(0.005, 0.25 * ndv);
    if (dot(nWave, vdir) >= 0.01 && dot(reflect(rd, nWave), nGeo) >= minRefl) {
        return nWave;
    }
    float lo = 0.0;
    float hi = 1.0;
    [unroll]
    for (int i = 0; i < 6; ++i) {
        float mid = 0.5 * (lo + hi);
        float3 cand = normalize(lerp(nGeo, nWave, mid));
        if (dot(cand, vdir) >= 0.01 && dot(reflect(rd, cand), nGeo) >= minRefl) {
            lo = mid;
        } else {
            hi = mid;
        }
    }
    return normalize(lerp(nGeo, nWave, lo));
}

// ---- Water caustics. Light refracting through the waved surface converges/diverges before reaching an
// underwater receiver. Evaluating the wave normal once at each finite-difference corner and refracting
// with Cauchy's dispersion indices for water (n_R = 1.330, n_G = 1.334, n_B = 1.340) produces spectral
// RGB caustics with subtle prismatic fringes along bright fold lines at no extra wave-spectrum cost.
public static const float CAUSTIC_EPS = 0.22; // finite-difference step (m); resolves crisp wave ribbons
public static const float CAUSTIC_MAX = 6.0;  // focusing clamp: keeps fold-line singularities from becoming fireflies
public static const float3 WATER_CAUCHY_INV_IOR = float3(1.0 / 1.330, 1.0 / 1.334, 1.0 / 1.340);

float2 causticLandingNormal(float2 xz, float3 nw, float3 inc, float h, float invIor) {
    float3 rdw = refract(inc, nw, invIor); // air→water: never TIR
    return xz + rdw.xz * (h / max(-rdw.y, 0.05));
}

float causticChannelFocus(float2 base, float2 baseX, float2 baseZ,
                          float3 nw0, float3 nwx, float3 nwz,
                          float3 inc, float h, float invIor) {
    float2 p0 = causticLandingNormal(base, nw0, inc, h, invIor);
    float2 px = causticLandingNormal(baseX, nwx, inc, h, invIor);
    float2 pz = causticLandingNormal(baseZ, nwz, inc, h, invIor);
    float det = abs((px.x - p0.x) * (pz.y - p0.y) - (px.y - p0.y) * (pz.x - p0.x));
    float focus = (CAUSTIC_EPS * CAUSTIC_EPS) / max(det, 1.0e-5);
    return min(focus, CAUSTIC_MAX);
}

public float3 waterCausticSpectral(float3 exitPos, float3 lightDir, float waterDist, float intensity,
                                   float footprint) {
    if (intensity <= 0.0) {
        return float3(1.0, 1.0, 1.0);
    }
    float fade = smoothstep(0.06, 0.18, lightDir.y);
    if (fade <= 0.0) {
        return float3(1.0, 1.0, 1.0);
    }
    ConstPtr<WorldPush> wp = worldPushPtr();
    float h = max(waterDist * lightDir.y, 0.05);
    float t = wp[0].waterParams.w;
    float3 inc = -lightDir;
    // The focus determinant is translation-invariant. Keep its finite-difference
    // corners local and apply their offsets to the same reduced wave domain.
    float2 base = float2(0.0);
    float2 baseX = float2(CAUSTIC_EPS, 0.0);
    float2 baseZ = float2(0.0, CAUSTIC_EPS);
    WaterDomain w0 = waterDomainAt(exitPos.xz, wp[0].waterAnchor.xy);
    WaterDomain wx = w0;
    WaterDomain wz = w0;
    wx.localPhase += baseX / 4096.0;
    wz.localPhase += baseZ / 4096.0;
    // Wavelengths finer than the finite-difference step alias across [base, base + eps] anyway; combine
    // with the caller's ray-cone footprint so distant/deep receivers prune high-frequency chop octaves.
    float causticFootprint = max(CAUSTIC_EPS, footprint);

    float2 g0 = waterWaveGrad(w0, t, causticFootprint);
    float2 gx = waterWaveGrad(wx, t, causticFootprint);
    float2 gz = waterWaveGrad(wz, t, causticFootprint);
    float3 nw0 = normalize(float3(-g0.x, 1.0, -g0.y));
    float3 nwx = normalize(float3(-gx.x, 1.0, -gx.y));
    float3 nwz = normalize(float3(-gz.x, 1.0, -gz.y));

    // fG (the central 1/1.333 refraction focus) is the neutral caustic magnitude for every channel.
    // Only the red/blue dispersion offsets RELATIVE to it are kept, softened by 0.75 so the fringe lives
    // in ACEScg AP1 without cross-talking neutral luminance. When dispersion vanishes (fR == fB == fG),
    // all three channels remain strictly equal and neutral fold lines stay achromatic.
    float fG = causticChannelFocus(base, baseX, baseZ, nw0, nwx, nwz, inc, h, 1.0 / WATER_IOR);
    float fR = causticChannelFocus(base, baseX, baseZ, nw0, nwx, nwz, inc, h, WATER_CAUCHY_INV_IOR.x);
    float fB = causticChannelFocus(base, baseX, baseZ, nw0, nwx, nwz, inc, h, WATER_CAUCHY_INV_IOR.z);
    float3 focus = float3(fG, fG, fG) + float3(fR - fG, 0.0, fB - fG) * 0.75;
    // No artificial dark floor; the final clamp is the only firefly ceiling so a high user intensity
    // cannot bypass CAUSTIC_MAX.
    float3 shaped = max(float3(1.0) + (focus - float3(1.0)) * intensity, float3(0.0));
    shaped = min(shaped, float3(CAUSTIC_MAX));
    return lerp(float3(1.0), shaped, fade);
}

public float3 waterCausticSpectral(float3 exitPos, float3 lightDir, float waterDist, float intensity) {
    return waterCausticSpectral(exitPos, lightDir, waterDist, intensity, CAUSTIC_EPS);
}
