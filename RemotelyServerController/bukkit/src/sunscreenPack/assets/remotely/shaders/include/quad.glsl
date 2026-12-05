const uint AXIS_ALIGNED = 16u;
const uint FULL_GEOMETRY = 32u;
const uint CLIPPED = 64u;
const uint FULL_CLIP = 128u;
const uint WHITE = 256u;
const uint FULL_UV = 512u;

vec4 dataColor(int at) {
    return texelFetch(DrawSampler, ivec2(at & 511, at >> 9), 0);
}

uint word(int at) {
    uvec4 b = uvec4(round(dataColor(at) * 255.0));
    return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
}

ivec2 unsignedPair(uint value) {
    return ivec2(value & 65535u, value >> 16u);
}

vec2 readPair(inout int at, bool full) {
    uint a = word(at++);
    if (full) {
        uint b = word(at++);
        return vec2(uintBitsToFloat(a), uintBitsToFloat(b));
    }
    return vec2(int(a << 16u) >> 16, int(a) >> 16) / 16.0;
}

bool outside(vec2 p, vec2 lo, vec2 hi) {
    return any(lessThan(p, lo)) || any(greaterThanEqual(p, hi));
}

float cross2(vec2 a, vec2 b) {
    return a.x * b.y - a.y * b.x;
}

ivec2 sourceTexel(ivec2 p, ivec2 size, bvec2 repeatAxis) {
    ivec2 result = clamp(p, ivec2(0), size - 1);
    if (repeatAxis.x) result.x = (p.x % size.x + size.x) % size.x;
    if (repeatAxis.y) result.y = (p.y % size.y + size.y) % size.y;
    return result;
}

vec4 image(vec2 uv, ivec2 origin, ivec2 size, bool linearFilter, bvec2 repeatAxis) {
    if (any(lessThanEqual(size, ivec2(0)))) return vec4(0);
    if (!linearFilter) return texelFetch(TextureSampler, origin + sourceTexel(ivec2(floor(uv)), size, repeatAxis), 0);
    vec2 samplePos = uv - 0.5;
    ivec2 base = ivec2(floor(samplePos));
    vec2 t = fract(samplePos);
    vec4 a = texelFetch(TextureSampler, origin + sourceTexel(base, size, repeatAxis), 0);
    vec4 b = texelFetch(TextureSampler, origin + sourceTexel(base + ivec2(1, 0), size, repeatAxis), 0);
    vec4 c = texelFetch(TextureSampler, origin + sourceTexel(base + ivec2(0, 1), size, repeatAxis), 0);
    vec4 d = texelFetch(TextureSampler, origin + sourceTexel(base + ivec2(1, 1), size, repeatAxis), 0);
    return mix(mix(a, b, t.x), mix(c, d, t.x), t.y);
}

void quadFrame(vec2 point, int at, uint header, int elapsedMillis, inout vec4 dst) {
    if ((header & CLIPPED) != 0u) {
        bool full = (header & FULL_CLIP) != 0u;
        vec2 lo = readPair(at, full);
        vec2 hi = readPair(at, full);
        if (outside(point, lo, hi)) return;
    }
    bool full = (header & FULL_GEOMETRY) != 0u;
    vec2 relative = point - readPair(at, full);
    vec2 axis = readPair(at, full);
    vec2 uv;
    if ((header & AXIS_ALIGNED) != 0u) uv = relative / axis;
    else {
        vec2 other = readPair(at, full);
        uv = vec2(cross2(relative, other), cross2(axis, relative)) / cross2(axis, other);
    }
    if (outside(uv, vec2(0), vec2(1))) return;
    uint kind = header & 15u;
    if (kind == 7u) {
        dst = vec4(1.0 - dst.rg, 1.0, 1.0);
        return;
    }
    vec4 color = vec4(1);
    if ((header & WHITE) == 0u) color = dataColor(at++);
    if (kind == 13u) {
        float aspect = uintBitsToFloat(word(at));
        vec2 size = vec2(aspect,1.0);
        float radius = max(aspect,1.0) * 1.5;
        float phase = sin(float(elapsedMillis) / 1200.0) + 0.1;
        vec2 center = vec2(-radius + (aspect + radius * 1.7) * phase,-radius * 0.2);
        color.a *= 1.0 - min(1.0, length(uv * size - center) / radius);
    } else if (kind == 14u) {
        int table = int(word(at++));
        uint random = word(at++) ^ uint(elapsedMillis / 50) * 0x9e3779b9u;
        uint style = word(at);
        random ^= random >> 16u;
        random *= 0x7feb352du;
        random ^= random >> 15u;
        int variant = table + 5 + int(random % max(1u,word(table))) * 6;
        int bounds = table + 1;
        vec2 lo = readPair(bounds,true), hi = readPair(bounds,true);
        vec2 position = mix(lo,hi,uv);
        ivec2 origin = unsignedPair(word(variant++)), extent = unsignedPair(word(variant++));
        vec2 size = readPair(variant,true), metrics = readPair(variant,true);
        if ((style & 2u) != 0u) position -= metrics.y;
        if ((style & 4u) != 0u) position.x -= metrics.y;
        position.y -= metrics.x;
        if ((style & 1u) != 0u) position.x -= (0.5 - position.y / size.y) * size.y * 0.25;
        if (outside(position,vec2(0),size)) return;
        color *= image(position / size * vec2(extent),origin,extent,false,bvec2(false));
    } else if (kind == 1u || kind == 2u || kind == 4u) {
        float t = kind == 1u ? uv.x : kind == 2u ? uv.y : min(1.0, length(uv * 2.0 - 1.0));
        color = mix(color, dataColor(at), t);
    } else if (kind == 3u) {
        vec2 radius = vec2(unsignedPair(word(at))) / 65535.0;
        if (all(greaterThan(radius, vec2(0)))) {
            vec2 corner = max(vec2(0), abs(uv - 0.5) - (0.5 - radius)) / radius;
            if (dot(corner, corner) > 1.0) return;
        }
    } else if (kind == 5u || kind == 6u) {
        bool fullUv = (header & FULL_UV) != 0u;
        vec2 start = readPair(at, fullUv);
        vec2 extent = readPair(at, fullUv);
        if ((header & 16384u) != 0u) {
            int frames = int(word(at++)), millis = int(word(at++));
            start.y += float(elapsedMillis / max(1, millis) % max(1, frames)) * extent.y;
        }
        ivec2 lo = ivec2(floor(min(start, start + extent)));
        ivec2 hi = ivec2(ceil(max(start, start + extent)));
        color *= image(start + uv * extent - vec2(lo), lo, hi - lo, kind == 6u, bvec2(false));
    }
    dst = vec4(mix(dst.rgb, color.rgb, color.a), color.a + dst.a * (1.0 - color.a));
}

void quad(vec2 point, int at, uint header, inout vec4 dst) { quadFrame(point, at, header, 0, dst); }
