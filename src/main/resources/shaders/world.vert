#version 330 core

// Each vertex from ChunkMesher or WorldRenderer has three position, two texture and three lighting values.
layout (location = 0) in vec3 aPosition;
layout (location = 1) in vec2 aUv;
// The lighting values store face shading with nearby shadows, sky light and block light, in that order.
layout (location = 2) in vec3 aLight;

uniform mat4 uProjection;
uniform mat4 uView;
uniform mat4 uModel;

out vec2 vUv;
out vec3 vLight;
out vec3 vWorldPos;

// Project the vertex through the camera and pass its world position to the fragment shader.
void main() {
    // Fog uses the distance between this position and the camera in world coordinates.
    vec4 worldPos = uModel * vec4(aPosition, 1.0);
    vUv = aUv;
    vLight = aLight;
    vWorldPos = worldPos.xyz;
    gl_Position = uProjection * uView * worldPos;
}
