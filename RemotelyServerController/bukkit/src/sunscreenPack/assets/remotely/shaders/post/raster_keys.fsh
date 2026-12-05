#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D InSampler;
uniform sampler2D HoverSampler;
uniform sampler2D ScrollSampler;
uniform sampler2D TextSampler;
uniform sampler2D AreaSampler;
uniform sampler2D DrawSampler, PaintClockSampler;
#include <remotely:clock.glsl>
layout(location = 0) out vec4 fragColor;

void main() {
    int field = int(gl_FragCoord.x);
    if (field >= 320) fragColor = texelFetch(ScrollSampler, ivec2(field - 320, 3), 0);
    else if (field == 280) {
        uint flags = clockWord(texelFetch(DrawSampler,ivec2(2,0),0));
        uint phase = (flags & 0x02000000u) != 0u ? clientNow(PaintClockSampler) / 85u : 0u;
        fragColor = vec4(phase & 255u, phase >> 8u & 255u, phase >> 16u & 255u, phase >> 24u) / 255.0;
    } else if (field == 0) {
        ivec2 size = textureSize(InSampler, 0);
        fragColor = vec4(size.x & 255, size.x >> 8, size.y & 255, size.y >> 8) / 255.0;
    } else if (field == 1) fragColor = texelFetch(HoverSampler, ivec2(0), 0);
    else if (field == 2) fragColor = texelFetch(HoverSampler, ivec2(3, 0), 0);
    else if (field == 281 && textureSize(HoverSampler, 0).x > 4) fragColor = texelFetch(HoverSampler, ivec2(4, 0), 0);
    else if (field >= 282 && field < 286) fragColor = texelFetch(TextSampler, ivec2(field - 272, 0), 0);
    else if (field >= 280) fragColor = vec4(0);
    else if (field >= 268) fragColor = texelFetch(AreaSampler, ivec2(field - 268, 0), 0);
    else if (field >= 258) fragColor = texelFetch(TextSampler, ivec2(field - 258, 0), 0);
    else fragColor = texelFetch(ScrollSampler, ivec2(field - 2, 0), 0);
}
