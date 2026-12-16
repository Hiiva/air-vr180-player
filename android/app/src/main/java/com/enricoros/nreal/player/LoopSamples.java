package com.enricoros.nreal.player;

import java.nio.ByteBuffer;

/** Bulk operations on direct sample buffers on the playback thread. */
final class LoopSamples {
  static {
    System.loadLibrary("nreal_loop");
  }

  private LoopSamples() {}

  static native boolean nonReferenceHevc(ByteBuffer data, int offset, int size);
  static native boolean matches(ByteBuffer stored, int offset, ByteBuffer incoming, int size);
}
