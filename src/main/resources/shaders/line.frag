#version 330 core

// WorldRenderer supplies a single color and opacity for each draw call.
uniform vec3 uColor;
uniform float uAlpha;
out vec4 FragColor;

// Apply that color and opacity to every fragment of the outline, sun, moon or cloud layer.
void main() {
    FragColor = vec4(uColor, uAlpha);
}
