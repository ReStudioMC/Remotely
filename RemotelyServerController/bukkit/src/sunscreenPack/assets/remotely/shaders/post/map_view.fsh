#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D DrawSampler;
uniform sampler2D PointerSampler;
uniform sampler2D WheelSampler;
uniform sampler2D PreviousSampler;
uniform sampler2D ClockSampler;
#include <remotely:clock.glsl>
#include <remotely:scroll_wire.glsl>
#include <remotely:map_wire.glsl>
#include <remotely:map_hover_wire.glsl>

layout(location = 0) out vec4 fragColor;

uint wheel(int x, int row) { return scrollWord(texelFetch(WheelSampler, ivec2(x, row), 0)); }
uint previous(int field) { return mapState(PreviousSampler, field); }
float stored(int field) { return uintBitsToFloat(previous(field)); }

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    fragColor = vec4(0);
    if (pixel.y == 0) {
        if (pixel.x < 3) fragColor = texelFetch(ClockSampler, pixel, 0);
        return;
    }
    int table = mapViewport();
    int inputs = scrollTable();
    if (table == 0 || inputs == 0) return;
    uint session = scrollDraw(inputs + 1);
    uint identity = scrollDraw(table);
    bool same = previous(0) == session && previous(1) == identity;
    uint now = clientNow(ClockSampler);
    uint ack = scrollDraw(inputs + 2);
    uint from = same ? previous(2) : ack;
    if (int(ack - from) > 0) from = ack;
    uint local = wheel(1, 0);
    uint count = min(uint(max(int(local - from), 0)), 16u);
    uint buttonAck = scrollDraw(int(scrollDraw(6)) + 2);
    uint button = same ? previous(3) : buttonAck;
    if (int(buttonAck - button) > 0) button = buttonAck;
    uint flags = same ? previous(4) : 0u;
    bool wasHeld = (flags & 1u) != 0u;
    bool dragging = (flags & 2u) != 0u;
    bool anchor = (flags & 4u) != 0u;
    vec3 inputMark = texelFetch(PointerSampler, ivec2(1, 0), 0).rgb;
    bool valid = inputMark.r > 0.5 && inputMark.b < 0.5;
    bool held = valid ? (int(round(inputMark.g * 255.0)) & 1) != 0 : wasHeld;
    if (valid && held != wasHeld && held != ((button & 1u) != 0u)) button++;
    uvec4 position = uvec4(round(texelFetch(PointerSampler, ivec2(0, 0), 0) * 255.0));
    vec2 point = valid ? vec2((position.r << 8u) | position.g, (position.b << 8u) | position.a)
        : same ? vec2(stored(11), stored(12)) : vec2(0);
    vec2 screenCenter = (mapPair(table + 2) + mapPair(table + 4)) * 0.5;
    vec2 oldCenter = same ? vec2(stored(5), stored(6)) : mapPair(table + 6);
    float oldZoom = same ? stored(7) : scrollFloat(table + 8);
    vec2 target = same ? vec2(stored(8), stored(9)) : mapPair(table + 9);
    float targetZoom = same ? stored(10) : scrollFloat(table + 11);
    vec2 anchoredWorld = same ? vec2(stored(13), stored(14)) : vec2(0);
    vec2 anchoredScreen = same ? vec2(stored(15), stored(16)) : vec2(0);
    bool panAllowed = (scrollDraw(table + 1) & 1u) != 0u;
    if (!panAllowed || !valid) dragging = false;
    if (valid && held && !wasHeld && mapAccepts(table, point, 1u)) {
        dragging = true;
        anchor = false;
        target = oldCenter;
    }
    if (dragging && wasHeld) target -= (point - vec2(stored(11), stored(12))) / oldZoom;
    bool panPending = dragging && (held || int(button - buttonAck) > 0);
    if (!held && !panPending) dragging = false;

    uint modifiers = uint(round(texelFetch(PointerSampler, ivec2(2, 0), 0).b * 255.0));
    float factor = scrollFloat(table + ((modifiers & 2u) != 0u ? 17 : 16));
    if (mapAccepts(table, point, 2u)) {
        for (uint age = count; age > 0u; age--) {
            int entry = 2 + int((local - age + 1u) & 15u);
            if (wheel(entry, 0) != identity) continue;
            float zoom = targetZoom * (wheel(entry, 1) == 1u ? 1.0 / factor : factor);
            float next = clamp(zoom, scrollFloat(table + 12), scrollFloat(table + 13));
            if (next == targetZoom) continue;
            anchor = true;
            anchoredWorld = oldCenter + (point - screenCenter) / oldZoom;
            anchoredScreen = point;
            targetZoom = next;
        }
    }
    if (int(local - ack) <= 0) {
        float authorized = scrollFloat(table + 11);
        if (abs(authorized - targetZoom) > 0.0001) {
            targetZoom = authorized;
            anchor = false;
        }
        if (!panPending) target = mapPair(table + 9);
    }

    float elapsed = same ? min(float(now - previous(18)) / 5120.0, 1.0 / 30.0) : 0.0;
    float zoom = mix(oldZoom, targetZoom, clamp(elapsed * scrollFloat(table + 14), 0.0, 1.0));
    if (abs(zoom - targetZoom) < 0.0001) zoom = targetZoom;
    vec2 center;
    if (anchor) {
        center = anchoredWorld - (anchoredScreen - screenCenter) / zoom;
        target = center;
        anchor = zoom != targetZoom;
    } else {
        center = mix(oldCenter, target, clamp(elapsed * scrollFloat(table + 15), 0.0, 1.0));
        if (all(lessThan(abs(center - target), vec2(0.0001)))) center = target;
    }
    uint state = uint(held) | (uint(dragging) << 1u) | (uint(anchor) << 2u);
    uint fields[19] = uint[19](session, identity, local, button, state, floatBitsToUint(center.x), floatBitsToUint(center.y), floatBitsToUint(zoom),
        floatBitsToUint(target.x), floatBitsToUint(target.y), floatBitsToUint(targetZoom), floatBitsToUint(point.x), floatBitsToUint(point.y),
        floatBitsToUint(anchoredWorld.x), floatBitsToUint(anchoredWorld.y), floatBitsToUint(anchoredScreen.x), floatBitsToUint(anchoredScreen.y),
        uint(!same || zoom != oldZoom || any(notEqual(center, oldCenter))), now);
    if (pixel.x < 19) {
        fragColor = scrollBytes(fields[pixel.x]);
        return;
    }
    int hover = mapHoverTable(table);
    if (hover == 0 || !valid || !mapInside(point, table + 2)) return;
    ivec2 block = ivec2(floor(center)) + ivec2(floor(fract(center) + (point - screenCenter) / zoom));
    uint tooltip = 0u;
    if (pixel.x == 19) tooltip = uint(hover);
    else if (pixel.x == 20) tooltip = mapHoverColumn(hover, block);
    else if (pixel.x == 21) tooltip = mapHoverPlayer(hover, table, point, screenCenter, center, zoom);
    else if (pixel.x == 22) tooltip = uint(block.x);
    else if (pixel.x == 23) tooltip = uint(block.y);
    fragColor = scrollBytes(tooltip);
}
