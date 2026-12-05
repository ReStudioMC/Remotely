#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:carrier_state.glsl>
uniform sampler2D ManifestSampler;
uniform sampler2D TagsSampler;
layout(location=0) out vec4 fragColor;

void main() {
    uint epoch = stateValue(ManifestSampler, 1);
    ivec2 point = ivec2(gl_FragCoord.xy);
    uint drawCount = stateValue(ManifestSampler, 2);
    uvec2 sum = uvec2(0u);
    int first = point.x * 128;
    int end = first < 512 ? min(first + 128, int(drawCount)) : first + 128;
    for (int address = first; address < end; address++) {
        uint tag = stateWord(texelFetch(TagsSampler, tagPoint(address), 0));
        if (tag > epoch || (address < 512 && tag == 0u)) {
            fragColor = vec4(1.0);
            return;
        }
        sum.x += tag;
        if (sum.x < tag) sum.y++;
    }
    fragColor = stateColor(point.y == 0 ? sum.x : sum.y);
}
