// The darkroom: brightness, contrast and color, pixel by pixel. What is needed of the surroundings comes from small maps of the whole photo.
uniform sampler2D source;
uniform sampler2D blur;      // the photo without its detail (a and b of BlurMap), and how clear the air is (a and b)
uniform sampler2D fine;      // the photo without its finest detail
uniform sampler2D curve;     // from light to the picture
uniform sampler2D lift;      // stops to add, by how bright the surroundings are
uniform sampler2D tones;     // contrast and tone curves
uniform sampler2D hues;      // the color mixer
uniform mat3 toPhoto;
uniform vec2 size;
uniform vec2 lens;
uniform vec4 frame;          // from pixels here to the finished picture: -1 to 1 along its sides
uniform float exposure;
uniform vec4 uses;           // whether to use lift, tones, hues, and the maps at all
uniform vec3 local;          // clarity, texture, dehaze
uniform vec3 haze;           // its color
uniform vec3 vignette;       // stops at the corner, where it starts, and one over how wide it is
uniform float corners;       // stops to add at the corners of the photo
uniform vec3 chroma;         // vibrance, saturation, black and white
uniform vec4 gradeShadows;   // along the two axes of color, lighter, and whether there is any
uniform vec4 gradeMidtones;
uniform vec4 gradeHighlights;
uniform float gradeBalance;
out vec4 color;

vec3 show(vec3 c) {
    vec3 t = log2(1.0 + max(c, 0.0) * 1024.0) / log2(1.0 + 16.0 * 1024.0);
    return vec3(texture(curve, vec2(entry(t.r, 1024.0), 0.5)).r, texture(curve, vec2(entry(t.g, 1024.0), 0.5)).r, texture(curve, vec2(entry(t.b, 1024.0), 0.5)).r);
}

// back into what a screen can show, by taking away color, not brightness
vec3 fit(vec3 c) {
    float grey = clamp(luminance(c), 0.0, 1.0);
    vec3 off = c - grey;
    vec3 room = mix(vec3(grey), vec3(1.0 - grey), step(0.0, off)) / max(abs(off), 1e-6);
    return grey + off * min(1.0, min(room.r, min(room.g, room.b)));
}

void main() {
    vec4 pixel = texelFetch(source, ivec2(gl_FragCoord.xy), 0);
    vec3 c = pixel.rgb;
    float stops = exposure;
    vec2 p = place(gl_FragCoord.xy, toPhoto, size, lens);
    if (uses.w > 0.5) {
        vec2 at = p / size;
        vec4 map = texture(blur, at);
        float here = stopsOf(c);
        if (local.z != 0.0) {
            float clear = clamp(map.z * here + map.w, 0.0, 1.0), light = max(luminance(c), 1e-6);
            if (local.z > 0.0) {
                // less light, which leaves the colors what they are, and then a little more color
                clear = 1.0 - 0.7 * local.z * (1.0 - clear);
                float left = (light - luminance(haze) * (1.0 - clear)) / clear / light;
                left = 0.5 * (left + 0.25 + sqrt((left - 0.25) * (left - 0.25) + 0.04)); // never all of it
                c = left * (light + (c - light) * (1.0 + 0.6 * (1.0 - clear)));
                stops += 0.4 * local.z;
            } else {
                c = mix(c, haze * 0.8, -local.z * mix(0.12, 0.42, 1.0 - clear));
            }
            here = stopsOf(c);
        }
        float around = map.x * here + map.y;
        if (uses.x > 0.5) stops += texture(lift, vec2(entry((around + stops + 14.0) / 18.0, 256.0), 0.5)).r;
        float quiet = smoothstep(-12.0, -8.0, here); // there is only noise in the deepest black
        if (local.x != 0.0) {
            float detail = here - around;
            stops += quiet * local.x * (local.x > 0.0 ? 0.65 * detail / (1.0 + 0.45 * abs(detail)) : 0.75 * detail);
        }
        if (local.y != 0.0) {
            vec2 small = texture(fine, at).rg;
            float detail = here - (small.x * here + small.y);
            stops += quiet * local.y * (local.y > 0.0 ? 1.1 * detail / (1.0 + 1.2 * abs(detail)) : 0.85 * detail);
        }
    }
    if (corners != 0.0) {
        vec2 off = (p - 0.5 * size) / (0.5 * length(size));
        float r2 = dot(off, off);
        stops += corners * r2 * (0.6 + 0.4 * r2);
    }
    if (vignette.x != 0.0) {
        vec2 off = gl_FragCoord.xy * frame.xy + frame.zw;
        float t = clamp((length(off) * 0.70711 - vignette.y) * vignette.z, 0.0, 1.0);
        stops += vignette.x * t * t * (3.0 - 2.0 * t);
    }
    c = show(c * exp2(stops));
    if (uses.y > 0.5) c = vec3(texture(tones, vec2(entry(c.r, 1024.0), 0.5)).r, texture(tones, vec2(entry(c.g, 1024.0), 0.5)).g, texture(tones, vec2(entry(c.b, 1024.0), 0.5)).b);

    bool grades = gradeShadows.w + gradeMidtones.w + gradeHighlights.w > 0.0;
    if (uses.z > 0.5 || grades || chroma != vec3(0.0)) {
        vec3 lab = toLab(decode(c));
        float much = length(lab.yz);
        float hue = much > 1e-5 ? atan(lab.z, lab.y) : 0.0;
        vec4 mixer = uses.z > 0.5 ? texture(hues, vec2(entry(fract(hue / 6.2831853), 256.0), 0.5)) : vec4(0.0, 1.0, 0.0, 0.0);
        float colorful = smoothstep(0.0, 0.12, much); // grey has no hue, so it keeps out of the mixer
        if (chroma.z > 0.5) {
            lab = vec3(lab.x + mixer.w * colorful * (1.0 - lab.x * lab.x * lab.x), 0.0, 0.0);
        } else {
            hue += mixer.x * colorful;
            float factor = mix(1.0, mixer.y, colorful) * (1.0 + chroma.y);
            // vibrance is for pale colors, and goes easy on skin
            float skin = smoothstep(0.0, 1.0, 1.0 - abs(hue - 0.95) / 0.45);
            factor *= 1.0 + chroma.x * (chroma.x > 0.0 ? 0.9 * (1.0 - smoothstep(0.02, 0.24, much)) * (1.0 - 0.55 * skin) : 0.8 * (1.0 - 0.6 * smoothstep(0.05, 0.3, much)));
            lab.x += mixer.z * colorful * (1.0 - 0.6 * lab.x);
            lab.yz = max(much * factor, 0.0) * vec2(cos(hue), sin(hue));
        }
        if (grades) {
            float l = clamp(lab.x - 0.15 * gradeBalance, 0.0, 1.0);
            float dark = 1.0 - smoothstep(0.15, 0.6, l), bright = smoothstep(0.45, 0.9, l);
            vec3 add = gradeShadows.xyz * dark + gradeHighlights.xyz * bright + gradeMidtones.xyz * max(1.0 - dark - bright, 0.0);
            lab += vec3(add.z * lab.x * (1.6 - lab.x), add.xy);
        }
        lab.x = clamp(lab.x, 0.0, 1.0);
        c = encode(fit(fromLab(lab)));
    }
    color = vec4(c, pixel.a);
}
