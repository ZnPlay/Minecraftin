#version 330 core

// HudRenderer places the center of the screen at zero and its edges at -1 and 1.
layout (location = 0) in vec3 aPosition;
layout (location = 1) in vec4 aColor;
layout (location = 2) in vec2 aUV;

out vec4 vColor;
out vec2 vUV;

// Pass the color and texture coordinates through and keep the HUD fixed as the camera moves.
void main() {
    vColor = aColor;
    vUV = aUV;
    gl_Position = vec4(aPosition, 1.0);
}
