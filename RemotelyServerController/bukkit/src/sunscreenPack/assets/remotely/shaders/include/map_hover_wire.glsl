int mapHoverTable(int viewport) {
    if (viewport == 0 || (scrollDraw(viewport + 1) & 256u) == 0u) return 0;
    int next = viewport + 21 + int(scrollDraw(viewport + 20)) * 4;
    int end = int(scrollDraw(3));
    if (next >= end) return 0;
    int table = int(scrollDraw(next));
    return table > next && table + 22 <= end ? table : 0;
}

uint mapHoverColumn(int table, ivec2 block) {
    ivec2 chunk = block >> 4;
    int low = 0, high = int(scrollDraw(table + 19));
    int start = int(scrollDraw(table + 20));
    while (low < high) {
        int mid = (low + high) / 2;
        int row = start + mid * 3;
        ivec2 key = ivec2(scrollDraw(row), scrollDraw(row + 1));
        if (all(equal(chunk, key))) {
            int payload = int(scrollDraw(row + 2));
            uint header = scrollDraw(payload);
            int bits = int(header & 255u);
            if (bits == 0) return scrollDraw(payload + 1);
            int index = (block.x & 15) | ((block.y & 15) << 4);
            int offset = index * bits;
            uint word = scrollDraw(payload + 1 + int(header >> 8u) + offset / 32);
            return scrollDraw(payload + 1 + int((word >> uint(offset & 31)) & ((1u << uint(bits)) - 1u)));
        }
        bool after = chunk.x > key.x || (chunk.x == key.x && chunk.y > key.y);
        if (after) low = mid + 1;
        else high = mid;
    }
    return scrollDraw(table) | (scrollDraw(table + 1) << 16u);
}

uint mapHoverPlayer(int table, int viewport, vec2 point, vec2 screenCenter, vec2 center, float zoom) {
    int count = int(scrollDraw(table + 17));
    int start = int(scrollDraw(table + 18));
    float best = 1e15;
    uint hit = 0u;
    for (int i = 0; i < count; i++) {
        int player = start + i * 4;
        vec2 world = mapPair(viewport + 6) + (mapPair(player) - screenCenter) / scrollFloat(viewport + 8);
        vec2 offset = point - screenCenter - (world - center) * zoom;
        float distance = dot(offset, offset);
        if (distance <= scrollFloat(player + 2) && distance < best) {
            best = distance;
            hit = scrollDraw(player + 3);
        }
    }
    return hit;
}
