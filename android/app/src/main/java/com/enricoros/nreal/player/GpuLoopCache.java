package com.enricoros.nreal.player;

import android.opengl.GLES20;
import androidx.media3.common.Format;
import androidx.media3.exoplayer.video.VideoFrameMetadataListener;

/** Holds a temporary manual opening or a repeat cache in GPU memory. */
public final class GpuLoopCache implements VideoFrameMetadataListener {
  private static final long MAX_BYTES = 4096L * 1024 * 1024;
  private final long cycleDurationUs;
  private volatile long replayPrefixUs;
  private final int surface;
  private final HardwareLoopFrames hardwareFrames;
  private volatile float[] yuvMatrix;
  private volatile float[] yuvBias;
  public volatile boolean complete, failed, replay;
  private boolean expectedFramesSet;
  private long[] expectedPrefixPositions;
  private volatile boolean fullReplayActive;
  private volatile long stopUs = Long.MAX_VALUE;

  public void stopReplayAt(long positionUs) {
    stopUs = positionUs;
    if (opening != null) opening.stopUs = positionUs;
  }
  public boolean hasExit() { return stopUs != Long.MAX_VALUE; }

  private volatile ManualOpening opening;
  private volatile boolean keepForEdit;
  private float captureRate;
  private volatile ProgressiveLoopSource openingOwner;

  void setOpeningOwner(ProgressiveLoopSource owner) { openingOwner = owner; }
  private boolean retainedPrefix;
  private volatile long firstPrefixReplayCycle = Long.MAX_VALUE;
  private final java.util.concurrent.ConcurrentSkipListMap<Long, Long> liveTimestamps = new java.util.concurrent.ConcurrentSkipListMap<>();
  private volatile long liveLeadUs;
  private volatile long lastLatchNs = Long.MIN_VALUE;

  public volatile int frameCount;
  public volatile int copiedFrameCount;
  public volatile int readyBufferCount;
  public volatile String error = "";

  private static final class PlaybackPosition {
    final long positionUs, timeNs;
    final float speed;
    final boolean playing;

    PlaybackPosition(long positionUs, float speed, boolean playing) {
      this.positionUs = positionUs;
      this.timeNs = System.nanoTime();
      this.speed = speed;
      this.playing = playing;
    }
  }

  private volatile PlaybackPosition playbackPosition;

  public void updatePlaybackPosition(long positionUs, float speed, boolean playing) {
    playbackPosition = new PlaybackPosition(positionUs, speed, playing);
  }

  void pauseClock() {
    PlaybackPosition snapshot = playbackPosition;
    if (snapshot != null && snapshot.playing)
      updatePlaybackPosition(currentPositionUs(), snapshot.speed, false);
  }

  private GpuLoopCache(int width, int height, int surface, long durationUs, long prefixUs,
      int frames, int hardwareBits) {
    this.surface = surface;
    cycleDurationUs = durationUs;
    replayPrefixUs = prefixUs;
    hardwareFrames = new HardwareLoopFrames(this, width, height, prefixUs, frames, hardwareBits);
  }

  float[] yuvMatrix() {
    return yuvMatrix;
  }

  float[] yuvBias() {
    return yuvBias;
  }

  public static long passiveMemoryBudget(android.content.Context context) {
    android.app.ActivityManager.MemoryInfo memory = new android.app.ActivityManager.MemoryInfo();
    ((android.app.ActivityManager)
            context.getSystemService(android.content.Context.ACTIVITY_SERVICE))
        .getMemoryInfo(memory);
    if (memory.lowMemory) return 0;
    long reserve = Math.max(1024L * 1024 * 1024, memory.threshold + 512L * 1024 * 1024);
    return Math.min(MAX_BYTES, Math.max(0, memory.availMem - reserve));
  }

  /** A short sample of the actual images seen while choosing B. This is separate
   * from the replay cache and may be reused when B is edited. */
  public static GpuLoopCache createMarker(android.content.Context context, int surface,
      Format format, float speed) {
    if (format == null || format.rotationDegrees != 0 || format.width <= 0 || format.height <= 0
        || format.cryptoType != androidx.media3.common.C.CRYPTO_TYPE_NONE) return null;
    boolean acceleratedPair = speed >= 1.45f
        && Math.max(format.averageBitrate, format.peakBitrate) > 160_000_000;
    boolean heavyAv1 = "video/av01".equals(format.sampleMimeType)
        && (long) format.width * format.height >= 24_000_000L;
    long budget = Math.min((acceleratedPair || heavyAv1 ? 384L : 896L) << 20,
        passiveMemoryBudget(context) / 2);
    if (budget < (96L << 20)) return null;
    boolean tenBit = isTenBit(format);
    boolean large = (long) format.width * format.height >= 24_000_000L;
    long durationUs = large && speed <= 1.05f ? 2_500_000L
        : (long) (1_800_000L * Math.max(1f, speed));
    double fps = acceleratedPair ? 36 : Math.max(30, format.frameRate);
    int frames = Math.min(180, (int) Math.ceil(durationUs * fps / 1e6) + 2);
    // Keep the entire stereo view for head tracking. Scale just this temporary
    // opening to its own memory budget independently of the repeat cache.
    double scale = Math.min(1, Math.sqrt(budget * .94 /
        ((double) frames * format.width * format.height * (tenBit ? 3 : 1.5))));
    int width = Math.max(32, ((int) (format.width * scale)) & ~31);
    int height = Math.max(32, ((int) (format.height * scale)) & ~31);
    try {
      GpuLoopCache cache = new GpuLoopCache(width, height, surface, durationUs,
          durationUs, frames, tenBit ? 10 : 8);
      cache.opening = new ManualOpening(speed);
      cache.captureRate = heavyAv1 ? format.frameRate : 0;
      cache.opening.coverStartup = large && speed <= 1.05f
          && Math.max(format.averageBitrate, format.peakBitrate) > 160_000_000;
      // A second B tap can reuse A without warming a second player. Keep
      // the recording on smaller HEVC streams with room for both queues.
      cache.keepForEdit = speed <= 1.05f && "video/hevc".equals(format.sampleMimeType)
          && (long) format.width * format.height < 24_000_000L && budget >= (384L << 20);
      cache.opening.awaitingCache = speed <= 1.05f && "video/hevc".equals(format.sampleMimeType)
          && (tenBit || Math.max(format.averageBitrate, format.peakBitrate) > 160_000_000);
      return cache;
    } catch (RuntimeException | LinkageError error) {
      com.enricoros.nreal.AppLog.w("GpuLoopCache", "Opening capture unavailable", error);
      return null;
    }
  }

  public boolean beginHandoff(long durationMs, float speed) {
    if (failed || frameCount < 2 || opening == null || (replay && !loopingRecording())) return false;
    if (durationMs <= 1000 && !opening.finished) keepForEdit = false;
    if (opening.finished || loopingRecording()) {
      if ((!keepForEdit && !loopingRecording()) || opening.released || stopUs != Long.MAX_VALUE) return false;
      ManualOpening edit = new ManualOpening(speed);
      edit.recordedUs = opening.recordedUs;
      edit.sealed = true;
      edit.start(durationMs * 1000, speed, frameCount);
      openingOwner = null;
      opening = edit;
    } else {
      opening.start(durationMs * 1000, speed, frameCount);
    }
    replay = true;
    return true;
  }

  boolean useRecordedRange(long durationUs) {
    // A recording made during a decoder stall would repeat that stall.
    // Prefer a fresh decode if too many original pictures are missing.
    if (!replay || failed || opening.finished || !opening.covers(durationUs)
        || frameCount < durationUs * captureRate * 0.8 / 1_000_000d) return false;
    opening.loopRecording = true;
    return true;
  }

  void seekRecording(long positionUs) { opening.seekUs = positionUs; }

  public boolean loopingRecording() { return opening != null && opening.loopRecording && replay && !failed; }

  long recordedOpeningUs() { return opening.recordedUs; }

  boolean retainOpening(long endUs) {
    if (failed || !replay || opening.finished || endUs > opening.recordedUs) return false;
    opening.prefixUs = endUs;
    return true;
  }

  long retainedOpeningUs() { return opening.prefixUs; }

  boolean retainsOpening() { return !failed && opening.prefixUs > 0; }

  void resetOpeningReplay() { opening.prefixUs = 0; }

  public boolean finishedMarker() { return opening.finished; }

  public boolean releasedMarker() { return opening.released; }

  public void sealMarker() { opening.sealed = true; }

  public void cancelMarker() {
    keepForEdit = false;
    openingOwner = null;
    resetOpeningReplay();
    replay = false;
    opening.finished = true;
  }

  void followPlayer(ProgressiveLoopSource owner, long positionUs, float speed, boolean playing, long submittedUs) {
    if (openingOwner != owner) return;
    if (replay || retainsOpening()) opening.follow(positionUs, speed, playing, submittedUs);
  }

  void captureMarker(int index, int texture, float[] transform, Format format,
      android.media.MediaFormat output) {
    if (failed || replay || opening == null || opening.recording) return;
    opening.recording = true;
    hardwareFrames.copyPending();
    onVideoFrameAboutToBeRendered(0, System.nanoTime(), format, output);
    recordMarkerFrame(index, texture, transform);
  }

  void recordMarkerFrame(int index, int texture, float[] transform) {
    if (failed || replay || opening.finished || opening.sealed || !opening.recording || !canCaptureNextFrame()
        || Vr180Renderer.surfaceGroupForIndex(index) != Vr180Renderer.surfaceGroupForIndex(surface)) return;
    long now = System.nanoTime();
    long position = opening.capturePosition(now);
    if (position < 0 || position >= cycleDurationUs) {
      opening.recording = false;
      return;
    }
    hardwareFrames.timestamp(position, now);
    hardwareFrames.captureTexture(texture, now, transform);
    opening.recordedUs = position;
  }

  private static boolean isTenBit(Format format) {
    return (format.colorInfo != null
        && (format.colorInfo.lumaBitdepth > 8 || format.colorInfo.chromaBitdepth > 8))
        || (format.codecs != null
            && (format.codecs.startsWith("hvc1.2.") || format.codecs.startsWith("hev1.2.")));
  }

  /** Allocate only when a complete short interval fits alongside the live decoder. */
  public static GpuLoopCache createFullLoop(android.content.Context context, int surface,
      Format format, ProgressiveLoopSource source) {
    long durationUs = source.durationUs();
    if (durationUs > 4_000_000L) return null;
    // Once the decoder has consumed the interval its buffers are already
    // reflected in available memory and we know the exact picture count.
    long[] positions = source.retainedVideoPositionsUs();
    return createExactCache(context, surface, format, durationUs, durationUs,
        positions == null ? 0 : positions.length, positions != null,
        durationUs <= 1_000_000L);
  }

  public static GpuLoopCache createRetainedPrefix(android.content.Context context, int surface,
      Format format, ProgressiveLoopSource source) {
    boolean avc = "video/avc".equals(format.sampleMimeType);
    boolean av1 = "video/av01".equals(format.sampleMimeType);
    ProgressiveLoopSource.PrefixPlan plan = source.decodedPrefixPlan();
    // A long GOP can cost more to decode than the loop itself even below
    // 8K. Use its measured independent head instead of guessing by size.
    if (source.durationUs() <= 1_000_000L || (!avc && !av1 &&
        (!"video/hevc".equals(format.sampleMimeType) || format.frameRate < 50f
            || ((long) format.width * format.height < 24_000_000L
                && (plan == null || !source.hasLongSeekPreroll()))))) return null;
    if (avc && !source.hasLongPreroll()) return null;
    long av1HeadUs = av1 ? source.nextSyncOffsetUs() : 0;
    if (av1 && plan == null && (av1HeadUs <= 0 || av1HeadUs >= source.durationUs()
        || av1HeadUs > 4_000_000L)) return null;
    boolean parallel = !avc && Math.max(format.averageBitrate, format.peakBitrate) > 160_000_000;
    if (parallel && !source.usesReferencePrefix()) return null;
    // Do not reserve hundreds of MB for a speculative prefix when a
    // short long-GOP loop already has parallel preroll. Wait for a usable IDR.
    if (plan == null && (source.constrainedOpeningPrefix()
        || (!avc && !av1 && source.durationUs() <= 4_000_000L && source.hasLongSeekPreroll()))) return null;
    // Estimate only until the actual timestamps are known. The accelerated
    // extreme-bitrate path omits non-reference pictures during ordinary playback.
    long prefixUs = plan != null ? plan.endUs
        : av1 ? av1HeadUs : avc ? 4_000_000L : parallel ? 800_000L : 400_000L;
    GpuLoopCache cache = createExactCache(context, surface, format, source.durationUs(), prefixUs,
        plan != null ? plan.positionsUs.length : parallel ? 28 : 0, plan != null || avc,
        av1 || (plan != null && source.constrainedOpeningPrefix()));
    if (cache != null) {
      cache.retainedPrefix = true;
      if (plan != null) cache.setPrefixPlan(plan);
    }
    return cache;
  }

  void setPrefixPlan(ProgressiveLoopSource.PrefixPlan plan) {
    if (plan == null) return;
    if (expectedFramesSet) {
      if (!matchesPrefixPlan(plan)) {
        failed = true;
        error = "Independent AB head changed";
      }
      return;
    }
    if (plan.endUs > replayPrefixUs) {
      failed = true;
      error = "Independent AB head exceeds decoded cache";
      return;
    }
    replayPrefixUs = plan.endUs;
    expectedPrefixPositions = plan.positionsUs.clone();
    setExpectedFrames(plan.positionsUs);
  }

  boolean matchesPrefixPlan(ProgressiveLoopSource.PrefixPlan plan) {
    return plan != null && expectedFramesSet && replayPrefixUs == plan.endUs
        && java.util.Arrays.equals(expectedPrefixPositions, plan.positionsUs);
  }

  private static GpuLoopCache createExactCache(android.content.Context context, int surface,
      Format format, long durationUs, long prefixUs, int frameLimit, boolean decoderAllocated,
      boolean fitPrefix) {
    if (prefixUs <= 0 || prefixUs > durationUs || format.width <= 0 || format.height <= 0
        || !Float.isFinite(format.frameRate) || format.frameRate <= 0) return null;
    boolean tenBit = isTenBit(format);
    long frames = frameLimit > 0 ? frameLimit
        : (long) Math.ceil(prefixUs * (double) format.frameRate / 1e6) + 1;
    long width = (format.width + 255L) / 256 * 256;
    long height = (format.height + 31L) / 32 * 32;
    long bytes = frames * width * height * 3 / (tenBit ? 1 : 2);
    // A known prefix length comes from an already running decoder. Its buffers
    // are reflected in available RAM. Always retain the system memory reserve.
    long decoderReserve = decoderAllocated ? 0 : 768L * 1024 * 1024;
    long budget = Math.min(2048L * 1024 * 1024,
        Math.max(0, passiveMemoryBudget(context) - decoderReserve));
    int cacheWidth = format.width;
    int cacheHeight = format.height;
    // On a short 1.5x dual-decoder loop the repeated hidden GOP can cost
    // more time than the decoders have. If full size doesn't fit, retain
    // every reference timestamp in a smaller YUV prefix. Never reduce the
    // rest of the video or bypass the system memory reserve.
    if (fitPrefix && bytes > budget && budget >= bytes / (prefixUs == durationUs || "video/av01".equals(format.sampleMimeType) ? 5 : 3)) {
      // Keep all frame times for a short loop even if full-size decoded
      // frames cannot fit. Only these temporary GL textures are scaled.
      double scale = Math.sqrt((double) budget / bytes);
      cacheWidth = (int) (format.width * scale) & ~255;
      cacheHeight = (int) (format.height * scale) & ~31;
      bytes = frames * cacheWidth * cacheHeight * 3 / (tenBit ? 1 : 2);
      com.enricoros.nreal.AppLog.i("GpuLoopCache",
          "Fitted AB frames to RAM: " + cacheWidth + "x" + cacheHeight);
    }
    if (frames > HardwareLoopFrames.MAX_FRAMES || bytes > budget) {
      com.enricoros.nreal.AppLog.i("GpuLoopCache", "Short loop cache exceeds RAM budget: bytes="
          + bytes + ", budget=" + budget + ", frames=" + frames);
      return null;
    }
    try {
      GpuLoopCache cache = new GpuLoopCache(cacheWidth, cacheHeight, surface,
          durationUs, prefixUs, (int) frames, tenBit ? 10 : 8);
      cache.replay = true;
      return cache;
    } catch (RuntimeException | LinkageError error) {
      com.enricoros.nreal.AppLog.w("GpuLoopCache", "Short loop cache unavailable", error);
      return null;
    }
  }

  boolean fullLoopReady() {
    return replay && complete && !failed && replayPrefixUs >= cycleDurationUs;
  }

  boolean isRetainedPrefix() { return retainedPrefix; }

  void beginPrefixReplay(long cycle) {
    if (firstPrefixReplayCycle == Long.MAX_VALUE) {
      firstPrefixReplayCycle = cycle;
      com.enricoros.nreal.AppLog.i("GpuLoopCache", "Omitting decoded head from cycle " + cycle);
    }
  }

  void resetPrefixReplay() {
    firstPrefixReplayCycle = Long.MAX_VALUE;
    liveTimestamps.clear();
    liveLeadUs = 0;
    lastLatchNs = Long.MIN_VALUE;
  }

  boolean hasOmittedPrefix() { return firstPrefixReplayCycle != Long.MAX_VALUE; }

  boolean needsCapture(long positionUs) {
    return retainedPrefix && needsFrame(positionUs);
  }

  boolean needsFrame(long positionUs) {
    return needsPrefixPicture(positionUs)
        && hardwareFrames.needsFrame(Math.floorMod(positionUs, cycleDurationUs));
  }

  boolean hasLatched(long releaseNs) { return lastLatchNs >= releaseNs; }

  void noteLiveFrame(long positionUs, long releaseNs) {
    if (!retainedPrefix) return;
    liveTimestamps.put(releaseNs, positionUs);
    while (liveTimestamps.size() > 32) liveTimestamps.pollFirstEntry();
  }

  void setExpectedFrames(long[] positionsUs) {
    if (expectedFramesSet || positionsUs == null) return;
    expectedFramesSet = true;
    hardwareFrames.setExpectedFrames(positionsUs);
  }

  boolean needsExpectedFrames() { return !expectedFramesSet; }

  boolean canCaptureNextFrame() { return hardwareFrames.hasSpareTexture(); }

  void activateFullReplay() { fullReplayActive = true; }

  /** Release a cache whose owning presentation changed before it was attached. */
  public void discardUnattached() {
    onContextLost();
  }

  boolean needsPrefixPicture(long positionUs) {
    return replayPrefixUs > 0 && !complete && !failed && positionUs >= 0
        && Math.floorMod(positionUs, cycleDurationUs) < replayPrefixUs;
  }

  @Override
  public void onVideoFrameAboutToBeRendered(
      long pts, long releaseNs, Format format, android.media.MediaFormat mediaFormat) {
    if (!complete && !failed && (!retainedPrefix || pts < replayPrefixUs)) {
      if (yuvMatrix == null) {
        if (mediaFormat == null) mediaFormat = new android.media.MediaFormat();
        int standard =
            mediaFormat.getInteger(
                android.media.MediaFormat.KEY_COLOR_STANDARD,
                format.colorInfo == null || format.colorInfo.colorSpace < 0 ? 1 : format.colorInfo.colorSpace);
        int range =
            mediaFormat.getInteger(
                android.media.MediaFormat.KEY_COLOR_RANGE,
                format.colorInfo == null ? 2 : format.colorInfo.colorRange);
        boolean tenBit =
            format.colorInfo != null
                    && (format.colorInfo.lumaBitdepth > 8 || format.colorInfo.chromaBitdepth > 8)
                || format.codecs != null
                    && (format.codecs.startsWith("hvc1.2.") || format.codecs.startsWith("hev1.2."));
        float max = tenBit ? 1023f : 255f;
        float yScale = range == 1 ? 1f : max / (tenBit ? 876f : 219f);
        float cScale = range == 1 ? 1f : max / (tenBit ? 896f : 224f);
        float kr = standard == 6 ? .2627f : standard == 1 ? .2126f : .299f;
        float kb = standard == 6 ? .0593f : standard == 1 ? .0722f : .114f;
        float kg = 1f - kr - kb;
        yuvBias =
            new float[] {
              range == 1 ? 0f : -(tenBit ? 64f : 16f) / max,
              -(tenBit ? 512f : 128f) / max,
              -(tenBit ? 512f : 128f) / max
            };
        yuvMatrix =
            new float[] {
              yScale,
              yScale,
              yScale,
              0f,
              -2f * kb * (1f - kb) / kg * cScale,
              2f * (1f - kb) * cScale,
              2f * (1f - kr) * cScale,
              -2f * kr * (1f - kr) / kg * cScale,
              0f
            };
        com.enricoros.nreal.AppLog.i(
            "GpuLoopCache",
            "Cached color standard=" + standard + ", range=" + range + ", tenBit=" + tenBit);
      }
      hardwareFrames.timestamp(pts, releaseNs);
    }
  }

  private volatile long openingTimestampNs;

  void seedOpening(long pts, long releaseNs, Format format, android.media.MediaFormat output) {
    onVideoFrameAboutToBeRendered(pts, releaseNs, format, output);
    openingTimestampNs = releaseNs;
  }

  void captureOpening(android.graphics.SurfaceTexture[] surfaces, int[] textures, float[][] transforms) {
    long timestamp = openingTimestampNs;
    if (timestamp == 0 || !canCaptureNextFrame() || surfaces[surface] == null) return;
    openingTimestampNs = 0;
    // Never label a later image as A if the surface has already advanced.
    if (surfaces[surface].getTimestamp() == timestamp) {
      capture(surface, textures[surface], timestamp, transforms[surface]);
    }
  }

  void capture(int index, int externalTexture, long timestampNs, float[] videoTransform) {
    if (Vr180Renderer.surfaceGroupForIndex(index) == Vr180Renderer.surfaceGroupForIndex(surface)) {
      hardwareFrames.captureTexture(externalTexture, timestampNs, videoTransform);
      lastLatchNs = timestampNs;
      if (retainedPrefix) {
        java.util.Map.Entry<Long, Long> entry = liveTimestamps.floorEntry(timestampNs);
        if (entry != null && Math.abs(entry.getKey() - timestampNs) <= 2_000_000L) {
          long pts = entry.getValue();
          // The stable SurfaceTexture path latches an image before its future release
          // timestamp. Match the actual live presentation lead, not a fixed offset.
          // Never extend a decoder stall by extrapolating a late live frame.
          long lead = Math.max(0, Math.min(120_000L, pts - currentPositionUs()));
          liveLeadUs = (liveLeadUs * 3 + lead) / 4;
          liveTimestamps.headMap(timestampNs, true).clear();
        }
      }
    }
  }

  int openingTexture(boolean liveFrame, boolean cachedFrame) {
    if (cachedFrame) opening.awaitingCache = false;
    if (failed) cancelMarker();
    if (opening.finished) {
      if (retainsOpening()) {
        long position = opening.repeatPositionUs();
        return position < 0 ? 0 : hardwareFrames.openingTexture(position, opening.playbackSpanUs(frameCount));
      }
      if (keepForEdit && stopUs == Long.MAX_VALUE) return 0;
      if (!opening.released) opening.released = hardwareFrames.retireOpening();
      return 0;
    }
    if (!replay) {
      if (opening.sealed) hardwareFrames.finishAllocation();
      else hardwareFrames.copyPending();
      return 0;
    }
    hardwareFrames.finishAllocation();
    long position = opening.drawPositionUs(liveFrame);
    if (opening.finished) {
      replay = false;
      return 0;
    }
    return hardwareFrames.openingTexture(position, opening.playbackSpanUs(frameCount));
  }

  int texture() {
    hardwareFrames.copyPending();
    long position = displayPositionUs();
    if (!isDisplayingAt(position)) return 0;
    long relative = Math.floorMod(position, cycleDurationUs);
    return hardwareFrames.texture(relative);
  }

  private long currentPositionUs() {
    PlaybackPosition snapshot = playbackPosition;
    return
        snapshot == null
            ? 0
            : snapshot.positionUs
                + (snapshot.playing
                    ? (long) ((System.nanoTime() - snapshot.timeNs) / 1000d * snapshot.speed)
                    : 0);
  }

  private long displayPositionUs() {
    PlaybackPosition snapshot = playbackPosition;
    return currentPositionUs() + (retainedPrefix && snapshot != null && snapshot.playing ? liveLeadUs : 0);
  }

  float[] transform() {
    return hardwareFrames.transform();
  }

  void release() {
    hardwareFrames.release();
    if (opening != null) opening.released = true;
  }

  void onContextLost() {
    if (opening != null) cancelMarker();
    error = "Loop rendering context was lost";
    failed = true;
    hardwareFrames.release(true);
    if (opening != null) opening.released = true;
  }

  boolean isDisplaying() {
    return isDisplayingAt(displayPositionUs());
  }

  private boolean isDisplayingAt(long position) {
    if (position >= stopUs || !replay || !complete || failed) return false;
    if (fullReplayActive) return complete;
    if (replayPrefixUs <= 0) return true;
    if (retainedPrefix)
      return position / cycleDurationUs >= firstPrefixReplayCycle
          && Math.floorMod(position, cycleDurationUs) < replayPrefixUs;
    return position >= cycleDurationUs && Math.floorMod(position, cycleDurationUs) < replayPrefixUs;
  }

  static int program(String vertex, String fragment) {
    int v = 0, f = 0, p = 0;
    try {
      v = shader(GLES20.GL_VERTEX_SHADER, vertex);
      f = shader(GLES20.GL_FRAGMENT_SHADER, fragment);
      p = GLES20.glCreateProgram();
      GLES20.glAttachShader(p, v);
      GLES20.glAttachShader(p, f);
      GLES20.glLinkProgram(p);
      int[] ok = new int[1];
      GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
      if (ok[0] == 0) throw new IllegalStateException(GLES20.glGetProgramInfoLog(p));
      return p;
    } catch (RuntimeException error) {
      if (p != 0) GLES20.glDeleteProgram(p);
      throw error;
    } finally {
      if (v != 0) GLES20.glDeleteShader(v);
      if (f != 0) GLES20.glDeleteShader(f);
    }
  }

  private static int shader(int type, String source) {
    int id = GLES20.glCreateShader(type);
    GLES20.glShaderSource(id, source);
    GLES20.glCompileShader(id);
    int[] ok = new int[1];
    GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, ok, 0);
    if (ok[0] == 0) {
      String error = GLES20.glGetShaderInfoLog(id);
      GLES20.glDeleteShader(id);
      throw new IllegalStateException(error);
    }
    return id;
  }
}
