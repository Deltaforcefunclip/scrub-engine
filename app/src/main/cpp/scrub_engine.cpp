#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaFormat.h>
#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <functional>
#include <deque>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

#define LOG_TAG "CupcakeScrubEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

inline int64_t nowUs() {
    using namespace std::chrono;
    return duration_cast<microseconds>(steady_clock::now().time_since_epoch()).count();
}

enum ScrubMode {
    MODE_FAST_SWIPE = 0,
    MODE_NORMAL_DRAG = 1,
    MODE_SLOW_DRAG = 2,
    MODE_SETTLE_EXACT = 3
};

struct CachedFrame {
    int64_t ptsUs = -1;
    GLuint texId = 0;
    int width = 0;
    int height = 0;
    int64_t readyAtUs = 0;
};

// B1: explicit ownership metadata for playback textures. This remains a
// single-threaded queue for now; the state transitions document and enforce
// the contract required by a future shared-context consumer.
enum class PlaybackSlotState : uint8_t {
    ProducerOwned = 0,
    ReadyForConsumer = 1,
    ConsumerInFlight = 2,
    Released = 3,
    Retired = 4
};

struct PlaybackTextureSlot {
    CachedFrame frame;
    int64_t serial = -1;
    uint64_t slotId = 0;
    PlaybackSlotState state = PlaybackSlotState::ProducerOwned;
};

static const char* kVertShader = R"(
attribute vec2 aPos;
attribute vec2 aTex;
varying vec2 vTex;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vTex = aTex;
}
)";

static const char* kFragOes = R"(
#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vTex;
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
void main() {
    vec2 sampleCoord = (uTexMatrix * vec4(vTex, 0.0, 1.0)).xy;
    gl_FragColor = texture2D(uTex, sampleCoord);
}
)";

static const char* kFrag2d = R"(
precision mediump float;
varying vec2 vTex;
uniform sampler2D uTex;
void main() {
    gl_FragColor = texture2D(uTex, vTex);
}
)";

static GLuint compileShader(GLenum type, const char* src) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char buf[512];
        glGetShaderInfoLog(s, sizeof(buf), nullptr, buf);
        LOGE("Shader compile failed: %s", buf);
    }
    return s;
}

static GLuint linkProgram(const char* vs, const char* fs) {
    GLuint v = compileShader(GL_VERTEX_SHADER, vs);
    GLuint f = compileShader(GL_FRAGMENT_SHADER, fs);
    GLuint p = glCreateProgram();
    glAttachShader(p, v);
    glAttachShader(p, f);
    glLinkProgram(p);
    glDeleteShader(v);
    glDeleteShader(f);
    return p;
}

class NativeScrubEngine {
public:
    JavaVM* vm = nullptr;
    jobject ownerGlobal = nullptr;
    jmethodID midCreateSurfaceTexture = nullptr;

    ANativeWindow* window = nullptr;
    std::thread::id glOwnerThread;
    bool glOwnerThreadSet = false;
    std::atomic<uint64_t> diagGlOwnerViolations{0};
    int64_t diagLastReadyAgeUs = 0;
    int64_t diagMaxReadyAgeUs = 0;
    int64_t diagLastPresentDurationUs = 0;
    int64_t diagMaxPresentDurationUs = 0;
    EGLDisplay eglDisplay = EGL_NO_DISPLAY;
    EGLConfig eglConfig = nullptr;
    EGLContext eglContext = EGL_NO_CONTEXT;
    EGLSurface eglSurface = EGL_NO_SURFACE;
    EGLSurface eglCleanupSurface = EGL_NO_SURFACE;

    GLuint oesTexId = 0;
    GLuint progOes = 0;
    GLuint prog2d = 0;
    GLuint copyFbo = 0;

    jobject surfaceTextureObj = nullptr;
    jmethodID midUpdateTexImage = nullptr;
    jmethodID midGetTransformMatrix = nullptr;
    jfloatArray surfaceTexMatrixArray = nullptr;
    GLfloat surfaceTexMatrix[16] = {
        1.f,0.f,0.f,0.f, 0.f,1.f,0.f,0.f,
        0.f,0.f,1.f,0.f, 0.f,0.f,0.f,1.f
    };
    ANativeWindow* decoderWindow = nullptr;

    AMediaExtractor* extractor = nullptr;
    AMediaCodec* codec = nullptr;
    int videoTrackIndex = -1;
    int64_t durationUs = 0;
    int width = 0;
    int height = 0;
    int rotationDeg = 0;
    float fps = 30.0f;
    int64_t frameDeltaUs = 33333;

    std::atomic<int64_t> latestSerial{0};
    std::atomic<int64_t> activeStepSerial{-1};
    std::atomic<bool> stepInFlight{false};
    std::mutex frameMutex;
    std::atomic<int> framesAvailable{0};

    std::vector<CachedFrame> frameCache;
    // Keep roughly two seconds of 60fps reverse history in a bounded texture
    // budget. Cache textures are downscaled independently of the decoder and
    // preview surface, so full-resolution playback/presentation is unchanged.
    size_t maxCacheFrames = 120;
    int cacheWidth = 0;
    int cacheHeight = 0;
    // Playback-ready frames are isolated from the long-lived scrub cache.
    std::deque<PlaybackTextureSlot> playbackReadyFrames;
    size_t maxPlaybackReadyFrames = 3;
    uint64_t nextPlaybackSlotId = 1;
    int64_t playbackQueueSerial = -1;
    int64_t playbackQueueUnderflows = 0;
    int64_t playbackPreparedFrames = 0;
    int64_t playbackPresentedFrames = 0;
    int64_t lastPtsUs = -1;
    // Direction of the last successful manual frame step (-1 reverse, +1 forward).
    // Used to resync the decoder when forward stepping resumes after cache-only reverse steps.
    int lastManualStepDirection = 0;
    int64_t lastPlayWallUs = 0;
    bool resumeCatchupPending = false;
    int64_t resumeCatchupTargetUs = -1;
    bool playbackHasHiddenFrame = false;
    bool inputEos = false;
    int64_t diagInputWaitUs = 0;
    int32_t diagResumeRequests = 0;
    int32_t diagResumeAttempts = 0;
    int32_t diagResumeSuccess = 0;
    int32_t diagResumeFailures = 0;
    int64_t diagResumeTargetUs = -1;
    int64_t diagResumeFirstOutputPtsUs = -1;
    int64_t diagResumeFirstEligiblePtsUs = -1;
    bool diagResumeFirstPresentedLogged = false;
    int64_t diagResumeStartUs = 0;
    int64_t diagResumeFirstOutputAtUs = 0;
    int32_t diagResumeDiscardedFrames = 0;
    int32_t diagInputStatus = -999;
    int32_t diagOutputStatus = -999;
    int32_t diagQueuedBuffers = 0;
    int32_t diagDequeuedBuffers = 0;
    int64_t diagLastQueuedPtsUs = -1;
    int64_t diagExtractorSamplePtsUs = -1;
    int64_t diagOutputWaitUs = 0;
    int64_t diagReleaseUs = 0;
    int64_t diagRenderUs = 0;
    int32_t diagOutputTimeouts = 0;
    int64_t diagInputBufferUs = 0;
    int64_t diagSampleReadUs = 0;
    int64_t diagQueueInputUs = 0;
    int64_t diagExtractorAdvanceUs = 0;
    int64_t diagCacheCopyUs = 0;
    bool outputEos = false;
    bool needsResync = false;
    // Cache presentation moves the visible playhead but not the decoder cursor.
    // Keep this separate from scrub-decoder resync so repeated cache hits do not
    // force a GOP flush on every subsequent forward scrub request.
    bool resumeNeedsResync = false;
    int64_t resyncTargetUs = 0;

    // Preserve forward GOP progress when a fast-flick target cannot be reached
    // within one bounded decode slice. A later target in the same direction can
    // continue from the real extractor/codec cursor instead of flushing to the
    // same sync sample again.
    bool scrubForwardSeekPending = false;
    int64_t scrubForwardSeekTargetUs = -1;
    int32_t scrubForwardQueuedAtLastCall = 0;
    int32_t scrubForwardDequeuedAtLastCall = 0;
    int64_t scrubForwardSeekLastCallUs = 0;

    // Keep partial reverse-GOP progress between latest-wins pointer requests.
    // A short refill often cannot reach a target in one 120ms slice; restarting
    // at PREVIOUS_SYNC for every new pointer sample repeatedly decodes the same
    // GOP prefix and prevents the reverse cache from ever warming.
    bool reverseRefillPending = false;
    int64_t reverseRefillCursorUs = -1;
    int64_t reverseRefillLastCallUs = 0;

    void verifyGlOwner(const char* operation) {
        if (!glOwnerThreadSet) return;
        const std::thread::id currentThread = std::this_thread::get_id();
        if (currentThread != glOwnerThread) {
            ++diagGlOwnerViolations;
            const size_t currentId = std::hash<std::thread::id>{}(currentThread);
            const size_t ownerId = std::hash<std::thread::id>{}(glOwnerThread);
            LOGE("GL_THREAD_VIOLATION op=%s current=%zu owner=%zu count=%llu",
                 operation, currentId, ownerId,
                 (unsigned long long)diagGlOwnerViolations.load(std::memory_order_relaxed));
        }
    }

    bool ensureCleanupContextCurrent() {
        if (eglDisplay == EGL_NO_DISPLAY || eglContext == EGL_NO_CONTEXT) return false;
        if (eglCleanupSurface == EGL_NO_SURFACE) {
            const EGLint pbufferAttrs[] = { EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE };
            eglCleanupSurface = eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttrs);
            if (eglCleanupSurface == EGL_NO_SURFACE) {
                LOGE("EGL cleanup pbuffer creation failed: 0x%x", eglGetError());
                return false;
            }
        }
        if (eglGetCurrentContext() == eglContext &&
            eglGetCurrentSurface(EGL_DRAW) == eglCleanupSurface) return true;
        if (!eglMakeCurrent(eglDisplay, eglCleanupSurface, eglCleanupSurface, eglContext)) {
            LOGE("EGL cleanup context activation failed: 0x%x", eglGetError());
            return false;
        }
        verifyGlOwner("ensureCleanupContextCurrent");
        return true;
    }

    bool destroyWindowSurface() {
        if (eglSurface == EGL_NO_SURFACE) return true;
        if (!ensureCleanupContextCurrent()) return false;
        if (!eglDestroySurface(eglDisplay, eglSurface)) {
            LOGE("EGL window surface destroy failed: 0x%x", eglGetError());
            return false;
        }
        eglSurface = EGL_NO_SURFACE;
        return true;
    }

    bool initEglIfNeeded(ANativeWindow* win) {
        verifyGlOwner("initEglIfNeeded");
        if (eglDisplay == EGL_NO_DISPLAY) {
            eglDisplay = eglGetDisplay(EGL_DEFAULT_DISPLAY);
            if (eglDisplay == EGL_NO_DISPLAY) return false;
            eglInitialize(eglDisplay, nullptr, nullptr);

            const EGLint attribs[] = {
                EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
                EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8,
                EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
                EGL_NONE
            };
            EGLint numConfigs = 0;
            eglChooseConfig(eglDisplay, attribs, &eglConfig, 1, &numConfigs);
            const EGLint ctxAttribs[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
            eglContext = eglCreateContext(eglDisplay, eglConfig, EGL_NO_CONTEXT, ctxAttribs);
        }

        if (eglSurface != EGL_NO_SURFACE && !destroyWindowSurface()) return false;
        eglSurface = eglCreateWindowSurface(eglDisplay, eglConfig, win, nullptr);
        if (eglSurface == EGL_NO_SURFACE) return false;
        if (!eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false;
        if (!glOwnerThreadSet) {
            glOwnerThread = std::this_thread::get_id();
            glOwnerThreadSet = true;
            const size_t ownerId = std::hash<std::thread::id>{}(glOwnerThread);
            LOGI("GL_THREAD_OWNER_SET tid=%zu", ownerId);
        } else {
            verifyGlOwner("eglMakeCurrent");
        }
        eglSwapInterval(eglDisplay, 0);
        eglSwapInterval(eglDisplay, 0);

        if (progOes == 0) {
            progOes = linkProgram(kVertShader, kFragOes);
            prog2d = linkProgram(kVertShader, kFrag2d);
            glGenFramebuffers(1, &copyFbo);
            glGenTextures(1, &oesTexId);
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, oesTexId);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        }
        return true;
    }

    bool ensureDecoderSurface(JNIEnv* env) {
        if (decoderWindow != nullptr && surfaceTextureObj != nullptr) return true;
        if (!ownerGlobal || !midCreateSurfaceTexture) return false;
        jobject st = env->CallObjectMethod(ownerGlobal, midCreateSurfaceTexture, (jint)oesTexId);
        if (!st) return false;
        surfaceTextureObj = env->NewGlobalRef(st);
        env->DeleteLocalRef(st);
        jclass stCls = env->GetObjectClass(surfaceTextureObj);
        midUpdateTexImage = env->GetMethodID(stCls, "updateTexImage", "()V");
        midGetTransformMatrix = env->GetMethodID(stCls, "getTransformMatrix", "([F)V");
        jfloatArray matrixArray = env->NewFloatArray(16);
        if (matrixArray) {
            surfaceTexMatrixArray = (jfloatArray)env->NewGlobalRef(matrixArray);
            env->DeleteLocalRef(matrixArray);
        }
        env->DeleteLocalRef(stCls);

        jclass surfCls = env->FindClass("android/view/Surface");
        jmethodID ctor = env->GetMethodID(surfCls, "<init>", "(Landroid/graphics/SurfaceTexture;)V");
        jobject surfObj = env->NewObject(surfCls, ctor, surfaceTextureObj);
        decoderWindow = ANativeWindow_fromSurface(env, surfObj);
        env->DeleteLocalRef(surfObj);
        env->DeleteLocalRef(surfCls);
        return decoderWindow != nullptr;
    }

    void clearCache() {
        verifyGlOwner("clearCache");
        for (auto& cf : frameCache) {
            if (cf.texId != 0) glDeleteTextures(1, &cf.texId);
        }
        frameCache.clear();
    }

    void clearPlaybackReadyQueue() {
        verifyGlOwner("clearPlaybackReadyQueue");
        for (auto& slot : playbackReadyFrames) {
            // Only producer-owned/ready slots can be reclaimed here. In the
            // current single-thread path there can be no consumer in flight.
            if (slot.state == PlaybackSlotState::ConsumerInFlight) {
                LOGE("PLAYBACK_SLOT_INVALID_CLEAR id=%llu serial=%lld",
                     (unsigned long long)slot.slotId, (long long)slot.serial);
                continue;
            }
            slot.state = PlaybackSlotState::Retired;
            if (slot.frame.texId != 0) glDeleteTextures(1, &slot.frame.texId);
            slot.frame.texId = 0;
        }
        playbackReadyFrames.clear();
    }

    bool storeCurrentOesInPlaybackQueue(int64_t ptsUs) {
        verifyGlOwner("storeCurrentOesInPlaybackQueue");
        const int64_t readyAtUs = nowUs();
        if (width <= 0 || height <= 0 || playbackReadyFrames.size() >= maxPlaybackReadyFrames) return false;
        GLuint tex = 0;
        glGenTextures(1, &tex);
        glBindTexture(GL_TEXTURE_2D, tex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        glBindFramebuffer(GL_FRAMEBUFFER, copyFbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
        glViewport(0, 0, width, height);
        drawQuad(progOes, GL_TEXTURE_EXTERNAL_OES, oesTexId, false);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        PlaybackTextureSlot slot;
        slot.frame = {ptsUs, tex, width, height, readyAtUs};
        slot.serial = playbackQueueSerial;
        slot.slotId = nextPlaybackSlotId++;
        slot.state = PlaybackSlotState::ReadyForConsumer;
        playbackReadyFrames.push_back(std::move(slot));
        ++playbackPreparedFrames;
        return true;
    }

    bool presentPlaybackReadyFrame(int64_t* outPtsUs) {
        verifyGlOwner("presentPlaybackReadyFrame");
        if (playbackReadyFrames.empty()) return false;
        PlaybackTextureSlot slot = std::move(playbackReadyFrames.front());
        playbackReadyFrames.pop_front();
        if (slot.state != PlaybackSlotState::ReadyForConsumer ||
            slot.serial != playbackQueueSerial) {
            slot.state = PlaybackSlotState::Retired;
            if (slot.frame.texId != 0) glDeleteTextures(1, &slot.frame.texId);
            LOGE("PLAYBACK_SLOT_REJECT id=%llu state=%d slotSerial=%lld queueSerial=%lld",
                 (unsigned long long)slot.slotId, (int)slot.state,
                 (long long)slot.serial, (long long)playbackQueueSerial);
            return false;
        }
        slot.state = PlaybackSlotState::ConsumerInFlight;
        CachedFrame frame = slot.frame;
        const int64_t presentStartUs = nowUs();
        diagLastReadyAgeUs = frame.readyAtUs > 0 ? presentStartUs - frame.readyAtUs : 0;
        diagMaxReadyAgeUs = std::max(diagMaxReadyAgeUs, diagLastReadyAgeUs);
        const int64_t renderStartUs = presentStartUs;
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, ANativeWindow_getWidth(window), ANativeWindow_getHeight(window));
        drawQuad(prog2d, GL_TEXTURE_2D, frame.texId, false);
        eglSwapBuffers(eglDisplay, eglSurface);
        diagRenderUs += nowUs() - renderStartUs;
        diagLastPresentDurationUs = nowUs() - renderStartUs;
        diagMaxPresentDurationUs = std::max(diagMaxPresentDurationUs, diagLastPresentDurationUs);
        *outPtsUs = frame.ptsUs;
        if (!diagResumeFirstPresentedLogged && diagResumeTargetUs >= 0 &&
            frame.ptsUs + frameDeltaUs / 2 >= diagResumeTargetUs) {
            diagResumeFirstPresentedLogged = true;
            LOGI("RESUME_FIRST_PRESENTED_FRAME ptsUs=%lld targetUs=%lld",
                 (long long)frame.ptsUs, (long long)diagResumeTargetUs);
        }
        // The current consumer is synchronous: eglSwapBuffers has returned and
        // no other context can reference this texture. A future threaded
        // consumer must replace this point with an explicit GPU fence/release.
        slot.state = PlaybackSlotState::Released;
        if (slot.frame.texId != 0) glDeleteTextures(1, &slot.frame.texId);
        slot.frame.texId = 0;
        ++playbackPresentedFrames;
        if ((playbackPresentedFrames % 30) == 0) {
            const size_t ownerId = glOwnerThreadSet
                ? std::hash<std::thread::id>{}(glOwnerThread) : 0;
            LOGI("PRESENT_THREAD_DIAG presented=%lld depth=%zu readyAgeUs=%lld readyAgeMaxUs=%lld presentUs=%lld presentMaxUs=%lld glOwner=%zu glOwnerViolations=%llu",
                 (long long)playbackPresentedFrames, playbackReadyFrames.size(),
                 (long long)diagLastReadyAgeUs, (long long)diagMaxReadyAgeUs,
                 (long long)diagLastPresentDurationUs, (long long)diagMaxPresentDurationUs,
                 ownerId, (unsigned long long)diagGlOwnerViolations.load(std::memory_order_relaxed));
        }
        return true;
    }

    void closeClipOnly() {
        if (codec) {
            AMediaCodec_stop(codec);
            AMediaCodec_delete(codec);
            codec = nullptr;
        }
        if (extractor) {
            AMediaExtractor_delete(extractor);
            extractor = nullptr;
        }
        clearCache();
        clearPlaybackReadyQueue();
        playbackQueueSerial = -1;
        videoTrackIndex = -1;
        lastPtsUs = -1;
        lastManualStepDirection = 0;
        reverseRefillPending = false;
        reverseRefillCursorUs = -1;
        reverseRefillLastCallUs = 0;
        playbackHasHiddenFrame = false;
        inputEos = false;
        outputEos = false;
        needsResync = false;
        resumeNeedsResync = false;
        framesAvailable.store(0);
    }

    bool openClip(JNIEnv* env, int fd, int64_t offset, int64_t length, jlong* outInfo) {
        closeClipOnly(); // EGL & SurfaceTexture DIPERTAHANKAN agar CLIP_SWITCH jauh lebih cepat!
        extractor = AMediaExtractor_new();
        if (!extractor) return false;
        if (AMediaExtractor_setDataSourceFd(extractor, fd, offset, length) != AMEDIA_OK) {
            closeClipOnly();
            return false;
        }
        int numTracks = AMediaExtractor_getTrackCount(extractor);
        AMediaFormat* fmt = nullptr;
        const char* mime = nullptr;
        for (int i = 0; i < numTracks; ++i) {
            AMediaFormat* f = AMediaExtractor_getTrackFormat(extractor, i);
            const char* m = nullptr;
            if (AMediaFormat_getString(f, AMEDIAFORMAT_KEY_MIME, &m) && m && strncmp(m, "video/", 6) == 0) {
                videoTrackIndex = i;
                fmt = f;
                mime = m;
                break;
            }
            AMediaFormat_delete(f);
        }
        if (videoTrackIndex < 0 || !fmt) {
            closeClipOnly();
            return false;
        }
        AMediaExtractor_selectTrack(extractor, videoTrackIndex);
        AMediaFormat_getInt64(fmt, AMEDIAFORMAT_KEY_DURATION, &durationUs);
        AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, &width);
        AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, &height);
        AMediaFormat_getInt32(fmt, "rotation-degrees", &rotationDeg);
        const float cacheScale = std::min(1.0f, 540.0f / (float)std::max(1, std::max(width, height)));
        cacheWidth = std::max(1, (int)std::lround(width * cacheScale));
        cacheHeight = std::max(1, (int)std::lround(height * cacheScale));
        LOGI("SCRUB_CACHE_CONFIG frames=%zu size=%dx%d budgetMB=%.1f",
             maxCacheFrames, cacheWidth, cacheHeight,
             (double)maxCacheFrames * cacheWidth * cacheHeight * 4.0 / (1024.0 * 1024.0));
        // Container frame-rate metadata can be rounded or stale.
        // Estimate cadence from the selected video track's presentation timestamps.
        float declaredFps = 0.0f;
        if (!AMediaFormat_getFloat(fmt, AMEDIAFORMAT_KEY_FRAME_RATE, &declaredFps)) {
            int32_t declaredIntFps = 0;
            if (AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_FRAME_RATE, &declaredIntFps)) {
                declaredFps = (float)declaredIntFps;
            }
        }
        fps = (declaredFps >= 1.0f && declaredFps <= 240.0f) ? declaredFps : 30.0f;
        frameDeltaUs = (int64_t)std::llround(1000000.0 / fps);
        std::vector<int64_t> sampleIntervalsUs;
        int64_t previousSamplePtsUs = -1;
        for (int sampleIndex = 0; sampleIndex < 24; ++sampleIndex) {
            const int64_t samplePtsUs = AMediaExtractor_getSampleTime(extractor);
            if (samplePtsUs < 0) break;
            if (previousSamplePtsUs >= 0 && samplePtsUs > previousSamplePtsUs) {
                const int64_t intervalUs = samplePtsUs - previousSamplePtsUs;
                if (intervalUs >= 5000 && intervalUs <= 100000) sampleIntervalsUs.push_back(intervalUs);
            }
            previousSamplePtsUs = samplePtsUs;
            if (!AMediaExtractor_advance(extractor)) break;
        }
        AMediaExtractor_seekTo(extractor, 0, AMEDIAEXTRACTOR_SEEK_PREVIOUS_SYNC);
        if (sampleIntervalsUs.size() >= 5) {
            std::sort(sampleIntervalsUs.begin(), sampleIntervalsUs.end());
            const int64_t measuredDeltaUs = sampleIntervalsUs[sampleIntervalsUs.size() / 2];
            if (measuredDeltaUs >= 5000 && measuredDeltaUs <= 100000) {
                frameDeltaUs = measuredDeltaUs;
                fps = 1000000.0f / (float)measuredDeltaUs;
            }
        }
        LOGI("VIDEO_CADENCE declared=%.2ffps measured=%.2ffps delta=%lldus samples=%zu",
             declaredFps, fps, (long long)frameDeltaUs, sampleIntervalsUs.size());

        codec = AMediaCodec_createDecoderByType(mime);
        if (!codec) {
            AMediaFormat_delete(fmt);
            closeClipOnly();
            return false;
        }

        if (window) {
            if (!initEglIfNeeded(window) || !ensureDecoderSurface(env)) {
                LOGE("Clip open failed: decoder SurfaceTexture is unavailable");
                AMediaFormat_delete(fmt);
                closeClipOnly();
                return false;
            }
        }
        AMediaFormat_setInt32(fmt, "operating-rate", (int32_t)std::lround(fps));
        AMediaFormat_setInt32(fmt, "priority", 0);
        AMediaCodec_configure(codec, fmt, decoderWindow, nullptr, 0);
        AMediaCodec_start(codec);
        AMediaFormat_delete(fmt);

        outInfo[0] = durationUs;
        outInfo[1] = width;
        outInfo[2] = height;
        outInfo[3] = rotationDeg;
        outInfo[4] = (jlong)std::llround(fps * 1000.0f);
        outInfo[5] = frameDeltaUs;
        return true;
    }

    void drawQuad(GLuint program, GLuint texTarget, GLuint texId, bool flipY = false) {
        verifyGlOwner("drawQuad");
        static const GLfloat vertsNormal[] = {
            -1.f, -1.f,  0.f, 1.f,
             1.f, -1.f,  1.f, 1.f,
            -1.f,  1.f,  0.f, 0.f,
             1.f,  1.f,  1.f, 0.f
        };
        static const GLfloat vertsFlipY[] = {
            -1.f, -1.f,  0.f, 0.f,
             1.f, -1.f,  1.f, 0.f,
            -1.f,  1.f,  0.f, 1.f,
             1.f,  1.f,  1.f, 1.f
        };
        const GLfloat* verts = flipY ? vertsFlipY : vertsNormal;
        glUseProgram(program);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(texTarget, texId);
        static std::unordered_map<GLuint, std::pair<GLint, GLint>> locCache;
        auto it = locCache.find(program);
        GLint aPos = -1, aTex = -1;
        if (it == locCache.end()) {
            aPos = glGetAttribLocation(program, "aPos");
            aTex = glGetAttribLocation(program, "aTex");
            locCache[program] = {aPos, aTex};
        } else {
            aPos = it->second.first;
            aTex = it->second.second;
        }
        if (program == progOes) {
            static GLint matrixLoc = -2;
            if (matrixLoc == -2) matrixLoc = glGetUniformLocation(program, "uTexMatrix");
            if (matrixLoc >= 0) glUniformMatrix4fv(matrixLoc, 1, GL_FALSE, surfaceTexMatrix);
        }
        glEnableVertexAttribArray(aPos);
        glEnableVertexAttribArray(aTex);
        glVertexAttribPointer(aPos, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(GLfloat), verts);
        glVertexAttribPointer(aTex, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(GLfloat), verts + 2);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    }

    void updateSurfaceTextureMatrix(JNIEnv* env) {
        verifyGlOwner("updateSurfaceTextureMatrix");
        if (!surfaceTextureObj || !midGetTransformMatrix) return;
        jfloatArray matrix = surfaceTexMatrixArray;
        if (!matrix) return;
        env->CallVoidMethod(surfaceTextureObj, midGetTransformMatrix, matrix);
        env->GetFloatArrayRegion(matrix, 0, 16, surfaceTexMatrix);
    }

    void renderOesToScreen(JNIEnv* env) {
        verifyGlOwner("renderOesToScreen");
        if (!surfaceTextureObj || !midUpdateTexImage) return;
        env->CallVoidMethod(surfaceTextureObj, midUpdateTexImage);
        updateSurfaceTextureMatrix(env);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, ANativeWindow_getWidth(window), ANativeWindow_getHeight(window));
        drawQuad(progOes, GL_TEXTURE_EXTERNAL_OES, oesTexId, true);
        eglSwapBuffers(eglDisplay, eglSurface);
    }

    void storeCurrentOesInCache(int64_t ptsUs) {
        verifyGlOwner("storeCurrentOesInCache");
        if (width <= 0 || height <= 0) return;
        for (auto& cf : frameCache) {
            if (std::llabs(cf.ptsUs - ptsUs) < 4000) return;
        }
        GLuint tex = 0;
        if (frameCache.size() >= maxCacheFrames) {
            tex = frameCache.front().texId;
            frameCache.erase(frameCache.begin());
        } else {
            glGenTextures(1, &tex);
            glBindTexture(GL_TEXTURE_2D, tex);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, cacheWidth, cacheHeight, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
        }
        glBindFramebuffer(GL_FRAMEBUFFER, copyFbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
        glViewport(0, 0, cacheWidth, cacheHeight);
        drawQuad(progOes, GL_TEXTURE_EXTERNAL_OES, oesTexId, false);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        frameCache.push_back({ptsUs, tex, cacheWidth, cacheHeight});
    }

    bool renderCachedFrame(int64_t targetUs, bool exact, int64_t* outPtsUs,
                           bool preferBefore = false) {
        verifyGlOwner("renderCachedFrame");
        if (frameCache.empty()) return false;
        int bestIdx = -1;
        int64_t bestDiff = INT64_MAX;
        for (int i = 0; i < (int)frameCache.size(); ++i) {
            const int64_t framePts = frameCache[i].ptsUs;
            if (preferBefore && framePts > targetUs) continue;
            int64_t d = preferBefore ? (targetUs - framePts)
                                     : std::llabs(framePts - targetUs);
            if (d < bestDiff) {
                bestDiff = d;
                bestIdx = i;
            }
        }
        // Reverse presentation is intentionally one-sided: select the
        // newest cached frame at or before the requested timestamp. Its age
        // can legitimately approach one full source-frame interval, so the
        // forward-style half-frame exact threshold causes needless GOP flushes.
        int64_t thresh = preferBefore
            ? (frameDeltaUs + 3000)
            : (exact ? (frameDeltaUs / 2 + 2000) : (frameDeltaUs * 2));
        if (bestIdx >= 0 && bestDiff <= thresh) {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glViewport(0, 0, ANativeWindow_getWidth(window), ANativeWindow_getHeight(window));
            drawQuad(prog2d, GL_TEXTURE_2D, frameCache[bestIdx].texId, false);
            eglSwapBuffers(eglDisplay, eglSurface);
            *outPtsUs = frameCache[bestIdx].ptsUs;
            return true;
        }
        return false;
    }

    bool decodeNextFrame(JNIEnv* env, bool skipCacheCopy, int64_t* outPtsUs, bool* outEos,
               bool present = true, int64_t cacheFromUs = -1,
               int64_t presentAtOrAfterUs = -1, int maxPolls = 250,
               int64_t inputWaitUs = 2000, int64_t budgetUs = 0,
               bool ignoreSerialCancellation = false) {
    verifyGlOwner("decodeNextFrame");
    if (!codec || !extractor) return false;
    const int64_t entrySerial = activeStepSerial.load(std::memory_order_acquire);
    if (!ignoreSerialCancellation && entrySerial >= 0 && latestSerial.load(std::memory_order_acquire) != entrySerial) return false;
    const int64_t deadlineUs = budgetUs > 0 ? nowUs() + budgetUs : 0;
              // PLAY_FRAME is an asynchronous automatic forward-step. First take
    // any output that the codec has already produced; queueing more input
    // while output is waiting can stall AMediaCodec_queueInputBuffer().
    // Restrict this optimization to short, non-blocking playback ticks so
    // manual forward/reverse stepping keeps its existing decode order.
    if (maxPolls <= 4 && inputWaitUs == 0) {
        AMediaCodecBufferInfo readyInfo;
        const int64_t readyWaitStartUs = nowUs();
        ssize_t readyOutIdx = AMediaCodec_dequeueOutputBuffer(codec, &readyInfo, 0);
        diagOutputWaitUs = std::max<int64_t>(diagOutputWaitUs, nowUs() - readyWaitStartUs);
        if (readyOutIdx == AMEDIACODEC_INFO_TRY_AGAIN_LATER) {
            ++diagOutputTimeouts;
        } else if (readyOutIdx >= 0) {
            if (!ignoreSerialCancellation && entrySerial >= 0 && latestSerial.load(std::memory_order_acquire) != entrySerial) {
                AMediaCodec_releaseOutputBuffer(codec, readyOutIdx, false);
                return false;
            }
            if (readyInfo.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) {
                outputEos = true;
                *outEos = true;
            }
            bool readyRender = readyInfo.size > 0 &&
                (presentAtOrAfterUs < 0 ||
                 readyInfo.presentationTimeUs + frameDeltaUs / 2 >= presentAtOrAfterUs);
            const int64_t readyReleaseStartUs = nowUs();
            AMediaCodec_releaseOutputBuffer(codec, readyOutIdx, readyRender);
            diagReleaseUs += nowUs() - readyReleaseStartUs;
            if (!ignoreSerialCancellation && entrySerial >= 0 && latestSerial.load(std::memory_order_acquire) != entrySerial) return false;
            if (readyRender) {
                *outPtsUs = readyInfo.presentationTimeUs;
                lastPtsUs = readyInfo.presentationTimeUs;
                if (present) {
                    const int64_t readyRenderStartUs = nowUs();
                    renderOesToScreen(env);
                    diagRenderUs += nowUs() - readyRenderStartUs;
                } else {
                    env->CallVoidMethod(surfaceTextureObj, midUpdateTexImage);
                    updateSurfaceTextureMatrix(env);
                }
                if (!skipCacheCopy &&
                    (cacheFromUs < 0 || readyInfo.presentationTimeUs >= cacheFromUs)) {
                    const int64_t readyCacheStartUs = nowUs();
                    storeCurrentOesInCache(readyInfo.presentationTimeUs);
                    diagCacheCopyUs += nowUs() - readyCacheStartUs;
                }
                return true;
            }
            if (outputEos) return false;
        }
    }
    // playback pre-drain complete; normal decoder polling follows.
    AMediaCodecBufferInfo info;
    int loops = 0;
    while (loops++ < maxPolls && (budgetUs <= 0 || nowUs() < deadlineUs)) {
        bool queuedInput = false;
        const int64_t activeSerial = activeStepSerial.load(std::memory_order_relaxed);
        if (!ignoreSerialCancellation && activeSerial >= 0 && latestSerial.load(std::memory_order_relaxed) != activeSerial) return false;
        if (!inputEos) {
            const int64_t inputWaitStartUs = nowUs();
            ssize_t inIdx = AMediaCodec_dequeueInputBuffer(codec, inputWaitUs);
            diagInputStatus = (int32_t)inIdx;
            diagInputWaitUs = std::max<int64_t>(diagInputWaitUs, nowUs() - inputWaitStartUs);
            if (inIdx >= 0) {
                size_t bufSize = 0;
                const int64_t diagInputBufferUsStartUs = nowUs();
                uint8_t* buf = AMediaCodec_getInputBuffer(codec, inIdx, &bufSize);
                diagInputBufferUs += nowUs() - diagInputBufferUsStartUs;
                const int64_t diagSampleReadUsStartUs = nowUs();
                ssize_t sampleSize = AMediaExtractor_readSampleData(extractor, buf, bufSize);
                diagSampleReadUs += nowUs() - diagSampleReadUsStartUs;
                if (sampleSize < 0) {
                    const int64_t queueStartUs = nowUs();
                    AMediaCodec_queueInputBuffer(codec, inIdx, 0, 0, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
                    diagQueueInputUs += nowUs() - queueStartUs;
                    inputEos = true;
                    queuedInput = true;
                } else {
                    int64_t pts = AMediaExtractor_getSampleTime(extractor);
                    diagExtractorSamplePtsUs = pts;
                    const int64_t queueStartUs = nowUs();
                    AMediaCodec_queueInputBuffer(codec, inIdx, 0, sampleSize, pts, 0);
                    queuedInput = true;
                    ++diagQueuedBuffers;
                    diagLastQueuedPtsUs = pts;
                    diagQueueInputUs += nowUs() - queueStartUs;
                    const int64_t diagExtractorAdvanceUsStartUs = nowUs();
                    AMediaExtractor_advance(extractor);
                    diagExtractorAdvanceUs += nowUs() - diagExtractorAdvanceUsStartUs;
                }
            }
        }
        const int64_t outputWaitStartUs = nowUs();
        ssize_t outIdx = AMediaCodec_dequeueOutputBuffer(codec, &info, inputWaitUs == 0 ? 0 : 1000);
            diagOutputStatus = (int32_t)outIdx;
            if (outIdx >= 0) ++diagDequeuedBuffers;
        diagOutputWaitUs = std::max<int64_t>(diagOutputWaitUs, nowUs() - outputWaitStartUs);
        if (outIdx == AMEDIACODEC_INFO_TRY_AGAIN_LATER) ++diagOutputTimeouts;
        if (outIdx >= 0) {
                if (info.size > 0 && diagResumeFirstOutputPtsUs < 0) {
                diagResumeFirstOutputPtsUs = info.presentationTimeUs;
                diagResumeFirstOutputAtUs = nowUs();
                LOGI("RESUME_FIRST_DECODER_OUTPUT ptsUs=%lld targetUs=%lld elapsedMs=%.1f",
                     (long long)diagResumeFirstOutputPtsUs,
                     (long long)diagResumeTargetUs,
                     diagResumeStartUs > 0 ? (double)(diagResumeFirstOutputAtUs - diagResumeStartUs) / 1000.0 : -1.0);
            }
            const int64_t currentSerial = activeStepSerial.load(std::memory_order_relaxed);
            if (!ignoreSerialCancellation && currentSerial >= 0 && latestSerial.load(std::memory_order_relaxed) != currentSerial) {
                AMediaCodec_releaseOutputBuffer(codec, outIdx, false);
                return false;
            }
            if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) {
                outputEos = true;
                *outEos = true;
            }
            bool render = info.size > 0 &&
                (presentAtOrAfterUs < 0 ||
                 info.presentationTimeUs + frameDeltaUs / 2 >= presentAtOrAfterUs);
            if (render && diagResumeFirstEligiblePtsUs < 0 &&
                diagResumeTargetUs >= 0 &&
                info.presentationTimeUs + frameDeltaUs / 2 >= diagResumeTargetUs) {
                diagResumeFirstEligiblePtsUs = info.presentationTimeUs;
                LOGI("RESUME_FIRST_ELIGIBLE_FRAME ptsUs=%lld targetUs=%lld elapsedMs=%.1f discarded=%d prerollMs=%.1f",
                     (long long)diagResumeFirstEligiblePtsUs,
                     (long long)diagResumeTargetUs,
                     diagResumeStartUs > 0 ? (double)(nowUs() - diagResumeStartUs) / 1000.0 : -1.0,
                     diagResumeDiscardedFrames,
                     diagResumeFirstOutputAtUs > 0 ? (double)(nowUs() - diagResumeFirstOutputAtUs) / 1000.0 : -1.0);
            }
            if (info.size > 0 && !render && resumeCatchupPending && diagResumeTargetUs >= 0) {
                ++diagResumeDiscardedFrames;
            }
            const int64_t releaseStartUs = nowUs();
            AMediaCodec_releaseOutputBuffer(codec, outIdx, render);
            diagReleaseUs += nowUs() - releaseStartUs;
            if (render) {
                *outPtsUs = info.presentationTimeUs;
                lastPtsUs = info.presentationTimeUs;
                if (present) {
                    const int64_t renderStartUs = nowUs();
                    renderOesToScreen(env);
                    diagRenderUs += nowUs() - renderStartUs;
                }
                else {
                    env->CallVoidMethod(surfaceTextureObj, midUpdateTexImage);
                    updateSurfaceTextureMatrix(env);
                }
                if (!skipCacheCopy &&
                    (cacheFromUs < 0 || info.presentationTimeUs >= cacheFromUs)) {
                    const int64_t diagCacheCopyUsStartUs = nowUs();
                    storeCurrentOesInCache(info.presentationTimeUs);
                    diagCacheCopyUs += nowUs() - diagCacheCopyUsStartUs;
                }
                return true;
            }
            if (outputEos) return false;
        }
        if (outIdx == AMEDIACODEC_INFO_TRY_AGAIN_LATER && !queuedInput) {
            std::this_thread::sleep_for(std::chrono::microseconds(100));
        }
    }
    return false;
}

    void destroy(JNIEnv* env) {
        verifyGlOwner("destroy");
        closeClipOnly();
        if (decoderWindow) {
            ANativeWindow_release(decoderWindow);
            decoderWindow = nullptr;
        }
        if (surfaceTexMatrixArray) {
            env->DeleteGlobalRef(surfaceTexMatrixArray);
            surfaceTexMatrixArray = nullptr;
        }
        if (surfaceTextureObj) {
            env->DeleteGlobalRef(surfaceTextureObj);
            surfaceTextureObj = nullptr;
        }
        if (eglDisplay != EGL_NO_DISPLAY) {
            if (copyFbo) glDeleteFramebuffers(1, &copyFbo);
            if (oesTexId) glDeleteTextures(1, &oesTexId);
            if (progOes) glDeleteProgram(progOes);
            if (prog2d) glDeleteProgram(prog2d);
            if (eglSurface != EGL_NO_SURFACE) destroyWindowSurface();
            if (eglCleanupSurface != EGL_NO_SURFACE) {
                eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
                eglDestroySurface(eglDisplay, eglCleanupSurface);
                eglCleanupSurface = EGL_NO_SURFACE;
            } else {
                eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            }
            if (eglContext != EGL_NO_CONTEXT) eglDestroyContext(eglDisplay, eglContext);
            eglTerminate(eglDisplay);
            eglDisplay = EGL_NO_DISPLAY;
        }
        if (window) {
            ANativeWindow_release(window);
            window = nullptr;
        }
        if (ownerGlobal) {
            env->DeleteGlobalRef(ownerGlobal);
            ownerGlobal = nullptr;
        }
    }
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_cupcake_scrubengine_NativeScrubEngine_nativeCreate(JNIEnv* env, jobject thiz) {
    auto* eng = new NativeScrubEngine();
    env->GetJavaVM(&eng->vm);
    eng->ownerGlobal = env->NewGlobalRef(thiz);
    jclass cls = env->GetObjectClass(thiz);
    eng->midCreateSurfaceTexture = env->GetMethodID(cls, "createDecoderSurfaceTexture", "(I)Landroid/graphics/SurfaceTexture;");
    env->DeleteLocalRef(cls);
    return reinterpret_cast<jlong>(eng);
}

JNIEXPORT jboolean JNICALL
Java_com_cupcake_scrubengine_NativeScrubEngine_nativeOpen(
    JNIEnv* env, jobject, jlong handle, jint fd, jlong offset, jlong length, jlongArray outInfo) {
    auto* eng = reinterpret_cast<NativeScrubEngine*>(handle);
    if (!eng) return JNI_FALSE;
    jlong info[6] = {0};
    bool ok = eng->openClip(env, fd, offset, length, info);
    if (ok) env->SetLongArrayRegion(outInfo, 0, 6, info);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_cupcake_scrubengine_NativeScrubEngine_nativeAttachSurface(
    JNIEnv* env, jobject, jlong handle, jobject surface) {
    auto* eng = reinterpret_cast<NativeScrubEngine*>(handle);
    if (!eng || !surface) return JNI_FALSE;
    if (eng->eglSurface != EGL_NO_SURFACE && !eng->destroyWindowSurface()) return JNI_FALSE;
    if (eng->window) ANativeWindow_release(eng->window);
    eng->window = ANativeWindow_fromSurface(env, surface);
    bool ok = eng->window && eng->initEglIfNeeded(eng->window);
    if (ok) ok = eng->ensureDecoderSurface(env);
    if (!ok) {
        LOGE("Surface attach failed: native window, EGL, or decoder SurfaceTexture unavailable");
        if (eng->eglSurface != EGL_NO_SURFACE) eng->destroyWindowSurface();
        if (eng->window) {
            ANativeWindow_release(eng->window);
            eng->window = nullptr;
        }
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_cupcake_scrubengine_NativeScrubEngine_nativeDetachSurface(JNIEnv*, jobject, jlong handle) {
    auto* eng = reinterpret_cast<NativeScrubEngine*>(handle);
    if (!eng) return;
    eng->verifyGlOwner("nativeDetachSurface");
    // Keep the context current on a 1x1 pbuffer so later clip cleanup can safely delete GL textures.
    if (eng->eglContext != EGL_NO_CONTEXT && !eng->ensureCleanupContextCurrent()) {
        LOGE("Detach aborted: unable to keep EGL cleanup context current");
        return;
    }
    eng->clearPlaybackReadyQueue();
    if (eng->eglSurface != EGL_NO_SURFACE && !eng->destroyWindowSurface()) {
        LOGE("Detach aborted: unable to destroy EGL window surface");
        return;
    }
    if (eng->window) {
        ANativeWindow_release(eng->window);
        eng->window = nullptr;
    }
}

JNIEXPORT void JNICALL
Java_com_cupcake_scrubengine_NativeScrubEngine_nativeUpdateLatestSerial(JNIEnv*, jobject, jlong handle, jlong serial) {
    auto* eng = reinterpret_cast<NativeScrubEngine*>(handle);
    if (eng) {
        // Cancellation is cross-thread: publish only the atomic token here.
        // Playback timing state is reset by the worker when it observes the new serial.
        eng->latestSerial.store(serial, std::memory_order_release);
    }
}

JNIEXPORT void JNICALL
Java_com_cupcake_scrubengine_NativeScrubEngine_nativeOnFrameAvailable(JNIEnv*, jobject, jlong handle) {
    auto* eng = reinterpret_cast<NativeScrubEngine*>(handle);
    if (eng) eng->framesAvailable.fetch_add(1);
}

JNIEXPORT void JNICALL
Java_com_cupcake_scrubengine_NativeScrubEngine_nativeMarkNeedsResync(JNIEnv*, jobject, jlong handle, jlong sourceUs) {
    auto* eng = reinterpret_cast<NativeScrubEngine*>(handle);
    if (!eng) return;
    eng->needsResync = true;
    eng->lastPlayWallUs = 0;
    eng->resyncTargetUs = sourceUs;
}

JNIEXPORT jboolean JNICALL
Java_com_cupcake_scrubengine_NativeScrubEngine_nativeScrubTo(
    JNIEnv* env, jobject, jlong handle, jlong targetUs, jint mode, jint direction,
    jlong serial, jboolean forceFlush, jlongArray outStats) {
    auto* eng = reinterpret_cast<NativeScrubEngine*>(handle);
    if (!eng || !eng->codec || !eng->extractor || !eng->window) return JNI_FALSE;
    if (eng->latestSerial.load(std::memory_order_acquire) != serial) return JNI_FALSE;
    eng->stepInFlight.store(true, std::memory_order_release);
    eng->activeStepSerial.store(serial, std::memory_order_release);
    struct ScrubFlightGuard {
        NativeScrubEngine* engine;
        ~ScrubFlightGuard() {
            engine->activeStepSerial.store(-1, std::memory_order_release);
            engine->stepInFlight.store(false, std::memory_order_release);
        }
    } scrubFlightGuard{eng};
    int64_t t0 = nowUs();
    jlong stats[9] = {-1, 0, 0, 0, 0, 0, 0, 0, (jlong)eng->frameCache.size()};

    // A playback tick may leave prefetched frames and a decoder cursor ahead
    // of the last presented PTS. On the first scrub after playback, retire that
    // queue and force the next cache miss to resync from the requested target.
    // Keep the scrub texture cache intact so an immediate cache hit stays fast.
    if (eng->playbackQueueSerial != -1) {
        const int64_t previousPlaybackSerial = eng->playbackQueueSerial;
        eng->clearPlaybackReadyQueue();
        eng->playbackQueueSerial = -1;
        eng->lastPlayWallUs = 0;
        eng->resumeCatchupPending = false;
        eng->needsResync = true;
        eng->resyncTargetUs = targetUs;
        // A forward-GOP continuation from before playback is no longer valid:
        // playback has moved the decoder cursor independently of scrub state.
        eng->scrubForwardSeekPending = false;
        eng->scrubForwardSeekTargetUs = -1;
        eng->scrubForwardSeekLastCallUs = 0;
        eng->reverseRefillPending = false;
        eng->reverseRefillCursorUs = -1;
        eng->reverseRefillLastCallUs = 0;
        eng->scrubForwardQueuedAtLastCall = eng->diagQueuedBuffers;
        eng->scrubForwardDequeuedAtLastCall = eng->diagDequeuedBuffers;
        LOGI("PLAYBACK_TO_SCRUB_RESYNC targetUs=%lld lastPtsUs=%lld previousSerial=%lld",
             (long long)targetUs, (long long)eng->lastPtsUs,
             (long long)previousPlaybackSerial);
    }

    const bool reverseTarget =
        direction < 0 ||
        (eng->lastPtsUs >= 0 && targetUs < eng->lastPtsUs) ||
        (eng->scrubForwardSeekPending && eng->scrubForwardSeekTargetUs >= 0 &&
         targetUs < eng->scrubForwardSeekTargetUs);
    int64_t cachedPts = -1;
    // A cached source-PTS frame remains valid even when the caller requests a
    // decoder flush; reverse drag should not throw away a usable texture.
    if ((!forceFlush || reverseTarget) &&
        eng->renderCachedFrame(targetUs, mode == MODE_SETTLE_EXACT, &cachedPts, reverseTarget)) {
        // The cache frame is now the visible playhead position. The decoder
        // cursor may still point at an older playback/GOP position, so record
        // the displayed PTS and defer one decoder resync until PLAY_FRAME.
        eng->lastPtsUs = cachedPts;
        if (mode == MODE_SETTLE_EXACT) {
            eng->scrubForwardSeekPending = false;
            eng->scrubForwardSeekTargetUs = -1;
        }
        eng->resumeNeedsResync = true;
        eng->resyncTargetUs = cachedPts + std::max<int64_t>(33333, eng->frameDeltaUs);
        LOGI("SCRUB_CACHE_HIT_SYNC visiblePtsUs=%lld resumeTargetUs=%lld",
             (long long)cachedPts, (long long)eng->resyncTargetUs);
        stats[0] = cachedPts;
        stats[1] = nowUs() - t0;
        stats[7] = 1; // cacheHit
        stats[8] = (jlong)eng->frameCache.size();
        env->SetLongArrayRegion(outStats, 0, 9, stats);
        return JNI_TRUE;
    }

    // Reverse drag needs a GOP refill path, not a one-frame seek on every
    // pointer update. Decode forward from the preceding sync frame into the
    // texture cache, then present only the newest requested target. The refill
    // may finish after a newer drag serial arrives; its cached frames remain
    // useful, but a superseded request must never present.
    const bool reverseCacheMiss = reverseTarget;
    if (reverseCacheMiss) {
        LOGI("SCRUB_REVERSE_DIRECTION targetUs=%lld mode=%d direction=%d lastPtsUs=%lld",
             (long long)targetUs, (int)mode, direction, (long long)eng->lastPtsUs);
        // Continue a partial GOP only while the new target is still ahead of
        // the real decoder cursor. If the target has moved behind that cursor,
        // the missing frame cannot be recovered from forward decode progress
        // and we must seek to its preceding sync sample again.
        const bool continueReverseRefill =
            eng->reverseRefillPending &&
            eng->reverseRefillCursorUs >= 0 &&
            targetUs > eng->reverseRefillCursorUs + eng->frameDeltaUs / 2 &&
            targetUs <= eng->reverseRefillCursorUs + 1500000 &&
            nowUs() - eng->reverseRefillLastCallUs <= 350000;

        if (!continueReverseRefill) {
            AMediaExtractor_seekTo(eng->extractor, targetUs, AMEDIAEXTRACTOR_SEEK_PREVIOUS_SYNC);
            AMediaCodec_flush(eng->codec);
            eng->inputEos = false;
            eng->outputEos = false;
            stats[2] = 1;
            eng->reverseRefillCursorUs = -1;
        }
        eng->needsResync = false;
        eng->resumeNeedsResync = false;
        eng->scrubForwardSeekPending = false;
        eng->scrubForwardSeekTargetUs = -1;

        const int64_t cacheFromUs = std::max<int64_t>(
            0, targetUs - (int64_t)(eng->maxCacheFrames - 1) * eng->frameDeltaUs);
        int64_t decodedPts = -1;
        bool eos = false;
        bool reachedTarget = false;
        int decodedFrames = 0;
        // Reverse GOP refill is opportunistic: cap the whole request, not
        // each decoded frame, so a long GOP cannot monopolize the scrub worker.
        const int64_t refillDeadlineUs = nowUs() + 120000;
        // A GOP refill must survive pointer supersession. The decode cursor
        // is retained so the next target can continue from this partial slice.
        while (decodedFrames < 180 && nowUs() < refillDeadlineUs) {
            int64_t framePts = -1;
            bool frameEos = false;
            const bool gotFrame = eng->decodeNextFrame(
                env, false, &framePts, &frameEos, false, cacheFromUs,
                -1, 250, 2000, 30000, true);
            eos = eos || frameEos;
            if (!gotFrame) break;
            ++decodedFrames;
            decodedPts = framePts;
            if (framePts + eng->frameDeltaUs / 2 >= targetUs) {
                reachedTarget = true;
                break;
            }
            if (frameEos) break;
        }

        if (decodedPts >= 0) {
            eng->reverseRefillCursorUs = decodedPts;
            eng->reverseRefillLastCallUs = nowUs();
            eng->reverseRefillPending = !reachedTarget;
        } else if (!continueReverseRefill) {
            eng->reverseRefillPending = false;
            eng->reverseRefillCursorUs = -1;
            eng->reverseRefillLastCallUs = 0;
        }
        const bool requestStillCurrent =
            eng->latestSerial.load(std::memory_order_acquire) == serial;
        int64_t renderedPts = -1;
        const bool presented = reachedTarget && requestStillCurrent &&
            eng->renderCachedFrame(targetUs, true, &renderedPts, true);
        if (presented) {
            eng->lastPtsUs = renderedPts;
            eng->resumeNeedsResync = false;
            stats[0] = renderedPts;
        }
        stats[1] = nowUs() - t0;
        stats[3] = eos ? 1 : 0;
        stats[4] = decodedFrames > 0 ? decodedFrames - 1 : 0;
        stats[8] = (jlong)eng->frameCache.size();
        env->SetLongArrayRegion(outStats, 0, 9, stats);
        return presented ? JNI_TRUE : JNI_FALSE;
    }

    // A direction change invalidates any partial reverse-GOP continuation.
    eng->reverseRefillPending = false;
    eng->reverseRefillCursorUs = -1;
    eng->reverseRefillLastCallUs = 0;

    // Continue the same forward GOP walk while the extractor/codec has
    // demonstrably advanced. The visible PTS can remain far behind a fast
    // flick target when intermediate previews fail; using lastPtsUs as a
    // proximity gate caused every following pointer sample to flush the
    // decoder again before the in-flight GOP could catch up.
    // On finger release, compare the landing target with the real decoder
    // cursor, not the last preview PTS. If the flick decoder is still more
    // than 250ms behind, restart from the preceding sync sample of the landing
    // GOP. This avoids carrying a stale preview GOP across a large final jump.
    const int64_t decoderCursorUs = std::max(
        eng->diagLastQueuedPtsUs, eng->diagExtractorSamplePtsUs);
    const bool settleNeedsLandingGop =
        mode == MODE_SETTLE_EXACT &&
        eng->scrubForwardSeekPending &&
        decoderCursorUs >= 0 &&
        targetUs > decoderCursorUs + 250000;

    const bool forwardTargetJump =
        mode == MODE_FAST_SWIPE &&
        eng->scrubForwardSeekPending &&
        targetUs > eng->scrubForwardSeekTargetUs + 1500000;
    const bool forwardSeekProgressed =
        mode == MODE_FAST_SWIPE &&
        !eng->needsResync &&
        eng->scrubForwardSeekPending &&
        nowUs() - eng->scrubForwardSeekLastCallUs <= 250000 &&
        targetUs >= eng->scrubForwardSeekTargetUs &&
        !forwardTargetJump &&
        (eng->diagQueuedBuffers > eng->scrubForwardQueuedAtLastCall ||
         eng->diagDequeuedBuffers > eng->scrubForwardDequeuedAtLastCall);
    const bool continueForwardSeek = forwardSeekProgressed && !reverseTarget;
    // Reposition on a large jump between sparse flick samples. Small target
    // advances keep the current GOP warm, while a >1.5s jump starts near the
    // new target instead of letting preview PTS trail the moving playhead.
    // Reverse cache misses still seek to the preceding sync frame.
    bool doFlush = !continueForwardSeek &&
        (forceFlush || eng->needsResync || reverseTarget || forwardTargetJump ||
         settleNeedsLandingGop ||
         (eng->lastPtsUs >= 0 && targetUs - eng->lastPtsUs > 1500000));
    if (doFlush) {
        // During a fast forward flick, start from the nearest sync point rather
        // than always walking from the preceding keyframe. This keeps preview
        // PTS close to the moving target when GOPs are long. Exact landing and
        // reverse refill continue to use PREVIOUS_SYNC for frame correctness.
        const auto seekMode = (mode == MODE_FAST_SWIPE && !reverseTarget)
            ? AMEDIAEXTRACTOR_SEEK_CLOSEST_SYNC
            : AMEDIAEXTRACTOR_SEEK_PREVIOUS_SYNC;
        AMediaExtractor_seekTo(eng->extractor, targetUs, seekMode);
        if (settleNeedsLandingGop) {
            LOGI("SCRUB_SETTLE_LANDING_GOP targetUs=%lld decoderCursorUs=%lld gapUs=%lld seek=PREVIOUS_SYNC",
                 (long long)targetUs, (long long)decoderCursorUs,
                 (long long)(targetUs - decoderCursorUs));
        }
        AMediaCodec_flush(eng->codec);
        eng->inputEos = false;
        eng->outputEos = false;
        eng->needsResync = false;
        eng->resumeNeedsResync = false;
        eng->scrubForwardSeekPending = true;
        eng->scrubForwardSeekTargetUs = targetUs;
        eng->scrubForwardSeekLastCallUs = nowUs();
        eng->scrubForwardQueuedAtLastCall = eng->diagQueuedBuffers;
        eng->scrubForwardDequeuedAtLastCall = eng->diagDequeuedBuffers;
        stats[2] = 1; // usedFlush
    } else if (continueForwardSeek) {
        eng->scrubForwardSeekTargetUs = targetUs;
        eng->scrubForwardSeekLastCallUs = nowUs();
    }

    int64_t pts = -1;
    bool eos = false;
    bool ok = false;
    if (mode == MODE_FAST_SWIPE) {
        // Fast dragging is latest-frame-wins, not frame-by-frame playback.
        // Finish the current bounded GOP walk even if a newer pointer serial
        // arrives, but decode into the texture cache only. A superseded request
        // never presents; the next request can reuse the frames just decoded.
        // The decoder may be several seconds behind a flick target after
        // seeking to the preceding sync frame. Do not reject those useful
        // intermediate outputs using a target-relative cache floor: doing so
        // leaves the just-decoded preview frame uncached and makes every
        // progressive render fail. The bounded cache itself evicts old frames.
        const int64_t cacheFromUs = 0;
        bool decodeEos = false;
        int decodedFrames = 0;
        // Bound the WHOLE fast-flick request, not each individual output frame.
        // The previous per-frame 45ms budget was restarted on every loop
        // iteration, allowing one gesture sample to block for close to a second.
        const int64_t fastDecodeDeadlineUs = nowUs() + 45000;
        while (decodedFrames < 180 && nowUs() < fastDecodeDeadlineUs) {
            int64_t decodedPts = -1;
            bool frameEos = false;
            const int64_t remainingBudgetUs = fastDecodeDeadlineUs - nowUs();
            if (remainingBudgetUs <= 0) break;
            const bool gotFrame = eng->decodeNextFrame(
                env, false, &decodedPts, &frameEos, false, cacheFromUs,
                -1, 64, 1000, remainingBudgetUs, true);
            eos = eos || frameEos;
            if (!gotFrame) break;
            ++decodedFrames;
            pts = decodedPts;
            if (decodedPts + eng->frameDeltaUs / 2 >= targetUs || frameEos) break;
        }
        const bool requestStillCurrent =
            eng->latestSerial.load(std::memory_order_acquire) == serial;
        int64_t cachedRenderPts = -1;
        // A fast flick often lands several GOP frames ahead of the decoder's
        // bounded progress window. Requiring the decoded frame to be within
        // two frame intervals of the pointer target turns useful decode work
        // into a failed preview. Present the newest frame decoded in this
        // slice instead; SETTLE_EXACT remains responsible for the true landing.
        ok = decodedFrames > 0 && requestStillCurrent &&
            (reverseTarget
                ? eng->renderCachedFrame(targetUs, false, &cachedRenderPts, true)
                : eng->renderCachedFrame(pts, true, &cachedRenderPts));
        if (ok) {
            pts = cachedRenderPts;
            eng->lastPtsUs = cachedRenderPts;
            eng->resumeNeedsResync = false;
        }
    } else {
        // Scrub requests are coalesced by the Kotlin worker. Let the active
        // decode finish its bounded seek even if a newer pointer serial arrives:
        // this advances the real decoder cursor and fills the cache for the
        // newest request. Never present this intermediate frame unless its
        // request is still the latest one.
        const bool decoded = eng->decodeNextFrame(
            env, false, &pts, &eos,
            false, -1, targetUs, 250, 2000, 0, true
        );
        const bool requestStillCurrent =
            eng->latestSerial.load(std::memory_order_acquire) == serial;
        int64_t cachedRenderPts = -1;
        ok = decoded && requestStillCurrent &&
            eng->renderCachedFrame(targetUs, mode == MODE_SETTLE_EXACT,
                                   &cachedRenderPts, reverseTarget);
        if (ok) {
            pts = cachedRenderPts;
            eng->lastPtsUs = cachedRenderPts;
            eng->resumeNeedsResync = false;
        } else if (decoded) {
            // The decoded image is intentionally retained in cache; the next
            // coalesced request can present it or continue from this cursor.
            pts = -1;
        }
    }
    if (ok && mode == MODE_FAST_SWIPE) {
        // Keep the successful decoder cursor warm for the next sparse flick
        // candidate. SETTLE_EXACT (or a non-fast gesture) closes this window.
        eng->scrubForwardSeekPending = true;
        eng->scrubForwardSeekTargetUs = targetUs;
        eng->scrubForwardSeekLastCallUs = nowUs();
    } else if (ok) {
        eng->scrubForwardSeekPending = false;
        eng->scrubForwardSeekTargetUs = -1;
    } else if (eng->scrubForwardSeekPending) {
        // Record progress at the end of this slice. The next request must make
        // additional decoder progress before it is allowed to reuse this cursor.
        eng->scrubForwardSeekTargetUs = targetUs;
        eng->scrubForwardSeekLastCallUs = nowUs();
        // Keep the counters captured at the original flush as the progress
        // baseline. Any queued/dequeued output since then proves the cursor moved.
        LOGI("SCRUB_GOP_CONTINUE_PENDING targetUs=%lld queued=%d dequeued=%d inputStatus=%d outputStatus=%d lastQueuedPtsUs=%lld samplePtsUs=%lld",
             (long long)targetUs, eng->diagQueuedBuffers, eng->diagDequeuedBuffers,
             eng->diagInputStatus, eng->diagOutputStatus,
             (long long)eng->diagLastQueuedPtsUs,
             (long long)eng->diagExtractorSamplePtsUs);
    }
    if (!ok) {
        LOGI("SCRUB_DECODE_MISS targetUs=%lld mode=%d flush=%d reverse=%d lastPtsUs=%lld queued=%d dequeued=%d timeouts=%d inputStatus=%d outputStatus=%d",
             (long long)targetUs, (int)mode, doFlush ? 1 : 0, reverseTarget ? 1 : 0,
             (long long)eng->lastPtsUs, eng->diagQueuedBuffers, eng->diagDequeuedBuffers,
             eng->diagOutputTimeouts, eng->diagInputStatus, eng->diagOutputStatus);
    }
    stats[0] = ok ? pts : -1;
    stats[1] = nowUs() - t0;
    stats[3] = eos ? 1 : 0;
    stats[4] = 0;
    stats[8] = (jlong)eng->frameCache.size();
    env->SetLongArrayRegion(outStats, 0, 9, stats);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_cupcake_scrubengine_NativeScrubEngine_nativeStepFrame(
    JNIEnv* env, jobject, jlong handle, jint direction, jlong requestSerial, jlongArray outStats) {
    auto* eng = reinterpret_cast<NativeScrubEngine*>(handle);
    if (!eng || !eng->codec || !eng->extractor || !eng->window) return JNI_FALSE;
    // Reject work invalidated while it waited in the Kotlin worker queue.
    if (eng->latestSerial.load(std::memory_order_acquire) != requestSerial) return JNI_FALSE;
    eng->stepInFlight.store(true, std::memory_order_release);
    eng->activeStepSerial.store(requestSerial, std::memory_order_release);
    struct StepFlightGuard {
        NativeScrubEngine* engine;
        ~StepFlightGuard() {
            engine->activeStepSerial.store(-1, std::memory_order_release);
            engine->stepInFlight.store(false, std::memory_order_release);
        }
    } stepFlightGuard{eng};
    if (eng->latestSerial.load(std::memory_order_acquire) != requestSerial) return JNI_FALSE;
    int64_t t0 = nowUs();
    jlong stats[38] = {};
    stats[0] = -1;
    stats[8] = (jlong)eng->frameCache.size();
    stats[19] = -999;
    stats[20] = -999;
    eng->diagInputWaitUs = 0;
    eng->diagOutputWaitUs = 0;
    eng->diagReleaseUs = 0;
    eng->diagRenderUs = 0;
    eng->diagOutputTimeouts = 0;
    eng->diagInputBufferUs = 0;
    eng->diagSampleReadUs = 0;
    eng->diagQueueInputUs = 0;
    eng->diagExtractorAdvanceUs = 0;
    eng->diagCacheCopyUs = 0;
    eng->diagInputStatus = -999;
    eng->diagOutputStatus = -999;
    eng->diagQueuedBuffers = 0;
    eng->diagDequeuedBuffers = 0;
    eng->diagLastQueuedPtsUs = -1;
    eng->diagExtractorSamplePtsUs = -1;

    // Mode Play cepat: direction == 2 berarti maju TANPA copy FBO ke cache!
    // Playback is split into owner-thread PREPARE (4) and PRESENT (5) phases.
    // Direction 3 remains the compatibility combined path for existing callers.
    bool fastPlay = (direction == 3 || direction == 4 || direction == 5);
    const bool prepareOnly = (direction == 4);
    const bool presentOnly = (direction == 5);
    // Apply the new playback request serial BEFORE deciding whether this is a
    // resume. The PREPARE warmup (direction 4) runs before PRESENT (direction 5);
    // previously it reset lastPlayWallUs only after the resume-target check, so
    // a new session could inherit the prior session's target/first-output trace.
    if (fastPlay && eng->playbackQueueSerial != requestSerial) {
        eng->clearPlaybackReadyQueue();
        eng->playbackQueueSerial = requestSerial;
        eng->lastPlayWallUs = 0;
        eng->resumeCatchupPending = false;
    }
    if (fastPlay && eng->lastPlayWallUs <= 0 && !eng->resumeCatchupPending) {
        eng->resumeCatchupPending = true;
        const int64_t fallbackResumeTargetUs = eng->lastPtsUs +
            std::max<int64_t>(33333, eng->frameDeltaUs);
        eng->resumeCatchupTargetUs = std::max<int64_t>(
            0, (eng->needsResync || eng->resumeNeedsResync)
                ? eng->resyncTargetUs : fallbackResumeTargetUs);
        ++eng->diagResumeAttempts;
        eng->diagResumeTargetUs = eng->resumeCatchupTargetUs;
        eng->diagResumeFirstOutputPtsUs = -1;
        eng->diagResumeFirstEligiblePtsUs = -1;
        eng->diagResumeFirstPresentedLogged = false;
        eng->diagResumeStartUs = nowUs();
        eng->diagResumeFirstOutputAtUs = 0;
        eng->diagResumeDiscardedFrames = 0;
        LOGI("PLAYBACK_RESUME_BEGIN serial=%lld targetUs=%lld lastPtsUs=%lld needsResync=%d resumeNeedsResync=%d resyncTargetUs=%lld extractorPtsUs=%lld",
             (long long)requestSerial, (long long)eng->resumeCatchupTargetUs,
             (long long)eng->lastPtsUs, eng->needsResync ? 1 : 0,
             eng->resumeNeedsResync ? 1 : 0, (long long)eng->resyncTargetUs,
             (long long)AMediaExtractor_getSampleTime(eng->extractor));
    }
    // A cache hit changes the displayed frame without moving MediaCodec.
    // Flush/seek exactly once, immediately before playback queue priming.
    if (fastPlay && eng->resumeCatchupPending &&
        (eng->needsResync || eng->resumeNeedsResync)) {
        const int64_t resumeTargetUs = std::max<int64_t>(0, eng->resumeCatchupTargetUs);
        const int64_t extractorBeforeUs = AMediaExtractor_getSampleTime(eng->extractor);
        AMediaExtractor_seekTo(eng->extractor, resumeTargetUs, AMEDIAEXTRACTOR_SEEK_PREVIOUS_SYNC);
        const int64_t extractorAfterUs = AMediaExtractor_getSampleTime(eng->extractor);
        AMediaCodec_flush(eng->codec);
        LOGI("PLAYBACK_RESUME_RESYNC targetUs=%lld visiblePtsUs=%lld extractorBeforeUs=%lld extractorAfterUs=%lld reasonNeeds=%d reasonCache=%d",
             (long long)resumeTargetUs, (long long)eng->lastPtsUs,
             (long long)extractorBeforeUs, (long long)extractorAfterUs,
             eng->needsResync ? 1 : 0, eng->resumeNeedsResync ? 1 : 0);
        eng->inputEos = false;
        eng->outputEos = false;
        eng->needsResync = false;
        eng->resumeNeedsResync = false;
        LOGI("SCRUB_TO_PLAY_RESYNC targetUs=%lld visiblePtsUs=%lld",
             (long long)resumeTargetUs, (long long)eng->lastPtsUs);
    }
    int dir = fastPlay ? 1 : direction;

    if (dir < 0) {
        int64_t target = (eng->lastPtsUs > eng->frameDeltaUs) ? (eng->lastPtsUs - eng->frameDeltaUs) : 0;
        int64_t cachedPts = -1;
        if (eng->renderCachedFrame(target, true, &cachedPts)) {
            eng->lastPtsUs = cachedPts;
            eng->lastManualStepDirection = -1;
            // A reverse cache hit moves the visible frame but leaves the
            // MediaCodec/Extractor cursor untouched. Playback must resync
            // once from the frame immediately after this visible PTS.
            eng->resumeNeedsResync = true;
            eng->resyncTargetUs = std::max<int64_t>(
                0, cachedPts + std::max<int64_t>(33333, eng->frameDeltaUs));
            stats[0] = cachedPts;
            stats[1] = nowUs() - t0;
            stats[7] = 1;
            stats[8] = (jlong)eng->frameCache.size();
            stats[9] = eng->diagInputWaitUs;
            stats[10] = eng->diagOutputWaitUs;
            stats[11] = eng->diagReleaseUs;
            stats[12] = eng->diagRenderUs;
            stats[13] = eng->diagOutputTimeouts;
            stats[14] = eng->diagInputBufferUs;
            stats[15] = eng->diagSampleReadUs;
            stats[16] = eng->diagQueueInputUs;
            stats[17] = eng->diagExtractorAdvanceUs;
            stats[18] = eng->diagCacheCopyUs;
stats[19] = eng->diagInputStatus;
            stats[20] = eng->diagOutputStatus;
            stats[21] = eng->diagQueuedBuffers;
            stats[22] = eng->diagDequeuedBuffers;
            stats[23] = eng->diagLastQueuedPtsUs;
            stats[24] = eng->diagExtractorSamplePtsUs;
            stats[25] = eng->diagResumeRequests;
    stats[26] = eng->diagResumeAttempts;
    stats[27] = eng->diagResumeSuccess;
    stats[28] = eng->diagResumeFailures;
    stats[29] = eng->diagResumeTargetUs;
    stats[30] = eng->diagResumeFirstOutputPtsUs;
    stats[37] = eng->diagResumeFirstEligiblePtsUs;
    stats[33] = (jlong)eng->playbackReadyFrames.size();
    stats[34] = eng->playbackQueueUnderflows;
    stats[35] = eng->playbackPreparedFrames;
    stats[36] = eng->playbackPresentedFrames;
    env->SetLongArrayRegion(outStats, 0, 38, stats);
            return JNI_TRUE;
        }
        // Manual frame stepping uses an independent, complete GOP refill.
        // Do not reuse the scrub worker's partial-refill cursor here: its input
        // cursor can be ahead of decoded output and incorrectly reject the next
        // reverse target. A manual step must either hit cache or decode through
        // the requested PTS in this request, as the previously stable path did.
        eng->reverseRefillPending = false;
        eng->reverseRefillCursorUs = -1;
        eng->reverseRefillLastCallUs = 0;
        LOGI("STEP_REVERSE_BEGIN targetUs=%lld anchorUs=%lld cache=%zu serial=%lld",
             (long long)target, (long long)eng->lastPtsUs,
             eng->frameCache.size(), (long long)requestSerial);

        AMediaExtractor_seekTo(eng->extractor, target, AMEDIAEXTRACTOR_SEEK_PREVIOUS_SYNC);
        AMediaCodec_flush(eng->codec);
        eng->inputEos = false;
        eng->outputEos = false;
        stats[2] = 1;
        const int64_t cacheFromUs = std::max<int64_t>(
            0, target - (int64_t)(eng->maxCacheFrames - 1) * eng->frameDeltaUs);
        int64_t pts = -1;
        bool eos = false;
        bool ok = false;
        int decodedFrames = 0;
        while (decodedFrames < 180 &&
               eng->latestSerial.load(std::memory_order_acquire) == requestSerial) {
            int64_t decodedPts = -1;
            bool frameEos = false;
            const bool gotFrame = eng->decodeNextFrame(
                env, false, &decodedPts, &frameEos, false, cacheFromUs);
            eos = eos || frameEos;
            if (!gotFrame) break;
            ++decodedFrames;
            pts = decodedPts;
            if (decodedPts + eng->frameDeltaUs / 2 >= target) {
                ok = true;
                break;
            }
            if (frameEos) break;
        }
        const bool requestStillCurrent =
            eng->latestSerial.load(std::memory_order_acquire) == requestSerial;
        if (ok && requestStillCurrent) {
            int64_t renderedPts = -1;
            if (eng->renderCachedFrame(target, true, &renderedPts)) {
                pts = renderedPts;
                eng->lastPtsUs = renderedPts;
            } else {
                // The decoder's current SurfaceTexture frame is the exact
                // output that satisfied the target threshold.
                eng->renderOesToScreen(env);
                eng->lastPtsUs = pts;
            }
            eng->lastManualStepDirection = -1;
        }
        eng->reverseRefillPending = false;
        eng->reverseRefillCursorUs = -1;
        eng->reverseRefillLastCallUs = 0;
        LOGI("STEP_REVERSE_RESULT ok=%d current=%d targetUs=%lld ptsUs=%lld decoded=%d eos=%d cache=%zu queued=%d dequeued=%d inputStatus=%d outputStatus=%d",
             ok ? 1 : 0, requestStillCurrent ? 1 : 0, (long long)target,
             (long long)pts, decodedFrames, eos ? 1 : 0, eng->frameCache.size(),
             eng->diagQueuedBuffers, eng->diagDequeuedBuffers,
             eng->diagInputStatus, eng->diagOutputStatus);
        stats[0] = (ok && requestStillCurrent) ? pts : -1;
        stats[1] = nowUs() - t0;
        stats[3] = eos ? 1 : 0;
        stats[4] = decodedFrames > 0 ? decodedFrames - 1 : 0;
        stats[8] = (jlong)eng->frameCache.size();
        stats[9] = eng->diagInputWaitUs;
            stats[10] = eng->diagOutputWaitUs;
            stats[11] = eng->diagReleaseUs;
            stats[12] = eng->diagRenderUs;
            stats[13] = eng->diagOutputTimeouts;
            stats[14] = eng->diagInputBufferUs;
            stats[15] = eng->diagSampleReadUs;
            stats[16] = eng->diagQueueInputUs;
            stats[17] = eng->diagExtractorAdvanceUs;
            stats[18] = eng->diagCacheCopyUs;
stats[19] = eng->diagInputStatus;
            stats[20] = eng->diagOutputStatus;
            stats[21] = eng->diagQueuedBuffers;
            stats[22] = eng->diagDequeuedBuffers;
            stats[23] = eng->diagLastQueuedPtsUs;
            stats[24] = eng->diagExtractorSamplePtsUs;
            stats[25] = eng->diagResumeRequests;
    stats[26] = eng->diagResumeAttempts;
    stats[27] = eng->diagResumeSuccess;
    stats[28] = eng->diagResumeFailures;
    stats[29] = eng->diagResumeTargetUs;
    stats[30] = eng->diagResumeFirstOutputPtsUs;
    stats[37] = eng->diagResumeFirstEligiblePtsUs;
    env->SetLongArrayRegion(outStats, 0, 38, stats);
        return ok ? JNI_TRUE : JNI_FALSE;
    }

    // Cek EOS sebelum decode agar tidak mencatat false fail di ujung klip
    if ((!fastPlay || eng->playbackReadyFrames.empty()) &&
        (eng->outputEos || (eng->durationUs > 0 && eng->lastPtsUs >= eng->durationUs - eng->frameDeltaUs))) {
        stats[0] = eng->durationUs;
        stats[1] = nowUs() - t0;
        stats[3] = 1; // isEos = true
        stats[8] = (jlong)eng->frameCache.size();
        stats[9] = eng->diagInputWaitUs;
            stats[10] = eng->diagOutputWaitUs;
            stats[11] = eng->diagReleaseUs;
            stats[12] = eng->diagRenderUs;
            stats[13] = eng->diagOutputTimeouts;
            stats[14] = eng->diagInputBufferUs;
            stats[15] = eng->diagSampleReadUs;
            stats[16] = eng->diagQueueInputUs;
            stats[17] = eng->diagExtractorAdvanceUs;
            stats[18] = eng->diagCacheCopyUs;
stats[19] = eng->diagInputStatus;
            stats[20] = eng->diagOutputStatus;
            stats[21] = eng->diagQueuedBuffers;
            stats[22] = eng->diagDequeuedBuffers;
            stats[23] = eng->diagLastQueuedPtsUs;
            stats[24] = eng->diagExtractorSamplePtsUs;
            stats[25] = eng->diagResumeRequests;
    stats[26] = eng->diagResumeAttempts;
    stats[27] = eng->diagResumeSuccess;
    stats[28] = eng->diagResumeFailures;
    stats[29] = eng->diagResumeTargetUs;
    stats[30] = eng->diagResumeFirstOutputPtsUs;
    stats[37] = eng->diagResumeFirstEligiblePtsUs;
    env->SetLongArrayRegion(outStats, 0, 38, stats);
        return JNI_TRUE;
    }

    int64_t pts = -1;
    bool eos = false;
    bool ok = false;
    int decodedFrames = 0;
    if (fastPlay) {
        const int64_t tickUs = nowUs();
        const bool resumeCatchup = eng->resumeCatchupPending;
        const bool startingPlayback = eng->lastPlayWallUs <= 0;

        // Prime the ready queue before the first presentation. This is a one-time
        // startup fill; normal playback replenishes at most one frame per tick.
        if (startingPlayback && eng->playbackReadyFrames.empty() && !eng->outputEos &&
            eng->latestSerial.load(std::memory_order_acquire) == requestSerial) {
            int64_t nextTargetUs = resumeCatchup
                ? eng->resumeCatchupTargetUs
                : (eng->lastPtsUs >= 0
                    ? eng->lastPtsUs + std::max<int64_t>(33333, eng->frameDeltaUs)
                    : -1);
            for (int fill = 0; fill < 3 &&
                 eng->playbackReadyFrames.size() < eng->maxPlaybackReadyFrames &&
                 !eng->outputEos &&
                 eng->latestSerial.load(std::memory_order_acquire) == requestSerial; ++fill) {
                int64_t preparedPts = -1;
                bool prepareEos = false;
                const bool prepared = eng->decodeNextFrame(
                    env, true, &preparedPts, &prepareEos, false, -1, nextTargetUs, 16, 0, 25000);
                eos = eos || prepareEos;
                if (!prepared || preparedPts < 0) break;
                if (!eng->storeCurrentOesInPlaybackQueue(preparedPts)) break;
                nextTargetUs = preparedPts + std::max<int64_t>(33333, eng->frameDeltaUs);
            }
        }

        bool hadReadyFrame = false;
        if (!prepareOnly) {
            // Present only a frame fully copied into the dedicated ready queue.
            int64_t presentedPts = -1;
            hadReadyFrame = eng->presentPlaybackReadyFrame(&presentedPts);
            if (hadReadyFrame) {
                pts = presentedPts;
                eng->lastPtsUs = presentedPts;
                ++decodedFrames;
                stats[31] = nowUs() * 1000;
                stats[32] = 1;
                if (resumeCatchup) {
                    eng->resumeCatchupPending = false;
                    ++eng->diagResumeSuccess;
                }
            } else {
                ++eng->playbackQueueUnderflows;
            }
    
    
        }

        if (!presentOnly) {
        // Continuous bounded refill: keep the decoder one frame ahead without
            // tying frame consumption to the number of frames decoded in this tick.
            if (eng->playbackReadyFrames.size() < eng->maxPlaybackReadyFrames &&
                !eng->outputEos &&
                eng->latestSerial.load(std::memory_order_acquire) == requestSerial) {
                const int64_t nextTargetUs = eng->playbackReadyFrames.empty()
                    ? (eng->lastPtsUs >= 0
                        ? eng->lastPtsUs + std::max<int64_t>(33333, eng->frameDeltaUs)
                        : (resumeCatchup ? eng->resumeCatchupTargetUs : -1))
                    : eng->playbackReadyFrames.back().frame.ptsUs +
                        std::max<int64_t>(33333, eng->frameDeltaUs);
                int64_t preparedPts = -1;
                bool prepareEos = false;
                const bool prepared = eng->decodeNextFrame(
                    env, true, &preparedPts, &prepareEos, false, -1, nextTargetUs, 16, 0, 20000);
                eos = eos || prepareEos;
                if (prepared && preparedPts >= 0 &&
                    eng->latestSerial.load(std::memory_order_acquire) == requestSerial) {
                    eng->storeCurrentOesInPlaybackQueue(preparedPts);
                }
            }
    
        }

        eng->lastPlayWallUs = tickUs;
        if (prepareOnly) {
            // PREPARE succeeds when at least one frame is now ready; it never
            // presents or advances the visible playhead.
            ok = !eng->playbackReadyFrames.empty() || eos;
        } else if (!hadReadyFrame && !eos && eng->playbackReadyFrames.empty()) {
            // The Kotlin scheduler can retry shortly while the decoder remains warm.
            ok = false;
        } else {
            ok = hadReadyFrame;
        }
    } else {
        eng->lastPlayWallUs = 0;
        const bool reversingToForward = (dir > 0 && eng->lastManualStepDirection < 0);
        int64_t forwardTargetUs = -1;
        if (reversingToForward) {
            forwardTargetUs = std::max<int64_t>(0, eng->lastPtsUs + eng->frameDeltaUs);
            // A reverse cache hit does not move the MediaCodec/Extractor cursor.
            // Reposition once at the direction boundary, and discard GOP preroll
            // so the first forward step cannot flash an older keyframe.
            AMediaExtractor_seekTo(eng->extractor, forwardTargetUs, AMEDIAEXTRACTOR_SEEK_PREVIOUS_SYNC);
            AMediaCodec_flush(eng->codec);
            eng->inputEos = false;
            eng->outputEos = false;
        }
        ok = reversingToForward
            ? eng->decodeNextFrame(env, false, &pts, &eos, true, -1, forwardTargetUs, 250, 2000, 0)
            : eng->decodeNextFrame(env, false, &pts, &eos);
        decodedFrames = ok ? 1 : 0;
        if (ok) eng->lastManualStepDirection = 1;
    }
    stats[0] = pts;
    stats[1] = nowUs() - t0;
    stats[3] = eos ? 1 : 0;
    stats[4] = decodedFrames > 0 ? decodedFrames - 1 : 0;
    stats[8] = (jlong)eng->frameCache.size();
    stats[9] = eng->diagInputWaitUs;
            stats[10] = eng->diagOutputWaitUs;
            stats[11] = eng->diagReleaseUs;
            stats[12] = eng->diagRenderUs;
            stats[13] = eng->diagOutputTimeouts;
            stats[14] = eng->diagInputBufferUs;
            stats[15] = eng->diagSampleReadUs;
            stats[16] = eng->diagQueueInputUs;
            stats[17] = eng->diagExtractorAdvanceUs;
            stats[18] = eng->diagCacheCopyUs;
stats[19] = eng->diagInputStatus;
            stats[20] = eng->diagOutputStatus;
            stats[21] = eng->diagQueuedBuffers;
            stats[22] = eng->diagDequeuedBuffers;
            stats[23] = eng->diagLastQueuedPtsUs;
            stats[24] = eng->diagExtractorSamplePtsUs;
            stats[25] = eng->diagResumeRequests;
    stats[26] = eng->diagResumeAttempts;
    stats[27] = eng->diagResumeSuccess;
    stats[28] = eng->diagResumeFailures;
    stats[29] = eng->diagResumeTargetUs;
    stats[30] = eng->diagResumeFirstOutputPtsUs;
    stats[37] = eng->diagResumeFirstEligiblePtsUs;
    stats[33] = (jlong)eng->playbackReadyFrames.size();
    stats[34] = eng->playbackQueueUnderflows;
    stats[35] = eng->playbackPreparedFrames;
    stats[36] = eng->playbackPresentedFrames;
    env->SetLongArrayRegion(outStats, 0, 38, stats);
    return (ok || eos) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_cupcake_scrubengine_NativeScrubEngine_nativeGetPresentationDiagnostics(
    JNIEnv* env, jobject, jlong handle, jlongArray outStats) {
    auto* eng = reinterpret_cast<NativeScrubEngine*>(handle);
    if (!eng || !outStats || env->GetArrayLength(outStats) < 8) return;
    const uint64_t ownerId = eng->glOwnerThreadSet
        ? static_cast<uint64_t>(std::hash<std::thread::id>{}(eng->glOwnerThread)) : 0;
    jlong stats[8] = {
        eng->glOwnerThreadSet ? 1 : 0,
        static_cast<jlong>(ownerId),
        static_cast<jlong>(eng->diagGlOwnerViolations.load(std::memory_order_relaxed)),
        static_cast<jlong>(eng->diagLastReadyAgeUs),
        static_cast<jlong>(eng->diagMaxReadyAgeUs),
        static_cast<jlong>(eng->diagLastPresentDurationUs),
        static_cast<jlong>(eng->diagMaxPresentDurationUs),
        static_cast<jlong>(eng->playbackPresentedFrames)
    };
    env->SetLongArrayRegion(outStats, 0, 8, stats);
}

JNIEXPORT void JNICALL
Java_com_cupcake_scrubengine_NativeScrubEngine_nativeCloseClip(JNIEnv*, jobject, jlong handle) {
    auto* eng = reinterpret_cast<NativeScrubEngine*>(handle);
    if (eng) eng->closeClipOnly();
}

JNIEXPORT void JNICALL
Java_com_cupcake_scrubengine_NativeScrubEngine_nativeDestroy(JNIEnv* env, jobject, jlong handle) {
    auto* eng = reinterpret_cast<NativeScrubEngine*>(handle);
    if (eng) {
        eng->destroy(env);
        delete eng;
    }
}

} // extern "C"
