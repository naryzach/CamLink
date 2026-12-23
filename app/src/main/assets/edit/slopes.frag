// How much the photo changes from left to right and from top to bottom around each photosite. Only equal colors are compared.
uniform usampler2D mosaic;
uniform vec2 corner;
uniform vec4 black;
uniform vec3 gain;
uniform vec2 red;
out vec4 color;

float at(ivec2 p) {
    p = clamp(p, ivec2(0), textureSize(mosaic, 0) - 1);
    ivec2 k = (p - ivec2(red)) & 1;
    return (float(texelFetch(mosaic, p, 0).r) - black[(p.y & 1) * 2 + (p.x & 1)]) * gain[k.x + k.y];
}

void main() {
    ivec2 p = ivec2(corner) + ivec2(gl_FragCoord.xy);
    float here = 2.0 * at(p);
    float across = abs(at(p + ivec2(-1, 0)) - at(p + ivec2(1, 0))) + abs(here - at(p + ivec2(-2, 0)) - at(p + ivec2(2, 0)));
    float down = abs(at(p + ivec2(0, -1)) - at(p + ivec2(0, 1))) + abs(here - at(p + ivec2(0, -2)) - at(p + ivec2(0, 2)));
    color = vec4(across, down, 0.0, 1.0);
}
