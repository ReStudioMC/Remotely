uint stateWord(vec4 color) {
    uvec4 b = uvec4(round(color * 255.0));
    return b.r | b.g << 8u | b.b << 16u | b.a << 24u;
}

vec4 stateColor(uint word) {
    return vec4(uvec4(word, word >> 8u, word >> 16u, word >> 24u) & 255u) / 255.0;
}

uint stateValue(sampler2D source, int index) {
    return stateWord(texelFetch(source, ivec2(index, 0), 0));
}

ivec2 tagPoint(int address) {
    return ivec2(address & 511, address >> 9);
}
