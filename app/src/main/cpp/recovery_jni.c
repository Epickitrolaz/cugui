#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "recovery/recovery.h"

extern void recovery_set_cancelled(int cancelled);

static jlongArray to_jlong_array(JNIEnv *env, uint64_t *keys, uint32_t count) {
    if (!keys || count == 0) {
        free(keys);
        return (*env)->NewLongArray(env, 0);
    }
    jlongArray arr = (*env)->NewLongArray(env, (jsize)count);
    if (arr != NULL) {
        jlong *buf = (jlong *)malloc((size_t)count * sizeof(jlong));
        if (buf != NULL) {
            for (uint32_t i = 0; i < count; i++) {
                buf[i] = (jlong)keys[i];
            }
            (*env)->SetLongArrayRegion(env, arr, 0, (jsize)count, buf);
            free(buf);
        }
    }
    free(keys);
    return arr;
}

JNIEXPORT void JNICALL
Java_com_cugui_app_core_recovery_NativeRecovery_setCancelled(
        JNIEnv *env, jobject thiz, jboolean cancelled) {
    (void)env;
    (void)thiz;
    recovery_set_cancelled(cancelled ? 1 : 0);
}

JNIEXPORT jlongArray JNICALL
Java_com_cugui_app_core_recovery_NativeRecovery_nativeDarkside(
        JNIEnv *env, jobject thiz, jlong uid,
        jlongArray nt1Arr, jlongArray ks1Arr, jlongArray parArr,
        jlongArray nrArr, jlongArray arArr) {
    (void)thiz;
    jsize count = (*env)->GetArrayLength(env, nt1Arr);
    if (count <= 0) {
        return (*env)->NewLongArray(env, 0);
    }

    jlong *nt1 = (*env)->GetLongArrayElements(env, nt1Arr, NULL);
    jlong *ks1 = (*env)->GetLongArrayElements(env, ks1Arr, NULL);
    jlong *par = (*env)->GetLongArrayElements(env, parArr, NULL);
    jlong *nr = (*env)->GetLongArrayElements(env, nrArr, NULL);
    jlong *ar = (*env)->GetLongArrayElements(env, arArr, NULL);

    DarksideItem *items = (DarksideItem *)calloc((size_t)count, sizeof(DarksideItem));
    if (!items || !nt1 || !ks1 || !par || !nr || !ar) {
        if (nt1) (*env)->ReleaseLongArrayElements(env, nt1Arr, nt1, JNI_ABORT);
        if (ks1) (*env)->ReleaseLongArrayElements(env, ks1Arr, ks1, JNI_ABORT);
        if (par) (*env)->ReleaseLongArrayElements(env, parArr, par, JNI_ABORT);
        if (nr) (*env)->ReleaseLongArrayElements(env, nrArr, nr, JNI_ABORT);
        if (ar) (*env)->ReleaseLongArrayElements(env, arArr, ar, JNI_ABORT);
        free(items);
        return (*env)->NewLongArray(env, 0);
    }

    for (jsize i = 0; i < count; i++) {
        items[i].nt1 = (uint32_t)nt1[i];
        items[i].ks1 = (uint64_t)ks1[i];
        items[i].par = (uint64_t)par[i];
        items[i].nr = (uint32_t)nr[i];
        items[i].ar = (uint32_t)ar[i];
    }

    (*env)->ReleaseLongArrayElements(env, nt1Arr, nt1, JNI_ABORT);
    (*env)->ReleaseLongArrayElements(env, ks1Arr, ks1, JNI_ABORT);
    (*env)->ReleaseLongArrayElements(env, parArr, par, JNI_ABORT);
    (*env)->ReleaseLongArrayElements(env, nrArr, nr, JNI_ABORT);
    (*env)->ReleaseLongArrayElements(env, arArr, ar, JNI_ABORT);

    Darkside req = {
        .uid = (uint32_t)uid,
        .items = items,
        .count = (uint32_t)count
    };
    uint32_t outCount = 0;
    uint64_t *keys = darkside(&req, &outCount);
    free(items);
    return to_jlong_array(env, keys, outCount);
}

JNIEXPORT jlongArray JNICALL
Java_com_cugui_app_core_recovery_NativeRecovery_nativeNested(
        JNIEnv *env, jobject thiz, jlong uid, jlong dist,
        jlong nt0, jlong nt0Enc, jint par0,
        jlong nt1, jlong nt1Enc, jint par1) {
    (void)thiz;
    Nested req = {
        .uid = (uint32_t)uid,
        .dist = (uint32_t)dist,
        .nt0 = (uint32_t)nt0,
        .nt0_enc = (uint32_t)nt0Enc,
        .par0 = (uint32_t)par0,
        .nt1 = (uint32_t)nt1,
        .nt1_enc = (uint32_t)nt1Enc,
        .par1 = (uint32_t)par1
    };
    uint32_t outCount = 0;
    uint64_t *keys = nested(&req, &outCount);
    return to_jlong_array(env, keys, outCount);
}

JNIEXPORT jlongArray JNICALL
Java_com_cugui_app_core_recovery_NativeRecovery_nativeStaticNested(
        JNIEnv *env, jobject thiz, jlong uid, jint keyType,
        jlong nt0, jlong nt0Enc, jlong nt1, jlong nt1Enc) {
    (void)thiz;
    StaticNested req = {
        .uid = (uint32_t)uid,
        .key_type = (uint32_t)keyType,
        .nt0 = (uint32_t)nt0,
        .nt0_enc = (uint32_t)nt0Enc,
        .nt1 = (uint32_t)nt1,
        .nt1_enc = (uint32_t)nt1Enc
    };
    uint32_t outCount = 0;
    uint64_t *keys = static_nested(&req, &outCount);
    return to_jlong_array(env, keys, outCount);
}

JNIEXPORT jlongArray JNICALL
Java_com_cugui_app_core_recovery_NativeRecovery_nativeStaticEncryptedNested(
        JNIEnv *env, jobject thiz, jlong uid, jlong nt, jlong ntEnc, jint ntParEnc) {
    (void)thiz;
    StaticEncryptedNested req = {
        .uid = (uint32_t)uid,
        .nt = (uint32_t)nt,
        .nt_enc = (uint32_t)ntEnc,
        .nt_par_enc = (uint32_t)ntParEnc
    };
    uint32_t outCount = 0;
    uint64_t *keys = static_encrypted_nested(&req, &outCount);
    return to_jlong_array(env, keys, outCount);
}

JNIEXPORT jlong JNICALL
Java_com_cugui_app_core_recovery_NativeRecovery_nativeHardnested(
        JNIEnv *env, jobject thiz, jbyteArray nonces) {
    (void)thiz;
    jsize len = (*env)->GetArrayLength(env, nonces);
    if (len <= 0) {
        return 0;
    }
    jbyte *bytes = (*env)->GetByteArrayElements(env, nonces, NULL);
    if (!bytes) {
        return 0;
    }
    char *copy = (char *)malloc((size_t)len);
    if (!copy) {
        (*env)->ReleaseByteArrayElements(env, nonces, bytes, JNI_ABORT);
        return 0;
    }
    memcpy(copy, bytes, (size_t)len);
    (*env)->ReleaseByteArrayElements(env, nonces, bytes, JNI_ABORT);

    HardNested req = {
        .nonces = copy,
        .length = (uint32_t)len
    };
    uint64_t key = hardnested(&req);
    free(copy);
    return (jlong)key;
}

JNIEXPORT jlong JNICALL
Java_com_cugui_app_core_recovery_NativeRecovery_nativeMfkey32(
        JNIEnv *env, jobject thiz, jlong uid,
        jlong nt0, jlong nt1,
        jlong nr0Enc, jlong ar0Enc,
        jlong nr1Enc, jlong ar1Enc) {
    (void)env;
    (void)thiz;
    Mfkey32 req = {
        .uid = (uint32_t)uid,
        .nt0 = (uint32_t)nt0,
        .nt1 = (uint32_t)nt1,
        .nr0_enc = (uint32_t)nr0Enc,
        .ar0_enc = (uint32_t)ar0Enc,
        .nr1_enc = (uint32_t)nr1Enc,
        .ar1_enc = (uint32_t)ar1Enc
    };
    return (jlong)mfkey32(&req);
}

JNIEXPORT jlong JNICALL
Java_com_cugui_app_core_recovery_NativeRecovery_nativeMfkey64(
        JNIEnv *env, jobject thiz, jlong uid,
        jlong nt, jlong nrEnc, jlong arEnc, jlong atEnc) {
    (void)env;
    (void)thiz;
    Mfkey64 req = {
        .uid = (uint32_t)uid,
        .nt = (uint32_t)nt,
        .nr_enc = (uint32_t)nrEnc,
        .ar_enc = (uint32_t)arEnc,
        .at_enc = (uint32_t)atEnc
    };
    return (jlong)mfkey64(&req);
}
