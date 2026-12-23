// Back from lightness and color to light.
uniform sampler2D image;
out vec4 color;

void main() {
    vec4 c = texelFetch(image, ivec2(gl_FragCoord.xy), 0);
    color = vec4(max(fromLab(c.xyz), 0.0), c.a);
}
