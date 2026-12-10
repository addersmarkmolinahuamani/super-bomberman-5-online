#include <jni.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <aaudio/AAudio.h>
#include <dlfcn.h>

#include <atomic>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "libretro.h"

#define LOG_TAG "SB5Engine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// Libretro core function pointers
using fn_retro_init = void (*)();
using fn_retro_deinit = void (*)();
using fn_retro_set_environment = void (*)(retro_environment_t);
using fn_retro_set_video_refresh = void (*)(retro_video_refresh_t);
using fn_retro_set_audio_sample = void (*)(retro_audio_sample_t);
using fn_retro_set_audio_sample_batch = void (*)(retro_audio_sample_batch_t);
using fn_retro_set_input_poll = void (*)(retro_input_poll_t);
using fn_retro_set_input_state = void (*)(retro_input_state_t);
using fn_retro_set_controller_port_device = void (*)(unsigned, unsigned);
using fn_retro_reset = void (*)();
using fn_retro_run = void (*)();
using fn_retro_serialize_size = size_t (*)();
using fn_retro_serialize = bool (*)(void *, size_t);
using fn_retro_unserialize = bool (*)(const void *, size_t);
using fn_retro_load_game = bool (*)(const struct retro_game_info *);
using fn_retro_unload_game = void (*)();
using fn_retro_get_system_av_info = void (*)(struct retro_system_av_info *);

struct CoreApi {
    void *handle = nullptr;
    fn_retro_init init = nullptr;
    fn_retro_deinit deinit = nullptr;
    fn_retro_set_environment set_environment = nullptr;
    fn_retro_set_video_refresh set_video_refresh = nullptr;
    fn_retro_set_audio_sample set_audio_sample = nullptr;
    fn_retro_set_audio_sample_batch set_audio_sample_batch = nullptr;
    fn_retro_set_input_poll set_input_poll = nullptr;
    fn_retro_set_input_state set_input_state = nullptr;
    fn_retro_set_controller_port_device set_controller_port_device = nullptr;
    fn_retro_reset reset = nullptr;
    fn_retro_run run = nullptr;
    fn_retro_serialize_size serialize_size = nullptr;
    fn_retro_serialize serialize = nullptr;
    fn_retro_unserialize unserialize = nullptr;
    fn_retro_load_game load_game = nullptr;
    fn_retro_unload_game unload_game = nullptr;
    fn_retro_get_system_av_info get_system_av_info = nullptr;
};

// Lock-free SPSC ring buffer for stereo int16 PCM frames
class AudioRingBuffer {
public:
    static constexpr size_t CAPACITY_FRAMES = 8192; // ~250ms at 32kHz

    void reset() {
        writePos_.store(0, std::memory_order_relaxed);
        readPos_.store(0, std::memory_order_relaxed);
    }

    void push(const int16_t *stereoFrames, size_t count) {
        size_t w = writePos_.load(std::memory_order_relaxed);
        size_t r = readPos_.load(std::memory_order_acquire);
        size_t avail = CAPACITY_FRAMES - (w - r);
        if (count > avail) {
            // Drop oldest if audio buffer overflows slightly
            count = avail;
        }
        for (size_t i = 0; i < count; ++i) {
            size_t idx = ((w + i) % CAPACITY_FRAMES) * 2;
            buf_[idx] = stereoFrames[i * 2];
            buf_[idx + 1] = stereoFrames[i * 2 + 1];
        }
        writePos_.store(w + count, std::memory_order_release);
    }

    size_t pop(int16_t *outStereo, size_t maxFrames) {
        size_t r = readPos_.load(std::memory_order_relaxed);
        size_t w = writePos_.load(std::memory_order_acquire);
        size_t avail = w - r;
        size_t toRead = avail < maxFrames ? avail : maxFrames;
        for (size_t i = 0; i < toRead; ++i) {
            size_t idx = ((r + i) % CAPACITY_FRAMES) * 2;
            outStereo[i * 2] = buf_[idx];
            outStereo[i * 2 + 1] = buf_[idx + 1];
        }
        if (toRead < maxFrames) {
            std::memset(outStereo + toRead * 2, 0, (maxFrames - toRead) * 2 * sizeof(int16_t));
        }
        readPos_.store(r + toRead, std::memory_order_release);
        return toRead;
    }

private:
    int16_t buf_[CAPACITY_FRAMES * 2]{};
    std::atomic<size_t> writePos_{0};
    std::atomic<size_t> readPos_{0};
};

CoreApi gCore;
std::mutex gEngineMutex;
std::mutex gWindowMutex;
ANativeWindow *gWindow = nullptr;
AAudioStream *gAudioStream = nullptr;
AudioRingBuffer gAudioRing;
std::atomic<bool> gAudioMuted{false};

std::string gSystemDir;
std::string gSaveDir;
std::vector<uint8_t> gRomData;
std::string gRomPath;
bool gGameLoaded = false;

enum retro_pixel_format gPixelFormat = RETRO_PIXEL_FORMAT_RGB565;
double gFps = 60.0988;
double gSampleRate = 32040.0;

// 5-player SNES Joypad bitmasks (bits 0..11 match RETRO_DEVICE_ID_JOYPAD_*)
uint16_t gInputs[5] = {0, 0, 0, 0, 0};

// During rollback fast-forward, skip rendering and audio output for instant catch-up!
bool gRenderThisFrame = true;

// Cached RGB565 frame buffer (handles up to 512x480 hi-res SNES frames)
std::vector<uint16_t> gFrameBuf;
unsigned gFrameW = 0;
unsigned gFrameH = 0;

void retroLogCb(enum retro_log_level level, const char *fmt, ...) {
    if (level < RETRO_LOG_WARN) return;
    char msg[512];
    va_list args;
    va_start(args, fmt);
    vsnprintf(msg, sizeof(msg), fmt, args);
    va_end(args);
    __android_log_print(level >= RETRO_LOG_ERROR ? ANDROID_LOG_ERROR : ANDROID_LOG_WARN, "Snes9xCore", "%s", msg);
}

bool environmentCb(unsigned cmd, void *data) {
    switch (cmd) {
        case RETRO_ENVIRONMENT_GET_CAN_DUPE: {
            if (data) *static_cast<bool *>(data) = true;
            return true;
        }
        case RETRO_ENVIRONMENT_SET_PIXEL_FORMAT: {
            if (!data) return false;
            auto fmt = *static_cast<enum retro_pixel_format *>(data);
            if (fmt == RETRO_PIXEL_FORMAT_RGB565 || fmt == RETRO_PIXEL_FORMAT_XRGB8888 || fmt == RETRO_PIXEL_FORMAT_0RGB1555) {
                gPixelFormat = fmt;
                return true;
            }
            return false;
        }
        case RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY: {
            if (data) *static_cast<const char **>(data) = gSystemDir.c_str();
            return true;
        }
        case RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY: {
            if (data) *static_cast<const char **>(data) = gSaveDir.c_str();
            return true;
        }
        case RETRO_ENVIRONMENT_GET_LOG_INTERFACE: {
            if (data) {
                static_cast<struct retro_log_callback *>(data)->log = retroLogCb;
                return true;
            }
            return false;
        }
        case RETRO_ENVIRONMENT_GET_OVERSCAN: {
            if (data) *static_cast<bool *>(data) = false;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE: {
            if (!data) return false;
            auto *var = static_cast<struct retro_variable *>(data);
            // Provide deterministic defaults for Snes9x netplay
            if (var->key && std::strcmp(var->key, "snes9x_overclock_cycles") == 0) {
                var->value = "disabled";
                return true;
            }
            if (var->key && std::strcmp(var->key, "snes9x_reduce_sprite_flicker") == 0) {
                var->value = "disabled";
                return true;
            }
            var->value = nullptr;
            return false;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE: {
            if (data) *static_cast<bool *>(data) = false;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_INPUT_BITMASKS:
            return false;
        case RETRO_ENVIRONMENT_SET_INPUT_DESCRIPTORS:
        case RETRO_ENVIRONMENT_SET_CONTROLLER_INFO:
        case RETRO_ENVIRONMENT_SET_VARIABLES:
        case RETRO_ENVIRONMENT_SET_PERFORMANCE_LEVEL:
        case RETRO_ENVIRONMENT_SET_SUPPORT_NO_GAME:
        case RETRO_ENVIRONMENT_SET_GEOMETRY:
        case RETRO_ENVIRONMENT_SET_SYSTEM_AV_INFO:
        case RETRO_ENVIRONMENT_SET_MESSAGE:
            return true;
        default:
            return false;
    }
}

void presentFrameToWindow() {
    std::lock_guard<std::mutex> lock(gWindowMutex);
    if (!gWindow || gFrameW == 0 || gFrameH == 0 || gFrameBuf.empty()) return;

    ANativeWindow_setBuffersGeometry(gWindow, static_cast<int32_t>(gFrameW), static_cast<int32_t>(gFrameH), WINDOW_FORMAT_RGB_565);

    ANativeWindow_Buffer outBuf{};
    if (ANativeWindow_lock(gWindow, &outBuf, nullptr) != 0) return;

    auto *dst = static_cast<uint16_t *>(outBuf.bits);
    const unsigned copyW = (gFrameW < static_cast<unsigned>(outBuf.width)) ? gFrameW : static_cast<unsigned>(outBuf.width);
    const unsigned copyH = (gFrameH < static_cast<unsigned>(outBuf.height)) ? gFrameH : static_cast<unsigned>(outBuf.height);

    for (unsigned y = 0; y < copyH; ++y) {
        std::memcpy(dst + y * outBuf.stride, gFrameBuf.data() + y * gFrameW, copyW * sizeof(uint16_t));
    }

    ANativeWindow_unlockAndPost(gWindow);
}

void videoRefreshCb(const void *data, unsigned width, unsigned height, size_t pitch) {
    if (!gRenderThisFrame || !data || width == 0 || height == 0) return;

    if (gFrameW != width || gFrameH != height || gFrameBuf.size() != static_cast<size_t>(width) * height) {
        gFrameW = width;
        gFrameH = height;
        gFrameBuf.resize(static_cast<size_t>(width) * height);
    }

    const auto *srcBytes = static_cast<const uint8_t *>(data);
    if (gPixelFormat == RETRO_PIXEL_FORMAT_RGB565) {
        for (unsigned y = 0; y < height; ++y) {
            std::memcpy(gFrameBuf.data() + y * width, srcBytes + y * pitch, width * sizeof(uint16_t));
        }
    } else if (gPixelFormat == RETRO_PIXEL_FORMAT_XRGB8888) {
        for (unsigned y = 0; y < height; ++y) {
            const auto *row = reinterpret_cast<const uint32_t *>(srcBytes + y * pitch);
            uint16_t *dstRow = gFrameBuf.data() + y * width;
            for (unsigned x = 0; x < width; ++x) {
                uint32_t p = row[x];
                uint16_t r = (p >> 19) & 0x1F;
                uint16_t g = (p >> 10) & 0x3F;
                uint16_t b = (p >> 3) & 0x1F;
                dstRow[x] = static_cast<uint16_t>((r << 11) | (g << 5) | b);
            }
        }
    } else {
        // 0RGB1555 -> RGB565
        for (unsigned y = 0; y < height; ++y) {
            const auto *row = reinterpret_cast<const uint16_t *>(srcBytes + y * pitch);
            uint16_t *dstRow = gFrameBuf.data() + y * width;
            for (unsigned x = 0; x < width; ++x) {
                uint16_t p = row[x];
                uint16_t r = (p >> 10) & 0x1F;
                uint16_t g = (p >> 5) & 0x1F;
                uint16_t b = p & 0x1F;
                dstRow[x] = static_cast<uint16_t>((r << 11) | (g << 6) | b);
            }
        }
    }

    presentFrameToWindow();
}

void audioSampleCb(int16_t left, int16_t right) {
    if (!gRenderThisFrame || gAudioMuted.load(std::memory_order_relaxed)) return;
    int16_t pair[2] = {left, right};
    gAudioRing.push(pair, 1);
}

size_t audioSampleBatchCb(const int16_t *data, size_t frames) {
    if (!gRenderThisFrame || gAudioMuted.load(std::memory_order_relaxed) || !data || frames == 0) {
        return frames;
    }
    gAudioRing.push(data, frames);
    return frames;
}

void inputPollCb() {
    // Inputs are supplied directly before each retro_run() call
}

int16_t inputStateCb(unsigned port, unsigned device, unsigned /*index*/, unsigned id) {
    if (port >= 5) return 0;
    if (device != RETRO_DEVICE_JOYPAD && device != RETRO_DEVICE_JOYPAD_MULTITAP) return 0;
    if (id >= 16) return 0;
    return (gInputs[port] & (1u << id)) ? 1 : 0;
}

aaudio_data_callback_result_t aaudioDataCb(
    AAudioStream * /*stream*/,
    void * /*userData*/,
    void *audioData,
    int32_t numFrames
) {
    auto *out = static_cast<int16_t *>(audioData);
    if (gAudioMuted.load(std::memory_order_relaxed)) {
        std::memset(out, 0, static_cast<size_t>(numFrames) * 2 * sizeof(int16_t));
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }
    gAudioRing.pop(out, static_cast<size_t>(numFrames));
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

void stopAudio() {
    if (gAudioStream) {
        AAudioStream_requestStop(gAudioStream);
        AAudioStream_close(gAudioStream);
        gAudioStream = nullptr;
    }
    gAudioRing.reset();
}

void startAudio(int32_t sampleRate) {
    stopAudio();
    AAudioStreamBuilder *builder = nullptr;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) return;

    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(builder, 2);
    AAudioStreamBuilder_setSampleRate(builder, sampleRate > 8000 ? sampleRate : 32040);
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setDataCallback(builder, aaudioDataCb, nullptr);

    aaudio_result_t res = AAudioStreamBuilder_openStream(builder, &gAudioStream);
    AAudioStreamBuilder_delete(builder);

    if (res == AAUDIO_OK && gAudioStream) {
        AAudioStream_requestStart(gAudioStream);
        LOGI("AAudio started at %d Hz", sampleRate);
    } else {
        LOGW("AAudio failed to open: %d", res);
        gAudioStream = nullptr;
    }
}

void unloadCoreLocked() {
    stopAudio();
    if (gGameLoaded && gCore.unload_game) {
        gCore.unload_game();
    }
    gGameLoaded = false;
    if (gCore.deinit) {
        gCore.deinit();
    }
    if (gCore.handle) {
        dlclose(gCore.handle);
    }
    gCore = CoreApi{};
    gRomData.clear();
    gFrameBuf.clear();
    gFrameW = 0;
    gFrameH = 0;
}

template <typename T>
bool loadSym(void *handle, const char *name, T &out) {
    out = reinterpret_cast<T>(dlsym(handle, name));
    if (!out) {
        LOGE("Missing libretro symbol: %s", name);
        return false;
    }
    return true;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_sb5online_app_SnesEngine_nativeInitAndLoad(
    JNIEnv *env,
    jobject /*thiz*/,
    jstring jCorePath,
    jstring jRomPath,
    jbyteArray jRomBytes,
    jstring jSaveDir
) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    unloadCoreLocked();

    const char *corePathC = env->GetStringUTFChars(jCorePath, nullptr);
    const char *romPathC = env->GetStringUTFChars(jRomPath, nullptr);
    const char *saveDirC = env->GetStringUTFChars(jSaveDir, nullptr);

    std::string corePath(corePathC);
    gRomPath = std::string(romPathC);
    gSaveDir = std::string(saveDirC);
    gSystemDir = gSaveDir;

    env->ReleaseStringUTFChars(jCorePath, corePathC);
    env->ReleaseStringUTFChars(jRomPath, romPathC);
    env->ReleaseStringUTFChars(jSaveDir, saveDirC);

    jsize romLen = env->GetArrayLength(jRomBytes);
    gRomData.resize(static_cast<size_t>(romLen));
    env->GetByteArrayRegion(jRomBytes, 0, romLen, reinterpret_cast<jbyte *>(gRomData.data()));

    void *handle = dlopen(corePath.c_str(), RTLD_NOW);
    if (!handle) {
        LOGE("dlopen failed for %s: %s", corePath.c_str(), dlerror());
        return JNI_FALSE;
    }

    gCore.handle = handle;
    bool ok =
        loadSym(handle, "retro_init", gCore.init) &&
        loadSym(handle, "retro_deinit", gCore.deinit) &&
        loadSym(handle, "retro_set_environment", gCore.set_environment) &&
        loadSym(handle, "retro_set_video_refresh", gCore.set_video_refresh) &&
        loadSym(handle, "retro_set_audio_sample", gCore.set_audio_sample) &&
        loadSym(handle, "retro_set_audio_sample_batch", gCore.set_audio_sample_batch) &&
        loadSym(handle, "retro_set_input_poll", gCore.set_input_poll) &&
        loadSym(handle, "retro_set_input_state", gCore.set_input_state) &&
        loadSym(handle, "retro_set_controller_port_device", gCore.set_controller_port_device) &&
        loadSym(handle, "retro_reset", gCore.reset) &&
        loadSym(handle, "retro_run", gCore.run) &&
        loadSym(handle, "retro_serialize_size", gCore.serialize_size) &&
        loadSym(handle, "retro_serialize", gCore.serialize) &&
        loadSym(handle, "retro_unserialize", gCore.unserialize) &&
        loadSym(handle, "retro_load_game", gCore.load_game) &&
        loadSym(handle, "retro_unload_game", gCore.unload_game) &&
        loadSym(handle, "retro_get_system_av_info", gCore.get_system_av_info);

    if (!ok) {
        unloadCoreLocked();
        return JNI_FALSE;
    }

    gCore.set_environment(environmentCb);
    gCore.set_video_refresh(videoRefreshCb);
    gCore.set_audio_sample(audioSampleCb);
    gCore.set_audio_sample_batch(audioSampleBatchCb);
    gCore.set_input_poll(inputPollCb);
    gCore.set_input_state(inputStateCb);

    gCore.init();

    struct retro_game_info info{};
    info.path = gRomPath.c_str();
    info.data = gRomData.data();
    info.size = gRomData.size();
    info.meta = nullptr;

    if (!gCore.load_game(&info)) {
        LOGE("retro_load_game failed!");
        unloadCoreLocked();
        return JNI_FALSE;
    }

    gGameLoaded = true;

    // Enable 5-player SNES Super Multitap automatically!
    // Port 0 = Player 1 (Joypad), Port 1 = Super Multitap (Players 2, 3, 4, 5)
    gCore.set_controller_port_device(0, RETRO_DEVICE_JOYPAD);
    gCore.set_controller_port_device(1, RETRO_DEVICE_JOYPAD_MULTITAP);

    struct retro_system_av_info av{};
    gCore.get_system_av_info(&av);
    if (av.timing.fps > 20.0 && av.timing.fps < 120.0) gFps = av.timing.fps;
    if (av.timing.sample_rate > 8000.0) gSampleRate = av.timing.sample_rate;

    LOGI("Snes9x loaded! FPS=%.2f SampleRate=%.0f SerializeSize=%zu", gFps, gSampleRate, gCore.serialize_size());

    // Warm up 1 silent frame so Snes9x finalizes serialize_size cleanly
    gRenderThisFrame = false;
    gCore.run();
    gRenderThisFrame = true;

    startAudio(static_cast<int32_t>(gSampleRate));
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_sb5online_app_SnesEngine_nativeSetSurface(JNIEnv *env, jobject /*thiz*/, jobject jSurface) {
    std::lock_guard<std::mutex> lock(gWindowMutex);
    if (gWindow) {
        ANativeWindow_release(gWindow);
        gWindow = nullptr;
    }
    if (jSurface) {
        gWindow = ANativeWindow_fromSurface(env, jSurface);
    }
}

JNIEXPORT void JNICALL
Java_com_sb5online_app_SnesEngine_nativeStepFrame(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jint p0,
    jint p1,
    jint p2,
    jint p3,
    jint p4,
    jboolean renderOutput
) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (!gGameLoaded || !gCore.run) return;

    gInputs[0] = static_cast<uint16_t>(p0 & 0xFFFF);
    gInputs[1] = static_cast<uint16_t>(p1 & 0xFFFF);
    gInputs[2] = static_cast<uint16_t>(p2 & 0xFFFF);
    gInputs[3] = static_cast<uint16_t>(p3 & 0xFFFF);
    gInputs[4] = static_cast<uint16_t>(p4 & 0xFFFF);
    gRenderThisFrame = (renderOutput == JNI_TRUE);

    gCore.run();
}

JNIEXPORT jbyteArray JNICALL
Java_com_sb5online_app_SnesEngine_nativeSerializeState(JNIEnv *env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (!gGameLoaded || !gCore.serialize_size || !gCore.serialize) return nullptr;

    size_t sz = gCore.serialize_size();
    if (sz == 0) return nullptr;

    std::vector<uint8_t> tmp(sz);
    if (!gCore.serialize(tmp.data(), sz)) {
        LOGW("retro_serialize failed (size=%zu)", sz);
        return nullptr;
    }

    jbyteArray arr = env->NewByteArray(static_cast<jsize>(sz));
    if (!arr) return nullptr;
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(sz), reinterpret_cast<const jbyte *>(tmp.data()));
    return arr;
}

JNIEXPORT jboolean JNICALL
Java_com_sb5online_app_SnesEngine_nativeUnserializeState(JNIEnv *env, jobject /*thiz*/, jbyteArray jState) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (!gGameLoaded || !gCore.unserialize || !jState) return JNI_FALSE;

    jsize len = env->GetArrayLength(jState);
    if (len <= 0) return JNI_FALSE;

    std::vector<uint8_t> tmp(static_cast<size_t>(len));
    env->GetByteArrayRegion(jState, 0, len, reinterpret_cast<jbyte *>(tmp.data()));

    bool ok = gCore.unserialize(tmp.data(), tmp.size());
    if (!ok) {
        LOGW("retro_unserialize failed (len=%d)", len);
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_sb5online_app_SnesEngine_nativeReset(JNIEnv * /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (gGameLoaded && gCore.reset) {
        gCore.reset();
    }
}

JNIEXPORT void JNICALL
Java_com_sb5online_app_SnesEngine_nativeSetMuted(JNIEnv * /*env*/, jobject /*thiz*/, jboolean muted) {
    gAudioMuted.store(muted == JNI_TRUE, std::memory_order_relaxed);
    if (muted == JNI_TRUE) gAudioRing.reset();
}

JNIEXPORT jdouble JNICALL
Java_com_sb5online_app_SnesEngine_nativeGetFps(JNIEnv * /*env*/, jobject /*thiz*/) {
    return gFps;
}

JNIEXPORT void JNICALL
Java_com_sb5online_app_SnesEngine_nativeShutdown(JNIEnv * /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    unloadCoreLocked();
    std::lock_guard<std::mutex> wlock(gWindowMutex);
    if (gWindow) {
        ANativeWindow_release(gWindow);
        gWindow = nullptr;
    }
}

} // extern "C"
