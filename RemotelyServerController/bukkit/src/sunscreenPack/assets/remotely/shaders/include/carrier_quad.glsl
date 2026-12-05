vec4 carrierQuad(bool activePass) {
    if (!activePass) return vec4(3.0, 3.0, 0.0, 1.0);
    ivec2 uv = ivec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    return vec4(vec2(uv * 2 - 1), 0.0, 1.0);
}
