#version 330 core

layout (location = 0) in vec3 aPosition;

uniform mat4 uProjection;
uniform mat4 uView;
uniform mat4 uModel;

// Place outlines, the sun, the moon and clouds in the world, then project them through the camera.
void main() {
    gl_Position = uProjection * uView * uModel * vec4(aPosition, 1.0);
}
