#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D DrawSampler;
uniform sampler2D WheelSampler;
uniform sampler2D PreviousSampler;
uniform sampler2D ClockSampler;
uniform sampler2D PointerSampler;
#include <remotely:clock.glsl>
#include <remotely:scroll_wire.glsl>

layout(location = 0) out vec4 fragColor;

uint previous(int region, int field) {
    return scrollWord(texelFetch(PreviousSampler, ivec2(region, field), 0));
}

void main() {
    fragColor = vec4(0);
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    int id = pixel.x;
    int table = scrollTable();
    if (table == 0 || id > int(scrollDraw(table))) return;
    uint session = scrollDraw(table + 1);
    uint now = clientNow(ClockSampler);
    bool sameSession = previous(0, 0) == session;
    int text = int(scrollDraw(6));
    uint buttonAck = text > 0 ? scrollDraw(text + 2) : 0u;
    uint buttonSerial = sameSession ? previous(0, 3) : buttonAck;
    if (int(buttonAck - buttonSerial) > 0) buttonSerial = buttonAck;
    vec3 buttons = texelFetch(PointerSampler, ivec2(1, 0), 0).rgb;
    bool valid = buttons.r > 0.5 && buttons.b < 0.5;
    bool wasHeld = sameSession ? previous(0, 4) != 0u : (buttonAck & 1u) != 0u;
    bool held = valid ? (int(round(buttons.g * 255.0)) & 1) != 0 : wasHeld;
    if (valid && held != wasHeld && held != ((buttonSerial & 1u) != 0u)) buttonSerial++;
    if (id == 0) {
        uint value = pixel.y == 0 ? session : pixel.y == 1 ? now : pixel.y == 3 ? buttonSerial : pixel.y == 4 ? uint(held) : 0u;
        fragColor = scrollBytes(value);
        return;
    }
    int entry = scrollEntry(table, id);
    uint identity = scrollDraw(entry);
    if (pixel.y == 1) {
        fragColor = scrollBytes(identity);
        return;
    }
    bool same = sameSession && previous(id, 1) == identity;
    uint local = scrollWord(texelFetch(WheelSampler, ivec2(1, 0), 0));
    uint ack = scrollDraw(table + 2);
    int count = clamp(int(local - ack), 0, 16);
    bool settling = same && previous(id, 0) != 0u;
    float offset = scrollFloat(entry + 5), target = scrollFloat(entry + 6);
    float lo = scrollFloat(entry + 7), hi = scrollFloat(entry + 8);
    float step = scrollFloat(entry + 9), speed = scrollFloat(entry + 10);
    float extent = max(hi, scrollFloat(entry + 17));
    float requested = target;
    bool seen = false;
    for (int age = count - 1; age >= 0; age--) {
        int i = 2 + int((local - uint(age)) & 15u);
        if (scrollWord(texelFetch(WheelSampler, ivec2(i, 0), 0)) != identity) continue;
        seen = true;
        float delta = scrollWord(texelFetch(WheelSampler, ivec2(i, 1), 0)) == 1u ? step : -step;
        requested = clamp(requested + delta, 0.0, extent);
    }
    bool horizontal = scrollHorizontal(entry);
    int axis = horizontal ? 0 : 1;
    float barStart = scrollFloat(entry + 11 + axis);
    float trackLength = scrollFloat(entry + 13 + axis) - barStart;
    float travel = trackLength - scrollFloat(entry + 16);
    float factor = extent > 0.0 && travel > 0.0 ? travel / extent : 0.0;
    float dragY = same ? uintBitsToFloat(previous(id, 5)) : 0.0;
    float dragStart = same ? uintBitsToFloat(previous(id, 6)) : 0.0;
    uint drag = same && factor > 0.0 && buttons.b < 0.5 ? previous(id, 7) : 0u;
    float oldBar = same && factor > 0.0 ? uintBitsToFloat(previous(id, 4)) : offset;
    if (drag != 0u) requested = uintBitsToFloat(previous(id, 8));
    if (factor > 0.0 && valid) {
        uvec4 pos = uvec4(round(texelFetch(PointerSampler, ivec2(0), 0) * 255.0));
        vec2 point = vec2((pos.r << 8u) | pos.g, (pos.b << 8u) | pos.a);
        float pointer = point[axis];
        if (held && !wasHeld && scrollTrack(entry, point)) {
            float thumbStart = scrollFloat(entry + 15) + (oldBar - offset) * factor;
            float size = scrollFloat(entry + 16);
            dragY = pointer;
            dragStart = pointer >= thumbStart && pointer <= thumbStart + size ? oldBar : clamp((pointer - barStart - size * 0.5) / factor, 0.0, extent);
            drag = 1u;
        }
        float canonicalAnchor = scrollFloat(entry + 19);
        if (held && !horizontal && !isnan(canonicalAnchor) && int(buttonAck - buttonSerial) >= 0) {
            dragY = canonicalAnchor;
            dragStart = scrollFloat(entry + 20);
            drag = 1u;
        }
        if (drag == 1u && !held) drag = 2u;
        if (drag == 2u && int(buttonAck - buttonSerial) >= 0) drag = 0u;
        float dragged = horizontal ? (pointer - barStart) * extent / trackLength : dragStart + (pointer - dragY) / factor;
        if (drag == 1u || drag == 2u && (held || wasHeld)) requested = clamp(dragged, 0.0, extent);
    }
    float elapsed = same ? min(0.1, float(now - previous(0, 1)) / 5120.0) : 0.0;
    float blend = speed > 0.0 ? clamp(speed * elapsed, 0.0, 1.0) : 1.0;
    float bar = offset;
    float current = offset;
    if (seen || target != offset || settling || drag != 0u || same && previous(id, 3) != 0u) {
        float bound = clamp(requested, lo, hi);
        if (same) current = clamp(uintBitsToFloat(previous(id, 2)), lo, hi);
        current = mix(current, bound, blend);
        if (abs(bound - current) < 0.5) current = bound;
        if (factor > 0.0) {
            bound = clamp(requested, 0.0, extent);
            bar = mix(oldBar, bound, blend);
            if (abs(bound - bar) < 0.5) bar = bound;
        }
    }
    float shift = current - offset;
    float thumbShift = (bar - offset) * factor;
    uint value = pixel.y == 0 ? floatBitsToUint(shift == 0.0 ? 0.0 : shift)
        : pixel.y == 2 ? floatBitsToUint(current)
        : pixel.y == 3 ? floatBitsToUint(thumbShift == 0.0 ? 0.0 : thumbShift)
        : pixel.y == 4 ? floatBitsToUint(bar)
        : pixel.y == 5 ? floatBitsToUint(dragY)
        : pixel.y == 6 ? floatBitsToUint(dragStart)
        : pixel.y == 7 ? drag : floatBitsToUint(requested);
    fragColor = scrollBytes(value);
}
