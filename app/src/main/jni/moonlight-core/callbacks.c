#include <jni.h>
#include <stdint.h>
#include <stdbool.h>

#include <pthread.h>
#include <string.h>

#include <Limelight.h>

#include <opus_multistream.h>
#include <stdlib.h>
#include "aaudio_renderer.h"
#include <android/log.h>

#include <cpu-features.h>

static OpusMSDecoder* Decoder;
static OPUS_MULTISTREAM_CONFIGURATION OpusConfig;

static JavaVM *JVM;
static pthread_key_t JniEnvKey;
static pthread_once_t JniEnvKeyInitOnce = PTHREAD_ONCE_INIT;
static jclass GlobalBridgeClass;
static jmethodID BridgeDrSetupMethod;
static jmethodID BridgeDrStartMethod;
static jmethodID BridgeDrStopMethod;
static jmethodID BridgeDrCleanupMethod;
static jmethodID BridgeDrSubmitDecodeUnitMethod;
static jmethodID BridgeArInitMethod;
static jmethodID BridgeArInitEncodedMethod;
static jmethodID BridgeArStartMethod;
static jmethodID BridgeArStopMethod;
static jmethodID BridgeArCleanupMethod;
static jmethodID BridgeArPlaySampleMethod;
static jmethodID BridgeArPlayEncodedSampleMethod;
static jmethodID BridgeClStageStartingMethod;
static jmethodID BridgeClStageCompleteMethod;
static jmethodID BridgeClStageFailedMethod;
static jmethodID BridgeClConnectionStartedMethod;
static jmethodID BridgeClConnectionTerminatedMethod;
static jmethodID BridgeClRumbleMethod;
static jmethodID BridgeClConnectionStatusUpdateMethod;
static jmethodID BridgeClSetHdrModeMethod;
static jmethodID BridgeClRumbleTriggersMethod;
static jmethodID BridgeClSetMotionEventStateMethod;
static jmethodID BridgeClSetControllerLEDMethod;
static jmethodID BridgeClSetAdaptiveTriggersMethod;
static jbyteArray DecodedFrameBuffer;
static jint DecodedFrameBufferLength;
static jmethodID BridgeDrPrepareDecodeUnitMethod;
static jmethodID BridgeDrCommitDecodeUnitMethod;

// Direct-copy submit path: Java hands us the MediaCodec input buffer it holds for the next frame and the
// picture data is memcpy'd straight into it (one copy instead of native -> byte[] -> codec buffer).
// Invariants: (1) we write only between a prepare result >= 0 and the following commit, on the same
// thread, in the same BridgeDrSubmitDecodeUnit() call; (2) Java owns position and fit, the capacity check
// here is defensive; (3) every buffer Java obtains is handed over through setVideoInputBuffer() with a
// generation that prepare echoes back, a mismatch degrades that frame to the byte[] copy; (4) Java only
// changes its buffer while this thread is inside a Java upcall, so the cached address cannot go stale.
static bool DirectCopyEnabled;
static struct {
    uint8_t* addr;
    jlong capacity;
    jint generation;
} VideoInputBuffer;
static uint32_t DirectCopiedFrames, DirectCopyFallbacks;
#define DR_PREPARE_NEED_IDR (-1)
#define DR_PREPARE_SKIP (-2)
#define DR_PREPARE_FALLBACK (-3)
static jshortArray DecodedAudioBuffer;
static jbyteArray EncodedAudioBuffer;
static jint EncodedAudioBufferLength;
static int NegotiatedEncodedFormat;
// Scratch for the native AAudio path (no JNI on the audio hot path)
static int16_t* NativeAudioScratch;

void DetachThread(void* context) {
    (*JVM)->DetachCurrentThread(JVM);
}

void JniEnvKeyInit(void) {
    // Create a TLS slot for the JNIEnv. We aren't in
    // a pthread during init, so we must wait until we
    // are to initialize this.
    pthread_key_create(&JniEnvKey, DetachThread);
}

JNIEnv* GetThreadEnv(void) {
    JNIEnv* env;

    // First check if this is already attached to the JVM
    if ((*JVM)->GetEnv(JVM, (void**)&env, JNI_VERSION_1_4) == JNI_OK) {
        return env;
    }

    // Create the TLS slot now that we're safely in a pthread
    pthread_once(&JniEnvKeyInitOnce, JniEnvKeyInit);

    // Try the TLS to see if we already have a JNIEnv
    env = pthread_getspecific(JniEnvKey);
    if (env)
        return env;

    // This is the thread's first JNI call, so attach now
    (*JVM)->AttachCurrentThread(JVM, &env, NULL);

    // Write our JNIEnv to TLS, so we detach before dying
    pthread_setspecific(JniEnvKey, env);

    return env;
}

// A Java upcall threw: detach with the exception pending, which hands it to the thread's uncaught-exception
// handler (the default one kills the process). The TLS slot is cleared first, so a thread that outlives
// the detach attaches again in GetThreadEnv() instead of reusing the stale JNIEnv, and the TLS destructor
// does not detach it a second time.
static void DetachAfterJavaException(void) {
    pthread_once(&JniEnvKeyInitOnce, JniEnvKeyInit);
    pthread_setspecific(JniEnvKey, NULL);
    (*JVM)->DetachCurrentThread(JVM);
}

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_init(JNIEnv *env, jclass clazz) {
    (*env)->GetJavaVM(env, &JVM);
    GlobalBridgeClass = (*env)->NewGlobalRef(env, (*env)->FindClass(env, "com/limelight/nvstream/jni/MoonBridge"));
    BridgeDrSetupMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeDrSetup", "(IIII)I");
    BridgeDrStartMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeDrStart", "()V");
    BridgeDrStopMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeDrStop", "()V");
    BridgeDrCleanupMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeDrCleanup", "()V");
    BridgeDrSubmitDecodeUnitMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeDrSubmitDecodeUnit", "([BIIIICJJ)I");
    BridgeDrPrepareDecodeUnitMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeDrPrepareDecodeUnit", "(IIICJJ)J");
    BridgeDrCommitDecodeUnitMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeDrCommitDecodeUnit", "([BI)I");
    BridgeArInitMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeArInit", "(III)I");
    BridgeArInitEncodedMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeArInitEncoded", "(III)I");
    BridgeArStartMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeArStart", "()V");
    BridgeArStopMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeArStop", "()V");
    BridgeArCleanupMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeArCleanup", "()V");
    BridgeArPlaySampleMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeArPlaySample", "([S)V");
    BridgeArPlayEncodedSampleMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeArPlayEncodedSample", "([BII)V");
    BridgeClStageStartingMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClStageStarting", "(I)V");
    BridgeClStageCompleteMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClStageComplete", "(I)V");
    BridgeClStageFailedMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClStageFailed", "(II)V");
    BridgeClConnectionStartedMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClConnectionStarted", "()V");
    BridgeClConnectionTerminatedMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClConnectionTerminated", "(I)V");
    BridgeClRumbleMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClRumble", "(SSS)V");
    BridgeClConnectionStatusUpdateMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClConnectionStatusUpdate", "(I)V");
    BridgeClSetHdrModeMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClSetHdrMode", "(Z[B)V");
    BridgeClRumbleTriggersMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClRumbleTriggers", "(SSS)V");
    BridgeClSetMotionEventStateMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClSetMotionEventState", "(SBS)V");
    BridgeClSetControllerLEDMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClSetControllerLED", "(SBBB)V");
    BridgeClSetAdaptiveTriggersMethod = (*env)->GetStaticMethodID(env, clazz, "bridgeClSetAdaptiveTriggers", "(SBBB[B[B)V");
}

int BridgeDrSetup(int videoFormat, int width, int height, int redrawRate, void* context, int drFlags) {
    JNIEnv* env = GetThreadEnv();
    int err;

    // Java's setup() calls setVideoDirectCopyEnabled() during this upcall, so only the buffer cache and
    // the counters are reset here
    VideoInputBuffer.addr = NULL;
    VideoInputBuffer.capacity = 0;
    VideoInputBuffer.generation = 0;
    DirectCopiedFrames = 0;
    DirectCopyFallbacks = 0;

    err = (*env)->CallStaticIntMethod(env, GlobalBridgeClass, BridgeDrSetupMethod, videoFormat, width, height, redrawRate);
    if ((*env)->ExceptionCheck(env)) {
        // This is called on a Java thread, so it's safe to return
        return -1;
    }
    else if (err != 0) {
        return err;
    }

    // Use a 32K frame buffer that will increase if needed
    DecodedFrameBuffer = (*env)->NewGlobalRef(env, (*env)->NewByteArray(env, 32768));
    DecodedFrameBufferLength = 32768;

    return 0;
}

void BridgeDrStart(void) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeDrStartMethod);
}

void BridgeDrStop(void) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeDrStopMethod);
}

void BridgeDrCleanup(void) {
    JNIEnv* env = GetThreadEnv();

    VideoInputBuffer.addr = NULL;
    VideoInputBuffer.capacity = 0;
    DirectCopyEnabled = false;
    if (DirectCopyFallbacks != 0) {
        __android_log_print(ANDROID_LOG_WARN, "moonlight-common-c", "Direct copy: %u frames, %u fell back to the byte[] copy",
                            DirectCopiedFrames, DirectCopyFallbacks);
    }

    (*env)->DeleteGlobalRef(env, DecodedFrameBuffer);

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeDrCleanupMethod);
}

JNIEXPORT jboolean JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_setVideoInputBuffer(JNIEnv *env, jclass clazz, jobject buffer, jint generation) {
    VideoInputBuffer.generation = generation;
    if (buffer == NULL) {
        VideoInputBuffer.addr = NULL;
        VideoInputBuffer.capacity = 0;
        return JNI_TRUE;
    }
    void* addr = (*env)->GetDirectBufferAddress(env, buffer);
    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    if (addr == NULL || capacity <= 0) {
        VideoInputBuffer.addr = NULL;
        VideoInputBuffer.capacity = 0;
        return JNI_FALSE;
    }
    VideoInputBuffer.addr = (uint8_t*)addr;
    VideoInputBuffer.capacity = capacity;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_setVideoDirectCopyEnabled(JNIEnv *env, jclass clazz, jboolean enabled) {
    DirectCopyEnabled = (enabled == JNI_TRUE);
}

// Grow the Java byte[] used for parameter sets and the byte[] path if this frame does not fit
static void ensureFrameBuffer(JNIEnv* env, int length) {
    if (DecodedFrameBufferLength < length) {
        (*env)->DeleteGlobalRef(env, DecodedFrameBuffer);
        DecodedFrameBuffer = (*env)->NewGlobalRef(env, (*env)->NewByteArray(env, length));
        DecodedFrameBufferLength = length;
    }
}

// Copies every picture-data entry into the Java byte[] and returns the byte count
static int coalescePicData(JNIEnv* env, PDECODE_UNIT decodeUnit) {
    int offset = 0;
    for (PLENTRY entry = decodeUnit->bufferList; entry != NULL; entry = entry->next) {
        if (entry->bufferType == BUFFER_TYPE_PICDATA) {
            (*env)->SetByteArrayRegion(env, DecodedFrameBuffer, offset, entry->length, (jbyte*)entry->data);
            offset += entry->length;
        }
    }
    return offset;
}

int BridgeDrSubmitDecodeUnit(PDECODE_UNIT decodeUnit) {
    JNIEnv* env = GetThreadEnv();
    int ret;

    ensureFrameBuffer(env, decodeUnit->fullLength);

    // Parameter sets go up separately (the H.264 SPS is parsed and rewritten in Java); the picture data
    // length is summed for the direct path
    int picLength = 0;
    for (PLENTRY entry = decodeUnit->bufferList; entry != NULL; entry = entry->next) {
        if (entry->bufferType != BUFFER_TYPE_PICDATA) {
            // Use the beginning of the buffer each time since this is a separate
            // invocation of the decoder each time.
            (*env)->SetByteArrayRegion(env, DecodedFrameBuffer, 0, entry->length, (jbyte*)entry->data);

            ret = (*env)->CallStaticIntMethod(env, GlobalBridgeClass, BridgeDrSubmitDecodeUnitMethod,
                                              DecodedFrameBuffer, entry->length, entry->bufferType,
                                              decodeUnit->frameNumber, decodeUnit->frameType, (jchar)decodeUnit->frameHostProcessingLatency,
                                              (jlong)decodeUnit->receiveTimeUs, (jlong)decodeUnit->enqueueTimeUs);
            if ((*env)->ExceptionCheck(env)) {
                // We will crash here
                DetachAfterJavaException();
                return DR_OK;
            }
            else if (ret != DR_OK) {
                return ret;
            }
        }
        else {
            picLength += entry->length;
        }
    }

    if (DirectCopyEnabled) {
        jlong prepared = (*env)->CallStaticLongMethod(env, GlobalBridgeClass, BridgeDrPrepareDecodeUnitMethod,
                                                      picLength, decodeUnit->frameNumber, decodeUnit->frameType,
                                                      (jchar)decodeUnit->frameHostProcessingLatency,
                                                      (jlong)decodeUnit->receiveTimeUs, (jlong)decodeUnit->enqueueTimeUs);
        if ((*env)->ExceptionCheck(env)) {
            // We will crash here
            DetachAfterJavaException();
            return DR_OK;
        }

        if (prepared == DR_PREPARE_SKIP) {
            return DR_OK;
        }
        else if (prepared == DR_PREPARE_NEED_IDR) {
            return DR_NEED_IDR;
        }
        else if (prepared == DR_PREPARE_FALLBACK) {
            // Not a direct buffer on this device: stay on the byte[] path from now on
            DirectCopyEnabled = false;
        }
        else {
            jint generation = (jint)(prepared >> 32);
            jlong position = prepared & 0x7FFFFFFFLL;
            if (VideoInputBuffer.addr != NULL && VideoInputBuffer.generation == generation &&
                    position + picLength <= VideoInputBuffer.capacity) {
                // The single copy: fragments are the depacketizer's packet buffers, the target is the codec's input buffer
                uint8_t* dst = VideoInputBuffer.addr + position;
                for (PLENTRY entry = decodeUnit->bufferList; entry != NULL; entry = entry->next) {
                    if (entry->bufferType == BUFFER_TYPE_PICDATA) {
                        memcpy(dst, entry->data, entry->length);
                        dst += entry->length;
                    }
                }
                DirectCopiedFrames++;
                ret = (*env)->CallStaticIntMethod(env, GlobalBridgeClass, BridgeDrCommitDecodeUnitMethod, NULL, picLength);
            }
            else {
                // Missed hand-off (not expected): this frame takes the byte[] copy through commit
                DirectCopyFallbacks++;
                int length = coalescePicData(env, decodeUnit);
                ret = (*env)->CallStaticIntMethod(env, GlobalBridgeClass, BridgeDrCommitDecodeUnitMethod, DecodedFrameBuffer, length);
            }
            if ((*env)->ExceptionCheck(env)) {
                // We will crash here
                DetachAfterJavaException();
                return DR_OK;
            }
            return ret;
        }
    }

    // byte[] path: one full-frame copy into the Java array, Java copies it again into the codec buffer
    int offset = coalescePicData(env, decodeUnit);
    ret = (*env)->CallStaticIntMethod(env, GlobalBridgeClass, BridgeDrSubmitDecodeUnitMethod,
                                       DecodedFrameBuffer, offset, BUFFER_TYPE_PICDATA,
                                       decodeUnit->frameNumber, decodeUnit->frameType, (jchar)decodeUnit->frameHostProcessingLatency,
                                       (jlong)decodeUnit->receiveTimeUs, (jlong)decodeUnit->enqueueTimeUs);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        DetachAfterJavaException();
        return DR_OK;
    }
    else {
        return ret;
    }
}

int BridgeArInit(int audioConfiguration, POPUS_MULTISTREAM_CONFIGURATION opusConfig, void* context, int flags) {
    JNIEnv* env = GetThreadEnv();
    int err;
    int negotiatedCodec = LiGetNegotiatedAudioCodec();

    if (negotiatedCodec == AUDIO_CODEC_AC3 || negotiatedCodec == AUDIO_CODEC_EAC3) {
        // Android AudioFormat.ENCODING_AC3 = 5, AudioFormat.ENCODING_E_AC3 = 6
        int androidEncoding = (negotiatedCodec == AUDIO_CODEC_EAC3) ? 6 : 5;
        err = (*env)->CallStaticIntMethod(env, GlobalBridgeClass, BridgeArInitEncodedMethod,
                                          audioConfiguration, opusConfig->sampleRate, androidEncoding);
        if ((*env)->ExceptionCheck(env)) {
            err = -1;
        }
        if (err == 0) {
            NegotiatedEncodedFormat = androidEncoding;
            EncodedAudioBufferLength = 4096;
            jbyteArray localBuffer = (*env)->NewByteArray(env, EncodedAudioBufferLength);
            EncodedAudioBuffer = (*env)->NewGlobalRef(env, localBuffer);
            (*env)->DeleteLocalRef(env, localBuffer);
        }
        return err;
    }

    NegotiatedEncodedFormat = 0;
    err = (*env)->CallStaticIntMethod(env, GlobalBridgeClass, BridgeArInitMethod, audioConfiguration, opusConfig->sampleRate, opusConfig->samplesPerFrame);
    if ((*env)->ExceptionCheck(env)) {
        // This is called on a Java thread, so it's safe to return
        err = -1;
    }
    if (err == 0) {
        memcpy(&OpusConfig, opusConfig, sizeof(*opusConfig));
        Decoder = opus_multistream_decoder_create(opusConfig->sampleRate,
                                                  opusConfig->channelCount,
                                                  opusConfig->streams,
                                                  opusConfig->coupledStreams,
                                                  opusConfig->mapping,
                                                  &err);
        if (Decoder == NULL) {
            (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeArCleanupMethod);
            return -1;
        }

        // We know ahead of time what the buffer size will be for decoded audio, so pre-allocate it
        DecodedAudioBuffer = (*env)->NewGlobalRef(env, (*env)->NewShortArray(env, opusConfig->channelCount * opusConfig->samplesPerFrame));
        NativeAudioScratch = (int16_t*)malloc(sizeof(int16_t) * opusConfig->channelCount * opusConfig->samplesPerFrame);
    }

    return err;
}

void BridgeArStart(void) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeArStartMethod);
}

void BridgeArStop(void) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeArStopMethod);
}

void BridgeArCleanup() {
    JNIEnv* env = GetThreadEnv();

    if (Decoder != NULL) {
        opus_multistream_decoder_destroy(Decoder);
        Decoder = NULL;
    }

    free(NativeAudioScratch);
    NativeAudioScratch = NULL;

    if (DecodedAudioBuffer != NULL) {
        (*env)->DeleteGlobalRef(env, DecodedAudioBuffer);
        DecodedAudioBuffer = NULL;
    }
    if (EncodedAudioBuffer != NULL) {
        (*env)->DeleteGlobalRef(env, EncodedAudioBuffer);
        EncodedAudioBuffer = NULL;
        EncodedAudioBufferLength = 0;
    }
    NegotiatedEncodedFormat = 0;

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeArCleanupMethod);
}

void BridgeArDecodeAndPlaySample(char* sampleData, int sampleLength) {
    if (NegotiatedEncodedFormat != 0) {
        if (sampleData == NULL || sampleLength <= 0) {
            // Packet loss: skip Opus PLC on compressed Dolby bitstreams
            return;
        }
        if (sampleLength > EncodedAudioBufferLength || EncodedAudioBuffer == NULL) {
            __android_log_print(ANDROID_LOG_WARN, "moonlight-core",
                                "Dropping oversized encoded audio packet (%d > %d)",
                                sampleLength, EncodedAudioBufferLength);
            return;
        }
        JNIEnv* env = GetThreadEnv();
        (*env)->SetByteArrayRegion(env, EncodedAudioBuffer, 0, sampleLength, (const jbyte*)sampleData);
        (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeArPlayEncodedSampleMethod,
                                     EncodedAudioBuffer, sampleLength, NegotiatedEncodedFormat);
        if ((*env)->ExceptionCheck(env)) {
            DetachAfterJavaException();
        }
        return;
    }

    if (AAudioRenderer_IsActive() && NativeAudioScratch != NULL) {
        // Native AAudio path: decode straight into the ring, never touch Java here
        int decodeLen = opus_multistream_decode(Decoder,
                                                (const unsigned char*)sampleData,
                                                sampleLength,
                                                NativeAudioScratch,
                                                OpusConfig.samplesPerFrame,
                                                0);
        if (decodeLen > 0) {
            // Same latency bound as the AudioTrack path
            if (LiGetPendingAudioDuration() < AAudioRenderer_GetMaxPendingMs()) {
                AAudioRenderer_Write(NativeAudioScratch, decodeLen);
            } else {
                AAudioRenderer_CountDroppedPacket();
            }
        }
        return;
    }

    JNIEnv* env = GetThreadEnv();

    jshort* decodedData = (*env)->GetPrimitiveArrayCritical(env, DecodedAudioBuffer, NULL);

    int decodeLen = opus_multistream_decode(Decoder,
                                            (const unsigned char*)sampleData,
                                            sampleLength,
                                            decodedData,
                                            OpusConfig.samplesPerFrame,
                                            0);
    if (decodeLen > 0) {
        // We must release the array elements before making further JNI calls
        (*env)->ReleasePrimitiveArrayCritical(env, DecodedAudioBuffer, decodedData, 0);

        (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeArPlaySampleMethod, DecodedAudioBuffer);
        if ((*env)->ExceptionCheck(env)) {
            // We will crash here
            DetachAfterJavaException();
        }
    }
    else {
        // We can abort here to avoid the copy back since no data was modified
        (*env)->ReleasePrimitiveArrayCritical(env, DecodedAudioBuffer, decodedData, JNI_ABORT);
    }
}

void BridgeClStageStarting(int stage) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClStageStartingMethod, stage);
}

void BridgeClStageComplete(int stage) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClStageCompleteMethod, stage);
}

void BridgeClStageFailed(int stage, int errorCode) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClStageFailedMethod, stage, errorCode);
}

void BridgeClConnectionStarted(void) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClConnectionStartedMethod);
}

void BridgeClConnectionTerminated(int errorCode) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClConnectionTerminatedMethod, errorCode);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        DetachAfterJavaException();
    }
}

void BridgeClRumble(unsigned short controllerNumber, unsigned short lowFreqMotor, unsigned short highFreqMotor) {
    JNIEnv* env = GetThreadEnv();

    // The seemingly redundant short casts are required in order to convert the unsigned short to a signed short.
    // If we leave it as an unsigned short, CheckJNI will fail when the value exceeds 32767. The cast itself is
    // fine because the Java code treats the value as unsigned even though it's stored in a signed type.
    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClRumbleMethod, controllerNumber, (short)lowFreqMotor, (short)highFreqMotor);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        DetachAfterJavaException();
    }
}

void BridgeClConnectionStatusUpdate(int connectionStatus) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClConnectionStatusUpdateMethod, connectionStatus);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        DetachAfterJavaException();
        return;
    }
}

void BridgeClSetHdrMode(bool enabled) {
    JNIEnv* env = GetThreadEnv();

    jbyteArray hdrMetadataByteArray = NULL;
    SS_HDR_METADATA hdrMetadata;

    // Check if HDR metadata was provided
    if (enabled && LiGetHdrMetadata(&hdrMetadata)) {
        hdrMetadataByteArray = (*env)->NewByteArray(env, sizeof(SS_HDR_METADATA));
        (*env)->SetByteArrayRegion(env, hdrMetadataByteArray, 0, sizeof(SS_HDR_METADATA), (jbyte*)&hdrMetadata);
    }

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClSetHdrModeMethod, enabled, hdrMetadataByteArray);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        DetachAfterJavaException();
    }
}

void BridgeClRumbleTriggers(unsigned short controllerNumber, unsigned short leftTrigger, unsigned short rightTrigger) {
    JNIEnv* env = GetThreadEnv();

    // The seemingly redundant short casts are required in order to convert the unsigned short to a signed short.
    // If we leave it as an unsigned short, CheckJNI will fail when the value exceeds 32767. The cast itself is
    // fine because the Java code treats the value as unsigned even though it's stored in a signed type.
    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClRumbleTriggersMethod, controllerNumber, (short)leftTrigger, (short)rightTrigger);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        DetachAfterJavaException();
    }
}

void BridgeClSetMotionEventState(uint16_t controllerNumber, uint8_t motionType, uint16_t reportRateHz) {
    JNIEnv* env = GetThreadEnv();

    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClSetMotionEventStateMethod, controllerNumber, motionType, reportRateHz);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        DetachAfterJavaException();
    }
}

void BridgeClSetControllerLED(uint16_t controllerNumber, uint8_t r, uint8_t g, uint8_t b) {
    JNIEnv* env = GetThreadEnv();

    // These jbyte casts are necessary to satisfy CheckJNI
    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClSetControllerLEDMethod, controllerNumber, (jbyte)r, (jbyte)g, (jbyte)b);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        DetachAfterJavaException();
    }
}

void BridgeClSetAdaptiveTriggers(uint16_t controllerNumber, uint8_t eventFlags, uint8_t typeLeft, uint8_t typeRight, uint8_t* left, uint8_t* right) {
    JNIEnv* env = GetThreadEnv();

    jbyteArray leftArray = (*env)->NewByteArray(env, DS_EFFECT_PAYLOAD_SIZE);
    jbyteArray rightArray = (*env)->NewByteArray(env, DS_EFFECT_PAYLOAD_SIZE);
    if (leftArray == NULL || rightArray == NULL) {
        (*env)->ExceptionClear(env);
        return;
    }
    (*env)->SetByteArrayRegion(env, leftArray, 0, DS_EFFECT_PAYLOAD_SIZE, (const jbyte*)left);
    (*env)->SetByteArrayRegion(env, rightArray, 0, DS_EFFECT_PAYLOAD_SIZE, (const jbyte*)right);

    // These jbyte casts are necessary to satisfy CheckJNI
    (*env)->CallStaticVoidMethod(env, GlobalBridgeClass, BridgeClSetAdaptiveTriggersMethod, controllerNumber,
                                 (jbyte)eventFlags, (jbyte)typeLeft, (jbyte)typeRight, leftArray, rightArray);
    (*env)->DeleteLocalRef(env, leftArray);
    (*env)->DeleteLocalRef(env, rightArray);
    if ((*env)->ExceptionCheck(env)) {
        // We will crash here
        DetachAfterJavaException();
    }
}

void BridgeClLogMessage(const char* format, ...) {
    va_list va;
    va_start(va, format);
    __android_log_vprint(ANDROID_LOG_INFO, "moonlight-common-c", format, va);
    va_end(va);
}

static DECODER_RENDERER_CALLBACKS BridgeVideoRendererCallbacks = {
        .setup = BridgeDrSetup,
        .start = BridgeDrStart,
        .stop = BridgeDrStop,
        .cleanup = BridgeDrCleanup,
        .submitDecodeUnit = BridgeDrSubmitDecodeUnit,
};

static AUDIO_RENDERER_CALLBACKS BridgeAudioRendererCallbacks = {
        .init = BridgeArInit,
        .start = BridgeArStart,
        .stop = BridgeArStop,
        .cleanup = BridgeArCleanup,
        .decodeAndPlaySample = BridgeArDecodeAndPlaySample,
        .capabilities = CAPABILITY_SUPPORTS_ARBITRARY_AUDIO_DURATION
};

static CONNECTION_LISTENER_CALLBACKS BridgeConnListenerCallbacks = {
        .stageStarting = BridgeClStageStarting,
        .stageComplete = BridgeClStageComplete,
        .stageFailed = BridgeClStageFailed,
        .connectionStarted = BridgeClConnectionStarted,
        .connectionTerminated = BridgeClConnectionTerminated,
        .logMessage = BridgeClLogMessage,
        .rumble = BridgeClRumble,
        .connectionStatusUpdate = BridgeClConnectionStatusUpdate,
        .setHdrMode = BridgeClSetHdrMode,
        .rumbleTriggers = BridgeClRumbleTriggers,
        .setMotionEventState = BridgeClSetMotionEventState,
        .setControllerLED = BridgeClSetControllerLED,
        .setAdaptiveTriggers = BridgeClSetAdaptiveTriggers,
};

static bool
hasFastAes() {
    if (android_getCpuCount() <= 2) {
        return false;
    }

    switch (android_getCpuFamily()) {
        case ANDROID_CPU_FAMILY_ARM:
            return !!(android_getCpuFeatures() & ANDROID_CPU_ARM_FEATURE_AES);
        case ANDROID_CPU_FAMILY_ARM64:
            return !!(android_getCpuFeatures() & ANDROID_CPU_ARM64_FEATURE_AES);
        case ANDROID_CPU_FAMILY_X86:
        case ANDROID_CPU_FAMILY_X86_64:
            return !!(android_getCpuFeatures() & ANDROID_CPU_X86_FEATURE_AES_NI);
        case ANDROID_CPU_FAMILY_MIPS:
        case ANDROID_CPU_FAMILY_MIPS64:
            return false;
        default:
            // Assume new architectures will all have crypto acceleration (RISC-V will)
            return true;
    }
}

JNIEXPORT jint JNICALL
Java_com_limelight_nvstream_jni_MoonBridge_startConnection(JNIEnv *env, jclass clazz,
                                                           jstring address, jstring appVersion, jstring gfeVersion,
                                                           jstring rtspSessionUrl, jint serverCodecModeSupport,
                                                           jint width, jint height, jint fps,
                                                           jint bitrate, jint packetSize, jint streamingRemotely,
                                                           jint audioConfiguration, jint supportedVideoFormats,
                                                           jint clientRefreshRateX100,
                                                           jbyteArray riAesKey, jbyteArray riAesIv,
                                                           jint videoCapabilities,
                                                           jint colorSpace, jint colorRange) {
    SERVER_INFORMATION serverInfo = {
            .address = (*env)->GetStringUTFChars(env, address, 0),
            .serverInfoAppVersion = (*env)->GetStringUTFChars(env, appVersion, 0),
            .serverInfoGfeVersion = gfeVersion ? (*env)->GetStringUTFChars(env, gfeVersion, 0) : NULL,
            .rtspSessionUrl = rtspSessionUrl ? (*env)->GetStringUTFChars(env, rtspSessionUrl, 0) : NULL,
            .serverCodecModeSupport = serverCodecModeSupport,
    };
    STREAM_CONFIGURATION streamConfig = {
            .width = width,
            .height = height,
            .fps = fps,
            .bitrate = bitrate,
            .packetSize = packetSize,
            .streamingRemotely = streamingRemotely,
            .audioConfiguration = audioConfiguration,
            .supportedVideoFormats = supportedVideoFormats,
            .clientRefreshRateX100 = clientRefreshRateX100,
            .encryptionFlags = ENCFLG_AUDIO,
            .colorSpace = colorSpace,
            .colorRange = colorRange
    };

    jbyte* riAesKeyBuf = (*env)->GetByteArrayElements(env, riAesKey, NULL);
    memcpy(streamConfig.remoteInputAesKey, riAesKeyBuf, sizeof(streamConfig.remoteInputAesKey));
    (*env)->ReleaseByteArrayElements(env, riAesKey, riAesKeyBuf, JNI_ABORT);

    jbyte* riAesIvBuf = (*env)->GetByteArrayElements(env, riAesIv, NULL);
    memcpy(streamConfig.remoteInputAesIv, riAesIvBuf, sizeof(streamConfig.remoteInputAesIv));
    (*env)->ReleaseByteArrayElements(env, riAesIv, riAesIvBuf, JNI_ABORT);

    BridgeVideoRendererCallbacks.capabilities = videoCapabilities;

    // Enable all encryption features if the platform has fast AES support
    if (hasFastAes()) {
        streamConfig.encryptionFlags = ENCFLG_ALL;
    }

    int ret = LiStartConnection(&serverInfo,
                                &streamConfig,
                                &BridgeConnListenerCallbacks,
                                &BridgeVideoRendererCallbacks,
                                &BridgeAudioRendererCallbacks,
                                NULL, 0,
                                NULL, 0);

    (*env)->ReleaseStringUTFChars(env, address, serverInfo.address);
    (*env)->ReleaseStringUTFChars(env, appVersion, serverInfo.serverInfoAppVersion);
    if (gfeVersion != NULL) {
        (*env)->ReleaseStringUTFChars(env, gfeVersion, serverInfo.serverInfoGfeVersion);
    }
    if (rtspSessionUrl != NULL) {
        (*env)->ReleaseStringUTFChars(env, rtspSessionUrl, serverInfo.rtspSessionUrl);
    }

    return ret;
}