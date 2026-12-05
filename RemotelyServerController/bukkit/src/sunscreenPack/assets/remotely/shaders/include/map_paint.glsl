#ifndef REMOTELY_MAP_PAINT
#define REMOTELY_MAP_PAINT

void mapRun(int run, vec2 point, inout vec4 dst) {
    if (run <= 0) return;
    uint source = scrollCell(run, ivec2(floor(point / 64.0)));
    int start = int(source & 65535u) * 2;
    int count = int(source >> 16u);
    for (int i = 0; i < count; i++) {
        int ref = start + i;
        int command = int((word(ref >> 1) >> uint((ref & 1) * 16)) & 65535u);
        quad(point, command + 1, word(command), dst);
    }
}

void mapPaint(int table, vec2 point, inout vec4 dst) {
    if (table == 0 || !mapInside(point, table + 2)) return;
    vec2 screenCenter = (mapPair(table + 2) + mapPair(table + 4)) * 0.5;
    vec2 capturedCenter = mapPair(table + 6);
    float capturedZoom = scrollFloat(table + 8);
    vec2 localCenter = capturedCenter;
    float localZoom = capturedZoom;
    if (mapState(PaintClockSampler, 1) == scrollDraw(table)) {
        localCenter = vec2(mapSample(PaintClockSampler, 5), mapSample(PaintClockSampler, 6));
        localZoom = max(0.0001, mapSample(PaintClockSampler, 7));
    }
    vec2 capturedPoint = screenCenter + ((point - screenCenter) / localZoom + localCenter - capturedCenter) * capturedZoom;
    mapRun(int(scrollDraw(table + 18)), capturedPoint, dst);
    int markers = int(scrollDraw(table + 19));
    int count = int(scrollDraw(markers));
    for (int i = 0; i < count; i++) {
        int marker = markers + 1 + i * 3;
        vec2 origin = mapPair(marker);
        vec2 world = (origin - screenCenter) / capturedZoom + capturedCenter;
        vec2 screen = screenCenter + (world - localCenter) * localZoom;
        vec2 relative = point - screen;
        if (all(lessThan(abs(relative), vec2(16.0)))) mapRun(int(scrollDraw(marker + 2)), origin + relative, dst);
    }
}

#endif
