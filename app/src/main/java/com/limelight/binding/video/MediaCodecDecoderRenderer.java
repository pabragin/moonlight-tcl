package com.limelight.binding.video;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

import org.jcodec.codecs.h264.H264Utils;
import org.jcodec.codecs.h264.io.model.SeqParameterSet;
import org.jcodec.codecs.h264.io.model.VUIParameters;

import com.limelight.BuildConfig;
import com.limelight.LimeLog;
import com.limelight.R;
import com.limelight.nvstream.av.video.VideoDecoderRenderer;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.utils.TrafficStatsHelper;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaCodec;
import android.os.Bundle;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaCodec.BufferInfo;
import android.media.MediaCodec.CodecException;
import android.net.TrafficStats;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Range;
import android.view.Choreographer;
import android.view.Surface;

public class MediaCodecDecoderRenderer extends VideoDecoderRenderer implements Choreographer.FrameCallback {

    // Used on versions < 5.0

    private MediaCodecInfo avcDecoder;
    private MediaCodecInfo hevcDecoder;
    private MediaCodecInfo av1Decoder;

    private final ArrayList<byte[]> vpsBuffers = new ArrayList<>();
    private final ArrayList<byte[]> spsBuffers = new ArrayList<>();
    private final ArrayList<byte[]> ppsBuffers = new ArrayList<>();
    private boolean submittedCsd;
    private byte[] currentHdrMetadata;
    // Host UUID under which that host's HDR metadata is remembered between streams; null = no cache
    private String hdrMetadataCacheKey;
    // The pending decoder restart applies HDR metadata; it is not a recovery from a codec error
    private volatile boolean hdrRestartPending;
    private static final String HDR_METADATA_CACHE_PREFS = "hdr_metadata_cache";

    private int nextInputBufferIndex = -1;
    private ByteBuffer nextInputBuffer;

    // Direct-copy submit path: moonlight-common-c writes the picture data straight into nextInputBuffer
    // (see callbacks.c), one memcpy instead of native -> byte[] -> codec buffer. The byte[] path stays as
    // the automatic fallback for non-direct buffers and as a compile-time safety net.
    private static final boolean DIRECT_COPY_SUBMIT = true;
    private boolean directCopyActive;
    private int inputBufferGeneration;
    private long pendingTimestampUs;
    private int pendingCodecFlags;
    private int pendingPicLength;
    private int directCopiedFrames, arrayCopiedFrames;

    // Asynchronous MediaCodec mode: frames are released from the codec's own callback thread and free
    // input buffers arrive through onInputBufferAvailable(), so no renderer thread sits between the
    // decoder and the compositor. The synchronous dequeue path stays behind this constant.
    private static final boolean ASYNC_CODEC = true;
    private boolean asyncMode;
    private HandlerThread codecCallbackThread;
    private Handler codecCallbackHandler;
    private final java.util.concurrent.ArrayBlockingQueue<Integer> inputIndexQueue = new java.util.concurrent.ArrayBlockingQueue<>(64);
    private volatile boolean callbacksMuted;
    private int inputWaitsOver20Ms;
    private volatile int staleCallbacksDropped;
    private MediaCodec.Callback codecCallback;

    private Context context;
    private Activity activity;
    private volatile MediaCodec videoDecoder;
    private Thread rendererThread;
    private boolean needsSpsBitstreamFixup, isExynos4;
    private boolean adaptivePlayback, directSubmit, fusedIdrFrame;
    private boolean constrainedHighProfile;
    private boolean refFrameInvalidationAvc, refFrameInvalidationHevc, refFrameInvalidationAv1;
    private byte optimalSlicesPerFrame;
    private boolean refFrameInvalidationActive;
    private int initialWidth, initialHeight;
    private boolean invertResolution;
    private int videoFormat;
    private Surface renderTarget;
    private volatile boolean stopping;
    private CrashListener crashListener;
    private boolean reportedCrash;
    private int consecutiveCrashCount;
    private String glRenderer;
    private boolean foreground = true;
    private PerfOverlayListener perfListener;

    private static final int CR_MAX_TRIES = 10;
    // Frames out after a recovery or an eaten exception that mark it as over: it no longer counts towards CR_MAX_TRIES
    private static final int CR_STABLE_FRAMES_TO_RESET = 60;
    private static final int CR_RECOVERY_TYPE_NONE = 0;
    private static final int CR_RECOVERY_TYPE_FLUSH = 1;
    private static final int CR_RECOVERY_TYPE_RESTART = 2;
    private static final int CR_RECOVERY_TYPE_RESET = 3;
    private AtomicInteger codecRecoveryType = new AtomicInteger(CR_RECOVERY_TYPE_NONE);
    private final Object codecRecoveryMonitor = new Object();

    // Each thread that touches the MediaCodec object or any associated buffers must have a flag
    // here and must call doCodecRecoveryIfRequired() on a regular basis.
    private static final int CR_FLAG_INPUT_THREAD = 0x1;
    private static final int CR_FLAG_RENDER_THREAD = 0x2;
    private static final int CR_FLAG_CHOREOGRAPHER = 0x4;
    private static final int CR_FLAG_ALL = CR_FLAG_INPUT_THREAD | CR_FLAG_RENDER_THREAD | CR_FLAG_CHOREOGRAPHER;
    private int codecRecoveryThreadQuiescedFlags = 0;
    private int codecRecoveryAttempts = 0;
    // Written by the output thread, reset by recovery and the exception path; a lost increment is harmless
    private volatile int framesOutSinceTrouble = 0;

    private MediaFormat inputFormat;
    private String lowLatencyInfo;
    private MediaFormat outputFormat;
    private MediaFormat configuredFormat;

    private boolean needsBaselineSpsHack;
    private SeqParameterSet savedSps;

    private RendererException initialException;
    private long initialExceptionTimestamp;
    private static final int EXCEPTION_REPORT_DELAY_MS = 3000;

    private VideoStats activeWindowVideoStats;
    private VideoStats lastWindowVideoStats;
    private VideoStats globalVideoStats;

    private long lastTimestampUs;
    private int lastFrameNumber;
    private int refreshRate;
    private PreferenceConfiguration prefs;

    private float minDecodeTime = Float.MAX_VALUE;
    private String minDecodeTimeFullLog = "";

    private long lastNetDataNum;
    private LinkedBlockingQueue<Integer> outputBufferQueue = new LinkedBlockingQueue<>();
    private static final int OUTPUT_BUFFER_QUEUE_LIMIT = 2;
    private long lastRenderedFrameTimeNanos;
    private HandlerThread choreographerHandlerThread;

    // Actual on-screen presentation timing via MediaCodec.OnFrameRenderedListener: the time
    // between our releaseOutputBuffer() and the display showing the frame is the compositor's
    // share of the latency. Only tracked when the perf overlay or the latency test is on.
    private HandlerThread frameRenderedThread;
    private final Object presentLock = new Object();
    private final long[] releasePtsUs = new long[64];
    private final long[] releaseTimeNs = new long[64];
    private int releaseRingPos;
    private final long[] outputIndexPts = new long[256];
    private Handler choreographerHandler;

    private int numSpsIn;
    private int numPpsIn;
    private int numVpsIn;
    private int numFramesIn;
    private int numFramesOut;

    private MediaCodecInfo findAvcDecoder() {
        MediaCodecInfo decoder = MediaCodecHelper.findProbableSafeDecoder("video/avc", MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
        if (decoder == null) {
            decoder = MediaCodecHelper.findFirstDecoder("video/avc");
        }
        return decoder;
    }

    private boolean decoderCanMeetPerformancePoint(MediaCodecInfo.VideoCapabilities caps, PreferenceConfiguration prefs) {
        MediaCodecInfo.VideoCapabilities.PerformancePoint targetPerfPoint = new MediaCodecInfo.VideoCapabilities.PerformancePoint(initialWidth, initialHeight, Math.round(prefs.fps));
        List<MediaCodecInfo.VideoCapabilities.PerformancePoint> perfPoints = caps.getSupportedPerformancePoints();
        if (perfPoints != null) {
            for (MediaCodecInfo.VideoCapabilities.PerformancePoint perfPoint : perfPoints) {
                // If we find a performance point that covers our target, we're good to go
                if (perfPoint.covers(targetPerfPoint)) {
                    return true;
                }
            }

            // We had performance point data but none met the specified streaming settings
            return false;
        }

        // Fall-through to try the Android M API if there's no performance point data

        try {
            // We'll ask the decoder what it can do for us at this resolution and see if our
            // requested frame rate falls below or inside the range of achievable frame rates.
            Range<Double> fpsRange = caps.getAchievableFrameRatesFor(initialWidth, initialHeight);
            if (fpsRange != null) {
                return prefs.fps <= fpsRange.getUpper();
            }

            // Fall-through to try the Android L API if there's no performance point data
        } catch (IllegalArgumentException e) {
            // Video size not supported at any frame rate
            return false;
        }

        // As a last resort, we will use areSizeAndRateSupported() which is explicitly NOT a
        // performance metric, but it can work at least for the purpose of determining if
        // the codec is going to die when given a stream with the specified settings.
        return caps.areSizeAndRateSupported(initialWidth, initialHeight, prefs.fps);
    }

    private boolean decoderCanMeetPerformancePointWithHevcAndNotAvc(MediaCodecInfo hevcDecoderInfo, MediaCodecInfo avcDecoderInfo, PreferenceConfiguration prefs) {
        MediaCodecInfo.VideoCapabilities avcCaps = avcDecoderInfo.getCapabilitiesForType("video/avc").getVideoCapabilities();
        MediaCodecInfo.VideoCapabilities hevcCaps = hevcDecoderInfo.getCapabilitiesForType("video/hevc").getVideoCapabilities();

        return !decoderCanMeetPerformancePoint(avcCaps, prefs) && decoderCanMeetPerformancePoint(hevcCaps, prefs);
    }

    private boolean decoderCanMeetPerformancePointWithAv1AndNotHevc(MediaCodecInfo av1DecoderInfo, MediaCodecInfo hevcDecoderInfo, PreferenceConfiguration prefs) {
        MediaCodecInfo.VideoCapabilities av1Caps = av1DecoderInfo.getCapabilitiesForType("video/av01").getVideoCapabilities();
        MediaCodecInfo.VideoCapabilities hevcCaps = hevcDecoderInfo.getCapabilitiesForType("video/hevc").getVideoCapabilities();

        return !decoderCanMeetPerformancePoint(hevcCaps, prefs) && decoderCanMeetPerformancePoint(av1Caps, prefs);
    }

    private boolean decoderCanMeetPerformancePointWithAv1AndNotAvc(MediaCodecInfo av1DecoderInfo, MediaCodecInfo avcDecoderInfo, PreferenceConfiguration prefs) {
        MediaCodecInfo.VideoCapabilities avcCaps = avcDecoderInfo.getCapabilitiesForType("video/avc").getVideoCapabilities();
        MediaCodecInfo.VideoCapabilities av1Caps = av1DecoderInfo.getCapabilitiesForType("video/av01").getVideoCapabilities();

        return !decoderCanMeetPerformancePoint(avcCaps, prefs) && decoderCanMeetPerformancePoint(av1Caps, prefs);
    }

    private MediaCodecInfo findHevcDecoder(PreferenceConfiguration prefs, boolean meteredNetwork, boolean requestedHdr) {
        // Don't return anything if H.264 is forced
        if (prefs.videoFormat == PreferenceConfiguration.FormatOption.FORCE_H264) {
            return null;
        }

        // We don't try the first HEVC decoder. We'd rather fall back to hardware accelerated AVC instead
        //
        // We need HEVC Main profile, so we could pass that constant to findProbableSafeDecoder, however
        // some decoders (at least Qualcomm's Snapdragon 805) don't properly report support
        // for even required levels of HEVC.
        MediaCodecInfo hevcDecoderInfo = MediaCodecHelper.findProbableSafeDecoder("video/hevc", -1);
        if (hevcDecoderInfo != null) {
            if (!MediaCodecHelper.decoderIsWhitelistedForHevc(hevcDecoderInfo)) {
                LimeLog.info("Found HEVC decoder, but it's not whitelisted - "+hevcDecoderInfo.getName());

                // Force HEVC enabled if the user asked for it
                if (prefs.videoFormat == PreferenceConfiguration.FormatOption.FORCE_HEVC) {
                    LimeLog.info("Forcing HEVC enabled despite non-whitelisted decoder");
                }
                // HDR implies HEVC forced on, since HEVCMain10HDR10 is required for HDR.
                else if (requestedHdr) {
                    LimeLog.info("Forcing HEVC enabled for HDR streaming");
                }
                // > 4K streaming also requires HEVC, so force it on there too.
                else if (initialWidth > 4096 || initialHeight > 4096) {
                    LimeLog.info("Forcing HEVC enabled for over 4K streaming");
                }
                // Use HEVC if the H.264 decoder is unable to meet the performance point
                else if (avcDecoder != null && decoderCanMeetPerformancePointWithHevcAndNotAvc(hevcDecoderInfo, avcDecoder, prefs)) {
                    LimeLog.info("Using non-whitelisted HEVC decoder to meet performance point");
                }
                else {
                    return null;
                }
            }
        }

        return hevcDecoderInfo;
    }

    private MediaCodecInfo findAv1Decoder(PreferenceConfiguration prefs) {
        // For now, don't use AV1 unless explicitly requested
        if (prefs.videoFormat != PreferenceConfiguration.FormatOption.FORCE_AV1) {
            return null;
        }

        MediaCodecInfo decoderInfo = MediaCodecHelper.findProbableSafeDecoder("video/av01", -1);
        if (decoderInfo != null) {
            if (!MediaCodecHelper.isDecoderWhitelistedForAv1(decoderInfo)) {
                LimeLog.info("Found AV1 decoder, but it's not whitelisted - "+decoderInfo.getName());

                // Force HEVC enabled if the user asked for it
                if (prefs.videoFormat == PreferenceConfiguration.FormatOption.FORCE_AV1) {
                    LimeLog.info("Forcing AV1 enabled despite non-whitelisted decoder");
                }
                // Use AV1 if the HEVC decoder is unable to meet the performance point
                else if (hevcDecoder != null && decoderCanMeetPerformancePointWithAv1AndNotHevc(decoderInfo, hevcDecoder, prefs)) {
                    LimeLog.info("Using non-whitelisted AV1 decoder to meet performance point");
                }
                // Use AV1 if the H.264 decoder is unable to meet the performance point and we have no HEVC decoder
                else if (hevcDecoder == null && decoderCanMeetPerformancePointWithAv1AndNotAvc(decoderInfo, avcDecoder, prefs)) {
                    LimeLog.info("Using non-whitelisted AV1 decoder to meet performance point");
                }
                else {
                    return null;
                }
            }
        }

        return decoderInfo;
    }

    public void setRenderTarget(Surface renderTarget) {
        this.renderTarget = renderTarget;
    }

    public MediaCodecDecoderRenderer(Activity activity, PreferenceConfiguration prefs,
                                     CrashListener crashListener, int consecutiveCrashCount,
                                     boolean meteredData, boolean requestedHdr, boolean invertResolution,
                                     String glRenderer, PerfOverlayListener perfListener) {
        //dumpDecoders();

        this.context = activity;
        this.activity = activity;
        this.prefs = prefs;
        this.crashListener = crashListener;
        this.consecutiveCrashCount = consecutiveCrashCount;
        this.glRenderer = glRenderer;
        this.perfListener = perfListener;
        this.invertResolution = invertResolution;

        this.activeWindowVideoStats = new VideoStats();
        this.lastWindowVideoStats = new VideoStats();
        this.globalVideoStats = new VideoStats();

        avcDecoder = findAvcDecoder();
        if (avcDecoder != null) {
            LimeLog.info("Selected AVC decoder: "+avcDecoder.getName());
        }
        else {
            LimeLog.warning("No AVC decoder found");
        }

        hevcDecoder = findHevcDecoder(prefs, meteredData, requestedHdr);
        if (hevcDecoder != null) {
            LimeLog.info("Selected HEVC decoder: "+hevcDecoder.getName());
        }
        else {
            LimeLog.info("No HEVC decoder found");
        }

        av1Decoder = findAv1Decoder(prefs);
        if (av1Decoder != null) {
            LimeLog.info("Selected AV1 decoder: "+av1Decoder.getName());
        }
        else {
            LimeLog.info("No AV1 decoder found");
        }

        // Set attributes that are queried in getCapabilities(). This must be done here
        // because getCapabilities() may be called before setup() in current versions of the common
        // library. The limitation of this is that we don't know whether we're using HEVC or AVC.
        int avcOptimalSlicesPerFrame = 0;
        int hevcOptimalSlicesPerFrame = 0;
        if (avcDecoder != null) {
            directSubmit = MediaCodecHelper.decoderCanDirectSubmit(avcDecoder.getName());
            refFrameInvalidationAvc = MediaCodecHelper.decoderSupportsRefFrameInvalidationAvc(avcDecoder.getName(), initialHeight);
            avcOptimalSlicesPerFrame = MediaCodecHelper.getDecoderOptimalSlicesPerFrame(avcDecoder.getName());

            if (directSubmit) {
                LimeLog.info("Decoder "+avcDecoder.getName()+" will use direct submit");
            }
            if (refFrameInvalidationAvc) {
                LimeLog.info("Decoder "+avcDecoder.getName()+" will use reference frame invalidation for AVC");
            }
            LimeLog.info("Decoder "+avcDecoder.getName()+" wants "+avcOptimalSlicesPerFrame+" slices per frame");
        }

        if (hevcDecoder != null) {
            refFrameInvalidationHevc = MediaCodecHelper.decoderSupportsRefFrameInvalidationHevc(hevcDecoder);
            hevcOptimalSlicesPerFrame = MediaCodecHelper.getDecoderOptimalSlicesPerFrame(hevcDecoder.getName());

            if (refFrameInvalidationHevc) {
                LimeLog.info("Decoder "+hevcDecoder.getName()+" will use reference frame invalidation for HEVC");
            }

            LimeLog.info("Decoder "+hevcDecoder.getName()+" wants "+hevcOptimalSlicesPerFrame+" slices per frame");
        }

        if (av1Decoder != null) {
            refFrameInvalidationAv1 = MediaCodecHelper.decoderSupportsRefFrameInvalidationAv1(av1Decoder);

            if (refFrameInvalidationAv1) {
                LimeLog.info("Decoder "+av1Decoder.getName()+" will use reference frame invalidation for AV1");
            }
        }

        // Use the larger of the two slices per frame preferences
        optimalSlicesPerFrame = (byte)Math.max(avcOptimalSlicesPerFrame, hevcOptimalSlicesPerFrame);
        LimeLog.info("Requesting "+optimalSlicesPerFrame+" slices per frame");

        if (consecutiveCrashCount % 2 == 1) {
            refFrameInvalidationAvc = refFrameInvalidationHevc = false;
            LimeLog.warning("Disabling RFI due to previous crash");
        }
    }

    public boolean isHevcSupported() {
        return hevcDecoder != null;
    }

    public boolean isAvcSupported() {
        return avcDecoder != null;
    }

    public boolean isHevcMain10Hdr10Supported() {
        if (hevcDecoder == null) {
            return false;
        }

        for (MediaCodecInfo.CodecProfileLevel profileLevel : hevcDecoder.getCapabilitiesForType("video/hevc").profileLevels) {
            if (profileLevel.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10) {
                LimeLog.info("HEVC decoder "+hevcDecoder.getName()+" supports HEVC Main10 HDR10");
                return true;
            }
        }

        return false;
    }

    public boolean isAv1Supported() {
        return av1Decoder != null;
    }

    public boolean isAv1Main10Supported() {
        if (av1Decoder == null) {
            return false;
        }

        for (MediaCodecInfo.CodecProfileLevel profileLevel : av1Decoder.getCapabilitiesForType("video/av01").profileLevels) {
            if (profileLevel.profile == MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10) {
                LimeLog.info("AV1 decoder "+av1Decoder.getName()+" supports AV1 Main 10 HDR10");
                return true;
            }
        }

        return false;
    }

    public int getPreferredColorSpace() {
        // Default to Rec 709 which is probably better supported on modern devices.
        //
        // We are sticking to Rec 601 on older devices unless the device has an HEVC decoder
        // to avoid possible regressions (and they are < 5% of installed devices). If we have
        // an HEVC decoder, we will use Rec 709 (even for H.264) since we can't choose a
        // colorspace by codec (and it's probably safe to say a SoC with HEVC decoding is
        // plenty modern enough to handle H.264 VUI colorspace info).
        return MoonBridge.COLORSPACE_REC_709;
    }

    public int getPreferredColorRange() {
        if (prefs.fullRange) {
            return MoonBridge.COLOR_RANGE_FULL;
        }
        else {
            return MoonBridge.COLOR_RANGE_LIMITED;
        }
    }

    public void notifyVideoForeground() {
        foreground = true;
    }

    public void notifyVideoBackground() {
        foreground = false;
    }

    public int getActiveVideoFormat() {
        return this.videoFormat;
    }

    private MediaFormat createBaseMediaFormat(String mimeType) {
        MediaFormat videoFormat = MediaFormat.createVideoFormat(mimeType, initialWidth, initialHeight);

        // Avoid setting KEY_FRAME_RATE on Lollipop and earlier to reduce compatibility risk
        videoFormat.setInteger(MediaFormat.KEY_FRAME_RATE, refreshRate);

        // Populate keys for adaptive playback
        if (adaptivePlayback) {
            videoFormat.setInteger(MediaFormat.KEY_MAX_WIDTH, initialWidth);
            videoFormat.setInteger(MediaFormat.KEY_MAX_HEIGHT, initialHeight);
        }

        // Android 7.0 adds color options to the MediaFormat
        videoFormat.setInteger(MediaFormat.KEY_COLOR_RANGE,
                getPreferredColorRange() == MoonBridge.COLOR_RANGE_FULL ?
                        MediaFormat.COLOR_RANGE_FULL : MediaFormat.COLOR_RANGE_LIMITED);

        // If the stream is HDR-capable, the decoder will detect transitions in color standards
        // rather than us hardcoding them into the MediaFormat.
        if ((getActiveVideoFormat() & MoonBridge.VIDEO_FORMAT_MASK_10BIT) == 0) {
            // Set color format keys when not in HDR mode, since we know they won't change
            videoFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            switch (getPreferredColorSpace()) {
                case MoonBridge.COLORSPACE_REC_601:
                    videoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC);
                    break;
                case MoonBridge.COLORSPACE_REC_709:
                    videoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
                    break;
                case MoonBridge.COLORSPACE_REC_2020:
                    videoFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
                    break;
            }
        }

        return videoFormat;
    }

    private void configureAndStartDecoder(MediaFormat format) {
        // Set HDR metadata if present
        if (currentHdrMetadata != null) {
            ByteBuffer hdrStaticInfo = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer hdrMetadata = ByteBuffer.wrap(currentHdrMetadata).order(ByteOrder.LITTLE_ENDIAN);

            // Create a HDMI Dynamic Range and Mastering InfoFrame as defined by CTA-861.3
            hdrStaticInfo.put((byte) 0); // Metadata type
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // RX
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // RY
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // GX
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // GY
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // BX
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // BY
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // White X
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // White Y
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // Max mastering luminance
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // Min mastering luminance
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // Max content luminance
            hdrStaticInfo.putShort(hdrMetadata.getShort()); // Max frame average luminance

            hdrStaticInfo.rewind();
            format.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, hdrStaticInfo);
        }
        else {
            format.removeKey(MediaFormat.KEY_HDR_STATIC_INFO);
        }

        // MediaTek's Codec2 decoders default to a 4 MB input buffer; at 100-150 Mbps 4K HDR a single IDR
        // frame can exceed that, which used to end the stream with "Decode unit length ... too large".
        // Size the input buffers from the bitrate: half a second of stream, at least 8 MB, at most 32 MB.
        int maxInputSize = (int)Math.min(32L << 20, Math.max(8L << 20, ((long)prefs.bitrate * 1000L / 8L) / 2L));
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize);

        LimeLog.info("Configuring with format: "+format);

        if (asyncMode) {
            // The framework drops the callback whenever the codec returns to the Initialized state
            // (stop(), reset(), a fresh instance), so it is set here, right before every configure()
            ensureCodecCallbackThread();
            videoDecoder.setCallback(codecCallback, codecCallbackHandler);
        }

        videoDecoder.configure(format, renderTarget, null, 0);

        try {
            MediaCodecInfo __info = videoDecoder.getCodecInfo();
            String __name = (__info != null) ? __info.getName() : "<unknown>";
            LimeLog.info("Decoder name: " + __name);
        } catch (Throwable t) {
            LimeLog.info("Decoder name: <unavailable>");
        }


        configuredFormat = format;

        // After reconfiguration, we must resubmit CSD buffers
        submittedCsd = false;
        vpsBuffers.clear();
        spsBuffers.clear();
        ppsBuffers.clear();

        // This will contain the actual accepted input format attributes
        inputFormat = videoDecoder.getInputFormat();
        LimeLog.info("Input format: "+inputFormat);

        try {
            lowLatencyInfo = MediaCodecHelper.describeLowLatencyOptions(videoDecoder.getCodecInfo(),
                    format.getString(MediaFormat.KEY_MIME), format, inputFormat);
            LimeLog.info("Low latency options kept by decoder: " + lowLatencyInfo);
        } catch (Throwable t) {
            lowLatencyInfo = null;
        }

        // Once per decoder: what vendor parameters it really exposes (the only proof that a vendor.* key is not ignored)
        try {
            String decoderName = videoDecoder.getName();
            if (vendorParamsLogged.add(decoderName)) {
                java.util.List<String> params = videoDecoder.getSupportedVendorParameters();
                LimeLog.info("Decoder " + decoderName + " exposes " + params.size() + " vendor parameters");
                for (String p : params) {
                    MediaCodec.ParameterDescriptor d = videoDecoder.getParameterDescriptor(p);
                    LimeLog.info("Vendor param: " + p + " type=" + (d != null ? d.getType() : -1));
                }
            }
        } catch (Throwable t) {
            LimeLog.info("Vendor parameter query failed: " + t);
        }

        videoDecoder.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);

        startPresentTracking();

        if (asyncMode) {
            // Stale callbacks already queued for the previous codec state precede this marker and are
            // dropped; everything the restarted codec delivers after it is accepted
            armCallbackUnmute();
        }
        // Start the decoder
        videoDecoder.start();

// Diagnostics: dump negotiated input/output formats and check vendor keys acceptance
        try {
            MediaFormat __inF = videoDecoder.getInputFormat();
            MediaFormat __outF = videoDecoder.getOutputFormat();
            LimeLog.info("Decoder input format: " + (__inF != null ? __inF.toString() : "<null>"));
            LimeLog.info("Decoder output format: " + (__outF != null ? __outF.toString() : "<null>"));
        } catch (Throwable t) {
            LimeLog.info("Decoder formats unavailable after start");
        }
    }

    private boolean tryConfigureDecoder(MediaCodecInfo selectedDecoderInfo, MediaFormat format, boolean throwOnCodecError) {
        boolean configured = false;
        try {
            videoDecoder = MediaCodec.createByCodecName(selectedDecoderInfo.getName());
            configureAndStartDecoder(format);
            LimeLog.info("Using codec " + selectedDecoderInfo.getName() + " for hardware decoding " + format.getString(MediaFormat.KEY_MIME));
            configured = true;
        } catch (IllegalArgumentException e) {
            e.printStackTrace();
            if (throwOnCodecError) {
                throw e;
            }
        } catch (IllegalStateException e) {
            e.printStackTrace();
            if (throwOnCodecError) {
                throw e;
            }
        } catch (IOException e) {
            e.printStackTrace();
            if (throwOnCodecError) {
                throw new RuntimeException(e);
            }
        } finally {
            if (!configured && videoDecoder != null) {
                videoDecoder.release();
                videoDecoder = null;
            }
        }
        return configured;
    }

    public int initializeDecoder(boolean throwOnCodecError) {
        String mimeType;
        MediaCodecInfo selectedDecoderInfo;

        if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H264) != 0) {
            mimeType = "video/avc";
            selectedDecoderInfo = avcDecoder;

            if (avcDecoder == null) {
                LimeLog.severe("No available AVC decoder!");
                return -1;
            }

            if (initialWidth > 4096 || initialHeight > 4096) {
                LimeLog.severe("> 4K streaming only supported on HEVC");
                return -1;
            }

            // These fixups only apply to H264 decoders
            needsSpsBitstreamFixup = MediaCodecHelper.decoderNeedsSpsBitstreamRestrictions(selectedDecoderInfo.getName());
            needsBaselineSpsHack = MediaCodecHelper.decoderNeedsBaselineSpsHack(selectedDecoderInfo.getName());
            constrainedHighProfile = MediaCodecHelper.decoderNeedsConstrainedHighProfile(selectedDecoderInfo.getName());
            isExynos4 = MediaCodecHelper.isExynos4Device();
            if (needsSpsBitstreamFixup) {
                LimeLog.info("Decoder "+selectedDecoderInfo.getName()+" needs SPS bitstream restrictions fixup");
            }
            if (needsBaselineSpsHack) {
                LimeLog.info("Decoder "+selectedDecoderInfo.getName()+" needs baseline SPS hack");
            }
            if (constrainedHighProfile) {
                LimeLog.info("Decoder "+selectedDecoderInfo.getName()+" needs constrained high profile");
            }
            if (isExynos4) {
                LimeLog.info("Decoder "+selectedDecoderInfo.getName()+" is on Exynos 4");
            }

            refFrameInvalidationActive = refFrameInvalidationAvc;
        }
        else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H265) != 0) {
            mimeType = "video/hevc";
            selectedDecoderInfo = hevcDecoder;

            if (hevcDecoder == null) {
                LimeLog.severe("No available HEVC decoder!");
                return -2;
            }

            refFrameInvalidationActive = refFrameInvalidationHevc;
        }
        else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_AV1) != 0) {
            mimeType = "video/av01";
            selectedDecoderInfo = av1Decoder;

            if (av1Decoder == null) {
                LimeLog.severe("No available AV1 decoder!");
                return -2;
            }

            refFrameInvalidationActive = refFrameInvalidationAv1;
        }
        else {
            // Unknown format
            LimeLog.severe("Unknown format");
            return -3;
        }
        adaptivePlayback = MediaCodecHelper.decoderSupportsAdaptivePlayback(selectedDecoderInfo, mimeType);
        fusedIdrFrame = MediaCodecHelper.decoderSupportsFusedIdrFrame(selectedDecoderInfo, mimeType);

        for (int tryNumber = 0;; tryNumber++) {
            LimeLog.info("Decoder configuration try: "+tryNumber);

            MediaFormat mediaFormat = createBaseMediaFormat(mimeType);
            // This will try low latency options until we find one that works (or we give up).
            boolean newFormat = MediaCodecHelper.setDecoderLowLatencyOptions(mediaFormat, selectedDecoderInfo, tryNumber);
            //todo 色彩格式
//            MediaCodecInfo.CodecCapabilities codecCapabilities = selectedDecoderInfo.getCapabilitiesForType(mimeType);
//            int[] colorFormats=codecCapabilities.colorFormats;
//            for (int colorFormat : colorFormats) {
//                LimeLog.info("Decoder configuration colorFormats: "+colorFormat);
//            }
            // Throw the underlying codec exception on the last attempt if the caller requested it
            if (tryConfigureDecoder(selectedDecoderInfo, mediaFormat, !newFormat && throwOnCodecError)) {
                // Success!
                break;
            }

            if (!newFormat) {
                // We couldn't even configure a decoder without any low latency options.
                // moonlight-common-c skips stop()/cleanup() when setup() fails, so tidy up here.
                quitCodecCallbackThread();
                return -5;
            }
        }

        return 0;
    }

    @Override
    public int setup(int format, int width, int height, int redrawRate) {
        this.initialWidth = invertResolution ? height : width;
        this.initialHeight = invertResolution ? width : height;
        this.videoFormat = format;
        this.refreshRate = redrawRate;
        // HDR static metadata can only be handed to MediaCodec at configure time, but the host sends it a
        // few hundred milliseconds after the stream starts, which used to cost a decoder restart on every
        // HDR stream. The metadata describes the host's display and rarely changes, so the decoder starts
        // with the values seen last time; when the host confirms them, no restart is needed.
        if ((format & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0 && currentHdrMetadata == null) {
            currentHdrMetadata = loadCachedHdrMetadata();
            if (currentHdrMetadata != null) {
                LimeLog.info("HDR metadata: starting the decoder with the values remembered for this host");
            }
        }

        asyncMode = ASYNC_CODEC;
        directCopyActive = DIRECT_COPY_SUBMIT;
        inputBufferGeneration = 0;
        directCopiedFrames = 0;
        arrayCopiedFrames = 0;
        MoonBridge.setVideoDirectCopyEnabled(directCopyActive);
        LimeLog.info("Video submit path: " + (directCopyActive ? "direct copy into the MediaCodec input buffer" : "byte[] copy")
                + "; decoder mode: " + (asyncMode ? "async callbacks" : "sync dequeue"));

        return initializeDecoder(false);
    }

    // All threads that interact with the MediaCodec instance must call this function regularly!
    private boolean doCodecRecoveryIfRequired(int quiescenceFlag) {
        // NB: We cannot check 'stopping' here because we could end up bailing in a partially
        // quiesced state that will cause the quiesced threads to never wake up.
        if (codecRecoveryType.get() == CR_RECOVERY_TYPE_NONE) {
            // Common case
            return false;
        }

        // We need some sort of recovery, so quiesce all threads before starting that
        synchronized (codecRecoveryMonitor) {
            if (choreographerHandlerThread == null) {
                // If we have no choreographer thread, we can just mark that as quiesced right now.
                codecRecoveryThreadQuiescedFlags |= CR_FLAG_CHOREOGRAPHER;
            }

            codecRecoveryThreadQuiescedFlags |= quiescenceFlag;

            if (asyncMode) {
                // There is no renderer thread: the callback thread is quiesced explicitly below
                codecRecoveryThreadQuiescedFlags |= CR_FLAG_RENDER_THREAD;
            }

            // This is the final thread to quiesce, so let's perform the codec recovery now.
            if (codecRecoveryThreadQuiescedFlags == CR_FLAG_ALL) {
                if (asyncMode) {
                    // No callback may be inside releaseOutputBuffer() while the codec changes state, and
                    // every callback queued before this point refers to buffers the codec is about to reclaim
                    callbacksMuted = true;
                    quiesceCallbackThread(1000);
                    inputIndexQueue.clear();
                }

                // Input and output buffers are invalidated by stop() and reset().
                setNextInputBuffer(-1, null);
                outputBufferQueue.clear();

                // If we just need a flush, do so now with all threads quiesced.
                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_FLUSH) {
                    LimeLog.warning("Flushing decoder");
                    try {
                        videoDecoder.flush();
                        if (asyncMode) {
                            // In asynchronous mode flush() leaves the codec in the Flushed state; the
                            // unmute marker is posted first so no post-start callback is dropped
                            armCallbackUnmute();
                            videoDecoder.start();
                        }
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalStateException e) {
                        e.printStackTrace();

                        // Something went wrong during the restart, let's use a bigger hammer
                        // and try a reset instead.
                        codecRecoveryType.set(CR_RECOVERY_TYPE_RESTART);
                    }
                }

                // We don't count flushes or the planned HDR metadata restart as codec recovery attempts
                boolean hdrRestart = hdrRestartPending;
                hdrRestartPending = false;
                if (codecRecoveryType.get() != CR_RECOVERY_TYPE_NONE && !hdrRestart) {
                    if (codecRecoveryAttempts > 0 && framesOutSinceTrouble >= CR_STABLE_FRAMES_TO_RESET) {
                        LimeLog.info("Decoder ran " + framesOutSinceTrouble + " frames since the last recovery, resetting the attempt counter");
                        codecRecoveryAttempts = 0;
                    }
                    framesOutSinceTrouble = 0;
                    codecRecoveryAttempts++;
                    LimeLog.info("Codec recovery attempt: "+codecRecoveryAttempts);
                }

                // For "recoverable" exceptions, we can just stop, reconfigure, and restart.
                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_RESTART) {
                    if (hdrRestart) {
                        LimeLog.info("Restarting decoder to apply the host's HDR metadata");
                    } else {
                        LimeLog.warning("Trying to restart decoder after CodecException");
                    }
                    try {
                        callbacksMuted = asyncMode;
                        videoDecoder.stop();
                        configureAndStartDecoder(configuredFormat);
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalArgumentException e) {
                        e.printStackTrace();

                        // Our Surface is probably invalid, so just stop
                        stopping = true;
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalStateException e) {
                        e.printStackTrace();

                        // Something went wrong during the restart, let's use a bigger hammer
                        // and try a reset instead.
                        codecRecoveryType.set(CR_RECOVERY_TYPE_RESET);
                    }
                }

                // For "non-recoverable" exceptions on L+, we can call reset() to recover
                // without having to recreate the entire decoder again.
                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_RESET) {
                    LimeLog.warning("Trying to reset decoder after CodecException");
                    try {
                        callbacksMuted = asyncMode;
                        videoDecoder.reset();
                        configureAndStartDecoder(configuredFormat);
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalArgumentException e) {
                        e.printStackTrace();

                        // Our Surface is probably invalid, so just stop
                        stopping = true;
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalStateException e) {
                        e.printStackTrace();

                        // Something went wrong during the reset, we'll have to resort to
                        // releasing and recreating the decoder now.
                    }
                }

                // If we _still_ haven't managed to recover, go for the nuclear option and just
                // throw away the old decoder and reinitialize a new one from scratch.
                if (codecRecoveryType.get() == CR_RECOVERY_TYPE_RESET) {
                    LimeLog.warning("Trying to recreate decoder after CodecException");
                    callbacksMuted = asyncMode;
                    videoDecoder.release();

                    try {
                        int err = initializeDecoder(true);
                        if (err != 0) {
                            throw new IllegalStateException("Decoder reset failed: " + err);
                        }
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalArgumentException e) {
                        e.printStackTrace();

                        // Our Surface is probably invalid, so just stop
                        stopping = true;
                        codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
                    } catch (IllegalStateException e) {
                        // If we failed to recover after all of these attempts, just crash
                        if (!reportedCrash) {
                            reportedCrash = true;
                            crashListener.notifyCrash(e);
                        }
                        throw new RendererException(this, e);
                    }
                }

                // Wake all quiesced threads and allow them to begin work again
                codecRecoveryThreadQuiescedFlags = 0;
                codecRecoveryMonitor.notifyAll();
            }
            else {
                // If we haven't quiesced all threads yet, wait to be signalled after recovery.
                // The final thread to be quiesced will handle the codec recovery.
                while (codecRecoveryType.get() != CR_RECOVERY_TYPE_NONE) {
                    try {
                        LimeLog.info("Waiting to quiesce decoder threads: "+codecRecoveryThreadQuiescedFlags);
                        codecRecoveryMonitor.wait(1000);
                    } catch (InterruptedException e) {
                        e.printStackTrace();

                        // InterruptedException clears the thread's interrupt status. Since we can't
                        // handle that here, we will re-interrupt the thread to set the interrupt
                        // status back to true.
                        Thread.currentThread().interrupt();

                        break;
                    }
                }
            }
        }

        return true;
    }

    // Returns true if the exception is transient
    private boolean handleDecoderException(IllegalStateException e) {
        // Eat decoder exceptions if we're in the process of stopping
        if (stopping) {
            return false;
        }

        if (e instanceof CodecException) {
            CodecException codecExc = (CodecException) e;

            if (codecExc.isTransient()) {
                // We'll let transient exceptions go
                LimeLog.warning(codecExc.getDiagnosticInfo());
                return true;
            }

            LimeLog.severe(codecExc.getDiagnosticInfo());

            // We can attempt a recovery or reset at this stage to try to start decoding again
            if (codecRecoveryAttempts < CR_MAX_TRIES) {
                // If the exception is non-recoverable or we already require a reset, perform a reset.
                // If we have no prior unrecoverable failure, we will try a restart instead.
                if (codecExc.isRecoverable()) {
                    if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_NONE, CR_RECOVERY_TYPE_RESTART)) {
                        LimeLog.info("Decoder requires restart for recoverable CodecException");
                        e.printStackTrace();
                    }
                    else if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_FLUSH, CR_RECOVERY_TYPE_RESTART)) {
                        LimeLog.info("Decoder flush promoted to restart for recoverable CodecException");
                        e.printStackTrace();
                    }
                    else if (codecRecoveryType.get() != CR_RECOVERY_TYPE_RESET && codecRecoveryType.get() != CR_RECOVERY_TYPE_RESTART) {
                        throw new IllegalStateException("Unexpected codec recovery type: " + codecRecoveryType.get());
                    }
                }
                else if (!codecExc.isRecoverable()) {
                    if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_NONE, CR_RECOVERY_TYPE_RESET)) {
                        LimeLog.info("Decoder requires reset for non-recoverable CodecException");
                        e.printStackTrace();
                    }
                    else if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_FLUSH, CR_RECOVERY_TYPE_RESET)) {
                        LimeLog.info("Decoder flush promoted to reset for non-recoverable CodecException");
                        e.printStackTrace();
                    }
                    else if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_RESTART, CR_RECOVERY_TYPE_RESET)) {
                        LimeLog.info("Decoder restart promoted to reset for non-recoverable CodecException");
                        e.printStackTrace();
                    }
                    else if (codecRecoveryType.get() != CR_RECOVERY_TYPE_RESET) {
                        throw new IllegalStateException("Unexpected codec recovery type: " + codecRecoveryType.get());
                    }
                }

                // The recovery will take place when all threads reach doCodecRecoveryIfRequired().
                return false;
            }
        }
        else {
            // IllegalStateException was primarily used prior to the introduction of CodecException.
            // Recovery from this requires a full decoder reset.
            //
            // NB: CodecException is an IllegalStateException, so we must check for it first.
            if (codecRecoveryAttempts < CR_MAX_TRIES) {
                if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_NONE, CR_RECOVERY_TYPE_RESET)) {
                    LimeLog.info("Decoder requires reset for IllegalStateException");
                    e.printStackTrace();
                }
                else if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_FLUSH, CR_RECOVERY_TYPE_RESET)) {
                    LimeLog.info("Decoder flush promoted to reset for IllegalStateException");
                    e.printStackTrace();
                }
                else if (codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_RESTART, CR_RECOVERY_TYPE_RESET)) {
                    LimeLog.info("Decoder restart promoted to reset for IllegalStateException");
                    e.printStackTrace();
                }
                else if (codecRecoveryType.get() != CR_RECOVERY_TYPE_RESET) {
                    throw new IllegalStateException("Unexpected codec recovery type: " + codecRecoveryType.get());
                }

                return false;
            }
        }

        // Only throw if we're not in the middle of codec recovery
        if (codecRecoveryType.get() == CR_RECOVERY_TYPE_NONE) {
            //
            // There seems to be a race condition with decoder/surface teardown causing some
            // decoders to to throw IllegalStateExceptions even before 'stopping' is set.
            // To workaround this while allowing real exceptions to propagate, we will eat the
            // first exception. If we are still receiving exceptions 3 seconds later, we will
            // throw the original exception again.
            //
            if (initialException != null && framesOutSinceTrouble >= CR_STABLE_FRAMES_TO_RESET) {
                // The decoder recovered from the earlier exception: treat this one as a new first exception
                initialException = null;
            }
            if (initialException != null) {
                // This isn't the first time we've had an exception processing video
                if (SystemClock.uptimeMillis() - initialExceptionTimestamp >= EXCEPTION_REPORT_DELAY_MS) {
                    // It's been over 3 seconds and we're still getting exceptions. Throw the original now.
                    if (!reportedCrash) {
                        reportedCrash = true;
                        crashListener.notifyCrash(initialException);
                    }
                    throw initialException;
                }
            }
            else {
                // This is the first exception we've hit
                initialException = new RendererException(this, e);
                initialExceptionTimestamp = SystemClock.uptimeMillis();
                framesOutSinceTrouble = 0;
            }
        }

        // Not transient
        return false;
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        // Do nothing if we're stopping
        if (stopping) {
            return;
        }

        frameTimeNanos -= activity.getWindowManager().getDefaultDisplay().getAppVsyncOffsetNanos();

        // Don't render unless a new frame is due. This prevents microstutter when streaming
        // at a frame rate that doesn't match the display (such as 60 FPS on 120 Hz).
        long actualFrameTimeDeltaNs = frameTimeNanos - lastRenderedFrameTimeNanos;
        long expectedFrameTimeDeltaNs = 800000000 / refreshRate; // within 80% of the next frame
        if (actualFrameTimeDeltaNs >= expectedFrameTimeDeltaNs) {
            // Render up to one frame when in frame pacing mode.
            //
            // NB: Since the queue limit is 2, we won't starve the decoder of output buffers
            // by holding onto them for too long. This also ensures we will have that 1 extra
            // frame of buffer to smooth over network/rendering jitter.
            Integer nextOutputBuffer = outputBufferQueue.poll();
            if (nextOutputBuffer != null) {
                try {
                    long queuedPtsUs = nextOutputBuffer < outputIndexPts.length ? outputIndexPts[nextOutputBuffer] : 0;
                    recordFrameRelease(queuedPtsUs);
                    videoDecoder.releaseOutputBuffer(nextOutputBuffer, frameTimeNanos);
                    com.limelight.utils.LatencyTester.onFrameRendered(queuedPtsUs);
                    reportFrameWork(queuedPtsUs);

                    lastRenderedFrameTimeNanos = frameTimeNanos;
                    activeWindowVideoStats.totalFramesRendered++;
                } catch (IllegalStateException ignored) {
                    try {
                        // Try to avoid leaking the output buffer by releasing it without rendering
                        videoDecoder.releaseOutputBuffer(nextOutputBuffer, false);
                    } catch (IllegalStateException e) {
                        // This will leak nextOutputBuffer, but there's really nothing else we can do
                        e.printStackTrace();
                        handleDecoderException(e);
                    }
                }
            }
        }

        // Attempt codec recovery even if we have nothing to render right now. Recovery can still
        // be required even if the codec died before giving any output.
        doCodecRecoveryIfRequired(CR_FLAG_CHOREOGRAPHER);

        // Request another callback for next frame
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void startChoreographerThread() {
        if (prefs.framePacing != PreferenceConfiguration.FRAME_PACING_BALANCED) {
            // Not using Choreographer in this pacing mode
            return;
        }

        // We use a separate thread to avoid any main thread delays from delaying rendering
        choreographerHandlerThread = new HandlerThread("Video - Choreographer", Process.THREAD_PRIORITY_URGENT_DISPLAY);
        choreographerHandlerThread.start();

        // Start the frame callbacks
        choreographerHandler = new Handler(choreographerHandlerThread.getLooper());
        choreographerHandler.post(new Runnable() {
            @Override
            public void run() {
                if (perfHints != null) {
                    perfHints.addThread(Process.myTid());
                }
                Choreographer.getInstance().postFrameCallback(MediaCodecDecoderRenderer.this);
            }
        });
    }

    private boolean submitThreadPriorityApplied;


    // Diagnostics for the present tracking itself (why a window may end with zero matched frames)
    private volatile int presentCallbacks;
    private int presentCallbacksLastSecond;
    private boolean presentStopLogged;

    // ADPF hint session for the video threads (null when disabled or unsupported)
    private com.limelight.utils.PerformanceHints perfHints;
    private static final java.util.Set<String> vendorParamsLogged = new java.util.HashSet<>();

    private void reportFrameWork(long presentationTimeUs) {
        if (perfHints != null) {
            perfHints.reportWorkNanos((MoonBridge.getMicroseconds() - presentationTimeUs) * 1000L);
        }
    }

    private void reportFrameWorkUs(long workUs) {
        if (perfHints != null) {
            perfHints.reportWorkNanos(workUs * 1000L);
        }
    }

    private int oversizedDecodeUnits;

    private void startPresentTracking() {
        // The post-stream toast is the clean way to measure: nothing is drawn over the video during the
        // stream (a visible overlay would itself be a second compositor layer), the numbers appear at the end.
        if (!(prefs.enablePerfOverlay || prefs.enablePerfOverlayLite || prefs.latencyTest || prefs.enableLatencyToast)) {
            return;
        }
        if (frameRenderedThread == null) {
            frameRenderedThread = new HandlerThread("Video - FrameRendered");
            frameRenderedThread.start();
        }
        videoDecoder.setOnFrameRenderedListener(new MediaCodec.OnFrameRenderedListener() {
            @Override
            public void onFrameRendered(MediaCodec codec, long presentationTimeUs, long renderTimeNanos) {
                // renderTimeNanos is CLOCK_MONOTONIC like System.nanoTime(); on devices whose HWC
                // reports present fences it is the moment the frame reached the panel.
                presentCallbacks++;
                long releaseNs = lookupFrameRelease(presentationTimeUs);
                if (releaseNs == 0) {
                    return;
                }
                long deltaMs = (renderTimeNanos - releaseNs) / 1000000L;
                if (deltaMs < 0 || deltaMs > 1000) {
                    return;
                }
                VideoStats stats = activeWindowVideoStats;
                stats.presentTimeMs += deltaMs;
                stats.framesPresented++;
                if (deltaMs > stats.maxPresentTimeMs) {
                    stats.maxPresentTimeMs = deltaMs;
                }
                com.limelight.utils.LatencyTester.onFramePresented(presentationTimeUs, renderTimeNanos / 1000000L);
            }
        }, new Handler(frameRenderedThread.getLooper()));
    }

    private void recordFrameRelease(long presentationTimeUs) {
        if (frameRenderedThread == null) {
            return;
        }
        synchronized (presentLock) {
            releasePtsUs[releaseRingPos] = presentationTimeUs;
            releaseTimeNs[releaseRingPos] = System.nanoTime();
            releaseRingPos = (releaseRingPos + 1) % releasePtsUs.length;
        }
    }

    private long lookupFrameRelease(long presentationTimeUs) {
        synchronized (presentLock) {
            for (int i = 0; i < releasePtsUs.length; i++) {
                if (releasePtsUs[i] == presentationTimeUs && releaseTimeNs[i] != 0) {
                    return releaseTimeNs[i];
                }
            }
        }
        return 0;
    }

    // Every non-null input buffer Java holds goes through here, so native always knows the buffer it
    // may write into and the generation that must match on the next frame
    private void setNextInputBuffer(int index, ByteBuffer buffer) {
        nextInputBufferIndex = index;
        nextInputBuffer = buffer;
        inputBufferGeneration++;
        if (!directCopyActive) {
            return;
        }
        if (!MoonBridge.setVideoInputBuffer(buffer, inputBufferGeneration) && buffer != null) {
            directCopyActive = false;
            LimeLog.warning("MediaCodec input buffer is not a direct buffer; using the byte[] submit path");
        }
    }

    private void ensureCodecCallbackThread() {
        if (codecCallbackThread == null) {
            codecCallbackThread = new HandlerThread("Video - Codec callbacks", Process.THREAD_PRIORITY_URGENT_DISPLAY);
            codecCallbackThread.start();
            codecCallbackHandler = new Handler(codecCallbackThread.getLooper());
        }
        if (codecCallback == null) {
            codecCallback = createCodecCallback();
        }
    }

    private void armCallbackUnmute() {
        Handler handler = codecCallbackHandler;
        if (handler != null) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    callbacksMuted = false;
                }
            });
        }
    }

    // Waits until every callback posted so far has run (bounded). Never called from the callback thread.
    private void quiesceCallbackThread(long timeoutMs) {
        Handler handler = codecCallbackHandler;
        HandlerThread thread = codecCallbackThread;
        if (handler == null || thread == null || !thread.isAlive() || Thread.currentThread() == thread) {
            return;
        }
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        if (!handler.post(new Runnable() {
            @Override
            public void run() {
                latch.countDown();
            }
        })) {
            return;
        }
        try {
            if (!latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                LimeLog.warning("Codec callback thread did not quiesce within " + timeoutMs + " ms");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void quitCodecCallbackThread() {
        if (codecCallbackThread != null) {
            codecCallbackThread.quitSafely();
            codecCallbackThread = null;
            codecCallbackHandler = null;
        }
    }

    private MediaCodec.Callback createCodecCallback() {
        return new MediaCodec.Callback() {
            @Override
            public void onInputBufferAvailable(MediaCodec codec, int index) {
                if (codec != videoDecoder || callbacksMuted || stopping) {
                    staleCallbacksDropped++;
                    return;
                }
                if (!inputIndexQueue.offer(index)) {
                    LimeLog.warning("Input index queue full, dropping index " + index);
                }
            }

            @Override
            public void onOutputBufferAvailable(MediaCodec codec, int index, BufferInfo info) {
                if (codec != videoDecoder || callbacksMuted || stopping) {
                    // The buffer belongs to a codec state that is gone (flush/stop/release); touching it would throw
                    staleCallbacksDropped++;
                    return;
                }

                long presentationTimeUs = info.presentationTimeUs;
                numFramesOut++;
                framesOutSinceTrouble++;

                try {
                    if (prefs.framePacing != PreferenceConfiguration.FRAME_PACING_BALANCED) {
                        // Release every frame as it arrives: SurfaceFlinger latches the newest due frame
                        // and drops a stale one when two land within the same vsync
                        boolean neverDrop = prefs.framePacing == PreferenceConfiguration.FRAME_PACING_MAX_SMOOTHNESS
                                || prefs.framePacing == PreferenceConfiguration.FRAME_PACING_CAP_FPS;
                        recordFrameRelease(presentationTimeUs);
                        codec.releaseOutputBuffer(index, neverDrop ? 0 : System.nanoTime());
                        com.limelight.utils.LatencyTester.onFrameRendered(presentationTimeUs);
                        activeWindowVideoStats.totalFramesRendered++;

                        long nowUs = MoonBridge.getMicroseconds();
                        long delta = (nowUs - presentationTimeUs) / 1000;
                        if (delta >= 0 && delta < 1000) {
                            activeWindowVideoStats.decoderTimeMs += delta;
                            activeWindowVideoStats.totalTimeMs += delta;
                        }
                        reportFrameWorkUs(nowUs - presentationTimeUs);
                    }
                    else {
                        // Balanced pacing: the Choreographer callback renders from outputBufferQueue
                        if (outputBufferQueue.size() == OUTPUT_BUFFER_QUEUE_LIMIT) {
                            Integer oldest = outputBufferQueue.poll();
                            if (oldest != null) {
                                codec.releaseOutputBuffer(oldest, false);
                            }
                        }
                        if (index >= 0 && index < outputIndexPts.length) {
                            outputIndexPts[index] = presentationTimeUs;
                        }
                        outputBufferQueue.add(index);

                        long delta = (MoonBridge.getMicroseconds() - presentationTimeUs) / 1000;
                        if (delta >= 0 && delta < 1000) {
                            activeWindowVideoStats.decoderTimeMs += delta;
                            activeWindowVideoStats.totalTimeMs += delta;
                        }
                    }
                } catch (IllegalStateException e) {
                    if (callbacksMuted || codecRecoveryType.get() != CR_RECOVERY_TYPE_NONE) {
                        LimeLog.warning("Output buffer release during codec recovery: " + e);
                        return;
                    }
                    handleDecoderException(e);
                }
            }

            @Override
            public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
                if (codec != videoDecoder) {
                    return;
                }
                LimeLog.info("Output format changed");
                outputFormat = format;
                LimeLog.info("New output format: " + outputFormat);
            }

            @Override
            public void onError(MediaCodec codec, MediaCodec.CodecException e) {
                if (codec != videoDecoder) {
                    return;
                }
                // Same state machine as the synchronous path; the recovery itself runs on the submit thread
                handleDecoderException(e);
            }
        };
    }

    private void startRendererThread()
    {
        rendererThread = new Thread() {
            @Override
            public void run() {
                // Same priority the system gives its display threads: this thread hands decoded
                // frames to the compositor, so it shouldn't wait behind ordinary app work.
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
                if (perfHints != null) {
                    perfHints.addThread(Process.myTid());
                }
                LimeLog.info("Renderer: lowest-latency release with System.nanoTime() timestamps");

                BufferInfo info = new BufferInfo();
                while (!stopping) {
                    try {
                        // Try to output a frame
                        int outIndex = videoDecoder.dequeueOutputBuffer(info, 50000);
                        if (outIndex >= 0) {
                            long presentationTimeUs = info.presentationTimeUs;
                            int lastIndex = outIndex;

                            numFramesOut++;
                            framesOutSinceTrouble++;

                            // Render the latest frame now if frame pacing isn't in balanced mode
                            if (prefs.framePacing != PreferenceConfiguration.FRAME_PACING_BALANCED) {
                                // Get the last output buffer in the queue
                                while ((outIndex = videoDecoder.dequeueOutputBuffer(info, 0)) >= 0) {
                                    videoDecoder.releaseOutputBuffer(lastIndex, false);

                                    numFramesOut++;

                                    lastIndex = outIndex;
                                    presentationTimeUs = info.presentationTimeUs;
                                }

                                if (prefs.framePacing == PreferenceConfiguration.FRAME_PACING_MAX_SMOOTHNESS ||
                                        prefs.framePacing == PreferenceConfiguration.FRAME_PACING_CAP_FPS) {
                                    // In max smoothness or cap FPS mode, we want to never drop frames
                                    // Use a PTS that will cause this frame to never be dropped
                                    recordFrameRelease(presentationTimeUs);
                                    videoDecoder.releaseOutputBuffer(lastIndex, 0);
                                    com.limelight.utils.LatencyTester.onFrameRendered(presentationTimeUs);
                                }
                                else {
                                    // Use a PTS that will cause this frame to be dropped if another comes in within
                                    // the same V-sync period
                                    recordFrameRelease(presentationTimeUs);
                                    videoDecoder.releaseOutputBuffer(lastIndex, System.nanoTime());
                                    com.limelight.utils.LatencyTester.onFrameRendered(presentationTimeUs);
                                }

                                activeWindowVideoStats.totalFramesRendered++;
                            }
                            else {
                                // For balanced frame pacing case, the Choreographer callback will handle rendering.
                                // We just put all frames into the output buffer queue and let it handle things.

                                // Discard the oldest buffer if we've exceeded our limit.
                                //
                                // NB: We have to do this on the producer side because the consumer may not
                                // run for a while (if there is a huge mismatch between stream FPS and display
                                // refresh rate).
                                if (outputBufferQueue.size() == OUTPUT_BUFFER_QUEUE_LIMIT) {
                                    try {
                                        videoDecoder.releaseOutputBuffer(outputBufferQueue.take(), false);
                                    } catch (InterruptedException e) {
                                        // We're shutting down, so we can just drop this buffer on the floor
                                        // and it will be reclaimed when the codec is released.
                                        return;
                                    }
                                }

                                // Add this buffer
                                if (lastIndex >= 0 && lastIndex < outputIndexPts.length) {
                                    outputIndexPts[lastIndex] = presentationTimeUs;
                                }
                                outputBufferQueue.add(lastIndex);
                            }

                            // Add delta time to the totals (excluding probable outliers). One clock read serves
                            // both the statistic and the ADPF work report.
                            long nowUs = MoonBridge.getMicroseconds();
                            long delta = (nowUs - presentationTimeUs) / 1000;
                            if (delta >= 0 && delta < 1000) {
                                activeWindowVideoStats.decoderTimeMs += delta;
                                activeWindowVideoStats.totalTimeMs += delta;
                            }
                            if (prefs.framePacing != PreferenceConfiguration.FRAME_PACING_BALANCED) {
                                reportFrameWorkUs(nowUs - presentationTimeUs);
                            }
                        } else {
                            switch (outIndex) {
                                case MediaCodec.INFO_TRY_AGAIN_LATER:
                                    break;
                                case MediaCodec.INFO_OUTPUT_FORMAT_CHANGED:
                                    LimeLog.info("Output format changed");
                                    outputFormat = videoDecoder.getOutputFormat();
                                    LimeLog.info("New output format: " + outputFormat);
                                    break;
                                default:
                                    break;
                            }
                        }
                    } catch (IllegalStateException e) {
                        handleDecoderException(e);
                    } finally {
                        doCodecRecoveryIfRequired(CR_FLAG_RENDER_THREAD);
                    }
                }
            }
        };
        rendererThread.setName("Video - Renderer (MediaCodec)");
        rendererThread.setPriority(Thread.NORM_PRIORITY + 2);
        rendererThread.start();
    }

    private boolean fetchNextInputBuffer() {
        long startTime;
        boolean codecRecovered;

        if (nextInputBuffer != null) {
            // We already have an input buffer
            return true;
        }

        startTime = SystemClock.uptimeMillis();

        try {
            // If we don't have an input buffer index yet, fetch one now
            if (asyncMode) {
                // Free input buffers arrive through onInputBufferAvailable(). A codec error stops them,
                // so leave as soon as a recovery is pending and let this thread perform it below.
                while (nextInputBufferIndex < 0 && !stopping && codecRecoveryType.get() == CR_RECOVERY_TYPE_NONE) {
                    try {
                        Integer index = inputIndexQueue.poll(10, java.util.concurrent.TimeUnit.MILLISECONDS);
                        if (index != null) {
                            nextInputBufferIndex = index;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } else {
                while (nextInputBufferIndex < 0 && !stopping) {
                    nextInputBufferIndex = videoDecoder.dequeueInputBuffer(10000);
                }
            }

            // Get the backing ByteBuffer for the input buffer index
            if (nextInputBufferIndex >= 0) {
                ByteBuffer buffer = videoDecoder.getInputBuffer(nextInputBufferIndex);
                if (buffer == null) {
                    // According to the Android docs, getInputBuffer() can return null "if the
                    // index is not a dequeued input buffer". I don't think this ever should
                    // happen but if it does, let's try to get a new input buffer next time.
                    setNextInputBuffer(-1, null);
                } else {
                    setNextInputBuffer(nextInputBufferIndex, buffer);
                }
            }
        } catch (IllegalStateException e) {
            handleDecoderException(e);
            return false;
        } finally {
            codecRecovered = doCodecRecoveryIfRequired(CR_FLAG_INPUT_THREAD);
        }

        // If codec recovery is required, always return false to ensure the caller will request
        // an IDR frame to complete the codec recovery.
        if (codecRecovered) {
            return false;
        }

        int deltaMs = (int)(SystemClock.uptimeMillis() - startTime);

        if (deltaMs >= 20) {
            inputWaitsOver20Ms++;
            LimeLog.warning("Dequeue input buffer ran long: " + deltaMs + " ms");
        }

        if (nextInputBuffer == null) {
            // We've been hung for 5 seconds and no other exception was reported,
            // so generate a decoder hung exception
            if (deltaMs >= 5000 && initialException == null) {
                DecoderHungException decoderHungException = new DecoderHungException(deltaMs);
                if (!reportedCrash) {
                    reportedCrash = true;
                    crashListener.notifyCrash(decoderHungException);
                }
                throw new RendererException(this, decoderHungException);
            }

            return false;
        }

        return true;
    }

    @Override
    public void start() {
        // ADPF hint session for the video threads; inert where the power HAL declines (see PerformanceHints)
        perfHints = com.limelight.utils.PerformanceHints.create(context, refreshRate);
        if (asyncMode) {
            codecCallbackHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (perfHints != null) {
                        perfHints.addThread(Process.myTid());
                    }
                }
            });
            LimeLog.info("Decoder mode: async callbacks");
        } else {
            LimeLog.info("Decoder mode: sync dequeue");
            startRendererThread();
        }
        startChoreographerThread();
    }

    // !!! May be called even if setup()/start() fails !!!
    public void prepareForStop() {
        // Let the decoding code know to ignore codec exceptions now
        stopping = true;

        // Halt the rendering thread
        if (rendererThread != null) {
            rendererThread.interrupt();
        }

        // Stop any active codec recovery operations
        synchronized (codecRecoveryMonitor) {
            codecRecoveryType.set(CR_RECOVERY_TYPE_NONE);
            codecRecoveryMonitor.notifyAll();
        }

        // Post a quit message to the Choreographer looper (if we have one)
        if (choreographerHandler != null) {
            choreographerHandler.post(new Runnable() {
                @Override
                public void run() {
                    // Don't allow any further messages to be queued
                    choreographerHandlerThread.quit();

                    // Deregister the frame callback (if registered)
                    Choreographer.getInstance().removeFrameCallback(MediaCodecDecoderRenderer.this);
                }
            });
        }
    }

    @Override
    public void stop() {
        // May be called already, but we'll call it now to be safe
        prepareForStop();

        // Wait for the Choreographer looper to shut down (if we have one)
        if (choreographerHandlerThread != null) {
            try {
                choreographerHandlerThread.join();
            } catch (InterruptedException e) {
                e.printStackTrace();

                // InterruptedException clears the thread's interrupt status. Since we can't
                // handle that here, we will re-interrupt the thread to set the interrupt
                // status back to true.
                Thread.currentThread().interrupt();
            }
        }

        // Wait for the renderer thread to shut down
        try {
            if (rendererThread != null) {
                rendererThread.join();
            }
        } catch (InterruptedException e) {
            e.printStackTrace();

            // InterruptedException clears the thread's interrupt status. Since we can't
            // handle that here, we will re-interrupt the thread to set the interrupt
            // status back to true.
            Thread.currentThread().interrupt();
        }

        if (asyncMode) {
            // Let an in-flight callback finish before the threads it uses go away. The callback
            // thread itself lives until cleanup() releases the codec.
            quiesceCallbackThread(500);
            LimeLog.info("Decoder input waits >= 20 ms: " + inputWaitsOver20Ms + "; stale callbacks dropped: " + staleCallbacksDropped);
        }
        LimeLog.info("Video submit path: " + directCopiedFrames + " frames copied directly, " + arrayCopiedFrames + " through byte[]");

        if (frameRenderedThread != null) {
            frameRenderedThread.quitSafely();
            frameRenderedThread = null;
        }

        if (perfHints != null) {
            perfHints.close();
            perfHints = null;
        }
    }

    @Override
    public void cleanup() {
        videoDecoder.release();
        quitCodecCallbackThread();
    }

    @Override
    public void setHdrMode(boolean enabled, byte[] hdrMetadata) {
        // HDR metadata is only supported in Android 7.0 and later, so don't bother
        // restarting the codec on anything earlier than that.
        if (currentHdrMetadata != null && (!enabled || hdrMetadata == null)) {
            currentHdrMetadata = null;
        }
        else if (enabled && hdrMetadata != null && !Arrays.equals(currentHdrMetadata, hdrMetadata)) {
            currentHdrMetadata = hdrMetadata;
            storeCachedHdrMetadata(hdrMetadata);
        }
        else {
            if (enabled && hdrMetadata != null) {
                LimeLog.info("HDR metadata: unchanged, the decoder keeps running");
            }
            return;
        }

        // If we reach this point, we need to restart the MediaCodec instance to
        // pick up the HDR metadata change. This will happen on the next input
        // or output buffer.

        // This is a planned restart, not a recovery: keep the attempt counter and the log honest
        codecRecoveryAttempts = 0;
        hdrRestartPending = true;

        // Promote None/Flush to Restart and leave Reset alone
        if (!codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_NONE, CR_RECOVERY_TYPE_RESTART)) {
            codecRecoveryType.compareAndSet(CR_RECOVERY_TYPE_FLUSH, CR_RECOVERY_TYPE_RESTART);
        }
    }

    /** Remember and reuse the HDR metadata of this host (its UUID); null disables the cache. */
    public void setHdrMetadataCacheKey(String hostUuid) {
        hdrMetadataCacheKey = (hostUuid == null || hostUuid.isEmpty()) ? null : hostUuid;
    }

    private byte[] loadCachedHdrMetadata() {
        if (hdrMetadataCacheKey == null) {
            return null;
        }
        try {
            SharedPreferences cache = context.getSharedPreferences(HDR_METADATA_CACHE_PREFS, Context.MODE_PRIVATE);
            String hex = cache.getString(hdrMetadataCacheKey, null);
            return hex != null ? hexToBytes(hex) : null;
        } catch (Exception e) {
            LimeLog.warning("HDR metadata cache read failed: " + e);
            return null;
        }
    }

    private void storeCachedHdrMetadata(byte[] metadata) {
        if (hdrMetadataCacheKey == null || metadata == null) {
            return;
        }
        try {
            context.getSharedPreferences(HDR_METADATA_CACHE_PREFS, Context.MODE_PRIVATE)
                    .edit().putString(hdrMetadataCacheKey, bytesToHex(metadata)).apply();
        } catch (Exception e) {
            LimeLog.warning("HDR metadata cache write failed: " + e);
        }
    }

    static String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }

    static byte[] hexToBytes(String hex) {
        if (hex.length() % 2 != 0) {
            throw new IllegalArgumentException("odd hex length");
        }
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private boolean queueNextInputBuffer(long timestampUs, int codecFlags) {
        boolean codecRecovered;

        try {
            videoDecoder.queueInputBuffer(nextInputBufferIndex,
                    0, nextInputBuffer.position(),
                    timestampUs, codecFlags);

            // We need a new buffer now
            setNextInputBuffer(-1, null);
        } catch (IllegalStateException e) {
            if (handleDecoderException(e)) {
                // We encountered a transient error. In this case, just hold onto the buffer
                // (to avoid leaking it), clear it, and keep it for the next frame. We'll return
                // false to trigger an IDR frame to recover.
                nextInputBuffer.clear();
            }
            else {
                // We encountered a non-transient error. In this case, we will simply leak the
                // buffer because we cannot be sure we will ever succeed in queuing it.
                setNextInputBuffer(-1, null);
            }
            return false;
        } finally {
            codecRecovered = doCodecRecoveryIfRequired(CR_FLAG_INPUT_THREAD);
        }

        // If codec recovery is required, always return false to ensure the caller will request
        // an IDR frame to complete the codec recovery.
        if (codecRecovered) {
            return false;
        }

        // Fetch a new input buffer now while we have some time between frames
        // to have it ready immediately when the next frame arrives.
        //
        // We must propagate the return value here in order to properly handle
        // codec recovery happening in fetchNextInputBuffer(). If we don't, we'll
        // never get an IDR frame to complete the recovery process.
        return fetchNextInputBuffer();
    }

    private void doProfileSpecificSpsPatching(SeqParameterSet sps) {
        // Some devices benefit from setting constraint flags 4 & 5 to make this Constrained
        // High Profile which allows the decoder to assume there will be no B-frames and
        // reduce delay and buffering accordingly. Some devices (Marvell, Exynos 4) don't
        // like it so we only set them on devices that are confirmed to benefit from it.
        if (sps.profileIdc == 100 && constrainedHighProfile) {
            LimeLog.info("Setting constraint set flags for constrained high profile");
            sps.constraintSet4Flag = true;
            sps.constraintSet5Flag = true;
        }
        // Upstream (68adf9ec) no longer clears the flags on Oreo+, so leave them as sent by the host.
    }

    // Per-decode-unit preamble shared by every submit path: thread priority, loss statistics, CSD reset and
    // the once-a-second statistics window. Idempotent for a repeated call with the same frame number.
    // Returns false while stopping.
    private boolean beginDecodeUnit(int frameNumber, int frameType) {
        if (stopping) {
            // Don't bother if we're stopping
            return false;
        }

        if (!submitThreadPriorityApplied) {
            // With direct submit this is moonlight-common-c's VideoRecv (UDP receive) thread, which
            // hands every NALU to MediaCodec. Give it display priority so it is not scheduled behind
            // ordinary app work on a busy TV SoC.
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
            if (perfHints != null) {
                perfHints.addThread(Process.myTid());
            }
            submitThreadPriorityApplied = true;
        }

        if (lastFrameNumber == 0) {
            activeWindowVideoStats.measurementStartTimestamp = SystemClock.uptimeMillis();
        } else if (frameNumber != lastFrameNumber && frameNumber != lastFrameNumber + 1) {
            // We can receive the same "frame" multiple times if it's an IDR frame.
            // In that case, each frame start NALU is submitted independently.
            activeWindowVideoStats.framesLost += frameNumber - lastFrameNumber - 1;
            activeWindowVideoStats.totalFrames += frameNumber - lastFrameNumber - 1;
            activeWindowVideoStats.frameLossEvents++;
        }

        // Reset CSD data for each IDR frame
        if (lastFrameNumber != frameNumber && frameType == MoonBridge.FRAME_TYPE_IDR) {
            vpsBuffers.clear();
            spsBuffers.clear();
            ppsBuffers.clear();
        }

        lastFrameNumber = frameNumber;

        // Flip stats windows roughly every second
        if (SystemClock.uptimeMillis() >= activeWindowVideoStats.measurementStartTimestamp + 1000) {
            if (prefs.enablePerfOverlay || prefs.enablePerfLogging) {
                VideoStats lastTwo = new VideoStats();
                lastTwo.add(lastWindowVideoStats);
                lastTwo.add(activeWindowVideoStats);
                VideoStatsFps fps = lastTwo.getFps();
                String decoder;

                if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H264) != 0) {
                    decoder = avcDecoder.getName();
                } else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H265) != 0) {
                    decoder = hevcDecoder.getName();
                } else if ((videoFormat & MoonBridge.VIDEO_FORMAT_MASK_AV1) != 0) {
                    decoder = av1Decoder.getName();
                } else {
                    decoder = "(unknown)";
                }

                float decodeTimeMs = (float)lastTwo.decoderTimeMs / lastTwo.totalFramesReceived;
                long rttInfo = MoonBridge.getEstimatedRttInfo();
                StringBuilder sb = new StringBuilder();
                if(prefs.enablePerfOverlayLite){
                    if(TrafficStatsHelper.getPackageRxBytes(Process.myUid()) != TrafficStats.UNSUPPORTED){
                        long netData=TrafficStatsHelper.getPackageRxBytes(Process.myUid())+TrafficStatsHelper.getPackageTxBytes(Process.myUid());
                        if(lastNetDataNum!=0){
                            sb.append(context.getString(R.string.perf_overlay_lite_bandwidth) + ": ");
                            float realtimeNetData=(netData-lastNetDataNum)/1024f;
                            if(realtimeNetData>=1000){
                                sb.append(String.format("%.2f", realtimeNetData/1024f) +"M/s\t ");
                            }else{
                                sb.append(String.format("%.2f", realtimeNetData) +"K/s\t ");
                            }
                        }
                        lastNetDataNum=netData;
                    }
//                    sb.append("分辨率：");
//                    sb.append(initialWidth + "x" + initialHeight);
                    sb.append(context.getString(R.string.perf_overlay_lite_network_decoding_delay) + ": ");
                    sb.append(context.getString(R.string.perf_overlay_lite_net,(int)(rttInfo >> 32)));
                    sb.append(" / ");
                    sb.append(context.getString(R.string.perf_overlay_lite_dectime,decodeTimeMs));
                    sb.append("\t");
                    sb.append(context.getString(R.string.perf_overlay_lite_packet_loss) + ": ");
                    sb.append(context.getString(R.string.perf_overlay_lite_netdrops,(float)lastTwo.framesLost / lastTwo.totalFrames * 100));
                    sb.append("\t FPS：");
                    sb.append(context.getString(R.string.perf_overlay_lite_fps, fps.totalFps));
                }else{
                    sb.append(context.getString(R.string.perf_overlay_streamdetails, initialWidth + "x" + initialHeight, fps.totalFps));
                    sb.append('\n');
                    sb.append(context.getString(R.string.perf_overlay_decoder, decoder)).append('\n');
                    if (lowLatencyInfo != null) {
                        sb.append(context.getString(R.string.perf_overlay_lowlatency, lowLatencyInfo)).append('\n');
                    }
                    sb.append(context.getString(R.string.perf_overlay_incomingfps, fps.receivedFps)).append('\n');
                    sb.append(context.getString(R.string.perf_overlay_renderingfps, fps.renderedFps)).append('\n');
                    sb.append(context.getString(R.string.perf_overlay_netdrops,
                            (float)lastTwo.framesLost / lastTwo.totalFrames * 100)).append('\n');
                    if(TrafficStatsHelper.getPackageRxBytes(Process.myUid()) != TrafficStats.UNSUPPORTED){
                        long netData=TrafficStatsHelper.getPackageRxBytes(Process.myUid())+TrafficStatsHelper.getPackageTxBytes(Process.myUid());
                        if(lastNetDataNum!=0){
                            sb.append(context.getString(R.string.perf_overlay_lite_bandwidth) + ": ");
                            float realtimeNetData=(netData-lastNetDataNum)/1024f;
                            if(realtimeNetData>=1000){
                                sb.append(String.format("%.2f", realtimeNetData/1024f) +"M/s\n");
                            }else{
                                sb.append(String.format("%.2f", realtimeNetData) +"K/s\n");
                            }
                        }
                        lastNetDataNum=netData;
                    }
                    sb.append(context.getString(R.string.perf_overlay_netlatency,
                            (int)(rttInfo >> 32), (int)rttInfo)).append('\n');
                    if (lastTwo.framesWithHostProcessingLatency > 0) {
                        sb.append(context.getString(R.string.perf_overlay_hostprocessinglatency,
                                (float)lastTwo.minHostProcessingLatency / 10,
                                (float)lastTwo.maxHostProcessingLatency / 10,
                                (float)lastTwo.totalHostProcessingLatency / 10 / lastTwo.framesWithHostProcessingLatency)).append('\n');
                    }
                    sb.append(context.getString(R.string.perf_overlay_dectime, decodeTimeMs));
                    if (lastTwo.framesPresented > 0) {
                        sb.append('\n').append(context.getString(R.string.perf_overlay_present,
                                (float)lastTwo.presentTimeMs / lastTwo.framesPresented, lastTwo.maxPresentTimeMs));
                    }
                    if (com.limelight.binding.audio.AAudioRenderer.isActive()) {
                        sb.append('\n').append(com.limelight.binding.audio.AAudioRenderer.perfLine(context));
                    } else if (com.limelight.binding.audio.AndroidAudioRenderer.isActive()) {
                        sb.append('\n').append(com.limelight.binding.audio.AndroidAudioRenderer.perfLine(context));
                    }
                }
                String fullLog = sb.toString();
                if(prefs.enablePerfOverlay) {
                    perfListener.onPerfUpdate(fullLog);
                }
                // Best latency is only met at requested highest fps, rest can be ignored
                Boolean targetFpsMatched = ((int) fps.totalFps == (int) prefs.fps);
                if(minDecodeTime > decodeTimeMs && targetFpsMatched) {
                    minDecodeTime = decodeTimeMs;
                    minDecodeTimeFullLog = fullLog;
                }
            }
            globalVideoStats.add(activeWindowVideoStats);
            // The MediaTek HWC stops attaching present fences to the video layer once it moves it to its
            // fast path (Codec2 logs "no present fence for frame N" and fires no more callbacks), so
            // in-app present figures only ever cover the first seconds. Say so once instead of leaving
            // the toast to imply the whole session was measured.
            presentCallbacksLastSecond = presentCallbacks;
            presentCallbacks = 0;
            if (!presentStopLogged && frameRenderedThread != null && globalVideoStats.framesPresented > 0
                    && presentCallbacksLastSecond == 0 && activeWindowVideoStats.totalFramesReceived > 20) {
                presentStopLogged = true;
                LimeLog.info("Present tracking: the compositor stopped reporting present times after "
                        + globalVideoStats.framesPresented + " frames (video fast path); later frames are not measured, use dumpsys SurfaceFlinger --latency");
            }
            lastWindowVideoStats.copy(activeWindowVideoStats);
            activeWindowVideoStats.clear();
            activeWindowVideoStats.measurementStartTimestamp = SystemClock.uptimeMillis();
        }

        return true;
    }

    // Parameter sets (IDR frames only): batched into the CSD lists and submitted with the picture data
    @SuppressWarnings("deprecation")
    private int handleParameterSet(byte[] decodeUnitData, int decodeUnitLength, int decodeUnitType) {
        {
            // H264 SPS
            if (decodeUnitType == MoonBridge.BUFFER_TYPE_SPS && (videoFormat & MoonBridge.VIDEO_FORMAT_MASK_H264) != 0) {
                numSpsIn++;

                ByteBuffer spsBuf = ByteBuffer.wrap(decodeUnitData);
                int startSeqLen = decodeUnitData[2] == 0x01 ? 3 : 4;

                // Skip to the start of the NALU data
                spsBuf.position(startSeqLen + 1);

                // The H264Utils.readSPS function safely handles
                // Annex B NALUs (including NALUs with escape sequences)
                SeqParameterSet sps = H264Utils.readSPS(spsBuf);

                // Upstream (68adf9ec) stopped patching level_idc on Oreo and later: modern decoders
                // size their buffers from the stream, not from the level.
                // TI OMAP4 requires a reference frame count of 1 to decode successfully. Exynos 4
                // also requires this fixup.
                //
                // I'm doing this fixup for all devices because I haven't seen any devices that
                // this causes issues for. At worst, it seems to do nothing and at best it fixes
                // issues with video lag, hangs, and crashes.
                //
                // It does break reference frame invalidation, so we will not do that for decoders
                // where we've enabled reference frame invalidation.
                if (!refFrameInvalidationActive) {
                    LimeLog.info("Patching num_ref_frames in SPS");
                    sps.numRefFrames = 1;
                }

                // Some older devices used to choke on a bitstream restrictions, so we won't provide them
                // unless explicitly whitelisted. For newer devices, leave the bitstream restrictions present.
                // The SPS that comes in the current H264 bytestream doesn't set bitstream_restriction_flag
                // or max_dec_frame_buffering which increases decoding latency on Tegra.

                // If the encoder didn't include VUI parameters in the SPS, add them now
                if (sps.vuiParams == null) {
                    LimeLog.info("Adding VUI parameters");
                    sps.vuiParams = new VUIParameters();
                }

                // GFE 2.5.11 started sending bitstream restrictions
                if (sps.vuiParams.bitstreamRestriction == null) {
                    LimeLog.info("Adding bitstream restrictions");
                    sps.vuiParams.bitstreamRestriction = new VUIParameters.BitstreamRestriction();
                    sps.vuiParams.bitstreamRestriction.motionVectorsOverPicBoundariesFlag = true;
                    sps.vuiParams.bitstreamRestriction.maxBytesPerPicDenom = 2;
                    sps.vuiParams.bitstreamRestriction.maxBitsPerMbDenom = 1;
                    sps.vuiParams.bitstreamRestriction.log2MaxMvLengthHorizontal = 16;
                    sps.vuiParams.bitstreamRestriction.log2MaxMvLengthVertical = 16;
                    sps.vuiParams.bitstreamRestriction.numReorderFrames = 0;
                }
                else {
                    LimeLog.info("Patching bitstream restrictions");
                }

                // Some devices throw errors if maxDecFrameBuffering < numRefFrames
                sps.vuiParams.bitstreamRestriction.maxDecFrameBuffering = sps.numRefFrames;

                // log2_max_mv_length_horizontal and log2_max_mv_length_vertical are set to more
                // conservative values by GFE 2.5.11. We'll let those values stand.

                // If we need to hack this SPS to say we're baseline, do so now
                if (needsBaselineSpsHack) {
                    LimeLog.info("Hacking SPS to baseline");
                    sps.profileIdc = 66;
                    savedSps = sps;
                }

                // Patch the SPS constraint flags
                doProfileSpecificSpsPatching(sps);

                // The H264Utils.writeSPS function safely handles
                // Annex B NALUs (including NALUs with escape sequences)
                ByteBuffer escapedNalu = H264Utils.writeSPS(sps, decodeUnitLength);

                // Construct the patched SPS
                byte[] naluBuffer = new byte[startSeqLen + 1 + escapedNalu.limit()];
                System.arraycopy(decodeUnitData, 0, naluBuffer, 0, startSeqLen + 1);
                escapedNalu.get(naluBuffer, startSeqLen + 1, escapedNalu.limit());

                // Batch this to submit together with other CSD per AOSP docs
                spsBuffers.add(naluBuffer);
                return MoonBridge.DR_OK;
            }
            else if (decodeUnitType == MoonBridge.BUFFER_TYPE_VPS) {
                numVpsIn++;

                // Batch this to submit together with other CSD per AOSP docs
                byte[] naluBuffer = new byte[decodeUnitLength];
                System.arraycopy(decodeUnitData, 0, naluBuffer, 0, decodeUnitLength);
                vpsBuffers.add(naluBuffer);
                return MoonBridge.DR_OK;
            }
            // Only the HEVC SPS hits this path (H.264 is handled above)
            else if (decodeUnitType == MoonBridge.BUFFER_TYPE_SPS) {
                numSpsIn++;

                // Batch this to submit together with other CSD per AOSP docs
                byte[] naluBuffer = new byte[decodeUnitLength];
                System.arraycopy(decodeUnitData, 0, naluBuffer, 0, decodeUnitLength);
                spsBuffers.add(naluBuffer);
                return MoonBridge.DR_OK;
            }
            else if (decodeUnitType == MoonBridge.BUFFER_TYPE_PPS) {
                numPpsIn++;

                // Batch this to submit together with other CSD per AOSP docs
                byte[] naluBuffer = new byte[decodeUnitLength];
                System.arraycopy(decodeUnitData, 0, naluBuffer, 0, decodeUnitLength);
                ppsBuffers.add(naluBuffer);
                return MoonBridge.DR_OK;
            }
        }
        return MoonBridge.DR_OK;
    }

    // Everything between "the picture data of this frame is known" and "its bytes are in the input
    // buffer": separate CSD submission, statistics, input buffer, fused CSD, PTS and the oversize check.
    // Returns the position in nextInputBuffer where the picture data goes, or -1 when the caller has to
    // answer DR_NEED_IDR.
    private int prepareFrame(int decodeUnitLength, int frameType, char frameHostProcessingLatency,
                             long receiveTimeUs, long enqueueTimeUs) {
        boolean csdSubmittedForThisFrame = false;

        // IDR frames require special handling for CSD buffer submission
        if (frameType == MoonBridge.FRAME_TYPE_IDR) {
            if ((videoFormat & (MoonBridge.VIDEO_FORMAT_MASK_H264 | MoonBridge.VIDEO_FORMAT_MASK_H265)) != 0) {
                // If this is the first CSD blob or we aren't supporting fused IDR frames, we will
                // submit the CSD blob in a separate input buffer for each IDR frame.
                if (!submittedCsd || !fusedIdrFrame) {
                    if (!fetchNextInputBuffer()) {
                        return -1;
                    }

                    // Submit all CSD when we receive the first non-CSD blob in an IDR frame
                    for (byte[] vpsBuffer : vpsBuffers) {
                        nextInputBuffer.put(vpsBuffer);
                    }
                    for (byte[] spsBuffer : spsBuffers) {
                        nextInputBuffer.put(spsBuffer);
                    }
                    for (byte[] ppsBuffer : ppsBuffers) {
                        nextInputBuffer.put(ppsBuffer);
                    }

                    if (!queueNextInputBuffer(0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) {
                        return -1;
                    }

                    // Remember that we already submitted CSD for this frame, so we don't do it
                    // again in the fused IDR case below.
                    csdSubmittedForThisFrame = true;

                    // Remember that we submitted CSD globally for this MediaCodec instance
                    submittedCsd = true;

                    if (needsBaselineSpsHack) {
                        needsBaselineSpsHack = false;

                        if (!replaySps()) {
                            return -1;
                        }

                        LimeLog.info("SPS replay complete");
                    }
                }
            }
        }

        if (frameHostProcessingLatency != 0) {
            if (activeWindowVideoStats.minHostProcessingLatency != 0) {
                activeWindowVideoStats.minHostProcessingLatency = (char) Math.min(activeWindowVideoStats.minHostProcessingLatency, frameHostProcessingLatency);
            } else {
                activeWindowVideoStats.minHostProcessingLatency = frameHostProcessingLatency;
            }
            activeWindowVideoStats.framesWithHostProcessingLatency += 1;
        }
        activeWindowVideoStats.maxHostProcessingLatency = (char) Math.max(activeWindowVideoStats.maxHostProcessingLatency, frameHostProcessingLatency);
        activeWindowVideoStats.totalHostProcessingLatency += frameHostProcessingLatency;

        activeWindowVideoStats.totalFramesReceived++;
        activeWindowVideoStats.totalFrames++;

        // Count time from first packet received to enqueue time as receive time
        // We will count DU queue time as part of decoding, because it is directly
        // caused by a slow decoder.
        activeWindowVideoStats.totalTimeMs += (enqueueTimeUs - receiveTimeUs) / 1000;

        if (!fetchNextInputBuffer()) {
            return -1;
        }

        int codecFlags = 0;

        if (frameType == MoonBridge.FRAME_TYPE_IDR) {
            codecFlags |= MediaCodec.BUFFER_FLAG_SYNC_FRAME;

            // If we are using fused IDR frames, submit the CSD with each IDR frame
            if (fusedIdrFrame && !csdSubmittedForThisFrame) {
                for (byte[] vpsBuffer : vpsBuffers) {
                    nextInputBuffer.put(vpsBuffer);
                }
                for (byte[] spsBuffer : spsBuffers) {
                    nextInputBuffer.put(spsBuffer);
                }
                for (byte[] ppsBuffer : ppsBuffers) {
                    nextInputBuffer.put(ppsBuffer);
                }
            }
        }

        // Keep the PTS in moonlight-common-c's own clock domain (CLOCK_MONOTONIC_RAW); every latency
        // computation against it below uses MoonBridge.getMicroseconds(). Mixing it with uptimeMillis()
        // drifts by NTP slewing and produced bogus decode times.
        long timestampUs = enqueueTimeUs;
        if (timestampUs <= lastTimestampUs) {
            // We can't submit multiple buffers with the same timestamp
            // so bump it up by one before queuing
            timestampUs = lastTimestampUs + 1;
        }
        lastTimestampUs = timestampUs;

        // Latency test mode: frame sizes/intervals reveal the host's reaction, the PTS lets us match
        // the moment this frame is handed to the display surface
        com.limelight.utils.LatencyTester.onFrameReceived(decodeUnitLength, timestampUs);

        numFramesIn++;

        if (decodeUnitLength > nextInputBuffer.limit() - nextInputBuffer.position()) {
            // A frame larger than the codec's input buffer: drop it and ask the host for a fresh IDR frame
            // instead of ending the stream. The held input buffer is reused for the next unit, so
            // reset it (a fused IDR may already have put the parameter sets into it).
            oversizedDecodeUnits++;
            LimeLog.warning("Decode unit length " + decodeUnitLength + " too large for input buffer " +
                    nextInputBuffer.limit() + " (" + oversizedDecodeUnits + " so far), requesting IDR");
            nextInputBuffer.clear();
            if (oversizedDecodeUnits >= 30) {
                // The buffer never fits: report it the way upstream always did
                IllegalArgumentException exception = new IllegalArgumentException(
                        "Decode unit length "+decodeUnitLength+" too large for input buffer "+nextInputBuffer.limit());
                if (!reportedCrash) {
                    reportedCrash = true;
                    crashListener.notifyCrash(exception);
                }
                throw new RendererException(this, exception);
            }
            return -1;
        }

        pendingTimestampUs = timestampUs;
        pendingCodecFlags = codecFlags;
        pendingPicLength = decodeUnitLength;
        return nextInputBuffer.position();
    }

    private int commitFrame() {
        return queueNextInputBuffer(pendingTimestampUs, pendingCodecFlags) ? MoonBridge.DR_OK : MoonBridge.DR_NEED_IDR;
    }

    @Override
    public int submitDecodeUnit(byte[] decodeUnitData, int decodeUnitLength, int decodeUnitType,
                                int frameNumber, int frameType, char frameHostProcessingLatency,
                                long receiveTimeUs, long enqueueTimeUs) {
        if (!beginDecodeUnit(frameNumber, frameType)) {
            return MoonBridge.DR_OK;
        }

        if (frameType == MoonBridge.FRAME_TYPE_IDR && decodeUnitType != MoonBridge.BUFFER_TYPE_PICDATA) {
            return handleParameterSet(decodeUnitData, decodeUnitLength, decodeUnitType);
        }

        if (prepareFrame(decodeUnitLength, frameType, frameHostProcessingLatency, receiveTimeUs, enqueueTimeUs) < 0) {
            return MoonBridge.DR_NEED_IDR;
        }

        // byte[] path: the frame was copied into a Java array by native code, copy it again into the codec buffer
        nextInputBuffer.put(decodeUnitData, 0, decodeUnitLength);
        arrayCopiedFrames++;

        return commitFrame();
    }

    // Direct-copy path, step 1 (see callbacks.c): returns (generation << 32 | position) where native may write
    // picDataLength bytes, or one of the DR_PREPARE_* values
    @Override
    public long prepareDecodeUnit(int picDataLength, int frameNumber, int frameType, char frameHostProcessingLatency,
                                  long receiveTimeUs, long enqueueTimeUs) {
        if (!beginDecodeUnit(frameNumber, frameType)) {
            return MoonBridge.DR_PREPARE_SKIP;
        }

        // Obtain the buffer first: a non-direct buffer would switch the path off right here
        if (!fetchNextInputBuffer()) {
            return MoonBridge.DR_PREPARE_NEED_IDR;
        }
        if (!directCopyActive) {
            return MoonBridge.DR_PREPARE_FALLBACK;
        }

        int position = prepareFrame(picDataLength, frameType, frameHostProcessingLatency, receiveTimeUs, enqueueTimeUs);
        if (position < 0) {
            return MoonBridge.DR_PREPARE_NEED_IDR;
        }
        return ((long) (inputBufferGeneration & 0x7FFFFFFF) << 32) | position;
    }

    // Direct-copy path, step 2: native wrote the picture data (fallbackData == null) or hands it over as a
    // byte[] after a missed buffer hand-off
    @Override
    public int commitDecodeUnit(byte[] fallbackData, int length) {
        if (nextInputBuffer == null || length != pendingPicLength) {
            if (nextInputBuffer != null) {
                nextInputBuffer.clear();
            }
            return MoonBridge.DR_NEED_IDR;
        }
        if (fallbackData != null) {
            nextInputBuffer.put(fallbackData, 0, length);
            arrayCopiedFrames++;
        } else {
            nextInputBuffer.position(nextInputBuffer.position() + length);
            directCopiedFrames++;
        }
        return commitFrame();
    }

    private boolean replaySps() {
        if (!fetchNextInputBuffer()) {
            return false;
        }

        // Write the Annex B header
        nextInputBuffer.put(new byte[]{0x00, 0x00, 0x00, 0x01, 0x67});

        // Switch the H264 profile back to high
        savedSps.profileIdc = 100;

        // Patch the SPS constraint flags
        doProfileSpecificSpsPatching(savedSps);

        // The H264Utils.writeSPS function safely handles
        // Annex B NALUs (including NALUs with escape sequences)
        ByteBuffer escapedNalu = H264Utils.writeSPS(savedSps, 128);
        nextInputBuffer.put(escapedNalu);

        // No need for the SPS anymore
        savedSps = null;

        // Queue the new SPS
        return queueNextInputBuffer(0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
    }

    @Override
    public int getCapabilities() {
        int capabilities = 0;

        // Request the optimal number of slices per frame for this decoder
        capabilities |= MoonBridge.CAPABILITY_SLICES_PER_FRAME(optimalSlicesPerFrame);

        // Enable reference frame invalidation on supported hardware
        if (refFrameInvalidationAvc) {
            capabilities |= MoonBridge.CAPABILITY_REFERENCE_FRAME_INVALIDATION_AVC;
        }
        if (refFrameInvalidationHevc) {
            capabilities |= MoonBridge.CAPABILITY_REFERENCE_FRAME_INVALIDATION_HEVC;
        }
        if (refFrameInvalidationAv1) {
            capabilities |= MoonBridge.CAPABILITY_REFERENCE_FRAME_INVALIDATION_AV1;
        }

        // Enable direct submit on supported hardware
        if (directSubmit) {
            capabilities |= MoonBridge.CAPABILITY_DIRECT_SUBMIT;
        }

        return capabilities;
    }

    public int getAverageEndToEndLatency() {
        if (globalVideoStats.totalFramesReceived == 0) {
            return 0;
        }
        return (int)(globalVideoStats.totalTimeMs / globalVideoStats.totalFramesReceived);
    }

    public boolean presentTrackingStoppedEarly() {
        return presentStopLogged;
    }

    public int getPresentedFrames() {
        return globalVideoStats.framesPresented;
    }

    public int getAveragePresentLatency() {
        if (globalVideoStats.framesPresented == 0) {
            return 0;
        }
        return (int)(globalVideoStats.presentTimeMs / globalVideoStats.framesPresented);
    }

    public int getMaxPresentLatency() {
        return (int)globalVideoStats.maxPresentTimeMs;
    }

    public int getAverageDecoderLatency() {
        if (globalVideoStats.totalFramesReceived == 0) {
            return 0;
        }
        return (int)(globalVideoStats.decoderTimeMs / globalVideoStats.totalFramesReceived);
    }

    public Boolean performanceWasTracked() {
        return minDecodeTime < Float.MAX_VALUE;
    }

    @SuppressLint("DefaultLocale")
    public String getMinDecoderLatency() {
        return String.format("%1$.2f", minDecodeTime);
    }

    public String getMinDecoderLatencyFullLog() {
        return minDecodeTimeFullLog;
    }

    static class DecoderHungException extends RuntimeException {
        private int hangTimeMs;

        DecoderHungException(int hangTimeMs) {
            this.hangTimeMs = hangTimeMs;
        }

        public String toString() {
            String str = "";

            str += "Hang time: "+hangTimeMs+" ms"+ RendererException.DELIMITER;
            str += super.toString();

            return str;
        }
    }

    static class RendererException extends RuntimeException {
        private static final long serialVersionUID = 8985937536997012406L;
        protected static final String DELIMITER = BuildConfig.DEBUG ? "\n" : " | ";

        private String text;

        RendererException(MediaCodecDecoderRenderer renderer, Exception e) {
            this.text = generateText(renderer, e);
        }

        public String toString() {
            return text;
        }

        private String generateText(MediaCodecDecoderRenderer renderer, Exception originalException) {
            String str;

            if (renderer.numVpsIn == 0 && renderer.numSpsIn == 0 && renderer.numPpsIn == 0) {
                str = "PreSPSError";
            }
            else if (renderer.numSpsIn > 0 && renderer.numPpsIn == 0) {
                str = "PrePPSError";
            }
            else if (renderer.numPpsIn > 0 && renderer.numFramesIn == 0) {
                str = "PreIFrameError";
            }
            else if (renderer.numFramesIn > 0 && renderer.outputFormat == null) {
                str = "PreOutputConfigError";
            }
            else if (renderer.outputFormat != null && renderer.numFramesOut == 0) {
                str = "PreOutputError";
            }
            else if (renderer.numFramesOut <= renderer.refreshRate * 30) {
                str = "EarlyOutputError";
            }
            else {
                str = "ErrorWhileStreaming";
            }

            str += "Format: "+String.format("%x", renderer.videoFormat)+DELIMITER;
            str += "AVC Decoder: "+((renderer.avcDecoder != null) ? renderer.avcDecoder.getName():"(none)")+DELIMITER;
            str += "HEVC Decoder: "+((renderer.hevcDecoder != null) ? renderer.hevcDecoder.getName():"(none)")+DELIMITER;
            str += "AV1 Decoder: "+((renderer.av1Decoder != null) ? renderer.av1Decoder.getName():"(none)")+DELIMITER;
            if (renderer.avcDecoder != null) {
                Range<Integer> avcWidthRange = renderer.avcDecoder.getCapabilitiesForType("video/avc").getVideoCapabilities().getSupportedWidths();
                str += "AVC supported width range: "+avcWidthRange+DELIMITER;
                try {
                    Range<Double> avcFpsRange = renderer.avcDecoder.getCapabilitiesForType("video/avc").getVideoCapabilities().getAchievableFrameRatesFor(renderer.initialWidth, renderer.initialHeight);
                    str += "AVC achievable FPS range: "+avcFpsRange+DELIMITER;
                } catch (IllegalArgumentException e) {
                    str += "AVC achievable FPS range: UNSUPPORTED!"+DELIMITER;
                }
            }
            if (renderer.hevcDecoder != null) {
                Range<Integer> hevcWidthRange = renderer.hevcDecoder.getCapabilitiesForType("video/hevc").getVideoCapabilities().getSupportedWidths();
                str += "HEVC supported width range: "+hevcWidthRange+DELIMITER;
                try {
                    Range<Double> hevcFpsRange = renderer.hevcDecoder.getCapabilitiesForType("video/hevc").getVideoCapabilities().getAchievableFrameRatesFor(renderer.initialWidth, renderer.initialHeight);
                    str += "HEVC achievable FPS range: " + hevcFpsRange + DELIMITER;
                } catch (IllegalArgumentException e) {
                    str += "HEVC achievable FPS range: UNSUPPORTED!"+DELIMITER;
                }
            }
            if (renderer.av1Decoder != null) {
                Range<Integer> av1WidthRange = renderer.av1Decoder.getCapabilitiesForType("video/av01").getVideoCapabilities().getSupportedWidths();
                str += "AV1 supported width range: "+av1WidthRange+DELIMITER;
                try {
                    Range<Double> av1FpsRange = renderer.av1Decoder.getCapabilitiesForType("video/av01").getVideoCapabilities().getAchievableFrameRatesFor(renderer.initialWidth, renderer.initialHeight);
                    str += "AV1 achievable FPS range: " + av1FpsRange + DELIMITER;
                } catch (IllegalArgumentException e) {
                    str += "AV1 achievable FPS range: UNSUPPORTED!"+DELIMITER;
                }
            }
            str += "Configured format: "+renderer.configuredFormat+DELIMITER;
            str += "Input format: "+renderer.inputFormat+DELIMITER;
            str += "Output format: "+renderer.outputFormat+DELIMITER;
            str += "Adaptive playback: "+renderer.adaptivePlayback+DELIMITER;
            str += "GL Renderer: "+renderer.glRenderer+DELIMITER;
            //str += "Build fingerprint: "+Build.FINGERPRINT+DELIMITER;
            str += "SOC: "+Build.SOC_MANUFACTURER+" - "+Build.SOC_MODEL+DELIMITER;
            str += "Performance class: "+Build.VERSION.MEDIA_PERFORMANCE_CLASS+DELIMITER;
            /*str += "Vendor params: ";
            List<String> params = renderer.videoDecoder.getSupportedVendorParameters();
            if (params.isEmpty()) {
                str += "NONE";
            }
            else {
                for (String param : params) {
                    str += param + " ";
                }
            }
            str += DELIMITER;*/
            str += "Consecutive crashes: "+renderer.consecutiveCrashCount+DELIMITER;
            str += "RFI active: "+renderer.refFrameInvalidationActive+DELIMITER;
            str += "Using modern SPS patching: "+(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)+DELIMITER;
            str += "Fused IDR frames: "+renderer.fusedIdrFrame+DELIMITER;
            str += "Direct copy: "+renderer.directCopyActive+" ("+renderer.directCopiedFrames+" frames), async codec: "+renderer.asyncMode+DELIMITER;
            str += "Video dimensions: "+renderer.initialWidth+"x"+renderer.initialHeight+DELIMITER;
            str += "FPS target: "+renderer.refreshRate+DELIMITER;
            str += "Bitrate: "+renderer.prefs.bitrate+" Kbps"+DELIMITER;
            str += "CSD stats: "+renderer.numVpsIn+", "+renderer.numSpsIn+", "+renderer.numPpsIn+DELIMITER;
            str += "Frames in-out: "+renderer.numFramesIn+", "+renderer.numFramesOut+DELIMITER;
            str += "Total frames received: "+renderer.globalVideoStats.totalFramesReceived+DELIMITER;
            str += "Total frames rendered: "+renderer.globalVideoStats.totalFramesRendered+DELIMITER;
            str += "Frame losses: "+renderer.globalVideoStats.framesLost+" in "+renderer.globalVideoStats.frameLossEvents+" loss events"+DELIMITER;
            str += "Average end-to-end client latency: "+renderer.getAverageEndToEndLatency()+"ms"+DELIMITER;
            str += "Average hardware decoder latency: "+renderer.getAverageDecoderLatency()+"ms"+DELIMITER;
            str += "Frame pacing mode: "+renderer.prefs.framePacing+DELIMITER;

            if (originalException instanceof CodecException) {
                CodecException ce = (CodecException) originalException;

                str += "Diagnostic Info: "+ce.getDiagnosticInfo()+DELIMITER;
                str += "Recoverable: "+ce.isRecoverable()+DELIMITER;
                str += "Transient: "+ce.isTransient()+DELIMITER;

                str += "Codec Error Code: "+ce.getErrorCode()+DELIMITER;
            }

            str += originalException.toString();

            return str;
        }
    }

}
