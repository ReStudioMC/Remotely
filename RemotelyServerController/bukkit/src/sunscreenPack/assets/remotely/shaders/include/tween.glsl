vec2 tweenPair(inout int at, uint flags, uint bit, float movement) {
    bool full = (flags & (1u << (bit + 16u))) != 0u;
    vec2 start = readPair(at, full);
    if ((flags & (1u << bit)) == 0u) return start;
    vec2 end = readPair(at, full);
    return mix(start, end, movement);
}

vec4 tweenColor(inout int at, uint flags, uint bit, int role, vec4 weights, bool hot) {
    vec4 start = dataColor(at++);
    if ((flags & (1u << bit)) == 0u) return start;
    vec4 end = dataColor(at++);
    vec4 target = hot ? end : start;
    vec4 color = mix(start, end, role == 3 ? float(hot) : weights[role]);
    return floor(mix(color, target, lessThan(abs(color - target), vec4(.01))) * 255.0 + 0.5) / 255.0;
}

void tween(vec2 point, vec2 clipPoint, int at, int group, bool hot, bool focused, inout vec4 dst) {
    uint flags = word(at++);
    int rank = motionRank(group);
    vec4 weights = focused ? vec4(1) : vec4(motionPair(motionWord(MotionSampler, rank, 1)), motionPair(motionWord(MotionSampler, rank, 2)));
    vec2 origin = tweenPair(at, flags, 4u, weights.w);
    vec2 axis = tweenPair(at, flags, 5u, weights.w);
    vec2 relative = point - origin;
    vec2 uv;
    if ((flags & (1u << 18u)) != 0u) uv = relative / axis;
    else {
        vec2 other = tweenPair(at, flags, 6u, weights.w);
        float det = cross2(axis, other);
        if (det == 0.0) return;
        uv = vec2(cross2(relative, other), cross2(axis, relative)) / det;
    }
    if (outside(uv, vec2(0), vec2(1))) return;
    if ((flags & (1u << 17u)) != 0u) {
        vec2 lo = tweenPair(at, flags, 7u, weights.w);
        vec2 hi = tweenPair(at, flags, 8u, weights.w);
        if (outside(clipPoint, lo, hi)) return;
    }
    vec4 color = tweenColor(at, flags, 9u, int((flags >> 12u) & 3u), weights, hot);
    uint kind = flags & 15u;
    if (kind == 7u) { dst = vec4(1.0 - dst.rg, 1.0, 1.0); return; }
    if (kind == 1u || kind == 2u || kind == 4u) {
        vec4 end = tweenColor(at, flags, 10u, int((flags >> 14u) & 3u), weights, hot);
        float t = kind == 1u ? uv.x : kind == 2u ? uv.y : min(1.0, length(uv * 2.0 - 1.0));
        color = mix(color, end, t);
    } else if (kind == 3u) {
        vec2 radius = clamp(tweenPair(at, flags, 11u, weights.w), vec2(0), vec2(.5));
        if (all(greaterThan(radius, vec2(0)))) {
            vec2 corner = max(vec2(0), abs(uv - .5) - (.5 - radius)) / radius;
            if (dot(corner, corner) > 1.0) return;
        }
    } else if (kind == 5u || kind == 6u) {
        vec2 start = readPair(at, true);
        vec2 extent = readPair(at, true);
        ivec2 lo = ivec2(floor(min(start, start + extent)));
        ivec2 hi = ivec2(ceil(max(start, start + extent)));
        color *= image(start + uv * extent - vec2(lo), lo, hi - lo, kind == 6u, bvec2(false));
    }
    dst = vec4(mix(dst.rgb, color.rgb, color.a), color.a + dst.a * (1.0 - color.a));
}
