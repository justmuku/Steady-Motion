precision highp float;

#extension GL_OES_EGL_image_external : require

// Pass 1: sample the camera (external OES surface) and write a normalised,
// rotated, aspect-corrected image into the intermediate framebuffer.
varying vec2 vTextureCoord;

uniform samplerExternalOES sTexture;

void main() {
    vec4 color = texture2D(sTexture, vTextureCoord);
    // The camera feed is BT.601 full-range YUV; the transform matrix handles
    // geometry, and the external sampler handles colour conversion.
    gl_FragColor = color;
}
