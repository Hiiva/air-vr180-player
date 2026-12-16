package com.enricoros.nreal.player;

import java.util.ArrayDeque;

/** Tracks submitted SurfaceTexture frames, including loop deadlines across clock changes. */
final class VideoFrameSchedule {
  static final long NO_MEDIA_PTS = Long.MIN_VALUE;

  static final class Frame {
    final int lane;
    final boolean captureOnly;
    final long mediaPtsUs;
    long targetTimeNs;

    Frame(int lane, long targetTimeNs, boolean captureOnly, long mediaPtsUs) {
      this.lane = lane;
      this.targetTimeNs = targetTimeNs;
      this.captureOnly = captureOnly;
      this.mediaPtsUs = mediaPtsUs;
    }
  }

  private final ArrayDeque<Frame> frames = new ArrayDeque<>();
  private long anchorPtsUs = Long.MIN_VALUE;
  private long anchorTimeNs;
  private long lastPositionUs;
  private long lastCorrectionNs;
  private boolean waitingForClock;
  private float speed = 1f;
  private boolean playing;

  void add(int lane, long targetTimeNs, boolean captureOnly) {
    frames.add(new Frame(lane, targetTimeNs, captureOnly, NO_MEDIA_PTS));
  }

  void updateLoopClock(long positionUs, long nowNs, float requestedSpeed, boolean started) {
    float nextSpeed = Math.max(0.01f, requestedSpeed);
    boolean reanchor = anchorPtsUs == Long.MIN_VALUE || playing != started
        || Math.abs(nextSpeed - speed) > 0.0001f
        || (!started && positionUs != lastPositionUs);
    if (reanchor) waitingForClock = started;
    // AudioTrack can remain at its starting position for several refreshes.
    // Do not race to B on wall time and then hold the last picture waiting
    // for the audio clock to catch up on the first traversal.
    if (waitingForClock) {
      if (positionUs > lastPositionUs && !reanchor) waitingForClock = false;
      reanchor = true;
    }
    lastPositionUs = positionUs;
    if (!reanchor) {
      // The audio clock and System.nanoTime can drift during extended playback.
      // Ignore render-call jitter. Slowly correct persistent phase error without
      // throwing away already submitted pictures or reanchoring at each wrap.
      if (!started || nowNs - lastCorrectionNs < 100_000_000L) return;
      lastCorrectionNs = nowNs;
      long errorNs = nowNs - deadline(positionUs);
      if (Math.abs(errorNs) < 12_000_000L) return;
      anchorTimeNs += Math.max(-2_000_000L, Math.min(2_000_000L, errorNs));
    } else {
      anchorPtsUs = positionUs;
      anchorTimeNs = lastCorrectionNs = nowNs;
    }
    speed = nextSpeed;
    playing = started;
    // The codec has already released these frames to their surfaces. Rebase their
    // display deadlines instead of losing ownership records during pause or speed changes.
    for (Frame frame : frames) {
      if (frame.mediaPtsUs != NO_MEDIA_PTS) {
        frame.targetTimeNs = deadline(frame.mediaPtsUs);
      }
    }
  }

  void stopLoopClock(long nowNs) {
    if (anchorPtsUs != Long.MIN_VALUE) {
      updateLoopClock(lastPositionUs, nowNs, speed, false);
    }
  }

  void addLoopFrame(int lane, long mediaPtsUs, long positionUs, long nowNs, float requestedSpeed) {
    updateLoopClock(positionUs, nowNs, requestedSpeed, true);
    frames.add(new Frame(lane, deadline(mediaPtsUs), false, mediaPtsUs));
  }

  private long deadline(long mediaPtsUs) {
    // A future refresh deadline can otherwise latch one more frame even while
    // audio is at rest, leaving a visible hold at high playback speeds.
    if (!playing || waitingForClock) return mediaPtsUs <= anchorPtsUs ? anchorTimeNs : Long.MAX_VALUE;
    return anchorTimeNs + (long) ((mediaPtsUs - anchorPtsUs) * 1000.0 / speed);
  }

  boolean clockRunning() { return playing && !waitingForClock; }

  Frame peek() { return frames.peek(); }
  int size() { return frames.size(); }

  boolean consume(int lane) {
    Frame frame = frames.peek();
    if (frame == null || frame.lane != lane) return false;
    frames.remove();
    return true;
  }

  void clear() {
    frames.clear();
    anchorPtsUs = Long.MIN_VALUE;
  }
}
