#version 330
#extension GL_ARB_separate_shader_objects : require
uniform sampler2D ReadySampler, DrawSampler, ManifestSampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:notice_wire.glsl>
#include <remotely:carrier_quad.glsl>
void main() {
    bool replace = texelFetch(ManifestSampler, ivec2(7,0), 0).r > 0.0;
    gl_Position = carrierQuad(replace || texelFetch(ReadySampler, ivec2(1,0), 0).r > 0.0 && noticeTable() != 0);
}
