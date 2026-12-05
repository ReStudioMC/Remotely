#version 330
#extension GL_ARB_separate_shader_objects : require
#include <minecraft:globals.glsl>
#include <remotely:clock.glsl>

uniform sampler2D PreviousSampler;
layout(location = 0) out vec4 fragColor;

void main() {
    const uint clientDay = 24000u * 256u;
    uint now = uint(fract(GameTime) * float(clientDay)) % clientDay;
    uint raw = clockWord(texelFetch(PreviousSampler, ivec2(0), 0));
    uint lastStep = clockWord(texelFetch(PreviousSampler, ivec2(2, 0), 0)) >> 16u;
    uint step = raw == 0u ? 0u : (now + clientDay - (raw - 1u)) % clientDay;
    if (step > 5120u) step = lastStep;
    uint field = uint(gl_FragCoord.x);
    uint v = field == 0u ? now + 1u : field == 1u ? clientNow(PreviousSampler) + step : ((step == 0u ? lastStep : step) << 16u) | step;
    fragColor = vec4(v & 255u, (v >> 8u) & 255u, (v >> 16u) & 255u, v >> 24u) / 255.0;
}
