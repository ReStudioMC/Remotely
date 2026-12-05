#ifndef REMOTELY_LAYOUT_MOTION
#define REMOTELY_LAYOUT_MOTION

bool layoutScope(int scope) {
    return scrollDraw(scope + 2) == 0xff800001u;
}

bool toggleScope(int scope) {
    return scrollDraw(scope + 2) == 0xff800002u;
}

bool resizeScope(int scope) {
    return scrollDraw(scope + 2) == 0xff800003u;
}

vec4 resizeBounds(int scope, float position) {
    float minimum = scrollFloat(scope + 23);
    float maximum = scrollFloat(scope + 24);
    float amount = clamp((position - minimum) / max(0.001, maximum - minimum), 0.0, 1.0);
    return mix(vec4(scrollFloat(scope + 10), scrollFloat(scope + 11), scrollFloat(scope + 12), scrollFloat(scope + 13)),
            vec4(scrollFloat(scope + 14), scrollFloat(scope + 15), scrollFloat(scope + 16), scrollFloat(scope + 17)), amount);
}

vec4 entranceBounds(int at) {
    return vec4(scrollFloat(at), scrollFloat(at + 1), scrollFloat(at + 2), scrollFloat(at + 3));
}

vec4 layoutBounds(int scope, uint now, uint start) {
    vec4 origin = entranceBounds(scope + 10);
    vec4 target = entranceBounds(scope + 14);
    vec4 a = vec4(origin.xy, origin.zw - origin.xy);
    vec4 b = vec4(target.xy, target.zw - target.xy);
    float elapsed = float(now - start) / 5120.0;
    vec2 rates = vec2(scrollFloat(scope + 1), scrollFloat(scope + 3));
    vec2 remainder = exp(-rates * elapsed);
    if (rates.x <= 0.0) remainder.x = 0.0;
    if (rates.y <= 0.0) remainder.y = 0.0;
    vec4 delta = (a - b) * remainder.xxyy;
    vec4 shown = b + mix(delta, vec4(0), lessThan(abs(delta), vec4(0.5)));
    return vec4(shown.xy, shown.xy + max(vec2(0), shown.zw));
}

#endif
