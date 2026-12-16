package com.enricoros.nreal.player;

/** Coordinates the one-time GL replay of A with the new player's audio clock.
 * Capture and drawing run on the GL thread. The playback thread publishes a
 * single consistent clock snapshot per update. No extra media file or encoder. */
final class ManualOpening {
  private static final class Clock {
    final long mediaUs, submittedUs, sampledNs;
    final float speed;
    final boolean playing;
    Clock(long mediaUs, float speed, boolean playing, long submittedUs) {
      this.mediaUs = mediaUs;
      this.speed = speed;
      this.playing = playing;
      this.submittedUs = submittedUs;
      sampledNs = System.nanoTime();
    }
  }

  private final float captureSpeed;
  private long firstNs;
  boolean recording;
  volatile boolean sealed;
  volatile long recordedUs;
  volatile long prefixUs;
  volatile long stopUs = Long.MAX_VALUE;
  private long leadUs;

  volatile boolean finished;
  volatile boolean released;
  private volatile Clock clock;
  private long lengthUs, beganNs, previousNs, shownUs;
  private boolean wholeRange;
  boolean awaitingCache;
  boolean coverStartup;
  volatile boolean loopRecording;
  volatile long seekUs = -1;

  boolean covers(long durationUs) { return wholeRange && lengthUs == durationUs; }
  private boolean firstDraw = true;
  private float speed;

  ManualOpening(float speed) { captureSpeed = speed; }

  long capturePosition(long nowNs) {
    if (firstNs == 0) firstNs = nowNs;
    return (long) ((nowNs - firstNs) * captureSpeed / 1000d);
  }

  void start(long durationUs, float speed, int count) {
    // At 1.5x the reference-only 8K stream can have 33 ms between
    // pictures. B may fall just before the next image would be latched.
    long intervalUs = recordedUs / Math.max(1, count - 1);
    wholeRange = durationUs <= recordedUs + Math.max(40_000L, Math.min(100_000L, intervalUs * 2));
    lengthUs = durationUs;
    this.speed = speed;
    beganNs = previousNs = System.nanoTime();
  }

  void follow(long positionUs, float speed, boolean playing, long submittedUs) {
    if (prefixUs > 0 && playing && submittedUs >= positionUs && submittedUs - positionUs <= 100_000L)
      leadUs = (leadUs * 7 + submittedUs - positionUs) / 8;
    clock = new Clock(positionUs, speed, playing, submittedUs);
  }

  // Use the live submission lead across B so the recorded frames meet
  // the following decoder output on the same display timeline.
  long repeatPositionUs() {
    Clock c = clock;
    if (c == null) return -1;
    long current = c.mediaUs + (c.playing ? (long) ((System.nanoTime() - c.sampledNs) * c.speed / 1000d) : 0);
    if (c.playing) current += leadUs;
    if (current < lengthUs || current >= stopUs) return -1;
    long relative = current % lengthUs;
    return relative < prefixUs ? relative : -1;
  }

  long playbackSpanUs(int count) {
    if (wholeRange) return lengthUs;
    return recordedUs + recordedUs / Math.max(1, count - 1);
  }

  long drawPositionUs(boolean liveFrame) {
    long now = System.nanoTime();
    if (firstDraw) {
      firstDraw = false;
      previousNs = now;
      return 0L;
    }
    Clock c = clock;
    float rate = loopRecording && c != null && c.playing ? c.speed : speed;
    long step = (long) ((now - previousNs) * rate / 1000d);
    previousNs = now;
    if (loopRecording && c != null && !c.playing && c.mediaUs > 0) step = 0;
    long target = seekUs;
    if (target >= 0) {
      shownUs = target;
      seekUs = -1;
      return Math.floorMod(target, lengthUs);
    }
    shownUs += step;
    if (c != null && c.playing && c.mediaUs > 0) {
      long current = c.mediaUs + (long) ((now - c.sampledNs) * c.speed / 1000d);
      // Clear can precede the handoff to live frames. Never let a late
      // decoder submission wrap the opening past the selected exit.
      if (current >= stopUs) {
        finished = true;
        return 0L;
      }
      long delta = current - shownUs;
      if (wholeRange) delta = Math.floorMod(delta + lengthUs / 2, lengthUs) - lengthUs / 2;
      // Smoothly take up AudioTrack's initial latency without a backwards jump.
      long correction = step / 5;
      shownUs += Math.max(-correction, Math.min(correction, delta));
      // A full recording can cover the first expensive GOP repeat while
      // GL finishes capturing the exact interval. Do not hand off to a
      // decoder about to stall on the pre-A dependencies.
      boolean covered = wholeRange && lengthUs <= 1_000_000L && awaitingCache
          && stopUs == Long.MAX_VALUE && now - beganNs < 4_500_000_000L;
      // Dual decoders can briefly run dry on the second GOP. Keep
      // showing A until both lanes have had time to fill.
      if (coverStartup && !wholeRange && stopUs == Long.MAX_VALUE
          && shownUs < Math.min(1_900_000L, recordedUs - 200_000L)) covered = true;
      if (!loopRecording && !covered && liveFrame && c.submittedUs >= current - 45_000L && c.submittedUs <= current + 120_000L
          && (Math.abs(delta) < 18_000L || (!wholeRange && shownUs >= recordedUs))) {
        finished = true;
      }
    }
    if (!loopRecording && now - beganNs > 5_000_000_000L) finished = true;
    return wholeRange ? Math.floorMod(shownUs, lengthUs) : Math.min(shownUs, recordedUs);
  }
}
