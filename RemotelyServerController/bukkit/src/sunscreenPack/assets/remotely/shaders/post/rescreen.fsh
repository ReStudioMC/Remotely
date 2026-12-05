#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D InSampler;
uniform sampler2D PaintClockSampler;
uniform sampler2D DirtySampler;
uniform sampler2D DrawSampler;
uniform sampler2D TextureSampler;
uniform sampler2D HoverSampler;
uniform sampler2D ScrollSampler;
uniform sampler2D TextSampler;
uniform sampler2D AreaSampler;
uniform sampler2D TilesSampler;
uniform sampler2D MotionSampler;
uniform sampler2D EntranceSampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:text_wire.glsl>
#include <remotely:area_wire.glsl>
#include <remotely:paint_gate.glsl>
#include <remotely:motion.glsl>
#include <remotely:entrance.glsl>
#include <remotely:layout_motion.glsl>
#include <remotely:popup_motion.glsl>
#include <remotely:tab_closing.glsl>

layout(location = 0) out vec4 fragColor;

#include <remotely:quad.glsl>
#include <remotely:text_rows.glsl>
#include <remotely:map_wire.glsl>
#include <remotely:map_paint.glsl>

bool passes(int functionId, float a, float b) {
    if (functionId == 0) return false;
    if (functionId == 1) return a < b;
    if (functionId == 2) return a == b;
    if (functionId == 3) return a <= b;
    if (functionId == 4) return a > b;
    if (functionId == 5) return a != b;
    if (functionId == 6) return a >= b;
    return true;
}

vec4 blendFactor(int factor, vec4 src, vec4 dst) {
    if (factor == 0) return vec4(0);
    if (factor == 1) return vec4(1);
    if (factor == 2) return src;
    if (factor == 3) return 1.0 - src;
    if (factor == 4) return vec4(src.a);
    if (factor == 5) return vec4(1.0 - src.a);
    if (factor == 6) return vec4(dst.a);
    if (factor == 7) return vec4(1.0 - dst.a);
    if (factor == 8) return dst;
    if (factor == 9) return 1.0 - dst;
    return vec4(vec3(min(src.a, 1.0 - dst.a)), 1.0);
}

float number(int at) {
    return uintBitsToFloat(word(at));
}

vec2 position(int at) {
    return vec2(number(at), number(at + 1));
}

#include <remotely:model_orbit.glsl>

bool exclusiveEdge(vec2 edge) {
    return edge.y > 0.0 || (edge.y == 0.0 && edge.x < 0.0);
}

struct Scene {
    uint id;
    float depth;
    vec4 backdrop;
    float opacity;
};

void finishScene(inout Scene scene, inout vec4 dst) {
    if (scene.id == 0u) return;
    dst = mix(scene.backdrop, dst, scene.opacity * (1.0 - float(scene.id >> 16u) / 65535.0));
    scene.id = 0u;
}

void triangle(vec2 point, vec2 clipPoint, float opacity, int at, int material, vec2 pointer, vec2 shift, bool orbit,
              inout ModelOrbit camera, inout Scene scene, inout vec4 dst) {
    if (outside(clipPoint, position(material + 1), position(material + 3))) return;
    ivec3 vertex = ivec3(unsignedPair(word(at)), int(word(at + 1)));
    vec2 a = position(vertex.x), b = position(vertex.y), c = position(vertex.z);
    vec3 depth, inverse;
    bool moved = orbit && pointer.x >= 0.0;
    int flags = 0;
    if (moved) {
        flags = int(word(material + 5));
        int address = int(word(material + ((flags & 128) != 0 ? 10 : 8)));
        orbitCamera(camera, address, pointer, shift);
        vec4 va = orbitVertex(camera, vec4(a, position(vertex.x + 2)));
        vec4 vb = orbitVertex(camera, vec4(b, position(vertex.y + 2)));
        vec4 vc = orbitVertex(camera, vec4(c, position(vertex.z + 2)));
        if (min(va.w, min(vb.w, vc.w)) <= 0.0) return;
        a = va.xy;
        b = vb.xy;
        c = vc.xy;
        depth = vec3(va.z, vb.z, vc.z);
        inverse = vec3(va.w, vb.w, vc.w);
    }
    float area = cross2(b - a, c - a);
    if (area == 0.0 || area > 0.0 && (flags & 16384) != 0) return;
    float winding = sign(area);
    vec2 ab = (b - a) * winding;
    vec2 bc = (c - b) * winding;
    vec2 ca = (a - c) * winding;
    vec3 weights = vec3(cross2(bc, point - b), cross2(ca, point - c), cross2(ab, point - a));
    if (any(lessThan(weights, vec3(0)))) return;
    if ((weights.x == 0.0 && exclusiveEdge(bc)) || (weights.y == 0.0 && exclusiveEdge(ca)) || (weights.z == 0.0 && exclusiveEdge(ab))) return;
    weights /= abs(area);
    if (!moved) {
        flags = int(word(material + 5));
        if (area > 0.0 && (flags & 16384) != 0) return;
        depth = vec3(number(vertex.x + 2), number(vertex.y + 2), number(vertex.z + 2));
    }
    uint id = word(material);
    if (scene.id != id) {
        finishScene(scene, dst);
        scene.backdrop = dst;
        scene.depth = 1.0;
        scene.id = id;
        scene.opacity = opacity;
    }
    float z = dot(weights, depth);
    if (!passes(flags & 7, z, scene.depth)) return;
    if (!moved) inverse = vec3(number(vertex.x + 3), number(vertex.y + 3), number(vertex.z + 3));
    weights *= inverse;
    weights /= weights.x + weights.y + weights.z;
    vec4 color = weights.x * dataColor(vertex.x + 6) + weights.y * dataColor(vertex.y + 6) + weights.z * dataColor(vertex.z + 6);
    if ((flags & 128) != 0) {
        vec2 uv = weights.x * position(vertex.x + 4) + weights.y * position(vertex.y + 4) + weights.z * position(vertex.z + 4);
        ivec2 origin = unsignedPair(word(material + 8));
        ivec2 size = unsignedPair(word(material + 9));
        vec4 texel = image(uv * vec2(size), origin, size, (flags & 256) != 0, bvec2((flags & 512) != 0, (flags & 1024) != 0));
        if ((flags & 2048) != 0) texel.rgb = vec3(1);
        color *= texel;
    }
    if ((flags & 4096) != 0) {
        color.rgb += weights.x * dataColor(vertex.x + 7).rgb + weights.y * dataColor(vertex.y + 7).rgb + weights.z * dataColor(vertex.z + 7).rgb;
        color.rgb = min(vec3(1), color.rgb);
    }
    if (!passes((flags >> 3) & 7, color.a, number(material + 6))) return;
    if ((flags & 64) != 0) scene.depth = z;
    int blend = int(word(material + 7));
    vec4 old = dst;
    dst.rgb = color.rgb * blendFactor(blend & 15, color, old).rgb + old.rgb * blendFactor((blend >> 4) & 15, color, old).rgb;
    dst.a = color.a * blendFactor((blend >> 8) & 15, color, old).a + old.a * blendFactor((blend >> 12) & 15, color, old).a;
    dst = clamp(dst, 0.0, 1.0);
}

#include <remotely:tween.glsl>
#include <remotely:hint.glsl>

struct EntrancePose {
    vec2 shift;
    vec2 scale;
    vec2 lift;
    float opacity;
    vec4 clip;
};

EntrancePose entrancePose(int scope) {
    EntrancePose pose = EntrancePose(vec2(0), vec2(1), vec2(0), 1.0, vec4(vec2(-1e8), vec2(1e8)));
    uint now = entranceWord(EntranceSampler, 0, 2);
    for (int depth = 0; scope > 0 && depth < 16; depth++) {
        int rank = int(word(scope + 5));
        float rate = number(scope + 2);
        if (layoutScope(scope) || resizeScope(scope)) {
            vec4 source = entranceBounds(scope + 6);
            bool resize = resizeScope(scope);
            vec4 shown;
            if (resize) {
                uint dragging = entranceWord(EntranceSampler, rank, 3);
                shown = dragging == 0u ? source : resizeBounds(scope, uintBitsToFloat(entranceWord(EntranceSampler, rank, 5)));
            } else shown = layoutBounds(scope, now, entranceWord(EntranceSampler, rank, 1));
            vec2 shift = shown.xy - source.xy;
            pose.shift += shift;
            pose.clip += shift.xyxy;
            if (any(lessThanEqual(shown.zw, shown.xy))) {
                pose.opacity = 0.0;
            } else if (any(lessThan(shown.zw - shown.xy, source.zw - source.xy))) {
                vec2 resized = vec2(lessThan(shown.zw - shown.xy, source.zw - source.xy));
                vec2 edge = mix(vec2(1e8), shown.zw + vec2(4, 8), resized);
                pose.clip.zw = min(pose.clip.zw, edge);
            }
        } else if (toggleScope(scope)) {
            float value = uintBitsToFloat(entranceWord(EntranceSampler, rank, 5));
            pose.lift.x += (value - number(scope + 3)) * number(scope + 4);
        } else if (rate < 0.0) {
            uint close = entranceWord(EntranceSampler, rank, 3);
            if (tabClosingScope(scope)) {
                if (close != 0u) {
                    float rest = tabRemaining(scope, now, close);
                    vec2 origin = tabClosingOrigin(scope);
                    vec4 bounds = mix(origin.xyxy, entranceBounds(scope + 12), rest);
                    pose.clip.xy = max(pose.clip.xy, bounds.xy - vec2(1, 1));
                    pose.clip.zw = min(pose.clip.zw, bounds.zw + vec2(1, 1));
                    if (rest <= 0.0) pose.opacity = 0.0;
                }
            } else {
                vec4 transform = popupTransform(scope, now, entranceWord(EntranceSampler, rank, 1), close);
                pose.shift = pose.shift * transform.zw + transform.xy;
                pose.scale *= transform.zw;
                pose.clip = pose.clip * transform.zwzw + transform.xyxy;
            }
        } else {
            float progress = entranceProgress(now, entranceWord(EntranceSampler, rank, 1), number(scope + 1), rate);
            float rest = 1.0 - progress;
            pose.lift += position(scope + 3) * rest * rest * rest;
            pose.opacity *= min(1.0, progress * 2.0);
        }
        scope = int(word(scope));
    }
    return pose;
}

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    vec4 dst = texelFetch(InSampler, pixel, 0);
    fragColor = dst;
    if (word(0) != 0x315352u) return;
    ivec2 viewport = unsignedPair(word(1));
    uint tileFlags = word(2);
    int tile = int(tileFlags & 0x1ffffu);
    if (tile < 32 || tile > 65536 || any(lessThanEqual(viewport, ivec2(0)))) return;
    vec2 screen = vec2(textureSize(InSampler, 0));
    vec2 canvas = vec2(viewport);
    float scale = min(screen.x / canvas.x, screen.y / canvas.y);
    vec2 point = (vec2(gl_FragCoord.x, screen.y - gl_FragCoord.y) - (screen - canvas * scale) * 0.5) / scale;
    if (outside(point, vec2(0), canvas)) return;
    ivec2 cell = ivec2(point) / tile;
    int directory = int(word(3));
    int cellAt = directory + cell.y * ((viewport.x + tile - 1) / tile) + cell.x;
    if (directory < 4 || cellAt < directory || cellAt >= 65536) return;
    int list = int(word(cellAt));
    if (list <= cellAt || list >= 65536) return;
    uint flags = word(list);
    int count = int(flags & 65535u);
    if ((flags & 0x80000000u) != 0u) {
        vec4 damage = texelFetch(DirtySampler, ivec2(0), 0);
        bvec3 dirty = greaterThan(damage.rgb, vec3(0));
        int temporal = int(round(damage.a * 255.0));
        if (!dirty.r && !((temporal & 128) != 0 && (flags & 0x02000000u) != 0u) && !((temporal & 64) != 0 && (flags & 0x04000000u) != 0u) && !((temporal & 16) != 0 && (flags & 0x08000000u) != 0u) && !((dirty.g || (temporal & 8) != 0) && (flags & 0x40000000u) != 0u)
                && !(dirty.b && (flags & 0x20000000u) != 0u) && !((temporal & 35) != 0 && (flags & 0x10000000u) != 0u)) discard;
        if (!dirty.r) {
            ivec2 size = textureSize(TilesSampler, 0);
            int bin = cellAt - directory;
            if (bin < size.x * size.y && texelFetch(TilesSampler, ivec2(bin % size.x, bin / size.x), 0).r == 0.0) discard;
        }
        dst = dataColor(++list);
        fragColor = dst;
    }
    if (count == 0 || count > directory / 3 || count > (65535 - list) * 2) return;
    ivec2 selected = ivec2(0);
    bool showHint = false;
    if ((tileFlags & 0x80000000u) != 0u) {
        selected = paintSelection(texelFetch(HoverSampler, ivec2(0), 0));
        showHint = texelFetch(HoverSampler, ivec2(3, 0), 0).r > 0.5;
    }
    Scene scene = Scene(0u, 1.0, dst, 1.0);
    ModelOrbit camera = ModelOrbit(0, vec2(0), vec2(0), vec2(0), vec2(0), 0.0, vec2(0), vec2(1));
    vec2 modelPointer = vec2(-1);
    if ((flags & 0x02000000u) != 0u && textureSize(HoverSampler, 0).x > 4) {
        modelPointer = vec2(unsignedPair(scrollWord(texelFetch(HoverSampler, ivec2(4, 0), 0)))) - vec2(1.0);
    }
    int regions = (tileFlags & 0x40000000u) != 0u ? int(word(5)) : 0;
    int inner = 0, end = 0, cachedRow = 0;
    bool activeRow = false, focusRow = false;
    int rowHit = 0;
    int lastEntrance = 0;
    EntrancePose pose = EntrancePose(vec2(0), vec2(1), vec2(0), 1.0, vec4(vec2(-1e8), vec2(1e8)));
    vec2 translated = point;
    for (int i = 0; i < count || inner < end;) {
        bool child = inner < end;
        int ref;
        if (child) ref = inner++;
        else ref = (list + 1) * 2 + i++;
        int command = int((word(ref >> 1) >> uint((ref & 1) * 16)) & 65535u);
        if (command < 4 || command >= directory) continue;
        int at = command;
        uint header = word(at++);
        if (header == (9u | (1u << 27u))) {
            mapPaint(mapViewport(), point, dst);
            continue;
        }
        uint kind = header & 15u;
        bool indexed = (header & 0x8080fu) == 0x809u;
        bool moving = !indexed && kind != 15u && (tileFlags & (1u << 20u)) != 0u
            && (header & (kind == 8u ? 1u << 14u : 1u << 18u)) != 0u;
        bool selecting = (tileFlags & 0x01000000u) != 0u && (header & 32768u) != 0u;
        vec2 surfacePoint = point;
        if (moving) {
            int offset = int((header & 1024u) != 0u) + int((header & 2048u) != 0u) + int(selecting);
            int scope = int(word(at + offset));
            if (scope != lastEntrance) {
                lastEntrance = scope;
                pose = entrancePose(scope);
            }
            if (pose.opacity <= 0.0 || any(lessThanEqual(pose.scale, vec2(0.0001))) || outside(point, pose.clip.xy, pose.clip.zw)) continue;
            surfacePoint = (point - pose.shift) / pose.scale;
        }
        vec2 samplePoint = child ? translated : surfacePoint;
        uint gate = 0u;
        if ((header & 1024u) != 0u) {
            gate = word(at++);
        }
        if ((header & 2048u) != 0u) {
            int id = int(word(at++));
            if (!child) {
                int entry = scrollEntry(regions, id);
                if (regions < 6 || id <= 0 || entry + 18 >= directory) continue;
                bool scrollbar = (header & 0x04000000u) != 0u;
                if (!(scrollbar ? scrollTrack(entry, surfacePoint) : scrollInside(entry, surfacePoint))) continue;
                if (id < textureSize(ScrollSampler, 0).x) {
                    if (scrollbar) {
                        float shift = scrollSample(ScrollSampler, id, 3);
                        samplePoint[scrollHorizontal(entry) ? 0 : 1] -= shift;
                    } else samplePoint += scrollDisplacement(ScrollSampler, entry, id, 0);
                }
                if ((header & 0x8000fu) == 9u) {
                    uint source = scrollCell(command, ivec2(floor(samplePoint / vec2(16.0, 8.0))));
                    inner = int(source & 65535u) * 2;
                    end = inner + int(source >> 16u);
                    translated = samplePoint;
                    continue;
                }
            }
        }
        bool focused = false;
        if (selecting) {
            uint state = word(at++);
            int row = int(state & 65535u);
            if (row != cachedRow) {
                cachedRow = row;
                activeRow = rowSelected(row, AreaSampler, 0);
                focusRow = rowFocused(row, AreaSampler, 0);
                rowHit = int(word(row + 2) >> 16u);
            }
            if (activeRow != ((state >> 31u) != 0u)) continue;
            focused = focusRow && (rowHit == 0 || int(gate >> 2u) == rowHit) && (gate & 3u) != 2u;
        }
        if (gate != 0u && !paintVisible(gate, focused ? ivec2(int(gate >> 2u)) : selected, showHint)) continue;
        if (kind == 15u) {
            inner = (at + 1) * 2;
            end = inner + int(word(at));
            translated = samplePoint;
            continue;
        }
        vec2 clipPoint = samplePoint;
        float opacity = 1.0;
        if (moving) {
            at++;
            samplePoint -= pose.lift;
            opacity = pose.opacity;
        }
        if (kind == 9u && (header & 524288u) != 0u) {
            if (scene.id != 0u) finishScene(scene, dst);
            paintTextRows(samplePoint, clipPoint, at, opacity, dst);
        } else if (kind == 10u || kind == 11u) {
            if (scene.id != 0u) finishScene(scene, dst);
            vec4 before = dst;
            if (kind == 10u && (header & 65536u) != 0u) {
                vec2 marqueePoint = surfacePoint + (samplePoint - clipPoint);
                vec4 bounds = areaBox(at, AreaSampler, 0);
                if (outside(marqueePoint, bounds.xy, bounds.zw)) continue;
                vec2 extent = bounds.zw - bounds.xy;
                vec2 edge = extent / max(vec2(1), floor(extent + 0.5));
                vec4 fill = dataColor(at + 11), border = dataColor(at + 12);
                dst = vec4(mix(dst.rgb, fill.rgb, fill.a), fill.a + dst.a * (1.0 - fill.a));
                if (outside(marqueePoint, bounds.xy + edge, bounds.zw - edge)) dst = vec4(mix(dst.rgb, border.rgb, border.a), border.a + dst.a * (1.0 - border.a));
            } else if (kind == 10u) {
                if (textInside(at, textFollowsScroll(at) ? clipPoint : surfacePoint)
                        && textSelected(at, textEnds(at, TextSampler, 0), samplePoint)) dst = vec4(1.0 - dst.rg, 1.0, 1.0);
            } else if (textInside(at, samplePoint)) {
                float stretch = scrollDraw(at + 11) == 0u ? 1.0 : uintBitsToFloat(scrollWord(texelFetch(TextSampler, ivec2(9, 0), 0)));
                vec4 bounds = textCaretBox(at, textCaretPosition(at, TextSampler, 0), stretch);
                if (!outside(samplePoint, bounds.xy, bounds.zw)) {
                    vec4 color = dataColor(at + 10);
                    color.a = round(color.a * 255.0 * (0.15 + 0.85 * clamp(stretch, 0.0, 1.0))) / 255.0;
                    dst = vec4(mix(dst.rgb, color.rgb, color.a), color.a + dst.a * (1.0 - color.a));
                }
            }
            if (opacity < 1.0) dst = mix(before, dst, opacity);
        } else if (kind == 8u) triangle(samplePoint, clipPoint, opacity, at, int(header >> 16u), modelPointer, samplePoint - point,
                                        (header & 8192u) != 0u, camera, scene, dst);
        else {
            if (scene.id != 0u) finishScene(scene, dst);
            vec4 before = dst;
            if (kind != 12u && (header & CLIPPED) != 0u && clipPoint != samplePoint) {
                bool full = (header & FULL_CLIP) != 0u;
                vec2 lo = readPair(at, full), hi = readPair(at, full);
                if (outside(clipPoint, lo, hi)) continue;
                header &= ~CLIPPED;
            }
            if (kind == 12u) tween(samplePoint, clipPoint, at, int(gate >> 2u), focused || int(gate >> 2u) == selected.x, focused, dst);
            else if ((header & 0x0300c000u) != 0u && (gate & 3u) == 2u) hintQuad(samplePoint, at, header, int(gate >> 2u), dst);
            else if (kind == 13u || kind == 14u) quadFrame(samplePoint, at, header, int((clientNow(PaintClockSampler) / 64u) * 25u / 2u), dst);
            else quad(samplePoint, at, header, dst);
            if (opacity < 1.0) dst = mix(before, dst, opacity);
        }
    }
    finishScene(scene, dst);
    fragColor = dst;
}
