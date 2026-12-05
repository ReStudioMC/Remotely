#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D PreviousSampler;
uniform sampler2D DrawSampler;
uniform sampler2D ClockSampler;
uniform sampler2D PointerSampler;
uniform sampler2D ScrollSampler;

#include <remotely:scroll_wire.glsl>
#include <remotely:entrance.glsl>
#include <remotely:layout_motion.glsl>
#include <remotely:popup_motion.glsl>
#include <remotely:tab_closing.glsl>

layout(location = 0) out vec4 fragColor;

int priorRank(uint identity, int count) {
    int lo = 1, hi = count + 1;
    for (int step = 0; lo < hi && step < 11; step++) {
        int mid = (lo + hi) / 2;
        uint value = entranceWord(PreviousSampler, mid, 0);
        if (value == identity) return mid;
        if (value < identity) lo = mid + 1;
        else hi = mid;
    }
    return 0;
}

void main() {
    fragColor = vec4(0);
    if (scrollDraw(0) != 0x315352u || (scrollDraw(2) & (1u << 20u)) == 0u) return;
    int table = int(scrollDraw(11));
    int directory = int(scrollDraw(3));
    if (table < 12 || table + 2 >= directory || directory >= 65536) return;
    int rank = int(gl_FragCoord.x);
    int field = int(gl_FragCoord.y);
    int count = clamp(int(scrollDraw(table)), 0, min(1023, (directory - table - 2) / 2));
    uint session = scrollDraw(table + 1);
    uint now = clientNow(ClockSampler);
    uint oldClock = entranceWord(PreviousSampler, 0, 2);
    int oldCount = entranceWord(PreviousSampler, 0, 1) == session ? clamp(int(entranceWord(PreviousSampler, 0, 0)), 0, 1023) : 0;
    int buttonTable = int(scrollDraw(6));
    uint ack = buttonTable == 0 ? 0u : scrollDraw(buttonTable + 2);
    uint previousButtons = oldCount == 0 ? ack & 1u : entranceWord(PreviousSampler, 0, 3);
    vec3 inputState = texelFetch(PointerSampler, ivec2(1, 0), 0).rgb;
    bool valid = inputState.r > 0.5 && inputState.b < 0.5;
    uint buttons = valid ? uint(round(inputState.g * 255.0)) : previousButtons;
    uint pressed = buttons & ~previousButtons;
    uint result;
    if (rank == 0) {
        result = field == 0 ? uint(count) : field == 1 ? session : field == 2 ? now : field == 3 ? buttons : 0u;
    } else {
        if (rank > count) return;
        int entry = table + rank * 2;
        uint identity = scrollDraw(entry);
        int oldRank = priorRank(identity, oldCount);
        uint start = oldRank <= 0 ? now : entranceWord(PreviousSampler, oldRank, 1);
        int scope = int(scrollDraw(entry + 1));
        float delay = uintBitsToFloat(scrollDraw(scope + 1));
        float rate = uintBitsToFloat(scrollDraw(scope + 2));
        uint previousClose = oldRank == 0 ? 0u : entranceWord(PreviousSampler, oldRank, 3);
        uint previousAck = oldRank == 0 ? 0u : entranceWord(PreviousSampler, oldRank, 4);
        uint close = previousClose;
        uint closeAck = previousAck;
        bool changed;
        uint position = 0u;
        uint target = 0u;
        if (layoutScope(scope)) {
            changed = oldRank == 0 || any(notEqual(layoutBounds(scope, now, start), layoutBounds(scope, oldClock, start)));
        } else if (resizeScope(scope)) {
            uvec4 bytes = uvec4(round(texelFetch(PointerSampler, ivec2(0, 0), 0) * 255.0));
            vec2 point = vec2((bytes.r << 8u) | bytes.g, (bytes.b << 8u) | bytes.a);
            vec4 hit = entranceBounds(scope + 18);
            float source = scrollFloat(scope + 22);
            float mouse = scrollDraw(scope + 25) != 0u ? point.x : point.y;
            float value = oldRank == 0 ? source : uintBitsToFloat(entranceWord(PreviousSampler, oldRank, 5));
            float grab = oldRank == 0 ? 0.0 : uintBitsToFloat(entranceWord(PreviousSampler, oldRank, 6));
            float previous = value;
            if (close == 0u && valid && (pressed & 1u) != 0u && all(greaterThanEqual(point, hit.xy)) && all(lessThan(point, hit.zw))) {
                close = now + 1u;
                closeAck = 0u;
                grab = source - mouse;
            }
            if (close != 0u && valid) {
                if ((buttons & 1u) != 0u && closeAck == 0u) {
                    value = clamp(mouse + grab, scrollFloat(scope + 23), scrollFloat(scope + 24));
                } else {
                    if (closeAck == 0u) closeAck = now + 1u;
                    if (now - (closeAck - 1u) >= 3072u || abs(source - value) < 1.0) close = 0u;
                }
            }
            position = floatBitsToUint(value);
            target = floatBitsToUint(grab);
            changed = oldRank == 0 || close != previousClose || value != previous;
        } else if (toggleScope(scope)) {
            bool on = scrollDraw(scope + 6) != 0u;
            bool next = on;
            if (close != 0u) {
                next = entranceWord(PreviousSampler, oldRank, 6) != 0u;
                uint age = now - (close - 1u);
                if (next == on || age >= 10240u || age >= 2560u && int(ack - closeAck) > 0) {
                    close = 0u;
                    next = on;
                }
            }
            if (oldRank > 0 && (pressed & 1u) != 0u) {
                uvec4 bytes = uvec4(round(texelFetch(PointerSampler, ivec2(0, 0), 0) * 255.0));
                vec2 point = vec2((bytes.r << 8u) | bytes.g, (bytes.b << 8u) | bytes.a);
                int table = scrollTable();
                int id = int(scrollDraw(scope + 7));
                bool inside = true;
                if (table != 0 && id > 0 && id <= int(scrollDraw(table))) {
                    int entry = scrollEntry(table, id);
                    inside = scrollInside(entry, point);
                    if (inside) point += scrollDisplacement(ScrollSampler, entry, id, 0);
                }
                vec4 hit = entranceBounds(scope + 8);
                if (inside && all(greaterThanEqual(point, hit.xy)) && all(lessThan(point, hit.zw))) {
                    next = !next;
                    close = now + 1u;
                    closeAck = ack;
                }
            }
            float previous = oldRank == 0 ? scrollFloat(scope + 3) : uintBitsToFloat(entranceWord(PreviousSampler, oldRank, 5));
            float dt = min(0.1, float(now - oldClock) / 5120.0);
            float value = mix(previous, float(next), 1.0 - exp(-scrollFloat(scope + 1) * dt));
            if (abs(value - float(next)) < 0.001) value = float(next);
            target = uint(next);
            position = floatBitsToUint(value);
            changed = oldRank == 0 || value != previous;
        } else if (rate < 0.0) {
            uvec4 bytes = uvec4(round(texelFetch(PointerSampler, ivec2(0), 0) * 255.0));
            vec2 point = vec2((bytes.r << 8u) | bytes.g, (bytes.b << 8u) | bytes.a);
            if (tabClosingScope(scope)) {
                int table = scrollTable();
                int id = int(scrollDraw(scope + 16));
                bool inside = true;
                if (table != 0 && id > 0 && id <= int(scrollDraw(table))) {
                    int entry = scrollEntry(table, id);
                    inside = scrollInside(entry, point);
                    if (inside) point += scrollDisplacement(ScrollSampler, entry, id, 0);
                }
                close = tabClose(scope, now, previousClose, previousAck, inside && (pressed & 4u) != 0u, point);
                if (close != previousClose) closeAck = scrollDraw(scope + 6);
                changed = oldRank == 0 || close != previousClose || tabRemaining(scope, now, close) != tabRemaining(scope, oldClock, previousClose);
            } else {
                bool authoritative = scrollDraw(scope + 20) != 0u;
                uint age = previousClose == 0u ? 0u : now - (previousClose - 1u);
                uint grace = uint((1.0 / max(0.1, popupNumber(scope + 19)) + 0.18) * 5120.0);
                if (!authoritative && (age >= 10240u || age >= grace && int(ack - previousAck) > 0)) close = 0u;
                if (close == 0u && (authoritative || (pressed & 1u) != 0u && popupCloseHit(scope, now, start, point))) {
                    close = now + 1u;
                    closeAck = ack;
                }
                changed = oldRank == 0 || close != previousClose
                    || any(notEqual(popupTransform(scope, now, start, close), popupTransform(scope, oldClock, start, previousClose)));
            }
        } else {
            float progress = entranceProgress(now, start, delay, rate);
            float oldProgress = oldRank == 0 ? -1.0 : entranceProgress(oldClock, start, delay, rate);
            changed = progress != oldProgress;
        }
        result = field == 0 ? identity : field == 1 ? start : field == 2 ? uint(changed) : field == 3 ? close : field == 4 ? closeAck : field == 5 ? position : target;
    }
    fragColor = vec4(result & 255u, (result >> 8u) & 255u, (result >> 16u) & 255u, result >> 24u) / 255.0;
}
