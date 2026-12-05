ivec2 paintSelection(vec4 pixel) {
    ivec4 b = ivec4(round(pixel * 255.0));
    return b.rb | (b.ga << 8);
}

bool paintVisible(uint gate, ivec2 selected, bool hint) {
    int group = int(gate >> 2u);
    uint mode = gate & 3u;
    if (mode == 3u) return group <= selected.x || group > selected.y;
    if (mode == 0u) return group < selected.x || group > selected.y;
    return group == selected.x && (mode != 2u || hint);
}
