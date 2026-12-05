#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D DrawSampler, PointerSampler, PreviousSampler, ClockSampler, ScrollSampler, WheelSampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:dropdown_wire.glsl>
#include <remotely:clock.glsl>
layout(location = 0) out vec4 fragColor;

float tick(float value, float target, float speed, float dt) {
    float next = speed == 0.0 ? target : mix(value, target, clamp(speed * dt, 0.0, 1.0));
    return abs(next - target) < 0.001 ? target : next;
}

int previousRow(int row, uint identity, int size) {
    if (dropdownState(PreviousSampler, 0, row) == identity) return row;
    for (int i = 0; i < size; i++) {
        if (dropdownState(PreviousSampler, 0, i) == identity) return i;
    }
    return -1;
}

float parentShift(int at, uint session) {
    int scope = int(scrollDraw(at + 30));
    if (scope <= 0 || scope >= textureSize(ScrollSampler, 0).x || dropdownState(ScrollSampler, 0, 0) != session) return 0.0;
    int entry = scrollEntry(int(scrollDraw(5)), scope);
    if (dropdownState(ScrollSampler, scope, 1) != scrollDraw(entry)) return 0.0;
    return scrollSample(ScrollSampler, scope, 0);
}

void main() {
    fragColor = vec4(0);
    int table = dropdownTable();
    int row = int(gl_FragCoord.y);
    int count = table == 0 ? 0 : min(int(scrollDraw(table)), textureSize(PreviousSampler, 0).y);
    if (row >= count) return;
    int at = dropdownAddress(table, row);
    uint identity = scrollDraw(at);
    uint session = scrollDraw(table + 1);
    uint flags = scrollDraw(at + 1);
    float shift = parentShift(at, session);
    bool authority = (flags & 2u) != 0u;
    bool enabled = (flags & 8u) != 0u;
    uint buttonAck = scrollDraw(int(scrollDraw(6)) + 2);
    int wheelTable = scrollTable();
    uint wheelAck = scrollDraw(wheelTable + 2);
    int old = previousRow(row, identity, count);
    bool resident = old >= 0 && dropdownState(PreviousSampler, 1, old) == session;
    if (!resident) old = row;
    uint previousButtons = resident ? dropdownState(PreviousSampler, 2, old) : buttonAck;
    uint serial = int(buttonAck - previousButtons) > 0 ? buttonAck : previousButtons;
    uint oldFlags = resident ? dropdownState(PreviousSampler, 3, old) : (buttonAck & 1u);
    bool wasHeld = (oldFlags & 1u) != 0u;
    vec3 buttons = texelFetch(PointerSampler, ivec2(1, 0), 0).rgb;
    bool valid = buttons.r > 0.5 && buttons.b < 0.5;
    bool held = valid ? (int(round(buttons.g * 255.0)) & 1) != 0 : wasHeld;
    bool changed = held != wasHeld;
    bool newEdge = changed && held != ((serial & 1u) != 0u);
    if (newEdge) serial++;
    uvec4 position = uvec4(round(texelFetch(PointerSampler, ivec2(0), 0) * 255.0));
    vec2 rawPointer = vec2((position.r << 8u) | position.g, (position.b << 8u) | position.a);
    vec2 pointer = rawPointer + vec2(0, shift);
    bool pending = resident && int(previousButtons - buttonAck) > 0;
    bool open = pending ? (oldFlags & 2u) != 0u : authority;
    int owner = -1;
    bool headerPress = false;
    bool press = newEdge && held && valid;
    if (press) {
        for (int i = count - 1; i >= 0; i--) {
            int other = dropdownAddress(table, i);
            uint otherFlags = scrollDraw(other + 1);
            if ((otherFlags & 8u) == 0u) continue;
            int previous = previousRow(i, scrollDraw(other), count);
            bool same = previous >= 0 && dropdownState(PreviousSampler, 1, previous) == session;
            bool awaiting = same && int(dropdownState(PreviousSampler, 2, previous) - buttonAck) > 0;
            bool expanded = awaiting ? (dropdownState(PreviousSampler, 3, previous) & 2u) != 0u : (otherFlags & 2u) != 0u;
            float progress = same ? uintBitsToFloat(dropdownState(PreviousSampler, 4, previous)) : expanded ? 1.0 : 0.0;
            float otherShift = parentShift(other, session);
            if (!dropdownHeaderVisible(other, otherShift)) continue;
            bool inPanel = expanded && dropdownInside(rawPointer + vec2(0, otherShift), dropdownPanel(other, progress));
            if (inPanel) { owner = i; headerPress = false; break; }
            if (owner < 0 && dropdownHeaderHit(other, rawPointer, otherShift)) {
                owner = i;
                headerPress = true;
            }
        }
        if (owner == row && headerPress) open = !open;
        else if (owner != row || (flags & 4u) == 0u && (scrollDraw(at + 24) == 0u || pointer.x < dropdownNumber(at + 10))) open = false;
    }

    float dt = min(0.1, float(dropdownState(ClockSampler, 2, 0) & 65535u) / 5120.0);
    float phase = resident ? uintBitsToFloat(dropdownState(PreviousSampler, 4, old)) : dropdownNumber(at + 39);
    phase = tick(phase, open ? 1.0 : 0.0, dropdownNumber(at + 18), dt);
    vec4 full = dropdownBounds(at + 6);
    vec4 panel = dropdownPanel(at, phase);
    float line = dropdownNumber(at + 11);
    float visible = full.w - full.y;
    float total = float(scrollDraw(at + 12)) * line;
    float maximum = max(0.0, total - visible);

    uint wheelSerial = dropdownState(WheelSampler, 1, 0);
    int remainingWheel = wheelTable != 0 ? clamp(int(wheelSerial - wheelAck), 0, 16) : 0;
    float offset = resident ? uintBitsToFloat(dropdownState(PreviousSampler, 5, old)) : dropdownNumber(at + 15);
    float target = open && !authority ? dropdownNumber(at + 17) : dropdownNumber(at + 16);
    if (open) {
        for (int age = remainingWheel - 1; age >= 0; age--) {
            int entry = 2 + int((wheelSerial - uint(age)) & 15u);
            if (dropdownState(WheelSampler, entry, 0) != identity) continue;
            float delta = dropdownState(WheelSampler, entry, 1) == 1u ? 20.0 : -20.0;
            target = clamp(target + delta, 0.0, maximum);
        }
    }
    bool over = enabled && valid && open && dropdownHeaderVisible(at, shift) && dropdownInside(pointer, panel);
    vec4 track = dropdownTrack(at, panel);
    DropdownThumb thumb = dropdownThumb(at, track, offset);
    uint drag = resident && open && buttons.b < 0.5 ? (oldFlags >> 2u) & 3u : 0u;
    if (drag == 1u && !held) drag = 2u;
    if (drag == 2u && int(buttonAck - serial) >= 0) drag = 0u;
    float dragY = resident ? uintBitsToFloat(dropdownState(PreviousSampler, 11, old)) : 0.0;
    float dragOffset = resident ? uintBitsToFloat(dropdownState(PreviousSampler, 12, old)) : 0.0;
    bool thumbHover = over && maximum > 0.0 && pointer.x >= track.x && pointer.x <= track.z
            && pointer.y >= thumb.top && pointer.y <= thumb.top + thumb.height;
    if (maximum > 0.0 && press && owner == row && !headerPress && dropdownInside(pointer, track)) {
        dragY = pointer.y;
        dragOffset = offset;
        if (!thumbHover && thumb.travel > 0.0) {
            dragOffset = clamp((pointer.y - track.y - thumb.height * 0.5) * thumb.range / thumb.travel, 0.0, maximum);
        }
        drag = 1u;
    }
    if (drag != 0u) {
        target = uintBitsToFloat(dropdownState(PreviousSampler, 6, old));
        if (valid && thumb.travel > 0.0 && (held || wasHeld)) {
            target = dragOffset + (pointer.y - dragY) * thumb.range / thumb.travel;
        }
    }
    if (!open && phase > 0.0) target = offset;
    float minimumResident = float(scrollDraw(at + 13)) * line;
    float maximumResident = min(maximum, max(minimumResident, float(scrollDraw(at + 13) + scrollDraw(at + 14)) * line - visible));
    target = clamp(target, minimumResident, maximumResident);
    offset = tick(offset, target, dropdownNumber(at + 19), dt);

    int option = over && pointer.x < dropdownNumber(at + 10) ? int(floor((pointer.y - full.y + offset) / max(1e-6, line))) : -1;
    if (option >= int(scrollDraw(at + 12))) option = -1;
    int oldOption = resident ? int(dropdownState(PreviousSampler, 9, old)) : -1;
    int outgoing = resident ? int(dropdownState(PreviousSampler, 13, old)) : -1;
    float outgoingHover = resident ? uintBitsToFloat(dropdownState(PreviousSampler, 14, old)) : 0.0;
    float previousHover = resident ? uintBitsToFloat(dropdownState(PreviousSampler, 10, old)) : 0.0;
    float hover = oldOption == option ? previousHover : outgoing == option ? outgoingHover : 0.0;
    if (oldOption != option && oldOption >= 0) {
        outgoing = oldOption;
        outgoingHover = previousHover;
    }
    float rate = dropdownNumber(at + 20);
    hover = tick(hover, option >= 0 ? 1.0 : 0.0, rate, dt);
    outgoingHover = tick(outgoingHover, 0.0, rate, dt);
    if (outgoingHover == 0.0 || outgoing == option) outgoing = -1;
    float thumbPhase = resident ? uintBitsToFloat(dropdownState(PreviousSampler, 15, old)) : 0.0;
    thumbPhase = tick(thumbPhase, drag == 1u || thumbHover ? 1.0 : 0.0, rate, dt);
    float linePhase = resident && oldOption == option ? uintBitsToFloat(dropdownState(PreviousSampler, 16, old)) : 0.0;
    if (option == int(scrollDraw(at + 23)) && phase < 1.0 && (oldFlags & 2u) == 0u) linePhase = 1.0;
    linePhase = tick(linePhase, option >= 0 ? 1.0 : 0.0, dropdownNumber(at + 18) * 0.3, dt);

    bool headerHovered = valid && dropdownHeaderHit(at, rawPointer, shift);
    float elevation = resident ? uintBitsToFloat(dropdownState(PreviousSampler, 18, old)) : 0.0;
    elevation = tick(elevation, open || headerHovered ? dropdownNumber(at + 40) : 0.0, dropdownNumber(at + 41), dt);

    uint value = 0u;
    int field = int(gl_FragCoord.x);
    if (field == 0) value = identity;
    else if (field == 1) value = session;
    else if (field == 2) value = serial;
    else if (field == 3) value = uint(held) | uint(open) << 1u | drag << 2u;
    else if (field == 4) value = floatBitsToUint(phase);
    else if (field == 5) value = floatBitsToUint(offset);
    else if (field == 6) value = floatBitsToUint(target);
    else if (field == 9) value = uint(option);
    else if (field == 10) value = floatBitsToUint(hover);
    else if (field == 11) value = floatBitsToUint(dragY);
    else if (field == 12) value = floatBitsToUint(dragOffset);
    else if (field == 13) value = uint(outgoing);
    else if (field == 14) value = floatBitsToUint(outgoingHover);
    else if (field == 15) value = floatBitsToUint(thumbPhase);
    else if (field == 16) value = floatBitsToUint(linePhase);
    else if (field == 17) value = floatBitsToUint(shift);
    else if (field == 18) value = floatBitsToUint(elevation);
    fragColor = scrollBytes(value);
}
