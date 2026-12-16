package com.enricoros.nreal.player;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import androidx.media3.common.MediaItem;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRendererCapabilitiesList;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.PlaybackLooperProvider;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.source.preload.PreloadException;
import androidx.media3.exoplayer.source.preload.PreloadMediaSource;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter;
import com.enricoros.nreal.AppLog;

/** Keeps the extractor and compressed samples at A in RAM while the user is choosing B. */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public final class LoopStartBuffer implements AutoCloseable, PreloadMediaSource.PreloadControl {
  private final Uri uri;
  private final long startMs;
  private final PlaybackLooperProvider threads = new PlaybackLooperProvider();
  private final Handler handler = new Handler(threads.obtainLooper());
  private final DefaultLoadControl buffers = newLoadControl(0, 0, 1f);
  private DefaultRendererCapabilitiesList capabilities;
  private DefaultTrackSelector tracks;
  private PreloadMediaSource source;
  private volatile boolean failed;
  private volatile boolean closed;

  public static DefaultLoadControl newLoadControl(long bitrate, long durationMs, float speed) {
    // At high decode rates, both HEVC lanes need a random access point in
    // their input queues before the audio clock can safely start running.
    int startMs = bitrate >= 140_000_000L && durationMs > 1000
        ? (int) Math.min(1800, durationMs / (2 * speed)) : 80;
    return new DefaultLoadControl.Builder()
        .setBufferDurationsMs(4000, 8000, startMs, Math.max(startMs, 350))
        .setTargetBufferBytes(192 * 1024 * 1024)
        .setPlayerTargetBufferBytes(PlayerId.PRELOAD.name, 48 * 1024 * 1024)
        .setBackBuffer(0, false)
        .build();
  }

  public LoopStartBuffer(Context context, ProgressiveMediaSource.Factory factory,
      Uri uri, long startMs, boolean accelerated) {
    this.uri = uri;
    this.startMs = startMs;
    try {
      // Capability queries must never reset the live decoder's surface scheduling.
      capabilities = new DefaultRendererCapabilitiesList.Factory(
          new HevcPlaybackRenderersFactory(context,
              new HevcPlaybackRenderersFactory.Surfaces(), accelerated))
          .createRendererCapabilitiesList();
      DefaultBandwidthMeter bandwidth = DefaultBandwidthMeter.getSingletonInstance(context);
      tracks = new DefaultTrackSelector(context);
      tracks.init(() -> {}, bandwidth);
      source = new PreloadMediaSource.Factory(factory, this, tracks, bandwidth,
          capabilities.getRendererCapabilities(), buffers, handler.getLooper())
          .createMediaSource(MediaItem.fromUri(uri));
      source.preload(ProgressiveLoopSource.openingPositionUs(startMs));
    } catch (RuntimeException error) {
      close();
      throw error;
    }
  }

  public boolean matches(Uri item, long positionMs) {
    return !closed && !failed && uri.equals(item) && positionMs == startMs;
  }

  public PreloadMediaSource source() { return source; }

  public DefaultLoadControl buffers() { return buffers; }

  public void configure(ExoPlayer.Builder builder) {
    builder.setPlaybackLooperProvider(threads);
  }

  @Override public boolean onSourcePrepared(PreloadMediaSource source) { return !closed; }
  @Override public boolean onTracksSelected(PreloadMediaSource source) { return !closed; }
  @Override public boolean onContinueLoadingRequested(PreloadMediaSource source, long durationUs) {
    return !closed && durationUs < 1_000_000L;
  }
  @Override public void onUsedByPlayer(PreloadMediaSource source) {}
  @Override public void onPreloadError(PreloadException error, PreloadMediaSource source) {
    failed = true;
    AppLog.w("LoopStart", "Opening samples unavailable", error);
  }

  @Override public void close() {
    if (closed) return;
    closed = true;
    if (source != null) source.releasePreloadMediaSource();
    // Media3 posts release to the playback looper. Keep it alive through that callback.
    handler.post(() -> {
      try {
        if (tracks != null) tracks.release();
        if (capabilities != null) capabilities.release();
      } finally {
        threads.releaseLooper();
      }
    });
  }
}
