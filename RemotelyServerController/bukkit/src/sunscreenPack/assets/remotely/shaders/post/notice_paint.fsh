#version 330
#extension GL_ARB_separate_shader_objects : require
uniform sampler2D DrawSampler, TextureSampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:notice_wire.glsl>
#include <remotely:quad.glsl>
#include <remotely:notice_paint.glsl>
layout(location=0) out vec4 fragColor;

void main() {
    fragColor = vec4(0);
    int table = noticeTable();
    if (table == 0) return;
    vec2 pixel = gl_FragCoord.xy;
    for (int i = 0; i < int(scrollDraw(table)); i++) {
        int at = noticeEntry(table, i);
        uint cache = scrollDraw(at + 12);
        if (cache == 0xffffffffu) continue;
        vec2 local = pixel - vec2(unsignedPair(cache));
        vec2 lo = noticePoint(at + 2), hi = noticePoint(at + 4);
        if (outside(local, vec2(0), ceil(hi - lo) + 8.0)) continue;
        fragColor = noticePaint(at, local + lo - 4.0, 0);
        return;
    }
}
