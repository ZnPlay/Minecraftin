#version 330 core

in vec2 vUv;
// The x component combines face shading with shadows from neighboring blocks.
// The y and z components carry sky light and block light, each ranging from zero to one.
in vec3 vLight;
in vec3 vWorldPos;

uniform sampler2D uAtlas;
// The opaque pass writes depth, so each pixel it keeps must fully cover anything behind it.
// Glass and water keep their original opacity in a separate pass.
uniform bool uOpaquePass;
uniform vec3 uFogColor;
uniform vec3 uCameraPos;
uniform float uFogNear;
uniform float uFogFar;
// WorldRenderer supplies a daylight factor that stays above zero even at night.
uniform float uDayLight;

out vec4 FragColor;

// Shade the block texture with local lighting, then fade distant surfaces into the fog.
void main() {
    vec4 texel = texture(uAtlas, vUv);

    // At a distance, smaller textures can turn thin ladder rungs into partly transparent pixels.
    // A fixed 4-by-4 pattern uses opacity to decide which pixels to keep at full strength.
    // Rejected pixels leave the depth buffer untouched so objects behind the gaps can still appear.
    if (uOpaquePass) {
        const int bayer[16] = int[16](0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5);
        ivec2 pixel = ivec2(gl_FragCoord.xy) & ivec2(3);
        float coverageThreshold = (float(bayer[pixel.y * 4 + pixel.x]) + 0.5) / 16.0;
        if (texel.a <= coverageThreshold) discard;
    } else if (texel.a < 0.05) {
        discard;
    }

    // Scale sky light by the time of day, then choose the brighter of sky light and block light.
    float skyContribution = vLight.y * uDayLight;
    float brightness = max(skyContribution, vLight.z);

    // Give surfaces a warmer tint where block light is stronger than sky light.
    float warmth = clamp(vLight.z - skyContribution, 0.0, 1.0) * 0.35;
    vec3 lightTint = mix(vec3(1.0), vec3(1.0, 0.82, 0.58), warmth);

    // Keep a little light even in dark caves so the player can still see the terrain.
    vec3 litColor = texel.rgb * lightTint * vLight.x * (0.05 + 0.95 * brightness);

    // Increase the fog from zero at the near distance to full coverage at the far distance.
    float distanceToCamera = distance(vWorldPos, uCameraPos);
    float fogFactor = clamp((distanceToCamera - uFogNear) / max(0.001, (uFogFar - uFogNear)), 0.0, 1.0);
    vec3 finalColor = mix(litColor, uFogColor, fogFactor);

    FragColor = vec4(finalColor, uOpaquePass ? 1.0 : texel.a);
}
