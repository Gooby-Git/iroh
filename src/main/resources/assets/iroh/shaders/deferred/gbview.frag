#version 450
// NR-1 debug (-Diroh.deferred.view=albedo|normal|geo|light|relight|material|flags|translucent, WORLD_END): shows a G-buffer
// channel over the picture where the G-buffer is valid. "relight" is the deferred closure check: srgb(albedo) * the
// vanilla lightmap at the stored levels (unfogged), which must look like the forward terrain.
#include "common.glsl"
#include "vk/gbuffer.glsl"
layout(set = 0, binding = 1) uniform usampler2D gbuf;
layout(set = 0, binding = 2) uniform usampler2D gtrans;
layout(set = 0, binding = 3) uniform sampler2D lightmap;
layout(location = 0) out vec4 fragColor;

vec3 hue(uint v) { return vec3(float(v * 2654435761u >> 24), float(v * 2246822519u >> 24), float(v * 3266489917u >> 24)) / 255.0; }

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    int m = int(pc.mode.x);
    if (m == 8) {
        uvec2 t = texelFetch(gtrans, px, 0).xy;
        if (((t.y >> 24) & GB_VALID) == 0u) discard;
        fragColor = vec4(gbUnoct16(t.x) * 0.5 + 0.5, 1.0) * (((t.y >> 16) & 0xFFu) == GB_MEDIUM_WATER ? vec4(0.6, 0.8, 1.0, 1.0) : vec4(1.0));
        return;
    }
    uvec4 gb = texelFetch(gbuf, px, 0);
    uint fl = gbFlags(gb);
    if ((fl & GB_VALID) == 0u) discard;
    vec3 c;
    if (m == 1) c = gbAlbedo(gb);
    else if (m == 2) c = gbShadingNormal(gb) * 0.5 + 0.5;
    else if (m == 3) c = gbGeoNormal(gb) * 0.5 + 0.5;
    else if (m == 4) c = vec3(gbLight(gb), 0.0);
    else if (m == 5) {
        vec2 lv = floor(gbLight(gb) * 15.0 + 0.5) * 16.0; // as sample_lightmap2: whole levels
        vec3 lm = texture(lightmap, clamp(lv / 256.0, vec2(0.5 / 16.0), vec2(15.5 / 16.0))).rgb;
        c = gbAlbedo(gb) * lm;
    }
    else if (m == 6) c = hue(gbMaterial(gb));
    else c = vec3((fl & GB_AXIS) != 0u ? 1.0 : 0.0, (fl & GB_SPRITE) != 0u ? 1.0 : 0.0, (fl & GB_EMISSIVE) != 0u ? 1.0 : 0.0);
    fragColor = vec4(c, 1.0);
}
