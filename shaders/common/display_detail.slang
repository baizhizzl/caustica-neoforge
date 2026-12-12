// Pure scene/display filters shared with the host-callable regression probes.
// Luminance throughout this module is ACEScg/AP1, not display-referred Rec.709.
public static const float3 DISPLAY_AP1_LUMA = float3(0.27222872, 0.67408177, 0.05368952);

// The center and four cross taps are sqrt(luminance); negative taps denote invalid
// radiance. Limit detail in this domain before returning to linear RGB. Rewriting
// the normalized negative lobe as a difference also keeps a flat tile invariant.
public float sharpenScale(float center, float4 crossLuma, float strength) {
    float lo = min(center, min(min(crossLuma.x, crossLuma.y), min(crossLuma.z, crossLuma.w)));
    float hi = max(center, max(max(crossLuma.x, crossLuma.y), max(crossLuma.z, crossLuma.w)));
    if (lo <= 0.0 || center <= 1.0e-5 || strength <= 0.0) return 1.0;

    // Equivalent to min(normMin, 1 - normMax) / normMax in the shoulder domain,
    // without the subtraction near white. Start at identity rather than -1/8
    // for the first slider step. The strongest lobe is still bounded by 1/4.5.
    float amplitude = sqrt(min(lo, 1.0) / hi);
    float lobe = saturate(strength) * amplitude * (1.0 / 4.5);
    float residual = center - dot(crossLuma, float4(0.25));
    float detail = residual * (4.0 * lobe / (1.0 - 4.0 * lobe));
    float ratio = clamp(center + detail, lo, hi) / center;
    return ratio * ratio;
}

// Move along the original hue ray about an equal-luminance neutral. Stop at the
// first zero channel rather than clipping then rescaling (which rotates hue).
public float3 vibranceAcesCg(float3 color, float vibrance) {
    float y = dot(color, DISPLAY_AP1_LUMA);
    float hi = max(color.r, max(color.g, color.b));
    float lo = min(color.r, min(color.g, color.b));
    float saturation = (hi - lo) / max(hi, 1.0e-4);
    float gain = vibrance >= 1.0
            ? 1.0 + (vibrance - 1.0) * (1.0 - saturation * 0.65)
            : max(vibrance, 0.0);
    // Only divide if the desired gain would actually cross the gamut boundary.
    float distanceToNeutral = y - lo;
    if (gain * distanceToNeutral > y) gain = y / distanceToNeutral;
    return max(float3(y) + (color - float3(y)) * gain, float3(0.0));
}

// For a linearly filtered 1:2:1 tent at coordinate x (texel centers are integers)
// the discrete weights at floor(x) + [-1,0,1,2] are [1-f,2-f,1+f,f]/4.
// Collapse each adjacent pair into one linear lookup. This works at arbitrary
// phases, including odd-size mip transitions and clamp-to-edge borders.
public void pairedTent(float2 x, out float2 left, out float2 right, out float2 rightWeight) {
    float2 base = floor(x);
    float2 f = x - base;
    float2 rightMass = 1.0 + 2.0 * f;
    left = base - (1.0 - f) / (4.0 - rightMass);
    right = base + 1.0 + f / rightMass;
    rightWeight = rightMass * 0.25;
}
