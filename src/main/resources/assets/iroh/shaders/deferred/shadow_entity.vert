#version 450
// NR-2: an entity / block entity batch captured during the entity phase (deferred.ShadowCasters), replayed into the near
// cascades: position (float3 at offset 0) and UV0 (float2) of the batch's own vertex format; mvp = cascade x inverse view
// x the batch's model-view (the game's entity vertices are camera-relative before its model-view).
layout(location = 0) in vec3 Position;
layout(location = 1) in vec2 UV0;

layout(push_constant) uniform P {
    mat4 mvp;
    vec4 offset; // w: alpha cutout
} pc;

layout(location = 0) out vec2 texCoord;

void main() {
    gl_Position = pc.mvp * vec4(Position, 1.0);
    texCoord = UV0;
}
