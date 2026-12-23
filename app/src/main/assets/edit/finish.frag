// The last step: sharper edges, grain, and a touch of noise that keeps smooth skies from breaking up into bands.
uniform sampler2D developed;
uniform vec2 offset;       // of this part in what was drawn before
uniform vec4 sharpen;      // how much, over how many pixels, how plain a surface may be to stay as it is, and how much of the noise to leave alone
uniform vec4 grain;        // how much, pixels of the photo per pixel here, one over its size in them, and a place to start
uniform vec2 at;           // of this part in the finished picture, in pixels here
uniform float dither;
uniform float flip;        // the height when drawing to the screen, where the bottom row comes first; 0 otherwise
uniform float warn;        // whether to mark what is pure white or black
uniform vec3 around;       // what is outside the photo
out vec4 color;

float hash(vec2 p) {
    vec3 q = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    q += dot(q, q.yzx + 33.33);
    return fract((q.x + q.y) * q.z);
}

float waves(vec2 p) {
    vec2 i = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(hash(i), hash(i + vec2(1, 0)), f.x), mix(hash(i + vec2(0, 1)), hash(i + vec2(1, 1)), f.x), f.y) - 0.5;
}

float light(vec3 c) { return dot(c, vec3(0.25, 0.6, 0.15)); }

void main() {
    vec2 here = gl_FragCoord.xy;
    if (flip > 0.0) here.y = flip - here.y;
    vec2 p = here + offset;
    ivec2 q = ivec2(floor(p));
    if (min(q.x, q.y) < 0 || any(greaterThanEqual(q, textureSize(developed, 0)))) {
        color = vec4(around, 1.0);
        return;
    }
    vec4 pixel = texelFetch(developed, q, 0);
    vec3 c = pixel.rgb;
    if (sharpen.x > 0.0) {
        vec2 px = 1.0 / vec2(textureSize(developed, 0));
        float apart = max(1.0, sharpen.y * 0.9);
        float sum = 0.0, weight = 0.0, squares = 0.0, least = 1.0, most = 0.0;
        for (int y = -2; y <= 2; y++) for (int x = -2; x <= 2; x++) {
            vec2 off = vec2(x, y) * apart;
            float v = light(textureLod(developed, (p + off) * px, 0.0).rgb);
            float w = exp(-0.5 * dot(off, off) / (sharpen.y * sharpen.y));
            sum += v * w;
            squares += v * v * w;
            weight += w;
            if (abs(x) + abs(y) <= 1) { least = min(least, v); most = max(most, v); }
        }
        float mean = sum / weight, spread = sqrt(max(squares / weight - mean * mean, 0.0));
        float v = light(c), edge = v - mean;
        edge *= smoothstep(0.0, 1.0, abs(edge) / max(sharpen.w, 1e-5));
        if (sharpen.z > 0.0) edge *= smoothstep(0.3 * sharpen.z, sharpen.z, spread);
        float room = 0.35 * (most - least) + 0.004; // thin bright and dark lines along edges give sharpening away
        c += clamp(v + sharpen.x * edge, least - room, most + room) - v;
    }
    if (grain.x > 0.0) {
        vec2 q = (here + at) * grain.y;
        float soft = max(1.0, grain.y * grain.z); // seen from afar the grains blend
        float n = 0.6 * waves(q * grain.z / soft + grain.w) + 0.4 * waves(q * grain.z * 2.3 / soft + grain.w + 17.0);
        float l = light(c);
        c += grain.x * n / soft * (0.35 + 0.65 * 4.0 * l * (1.0 - l));
    }
    if (dither > 0.0) c += (hash(here + at) + hash(here + at + 71.0) - 1.0) * dither;
    if (warn > 0.5) {
        if (min(c.r, min(c.g, c.b)) > 0.996) c = vec3(0.95, 0.2, 0.15);
        else if (max(c.r, max(c.g, c.b)) < 0.004) c = vec3(0.2, 0.4, 1.0);
    }
    color = vec4(mix(around, c, pixel.a), 1.0);
}
