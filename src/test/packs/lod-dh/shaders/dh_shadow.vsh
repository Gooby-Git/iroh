#version 330 compatibility
uniform mat4 shadowModelView, shadowProjection;
void main() {
    gl_Position = gl_ProjectionMatrix * gl_ModelViewMatrix * gl_Vertex;
}
