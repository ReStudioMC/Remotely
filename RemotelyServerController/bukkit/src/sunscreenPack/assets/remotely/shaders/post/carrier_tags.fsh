#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:carrier_state.glsl>
uniform sampler2D VerifiedSampler;
uniform sampler2D ManifestSampler;
layout(location=0) out vec4 fragColor;

void main() {
    fragColor = texelFetch(VerifiedSampler, ivec2(gl_FragCoord.xy), 0);
    if (fragColor == vec4(0.0) && stateValue(ManifestSampler, 7) == 0u) discard;
}
