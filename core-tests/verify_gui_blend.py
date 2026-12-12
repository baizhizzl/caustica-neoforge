"""Run the production HDR compositing helpers on the CPU without a game or GPU."""

from pathlib import Path
import struct

from verify_shader_transport import run_probe


def neutral_floor(path: Path) -> float:
    """Read the actual first CLUT texel, not a rounded constant from the display code."""
    with path.open("rb") as stream:
        magic, version, size, low, high, r, g, b, _ = struct.unpack("<4sIIff4e", stream.read(28))
    if (magic, version, low, high) != (b"CLUT", 1, -12.0, 12.0) or size < 2 or not r == g == b:
        raise ValueError(f"Unexpected LUT or non-neutral black texel: {path}")
    return r


if __name__ == "__main__":
    core_tests = Path(__file__).resolve().parent
    color = core_tests.parent / "src/main/resources/caustica/color"
    floors = (
        neutral_floor(color / "looks/default/lmt.bin"),
        neutral_floor(color / "luts/sdr_aces2_rec709.bin"),
        *(neutral_floor(color / f"luts/hdr_aces2_rec2020_{peak}nit.bin")
          for peak in (500, 1000, 2000, 4000)),
    )
    raise SystemExit(run_probe(
        core_tests / "src/shaders/gui_blend_regression.slang",
        [core_tests.parent / "shaders/pipelines/hdr_composite", core_tests.parent / "shaders/common"],
        {
            "testDisplayTransforms": "PQ reference points and linear-light SDR interpolation",
            "testDisplayBlack": "packaged Look/SDR/PQ black at all peaks and artistic gamma extremes",
            "testSdrDither": "SDR 8-bit rounding preserves exact codes, endpoints and neutral ramps",
            "testSharpen": "continuous detail control, invalid neighbors and near-black flat tiles",
            "testVibrance": "ACEScg luma and hue preserved at the chroma boundary",
            "testPairedTent": "paired bloom filter matches the original tent at arbitrary pixel phases",
            "testPqDither": "stationary bounded 10-bit dither preserves neutral colors and endpoints",
            "testVignetteAndCrosshair": "colored vignette and crosshair in SDR and HDR",
            "testOrderedClampAndMax": "additive saturation, inversion, and max preserve draw order",
            "testUiReconstructsTranslucencyAndExtremes": "premultiplied SDR UI, untouched pixels and extremes",
            "testUiReconstructsPqAfterLinearHdrCompositing": "premultiplied UI reconstructs the PQ backbuffer",
        },
        float_inputs={"testDisplayBlack": floors},
    ))
