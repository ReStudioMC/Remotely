const int scrollRecordSize = 21;

uint scrollWord(vec4 color) {
    uvec4 b = uvec4(round(color * 255.0));
    return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
}

vec4 scrollBytes(uint value) {
    return vec4(value & 255u, (value >> 8u) & 255u, (value >> 16u) & 255u, value >> 24u) / 255.0;
}

uint scrollDraw(int at) {
    return scrollWord(texelFetch(DrawSampler, ivec2(at & 511, at >> 9), 0));
}

int scrollTable() {
    if (scrollDraw(0) != 0x315352u || (scrollDraw(2) & 0x40000000u) == 0u) return 0;
    int table = int(scrollDraw(5));
    int end = int(scrollDraw(3));
    if (table < 6 || table >= end || end > 65536) return 0;
    int count = int(scrollDraw(table));
    return count >= 0 && table + 4 <= end && count <= (end - table - 4) / scrollRecordSize ? table : 0;
}

int scrollEntry(int table, int id) {
    return table + 4 + (id - 1) * scrollRecordSize;
}

float scrollFloat(int at) { return uintBitsToFloat(scrollDraw(at)); }

bool scrollHorizontal(int entry) { return (scrollDraw(entry + 18) & 2u) != 0u; }

int scrollParent(int entry) { return int(scrollDraw(entry + 18) >> 8u); }

float scrollSample(sampler2D source, int field, int row) {
    return uintBitsToFloat(scrollWord(texelFetch(source, ivec2(field, row), 0)));
}

vec2 scrollDisplacement(sampler2D source, int entry, int id, int first) {
    float movement = scrollSample(source, first + id, 0);
    if (!scrollHorizontal(entry)) return vec2(0.0, movement);
    int parent = scrollParent(entry);
    return vec2(movement, parent > 0 ? scrollSample(source, first + parent, 0) : 0.0);
}

bool scrollInside(int entry, vec2 point) {
    vec2 lo = vec2(uintBitsToFloat(scrollDraw(entry + 1)), uintBitsToFloat(scrollDraw(entry + 2)));
    vec2 hi = vec2(uintBitsToFloat(scrollDraw(entry + 3)), uintBitsToFloat(scrollDraw(entry + 4)));
    return all(greaterThanEqual(point, lo)) && all(lessThan(point, hi));
}

bool scrollTrack(int entry, vec2 point) {
    vec2 lo = vec2(scrollFloat(entry + 11), scrollFloat(entry + 12));
    vec2 hi = vec2(scrollFloat(entry + 13), scrollFloat(entry + 14));
    return all(greaterThanEqual(point, lo)) && all(lessThan(point, hi));
}

uint scrollCell(int run, ivec2 cell) {
    ivec2 local = cell - ivec2(scrollDraw(run + 2), scrollDraw(run + 3));
    ivec2 size = ivec2(scrollDraw(run + 4), scrollDraw(run + 5));
    if (any(lessThan(local, ivec2(0))) || any(greaterThanEqual(local, size))) return 0u;
    return scrollDraw(run + 6 + local.y * size.x + local.x);
}
