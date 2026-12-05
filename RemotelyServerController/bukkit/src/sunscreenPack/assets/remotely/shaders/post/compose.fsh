#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D InSampler, DropdownSampler;
uniform sampler2D CleanSampler, MenuCloseSampler, MenuCacheSampler;
uniform sampler2D DrawSampler;
uniform sampler2D PointerSampler;
uniform sampler2D CursorSampler;
uniform sampler2D NoticeSampler, CardsSampler, TextureSampler;
#include <remotely:clock.glsl>
uniform sampler2D ClockSampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:notice_wire.glsl>
#include <remotely:quad.glsl>
#include <remotely:notice_paint.glsl>
#include <remotely:dropdown_paint.glsl>
#include <remotely:cursor_wire.glsl>
#include <remotely:cursor_paint.glsl>
#include <remotely:map_wire.glsl>
#include <remotely:map_hover_paint.glsl>
layout(location = 0) out vec4 fragColor;

vec4 notices(vec4 dst, vec2 point, vec2 canvas, int table) {
    int count = min(int(scrollDraw(table)),textureSize(NoticeSampler,0).y);
    for (int i = 0; i < count; i++) {
        int at = noticeEntry(table,i);
        vec2 lo = noticePoint(at + 2), hi = noticePoint(at + 4);
        float time = uintBitsToFloat(scrollWord(texelFetch(NoticeSampler,ivec2(4,i),0)));
        float exit = uintBitsToFloat(scrollWord(texelFetch(NoticeSampler,ivec2(5,i),0)));
        float y = uintBitsToFloat(scrollWord(texelFetch(NoticeSampler, ivec2(8,i),0)));
        vec2 drag = vec2(uintBitsToFloat(scrollWord(texelFetch(NoticeSampler, ivec2(9,i),0))),
                uintBitsToFloat(scrollWord(texelFetch(NoticeSampler, ivec2(10,i),0))));
        vec2 shift = drag + vec2(0, y - lo.y + noticeLift(at, time));
        if (exit >= 0.0 && (lo.x + shift.x >= canvas.x - 5.0 || lo.y + shift.y >= canvas.y - 5.0
                || hi.x + shift.x <= 0.0 || hi.y + shift.y <= 0.0)) continue;
        vec2 source = point - shift;
        if (outside(source,lo-4.0,hi+4.0)) continue;
        uint cache = scrollDraw(at+12);
        vec4 paint;
        if (cache == 0xffffffffu) paint = noticePaint(at, source, int((clientNow(ClockSampler) / 64u) * 25u / 2u));
        else paint = texelFetch(CardsSampler, unsignedPair(cache) + ivec2(floor(source - lo + 4.0)), 0);
        paint *= noticeOpacity(at, time);
        dst = paint + dst * (1.0 - paint.a);
    }
    return dst;
}

vec4 pendingFiles(vec4 color, vec2 point) {
    int menu = int(scrollDraw(9));
    ivec2 size = unsignedPair(scrollDraw(menu + 15));
    if (any(lessThanEqual(size, ivec2(0)))) return color;
    vec2 lo = noticePoint(menu + 7), hi = noticePoint(menu + 9);
    if (outside(point, lo + 1.0, hi - 1.0)) return color;
    vec2 center = (lo + hi) * 0.5;
    vec4 background = dataColor(menu + 13);
    color.rgb = mix(color.rgb, background.rgb, background.a);
    uint began = scrollWord(texelFetch(MenuCloseSampler, ivec2(1,0),0));
    if (began == 0u) return color;
    float phase = float((clientNow(ClockSampler) - (began - 1u)) & 4095u) * (6.283185307 / 4096.0);
    float c = cos(phase), s = sin(phase);
    float diameter = min(10.0, min(hi.x - lo.x, hi.y - lo.y) - 2.0);
    vec2 uv = mat2(c, -s, s, c) * ((point - center) / diameter) + 0.5;
    if (outside(uv, vec2(0), vec2(1))) return color;
    ivec2 pixel = unsignedPair(scrollDraw(menu + 14)) + ivec2(floor(uv * vec2(size)));
    vec4 icon = texelFetch(TextureSampler, pixel, 0);
    return vec4(mix(color.rgb, icon.rgb, icon.a), mix(color.a, 1.0, icon.a));
}

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    uint navigation = scrollWord(texelFetch(MenuCloseSampler, ivec2(3, 0), 0));
    if (navigation == 5u) {
        fragColor = texelFetch(CleanSampler, pixel, 0);
        return;
    }
    fragColor = texelFetch(InSampler, pixel, 0);
    bool pointer = texelFetch(PointerSampler, ivec2(1, 0), 0).r >= 0.5;
    int table = noticeTable();
    if (!pointer && table == 0 && dropdownTable() == 0) return;
    uvec4 tag = uvec4(round(texelFetch(DrawSampler, ivec2(0), 0) * 255.0));
    if (tag != uvec4(82u, 83u, 49u, 0u)) return;
    uvec4 bytes = uvec4(round(texelFetch(DrawSampler, ivec2(1, 0), 0) * 255.0));
    vec2 canvas = vec2(bytes.r | (bytes.g << 8u), bytes.b | (bytes.a << 8u));
    vec2 screen = vec2(textureSize(InSampler, 0));
    float scale = min(screen.x / canvas.x, screen.y / canvas.y);
    vec2 point = (vec2(gl_FragCoord.x, screen.y - gl_FragCoord.y) - (screen - canvas * scale) * 0.5) / scale;
    if (any(lessThan(point, vec2(0))) || any(greaterThanEqual(point, canvas))) return;
    bool cached = navigation == 1u && scrollWord(texelFetch(MenuCloseSampler, ivec2(6,0),0)) == navigation ||
                  (navigation == 2u || navigation == 3u) && scrollWord(texelFetch(MenuCloseSampler, ivec2(7,0),0)) == navigation &&
                  texelFetch(MenuCloseSampler, ivec2(10,0),0) == texelFetch(MenuCloseSampler, ivec2(11,0),0);
    if (cached) {
        int offset = navigation == 1u ? 0 : 450;
        fragColor = texelFetch(MenuCacheSampler, ivec2(int(point.x), offset + 449 - int(point.y)), 0);
    } else if (navigation == 2u) {
        fragColor = pendingFiles(fragColor, point);
    } else {
        fragColor = localDropdowns(fragColor, point);
        if (pointer) fragColor = mapHoverPaint(fragColor, point, canvas);
    }
    if (table != 0) fragColor = notices(fragColor, point, canvas, table);
    int cursor = pointer ? cursorTable() : 0;
    if (cursor != 0) fragColor = cursorLayer(fragColor, point, cursor);
}
