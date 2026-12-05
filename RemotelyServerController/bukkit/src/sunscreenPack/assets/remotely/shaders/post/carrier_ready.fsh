#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:carrier_state.glsl>
uniform sampler2D ManifestSampler;
uniform sampler2D SumsSampler;
uniform sampler2D SettledSampler;
layout(location=0) out vec4 fragColor;

void main() {
    bool action = int(gl_FragCoord.x) == 1;
    bool reset = stateValue(ManifestSampler, 7) != 0u;
    uint previous = reset ? 0u : stateValue(SettledSampler, 0);
    uint epoch = stateValue(ManifestSampler, 1);
    fragColor = stateColor(action ? (reset ? 2u : 0u) : previous);
    if (epoch == 0u || previous == epoch) return;
    uvec2 sum = uvec2(0u);
    for (int group = 0; group < 68; group++) {
        uint high = stateWord(texelFetch(SumsSampler, ivec2(group, 1), 0));
        if (high == 0xffffffffu) return;
        uint low = stateWord(texelFetch(SumsSampler, ivec2(group, 0), 0));
        sum.x += low;
        sum.y += high + uint(sum.x < low);
        if (group == 3 || group == 67) {
            int field = group == 3 ? 3 : 5;
            if (sum != uvec2(stateValue(ManifestSampler, field), stateValue(ManifestSampler, field + 1))) return;
            sum = uvec2(0u);
        }
    }
    fragColor = stateColor(action ? 1u : epoch);
}
