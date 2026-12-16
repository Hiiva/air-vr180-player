package com.enricoros.nreal.player;

import android.hardware.HardwareBuffer;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;

/** Copies decoded YUV images into bounded GPU buffers in RAM. */
final class HardwareLoopFrames {
  static final int MAX_FRAMES = 241;
  static {
    System.loadLibrary("nreal_loop");
  }

  private static native long createCopier();

  private static native void destroyCopier(long copier, boolean contextLost);

  private static native long importBuffer(HardwareBuffer buffer);

  private static native boolean copyTexture(long destination, int sourceTexture, long copier);

  private static native int textureId(long handle);

  private static native void destroyTexture(long handle, boolean contextLost);

  private static final class Frame {
    final long positionUs;
    long handle;

    Frame(long positionUs) {
      this.positionUs = positionUs;
    }
  }

  private final GpuLoopCache owner;
  private final java.util.concurrent.ConcurrentLinkedQueue<HardwareBuffer> spareBuffers =
      new java.util.concurrent.ConcurrentLinkedQueue<>();
  private final java.util.ArrayDeque<Long> spareTextures = new java.util.ArrayDeque<>();
  private java.util.concurrent.ExecutorService allocator;
  private final ConcurrentSkipListMap<Long, Long> timestamps = new ConcurrentSkipListMap<>();
  private final ArrayList<Frame> frames = new ArrayList<>();
  private final long endUs;
  private final int allocationCount;
  private volatile int allocationLimit;
  private long[] expectedFrames;
  private final float[] transform = new float[16];
  private volatile boolean closed;
  private boolean allocationFinished;
  private long copyTotalNs, copyMaxNs;
  private boolean copyStatsLogged;
  private long copier;

  HardwareLoopFrames(
      GpuLoopCache owner, int width, int height, long endUs, int frames, int bits) {
    this.owner = owner;
    this.endUs = endUs;
    allocationCount = allocationLimit = frames;
    allocator = java.util.concurrent.Executors.newSingleThreadExecutor();
    allocator.execute(
        () -> {
          int i = 0;
          try {
            for (; i < allocationLimit && !closed && !Thread.currentThread().isInterrupted(); i++) {
              HardwareBuffer buffer =
                  HardwareBuffer.create(
                      (width + 15) / 16 * 16,
                      (height + 15) / 16 * 16,
                      bits > 8 ? HardwareBuffer.YCBCR_P010 : HardwareBuffer.YCBCR_420_888,
                      1,
                      HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE
                          | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT);
              synchronized (HardwareLoopFrames.this) {
                if (closed || allocationFinished || i >= allocationLimit) buffer.close();
                else {
                  spareBuffers.add(buffer);
                  owner.readyBufferCount++;
                }
              }
            }
          } catch (RuntimeException | OutOfMemoryError error) {
            synchronized (HardwareLoopFrames.this) {
              if (!closed && !allocationFinished && i < allocationLimit) {
                owner.error = "Could not allocate loop frame memory";
                owner.failed = true;
              }
            }
          }
        });
  }

  void timestamp(long pts, long releaseNs) {
    if (closed) return;
    timestamps.put(releaseNs, pts);
    // Stale codec callbacks can outlive a surface. Never accumulate an
    // unbounded metadata history when no corresponding images are latched.
    while (timestamps.size() > 64) timestamps.pollFirstEntry();
  }

  synchronized boolean hasSpareTexture() {
    return !closed && !spareTextures.isEmpty();
  }

  synchronized boolean needsFrame(long positionUs) {
    if (closed || owner.complete || owner.failed || spareTextures.isEmpty()) return false;
    if (positionUs < 0 || positionUs >= endUs) return false;
    if (expectedFrames != null && java.util.Arrays.binarySearch(expectedFrames, positionUs) < 0) return false;
    for (Frame frame : frames) if (frame.positionUs == positionUs) return false;
    return true;
  }

  synchronized void setExpectedFrames(long[] positionsUs) {
    expectedFrames = positionsUs.clone();
    if (expectedFrames.length == 0 || expectedFrames.length > allocationCount) {
      owner.error = "Decoded frame count exceeds the allocated loop interval";
      owner.failed = true;
      return;
    }
    // A validated independent prefix may contain far fewer pictures than the
    // provisional time-based estimate. Do not retain unused 8K buffers.
    if (owner.isRetainedPrefix()) allocationLimit = expectedFrames.length;
    for (int i = frames.size() - 1; i >= 0; i--) {
      Frame frame = frames.get(i);
      if (java.util.Arrays.binarySearch(expectedFrames, frame.positionUs) < 0) {
        frames.remove(i);
        spareTextures.add(frame.handle);
      }
    }
    owner.frameCount = frames.size();
    finishCapture();
  }

  synchronized void captureTexture(int sourceTexture, long timestampNs, float[] sourceTransform) {
    if (closed || owner.complete || owner.failed) return;
    Map.Entry<Long, Long> entry = timestamps.floorEntry(timestampNs);
    if (entry == null || Math.abs(entry.getKey() - timestampNs) > 2_000_000L) return;
    long pts = entry.getValue();
    timestamps.headMap(timestampNs, true).clear();
    if (pts >= endUs) {
      finishCapture();
      return;
    }
    if (pts < 0) return;
    if (expectedFrames != null && java.util.Arrays.binarySearch(expectedFrames, pts) < 0) return;
    int insertion = 0;
    while (insertion < frames.size() && frames.get(insertion).positionUs < pts)
      insertion++;
    if (insertion < frames.size() && frames.get(insertion).positionUs == pts) return;
    long handle = 0;
    try {
      Long spare = spareTextures.poll();
      // Playback remains immediate while storage is allocated. A later ordinary loop pass
      // can supply this frame; blocking the renderer here would stall the playing video.
      if (spare == null) return;
      handle = spare;
      if (copier == 0) copier = createCopier();
      if (copier == 0) throw new IllegalStateException("YUV copy shader unavailable");
      long started = System.nanoTime();
      boolean copied = copyTexture(handle, sourceTexture, copier);
      long elapsed = System.nanoTime() - started;
      copyTotalNs += elapsed;
      copyMaxNs = Math.max(copyMaxNs, elapsed);
      if (!copied) throw new IllegalStateException("Passive YUV frame copy failed");
      Frame frame = new Frame(pts);
      frame.handle = handle;
      frames.add(insertion, frame);
      handle = 0;
      System.arraycopy(sourceTransform, 0, transform, 0, 16);
      owner.copiedFrameCount++;
      owner.frameCount = frames.size();
      // Publish readiness while the last frame is still on screen.
      finishCapture();
    } catch (RuntimeException error) {
      owner.error = error.toString();
      owner.failed = true;
    } finally {
      if (handle != 0) destroyTexture(handle, false);
    }
  }

  private void finishCapture() {
    // All original presentation timestamps have to match, even for variable
    // frame rate video. A short sequence of approximate frames is insufficient.
    if (closed || owner.failed || expectedFrames == null || frames.isEmpty()) return;
    boolean exact = frames.size() == expectedFrames.length;
    for (int i = 0; exact && i < frames.size(); i++) {
      exact = frames.get(i).positionUs == expectedFrames[i];
    }
    owner.error = exact ? "" : "Decoded loop is missing source pictures";
    owner.complete = exact;
  }

  synchronized int texture(long positionUs) {
    if (closed || frames.isEmpty()) return 0;
    int index = 0;
    while (index + 1 < frames.size() && frames.get(index + 1).positionUs <= positionUs) index++;
    Frame frame = frames.get(index);
    return frame.handle == 0 ? 0 : textureId(frame.handle);
  }

  // The initial capture is sampled at display refreshes. Redistribute the
  // samples of a fixed-rate opening over its measured duration so a late
  // latch followed by a burst doesn't cause a second stall on replay.
  synchronized int openingTexture(long positionUs, long durationUs) {
    if (closed || frames.isEmpty() || durationUs <= 0) return 0;
    int index = (int) Math.min(frames.size() - 1L, positionUs * frames.size() / durationUs);
    return textureId(frames.get(index).handle);
  }

  // Free unused buffers once no more pictures can enter this cache.
  synchronized void finishAllocation() {
    if (closed || allocationFinished) return;
    allocationFinished = true;
    allocator.shutdownNow();
    HardwareBuffer spare;
    while ((spare = spareBuffers.poll()) != null) spare.close();
    while (!spareTextures.isEmpty()) destroyTexture(spareTextures.remove(), false);
    timestamps.clear();
  }

  synchronized void copyPending() {
    if (closed) return;
    if (owner.failed) {
      release(false);
      return;
    }
    if (owner.complete) finishAllocation();
    if (copier == 0) {
      copier = createCopier();
      if (copier == 0) {
        owner.error = "YUV copy shader unavailable";
        owner.failed = true;
        return;
      }
    }
    // Import at most one buffer per draw, before its frame is needed. Creating an EGL image
    // while latching an 8K frame can consume most of a display interval and lose the next frame.
    if (!owner.complete) {
      if (owner.isRetainedPrefix() && expectedFrames != null) {
        int remaining = expectedFrames.length - frames.size();
        while (spareTextures.size() + spareBuffers.size() > remaining) {
          HardwareBuffer extra = spareBuffers.poll();
          if (extra != null) extra.close();
          else destroyTexture(spareTextures.removeLast(), false);
        }
      }
      try (HardwareBuffer buffer = spareBuffers.poll()) {
        if (buffer != null) {
          long handle = importBuffer(buffer);
          if (handle == 0) {
            owner.error = "Could not import a loop frame buffer";
            owner.failed = true;
            return;
          }
          spareTextures.add(handle);
        }
      }
    }
    if (owner.complete && !copyStatsLogged) {
      copyStatsLogged = true;
      com.enricoros.nreal.AppLog.i(
          "GpuLoopCache",
          "YUV copies="
              + owner.copiedFrameCount
              + ", meanMs="
              + (copyTotalNs / 1e6 / Math.max(1, owner.copiedFrameCount))
              + ", maxMs="
              + (copyMaxNs / 1e6));
    }
  }

  float[] transform() {
    return transform;
  }

  // Retire only a few 8K opening buffers per draw. Deleting a whole set of
  // imported EGL images in one refresh blocks presentation of live frames.
  synchronized boolean retireOpening() {
    if (closed) return true;
    finishAllocation();
    for (int i = 0; i < 5 && !frames.isEmpty(); i++) {
      destroyTexture(frames.remove(frames.size() - 1).handle, false);
    }
    if (!frames.isEmpty()) return false;
    release();
    return true;
  }

  synchronized void release() {
    release(false);
  }

  synchronized void release(boolean contextLost) {
    if (closed) return;
    closed = true;
    if (allocator != null) allocator.shutdownNow();
    HardwareBuffer spare;
    while ((spare = spareBuffers.poll()) != null) spare.close();
    while (!spareTextures.isEmpty()) destroyTexture(spareTextures.remove(), contextLost);
    for (Frame frame : frames) {
      if (frame.handle != 0) destroyTexture(frame.handle, contextLost);
    }
    frames.clear();
    timestamps.clear();
    if (copier != 0) {
      destroyCopier(copier, contextLost);
      copier = 0;
    }
  }
}
