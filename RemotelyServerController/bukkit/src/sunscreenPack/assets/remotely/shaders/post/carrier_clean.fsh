#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:carrier_read.glsl>
layout(location=0) out vec4 fragColor;

void main() {
    ivec2 point = ivec2(gl_FragCoord.xy), size = textureSize(InSampler, 0);
    fragColor = texelFetch(InSampler, point, 0);
    int columns = size.x / 128, capacity = mapCapacity(size);
    int x = point.x - (size.x % 128) / 2, y = size.y - 2 - point.y;
    if (capacity == 0 || x < 0 || x >= columns * 128 || y < 0 || y >= capacity / columns * 128 || (y & 3) == 3) return;
    int tick = mapTick(GameTime);
    int slot = (x / 128 + columns - columns / 2) % columns + y / 128 * columns;
    if ((slot + capacity - tick / 8 % capacity) % capacity >= mapLanes(capacity)) return;
    if (mapSymbol(InSampler, point) < 0) return;
    ivec2 origin = point - ivec2(x % 128, 127 - y % 128);
    int group = mapIdentity(InSampler, origin + ivec2(120, 121), 1);
    if (group < 0 || group > 544 || origin != mapOrigin(size, group, tick)) return;
    int tx = x % 128, ty = y % 128;
    int page = ty / 8, row = ty % 8;
    if ((row - row / 4) * 128 + tx < 704) {
        if (group == 544 && page != 0) return;
        int local = group < 32 ? group * 16 + page : group == 544 ? 0 :
            ((group - 32) / 16 * 4 + page / 4) * 64 + (group - 32) % 16 * 4 + page % 4;
        uint header = 0x5bc7u | uint(local) << 16u;
        ivec2 first = origin + ivec2(0, 127 - page * 8);
        for (int i = 0; i < 6; i++) {
            int symbol = mapSymbol(InSampler, first + ivec2(i, 0));
            uint mask = i == 5 ? 3u : 63u;
            if (symbol < 0 || (uint(symbol) & mask) != ((header >> uint(i * 6)) & mask)) return;
        }
    } else if (ty != 6 || tx < 120) return;
    int phase = y & 3;
    int above = min(point.y + 1 + phase, size.y - 1);
    int below = point.y - 3 + phase;
    fragColor = mix(texelFetch(InSampler, ivec2(point.x, above), 0), texelFetch(InSampler, ivec2(point.x, below), 0), float(phase + 1) * 0.25);
}
