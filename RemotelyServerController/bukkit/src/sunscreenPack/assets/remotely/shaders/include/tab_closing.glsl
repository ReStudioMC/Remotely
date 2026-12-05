#ifndef REMOTELY_TAB_CLOSING
#define REMOTELY_TAB_CLOSING

bool tabClosingScope(int scope) {
    return scrollDraw(scope + 2) == 0xff800000u;
}

vec2 tabClosingOrigin(int scope) {
    return vec2(uintBitsToFloat(scrollDraw(scope + 3)), uintBitsToFloat(scrollDraw(scope + 4)));
}

uint tabClose(int scope, uint now, uint oldClose, uint oldBase, bool middleEdge, vec2 pointer) {
    if (scrollDraw(scope + 7) != 0u) return oldClose == 0u ? now + 1u : oldClose;
    if (oldClose != 0u) {
        bool rejected = oldBase != scrollDraw(scope + 6);
        return rejected || now - (oldClose - 1u) >= 12800u ? 0u : oldClose;
    }
    if (!middleEdge) return 0u;
    vec2 lo = vec2(uintBitsToFloat(scrollDraw(scope + 8)), uintBitsToFloat(scrollDraw(scope + 9)));
    vec2 hi = vec2(uintBitsToFloat(scrollDraw(scope + 10)), uintBitsToFloat(scrollDraw(scope + 11)));
    return all(greaterThanEqual(pointer, lo)) && all(lessThan(pointer, hi)) ? now + 1u : 0u;
}

float tabRemaining(int scope, uint now, uint close) {
    if (close == 0u) return 1.0;
    float elapsed = float(now - (close - 1u)) / 5120.0;
    float rest = max(0.0, 1.0 - elapsed * uintBitsToFloat(scrollDraw(scope + 1)));
    return rest * rest * rest;
}

#endif
