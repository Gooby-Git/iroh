#version 330 compatibility
uniform mat4 gbufferModelView, gbufferModelViewInverse, dhProjection;
out vec4 col;
out vec2 lm;
out vec3 nrm;
out vec3 playerPos;
flat out int mat;
void main() {
    vec4 pos = gbufferModelViewInverse * gl_ModelViewMatrix * gl_Vertex; // the player-space position, as packs compute it
    playerPos = pos.xyz;
    gl_Position = dhProjection * gbufferModelView * pos;
    col = gl_Color;
    lm = (gl_TextureMatrix[1] * gl_MultiTexCoord1).xy;
    nrm = gl_Normal;
    mat = dhMaterialId;
}
