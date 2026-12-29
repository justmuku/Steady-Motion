precision highp float;

// Pass 2: apply the packed 3D LUT (2D tiling technique, GLES 2.0 compatible)
// plus manual colour controls, and write to the final destination
// (screen, photo framebuffer or video encoder surface).
varying vec2 vTextureCoord;

uniform sampler2D sTexture;   // intermediate RGBA texture (pass 1 output)
uniform sampler2D sLut;       // tiled 3D LUT packed into a 2D texture
uniform float uLutEnabled;
uniform float uLutIntensity;  // 0 = untouched, 1 = full look
uniform float uIso;           // software ISO gain >= 1.0
uniform float uGamma;         // gamma value
uniform float uContrast;      // contrast amount
uniform float uSaturation;    // saturation amount
uniform float uExposureComp;  // exposure compensation in EV

// 3D LUT geometry (set once per look):
// N = 33 grid points per axis, packed as N blue slices into a 6x6 tile grid.
// Each tile is padded with a 1-texel duplicated edge (tile = N+2) so hardware
// LINEAR filtering never bleeds across tile boundaries.
uniform float uLutSize;      // N (33)
uniform float uLutTileSize;  // N + 2 (35)
uniform float uLutTilesX;
uniform float uLutTilesY;

vec3 lutLookup(vec3 color) {
    float maxIndex = uLutSize - 1.0;
    float imgW = uLutTilesX * uLutTileSize;
    float imgH = uLutTilesY * uLutTileSize;

    // Blue index and fractional part for trilinear interpolation.
    float blue = clamp(color.b, 0.0, 1.0) * maxIndex;
    float slice0 = floor(blue);
    float slice1 = min(slice0 + 1.0, maxIndex);
    float frac = blue - slice0;

    // Tile origins for the two neighbouring blue slices.
    float tileX0 = mod(slice0, uLutTilesX);
    float tileY0 = floor(slice0 / uLutTilesX);
    float tileX1 = mod(slice1, uLutTilesX);
    float tileY1 = floor(slice1 / uLutTilesX);

    // Offset inside a tile, in texel space; the 1.5 skips the padding ring.
    vec2 inner = vec2(clamp(color.r, 0.0, 1.0) * maxIndex,
                      clamp(color.g, 0.0, 1.0) * maxIndex);

    vec2 uv0 = (vec2(tileX0 * uLutTileSize + 1.5, tileY0 * uLutTileSize + 1.5) + inner) / vec2(imgW, imgH);
    vec2 uv1 = (vec2(tileX1 * uLutTileSize + 1.5, tileY1 * uLutTileSize + 1.5) + inner) / vec2(imgW, imgH);

    vec3 c0 = texture2D(sLut, uv0).rgb;
    vec3 c1 = texture2D(sLut, uv1).rgb;
    return mix(c0, c1, frac);
}

void main() {
    vec4 base = texture2D(sTexture, vTextureCoord);
    vec3 c = base.rgb;

    // Exposure compensation (EV).
    c *= exp2(uExposureComp);

    // Software ISO boost: linear gain before tone shaping.
    c *= max(uIso, 1.0);

    // Contrast around mid grey.
    c = (c - 0.5) * uContrast + 0.5;

    // Gamma.
    c = clamp(c, vec3(0.0), vec3(1.0));
    c = pow(c, vec3(1.0 / max(uGamma, 0.05)));

    // Saturation.
    float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));
    c = mix(vec3(luma), c, uSaturation);

    // 3D LUT blended by intensity.
    if (uLutEnabled > 0.5) {
        vec3 lut = lutLookup(c);
        c = mix(c, lut, clamp(uLutIntensity, 0.0, 1.0));
    }

    gl_FragColor = vec4(clamp(c, 0.0, 1.0), base.a);
}
