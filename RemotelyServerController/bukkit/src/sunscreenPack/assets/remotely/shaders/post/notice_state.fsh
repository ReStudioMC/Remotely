#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:clock.glsl>
uniform sampler2D ClockSampler;
uniform sampler2D DrawSampler, PointerSampler, PreviousSampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:notice_wire.glsl>
layout(location=0) out vec4 fragColor;

uint old(int row, int field) { return scrollWord(texelFetch(PreviousSampler, ivec2(field, row), 0)); }
float prior(int row, int field) { return uintBitsToFloat(old(row, field)); }

int previous(int row, uint id, uint session) {
    if (old(row, 0) == id && old(row, 7) == session) return row;
    for (int i = 0; i < textureSize(PreviousSampler, 0).y && old(i, 0) != 0u; i++)
        if (old(i, 0) == id && old(i, 7) == session) return i;
    return -1;
}

vec2 historical(int row, int field) {
    return vec2(prior(row, field), prior(row, field + 1));
}

bool covers(vec2 point, vec2 lo, vec2 hi) {
    return all(greaterThanEqual(point, lo)) && all(lessThan(point, hi));
}

bool above(int table, int row, uint session, vec2 pointer) {
    int count = min(int(scrollDraw(table)), textureSize(PreviousSampler, 0).y);
    for (int i = row + 1; i < count; i++) {
        int at = noticeEntry(table, i), prev = previous(i, scrollDraw(at), session);
        if (prev < 0 || prior(prev, 5) >= 0.0 || noticeOpacity(at, prior(prev, 4)) <= 0.0) continue;
        vec2 lo = noticePoint(at + 2), hi = noticePoint(at + 4);
        vec2 shift = historical(prev, 9) + vec2(0, prior(prev, 8) - lo.y + noticeLift(at, prior(prev, 4)));
        if (covers(pointer, lo + shift, hi + shift)) return true;
    }
    return false;
}

float settled(float value, float target, float rate, float dt) {
    float next = mix(value, target, rate > 0.0 ? 1.0 - exp(-dt * rate) : 1.0);
    return abs(target - next) < 0.25 ? target : next;
}

void main() {
    int field = int(gl_FragCoord.x), row = int(gl_FragCoord.y);
    int table = noticeTable();
    fragColor = vec4(0);
    if (table == 0 || row >= int(scrollDraw(table))) return;
    int at = noticeEntry(table, row);
    uint id = scrollDraw(at), timer = scrollDraw(at + 1), session = scrollDraw(table + 1), tick = clientNow(ClockSampler);
    if (field <= 2 || field == 7) {
        fragColor = scrollBytes(field == 0 ? id : field == 1 ? timer : field == 2 ? tick : session);
        return;
    }
    int prev = previous(row, id, session);
    bool known = prev >= 0, same = known && old(prev, 1) == timer;
    float dt = known ? float(tick - old(prev, 2)) / 5120.0 : 0.0;
    float enter = known ? min(10.0, prior(prev, 4) + dt) : 0.0;
    float exit = same ? prior(prev, 5) : -1.0;
    vec2 lo = noticePoint(at + 2), hi = noticePoint(at + 4);
    vec2 viewport = vec2(scrollDraw(1) & 65535u, scrollDraw(1) >> 16u);
    float speed = noticeNumber(at + 9);
    float destination = lo.y;
    for (int i = 0; i < row; i++) {
        int entry = noticeEntry(table, i);
        if ((scrollDraw(entry + 10) & 1u) != 0u) continue;
        int before = previous(i, scrollDraw(entry), session);
        if (before >= 0 && old(before, 1) == scrollDraw(entry + 1) && prior(before, 5) >= 0.0)
            destination += noticeNumber(entry + 5) - noticeNumber(entry + 3) + float(scrollDraw(entry + 13) >> 24u);
    }
    float y = known ? settled(prior(prev, 8), destination, speed, dt) : destination;
    vec2 drag = same ? historical(prev, 9) : vec2(0);
    vec2 anchor = same ? historical(prev, 11) : vec2(0);
    vec2 velocity = same ? historical(prev, 13) : vec2(0);
    vec2 target = same ? historical(prev, 15) : vec2(0);
    uvec4 p = uvec4(round(texelFetch(PointerSampler, ivec2(0), 0) * 255.0));
    vec2 pointer = vec2(p.r << 8u | p.g, p.b << 8u | p.a);
    vec4 inputState = texelFetch(PointerSampler, ivec2(1, 0), 0);
    bool activePointer = inputState.r > 0.5 && inputState.b < 0.5;
    bool down = activePointer && (int(round(inputState.g * 255.0)) & 1) != 0;
    vec2 translation = drag + vec2(0, y - lo.y + noticeLift(at, enter));
    float low = noticeOpacity(at, enter);
    bool hover = activePointer && exit < 0.0 && low > 0.0 && covers(pointer, lo + translation, hi + translation)
            && !above(table, row, session, pointer);
    uint control = scrollDraw(at + 13), flags = scrollDraw(at + 10);
    float inset = float(control & 255u), closeX = hi.x - inset + translation.x;
    bool overClose = hover && inset > 0.0 && pointer.x >= closeX && pointer.x < closeX + float(control >> 8u & 255u)
            && pointer.y < lo.y + translation.y + float(control >> 16u & 255u);
    uint button = same ? old(prev, 6) : 0u;
    bool priorDown = (button & 1u) != 0u || !same && (old(0, 6) & 1u) != 0u;
    bool armed = (button & 2u) != 0u, moved = (button & 4u) != 0u;
    if (exit < 0.0 && down && !priorDown) {
        armed = hover;
        moved = false;
        anchor = pointer - drag;
        velocity = vec2(0);
    }
    bool swipe = (flags & 8u) != 0u;
    if (swipe && exit < 0.0 && armed && activePointer && (down || priorDown)) {
        vec2 delta = pointer - anchor;
        if (moved || length(delta) >= 3.0) {
            moved = true;
            if (dt > 0.0) velocity = (delta - drag) / dt;
            drag = delta;
        }
    }
    float ttl = noticeNumber(at + 6);
    float age = same ? prior(prev, 3) : 0.0;
    if (!hover && !(down && armed) && (flags & 2u) == 0u && ttl > 0.0) age = min(ttl, age + dt);
    if (exit >= 0.0) exit = min(60.0, exit + dt);
    else {
        bool released = activePointer && !down && priorDown && armed;
        bool dismissed = released && !moved && hover && (overClose || (flags & 4u) != 0u);
        if (released && moved) {
            vec2 projected = drag + velocity * 0.12;
            bool horizontal = abs(projected.x) >= abs(projected.y);
            int axis = horizontal ? 0 : 1;
            float distance = drag[axis];
            float threshold = max(24.0, (hi[axis] - lo[axis]) * (horizontal ? 0.28 : 0.65));
            bool thrown = abs(distance) >= 8.0 && abs(velocity[axis]) >= 320.0 && sign(distance) == sign(velocity[axis]);
            if (abs(distance) >= threshold || thrown && abs(projected[axis]) >= threshold) {
                target = vec2(0);
                target[axis] = projected[axis] > 0.0 ? viewport[axis] - lo[axis] + 6.0 : -hi[axis] - 6.0;
                exit = 0.0;
            }
        }
        if (exit < 0.0 && (dismissed || (flags & 1u) != 0u || ttl > 0.0 && age >= ttl)) {
            target = vec2(viewport.x - lo.x, 0);
            exit = 0.0;
        }
    }
    if (!down) armed = false;
    if (exit >= 0.0 || !(down && armed && moved)) {
        float motion = exit >= 0.0 ? speed : 18.0;
        drag = vec2(settled(drag.x, target.x, motion, dt), settled(drag.y, target.y, motion, dt));
    }
    uint result = field == 3 ? floatBitsToUint(age)
            : field == 4 ? floatBitsToUint(enter) : field == 5 ? floatBitsToUint(exit)
            : field == 6 ? (uint(down) | uint(armed) << 1u | uint(moved) << 2u)
            : field == 8 ? floatBitsToUint(y) : field < 11 ? floatBitsToUint(drag[field - 9])
            : field < 13 ? floatBitsToUint(anchor[field - 11]) : field < 15 ? floatBitsToUint(velocity[field - 13]) : floatBitsToUint(target[field - 15]);
    fragColor = scrollBytes(result);
}
