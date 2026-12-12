// CPU-callable probes of the production shader helpers. No GPU resources are reachable from these
// exports, so Slang's LLVM backend can execute them without a Vulkan device or a Minecraft client.
import world_common;
import world_core;
import medium;
import segment;
import math;
import lighting;
import water;

uint cachedRoundTrip(uint flags, float hitT, float ior, float transmission) {
    Payload hit = {};
    packAlbedo(hit, float3(0.125, 0.5, 0.875));
    packNormal(hit, float3(-0.25, 0.5, 0.75));
    if (hitT < 0.0) {
        packSky(hit, float3(360000.0, 120000.0, 65504.0));
    }
    hit.hitT = hitT;
    hit.f0 = half3(0.04h, 0.71h, 0.95h);
    hit.flags = flags;
    hit.roughMetal = packHalf2(float2(0.25, 0.875));
    hit.emissionSss = packHalf2(float2(12000.0, 0.125));
    hit.iorTransmission = packHalf2(float2(ior, transmission));
    float3 exactRd = float3(0.125, -0.25, 0.5);
    float3 restoredRd;
    Payload restored = unpackCachedPrimaryHit(packCachedPrimaryHit(exactRd, hit), restoredRd);
    uint failed = 0u;
    if (any(restoredRd != exactRd)) failed |= 1u;
    if (restored.surface0 != hit.surface0 || restored.surface1 != hit.surface1
            || restored.surface2 != hit.surface2) failed |= 2u;
    if (asuint(restored.hitT) != asuint(hit.hitT)) failed |= 4u;
    if (any(restored.f0 != hit.f0)) failed |= 8u;
    if (restored.flags != hit.flags) failed |= 16u;
    if (restored.roughMetal != hit.roughMetal) failed |= 32u;
    if (restored.emissionSss != hit.emissionSss) failed |= 64u;
    if (restored.iorTransmission != hit.iorTransmission) failed |= 128u;
    return failed;
}

export __extern_cpp uint testCachedPrimaryRoundTrip() {
    if (sizeof(PackedPathSegment) != 48) return 256u;
    uint failed = 0u;
    // Exercise each defined payload flag and every material model, including both sky and hit unions.
    uint allFlags = PAYLOAD_SHOW_CELESTIAL | PAYLOAD_DIELECTRIC_ENTERING
            | (PAYLOAD_EMISSION_SOURCE_MASK << PAYLOAD_EMISSION_SOURCE_SHIFT)
            | PAYLOAD_EMITTER_IN_LIST | PAYLOAD_DYNAMIC_EMITTER;
    for (uint model = MATERIAL_OPAQUE; model <= MATERIAL_DIELECTRIC; ++model) {
        failed |= cachedRoundTrip(allFlags | model, 1234.125, 1.5, 1.0);
        failed |= cachedRoundTrip(model, 0.03125, 1.333, 0.5);
        failed |= cachedRoundTrip(model, -1.0, 1.0, 0.125);
        failed |= cachedRoundTrip(model, 10000.0, 2.4, 0.0001);
        failed |= cachedRoundTrip(model, 1.0, 1.5, 0.0);
    }
    return failed;
}

export __extern_cpp uint testCachedFrostedTransmission() {
    Payload hit = {};
    packAlbedo(hit, float3(0.25, 0.5, 0.75));
    hit.flags = MATERIAL_DIELECTRIC | PAYLOAD_DIELECTRIC_ENTERING;
    hit.roughMetal = packHalf2(float2(0.25, 0.0));
    hit.iorTransmission = packHalf2(float2(1.5, 0.5));
    float3 restoredRd;
    Payload restored = unpackCachedPrimaryHit(
            packCachedPrimaryHit(float3(0.0, 0.0, 1.0), hit), restoredRd);
    float2 optical = unpackHalf2(restored.iorTransmission);
    Medium entered = makeDielectricMedium(false, optical.x, unpackAlbedo(restored), optical.y);
    // Beer-Lambert over one block must reproduce the authored tint times transmission factor.
    float3 transmitted = exp(-entered.extinction);
    return any(abs(transmitted - float3(0.125, 0.25, 0.375)) > float3(1.0e-5)) ? 1u : 0u;
}

export __extern_cpp uint testTerminalCelestialMis() {
    float3 n = float3(0.0, 0.0, 1.0);
    float lightPdf = celestialSquarePdf(n, n, 0.6 * PI / 180.0);
    float bsdfPdf = surfaceBsdfPdf(n, n, n, 0.001, 0.9, false);
    float terminal = surfaceNeeMisWeight(lightPdf, n, n, n, 0.001, 0.9, false, false);
    float continuing = surfaceNeeMisWeight(lightPdf, n, n, n, 0.001, 0.9, false, true);
    if (terminal != 1.0) return 1u;
    // Non-terminal vertices retain the complementary NEE/BSDF partition even for a tight GGX lobe.
    if (!(continuing > 0.0 && continuing < 0.01)) return 2u;
    return abs(continuing + powerHeuristic(bsdfPdf, lightPdf) - 1.0) > 1.0e-6 ? 4u : 0u;
}

export __extern_cpp uint testTerminalStaticEmitterMis() {
    float3 n = float3(0.0, 0.0, 1.0);
    float3 le = float3(1.0, 2.0, 3.0);
    float phatTerminal;
    float3 terminal = evalSampleContrib(n, -n, le, 0.25, float3(0.0), n, n, -n,
            float3(0.0), float3(1.0), 0.1, float3(1.0), false, false, 0.0, phatTerminal);
    // At normal incidence a pure F0=1 GGX lobe has f=1/(4*pi*alpha^2); the emitter area is 1/4.
    float3 expected = le * (1.0 / (16.0 * PI * 0.1 * 0.1));
    if (any(abs(terminal - expected) > expected * 1.0e-5)) return 1u;
    if (abs(phatTerminal - luminance(expected)) > luminance(expected) * 1.0e-5) return 2u;
    float phatContinuing;
    float3 continuing = evalSampleContrib(n, -n, le, 0.25, float3(0.0), n, n, -n,
            float3(0.0), float3(1.0), 0.1, float3(1.0), false, true, 0.0, phatContinuing);
    float wNee = powerHeuristic(staticEmitterMisPdf(1.0, 1.0),
            surfaceBsdfPdf(n, n, n, 0.1, surfaceSpecularProb(float3(0.0), float3(1.0), false), false));
    if (any(abs(continuing - terminal * wNee) > expected * 1.0e-5)) return 4u;
    return abs(phatContinuing - phatTerminal * wNee) > phatTerminal * 1.0e-5 ? 8u : 0u;
}

export __extern_cpp uint testPackRgb9e5AndSegmentRoundTrip() {
    uint failed = 0u;
    // Verify sub-unit dielectric Fresnel reflectance (~0.0204), water extinction (~0.01), and tiny
    // glass extinction (~0.001) round-trip through packRgb9e5 with negative binary exponents intact.
    float3 samples[5] = {
        float3(0.0204, 0.0204, 0.0204),
        float3(0.015, 0.010, 0.008),
        float3(0.001, 0.0005, 0.00025),
        float3(0.9796, 0.5, 0.25),
        float3(123.5, 456.25, 1024.0)
    };
    for (int i = 0; i < 5; ++i) {
        float3 s = samples[i];
        float3 u = unpackRgb9e5(packRgb9e5(s));
        float3 tol = max(s * 0.01, float3(1.0e-6));
        if (any(abs(u - s) > tol)) {
            failed |= (1u << uint(i));
        }
    }
    Medium glass = makeDielectricMedium(false, 1.5, float3(1.0, 1.0, 1.0), 1.0);
    if (isAirMedium(glass)) failed |= 32u;
    if (!isAirMedium(airMedium())) failed |= 64u;
    MediumStack ms = makeMediumStack(makeDielectricMedium(true, WATER_IOR, float3(0.25, 0.55, 0.85), 1.0));
    PathSegment seg = makePathSegment(float3(1.0, 2.0, 3.0), normalize(float3(0.2, -0.4, 0.8)),
            float3(0.0204, 0.0204, 0.0204), ms, 0.01, 0.002, 42u, 1, true, true, 5.5);
    PathSegment rt = unpackPathSegment(packPathSegment(seg, PATH_NO_NEXT));
    if (any(abs(rt.throughput - seg.throughput) > float3(2.0e-4))) failed |= 128u;
    if (any(abs(rt.medium.current.extinction - seg.medium.current.extinction) > float3(1.0e-3))) failed |= 256u;
    return failed;
}

export __extern_cpp uint testSanitizeStoredRadiance() {
    uint failed = 0u;
    float3 normal = sanitizeStoredRadiance(float3(0.25, 12.5, 4096.0));
    if (any(normal != float3(0.25, 12.5, 4096.0))) failed |= 1u;

    float3 clamped = sanitizeStoredRadiance(float3(-1.0, 100000.0, 0.5));
    if (any(clamped != float3(0.0, HALF_MAX, 0.5))) failed |= 2u;

    float nanVal = asfloat(0x7fc00000u);
    float posInf = asfloat(0x7f800000u);
    float negInf = asfloat(0xff800000u);
    if (any(sanitizeStoredRadiance(float3(nanVal, 1.0, 2.0)) != float3(0.0))) failed |= 4u;
    if (any(sanitizeStoredRadiance(float3(1.0, posInf, 2.0)) != float3(0.0))) failed |= 8u;
    if (any(sanitizeStoredRadiance(float3(1.0, 2.0, negInf)) != float3(0.0))) failed |= 16u;
    return failed;
}

export __extern_cpp uint testDielectricBranchingAndWeights() {
    uint failed = 0u;
    float2 split = smoothDielectricBranchWeights(0.25, true);
    if (any(abs(split - float2(0.25, 0.75)) > float2(1.0e-6))) failed |= 1u;

    // Non-TIR wave-tilted water refraction above the geometric plane routes full energy to reflection.
    float2 waveFallback = smoothDielectricBranchWeights(0.77, false);
    if (any(waveFallback != float2(1.0, 0.0))) failed |= 2u;

    float2 fullTransmit = smoothDielectricBranchWeights(0.0, true);
    if (any(fullTransmit != float2(0.0, 1.0))) failed |= 4u;

    // Smooth dielectric mirrors Pass A fallback; frosted dielectric terminates non-TIR wrong-hemisphere samples.
    if (!chooseDielectricReflection(false, false, false, 0.77, 0.9)) failed |= 8u;
    if (chooseDielectricReflection(true, false, false, 0.2, 0.5)) failed |= 16u;
    if (!chooseDielectricReflection(true, false, false, 0.2, 0.1)) failed |= 32u;
    if (!chooseDielectricReflection(true, true, false, 1.0, 0.99)) failed |= 64u;
    return failed;
}

export __extern_cpp uint testSmoothTransmissionStaticEmitterMis() {
    float fullDist = 9.8 + 0.2;
    float bsdfPdf = 0.25;
    float wNee = powerHeuristic(staticEmitterMisPdf(fullDist * fullDist, 1.0), bsdfPdf);
    float wBsdf = powerHeuristic(bsdfPdf, staticEmitterMisPdf(fullDist * fullDist, 1.0));
    return abs(wNee + wBsdf - 1.0) > 1.0e-6 ? 1u : 0u;
}

export __extern_cpp uint testWaterWavePeriod() {
    for (int i = 0; i < 16; ++i) {
        float2 point = float2(-31.375 + float(i) * 23.125, 112.25 - float(i) * 13.375);
        WaterDomain p = waterDomainAt(point, float2(0.0));
        float t = 15.125 * float(i);
        float lod = float(i % 3) * 0.115;
        float2 g, dt, wrapped, wrappedDt;
        waterWaveSpectrum<1>(p, t, lod, g, dt);
        if (!(length(g) < 0.5 && length(dt) < 8.0)) return 1u;
        waterWaveSpectrum<1>(waterDomainAt(point + float2(4096.0, 0.0), float2(0.0)), t, lod, wrapped, wrappedDt);
        if (length(wrapped - g) > 1.0e-5 || length(wrappedDt - dt) > 1.0e-4) return 2u;
        waterWaveSpectrum<1>(waterDomainAt(point - float2(0.0, 4096.0), float2(0.0)), t, lod, wrapped, wrappedDt);
        if (length(wrapped - g) > 1.0e-5 || length(wrappedDt - dt) > 1.0e-4) return 4u;
        waterWaveSpectrum<1>(p, t + 3600.0, lod, wrapped, wrappedDt);
        if (length(wrapped - g) > 1.0e-5 || length(wrappedDt - dt) > 1.0e-4) return 8u;
    }
    return 0u;
}

export __extern_cpp uint testWaterWaveTemporal() {
    const float h = 1.0 / 512.0;
    for (int i = 0; i < 8; ++i) {
        WaterDomain p = waterDomainAt(float2(0.125 * float(i), -2.25), float2(0.0));
        float t = 0.125 * float(i);
        float2 current, previous;
        waterWaveGradTemporal(p, t, t - h, 0.0, current, previous);
        float2 reference = (waterWaveGrad(p, t + h) - waterWaveGrad(p, t - h)) / (2.0 * h);
        if (length(current - waterWaveGrad(p, t)) > 1.0e-5) return 1u;
        if (!(length((current - previous) / h - reference) < 0.0025)) return 2u;
        if (i == 0 && length(reference) < 0.001) return 4u;
    }
    return 0u;
}

export __extern_cpp uint testWaterFractionalRebase() {
    // A terrain rebase by one block changes the ray hit and wrapped anchor
    // simultaneously. Fractional hits must not be rounded at the 4096-block scale.
    for (int i = 0; i < 128; ++i) {
        float2 hit = float2(0.6477 + float(i) * 0.12345, -3.724514 + float(i) * 0.06119);
        float t = 194.739 + float(i) * 0.015;
        WaterDomain a = waterDomainAt(hit, float2(0.0, 0.0));
        WaterDomain b = waterDomainAt(hit + float2(1.0, 1.0), float2(4095.0, 4095.0));
        float2 g, dt, other, otherDt;
        waterWaveSpectrum<1>(a, t, 0.0, g, dt);
        waterWaveSpectrum<1>(b, t, 0.0, other, otherDt);
        if (!(length(g - other) < 1.0e-5 && length(dt - otherDt) < 1.0e-4)) return 1u;
    }
    return 0u;
}

export __extern_cpp uint testWaterPreviousNormal() {
    const float times[4] = { 0.25, 0.10, 1.0 / 30.0, 0.0 };
    const float2 hits[4] = { float2(0.0, 1.75), float2(2.625, 1.8125),
                             float2(6.5, 0.4375), float2(-1.4321, 0.389) };
    for (int i = 0; i < 4; ++i) {
        WaterDomain domain = waterDomainAt(hits[i], float2(0.0));
        float previousT = 12.125 - times[i];
        float2 current, previous;
        waterWaveGradTemporal(domain, 12.125, previousT, 0.0, current, previous);
        if (!(length(current - waterWaveGrad(domain, 12.125)) < 1.0e-6)) return 1u;
        if (!(length(previous - waterWaveGrad(domain, previousT)) < 1.0e-6)) return 2u;
    }
    WaterDomain point = waterDomainAt(float2(8.625, 3.1875), float2(0.0));
    float2 now, prior;
    waterWaveGradTemporal(point, 0.006, -0.010, 0.0, now, prior);
    // The short-interval approximation must track, not zero out, cross-wrap movement.
    if (!(length(prior - now) > 0.005 && length(prior - waterWaveGrad(point, 3599.99)) < 0.002)) return 4u;
    waterWaveGradTemporal(point, 0.006, -0.094, 0.0, now, prior);
    if (!(length(prior - waterWaveGrad(point, -0.094)) < 1.0e-6)) return 8u;
    return 0u;
}
