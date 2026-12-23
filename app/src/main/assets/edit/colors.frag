// Finds the two colors a photosite did not see. How they differ from green changes slowly, so that is what is taken from the neighbors, most
// from those whose green is alike.
uniform sampler2D greens;
uniform vec2 corner;
uniform vec2 red;
uniform vec3 full;     // the most that red, green and blue can be
out vec4 color;

vec2 at(ivec2 p) { return texelFetch(greens, clamp(p, ivec2(0), textureSize(greens, 0) - 1), 0).rg; }

float between(float green, vec2 a, vec2 b) {
    vec2 w = 1.0 / (abs(vec2(a.x, b.x) - green) + 0.01 * green + 1e-4);
    return dot(w, vec2(a.y - a.x, b.y - b.x)) / (w.x + w.y);
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 k = (ivec2(corner) + p - ivec2(red)) & 1;
    vec2 here = at(p);
    float green = here.x;
    vec2 off; // red and blue, less green
    if (k.x + k.y == 1) {
        float across = between(green, at(p + ivec2(-1, 0)), at(p + ivec2(1, 0)));
        float down = between(green, at(p + ivec2(0, -1)), at(p + ivec2(0, 1)));
        off = k.y == 0 ? vec2(across, down) : vec2(down, across);
    } else {
        vec2 a = at(p + ivec2(-1, -1)), b = at(p + ivec2(1, -1)), c = at(p + ivec2(-1, 1)), d = at(p + ivec2(1, 1));
        vec4 w = 1.0 / (abs(vec4(a.x, b.x, c.x, d.x) - green) + 0.01 * green + 1e-4);
        float other = dot(w, vec4(a.y - a.x, b.y - b.x, c.y - c.x, d.y - d.x)) / dot(w, vec4(1.0));
        off = k.x == 0 ? vec2(here.y - green, other) : vec2(other, here.y - green);
    }
    color = mend(vec3(green + off.x, green, green + off.y), full);
}
