#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:carrier_integrity.glsl>
uniform sampler2D ManifestSampler;
uniform sampler2D TagsSampler;
layout(location=0) out vec4 fragColor;

void main() {
    ivec2 point = ivec2(gl_FragCoord.xy);
    int address = point.y * 512 + point.x;
    fragColor = vec4(0.0);
    uint session = stateValue(ManifestSampler, 0);
    if (session == 0u || !carrierPresent(address) || inputWord(address, 2) != session) return;
    uint epoch = inputWord(address, 4);
    uint previous = stateValue(ManifestSampler, 7) == 0u ? stateWord(texelFetch(TagsSampler, point, 0)) : 0u;
    if (epoch > previous && epoch <= stateValue(ManifestSampler, 1) && validPage(address, session, epoch)) fragColor = stateColor(epoch);
}
