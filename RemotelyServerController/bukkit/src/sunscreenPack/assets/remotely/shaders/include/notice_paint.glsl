vec4 noticePaint(int at, vec2 point, int millis) {
    int run = int(scrollDraw(at + 11));
    if (run <= 0) return vec4(0);
    uint block = scrollCell(run, ivec2(floor(point / vec2(16, 8))));
    int refs = int(block & 65535u);
    int count = int(block >> 16u);
    vec4 paint = vec4(0);
    for (int i = 0; i < count; i++) {
        int command = int(scrollDraw(refs + (i >> 1)) >> uint((i & 1) * 16) & 65535u);
        uint header = scrollDraw(command);
        quadFrame(point, command + 1, header, millis, paint);
    }
    return paint;
}
