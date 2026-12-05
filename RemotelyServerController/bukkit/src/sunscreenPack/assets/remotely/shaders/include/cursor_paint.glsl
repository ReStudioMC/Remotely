vec4 cursorPaint(int part, vec2 point) {
    vec4 result = vec4(0);
    int count = min(int(scrollDraw(part)), 32);
    for (int i = 0; i < count; i++) {
        int at = part + 1 + i * 7;
        uint kind = scrollDraw(at);
        vec2 origin = vec2(cursorNumber(at + 1), cursorNumber(at + 2));
        vec2 size = vec2(cursorNumber(at + 3), cursorNumber(at + 4));
        if (outside(point, origin, origin + size)) continue;
        vec4 color = dataColor(at + 5);
        if (kind == 1u || kind == 2u) {
            vec2 uv = (point - origin) / size;
            color = mix(color, dataColor(at + 6), kind == 1u ? uv.x : uv.y);
        }
        color.rgb *= color.a;
        result = color + result * (1.0 - color.a);
    }
    return result;
}

vec2 cursorCoordinates(vec2 point, vec2 origin, vec2 size, float originalSize, float degrees) {
    float angle = radians(degrees), c = cos(angle), s = sin(angle);
    vec2 delta = point - origin;
    return vec2(delta.x * c + delta.y * s, delta.y * c - delta.x * s) * originalSize / max(size, 0.01);
}

vec4 cursorLayer(vec4 scene, vec2 point, int table) {
    if (cursorStateWord(CursorSampler, 0) != scrollDraw(table)) return scene;
    vec2 origin = cursorPosition();
    float bodySize = cursorNumber(table + 1), tailSize = cursorNumber(table + 2);
    vec2 tail = vec2(cursorStateNumber(CursorSampler, 2), cursorStateNumber(CursorSampler, 3));
    vec2 margin = vec2(max(bodySize, tailSize) * 1.5 + 65.0);
    if (outside(point, min(origin, tail) - margin, max(origin, tail) + margin)) return scene;
    int normal = int(scrollDraw(table + 10)), hovered = int(scrollDraw(table + 11)), tailPart = int(scrollDraw(table + 12));
    if (cursorStateWord(CursorSampler, 13) == 1u) {
        vec2 p = abs(point - origin);
        bool stem = p.x < 0.8 && p.y < 5.0;
        bool cap = p.x < 2.8 && abs(p.y - 5.0) < 0.8;
        if (stem || cap) return vec4(vec3(1.0) - scene.rgb, 1.0);
        return scene;
    }
    float angle = cursorStateNumber(CursorSampler, 4);
    float factor = cursorStateNumber(CursorSampler, 5);
    float exchange = smoothstep(0.0, 1.0, cursorStateNumber(CursorSampler, 6));
    float tint = cursorStateNumber(CursorSampler, 7);
    float lift = cursorStateNumber(CursorSampler, 8) * cursorNumber(table + 8);
    float stretch = cursorStateNumber(CursorSampler, 9);
    float magnitude = abs(stretch);
    float widthFactor = 1.0 - 0.7 * min(1.0, magnitude / 50.0);
    vec2 body = origin + vec2(1.0, 3.0 + min(stretch, 0.0));
    vec2 dimensions = vec2(bodySize * factor * widthFactor, bodySize * factor + magnitude);
    vec2 mainDimensions = mix(dimensions, vec2(tailSize), exchange);
    vec2 tailDimensions = mix(vec2(tailSize), dimensions, exchange);
    vec2 orbit = sin(3.14159265 * exchange) * vec2(tail.y - body.y, body.x - tail.x) * 0.5;
    vec2 mainPosition = mix(body, tail + tailSize - mainDimensions, exchange) + orbit;
    vec2 tailPosition = mix(tail, body + dimensions - tailDimensions, exchange) - orbit;
    vec2 mainPoint = cursorCoordinates(point, mainPosition, mainDimensions, round(bodySize), angle) - vec2(0, lift);
    vec2 tailPoint = cursorCoordinates(point, tailPosition, tailDimensions, round(tailSize), 0.0)
            - vec2(0, cursorNumber(table + 8));
    vec4 mainPaint = vec4(0), tailPaint = vec4(0);
    if (!outside(mainPoint, vec2(-2), vec2(round(bodySize) + 5.0)))
        mainPaint = mix(cursorPaint(normal, mainPoint), cursorPaint(hovered, mainPoint), tint);
    if (!outside(tailPoint, vec2(-2), vec2(round(tailSize) + 5.0))) tailPaint = cursorPaint(tailPart, tailPoint);
    vec4 paint = exchange < 0.5 ? tailPaint + mainPaint * (1.0 - tailPaint.a) : mainPaint + tailPaint * (1.0 - mainPaint.a);
    return paint + scene * (1.0 - paint.a);
}
