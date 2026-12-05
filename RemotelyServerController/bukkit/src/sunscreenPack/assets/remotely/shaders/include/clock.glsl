#ifndef REMOTELY_CLIENT_CLOCK
#define REMOTELY_CLIENT_CLOCK

uint clockWord(vec4 color) {
    uvec4 b = uvec4(round(color * 255.0));
    return b.r | (b.g << 8u) | (b.b << 16u) | (b.a << 24u);
}

uint clientNow(sampler2D source) {
    return clockWord(texelFetch(source, ivec2(1, 0), 0));
}

#endif
