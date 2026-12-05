#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D DrawSampler;
uniform sampler2D DropdownSampler;
uniform sampler2D PointerSampler;
uniform sampler2D PreviousSampler;
uniform sampler2D ClockSampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:dropdown_wire.glsl>
#include <remotely:map_wire.glsl>
#include <remotely:clock.glsl>

layout(location = 0) out vec4 fragColor;

uint previous(int x, int y) {
    return scrollWord(texelFetch(PreviousSampler, ivec2(x, y), 0));
}

int stepDistance(int from, int to) { return (to - from + 13) % 9 - 4; }

void main() {
    fragColor = vec4(0);
    int table = scrollTable();
    if (table == 0) {
        fragColor = texelFetch(PreviousSampler, ivec2(gl_FragCoord.xy), 0);
        return;
    }
    uint session = scrollDraw(table + 1);
    uint ack = scrollDraw(table + 2);
    int acknowledgedSlot = int(scrollDraw(table + 3));
    uint now = clientNow(ClockSampler);
    bool same = previous(0, 0) == session;
    uint serial = same ? previous(1, 0) : ack;
    int lastSlot = same ? int(previous(0, 1)) - 1 : acknowledgedSlot;
    int staleSlot = same ? int(previous(1, 1)) - 1 : -1;
    int direction = same ? int(previous(18, 0)) - 1 : 0;
    uint lastMove = same ? previous(18, 1) : now;
    int pending = int(serial - ack);
    bool mismatch = false;
    if (same && int(ack - previous(19, 0)) > 0 && pending >= 0 && pending <= 16) {
        int atAck = lastSlot;
        for (int i = 0; i < pending; i++) {
            uint kind = previous(2 + int((serial - uint(i)) & 15u), 1);
            atAck -= kind == 1u ? 1 : kind == 2u ? -1 : 0;
        }
        mismatch = (atAck + 18) % 9 != acknowledgedSlot;
    }
    if (pending < 0 || mismatch) {
        if (lastSlot != acknowledgedSlot && staleSlot < 0) staleSlot = lastSlot;
        serial = ack;
        lastSlot = acknowledgedSlot;
        same = false;
    }
    ivec2 marker = ivec2(round(texelFetch(PointerSampler, ivec2(2, 0), 0).rg * 255.0));
    int slot = lastSlot;
    if (marker.r >= 1 && marker.r <= 9 && marker.r - 1 != staleSlot) {
        slot = marker.r - 1;
        staleSlot = -1;
    }
    int steps = stepDistance(lastSlot, slot);
    if (steps != 0 && marker.g == 0) {
        if (abs(steps) >= 2 && steps * direction < 0 && now - lastMove <= 768u) steps += 9 * direction;
        direction = steps > 0 ? 1 : -1;
        lastMove = now;
    } else if (marker.g != 0) {
        direction = 0;
    }
    uint next = serial + uint(abs(steps));
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    if (pixel.x >= 18) {
        uint state = pixel.x == 18 ? pixel.y == 0 ? uint(direction + 1) : lastMove : pixel.y == 0 ? ack : 0u;
        fragColor = scrollBytes(state);
        return;
    }
    if (pixel.x == 0) {
        fragColor = scrollBytes(pixel.y == 0 ? session : uint(slot + 1));
        return;
    }
    if (pixel.x == 1) {
        fragColor = scrollBytes(pixel.y == 0 ? next : uint(staleSlot + 1));
        return;
    }
    uint age = (next - uint(pixel.x - 2)) & 15u;
    if (age >= uint(abs(steps))) {
        if (same) fragColor = texelFetch(PreviousSampler, pixel, 0);
        return;
    }
    if (pixel.y == 1) {
        fragColor = scrollBytes(steps > 0 ? 1u : 2u);
        return;
    }
    if (marker.g != 0 || texelFetch(PointerSampler, ivec2(1, 0), 0).r < 0.5) return;
    uvec4 pos = uvec4(round(texelFetch(PointerSampler, ivec2(0), 0) * 255.0));
    vec2 pointer = vec2((pos.r << 8u) | pos.g, (pos.b << 8u) | pos.a);
    uint dropdown = dropdownAt(DropdownSampler, pointer);
    if (dropdown != 0u) {
        fragColor = scrollBytes(dropdown);
        return;
    }
    uint modifiers = uint(round(texelFetch(PointerSampler, ivec2(2, 0), 0).b * 255.0));
    bool shifted = (modifiers & 1u) != 0u;
    for (int id = min(int(scrollDraw(table)), 255); id > 0; id--) {
        int entry = scrollEntry(table, id);
        if (scrollHorizontal(entry)) {
            if (!scrollTrack(entry, pointer) && !(shifted && scrollInside(entry, pointer))) continue;
        } else {
            if (shifted && (scrollDraw(entry + 18) & 1u) == 0u) continue;
            if (!scrollInside(entry, pointer) && !scrollTrack(entry, pointer)) continue;
        }
        fragColor = scrollBytes(scrollDraw(entry));
        return;
    }
    int map = mapViewport();
    if (mapAccepts(map, pointer, 2u)) fragColor = scrollBytes(scrollDraw(map));
}
