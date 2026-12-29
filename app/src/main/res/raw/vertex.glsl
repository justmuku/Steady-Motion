// Shared vertex shader: positions go through the model-view-projection matrix
// (used for the stabilisation crop and preview letterboxing); texture
// coordinates go through the SurfaceTexture transform matrix.
attribute vec4 aPosition;
attribute vec2 aTexCoord;

uniform mat4 uMVPMatrix;
uniform mat4 uSTMatrix;

varying vec2 vTextureCoord;

void main() {
    gl_Position = uMVPMatrix * aPosition;
    vTextureCoord = (uSTMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
