#include <jni.h>
#include <cstring>
#include <android/hardware_buffer_jni.h>
#include <android/log.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <GLES3/gl3.h>

namespace {
struct Texture { EGLDisplay display; EGLImageKHR image; GLuint id; uint32_t width; uint32_t height; };
struct Copier { GLuint program; GLuint framebuffer; };
auto nativeClientBuffer = reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(eglGetProcAddress("eglGetNativeClientBufferANDROID"));
auto createImage = reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(eglGetProcAddress("eglCreateImageKHR"));
auto destroyImage = reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(eglGetProcAddress("eglDestroyImageKHR"));
auto bindImage = reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(eglGetProcAddress("glEGLImageTargetTexture2DOES"));
GLuint compile(GLenum type, const char* source) {
  GLuint shader = glCreateShader(type);
  glShaderSource(shader, 1, &source, nullptr); glCompileShader(shader);
  GLint ok = 0; glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
  if (!ok) { char error[1024]; glGetShaderInfoLog(shader, sizeof(error), nullptr, error);
    __android_log_print(ANDROID_LOG_ERROR, "GpuLoopCache", "YUV shader: %s", error);
    glDeleteShader(shader); return 0; }
  return shader;
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_enricoros_nreal_player_HardwareLoopFrames_createCopier(JNIEnv*, jclass) {
  GLuint vertex = compile(GL_VERTEX_SHADER, "#version 300 es\nout vec2 uv;void main(){vec2 p=vec2((gl_VertexID==1)?3.:-1.,(gl_VertexID==2)?3.:-1.);uv=p*.5+.5;gl_Position=vec4(p,0.,1.);}");
  GLuint fragment = compile(GL_FRAGMENT_SHADER, "#version 300 es\n#extension GL_EXT_YUV_target : require\nprecision highp float;uniform __samplerExternal2DY2YEXT src;in vec2 uv;layout(yuv) out vec4 color;void main(){color=texture(src,uv);}");
  if (!vertex || !fragment) { if (vertex) glDeleteShader(vertex); if (fragment) glDeleteShader(fragment); return 0; }
  GLuint program = glCreateProgram(); glAttachShader(program, vertex); glAttachShader(program, fragment);
  glLinkProgram(program); glDeleteShader(vertex); glDeleteShader(fragment);
  GLint linked; glGetProgramiv(program, GL_LINK_STATUS, &linked);
  if (!linked) { glDeleteProgram(program); return 0; }
  GLuint framebuffer; glGenFramebuffers(1, &framebuffer);
  return reinterpret_cast<jlong>(new Copier{program, framebuffer});
}

extern "C" JNIEXPORT void JNICALL
Java_com_enricoros_nreal_player_HardwareLoopFrames_destroyCopier(JNIEnv*, jclass, jlong handle, jboolean contextLost) {
  auto* copier = reinterpret_cast<Copier*>(handle);
  if (!contextLost) {
    glDeleteFramebuffers(1, &copier->framebuffer); glDeleteProgram(copier->program);
  }
  delete copier;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_enricoros_nreal_player_HardwareLoopFrames_importBuffer(JNIEnv* env, jclass, jobject buffer) {
  if (!nativeClientBuffer || !createImage || !destroyImage || !bindImage) return 0;
  AHardwareBuffer* hardware = AHardwareBuffer_fromHardwareBuffer(env, buffer);
  if (!hardware) return 0;
  EGLDisplay display = eglGetCurrentDisplay();
  const EGLint attributes[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
  EGLImageKHR image = createImage(display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID,
      nativeClientBuffer(hardware), attributes);
  if (image == EGL_NO_IMAGE_KHR) return 0;
  GLuint id = 0;
  glGenTextures(1, &id);
  glBindTexture(GL_TEXTURE_EXTERNAL_OES, id);
  glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
  glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
  glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
  glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
  bindImage(GL_TEXTURE_EXTERNAL_OES, image);
  if (glGetError() != GL_NO_ERROR) {
    glDeleteTextures(1, &id); destroyImage(display, image); return 0;
  }
  AHardwareBuffer_Desc desc{};
  AHardwareBuffer_describe(hardware, &desc);
  return reinterpret_cast<jlong>(new Texture{display, image, id, desc.width, desc.height});
}

extern "C" JNIEXPORT jint JNICALL
Java_com_enricoros_nreal_player_HardwareLoopFrames_textureId(JNIEnv*, jclass, jlong handle) {
  return reinterpret_cast<Texture*>(handle)->id;
}

extern "C" JNIEXPORT void JNICALL
Java_com_enricoros_nreal_player_HardwareLoopFrames_destroyTexture(JNIEnv*, jclass, jlong handle, jboolean contextLost) {
  auto* texture = reinterpret_cast<Texture*>(handle);
  if (!contextLost) glDeleteTextures(1, &texture->id);
  destroyImage(texture->display, texture->image);
  delete texture;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_enricoros_nreal_player_HardwareLoopFrames_copyTexture(JNIEnv*, jclass, jlong destinationHandle, jint sourceTexture, jlong copierHandle) {
  auto* destination = reinterpret_cast<Texture*>(destinationHandle);
  auto* copier = reinterpret_cast<Copier*>(copierHandle);
  GLint oldFramebuffer, oldProgram, oldViewport[4], oldActiveTexture, oldMinFilter, oldMagFilter;
  glGetIntegerv(GL_FRAMEBUFFER_BINDING, &oldFramebuffer); glGetIntegerv(GL_CURRENT_PROGRAM, &oldProgram);
  glGetIntegerv(GL_VIEWPORT, oldViewport); glGetIntegerv(GL_ACTIVE_TEXTURE, &oldActiveTexture);
  glBindFramebuffer(GL_FRAMEBUFFER, copier->framebuffer);
  glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_EXTERNAL_OES, destination->id, 0);
  bool complete = glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
  glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_EXTERNAL_OES, sourceTexture);
  glGetTexParameteriv(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, &oldMinFilter);
  glGetTexParameteriv(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, &oldMagFilter);
  if (complete) {
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glViewport(0, 0, destination->width, destination->height); glUseProgram(copier->program);
    glUniform1i(glGetUniformLocation(copier->program, "src"), 0); glDrawArrays(GL_TRIANGLES, 0, 3);
    // SurfaceTexture manages the release fence for sampling commands in this GL context.
    complete = glGetError() == GL_NO_ERROR;
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, oldMinFilter);
    glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, oldMagFilter);
  }
  glBindFramebuffer(GL_FRAMEBUFFER, oldFramebuffer); glUseProgram(oldProgram);
  glViewport(oldViewport[0], oldViewport[1], oldViewport[2], oldViewport[3]); glActiveTexture(oldActiveTexture);
  return complete ? JNI_TRUE : JNI_FALSE;
}

// Examine every Annex B slice, including multi-slice pictures. The sample is
// already in a direct codec buffer. Avoid per-byte Java calls on the playback thread.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_enricoros_nreal_player_LoopSamples_nonReferenceHevc(
    JNIEnv* env, jclass, jobject buffer, jint offset, jint size) {
  const auto* data = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
  if (!data || offset < 0 || size < 5 ||
      static_cast<jlong>(offset) + size > env->GetDirectBufferCapacity(buffer)) return JNI_FALSE;
  const auto* start = data + offset;
  const auto* end = start + size - 2;
  bool sawVcl = false;
  for (auto* p = start + 2; p < end; ++p) {
    p = static_cast<const uint8_t*>(std::memchr(p, 1, end - p));
    if (!p) break;
    if (p[-2] || p[-1]) continue;
    const unsigned type = (p[1] >> 1) & 63;
    if (type > 31) continue;
    if (type > 8 || (type & 1)) return JNI_FALSE;
    sawVcl = true;
  }
  return sawVcl;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_enricoros_nreal_player_LoopSamples_matches(
    JNIEnv* env, jclass, jobject stored, jint offset, jobject incoming, jint size) {
  const auto* original = static_cast<const uint8_t*>(env->GetDirectBufferAddress(stored));
  const auto* next = env->GetDirectBufferAddress(incoming);
  if (!original || !next || offset < 0 || size <= 0 ||
      static_cast<jlong>(offset) + size > env->GetDirectBufferCapacity(stored) ||
      size > env->GetDirectBufferCapacity(incoming)) return JNI_FALSE;
  return std::memcmp(original + offset, next, size) == 0;
}
