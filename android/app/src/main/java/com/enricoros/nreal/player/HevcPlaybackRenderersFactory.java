package com.enricoros.nreal.player;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.view.Surface;

import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.exoplayer.DecoderReuseEvaluation;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.exoplayer.mediacodec.SynchronousMediaCodecAdapter;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;

import com.enricoros.nreal.AppLog;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;

/** Uses the second VR texture for HEVC files on supported Qualcomm decoders. */
@androidx.annotation.OptIn(markerClass = {
    androidx.media3.common.util.UnstableApi.class, androidx.media3.common.util.ExperimentalApi.class})
public final class HevcPlaybackRenderersFactory extends DefaultRenderersFactory {
  private static final long ACCELERATED_HEVC_LATE_THRESHOLD_US = -30_000L;

  public static final class Surfaces {
    private final Surface[] laneSurfaces = new Surface[3];
    private volatile Runnable frameLatchWakeup;
    private volatile boolean scheduledMode;
    private volatile ProgressiveLoopSource continuousLoop;
    private volatile GpuLoopCache continuousPrefix;
    private volatile java.util.function.Function<Format, GpuLoopCache> continuousCacheFactory;
    private long nextContinuousCacheAttemptMs;
    private boolean triedSizedPrefix;
    private Format continuousCacheFormat;
    private long openingReleaseNs;
    private long openingPositionUs;
    private android.media.MediaFormat openingOutput;
    private volatile long loopStreamOffsetUs;
    private volatile long lastLoopSubmittedUs = Long.MIN_VALUE;
    private final VideoFrameSchedule scheduledFrames = new VideoFrameSchedule();

    public synchronized void set(int index, Surface surface) {
      if (index >= 0 && index < laneSurfaces.length) {
        laneSurfaces[index] = surface;
      }
    }

    public synchronized Surface[] additionalFor(Surface surface) {
      if (laneSurfaces[0] != surface) {
        return new Surface[0];
      }
      ArrayList<Surface> additional = new ArrayList<>(2);
      for (int i = 1; i < laneSurfaces.length; i++) {
        Surface candidate = laneSurfaces[i];
        if (candidate != null && candidate.isValid()) {
          additional.add(candidate);
        }
      }
      return additional.toArray(new Surface[0]);
    }

    public void frameLatched() {
      Runnable wakeup = frameLatchWakeup;
      if (wakeup != null) {
        wakeup.run();
      }
    }

    public void setFrameLatchWakeup(Runnable wakeup) {
      frameLatchWakeup = wakeup;
    }

    public void setScheduledMode(boolean scheduledMode) {
      this.scheduledMode = scheduledMode;
      if (!scheduledMode) {
        clearScheduledFrames();
      }
    }

    public boolean isScheduledMode() {
      return scheduledMode;
    }

    public void setContinuousLoop(ProgressiveLoopSource source) {
      continuousLoop = source;
      openingReleaseNs = 0;
      openingOutput = null;
      lastLoopSubmittedUs = Long.MIN_VALUE;
      if (source == null) {
        continuousPrefix = null;
        continuousCacheFactory = null;
        nextContinuousCacheAttemptMs = 0;
        triedSizedPrefix = false;
        continuousCacheFormat = null;
      }
    }

    public void setContinuousCacheFactory(java.util.function.Function<Format, GpuLoopCache> factory) {
      continuousCacheFactory = factory;
    }

    private void ensureContinuousCache(Format format) {
      continuousCacheFormat = format;
      java.util.function.Function<Format, GpuLoopCache> factory = continuousCacheFactory;
      if (continuousPrefix != null || continuousLoop == null || continuousLoop.isOpening() || factory == null) return;
      // A warm accelerated entry starts at a later IDR. Its first chance
      // to capture the prefix is the next cycle, after the opening is freed.
      if (continuousLoop.awaitingOpeningRelease()) return;
      if (MimeTypes.VIDEO_H264.equals(format.sampleMimeType) && continuousLoop.durationUs() > 4_000_000L
          && !continuousLoop.hasLongPreroll()) return;
      long now = SystemClock.elapsedRealtime();
      boolean havePlan = continuousLoop.decodedPrefixPlan() != null
          || (continuousLoop.durationUs() <= 1_000_000L && continuousLoop.hasRetainedVideo());
      if (now < nextContinuousCacheAttemptMs && (!havePlan || triedSizedPrefix)) return;
      triedSizedPrefix = havePlan;
      // The outgoing 8K codecs release their surfaces asynchronously.
      // Retry while the recorded opening still covers the first traversal.
      boolean waitingForMemory = continuousLoop.durationUs() <= 1_000_000L
          && (isExtremeBitrateHevc(format) || isMain10Hevc(format)) && !havePlan;
      nextContinuousCacheAttemptMs = now + (waitingForMemory ? 100L : 1000L);
      continuousPrefix = factory.apply(format);
      if (continuousPrefix != null && openingReleaseNs != 0) {
        // The spare player rendered one paused picture before the end time was known.
        continuousPrefix.seedOpening(openingPositionUs, openingReleaseNs, format, openingOutput);
        openingReleaseNs = 0;
        openingOutput = null;
      }
    }

    public long lastLoopSubmittedUs() {
      return lastLoopSubmittedUs;
    }

    private void publishLoopFrame(long rendererPts, long releaseNs, Format format,
        android.media.MediaFormat mediaFormat) {
      ProgressiveLoopSource source = continuousLoop;
      if (source == null) return;
      long position = rendererPts - loopStreamOffsetUs;
      lastLoopSubmittedUs = position;
      if (source.isOpening()) {
        openingReleaseNs = releaseNs;
        openingPositionUs = position;
        openingOutput = mediaFormat;
      }
      GpuLoopCache cache = continuousPrefix;
      if (cache != null && cache.isRetainedPrefix()) cache.noteLiveFrame(position, releaseNs);
      if (cache != null && !cache.complete && mediaFormat != null) {
        cache.onVideoFrameAboutToBeRendered(Math.floorMod(position, source.durationUs()),
            releaseNs, format, mediaFormat);
      }
    }

    private boolean isHiddenLoopPicture(long rendererPts) {
      ProgressiveLoopSource source = continuousLoop;
      return source != null && source.isHidden(rendererPts - loopStreamOffsetUs);
    }

    private long loopGopBoundaryUs(long rendererPts) {
      ProgressiveLoopSource source = continuousLoop;
      return source == null ? rendererPts
          : source.gopBoundaryUs(rendererPts - loopStreamOffsetUs) + loopStreamOffsetUs;
    }

    private boolean needsLoopPrefixPicture(long rendererPts) {
      GpuLoopCache prefix = continuousPrefix;
      if (prefix != null && prefix.isRetainedPrefix() && continuousLoop.usesReferencePrefix()) {
        // Only protect frames the validated plan actually needs. In particular,
        // never turn a reference-only stream back into full-rate decode.
        return !prefix.needsExpectedFrames() && continuousLoop.constrainedOpeningPrefix()
            && prefix.needsCapture(rendererPts - loopStreamOffsetUs);
      }
      return prefix != null && (!isHiddenLoopPicture(rendererPts) || isCachePreroll(rendererPts))
          && prefix.needsPrefixPicture(rendererPts - loopStreamOffsetUs);
    }

    private boolean isCachePreroll(long rendererPts) {
      ProgressiveLoopSource loop = continuousLoop;
      GpuLoopCache prefix = continuousPrefix;
      long position = rendererPts - loopStreamOffsetUs;
      return loop != null && prefix != null
          && position >= 0 && (position & 1L) == 0 && loop.isHidden(position)
          && prefix.needsPrefixPicture(position);
    }

    public synchronized void scheduleFrame(int lane, long targetTimeNs) {
      scheduleFrame(lane, targetTimeNs, false);
    }

    private synchronized void scheduleFrame(int lane, long targetTimeNs, boolean captureOnly) {
      scheduledFrames.add(lane, targetTimeNs, captureOnly);
    }

    private synchronized void updateLoopClock(long positionUs, long nowNs, float speed, boolean started) {
      scheduledFrames.updateLoopClock(positionUs, nowNs, speed, started);
    }

    private synchronized void stopLoopClock(long nowNs) {
      scheduledFrames.stopLoopClock(nowNs);
    }

    private synchronized void scheduleLoopFrame(int lane, long mediaPtsUs, long positionUs,
        long nowNs, float speed) {
      scheduledFrames.addLoopFrame(lane, mediaPtsUs, positionUs, nowNs, speed);
    }

    private synchronized boolean loopClockRunning() {
      return scheduledFrames.clockRunning();
    }

    public synchronized boolean peekScheduledCaptureOnly() {
      VideoFrameSchedule.Frame frame = scheduledFrames.peek();
      return frame != null && frame.captureOnly;
    }

    public synchronized int peekScheduledLane() {
      VideoFrameSchedule.Frame frame = scheduledFrames.peek();
      return frame == null ? -1 : frame.lane;
    }

    public synchronized long peekScheduledTargetTimeNs() {
      VideoFrameSchedule.Frame frame = scheduledFrames.peek();
      return frame == null ? Long.MIN_VALUE : frame.targetTimeNs;
    }

    public synchronized int scheduledFrameCount() {
      return scheduledFrames.size();
    }

    public synchronized void consumeScheduledLane(int lane) {
      if (scheduledFrames.consume(lane)) {
        notifyAll();
      }
    }

    public synchronized void clearScheduledFrames() {
      scheduledFrames.clear();
      notifyAll();
    }
  }

  private final Surfaces surfaces;
  private final boolean acceleratedPlayback;

  public HevcPlaybackRenderersFactory(
      Context context, Surfaces surfaces, boolean acceleratedPlayback) {
    super(context);
    this.surfaces = surfaces;
    this.acceleratedPlayback = acceleratedPlayback;
    surfaces.setScheduledMode(false);
    // Stable 1.0x playback also relied on asynchronous codec queueing for the extreme 8K path.
    // Keep this enabled for every player; only the dual-decoder/scheduled behavior is gated below.
    forceEnableMediaCodecAsynchronousQueueing();
  }

  private static boolean isDemandingHevc(Format format) {
    return MimeTypes.VIDEO_H265.equals(format.sampleMimeType)
        && format.width > 0
        && format.height > 0
        && format.frameRate >= 50f
        && (long) format.width * format.height >= 24_000_000L;
  }

  private static boolean isExtremeBitrateHevc(Format format) {
    return isDemandingHevc(format)
        && Math.max(format.averageBitrate, format.peakBitrate) > 160_000_000;
  }

  private static boolean isMain10Hevc(Format format) {
    if (!MimeTypes.VIDEO_H265.equals(format.sampleMimeType)) {
      return false;
    }
    if (format.colorInfo != null
        && (format.colorInfo.lumaBitdepth > 8 || format.colorInfo.chromaBitdepth > 8)) {
      return true;
    }
    String codecs = format.codecs;
    return codecs != null && (codecs.startsWith("hvc1.2.") || codecs.startsWith("hev1.2."));
  }

  private boolean needsParallelDecode(Format format) {
    ProgressiveLoopSource loop = surfaces.continuousLoop;
    // A subsecond interval is replayed by GL. Keep one decoder parked
    // at its exit so there is no second lane queued several passes ahead.
    if (isExtremeBitrateHevc(format))
      return acceleratedPlayback || loop == null || loop.durationUs() > 1_000_000L;
    if (!acceleratedPlayback && loop != null && MimeTypes.VIDEO_H265.equals(format.sampleMimeType)
        && format.frameRate >= 50f && loop.needsParallelPreroll() && loop.hasLongSeekPreroll()) return true;
    // At 8K60 x 1.5 a single decoder has no spare time for the hidden
    // pictures before A. Decode the next GOP concurrently with the tail.
    return acceleratedPlayback && loop != null && loop.needsStreamingPreroll()
        && isDemandingHevc(format) && !isMain10Hevc(format)
        && Math.max(format.averageBitrate, format.peakBitrate) < ParallelHevcAdapter.EXTREME_BITRATE_BPS;
  }

  private static MediaCodecInfo parallelCodecInfo(MediaCodecInfo fallback) {
    try {
      for (MediaCodecInfo info : MediaCodecUtil.getDecoderInfos(MimeTypes.VIDEO_H265, false, false)) {
        if ("c2.qti.hevc.decoder.low_latency".equals(info.name)) {
          return info;
        }
      }
    } catch (MediaCodecUtil.DecoderQueryException error) {
      AppLog.w("ParallelHevc", "Could not query low-latency HEVC decoder", error);
    }
    return fallback;
  }

  @Override
  protected MediaCodecAdapter.Factory getCodecAdapterFactory() {
    MediaCodecAdapter.Factory standard = super.getCodecAdapterFactory();
    MediaCodecAdapter.Factory parallel = new SynchronousMediaCodecAdapter.Factory();
    return configuration -> {
      if (configuration.format.sampleMimeType != null
          && configuration.format.sampleMimeType.startsWith("video/")) {
        surfaces.ensureContinuousCache(configuration.format);
      }
      Surface[] additionalSurfaces = surfaces.additionalFor(configuration.surface);
      if (needsParallelDecode(configuration.format) && configuration.crypto == null
          && "c2.qti.hevc.decoder".equals(configuration.codecInfo.name)
          && additionalSurfaces.length > 0) {
        MediaCodecInfo codecInfo = parallelCodecInfo(configuration.codecInfo);
        MediaCodecAdapter.Configuration parallelConfiguration = configuration;
        if (codecInfo != configuration.codecInfo) {
          parallelConfiguration = MediaCodecAdapter.Configuration.createForVideoDecoding(
              codecInfo,
              configuration.mediaFormat,
              configuration.format,
              configuration.surface,
              null);
        }
        for (int additionalCount = additionalSurfaces.length;
            additionalCount >= 1;
            additionalCount--) {
          Surface[] selectedAdditionalSurfaces = new Surface[additionalCount];
          System.arraycopy(
              additionalSurfaces, 0, selectedAdditionalSurfaces, 0, additionalCount);
          try {
            MediaCodecAdapter adapter = new ParallelHevcAdapter(
                parallelConfiguration, selectedAdditionalSurfaces, parallel,
                surfaces::isHiddenLoopPicture,
                () -> surfaces.continuousLoop != null, surfaces::loopGopBoundaryUs,
                surfaces::needsLoopPrefixPicture);
            surfaces.setScheduledMode(acceleratedPlayback || surfaces.continuousLoop != null);
            AppLog.i("ParallelHevc", "Using " + (additionalCount + 1)
                + " decoders for HEVC samples: " + codecInfo.name);
            return adapter;
          } catch (IOException | RuntimeException error) {
            AppLog.w("ParallelHevc", "Could not create " + (additionalCount + 1)
                + " HEVC decoder lanes; trying fewer", error);
          }
        }
        surfaces.setScheduledMode(false);
      }
      if (surfaces.continuousLoop != null
          && configuration.format.sampleMimeType != null
          && configuration.format.sampleMimeType.startsWith("video/")) {
        // A single decoder without a decoded-frame cache has no lane to merge.
        // Keep Media3's ordinary surface scheduling for this case.
        surfaces.setScheduledMode(surfaces.continuousLoop.isOpening()
            || (surfaces.continuousLoop.durationUs() <= 1_000_000L
                && isExtremeBitrateHevc(configuration.format))
            || MimeTypes.VIDEO_H264.equals(configuration.format.sampleMimeType)
            || (MimeTypes.VIDEO_AV1.equals(configuration.format.sampleMimeType)
                && surfaces.continuousPrefix != null)
            // Re-enabling inside a loop must capture A during hidden preroll.
            // The scheduled path marks those pictures as capture-only.
            || (surfaces.continuousPrefix != null && (!surfaces.continuousPrefix.isRetainedPrefix()
                || surfaces.continuousLoop.startsInsideRetainedInterval())));
      }
      return standard.createAdapter(configuration);
    };
  }

  @Override
  protected void buildVideoRenderers(Context context, int extensionMode,
      MediaCodecSelector selector, boolean fallback, Handler handler,
      VideoRendererEventListener listener, long joiningTimeMs, ArrayList<Renderer> out) {
    MediaCodecVideoRenderer.Builder builder = new MediaCodecVideoRenderer.Builder(context)
        .setCodecAdapterFactory(getCodecAdapterFactory())
        .setMediaCodecSelector(selector)
        .setEnableDecoderFallback(fallback)
        .setAllowedJoiningTimeMs(joiningTimeMs)
        .setEventHandler(handler)
        .setEventListener(listener)
        .setMaxDroppedFramesToNotify(30);
    // Every input timestamp must have an output, including preroll before a precise seek.
    if (Build.VERSION.SDK_INT >= 34) builder.experimentalSetEnableMediaCodecBufferDecodeOnlyFlag(false);
    out.add(new VideoRenderer(builder, surfaces, acceleratedPlayback));
  }

  @Override
  protected AudioSink buildAudioSink(Context context, boolean floatOutput, boolean playbackParams) {
    ProgressiveLoopSource source = surfaces.continuousLoop;
    if (source == null || (!source.isOpening() && source.durationUs() > 1_000_000L))
      return super.buildAudioSink(context, floatOutput, playbackParams);
    return new DefaultAudioSink.Builder(context)
        .setEnableFloatOutput(floatOutput)
        .setEnableAudioTrackPlaybackParams(playbackParams)
        .setAudioTrackBufferSizeProvider((minimum, encoding, mode, frameSize, rate, bitrate, speed) -> {
          int normal = DefaultAudioSink.AudioTrackBufferSizeProvider.DEFAULT.getBufferSizeInBytes(
              minimum, encoding, mode, frameSize, rate, bitrate, speed);
          if (frameSize <= 0 || rate <= 0) return normal;
          int target = Math.max(minimum, rate / 20 * frameSize);
          return Math.min(normal, ((target + frameSize - 1) / frameSize) * frameSize);
        }).build();
  }

  @Override
  protected void buildAudioRenderers(
      Context context,
      int extensionMode,
      MediaCodecSelector selector,
      boolean fallback,
      AudioSink audioSink,
      Handler handler,
      AudioRendererEventListener listener,
      ArrayList<Renderer> out) {
    if (!acceleratedPlayback && surfaces.continuousLoop == null) {
      super.buildAudioRenderers(
          context, extensionMode, selector, fallback, audioSink, handler, listener, out);
      return;
    }
    out.add(new PlaybackAudioRenderer(
        context,
        getCodecAdapterFactory(),
        selector,
        fallback,
        audioSink,
        handler,
        listener,
        surfaces,
        acceleratedPlayback));
  }

  private static final class PlaybackAudioRenderer extends MediaCodecAudioRenderer {
    private boolean startedReady;
    private final Surfaces surfaces;
    private final boolean accelerated;
    private long trimmedTag = Long.MIN_VALUE;
    private long trimmedPresentationUs;
    private long writtenUntilUs = Long.MIN_VALUE;
    private long trimmedEndUs;
    private final LoopAudioTrim audioTrim = new LoopAudioTrim();

    PlaybackAudioRenderer(
        Context context,
        MediaCodecAdapter.Factory codecAdapterFactory,
        MediaCodecSelector selector,
        boolean fallback,
        AudioSink audioSink,
        Handler handler,
        AudioRendererEventListener listener, Surfaces surfaces, boolean accelerated) {
      super(context, codecAdapterFactory, selector, fallback, handler, listener, audioSink);
      this.surfaces = surfaces;
      this.accelerated = accelerated;
    }

    @Override
    public boolean isReady() {
      boolean ready = super.isReady();
      if (ready) {
        startedReady = true;
      }
      return ready || (accelerated && startedReady && getState() == Renderer.STATE_STARTED && !isEnded());
    }

    @Override
    protected boolean shouldUseBypass(Format format) {
      return surfaces.continuousLoop == null
          && super.shouldUseBypass(format);
    }

    @Override
    protected void onPositionReset(
        long positionUs, boolean joining, boolean sampleStreamIsResetToKeyFrame)
        throws ExoPlaybackException {
      startedReady = false;
      trimmedTag = Long.MIN_VALUE;
      audioTrim.reset();
      writtenUntilUs = Long.MIN_VALUE;
      super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame);
    }

    @Override
    protected boolean processOutputBuffer(long positionUs, long elapsedRealtimeUs,
        MediaCodecAdapter codec, ByteBuffer buffer, int bufferIndex, int bufferFlags,
        int sampleCount, long bufferPresentationTimeUs, boolean isDecodeOnlyBuffer,
        boolean isLastBuffer, Format format) throws ExoPlaybackException {
      ProgressiveLoopSource loop = surfaces.continuousLoop;
      if (loop == null || buffer == null || codec == null) {
        return super.processOutputBuffer(positionUs, elapsedRealtimeUs, codec, buffer,
            bufferIndex, bufferFlags, sampleCount, bufferPresentationTimeUs, isDecodeOnlyBuffer,
            isLastBuffer, format);
      }
      ProgressiveLoopSource source = loop;
      long offsetUs = getOutputStreamOffsetUs();
      long tag = bufferPresentationTimeUs - offsetUs;
      ProgressiveLoopSource.AudioSlice slice = source.audioSlice(tag);
      if (slice != null && source.discardedAudioCycle(slice.cycle) && trimmedTag != tag) {
        source.releaseAudioSlice(tag);
        codec.releaseOutputBuffer(bufferIndex, false);
        decoderCounters.skippedOutputBufferCount += sampleCount;
        return true;
      }
      if (slice == null && (writtenUntilUs <= tag || tag < source.endOfReplayUs())) {
        // Codec configuration outputs are not ordinary compressed samples.
        if (source.endOfReplayUs() == Long.MAX_VALUE
            && (bufferFlags & android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
          AppLog.w("ProgressiveLoop", "Missing audio slice for output tag " + tag);
        }
        return super.processOutputBuffer(positionUs, elapsedRealtimeUs, codec, buffer,
            bufferIndex, bufferFlags, sampleCount, bufferPresentationTimeUs, isDecodeOnlyBuffer,
            isLastBuffer, format);
      }
      if (trimmedTag != tag) {
        android.media.MediaFormat pcm = getCodecOutputMediaFormat();
        int rate = pcm.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE, format.sampleRate);
        int channels = pcm.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT, format.channelCount);
        int encoding = pcm.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING,
            androidx.media3.common.C.ENCODING_PCM_16BIT);
        int frameBytes = androidx.media3.common.util.Util.getPcmFrameSize(encoding, channels);
        int frames = buffer.remaining() / frameBytes;
        // The hardware may already own the end of one PCM block. Do not
        // submit overlapping samples or reset the audio clock at the splice.
        LoopAudioTrim.Slice trim;
        if (slice == null) {
          int overlap = (int) Math.min(frames, LoopAudioTrim.frameAt(writtenUntilUs - tag, rate));
          trim = new LoopAudioTrim.Slice(overlap, frames - overlap, writtenUntilUs);
        } else {
          trim = audioTrim.trim(slice.cycle, source.durationUs(),
              slice.relativeUs, slice.seekFloorUs, rate, frames, source.isLastCycle(slice.cycle));
        }
        if (trim.frameCount == 0) {
          codec.releaseOutputBuffer(bufferIndex, false);
          decoderCounters.skippedOutputBufferCount += sampleCount;
          source.releaseAudioSlice(tag);
          return true;
        }
        int originalPosition = buffer.position();
        buffer.limit(originalPosition + (trim.firstFrame + trim.frameCount) * frameBytes);
        buffer.position(originalPosition + trim.firstFrame * frameBytes);
        trimmedEndUs = trim.presentationUs + LoopAudioTrim.timeAt(trim.frameCount, rate);
        trimmedPresentationUs = offsetUs + trim.presentationUs;
        trimmedTag = tag;
      }
      boolean consumed = super.processOutputBuffer(positionUs, elapsedRealtimeUs, codec, buffer,
          bufferIndex, bufferFlags, sampleCount, trimmedPresentationUs, false, isLastBuffer, format);
      if (consumed) {
        writtenUntilUs = trimmedEndUs;
        source.releaseAudioSlice(tag);
        trimmedTag = Long.MIN_VALUE;
      }
      return consumed;
    }
  }

  private static final class VideoRenderer extends MediaCodecVideoRenderer {
    private static final int PARALLEL_MAX_SCHEDULED_FRAMES = 1;
    private static final long PARALLEL_MAX_PRESENTATION_LAG_US = 120_000L;

    private long parallelAnchorPtsUs = Long.MIN_VALUE;
    private long parallelAnchorRealtimeNs;
    private long parallelLastPtsUs = Long.MIN_VALUE;
    private long lastCatchUpUs = Long.MIN_VALUE;
    private float parallelAnchorSpeed = 1f;
    private boolean preserveLateHevcFrames;
    private boolean loopSeekFrameSubmitted;
    private boolean usingDecodedLoop;
    private Format ordinaryLoopOutputFormat;
    private long prefixCapturePendingNs = Long.MIN_VALUE;
    private long dropStatsStartMs;
    private int outputFrames;
    private int outputDropFrames;
    private int keyframeCatchups;
    private int forcedOutputFrames;
    private int lateOutputChecks;
    private long worstLateOutputUs;
    private final Surfaces surfaces;
    private final boolean scheduledParallelPlayback;

    VideoRenderer(Builder builder, Surfaces surfaces, boolean scheduledParallelPlayback) {
      super(builder);
      // Bound bursts of retained input so the audio renderer and frame deadlines
      // still get serviced when an entire traversal is already readable.
      if (surfaces.continuousLoop != null) setRenderTimeLimitMs(5);
      this.surfaces = surfaces;
      this.scheduledParallelPlayback = scheduledParallelPlayback;
      surfaces.setFrameLatchWakeup(() -> {
        Renderer.WakeupListener wakeup = getWakeupListener();
        if (wakeup != null) {
          wakeup.onWakeup();
        }
      });
    }

    @Override
    public void render(long positionUs, long elapsedRealtimeUs) throws ExoPlaybackException {
      ProgressiveLoopSource loop = surfaces.continuousLoop;
      if (loop != null) {
        loop.followOpening(Math.max(0L, positionUs - surfaces.loopStreamOffsetUs),
            getPlaybackSpeed(), getState() == Renderer.STATE_STARTED, surfaces.lastLoopSubmittedUs);
      }
      if (loop != null && surfaces.isScheduledMode()) {
        surfaces.updateLoopClock(positionUs, System.nanoTime(), getPlaybackSpeed(),
            getState() == Renderer.STATE_STARTED);
      }
      if (loop != null && positionUs - surfaces.loopStreamOffsetUs >= loop.endOfReplayUs()) {
        // Clear may land within one render tick of B.
        if (usingDecodedLoop) {
          usingDecodedLoop = false;
          loop.resumeParkedVideo();
        }
        surfaces.continuousPrefix = null;
        surfaces.continuousCacheFactory = null;
      }
      if (loop != null && surfaces.continuousPrefix == null
          && surfaces.continuousCacheFormat != null) {
        surfaces.ensureContinuousCache(surfaces.continuousCacheFormat);
      }
      GpuLoopCache cache = surfaces.continuousPrefix;
      if (loop != null && cache != null) {
        long relativeUs = Math.max(0, positionUs - surfaces.loopStreamOffsetUs);
        if (loop.endOfReplayUs() != Long.MAX_VALUE) {
          cache.stopReplayAt(loop.endOfReplayUs());
          if (usingDecodedLoop) {
            // Let GL finish presenting the cached interval while the parked
            // codec decodes dependencies for the first new picture after B.
            usingDecodedLoop = false;
            loop.resumeParkedVideo();
          }
        }
        if (cache.isRetainedPrefix()) {
          ProgressiveLoopSource source = loop;
          cache.setPrefixPlan(source.decodedPrefixPlan());
          if (source.prefixPlanSealed() && source.decodedPrefixPlan() == null) {
            cache.failed = true;
            cache.error = "No independent decoded AB head within cache budget";
          }
          if (cache.hasOmittedPrefix() && cache.failed) {
            throw createRendererException(new IllegalStateException("Decoded AB prefix lost"),
                null, androidx.media3.common.PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED);
          }
          source.enableDecodedPrefix(cache, relativeUs, getState() == Renderer.STATE_STARTED);
        }
        if (!cache.isRetainedPrefix() && cache.needsExpectedFrames()) {
          cache.setExpectedFrames(loop.retainedVideoPositionsUs());
        }
        cache.updatePlaybackPosition(relativeUs, getPlaybackSpeed(),
            getState() == Renderer.STATE_STARTED
                && (!surfaces.isScheduledMode() || surfaces.loopClockRunning()));
        if (usingDecodedLoop && !cache.fullLoopReady()) {
          throw createRendererException(new IllegalStateException("Decoded loop cache lost"),
              null, androidx.media3.common.PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED);
        }
        if (loop.endOfReplayUs() == Long.MAX_VALUE && cache.fullLoopReady() && relativeUs >= loop.durationUs()
            && loop.hasRetainedVideo()) {
          if (!usingDecodedLoop) {
            usingDecodedLoop = true;
            cache.activateFullReplay();
            surfaces.clearScheduledFrames();
            // Finish decoding to the splice point in the background. GL
            // supplies repeats, so the codec can wait there until Clear.
            loop.parkVideo();
            AppLog.i("GpuLoopCache", "Full decoded AB loop active; parked video codec");
          }
          surfaces.lastLoopSubmittedUs = relativeUs;
          super.render(positionUs, elapsedRealtimeUs);
          return;
        }
      } else if (usingDecodedLoop) {
        throw createRendererException(new IllegalStateException("Decoded loop source lost"),
            null, androidx.media3.common.PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED);
      }
      if (surfaces.continuousLoop != null && getCodec() instanceof ParallelHevcAdapter) {
        ParallelHevcAdapter parallel = (ParallelHevcAdapter) getCodec();
        parallel.updatePlaybackPositionUs(positionUs);
        parallel.updateLoopPlaybackSpeed(getPlaybackSpeed());
      }
      super.render(positionUs, elapsedRealtimeUs);
    }

    @Override
    protected float getCodecOperatingRateV23(
        float targetPlaybackSpeed, Format format, Format[] streamFormats) {
      float operatingRate =
          super.getCodecOperatingRateV23(targetPlaybackSpeed, format, streamFormats);
      if (surfaces.continuousLoop != null && isDemandingHevc(format)
          && !isExtremeBitrateHevc(format)) {
        return 120f;
      }
      if (targetPlaybackSpeed > 1.05f
          && operatingRate > 0f
          && isDemandingHevc(format)
          && isMain10Hevc(format)
          && !isExtremeBitrateHevc(format)) {
        return Math.min(120f, operatingRate * (4f / 3f));
      }
      return operatingRate;
    }

    @Override
    protected int getCodecBufferFlags(androidx.media3.decoder.DecoderInputBuffer buffer) {
      int flags = super.getCodecBufferFlags(buffer);
      if (Build.VERSION.SDK_INT >= 34 && surfaces.isHiddenLoopPicture(buffer.timeUs)
          && !surfaces.isCachePreroll(buffer.timeUs)
          && !(getCodec() instanceof ParallelHevcAdapter)) {
        flags |= android.media.MediaCodec.BUFFER_FLAG_DECODE_ONLY;
      }
      return flags;
    }

    @Override
    protected boolean processOutputBuffer(
        long positionUs,
        long elapsedRealtimeUs,
        MediaCodecAdapter codec,
        ByteBuffer buffer,
        int bufferIndex,
        int bufferFlags,
        int sampleCount,
        long bufferPresentationTimeUs,
        boolean isDecodeOnlyBuffer,
        boolean isLastBuffer,
        Format format) throws ExoPlaybackException {
      GpuLoopCache captureCache = surfaces.continuousPrefix;
      ProgressiveLoopSource loop = surfaces.continuousLoop;
      long cachePositionUs = bufferPresentationTimeUs - surfaces.loopStreamOffsetUs;
      if (surfaces.isHiddenLoopPicture(bufferPresentationTimeUs)) {
        if (surfaces.isScheduledMode() && surfaces.isCachePreroll(bufferPresentationTimeUs)) {
          // The short-loop cache also needs valid frames before a mid-loop entry.
          // Retain these during ordinary codec preroll without displaying them.
          if (surfaces.scheduledFrameCount() != 0) return false;
          int lane = codec instanceof ParallelHevcAdapter
              ? ((ParallelHevcAdapter) codec).laneForOutputIndex(bufferIndex) : 0;
          long releaseNs = System.nanoTime();
          GpuLoopCache cache = surfaces.continuousPrefix;
          android.media.MediaFormat outputFormat = getCodecOutputMediaFormat();
          if (lane >= 0 && cache != null && outputFormat != null) {
            surfaces.scheduleFrame(lane, releaseNs, true);
            cache.onVideoFrameAboutToBeRendered(Math.floorMod(
                bufferPresentationTimeUs - surfaces.loopStreamOffsetUs,
                surfaces.continuousLoop.durationUs()), releaseNs, format, outputFormat);
            codec.releaseOutputBuffer(bufferIndex, releaseNs);
            return true;
          }
        }
        skipOutputBuffer(codec, bufferIndex, bufferPresentationTimeUs);
        return true;
      }
      // The GL opening already covers these frames. Drain late codec output
      // until live frames meet the running audio clock.
      if (loop != null && loop.playAheadOfVideo() && !isLastBuffer
          && (captureCache == null || !captureCache.needsCapture(cachePositionUs))
          && bufferPresentationTimeUs < positionUs - 20_000L) {
        skipOutputBuffer(codec, bufferIndex, bufferPresentationTimeUs);
        return true;
      }
      boolean scheduledLoop = surfaces.continuousLoop != null && surfaces.isScheduledMode();
      boolean scheduledParallel = codec instanceof ParallelHevcAdapter && scheduledParallelPlayback;
      if (!scheduledLoop && !scheduledParallel) {
        if (captureCache != null && captureCache.isRetainedPrefix() && !captureCache.complete) {
          long now = System.nanoTime();
          if (prefixCapturePendingNs != Long.MIN_VALUE) {
            if (!captureCache.hasLatched(prefixCapturePendingNs)
                && now - prefixCapturePendingNs < 40_000_000L) return false;
            prefixCapturePendingNs = Long.MIN_VALUE;
          }
          if (!isDecodeOnlyBuffer && getState() == Renderer.STATE_STARTED
              && captureCache.needsCapture(cachePositionUs)) {
            // Capture missing original pictures before a later decoded picture can
            // replace them in SurfaceTexture. There is no separate preparation pass.
            if (bufferPresentationTimeUs > positionUs + 60_000L) return false;
            prefixCapturePendingNs = now;
            surfaces.publishLoopFrame(bufferPresentationTimeUs, now, format, getCodecOutputMediaFormat());
            renderOutputBufferV21(codec, bufferIndex, cachePositionUs, now);
            outputFrames++;
            return true;
          }
        }
        float speed = getPlaybackSpeed();
        preserveLateHevcFrames = (surfaces.continuousLoop != null
            || (scheduledParallelPlayback && speed >= 1.45f))
            && isDemandingHevc(format)
            && !isExtremeBitrateHevc(format);
        ordinaryLoopOutputFormat = loop == null ? null : format;
        boolean processed = super.processOutputBuffer(
            positionUs,
            elapsedRealtimeUs,
            codec,
            buffer,
            bufferIndex,
            bufferFlags,
            sampleCount,
            bufferPresentationTimeUs,
            isDecodeOnlyBuffer,
            isLastBuffer,
            format);
        ordinaryLoopOutputFormat = null;
        if (processed) outputFrames++;
        if (processed && loop != null) {
          surfaces.lastLoopSubmittedUs = cachePositionUs;
        }
        if ((scheduledParallelPlayback || surfaces.continuousLoop != null) && isDemandingHevc(format)) {
          logOutputDropStats();
        }
        return processed;
      }
      if (getState() != Renderer.STATE_STARTED
          && codec instanceof ParallelHevcAdapter
          && !scheduledLoop) {
        // Ordinary playback retains its original parallel preroll behavior.
        // A continuous loop may present its exact target while paused.
        return false;
      }
      if (isDecodeOnlyBuffer && !isLastBuffer) {
        skipOutputBuffer(codec, bufferIndex, bufferPresentationTimeUs);
        return true;
      }
      // A paused seek still needs exactly one target frame on the display.
      if (getState() != Renderer.STATE_STARTED) {
        if (loopSeekFrameSubmitted || surfaces.scheduledFrameCount() != 0) return false;
        ParallelHevcAdapter parallel = codec instanceof ParallelHevcAdapter
            ? (ParallelHevcAdapter) codec : null;
        int lane = parallel == null ? 0 : parallel.laneForOutputIndex(bufferIndex);
        long releaseNs = System.nanoTime();
        if (lane >= 0) surfaces.scheduleFrame(lane, releaseNs);
        if (scheduledLoop) {
          surfaces.publishLoopFrame(bufferPresentationTimeUs, releaseNs, format, getCodecOutputMediaFormat());
          renderOutputBufferV21(codec, bufferIndex, bufferPresentationTimeUs, releaseNs);
        } else {
          renderOutputBuffer(codec, bufferIndex, bufferPresentationTimeUs);
        }
        if (parallel != null) parallel.updateRendererOutputTimeUs(bufferPresentationTimeUs);
        loopSeekFrameSubmitted = true;
        return true;
      }
      ParallelHevcAdapter parallel = codec instanceof ParallelHevcAdapter
          ? (ParallelHevcAdapter) codec : null;
      int lane = parallel == null ? 0 : parallel.laneForOutputIndex(bufferIndex);
      if (surfaces.scheduledFrameCount() >= PARALLEL_MAX_SCHEDULED_FRAMES) return false;
      if (parallel != null) parallel.updatePlaybackPositionUs(positionUs);
      // The audio clock can hesitate briefly as AudioTrack starts. Keep
      // decoding ahead, but hold an early frame before handing it to GL
      // until the clock is within three 60 fps source frames.
      if (scheduledLoop && parallel != null && !isExtremeBitrateHevc(format)
          && !isLastBuffer && bufferPresentationTimeUs > positionUs + 50_000L) {
        return false;
      }
      // At 1.50x an 8K60 source consumes essentially every 90 Hz display refresh. If decoding
      // or GL misses even a few refreshes there is no spare presentation bandwidth to catch up,
      // so a fixed A/V offset can accumulate forever. Once a picture has already been decoded,
      // dropping only its presentation is reference-safe and lets Media3 immediately drain later
      // decoded outputs until video is back near the player/audio clock.
      // After a cached replay, correct small offsets gradually. Dropping
      // consecutive frames here would starve the display on a busy decoder.
      boolean catchUp = loop != null && loop.durationUs() <= 1_000_000L
          && positionUs - surfaces.loopStreamOffsetUs >= loop.endOfReplayUs()
          && getPlaybackSpeed() >= 1.4f && positionUs >= lastCatchUpUs + 80_000L;
      long lagLimitUs = catchUp ? 45_000L : PARALLEL_MAX_PRESENTATION_LAG_US;
      if (!isLastBuffer
          && bufferPresentationTimeUs < positionUs - lagLimitUs
          // The recorded opening covers these late pictures. Capture each
          // missing timestamp once instead of skipping it on every repeat.
          && !(loop != null && loop.durationUs() <= 1_000_000L && isExtremeBitrateHevc(format)
              && captureCache != null && captureCache.needsFrame(cachePositionUs))
          && !(loop != null && loop.constrainedOpeningPrefix()
              && surfaces.needsLoopPrefixPicture(bufferPresentationTimeUs))) {
        skipOutputBuffer(codec, bufferIndex, bufferPresentationTimeUs);
        if (catchUp) lastCatchUpUs = positionUs;
        if (parallel != null) parallel.updateRendererOutputTimeUs(bufferPresentationTimeUs);
        parallelLastPtsUs = bufferPresentationTimeUs;
        return true;
      }
      // The parallel adapter already merges outputs by media PTS. Schedule the merged frame
      // on one stable PTS-to-wall-clock timeline. Recomputing from "now" for every late frame
      // causes multiple decoded frames to be released in a burst; SurfaceTexture then latches
      // only the newest one and visually skips the intermediate frames.
      float speed = Math.max(0.01f, getPlaybackSpeed());
      long nowNs = System.nanoTime();
      if (scheduledLoop) {
        if (lane >= 0) {
          surfaces.scheduleLoopFrame(lane, bufferPresentationTimeUs, positionUs, nowNs, speed);
        }
      } else {
        if (parallelAnchorPtsUs == Long.MIN_VALUE
            || bufferPresentationTimeUs <= parallelLastPtsUs
            || Math.abs(speed - parallelAnchorSpeed) > 0.0001f) {
          // Anchor the video timeline to ExoPlayer's current media clock, not to whichever decoded
          // frame happens to arrive first. Otherwise startup decode latency becomes a permanent
          // audio/video offset.
          parallelAnchorPtsUs = positionUs;
          parallelAnchorRealtimeNs = nowNs;
          parallelAnchorSpeed = speed;
          surfaces.clearScheduledFrames();
        }

        long mediaDeltaUs = bufferPresentationTimeUs - parallelAnchorPtsUs;
        long releaseTimeNs = parallelAnchorRealtimeNs
            + (long) (mediaDeltaUs * 1000.0 / parallelAnchorSpeed);

        if (lane >= 0) {
          surfaces.scheduleFrame(lane, releaseTimeNs);
        }
      }
      // Queue the decoded frame to SurfaceTexture immediately. GL owns the actual 90 Hz
      // presentation decision using the media PTS target stored above. This avoids racing two
      // independent future-time schedulers (MediaCodec and GL) against each other.
      if (scheduledLoop) {
        surfaces.publishLoopFrame(bufferPresentationTimeUs, nowNs, format, getCodecOutputMediaFormat());
        renderOutputBufferV21(codec, bufferIndex, bufferPresentationTimeUs, nowNs);
      } else {
        renderOutputBuffer(codec, bufferIndex, bufferPresentationTimeUs);
      }
      if (parallel != null) {
        parallel.updateRendererOutputTimeUs(bufferPresentationTimeUs);
        if (loop != null && loop.playAheadOfVideo()) parallel.onOpeningFramePresented();
      }
      parallelLastPtsUs = bufferPresentationTimeUs;
      return true;
    }

    @Override
    protected void renderOutputBufferV21(MediaCodecAdapter codec, int index,
        long presentationTimeUs, long releaseTimeNs) {
      Format format = ordinaryLoopOutputFormat;
      if (format != null && surfaces.continuousPrefix != null) {
        surfaces.publishLoopFrame(presentationTimeUs + surfaces.loopStreamOffsetUs,
            releaseTimeNs, format, getCodecOutputMediaFormat());
      }
      super.renderOutputBufferV21(codec, index, presentationTimeUs, releaseTimeNs);
    }

    @Override
    protected boolean shouldDropOutputBuffer(
        long earlyUs, long elapsedRealtimeUs, boolean isLastBuffer) {
      lateOutputChecks++;
      if (earlyUs < worstLateOutputUs) worstLateOutputUs = earlyUs;
      boolean drop;
      if (preserveLateHevcFrames
          && earlyUs < ACCELERATED_HEVC_LATE_THRESHOLD_US
          && !isLastBuffer) {
        drop = false;
      } else {
        drop = super.shouldDropOutputBuffer(earlyUs, elapsedRealtimeUs, isLastBuffer);
      }
      if (drop) outputDropFrames++;
      return drop;
    }

    @Override
    protected boolean shouldDropBuffersToKeyframe(
        long earlyUs, long elapsedRealtimeUs, boolean isLastBuffer) {
      boolean drop = super.shouldDropBuffersToKeyframe(
          earlyUs, elapsedRealtimeUs, isLastBuffer);
      if (preserveLateHevcFrames && earlyUs < ACCELERATED_HEVC_LATE_THRESHOLD_US) {
        return false;
      }
      if (drop) keyframeCatchups++;
      return drop;
    }

    @Override
    protected boolean shouldForceRenderOutputBuffer(long earlyUs, long elapsedSinceLastRenderUs) {
      if (preserveLateHevcFrames
          && earlyUs < ACCELERATED_HEVC_LATE_THRESHOLD_US) {
        forcedOutputFrames++;
        return true;
      }
      boolean force = super.shouldForceRenderOutputBuffer(earlyUs, elapsedSinceLastRenderUs);
      if (force) forcedOutputFrames++;
      return force;
    }

    private void logOutputDropStats() {
      long nowMs = SystemClock.elapsedRealtime();
      if (dropStatsStartMs == 0L) dropStatsStartMs = nowMs;
      if (nowMs - dropStatsStartMs < 5_000L) return;
      AppLog.i("HevcDecode", "Output decisions: speed=" + getPlaybackSpeed()
          + ", outputs=" + outputFrames
          + ", drops=" + outputDropFrames
          + ", keyframeCatchups=" + keyframeCatchups
          + ", forced=" + forcedOutputFrames
          + ", lateChecks=" + lateOutputChecks
          + ", worstLateUs=" + worstLateOutputUs);
      dropStatsStartMs = nowMs;
      outputFrames = 0;
      outputDropFrames = 0;
      keyframeCatchups = 0;
      forcedOutputFrames = 0;
      lateOutputChecks = 0;
      worstLateOutputUs = 0;
    }

    @Override
    protected void onStopped() {
      super.onStopped();
      if (surfaces.continuousLoop != null) {
        // A pause or rebuffer interrupts the mapping between the media clock
        // and wall time. The next started output must establish a new anchor.
        parallelAnchorPtsUs = Long.MIN_VALUE;
        parallelLastPtsUs = Long.MIN_VALUE;
        surfaces.stopLoopClock(System.nanoTime());
        GpuLoopCache cache = surfaces.continuousPrefix;
        if (cache != null) cache.pauseClock();
      }
    }

    @Override
    protected void onStreamChanged(Format[] formats, long startPositionUs, long offsetUs,
        androidx.media3.exoplayer.source.MediaSource.MediaPeriodId periodId)
        throws ExoPlaybackException {
      surfaces.loopStreamOffsetUs = offsetUs;
      super.onStreamChanged(formats, startPositionUs, offsetUs, periodId);
    }

    @Override
    protected void onPositionReset(
        long positionUs, boolean joining, boolean sampleStreamIsResetToKeyFrame)
        throws ExoPlaybackException {
      if (!usingDecodedLoop && surfaces.continuousLoop != null
          && getCodec() instanceof ParallelHevcAdapter) {
        // The low-latency decoder lanes can retain reorder/reference state after a
        // backwards explicit seek. Recreate the lanes for that seek, not for the
        // seamless repeats (which never reset the renderer position).
        releaseCodec();
      }
      super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame);
      parallelAnchorPtsUs = Long.MIN_VALUE;
      parallelLastPtsUs = Long.MIN_VALUE;
      loopSeekFrameSubmitted = false;
      prefixCapturePendingNs = Long.MIN_VALUE;
      preserveLateHevcFrames = false;
      dropStatsStartMs = 0L;
      outputFrames = 0;
      outputDropFrames = 0;
      keyframeCatchups = 0;
      forcedOutputFrames = 0;
      lateOutputChecks = 0;
      worstLateOutputUs = 0L;
      surfaces.clearScheduledFrames();
    }

    @Override public boolean isReady() {
      ProgressiveLoopSource loop = surfaces.continuousLoop;
      if (loop != null && loop.videoDeferred()) return loop.isOpening() || loop.playAheadOfVideo();
      if (usingDecodedLoop) {
        GpuLoopCache cache = surfaces.continuousPrefix;
        return cache != null && cache.fullLoopReady();
      }
      MediaCodecAdapter codec = getCodec();
      if (codec instanceof ParallelHevcAdapter) {
        ParallelHevcAdapter parallel = (ParallelHevcAdapter) codec;
        // Input already moved into the adapter is still buffered media. Media3 only knows
        // about its source queue and the single output buffer currently held by the renderer.
        // A frame already released into the GL scheduling queue is buffered media too; omitting
        // it makes ExoPlayer oscillate BUFFERING/READY whenever the adapter queue briefly drains.
        long resetUs = getLastResetPositionUs();
        long nextUs = Long.MIN_VALUE;
        if (loop != null && !scheduledParallelPlayback && loop.needsStreamingPreroll()
            && !loop.playAheadOfVideo()) {
          nextUs = resetUs + loop.durationUs() - Math.floorMod(
              resetUs - surfaces.loopStreamOffsetUs, loop.durationUs());
        }
        boolean prerolled = parallel.hasPrerolled(resetUs, nextUs);
        int scheduled = surfaces.scheduledFrameCount();
        boolean pending = parallel.hasPendingSamples();
        // Keep pumping both lanes and tracking preroll during the GL opening.
        // Otherwise the first live frame would trigger a second startup wait.
        if (loop != null && loop.playAheadOfVideo()) return true;
        return prerolled && ((scheduledParallelPlayback || surfaces.continuousLoop != null)
            ? (scheduled > 0 || pending)
            : (pending || super.isReady()));
      }
      return (loop != null && loop.playAheadOfVideo()) || super.isReady();
    }

    @Override protected boolean codecNeedsSetOutputSurfaceWorkaround(String name) {
      // A new presentation owns a new pair of textures. Recreate both codec bindings together.
      return "c2.qti.hevc.decoder".equals(name)
          || "c2.qti.hevc.decoder.low_latency".equals(name)
          || super.codecNeedsSetOutputSurfaceWorkaround(name);
    }

    @Override protected DecoderReuseEvaluation canReuseCodec(MediaCodecInfo info, Format oldFormat, Format newFormat) {
      if (("c2.qti.hevc.decoder".equals(info.name)
              || "c2.qti.hevc.decoder.low_latency".equals(info.name))
          && (isDemandingHevc(oldFormat) || isDemandingHevc(newFormat))) {
        return new DecoderReuseEvaluation(info.name, oldFormat, newFormat,
            DecoderReuseEvaluation.REUSE_RESULT_NO, DecoderReuseEvaluation.DISCARD_REASON_APP_OVERRIDE);
      }
      return super.canReuseCodec(info, oldFormat, newFormat);
    }

  }
}
