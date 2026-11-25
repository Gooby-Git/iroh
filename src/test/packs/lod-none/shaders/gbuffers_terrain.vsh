#version 330 compatibility
out vec4 col;
out vec2 lm;
void main() {
    gl_Position = ftransform();
    col = gl_Color;
    lm = (gl_TextureMatrix[1] * gl_MultiTexCoord1).xy;
}
