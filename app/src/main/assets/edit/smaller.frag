// A picture at half its size, made from the next larger one: each pixel is the average of what it covers.
uniform sampler2D image;
uniform float from; // which size to read
out vec4 color;

// How much the pixels 2i, 2i + 1 and 2i + 2 count for pixel i. When their number is odd, each covers a little more than two.
vec3 shares(int i, int count) {
    if (count % 2 == 0) return vec3(0.5, 0.5, 0.0);
    int made = count / 2;
    return vec3(made - i, made, i + 1) / float(count);
}

void main() {
    int size = int(from + 0.5);
    ivec2 count = textureSize(image, size);
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec3 across = shares(p.x, count.x);
    vec3 down = shares(p.y, count.y);
    color = vec4(0.0);
    for (int y = 0; y < 3; y++) for (int x = 0; x < 3; x++) {
        float share = across[x] * down[y];
        if (share > 0.0) color += share * texelFetch(image, min(2 * p + ivec2(x, y), count - 1), size);
    }
}
