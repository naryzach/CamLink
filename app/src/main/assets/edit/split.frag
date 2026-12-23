// Splits colors into lightness and color, where noise is about equally strong in dark and bright parts.
uniform sampler2D source;
out vec4 color;

void main() {
    vec4 c = texelFetch(source, ivec2(gl_FragCoord.xy), 0);
    color = vec4(toLab(c.rgb), c.a);
}
