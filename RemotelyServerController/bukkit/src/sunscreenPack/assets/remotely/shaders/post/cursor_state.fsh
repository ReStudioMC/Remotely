#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D DrawSampler, PointerSampler, HoverSampler, ScrollSampler, PreviousSampler, ClockSampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:text_wire.glsl>
#include <remotely:cursor_wire.glsl>
#include <remotely:clock.glsl>
layout(location = 0) out vec4 fragColor;

float follow(float rate, float delta, bool animated) {
    return animated ? 1.0 - pow(clamp(1.0 - rate / 60.0, 0.00001, 1.0), delta * 60.0) : 1.0;
}

bool textPointer(vec2 point) {
    int table = textTable();
    if (table == 0) return false;
    int scrolls = scrollTable();
    int count = min(int(scrollDraw(table)), 256);
    for (int i = count - 1; i >= 0; i--) {
        int at = int(scrollDraw(table + 3 + i));
        if (scrollDraw(at) != 10u || scrollDraw(at + 21) == 0u) continue;
        int scope = int(scrollDraw(at + 2));
        vec2 samplePoint = point;
        if (scope > 0) {
            if (scrolls == 0 || !scrollInside(scrollEntry(scrolls, scope), point)) continue;
            samplePoint += scrollDisplacement(ScrollSampler, scrollEntry(scrolls, scope), scope, 0);
        }
        if (textInside(at, samplePoint)) return true;
    }
    return false;
}

void main() {
    fragColor = vec4(0);
    int table = cursorTable();
    vec3 inputState = texelFetch(PointerSampler, ivec2(1, 0), 0).rgb;
    if (table == 0 || inputState.r < 0.5 || inputState.b > 0.5) return;
    uint session = scrollDraw(table);
    vec2 point = cursorPosition();
    uint lastPoint = cursorStateWord(PreviousSampler, 1);
    vec2 movement = point - vec2(lastPoint & 65535u, lastPoint >> 16u);
    float elapsed = float(cursorStateWord(ClockSampler, 2) & 65535u) / 5120.0;
    float distance = length(movement);
    float maxDistance = max(160.0, float(min(scrollDraw(1) & 65535u, scrollDraw(1) >> 16u)) * 0.25);
    bool reset = cursorStateWord(PreviousSampler, 0) != session || distance > maxDistance || elapsed > 0.25;
    bool animated = !reset && scrollDraw(table + 9) != 0u;
    float delta = min(elapsed, 0.05);
    float bodySize = cursorNumber(table + 1);
    int buttons = int(round(inputState.g * 255.0));
    bool hovered = (cursorStateWord(HoverSampler, 0) & 65535u) != 0u;
    float speed = distance / max(elapsed * 60.0, 0.001);
    float rotation = animated ? mix(cursorStateNumber(PreviousSampler, 4), clamp(speed * 6.0 * sign(movement.x), -180.0, 180.0),
            follow(cursorNumber(table + 4), delta, true)) : 0.0;
    vec2 tailTarget = point + vec2(3.0, 5.0) + bodySize * 0.5;
    vec2 tail = mix(vec2(cursorStateNumber(PreviousSampler, 2), cursorStateNumber(PreviousSampler, 3)),
            tailTarget, follow(cursorNumber(table + 3), delta, animated));
    float factor = mix(cursorStateNumber(PreviousSampler, 5), (buttons & 5) != 0 ? 0.8 : 1.0,
            follow(cursorNumber(table + 5), delta, animated));
    float exchange = mix(cursorStateNumber(PreviousSampler, 6), (buttons & 2) != 0 ? 1.0 : 0.0,
            follow(cursorNumber(table + 6), delta, animated));
    float colorRate = cursorNumber(table + 7);
    float tint = mix(cursorStateNumber(PreviousSampler, 7), float(hovered), animated && colorRate > 0.0 ? min(1.0, colorRate * elapsed) : 1.0);
    float lift = mix(cursorStateNumber(PreviousSampler, 8), float(hovered), follow(cursorNumber(table + 4), delta, animated));
    uint slot = uint(round(texelFetch(PointerSampler, ivec2(2, 0), 0).r * 255.0));
    uint lastSlot = cursorStateWord(PreviousSampler, 12);
    int steps = !animated || slot < 1u || lastSlot < 1u ? 0 : (int(slot) - int(lastSlot) + 13) % 9 - 4;
    float stretch = animated ? cursorStateNumber(PreviousSampler, 9) : 0.0;
    float velocity = animated ? cursorStateNumber(PreviousSampler, 10) : 0.0;
    float target = animated ? clamp(cursorStateNumber(PreviousSampler, 11) - float(steps) * 8.0, -50.0, 50.0) : 0.0;
    if (animated && texelFetch(PointerSampler, ivec2(2, 0), 0).g > 0.5) target = cursorStateNumber(PreviousSampler, 11);
    velocity += ((target - stretch) * 15.0 - velocity * 2.0) * delta * 3.0;
    stretch += velocity * delta * 3.0;
    target *= pow(0.85, delta * 180.0);
    if (abs(target) < 0.1 && abs(stretch) < 0.1 && abs(velocity) < 0.1) {
        target = 0.0;
        stretch = 0.0;
        velocity = 0.0;
    }
    uint value = 0u;
    switch (int(gl_FragCoord.x)) {
        case 0: value = session; break;
        case 1: value = uint(point.x) | (uint(point.y) << 16u); break;
        case 2: value = floatBitsToUint(tail.x); break;
        case 3: value = floatBitsToUint(tail.y); break;
        case 4: value = floatBitsToUint(rotation); break;
        case 5: value = floatBitsToUint(factor); break;
        case 6: value = floatBitsToUint(exchange); break;
        case 7: value = floatBitsToUint(tint); break;
        case 8: value = floatBitsToUint(lift); break;
        case 9: value = floatBitsToUint(stretch); break;
        case 10: value = floatBitsToUint(velocity); break;
        case 11: value = floatBitsToUint(target); break;
        case 12: value = slot; break;
        case 13: value = textPointer(point) ? 1u : 0u; break;
    }
    fragColor = scrollBytes(value);
}
