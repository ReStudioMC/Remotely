#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:carrier_state.glsl>
#include <remotely:carrier_quad.glsl>
uniform sampler2D ManifestSampler;
uniform sampler2D SettledSampler;

void main() {
    bool pending = stateValue(ManifestSampler, 7) != 0u || stateValue(ManifestSampler, 1) != stateValue(SettledSampler, 0);
    gl_Position = carrierQuad(pending);
}
