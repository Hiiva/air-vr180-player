package com.enricoros.nreal.player;

/** Maps decoded PCM to the exact sample grid of a continuous A/B timeline. */
final class LoopAudioTrim {
  static final class Slice {
    final int firstFrame, frameCount;
    final long presentationUs;

    Slice(int firstFrame, int frameCount, long presentationUs) {
      this.firstFrame = firstFrame;
      this.frameCount = frameCount;
      this.presentationUs = presentationUs;
    }
  }

  private long lastCycle = Long.MIN_VALUE;
  private long nextPacketFrame;
  private int lastRate;

  void reset() {
    lastCycle = Long.MIN_VALUE;
    lastRate = 0;
  }

  static long frameAt(long timeUs, int rate) {
    return Math.floorDiv(Math.addExact(Math.multiplyExact(timeUs, rate), 500_000L), 1_000_000L);
  }

  static long timeAt(long frame, int rate) {
    return Math.floorDiv(Math.addExact(Math.multiplyExact(frame, 1_000_000L), rate / 2), rate);
  }

  Slice trim(long cycle, long durationUs, long relativeUs, long seekFloorUs,
      int rate, int frames, boolean continuePastEnd) {
    if (cycle < 0 || durationUs <= 0 || rate <= 0 || frames < 0)
      throw new IllegalArgumentException("Invalid PCM loop timing");
    long cycleStartUs = Math.multiplyExact(cycle, durationUs);
    long cycleStart = frameAt(cycleStartUs, rate);
    long cycleEnd = frameAt(Math.addExact(cycleStartUs, durationUs), rate);
    long sampleStart = Math.addExact(cycleStart, frameAt(relativeUs, rate));
    // Container PTS is quantized to microseconds. Adjacent PCM packets can otherwise
    // round to overlapping or missing sample indices, especially at 44.1 kHz.
    if (cycle == lastCycle && rate == lastRate
        && Math.abs(sampleStart - nextPacketFrame) <= 1) {
      sampleStart = nextPacketFrame;
    }
    lastCycle = cycle;
    lastRate = rate;
    nextPacketFrame = Math.addExact(sampleStart, frames);
    long start = cycleStart;
    if (seekFloorUs > cycleStartUs) {
      long seekFrame = -Math.floorDiv(-Math.multiplyExact(seekFloorUs, rate), 1_000_000L);
      start = Math.max(start, seekFrame);
    }
    int from = (int) Math.min(frames, Math.max(0, start - sampleStart));
    int to = continuePastEnd ? frames : (int) Math.min(frames, Math.max(0, cycleEnd - sampleStart));
    return new Slice(from, Math.max(0, to - from), timeAt(sampleStart + from, rate));
  }
}
