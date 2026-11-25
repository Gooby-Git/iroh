#version 330 compatibility
uniform mat4 gbufferModelView, gbufferModelViewInverse, dhProjection;
out vec4 col;
out vec3 playerPos;
flat out int mat;
void main() {
    vec4 pos = gbufferModelViewInverse * gl_ModelViewMatrix * gl_Vertex;
    playerPos = pos.xyz;
    gl_Position = dhProjection * gbufferModelView * pos;
    col = gl_Color;
    mat = dhMaterialId;
}
