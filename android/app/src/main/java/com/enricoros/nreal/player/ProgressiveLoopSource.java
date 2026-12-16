package com.enricoros.nreal.player;

import android.os.SharedMemory;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.Timeline;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.exoplayer.FormatHolder;
import androidx.media3.exoplayer.LoadingInfo;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.source.ForwardingTimeline;
import androidx.media3.exoplayer.source.MediaPeriod;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.SampleStream;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.source.WrappingMediaSource;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.exoplayer.trackselection.FixedTrackSelection;
import androidx.media3.common.TrackGroup;
import androidx.media3.exoplayer.upstream.Allocator;
import androidx.media3.exoplayer.upstream.DefaultAllocator;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * Loop source that reads its first traversal from the original progressive
 * stream. It keeps the original compressed samples in shared RAM as they are consumed.
 * Subsequent traversals have one continuous renderer timeline.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public final class ProgressiveLoopSource extends WrappingMediaSource {
  private static final long VIRTUAL_DURATION_US = 24L * 3600 * 1000000;
  private static final int MAX_BYTES = 192 * 1024 * 1024;
  private static final long LONG_HEVC_PREROLL_US = 600_000L;
  private static final int TAIL_BYTES = 64 * 1024 * 1024;
  private static final int MAX_FULL_CACHE_BYTES = 512 * 1024 * 1024;
  private static final int MAX_FULL_CACHE_PACKETS = 60_000;
  private final long startUs;
  private long durationUs;
  private boolean streaming;
  private boolean opening;
  private volatile boolean videoDeferred;
  private boolean startWithAudio;
  private boolean seekLiveIdr;
  private boolean acceleratedOpening;
  private long openingEntryLimitUs;
  private volatile GpuLoopCache openingFrames;

  boolean playAheadOfVideo() {
    return startWithAudio && (recordedRange || durationUs > 1_000_000L) && showingOpening();
  }

  public void attachOpening(GpuLoopCache frames) {
    frames.setOpeningOwner(this);
    openingFrames = frames;
  }
  public void allowVideo() { videoDeferred = false; }

  private boolean showingOpening() {
    GpuLoopCache frames = openingFrames;
    return frames != null && frames.replay && !frames.finishedMarker();
  }

  boolean constrainedOpeningPrefix() {
    return referencePrefix && !streaming && openingEntryLimitUs > 0;
  }

  private volatile boolean recordedRange;

  public boolean holdAtB(long lengthMs) {
    recordedRange = videoDeferred && startWithAudio && lengthMs >= MIN_WARM_RANGE_MS
        && openingFrames != null && openingFrames.useRecordedRange(lengthMs * 1000);
    return recordedRange;
  }

  boolean awaitingOpeningRelease() {
    if (recordedRange) return true;
    GpuLoopCache frames = openingFrames;
    if (frames != null && frames.retainsOpening()) return true;
    return referencePrefix && startWithAudio && streaming && openingFrames != null;
  }

  boolean videoDeferred() { return videoDeferred; }

  void followOpening(long positionUs, float speed, boolean playing, long submittedUs) {
    // The parallel adapter may accept many seconds of compressed packets.
    // Keep its normal GOP lookahead, but hold the decision to wrap until
    // the decoder actually needs the next pass for preroll.
    // When GL already covers the next independent head, the decoder
    // needs less lead. Leave the branch to the original tail open longer.
    GpuLoopCache marker = openingFrames;
    boolean covered = !streaming && !referencePrefix && speed <= 1.05f
        && ((decodedPrefixCache != null && decodedPrefixPlan != null && decodedPrefixPlan.endUs >= 180_000L)
            || (marker != null && marker.retainedOpeningUs() >= 180_000L));
    decodedHeadClockUs = covered && playing ? positionUs : Long.MAX_VALUE;
    long leadUs = streaming ? 1_600_000L : 850_000L;
    boundaryReadLimitUs = positionUs + (long) (leadUs * Math.max(1f, speed));
    GpuLoopCache frames = openingFrames;
    if (frames == null) return;
    if (frames.releasedMarker()) openingFrames = null;
    else frames.followPlayer(this, positionUs, speed, playing, submittedUs);
  }

  private final boolean referencePrefix;
  public static final long MIN_WARM_RANGE_MS = 500;
  private final int fullCacheBudget;
  private final HashMap<Long, AudioSlice> audioSlices = new HashMap<>();
  private long seekFloorUs;
  // Published once, on the playback looper. Until the last committed pass
  // finishes the UI must still map queued timestamps to the correct cycle.
  private volatile long lastCycle = Long.MAX_VALUE;
  private long decodedReplayUntilUs;
  private long decodedHeadClockUs = Long.MAX_VALUE;
  private long boundaryReadLimitUs = Long.MAX_VALUE;
  private boolean parkingVideo;
  boolean discardedAudioCycle(long cycle) { return cycle > lastCycle; }

  public long mediaPositionMs(long positionMs) {
    long cycle = Math.min(positionMs / (durationUs / 1000), lastCycle);
    return startUs / 1000 + positionMs - cycle * (durationUs / 1000);
  }

  long endOfReplayUs() {
    return lastCycle == Long.MAX_VALUE ? Long.MAX_VALUE : (lastCycle + 1) * durationUs;
  }

  public boolean finishedReplay(long positionMs) {
    return positionMs * 1000 >= endOfReplayUs();
  }

  boolean isLastCycle(long cycle) { return cycle == lastCycle; }

  /** Called on the playback looper, between sample reads. Never flush a live decoder. */
  public boolean continuePastEnd(long positionMs) {
    Period period = activePeriod;
    if (period == null || period.active.isEmpty() || opening || failure != null) return false;
    long cycle = positionMs * 1000 / durationUs;
    for (Stream stream : period.active) {
      // Both decoders must change course on the same pass. Already submitted
      // dependencies at B or preroll for A cannot be withdrawn from a codec.
      if (stream.video && (parkingVideo || stream.holdingNextPass())) continue;
      if (!stream.video && stream.cached && !streaming) continue;
      boolean committed = stream.waitingForStandby || stream.collectingTail
          || stream.collectingShortTail || stream.replayingTail || stream.trailingMarkers > 0
          && stream.markerCycle == stream.cycle;
      cycle = Math.max(cycle, stream.cycle + (committed ? 1 : 0));
    }
    // Cached audio can be several passes ahead. Its reader already
    // branches to the original tail when cycle > lastCycle. The renderer
    // drops surplus outputs without stopping the audio clock.
    lastCycle = cycle;
    if (openingFrames != null) openingFrames.stopReplayAt(endOfReplayUs());
    period.connectContinuation();
    period.callback.onContinueLoadingRequested(period);
    com.enricoros.nreal.AppLog.i("ProgressiveLoop", "Following original stream at "
        + endOfReplayUs() / 1000 + "ms, position=" + positionMs);
    return true;
  }

  void parkVideo() {
    parkingVideo = true;
    decodedReplayUntilUs = Long.MAX_VALUE;
  }

  void resumeParkedVideo() {
    parkingVideo = false;
    decodedReplayUntilUs = endOfReplayUs();
    for (Stream stream : activePeriod.active) {
      if (!stream.video) continue;
      // The decoder already holds the references for B. Rebase unread
      // packets only. Flushing here would cost a whole GOP on a late Clear.
      stream.cycle = stream.parkedAtEnd ? lastCycle + 1 : lastCycle;
      stream.parkedAtEnd = false;
      stream.pending = null;
    }
  }

  private long nextTag = -1;
  private SharedMemory memory;
  private ByteBuffer bytes;
  private int writePosition;
  private SharedMemory fullMemory;
  private ByteBuffer fullBytes;
  private int fullWritePosition;
  private long fullCaptureCycle;
  private boolean fullCacheReady;
  private volatile IOException failure;
  private volatile Period activePeriod;
  private PrefixPlan decodedPrefixPlan;
  private GpuLoopCache decodedPrefixCache;
  private boolean collectingFirstPrefix;

  static final class PrefixPlan {
    final long endUs;
    final int syncIndex;
    final long[] positionsUs;
    PrefixPlan(long endUs, int syncIndex, long[] positionsUs) {
      this.endUs = endUs;
      this.syncIndex = syncIndex;
      this.positionsUs = positionsUs;
    }
  }

  PrefixPlan decodedPrefixPlan() { return decodedPrefixPlan; }

  void enableDecodedPrefix(GpuLoopCache cache, long positionUs, boolean playing) {
    boolean matched = !cache.failed && cache.matchesPrefixPlan(decodedPrefixPlan);
    // The compressed queue can get a complete cycle ahead. Don't enqueue
    // a second expensive preroll while GL is finishing the first copy.
    // Yield only video read-ahead, with at least a second of input queued.
    collectingFirstPrefix = matched && !cache.complete && playing && constrainedOpeningPrefix()
        && seekFloorUs == 0 && positionUs < durationUs + decodedPrefixPlan.endUs + 80_000L
        && positionUs < 2 * durationUs - 1_000_000L;
    if (matched && cache.complete)
      decodedPrefixCache = cache;
    else if (!cache.hasOmittedPrefix()) decodedPrefixCache = null;
  }

  public boolean usesReferencePrefix() { return referencePrefix; }

  public ProgressiveLoopSource(MediaSource child, long startMs, long endMs,
      int fullCacheBudget, boolean referencePrefix) {
    super(child);
    this.referencePrefix = referencePrefix;
    startUs = Math.multiplyExact(startMs, 1000L);
    long endUs = Math.multiplyExact(endMs, 1000L);
    durationUs = endUs - startUs;
    if (startUs < 0 || durationUs <= 0) throw new IllegalArgumentException("Invalid AB range");
    streaming = durationUs > 4_000_000L;
    this.fullCacheBudget = streaming ? Math.max(0, Math.min(fullCacheBudget, MAX_FULL_CACHE_BYTES)) : 0;
  }

  /** Bound all input to the beginning of cycle zero until B is known. */
  public static ProgressiveLoopSource opening(MediaSource child, long startMs,
      boolean deferVideo, boolean referencePrefix, boolean seekLiveIdr) {
    ProgressiveLoopSource source = new ProgressiveLoopSource(child, startMs, startMs + 4000L, 0, referencePrefix);
    source.videoDeferred = deferVideo;
    source.startWithAudio = deferVideo;
    source.seekLiveIdr = seekLiveIdr;
    source.opening = true;
    return source;
  }

  boolean isOpening() { return opening; }

  long nextSyncOffsetUs() {
    Period period = activePeriod;
    if (period == null || !period.primaryPrepared) return 0;
    return period.child.getAdjustedSeekPositionUs(startUs + 1, SeekParameters.NEXT_SYNC) - startUs;
  }

  boolean hasLongSeekPreroll() {
    Period period = activePeriod;
    if (period == null || !period.primaryPrepared) return false;
    long syncUs = period.child.getAdjustedSeekPositionUs(childStart(0), SeekParameters.PREVIOUS_SYNC);
    return syncUs >= 0 && startUs - syncUs >= LONG_HEVC_PREROLL_US;
  }

  boolean needsParallelPreroll() {
    return needsStreamingPreroll() || (!startWithAudio && durationUs > 1_000_000L);
  }

  boolean needsStreamingPreroll() { return streaming && !seekLiveIdr; }

  /** Called on the playback looper ahead of play(). No submitted sample crosses B. */
  public void finishOpening(long lengthMs, boolean accelerated) {
    acceleratedOpening = accelerated;
    if (!opening || lengthMs < MIN_WARM_RANGE_MS) throw new IllegalStateException("Invalid range");
    durationUs = lengthMs * 1000L;
    if (startWithAudio && showingOpening() && durationUs > 1_000_000L) {
      long coveredUs = openingFrames.recordedOpeningUs() - 150_000L;
      openingEntryLimitUs = Math.min(durationUs - 100_000L,
          Math.min(referencePrefix ? 2_550_000L : 1_350_000L, coveredUs));
      if (seekLiveIdr) startWithAudio = openingEntryLimitUs >= 450_000L;
    }
    opening = false;
    streaming = durationUs > 4_000_000L;
    if (activePeriod != null) {
      if (streaming) activePeriod.startStandby(0);
      if (activePeriod.callback != null) activePeriod.callback.onContinueLoadingRequested(activePeriod);
    }
  }

  /** Budget a complete compressed traversal without reserving unbounded decoded frames. */
  public static int fullCacheBudgetBytes(long durationMs, long bitrateBps, long availableBytes) {
    if (durationMs <= 4000 || bitrateBps <= 0 || availableBytes <= 1024L * 1024 * 1024) return 0;
    // Include a variable-bitrate margin and both boundary GOPs. Keep separate headroom
    // for the decoders, the base shared arena and the two existing progressive queues.
    double estimate = durationMs * (bitrateBps / 8000d) * 1.25 + 64d * 1024 * 1024;
    long budget = Math.min(MAX_FULL_CACHE_BYTES, Math.max(0, availableBytes - 1024L * 1024 * 1024));
    return estimate <= budget ? (int) Math.ceil(estimate) : 0;
  }

  public long durationUs() { return durationUs; }

  boolean startsInsideRetainedInterval() { return !streaming && seekFloorUs > 0; }

  // Only video uses this predicate. Its visible PTS are even microseconds and hidden
  // pictures use the intervening odd values in the same cycle. This avoids sending
  // timestamps many seconds backwards to a codec after each repeated GOP.
  public boolean isHidden(long positionUs) {
    return (positionUs & 1L) != 0 || positionUs < Math.max(seekFloorUs, decodedReplayUntilUs);
  }

  public long gopBoundaryUs(long positionUs) {
    return (positionUs & 1L) != 0
        ? Math.floorDiv(positionUs, durationUs) * durationUs : positionUs;
  }



  static final class AudioSlice {
    final long relativeUs, cycle, seekFloorUs;
    AudioSlice(long relativeUs, long cycle, long seekFloorUs) {
      this.relativeUs = relativeUs;
      this.cycle = cycle;
      this.seekFloorUs = seekFloorUs;
    }
  }

  AudioSlice audioSlice(long positionUs) { return audioSlices.get(positionUs); }
  void releaseAudioSlice(long positionUs) { audioSlices.remove(positionUs); }

  boolean hasRetainedVideo() {
    Period period = activePeriod;
    if (streaming || period == null) return false;
    for (Stream stream : period.active) {
      if (stream.video) return stream.cached;
    }
    return false;
  }

  boolean hasLongPreroll() {
    Period period = activePeriod;
    if (period == null) return false;
    for (Stream stream : period.active) {
      if (stream.video && !stream.packets.isEmpty())
        return stream.packets.get(0).ptsUs < -150_000L;
    }
    return false;
  }

  boolean prefixPlanSealed() {
    Period period = activePeriod;
    if (period == null) return false;
    for (Stream stream : period.active) {
      if (stream.video) return stream.cached || stream.headReady;
    }
    return false;
  }

  long[] retainedVideoPositionsUs() {
    Period period = activePeriod;
    if (streaming || period == null) return null;
    for (Stream stream : period.active) {
      if (!stream.video || !stream.cached) continue;
      return stream.packets.stream().filter(packet -> !stream.hidden(packet))
          .mapToLong(packet -> packet.ptsUs & ~1L).distinct().sorted().toArray();
    }
    return null;
  }

  @Override public Timeline getInitialTimeline() { return null; }

  @Override protected void onChildSourceInfoRefreshed(Timeline child) {
    refreshSourceInfo(new ForwardingTimeline(child) {
      @Override public Window getWindow(int index, Window window, long projectionUs) {
        super.getWindow(index, window, projectionUs);
        window.durationUs = VIRTUAL_DURATION_US;
        window.defaultPositionUs = 0;
        return window;
      }
      @Override public Period getPeriod(int index, Period period, boolean setIds) {
        super.getPeriod(index, period, setIds);
        period.durationUs = VIRTUAL_DURATION_US;
        return period;
      }
    });
  }

  @Override public MediaPeriod createPeriod(MediaPeriodId id, Allocator allocator, long positionUs) {
    if (activePeriod != null) throw new IllegalStateException("Multiple AB periods");
    failure = null;
    try {
      memory = SharedMemory.create("ab-progressive-samples", MAX_BYTES);
      bytes = memory.mapReadWrite();
    } catch (Exception error) {
      failure = new IOException("Unable to allocate AB sample RAM", error);
    }
    if (failure == null && fullCacheBudget > 0) {
      try {
        fullMemory = SharedMemory.create("ab-retained-interval", fullCacheBudget);
        fullBytes = fullMemory.mapReadWrite();
        fullCaptureCycle = firstCompleteCycle(positionUs);
      } catch (Exception | OutOfMemoryError error) {
        releaseFullStorage();
      }
    }
    // Preloaded sample queues transfer to the player's allocator at adoption.
    // Charge further reads against that allocator instead of an unused second counter.
    boolean preloaded = mediaSource instanceof androidx.media3.exoplayer.source.preload.PreloadMediaSource;
    Allocator firstAllocator = streaming && !preloaded
        ? new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE) : allocator;
    seekFloorUs = positionUs;
    try {
      activePeriod = new Period(mediaSource.createPeriod(id, firstAllocator, firstChildStart(positionUs)), id, firstAllocator);
      return activePeriod;
    } catch (RuntimeException error) {
      releaseStorage();
      throw error;
    }
  }

  @Override public void releasePeriod(MediaPeriod period) {
    Period wrapper = (Period) period;
    try {
      if (!wrapper.childReleased) mediaSource.releasePeriod(wrapper.child);
    } finally {
      try {
        if (wrapper.standby != null) mediaSource.releasePeriod(wrapper.standby);
      } finally {
        activePeriod = null;
        releaseStorage();
      }
    }
  }

  private void releaseStorage() {
    decodedPrefixPlan = null;
    decodedPrefixCache = null;
    audioSlices.clear();
    releaseBaseStorage();
    releaseFullStorage();
  }

  private void releaseBaseStorage() {
    if (bytes != null) SharedMemory.unmap(bytes);
    if (memory != null) memory.close();
    bytes = null;
    memory = null;
    writePosition = 0;
  }

  private void releaseFullStorage() {
    if (fullBytes != null) SharedMemory.unmap(fullBytes);
    if (fullMemory != null) fullMemory.close();
    fullBytes = null;
    fullMemory = null;
    fullWritePosition = 0;
    fullCacheReady = false;
  }

  private long firstCompleteCycle(long positionUs) {
    return Math.floorDiv(positionUs, durationUs) + (Math.floorMod(positionUs, durationUs) == 0 ? 0 : 1);
  }

  private void abandonFullCapture() {
    if (fullCacheReady) throw new IllegalStateException("Committed AB interval cannot be abandoned");
    if (activePeriod != null) {
      for (Stream stream : activePeriod.active) stream.resetFullCapture();
    }
    releaseFullStorage();
    com.enricoros.nreal.AppLog.i("ProgressiveLoop", "Full interval exceeds capture constraints; keeping streamed loop");
  }

  public static long openingPositionUs(long startMs) {
    return Math.max(0, Math.multiplyExact(startMs, 1000L) - 100_000L);
  }

  private long childStart(long positionUs) {
    // Include AAC overlap samples before A as well as video random-access preroll.
    long relative = Math.floorMod(positionUs, durationUs);
    return relative == 0 ? openingPositionUs(startUs / 1000L)
        : Math.max(0, startUs + relative - 100_000L);
  }

  private long firstChildStart(long positionUs) {
    // A short loop must cache the entire interval, even when playback starts inside it.
    // Decoder/audio clipping will suppress output before the requested virtual position.
    return childStart(streaming ? positionUs : 0);
  }

  private long virtualPosition(long positionUs) {
    if (positionUs == C.TIME_END_OF_SOURCE || positionUs == C.TIME_UNSET) return positionUs;
    return Math.max(0, positionUs - startUs);
  }

  private Packet store(DecoderInputBuffer input) throws IOException {
    if (failure != null) throw failure;
    if (input.isEncrypted() || input.hasSupplementalData())
      throw new IOException("Encrypted or supplemental samples not supported");
    int size = input.data == null ? 0 : input.data.position();
    int capacity = streaming ? MAX_BYTES - TAIL_BYTES : MAX_BYTES;
    if (size <= 0 || size > capacity - writePosition)
      throw new IOException("AB sample RAM limit reached");
    int offset = writePosition;
    ByteBuffer data = input.data.duplicate();
    data.flip();
    bytes.position(offset);
    bytes.put(data);
    writePosition += size;
    return new Packet(input.timeUs - startUs, offset, size,
        input.isKeyFrame() ? C.BUFFER_FLAG_KEY_FRAME : 0);
  }

  private static final class Packet {
    final long ptsUs;
    final int offset, size, flags;
    Packet(long ptsUs, int offset, int size, int flags) {
      this.ptsUs = ptsUs;
      this.offset = offset;
      this.size = size;
      this.flags = flags;
    }
  }

  private final class Period implements MediaPeriod, MediaPeriod.Callback {
    final MediaPeriod child;
    final MediaPeriodId id;
    final Allocator allocator;
    final DefaultAllocator standbyAllocator = new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE);
    MediaPeriod standby;
    boolean primaryPrepared;
    boolean standbyPrepared;
    long periodCycle;
    long primaryCycleParity;
    long lastLoadingWakeMs;
    int rendererCount;
    Callback callback;
    final ArrayList<Stream> active = new ArrayList<>();
    Period(MediaPeriod child, MediaPeriodId id, Allocator allocator) {
      this.child = child;
      this.id = id;
      this.allocator = allocator;
    }

    @Override public void prepare(Callback callback, long positionUs) {
      this.callback = callback;
      child.prepare(this, firstChildStart(positionUs));
    }
    @Override public void onPrepared(MediaPeriod prepared) {
      if (prepared == child) { primaryPrepared = true; callback.onPrepared(this); }
      else if (prepared == standby && !fullCacheReady) prepareStandbyTracks();
    }
    @Override public void onContinueLoadingRequested(MediaPeriod ignored) {
      callback.onContinueLoadingRequested(this);
    }
    @Override public void maybeThrowPrepareError() throws IOException {
      if (failure != null) throw failure;
      if (cached()) return;
      child.maybeThrowPrepareError();
      if (standby != null && !standbyPrepared && !fullCacheReady) standby.maybeThrowPrepareError();
    }
    @Override public TrackGroupArray getTrackGroups() { return child.getTrackGroups(); }

    @Override public long selectTracks(ExoTrackSelection[] selections, boolean[] retain,
        SampleStream[] streams, boolean[] reset, long positionUs) {
      boolean firstSelection = active.isEmpty();
      if (firstSelection) seekFloorUs = positionUs;
      rendererCount = streams.length;
      SampleStream[] children = new SampleStream[streams.length];
      for (int i = 0; i < streams.length; i++) {
        if (streams[i] != null) children[i] = ((Stream) streams[i]).child;
      }
      child.selectTracks(selections, retain, children, reset, firstChildStart(positionUs));
      for (int i = 0; i < streams.length; i++) {
        Stream previous = (Stream) streams[i];
        if (previous != null && previous.child != children[i]) {
          active.remove(previous);
          streams[i] = null;
        }
        if (children[i] != null && streams[i] == null) {
          Format format = selections[i].getSelectedFormat();
          boolean video = format.sampleMimeType != null && format.sampleMimeType.startsWith("video/");
          boolean audio = format.sampleMimeType != null && format.sampleMimeType.startsWith("audio/");
          if (!video && !audio) {
            failure = new IOException("Unsupported AB track: " + format.sampleMimeType);
          }
          Stream stream = new Stream(children[i], video, format, i,
              selections[i].getTrackGroup().id, selections[i].getSelectedIndexInTrackGroup());
          stream.cycle = positionUs / durationUs;
          stream.captureHead = Math.floorMod(positionUs, durationUs) == 0;
          active.add(stream);
          streams[i] = stream;
          reset[i] = true;
        }
      }
      if (!firstSelection) {
        for (boolean changed : reset) if (changed) {
          failure = new IOException("Track selection changed during retained AB playback");
          break;
        }
      }
      startStandby(positionUs);
      return positionUs;
    }

    private void startStandby(long positionUs) {
      if (streaming && standby == null && !active.isEmpty()) {
        fullCaptureCycle = firstCompleteCycle(positionUs);
        periodCycle = positionUs / durationUs;
        primaryCycleParity = periodCycle & 1;
        standby = mediaSource.createPeriod(id.copyWithWindowSequenceNumber(id.windowSequenceNumber + 1),
            standbyAllocator, childStart(0));
        standby.prepare(this, childStart(0));
      }
    }

    private void prepareStandbyTracks() {
      TrackGroupArray groups = standby.getTrackGroups();
      ExoTrackSelection[] selections = new ExoTrackSelection[rendererCount];
      SampleStream[] streams = new SampleStream[rendererCount];
      for (Stream stream : active) {
        for (int i = 0; i < groups.length && selections[stream.rendererIndex] == null; i++) {
          TrackGroup group = groups.get(i);
          for (int j = 0; j < group.length; j++) {
            Format candidate = group.getFormat(j);
            if (stream.groupId.equals(group.id) && stream.trackIndex == j
                && java.util.Objects.equals(stream.format.sampleMimeType, candidate.sampleMimeType)
                && java.util.Objects.equals(stream.format.codecs, candidate.codecs)) {
              selections[stream.rendererIndex] = new FixedTrackSelection(group, j);
              break;
            }
          }
        }
        if (selections[stream.rendererIndex] == null) {
          failure = new IOException("Standby track differs from first traversal");
          return;
        }
      }
      standby.selectTracks(selections, new boolean[rendererCount], streams,
          new boolean[rendererCount], childStart(0));
      for (Stream stream : active) stream.otherChild = streams[stream.rendererIndex];
      standbyPrepared = true;
      callback.onContinueLoadingRequested(this);
    }

    boolean primaryFor(long cycle) { return (cycle & 1) == primaryCycleParity; }
    MediaPeriod periodFor(long cycle) { return primaryFor(cycle) ? child : standby; }
    Allocator allocatorFor(long cycle) { return primaryFor(cycle) ? allocator : standbyAllocator; }

    private void discardConsumed(long cycle) {
      long read = Long.MAX_VALUE;
      for (Stream stream : active) {
        if (!stream.cached && stream.cycle == cycle) read = Math.min(read, stream.lastReadUs);
      }
      if (read != Long.MAX_VALUE && read > 200_000L)
        periodFor(cycle).discardBuffer(startUs + read - 200_000L, false);
    }

    private long minCycle() {
      long result = Long.MAX_VALUE;
      for (Stream stream : active) if (!stream.cached) result = Math.min(result, stream.cycle);
      return result == Long.MAX_VALUE ? periodCycle : result;
    }

    MediaPeriod continuation;
    boolean childReleased;
    boolean fromCache;

    void connectContinuation() {
      if (lastCycle == Long.MAX_VALUE || continuation != null) return;
      if (cached()) {
        // Short loops leave the extractor exactly after the retained tail.
        // Long loops can rotate both readers away from B before capture seals.
        fromCache = true;
        continuation = child;
        if (streaming) child.seekToUs(Math.max(0, startUs + durationUs - 1_000_000L));
      } else {
        for (Stream stream : active) if (stream.cached || stream.cycle != lastCycle) return;
        continuation = streaming ? periodFor(lastCycle) : child;
        if (continuation == null) return;
      }
      callback.onContinueLoadingRequested(this);
    }

    private long continuationPosition(long positionUs) {
      return startUs + Math.max(fromCache ? durationUs : 0, positionUs - lastCycle * durationUs);
    }

    private long continuedBuffer(long childUs) {
      if (childUs == C.TIME_END_OF_SOURCE) return childUs;
      return lastCycle * durationUs + Math.max(fromCache ? durationUs : 0, virtualPosition(childUs));
    }

    void startedLinearRead() {
      for (Stream stream : active) if (!stream.linear) return;
      for (Stream stream : active) {
        stream.clearHead();
        stream.continuationTail.clear();
        stream.resetFullCapture();
        stream.forgetSuffix();
      }
      releaseBaseStorage();
      releaseFullStorage();
      if (continuation == standby) {
        childReleased = true;
        mediaSource.releasePeriod(child);
      } else if (standby != null) {
        mediaSource.releasePeriod(standby);
        standby = null;
      }
    }

    void wrapped() {
      connectContinuation();
      if (continuation != null) return;
      if (cached()) {
        // Every track now reads the immutable interval instead of either child queue.
        releaseBaseStorage();
        callback.onContinueLoadingRequested(this);
        return;
      }
      long next = minCycle();
      if (next <= periodCycle) return;
      if (!standbyPrepared) return;
      MediaPeriod previous = periodFor(periodCycle);
      periodCycle = next;
      previous.seekToUs(childStart(0));
      callback.onContinueLoadingRequested(this);
      com.enricoros.nreal.AppLog.i("ProgressiveLoop", "Rotated RAM period for cycle=" + next);
    }

    boolean canAdvance(long cycle) {
      // The audio and video renderers consume different amounts of read-ahead. Do
      // not reuse a child period while the other track is still reading from it.
      return fullCacheReady || (standbyPrepared && cycle <= periodCycle);
    }

    void maybeCommitFullCapture() {
      if (fullBytes == null || fullCacheReady || active.isEmpty()) return;
      for (Stream stream : active) if (!stream.fullCaptureSealed) return;
      for (Stream stream : active) {
        if (!java.util.Objects.equals(stream.fullCaptureFormat, stream.format)) {
          abandonFullCapture();
          return;
        }
      }
      fullCacheReady = true;
      com.enricoros.nreal.AppLog.i("ProgressiveLoop", "Complete AB interval retained in RAM: bytes=" + fullWritePosition);
    }

    void wakeLoader() {
      long now = android.os.SystemClock.elapsedRealtime();
      if (now - lastLoadingWakeMs >= 100) {
        lastLoadingWakeMs = now;
        callback.onContinueLoadingRequested(this);
      }
    }

    boolean cached() {
      if (active.isEmpty()) return false;
      for (Stream stream : active)
        if (!stream.cached && !(stream.video && recordedRange)) return false;
      return true;
    }

    @Override public void discardBuffer(long positionUs, boolean toKeyframe) {
      if (continuation != null) {
        if (positionUs >= lastCycle * durationUs) continuation.discardBuffer(continuationPosition(positionUs), toKeyframe);
        return;
      }
      if (cached()) return;
      if (streaming) {
        if (positionUs / durationUs >= periodCycle)
          periodFor(periodCycle).discardBuffer(startUs + Math.floorMod(positionUs, durationUs), toKeyframe);
      } else if (!cached()) child.discardBuffer(startUs + Math.min(positionUs, durationUs), toKeyframe);
    }
    @Override public long readDiscontinuity() {
      if (continuation != null) {
        long result = continuation.readDiscontinuity();
        return result == C.TIME_UNSET ? result : continuedBuffer(result);
      }
      if (cached()) return C.TIME_UNSET;
      long discontinuity = periodFor(streaming ? periodCycle : 0).readDiscontinuity();
      if (streaming && discontinuity != C.TIME_UNSET) return periodCycle * durationUs + virtualPosition(discontinuity);
      return virtualPosition(discontinuity);
    }
    @Override public long seekToUs(long positionUs) {
      audioSlices.clear();
      seekFloorUs = positionUs;
      if (openingFrames != null) {
        openingFrames.resetOpeningReplay();
        if (recordedRange) openingFrames.seekRecording(positionUs);
      }
      for (Stream stream : active) stream.openingSync = null;
      if (decodedPrefixCache != null) decodedPrefixCache.resetPrefixReplay();
      if (streaming && fullCacheReady) {
        for (Stream stream : active) {
          stream.activateFullCache();
          stream.seekCached(positionUs);
        }
        releaseBaseStorage();
      } else if (streaming) {
        if (fullBytes != null) {
          fullWritePosition = 0;
          fullCaptureCycle = firstCompleteCycle(positionUs);
          for (Stream stream : active) stream.resetFullCapture();
        }
        periodCycle = positionUs / durationUs;
        if (!standbyPrepared) primaryCycleParity = periodCycle & 1;
        boolean completeHead = !active.isEmpty();
        for (Stream stream : active) completeHead &= stream.headReady;
        if (!completeHead) {
          decodedPrefixPlan = null;
          decodedPrefixCache = null;
          // Both tracks share a single storage arena. Reset them together, otherwise
          // a partly retained audio or video head may refer to overwritten bytes.
          writePosition = 0;
          for (Stream stream : active) stream.clearHead();
        }
        periodFor(periodCycle).seekToUs(childStart(positionUs));
        if (standbyPrepared) periodFor(periodCycle + 1).seekToUs(childStart(0));
        for (Stream stream : active) stream.seekStreaming(positionUs);
      } else if (cached()) {
        for (Stream stream : active)
          if (!recordedRange || !stream.video) stream.seekCached(positionUs);
      } else {
        decodedPrefixPlan = null;
        decodedPrefixCache = null;
        writePosition = 0;
        child.seekToUs(childStart(0));
        for (Stream stream : active) stream.resetFirst(positionUs);
      }
      return positionUs;
    }
    @Override public long getAdjustedSeekPositionUs(long positionUs, SeekParameters parameters) {
      return positionUs;
    }
    @Override public long getBufferedPositionUs() {
      if (continuation != null) {
        return continuedBuffer(continuation.getBufferedPositionUs());
      }
      if (cached()) return C.TIME_END_OF_SOURCE;
      if (!primaryPrepared || (streaming && !primaryFor(periodCycle) && !standbyPrepared)) return 0;
      if (!streaming) return cached() ? C.TIME_END_OF_SOURCE : virtualPosition(child.getBufferedPositionUs());
      long buffered = virtualPosition(periodFor(periodCycle).getBufferedPositionUs());
      if (buffered == C.TIME_END_OF_SOURCE || buffered >= durationUs) {
        long following = standbyPrepared ? virtualPosition(periodFor(periodCycle + 1).getBufferedPositionUs()) : 0;
        if (following == C.TIME_END_OF_SOURCE) following = durationUs;
        return (periodCycle + 1) * durationUs + Math.min(durationUs, Math.max(0, following));
      }
      return periodCycle * durationUs + Math.max(0, buffered);
    }
    @Override public long getNextLoadPositionUs() {
      if (continuation != null) {
        return continuedBuffer(continuation.getNextLoadPositionUs());
      }
      if (cached()) return C.TIME_END_OF_SOURCE;
      // Do not stop loading because the next sync sample is further past B
      // than the ordinary forward-buffer limit, especially on long-GOP AVC.
      for (Stream stream : active) {
        if (stream.collectingShortTail || stream.collectingTail) return stream.cycle * durationUs + durationUs;
      }
      if (streaming && primaryPrepared && (primaryFor(periodCycle) || standbyPrepared)) {
        long current = virtualPosition(periodFor(periodCycle).getNextLoadPositionUs());
        if (current != C.TIME_END_OF_SOURCE)
          return periodCycle * durationUs + Math.max(0, current);
      }
      return streaming ? getBufferedPositionUs() : cached() ? C.TIME_END_OF_SOURCE : virtualPosition(child.getNextLoadPositionUs());
    }
    @Override public boolean continueLoading(LoadingInfo info) {
      if (continuation != null) {
        // The standby extractor has a separate allocator invisible to
        // DefaultLoadControl. Keep the same byte ceiling after Clear, even
        // when an eight-second read-ahead would be hundreds of megabytes.
        long position = continuationPosition(info.playbackPositionUs);
        Allocator owner = continuation == child ? allocator : standbyAllocator;
        if (owner.getTotalBytesAllocated() >= 112 * 1024 * 1024
            && continuation.getBufferedPositionUs() > position + 500_000L) return false;
        return continuation.continueLoading(loadingInfo(info, position));
      }
      if (cached()) return false;
      if (!primaryPrepared) return child.continueLoading(loadingInfo(info, childStart(0)));
      // A deferred decoder can replay the complete recording. Keep
      // enough interleaved audio ready for that whole first pass.
      if (opening && (allocator.getTotalBytesAllocated() >= (videoDeferred ? 96 : 48) * 1024 * 1024
          || virtualPosition(child.getBufferedPositionUs()) >= (videoDeferred ? 2_500_000L : 1_000_000L)))
        return false;
      if (streaming) {
        if (!primaryFor(periodCycle) && !standbyPrepared) return false;
        long relative = Math.max(0, Math.min(durationUs, info.playbackPositionUs - periodCycle * durationUs));
        int currentBudget = 96 * 1024 * 1024;
        discardConsumed(periodCycle);
        MediaPeriod current = periodFor(periodCycle);
        long buffered = virtualPosition(current.getBufferedPositionUs());
        boolean loading = false;
        if (buffered != C.TIME_END_OF_SOURCE
            && (allocatorFor(periodCycle).getTotalBytesAllocated() < currentBudget
                || buffered < relative + 500_000L))
          loading = current.continueLoading(loadingInfo(info, startUs + relative));
        if (standbyPrepared && (buffered == C.TIME_END_OF_SOURCE || buffered >= relative + 500_000L)) {
          MediaPeriod next = periodFor(periodCycle + 1);
          long ahead = virtualPosition(next.getBufferedPositionUs());
          if (ahead != C.TIME_END_OF_SOURCE && ahead < Math.min(durationUs + 1_000_000L, 2_500_000L)
              && allocatorFor(periodCycle + 1).getTotalBytesAllocated() < 72 * 1024 * 1024)
            loading |= next.continueLoading(loadingInfo(info, startUs));
        }
        return loading;
      }
      return !cached() && child.continueLoading(new LoadingInfo.Builder()
          .setPlaybackPositionUs(startUs + Math.min(info.playbackPositionUs, durationUs))
          .setPlaybackSpeed(info.playbackSpeed)
          .setLastRebufferRealtimeMs(info.lastRebufferRealtimeMs).build());
    }
    private LoadingInfo loadingInfo(LoadingInfo info, long positionUs) {
      return new LoadingInfo.Builder().setPlaybackPositionUs(positionUs)
          .setPlaybackSpeed(info.playbackSpeed).setLastRebufferRealtimeMs(info.lastRebufferRealtimeMs).build();
    }
    @Override public boolean isLoading() {
      if (continuation != null) return continuation.isLoading();
      return !cached() && (child.isLoading() || (streaming && standby != null && standby.isLoading()));
    }
    @Override public void reevaluateBuffer(long positionUs) {
      if (continuation != null) {
        continuation.reevaluateBuffer(continuationPosition(positionUs));
        return;
      }
      if (cached()) return;
      if (streaming) periodFor(periodCycle).reevaluateBuffer(startUs + Math.max(0,
          Math.min(durationUs, positionUs - periodCycle * durationUs)));
      else if (!cached()) child.reevaluateBuffer(startUs + Math.min(positionUs, durationUs));
    }
  }

  private final class Stream implements SampleStream {
    final SampleStream child;
    SampleStream otherChild;
    final int rendererIndex;
    final String groupId;
    final int trackIndex;
    final boolean video;
    final ArrayList<Packet> packets = new ArrayList<>();
    final ArrayList<Packet> fullPackets = new ArrayList<>();
    final java.util.IdentityHashMap<Packet, Packet> fullHeadCopies = new java.util.IdentityHashMap<>();
    Format fullCaptureFormat;
    boolean fullCaptureSealed, fullFormatPending;
    final DecoderInputBuffer stage =
        new DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT);
    Format format;
    boolean cached, formatSent;
    private boolean checkedOpening;
    private int openingCursor, openingCount;
    private Packet openingSync;
    Packet pending;
    long pendingTimeUs;
    long cycle;
    int index;
    final ArrayList<Long> headOriginalPts = new ArrayList<>();
    boolean headReady, replayingHead, captureHead = true, waitingForStandby;
    int skipIndex;
    long lastReadUs;
    long markerCycle = Long.MIN_VALUE;
    long leadingMarkers, trailingMarkers;
    final ArrayList<Packet> tail = new ArrayList<>();
    boolean collectingTail, replayingTail;
    int tailIndex, tailWrite;
    // The tail arena is separate from the retained head. Keep even an empty
    // result: proving there are no reordered B pictures also costs a GOP read.
    Packet suffixMarker;
    Format suffixFormat;
    boolean suffixReady;
    boolean collectingShortTail;
    int shortTailStartOffset = Integer.MAX_VALUE;
    // Unoptimized decode order from the first picture at/after B through
    // the last sample consumed by collectShortTail. Payloads already exist
    // in the short-loop arena and the final scratch buffer.
    final ArrayList<Packet> continuationTail = new ArrayList<>();
    int continuationIndex;
    int consecutiveAfterEnd;

    private boolean endOfTail(long relativeUs) {
      // Allow a complete 16-picture reorder window, including two fields
      // per frame. A long GOP need not be buffered all the way to its next IDR.
      if (relativeUs < durationUs) {
        consecutiveAfterEnd = 0;
        return false;
      }
      return ("video/avc".equals(format.sampleMimeType) || "video/hevc".equals(format.sampleMimeType))
          && ++consecutiveAfterEnd >= 32;
    }

    Stream(SampleStream child, boolean video, Format format, int rendererIndex, String groupId, int trackIndex) {
      this.child = child;
      this.video = video;
      this.format = format;
      this.rendererIndex = rendererIndex;
      this.groupId = groupId;
      this.trackIndex = trackIndex;
    }

    void seekCached(long positionUs) {
      checkedOpening = true;
      openingCount = 0;
      pending = null;
      parkedAtEnd = false;
      collectingShortTail = false;
      markerCycle = Long.MIN_VALUE;
      index = 0;
      cycle = positionUs / durationUs;
      if (cached) {
        long target = Math.floorMod(positionUs, durationUs);
        // A retained loop is a random-access source, not a forward-only stream.
        // Start from the last usable keyframe before the seek target instead of
        // decoding the whole interval again while the audio clock runs ahead.
        for (int i = 0; i < packets.size(); i++) {
          Packet packet = packets.get(i);
          if (video) {
            if ((packet.flags & C.BUFFER_FLAG_KEY_FRAME) != 0
                && packet.ptsUs <= target) index = i;
          } else if (packet.ptsUs <= target - 100_000L) {
            index = i;
          }
        }
      }
    }
    void resetFirst(long positionUs) {
      packets.clear();
      continuationTail.clear();
      shortTailStartOffset = Integer.MAX_VALUE;
      cached = false;
      seekCached(positionUs);
    }

    void resetFullCapture() {
      fullPackets.clear();
      fullHeadCopies.clear();
      fullCaptureFormat = null;
      fullCaptureSealed = false;
    }

    private boolean capturingFullInterval() {
      return streaming && !cached && fullBytes != null && !fullCacheReady
          && !fullCaptureSealed && cycle == fullCaptureCycle;
    }

    private void retainFullSample(Packet packet, ByteBuffer sample, int sampleOffset) {
      if (!capturingFullInterval()) return;
      if (sample == null || packet.size <= 0 || fullPackets.size() >= MAX_FULL_CACHE_PACKETS
          || packet.size > fullBytes.capacity() - fullWritePosition
          || (fullCaptureFormat != null && !fullCaptureFormat.equals(format))
          || sampleOffset < 0 || packet.size > sample.limit() - sampleOffset) {
        abandonFullCapture();
        return;
      }
      try {
        ByteBuffer data = sample.duplicate();
        data.position(sampleOffset).limit(sampleOffset + packet.size);
        ByteBuffer target = fullBytes.duplicate();
        target.position(fullWritePosition);
        target.put(data);
        Packet copy = new Packet(packet.ptsUs, fullWritePosition, packet.size, packet.flags);
        fullPackets.add(copy);
        if (captureHead && !headReady && packet.offset >= 0 && packet.offset < MAX_BYTES - TAIL_BYTES) {
          fullHeadCopies.put(packet, copy);
        }
        fullWritePosition += packet.size;
        fullCaptureFormat = format;
      } catch (RuntimeException | OutOfMemoryError error) {
        abandonFullCapture();
      }
    }

    private void sealFullCapture() {
      if (!capturingFullInterval()) return;
      if (fullPackets.isEmpty() || !java.util.Objects.equals(fullCaptureFormat, format)
          || fullPackets.stream().noneMatch(packet -> !hidden(packet))) {
        abandonFullCapture();
        return;
      }
      fullCaptureSealed = true;
      activePeriod.maybeCommitFullCapture();
    }

    void activateFullCache() {
      if (cached) return;
      if (!fullCacheReady || !fullCaptureSealed) throw new IllegalStateException("Incomplete AB interval");
      packets.clear();
      packets.addAll(fullPackets);
      fullPackets.clear();
      fullHeadCopies.clear();
      fullFormatPending = !java.util.Objects.equals(format, fullCaptureFormat);
      format = fullCaptureFormat;
      headOriginalPts.clear();
      forgetSuffix();
      pending = null;
      waitingForStandby = replayingHead = false;
      cached = true;
      index = 0;
    }

    void clearHead() {
      packets.clear();
      headOriginalPts.clear();
      headReady = false;
      replayingHead = false;
      skipIndex = 0;
    }

    void seekStreaming(long positionUs) {
      checkedOpening = true;
      openingCount = 0;
      pending = null;
      clearTail();
      markerCycle = Long.MIN_VALUE;
      waitingForStandby = false;
      cycle = positionUs / durationUs;
      index = 0;
      replayingHead = headReady && !packets.isEmpty() && Math.floorMod(positionUs, durationUs) == 0;
      skipIndex = replayingHead ? 0 : headOriginalPts.size();
      captureHead = !headReady && Math.floorMod(positionUs, durationUs) == 0;
      lastReadUs = Math.floorMod(positionUs, durationUs);
    }

    private SampleStream currentChild() {
      return !streaming || activePeriod.primaryFor(cycle) ? child : otherChild;
    }

    boolean linear, parkedAtEnd;

    private SampleStream continuationInput() {
      return activePeriod.continuation == activePeriod.child ? child : otherChild;
    }

    // Consume the remainder in original decode order, including reference
    // pictures past B that precede earlier presentation timestamps.
    private int readLinear(FormatHolder holder, DecoderInputBuffer buffer, int flags) {
      // Playback may have reached the byte cap while Media3 still
      // expects more buffered time. Request another load as the queue drains.
      activePeriod.wakeLoader();
      SampleStream input = continuationInput();
      if (!linear && activePeriod.fromCache && !streaming
          && continuationIndex < continuationTail.size()) {
        Packet packet = continuationTail.get(continuationIndex);
        buffer.timeUs = lastCycle * durationUs + (video ? packet.ptsUs & ~1L : packet.ptsUs);
        buffer.setFlags(packet.flags);
        if ((flags & FLAG_OMIT_SAMPLE_DATA) == 0) {
          buffer.ensureSpaceForWrite(packet.size);
          ByteBuffer data = (packet.offset < 0 ? stage.data : bytes).duplicate();
          int offset = Math.max(0, packet.offset);
          data.limit(offset + packet.size).position(offset);
          buffer.data.put(data);
        }
        if ((flags & FLAG_PEEK) == 0) continuationIndex++;
        return C.RESULT_BUFFER_READ;
      }
      if (!linear && activePeriod.fromCache && streaming) {
        for (int budget = 256; ; budget--) {
          if (budget == 0) return C.RESULT_NOTHING_READ;
          stage.clear();
          int result = input.readData(holder, stage, FLAG_PEEK | FLAG_OMIT_SAMPLE_DATA);
          if (result == C.RESULT_FORMAT_READ && format.equals(holder.format)) continue;
          if (result != C.RESULT_BUFFER_READ) return result;
          if (stage.isEndOfStream() || stage.timeUs >= startUs + durationUs) break;
          stage.clear();
          input.readData(holder, stage, FLAG_OMIT_SAMPLE_DATA);
        }
      }
      if (!linear) {
        linear = true;
        activePeriod.startedLinearRead();
      }
      int result = input.readData(holder, buffer, flags);
      if (result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream()) {
        buffer.timeUs += lastCycle * durationUs - startUs;
        if (video) buffer.timeUs &= ~1L;
      }
      return result;
    }

    @Override public boolean isReady() {
      if (linear) return continuationInput().isReady();
      if (waitingForStandby) return activePeriod.canAdvance(cycle);
      return failure != null || cached || pending != null || replayingHead || replayingTail
          || (currentChild() != null && currentChild().isReady());
    }
    @Override public void maybeThrowError() throws IOException {
      if (failure != null) throw failure;
      if (activePeriod.continuation != null) { continuationInput().maybeThrowError(); return; }
      if (!cached && !(waitingForStandby && fullCacheReady) && currentChild() != null)
        currentChild().maybeThrowError();
    }

    private boolean hidden(Packet packet) { return packet.ptsUs < 0 || packet.ptsUs >= durationUs; }

    private long timestamp(Packet packet) throws IOException {
      if (!video) return hidden(packet) ? nextTag-- : cycle * durationUs + packet.ptsUs;
      if (!hidden(packet)) return cycle * durationUs + (packet.ptsUs & ~1L);
      if (markerCycle != cycle) {
        markerCycle = cycle;
        leadingMarkers = trailingMarkers = 0;
      }
      if (leadingMarkers + trailingMarkers >= durationUs / 2)
        throw new IOException("Too many hidden pictures for this AB interval");
      long marker = packet.ptsUs < 0 ? 1 + 2 * leadingMarkers++
          : durationUs - 1 - 2 * trailingMarkers++;
      return cycle * durationUs + marker;
    }

    private boolean isAvcIdr(Packet packet) {
      for (int i = packet.offset; i + 3 < packet.offset + packet.size; i++) {
        if (bytes.get(i) != 0 || bytes.get(i + 1) != 0 || bytes.get(i + 2) != 1) continue;
        int type = bytes.get(i + 3) & 31;
        if (type >= 1 && type <= 5) return type == 5;
      }
      return false;
    }

    private void planDecodedPrefix(boolean finished) {
      boolean avc = "video/avc".equals(format.sampleMimeType);
      boolean av1 = "video/av01".equals(format.sampleMimeType);
      if (!video || durationUs <= 1_000_000L) return;
      if (!av1 && !("video/hevc".equals(format.sampleMimeType) || (avc && streaming))) return;
      boolean balanceLanes = constrainedOpeningPrefix();
      if ((avc || av1 || balanceLanes) && !finished) return;
      if (!finished && decodedPrefixPlan != null) return;
      PrefixPlan previous = decodedPrefixPlan;
      if (finished) decodedPrefixPlan = null;
      long limitUs = avc || av1 ? 4_000_000L : balanceLanes ? 1_300_000L : 800_000L;
      for (int i = 1; i < packets.size(); i++) {
        Packet sync = packets.get(i);
        if (sync.ptsUs <= 0 || sync.ptsUs > limitUs
            || (sync.flags & C.BUFFER_FLAG_KEY_FRAME) == 0) continue;
        if (avc) {
          if (!isAvcIdr(sync)) continue;
        } else if (!av1) {
          int nal = ParallelHevcAdapter.firstVclNalType(bytes, sync.offset, sync.size);
          // Wait for the first trailing picture to exclude a leading picture.
          if (nal != 19 && nal != 20) continue;
          if (!finished) {
            if (i + 1 >= packets.size()) continue;
            Packet following = packets.get(i + 1);
            int nextNal = ParallelHevcAdapter.firstVclNalType(bytes, following.offset, following.size);
            if (nextNal < 0 || (nextNal >= 6 && nextNal <= 9)) continue;
          }
        }
        boolean closed = true;
        for (int j = 0; j < packets.size(); j++) {
          if (j < i ? packets.get(j).ptsUs >= sync.ptsUs : packets.get(j).ptsUs < sync.ptsUs) {
            closed = false;
            break;
          }
        }
        if (!closed) continue;
        long[] positions = packets.subList(0, i).stream().filter(packet -> !hidden(packet))
            .filter(packet -> avc || av1 || !referencePrefix
                || Math.max(format.averageBitrate, format.peakBitrate) <= 160_000_000
                || !LoopSamples.nonReferenceHevc(
                bytes, packet.offset, packet.size))
            .mapToLong(packet -> packet.ptsUs & ~1L).distinct().sorted().toArray();
        if (positions.length == 0) continue;
        PrefixPlan candidate = new PrefixPlan(sync.ptsUs & ~1L, i, positions);
        if (finished && previous != null && (previous.endUs != candidate.endUs
            || !java.util.Arrays.equals(previous.positionsUs, candidate.positionsUs))) {
          decodedPrefixCache = null;
          return;
        }
        decodedPrefixPlan = candidate;
        // A very short head followed by an even number of GOPs leaves
        // one lane decoding complete GOPs every cycle and the other idle
        // during the cut-off tail. Prefer a later closed entry in that case.
        if (balanceLanes && sync.ptsUs < 450_000L) {
          int remaining = 0;
          for (int j = i; j < packets.size(); j++)
            if ((packets.get(j).flags & C.BUFFER_FLAG_KEY_FRAME) != 0) remaining++;
          if (remaining > 1 && (remaining & 1) == 0) continue;
        }
        com.enricoros.nreal.AppLog.i("ProgressiveLoop", "Cacheable independent head: durationUs="
            + sync.ptsUs + " pictures=" + positions.length + " omittedInputs=" + i + " final=" + finished);
        return;
      }
      if (finished) decodedPrefixCache = null;
    }

    private void finishFirst() throws IOException {
      finishFirst(-1);
    }

    private void finishFirst(int firstTailOffset) throws IOException {
      for (Packet packet : packets)
        if (packet.offset >= shortTailStartOffset) continuationTail.add(packet);
      if (!stage.isEndOfStream() && stage.data != null && stage.data.position() > 0) {
        continuationTail.add(new Packet(stage.timeUs - startUs, -1, stage.data.position(),
            stage.isKeyFrame() ? C.BUFFER_FLAG_KEY_FRAME : 0));
      }
      if (video && packets.stream().noneMatch(packet -> !hidden(packet))) {
        // A and B may fall inside a single picture. Keep the actual picture
        // covering A and its decode dependencies instead of looping empty input.
        int covering = -1;
        for (int i = 0; i < packets.size(); i++) {
          Packet candidate = packets.get(i);
          if (candidate.ptsUs < 0
              && (covering < 0 || candidate.ptsUs > packets.get(covering).ptsUs)) covering = i;
        }
        if (covering >= 0) {
          Packet picture = packets.get(covering);
          packets.set(covering, new Packet(0, picture.offset, picture.size, picture.flags));
          // The original was submitted as hidden preroll. Replay from its keyframe.
          firstTailOffset = -1;
        }
      }
      optimizePackets();
      if (packets.isEmpty()) throw new IOException("No complete AB samples");
      if (video) {
        planDecodedPrefix(true);
      }
      cached = true;
      index = 0;
      // When the first-pass tail was collected without feeding the decoder,
      // emit its remaining dependencies before advancing to the next cycle.
      int firstTailIndex = -1;
      if (firstTailOffset >= 0) {
        for (int i = 0; i < packets.size(); i++) {
          if (packets.get(i).offset >= firstTailOffset) {
            firstTailIndex = i;
            break;
          }
        }
      }
      if (firstTailIndex >= 0) index = firstTailIndex;
      else cycle++;
      com.enricoros.nreal.AppLog.i("ProgressiveLoop", (video ? "Video" : "Audio")
          + " retained packets=" + packets.size() + " shared bytes=" + writePosition);
    }

    private int collectShortTail(FormatHolder holder) throws IOException {
      // Yield between batches of large post-B samples so the video and audio
      // renderers can keep draining while the final dependencies are collected.
      long deadlineNs = System.nanoTime() + 3_000_000L;
      for (int budget = 32; budget > 0 && (budget == 32 || System.nanoTime() < deadlineNs); budget--) {
        stage.clear();
        int result = child.readData(holder, stage, 0);
        if (result == C.RESULT_FORMAT_READ) {
          format = holder.format;
          formatSent = true;
          return result;
        }
        if (result != C.RESULT_BUFFER_READ) return result;
        long relative = stage.timeUs - startUs;
        if (stage.isEndOfStream() || (relative >= durationUs && stage.isKeyFrame())
            || endOfTail(relative)) {
          collectingShortTail = false;
          finishFirst(shortTailStartOffset);
          return C.RESULT_BUFFER_READ;
        }
        packets.add(store(stage));
      }
      activePeriod.wakeLoader();
      return C.RESULT_NOTHING_READ;
    }

    private void optimizePackets() {
      if (video) {
        while (!packets.isEmpty() && hidden(packets.get(packets.size() - 1)))
          packets.remove(packets.size() - 1);
        if (!packets.isEmpty() && format.sampleMimeType.equals("video/hevc")) {
          int count = packets.size();
          int[] offsets = new int[count], sizes = new int[count];
          boolean[] hidden = new boolean[count];
          for (int i = 0; i < count; i++) {
            Packet packet = packets.get(i);
            offsets[i] = packet.offset;
            sizes[i] = packet.size;
            hidden[i] = hidden(packet);
          }
          boolean[] retain = HevcLoopDependencies.retain(format, bytes, offsets, sizes, hidden);
          if (retain != null) {
            for (int i = count - 1; i >= 0; i--) if (!retain[i]) packets.remove(i);
          }
          packets.removeIf(packet -> hidden(packet)
              && LoopSamples.nonReferenceHevc(bytes, packet.offset, packet.size));
        }
      }
    }

    // Keep the original samples for seeks. While the recorded opening is on
    // screen, start decoding at a covered IDR or CRA instead of running
    // through several seconds of invisible frames before A.
    private int readOpening(FormatHolder holder) throws IOException {
      long deadline = System.nanoTime() + 4_000_000L;
      do {
        stage.clear();
        int result = child.readData(holder, stage, FLAG_PEEK | FLAG_OMIT_SAMPLE_DATA);
        if (result == C.RESULT_FORMAT_READ) {
          format = holder.format;
          formatSent = true;
          return result;
        }
        if (result != C.RESULT_BUFFER_READ) return result;
        long relative = stage.timeUs - startUs;
        // The recorded opening can cover a later independent AV1 frame
        // or HEVC access point while the decoder switches sources.
        boolean av1 = "video/av01".equals(format.sampleMimeType);
        // The GL marker already contains the displayed frames preceding
        // the next sync sample, even when A is close to the previous one.
        boolean avc = "video/avc".equals(format.sampleMimeType);
        boolean coveredEntry = streaming && !acceleratedOpening
            && Math.max(format.averageBitrate, format.peakBitrate) >= 140_000_000
            && (avc || "video/hevc".equals(format.sampleMimeType));
        if (!coveredEntry && !av1 && !seekLiveIdr && openingCount == 0
            && (!"video/hevc".equals(format.sampleMimeType) || relative > -LONG_HEVC_PREROLL_US)) {
          checkedOpening = true;
          break;
        }
        if (stage.isEndOfStream() || relative > openingEntryLimitUs
            || writePosition > MAX_BYTES - TAIL_BYTES - (12 << 20) || !showingOpening()) {
          checkedOpening = true;
          break;
        }
        stage.clear();
        result = child.readData(holder, stage, 0);
        if (result != C.RESULT_BUFFER_READ) return result;
        Packet packet = store(stage);
        packets.add(packet);
        openingCount++;
        if (streaming) {
          headOriginalPts.add(stage.timeUs);
          skipIndex = headOriginalPts.size();
          lastReadUs = Math.max(lastReadUs, relative);
        }
        if (stage.isKeyFrame() && relative > 0) {
          int nal = av1 || avc ? -1 : ParallelHevcAdapter.firstVclNalType(bytes, packet.offset, packet.size);
          boolean independent = av1 || (avc && isAvcIdr(packet))
              || ((nal == 19 || nal == 20 || nal == 21)
                  && (coveredEntry || packets.get(0).ptsUs <= -LONG_HEVC_PREROLL_US));
          if (independent && showingOpening()
              && openingFrames.retainOpening(relative)) {
            openingCursor = openingCount - 1;
            openingSync = packet;
            checkedOpening = true;
            break;
          }
          if (seekLiveIdr && relative >= 400_000L && (nal == 19 || nal == 20)) {
            openingCursor = openingCount - 1;
            // Keep a full decoder window ahead of the audio clock at 1.5x.
            // If no later random access point fits, use the earlier one.
            // For a short accelerated loop, entering on the last GOP lets
            // the other lane get started on the next cycle's preroll.
            long wantedUs = 400_000L;
            if (referencePrefix) wantedUs = streaming ? 1_000_000L : 1_750_000L;
            else if (Math.max(format.averageBitrate, format.peakBitrate) <= 160_000_000)
              wantedUs = 1_000_000L;
            if (relative < wantedUs) continue;
            checkedOpening = true;
            break;
          }
        }
      } while (System.nanoTime() < deadline);
      return checkedOpening ? C.RESULT_BUFFER_READ : C.RESULT_NOTHING_READ;
    }

    @Override public int readData(FormatHolder holder, DecoderInputBuffer buffer, int flags) {
      if (video && videoDeferred) return C.RESULT_NOTHING_READ;
      if (failure != null) return C.RESULT_NOTHING_READ;
      if (fullFormatPending) {
        fullFormatPending = false;
        formatSent = true;
        holder.format = format;
        return C.RESULT_FORMAT_READ;
      }
      if (formatSent && (flags & FLAG_REQUIRE_FORMAT) != 0) {
        holder.format = format;
        return C.RESULT_FORMAT_READ;
      }
      try {
        if (linear) return readLinear(holder, buffer, flags);
        if (video && openingEntryLimitUs > 0 && !checkedOpening && cycle == 0) {
          int result = readOpening(holder);
          if (result != C.RESULT_BUFFER_READ) return result;
        }
        if (pending == null && openingCursor < openingCount) {
          pending = packets.get(openingCursor++);
          pendingTimeUs = timestamp(pending);
        }
        if (video && parkingVideo && (parkedAtEnd || packets.get(index).offset >= shortTailStartOffset))
          return C.RESULT_NOTHING_READ;
        if (video && lastCycle == Long.MAX_VALUE && pending == null && !opening) {
          long relative = cached ? packets.get(index).ptsUs : lastReadUs;
          if (!parkingVideo && durationUs > 1_000_000L
              && (cycle + 1) * durationUs > boundaryReadLimitUs
              && relative >= durationUs - 100_000L) return C.RESULT_NOTHING_READ;
        }
        if (lastCycle != Long.MAX_VALUE && pending == null) {
          activePeriod.connectContinuation();
          if (cached && (cycle > lastCycle || (cycle == lastCycle
              && (streaming ? packets.get(index).ptsUs >= durationUs
                  : packets.get(index).offset >= shortTailStartOffset)))) {
            if (activePeriod.continuation == null) return C.RESULT_NOTHING_READ;
            return readLinear(holder, buffer, flags);
          }
          if (!cached && cycle == lastCycle && activePeriod.continuation != null
              && !replayingHead && skipIndex >= headOriginalPts.size() && formatSent
              && lastReadUs > 0) return readLinear(holder, buffer, flags);
        }
        if (streaming && !cached && pending == null && headReady && !replayingHead
            && !collectingTail && !replayingTail && !waitingForStandby
            && skipIndex >= headOriginalPts.size()) {
          int direct = readStreamingDirect(holder, buffer, flags);
          if (direct != Integer.MIN_VALUE) return direct;
        }
        if (streaming && !cached && pending == null) {
          int result = readStreaming(holder);
          if (result != C.RESULT_BUFFER_READ) return result;
          pendingTimeUs = timestamp(pending);
        }
        if (pending == null) {
          if (!cached) {
            if (collectingShortTail) {
              int result = collectShortTail(holder);
              if (result != C.RESULT_BUFFER_READ) return result;
            } else {
              stage.clear();
              if (opening) {
                int peek = child.readData(holder, stage, FLAG_PEEK | FLAG_OMIT_SAMPLE_DATA);
                if (peek == C.RESULT_FORMAT_READ) {
                  format = holder.format;
                  formatSent = true;
                  return peek;
                }
                if (peek != C.RESULT_BUFFER_READ) return peek;
                // Include decode-order references only when their PTS fits too.
                // Keep a margin for the last submitted audio block.
                if (stage.isEndOfStream() || stage.timeUs - startUs >= 350_000L)
                  return C.RESULT_NOTHING_READ;
                stage.clear();
              }
              int result = child.readData(holder, stage, flags & FLAG_REQUIRE_FORMAT);
              if (result == C.RESULT_FORMAT_READ) {
                format = holder.format;
                formatSent = true;
                return result;
              }
              if (result != C.RESULT_BUFFER_READ) return result;
              long rel = stage.timeUs - startUs;
              if (stage.isEndOfStream() || (rel >= durationUs && (!video || stage.isKeyFrame()))) {
                finishFirst();
              } else if (video && rel >= durationUs) {
                // Even the first traversal must not decode the entire invisible
                // GOP after B. Collect the suffix from the ordinary RAM queue
                // and feed only pictures required by the visible end of the loop.
                shortTailStartOffset = writePosition;
                packets.add(store(stage));
                consecutiveAfterEnd = 1;
                collectingShortTail = true;
                int tailResult = collectShortTail(holder);
                if (tailResult != C.RESULT_BUFFER_READ) return tailResult;
              } else {
                pending = store(stage);
                packets.add(pending);
                lastReadUs = Math.max(lastReadUs, rel);
                if (opening) {
                  headOriginalPts.add(stage.timeUs);
                  skipIndex = headOriginalPts.size();
                  lastReadUs = Math.max(lastReadUs, rel);
                }
                if (video && pending.ptsUs <= 900_000L) planDecodedPrefix(false);
              }
            }
          }
          if (cached && pending == null) {
            if (lastCycle != Long.MAX_VALUE && cycle > lastCycle) return C.RESULT_NOTHING_READ;
            if (video && cycle == 2 && index == 0 && collectingFirstPrefix) return C.RESULT_NOTHING_READ;
            if (lastCycle == Long.MAX_VALUE && holdingNextPass()) {
              if (decodedPrefixCache != null) decodedPrefixCache.beginPrefixReplay(cycle);
              return C.RESULT_NOTHING_READ;
            }
            skipDecodedPrefix();
            pending = packets.get(index);
          }
          if (pending == null) return C.RESULT_NOTHING_READ;
          pendingTimeUs = timestamp(pending);
        }
        // A CRA may be followed in decode order by leading pictures from
        // before it. The marker covers them. RASL pictures depend on the
        // previous GOP and must not enter the decoder after a random access.
        boolean skipLeading = false;
        if (openingSync != null && "video/hevc".equals(format.sampleMimeType)
            && pending.ptsUs < openingSync.ptsUs
            && pending.offset >= 0 && !hidden(pending)) {
          int type = ParallelHevcAdapter.firstVclNalType(bytes, pending.offset, pending.size);
          skipLeading = type == 8 || type == 9;
        }
        if (!skipLeading) {
          buffer.timeUs = pendingTimeUs;
          buffer.setFlags(pending.flags);
        }
        if (!skipLeading && (flags & FLAG_OMIT_SAMPLE_DATA) == 0) {
          buffer.ensureSpaceForWrite(pending.size);
          ByteBuffer sample;
          if (pending.offset < 0) {
            sample = stage.data.duplicate();
            sample.flip();
          } else {
            sample = (streaming && cached ? fullBytes : bytes).duplicate();
            sample.position(pending.offset).limit(pending.offset + pending.size);
          }
          buffer.data.put(sample);
        }
        if (skipLeading || (flags & FLAG_PEEK) == 0) {
          if (capturingFullInterval()) {
            if (pending.offset < 0) {
              ByteBuffer data = stage.data.duplicate();
              data.flip();
              retainFullSample(pending, data, 0);
            } else {
              retainFullSample(pending, bytes, pending.offset);
            }
          }
          if (!video) {
            if (audioSlices.size() >= 8192) throw new IOException("Audio decoder did not consume loop samples");
            audioSlices.put(pendingTimeUs, new AudioSlice(pending.ptsUs, cycle, seekFloorUs));
          }
          pending = null;
          if (streaming && replayingTail && ++tailIndex == tail.size()) {
            clearTail();
            sealStreamingCycle();
            waitingForStandby = true;
          }
          if (streaming && replayingHead && ++index == packets.size()) {
            replayingHead = false;
            skipIndex = 0;
          }
          if (cached && ++index == packets.size()) {
            if (video && parkingVideo) parkedAtEnd = true;
            index = 0;
            cycle++;
          }
        }
        return skipLeading ? C.RESULT_NOTHING_READ : C.RESULT_BUFFER_READ;
      } catch (IOException | RuntimeException error) {
        failure = new IOException("AB sample stream failed", error);
        return C.RESULT_NOTHING_READ;
      }
    }

    private int readStreamingDirect(FormatHolder holder, DecoderInputBuffer buffer, int flags)
        throws IOException {
      SampleStream input = currentChild();
      if (input == null) return C.RESULT_NOTHING_READ;
      // Outside the retained head and boundary suffix, let the original sample
      // queue write directly into the renderer input buffer. Inspect only metadata
      // first, so samples needing boundary processing remain unconsumed.
      stage.clear();
      int result = input.readData(holder, stage, FLAG_PEEK | FLAG_OMIT_SAMPLE_DATA);
      if (result == C.RESULT_FORMAT_READ) {
        format = holder.format;
        formatSent = true;
        return result;
      }
      if (result != C.RESULT_BUFFER_READ) {
        activePeriod.wakeLoader();
        return result;
      }
      long relative = stage.timeUs - startUs;
      if (stage.isEndOfStream() || relative < 0 || relative >= durationUs)
        return Integer.MIN_VALUE;
      int sampleStart = buffer.data == null ? 0 : buffer.data.position();
      result = input.readData(holder, buffer, flags);
      if (result != C.RESULT_BUFFER_READ) return result;
      if (buffer.isEncrypted() || buffer.hasSupplementalData() || buffer.isEndOfStream()
          || buffer.timeUs - startUs != relative)
        throw new IOException("Unexpected AB sample in streamed body");
      buffer.timeUs = cycle * durationUs + (video ? relative & ~1L : relative);
      if ((flags & FLAG_PEEK) == 0) {
        if (capturingFullInterval()) {
          if ((flags & FLAG_OMIT_SAMPLE_DATA) != 0 || buffer.data == null) {
            abandonFullCapture();
          } else {
            retainFullSample(new Packet(relative, -1, buffer.data.position() - sampleStart,
                buffer.isKeyFrame() ? C.BUFFER_FLAG_KEY_FRAME : 0), buffer.data, sampleStart);
          }
        }
        lastReadUs = Math.max(lastReadUs, relative);
        if (!video) {
          if (audioSlices.size() >= 8192) throw new IOException("Audio decoder did not consume loop samples");
          audioSlices.put(buffer.timeUs, new AudioSlice(relative, cycle, seekFloorUs));
        }
        activePeriod.wakeLoader();
      }
      return result;
    }

    private int readStreaming(FormatHolder holder) throws IOException {
      activePeriod.wakeLoader();
      if (waitingForStandby) {
        if (!activePeriod.canAdvance(cycle)) return C.RESULT_NOTHING_READ;
        waitingForStandby = false;
        advanceCycle();
        if (cached) return readActivatedCache(holder);
      }
      if (replayingHead) {
        skipDecodedPrefix();
        pending = packets.get(index);
        return C.RESULT_BUFFER_READ;
      }
      if (replayingTail) {
        pending = tail.get(tailIndex);
        return C.RESULT_BUFFER_READ;
      }
      SampleStream input = currentChild();
      if (input == null) return C.RESULT_NOTHING_READ;
      if (collectingTail) return collectTail(input, holder);
      // The next progressive period has already buffered A. The retained original
      // head is fed first, then duplicate decode-order samples are consumed without
      // copying their payloads. Both tracks keep a continuous timestamp sequence.
      int skipBudget = 256;
      while (skipIndex < headOriginalPts.size() && skipBudget-- > 0) {
        stage.clear();
        int result = input.readData(holder, stage, FLAG_OMIT_SAMPLE_DATA);
        if (result == C.RESULT_FORMAT_READ) continue;
        if (result != C.RESULT_BUFFER_READ) return result;
        if (stage.isEndOfStream() || stage.timeUs != headOriginalPts.get(skipIndex))
          throw new IOException("Standby decode order differs from retained head");
        skipIndex++;
      }
      if (skipIndex < headOriginalPts.size()) return C.RESULT_NOTHING_READ;
      if (cycle == lastCycle && activePeriod.continuation != null && headReady) {
        lastReadUs = Math.max(1, lastReadUs);
        return C.RESULT_NOTHING_READ;
      }
      stage.clear();
      int result = input.readData(holder, stage, 0);
      // The standby period announces its track again at the first wrap.
      // Forwarding an identical format tears down the 8K decoder while
      // the audio clock keeps running. Real format changes still propagate.
      if (result == C.RESULT_FORMAT_READ && video && formatSent && format.equals(holder.format)) {
        stage.clear();
        result = input.readData(holder, stage, 0);
      }
      if (result == C.RESULT_FORMAT_READ) {
        format = holder.format;
        formatSent = true;
        return result;
      }
      if (result != C.RESULT_BUFFER_READ) return result;
      long relative = stage.timeUs - startUs;
      if (stage.isEndOfStream() || (relative >= durationUs && (!video || stage.isKeyFrame()))) {
        sealStreamingCycle();
        if (!activePeriod.canAdvance(cycle)) {
          // Preserve the boundary packet until the next sample period has its tracks.
          // The next read will see the same EOS/boundary through a separate pending flag.
          waitingForStandby = true;
          return C.RESULT_NOTHING_READ;
        }
        advanceCycle();
        if (cached) return readActivatedCache(holder);
        return C.RESULT_NOTHING_READ;
      }
      lastReadUs = Math.max(lastReadUs, relative);
      activePeriod.wakeLoader();
      if (video && relative >= durationUs) {
        if (matchesSuffix(stage)) return replaySuffix();
        forgetSuffix();
        // Samples are in decode order, not presentation order. A reference picture
        // beyond B can still be needed by visible B pictures. Keep this final GOP
        // suffix until the next random-access point, then discard only the samples
        // after its last visible picture and hidden non-reference pictures.
        consecutiveAfterEnd = 1;
        collectingTail = true;
        appendTail(stage);
        suffixMarker = tail.get(0);
        suffixFormat = format;
        return collectTail(input, holder);
      }
      if (captureHead && !headReady) {
        if (relative >= 1_000_000L && (!video || stage.isKeyFrame()) && !packets.isEmpty()) {
          // Include the independent AVC or AV1 entry itself in the retained head. The
          // standby stream skips this same packet, so it is still emitted once.
          if (video && relative <= 4_000_000L && ("video/avc".equals(format.sampleMimeType)
              || "video/av01".equals(format.sampleMimeType))
              && stage.data != null && stage.data.position() <= MAX_BYTES - TAIL_BYTES - writePosition) {
            pending = store(stage);
            packets.add(pending);
            headOriginalPts.add(stage.timeUs);
            skipIndex = headOriginalPts.size();
          }
          finishHead();
        } else {
          pending = store(stage);
          packets.add(pending);
          if (video && pending.ptsUs <= 900_000L) planDecodedPrefix(false);
          headOriginalPts.add(stage.timeUs);
          skipIndex = headOriginalPts.size();
        }
      }
      if (pending == null) {
        if (stage.isEncrypted() || stage.hasSupplementalData())
          throw new IOException("Unsupported streamed AB sample");
        pending = new Packet(relative, -1, stage.data.position(), stage.isKeyFrame() ? C.BUFFER_FLAG_KEY_FRAME : 0);
      }
      return C.RESULT_BUFFER_READ;
    }

    private void appendTail(DecoderInputBuffer sample) throws IOException {
      if (sample.isEncrypted() || sample.hasSupplementalData())
        throw new IOException("Unsupported streamed AB tail sample");
      int size = sample.data == null ? 0 : sample.data.position();
      if (size <= 0 || size > TAIL_BYTES - tailWrite)
        throw new IOException("AB tail RAM limit reached");
      int offset = MAX_BYTES - TAIL_BYTES + tailWrite;
      ByteBuffer data = sample.data.duplicate();
      data.flip();
      ByteBuffer target = bytes.duplicate();
      target.position(offset).limit(offset + size);
      target.put(data);
      tailWrite += size;
      tail.add(new Packet(sample.timeUs - startUs, offset, size,
          sample.isKeyFrame() ? C.BUFFER_FLAG_KEY_FRAME : 0));
    }

    // The compressed reader already incremented cycle, but no input
    // from it has entered the codec. Clear can still take the linear tail.
    private boolean holdingNextPass() {
      return cached && video && cycle > 0 && index == 0 && pending == null
          && (decodedPrefixCache != null || openingSync != null) && cycle * durationUs > decodedHeadClockUs
          && trailingMarkers == 0;
    }

    private void skipDecodedPrefix() throws IOException {
      if (openingSync != null && index == 0) {
        // finishHead can remove disposable hidden packets. Resolve the saved
        // access point in the optimized list rather than reusing its old index.
        if (openingFrames == null || !openingFrames.retainsOpening()) {
          openingSync = null;
        } else {
          index = packets.indexOf(openingSync);
          if (index < 0) throw new IOException("Missing random access point for AB opening");
          return;
        }
      }
      GpuLoopCache prefix = decodedPrefixCache;
      PrefixPlan plan = decodedPrefixPlan;
      if (!video || index != 0 || plan == null || prefix == null
          || capturingFullInterval()) return;
      if (prefix.failed || !prefix.complete) throw new IOException("Decoded AB prefix lost");
      // The full-interval RAM capture must retain the original compressed head
      // for later explicit seeks. Only skip once the independent sync sample
      // has been validated against the packet list actually used for replay.
      if (plan.syncIndex >= packets.size()
          || (packets.get(plan.syncIndex).ptsUs & ~1L) != plan.endUs
          || (packets.get(plan.syncIndex).flags & C.BUFFER_FLAG_KEY_FRAME) == 0)
        throw new IOException("Decoded AB prefix no longer matches retained samples");
      index = plan.syncIndex;
      prefix.beginPrefixReplay(cycle);
    }

    private int readActivatedCache(FormatHolder holder) throws IOException {
      if (fullFormatPending) {
        fullFormatPending = false;
        formatSent = true;
        holder.format = format;
        return C.RESULT_FORMAT_READ;
      }
      skipDecodedPrefix();
      pending = packets.get(index);
      return C.RESULT_BUFFER_READ;
    }

    private int collectTail(SampleStream input, FormatHolder holder) throws IOException {
      // Yield between batches of large post-B samples so the video and audio
      // renderers can keep draining while the final dependencies are collected.
      long deadlineNs = System.nanoTime() + 3_000_000L;
      for (int budget = 32; budget > 0 && (budget == 32 || System.nanoTime() < deadlineNs); budget--) {
        stage.clear();
        int result = input.readData(holder, stage, 0);
        if (result != C.RESULT_BUFFER_READ) return result;
        long relative = stage.timeUs - startUs;
        if (stage.isEndOfStream() || (relative >= durationUs && stage.isKeyFrame())
            || endOfTail(relative)) {
          int originalCount = tail.size();
          while (!tail.isEmpty() && hidden(tail.get(tail.size() - 1)))
            tail.remove(tail.size() - 1);
          if ("video/hevc".equals(format.sampleMimeType)) {
            tail.removeIf(packet -> hidden(packet)
                && LoopSamples.nonReferenceHevc(bytes, packet.offset, packet.size));
          }
          com.enricoros.nreal.AppLog.i("ProgressiveLoop", "Trimmed streamed tail: cycle="
              + cycle + " retained=" + tail.size() + " original=" + originalCount);
          suffixReady = true;
          return replaySuffix();
        }
        lastReadUs = Math.max(lastReadUs, relative);
        appendTail(stage);
      }
      activePeriod.wakeLoader();
      return C.RESULT_NOTHING_READ;
    }

    private boolean matchesSuffix(DecoderInputBuffer sample) {
      if (!suffixReady || suffixMarker == null || !java.util.Objects.equals(format, suffixFormat)
          || sample.isEncrypted() || sample.hasSupplementalData() || sample.data == null
          || sample.timeUs - startUs != suffixMarker.ptsUs
          || sample.data.position() != suffixMarker.size) return false;
      return LoopSamples.matches(bytes, suffixMarker.offset, sample.data, suffixMarker.size);
    }

    private int replaySuffix() throws IOException {
      collectingTail = false;
      tailIndex = 0;
      if (tail.isEmpty()) {
        sealStreamingCycle();
        waitingForStandby = true;
        return C.RESULT_NOTHING_READ;
      }
      replayingTail = true;
      pending = tail.get(0);
      return C.RESULT_BUFFER_READ;
    }

    private void clearTail() {
      tailIndex = 0;
      collectingTail = replayingTail = false;
      if (!suffixReady) forgetSuffix();
    }

    private void forgetSuffix() {
      suffixReady = false;
      suffixMarker = null;
      suffixFormat = null;
      tail.clear();
      tailWrite = tailIndex = 0;
      collectingTail = replayingTail = false;
    }

    private void sealStreamingCycle() throws IOException {
      // The completed traversal may itself supply the next A. Do not make a
      // full RAM capture depend on preparation of a now unnecessary reader.
      if (!headReady && captureHead && !packets.isEmpty()) finishHead();
      if (!headReady && !captureHead && !packets.isEmpty())
        throw new IOException("Incomplete retained loop head");
      sealFullCapture();
    }

    private void advanceCycle() throws IOException {
      sealStreamingCycle();
      cycle++;
      lastReadUs = 0;
      if (fullCacheReady) {
        activateFullCache();
        activePeriod.wrapped();
        return;
      }
      index = 0;
      replayingHead = headReady && !packets.isEmpty();
      skipIndex = replayingHead ? 0 : headOriginalPts.size();
      captureHead = !headReady;
      activePeriod.wrapped();
    }

    private void finishHead() {
      optimizePackets();
      if (video) planDecodedPrefix(true);
      if (!fullHeadCopies.isEmpty()) {
        // Full RAM replay must omit exactly the same unnecessary head dependencies
        // as the streamed repeat, not reintroduce the unoptimized first traversal.
        java.util.HashSet<Packet> retained = new java.util.HashSet<>(packets);
        java.util.HashSet<Packet> omitted = new java.util.HashSet<>();
        fullHeadCopies.forEach((original, copy) -> {
          if (!retained.contains(original)) omitted.add(copy);
        });
        fullPackets.removeIf(omitted::contains);
        fullHeadCopies.clear();
      }
      headReady = true;
      captureHead = false;
      com.enricoros.nreal.AppLog.i("ProgressiveLoop", (video ? "Video" : "Audio")
          + " head retained packets=" + packets.size() + " original=" + headOriginalPts.size()
          + " shared bytes=" + writePosition);
    }
    @Override public int skipData(long positionUs) { return 0; }
  }
}
