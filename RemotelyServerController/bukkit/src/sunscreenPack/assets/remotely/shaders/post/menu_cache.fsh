#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D InSampler, MenuCloseSampler;
#include <remotely:clock.glsl>
layout(location = 0) out vec4 fragColor;

void main() {
    uint view = clockWord(texelFetch(MenuCloseSampler, ivec2(8, 0), 0));
    int offset = view == 1u ? 0 : 450;
    if (gl_FragCoord.y < float(offset) || gl_FragCoord.y >= float(offset + 450)) discard;
    vec2 canvas = vec2(800, 450);
    vec2 screen = vec2(textureSize(InSampler, 0));
    float scale = min(screen.x / canvas.x, screen.y / canvas.y);
    vec2 source = (screen - canvas * scale) * 0.5 + (gl_FragCoord.xy - vec2(0, offset)) * scale;
    fragColor = texelFetch(InSampler, ivec2(source), 0);
}
