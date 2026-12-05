#ifndef REMOTELY_MAP_LAYOUT
#define REMOTELY_MAP_LAYOUT

const int mapPalette[64] = int[](
    0x00721e,0x835d19,0x464646,0x725c4d,0x300d0f,0x4f1519,0x6d9081,0x353535,0x6e5d55,0x126c73,0x167e86,0x251610,0x646464,0x878787,0x2e3030,0x0d0d0d,
    0x804b5d,0x58642d,0x0e7f5d,0x624613,0x6c2424,0x1e1512,0xc5c52c,0x5f4b45,0x852122,0x282b16,0x35596c,0x7a4958,0x281c18,0x392923,0x3c1f2b,0x0a5f46,
    0x7f3653,0x4b4f4f,0x43584f,0x00d93a,0x2d1720,0x485924,0xbd3031,0x8a4243,0x8e3c2e,0xa0721f,0x542b13,0xa04d4e,0x7fa796,0x542829,0x119b72,0x575c5c,
    0x562c3e,0xb4b1ac,0xd8af93,0x35391d,0x3a8e8c,0x14b485,0x706c8a,0x56333e,0x682c44,0x4c3223,0x5c191d,0x111111,0x343434,0x41354f,0xba967e,0x597569
);

int mapSymbol(sampler2D source, ivec2 point) {
    ivec3 rgb = ivec3(round(texelFetch(source, point, 0).rgb * 255.0));
    int symbol = (rgb.r + rgb.g + 9 * rgb.b) & 63;
    return mapPalette[symbol] == ((rgb.r << 16) | (rgb.g << 8) | rgb.b) ? symbol : -1;
}

int mapGroup(int address) {
    if (address < 512 || address == 8704) return address / 16;
    int tile = address - 512;
    return 32 + tile / 256 * 16 + tile % 64 / 4;
}

int mapIndex(int address) {
    if (address < 512 || address == 8704) return address % 16;
    int tile = address - 512;
    return tile / 64 % 4 * 4 + tile % 4;
}

int mapTick(float time) { return int(abs(time) * 24000.0 + 0.001); }

int mapCapacity(ivec2 screen) {
    return screen.y < 143 ? 0 : (screen.x / 128) * max(1, (screen.y - 15) / 256);
}

int mapLane(int group) {
    if (group == 544) return 0;
    if (group < 32) return 1 + group % 6;
    int tile = group - 32;
    return 7 + (tile / 16 + 3 * (tile % 16)) % 5;
}

int mapLanes(int capacity) { return clamp(capacity, 1, 12); }

ivec2 mapOrigin(ivec2 screen, int group, int tick) {
    int columns = max(1, screen.x / 128);
    int capacity = max(1, mapCapacity(screen));
    int slot = (mapLane(group) % mapLanes(capacity) + tick / 8) % capacity;
    return ivec2((screen.x % 128) / 2 + ((slot % columns + columns / 2) % columns) * 128, screen.y - 1 - (slot / columns + 1) * 128);
}

int mapIdentity(sampler2D source, ivec2 start, int stepX) {
    if (mapSymbol(source, start) != 9 || mapSymbol(source, start + ivec2(stepX, 0)) != 40 ||
        mapSymbol(source, start + ivec2(stepX * 2, 0)) != 17 || mapSymbol(source, start + ivec2(stepX * 3, 0)) != 50) return -1;
    int low = mapSymbol(source, start + ivec2(stepX * 4, 0));
    int high = mapSymbol(source, start + ivec2(stepX * 5, 0));
    if (low < 0 || high < 0 || mapSymbol(source, start + ivec2(stepX * 6, 0)) != (low ^ 63) ||
        mapSymbol(source, start + ivec2(stepX * 7, 0)) != (high ^ 63)) return -1;
    return low | high << 6;
}

#endif
