#ifndef REMOTELY_MAP_WIRE
#define REMOTELY_MAP_WIRE

int mapViewport() {
    if (scrollDraw(0) != 0x315352u || (scrollDraw(2) & 0x00080000u) == 0u) return 0;
    int table = int(scrollDraw(12));
    int end = int(scrollDraw(3));
    if (table < 13 || table + 20 >= end || end > 65536) return 0;
    int controls = int(scrollDraw(table + 20));
    return controls >= 0 && controls <= (end - table - 21) / 4 ? table : 0;
}

vec2 mapPair(int at) { return vec2(scrollFloat(at), scrollFloat(at + 1)); }

bool mapInside(vec2 point, int bounds) {
    return all(greaterThanEqual(point, mapPair(bounds))) && all(lessThan(point, mapPair(bounds + 2)));
}

bool mapAccepts(int table, vec2 point, uint action) {
    if (table == 0 || (scrollDraw(table + 1) & action) == 0u || !mapInside(point, table + 2)) return false;
    int count = int(scrollDraw(table + 20));
    for (int i = 0; i < count; i++) if (mapInside(point, table + 21 + i * 4)) return false;
    return true;
}

uint mapState(sampler2D state, int field) {
    return scrollWord(texelFetch(state, ivec2(field, 1), 0));
}

float mapSample(sampler2D state, int field) { return uintBitsToFloat(mapState(state, field)); }

#endif
