#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:carrier_state.glsl>
#include <remotely:carrier_quad.glsl>
uniform sampler2D ReadySampler;

void main() {
    gl_Position = carrierQuad(stateValue(ReadySampler, 1) != 0u);
}
