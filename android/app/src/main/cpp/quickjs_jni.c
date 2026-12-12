#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <time.h>

#include "quickjs.h"

#define MAX_MESSAGE_BYTES 10000000

typedef struct {
    JNIEnv *env;
    jobject bridge;
    jmethodID call;
    int64_t deadline_ms;
} Evaluation;

static int64_t monotonic_ms(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000;
}

static int interrupted(JSRuntime *runtime, void *opaque) {
    (void)runtime;
    const Evaluation *evaluation = opaque;
    return monotonic_ms() >= evaluation->deadline_ms;
}

static jbyteArray to_java(JNIEnv *env, const char *bytes, size_t size) {
    jbyteArray result = (*env)->NewByteArray(env, (jsize)size);
    if (result != NULL) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize)size, (const jbyte *)bytes);
    }
    return result;
}

static JSValue bridge_call(JSContext *context, JSValueConst self, int argc, JSValueConst *argv) {
    (void)self;
    Evaluation *evaluation = JS_GetContextOpaque(context);
    JNIEnv *env = evaluation->env;
    if (argc != 1 || !JS_IsString(argv[0]) || interrupted(NULL, evaluation)) {
        return JS_ThrowTypeError(context, "Invalid or expired host request");
    }
    size_t length;
    const char *bytes = JS_ToCStringLen(context, &length, argv[0]);
    if (bytes == NULL) return JS_EXCEPTION;
    jbyteArray input = length <= MAX_MESSAGE_BYTES ? to_java(env, bytes, length) : NULL;
    JS_FreeCString(context, bytes);
    jbyteArray response = input == NULL ? NULL :
        (*env)->CallObjectMethod(env, evaluation->bridge, evaluation->call, input);
    if (input != NULL) (*env)->DeleteLocalRef(env, input);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return JS_ThrowInternalError(context, "Plugin host request failed");
    }
    if (response == NULL) return JS_ThrowRangeError(context, "Missing or oversized host message");
    jsize size = (*env)->GetArrayLength(env, response);
    JSValue result = JS_UNDEFINED;
    if (size > MAX_MESSAGE_BYTES) {
        result = JS_ThrowRangeError(context, "Host response exceeds size limit");
    } else {
        jbyte *data = (*env)->GetByteArrayElements(env, response, NULL);
        if (data == NULL) {
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            result = JS_ThrowOutOfMemory(context);
        } else {
            result = JS_NewStringLen(context, (const char *)data, (size_t)size);
            (*env)->ReleaseByteArrayElements(env, response, data, JNI_ABORT);
        }
    }
    (*env)->DeleteLocalRef(env, response);
    return result;
}

static JSValue run_jobs(JSContext *context, JSValue promise, Evaluation *evaluation) {
    JSContext *job_context;
    while (JS_PromiseState(context, promise) == JS_PROMISE_PENDING) {
        if (interrupted(NULL, evaluation)) return JS_ThrowInternalError(context, "Plugin execution timed out");
        int status = JS_ExecutePendingJob(JS_GetRuntime(context), &job_context);
        if (status < 0) return JS_EXCEPTION;
        if (status == 0) {
            JSValue global = JS_GetGlobalObject(context);
            JSValue pump = JS_GetPropertyStr(context, global, "__codaPump");
            JSValue progress = JS_Call(context, pump, global, 0, NULL);
            JS_FreeValue(context, pump);
            JS_FreeValue(context, global);
            if (JS_IsException(progress)) return progress;
            int advanced = JS_ToBool(context, progress);
            JS_FreeValue(context, progress);
            if (!advanced) return JS_ThrowInternalError(context, "Plugin promise did not settle");
        }
    }
    JSValue result = JS_PromiseResult(context, promise);
    return JS_PromiseState(context, promise) == JS_PROMISE_REJECTED ? JS_Throw(context, result) : result;
}

JNIEXPORT jbyteArray JNICALL
Java_com_yagay_ycoda_QuickJs_evaluateNative(JNIEnv *env, jobject self, jbyteArray script,
                                         jobject bridge, jint timeout_ms) {
    (void)self;
    jbyteArray output = NULL;
    jclass bridge_type = (*env)->GetObjectClass(env, bridge);
    jmethodID call = (*env)->GetMethodID(env, bridge_type, "call", "([B)[B");
    if (call == NULL) return NULL;
    const char *failure = "QuickJS initialization failed";
    JSRuntime *runtime = JS_NewRuntime();
    if (runtime == NULL) goto fail;
    Evaluation evaluation = {env, bridge, call, monotonic_ms() + timeout_ms};
    JS_SetMemoryLimit(runtime, 64 * 1024 * 1024);
    JS_SetMaxStackSize(runtime, 512 * 1024);
    JS_SetInterruptHandler(runtime, interrupted, &evaluation);
    JSContext *context = JS_NewContext(runtime);
    if (context == NULL) {
        JS_FreeRuntime(runtime);
        goto fail;
    }
    JS_SetContextOpaque(context, &evaluation);
    JSValue global = JS_GetGlobalObject(context);
    JS_SetPropertyStr(context, global, "__codaHost", JS_NewCFunction(context, bridge_call, "__codaHost", 1));
    JS_FreeValue(context, global);

    jsize size = (*env)->GetArrayLength(env, script);
    char *source = malloc((size_t)size + 1);
    if (source != NULL) {
        (*env)->GetByteArrayRegion(env, script, 0, size, (jbyte *)source);
        source[size] = '\0';
        JSValue evaluated = JS_Eval(context, source, (size_t)size, "plugin.js", JS_EVAL_TYPE_GLOBAL);
        free(source);
        JSValue result = JS_IsException(evaluated) ? JS_EXCEPTION : run_jobs(context, evaluated, &evaluation);
        if (!JS_IsException(result) && JS_IsString(result)) {
            size_t length;
            const char *bytes = JS_ToCStringLen(context, &length, result);
            if (bytes != NULL) {
                if (length <= MAX_MESSAGE_BYTES) output = to_java(env, bytes, length);
                JS_FreeCString(context, bytes);
                failure = "Plugin result exceeds size limit";
            }
        } else {
            failure = interrupted(runtime, &evaluation) ? "Plugin execution timed out" : "Plugin execution failed";
        }
        JS_FreeValue(context, result);
        JS_FreeValue(context, evaluated);
    }
    JS_FreeContext(context);
    JS_FreeRuntime(runtime);
    if (output != NULL) return output;
fail:
    if (!(*env)->ExceptionCheck(env)) {
        jclass error = (*env)->FindClass(env, "java/lang/IllegalStateException");
        if (error != NULL) (*env)->ThrowNew(env, error, failure);
    }
    return NULL;
}
