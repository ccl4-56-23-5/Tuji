#include <jni.h>
#include <cstring>
#include <memory>
#include <new>
#include "furble/SmartPairing.h"

namespace {
using Pair = Furble::NikonSmart::SmartPairing;
using Msg = Pair::msg_t;
static_assert(sizeof(Msg) == 17);
jbyteArray frame(JNIEnv* env, const Msg* value) {
    if (!value) return nullptr;
    auto out = env->NewByteArray(sizeof(Msg));
    if (out) env->SetByteArrayRegion(out, 0, sizeof(Msg), reinterpret_cast<const jbyte*>(value));
    return out;
}
}

// One client per Bluetooth session, owned exclusively by the main looper.
extern "C" JNIEXPORT jlong JNICALL
Java_app_nefgpstrack_NikonPair_create(JNIEnv*, jclass, jlong nonce, jlong identity) {
    Pair::id_t id{};
    static_assert(sizeof(id) == sizeof(identity));
    std::memcpy(&id, &identity, sizeof(id));
    try { return reinterpret_cast<jlong>(new Pair(static_cast<uint64_t>(nonce), id)); }
    catch (...) { return 0; }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_app_nefgpstrack_NikonPair_next(JNIEnv* env, jclass, jlong handle, jbyteArray input) {
    auto* peer = reinterpret_cast<Pair*>(handle);
    if (!peer) return nullptr;
    if (!input) return frame(env, peer->getMessage());
    if (env->GetArrayLength(input) != sizeof(Msg)) return nullptr;
    Msg msg{};
    env->GetByteArrayRegion(input, 0, sizeof(Msg), reinterpret_cast<jbyte*>(&msg));
    if (env->ExceptionCheck()) return nullptr;
    const auto* out = peer->processMessage(msg);
    if (!out) return nullptr;
    // Completion is local. Do not send the library's terminal marker over GATT.
    return out->stage == 5 ? env->NewByteArray(0) : frame(env, out);
}

extern "C" JNIEXPORT void JNICALL
Java_app_nefgpstrack_NikonPair_destroy(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<Pair*>(handle);
}
