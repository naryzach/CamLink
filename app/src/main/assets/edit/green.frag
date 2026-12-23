// Finds green where a photosite saw red or blue: from the greens beside it or from those above and below, whichever way the photo changes less.
// The step in red or blue tells what the greens on either side miss (J. Hamilton and J. Adams, 1997).
uniform usampler2D mosaic;
uniform sampler2D slopes;
uniform vec2 corner;
uniform vec4 black;
uniform vec3 gain;
uniform vec2 red;
out vec4 color;        // green, and what the photosite saw

float at(ivec2 p) {
    p = clamp(p, ivec2(0), textureSize(mosaic, 0) - 1);
    ivec2 k = (p - ivec2(red)) & 1;
    return (float(texelFetch(mosaic, p, 0).r) - black[(p.y & 1) * 2 + (p.x & 1)]) * gain[k.x + k.y];
}

void main() {
    ivec2 here = ivec2(gl_FragCoord.xy);
    ivec2 p = ivec2(corner) + here;
    float seen = at(p);
    ivec2 k = (p - ivec2(red)) & 1;
    if (k.x + k.y == 1) {
        color = vec4(seen, seen, 0.0, 1.0);
        return;
    }
    ivec2 last = textureSize(slopes, 0) - 1;
    vec2 slope = vec2(0.0);
    for (int y = -2; y <= 2; y++) for (int x = -2; x <= 2; x++) {
        slope += texelFetch(slopes, clamp(here + ivec2(x, y), ivec2(0), last), 0).rg * float((3 - abs(x)) * (3 - abs(y)));
    }
    float left = at(p + ivec2(-1, 0)), right = at(p + ivec2(1, 0)), up = at(p + ivec2(0, -1)), down = at(p + ivec2(0, 1));
    float across = 0.5 * (left + right) + 0.25 * (2.0 * seen - at(p + ivec2(-2, 0)) - at(p + ivec2(2, 0)));
    float along = 0.5 * (up + down) + 0.25 * (2.0 * seen - at(p + ivec2(0, -2)) - at(p + ivec2(0, 2)));
    vec2 weight = 1.0 / (slope * slope + 1e-9);
    weight *= weight;
    float green = (across * weight.x + along * weight.y) / (weight.x + weight.y);
    // never far outside of what the neighbors saw
    float least = min(min(left, right), min(up, down)), most = max(max(left, right), max(up, down));
    float room = 0.5 * (most - least) + 0.002;
    color = vec4(clamp(green, least - room, most + room), seen, 0.0, 1.0);
}
