#include <remotely:clock.glsl>
#include <remotely:motion_state.glsl>

int motionTable(int table, int count, int stride) {
    return table + 1 + count * stride;
}

int motionRecord(int group) {
    int table = int(scrollDraw(4));
    int count = int(scrollDraw(table));
    int stride = (scrollDraw(2) & 0x40000000u) != 0u ? 8 : 7;
    return motionTable(table, count, stride) + (group - 1) * 10;
}

int motionRank(int group) { return int(scrollDraw(motionRecord(group))); }

vec2 motionPair(uint data) {
    return vec2(data & 65535u, data >> 16u) / 65535.0;
}
