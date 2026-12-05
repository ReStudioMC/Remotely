uint areaWord(sampler2D state, int offset, int field) {
    return scrollWord(texelFetch(state, ivec2(offset + field, 0), 0));
}

float areaNumber(int at) { return uintBitsToFloat(scrollDraw(at)); }

vec4 areaBounds(int at) {
    return vec4(areaNumber(at), areaNumber(at + 1), areaNumber(at + 2), areaNumber(at + 3));
}

bool areaInside(vec2 point, vec4 bounds) {
    return all(greaterThanEqual(point, bounds.xy)) && all(lessThan(point, bounds.zw));
}

vec4 areaBox(int at, sampler2D state, int offset) {
    vec2 start, end;
    if (areaWord(state, offset, 0) == scrollDraw(at + 1)) {
        if ((areaWord(state, offset, 6) & 3u) != 3u) return vec4(0);
        start = vec2(uintBitsToFloat(areaWord(state, offset, 1)), uintBitsToFloat(areaWord(state, offset, 2)));
        end = vec2(uintBitsToFloat(areaWord(state, offset, 4)), uintBitsToFloat(areaWord(state, offset, 5)));
    } else {
        if (scrollDraw(at + 14) == 0u) return vec4(0);
        start = vec2(areaNumber(at + 15), areaNumber(at + 16));
        end = vec2(areaNumber(at + 18), areaNumber(at + 19));
    }
    return vec4(min(start, end), max(start, end));
}

bool rowSelected(int row, sampler2D state, int offset) {
    uint flags = scrollDraw(row + 2);
    if (areaWord(state, offset, 0) != scrollDraw(row)) return (flags & 1u) != 0u;
    uint gesture = areaWord(state, offset, 6);
    int mode = int(gesture >> 2u) & 3;
    bool base = (flags & 2u) != 0u;
    int order = int(scrollDraw(row + 1));
    int clicked = int(areaWord(state, offset, 9));
    if ((gesture & 2u) == 0u) {
        if (mode == 2) return clicked == order ? !base : base;
        if (mode == 1) {
            int last = int(areaWord(state, offset, 11));
            return base || (clicked >= 0 && order >= min(last < 0 ? clicked : last, clicked) && order <= max(last, clicked));
        }
        return clicked == order;
    }
    int area = int(scrollDraw(row + 4));
    if (area == 0) return (flags & 1u) != 0u;
    vec4 rowBox = areaBounds(row + 5);
    float content = areaNumber(area + 7) - areaNumber(area + 4);
    vec2 a = vec2(uintBitsToFloat(areaWord(state, offset, 1)), uintBitsToFloat(areaWord(state, offset, 3)));
    vec2 b = vec2(uintBitsToFloat(areaWord(state, offset, 4)), uintBitsToFloat(areaWord(state, offset, 10)));
    vec2 lo = min(a,b), hi = max(a,b);
    bool hit = lo.x < rowBox.z && hi.x > rowBox.x && lo.y < rowBox.w + content && hi.y > rowBox.y + content;
    return mode == 2 ? hit != base : hit || (mode == 1 && base);
}

bool rowFocused(int row, sampler2D state, int offset) {
    uint flags = scrollDraw(row + 2);
    if (areaWord(state, offset, 0) != scrollDraw(row)) return (flags & 4u) != 0u;
    return ((flags & 8u) != 0u || (flags >> 16u) == 0u) && int(areaWord(state, offset, 9)) == int(scrollDraw(row + 1));
}
