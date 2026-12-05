#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D MenuCloseSampler;
#include <remotely:clock.glsl>

void main() {
    uint view = clockWord(texelFetch(MenuCloseSampler, ivec2(8, 0), 0));
    if (view == 0u) {
        gl_Position = vec4(2.0, 2.0, 0.0, 1.0);
        return;
    }
    vec2 position = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    float y = view == 1u ? -1.0 : 0.0;
    gl_Position = vec4(position.x * 2.0 - 1.0, position.y + y, 0.0, 1.0);
}
