#ifndef REMOTELY_DROPDOWN_WIRE
#define REMOTELY_DROPDOWN_WIRE

int dropdownTable() {
    if (scrollDraw(0) != 0x315352u || (scrollDraw(2) & 0x00800000u) == 0u) return 0;
    int address = int(scrollDraw(8));
    return address >= 12 && address < int(scrollDraw(3)) ? address : 0;
}

int dropdownAddress(int table, int row) { return int(scrollDraw(table + 2 + row)); }
float dropdownNumber(int at) { return uintBitsToFloat(scrollDraw(at)); }

vec4 dropdownBounds(int at) {
    return vec4(dropdownNumber(at), dropdownNumber(at + 1), dropdownNumber(at + 2), dropdownNumber(at + 3));
}

bool dropdownInside(vec2 point, vec4 bounds) {
    return all(greaterThanEqual(point, bounds.xy)) && all(lessThan(point, bounds.zw));
}

vec4 dropdownPanel(int at, float progress) {
    vec4 panel = dropdownBounds(at + 6);
    float unit = dropdownNumber(at + 37);
    float shown = floor((panel.w - panel.y) * progress / unit + 0.5) * unit;
    if ((scrollDraw(at + 1) & 1u) != 0u) panel.y = panel.w - shown;
    else panel.w = panel.y + shown;
    return panel;
}

uint dropdownState(sampler2D source, int field, int row) {
    return scrollWord(texelFetch(source, ivec2(field, row), 0));
}

vec4 dropdownTrack(int at, vec4 panel) {
    vec4 full = dropdownBounds(at + 6);
    float unitX = dropdownNumber(at + 36);
    float unitY = dropdownNumber(at + 37);
    float top = (scrollDraw(at + 1) & 1u) != 0u ? full.y : panel.y;
    return vec4(full.z - 6.0 * unitX, top + unitY, full.z - 2.0 * unitX, panel.w);
}

struct DropdownThumb { float top; float height; float travel; float range; };

DropdownThumb dropdownThumb(int at, vec4 track, float offset) {
    vec4 full = dropdownBounds(at + 6);
    float unit = dropdownNumber(at + 37);
    float trackHeight = max(0.0, track.w - track.y);
    float viewport = (scrollDraw(at + 1) & 1u) != 0u ? full.w - full.y : trackHeight;
    float total = float(scrollDraw(at + 12)) * dropdownNumber(at + 11);
    float height = min(trackHeight, max(10.0, floor(trackHeight * viewport / max(total, 1.0) / unit)) * unit);
    float range = max(0.0, total - viewport);
    float travel = trackHeight - height;
    return DropdownThumb(track.y + travel * clamp(offset / max(unit, range), 0.0, 1.0), height, travel, range);
}

bool dropdownHeaderVisible(int at, float shift) {
    int scope = int(scrollDraw(at + 30));
    if (scope == 0) return true;
    int parent = scrollEntry(int(scrollDraw(5)), scope);
    vec4 header = dropdownBounds(at + 2);
    return header.y - shift < scrollFloat(parent + 4) && header.w - shift > scrollFloat(parent + 2);
}

bool dropdownHeaderHit(int at, vec2 pointer, float shift) {
    int scope = int(scrollDraw(at + 30));
    if (scope > 0 && !scrollInside(scrollEntry(int(scrollDraw(5)), scope), pointer)) return false;
    return dropdownInside(pointer + vec2(0, shift), dropdownBounds(at + 2));
}

uint dropdownAt(sampler2D source, vec2 pointer) {
    int table = dropdownTable();
    if (table == 0) return 0u;
    uint session = scrollDraw(table + 1);
    int count = min(int(scrollDraw(table)), textureSize(source, 0).y);
    for (int row = count - 1; row >= 0; row--) {
        int at = dropdownAddress(table, row);
        uint identity = scrollDraw(at);
        if (dropdownState(source, 0, row) != identity || dropdownState(source, 1, row) != session) continue;
        uint state = dropdownState(source, 3, row);
        if ((state & 2u) == 0u) continue;
        float phase = uintBitsToFloat(dropdownState(source, 4, row));
        float shift = uintBitsToFloat(dropdownState(source, 17, row));
        if (dropdownHeaderVisible(at, shift) && dropdownInside(pointer + vec2(0, shift), dropdownPanel(at, phase))) return identity;
    }
    return 0u;
}

#endif
