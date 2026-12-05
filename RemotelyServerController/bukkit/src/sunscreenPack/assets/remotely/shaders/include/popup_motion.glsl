#ifndef REMOTELY_POPUP_MOTION
#define REMOTELY_POPUP_MOTION

float popupNumber(int at) { return uintBitsToFloat(scrollDraw(at)); }
vec2 popupPair(int at) { return vec2(popupNumber(at), popupNumber(at + 1)); }

float popupRest(float seconds, float rate) {
    if (seconds <= 0.0) return 1.0;
    return pow(max(0.0, 1.0 - rate / 60.0), seconds * 60.0);
}

vec4 popupTransform(int scope, uint now, uint start, uint close) {
    vec2 origin = popupPair(scope + 6), end = popupPair(scope + 8);
    vec2 extent = max(vec2(1.0), end - origin);
    vec2 scale;
    vec2 placed;
    if (close != 0u) {
        float progress = clamp(float(now - (close - 1u)) * popupNumber(scope + 19) / 5120.0, 0.0, 1.0);
        float rest = 1.0 - progress;
        scale = vec2(rest * rest * rest);
        placed = origin + extent * (1.0 - scale) * 0.5;
    } else {
        float age = float(now - start) / 5120.0;
        vec2 begin = popupPair(scope + 10), firstSize = popupPair(scope + 12) - begin;
        vec2 drift = (begin - origin) * popupRest(age, popupNumber(scope + 18));
        drift = mix(vec2(0), drift, step(vec2(0.5), abs(drift)));
        vec2 remaining = (firstSize - extent) * popupRest(age, -popupNumber(scope + 2));
        remaining = mix(vec2(0), remaining, step(vec2(0.5), abs(remaining)));
        scale = max(vec2(0.0), (extent + remaining) / extent);
        placed = origin + drift;
    }
    return vec4(placed - origin * scale, scale);
}

bool popupCloseHit(int scope, uint now, uint start, vec2 point) {
    vec2 begin = popupPair(scope + 14), end = popupPair(scope + 16);
    vec4 transform = popupTransform(scope, now, start, 0u);
    return all(greaterThanEqual(point, begin)) && all(lessThan(point, end))
        && all(greaterThanEqual(point, begin * transform.zw + transform.xy))
        && all(lessThan(point, end * transform.zw + transform.xy));
}

#endif
