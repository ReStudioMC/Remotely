#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:clock.glsl>
uniform sampler2D ClockSampler;

uniform sampler2D DrawSampler;
uniform sampler2D DropdownSampler;
uniform sampler2D PointerSampler;
uniform sampler2D PreviousSampler;
uniform sampler2D ScrollSampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:dropdown_wire.glsl>

layout(location = 0) out vec4 fragColor;

uint unpackWord(vec4 color) {
    uvec4 b = uvec4(round(color * 255.0));
    return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
}

vec4 packWord(uint word) {
    return vec4(word & 255u, (word >> 8u) & 255u, (word >> 16u) & 255u, word >> 24u) / 255.0;
}

uint draw(int address) {
    return unpackWord(texelFetch(DrawSampler, ivec2(address & 511, address >> 9), 0));
}

vec2 coordinate(int address) {
    return vec2(uintBitsToFloat(draw(address)), uintBitsToFloat(draw(address + 1)));
}

void main() {
    fragColor = vec4(0);
    if (draw(0) != 0x315352u) return;
    vec4 inputState = texelFetch(PointerSampler, ivec2(1, 0), 0);
    if (inputState.r == 0.0) return;
    uvec4 position = uvec4(round(texelFetch(PointerSampler, ivec2(0), 0) * 255.0));
    vec2 pointer = vec2((position.r << 8u) | position.g, (position.b << 8u) | position.a);
    if (dropdownAt(DropdownSampler, pointer) != 0u) return;
    if (int(gl_FragCoord.x) == 4) {
        if (inputState.b == 0.0) fragColor = packWord((uint(pointer.x) + 1u) | ((uint(pointer.y) + 1u) << 16u));
        return;
    }
    if ((draw(2) & 0x80000000u) == 0u) return;
    int table = int(draw(4));
    int directory = int(draw(3));
    if (table < 5 || table >= directory || directory >= 65536) return;
    int count = int(draw(table));
    int regions = (draw(2) & 0x40000000u) != 0u ? int(draw(5)) : 0;
    int stride = regions == 0 ? 7 : 8;
    if (count < 1 || count > (directory - table - 1) / stride) return;
    for (int id = count; id > 0; id--) {
        int entry = table + 1 + (id - 1) * stride;
        vec2 samplePoint = pointer;
        int scope = regions == 0 ? 0 : int(draw(entry + 7));
        if (scope > 0) {
            int owner = scrollEntry(regions, scope);
            if (owner + 9 >= directory || !scrollInside(owner, pointer)) continue;
            if (scope < textureSize(ScrollSampler, 0).x) samplePoint += scrollDisplacement(ScrollSampler, owner, scope, 0);
        }
        if (any(lessThan(samplePoint, coordinate(entry + 2))) || any(greaterThanEqual(samplePoint, coordinate(entry + 4)))) continue;
        int column = int(gl_FragCoord.x);
        uint identity = draw(entry);
        uint previous = unpackWord(texelFetch(PreviousSampler, ivec2(1, 0), 0));
        uint step = min(512u, clockWord(texelFetch(ClockSampler, ivec2(2, 0), 0)) & 65535u);
        uint age = previous == identity ? unpackWord(texelFetch(PreviousSampler, ivec2(2, 0), 0)) : 0u;
        uint delay = uint(ceil(max(0.0, uintBitsToFloat(draw(entry + 6))) * 5120.0));
        age = min(delay, age + step);
        bool shown = previous == identity && texelFetch(PreviousSampler, ivec2(3, 0), 0).r > 0.5;
        if (column == 0) fragColor = packWord(uint(id) | (draw(entry + 1) << 16u));
        else if (column == 1) fragColor = packWord(identity);
        else if (column == 2) fragColor = packWord(age);
        else if (shown || age >= delay) fragColor = vec4(1);
        return;
    }
}
