float textNumber(int at) {
    return uintBitsToFloat(scrollDraw(at));
}

int textTable() {
    if (scrollDraw(0) != 0x315352u || (scrollDraw(2) & 0x08000000u) == 0u) return 0;
    int table = int(scrollDraw(6)), end = int(scrollDraw(3));
    if (table < 8 || table + 3 >= end || end > 65536) return 0;
    int count = int(scrollDraw(table));
    return count > 0 && count <= end - table - 3 ? table : 0;
}

bool textInside(int at, vec2 point) {
    vec2 lo = vec2(textNumber(at + 3), textNumber(at + 4));
    vec2 hi = vec2(textNumber(at + 5), textNumber(at + 6));
    return all(greaterThanEqual(point, lo)) && all(lessThan(point, hi));
}

bool textMultiline(int at) { return scrollDraw(at + 12) == 0xffffffffu; }

bool textFollowsScroll(int at) {
    return !textMultiline(at) && scrollDraw(at + 13) == scrollDraw(at + 14) && scrollDraw(at + 20) != 0u;
}

int textRow(int at, int key, float y, bool position) {
    int lo = 0, hi = int(scrollDraw(at + 20)) - 1;
    while (lo < hi) {
        int mid = (lo + hi + 1) / 2;
        int row = at + 22 + mid * 7;
        bool before = position ? textNumber(row + 1) <= y : int(scrollDraw(row)) <= key;
        if (before) lo = mid;
        else hi = mid - 1;
    }
    return at + 22 + lo * 7;
}

float textRowX(int row, int column) {
    int first = int(scrollDraw(row + 2)), last = int(scrollDraw(row + 3));
    int stops = int(scrollDraw(row + 6));
    int index = clamp(column, first, last) - first;
    return stops == 0 ? textNumber(row + 4) + float(index) * textNumber(row + 5) : textNumber(stops + index);
}

int textRowColumn(int row, float x) {
    int first = int(scrollDraw(row + 2)), last = int(scrollDraw(row + 3));
    int stops = int(scrollDraw(row + 6));
    if (stops == 0) {
        float step = textNumber(row + 5);
        return step <= 0.0 ? first : clamp(first + int(ceil((x - textNumber(row + 4)) / step - 0.5)), first, last);
    }
    int lo = 0, hi = last - first;
    while (lo < hi) {
        int mid = (lo + hi) / 2;
        if (x <= (textNumber(stops + mid) + textNumber(stops + mid + 1)) * 0.5) hi = mid;
        else lo = mid + 1;
    }
    if (lo == last - first) return last;
    float stop = textNumber(stops + lo);
    hi = lo;
    lo = 0;
    while (lo < hi) {
        int mid = (lo + hi) / 2;
        if (textNumber(stops + mid) < stop) lo = mid + 1;
        else hi = mid;
    }
    return first + lo;
}

ivec2 textPoint(int at, vec2 point) {
    if (textMultiline(at)) {
        int row = textRow(at, 0, point.y, true);
        return ivec2(textRowColumn(row, point.x), int(scrollDraw(row)));
    }
    int count = int(scrollDraw(at + 20));
    int column;
    if (count > 0) {
        int lo = 0, hi = count - 1;
        while (lo < hi) {
            int mid = (lo + hi) / 2;
            float left = textNumber(at + 22 + mid);
            float right = textNumber(at + 23 + mid);
            if (point.x < left + floor((right - left) * 0.5)) hi = mid;
            else lo = mid + 1;
        }
        column = int(scrollDraw(at + 19)) + lo;
    } else {
        column = clamp(int(floor((point.x - textNumber(at + 7)) / textNumber(at + 10))), 0, int(scrollDraw(at + 12)));
    }
    int row = clamp(int(floor((point.y - textNumber(at + 8)) / textNumber(at + 11))), int(scrollDraw(at + 13)), int(scrollDraw(at + 14)));
    return ivec2(column, row);
}

float textX(int at, int column) {
    int count = int(scrollDraw(at + 20));
    if (count > 0) return textNumber(at + 22 + clamp(column - int(scrollDraw(at + 19)), 0, count - 1));
    return textNumber(at + 7) + float(column) * textNumber(at + 10);
}

ivec4 textEnds(int at, sampler2D state, int offset) {
    if (scrollWord(texelFetch(state, ivec2(offset, 0), 0)) == scrollDraw(at + 1)) {
        return ivec4(scrollWord(texelFetch(state, ivec2(offset + 1, 0), 0)), scrollWord(texelFetch(state, ivec2(offset + 2, 0), 0)),
                scrollWord(texelFetch(state, ivec2(offset + 3, 0), 0)), scrollWord(texelFetch(state, ivec2(offset + 4, 0), 0)));
    }
    return ivec4(scrollDraw(at + 15), scrollDraw(at + 16), scrollDraw(at + 17), scrollDraw(at + 18));
}

ivec4 textOrder(ivec4 ends) {
    return ends.w < ends.y || (ends.w == ends.y && ends.z < ends.x) ? ends.zwxy : ends;
}

vec2 textRowEdges(int row, ivec4 ends) {
    int key = int(scrollDraw(row));
    return vec2(textRowX(row, key == ends.y ? ends.x : int(scrollDraw(row + 2))),
                textRowX(row, key == ends.w ? ends.z : int(scrollDraw(row + 3))));
}

bool textIntersects(int at, ivec4 ends, vec2 lo, vec2 hi) {
    if (all(equal(ends.xy, ends.zw))) return false;
    ends = textOrder(ends);
    float height = textNumber(at + 11);
    if (textMultiline(at)) {
        int first = textRow(at, 0, lo.y, true), last = textRow(at, 0, hi.y, true);
        for (int row = first; row <= last; row += 7) {
            int key = int(scrollDraw(row));
            float y = textNumber(row + 1);
            if (key < ends.y || key > ends.w || y >= hi.y || y + height <= lo.y) continue;
            vec2 edges = textRowEdges(row, ends);
            if (edges.y > edges.x && lo.x < edges.y && hi.x > edges.x) return true;
        }
        return false;
    }
    float origin = textNumber(at + 9);
    int first = max(ends.y, int(floor((lo.y - origin) / height)));
    int last = min(ends.w, int(ceil((hi.y - origin) / height)) - 1);
    if (first > last) return false;
    int columns = int(scrollDraw(at + 12));
    float left = textX(at, first == ends.y && first == last ? ends.x : 0);
    float right = textX(at, last == ends.w && first == last ? ends.z : columns);
    return right > left && lo.x < right && hi.x > left;
}

bool textSelected(int at, ivec4 ends, vec2 point) {
    if (all(equal(ends.xy, ends.zw))) return false;
    ends = textOrder(ends);
    if (textMultiline(at)) {
        int row = textRow(at, 0, point.y, true);
        int key = int(scrollDraw(row));
        float top = textNumber(row + 1);
        if (key < ends.y || key > ends.w || point.y < top || point.y >= top + textNumber(at + 11)) return false;
        vec2 edges = textRowEdges(row, ends);
        return point.x >= edges.x && point.x < edges.y;
    }
    int row = int(floor((point.y - textNumber(at + 9)) / textNumber(at + 11)));
    if (row < ends.y || row > ends.w) return false;
    int columns = int(scrollDraw(at + 12));
    float left = textX(at, row == ends.y ? ends.x : 0);
    float right = textX(at, row == ends.w ? ends.z : columns);
    return point.x >= left && point.x < right;
}

int textPartner(int caret, int table) {
    uint identity = scrollDraw(caret + 1);
    int count = int(scrollDraw(table));
    for (int i = 0; i < count; i++) {
        int at = int(scrollDraw(table + 3 + i));
        if (scrollDraw(at) == 10u && scrollDraw(at + 1) == identity) return at;
    }
    return 0;
}

vec2 textCaretTarget(int caret, uint owner, ivec2 focus) {
    vec2 position = vec2(textNumber(caret + 7), textNumber(caret + 8));
    if (owner == scrollDraw(caret + 1)) {
        int range = textPartner(caret, textTable());
        if (range != 0 && textMultiline(range)) {
            int row = textRow(range, focus.y, 0.0, false);
            if (int(scrollDraw(row)) == focus.y) position = vec2(textRowX(row, focus.x), textNumber(row + 1) + 1.0);
        } else if (range != 0 && scrollDraw(range + 20) != 0u) position.x = textX(range, focus.x);
    }
    return position;
}

uint textPackPosition(vec2 position) {
    uvec2 fixedPoint = uvec2(clamp(round(position * 8.0) + 32768.0, 0.0, 65535.0));
    return fixedPoint.x | fixedPoint.y << 16u;
}

vec2 textUnpackPosition(uint position) {
    return (vec2(position & 65535u, position >> 16u) - 32768.0) / 8.0;
}

vec2 textCaretPosition(int caret, sampler2D state, int offset) {
    int motion = offset == 0 ? 12 : 284;
    if (textureSize(state, 0).x > motion + 1 && scrollWord(texelFetch(state, ivec2(motion + 1, 0), 0)) == scrollDraw(caret + 1)) {
        return textUnpackPosition(scrollWord(texelFetch(state, ivec2(motion, 0), 0)));
    }
    uint owner = scrollWord(texelFetch(state, ivec2(offset, 0), 0));
    ivec2 focus = ivec2(scrollWord(texelFetch(state, ivec2(offset + 3, 0), 0)), scrollWord(texelFetch(state, ivec2(offset + 4, 0), 0)));
    return textCaretTarget(caret, owner, focus);
}

vec4 textCaretBox(int at, vec2 position, float stretch) {
    float h = textNumber(at + 9);
    vec2 size = vec2(1.0 + 2.0 * max(0.0, 1.0 - stretch), 2.0 + (h - 2.0) * stretch);
    vec2 lo = position + (vec2(1.0, h) - size) * 0.5;
    return vec4(lo, lo + size);
}
