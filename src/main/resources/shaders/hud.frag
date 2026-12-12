#version 330 core

in vec4 vColor;
in vec2 vUV;

uniform sampler2D uAtlas;

out vec4 FragColor;

// Tint the texture with the vertex color.
// For solid shapes the HUD samples a white tile, leaving the vertex color unchanged.
void main() {
    FragColor = texture(uAtlas, vUV) * vColor;
}
