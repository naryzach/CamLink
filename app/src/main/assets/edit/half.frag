// A RAW photo at half its size: each block of 2x2 photosites becomes a pixel.
uniform usampler2D mosaic;
uniform vec2 corner;   // of the photo in the mosaic
uniform vec4 black;    // what a photosite reads without light, by its place in the block
uniform vec3 gain;     // from there to balanced colors with green full at 1
uniform vec2 red;      // where red is in the block
uniform vec3 full;     // the most that red, green and blue can be
out vec4 color;

float at(ivec2 p) {
    p = clamp(p, ivec2(0), textureSize(mosaic, 0) - 1);
    return float(texelFetch(mosaic, p, 0).r) - black[(p.y & 1) * 2 + (p.x & 1)];
}

// Red and blue are not in the middle of the block, so the blocks next to it help to say what they are there.
float middle(ivec2 block, ivec2 which) {
    ivec2 near = block + ((which - block) & 1);
    ivec2 far = near + (ivec2(1) - 2 * (near - block)) * 2;
    return (9.0 * at(near) + 3.0 * at(ivec2(far.x, near.y)) + 3.0 * at(ivec2(near.x, far.y)) + at(far)) / 16.0;
}

void main() {
    ivec2 block = ivec2(corner) + 2 * ivec2(gl_FragCoord.xy);
    ivec2 r = ivec2(red);
    ivec2 g = block + ((r - block) & 1);
    float green = 0.5 * (at(ivec2(2 * block.x + 1 - g.x, g.y)) + at(ivec2(g.x, 2 * block.y + 1 - g.y)));
    color = mend(vec3(middle(block, r), green, middle(block, r + 1)) * gain, full);
}
