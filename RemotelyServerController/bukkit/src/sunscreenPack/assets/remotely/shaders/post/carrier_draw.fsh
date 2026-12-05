#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:carrier_stage.glsl>
layout(location=0) out vec4 fragColor;

void main() {
    ivec2 point = ivec2(gl_FragCoord.xy);
    int index = point.y * 512 + point.x;
    fragColor = stageWord(index / 128, index % 128);
}
