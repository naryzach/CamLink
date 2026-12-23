#version 300 es
// Put in front of every shader. Pictures are drawn top row first, so gl_FragCoord counts from the top left corner.
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp usampler2D;

const float DARKEST = 1.0 / 16384.0;

float luminance(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

// brightness in stops; 0 is where green is full
float stopsOf(vec3 c) { return log2(max(luminance(c), 0.0) + DARKEST); }

vec3 encode(vec3 c) { return mix(12.92 * c, 1.055 * pow(max(c, 1e-6), vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c)); }
vec3 decode(vec3 c) { return mix(c / 12.92, pow((max(c, 0.0) + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)); }

// Oklab (B. Ottosson, 2020): lightness, and two axes of color in which equal steps look equal
vec3 toLab(vec3 c) {
    vec3 lms = mat3(0.4122214708, 0.2119034982, 0.0883024619, 0.5363325363, 0.6806995451, 0.2817188376, 0.0514459929, 0.1073969566, 0.6299787005) * c;
    lms = sign(lms) * pow(abs(lms), vec3(1.0 / 3.0));
    return mat3(0.2104542553, 1.9779984951, 0.0259040371, 0.7936177850, -2.4285922050, 0.7827717662, -0.0040720468, 0.4505937099, -0.8086757660) * lms;
}
vec3 fromLab(vec3 lab) {
    vec3 lms = mat3(1.0, 1.0, 1.0, 0.3963377774, -0.1055613458, -0.0894841775, 0.2158037573, -0.0638541728, -1.2914855480) * lab;
    return mat3(4.0767416621, -1.2684380046, -0.0041960863, -3.3077115913, 2.6097574011, -0.7034186147, 0.2309699292, -0.3413193965, 1.7076147010) * (lms * lms * lms);
}

// the middle of the first and last entry of a table are the ends of its range
float entry(float t, float count) { return (clamp(t, 0.0, 1.0) * (count - 1.0) + 0.5) / count; }

// Where photosites are full, their color lies: green is full first, and what is left looks pink. As long as only green is full, the others say how
// much brighter it must have been. Where two are full nothing is known about the color any more, and grey looks best. The last number is how much
// is known about it.
vec4 mend(vec3 c, vec3 full) {
    vec3 isFull = smoothstep(0.92, 0.99, c / full);
    c.g = mix(c.g, max(c.g, 0.5 * (c.r + c.b)), isFull.g);
    float two = max(isFull.g * max(isFull.r, isFull.b), isFull.r * isFull.b);
    return vec4(mix(c, vec3(max(c.r, max(c.g, c.b))), two), 1.0 - two);
}

// from a place in the finished picture to the same place in the photo as it is stored, both in pixels
vec2 place(vec2 at, mat3 toPhoto, vec2 size, vec2 lens) {
    vec2 p = (toPhoto * vec3(at, 1.0)).xy;
    vec2 off = p - 0.5 * size;
    float r2 = dot(off, off) / (0.25 * dot(size, size));
    return 0.5 * size + off * (1.0 + lens.x * r2) * lens.y;
}
