#include <jni.h>

#include <exception>
#include <vector>

#include "fzengine.h"
#include "merge.h"

// params: black, white, wb[3], matrix[9], noiseS, noiseO, iso, exposure, ev, view, seed,
//         target, then taste: softness, grain, colour, contrast
extern "C" JNIEXPORT void JNICALL
Java_com_example_fzlook_Engine_render(JNIEnv* env, jobject, jobject rawBuffer, jint width, jint height,
                                      jintArray cfa, jfloatArray params, jbyteArray out) {
    auto fail = [&](const char* why) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), why);
    };
    fz::Raw raw;
    fz::Look look;
    raw.data = static_cast<const uint16_t*>(env->GetDirectBufferAddress(rawBuffer));
    raw.width = width;
    raw.height = height;
    if (!raw.data || width < 16 || height < 16 ||
        env->GetDirectBufferCapacity(rawBuffer) < jlong(width) * height * 2) return fail("bad RAW buffer");
    if (env->GetArrayLength(cfa) != 4 || env->GetArrayLength(params) != 26) return fail("bad parameters");
    if (env->GetArrayLength(out) != look.outWidth * look.outHeight * 2) return fail("bad output size");

    env->GetIntArrayRegion(cfa, 0, 4, raw.cfa);
    for (int c : raw.cfa) if (c < 0 || c > 2) return fail("bad colour filter");
    float p[26];
    env->GetFloatArrayRegion(params, 0, 26, p);
    raw.black = p[0];
    raw.white = p[1];
    for (int i = 0; i < 3; i++) raw.wb[i] = p[2 + i];
    for (int i = 0; i < 9; i++) raw.camToSrgb[i] = p[5 + i];
    raw.noiseS = p[14];
    raw.noiseO = p[15];
    look.iso = p[16];
    look.exposure = p[17];
    look.ev = p[18];
    look.view = p[19];
    look.seed = static_cast<uint32_t>(p[20]);
    look.target = p[21];
    fz::applyTaste(look, p[22], p[23], p[24], p[25]);

    jbyte* dst = env->GetByteArrayElements(out, nullptr);
    if (!dst) return;  // OutOfMemoryError is already pending
    const char* error = nullptr;
    try {
        fz::render(raw, look, reinterpret_cast<uint8_t*>(dst));
    } catch (const std::exception&) {
        error = "not enough memory to process the photo";
    }
    env->ReleaseByteArrayElements(out, dst, error ? JNI_ABORT : 0);
    if (error) fail(error);
}

// Merges frames into out (width * height samples). Returns {reference index, frames that agreed}.
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_example_fzlook_Engine_merge(JNIEnv* env, jobject, jobjectArray frames, jint width, jint height, jint stride,
                                     jfloat black, jfloat white, jfloat noiseS, jfloat noiseO, jobject out) {
    auto fail = [&](const char* why) -> jfloatArray {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), why);
        return nullptr;
    };
    fz::Burst b;
    b.width = width; b.height = height; b.stride = stride;
    b.black = black; b.white = white; b.noiseS = noiseS; b.noiseO = noiseO;
    const jsize n = env->GetArrayLength(frames);
    if (n < 1 || width < 64 || height < 64 || width % 2 || height % 2 || stride < width) return fail("bad burst");
    for (jsize i = 0; i < n; i++) {
        jobject frame = env->GetObjectArrayElement(frames, i);
        const void* data = env->GetDirectBufferAddress(frame);
        // The last row may come without padding.
        if (!data || env->GetDirectBufferCapacity(frame) < (jlong(stride) * (height - 1) + width) * 2) return fail("bad frame");
        b.frames.push_back(static_cast<const uint16_t*>(data));
        env->DeleteLocalRef(frame);
    }
    auto* dst = static_cast<uint16_t*>(env->GetDirectBufferAddress(out));
    if (!dst || env->GetDirectBufferCapacity(out) < jlong(width) * height * 2) return fail("bad output buffer");
    float result[2];
    try {
        const fz::Merged m = fz::merge(b, dst);
        result[0] = float(m.reference); result[1] = m.frames;
    } catch (const std::exception&) {
        return fail("not enough memory to merge the photos");
    }
    jfloatArray array = env->NewFloatArray(2);
    if (array) env->SetFloatArrayRegion(array, 0, 2, result);
    return array;
}

// Adds one frame of a long exposure to sum (width * height 32-bit totals).
extern "C" JNIEXPORT void JNICALL
Java_com_example_fzlook_Engine_addFrame(JNIEnv* env, jobject, jobject frame, jint width, jint height, jint stride, jobject sum) {
    const auto* f = static_cast<const uint16_t*>(env->GetDirectBufferAddress(frame));
    auto* s = static_cast<uint32_t*>(env->GetDirectBufferAddress(sum));
    if (!f || !s || width < 1 || height < 1 || stride < width ||
        env->GetDirectBufferCapacity(frame) < (jlong(stride) * (height - 1) + width) * 2 ||
        env->GetDirectBufferCapacity(sum) < jlong(width) * height * 4) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "bad long exposure buffers");
        return;
    }
    fz::addFrame(f, width, height, stride, s);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_fzlook_Engine_average(JNIEnv* env, jobject, jobject sum, jint width, jint height, jint frames, jobject out) {
    const auto* s = static_cast<const uint32_t*>(env->GetDirectBufferAddress(sum));
    auto* o = static_cast<uint16_t*>(env->GetDirectBufferAddress(out));
    if (!s || !o || frames < 1 || env->GetDirectBufferCapacity(sum) < jlong(width) * height * 4 ||
        env->GetDirectBufferCapacity(out) < jlong(width) * height * 2) {
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "bad long exposure buffers");
        return;
    }
    fz::average(s, width, height, frames, o);
}
