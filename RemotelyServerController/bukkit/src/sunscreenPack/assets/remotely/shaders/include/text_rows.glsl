void paintTextRows(vec2 point, vec2 clipPoint, int at, float opacity, inout vec4 dst) {
    int rows = int(word(at++));
    int count = int(word(at++)), first = int(word(at++)), bins = int(word(at++));
    float top = uintBitsToFloat(word(at++)), height = uintBitsToFloat(word(at++));
    vec2 lo = readPair(at, true), hi = readPair(at, true);
    if (outside(clipPoint, lo, hi) || height <= 0.0) return;
    int row = int(floor((point.y - top) / height));
    int bin = int(floor(point.x / 32.0));
    if (row < 0 || row >= count || bin < 0 || bin >= bins) return;
    int offset = first + row;
    int slot = rows + (offset < count ? offset : offset - count) * 512;
    uint directory = word(slot + 1 + bin);
    int start = slot + int(directory & 65535u);
    int palette = slot + int(word(slot));
    vec2 source = point - vec2(0, top + float(row) * height);
    for (uint i = 0u; i < (directory >> 16u); i++) {
        int index = int((word(start + int(i >> 2u)) >> ((i & 3u) * 8u)) & 255u);
        uint position = word(slot + 1 + bins + index);
        vec2 pointInQuad = source - vec2(position & 16383u, (position >> 14u) & 511u) / 16.0;
        int style = palette + int(position >> 23u) * 4;
        vec2 size = readPair(style, false);
        if (outside(pointInQuad, vec2(0), size)) continue;
        uint textureAddress = word(style);
        vec4 color = dataColor(style + 2);
        if (textureAddress != 0xffffffffu) {
            vec2 uv = readPair(style, false), extent = readPair(style, false);
            ivec2 origin = ivec2(floor(uv)), end = ivec2(ceil(uv + extent));
            color *= image(uv + pointInQuad / size * extent - vec2(origin), origin, end - origin, false, bvec2(false));
        }
        vec4 blended = vec4(mix(dst.rgb, color.rgb, color.a), color.a + dst.a * (1.0 - color.a));
        dst = opacity < 1.0 ? mix(dst, blended, opacity) : blended;
    }
}
