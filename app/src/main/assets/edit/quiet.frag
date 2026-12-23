// One round of taking out noise: an average of 5x5 pixels some way apart, in which only those count that differ by no more than noise does.
uniform sampler2D image;
uniform sampler2D noise;     // how strong it is in lightness and in color, from black to white
uniform float apart;
uniform vec2 strength;       // how many times that much still counts as noise
out vec4 color;

void main() {
    vec4 here = texelFetch(image, ivec2(gl_FragCoord.xy), 0);
    vec2 px = 1.0 / vec2(textureSize(image, 0));
    vec2 usual = texture(noise, vec2(entry(here.x, 16.0), 0.5)).rg;
    vec2 limit = max(strength * usual, 1e-5);
    float side = max(3.0 * usual.x, 0.02); // colors do not run across edges in lightness
    vec3 sum = here.xyz * vec3(0.140625);
    vec2 weight = vec2(0.140625);
    for (int y = -2; y <= 2; y++) for (int x = -2; x <= 2; x++) {
        if (x == 0 && y == 0) continue;
        vec2 far = vec2(abs(x), abs(y));
        vec2 k = mix(mix(vec2(0.375), vec2(0.25), step(0.5, far)), vec2(0.0625), step(1.5, far));
        vec3 there = textureLod(image, (gl_FragCoord.xy + vec2(x, y) * apart) * px, 0.0).xyz;
        vec3 off = there - here.xyz;
        float light = off.x / limit.x, edge = off.x / side, tint = length(off.yz) / limit.y;
        vec2 w = k.x * k.y * vec2(exp(-0.5 * light * light), exp(-0.5 * (edge * edge + tint * tint)));
        sum += there * vec3(w.x, w.y, w.y);
        weight += w;
    }
    color = vec4(sum / vec3(weight.x, weight.y, weight.y), here.a);
}
