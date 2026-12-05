vec2 hintEdge(vec2 edge, vec2 fullSize, vec2 size) {
    return mix(edge, size - (fullSize - edge), greaterThan(edge, fullSize * 0.5));
}

void hintQuad(vec2 point, int at, uint header, int group, inout vec4 dst) {
    int record = motionRecord(group);
    int rank = int(word(record));
    float progress = float(motionWord(MotionSampler, rank, 3) & 65535u) / 65535.0;
    if (progress <= 0.0) return;
    uint kind = header & 15u;
    int millis = kind == 13u || kind == 14u ? int((clientNow(PaintClockSampler) / 64u) * 25u / 2u) : 0;
    if (progress == 1.0) { quadFrame(point, at, header, millis, dst); return; }
    vec2 fullPos = position(record + 5);
    vec2 fullSize = position(record + 7);
    uint style = word(record + 9);
    vec2 size = max(vec2(.01), fullSize * progress);
    vec2 pos = fullPos + (fullSize - size) * vec2(.5, (style & 1u) != 0u ? 0.0 : 1.0);
    int shape = at;
    if ((header & CLIPPED) != 0u) shape += (header & FULL_CLIP) != 0u ? 4 : 2;
    bool full = (header & FULL_GEOMETRY) != 0u;
    vec2 origin = readPair(shape, full);
    if ((header & 0x01004000u) != 0u) {
        vec2 extent = readPair(shape, full);
        vec2 outlineSize = ceil(size);
        vec2 base = ceil(fullSize);
        vec2 lo = hintEdge(round((origin - fullPos) * base / fullSize), base, outlineSize) * size / outlineSize + pos;
        vec2 hi = hintEdge(round((origin + extent - fullPos) * base / fullSize), base, outlineSize) * size / outlineSize + pos;
        if (outside(point, lo, hi)) return;
        vec4 color = (header & WHITE) != 0u ? vec4(1) : dataColor(shape);
        dst = vec4(mix(dst.rgb, color.rgb, color.a), color.a + dst.a * (1.0 - color.a));
    } else {
        if (outside(point, pos, pos + size)) return;
        int lines = int(style >> 16u);
        int height = int((style >> 1u) & 32767u);
        float index = clamp(floor((origin.y - fullPos.y - 5.0) / float(max(1, height)) + .5), 0.0, float(max(0, lines - 1)));
        float totalDelay = min(.42, float(max(0, lines - 1)) * .11);
        float delay = lines <= 1 ? 0.0 : totalDelay * index / float(lines - 1);
        float fade = floor(255.0 * clamp((progress - delay) / max(.01, 1.0 - totalDelay), 0.0, 1.0)) / 255.0;
        vec4 ink = dst;
        quadFrame(point + fullPos - pos, at, header, millis, ink);
        dst = mix(dst, ink, fade);
    }
}
