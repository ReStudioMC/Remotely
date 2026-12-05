#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D DrawSampler;
#include <remotely:scroll_wire.glsl>

void main() {
    const vec2 corners[3] = vec2[3](vec2(-1, -1), vec2(3, -1), vec2(-1, 3));
    int count = 0;
    if ((scrollDraw(2) & 0x10000000u) != 0u) count = int(scrollDraw(int(scrollDraw(4))));
    vec2 corner = corners[gl_VertexIndex];
    corner.y = -1.0 + (corner.y + 1.0) * float((count / 256 + 1) * 4) / 96.0;
    gl_Position = vec4(corner, 0, 1);
}
