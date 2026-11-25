// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh (card VL-8).
#version 460
// Far players (DESIGN.md section 13): six boxes per figure, all built here from gl_VertexID; one instanced draw.
// Instance data comes from com.vista.client.FarPlayers, positions already relative to the camera.

struct Figure {
    vec4 posYaw;   // xyz feet relative to the camera (blocks), w yaw (radians, Minecraft's: 0 faces +Z)
    vec4 pose;     // x state, y walk phase (radians), z walk amount 0..1, w scale (1 = real size)
    uvec4 colours; // RGBA8: head, body, arms, legs
};
layout(std430, binding = 20) readonly buffer Figures { Figure figures[]; };

uniform mat4 viewProj;

out vec3 vColor;
out vec3 vRel;
out float vShade;

// Parts in model pixels (16 = one block): min corner, size, pivot (rotations happen about it).
const vec3 P_MIN[6] = vec3[](vec3(-4, 24, -4), vec3(-4, 12, -2), vec3(-8, 12, -2), vec3(4, 12, -2), vec3(-4, 0, -2), vec3(0, 0, -2));
const vec3 P_SIZE[6] = vec3[](vec3(8, 8, 8), vec3(8, 12, 4), vec3(4, 12, 4), vec3(4, 12, 4), vec3(4, 12, 4), vec3(4, 12, 4));
const vec3 P_PIVOT[6] = vec3[](vec3(0, 24, 0), vec3(0, 12, 0), vec3(-6, 22, 0), vec3(6, 22, 0), vec3(-2, 12, 0), vec3(2, 12, 0));
// Cube: 6 faces x 2 triangles; per face the axis, sign and the corner order.
const ivec2 QUAD[6] = ivec2[](ivec2(0, 0), ivec2(1, 0), ivec2(1, 1), ivec2(0, 0), ivec2(1, 1), ivec2(0, 1));

mat3 rotX(float a) { float c = cos(a), s = sin(a); return mat3(1, 0, 0, 0, c, s, 0, -s, c); }
mat3 rotY(float a) { float c = cos(a), s = sin(a); return mat3(c, 0, -s, 0, 1, 0, s, 0, c); }
mat3 rotZ(float a) { float c = cos(a), s = sin(a); return mat3(c, s, 0, -s, c, 0, 0, 0, 1); }

void main() {
    Figure f = figures[gl_InstanceID];
    int part = gl_VertexID / 36;
    int v = gl_VertexID % 36;
    int face = v / 6;
    ivec2 c = QUAD[v % 6];
    int axis = face >> 1;
    bool pos = (face & 1) == 1;
    // corner of the unit cube: the face's axis fixed, the other two from the quad corner, wound outward
    vec3 u = vec3(0);
    int a1 = (axis + 1) % 3, a2 = (axis + 2) % 3;
    u[axis] = pos ? 1.0 : 0.0;
    u[a1] = float(pos ? c.x : c.y);
    u[a2] = float(pos ? c.y : c.x);
    vec3 n = vec3(0);
    n[axis] = pos ? 1.0 : -1.0;

    int state = int(f.pose.x);
    float swing = sin(f.pose.y) * 0.9 * f.pose.z;
    vec3 p = P_MIN[part] + u * P_SIZE[part];
    mat3 r = mat3(1.0);
    if (part >= 2) {
        bool arm = part < 4;
        bool left = part == 2 || part == 4;
        float s = (left == arm) ? swing : -swing;
        if (state == 5) s = arm ? -0.5 : -1.4;                  // riding: legs forward, hands on the reins
        if (state == 3 || state == 4) s = arm ? (state == 4 ? 0.0 : s * 0.6 - 3.0) : s * 0.3; // swim: arms ahead
        if (state == 2 && arm) s -= 0.4;
        r = rotX(s);
        if (state == 4 && arm) r = rotZ(left ? -0.3 : 0.3);     // elytra: arms back along the sides
    }
    p = r * (p - P_PIVOT[part]) + P_PIVOT[part];
    n = r * n;
    // whole body: sneak leans in and drops, swim and elytra lie flat, sleeping lies on the back
    mat3 body = mat3(1.0);
    float drop = 0.0;
    if (state == 2) { if (part == 1 || part == 0) { p = rotX(0.5) * (p - vec3(0, 12, 0)) + vec3(0, 12, 0); } drop = -3.0; }
    if (state == 3 || state == 4) body = rotX(1.45);
    if (state == 6) body = rotX(-1.5708);
    if (state == 5) drop = -10.0;
    p = body * (p + vec3(0, drop, 0) - vec3(0, (state == 3 || state == 4 || state == 6) ? 6.0 : 0.0, 0));
    n = body * n;
    mat3 yaw = rotY(-f.posYaw.w);
    p = yaw * p;
    n = yaw * n;

    vec3 rel = f.posYaw.xyz + p / 16.0 * f.pose.w;
    uint col = part == 0 ? f.colours.x : part == 1 ? f.colours.y : part < 4 ? f.colours.z : f.colours.w;
    vColor = unpackUnorm4x8(col).rgb;
    vRel = rel;
    vShade = 0.55 + 0.45 * max(dot(normalize(n), normalize(vec3(0.3, 1.0, 0.5))), 0.0);
    gl_Position = viewProj * vec4(rel, 1.0);
}
