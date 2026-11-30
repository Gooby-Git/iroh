#version 450
// NR-2 (No-RT cascaded sun shadows), AFTER_ENTITIES on the main colour, as a DELTA on the forward picture (NR-1 design):
// nothing is resolved, so Off identity holds and whatever mods drew stays. Two draws of this shader (pc.mode.x):
//  0 SUBTRACT (blend dst - src): pixels whose front surface is the opaque terrain G-buffer texel (depth unchanged since the
//    terrain phase): src = (1 - fog) * albedo * k (1 - vis) * (L(b, s) - L(b, 0)), exactly the light the shadow removes from
//    the forward albedo x lightmap (deferredReplay's closure);
//  1 MULTIPLY (blend dst * src): entities / block entities drawn over the terrain (depth moved nearer), Distant Terrain and
//    anything else without a texel: src = 1 - (1 - fog) k (1 - vis) (L - L0) / L at the texel's light levels when there is
//    one under the entity, else open sky (block 0, sky 15);
//  2 debug view (-Diroh.deferred.view=shadow): visibility, tinted per cascade.
// L = the vanilla lightmap (bilinear at the interpolated levels, as the forward vertex colour), k = the sun or moon share.
// Cascades: ShadowMath.fit (camera-relative, standard depth, no reverse-Z); bias: normal offset + receiver bias +
// the raster slope bias of ShadowRaster; PCF = rotated Poisson taps of 2x2 gathers, bilinear-weighted; PCSS on HIGH.
#include "vk/gbuffer.glsl"

layout(std430, set = 0, binding = 0) readonly buffer Shadow {
    mat4 casc[4];
    vec4 info[4];   // x texel (world), y receiver bias (depth), z depth range (world), w unused
    vec4 light;     // xyz toward the light, w strength k
    vec4 splits;    // far end of cascades 0..3 along the view axis
    vec4 viewFwd;   // xyz unit view direction (camera-relative), w unused
    vec4 fog;       // vanilla terrain fog: start, end, shape (0 sphere, 1 cylinder), colour alpha
    vec4 lodFog;    // Distant Terrain fog: start, end (end 0 = no LODs: no receive past the vanilla fog end)
    vec4 params;    // x PCF taps, y PCSS (0/1), z cascade size (texels), w kernel radius (texels)
    vec4 nofs;      // normal offset: base, per tan, tan max (shadow texels), w unused
} sh;

layout(set = 0, binding = 1) uniform usampler2D gbuf;
layout(set = 0, binding = 2) uniform sampler2D depth0;   // main depth after the opaque terrain (BEFORE_ENTITIES copy)
layout(set = 0, binding = 3) uniform sampler2D depth1;   // main depth now (AFTER_ENTITIES copy)
layout(set = 0, binding = 4) uniform sampler2D lightmap;
layout(set = 0, binding = 5) uniform sampler2D sm0;
layout(set = 0, binding = 6) uniform sampler2D sm1;
layout(set = 0, binding = 7) uniform sampler2D sm2;
layout(set = 0, binding = 8) uniform sampler2D sm3;

layout(push_constant) uniform P {
    mat4 invViewProj; // camera-relative world from ndc (game projection: clip y up, depth 0..1)
    vec4 size;        // width, height, 1/width, 1/height
    vec4 mode;        // x pass (0 subtract, 1 multiply, 2 view)
} pc;

layout(location = 0) out vec4 fragColor;

const vec2 POISSON[12] = vec2[](
    vec2(-0.326, -0.406), vec2(-0.840, -0.074), vec2(-0.696, 0.457), vec2(-0.203, 0.621),
    vec2(0.962, -0.195), vec2(0.473, -0.480), vec2(0.519, 0.767), vec2(0.185, -0.893),
    vec2(0.507, 0.064), vec2(0.896, 0.412), vec2(-0.322, -0.933), vec2(-0.792, -0.598));

vec4 gather(int c, vec2 uv) {
    if (c == 0) return textureGather(sm0, uv);
    if (c == 1) return textureGather(sm1, uv);
    if (c == 2) return textureGather(sm2, uv);
    return textureGather(sm3, uv);
}

// bilinear-weighted 2x2 comparison around uv: 1 = lit
float tap(int c, vec2 uv, float z) {
    vec4 lit = step(vec4(z), gather(c, uv));
    vec2 f = fract(uv * sh.params.z - 0.5);
    return mix(mix(lit.w, lit.z, f.x), mix(lit.x, lit.y, f.x), f.y);
}

float pcf(int c, vec2 uv, float z, float radiusTexels, mat2 rot) {
    int n = int(sh.params.x);
    float s = 0.0;
    for (int i = 0; i < n; i++)
        s += tap(c, uv + rot * POISSON[i] * (radiusTexels / sh.params.z), z);
    return s / float(n);
}

// PCSS: mean blocker depth in a search disc, penumbra from the receiver-blocker distance (sun disc ~0.02 rad)
float pcss(int c, vec2 uv, float z, mat2 rot) {
    float search = clamp(0.6 / sh.info[c].x, 1.5, 12.0);
    float sum = 0.0, cnt = 0.0;
    for (int i = 0; i < 8; i++) {
        vec4 d = gather(c, uv + rot * POISSON[i] * (search / sh.params.z));
        vec4 b = step(d, vec4(z) - 1e-6); // d < z: blocker
        sum += dot(d, b);
        cnt += b.x + b.y + b.z + b.w;
    }
    if (cnt < 0.5) return 1.0;
    float blocker = sum / cnt;
    float penumbraWorld = max(0.0, z - blocker) * sh.info[c].z * 0.02;
    return pcf(c, uv, z, clamp(penumbraWorld / sh.info[c].x, 1.0, 8.0), rot);
}

float normalOffset(float texel, float nDotL) {
    float c = clamp(abs(nDotL), 1e-3, 1.0);
    float t = min(sh.nofs.z, sqrt(1.0 - c * c) / c);
    return texel * (sh.nofs.x + sh.nofs.y * t);
}

// visibility of camera-relative pos with normal n; -1 in cascade when outside every cascade
float visibility(vec3 pos, vec3 n, bool closedFace, out int cascade) {
    float viewZ = dot(pos, sh.viewFwd.xyz);
    cascade = viewZ < sh.splits.x ? 0 : viewZ < sh.splits.y ? 1 : viewZ < sh.splits.z ? 2 : 3;
    if (viewZ > sh.splits.w) {
        cascade = -1;
        return 1.0;
    }
    float nDotL = dot(n, sh.light.xyz);
    // an axis face turned away from the light: its own block occludes it; faded over ~6 degrees of sun so walls do not
    // flip at noon (the map alone is unreliable at grazing angles)
    float faceVis = closedFace ? smoothstep(-0.08, 0.02, nDotL) : 1.0;
    if (faceVis <= 0.0) return 0.0;
    float a = 6.28318530718 * fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
    mat2 rot = mat2(cos(a), sin(a), -sin(a), cos(a));
    for (int c = cascade; c < 4; c++) {
        vec3 q = pos + n * normalOffset(sh.info[c].x, nDotL);
        vec4 lc = sh.casc[c] * vec4(q, 1.0);
        float margin = (sh.params.w + 2.0) / sh.params.z * 2.0;
        if (any(greaterThan(abs(lc.xy), vec2(1.0 - margin))) || lc.z > 1.0) continue; // past this cascade's box: next
        cascade = c;
        vec2 uv = lc.xy * 0.5 + 0.5;
        float z = lc.z - sh.info[c].y;
        float v = sh.params.y > 0.5 ? pcss(c, uv, z, rot) : pcf(c, uv, z, sh.params.w, rot);
        if (c == 3) v = mix(v, 1.0, smoothstep(0.85 * sh.splits.w, sh.splits.w, viewZ)); // fade out at the far end
        return v * faceVis;
    }
    cascade = -1;
    return 1.0;
}

float fogFactor(float dist, vec2 se, float alpha) {
    if (dist <= se.x) return 0.0;
    return (dist < se.y ? smoothstep(se.x, se.y, dist) : 1.0) * alpha;
}

vec3 lm(vec2 levels) { // vanilla's terrain lookup, at interpolated levels (whole levels are 16 * L of 256)
    return texture(lightmap, clamp(levels * (15.0 * 16.0 / 256.0), vec2(0.5 / 16.0), vec2(15.5 / 16.0))).rgb;
}

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    float d1 = texelFetch(depth1, px, 0).r;
    vec4 hp = pc.invViewProj * vec4(gl_FragCoord.xy * pc.size.zw * 2.0 - 1.0, d1, 1.0);
    vec3 pos = hp.xyz / hp.w;
    vec3 nd = cross(dFdx(pos), dFdy(pos)); // before any discard (whole quads)
    int mode = int(pc.mode.x);
    if (d1 >= 1.0) discard; // sky
    float d0 = texelFetch(depth0, px, 0).r;
    uvec4 gb = texelFetch(gbuf, px, 0);
    uint fl = gbFlags(gb);
    bool valid = (fl & GB_VALID) != 0u;
    bool covered = d1 < d0; // something nearer than the terrain was drawn after the terrain phase
    bool terrain = valid && !covered;
    if ((mode == 0 && !terrain) || (mode == 1 && terrain)) discard;
    float k = sh.light.w;
    vec3 n;
    if (terrain) n = gbGeoNormal(gb);
    else {
        float l = length(nd);
        n = l > 1e-12 ? nd / l : -normalize(pos);
        if (dot(n, pos) > 0.0) n = -n;
    }
    int c;
    float vis = visibility(pos, n, terrain && (fl & GB_AXIS) != 0u, c);
    if (mode == 2) {
        vec3 tint = c == 0 ? vec3(1.0, 0.75, 0.75) : c == 1 ? vec3(0.75, 1.0, 0.75) : c == 2 ? vec3(0.75, 0.75, 1.0) : c == 3 ? vec3(1.0, 1.0, 0.7) : vec3(0.5);
        fragColor = vec4(vec3(0.15 + 0.85 * vis) * tint, 1.0);
        return;
    }
    float drop = k * (1.0 - vis);
    if (drop <= 0.0) discard;
    vec2 levels = valid ? gbLight(gb) : vec2(0.0, 1.0);
    vec3 L = lm(levels), L0 = lm(vec2(levels.x, 0.0));
    float dist = sh.fog.z < 0.5 ? length(pos) : max(length(pos.xz), abs(pos.y));
    float f = fogFactor(dist, sh.fog.xy, sh.fog.w);
    // Distant Terrain: with LODs on, the game's terrain fog is already moved out to the LOD fog (lod.render.LodFog), so the
    // same factor holds for LOD pixels; lodFog stays reserved
    vec3 sky = max(L - L0, vec3(0.0));
    if (mode == 0) fragColor = vec4((1.0 - f) * gbAlbedo(gb) * drop * sky, 0.0);
    else fragColor = vec4(vec3(1.0) - (1.0 - f) * drop * clamp(sky / max(L, vec3(1e-3)), 0.0, 1.0), 1.0);
}
