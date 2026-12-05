int cursorTable() {
    if (scrollDraw(0) != 0x315352u || (scrollDraw(2) & 0x00400000u) == 0u) return 0;
    int table = int(scrollDraw(10));
    int end = int(scrollDraw(3));
    return table >= 11 && table + 13 <= end && end <= 65536 ? table : 0;
}

vec2 cursorPosition() {
    uvec4 bytes = uvec4(round(texelFetch(PointerSampler, ivec2(0), 0) * 255.0));
    return vec2((bytes.r << 8u) | bytes.g, (bytes.b << 8u) | bytes.a);
}

float cursorNumber(int at) { return uintBitsToFloat(scrollDraw(at)); }
uint cursorStateWord(sampler2D source, int field) { return scrollWord(texelFetch(source, ivec2(field, 0), 0)); }
float cursorStateNumber(sampler2D source, int field) { return uintBitsToFloat(cursorStateWord(source, field)); }
