#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:carrier_stage.glsl>
layout(location=0) out vec4 fragColor;

void main() {
    ivec2 point = ivec2(gl_FragCoord.xy);
    int tile = (point.y / 8) * 64 + point.x / 16;
    fragColor = stageWord(512 + tile, (point.y % 8) * 16 + point.x % 16);
}
