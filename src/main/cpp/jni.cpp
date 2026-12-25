#include "swarm.h"
#include "checkpoint.h"
#include <jni.h>

using duo::Swarm;

static duo::Bytes bytes(JNIEnv* env, jbyteArray src) {
    duo::Bytes data(env->GetArrayLength(src));
    if (!data.empty()) {
        env->GetByteArrayRegion(src, 0, data.size(), reinterpret_cast<jbyte*>(data.data()));
    }
    return data;
}

#define JNI(type, method) extern "C" JNIEXPORT type JNICALL Java_cc_duo_torrent_Native_##method

JNI(jlong, create)(JNIEnv* env, jobject, jlong length, jint stride, jbyteArray resume,
                   jlong budget, jbyteArray hash, jbyteArray ids, jint maxPeers, jboolean exchange,
                   jlong cellBudget) {
    return reinterpret_cast<jlong>(new Swarm(length, stride, bytes(env, resume), budget,
                                             bytes(env, hash), bytes(env, ids), maxPeers, exchange, cellBudget));
}

JNI(jlongArray, step)(JNIEnv* env, jobject, jlong ptr, jlong wifi, jlong cell, jbyteArray peers) {
    auto& s = *reinterpret_cast<Swarm*>(ptr);
    s.step(wifi, cell, bytes(env, peers));
    auto& a = s.lanes[0];
    auto& b = s.lanes[1];
    const jlong values[] = {
        jlong(a.bytes), jlong(b.bytes), a.connected, b.connected,
        jlong(s.picker.requested), jlong(s.picker.released), s.picker.take(),
        s.picker.exhausted(), jlong(a.attempts), jlong(b.attempts), jlong(a.pex.size() + b.pex.size()), s.cellDrained(),
        jlong(s.picker.mobileRequests()), jlong(a.handshakes), jlong(b.handshakes),
        jlong(a.timeouts), jlong(b.timeouts)
    };
    auto out = env->NewLongArray(std::size(values));
    env->SetLongArrayRegion(out, 0, std::size(values), values);
    return out;
}

JNI(jobject, buffer)(JNIEnv* env, jobject, jlong ptr, jint index) {
    auto& data = reinterpret_cast<Swarm*>(ptr)->picker.data(index);
    return env->NewDirectByteBuffer(data.data(), data.size());
}

JNI(void, finish)(JNIEnv*, jobject, jlong ptr, jint index, jboolean valid) {
    reinterpret_cast<Swarm*>(ptr)->picker.finish(index, valid);
}

JNI(void, close)(JNIEnv*, jobject, jlong ptr) {
    delete reinterpret_cast<Swarm*>(ptr);
}

JNI(jlongArray, reserve)(JNIEnv* env, jobject, jlong ptr, jint limit) {
    auto& s = *reinterpret_cast<Swarm*>(ptr);
    if (!s.web.empty() || limit <= 0 || limit > 4194304) return nullptr;
    s.web = s.picker.reserveRange(limit);
    if (s.web.empty()) return nullptr;
    jlong bounds[] = {jlong(s.picker.absolute(s.web.front())),
        jlong(s.picker.absolute(s.web.back()) + s.web.back().length - 1)};
    auto out = env->NewLongArray(2);
    env->SetLongArrayRegion(out, 0, 2, bounds);
    return out;
}

JNI(jboolean, accept)(JNIEnv* env, jobject, jlong ptr, jbyteArray block) {
    return reinterpret_cast<Swarm*>(ptr)->webBlock(bytes(env, block));
}

JNI(void, cancelRange)(JNIEnv*, jobject, jlong ptr) {
    reinterpret_cast<Swarm*>(ptr)->cancelWeb();
}

JNI(jboolean, checkpoint)(JNIEnv*, jobject, jlong ptr, jint fd, jboolean save) {
    auto& p = reinterpret_cast<Swarm*>(ptr)->picker;
    if (save) return duo::savePartial(p, fd);
    duo::readPartial(p, fd);
    return true;
}

JNI(jbyteArray, exchange)(JNIEnv* env, jobject, jlong ptr) {
    auto& s = *reinterpret_cast<Swarm*>(ptr);
    auto& queue = s.lanes[s.lanes[0].pex.empty() ? 1 : 0].pex;
    if (queue.empty()) return nullptr;
    auto& message = queue.front();
    auto out = env->NewByteArray(message.size());
    env->SetByteArrayRegion(out, 0, message.size(), reinterpret_cast<const jbyte*>(message.data()));
    queue.pop_front();
    return out;
}
