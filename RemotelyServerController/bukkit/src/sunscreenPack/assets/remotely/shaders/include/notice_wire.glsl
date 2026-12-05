int noticeTable() {
    if (scrollDraw(0) != 0x315352u || (scrollDraw(2) & 0x04000000u) == 0u) return 0;
    int table = int(scrollDraw(7)), end = int(scrollDraw(3));
    if (table < 8 || table + 2 > end || end > 65536) return 0;
    int count = int(scrollDraw(table));
    return count > 0 && count <= (end - table - 2) / 14 ? table : 0;
}

int noticeEntry(int table, int row) { return table + 2 + row * 14; }
float noticeNumber(int at) { return uintBitsToFloat(scrollDraw(at)); }
vec2 noticePoint(int at) { return vec2(noticeNumber(at), noticeNumber(at + 1)); }
float noticeEntrance(int at, float elapsed) {
    float speed = noticeNumber(at + 7);
    return speed > 0.0 ? min(1.0, elapsed * speed) : 1.0;
}
float noticeOpacity(int at, float elapsed) { return min(1.0, 2.0 * noticeEntrance(at, elapsed)); }
float noticeLift(int at, float elapsed) {
    return noticeNumber(at + 8) * pow(1.0 - noticeEntrance(at, elapsed), 3.0);
}
