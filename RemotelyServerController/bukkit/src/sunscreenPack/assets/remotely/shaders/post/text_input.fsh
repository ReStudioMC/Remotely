#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:clock.glsl>
uniform sampler2D ClockSampler;

uniform sampler2D DrawSampler;
uniform sampler2D PointerSampler;
uniform sampler2D ScrollSampler;
uniform sampler2D PreviousSampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:text_wire.glsl>

layout(location = 0) out vec4 fragColor;

uint old(int field) {
    return scrollWord(texelFetch(PreviousSampler, ivec2(field, 0), 0));
}

bool textHit(int at, vec2 pointer) {
    int scope = int(scrollDraw(at + 2));
    if (scope != 0 && textFollowsScroll(at)) {
        int entry = scrollEntry(scrollTable(), scope);
        if (!scrollInside(entry, pointer)) return false;
        pointer += scrollDisplacement(ScrollSampler, entry, scope, 0);
    }
    return textInside(at, pointer);
}

void main() {
    fragColor = vec4(0);
    int table = textTable();
    if (table < 8) return;
    uint session = scrollDraw(table + 1), ack = scrollDraw(table + 2);
    bool same = (old(6) & 0x7fffffffu) == session;
    uint serial = same ? old(5) : ack;
    if (int(ack - serial) > 0) serial = ack;
    vec3 buttons = texelFetch(PointerSampler, ivec2(1, 0), 0).rgb;
    bool editing = buttons.b > 0.5;
    bool valid = buttons.r > 0.5 && !editing;
    bool previousHeld = same ? (old(6) >> 31u) != 0u : (ack & 1u) != 0u;
    bool held = valid ? (int(round(buttons.g * 255.0)) & 1) != 0 : previousHeld;
    bool changed = valid && held != previousHeld;
    if (changed && held != ((serial & 1u) != 0u)) serial++;
    uvec4 pos = uvec4(round(texelFetch(PointerSampler, ivec2(0), 0) * 255.0));
    vec2 pointer = vec2((pos.r << 8u) | pos.g, (pos.b << 8u) | pos.a);
    uint owner = same && !editing ? old(0) : 0u;
    if (changed && held || (!held && int(ack - serial) >= 0)) owner = 0u;
    ivec2 anchor = ivec2(old(1), old(2));
    ivec2 focus = ivec2(old(3), old(4));
    int region = 0, caret = 0;
    int count = int(scrollDraw(table));
    for (int i = count - 1; i >= 0; i--) {
        int at = int(scrollDraw(table + 3 + i));
        if (scrollDraw(at) == 11u) {
            if (caret == 0) caret = at;
        } else if (scrollDraw(at) == 10u && region == 0 && scrollDraw(at + 21) != 0u) {
            if ((owner != 0u && owner == scrollDraw(at + 1)) || (changed && held && textHit(at, pointer))) region = at;
        }
    }
    if (region == 0) owner = 0u;
    else if (valid && (held || changed)) {
        int scope = int(scrollDraw(region + 2));
        if (scope != 0) pointer += scrollDisplacement(ScrollSampler, scrollEntry(scrollTable(), scope), scope, 0);
        focus = textPoint(region, pointer);
        if (changed && held) {
            owner = scrollDraw(region + 1);
            anchor = focus;
        }
        if (held && serial == ack) {
            ivec2 hostAnchor = ivec2(scrollDraw(region + 15), scrollDraw(region + 16));
            ivec2 hostFocus = ivec2(scrollDraw(region + 17), scrollDraw(region + 18));
            if (all(equal(anchor, focus)) && any(notEqual(hostAnchor, hostFocus))) owner = 0u;
            else anchor = hostAnchor;
        }
    }
    int field = int(gl_FragCoord.x);
    uint value;
    if (field == 0) value = owner;
    else if (field <= 4) value = owner == 0u ? 0u : uint(field == 1 ? anchor.x : field == 2 ? anchor.y : field == 3 ? focus.x : focus.y);
    else if (field == 5) value = serial;
    else if (field == 6) value = session | (uint(valid ? held : previousHeld) << 31u);
    else {
        if (caret == 0) return;
        uint identity = scrollDraw(caret + 1);
        uint token = (identity * 16777619u ^ scrollDraw(caret + 12)) * 16777619u ^ scrollDraw(caret + 7);
        token = token * 16777619u ^ scrollDraw(caret + 8);
        uint now = clientNow(ClockSampler);
        bool animated = scrollDraw(caret + 11) != 0u;
        bool track = textureSize(PreviousSampler, 0).x >= 14;
        bool sameCaret = track && same && old(13) == identity;
        uint target = textPackPosition(textCaretTarget(caret, owner, focus));
        bool reset = !same || old(7) != token || (sameCaret && old(11) != target)
            || (owner == identity && (changed || any(notEqual(focus, ivec2(old(3), old(4))))));
        uint start = reset ? now : old(8);
        float ms = mod(float((now - start) % 97280u) / 5.12, 760.0);
        float stretch = 1.0;
        if (animated && ms >= 420.0) {
            if (ms < 510.0) stretch = 1.0 - smoothstep(420.0, 510.0, ms);
            else if (ms < 590.0) stretch = 0.0;
            else {
                float t = (ms - 590.0) / 170.0 - 1.0;
                stretch = 1.0 + 2.2 * t * t * t + 1.2 * t * t;
            }
        }
        uint from = !animated || !sameCaret ? target : reset ? old(12) : old(10);
        float remaining = 1.0 - clamp(float(now - start) / (80.0 * 5.12), 0.0, 1.0);
        uint position = textPackPosition(mix(textUnpackPosition(target), textUnpackPosition(from), remaining * remaining * remaining));
        value = field == 7 ? token : field == 8 ? start : field == 9 ? floatBitsToUint(stretch)
            : field == 10 ? from : field == 11 ? target : field == 12 ? position : identity;
    }
    fragColor = scrollBytes(value);
}
