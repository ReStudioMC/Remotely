#include <remotely:text_wire.glsl>

bool textDirty(int at, int kind, vec2 tileLo, vec2 tileHi, vec2 shift, bool selectionChanged, bool caretChanged) {
    if (kind == 10) {
        if (!selectionChanged) return false;
        uint owner = scrollDraw(at + 1);
        if (scrollWord(texelFetch(OldSampler, ivec2(258, 0), 0)) != owner && scrollWord(texelFetch(NewSampler, ivec2(258, 0), 0)) != owner) return false;
        bool follows = textFollowsScroll(at);
        vec2 lo = max(tileLo + (follows ? shift : vec2(0)), vec2(textNumber(at + 3), textNumber(at + 4)));
        vec2 hi = min(tileHi + (follows ? shift : vec2(0)), vec2(textNumber(at + 5), textNumber(at + 6)));
        if (any(lessThanEqual(hi, lo))) return false;
        if (!follows) {
            lo += shift;
            hi += shift;
        }
        return textIntersects(at, textEnds(at, OldSampler, 258), lo, hi) || textIntersects(at, textEnds(at, NewSampler, 258), lo, hi);
    }
    if (!caretChanged && !selectionChanged) return false;
    tileLo += shift;
    tileHi += shift;
    vec4 oldBox = textCaretBox(at, textCaretPosition(at, OldSampler, 258), scrollDraw(at + 11) == 0u ? 1.0 : uintBitsToFloat(scrollWord(texelFetch(OldSampler, ivec2(267, 0), 0))));
    vec4 newBox = textCaretBox(at, textCaretPosition(at, NewSampler, 258), scrollDraw(at + 11) == 0u ? 1.0 : uintBitsToFloat(scrollWord(texelFetch(NewSampler, ivec2(267, 0), 0))));
    return (all(lessThan(tileLo, oldBox.zw)) && all(greaterThan(tileHi, oldBox.xy)))
        || (all(lessThan(tileLo, newBox.zw)) && all(greaterThan(tileHi, newBox.xy)));
}

bool textScrolled(int at, int kind, sampler2D state, vec2 lo, vec2 hi, vec2 shift) {
    if (kind == 10) {
        bool follows = textFollowsScroll(at);
        if (follows) {
            lo += shift;
            hi += shift;
        }
        lo = max(lo, vec2(textNumber(at + 3), textNumber(at + 4)));
        hi = min(hi, vec2(textNumber(at + 5), textNumber(at + 6)));
        if (any(lessThanEqual(hi, lo))) return false;
        return textIntersects(at, textEnds(at, state, 258), lo + (follows ? vec2(0) : shift), hi + (follows ? vec2(0) : shift));
    }
    float stretch = scrollDraw(at + 11) == 0u ? 1.0 : uintBitsToFloat(scrollWord(texelFetch(state, ivec2(267, 0), 0)));
    vec4 box = textCaretBox(at, textCaretPosition(at, state, 258), stretch);
    box -= shift.xyxy;
    return all(lessThan(lo, box.zw)) && all(greaterThan(hi, box.xy));
}
