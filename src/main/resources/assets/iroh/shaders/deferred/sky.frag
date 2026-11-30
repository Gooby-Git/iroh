#version 450
// NR-1 E_SKY (AFTER_SKY, overworld-like dimensions only): the Navidson-matched look sky over vanilla's (rt_look.glsl
// lookSky: own gradient, sunset band, Henyey-Greenstein glare, hashed stars) plus a sun / moon disc on the look's light
// direction. Near and below the horizon it blends into vanilla's fog colour, which the forward terrain still fogs to, so
// far terrain melts into this sky with no seam.
#include "common.glsl"
layout(location = 0) out vec4 fragColor;

void main() {
    vec3 d = viewDir(ndcOf(gl_FragCoord.xy));
    vec3 s = lookSky(d);
    float ct = dot(d, fr.sunDir.xyz);
    float disc = smoothstep(fr.sunDir.w - 0.00004, fr.sunDir.w + 0.00004, ct);
    s += fr.sunE.rgb * (20.0 * disc);
    vec3 c = lookDisplay(s);
    float band = max(pc.fogColor.a, 1e-3);
    float h = 1.0 - smoothstep(-0.02, band, d.y);
    c = mix(c, pc.fogColor.rgb, h * pc.camPos.w);
    fragColor = vec4(c, 1.0);
}
