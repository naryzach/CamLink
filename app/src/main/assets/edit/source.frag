// Takes the photo's pixels to where they are in the finished picture, and gives them their colors for the light that was chosen: linear sRGB.
uniform sampler2D image;
uniform mat3 toPhoto;    // from pixels here to pixels of the photo
uniform vec2 size;       // of the photo
uniform vec2 lens;
uniform vec4 window;     // the corner of the image in the photo, and one over its size there
uniform float sharp;     // whether to weigh 4x4 pixels when it falls between them, or just let the graphics chip average
uniform float isRaw;
uniform vec3 balance;
uniform mat3 colors;
out vec4 color;

// Catmull and Rom's curve through the pixels, in nine looks of the graphics chip
vec4 between(vec2 at) {
    vec2 count = vec2(textureSize(image, 0));
    vec2 p = at * count;
    vec2 middle = floor(p - 0.5) + 0.5;
    vec2 f = p - middle;
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);
    vec2 w12 = w1 + w2;
    vec2 t0 = (middle - 1.0) / count, t12 = (middle + w2 / w12) / count, t3 = (middle + 2.0) / count;
    vec4 sum = textureLod(image, vec2(t0.x, t0.y), 0.0) * w0.x * w0.y + textureLod(image, vec2(t12.x, t0.y), 0.0) * w12.x * w0.y + textureLod(image, vec2(t3.x, t0.y), 0.0) * w3.x * w0.y
        + textureLod(image, vec2(t0.x, t12.y), 0.0) * w0.x * w12.y + textureLod(image, vec2(t12.x, t12.y), 0.0) * w12.x * w12.y + textureLod(image, vec2(t3.x, t12.y), 0.0) * w3.x * w12.y
        + textureLod(image, vec2(t0.x, t3.y), 0.0) * w0.x * w3.y + textureLod(image, vec2(t12.x, t3.y), 0.0) * w12.x * w3.y + textureLod(image, vec2(t3.x, t3.y), 0.0) * w3.x * w3.y;
    return max(sum, 0.0);
}

void main() {
    vec2 p = place(gl_FragCoord.xy, toPhoto, size, lens);
    vec2 at = (p - window.xy) * window.zw;
    vec4 seen = sharp > 0.5 ? between(at) : texture(image, at);
    vec3 c = seen.rgb * balance;
    c = colors * mix(vec3(max(c.r, max(c.g, c.b))), c, min(seen.a, 1.0)); // where the color is not known, any light makes it grey
    if (isRaw > 0.5) {
        // colors too strong for a screen are eased towards the edge of what it can show, not cut off
        float most = max(c.r, max(c.g, c.b));
        if (most > 0.0) {
            vec3 off = 1.0 - c / most;
            vec3 over = max(off - 0.8, 0.0);
            c = most * (1.0 - min(off, 0.8) - over / (1.0 + over / 0.3));
        }
    }
    // outside the photo there is nothing; the edge is one pixel wide
    vec2 edge = min(p, size - p) / max(length(toPhoto[0].xy), 1e-6) + 0.5;
    color = vec4(c, clamp(min(edge.x, edge.y), 0.0, 1.0));
}
