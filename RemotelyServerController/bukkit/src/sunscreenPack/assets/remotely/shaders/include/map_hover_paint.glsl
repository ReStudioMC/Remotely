vec4 mapHoverGlyph(int glyph, vec2 point, vec2 size) {
    if (outside(point, vec2(0), size)) return vec4(0);
    ivec2 origin = unsignedPair(scrollDraw(glyph));
    ivec2 extent = unsignedPair(scrollDraw(glyph + 1));
    return image(point / size * vec2(extent), origin, extent, false, bvec2(false));
}

void mapHoverText(int row, vec2 point, vec3 tint, bool shadow, inout float pen, inout vec4 dst) {
    if (row == 0) return;
    int count = int(scrollDraw(row));
    for (int i = 0; i < count && pen <= point.x; i++) {
        int glyph = int(scrollDraw(row + 1 + i));
        if (glyph == 0) continue;
        vec2 metrics = mapPair(glyph + 4);
        vec2 local = point - vec2(pen, metrics.x);
        float shade = scrollFloat(glyph + 6);
        vec2 size = mapPair(glyph + 2);
        if (shadow) {
            vec4 mask = mapHoverGlyph(glyph, local - shade, size);
            vec3 color = floor(tint * 63.75) / 255.0 * mask.rgb;
            dst = vec4(mix(dst.rgb, color, mask.a), mask.a + dst.a * (1.0 - mask.a));
        }
        vec4 mask = mapHoverGlyph(glyph, local, size);
        dst = vec4(mix(dst.rgb, tint * mask.rgb, mask.a), mask.a + dst.a * (1.0 - mask.a));
        pen += metrics.y;
    }
}

void mapHoverNumber(int table, int coordinate, vec2 point, bool shadow, inout float pen, inout vec4 dst) {
    uint magnitude = uint(coordinate);
    if (coordinate < 0) {
        mapHoverText(int(scrollDraw(table + 5)), point, vec3(1), shadow, pen, dst);
        magnitude = 0u - magnitude;
    }
    uint power = 1u;
    for (uint remaining = magnitude; remaining >= 10u; remaining /= 10u) power *= 10u;
    for (; power > 0u && pen <= point.x; power /= 10u) {
        int digit = int((magnitude / power) % 10u);
        mapHoverText(int(scrollDraw(table + 6 + digit)), point, vec3(1), shadow, pen, dst);
    }
}

vec4 mapHoverPaint(vec4 scene, vec2 point, vec2 canvas) {
    int table = int(mapState(ClockSampler, 19));
    if (table == 0) return scene;
    vec2 mouse = vec2(mapSample(ClockSampler, 11), mapSample(ClockSampler, 12));
    vec2 origin = mouse + vec2(12);
    if (origin.x + 150.0 > canvas.x) origin.x = mouse.x - 160.0;
    if (origin.y + 52.0 > canvas.y) origin.y = mouse.y - 52.0;
    vec2 local = point - origin;
    if (outside(local, vec2(0), vec2(520, 60))) return scene;
    int line = int(local.y / 12.0);
    local.y -= float(line) * 12.0;
    float pen = 0.0;
    bool shadow = scrollDraw(table + 16) != 0u;
    if (line == 0) {
        int x = int(mapState(ClockSampler, 22)), z = int(mapState(ClockSampler, 23));
        mapHoverText(int(scrollDraw(table + 3)), local, vec3(1), shadow, pen, scene);
        mapHoverNumber(table, x, local, shadow, pen, scene);
        mapHoverText(int(scrollDraw(table + 4)), local, vec3(1), shadow, pen, scene);
        mapHoverNumber(table, z, local, shadow, pen, scene);
    } else if (line == 1 || line == 2) {
        uint sample = mapState(ClockSampler, 20);
        int row = int(line == 1 ? sample & 65535u : sample >> 16u);
        mapHoverText(row, local, vec3(line == 1 ? 221.0 : 187.0) / 255.0, shadow, pen, scene);
    } else {
        int player = int(mapState(ClockSampler, 21));
        if (player == 0) return scene;
        if (line == 3) mapHoverText(player, local, vec3(159, 230, 255) / 255.0, shadow, pen, scene);
        else mapHoverText(int(scrollDraw(table + 21)), local, vec3(127, 203, 154) / 255.0, shadow, pen, scene);
    }
    return scene;
}
