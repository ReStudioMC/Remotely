#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:carrier_state.glsl>
uniform sampler2D StageSampler;
uniform sampler2D ReadySampler;
layout(location=0) out vec4 fragColor;

void main() {
    uint action = stateValue(ReadySampler, 1);
    if (action == 0u) discard;
    fragColor = action == 1u ? texelFetch(StageSampler, ivec2(gl_FragCoord.xy), 0) : vec4(0.0);
}
