#version 330
#extension GL_ARB_separate_shader_objects : require
uniform sampler2D DrawSampler, PointerSampler, ScrollSampler, PreviousSampler, HoverSampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:area_wire.glsl>
layout(location = 0) out vec4 fragColor;

uint previous(int n) { return areaWord(PreviousSampler, 0, n); }

void main() {
    fragColor = vec4(0);
    if (scrollDraw(0) != 0x315352u || (scrollDraw(2) & 0x01000000u) == 0u) return;
    int table = int(scrollDraw(6)), descriptors = int(scrollDraw(table));
    uint session = scrollDraw(table + 1), ack = scrollDraw(table + 2);
    bool same = (previous(8) & 0x7fffffffu) == session;
    uint serial = same ? previous(7) : ack;
    if (int(ack - serial) > 0) serial = ack;
    vec3 buttons = texelFetch(PointerSampler, ivec2(1,0), 0).rgb;
    bool valid = buttons.r > 0.5 && buttons.b < 0.5;
    bool wasHeld = same ? (previous(8) >> 31u) != 0u : (ack & 1u) != 0u;
    bool held = valid ? (int(round(buttons.g * 255.0)) & 1) != 0 : wasHeld;
    bool changed = valid && held != wasHeld;
    if (changed && held != ((serial & 1u) != 0u)) serial++;
    uvec4 bytes = uvec4(round(texelFetch(PointerSampler, ivec2(0),0) * 255.0));
    vec2 point = vec2((bytes.r << 8u) | bytes.g, (bytes.b << 8u) | bytes.a);
    uint owner = same && buttons.b < 0.5 ? previous(0) : 0u;
    bool press = changed && held;
    if (press || (!held && int(ack - serial) >= 0)) owner = 0u;
    int area = 0;
    for (int i = descriptors - 1; i >= 0; i--) {
        int at = int(scrollDraw(table + 3 + i));
        if (scrollDraw(at) != 13u || scrollDraw(at + 9) == 0u) continue;
        if (owner == scrollDraw(at + 1)) { area = at; break; }
        if (!press || areaInside(point, areaBounds(at + 22))) continue;
        bool inside = areaInside(point, areaBounds(at + 3));
        if (inside || (scrollDraw(at + 8) != 0u && scrollWord(texelFetch(HoverSampler, ivec2(0),0)) == 0u)) {
            area = at;
            owner = scrollDraw(at + 1);
            break;
        }
    }
    vec2 start = vec2(uintBitsToFloat(previous(1)), uintBitsToFloat(previous(2)));
    vec2 current = vec2(uintBitsToFloat(previous(4)), uintBitsToFloat(previous(5)));
    float startY = uintBitsToFloat(previous(3)), endY = uintBitsToFloat(previous(10));
    uint gesture = previous(6);
    int clicked = int(previous(9)), last = int(previous(11));
    if (area == 0) owner = 0u;
    else if (valid && (held || changed)) {
        current = point;
        int scope = int(scrollDraw(area + 2));
        float shift = scope > 0 ? uintBitsToFloat(scrollWord(texelFetch(ScrollSampler, ivec2(scope,0),0))) : 0.0;
        vec4 bounds = areaBounds(area + 3);
        endY = clamp(point.y, bounds.y, bounds.w) - bounds.y + areaNumber(area + 7) + shift;
        if (press) {
            start = point;
            startY = endY;
            clicked = -1;
            int list = table + 3 + descriptors;
            if (areaInside(point, bounds)) {
                int rows = int(scrollDraw(list));
                for (int j = rows - 1; j >= 0; j--) {
                    int row = int(scrollDraw(list + 1 + j));
                    if (scrollDraw(row) == owner && areaInside(point + vec2(0, shift), areaBounds(row + 5))) {
                        clicked = int(scrollDraw(row + 1)); break;
                    }
                }
            }
            last = int(scrollDraw(area + 21));
            uint mods = uint(round(texelFetch(PointerSampler, ivec2(2,0),0).b * 255.0));
            uint mode = (mods & 2u) != 0u ? 2u : mods & 1u;
            gesture = 1u | (mode << 2u) | (clicked < 0 || mode != 0u || scrollDraw(area + 8) != 0u ? 16u : 0u);
        } else {
            if ((gesture & 16u) != 0u && distance(start, point) >= areaNumber(area + 10)) gesture |= 2u;
            gesture = (gesture & ~1u) | uint(held);
        }
    }
    int field = int(gl_FragCoord.x);
    uint value = 0u;
    if (field == 7) value = serial;
    else if (field == 8) value = session | (uint(held) << 31u);
    else if (owner != 0u) {
        if (field == 0) value = owner;
        else if (field == 1) value = floatBitsToUint(start.x);
        else if (field == 2) value = floatBitsToUint(start.y);
        else if (field == 3) value = floatBitsToUint(startY);
        else if (field == 4) value = floatBitsToUint(current.x);
        else if (field == 5) value = floatBitsToUint(current.y);
        else if (field == 6) value = gesture;
        else if (field == 9) value = uint(clicked);
        else if (field == 10) value = floatBitsToUint(endY);
        else if (field == 11) value = uint(last);
    }
    fragColor = scrollBytes(value);
}
