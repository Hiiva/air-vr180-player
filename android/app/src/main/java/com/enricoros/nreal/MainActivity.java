package com.enricoros.nreal;

import android.annotation.SuppressLint;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Paint;
import android.database.Cursor;
import android.hardware.display.DisplayManager;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.LruCache;
import android.view.Display;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.PriorityTaskManager;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.PlayerMessage;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.enricoros.nreal.databinding.ActivityMainBinding;
import com.enricoros.nreal.driver.ImuDataRaw;
import com.enricoros.nreal.driver.NrealManager;
import com.enricoros.nreal.player.HeadTracker;
import com.enricoros.nreal.player.HevcPlaybackRenderersFactory;
import com.enricoros.nreal.player.LoopStartBuffer;
import com.enricoros.nreal.player.GpuLoopCache;
import com.enricoros.nreal.player.ProgressiveLoopSource;
import com.enricoros.nreal.player.ProjectionModeGuesser;
import com.enricoros.nreal.player.RecentVideo;
import com.enricoros.nreal.player.RecentVideoStore;
import com.enricoros.nreal.player.RetainedHttpDataSource;
import com.enricoros.nreal.player.SavedScene;
import com.enricoros.nreal.player.SavedSceneStore;
import com.enricoros.nreal.player.SharedMemoryPrefetchDataSource;
import com.enricoros.nreal.player.TimeGatedLoadControl;
import com.enricoros.nreal.player.Vr180Renderer;
import com.enricoros.nreal.player.VrPlayerPresentation;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.button.MaterialButton;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public class MainActivity extends AppCompatActivity {
  private static final String TAG = "AirVrPlayer";
  private static final int SEEK_BAR_MAX = 1000;
  private static final int SCALE_SLIDER_MIN = 60;
  private static final int SCALE_SLIDER_MAX = 180;
  private static final int SCALE_SLIDER_STEP = 5;
  private static final float DEFAULT_VIEW_SCALE = 0.80f;
  private static final float PLAYBACK_SPEED_MIN = 0.50f;
  private static final float PLAYBACK_SPEED_MAX = 1.50f;
  private static final float PLAYBACK_SPEED_STEP = 0.01f;
  private static final float DEFAULT_PLAYBACK_SPEED = 1.00f;
  private static final int SCENE_CENTER_MIN_DEGREES = -45;
  private static final int SCENE_CENTER_MAX_DEGREES = 45;
  private static final int HORIZON_MIN_DEGREES = -30;
  private static final int HORIZON_MAX_DEGREES = 30;
  private static final String PREFS_NAME = "player_settings";
  private static final String PLAYBACK_SPEED_PREFS_NAME = "video_playback_speeds";
  private static final String PREF_AUDIO_MUTED = "audio_muted";
  private static final String PREF_INCOGNITO_MODE = "incognito_mode";
  private static final String PREF_VIEW_SCALE = "view_scale";
  private static final String PREF_SCENE_CENTER_DEGREES = "scene_center_degrees";
  private static final String PREF_HORIZON_DEGREES = "horizon_degrees";
  private static final String PREF_SERVER_URL = "server_url";
  private static final String PREF_SERVER_API_KEY = "server_api_key";
  private static final String PREF_SERVER_SORT = "server_sort";
  private static final String PREF_SERVER_JUMP_LAST = "server_jump_last";
  private static final String PREF_SERVER_HISTORY_PENDING = "server_history_pending";
  private static final String PREF_WINDOWS_REMOTE_ENABLED = "windows_remote_enabled";
  private static final String PREF_WINDOWS_REMOTE_URL = "windows_remote_url";
  private static final long WINDOWS_REMOTE_POLL_MS = 500L;
  private static final long SERVER_HISTORY_SYNC_INTERVAL_MS = 15_000L;
  private static final int SERVER_REFRESH_WAIT_MS = 1200;
  private static final int SERVER_REFRESH_POLL_DELAY_MS = 2500;
  private static final int SERVER_REFRESH_POLL_MAX_ATTEMPTS = 8;
  private static final long SERVER_UNSEEN_WATCH_LIMIT_MS = 120_000L;
  private static final String SORT_NAME_ASC = "Name A-Z";
  private static final String SORT_NAME_DESC = "Name Z-A";
  private static final String SORT_NEWEST = "Newest";
  private static final String SORT_OLDEST = "Oldest";
  private static final String SORT_LONGEST = "Longest";
  private static final String SORT_SHORTEST = "Shortest";
  private static final long SKIP_MS = 10_000L;
  private static final long PROGRESS_UPDATE_MS = 500L;
  private static final long LOOP_UPDATE_MS = 16L;
  private static final long VERBOSE_STATS_INTERVAL_MS = 5000L;
  private static final int SERVER_THUMBNAIL_PREFETCH_COUNT = 24;
  private static final int PLAYER_MIN_BUFFER_MS = 15_000;
  private static final int PLAYER_MAX_BUFFER_MS = 60_000;
  private static final int PLAYER_CONSTRAINED_MIN_BUFFER_MS = 3_000;
  private static final int PLAYER_CONSTRAINED_MAX_BUFFER_MS = 8_000;
  private static final int PLAYER_BUFFER_FOR_PLAYBACK_MS = 250;
  private static final int PLAYER_BUFFER_FOR_REBUFFER_MS = 1_000;
  private static final int PLAYER_ACCELERATED_SERVER_START_BUFFER_MS = 4_000;
  private static final int PLAYER_BACK_BUFFER_MS = 30_000;
  private static final int PLAYER_CONSTRAINED_BACK_BUFFER_MS = 0;
  private static final int PLAYER_SERVER_TARGET_BUFFER_BYTES = 128 * 1024 * 1024;
  private static final int PLAYER_SERVER_PREFETCH_BUFFER_BYTES = 512 * 1024 * 1024;
  private static final long PLAYER_SERVER_PREFETCH_MIN_BITRATE_BPS = 160_000_000L;
  private static final int PLAYER_SERVER_SOURCE_DEFAULT = 0;
  private static final int PLAYER_SERVER_SOURCE_RETAINED_HTTP = 1;
  private static final int PLAYER_SERVER_SOURCE_SHARED_PREFETCH = 2;
  // Bound compressed-data buffering to leave memory available for codec output textures.
  private static final int PLAYER_CONSTRAINED_TARGET_BUFFER_BYTES = 96 * 1024 * 1024;
  private static final long CONSTRAINED_BUFFER_MIN_BITRATE_BPS = 70_000_000L;
  private static final String[] PROJECTION_MODE_LABELS = {
      "VR180 equirectangular",
      "VR190 fisheye",
      "VR200 fisheye",
      "3D movie (flat)"
  };
  private static final int[] PROJECTION_MODE_VALUES = {
      Vr180Renderer.PROJECTION_EQUIRECT_VR180,
      Vr180Renderer.PROJECTION_FISHEYE_VR190,
      Vr180Renderer.PROJECTION_FISHEYE_VR200,
      Vr180Renderer.PROJECTION_FLAT_STEREO
  };
  private int activeVideoSurfaceIndex = 0;
  private static final boolean LOG_VERBOSE_STATS = AppLog.isVerboseEnabled(TAG);

  private final Handler uiHandler = new Handler(Looper.getMainLooper());
  private final HeadTracker headTracker = new HeadTracker();
  private final List<RecentVideo> recentVideos = new ArrayList<>();
  private final List<ServerVideo> serverVideos = new ArrayList<>();
  private final List<ServerVideo> serverPlayedVideos = new ArrayList<>();
  private final PriorityTaskManager playbackPriorityTaskManager = new PriorityTaskManager();
  private final ExecutorService thumbnailExecutor = Executors.newFixedThreadPool(8);
  private final ExecutorService serverHistoryExecutor = Executors.newSingleThreadExecutor();
  private final ExecutorService windowsRemoteExecutor = Executors.newSingleThreadExecutor();
  private final Object serverHistoryPendingLock = new Object();
  private final Set<String> thumbnailsInFlight = Collections.synchronizedSet(new HashSet<>());
  private final LruCache<String, Bitmap> thumbnailCache = new LruCache<String, Bitmap>(64 * 1024) {
    @Override
    protected int sizeOf(String key, Bitmap value) {
      return value.getByteCount() / 1024;
    }
  };

  private NrealManager nrealManager;
  private ActivityMainBinding binding;
  private ExoPlayer player;
  private volatile HevcPlaybackRenderersFactory.Surfaces[] playbackSurfaces = {
      new HevcPlaybackRenderersFactory.Surfaces(),
      new HevcPlaybackRenderersFactory.Surfaces(),
      new HevcPlaybackRenderersFactory.Surfaces()
  };
  private boolean playerUsesConstrainedBuffers = false;
  private boolean playerUsesServerDataSource = false;
  private boolean playerUsesAcceleratedDecode = false;
  private int playerServerDataSourceMode = PLAYER_SERVER_SOURCE_DEFAULT;
  private String playerServerApiKey = "";
  private volatile int thumbnailLoadGeneration = 0;
  private final Surface[] videoSurfaces = new Surface[Vr180Renderer.VIDEO_SURFACE_COUNT];
  private final Surface[] videoSurfaceAttachedSurfaces = new Surface[Vr180Renderer.VIDEO_SURFACE_COUNT];
  private PlayerMessage loopBoundaryMessage;
  private GpuLoopCache loopMarker;
  private long markerStartMs = C.TIME_UNSET;
  private volatile android.media.MediaFormat lastVideoOutputFormat;
  private LoopStartBuffer pendingLoopBuffer;
  private LoopStartBuffer activeLoopBuffer;
  // The original codec stays paused on B while GL and the warm audio
  // player repeat a complete recording. Clear needs no video seek.
  private ExoPlayer heldAtB;
  private int heldSourceMode;
  private long heldExitMs;
  private ExoPlayer openingPlayer;
  private ProgressiveLoopSource openingSource;
  private HevcPlaybackRenderersFactory.Surfaces openingSurfaces;
  private int openingSlot;
  private boolean openingAccelerated;
  private ProgressiveLoopSource smoothLoopSource;
  // Still owns the player's virtual timeline after the controls have cleared.
  private ProgressiveLoopSource continuationSource;

  private boolean hasLoopTimeline() {
    return smoothLoopSource != null || continuationSource != null;
  }
  private Uri smoothLoopUri;
  private long smoothLoopStartMs = C.TIME_UNSET;
  private long smoothLoopEndMs = C.TIME_UNSET;
  private long smoothLoopFullDurationMs;
  private boolean changingLoopSource;
  private String smoothLoopStatus = "";
  private long lastLoopProgressMs;
  private long lastLoopOutputUs;
  private final Runnable monitorLoopPlayback = new Runnable() {
    @Override public void run() {
      if (!hasLoopTimeline() || player == null) return;
      if (continuationSource != null && continuationSource.finishedReplay(player.getCurrentPosition())) {
        if (presentation != null) presentation.setLoopCache(null);
        // Retire retained A images gradually on GL after the last pass.
        // Leave any newly selected A alone.
        if (loopMarker != null && loopMarker.hasExit()) loopMarker.cancelMarker();
        return;
      }
      long now = SystemClock.elapsedRealtime();
      long outputUs = playbackSurfaces[activeVideoSurfaceIndex / 2].lastLoopSubmittedUs();
      Format format = player.getVideoFormat();
      boolean buffering = player.getPlaybackState() == Player.STATE_BUFFERING;
      if (loopMarker != null && loopMarker.releasedMarker()) discardLoopMarker();
      if ((!buffering && loopMarker != null && loopMarker.loopingRecording())
          || !activityStarted || !player.getPlayWhenReady() || outputUs != lastLoopOutputUs
          || (!buffering && (!player.isPlaying() || format == null || format.frameRate < 5f))) {
        lastLoopProgressMs = now;
        lastLoopOutputUs = outputUs;
      } else if (now - lastLoopProgressMs >= (buffering ? 10000L : 2500L)) {
        AppLog.w(TAG, "AB playback stopped advancing, restoring ordinary playback");
        fallBackToExactLoop();
        return;
      }
      uiHandler.postDelayed(this, 500L);
    }
  };
  private DisplayManager displayManager;
  private SharedPreferences settingsPreferences;
  private SharedPreferences playbackSpeedPreferences;
  private VrPlayerPresentation presentation;
  private RecentVideo currentVideo;
  private SavedScenesController savedScenes;
  private VideoComparisonController comparison;
  private volatile long lastVideoFrameTimeUs = C.TIME_UNSET;
  private boolean currentVideoFromServer = false;
  private ServerVideo currentServerVideo;
  private Dialog serverDialog;
  private RecyclerView serverVideoRecyclerView;
  private ServerVideoAdapter serverVideoAdapter;
  private TextView serverDialogStatusText;
  private TextView serverDialogTabLibrary;
  private TextView serverDialogTabUnseen;
  private LinearLayout serverSearchRow;
  private EditText serverSearchEditText;
  private String serverDialogTab = "library";
  private String serverSearchQuery = "";
  private boolean serverVideosLoadedThisSession = false;
  private String serverLoadedUrlThisSession = "";
  private int serverRefreshPollToken = 0;
  private ImuDataRaw latestImuData;
  private boolean isUserSeeking = false;
  private float viewScale = DEFAULT_VIEW_SCALE;
  private float playbackSpeed = DEFAULT_PLAYBACK_SPEED;
  private int projectionMode = Vr180Renderer.PROJECTION_EQUIRECT_VR180;
  private float sceneCenterDegrees = 0.0f;
  private float horizonDegrees = 0.0f;
  private boolean audioMuted = false;
  private boolean incognitoMode = false;
  private long loopStartMs = C.TIME_UNSET;
  private long loopEndMs = C.TIME_UNSET;
  private boolean loopPaused = false;
  private long lastImuElapsedMs = 0L;
  private long lastStatusElapsedMs = 0L;
  private long lastTrackingLogElapsedMs = 0L;
  private long lastVideoFrameLogElapsedMs = 0L;
  private long presentedCadenceWindowStartNs = 0L;
  private long lastPresentedFrameNs = 0L;
  private long maxPresentedFrameGapNs = 0L;
  private int loopBoundaryGeneration = 0;
  private int trackingSamplesSinceLastLog = 0;
  private int videoFramesSinceLastLog = 0;
  private int presentedFramesInWindow = 0;
  private int presentedFrameGapsOver20Ms = 0;
  private int presentedFrameGapsOver33Ms = 0;
  private String lastDeviceMessage = "";
  private String playbackMessage = "";
  private boolean progressUpdatesScheduled = false;
  private boolean loopUpdatesScheduled = false;
  private boolean loopRestartPending = false;
  private boolean watchTimeTrackingActive = false;
  private long lastWatchTimeElapsedMs = 0L;
  private long lastServerHistorySyncElapsedMs = 0L;
  private boolean windowsRemoteEnabled = false;
  private boolean activityStarted = false;
  private boolean windowsRemotePollScheduled = false;
  private boolean updatingWindowsRemoteUi = false;
  private boolean updatingPlaybackSpeedUi = false;
  private WindowsRemoteClient.State windowsRemoteState;
  private String windowsRemoteError = "";
  private boolean localPlaybackSuspendedForWindowsRemote = false;
  private RecentVideo suspendedLocalVideo;
  private boolean suspendedLocalVideoFromServer = false;
  private ServerVideo suspendedLocalServerVideo;
  private long suspendedLocalLoopStartMs = C.TIME_UNSET;
  private long suspendedLocalLoopEndMs = C.TIME_UNSET;
  private boolean suspendedLocalLoopPaused = false;
  private int suspendedLocalProjectionMode = Vr180Renderer.PROJECTION_EQUIRECT_VR180;

  private final ActivityResultLauncher<String[]> openVideoLauncher =
      registerForActivityResult(new ActivityResultContracts.OpenDocument(), this::onVideoSelected);

  private final Runnable progressUpdater = new Runnable() {
    @Override
    public void run() {
      progressUpdatesScheduled = false;
      updatePlaybackProgress();
      syncCurrentServerProgressIfDue();
      scheduleProgressUpdates();
    }
  };

  private final Runnable loopUpdater = new Runnable() {
    @Override
    public void run() {
      loopUpdatesScheduled = false;
      enforceLoopBoundary();
      scheduleLoopUpdates();
    }
  };

  private final Runnable windowsRemotePoller = new Runnable() {
    @Override
    public void run() {
      windowsRemotePollScheduled = false;
      if (!windowsRemoteEnabled || !activityStarted || binding == null) {
        return;
      }
      final String remoteUrl = resolveWindowsRemoteUrl();
      final String apiKey = getServerApiKey();
      if (remoteUrl.length() == 0 || apiKey.length() == 0) {
        windowsRemoteError = remoteUrl.length() == 0
            ? "Set Windows remote URL"
            : "Set server API key";
        applyWindowsRemoteUi();
        scheduleWindowsRemotePoll(WINDOWS_REMOTE_POLL_MS);
        return;
      }
      windowsRemoteExecutor.execute(() -> {
        try {
          WindowsRemoteClient.State state = WindowsRemoteClient.fetchState(remoteUrl, apiKey);
          uiHandler.post(() -> {
            if (!windowsRemoteEnabled || binding == null) {
              return;
            }
            windowsRemoteState = state;
            windowsRemoteError = "";
            applyWindowsRemoteUi();
            scheduleWindowsRemotePoll(WINDOWS_REMOTE_POLL_MS);
          });
        } catch (Exception error) {
          uiHandler.post(() -> {
            if (!windowsRemoteEnabled || binding == null) {
              return;
            }
            windowsRemoteError = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            applyWindowsRemoteUi();
            scheduleWindowsRemotePoll(1200L);
          });
        }
      });
    }
  };

  private final Player.Listener activePlayerListener = new Player.Listener() {
    @Override
    public void onPlaybackStateChanged(int playbackState) {
      if (playbackState == Player.STATE_READY && isLoopActive() && !isContinuousLoop())
        uiHandler.post(MainActivity.this::ensureSmoothLoop);
      AppLog.d(TAG, () -> "Playback state changed: " + playbackStateName(playbackState)
          + ", current=" + currentVideoTitleForLog()
          + ", positionMs=" + (player == null ? 0L : Math.max(0L, playbackPositionMs()))
          + ", bufferedAheadMs=" + (player == null ? 0L : Math.max(
              0L, player.getBufferedPosition() - player.getCurrentPosition()))
          + ", durationMs=" + getKnownDuration());
      if (playbackState == Player.STATE_ENDED && isLoopActive()) {
        seekToLoopStart();
      }
      updatePlaybackUi();
      updateKeepScreenOn();
      scheduleLoopUpdates();
    }

    @Override
    public void onIsPlayingChanged(boolean isPlaying) {
      // A can be marked on a paused picture. Start the recording clock
      // when playback resumes so paused wall time never enters the prefix.
      if (isPlaying && pendingLoopBuffer != null && loopMarker == null
          && !isLoopReady() && loopStartMs >= 0 && !loopPaused
          && Math.abs(playbackPositionMs() - loopStartMs) < 80) {
        reserveLoopMarker();
        if (loopMarker != null && presentation != null) {
          markerStartMs = loopStartMs;
          presentation.captureLoopMarker(loopMarker, player.getVideoFormat(), lastVideoOutputFormat);
          LoopStartBuffer pending = pendingLoopBuffer;
          uiHandler.postDelayed(() -> warmLoopOpening(pending), 370L);
        }
      }
      AppLog.d(TAG, () -> "Playback isPlaying=" + isPlaying
          + ", current=" + currentVideoTitleForLog()
          + ", positionMs=" + (player == null ? 0L : Math.max(0L, playbackPositionMs())));
      updateWatchTimeTracking();
      updatePlaybackUi();
      updateKeepScreenOn();
      scheduleProgressUpdates();
      scheduleLoopUpdates();
    }

    @Override
    public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
      if (!playWhenReady) interruptOpening();
      AppLog.d(TAG, () -> "Playback request changed: playWhenReady=" + playWhenReady
          + ", reason=" + playWhenReadyReasonName(reason));
      updatePlaybackUi();
      updateKeepScreenOn();
    }

    @Override
    public void onPlayerError(PlaybackException error) {
      AppLog.e(TAG, "Playback failed: " + error.getErrorCodeName(), error);
      if (continuationSource != null) {
        stopSmoothLoop(true);
        return;
      }
      if (smoothLoopSource != null) {
        fallBackToExactLoop();
        return;
      }
      playbackMessage = error.getErrorCodeName();
      updatePlaybackUi();
      updateKeepScreenOn();
    }

    @Override
    public void onVideoSizeChanged(VideoSize videoSize) {
      AppLog.i(TAG, () -> "Video size changed: " + videoSize.width + "x" + videoSize.height
          + ", unappliedRotation=" + videoSize.unappliedRotationDegrees
          + ", pixelRatio=" + videoSize.pixelWidthHeightRatio);
      Format format = player == null ? null : player.getVideoFormat();
      if (format != null) {
        AppLog.i(TAG, "Video format: frameRate=" + format.frameRate
            + ", averageBitrate=" + format.averageBitrate
            + ", peakBitrate=" + format.peakBitrate
            + ", codecs=" + format.codecs);
      }
      updatePlaybackUi();
    }

  };

  private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
    @Override
    public void onDisplayAdded(int displayId) {
      AppLog.i(TAG, "Display added: id=" + displayId);
      updatePresentation();
    }

    @Override
    public void onDisplayRemoved(int displayId) {
      AppLog.i(TAG, "Display removed: id=" + displayId);
      updatePresentation();
    }

    @Override
    public void onDisplayChanged(int displayId) {
      AppLog.d(TAG, "Display changed: id=" + displayId);
      updatePresentation();
    }
  };

  private final Vr180Renderer.SurfaceCallback videoSurfaceCallback = new Vr180Renderer.SurfaceCallback() {
    @Override
    public void onVideoSurfaceCreated(int surfaceIndex, Surface surface) {
      if (!isValidSurfaceIndex(surfaceIndex)) {
        AppLog.w(TAG, "Ignoring created video surface with invalid index " + surfaceIndex);
        return;
      }
      AppLog.i(TAG, "Video surface created: index=" + surfaceIndex);
      videoSurfaces[surfaceIndex] = surface;
      int surfaceGroup = Vr180Renderer.surfaceGroupForIndex(surfaceIndex);
      int surfaceLane = Vr180Renderer.surfaceLaneForIndex(surfaceIndex);
      playbackSurfaces[surfaceGroup].set(surfaceLane, surface);
      if (comparingVideos() && Vr180Renderer.isLegacySurfaceIndex(surfaceIndex)) {
        comparison.surfacesChanged();
      } else if (videoSurfaces[activeVideoSurfaceIndex] != null && videoSurfaces[activeVideoSurfaceIndex + 1] != null) {
        attachSlotSurface(player, activeVideoSurfaceIndex);
      }
      if (presentation != null) {
        presentation.setActiveVideoSurfaceIndex(activeVideoSurfaceIndex);
      }
      updateStatus();
      updateKeepScreenOn();
      if (isLoopActive()) scheduleLoopBoundaryMessage();
    }

    @Override
    public void onVideoSurfaceDestroyed(int surfaceIndex, Surface surface) {
      if (!isValidSurfaceIndex(surfaceIndex) || videoSurfaces[surfaceIndex] != surface) {
        AppLog.w(TAG, "Ignoring destroyed video surface with invalid/stale index " + surfaceIndex);
        return;
      }
      AppLog.i(TAG, "Video surface destroyed: index=" + surfaceIndex);
      discardLoopOpening();
      if (surfaceIndex == activeVideoSurfaceIndex && player != null) {
        player.clearVideoSurface(surface);
      }
      if (comparingVideos() && Vr180Renderer.isLegacySurfaceIndex(surfaceIndex)) {
        comparison.surfaceLost(surfaceIndex);
      }
      videoSurfaceAttachedSurfaces[surfaceIndex] = null;
      videoSurfaces[surfaceIndex] = null;
      playbackSurfaces[Vr180Renderer.surfaceGroupForIndex(surfaceIndex)]
          .set(Vr180Renderer.surfaceLaneForIndex(surfaceIndex), null);
      if (hasLoopTimeline()
          && Vr180Renderer.surfaceGroupForIndex(surfaceIndex) == activeVideoSurfaceIndex / 2) {
        stopSmoothLoop(true);
      }
      updateStatus();
      updateKeepScreenOn();
    }

    @Override
    public void onVideoFrameLatched(int surfaceIndex) {
      if (isValidSurfaceIndex(surfaceIndex)) {
        playbackSurfaces[Vr180Renderer.surfaceGroupForIndex(surfaceIndex)].frameLatched();
      }
    }

    @Override
    public int getNextScheduledSurfaceIndex(int surfaceGroup) {
      if (surfaceGroup < 0 || surfaceGroup >= Vr180Renderer.VIDEO_GROUP_COUNT) {
        return -1;
      }
      int lane = playbackSurfaces[surfaceGroup].peekScheduledLane();
      return lane < 0 ? -1 : Vr180Renderer.surfaceIndexForLane(surfaceGroup, lane);
    }

    @Override
    public boolean isScheduledVideoModeActive(int surfaceGroup) {
      return surfaceGroup >= 0
          && surfaceGroup < Vr180Renderer.VIDEO_GROUP_COUNT
          && playbackSurfaces[surfaceGroup].isScheduledMode();
    }

    @Override
    public long getNextScheduledTargetTimeNs(int surfaceGroup) {
      if (surfaceGroup < 0 || surfaceGroup >= Vr180Renderer.VIDEO_GROUP_COUNT) {
        return Long.MIN_VALUE;
      }
      return playbackSurfaces[surfaceGroup].peekScheduledTargetTimeNs();
    }

    @Override
    public boolean isNextScheduledCaptureOnly(int surfaceGroup) {
      return surfaceGroup >= 0 && surfaceGroup < playbackSurfaces.length
          && playbackSurfaces[surfaceGroup].peekScheduledCaptureOnly();
    }

    @Override
    public void onVideoFramePresented(int surfaceIndex) {
      if (isValidSurfaceIndex(surfaceIndex)) {
        playbackSurfaces[Vr180Renderer.surfaceGroupForIndex(surfaceIndex)]
            .consumeScheduledLane(Vr180Renderer.surfaceLaneForIndex(surfaceIndex));
      }
    }

    @Override
    public void onVideoFrameAvailable(int surfaceIndex, long latchedElapsedRealtimeNs) {
      if (comparingVideos() && Vr180Renderer.isLegacySurfaceIndex(surfaceIndex)) {
        comparison.surfaceFrameAvailable(surfaceIndex);
      }
      if (!isValidSurfaceIndex(surfaceIndex)) {
        AppLog.w(TAG, "Video frame received for invalid surface index " + surfaceIndex);
        return;
      }
      recordPresentedFrameCadence(surfaceIndex, latchedElapsedRealtimeNs);
      if (LOG_VERBOSE_STATS) {
        videoFramesSinceLastLog++;
        long now = SystemClock.elapsedRealtime();
        if (now - lastVideoFrameLogElapsedMs >= VERBOSE_STATS_INTERVAL_MS) {
          long windowMs = lastVideoFrameLogElapsedMs == 0L ? 0L : now - lastVideoFrameLogElapsedMs;
          int frames = videoFramesSinceLastLog;
          videoFramesSinceLastLog = 0;
          lastVideoFrameLogElapsedMs = now;
          AppLog.v(TAG, "Video frames: surface=" + surfaceIndex
              + ", frames=" + frames
              + ", windowMs=" + windowMs);
        }
      }
    }

    private void recordPresentedFrameCadence(int surfaceIndex, long latchedElapsedRealtimeNs) {
      int surfaceGroup = Vr180Renderer.surfaceGroupForIndex(surfaceIndex);
      if (!incognitoMode
          || surfaceGroup != Vr180Renderer.surfaceGroupForIndex(activeVideoSurfaceIndex)) {
        return;
      }
      long nowNs = latchedElapsedRealtimeNs;
      if (presentedCadenceWindowStartNs == 0L) {
        presentedCadenceWindowStartNs = nowNs;
      }
      if (lastPresentedFrameNs != 0L) {
        long gapNs = Math.max(0L, nowNs - lastPresentedFrameNs);
        maxPresentedFrameGapNs = Math.max(maxPresentedFrameGapNs, gapNs);
        if (gapNs > 20_000_000L) presentedFrameGapsOver20Ms++;
        if (gapNs > 33_000_000L) presentedFrameGapsOver33Ms++;
      }
      lastPresentedFrameNs = nowNs;
      presentedFramesInWindow++;
      long windowNs = nowNs - presentedCadenceWindowStartNs;
      if (windowNs >= 5_000_000_000L) {
        double fps = presentedFramesInWindow * 1_000_000_000.0 / windowNs;
        AppLog.i(TAG, String.format(Locale.US,
            "Presented cadence: fps=%.1f, frames=%d, windowMs=%d, maxGapMs=%.1f, gaps20=%d, gaps33=%d, speed=%.2fx",
            fps,
            presentedFramesInWindow,
            windowNs / 1_000_000L,
            maxPresentedFrameGapNs / 1_000_000.0,
            presentedFrameGapsOver20Ms,
            presentedFrameGapsOver33Ms,
            playbackSpeed));
        presentedCadenceWindowStartNs = nowNs;
        maxPresentedFrameGapNs = 0L;
        presentedFramesInWindow = 0;
        presentedFrameGapsOver20Ms = 0;
        presentedFrameGapsOver33Ms = 0;
      }
    }
  };

  @Override
  protected void onCreate(Bundle savedInstanceState) {
    AppLog.i(TAG, () -> "onCreate: savedState=" + (savedInstanceState != null));
    settingsPreferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
    playbackSpeedPreferences = getSharedPreferences(PLAYBACK_SPEED_PREFS_NAME, MODE_PRIVATE);
    installDevelopmentHttpsTrust();
    audioMuted = settingsPreferences.getBoolean(PREF_AUDIO_MUTED, false);
    incognitoMode = settingsPreferences.getBoolean(PREF_INCOGNITO_MODE, false);
    viewScale = settingsPreferences.getFloat(PREF_VIEW_SCALE, DEFAULT_VIEW_SCALE);
    projectionMode = Vr180Renderer.PROJECTION_EQUIRECT_VR180;
    sceneCenterDegrees = settingsPreferences.getFloat(PREF_SCENE_CENTER_DEGREES, 0.0f);
    horizonDegrees = settingsPreferences.getFloat(PREF_HORIZON_DEGREES, 0.0f);
    windowsRemoteEnabled = settingsPreferences.getBoolean(PREF_WINDOWS_REMOTE_ENABLED, false);
    super.onCreate(savedInstanceState);
    binding = ActivityMainBinding.inflate(getLayoutInflater());
    setContentView(binding.getRoot());

    displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
    player = createPlayer();
    playerServerApiKey = getServerApiKey();
    attachSlotSurface(player, activeVideoSurfaceIndex);
    applyAudioMuted();
    nrealManager = new NrealManager(getApplicationContext(), nrealListener);
    recentVideos.addAll(RecentVideoStore.load(this));
    flushPendingServerHistorySyncs();
    AppLog.i(TAG, () -> "Loaded startup state: recentVideos=" + recentVideos.size()
        + ", serverPlayedVideos=" + serverPlayedVideos.size()
        + ", audioMuted=" + audioMuted
        + ", incognitoMode=" + incognitoMode
        + ", viewScale=" + viewScale
        + ", sceneCenter=" + sceneCenterDegrees
        + ", horizon=" + horizonDegrees);

    savedScenes = new SavedScenesController(this, binding.savedScenesButton, new SavedScenesController.Host() {
      @Override public SavedSceneStore.Target currentTarget() { return currentSceneTarget(); }
      @Override public SavedScene captureScene() { return captureSavedScene(); }
      @Override public SavedScene captureLoopEndingHere() { return captureQuickLoop(); }
      @Override public void continueAfterQuickLoop(SavedScene scene) { finishQuickLoop(scene); }
      @Override public void restoreScene(SavedSceneStore.Target target, SavedScene scene,
          Runnable success, java.util.function.Consumer<String> failure) {
        restoreSavedScene(target, scene, success, failure);
      }
    });
    comparison = new VideoComparisonController(this, binding.compareVideosButton, binding.comparisonPanel,
        new VideoComparisonController.Host() {
          @Override public ExoPlayer player() { return player; }
          @Override public ServerVideo current() { return currentServerVideo; }
          @Override public boolean available() {
            return !windowsRemoteEnabled && currentVideoFromServer && currentServerVideo != null && currentVideo != null;
          }
          @Override public void begin() {
            stopSmoothLoop(true);
            saveCurrentVideoProgress();
          }
          @Override public void pick() { openServerLibraryDialog(); }
          @Override public int slot() { return activeVideoSurfaceIndex; }
          @Override public long frameTimeUs() { return lastVideoFrameTimeUs; }
          @Override public ExoPlayer create(int slot) {
            return createPlayer(true, slot, PLAYER_SERVER_SOURCE_DEFAULT);
          }
          @Override public boolean attach(ExoPlayer target, int slot) {
            if (videoSurfaces[slot] == null || videoSurfaces[slot + 1] == null) return false;
            attachSlotSurface(target, slot);
            return true;
          }
          @Override public void release(ExoPlayer target, int slot) {
            clearSlotSurface(target, slot);
            target.release();
          }
          @Override public void select(ServerVideo video, ExoPlayer target, int slot) {
            selectComparisonVideo(video, target, slot);
          }
          @Override public float volume() { return audioMuted ? 0f : 1f; }
          @Override public void changed() { updatePlaybackUi(); }

          @Override public long loopStart() { return loopStartMs; }
          @Override public long loopEnd() { return loopEndMs; }
          @Override public boolean loopPaused() { return loopPaused; }
          @Override public void loop(long start, long end, boolean paused) {
            clearLoopBoundaryMessage();
            loopStartMs = start;
            loopEndMs = end;
            loopPaused = paused;
            scheduleLoopBoundaryMessage();
            scheduleLoopUpdates();
            updateLoopControls();
          }
          @Override public void finish() {
            resetLoop();
            configurePlayer();
            updatePlaybackUi();
          }
        });
    configurePlayer();
    configureControls();
    renderRecentVideos();
    updatePresentation();
    updateStatus();
    updateKeepScreenOn();
    scheduleProgressUpdates();
    scheduleLoopUpdates();
    scheduleWindowsRemotePoll(0L);
  }

  @Override
  protected void onStart() {
    AppLog.i(TAG, "onStart");
    super.onStart();
    activityStarted = true;
    displayManager.registerDisplayListener(displayListener, uiHandler);
    if (!windowsRemoteEnabled) {
      nrealManager.connectToNrealUsbDevice();
    }
    updatePresentation();
    scheduleLoopBoundaryMessage();
    scheduleProgressUpdates();
    scheduleLoopUpdates();
    scheduleWindowsRemotePoll(0L);
  }

  @Override
  protected void onStop() {
    AppLog.i(TAG, "onStop");
    super.onStop();
    activityStarted = false;
    discardLoopOpening();
    saveCurrentVideoProgress();
    watchTimeTrackingActive = false;
    displayManager.unregisterDisplayListener(displayListener);
    uiHandler.removeCallbacks(progressUpdater);
    uiHandler.removeCallbacks(loopUpdater);
    uiHandler.removeCallbacks(windowsRemotePoller);
    windowsRemotePollScheduled = false;
    progressUpdatesScheduled = false;
    loopUpdatesScheduled = false;
    clearLoopBoundaryMessage();
    setPhonePacesetterHighRefresh(false);
    updateKeepScreenOn();
  }

  @Override
  public void onTrimMemory(int level) {
    super.onTrimMemory(level);
    discardLoopOpening();
    if (isContinuousLoop()
        && (level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
            || level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
            || level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE)) {
      fallBackToExactLoop();
    }
  }

  @Override
  protected void onDestroy() {
    AppLog.i(TAG, "onDestroy");
    boolean savedLoop = hasLoopTimeline();
    if (savedLoop) saveCurrentVideoProgress();
    stopSmoothLoop(false);
    if (comparison != null) comparison.close();
    if (!savedLoop) saveCurrentVideoProgress();
    if (savedScenes != null) savedScenes.close();
    uiHandler.removeCallbacks(progressUpdater);
    uiHandler.removeCallbacks(loopUpdater);
    watchTimeTrackingActive = false;
    setPhonePacesetterHighRefresh(false);
    dismissPresentation();
    clearLoopBoundaryMessage();
    if (player != null) {
      player.release();
      player = null;
    }
    if (nrealManager != null) {
      nrealManager.destroy();
      nrealManager = null;
    }
    headTracker.close();
    thumbnailExecutor.shutdownNow();
    serverHistoryExecutor.shutdown();
    windowsRemoteExecutor.shutdownNow();
    super.onDestroy();
  }

  @Override
  protected void onNewIntent(Intent intent) {
    AppLog.i(TAG, () -> "onNewIntent: action=" + (intent == null ? "null" : intent.getAction()));
    super.onNewIntent(intent);
    UsbDevice device = getUsbDeviceExtra(intent);
    if (device != null) {
      AppLog.i(TAG, () -> "USB device received from intent: vendorId=" + device.getVendorId()
          + ", productId=" + device.getProductId()
          + ", id=" + device.getDeviceId());
      if (!windowsRemoteEnabled) {
        nrealManager.connectToNrealUsbDevice();
      }
    }
  }

  private void configurePlayer() {
    if (player == null) {
      AppLog.w(TAG, "Cannot configure player listener: player is null");
      return;
    }
    AppLog.d(TAG, "Configuring player listener");
    player.removeListener(activePlayerListener);
    player.addListener(activePlayerListener);
    if (!comparingVideos()) {
      player.setVideoFrameMetadataListener((pts, release, format, mediaFormat) -> {
        lastVideoFrameTimeUs = pts;
        lastVideoOutputFormat = mediaFormat;
      });
    }
  }

  private void configureControls() {
    AppLog.d(TAG, "Configuring controls");

    binding.windowsRemoteSwitch.setChecked(windowsRemoteEnabled);
    binding.windowsRemoteSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
      windowsRemoteEnabled = isChecked;
      settingsPreferences.edit().putBoolean(PREF_WINDOWS_REMOTE_ENABLED, isChecked).apply();
      if (isChecked) {
        enterWindowsRemoteMode();
      } else {
        leaveWindowsRemoteMode();
      }
    });
    String storedRemoteUrl = settingsPreferences.getString(PREF_WINDOWS_REMOTE_URL, "");
    binding.windowsRemoteUrlEditText.setText(storedRemoteUrl);
    binding.windowsRemoteUrlEditText.addTextChangedListener(new TextWatcher() {
      @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
      @Override public void afterTextChanged(Editable s) { }
      @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
        settingsPreferences.edit().putString(PREF_WINDOWS_REMOTE_URL, normalizeServerUrl(String.valueOf(s))).apply();
        if (windowsRemoteEnabled) {
          windowsRemoteState = null;
          windowsRemoteError = "";
          scheduleWindowsRemotePoll(0L);
        }
      }
    });

    binding.serverLibraryButton.setOnClickListener(v -> {
      AppLog.i(TAG, "Opening server library dialog");
      openServerLibraryDialog();
    });
    binding.selectVideoButton.setOnClickListener(v -> {
      if (windowsRemoteEnabled) {
        openServerLibraryDialog();
        return;
      }
      AppLog.i(TAG, "Opening local video picker");
      openVideoLauncher.launch(new String[]{"video/*"});
    });
    binding.playPauseButton.setOnClickListener(v -> {
      if (windowsRemoteEnabled) {
        sendWindowsRemoteCommand(commandJson("playPause"));
        return;
      }
      if (comparingVideos()) {
        comparison.setPlaying(!comparison.playing());
        updatePlaybackUi();
        return;
      }
      if (currentVideo == null) {
        AppLog.i(TAG, "Play pressed without current video; opening picker");
        openVideoLauncher.launch(new String[]{"video/*"});
      } else if (player.getPlayWhenReady()) {
        AppLog.i(TAG, () -> "Pause requested: " + currentVideoTitleForLog()
            + ", positionMs=" + Math.max(0L, playbackPositionMs()));
        player.pause();
      } else {
        AppLog.i(TAG, () -> "Play requested: " + currentVideoTitleForLog()
            + ", positionMs=" + Math.max(0L, playbackPositionMs()));
        player.play();
      }
      updatePlaybackUi();
    });
    binding.rewindButton.setOnClickListener(v -> {
      AppLog.d(TAG, "Rewind requested");
      seekRelative(-SKIP_MS);
    });
    binding.forwardButton.setOnClickListener(v -> {
      AppLog.d(TAG, "Forward requested");
      seekRelative(SKIP_MS);
    });
    // Reserve GPU storage during the press. The click still owns A,
    // including accessibility clicks, and long-press retains its clear action.
    binding.abLoopAButton.setOnTouchListener((view, event) -> {
      int action = event.getActionMasked();
      if (action == android.view.MotionEvent.ACTION_DOWN) {
        reserveLoopMarker();
      } else if (action == android.view.MotionEvent.ACTION_CANCEL
          || action == android.view.MotionEvent.ACTION_UP) {
        GpuLoopCache pressed = loopMarker;
        view.postDelayed(() -> {
          if (pressed != null && pressed == loopMarker && markerStartMs == C.TIME_UNSET)
            discardLoopMarker();
        }, 500L);
      }
      return false;
    });
    binding.abLoopAButton.setOnClickListener(v -> setLoopStartToCurrentPosition());
    binding.abLoopAButton.setOnLongClickListener(v -> {
      clearLoopStart();
      return true;
    });
    binding.abLoopBButton.setOnClickListener(v -> setLoopEndToCurrentPosition());
    binding.abLoopBButton.setOnLongClickListener(v -> {
      clearLoopEnd();
      return true;
    });
    binding.abLoopClearButton.setOnClickListener(v -> clearLoop());
    binding.abLoopClearButton.setOnLongClickListener(v -> {
      toggleLoopPaused();
      return true;
    });
    binding.recenterButton.setOnClickListener(v -> {
      AppLog.i(TAG, "View recenter requested");
      if (windowsRemoteEnabled) {
        sendWindowsRemoteCommand(commandJson("recenter"));
        return;
      }
      headTracker.recenter();
      if (presentation != null) {
        presentation.setHeadRotationMatrix(headTracker.getRotationMatrix());
      }
      lastDeviceMessage = "View recentered";
      updateStatus();
    });
    binding.windowsFullscreenButton.setOnClickListener(v ->
        sendWindowsRemoteCommand(commandJson("fullscreenGlasses")));

    binding.muteAudioSwitch.setChecked(audioMuted);
    binding.muteAudioSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
      if (updatingWindowsRemoteUi) {
        return;
      }
      AppLog.i(TAG, "Audio mute changed: muted=" + isChecked);
      if (windowsRemoteEnabled) {
        sendWindowsRemoteCommand(commandJson("muted", isChecked));
        return;
      }
      audioMuted = isChecked;
      settingsPreferences.edit().putBoolean(PREF_AUDIO_MUTED, audioMuted).apply();
      applyAudioMuted();
    });
    binding.incognitoModeSwitch.setChecked(incognitoMode);
    binding.incognitoModeSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
      setIncognitoMode(isChecked);
    });
    binding.serverUrlEditText.setText(settingsPreferences.getString(PREF_SERVER_URL, ""));
    binding.serverUrlEditText.addTextChangedListener(new TextWatcher() {
      @Override
      public void beforeTextChanged(CharSequence s, int start, int count, int after) {
      }

      @Override
      public void onTextChanged(CharSequence s, int start, int before, int count) {
        String normalizedUrl = normalizeServerUrl(String.valueOf(s));
        AppLog.d(TAG, () -> "Server URL edited: " + normalizedUrl);
        settingsPreferences.edit().putString(PREF_SERVER_URL, normalizedUrl).apply();
        if (windowsRemoteEnabled && settingsPreferences.getString(PREF_WINDOWS_REMOTE_URL, "").trim().isEmpty()) {
          windowsRemoteState = null;
          scheduleWindowsRemotePoll(0L);
        }
      }

      @Override
      public void afterTextChanged(Editable s) {
      }
    });
    binding.serverApiKeyEditText.setText(settingsPreferences.getString(PREF_SERVER_API_KEY, ""));
    binding.serverApiKeyEditText.addTextChangedListener(new TextWatcher() {
      @Override
      public void beforeTextChanged(CharSequence s, int start, int count, int after) {
      }

      @Override
      public void onTextChanged(CharSequence s, int start, int before, int count) {
        AppLog.d(TAG, "Server API key edited");
        settingsPreferences.edit().putString(PREF_SERVER_API_KEY, String.valueOf(s).trim()).apply();
        if (windowsRemoteEnabled) {
          windowsRemoteState = null;
          scheduleWindowsRemotePoll(0L);
        }
      }

      @Override
      public void afterTextChanged(Editable s) {
      }
    });
    binding.clearLocalRecentVideosButton.setOnClickListener(v -> confirmClearRecentVideos(
        "Clear local recent videos?",
        "This removes the local recent video list and saved local playback positions.",
        this::clearLocalRecentVideos));
    binding.clearServerRecentVideosButton.setOnClickListener(v -> confirmClearRecentVideos(
        "Clear server recent videos?",
        "This removes the server played history and saved server playback positions.",
        this::clearServerRecentVideos));

    binding.progressSeekBar.setMax(SEEK_BAR_MAX);
    binding.progressSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
      @Override
      public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
        if (fromUser) {
          long duration = getKnownDuration();
          if (duration > 0) {
            long position = duration * progress / SEEK_BAR_MAX;
            binding.positionText.setText(formatPosition(position, duration));
          }
        }
      }

      @Override
      public void onStartTrackingTouch(SeekBar seekBar) {
        AppLog.d(TAG, () -> "Playback seek started: progress=" + seekBar.getProgress());
        isUserSeeking = true;
      }

      @Override
      public void onStopTrackingTouch(SeekBar seekBar) {
        long duration = getKnownDuration();
        if (duration > 0) {
          long targetMs = duration * seekBar.getProgress() / SEEK_BAR_MAX;
          AppLog.i(TAG, () -> "Playback seek completed: targetMs=" + targetMs
              + ", durationMs=" + duration
              + ", current=" + currentVideoTitleForLog());
          seekToFast(targetMs);
        }
        isUserSeeking = false;
      }
    });

    binding.viewScaleSlider.setValueFrom(SCALE_SLIDER_MIN);
    binding.viewScaleSlider.setValueTo(SCALE_SLIDER_MAX);
    binding.viewScaleSlider.setStepSize(SCALE_SLIDER_STEP);
    binding.viewScaleSlider.setValue(clamp(viewScale * 100.0f, SCALE_SLIDER_MIN, SCALE_SLIDER_MAX));
    binding.viewScaleSlider.setLabelFormatter(value -> String.format(Locale.US, "%.2fx", value / 100.0f));
    binding.viewScaleSlider.addOnChangeListener((slider, value, fromUser) -> {
      viewScale = value / 100.0f;
      if (windowsRemoteEnabled) {
        binding.viewScaleValue.setText(String.format(Locale.US, "%.2fx", viewScale));
        if (fromUser && !updatingWindowsRemoteUi) {
          sendWindowsRemoteCommand(commandJson("zoom", viewScale));
        }
        return;
      }
      if (fromUser) {
        AppLog.d(TAG, () -> "View scale changed: " + viewScale);
      }
      binding.viewScaleValue.setText(String.format(Locale.US, "%.2fx", viewScale));
      settingsPreferences.edit().putFloat(PREF_VIEW_SCALE, viewScale).apply();
      if (presentation != null) {
        presentation.setZoom(viewScale);
      }
    });
    updateViewScaleText();

    ArrayAdapter<String> projectionAdapter = new ArrayAdapter<>(
        this,
        android.R.layout.simple_spinner_item,
        PROJECTION_MODE_LABELS);
    projectionAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
    binding.projectionModeSpinner.setAdapter(projectionAdapter);
    binding.projectionModeSpinner.setSelection(projectionModeIndex(projectionMode));
    binding.projectionModeSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
      @Override
      public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
        projectionMode = PROJECTION_MODE_VALUES[Math.max(0, Math.min(PROJECTION_MODE_VALUES.length - 1, position))];
        AppLog.i(TAG, () -> "Projection mode selected: " + projectionModeName(projectionMode));
        if (windowsRemoteEnabled) {
          if (!updatingWindowsRemoteUi && windowsRemoteState != null) {
            sendWindowsRemoteCommand(commandJson("projection", projectionMode));
          }
          return;
        }
        saveCurrentProjectionMode();
        applyProjectionMode();
      }

      @Override
      public void onNothingSelected(android.widget.AdapterView<?> parent) {
      }
    });

    binding.playbackSpeedSlider.setValueFrom(PLAYBACK_SPEED_MIN * 100.0f);
    binding.playbackSpeedSlider.setValueTo(PLAYBACK_SPEED_MAX * 100.0f);
    binding.playbackSpeedSlider.setStepSize(PLAYBACK_SPEED_STEP * 100.0f);
    binding.playbackSpeedSlider.setLabelFormatter(value -> formatPlaybackSpeed(value / 100.0f));
    binding.playbackSpeedSlider.addOnChangeListener((slider, value, fromUser) -> {
      playbackSpeed = clamp(value / 100.0f, PLAYBACK_SPEED_MIN, PLAYBACK_SPEED_MAX);
      updatePlaybackSpeedText();
      if (!fromUser || updatingPlaybackSpeedUi || windowsRemoteEnabled || currentVideo == null) {
        return;
      }
      AppLog.i(TAG, () -> "Playback speed selected: " + formatPlaybackSpeed(playbackSpeed)
          + ", current=" + currentVideoTitleForLog());
      savePlaybackSpeedForCurrentVideo();
      applyPlaybackSpeed();
    });
    updatePlaybackSpeedControl();

    binding.sceneCenterSlider.setValueFrom(SCENE_CENTER_MIN_DEGREES);
    binding.sceneCenterSlider.setValueTo(SCENE_CENTER_MAX_DEGREES);
    binding.sceneCenterSlider.setStepSize(1.0f);
    binding.sceneCenterSlider.setValue(clamp(sceneCenterDegrees, SCENE_CENTER_MIN_DEGREES, SCENE_CENTER_MAX_DEGREES));
    binding.sceneCenterSlider.setLabelFormatter(value -> formatDegrees(value));
    binding.sceneCenterSlider.addOnChangeListener((slider, value, fromUser) -> {
      sceneCenterDegrees = value;
      if (windowsRemoteEnabled) {
        updateViewPositionControls();
        if (fromUser && !updatingWindowsRemoteUi) {
          sendWindowsRemoteCommand(commandJson("yaw", sceneCenterDegrees));
        }
        return;
      }
      if (fromUser) {
        AppLog.d(TAG, () -> "Scene center changed: " + sceneCenterDegrees);
      }
      updateViewPositionControls();
      applyViewPosition();
      saveProjectionSettings();
    });

    binding.horizonSlider.setValueFrom(HORIZON_MIN_DEGREES);
    binding.horizonSlider.setValueTo(HORIZON_MAX_DEGREES);
    binding.horizonSlider.setStepSize(1.0f);
    binding.horizonSlider.setValue(clamp(horizonDegrees, HORIZON_MIN_DEGREES, HORIZON_MAX_DEGREES));
    binding.horizonSlider.setLabelFormatter(value -> formatDegrees(value));
    binding.horizonSlider.addOnChangeListener((slider, value, fromUser) -> {
      horizonDegrees = value;
      if (windowsRemoteEnabled) {
        updateViewPositionControls();
        if (fromUser && !updatingWindowsRemoteUi) {
          sendWindowsRemoteCommand(commandJson("horizon", horizonDegrees));
        }
        return;
      }
      if (fromUser) {
        AppLog.d(TAG, () -> "Horizon changed: " + horizonDegrees);
      }
      updateViewPositionControls();
      applyViewPosition();
      saveProjectionSettings();
    });

    binding.resetViewPositionButton.setOnClickListener(v -> {
      AppLog.i(TAG, "View position reset requested");
      if (windowsRemoteEnabled) {
        sendWindowsRemoteCommand(commandJson("resetView"));
        return;
      }
      sceneCenterDegrees = 0.0f;
      horizonDegrees = 0.0f;
      binding.sceneCenterSlider.setValue(0.0f);
      binding.horizonSlider.setValue(0.0f);
      updateViewPositionControls();
      applyViewPosition();
      saveProjectionSettings();
    });
    updateViewPositionControls();
    updateWindowsRemoteModeControls();

    updatePlaybackUi();
  }

  private void enterWindowsRemoteMode() {
    if (comparison != null) comparison.end();
    AppLog.i(TAG, "Entering Windows remote mode");
    saveCurrentVideoProgress();

    // Remote control is a temporary UI/playback mode. Keep the local MediaItem loaded so
    // toggling back to Android playback is reversible and does not require reopening it.
    if (!localPlaybackSuspendedForWindowsRemote) {
      suspendedLocalVideo = currentVideo;
      suspendedLocalVideoFromServer = currentVideoFromServer;
      suspendedLocalServerVideo = currentServerVideo;
      suspendedLocalLoopStartMs = loopStartMs;
      suspendedLocalLoopEndMs = loopEndMs;
      suspendedLocalLoopPaused = loopPaused;
      suspendedLocalProjectionMode = projectionMode;
      localPlaybackSuspendedForWindowsRemote = true;
    }
    if (player != null) {
      player.pause();
    }

    // Hide the suspended local session from all remote-mode UI/state paths. The ExoPlayer
    // item itself intentionally stays loaded and paused.
    stopSmoothLoop(true);
    currentVideo = null;
    currentVideoFromServer = false;
    currentServerVideo = null;
    resetLoop();
    setPhonePacesetterHighRefresh(false);
    dismissPresentation();
    if (nrealManager != null) {
      nrealManager.closeNrealUsbDevice();
    }

    windowsRemoteState = null;
    windowsRemoteError = "";
    updateWindowsRemoteModeControls();
    renderRecentVideos();
    applyWindowsRemoteUi();
    scheduleWindowsRemotePoll(0L);
  }

  private void leaveWindowsRemoteMode() {
    AppLog.i(TAG, "Leaving Windows remote mode");
    uiHandler.removeCallbacks(windowsRemotePoller);
    windowsRemotePollScheduled = false;
    windowsRemoteState = null;
    windowsRemoteError = "";

    // Restore the exact Android playback session that was suspended when remote mode was
    // entered. It remains paused; the user explicitly chooses when to resume it.
    if (localPlaybackSuspendedForWindowsRemote) {
      currentVideo = suspendedLocalVideo;
      currentVideoFromServer = suspendedLocalVideoFromServer;
      currentServerVideo = suspendedLocalServerVideo;
      loopStartMs = suspendedLocalLoopStartMs;
      loopEndMs = suspendedLocalLoopEndMs;
      loopPaused = suspendedLocalLoopPaused;
      projectionMode = sanitizeProjectionMode(suspendedLocalProjectionMode);
    }
    suspendedLocalVideo = null;
    suspendedLocalVideoFromServer = false;
    suspendedLocalServerVideo = null;
    suspendedLocalLoopStartMs = C.TIME_UNSET;
    suspendedLocalLoopEndMs = C.TIME_UNSET;
    suspendedLocalLoopPaused = false;
    suspendedLocalProjectionMode = Vr180Renderer.PROJECTION_EQUIRECT_VR180;
    localPlaybackSuspendedForWindowsRemote = false;

    // Remote state temporarily owns these shared controls. Restore every local value, not
    // just their labels, so no Windows state leaks back into Android playback.
    viewScale = settingsPreferences.getFloat(PREF_VIEW_SCALE, DEFAULT_VIEW_SCALE);
    sceneCenterDegrees = settingsPreferences.getFloat(PREF_SCENE_CENTER_DEGREES, 0.0f);
    horizonDegrees = settingsPreferences.getFloat(PREF_HORIZON_DEGREES, 0.0f);
    audioMuted = settingsPreferences.getBoolean(PREF_AUDIO_MUTED, false);
    updatingWindowsRemoteUi = true;
    try {
      binding.viewScaleSlider.setValue(clamp(viewScale * 100.0f, SCALE_SLIDER_MIN, SCALE_SLIDER_MAX));
      binding.sceneCenterSlider.setValue(clamp(sceneCenterDegrees, SCENE_CENTER_MIN_DEGREES, SCENE_CENTER_MAX_DEGREES));
      binding.horizonSlider.setValue(clamp(horizonDegrees, HORIZON_MIN_DEGREES, HORIZON_MAX_DEGREES));
      binding.projectionModeSpinner.setSelection(projectionModeIndex(projectionMode), false);
      binding.muteAudioSwitch.setChecked(audioMuted);
    } finally {
      updatingWindowsRemoteUi = false;
    }

    applyAudioMuted();
    updateWindowsRemoteModeControls();
    renderRecentVideos();
    updateViewScaleText();
    updateViewPositionControls();
    updatePresentation();
    if (activityStarted && nrealManager != null && !nrealManager.isDeviceConnected()) {
      nrealManager.connectToNrealUsbDevice();
    }
    updatePlaybackUi();
  }

  private void updateWindowsRemoteModeControls() {
    if (binding == null) {
      return;
    }
    binding.selectVideoButton.setText(windowsRemoteEnabled ? "Library" : "Select");
    binding.windowsFullscreenButton.setVisibility(windowsRemoteEnabled ? View.VISIBLE : View.GONE);
    updatePlaybackSpeedControl();
    if (!windowsRemoteEnabled) {
      binding.windowsRemoteStatusText.setText("Windows remote: off");
    } else if (windowsRemoteError.length() > 0) {
      binding.windowsRemoteStatusText.setText("Windows remote: " + windowsRemoteError);
    } else if (windowsRemoteState == null) {
      binding.windowsRemoteStatusText.setText("Windows remote: connecting to " + resolveWindowsRemoteUrl());
    } else {
      binding.windowsRemoteStatusText.setText("Windows remote: connected to " + resolveWindowsRemoteUrl());
    }
  }

  private void scheduleWindowsRemotePoll(long delayMs) {
    if (!windowsRemoteEnabled || !activityStarted || binding == null) {
      return;
    }
    if (delayMs <= 0L) {
      uiHandler.removeCallbacks(windowsRemotePoller);
      windowsRemotePollScheduled = false;
    }
    if (windowsRemotePollScheduled) {
      return;
    }
    windowsRemotePollScheduled = true;
    uiHandler.postDelayed(windowsRemotePoller, Math.max(0L, delayMs));
  }

  private String resolveWindowsRemoteUrl() {
    String configured = normalizeServerUrl(settingsPreferences == null
        ? ""
        : settingsPreferences.getString(PREF_WINDOWS_REMOTE_URL, ""));
    if (configured.length() > 0) {
      return configured;
    }
    String serverUrl = normalizeServerUrl(settingsPreferences == null
        ? ""
        : settingsPreferences.getString(PREF_SERVER_URL, ""));
    if (serverUrl.length() == 0) {
      return "";
    }
    Uri uri = Uri.parse(serverUrl);
    String host = uri.getHost();
    if (host == null || host.length() == 0) {
      return "";
    }
    if (host.contains(":")) {
      host = "[" + host + "]";
    }
    return "http://" + host + ":57050";
  }

  private String resolveWindowsSceneServerUrl() {
    return normalizeServerUrl(settingsPreferences == null
        ? ""
        : settingsPreferences.getString(PREF_SERVER_URL, ""));
  }

  private void sendWindowsRemoteCommand(JSONObject command) {
    if (!windowsRemoteEnabled || command == null) {
      return;
    }
    final String remoteUrl = resolveWindowsRemoteUrl();
    final String apiKey = getServerApiKey();
    if (remoteUrl.length() == 0 || apiKey.length() == 0) {
      windowsRemoteError = remoteUrl.length() == 0 ? "Set Windows remote URL" : "Set server API key";
      applyWindowsRemoteUi();
      return;
    }
    windowsRemoteExecutor.execute(() -> {
      try {
        WindowsRemoteClient.sendCommand(remoteUrl, apiKey, command);
        uiHandler.post(() -> {
          windowsRemoteError = "";
          scheduleWindowsRemotePoll(0L);
        });
      } catch (Exception error) {
        uiHandler.post(() -> {
          windowsRemoteError = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
          applyWindowsRemoteUi();
          scheduleWindowsRemotePoll(800L);
        });
      }
    });
  }

  private static JSONObject commandJson(String action) {
    return commandJson(action, (Object) null);
  }

  private static JSONObject commandJson(String action, double value) {
    return commandJson(action, Double.valueOf(value));
  }

  private static JSONObject commandJson(String action, boolean value) {
    return commandJson(action, Boolean.valueOf(value));
  }

  private static JSONObject commandJson(String action, Object value) {
    JSONObject command = new JSONObject();
    try {
      command.put("action", action);
      if (value != null) {
        command.put("value", value);
      }
    } catch (JSONException ignored) {
      return null;
    }
    return command;
  }

  private static JSONObject commandJson(String action, String key, String value) {
    JSONObject command = commandJson(action);
    if (command == null) {
      return null;
    }
    try {
      command.put(key, value);
    } catch (JSONException ignored) {
      return null;
    }
    return command;
  }

  private void applyWindowsRemoteUi() {
    if (!windowsRemoteEnabled || binding == null) {
      return;
    }
    updateWindowsRemoteModeControls();
    if (savedScenes != null) savedScenes.update();
    WindowsRemoteClient.State state = windowsRemoteState;
    boolean hasMedia = state != null && state.hasMedia();
    binding.rewindButton.setEnabled(hasMedia);
    binding.forwardButton.setEnabled(hasMedia);
    binding.progressSeekBar.setEnabled(hasMedia);
    binding.playPauseButton.setEnabled(state != null);
    binding.playPauseButton.setText(state != null && state.playing ? "Pause" : "Play");
    binding.playPauseButton.setIconResource(state != null && state.playing
        ? R.drawable.ic_pause_24
        : R.drawable.ic_play_arrow_24);
    binding.currentVideoTitle.setText(hasMedia ? state.media : "Windows player");

    if (state != null) {
      ServerVideo selected = findServerVideo(serverVideos, state.currentServerId);
      if (selected == null) {
        selected = findServerVideo(serverPlayedVideos, state.currentServerId);
      }
      currentServerVideo = selected;
      updatingWindowsRemoteUi = true;
      try {
        viewScale = clamp(state.zoom, 0.60f, 1.80f);
        float scalePercent = Math.round((viewScale * 100.0f) / SCALE_SLIDER_STEP) * SCALE_SLIDER_STEP;
        binding.viewScaleSlider.setValue(clamp(scalePercent, SCALE_SLIDER_MIN, SCALE_SLIDER_MAX));
        binding.viewScaleValue.setText(String.format(Locale.US, "%.2fx", viewScale));
        sceneCenterDegrees = clamp(state.yawDegrees, SCENE_CENTER_MIN_DEGREES, SCENE_CENTER_MAX_DEGREES);
        horizonDegrees = clamp(state.horizonDegrees, HORIZON_MIN_DEGREES, HORIZON_MAX_DEGREES);
        binding.sceneCenterSlider.setValue(Math.round(sceneCenterDegrees));
        binding.horizonSlider.setValue(Math.round(horizonDegrees));
        projectionMode = sanitizeProjectionMode(state.projectionMode);
        binding.projectionModeSpinner.setSelection(projectionModeIndex(projectionMode));
        binding.muteAudioSwitch.setChecked(state.muted);
      } finally {
        updatingWindowsRemoteUi = false;
      }
      updateViewPositionControls();
    }
    applyWindowsRemoteProgress();
    updateLoopControls();
    applyWindowsRemoteStatus();
    updateKeepScreenOn();
    renderServerDialogRows();
  }

  private void applyWindowsRemoteProgress() {
    if (!windowsRemoteEnabled || binding == null) {
      return;
    }
    WindowsRemoteClient.State state = windowsRemoteState;
    long duration = state == null ? 0L : state.durationMs;
    long position = state == null ? 0L : state.positionMs;
    if (!isUserSeeking) {
      if (duration > 0L) {
        binding.progressSeekBar.setProgress((int) Math.min(SEEK_BAR_MAX, position * SEEK_BAR_MAX / duration));
      } else {
        binding.progressSeekBar.setProgress(0);
      }
      binding.positionText.setText(formatPosition(position, duration));
    }
    updateAbLoopTimeline(duration);
  }

  private void applyWindowsRemoteStatus() {
    if (!windowsRemoteEnabled || binding == null) {
      return;
    }
    WindowsRemoteClient.State state = windowsRemoteState;
    if (state == null) {
      String message = windowsRemoteError.length() == 0 ? "Connecting" : windowsRemoteError;
      binding.playbackStatusText.setText("Windows: " + message);
      binding.glassesStatusText.setText("Glasses: connected to Windows PC");
      binding.outputStatusText.setText("Output: Windows DisplayPort");
      binding.trackingStatusText.setText("Tracking: waiting for Windows state");
      return;
    }
    String playback = state.hasMedia() ? (state.playing ? "Playing" : "Paused") : "Idle";
    if (state.outputWidth > 0 && state.outputHeight > 0) {
      playback += String.format(Locale.US, " - %dx%d", state.outputWidth, state.outputHeight);
    }
    if (state.renderFps > 0.0f) {
      playback += String.format(Locale.US, " - %.0f FPS", state.renderFps);
    }
    binding.playbackStatusText.setText("Windows: " + playback);
    binding.glassesStatusText.setText("Glasses: driven directly by Windows/XREAL USB + DisplayPort");
    binding.outputStatusText.setText(state.outputWidth > 0 && state.outputHeight > 0
        ? String.format(Locale.US, "Output: Windows %dx%d, %s", state.outputWidth, state.outputHeight, state.stereo ? "SBS stereo" : "mono")
        : "Output: Windows DisplayPort");
    binding.trackingStatusText.setText("Tracking: " + (state.tracking.length() == 0 ? "Windows" : state.tracking));
  }

  private void onVideoSelected(Uri uri) {
    if (uri == null) {
      AppLog.d(TAG, "Video picker returned no URI");
      return;
    }
    AppLog.i(TAG, () -> "Video selected: uri=" + uri);
    try {
      getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
      AppLog.d(TAG, "Persisted read permission for selected video");
    } catch (SecurityException ignored) {
      AppLog.w(TAG, () -> "Could not persist read permission for selected video: uri=" + uri);
      // Some providers grant a one-session URI. Playback still works for this launch.
    }

    RecentVideo video = findRecentVideo(uri);
    if (video == null) {
      String title = queryDisplayName(uri);
      video = new RecentVideo(uri, title, querySize(uri), 0L, queryDuration(uri), ProjectionModeGuesser.guess(title));
      final RecentVideo createdVideo = video;
      AppLog.i(TAG, () -> "Created recent video entry: title=" + title
          + ", size=" + createdVideo.size
          + ", durationMs=" + createdVideo.durationMs
          + ", projection=" + projectionModeName(createdVideo.projectionMode));
    } else {
      if (incognitoMode) {
        video = copyRecentVideo(video);
      }
      final RecentVideo existingVideo = video;
      AppLog.i(TAG, () -> "Reusing recent video entry: title=" + existingVideo.title
          + ", size=" + existingVideo.size
          + ", durationMs=" + existingVideo.durationMs
          + ", lastPositionMs=" + existingVideo.lastPositionMs);
      if (video.size <= 0L) {
        video.size = querySize(uri);
      }
      if (video.durationMs <= 0L) {
        video.durationMs = queryDuration(uri);
      }
    }
    if (!incognitoMode) {
      RecentVideoStore.upsert(this, recentVideos, video);
      renderRecentVideos();
    }
    playLocalVideo(video);
  }

  private ExoPlayer createPlayer() {
    AppLog.d(TAG, "Creating default player");
    return createPlayer(false);
  }

  private ExoPlayer createPlayer(boolean constrainedBuffers) {
    return createPlayer(constrainedBuffers, activeVideoSurfaceIndex);
  }

  private ExoPlayer createPlayer(boolean constrainedBuffers, int slot) {
    return createPlayer(
        constrainedBuffers,
        slot,
        serverDataSourceMode(currentVideo, playbackSpeed > 1.05f));
  }

  private ExoPlayer createPlayer(
      boolean constrainedBuffers, int slot, int serverDataSourceMode) {
    boolean serverPlayback = currentVideoFromServer;
    boolean acceleratedDecode = playbackSpeed > 1.05f;
    boolean timeGatedAcceleratedServer = constrainedBuffers
        && acceleratedDecode
        && serverPlayback
        && serverDataSourceMode == PLAYER_SERVER_SOURCE_RETAINED_HTTP;
    int minBufferMs = constrainedBuffers ? PLAYER_CONSTRAINED_MIN_BUFFER_MS : PLAYER_MIN_BUFFER_MS;
    int maxBufferMs = constrainedBuffers ? PLAYER_CONSTRAINED_MAX_BUFFER_MS : PLAYER_MAX_BUFFER_MS;
    if (timeGatedAcceleratedServer) {
      minBufferMs = Math.max(minBufferMs, PLAYER_ACCELERATED_SERVER_START_BUFFER_MS);
    }
    final int resolvedMinBufferMs = minBufferMs;
    int backBufferMs = constrainedBuffers || (acceleratedDecode && serverPlayback)
        ? PLAYER_CONSTRAINED_BACK_BUFFER_MS
        : PLAYER_BACK_BUFFER_MS;
    AppLog.i(TAG, () -> "Creating player: constrainedBuffers=" + constrainedBuffers
        + ", minBufferMs=" + resolvedMinBufferMs
        + ", maxBufferMs=" + maxBufferMs
        + ", backBufferMs=" + backBufferMs);
    DefaultLoadControl loadControl;
    if (isContinuousLoop()) {
      loadControl = activeLoopBuffer == null
          ? LoopStartBuffer.newLoadControl(estimatedBitrateBps(currentVideo), smoothLoopEndMs - smoothLoopStartMs, playbackSpeed)
          : activeLoopBuffer.buffers();
    } else if (timeGatedAcceleratedServer) {
      loadControl = new TimeGatedLoadControl(
          resolvedMinBufferMs,
          maxBufferMs,
          PLAYER_ACCELERATED_SERVER_START_BUFFER_MS,
          PLAYER_ACCELERATED_SERVER_START_BUFFER_MS,
          PLAYER_SERVER_TARGET_BUFFER_BYTES,
          backBufferMs);
    } else {
      DefaultLoadControl.Builder loadControlBuilder = new DefaultLoadControl.Builder()
          .setBufferDurationsMs(
              minBufferMs,
              maxBufferMs,
              PLAYER_BUFFER_FOR_PLAYBACK_MS,
              PLAYER_BUFFER_FOR_REBUFFER_MS)
          .setBackBuffer(backBufferMs,
              !constrainedBuffers && !(acceleratedDecode && serverPlayback))
          .setPrioritizeTimeOverSizeThresholds(!constrainedBuffers && !(acceleratedDecode && serverPlayback));
      if (constrainedBuffers) {
        loadControlBuilder.setTargetBufferBytes(PLAYER_CONSTRAINED_TARGET_BUFFER_BYTES);
      } else if (acceleratedDecode && serverPlayback) {
        loadControlBuilder.setTargetBufferBytes(PLAYER_SERVER_TARGET_BUFFER_BYTES);
      }
      loadControl = loadControlBuilder.build();
    }
    ExoPlayer.Builder builder = new ExoPlayer.Builder(this,
        new HevcPlaybackRenderersFactory(this, playbackSurfaces[slot / 2], acceleratedDecode))
        .setLoadControl(loadControl)
        .setPriority(C.PRIORITY_PLAYBACK)
        .setPriorityTaskManager(playbackPriorityTaskManager)
        .setSeekParameters(SeekParameters.CLOSEST_SYNC)
        .setMediaSourceFactory(new DefaultMediaSourceFactory(this)
            .setDataSourceFactory(createDataSourceFactory(serverDataSourceMode)));
    if (activeLoopBuffer != null) activeLoopBuffer.configure(builder);
    return builder.build();
  }


  private DataSource.Factory createDataSourceFactory(int serverDataSourceMode) {
    AppLog.d(TAG, "Creating data source factory");
    DefaultHttpDataSource.Factory httpDataSourceFactory = new DefaultHttpDataSource.Factory()
        .setUserAgent("AirVrPlayer/1.0")
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(8000)
        .setReadTimeoutMs(30000);
    String apiKey = getServerApiKey();
    if (apiKey.length() > 0) {
      httpDataSourceFactory.setDefaultRequestProperties(Collections.singletonMap("X-API-Key", apiKey));
    }
    if (serverDataSourceMode == PLAYER_SERVER_SOURCE_SHARED_PREFETCH) {
      return new SharedMemoryPrefetchDataSource.Factory(
          httpDataSourceFactory, PLAYER_SERVER_PREFETCH_BUFFER_BYTES);
    }
    if (serverDataSourceMode == PLAYER_SERVER_SOURCE_RETAINED_HTTP) {
      return new DefaultDataSource.Factory(
          this, new RetainedHttpDataSource.Factory(httpDataSourceFactory));
    }
    return new DefaultDataSource.Factory(this, httpDataSourceFactory);
  }

  private void playLocalVideo(RecentVideo video) {
    if (comparison != null) comparison.end();
    AppLog.i(TAG, () -> "Local playback requested: " + video.title);
    saveCurrentVideoProgress();
    currentVideo = null;
    currentVideoFromServer = false;
    currentServerVideo = null;
    playVideo(video);
  }

  private void playVideo(RecentVideo video) {
    // The old loop is being replaced, not resumed. Restoring its ordinary
    // source before opening the next item would cause an extra decoder startup.
    stopSmoothLoop(false);
    playbackSpeed = loadPlaybackSpeed(video);
    AppLog.i(TAG, () -> "Starting playback: title=" + video.title
        + ", uri=" + video.uri
        + ", startPositionMs=" + video.lastPositionMs
        + ", durationMs=" + video.durationMs
        + ", size=" + video.size
        + ", playbackSpeed=" + formatPlaybackSpeed(playbackSpeed)
        + ", projection=" + projectionModeName(video.projectionMode)
        + ", fromServer=" + currentVideoFromServer);
    currentVideo = video;
    resetWatchTimeTracking();
    projectionMode = sanitizeProjectionMode(video.projectionMode);
    updateProjectionModeControl();
    updatePlaybackSpeedControl();
    playbackMessage = "";
    resetPresentedFrameCadence();
    resetLoop();
    binding.currentVideoTitle.setText(video.title);
    lastVideoFrameTimeUs = C.TIME_UNSET;
    lastVideoOutputFormat = null;
    boolean startedContinuousLoop = false;
    if (currentVideoFromServer && currentServerVideo != null) {
      loopStartMs = currentServerVideo.loopStartMs;
      loopEndMs = currentServerVideo.loopEndMs;
      startedContinuousLoop =
          startContinuousLoop(video.lastPositionMs, true, video.durationMs);
    }
    if (!startedContinuousLoop) {
      preparePlayerForVideoPlayback(video);
      player.setMediaItem(MediaItem.fromUri(video.uri), Math.max(0L, video.lastPositionMs));
      player.prepare();
      player.setPlaybackSpeed(playbackSpeed);
      player.play();
      if (currentVideoFromServer && currentServerVideo != null) {
        loopStartMs = currentServerVideo.loopStartMs;
        loopEndMs = currentServerVideo.loopEndMs;
        onLoopPointsChanged();
      }
    }
    headTracker.startViewingSession();
    updatePlaybackUi();
    if (!currentVideoFromServer) {
      renderRecentVideos();
    }
    scheduleProgressUpdates();
    scheduleLoopUpdates();
  }

  private void playServerVideo(ServerVideo serverVideo) {
    if (comparison != null && comparison.picking()) {
      comparison.add(serverVideo);
      closeServerDialog();
      return;
    }
    if (comparison != null) comparison.end();
    AppLog.i(TAG, () -> "Server playback requested: id=" + serverVideo.id
        + ", title=" + serverVideo.displayTitle()
        + ", uri=" + serverVideo.uri
        + ", lastPositionMs=" + serverVideo.lastPositionMs
        + ", windowsRemote=" + windowsRemoteEnabled);
    if (windowsRemoteEnabled) {
      currentServerVideo = incognitoMode ? serverVideo.copy() : serverVideo;
      if (!incognitoMode) {
        upsertServerPlayedVideo(serverVideo);
      }
      closeServerDialog();
      renderServerDialogRows();
      sendWindowsRemoteCommand(commandJson("playServerId", "id", serverVideo.id));
      return;
    }
    saveCurrentVideoProgress();
    currentVideo = null;
    currentVideoFromServer = true;
    currentServerVideo = incognitoMode ? serverVideo.copy() : serverVideo;
    if (!incognitoMode) {
      upsertServerPlayedVideo(serverVideo);
      queueServerHistorySync(serverVideo, true);
    }
    lastServerHistorySyncElapsedMs = SystemClock.elapsedRealtime();
    RecentVideo video = new RecentVideo(
        serverVideo.uri,
        serverVideo.displayTitle(),
        serverVideo.size,
        serverVideo.lastPositionMs,
        serverVideo.watchedTimeMs,
        serverVideo.durationMs,
        serverVideo.projectionMode);
    playVideo(video);
    closeServerDialog();
    renderServerDialogRows();
  }

  private boolean comparingVideos() {
    return comparison != null && comparison.active();
  }

  private void selectComparisonVideo(ServerVideo source, ExoPlayer target, int slot) {
    // Both decoders stay attached and running. A toggle only selects the warm texture group.
    updateWatchTimeTracking();
    clearLoopBoundaryMessage();
    player.removeListener(activePlayerListener);
    player = target;
    activeVideoSurfaceIndex = slot;
    playerUsesConstrainedBuffers = true;
    playerUsesServerDataSource = true;
    playerServerDataSourceMode = PLAYER_SERVER_SOURCE_DEFAULT;
    currentServerVideo = source.copy();
    currentVideoFromServer = true;
    currentVideo = new RecentVideo(source.uri, source.displayTitle(), source.size,
        playbackPositionMs(), source.watchedTimeMs, source.durationMs, projectionMode);
    playbackMessage = "";
    configurePlayer();
    if (presentation != null) presentation.setActiveVideoSurfaceIndex(slot);
    resetWatchTimeTracking();
  }

  private void preparePlayerForVideoPlayback(RecentVideo video) {
    stopSmoothLoop(false);
    releaseThumbnailMemoryForPlayback();
    boolean constrainedBuffers = shouldConstrainPlayerBuffers(video);
    boolean acceleratedDecode = playbackSpeed > 1.05f;
    int serverDataSourceMode = serverDataSourceMode(video, acceleratedDecode);
    String serverApiKey = getServerApiKey();
    if (player != null
        && playerUsesConstrainedBuffers == constrainedBuffers
        && playerUsesServerDataSource == currentVideoFromServer
        && playerUsesAcceleratedDecode == acceleratedDecode
        && playerServerDataSourceMode == serverDataSourceMode
        && playerServerApiKey.equals(serverApiKey)) {
      AppLog.d(TAG, () -> "Keeping current player buffer profile: constrained=" + playerUsesConstrainedBuffers);
      attachSlotSurface(player, activeVideoSurfaceIndex);
      return;
    }
    ExoPlayer oldPlayer = player;
    if (oldPlayer != null) {
      AppLog.i(TAG, () -> "Recreating player for buffer profile: constrained=" + constrainedBuffers);
      oldPlayer.removeListener(activePlayerListener);
      clearSlotSurface(oldPlayer, activeVideoSurfaceIndex);
      oldPlayer.release();
    }
    player = createPlayer(constrainedBuffers, activeVideoSurfaceIndex, serverDataSourceMode);
    playerUsesConstrainedBuffers = constrainedBuffers;
    playerUsesServerDataSource = currentVideoFromServer;
    playerUsesAcceleratedDecode = acceleratedDecode;
    playerServerDataSourceMode = serverDataSourceMode;
    playerServerApiKey = serverApiKey;
    attachSlotSurface(player, activeVideoSurfaceIndex);
    applyAudioMuted();
    configurePlayer();
  }

  private boolean shouldConstrainPlayerBuffers(RecentVideo video) {
    long bitrateBps = estimatedBitrateBps(video);
    boolean constrained = bitrateBps >= CONSTRAINED_BUFFER_MIN_BITRATE_BPS;
    String title = video == null ? "" : video.title;
    AppLog.d(TAG, () -> "Estimated bitrate: title=" + title
        + ", bitrateBps=" + bitrateBps
        + ", constrainedBuffers=" + constrained);
    return constrained;
  }

  private int serverDataSourceMode(RecentVideo video, boolean acceleratedDecode) {
    if (!currentVideoFromServer || !acceleratedDecode) {
      return PLAYER_SERVER_SOURCE_DEFAULT;
    }
    long bitrateBps = estimatedBitrateBps(video);
    if (bitrateBps >= PLAYER_SERVER_PREFETCH_MIN_BITRATE_BPS) {
      return PLAYER_SERVER_SOURCE_SHARED_PREFETCH;
    }
    return bitrateBps >= CONSTRAINED_BUFFER_MIN_BITRATE_BPS
        ? PLAYER_SERVER_SOURCE_RETAINED_HTTP
        : PLAYER_SERVER_SOURCE_DEFAULT;
  }

  private static long estimatedBitrateBps(RecentVideo video) {
    if (video == null || video.size <= 0L || video.durationMs <= 0L) {
      return 0L;
    }
    return video.size * 8_000L / video.durationMs;
  }

  private void releaseThumbnailMemoryForPlayback() {
    thumbnailLoadGeneration++;
    thumbnailsInFlight.clear();
    synchronized (thumbnailCache) {
      thumbnailCache.evictAll();
    }
    AppLog.d(TAG, () -> "Released thumbnail memory for playback: generation=" + thumbnailLoadGeneration);
  }

  private void closeServerDialog() {
    if (serverDialog != null && serverDialog.isShowing()) {
      AppLog.d(TAG, "Closing server dialog");
      serverDialog.dismiss();
    }
  }

  private void loadServerVideos(MaterialButton refreshButton, boolean manualRefresh) {
    serverRefreshPollToken++;
    AppLog.i(TAG, () -> "Server video load requested: manualRefresh=" + manualRefresh
        + ", token=" + serverRefreshPollToken);
    loadServerVideos(refreshButton, manualRefresh, 0, serverRefreshPollToken);
  }

  private void loadServerVideos(MaterialButton refreshButton, boolean manualRefresh, int pollAttempt, int pollToken) {
    String rawServerUrl = binding.serverUrlEditText == null ? "" : String.valueOf(binding.serverUrlEditText.getText());
    String serverUrl = normalizeServerUrl(rawServerUrl);
    if (serverUrl.length() == 0) {
      AppLog.w(TAG, "Server video load skipped: missing server URL");
      setServerDialogStatus("Set a server URL in Settings");
      return;
    }
    AppLog.i(TAG, () -> "Loading server videos: url=" + serverUrl
        + ", manualRefresh=" + manualRefresh
        + ", pollAttempt=" + pollAttempt
        + ", token=" + pollToken);
    settingsPreferences.edit().putString(PREF_SERVER_URL, serverUrl).apply();
    binding.serverUrlEditText.setText(serverUrl);
    if (refreshButton != null && pollAttempt == 0) {
      refreshButton.setEnabled(false);
    }
    if (pollAttempt == 0) {
      setServerDialogStatus(manualRefresh ? "Refreshing server videos..." : "Loading server videos...");
    }

    new Thread(() -> {
      try {
        ServerVideoLoadResult result = fetchServerVideosWithFallback(serverUrl, manualRefresh, pollAttempt);
        List<ServerVideo> videos = result.videos;
        String loadedServerUrl = result.serverUrl;
        uiHandler.post(() -> {
          if (pollToken != serverRefreshPollToken) {
            AppLog.d(TAG, () -> "Ignoring stale server video load result: token=" + pollToken
                + ", activeToken=" + serverRefreshPollToken);
            return;
          }
          // A refresh must preserve the user's browsing position even when it finishes.
          // Only the initial library load should apply the saved jump-to-last preference.
          boolean initialDialogLoad = !manualRefresh && pollAttempt == 0 && !serverVideosLoadedThisSession;
          ServerListScrollAnchor scrollAnchor = captureServerListScrollAnchor();
          if (!loadedServerUrl.equals(serverUrl)) {
            settingsPreferences.edit().putString(PREF_SERVER_URL, loadedServerUrl).apply();
            binding.serverUrlEditText.setText(loadedServerUrl);
          }
          serverVideos.clear();
          serverVideos.addAll(videos);
          serverPlayedVideos.clear();
          serverPlayedVideos.addAll(result.playedVideos);
          serverVideosLoadedThisSession = true;
          serverLoadedUrlThisSession = loadedServerUrl;
          AppLog.i(TAG, () -> "Server videos loaded: count=" + videos.size()
              + ", url=" + loadedServerUrl
              + ", refreshing=" + result.refreshing
              + ", cacheAgeSeconds=" + result.cacheAgeSeconds
              + ", pollAttempt=" + pollAttempt);
          setServerDialogStatus(videos.size() + " server videos" + (result.refreshing ? " (updating)" : ""));
          if (refreshButton != null) {
            refreshButton.setEnabled(true);
          }
          renderServerDialogRows();
          if (initialDialogLoad) {
            positionServerListOnOpen();
          } else {
            restoreServerListScrollAnchor(scrollAnchor);
          }
          if (result.refreshing && pollAttempt < SERVER_REFRESH_POLL_MAX_ATTEMPTS) {
            scheduleServerRefreshPoll(refreshButton, pollToken, pollAttempt + 1);
          }
        });
      } catch (IOException | JSONException e) {
        AppLog.w(TAG, "Server video load failed: url=" + serverUrl
            + ", manualRefresh=" + manualRefresh
            + ", pollAttempt=" + pollAttempt, e);
        uiHandler.post(() -> {
          if (pollToken != serverRefreshPollToken) {
            AppLog.d(TAG, () -> "Ignoring stale server video load failure: token=" + pollToken
                + ", activeToken=" + serverRefreshPollToken);
            return;
          }
          if (pollAttempt == 0) {
            setServerDialogStatus("Server load failed: " + e.getMessage());
          }
          if (refreshButton != null) {
            refreshButton.setEnabled(true);
          }
          if (pollAttempt == 0) {
            renderServerDialogRows();
          }
        });
      }
    }, "server-video-loader").start();
  }

  private void scheduleServerRefreshPoll(MaterialButton refreshButton, int pollToken, int pollAttempt) {
    AppLog.d(TAG, () -> "Scheduling server refresh poll: token=" + pollToken
        + ", pollAttempt=" + pollAttempt
        + ", delayMs=" + SERVER_REFRESH_POLL_DELAY_MS);
    uiHandler.postDelayed(() -> {
      if (pollToken != serverRefreshPollToken || serverDialog == null || !serverDialog.isShowing()) {
        AppLog.d(TAG, () -> "Skipping server refresh poll: token=" + pollToken
            + ", activeToken=" + serverRefreshPollToken
            + ", dialogOpen=" + (serverDialog != null && serverDialog.isShowing()));
        return;
      }
      loadServerVideos(refreshButton, false, pollAttempt, pollToken);
    }, SERVER_REFRESH_POLL_DELAY_MS);
  }

  private ServerVideoLoadResult fetchServerVideosWithFallback(String serverUrl, boolean manualRefresh, int pollAttempt) throws IOException, JSONException {
    try {
        ServerVideoLoadResult result = fetchServerVideos(serverUrl, manualRefresh, pollAttempt);
      return new ServerVideoLoadResult(serverUrl, result.videos, result.playedVideos, result.refreshing, result.cacheAgeSeconds);
    } catch (IOException firstError) {
      String fallbackUrl = localHttpFallbackUrl(serverUrl);
      if (fallbackUrl.length() == 0 || fallbackUrl.equals(serverUrl)) {
        throw firstError;
      }
      AppLog.w(TAG, "Primary server video fetch failed; trying HTTP fallback: primary=" + serverUrl
          + ", fallback=" + fallbackUrl, firstError);
      try {
        ServerVideoLoadResult result = fetchServerVideos(fallbackUrl, manualRefresh, pollAttempt);
        AppLog.i(TAG, () -> "HTTP fallback server fetch succeeded: fallback=" + fallbackUrl);
        return new ServerVideoLoadResult(fallbackUrl, result.videos, result.playedVideos, result.refreshing, result.cacheAgeSeconds);
      } catch (IOException | JSONException fallbackError) {
        firstError.addSuppressed(fallbackError);
        throw firstError;
      }
    }
  }

  private ServerVideoLoadResult fetchServerVideos(String serverUrl, boolean manualRefresh, int pollAttempt) throws IOException, JSONException {
    String refreshQuery = "/videos?refresh=background";
    if (manualRefresh && pollAttempt == 0) {
      refreshQuery += "&force=1&wait_ms=" + SERVER_REFRESH_WAIT_MS;
    }
    URL url = new URL(serverUrl + refreshQuery);
    long startedMs = SystemClock.elapsedRealtime();
    AppLog.d(TAG, () -> "Fetching server videos: " + url);
    HttpURLConnection connection = (HttpURLConnection) url.openConnection();
    connection.setConnectTimeout(8000);
    connection.setReadTimeout(15000);
    setServerApiKeyHeader(connection);
    int statusCode = connection.getResponseCode();
    InputStream stream = statusCode >= 200 && statusCode < 300
        ? connection.getInputStream()
        : connection.getErrorStream();
    String body = readFully(stream);
    connection.disconnect();
    long elapsedMs = SystemClock.elapsedRealtime() - startedMs;
    AppLog.d(TAG, () -> "Server videos response: status=" + statusCode
        + ", bytes=" + body.length()
        + ", elapsedMs=" + elapsedMs
        + ", url=" + url);
    if (statusCode < 200 || statusCode >= 300) {
      throw new IOException("HTTP " + statusCode + (body.length() > 0 ? ": " + body : ""));
    }

    JSONObject root = new JSONObject(body);
    JSONArray items = root.optJSONArray("videos");
    List<ServerVideo> videos = new ArrayList<>();
    if (items == null) {
      AppLog.w(TAG, "Server video response did not include a videos array");
      return new ServerVideoLoadResult(serverUrl, videos, new ArrayList<>(), root.optBoolean("refreshing", false), root.optLong("cache_age_seconds", -1L));
    }
    for (int i = 0; i < items.length(); i++) {
      JSONObject item = items.optJSONObject(i);
      if (item == null) {
        continue;
      }
      ServerVideo video = parseServerVideo(item);
      if (video != null) {
        videos.add(video);
      }
    }
    List<ServerVideo> playedVideos = new ArrayList<>();
    JSONArray historyItems = root.optJSONArray("history");
    if (historyItems != null) {
      for (int i = 0; i < historyItems.length(); i++) {
        ServerVideo video = parseServerVideo(historyItems.optJSONObject(i));
        if (video != null) {
          playedVideos.add(video);
        }
      }
    }
    for (ServerVideo playedVideo : playedVideos) {
      ServerVideo video = findServerVideo(videos, playedVideo.id);
      if (video != null) {
        video.lastPositionMs = playedVideo.lastPositionMs;
        video.watchedTimeMs = playedVideo.watchedTimeMs;
        video.projectionMode = playedVideo.projectionMode;
        video.loopStartMs = playedVideo.loopStartMs;
        video.loopEndMs = playedVideo.loopEndMs;
      }
    }
    return new ServerVideoLoadResult(serverUrl, videos, playedVideos, root.optBoolean("refreshing", false), root.optLong("cache_age_seconds", -1L));
  }

  private ServerVideo parseServerVideo(JSONObject item) {
    if (item == null) {
      return null;
    }
    String title = item.optString("title", "Server video");
    String streamUrl = item.optString("stream_url", "");
    if (streamUrl.length() == 0) {
      AppLog.w(TAG, () -> "Skipping server video without stream URL: title=" + title);
      return null;
    }
    return new ServerVideo(
        item.optString("id", streamUrl),
        title,
        item.optString("file_name", title),
        item.optString("subfolder", ""),
        Uri.parse(streamUrl),
        item.optString("thumbnail_url", ""),
        item.optLong("size", 0L),
        item.optLong("duration_ms", 0L),
        parseModifiedMillis(item.optString("modified", "")),
        item.optString("file_date", ""),
        item.optBoolean("flagged_for_deletion", false),
        item.optLong("position_ms", 0L),
        item.optLong("watched_ms", 0L),
        item.optInt("projection_mode", ProjectionModeGuesser.guess(joinParts(java.util.Arrays.asList(
            item.optString("file_name", title),
            item.optString("subfolder", ""),
            title)))),
        optionalJsonLong(item, "loop_start_ms"),
        optionalJsonLong(item, "loop_end_ms")
    );
  }

  private static long optionalJsonLong(JSONObject item, String key) {
    return !item.has(key) || item.isNull(key) ? C.TIME_UNSET : Math.max(0L, item.optLong(key, 0L));
  }

  private void seekRelative(long deltaMs) {
    if (windowsRemoteEnabled) {
      sendWindowsRemoteCommand(commandJson("seekRelative", deltaMs / 1000.0));
      return;
    }
    if (currentVideo == null) {
      AppLog.d(TAG, () -> "Relative seek ignored: no current video, deltaMs=" + deltaMs);
      return;
    }
    long duration = getKnownDuration();
    long target = Math.max(0L, playbackPositionMs() + deltaMs);
    if (duration > 0) {
      target = Math.min(duration, target);
    }
    final long targetMs = target;
    AppLog.i(TAG, () -> "Relative seek: deltaMs=" + deltaMs
        + ", targetMs=" + targetMs
        + ", durationMs=" + duration
        + ", current=" + currentVideoTitleForLog());
    seekToFast(target);
    updatePlaybackProgress();
    scheduleProgressUpdates();
  }

  private void seekToFast(long positionMs) {
    if (windowsRemoteEnabled) {
      sendWindowsRemoteCommand(commandJson("seekAbsolute", positionMs / 1000.0));
      return;
    }
    if (player == null) {
      AppLog.w(TAG, () -> "Seek ignored: player is null, positionMs=" + positionMs);
      return;
    }
    AppLog.d(TAG, () -> "Seeking player: positionMs=" + positionMs
        + ", loopReady=" + isLoopReady()
        + ", current=" + currentVideoTitleForLog());
    updateWatchTimeTracking();
    player.setSeekParameters(comparingVideos() ? SeekParameters.EXACT : SeekParameters.CLOSEST_SYNC);
    if (comparingVideos()) comparison.seekTo(positionMs); else seekPlaybackTo(positionMs);
    resetWatchTimeTrackingAnchor();
    if (isLoopActive()) {
      clearLoopBoundaryMessage();
      scheduleLoopBoundaryMessage();
    }
  }

  private void seekToLoopStart() {
    performLoopRestart();
  }

  private void performLoopRestart() {
    if (changingLoopSource || smoothLoopSource != null) return;
    if (!isLoopActive() || player == null || loopRestartPending) {
      AppLog.d(TAG, () -> "Loop restart skipped: loopActive=" + isLoopActive()
          + ", playerPresent=" + (player != null)
          + ", pending=" + loopRestartPending);
      return;
    }
    AppLog.d(TAG, () -> "Loop restart: startMs=" + loopStartMs
        + ", endMs=" + loopEndMs
        + ", current=" + currentVideoTitleForLog());
    updateWatchTimeTracking();
    loopRestartPending = true;
    clearLoopBoundaryMessage();
    // A nearby keyframe before A would immediately trigger another restart, even while paused.
    player.setSeekParameters(SeekParameters.EXACT);
    if (comparingVideos()) comparison.seekTo(loopStartMs); else seekPlaybackTo(loopStartMs);
    resetWatchTimeTrackingAnchor();
    final int generation = loopBoundaryGeneration;
    uiHandler.post(() -> {
      if (generation != loopBoundaryGeneration) {
        loopRestartPending = false;
        return;
      }
      loopRestartPending = false;
      if (!isLoopActive() || player == null) {
        return;
      }
      scheduleLoopBoundaryMessage();
      updatePlaybackProgress();
      scheduleProgressUpdates();
      scheduleLoopUpdates();
    });
  }

  private void scheduleLoopBoundaryMessage() {
    if (changingLoopSource) return;
    ensureSmoothLoop();
    if (smoothLoopSource != null) return;
    if (comparingVideos() && comparison.preparing()) return;
    if (loopRestartPending || !isLoopActive() || player == null || player.getCurrentMediaItem() == null) {
      AppLog.v(TAG, () -> "Loop boundary message not scheduled: pending=" + loopRestartPending
          + ", loopActive=" + isLoopActive()
          + ", playerPresent=" + (player != null)
          + ", hasMediaItem=" + (player != null && player.getCurrentMediaItem() != null));
      return;
    }
    clearLoopBoundaryMessage();
    long positionMs = Math.max(0L, playbackPositionMs());
    if (positionMs < loopStartMs || positionMs >= loopEndMs) {
      AppLog.d(TAG, () -> "Loop boundary already passed; posting restart: positionMs=" + positionMs
          + ", endMs=" + loopEndMs);
      final int generation = loopBoundaryGeneration;
      uiHandler.post(() -> {
        if (generation == loopBoundaryGeneration) performLoopRestart();
      });
      return;
    }
    final int generation = ++loopBoundaryGeneration;
    AppLog.d(TAG, () -> "Scheduling loop boundary message: generation=" + generation
        + ", positionMs=" + positionMs
        + ", endMs=" + loopEndMs);
    loopBoundaryMessage = player.createMessage((messageType, payload) -> {
      if (!(payload instanceof Integer) || ((Integer) payload) != loopBoundaryGeneration) {
        return;
      }
      loopBoundaryMessage = null;
      performLoopRestart();
    })
        .setLooper(Looper.getMainLooper())
        .setPosition(player.getCurrentMediaItemIndex(), loopEndMs)
        .setPayload(generation)
        .setDeleteAfterDelivery(true)
        .send();
  }

  private void clearLoopBoundaryMessage() {
    loopBoundaryGeneration++;
    if (loopBoundaryMessage != null) {
      AppLog.d(TAG, () -> "Clearing loop boundary message: generation=" + loopBoundaryGeneration);
      loopBoundaryMessage.cancel();
      loopBoundaryMessage = null;
    }
  }

  private long playbackPositionMs() {
    if (player == null) return 0L;
    long position = Math.max(0L, player.getCurrentPosition());
    if (continuationSource != null && heldAtB != null) {
      // The boundary callback arrives on the UI looper. Never report a
      // wrapped position while the original player is taking over.
      return smoothLoopEndMs + Math.min(0L, position - heldExitMs);
    }
    if (continuationSource != null) return continuationSource.mediaPositionMs(position);
    return smoothLoopSource == null ? position
        : smoothLoopStartMs + position % (smoothLoopEndMs - smoothLoopStartMs);
  }

  private void seekPlaybackTo(long absolutePositionMs) {
    long positionMs = absolutePositionMs;
    interruptOpening();
    if (continuationSource != null) {
      // An explicit seek may address any part of the original file, including
      // before A. Restore the ordinary timeline directly at the requested time.
      boolean playing = player.getPlayWhenReady();
      Uri uri = smoothLoopUri;
      stopSmoothLoop(false);
      restoreOrdinaryPlayback(uri, absolutePositionMs, playing);
      return;
    }
    if (smoothLoopSource != null) {
      positionMs = absolutePositionMs < smoothLoopStartMs || absolutePositionMs >= smoothLoopEndMs
          ? 0L : absolutePositionMs - smoothLoopStartMs;
      // Keep codec timestamps monotonic for backward seeks within this range.
      long length = smoothLoopEndMs - smoothLoopStartMs;
      long current = Math.max(0L, player.getCurrentPosition());
      positionMs += current / length * length;
      if (positionMs < current) positionMs += length;
      lastLoopProgressMs = SystemClock.elapsedRealtime();
    }
    player.seekTo(positionMs);
  }

  private void fallBackToExactLoop() {
    stopSmoothLoop(true);
    smoothLoopStatus = "Smooth loop unavailable";
    scheduleLoopBoundaryMessage();
    scheduleLoopUpdates();
    updatePlaybackUi();
  }

  private void ensureSmoothLoop() {
    if (!activityStarted || changingLoopSource || !isLoopActive() || isContinuousLoop()
        || !smoothLoopStatus.isEmpty() || player == null
        || player.getPlaybackState() != Player.STATE_READY) return;
    startContinuousLoop(playbackPositionMs(), player.getPlayWhenReady(), getKnownDuration());
  }

  private void reserveLoopMarker() {
    if (player == null || !player.isPlaying() || isContinuousLoop() || loopPaused
        || !supportsContinuousLoop()) return;
    discardLoopMarker();
    loopMarker = GpuLoopCache.createMarker(this, activeVideoSurfaceIndex, player.getVideoFormat(), playbackSpeed);
    if (loopMarker != null) presentation.setLoopMarker(loopMarker);
  }

  private void interruptOpening() {
    if (loopMarker == null || loopMarker.loopingRecording()) return;
    // Keep pictures already captured at A when the user seeks to choose B.
    // Once replay has started, pause and seek always control the live player.
    if (!loopMarker.replay && markerStartMs == loopStartMs && loopMarker.frameCount >= 2)
      loopMarker.sealMarker();
    else discardLoopMarker();
  }

  private void discardLoopMarker() {
    if (loopMarker != null) {
      loopMarker.cancelMarker();
      if (presentation != null) presentation.setLoopMarker(null);
    }
    loopMarker = null;
    markerStartMs = C.TIME_UNSET;
  }

  private void releaseOpeningPlayer() {
    if (openingPlayer == null) return;
    ExoPlayer previous = openingPlayer;
    openingPlayer = null;
    openingSource = null;
    previous.release();
    openingSurfaces.setContinuousLoop(null);
    openingSurfaces.setScheduledMode(false);
    openingSurfaces.setFrameLatchWakeup(null);
    if (openingSurfaces == playbackSurfaces[openingSlot / 2])
      videoSurfaceAttachedSurfaces[openingSlot] = null;
    openingSurfaces = null;
  }

  private void discardLoopOpening() {
    releaseOpeningPlayer();
    if (pendingLoopBuffer != null) pendingLoopBuffer.close();
    pendingLoopBuffer = null;
    discardLoopMarker();
  }

  private void bufferLoopOpening() {
    if (player == null || currentVideo == null || loopStartMs < 0 || isLoopReady()
        || loopPaused || !activityStarted || !supportsContinuousLoop()
        || (loopMarker == null && GpuLoopCache.passiveMemoryBudget(this) < 128L * 1024 * 1024)) return;
    int mode = currentVideoFromServer ? PLAYER_SERVER_SOURCE_RETAINED_HTTP : PLAYER_SERVER_SOURCE_DEFAULT;
    try {
      pendingLoopBuffer = new LoopStartBuffer(this,
          new androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(createDataSourceFactory(mode)),
          currentVideo.uri, loopStartMs, playbackSpeed > 1.05f);
      LoopStartBuffer pending = pendingLoopBuffer;
      uiHandler.postDelayed(() -> warmLoopOpening(pending), 370L);
    } catch (RuntimeException error) {
      AppLog.w(TAG, "Could not retain samples at A", error);
    }
  }

  private void warmLoopOpening(LoopStartBuffer pending) {
    if (openingPlayer != null || pendingLoopBuffer != pending || !supportsContinuousLoop() || player == null
        || !pending.matches(currentVideo.uri, loopStartMs) || isLoopReady() || loopPaused
        || !player.isPlaying() || playbackPositionMs() - loopStartMs < 250L) return;
    Format format = player.getVideoFormat();
    if (format == null || format.cryptoType != C.CRYPTO_TYPE_NONE) return;
    // With A already recorded, keep the current decoder available at B.
    // Even a small picture can require several seconds of seek preroll.
    boolean deferVideo = (long) format.width * format.height >= 24_000_000L
        || (loopMarker != null && playbackSpeed <= 1.05f
            && ("video/hevc".equals(format.sampleMimeType) || "video/avc".equals(format.sampleMimeType)));
    openingSlot = deferVideo ? activeVideoSurfaceIndex : (activeVideoSurfaceIndex == 0 ? 2 : 0);
    if (videoSurfaces[openingSlot] == null || videoSurfaces[openingSlot + 1] == null) return;
    // Warm up the audio and sample queues only. The video format
    // stays behind the gate until the outgoing decoder returns its resources.
    if ((deferVideo && (loopMarker == null || loopMarker.frameCount < 2))
        || (!deferVideo && GpuLoopCache.passiveMemoryBudget(this) < 192L * 1024 * 1024)) return;
    try {
      openingAccelerated = playbackSpeed > 1.05f;
      boolean seekLiveIdr = deferVideo && "video/hevc".equals(format.sampleMimeType)
          && (openingAccelerated || Math.max(format.averageBitrate, format.peakBitrate) > 160_000_000);
      openingSource = ProgressiveLoopSource.opening(
          pending.source(), loopStartMs, deferVideo, useReferencePrefix(), seekLiveIdr);
      // With the video track gated we can reuse the active surfaces.
      // Keep scheduler state private until the outgoing codec has stopped.
      openingSurfaces = deferVideo ? new HevcPlaybackRenderersFactory.Surfaces()
          : playbackSurfaces[openingSlot / 2];
      if (deferVideo) {
        openingSurfaces.set(0, videoSurfaces[openingSlot]);
        openingSurfaces.set(1, videoSurfaces[openingSlot + 1]);
      }
      openingSurfaces.setContinuousLoop(openingSource);
      ExoPlayer.Builder builder = new ExoPlayer.Builder(this,
          new HevcPlaybackRenderersFactory(this, openingSurfaces, openingAccelerated))
          .setLoadControl(pending.buffers()).setSeekParameters(SeekParameters.EXACT);
      pending.configure(builder);
      openingPlayer = builder.build();
      ExoPlayer warming = openingPlayer;
      selectLoopTracks(warming);
      warming.addListener(new Player.Listener() {
        @Override public void onPlayerError(PlaybackException error) {
          if (openingPlayer != warming) return;
          AppLog.w(TAG, "Opening decoder unavailable", error);
          uiHandler.post(() -> {
            if (openingPlayer == warming) {
              releaseOpeningPlayer();
              pending.close();
              if (pendingLoopBuffer == pending) pendingLoopBuffer = null;
            }
          });
        }
      });
      if (deferVideo) warming.setVideoSurface(videoSurfaces[openingSlot]);
      else attachSlotSurface(warming, openingSlot);
      warming.setVolume(0);
      warming.setMediaSource(openingSource, 0L);
      warming.setPlaybackSpeed(playbackSpeed);
      warming.prepare();
      AppLog.i(TAG, "Priming AB opening");
    } catch (RuntimeException error) {
      AppLog.w(TAG, "Opening decoder unavailable", error);
      discardLoopOpening();
      if (openingSurfaces != null) {
        openingSurfaces.setContinuousLoop(null);
        openingSurfaces = null;
      }
    }
  }

  // The VR renderer has no subtitle output. Keep sparse subtitle cues
  // out of the continuous source, whose tracks must advance at A and B.
  private static void selectLoopTracks(ExoPlayer looping) {
    looping.setTrackSelectionParameters(looping.getTrackSelectionParameters().buildUpon()
        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build());
  }

  private void installLoopCache(ProgressiveLoopSource source, int loopSlot,
      HevcPlaybackRenderersFactory.Surfaces surfaces, long start, long end) {
    final VrPlayerPresentation loopPresentation = presentation;
    final long lengthMs = end - start;
    surfaces.setContinuousCacheFactory(format -> {
      GpuLoopCache cache =
          lengthMs <= 1000 || (lengthMs <= 4000 && "video/avc".equals(format.sampleMimeType))
              ? GpuLoopCache.createFullLoop(
                  MainActivity.this, loopSlot, format, source)
              : GpuLoopCache.createRetainedPrefix(
                  MainActivity.this, loopSlot, format, source);
      if (cache != null) {
        uiHandler.post(() -> {
          if (smoothLoopSource == source && presentation == loopPresentation) {
            loopPresentation.setLoopCache(cache);
          } else {
            cache.discardUnattached();
          }
        });
      }
      return cache;
    });
  }

  private boolean useWarmOpening(long start, long end, boolean playing, long durationMs, int mode) {
    if (openingPlayer == null) return false;
    if (pendingLoopBuffer == null || !pendingLoopBuffer.matches(currentVideo.uri, start)
        || end - start < ProgressiveLoopSource.MIN_WARM_RANGE_MS
        || openingAccelerated != (playbackSpeed > 1.05f)
        || openingSource.usesReferencePrefix() != useReferencePrefix()
        || openingPlayer.getPlayerError() != null || isContinuousLoop()) {
      releaseOpeningPlayer();
      return false;
    }
    int previousSlot = activeVideoSurfaceIndex;
    ExoPlayer previous = player;
    LoopStartBuffer previousBuffer = activeLoopBuffer;
    if (continuationSource != null) {
      uiHandler.removeCallbacks(monitorLoopPlayback);
      presentation.setLoopCache(null);
      continuationSource = null;
    }
    ProgressiveLoopSource source = openingSource;
    HevcPlaybackRenderersFactory.Surfaces incoming = openingSurfaces;
    openingSurfaces = null;
    if (loopMarker != null) source.attachOpening(loopMarker);
    boolean hold = previousSlot == openingSlot && previousBuffer == null
        && !openingAccelerated && previous.getAudioFormat() != null
        && Math.abs(previous.getCurrentPosition() - end) < 100
        && source.holdAtB(end - start);
    if (hold) {
      heldAtB = previous;
      heldSourceMode = playerServerDataSourceMode;
    }
    previous.removeListener(activePlayerListener);
    previous.pause();
    player = openingPlayer;
    openingPlayer = null;
    openingSource = null;
    activeLoopBuffer = pendingLoopBuffer;
    pendingLoopBuffer = null;
    activeVideoSurfaceIndex = openingSlot;
    smoothLoopSource = source;
    smoothLoopStartMs = start;
    smoothLoopEndMs = end;
    smoothLoopUri = currentVideo.uri;
    smoothLoopFullDurationMs = durationMs;
    smoothLoopStatus = "";
    playerUsesAcceleratedDecode = openingAccelerated;
    playerServerDataSourceMode = mode;
    try {
      boolean ready = player.getPlaybackState() == Player.STATE_READY;
      releaseThumbnailMemoryForPlayback();
      installLoopCache(source, openingSlot, incoming, start, end);
      boolean accelerated = openingAccelerated;
      new Handler(player.getPlaybackLooper()).post(() -> source.finishOpening(end - start, accelerated));
      configurePlayer();
      applyAudioMuted();
      player.setPlaybackSpeed(playbackSpeed);
      presentation.setActiveVideoSurfaceIndex(openingSlot);
      player.setPlayWhenReady(playing);
      resetWatchTimeTracking();
      lastLoopOutputUs = Long.MIN_VALUE;
      lastLoopProgressMs = SystemClock.elapsedRealtime();
      uiHandler.postDelayed(monitorLoopPlayback, 500L);
      AppLog.i(TAG, "AB opening switched, ready=" + ready);
    } finally {
      if (!hold) try {
        previous.release();
      } finally {
        if (previousBuffer != null) previousBuffer.close();
        HevcPlaybackRenderersFactory.Surfaces outgoing = playbackSurfaces[previousSlot / 2];
        outgoing.setContinuousLoop(null);
        outgoing.setScheduledMode(false);
        outgoing.setFrameLatchWakeup(null);
        if (previousSlot == openingSlot) {
          HevcPlaybackRenderersFactory.Surfaces[] next = playbackSurfaces.clone();
          next[openingSlot / 2] = incoming;
          playbackSurfaces = next;
        } else {
          videoSurfaceAttachedSurfaces[previousSlot] = null;
        }
        source.allowVideo();
      }
    }
    return true;
  }

  private void stopSmoothLoop(boolean restoreSource) {
    discardLoopOpening();
    if (hasLoopTimeline()) stopContinuousLoop(restoreSource);
    smoothLoopStatus = "";
  }

  private boolean isContinuousLoop() {
    return smoothLoopSource != null;
  }

  private boolean supportsContinuousLoop() {
    return projectionMode != Vr180Renderer.PROJECTION_FLAT_STEREO
        && currentVideo != null && !comparingVideos() && !windowsRemoteEnabled
        && presentation != null && videoSurfaces[activeVideoSurfaceIndex] != null
        && videoSurfaces[activeVideoSurfaceIndex + 1] != null;
  }

  // Same cadence as ParallelHevcAdapter for extreme streams at high speed.
  private boolean useReferencePrefix() {
    return playbackSpeed >= 1.45f && currentVideo != null
        && estimatedBitrateBps(currentVideo) > 160_000_000L;
  }

  private boolean canStartContinuousLoop(long durationMs) {
    return !changingLoopSource && supportsContinuousLoop() && isLoopActive()
        && loopStartMs >= 0 && durationMs > 0 && loopEndMs <= durationMs;
  }

  /**
   * Select the continuous source as the playback item itself. There is no clip
   * extraction, transcoding, or separate preparation phase before playback.
   * When a saved loop is known at open time, this is the only player startup.
   */
  private boolean startContinuousLoop(long positionMs, boolean playing, long durationMs) {
    if (!canStartContinuousLoop(durationMs)) return false;
    if (isContinuousLoop() && smoothLoopUri.equals(currentVideo.uri)
        && smoothLoopStartMs == loopStartMs && smoothLoopEndMs == loopEndMs
        && playerUsesAcceleratedDecode == (playbackSpeed > 1.05f)
        && smoothLoopSource.usesReferencePrefix() == useReferencePrefix()) {
      player.setPlaybackSpeed(playbackSpeed);
      player.setPlayWhenReady(playing);
      return true;
    }
    Uri uri = currentVideo.uri;
    long start = loopStartMs;
    long end = loopEndMs;
    long relative = positionMs >= start && positionMs < end ? positionMs - start : 0L;
    // Publish A before any player teardown, including a partially warmed
    // player when B was tapped just below the minimum warm interval.
    if (!playing || loopMarker == null || markerStartMs != start || relative != 0
        || !loopMarker.beginHandoff(end - start, playbackSpeed)) discardLoopMarker();
    // Both progressive queues retain their bytes in RAM. Avoid allocating the
    // normal full-file prefetch arena separately for each loop traversal.
    int dataSourceMode = currentVideoFromServer
        ? PLAYER_SERVER_SOURCE_RETAINED_HTTP : PLAYER_SERVER_SOURCE_DEFAULT;
    updateWatchTimeTracking();
    changingLoopSource = true;
    loopRestartPending = false;
    clearLoopBoundaryMessage();
    uiHandler.removeCallbacks(loopUpdater);
    loopUpdatesScheduled = false;
    try {
      if (relative == 0 && useWarmOpening(start, end, playing, durationMs, dataSourceMode)) return true;
      if (openingPlayer != null) discardLoopOpening();
      releasePlayerForContinuousSource();
      releaseThumbnailMemoryForPlayback();
      // Budget retained samples only after the outgoing decoder and prefetch
      // buffers have been released, not while both playback paths own RAM.
      long available = GpuLoopCache.passiveMemoryBudget(this);
      long bitrate = estimatedBitrateBps(currentVideo);
      // Two 8K decoder queues already retain several seconds at high bitrate.
      int intervalCacheBudget = playbackSpeed > 1.05f && bitrate >= 140_000_000L ? 0
          : ProgressiveLoopSource.fullCacheBudgetBytes(end - start, bitrate, available);
      AppLog.i(TAG, "AB interval RAM budget=" + intervalCacheBudget + " available=" + available);
      if (relative == 0 && pendingLoopBuffer != null && pendingLoopBuffer.matches(uri, start)) {
        activeLoopBuffer = pendingLoopBuffer;
        pendingLoopBuffer = null;
      } else if (pendingLoopBuffer != null) {
        pendingLoopBuffer.close();
        pendingLoopBuffer = null;
      }
      androidx.media3.exoplayer.source.MediaSource original = activeLoopBuffer != null
          ? activeLoopBuffer.source()
          : new androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory(
              createDataSourceFactory(dataSourceMode)).createMediaSource(MediaItem.fromUri(uri));
      ProgressiveLoopSource source = new ProgressiveLoopSource(
          original, start, end, intervalCacheBudget, useReferencePrefix());
      smoothLoopSource = source;
      smoothLoopUri = uri;
      smoothLoopStartMs = start;
      smoothLoopEndMs = end;
      smoothLoopFullDurationMs = durationMs;
      smoothLoopStatus = "";
      playbackSurfaces[activeVideoSurfaceIndex / 2].setContinuousLoop(source);
      installLoopCache(source, activeVideoSurfaceIndex,
          playbackSurfaces[activeVideoSurfaceIndex / 2], start, end);
      playerUsesConstrainedBuffers = shouldConstrainPlayerBuffers(currentVideo);
      playerUsesServerDataSource = currentVideoFromServer;
      playerUsesAcceleratedDecode = playbackSpeed > 1.05f;
      playerServerDataSourceMode = dataSourceMode;
      playerServerApiKey = getServerApiKey();
      player = createPlayer(playerUsesConstrainedBuffers, activeVideoSurfaceIndex, dataSourceMode);
      configurePlayer();
      attachSlotSurface(player, activeVideoSurfaceIndex);
      applyAudioMuted();
      player.setSeekParameters(SeekParameters.EXACT);
      if (loopMarker != null) source.attachOpening(loopMarker);
      selectLoopTracks(player);
      player.setMediaSource(source, relative);
      player.setPlaybackSpeed(playbackSpeed);
      player.prepare();
      player.setPlayWhenReady(playing);
      resetWatchTimeTracking();
      lastLoopOutputUs = Long.MIN_VALUE;
      lastLoopProgressMs = SystemClock.elapsedRealtime();
      uiHandler.postDelayed(monitorLoopPlayback, 500L);
      AppLog.i(TAG, "Selected continuous AB source: startMs=" + start + ", endMs=" + end);
      return true;
    } catch (RuntimeException error) {
      AppLog.w(TAG, "Continuous AB source failed to start", error);
      discardLoopOpening();
      releasePlayerForContinuousSource();
      clearContinuousLoopState();
      restoreOrdinaryPlayback(uri, start + relative, playing);
      smoothLoopStatus = "Smooth loop unavailable";
      ExoPlayer restored = player;
      uiHandler.post(() -> {
        if (player == restored && isLoopActive()) {
          scheduleLoopBoundaryMessage();
          scheduleLoopUpdates();
        }
      });
      // The requested position and playback state have already been restored.
      // Letting the caller open the item again would immediately retry the failure.
      return true;
    } finally {
      changingLoopSource = false;
    }
  }

  private void releaseHeldPlayer() {
    if (heldAtB == null) return;
    ExoPlayer held = heldAtB;
    heldAtB = null;
    held.release();
    videoSurfaceAttachedSurfaces[activeVideoSurfaceIndex] = null;
  }

  private void resumeHeldPlayer(ExoPlayer looping) {
    if (player != looping || heldAtB == null) return;
    uiHandler.removeCallbacks(monitorLoopPlayback);
    looping.removeListener(activePlayerListener);
    boolean playing = looping.getPlayWhenReady();
    looping.pause();
    player = heldAtB;
    heldAtB = null;
    playerServerDataSourceMode = heldSourceMode;
    continuationSource = null;
    clearContinuousLoopState();
    configurePlayer();
    applyAudioMuted();
    player.setPlaybackSpeed(playbackSpeed);
    if (loopMarker != null) loopMarker.cancelMarker();
    player.setPlayWhenReady(playing);
    resetWatchTimeTracking();
    LoopStartBuffer buffer = activeLoopBuffer;
    activeLoopBuffer = null;
    uiHandler.post(() -> {
      looping.release();
      if (buffer != null) buffer.close();
    });
  }

  private void releasePlayerForContinuousSource() {
    releaseHeldPlayer();
    uiHandler.removeCallbacks(monitorLoopPlayback);
    ExoPlayer outgoing = player;
    player = null;
    try {
      if (outgoing != null) {
        outgoing.removeListener(activePlayerListener);
        // Release owns codec detachment. Clearing its surface first can force
        // a costly codec reconfiguration immediately before destruction.
        outgoing.release();
      }
    } finally {
      if (activeLoopBuffer != null) {
        activeLoopBuffer.close();
        activeLoopBuffer = null;
      }
      // Do not change the shared timestamp interpretation until the outgoing
      // renderer is released; it may still be draining old source buffers.
      playbackSurfaces[activeVideoSurfaceIndex / 2].setContinuousLoop(null);
      playbackSurfaces[activeVideoSurfaceIndex / 2].setScheduledMode(false);
      if (hasLoopTimeline() && presentation != null) presentation.setLoopCache(null);
      continuationSource = null;
      videoSurfaceAttachedSurfaces[activeVideoSurfaceIndex] = null;
    }
  }

  private void clearContinuousLoopState() {
    smoothLoopSource = null;
    smoothLoopUri = null;
    smoothLoopStartMs = smoothLoopEndMs = C.TIME_UNSET;
    smoothLoopFullDurationMs = 0;
    smoothLoopStatus = "";
  }

  private void restoreOrdinaryPlayback(Uri uri, long position, boolean playing) {
    preparePlayerForVideoPlayback(currentVideo);
    player.setSeekParameters(SeekParameters.EXACT);
    player.setMediaItem(MediaItem.fromUri(uri), position);
    player.setPlaybackSpeed(playbackSpeed);
    player.prepare();
    player.setPlayWhenReady(playing);
    resetWatchTimeTrackingAnchor();
  }

  private void stopContinuousLoop(boolean restoreSource) {
    boolean playing = player != null && player.getPlayWhenReady();
    long position = player == null ? Math.max(0L, smoothLoopStartMs) : playbackPositionMs();
    Uri uri = smoothLoopUri;
    boolean restore = restoreSource && currentVideo != null && uri != null
        && uri.equals(currentVideo.uri);
    boolean wasChanging = changingLoopSource;
    changingLoopSource = true;
    clearLoopBoundaryMessage();
    updateWatchTimeTracking();
    try {
      releasePlayerForContinuousSource();
      clearContinuousLoopState();
      if (restore) {
        restoreOrdinaryPlayback(uri, position, playing);
      }
    } finally {
      changingLoopSource = wasChanging;
    }
  }

  private boolean isValidSurfaceIndex(int surfaceIndex) {
    return surfaceIndex >= 0 && surfaceIndex < videoSurfaces.length;
  }

  private void attachSlotSurface(ExoPlayer slotPlayer, int slotIndex) {
    if (slotPlayer == null || !isValidSurfaceIndex(slotIndex)) {
      return;
    }
    Surface surface = videoSurfaces[slotIndex];
    if (surface != null && videoSurfaceAttachedSurfaces[slotIndex] != surface) {
      AppLog.i(TAG, () -> "Attaching video surface: slot=" + slotIndex);
      slotPlayer.setVideoSurface(surface);
      videoSurfaceAttachedSurfaces[slotIndex] = surface;
    }
  }

  private void clearSlotSurface(ExoPlayer slotPlayer, int slotIndex) {
    if (slotPlayer == null || !isValidSurfaceIndex(slotIndex)) {
      return;
    }
    Surface attachedSurface = videoSurfaceAttachedSurfaces[slotIndex];
    if (attachedSurface != null) {
      AppLog.i(TAG, () -> "Clearing attached video surface: slot=" + slotIndex);
      slotPlayer.clearVideoSurface(attachedSurface);
      videoSurfaceAttachedSurfaces[slotIndex] = null;
      return;
    }
    Surface surface = videoSurfaces[slotIndex];
    if (surface != null) {
      AppLog.d(TAG, () -> "Clearing fallback video surface: slot=" + slotIndex);
      slotPlayer.clearVideoSurface(surface);
    } else {
      AppLog.d(TAG, () -> "Clearing player video surface without a stored surface: slot=" + slotIndex);
      slotPlayer.clearVideoSurface();
    }
  }

  private SavedSceneStore.Target currentSceneTarget() {
    if (comparingVideos()) return null;
    if (windowsRemoteEnabled) {
      if (windowsRemoteState == null || !windowsRemoteState.hasMedia()
          || windowsRemoteState.currentServerId.isEmpty()) return null;
      String sceneServerUrl = resolveWindowsSceneServerUrl();
      if (sceneServerUrl.isEmpty()) return null;
      return new SavedSceneStore.Target("", sceneServerUrl,
          windowsRemoteState.currentServerId, getServerApiKey(), windowsRemoteState.media,
          resolveWindowsRemoteUrl());
    }
    if (currentVideo == null) return null;
    if (currentVideoFromServer && currentServerVideo != null) {
      String stream = currentServerVideo.uri.toString();
      int videoPath = stream.indexOf("/videos/");
      if (videoPath < 0) return null;
      return new SavedSceneStore.Target("", stream.substring(0, videoPath), currentServerVideo.id,
          getServerApiKey(), currentVideo.title, "android");
    }
    return new SavedSceneStore.Target(currentVideo.uri.toString(), "", "", "", currentVideo.title, "android");
  }

  private SavedScene captureSavedScene() {
    if (currentSceneTarget() == null) return null;
    if (windowsRemoteEnabled) {
      return SavedScene.create(windowsRemoteState.positionMs, windowsRemoteState.loopStartMs, windowsRemoteState.loopEndMs);
    }
    return player == null ? null : SavedScene.create(playbackPositionMs(), loopStartMs, loopEndMs);
  }

  private SavedScene captureQuickLoop() {
    if (currentSceneTarget() == null || (!windowsRemoteEnabled && player == null)) return null;
    long start = windowsRemoteEnabled ? windowsRemoteState.loopStartMs : loopStartMs;
    long end = windowsRemoteEnabled ? windowsRemoteState.positionMs : playbackPositionMs();
    if (start < 0 || end <= start) return null;
    return SavedScene.create(end, start, end);
  }

  private void finishQuickLoop(SavedScene scene) {
    // Never set B on the live player: doing so would enforce the loop boundary and seek to A.
    if (windowsRemoteEnabled) {
      if (windowsRemoteState != null && windowsRemoteState.loopStartMs == scene.startMs
          && windowsRemoteState.loopEndMs != C.TIME_UNSET) clearLoopEnd();
    } else if (loopStartMs == scene.startMs && loopEndMs != C.TIME_UNSET) {
      clearLoopEnd();
    }
  }

  @androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
  private void restoreSavedScene(SavedSceneStore.Target target, SavedScene scene, Runnable success,
      java.util.function.Consumer<String> failure) {
    if (!target.samePlayback(currentSceneTarget())) {
      failure.accept("The current video changed. Reopen Scenes.");
      return;
    }
    long duration = getKnownDuration();
    if (duration > 0 && (scene.startMs >= duration || (scene.isLoop() && scene.endMs > duration))) {
      failure.accept("This scene is outside the video's duration.");
      return;
    }
    if (windowsRemoteEnabled) {
      try {
        JSONObject command = commandJson("loadScene");
        command.put("video_id", target.videoId);
        command.put("start_ms", scene.startMs);
        command.put("end_ms", scene.isLoop() ? scene.endMs : JSONObject.NULL);
        windowsRemoteExecutor.execute(() -> {
          try {
            WindowsRemoteClient.sendCommand(target.playbackOwner, target.apiKey, command);
            uiHandler.post(() -> { success.run(); scheduleWindowsRemotePoll(0L); });
          } catch (Exception e) {
            uiHandler.post(() -> failure.accept("Could not restore scene: " + e.getMessage()));
          }
        });
      } catch (JSONException e) {
        failure.accept("Could not restore scene: " + e.getMessage());
      }
      return;
    }
    if (player == null) { failure.accept("No video loaded"); return; }
    boolean playRequested = player.getPlayWhenReady();
    if (scene.isLoop()) {
      boolean sameSource = isContinuousLoop()
          && smoothLoopStartMs == scene.startMs && smoothLoopEndMs == scene.endMs;
      loopStartMs = scene.startMs;
      loopEndMs = scene.endMs;
      loopPaused = false;
      if (startContinuousLoop(scene.startMs, playRequested, duration)) {
        if (sameSource) seekPlaybackTo(scene.startMs);
        persistCurrentServerLoopPoints();
        updatePlaybackUi();
        success.run();
        return;
      }
    }
    resetLoop();
    loopStartMs = scene.isLoop() ? scene.startMs : C.TIME_UNSET;
    loopEndMs = scene.endMs;
    updateWatchTimeTracking();
    // A saved range must start at A, not a nearby keyframe before A.
    player.setSeekParameters(SeekParameters.EXACT);
    seekPlaybackTo(scene.startMs);
    player.setPlayWhenReady(playRequested);
    resetWatchTimeTrackingAnchor();
    persistCurrentServerLoopPoints();
    scheduleLoopBoundaryMessage();
    updatePlaybackUi();
    success.run();
  }

  private void setLoopStartToCurrentPosition() {
    if (windowsRemoteEnabled) {
      sendWindowsRemoteCommand(commandJson("loopStart"));
      return;
    }
    if (currentVideo == null || player == null) {
      return;
    }

    loopStartMs = Math.max(0L, playbackPositionMs());
    // Keyboard and accessibility clicks need not have an ACTION_DOWN.
    if (!isLoopReady() && loopMarker == null) reserveLoopMarker();
    if (!isLoopReady() && loopMarker != null && markerStartMs == C.TIME_UNSET
        && presentation != null && player.getVideoFormat() != null) {
      markerStartMs = loopStartMs;
      presentation.captureLoopMarker(loopMarker, player.getVideoFormat(), lastVideoOutputFormat);
    }
    AppLog.i(TAG, () -> "Loop start set: startMs=" + loopStartMs
        + ", endMs=" + loopEndMs
        + ", current=" + currentVideoTitleForLog());
    onLoopPointsChanged();
    if (!isLoopReady()) bufferLoopOpening();
    updateLoopControls();
    persistCurrentServerLoopPoints();
  }

  private void setLoopEndToCurrentPosition() {
    if (windowsRemoteEnabled) {
      sendWindowsRemoteCommand(commandJson("loopEnd"));
      return;
    }
    if (currentVideo == null || player == null) {
      return;
    }

    loopEndMs = Math.max(0L, playbackPositionMs());
    AppLog.i(TAG, () -> "Loop end set: startMs=" + loopStartMs
        + ", endMs=" + loopEndMs
        + ", current=" + currentVideoTitleForLog());
    onLoopPointsChanged();
    updateLoopControls();
    persistCurrentServerLoopPoints();
  }

  private void onLoopPointsChanged() {
    if (player != null && isLoopActive()
        && (isContinuousLoop() || pendingLoopBuffer != null
            || player.getPlaybackState() == Player.STATE_READY
            || player.getPlaybackState() == Player.STATE_ENDED)
        && startContinuousLoop(playbackPositionMs(), true, getKnownDuration())) {
      updatePlaybackUi();
      scheduleProgressUpdates();
      return;
    }
    if (!isContinuousLoop() && !isLoopReady() && loopStartMs >= 0
        && loopStartMs == markerStartMs) {
      releaseOpeningPlayer();
      if (pendingLoopBuffer != null) pendingLoopBuffer.close();
      pendingLoopBuffer = null;
      smoothLoopStatus = "";
    } else if (!isLoopReady() && hasLoopTimeline()) {
      exitLoopInPlace();
    } else {
      stopSmoothLoop(true);
    }
    AppLog.d(TAG, () -> "Loop points changed: startMs=" + loopStartMs
        + ", endMs=" + loopEndMs
        + ", ready=" + isLoopReady()
        + ", paused=" + loopPaused);
    clearLoopBoundaryMessage();
    if (isLoopActive()) {
      scheduleLoopBoundaryMessage();
      enforceLoopBoundary();
      if (player != null) {
        if (comparingVideos()) comparison.setPlaying(true); else player.play();
      }
      scheduleLoopUpdates();
    } else {
      uiHandler.removeCallbacks(loopUpdater);
      loopUpdatesScheduled = false;
    }
  }

  private void clearLoop() {
    if (windowsRemoteEnabled) {
      sendWindowsRemoteCommand(commandJson("clearLoop"));
      return;
    }
    AppLog.i(TAG, () -> "Loop cleared: current=" + currentVideoTitleForLog());
    resetLoop(true);
    updateLoopControls();
    persistCurrentServerLoopPoints();
  }

  private void clearLoopStart() {
    if (windowsRemoteEnabled) {
      sendWindowsRemoteCommand(commandJson("clearLoopStart"));
      return;
    }
    if (currentVideo == null) {
      return;
    }
    AppLog.i(TAG, () -> "Loop start cleared: current=" + currentVideoTitleForLog());
    loopStartMs = C.TIME_UNSET;
    onLoopPointsChanged();
    updateLoopControls();
    persistCurrentServerLoopPoints();
  }

  private void clearLoopEnd() {
    if (windowsRemoteEnabled) {
      sendWindowsRemoteCommand(commandJson("clearLoopEnd"));
      return;
    }
    if (currentVideo == null) {
      return;
    }
    AppLog.i(TAG, () -> "Loop end cleared: current=" + currentVideoTitleForLog());
    loopEndMs = C.TIME_UNSET;
    onLoopPointsChanged();
    updateLoopControls();
    persistCurrentServerLoopPoints();
  }

  private void toggleLoopPaused() {
    if (windowsRemoteEnabled) {
      sendWindowsRemoteCommand(commandJson("toggleLoopPaused"));
      return;
    }
    setLoopPaused(!loopPaused);
  }

  private void setLoopPaused(boolean paused) {
    if (loopPaused == paused) {
      return;
    }
    loopPaused = paused;
    AppLog.i(TAG, () -> "AB loop pause changed: paused=" + loopPaused
        + ", startMs=" + loopStartMs
        + ", endMs=" + loopEndMs
        + ", current=" + currentVideoTitleForLog());
    if (loopPaused) {
      stopSmoothLoop(true);
      loopRestartPending = false;
      clearLoopBoundaryMessage();
      uiHandler.removeCallbacks(loopUpdater);
      loopUpdatesScheduled = false;
    } else {
      clearLoopBoundaryMessage();
      if (isLoopActive()) {
        if (player != null
            && startContinuousLoop(playbackPositionMs(), player.getPlayWhenReady(), getKnownDuration())) {
          updateLoopControls();
          return;
        }
        enforceLoopBoundary();
        scheduleLoopBoundaryMessage();
        scheduleLoopUpdates();
      }
    }
    updateLoopControls();
  }

  private void persistCurrentServerLoopPoints() {
    if (comparingVideos()) return;
    if (incognitoMode) return;
    if (!currentVideoFromServer || currentVideo == null || currentServerVideo == null) {
      return;
    }
    if (player != null) {
      updateWatchTimeTracking();
      long duration = getKnownDuration();
      long position = Math.max(0L, playbackPositionMs());
      if (duration > 0L && duration - position < 2500L) {
        position = 0L;
      }
      currentVideo.lastPositionMs = position;
      currentVideo.durationMs = duration;
      currentServerVideo.lastPositionMs = position;
      currentServerVideo.watchedTimeMs = currentVideo.watchedTimeMs;
      if (duration > 0L) {
        currentServerVideo.durationMs = duration;
      }
    }
    currentServerVideo.loopStartMs = loopStartMs;
    currentServerVideo.loopEndMs = loopEndMs;
    upsertServerPlayedVideo(currentServerVideo);
    queueServerHistorySync(currentServerVideo, false);
  }

  private void resetLoop() {
    resetLoop(false);
  }

  private void exitLoopInPlace() {
    if (continuationSource != null) return;
    if (!isContinuousLoop() || player == null || player.getPlaybackState() != Player.STATE_READY) {
      stopSmoothLoop(true);
      return;
    }
    ProgressiveLoopSource source = smoothLoopSource;
    // Cached playback can advance without fresh decoder submissions. Give
    // the resumed decoder its own stall interval starting at Clear.
    lastLoopProgressMs = SystemClock.elapsedRealtime();
    continuationSource = source;
    smoothLoopSource = null;
    long position = player.getCurrentPosition();
    if (heldAtB != null) {
      ExoPlayer looping = player;
      long length = smoothLoopEndMs - smoothLoopStartMs;
      heldExitMs = position + length - position % length;
      if (loopMarker != null) loopMarker.stopReplayAt(heldExitMs * 1000L);
      // Allow one playback-looper tick for delivery to the UI thread.
      if (heldExitMs - position <= 10) resumeHeldPlayer(looping);
      else looping.createMessage((type, payload) -> resumeHeldPlayer(looping))
          .setLooper(Looper.getMainLooper()).setPosition(heldExitMs - 10).send();
      return;
    }
    new Handler(player.getPlaybackLooper()).post(() -> {
      try {
        if (source.continuePastEnd(position)) return;
      } catch (RuntimeException error) {
        AppLog.w(TAG, "Could not continue AB timeline", error);
      }
      uiHandler.post(() -> {
        if (continuationSource == source) stopSmoothLoop(true);
      });
    });
  }

  private void resetLoop(boolean continuePlayback) {
    AppLog.d(TAG, () -> "Resetting loop state: previousStartMs=" + loopStartMs
        + ", previousEndMs=" + loopEndMs);
    loopStartMs = C.TIME_UNSET;
    loopEndMs = C.TIME_UNSET;
    loopPaused = false;
    loopRestartPending = false;
    if (continuePlayback) exitLoopInPlace(); else stopSmoothLoop(true);
    clearLoopBoundaryMessage();
    uiHandler.removeCallbacks(loopUpdater);
    loopUpdatesScheduled = false;
  }

  private void updatePresentation() {
    if (windowsRemoteEnabled) {
      setPhonePacesetterHighRefresh(false);
      dismissPresentation();
      return;
    }
    Display display = findBestExternalDisplay();
    if (display == null) {
      AppLog.i(TAG, "No external presentation display found");
      setPhonePacesetterHighRefresh(false);
      dismissPresentation();
      updateStatus();
      return;
    }
    setPhonePacesetterHighRefresh(true);
    if (presentation != null && presentation.getDisplay().getDisplayId() == display.getDisplayId()) {
      presentation.refreshOutputMode();
      AppLog.d(TAG, () -> "Keeping existing presentation display: " + displaySummary(display));
      updateStatus();
      return;
    }

    dismissPresentation();
    AppLog.i(TAG, () -> "Creating VR presentation on display: " + displaySummary(display));
    presentation = new VrPlayerPresentation(this, display, videoSurfaceCallback);
    presentation.setOnDismissListener(dialog -> {
      if (presentation == dialog) {
        AppLog.i(TAG, "VR presentation dismissed");
        presentation = null;
        setPhonePacesetterHighRefresh(false);
        updateStatus();
      }
    });
    try {
      presentation.show();
    } catch (WindowManager.InvalidDisplayException e) {
      handlePresentationFailure("External display unavailable", e);
      return;
    } catch (RuntimeException e) {
      handlePresentationFailure("External display failed: " + e.getClass().getSimpleName(), e);
      return;
    }
    presentation.setActiveVideoSurfaceIndex(activeVideoSurfaceIndex);
    presentation.setZoom(viewScale);
    presentation.setProjectionMode(projectionMode);
    presentation.setViewOffsetDegrees(sceneCenterDegrees, horizonDegrees);
    presentation.setHeadRotationMatrix(headTracker.getRotationMatrix());
    AppLog.i(TAG, () -> "VR presentation ready: display=" + displaySummary(display)
        + ", stereoOutput=" + presentation.isStereoOutput()
        + ", viewScale=" + viewScale
        + ", projection=" + projectionModeName(projectionMode));
    updateStatus();
  }

  private void handlePresentationFailure(String message, RuntimeException error) {
    AppLog.e(TAG, "Could not create external VR presentation", error);
    setPhonePacesetterHighRefresh(false);
    VrPlayerPresentation failedPresentation = presentation;
    presentation = null;
    if (failedPresentation != null) {
      failedPresentation.setOnDismissListener(null);
      try {
        failedPresentation.releaseRenderer();
        failedPresentation.dismiss();
      } catch (RuntimeException ignored) {
        AppLog.w(TAG, "Could not clean up failed presentation", ignored);
        // The presentation window may never have finished attaching.
      }
    }
    lastDeviceMessage = message;
    updateStatus();
  }

  @SuppressWarnings("deprecation")
  private void setPhonePacesetterHighRefresh(boolean enabled) {
    enabled = enabled && activityStarted;
    Window window = getWindow();
    if (window == null) {
      return;
    }
    WindowManager.LayoutParams params = window.getAttributes();
    if (!enabled) {
      boolean minimumChanged = com.enricoros.nreal.player.WindowRefreshRate.setMinimum(params, 0f);
      if (Build.VERSION.SDK_INT >= 35) {
        window.getDecorView().setRequestedFrameRate(0.0f);
      }
      if (minimumChanged || params.preferredDisplayModeId != 0 || params.preferredRefreshRate != 0.0f) {
        params.preferredDisplayModeId = 0;
        params.preferredRefreshRate = 0.0f;
        window.setAttributes(params);
        AppLog.i(TAG, "Released phone high-refresh pacesetter request");
      }
      return;
    }

    Display phoneDisplay = displayManager == null
        ? null
        : displayManager.getDisplay(Display.DEFAULT_DISPLAY);
    if (phoneDisplay == null) {
      return;
    }
    Display.Mode currentMode = phoneDisplay.getMode();
    Display.Mode bestMode = null;
    for (Display.Mode mode : phoneDisplay.getSupportedModes()) {
      if (mode.getPhysicalWidth() != currentMode.getPhysicalWidth()
          || mode.getPhysicalHeight() != currentMode.getPhysicalHeight()) {
        continue;
      }
      // Use the lowest available phone rate that can pace the 90 Hz external display.
      if (mode.getRefreshRate() >= 89f
          && (bestMode == null || mode.getRefreshRate() < bestMode.getRefreshRate())) {
        bestMode = mode;
      }
    }
    if (bestMode == null) {
      AppLog.w(TAG, "No phone display mode available to pace 90 Hz output");
      return;
    }
    // Window refresh policies use nominal rates; mode timings can report values such
    // as 120.00001, which some policies reject as exceeding their 120 Hz limit.
    float refreshRate = Math.round(bestMode.getRefreshRate());
    boolean minimumChanged = com.enricoros.nreal.player.WindowRefreshRate.setMinimum(params, refreshRate);
    if (minimumChanged || params.preferredDisplayModeId != 0 || params.preferredRefreshRate != refreshRate) {
      params.preferredDisplayModeId = 0;
      params.preferredRefreshRate = refreshRate;
      window.setAttributes(params);
      AppLog.i(TAG, "Requesting phone refresh rate " + refreshRate + " Hz for external rendering");
    }
    if (Build.VERSION.SDK_INT >= 35) {
      window.getDecorView().setRequestedFrameRate(refreshRate);
    }
  }

  private void dismissPresentation() {
    if (presentation == null) {
      return;
    }
    AppLog.i(TAG, () -> "Dismissing VR presentation: display=" + displaySummary(presentation.getDisplay()));
    VrPlayerPresentation oldPresentation = presentation;
    presentation = null;
    oldPresentation.setOnDismissListener(null);
    oldPresentation.releaseRenderer();
    oldPresentation.dismiss();
    for (int i = 0; i < videoSurfaces.length; i++) {
      if (comparingVideos()) comparison.surfaceLost(i);
      if (i == activeVideoSurfaceIndex) {
        clearSlotSurface(player, i);
      }
      videoSurfaceAttachedSurfaces[i] = null;
      videoSurfaces[i] = null;
      playbackSurfaces[Vr180Renderer.surfaceGroupForIndex(i)]
          .set(Vr180Renderer.surfaceLaneForIndex(i), null);
    }
    stopSmoothLoop(true);
    updateKeepScreenOn();
  }

  private Display findBestExternalDisplay() {
    if (displayManager == null) {
      AppLog.w(TAG, "Cannot find external display: displayManager is null");
      return null;
    }

    Display[] displays = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION);
    if (displays.length == 0) {
      displays = displayManager.getDisplays();
    }
    final int displayCount = displays.length;
    AppLog.d(TAG, () -> "Evaluating displays for presentation: count=" + displayCount);

    Display defaultDisplay = getDisplay();
    int defaultDisplayId = defaultDisplay == null ? 0 : defaultDisplay.getDisplayId();
    Display bestDisplay = null;
    int bestScore = Integer.MIN_VALUE;
    for (Display display : displays) {
      if (display.getDisplayId() == defaultDisplayId) {
        continue;
      }

      Display.Mode mode = display.getMode();
      String name = display.getName() == null ? "" : display.getName().toLowerCase(Locale.US);
      int score = 0;
      if (name.contains("nreal") || name.contains("xreal") || name.contains("air")) {
        score += 1000;
      }
      if ((display.getFlags() & Display.FLAG_PRESENTATION) != 0) {
        score += 100;
      }
      if (mode != null && mode.getPhysicalWidth() >= 3000) {
        score += 80;
      }
      if (mode != null) {
        score += mode.getPhysicalWidth() / 100;
      }

      if (bestDisplay == null || score > bestScore) {
        bestDisplay = display;
        bestScore = score;
      }
      final Display candidateDisplay = display;
      final int candidateScore = score;
      AppLog.d(TAG, () -> "Display candidate: " + displaySummary(candidateDisplay) + ", score=" + candidateScore);
    }
    if (bestDisplay != null) {
      final Display selectedDisplay = bestDisplay;
      final int selectedScore = bestScore;
      AppLog.i(TAG, () -> "Selected external display: " + displaySummary(selectedDisplay)
          + ", score=" + selectedScore);
    }
    return bestDisplay;
  }

  private final NrealManager.Listener nrealListener = new NrealManager.Listener() {
    @Override
    public void onDeviceConnected() {
      AppLog.i(TAG, "Nreal device connected");
      headTracker.reset();
      lastDeviceMessage = "USB connected";
      updateStatus();
    }

    @Override
    public void onDeviceDisconnected() {
      AppLog.i(TAG, "Nreal device disconnected");
      lastDeviceMessage = "USB disconnected";
      lastImuElapsedMs = 0L;
      updateStatus();
    }

    @Override
    public void onPermissionDenied() {
      AppLog.w(TAG, "Nreal USB permission denied");
      lastDeviceMessage = "USB permission denied";
      updateStatus();
    }

    @Override
    public void onConnectionError(String error) {
      AppLog.w(TAG, () -> "Nreal connection error: " + error);
      lastDeviceMessage = error;
      updateStatus();
    }

    @Override
    public void onMessage(String message) {
      AppLog.i(TAG, () -> "Nreal message: " + message);
      lastDeviceMessage = message;
      updateStatus();
    }

    @Override
    public void onImuSample(ImuDataRaw sample) {
      headTracker.update(sample);
    }

    @Override
    public void onNewDataTemp(ImuDataRaw imuDataRawCopy) {
      latestImuData = imuDataRawCopy;
      lastImuElapsedMs = SystemClock.elapsedRealtime();
      long now = SystemClock.elapsedRealtime();
      if (LOG_VERBOSE_STATS) {
        trackingSamplesSinceLastLog++;
        if (now - lastTrackingLogElapsedMs >= VERBOSE_STATS_INTERVAL_MS) {
          long windowMs = lastTrackingLogElapsedMs == 0L ? 0L : now - lastTrackingLogElapsedMs;
          int samples = trackingSamplesSinceLastLog;
          trackingSamplesSinceLastLog = 0;
          lastTrackingLogElapsedMs = now;
          float[] gyro = latestImuData.getGyroscopeRadiansPerSecond();
          AppLog.v(TAG, String.format(Locale.US,
              "IMU samples: samples=%d, windowMs=%d, gyro=%.3f %.3f %.3f rad/s",
              samples,
              windowMs,
              gyro[0],
              gyro[1],
              gyro[2]));
        }
      }
      if (presentation != null) {
        presentation.setHeadRotationMatrix(headTracker.getRotationMatrix());
      }
      if (now - lastStatusElapsedMs > 500L) {
        updateStatus();
      }
    }

    @Override
    public void onButtonPressedTemp(int buttonId, int relatedValue) {
      AppLog.i(TAG, () -> "Nreal button event: button=" + buttonId + ", value=" + relatedValue);
      lastDeviceMessage = "Button " + buttonId + " value " + relatedValue;
      updateStatus();
    }
  };

  private void updatePlaybackUi() {
    if (comparison != null) comparison.update();
    if (savedScenes != null) savedScenes.update();
    if (windowsRemoteEnabled) {
      applyWindowsRemoteUi();
      scheduleWindowsRemotePoll(WINDOWS_REMOTE_POLL_MS);
      return;
    }
    updatePlaybackProgress();
    boolean hasVideo = currentVideo != null;
    binding.rewindButton.setEnabled(hasVideo);
    binding.forwardButton.setEnabled(hasVideo);
    binding.abLoopAButton.setEnabled(hasVideo);
    binding.abLoopBButton.setEnabled(hasVideo);
    binding.abLoopClearButton.setEnabled(hasVideo);
    binding.progressSeekBar.setEnabled(hasVideo);
    // Remote mode is allowed to disable this shared button while its state is unavailable.
    // Local mode must always take ownership back explicitly; with no video the same button
    // intentionally opens the local picker.
    binding.playPauseButton.setEnabled(player != null);
    boolean isPlaybackRequested = comparingVideos() ? comparison.playing() : player != null && player.getPlayWhenReady();
    binding.playPauseButton.setText(isPlaybackRequested ? "Pause" : "Play");
    binding.playPauseButton.setIconResource(isPlaybackRequested
        ? R.drawable.ic_pause_24
        : R.drawable.ic_play_arrow_24);
    binding.currentVideoTitle.setText(hasVideo ? currentVideo.title : "No video selected");
    binding.currentVideoTitle.setMinLines(comparingVideos() ? 3 : 1);
    binding.currentVideoTitle.setMaxLines(comparingVideos() ? 3 : Integer.MAX_VALUE);
    binding.currentVideoTitle.setEllipsize(comparingVideos() ? android.text.TextUtils.TruncateAt.END : null);
    updateLoopControls();
    updateStatus();
    scheduleProgressUpdates();
    scheduleLoopUpdates();
  }

  private void updatePlaybackProgress() {
    if (comparison != null) comparison.update();
    if (savedScenes != null) savedScenes.update();
    if (windowsRemoteEnabled) {
      applyWindowsRemoteProgress();
      return;
    }
    if (binding == null || player == null) {
      return;
    }
    updateWatchTimeTracking();
    long duration = getKnownDuration();
    long position = currentVideo == null ? 0L : Math.max(0L, playbackPositionMs());
    updateAbLoopTimeline(duration);
    if (!isUserSeeking) {
      if (duration > 0) {
        binding.progressSeekBar.setProgress((int) Math.min(SEEK_BAR_MAX, position * SEEK_BAR_MAX / duration));
      } else {
        binding.progressSeekBar.setProgress(0);
      }
      binding.positionText.setText(formatPosition(position, duration));
    }
    enforceLoopBoundary(position);
  }

  private void enforceLoopBoundary() {
    if (player == null || currentVideo == null) {
      return;
    }
    enforceLoopBoundary(Math.max(0L, playbackPositionMs()));
  }

  private void enforceLoopBoundary(long positionMs) {
    if (changingLoopSource || smoothLoopSource != null) return;
    if (comparingVideos() && comparison.preparing()) return;
    if (!loopRestartPending && isLoopActive()
        && (positionMs < loopStartMs || positionMs >= loopEndMs)) {
      seekToLoopStart();
    }
  }

  private void scheduleProgressUpdates() {
    if (windowsRemoteEnabled) {
      scheduleWindowsRemotePoll(WINDOWS_REMOTE_POLL_MS);
      return;
    }
    if (progressUpdatesScheduled || player == null || binding == null || currentVideo == null) {
      return;
    }
    if (!player.isPlaying()) {
      return;
    }
    progressUpdatesScheduled = true;
    uiHandler.postDelayed(progressUpdater, PROGRESS_UPDATE_MS);
  }

  private void scheduleLoopUpdates() {
    if (changingLoopSource || smoothLoopSource != null) return;
    if (loopUpdatesScheduled || player == null || binding == null || currentVideo == null) {
      return;
    }
    if (!player.isPlaying() || !isLoopActive()) {
      return;
    }
    loopUpdatesScheduled = true;
    uiHandler.postDelayed(loopUpdater, LOOP_UPDATE_MS);
  }

  private void updateKeepScreenOn() {
    if (binding == null) {
      return;
    }
    boolean keepAwake;
    if (windowsRemoteEnabled) {
      keepAwake = windowsRemoteState != null && windowsRemoteState.playing;
    } else {
      if (player == null) {
        return;
      }
      keepAwake = player.isPlaying()
          && (presentation == null || videoSurfaces[activeVideoSurfaceIndex] == null);
    }
    if (keepAwake) {
      AppLog.d(TAG, () -> "Keep screen on: enabled, presentationPresent=" + (presentation != null)
          + ", activeSurfacePresent=" + (videoSurfaces[activeVideoSurfaceIndex] != null));
      getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    } else {
      AppLog.d(TAG, () -> "Keep screen on: disabled, presentationPresent=" + (presentation != null)
          + ", activeSurfacePresent=" + (videoSurfaces[activeVideoSurfaceIndex] != null));
      getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
  }

  private void applyAudioMuted() {
    if (player != null) {
      AppLog.d(TAG, "Applying audio volume: muted=" + audioMuted);
      if (comparingVideos()) comparison.applyVolume(); else player.setVolume(audioMuted ? 0.0f : 1.0f);
    }
  }

  private void updateLoopControls() {
    if (savedScenes != null) savedScenes.update();
    if (binding == null) {
      return;
    }
    if (windowsRemoteEnabled) {
      boolean hasRemoteVideo = windowsRemoteState != null && windowsRemoteState.hasMedia();
      binding.abLoopAButton.setEnabled(hasRemoteVideo);
      binding.abLoopBButton.setEnabled(hasRemoteVideo);
      binding.abLoopClearButton.setEnabled(hasRemoteVideo);
      long remoteStart = windowsRemoteState == null ? C.TIME_UNSET : windowsRemoteState.loopStartMs;
      long remoteEnd = windowsRemoteState == null ? C.TIME_UNSET : windowsRemoteState.loopEndMs;
      binding.abLoopAButton.setText(remoteStart == C.TIME_UNSET ? "A" : "A " + formatTime(remoteStart));
      binding.abLoopBButton.setText(remoteEnd == C.TIME_UNSET ? "B" : "B " + formatTime(remoteEnd));
      updateAbLoopTimeline(getKnownDuration());
      return;
    }
    boolean hasVideo = currentVideo != null;
    binding.abLoopAButton.setEnabled(hasVideo);
    binding.abLoopBButton.setEnabled(hasVideo);
    binding.abLoopClearButton.setEnabled(hasVideo);
    updateAbLoopTimeline(getKnownDuration());
    binding.abLoopAButton.setText(loopStartMs == C.TIME_UNSET ? "A" : "A " + formatTime(loopStartMs));
    binding.abLoopBButton.setText(loopEndMs == C.TIME_UNSET ? "B" : "B " + formatTime(loopEndMs));
  }

  private void updateAbLoopTimeline(long durationMs) {
    if (binding == null) {
      return;
    }
    if (windowsRemoteEnabled) {
      if (windowsRemoteState == null || !windowsRemoteState.hasMedia() || durationMs <= 0L) {
        binding.abLoopTimelineView.setLoopPoints(C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET);
      } else {
        binding.abLoopTimelineView.setLoopPoints(durationMs, windowsRemoteState.loopStartMs, windowsRemoteState.loopEndMs);
      }
      return;
    }
    if (currentVideo == null || durationMs <= 0L) {
      binding.abLoopTimelineView.setLoopPoints(C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET);
      return;
    }
    binding.abLoopTimelineView.setLoopPoints(durationMs, loopStartMs, loopEndMs);
  }

  private boolean isLoopReady() {
    return currentVideo != null
        && loopStartMs != C.TIME_UNSET
        && loopEndMs != C.TIME_UNSET
        && loopEndMs > loopStartMs;
  }

  private boolean isLoopActive() {
    return isLoopReady() && !loopPaused;
  }

  private void updateStatus() {
    if (binding == null) {
      return;
    }
    if (windowsRemoteEnabled) {
      applyWindowsRemoteStatus();
      return;
    }
    lastStatusElapsedMs = SystemClock.elapsedRealtime();
    binding.glassesStatusText.setText(buildGlassesStatus());
    binding.outputStatusText.setText(buildOutputStatus());
    binding.trackingStatusText.setText(buildTrackingStatus());
    binding.playbackStatusText.setText(buildPlaybackStatus());
  }

  private String buildGlassesStatus() {
    if (nrealManager == null) {
      return "Glasses: initializing";
    }
    String status = nrealManager.isDeviceConnected()
        ? (nrealManager.isDeviceStreaming() ? "USB connected, IMU streaming" : "USB connected")
        : "USB disconnected";
    if (lastDeviceMessage.length() > 0) {
      status += " - " + lastDeviceMessage;
    }
    return "Glasses: " + status;
  }

  private String buildOutputStatus() {
    if (presentation == null) {
      return "Output: no external Air display";
    }
    Display display = presentation.getDisplay();
    Display.Mode mode = display.getMode();
    String modeText = mode == null
        ? display.getName()
        : String.format(Locale.US, "%s, %dx%d @ %.0fHz",
        display.getName(),
        mode.getPhysicalWidth(),
        mode.getPhysicalHeight(),
        mode.getRefreshRate());
    float renderFps = presentation.getRenderFramesPerSecond();
    return "Output: " + modeText + (presentation.isStereoOutput() ? ", SBS stereo" : ", 2D mirror mode")
        + (renderFps > 0f ? String.format(Locale.US, ", rendering %.0f fps", renderFps) : "");
  }

  private String buildTrackingStatus() {
    if (lastImuElapsedMs <= 0L) {
      return "Tracking: waiting for Nreal Air IMU";
    }
    long ageMs = SystemClock.elapsedRealtime() - lastImuElapsedMs;
    String status = ageMs < 1000L ? "live" : "stale";
    if (latestImuData == null) {
      return "Tracking: " + status;
    }
    float[] gyro = latestImuData.getGyroscopeRadiansPerSecond();
    return String.format(Locale.US, "Tracking: %s, gyro %.2f %.2f %.2f rad/s, center %s, horizon %s",
        status,
        gyro[0],
        gyro[1],
        gyro[2],
        formatDegrees(sceneCenterDegrees),
        formatDegrees(horizonDegrees));
  }

  private String buildPlaybackStatus() {
    if (currentVideo == null || player == null) {
      return "Idle";
    }
    if (playbackMessage.length() > 0) {
      return "Playback error: " + playbackMessage;
    }

    String state;
    switch (player.getPlaybackState()) {
      case Player.STATE_BUFFERING:
        state = "Buffering";
        break;
      case Player.STATE_READY:
        state = player.isPlaying() ? "Playing" : "Paused";
        break;
      case Player.STATE_ENDED:
        state = "Ended";
        break;
      case Player.STATE_IDLE:
      default:
        state = "Preparing";
        break;
    }
    VideoSize videoSize = player.getVideoSize();
    if (videoSize != null && videoSize.width > 0 && videoSize.height > 0) {
      state += String.format(Locale.US, " - %dx%d", videoSize.width, videoSize.height);
    }
    return smoothLoopStatus.isEmpty() ? state : state + " - " + smoothLoopStatus;
  }

  private void renderRecentVideos() {
    AppLog.d(TAG, () -> "Rendering recent videos: count=" + recentVideos.size());
    binding.recentVideosContainer.removeAllViews();
    if (recentVideos.isEmpty()) {
      TextView empty = new TextView(this);
      empty.setText("No recent videos");
      empty.setTextColor(getColor(R.color.muted));
      empty.setTextSize(14);
      empty.setPadding(0, dp(8), 0, dp(8));
      binding.recentVideosContainer.addView(empty);
      return;
    }

    for (RecentVideo video : recentVideos) {
      LinearLayout row = new LinearLayout(this);
      row.setOrientation(LinearLayout.HORIZONTAL);
      row.setGravity(android.view.Gravity.CENTER_VERTICAL);
      row.setPadding(dp(10), dp(10), dp(10), dp(10));
      if (currentVideo != null && currentVideo.uri.equals(video.uri)) {
        row.setBackgroundColor(getColor(R.color.panel_alt));
      }

      LinearLayout textColumn = new LinearLayout(this);
      textColumn.setOrientation(LinearLayout.VERTICAL);
      LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
      textColumn.setLayoutParams(textParams);

      TextView title = new TextView(this);
      title.setText(video.title);
      title.setTextColor(getColor(R.color.ink));
      title.setTextSize(15);
      title.setMaxLines(2);
      textColumn.addView(title);

      TextView meta = new TextView(this);
      meta.setText(formatRecentMeta(video));
      meta.setTextColor(getColor(R.color.muted));
      meta.setTextSize(13);
      textColumn.addView(meta);

      MaterialButton playButton = new MaterialButton(this);
      playButton.setText("Play");
      playButton.setIconResource(R.drawable.ic_play_arrow_24);
      playButton.setMinWidth(0);
      playButton.setEnabled(!windowsRemoteEnabled);
      playButton.setOnClickListener(v -> {
        if (!windowsRemoteEnabled) {
          playLocalVideo(video);
        }
      });
      LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48));
      buttonParams.setMargins(dp(10), 0, 0, 0);

      MaterialButton removeButton = new MaterialButton(this);
      removeButton.setText("");
      removeButton.setIconResource(R.drawable.ic_delete_24);
      removeButton.setIconPadding(0);
      removeButton.setMinWidth(0);
      removeButton.setMinimumWidth(0);
      removeButton.setPadding(0, 0, 0, 0);
      removeButton.setContentDescription("Remove " + video.title + " from recent videos");
      removeButton.setOnClickListener(v -> removeRecentVideo(video));
      LinearLayout.LayoutParams removeButtonParams = new LinearLayout.LayoutParams(dp(30), dp(48));
      removeButtonParams.setMargins(dp(6), 0, 0, 0);

      row.addView(textColumn);
      row.addView(playButton, buttonParams);
      row.addView(removeButton, removeButtonParams);
      binding.recentVideosContainer.addView(row);
    }
  }

  private void renderServerDialogRows() {
    if (serverVideoAdapter == null) {
      AppLog.d(TAG, "Skipping server row render: adapter is null");
      return;
    }
    List<ServerVideo> visible = getVisibleServerVideos();
    AppLog.d(TAG, () -> "Rendering server rows: visible=" + visible.size()
        + ", tab=" + serverDialogTab
        + ", search=" + normalizedServerSearchQuery());
    serverVideoAdapter.setVideos(visible);
    String searchQuery = normalizedServerSearchQuery();
    boolean unseenTab = "unseen".equals(serverDialogTab);
    if (visible.isEmpty()) {
      String serverUrl = normalizeServerUrl(binding.serverUrlEditText == null ? "" : String.valueOf(binding.serverUrlEditText.getText()));
      if (searchQuery.length() > 0) {
        setServerDialogStatus("No matches for \"" + serverSearchQuery.trim() + "\"");
      } else {
        setServerDialogStatus(unseenTab
            ? "No unseen server videos"
            : serverUrl.length() == 0 ? "Set a server URL in Settings" : "No server videos loaded");
      }
      return;
    }
    if (searchQuery.length() > 0) {
      int total = serverVideos.size();
      if (unseenTab) {
        total = 0;
        for (ServerVideo video : serverVideos) {
          if (video.watchedTimeMs < SERVER_UNSEEN_WATCH_LIMIT_MS) {
            total++;
          }
        }
      }
      setServerDialogStatus(visible.size() + " of " + total + " server videos");
    } else {
      setServerDialogStatus(visible.size() + (unseenTab ? " unseen videos" : " server videos"));
    }
    prefetchThumbnails(visible, preferredServerPrefetchStart(visible), SERVER_THUMBNAIL_PREFETCH_COUNT);
  }

  private void openServerLibraryDialog() {
    AppLog.i(TAG, () -> "Opening server library dialog: loadedThisSession=" + serverVideosLoadedThisSession
        + ", serverVideos=" + serverVideos.size()
        + ", playedVideos=" + serverPlayedVideos.size()
        + ", tab=" + serverDialogTab);
    Dialog dialog = new Dialog(this);
    serverDialog = dialog;
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(dp(16), dp(14), dp(16), dp(12));
    root.setBackgroundColor(getColor(R.color.panel));

    TextView title = new TextView(this);
    title.setText(comparison != null && comparison.picking() ? "Choose comparison version" : "Server videos");
    title.setTextColor(getColor(R.color.ink));
    title.setTextSize(20);
    title.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
    root.addView(title, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

    MaterialButton refreshButton = new MaterialButton(this);
    refreshButton.setText("Refresh");
    LinearLayout.LayoutParams refreshParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
    refreshParams.setMargins(0, dp(10), 0, 0);
    root.addView(refreshButton, refreshParams);

    LinearLayout controlsRow = new LinearLayout(this);
    controlsRow.setOrientation(LinearLayout.HORIZONTAL);
    controlsRow.setGravity(Gravity.CENTER_VERTICAL);
    controlsRow.setPadding(0, dp(8), 0, 0);

    Spinner sortSpinner = new Spinner(this);
    String[] sorts = {SORT_NAME_ASC, SORT_NAME_DESC, SORT_NEWEST, SORT_OLDEST, SORT_LONGEST, SORT_SHORTEST};
    ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, sorts);
    sortSpinner.setAdapter(adapter);
    String selectedSort = settingsPreferences.getString(PREF_SERVER_SORT, SORT_NAME_ASC);
    for (int i = 0; i < sorts.length; i++) {
      if (sorts[i].equals(selectedSort)) {
        sortSpinner.setSelection(i);
        break;
      }
    }
    controlsRow.addView(sortSpinner, new LinearLayout.LayoutParams(0, dp(52), 1.0f));

    CheckBox jumpCheckBox = new CheckBox(this);
    jumpCheckBox.setText("Jump to last");
    jumpCheckBox.setTextColor(getColor(R.color.ink));
    jumpCheckBox.setChecked(settingsPreferences.getBoolean(PREF_SERVER_JUMP_LAST, true));
    controlsRow.addView(jumpCheckBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)));
    root.addView(controlsRow);

    LinearLayout navRow = new LinearLayout(this);
    navRow.setOrientation(LinearLayout.HORIZONTAL);
    navRow.setGravity(Gravity.CENTER_VERTICAL);

    MaterialButton previousButton = new MaterialButton(this);
    previousButton.setText("Previous");
    navRow.addView(previousButton, new LinearLayout.LayoutParams(0, dp(48), 1.0f));

    MaterialButton nextButton = new MaterialButton(this);
    nextButton.setText("Next");
    LinearLayout.LayoutParams nextParams = new LinearLayout.LayoutParams(0, dp(48), 1.0f);
    nextParams.setMargins(dp(8), 0, 0, 0);
    navRow.addView(nextButton, nextParams);
    root.addView(navRow);

    LinearLayout tabRow = new LinearLayout(this);
    tabRow.setOrientation(LinearLayout.HORIZONTAL);
    tabRow.setPadding(0, dp(8), 0, 0);
    serverDialogTabLibrary = makeServerTab("Library");
    serverDialogTabUnseen = makeServerTab("Unseen");
    tabRow.addView(serverDialogTabLibrary, new LinearLayout.LayoutParams(0, dp(42), 1.0f));
    tabRow.addView(serverDialogTabUnseen, new LinearLayout.LayoutParams(0, dp(42), 1.0f));
    MaterialButton searchButton = new MaterialButton(this);
    searchButton.setText("");
    searchButton.setIconResource(R.drawable.ic_search_24);
    searchButton.setIconPadding(0);
    searchButton.setMinWidth(0);
    searchButton.setMinimumWidth(0);
    searchButton.setPadding(0, 0, 0, 0);
    searchButton.setContentDescription("Search server videos");
    LinearLayout.LayoutParams searchButtonParams = new LinearLayout.LayoutParams(dp(42), dp(42));
    searchButtonParams.setMargins(dp(8), 0, 0, 0);
    tabRow.addView(searchButton, searchButtonParams);
    root.addView(tabRow);

    serverSearchRow = new LinearLayout(this);
    serverSearchRow.setOrientation(LinearLayout.HORIZONTAL);
    serverSearchRow.setGravity(Gravity.CENTER_VERTICAL);
    serverSearchRow.setPadding(0, dp(8), 0, 0);
    serverSearchRow.setVisibility(serverSearchQuery.length() == 0 ? View.GONE : View.VISIBLE);

    serverSearchEditText = new EditText(this);
    serverSearchEditText.setSingleLine(true);
    serverSearchEditText.setHint("Search server videos");
    serverSearchEditText.setTextColor(getColor(R.color.ink));
    serverSearchEditText.setHintTextColor(getColor(R.color.muted));
    serverSearchEditText.setText(serverSearchQuery);
    serverSearchRow.addView(serverSearchEditText, new LinearLayout.LayoutParams(0, dp(48), 1.0f));

    MaterialButton clearSearchButton = new MaterialButton(this);
    clearSearchButton.setText("");
    clearSearchButton.setIconResource(R.drawable.ic_close_24);
    clearSearchButton.setIconPadding(0);
    clearSearchButton.setMinWidth(0);
    clearSearchButton.setMinimumWidth(0);
    clearSearchButton.setPadding(0, 0, 0, 0);
    clearSearchButton.setContentDescription("Clear server search");
    LinearLayout.LayoutParams clearSearchParams = new LinearLayout.LayoutParams(dp(44), dp(48));
    clearSearchParams.setMargins(dp(8), 0, 0, 0);
    serverSearchRow.addView(clearSearchButton, clearSearchParams);
    root.addView(serverSearchRow);

    serverDialogStatusText = new TextView(this);
    serverDialogStatusText.setTextColor(getColor(R.color.muted));
    serverDialogStatusText.setTextSize(14);
    serverDialogStatusText.setPadding(0, dp(8), 0, dp(4));
    root.addView(serverDialogStatusText);

    serverVideoRecyclerView = new RecyclerView(this);
    serverVideoRecyclerView.setHasFixedSize(false);
    serverVideoRecyclerView.setItemViewCacheSize(12);
    serverVideoRecyclerView.setLayoutManager(new LinearLayoutManager(this));
    serverVideoAdapter = new ServerVideoAdapter();
    serverVideoRecyclerView.setAdapter(serverVideoAdapter);
    root.addView(serverVideoRecyclerView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

    MaterialButton closeButton = new MaterialButton(this);
    closeButton.setText("Close");
    closeButton.setOnClickListener(v -> dialog.dismiss());
    root.addView(closeButton, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

    refreshButton.setOnClickListener(v -> loadServerVideos(refreshButton, true));
    sortSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
      @Override
      public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
        settingsPreferences.edit().putString(PREF_SERVER_SORT, sorts[position]).apply();
        renderServerDialogRows();
        jumpToLastServerVideo();
      }

      @Override
      public void onNothingSelected(android.widget.AdapterView<?> parent) {
      }
    });
    jumpCheckBox.setOnCheckedChangeListener((buttonView, isChecked) -> {
      settingsPreferences.edit().putBoolean(PREF_SERVER_JUMP_LAST, isChecked).apply();
      if (isChecked) {
        jumpToLastServerVideo();
      }
    });
    previousButton.setOnClickListener(v -> playAdjacentServerVideo(-1));
    nextButton.setOnClickListener(v -> playAdjacentServerVideo(1));
    searchButton.setOnClickListener(v -> {
      if (serverSearchRow == null || serverSearchEditText == null) {
        return;
      }
      serverSearchRow.setVisibility(View.VISIBLE);
      serverSearchEditText.requestFocus();
      Window dialogWindow = dialog.getWindow();
      if (dialogWindow != null) {
        dialogWindow.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
      }
    });
    serverSearchEditText.addTextChangedListener(new TextWatcher() {
      @Override
      public void beforeTextChanged(CharSequence s, int start, int count, int after) {
      }

      @Override
      public void onTextChanged(CharSequence s, int start, int before, int count) {
        serverSearchQuery = String.valueOf(s);
        renderServerDialogRows();
      }

      @Override
      public void afterTextChanged(Editable s) {
      }
    });
    clearSearchButton.setOnClickListener(v -> clearServerSearch());
    serverDialogTabLibrary.setOnClickListener(v -> {
      serverDialogTab = "library";
      updateServerTabs();
      renderServerDialogRows();
      jumpToLastServerVideo();
    });
    serverDialogTabUnseen.setOnClickListener(v -> {
      serverDialogTab = "unseen";
      updateServerTabs();
      renderServerDialogRows();
      jumpToLastServerVideo();
    });

    dialog.setContentView(root);
    dialog.setOnDismissListener(d -> {
      if (comparison != null) comparison.cancelPick();
      AppLog.i(TAG, "Server library dialog dismissed");
      serverDialog = null;
      serverVideoRecyclerView = null;
      serverVideoAdapter = null;
      serverDialogStatusText = null;
      serverSearchRow = null;
      serverSearchEditText = null;
    });
    dialog.show();
    Window shownWindow = dialog.getWindow();
    if (shownWindow != null) {
      shownWindow.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }
    updateServerTabs();
    boolean startedAutoLoad = false;
    String currentServerUrl = normalizeServerUrl(binding.serverUrlEditText == null ? "" : String.valueOf(binding.serverUrlEditText.getText()));
    if (!serverVideosLoadedThisSession && currentServerUrl.length() > 0) {
      startedAutoLoad = true;
      AppLog.i(TAG, () -> "Auto-loading server videos for dialog: url=" + currentServerUrl);
      loadServerVideos(refreshButton, false);
    } else if (serverVideosLoadedThisSession && !currentServerUrl.equals(serverLoadedUrlThisSession)) {
      setServerDialogStatus("Refresh to use the Settings server URL");
    } else {
      setServerDialogStatus(serverVideos.isEmpty() ? "Set a server URL in Settings" : serverVideos.size() + " server videos");
    }
    if (!startedAutoLoad) {
      renderServerDialogRows();
    }
  }

  private TextView makeServerTab(String text) {
    TextView tab = new TextView(this);
    tab.setText(text);
    tab.setGravity(Gravity.CENTER);
    tab.setTextSize(15);
    tab.setTextColor(getColor(R.color.ink));
    return tab;
  }

  private void updateServerTabs() {
    if (serverDialogTabLibrary == null || serverDialogTabUnseen == null) {
      return;
    }
    serverDialogTabLibrary.setBackgroundColor("library".equals(serverDialogTab) ? getColor(R.color.panel_alt) : getColor(R.color.panel));
    serverDialogTabUnseen.setBackgroundColor("unseen".equals(serverDialogTab) ? getColor(R.color.panel_alt) : getColor(R.color.panel));
  }

  private void setServerDialogStatus(String status) {
    AppLog.d(TAG, () -> "Server dialog status: " + status);
    if (serverDialogStatusText != null) {
      serverDialogStatusText.setText(status);
    }
  }

  private void clearServerSearch() {
    AppLog.i(TAG, () -> "Clearing server search: previousQuery=" + serverSearchQuery);
    serverSearchQuery = "";
    if (serverSearchEditText != null && serverSearchEditText.length() > 0) {
      serverSearchEditText.setText("");
    }
    if (serverSearchRow != null) {
      serverSearchRow.setVisibility(View.GONE);
    }
    renderServerDialogRows();
  }

  private List<ServerVideo> getVisibleServerVideos() {
    List<ServerVideo> source = serverVideos;
    List<ServerVideo> videos = new ArrayList<>();
    String query = normalizedServerSearchQuery();
    String[] queryTerms = query.length() == 0 ? new String[0] : query.split(" ");
    String selectedVideoId = currentSelectedServerVideoId();
    for (ServerVideo video : source) {
      if ("unseen".equals(serverDialogTab)
          && video.watchedTimeMs >= SERVER_UNSEEN_WATCH_LIMIT_MS
          && !video.id.equals(selectedVideoId)) {
        continue;
      }
      if (query.length() == 0 || matchesServerSearch(video, queryTerms)) {
        videos.add(video);
      }
    }
    String sort = settingsPreferences.getString(PREF_SERVER_SORT, SORT_NAME_ASC);
    videos.sort((left, right) -> compareServerVideos(left, right, sort));
    return videos;
  }

  private String currentSelectedServerVideoId() {
    if (windowsRemoteEnabled && windowsRemoteState != null
        && windowsRemoteState.currentServerId.length() > 0) {
      return windowsRemoteState.currentServerId;
    }
    return currentServerVideo == null ? "" : currentServerVideo.id;
  }

  private String normalizedServerSearchQuery() {
    return SearchMatcher.normalize(serverSearchQuery);
  }

  private boolean matchesServerSearch(ServerVideo video, String[] queryTerms) {
    return SearchMatcher.matches(video.searchText, queryTerms);
  }

  private int compareServerVideos(ServerVideo left, ServerVideo right, String sort) {
    if (SORT_NAME_DESC.equals(sort)) {
      return right.displayTitle().compareToIgnoreCase(left.displayTitle());
    }
    if (SORT_NEWEST.equals(sort)) {
      return Long.compare(right.modifiedMs, left.modifiedMs);
    }
    if (SORT_OLDEST.equals(sort)) {
      return Long.compare(left.modifiedMs, right.modifiedMs);
    }
    if (SORT_LONGEST.equals(sort)) {
      return Long.compare(right.durationMs, left.durationMs);
    }
    if (SORT_SHORTEST.equals(sort)) {
      return Long.compare(left.durationMs, right.durationMs);
    }
    return left.displayTitle().compareToIgnoreCase(right.displayTitle());
  }

  private void playAdjacentServerVideo(int direction) {
    List<ServerVideo> visible = getVisibleServerVideos();
    if (visible.isEmpty()) {
      AppLog.d(TAG, () -> "Adjacent server playback ignored: no visible videos, direction=" + direction);
      return;
    }
    String currentId = currentSelectedServerVideoId();
    if (currentId.length() == 0) {
      currentId = latestServerHistoryId();
    }
    int index = -1;
    for (int i = 0; i < visible.size(); i++) {
      if (visible.get(i).id.equals(currentId)) {
        index = i;
        break;
      }
    }
    int target = index < 0 ? 0 : Math.max(0, Math.min(visible.size() - 1, index + direction));
    final int fromIndex = index;
    final int targetIndex = target;
    final String targetId = visible.get(target).id;
    AppLog.i(TAG, () -> "Adjacent server playback: direction=" + direction
        + ", fromIndex=" + fromIndex
        + ", targetIndex=" + targetIndex
        + ", targetId=" + targetId);
    playServerVideo(visible.get(target));
  }

  private void jumpToLastServerVideo() {
    if (serverVideoRecyclerView == null || !settingsPreferences.getBoolean(PREF_SERVER_JUMP_LAST, true)) {
      return;
    }
    String lastId = latestServerHistoryId();
    if (lastId.length() == 0) {
      return;
    }
    List<ServerVideo> visible = getVisibleServerVideos();
    int index = -1;
    for (int i = 0; i < visible.size(); i++) {
      if (visible.get(i).id.equals(lastId)) {
        index = i;
        break;
      }
    }
    if (index >= 0) {
      int targetIndex = index;
      AppLog.d(TAG, () -> "Jumping server list to last video: id=" + lastId
          + ", index=" + targetIndex);
      serverVideoRecyclerView.post(() -> {
        RecyclerView.LayoutManager manager = serverVideoRecyclerView.getLayoutManager();
        if (manager instanceof LinearLayoutManager) {
          ((LinearLayoutManager) manager).scrollToPositionWithOffset(targetIndex, dp(24));
        } else {
          serverVideoRecyclerView.scrollToPosition(targetIndex);
        }
      });
    }
  }

  private ServerListScrollAnchor captureServerListScrollAnchor() {
    if (serverVideoRecyclerView == null) return null;
    RecyclerView.LayoutManager manager = serverVideoRecyclerView.getLayoutManager();
    if (!(manager instanceof LinearLayoutManager)) return null;
    LinearLayoutManager layoutManager = (LinearLayoutManager) manager;
    int position = layoutManager.findFirstVisibleItemPosition();
    if (position < 0) return null;
    List<ServerVideo> visible = getVisibleServerVideos();
    if (position >= visible.size()) return null;
    View firstVisible = layoutManager.findViewByPosition(position);
    int offset = firstVisible == null ? 0 : firstVisible.getTop() - serverVideoRecyclerView.getPaddingTop();
    return new ServerListScrollAnchor(visible.get(position).id, position, offset);
  }

  private void restoreServerListScrollAnchor(ServerListScrollAnchor anchor) {
    if (anchor == null || serverVideoRecyclerView == null) return;
    RecyclerView recyclerView = serverVideoRecyclerView;
    List<ServerVideo> visible = getVisibleServerVideos();
    int targetPosition = -1;
    for (int i = 0; i < visible.size(); i++) {
      if (visible.get(i).id.equals(anchor.videoId)) {
        targetPosition = i;
        break;
      }
    }
    if (targetPosition < 0 && !visible.isEmpty()) {
      targetPosition = Math.min(anchor.fallbackPosition, visible.size() - 1);
    }
    if (targetPosition < 0) return;
    int finalTargetPosition = targetPosition;
    recyclerView.post(() -> {
      if (serverVideoRecyclerView != recyclerView) return;
      RecyclerView.LayoutManager manager = recyclerView.getLayoutManager();
      if (manager instanceof LinearLayoutManager) {
        ((LinearLayoutManager) manager).scrollToPositionWithOffset(finalTargetPosition, anchor.offsetPx);
      } else {
        recyclerView.scrollToPosition(finalTargetPosition);
      }
    });
  }

  private void positionServerListOnOpen() {
    if (serverVideoRecyclerView == null) return;
    if (settingsPreferences.getBoolean(PREF_SERVER_JUMP_LAST, true)) {
      jumpToLastServerVideo();
      return;
    }
    RecyclerView recyclerView = serverVideoRecyclerView;
    recyclerView.post(() -> {
      if (serverVideoRecyclerView != recyclerView) return;
      RecyclerView.LayoutManager manager = recyclerView.getLayoutManager();
      if (manager instanceof LinearLayoutManager) {
        ((LinearLayoutManager) manager).scrollToPositionWithOffset(0, 0);
      } else {
        recyclerView.scrollToPosition(0);
      }
    });
  }

  private void toggleServerDeleteFlag(ServerVideo video) {
    boolean nextFlag = !video.flaggedForDeletion;
    String serverUrl = settingsPreferences.getString(PREF_SERVER_URL, "");
    if (serverUrl.length() == 0) {
      AppLog.w(TAG, () -> "Delete flag toggle skipped: missing server URL, videoId=" + video.id);
      return;
    }
    AppLog.i(TAG, () -> "Toggling server delete flag: videoId=" + video.id
        + ", nextFlag=" + nextFlag);
    setServerDialogStatus(nextFlag ? "Flagging for deletion..." : "Undoing deletion flag...");
    new Thread(() -> {
      try {
        URL url = new URL(serverUrl + "/videos/" + video.id + "/delete-flag?flagged=" + nextFlag);
        long startedMs = SystemClock.elapsedRealtime();
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(15000);
        setServerApiKeyHeader(connection);
        int statusCode = connection.getResponseCode();
        String body = readFully(statusCode >= 200 && statusCode < 300 ? connection.getInputStream() : connection.getErrorStream());
        connection.disconnect();
        long elapsedMs = SystemClock.elapsedRealtime() - startedMs;
        AppLog.d(TAG, () -> "Delete flag response: videoId=" + video.id
            + ", status=" + statusCode
            + ", elapsedMs=" + elapsedMs);
        if (statusCode < 200 || statusCode >= 300) {
          throw new IOException("HTTP " + statusCode + (body.length() > 0 ? ": " + body : ""));
        }
        uiHandler.post(() -> {
          video.flaggedForDeletion = nextFlag;
          ServerVideo played = findServerVideo(serverPlayedVideos, video.id);
          if (played != null) {
            played.flaggedForDeletion = nextFlag;
          }
          setServerDialogStatus(nextFlag ? "Flagged for deletion" : "Deletion flag undone");
          renderServerDialogRows();
        });
      } catch (IOException e) {
        AppLog.w(TAG, "Delete flag update failed: videoId=" + video.id, e);
        uiHandler.post(() -> setServerDialogStatus("Delete flag failed: " + e.getMessage()));
      }
    }, "server-delete-flag").start();
  }

  private void loadThumbnail(ServerVideo video, ImageView imageView) {
    if (video.thumbnailUrl.length() == 0) {
      AppLog.v(TAG, () -> "Thumbnail skipped: no URL for videoId=" + video.id);
      imageView.setImageDrawable(null);
      return;
    }
    Bitmap cached = getCachedThumbnail(video.thumbnailUrl);
    imageView.setTag(video.thumbnailUrl);
    if (cached != null) {
      AppLog.v(TAG, () -> "Thumbnail cache hit: videoId=" + video.id);
      imageView.setImageBitmap(cached);
      return;
    }
    AppLog.v(TAG, () -> "Thumbnail load queued: videoId=" + video.id
        + ", url=" + video.thumbnailUrl);
    imageView.setImageDrawable(null);
    int generation = thumbnailLoadGeneration;
    thumbnailExecutor.execute(() -> {
      if (generation != thumbnailLoadGeneration) {
        return;
      }
      HttpURLConnection connection = null;
      try {
        connection = (HttpURLConnection) new URL(video.thumbnailUrl).openConnection();
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(15000);
        connection.setUseCaches(true);
        int statusCode = connection.getResponseCode();
        if (statusCode < 200 || statusCode >= 300) {
          AppLog.v(TAG, () -> "Thumbnail load failed with HTTP status: videoId=" + video.id
              + ", status=" + statusCode);
          return;
        }
        Bitmap bitmap;
        try (InputStream stream = connection.getInputStream()) {
          bitmap = BitmapFactory.decodeStream(stream);
        }
        if (bitmap != null && generation == thumbnailLoadGeneration) {
          putCachedThumbnail(video.thumbnailUrl, bitmap);
          AppLog.v(TAG, () -> "Thumbnail loaded: videoId=" + video.id
              + ", width=" + bitmap.getWidth()
              + ", height=" + bitmap.getHeight());
          uiHandler.post(() -> {
            if (generation != thumbnailLoadGeneration) {
              return;
            }
            Object tag = imageView.getTag();
            if (video.thumbnailUrl.equals(tag)) {
              imageView.setImageBitmap(bitmap);
            }
          });
        }
      } catch (IOException ignored) {
        AppLog.v(TAG, () -> "Thumbnail load failed: videoId=" + video.id
            + ", error=" + ignored.getMessage());
      } finally {
        if (connection != null) {
          connection.disconnect();
        }
      }
    });
  }

  private int preferredServerPrefetchStart(List<ServerVideo> videos) {
    if (!settingsPreferences.getBoolean(PREF_SERVER_JUMP_LAST, true)) {
      return 0;
    }
    String lastId = currentServerVideo != null
        ? currentServerVideo.id
        : latestServerHistoryId();
    if (lastId.length() == 0) {
      return 0;
    }
    for (int i = 0; i < videos.size(); i++) {
      if (videos.get(i).id.equals(lastId)) {
        return Math.max(0, i - 2);
      }
    }
    return 0;
  }

  private void prefetchThumbnails(List<ServerVideo> videos, int start, int count) {
    int limit = Math.min(start + count, videos.size());
    AppLog.d(TAG, () -> "Prefetching thumbnails: start=" + start
        + ", limit=" + limit
        + ", totalVisible=" + videos.size());
    for (int i = Math.max(0, start); i < limit; i++) {
      String thumbnailUrl = videos.get(i).thumbnailUrl;
      if (thumbnailUrl.length() == 0 || getCachedThumbnail(thumbnailUrl) != null) {
        continue;
      }
      int generation = thumbnailLoadGeneration;
      thumbnailExecutor.execute(() -> fetchThumbnailIntoCache(thumbnailUrl, generation));
    }
  }

  private void fetchThumbnailIntoCache(String thumbnailUrl, int generation) {
    if (generation != thumbnailLoadGeneration) {
      return;
    }
    if (getCachedThumbnail(thumbnailUrl) != null) {
      AppLog.v(TAG, () -> "Thumbnail prefetch skipped: already cached, url=" + thumbnailUrl);
      return;
    }
    if (!thumbnailsInFlight.add(thumbnailUrl)) {
      AppLog.v(TAG, () -> "Thumbnail prefetch skipped: already in flight, url=" + thumbnailUrl);
      return;
    }
    HttpURLConnection connection = null;
    try {
      connection = (HttpURLConnection) new URL(thumbnailUrl).openConnection();
      connection.setConnectTimeout(8000);
      connection.setReadTimeout(15000);
      connection.setUseCaches(true);
      int statusCode = connection.getResponseCode();
      if (statusCode < 200 || statusCode >= 300) {
        AppLog.v(TAG, () -> "Thumbnail prefetch HTTP failure: status=" + statusCode
            + ", url=" + thumbnailUrl);
        return;
      }
      Bitmap bitmap;
      try (InputStream stream = connection.getInputStream()) {
        bitmap = BitmapFactory.decodeStream(stream);
      }
      if (bitmap != null && generation == thumbnailLoadGeneration) {
        putCachedThumbnail(thumbnailUrl, bitmap);
        AppLog.v(TAG, () -> "Thumbnail prefetched: width=" + bitmap.getWidth()
            + ", height=" + bitmap.getHeight()
            + ", url=" + thumbnailUrl);
      }
    } catch (IOException ignored) {
      AppLog.v(TAG, () -> "Thumbnail prefetch failed: url=" + thumbnailUrl
          + ", error=" + ignored.getMessage());
    } finally {
      if (connection != null) {
        connection.disconnect();
      }
      thumbnailsInFlight.remove(thumbnailUrl);
    }
  }

  private String formatServerMeta(ServerVideo video) {
    List<String> parts = new ArrayList<>();
    if (video.fileDate.length() > 0) {
      parts.add(video.fileDate);
    }
    parts.add(formatTime(video.durationMs));
    parts.add(formatBytes(video.size));
    if (video.lastPositionMs > 0L) {
      parts.add("Resume " + formatTime(video.lastPositionMs));
    }
    if (video.watchedTimeMs > 0L) {
      parts.add("Watched " + formatWatchedTime(video.watchedTimeMs));
    }
    return joinParts(parts);
  }

  private Bitmap getCachedThumbnail(String thumbnailUrl) {
    synchronized (thumbnailCache) {
      return thumbnailCache.get(thumbnailUrl);
    }
  }

  private void putCachedThumbnail(String thumbnailUrl, Bitmap bitmap) {
    synchronized (thumbnailCache) {
      thumbnailCache.put(thumbnailUrl, bitmap);
    }
  }

  private RecentVideo findRecentVideo(Uri uri) {
    for (RecentVideo video : recentVideos) {
      if (video.uri.equals(uri)) {
        return video;
      }
    }
    return null;
  }

  private static RecentVideo copyRecentVideo(RecentVideo video) {
    return new RecentVideo(
        video.uri,
        video.title,
        video.size,
        video.lastPositionMs,
        video.watchedTimeMs,
        video.durationMs,
        video.projectionMode);
  }

  private void resetPresentedFrameCadence() {
    presentedCadenceWindowStartNs = 0L;
    lastPresentedFrameNs = 0L;
    maxPresentedFrameGapNs = 0L;
    presentedFramesInWindow = 0;
    presentedFrameGapsOver20Ms = 0;
    presentedFrameGapsOver33Ms = 0;
  }

  private void setIncognitoMode(boolean enabled) {
    if (incognitoMode == enabled) {
      return;
    }

    if (enabled) {
      // Persist the real session up to this boundary, then detach mutable per-video state so
      // test playback cannot leak back into the in-memory recent/server history objects.
      saveCurrentVideoProgress();
      if (currentVideo != null) {
        currentVideo = copyRecentVideo(currentVideo);
      }
      if (currentServerVideo != null) {
        currentServerVideo = currentServerVideo.copy();
      }
      incognitoMode = true;
    } else {
      incognitoMode = false;
      if (currentVideo != null) {
        if (currentVideoFromServer && currentServerVideo != null) {
          ServerVideo persistedServerVideo = findServerVideo(serverVideos, currentServerVideo.id);
          if (persistedServerVideo != null) {
            currentServerVideo = persistedServerVideo;
            currentVideo = new RecentVideo(
                persistedServerVideo.uri,
                persistedServerVideo.displayTitle(),
                persistedServerVideo.size,
                persistedServerVideo.lastPositionMs,
                persistedServerVideo.watchedTimeMs,
                persistedServerVideo.durationMs,
                persistedServerVideo.projectionMode);
          }
        } else {
          RecentVideo persistedVideo = findRecentVideo(currentVideo.uri);
          if (persistedVideo != null) {
            currentVideo = persistedVideo;
          } else {
            RecentVideoStore.upsert(this, recentVideos, currentVideo);
            renderRecentVideos();
          }
        }
      }
    }

    settingsPreferences.edit().putBoolean(PREF_INCOGNITO_MODE, incognitoMode).apply();
    resetPresentedFrameCadence();
    watchTimeTrackingActive = false;
    lastWatchTimeElapsedMs = SystemClock.elapsedRealtime();
    if (!incognitoMode) {
      resetWatchTimeTracking();
      flushPendingServerHistorySyncs();
    }
    AppLog.i(TAG, "Incognito mode changed: enabled=" + incognitoMode);
  }

  private void confirmClearRecentVideos(String title, String message, Runnable onConfirm) {
    new MaterialAlertDialogBuilder(this)
        .setTitle(title)
        .setMessage(message)
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Clear", (dialog, which) -> onConfirm.run())
        .show();
  }

  private void clearLocalRecentVideos() {
    AppLog.i(TAG, () -> "Clearing local recent videos: count=" + recentVideos.size()
        + ", currentFromServer=" + currentVideoFromServer);
    RecentVideoStore.clear(this, recentVideos);
    if (!currentVideoFromServer) {
      currentVideo = null;
      clearLoop();
      if (player != null) {
        player.stop();
        player.clearMediaItems();
      }
      updatePlaybackUi();
    }
    renderRecentVideos();
  }

  private void clearServerRecentVideos() {
    if (comparison != null) comparison.end();
    AppLog.i(TAG, () -> "Clearing server recent videos: count=" + serverPlayedVideos.size()
        + ", currentFromServer=" + currentVideoFromServer);
    serverPlayedVideos.clear();
    settingsPreferences.edit()
        .remove(PREF_SERVER_HISTORY_PENDING)
        .commit();
    queueClearServerHistory();
    if (currentVideoFromServer) {
      currentVideo = null;
      currentServerVideo = null;
      currentVideoFromServer = false;
      clearLoop();
      if (player != null) {
        player.stop();
        player.clearMediaItems();
      }
      updatePlaybackUi();
    }
    renderServerDialogRows();
  }

  private void removeRecentVideo(RecentVideo video) {
    AppLog.i(TAG, () -> "Removing recent video: title=" + video.title
        + ", uri=" + video.uri);
    recentVideos.remove(video);
    if (currentVideo != null && currentVideo.uri.equals(video.uri)) {
      currentVideo = null;
      resetLoop();
      if (player != null) {
        player.stop();
        player.clearMediaItems();
      }
    }
    RecentVideoStore.save(this, recentVideos);
    renderRecentVideos();
  }

  @SuppressWarnings("deprecation")
  private UsbDevice getUsbDeviceExtra(Intent intent) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
    }
    return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
  }

  private String queryDisplayName(Uri uri) {
    try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
      if (cursor != null && cursor.moveToFirst()) {
        int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
        if (index >= 0) {
          String displayName = cursor.getString(index);
          if (displayName != null && displayName.length() > 0) {
            return displayName;
          }
        }
      }
    }
    String path = uri.getLastPathSegment();
    String fallback = path == null || path.length() == 0 ? "Selected video" : path;
    AppLog.d(TAG, () -> "Using fallback display name for URI: " + fallback);
    return fallback;
  }

  private long querySize(Uri uri) {
    try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
      if (cursor != null && cursor.moveToFirst()) {
        int index = cursor.getColumnIndex(OpenableColumns.SIZE);
        if (index >= 0) {
          return Math.max(0L, cursor.getLong(index));
        }
      }
    } catch (RuntimeException ignored) {
      AppLog.w(TAG, "Could not query selected video size", ignored);
      return 0L;
    }
    AppLog.d(TAG, () -> "Selected video size unavailable: uri=" + uri);
    return 0L;
  }

  private long queryDuration(Uri uri) {
    MediaMetadataRetriever retriever = new MediaMetadataRetriever();
    try {
      retriever.setDataSource(this, uri);
      String duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
      long durationMs = duration == null ? 0L : Math.max(0L, Long.parseLong(duration));
      AppLog.d(TAG, () -> "Selected video duration: durationMs=" + durationMs);
      return durationMs;
    } catch (RuntimeException ignored) {
      AppLog.w(TAG, "Could not query selected video duration", ignored);
      return 0L;
    } finally {
      try {
        retriever.release();
      } catch (IOException | RuntimeException ignored) {
        AppLog.w(TAG, "Could not release metadata retriever cleanly", ignored);
        // Some platform builds throw from release after failed metadata reads.
      }
    }
  }

  private void saveCurrentVideoProgress() {
    if (comparingVideos()) return;
    if (incognitoMode) return;
    if (player == null || currentVideo == null) {
      AppLog.d(TAG, "Skipping progress save: no player or current video");
      return;
    }
    updateWatchTimeTracking();
    long duration = getKnownDuration();
    long position = Math.max(0L, playbackPositionMs());
    if (duration > 0 && duration - position < 2500L) {
      position = 0L;
    }
    currentVideo.lastPositionMs = position;
    currentVideo.durationMs = duration;
    currentVideo.projectionMode = projectionMode;
    final long savedPositionMs = position;
    AppLog.d(TAG, () -> "Saving video progress: current=" + currentVideoTitleForLog()
        + ", positionMs=" + savedPositionMs
        + ", watchedTimeMs=" + currentVideo.watchedTimeMs
        + ", durationMs=" + duration
        + ", projection=" + projectionModeName(projectionMode)
        + ", fromServer=" + currentVideoFromServer);
    if (currentVideoFromServer && currentServerVideo != null) {
      currentServerVideo.lastPositionMs = position;
      currentServerVideo.watchedTimeMs = currentVideo.watchedTimeMs;
      currentServerVideo.projectionMode = projectionMode;
      if (duration > 0L) {
        currentServerVideo.durationMs = duration;
      }
      upsertServerPlayedVideo(currentServerVideo);
      queueServerHistorySync(currentServerVideo, false);
      renderServerDialogRows();
    } else {
      RecentVideoStore.save(this, recentVideos);
    }
  }

  private void updateWatchTimeTracking() {
    boolean shouldTrack = !incognitoMode && player != null && currentVideo != null && player.isPlaying();
    long now = SystemClock.elapsedRealtime();
    if (watchTimeTrackingActive) {
      long elapsedMs = Math.max(0L, now - lastWatchTimeElapsedMs);
      if (elapsedMs > 0L && currentVideo != null) {
        currentVideo.watchedTimeMs += elapsedMs;
      }
    }
    watchTimeTrackingActive = shouldTrack;
    lastWatchTimeElapsedMs = now;
  }

  private void resetWatchTimeTracking() {
    watchTimeTrackingActive = !incognitoMode
        && player != null && currentVideo != null && player.isPlaying();
    lastWatchTimeElapsedMs = SystemClock.elapsedRealtime();
  }

  private void resetWatchTimeTrackingAnchor() {
    if (watchTimeTrackingActive) {
      lastWatchTimeElapsedMs = SystemClock.elapsedRealtime();
    }
  }

  private void applyViewPosition() {
    if (presentation != null) {
      AppLog.d(TAG, () -> "Applying view position: center=" + sceneCenterDegrees
          + ", horizon=" + horizonDegrees);
      presentation.setViewOffsetDegrees(sceneCenterDegrees, horizonDegrees);
    }
  }

  private void applyProjectionMode() {
    if (projectionMode == Vr180Renderer.PROJECTION_FLAT_STEREO) {
      discardLoopOpening();
      if (hasLoopTimeline()) {
        stopSmoothLoop(true);
        scheduleLoopBoundaryMessage();
        scheduleLoopUpdates();
      }
    }
    if (presentation != null) {
      AppLog.d(TAG, () -> "Applying projection mode: " + projectionModeName(projectionMode));
      presentation.setProjectionMode(projectionMode);
    }
  }

  private void saveCurrentProjectionMode() {
    if (comparingVideos()) return;
    if (incognitoMode) return;
    if (currentVideo == null) {
      return;
    }
    currentVideo.projectionMode = projectionMode;
    AppLog.d(TAG, () -> "Saving current projection mode: current=" + currentVideoTitleForLog()
        + ", projection=" + projectionModeName(projectionMode)
        + ", fromServer=" + currentVideoFromServer);
    if (currentVideoFromServer && currentServerVideo != null) {
      currentServerVideo.projectionMode = projectionMode;
      upsertServerPlayedVideo(currentServerVideo);
      queueServerHistorySync(currentServerVideo, false);
      renderServerDialogRows();
    } else {
      RecentVideoStore.save(this, recentVideos);
      renderRecentVideos();
    }
  }

  private void updateProjectionModeControl() {
    if (binding.projectionModeSpinner != null) {
      binding.projectionModeSpinner.setSelection(projectionModeIndex(projectionMode), false);
    }
  }

  private float loadPlaybackSpeed(RecentVideo video) {
    if (video == null || playbackSpeedPreferences == null) {
      return DEFAULT_PLAYBACK_SPEED;
    }
    float savedSpeed = playbackSpeedPreferences.getFloat(
        playbackSpeedPreferenceKey(video), DEFAULT_PLAYBACK_SPEED);
    return clamp(savedSpeed, PLAYBACK_SPEED_MIN, PLAYBACK_SPEED_MAX);
  }

  private void savePlaybackSpeedForCurrentVideo() {
    if (comparingVideos()) return;
    if (incognitoMode) return;
    if (currentVideo == null || playbackSpeedPreferences == null) {
      return;
    }
    playbackSpeedPreferences.edit()
        .putFloat(playbackSpeedPreferenceKey(currentVideo), playbackSpeed)
        .apply();
  }

  private String playbackSpeedPreferenceKey(RecentVideo video) {
    if (currentVideoFromServer && currentServerVideo != null && currentServerVideo.id != null
        && currentServerVideo.id.length() > 0) {
      return "server:" + currentServerVideo.id;
    }
    return "uri:" + video.uri;
  }

  private void applyPlaybackSpeed() {
    resetPresentedFrameCadence();
    if (player != null) {
      if (comparingVideos()) {
        comparison.setSpeed(playbackSpeed);
        return;
      }
      boolean acceleratedDecode = playbackSpeed > 1.05f;
      if (currentVideo != null && (acceleratedDecode != playerUsesAcceleratedDecode
          || (isContinuousLoop() && smoothLoopSource.usesReferencePrefix() != useReferencePrefix()))) {
        long positionMs = Math.max(0L, playbackPositionMs());
        boolean playWhenReady = player.getPlayWhenReady();
        if (isContinuousLoop()
            && startContinuousLoop(positionMs, playWhenReady, getKnownDuration())) {
          return;
        }
        clearLoopBoundaryMessage();
        preparePlayerForVideoPlayback(currentVideo);
        player.setMediaItem(MediaItem.fromUri(currentVideo.uri), positionMs);
        player.prepare();
        player.setPlaybackSpeed(playbackSpeed);
        player.setPlayWhenReady(playWhenReady);
        scheduleLoopBoundaryMessage();
      } else {
        player.setPlaybackSpeed(playbackSpeed);
      }
    }
  }

  private void updatePlaybackSpeedControl() {
    if (binding == null || binding.playbackSpeedSlider == null) {
      return;
    }
    updatingPlaybackSpeedUi = true;
    try {
      binding.playbackSpeedSlider.setValue(playbackSpeed * 100.0f);
      binding.playbackSpeedSlider.setEnabled(!windowsRemoteEnabled && currentVideo != null);
    } finally {
      updatingPlaybackSpeedUi = false;
    }
    updatePlaybackSpeedText();
  }

  private void updatePlaybackSpeedText() {
    if (binding != null && binding.playbackSpeedValue != null) {
      binding.playbackSpeedValue.setText(formatPlaybackSpeed(playbackSpeed));
    }
  }

  private static String formatPlaybackSpeed(float speed) {
    return String.format(Locale.US, "%.2fx", speed);
  }

  private void updateViewScaleText() {
    binding.viewScaleValue.setText(String.format(Locale.US, "%.2fx", viewScale));
  }

  private void updateViewPositionControls() {
    binding.sceneCenterValue.setText(formatDegrees(sceneCenterDegrees));
    binding.horizonValue.setText(formatDegrees(horizonDegrees));
  }

  private void saveProjectionSettings() {
    settingsPreferences.edit()
        .putFloat(PREF_SCENE_CENTER_DEGREES, sceneCenterDegrees)
        .putFloat(PREF_HORIZON_DEGREES, horizonDegrees)
        .apply();
  }

  private static int sanitizeProjectionMode(int value) {
    for (int mode : PROJECTION_MODE_VALUES) {
      if (mode == value) {
        return value;
      }
    }
    return Vr180Renderer.PROJECTION_EQUIRECT_VR180;
  }

  private static int projectionModeIndex(int value) {
    for (int i = 0; i < PROJECTION_MODE_VALUES.length; i++) {
      if (PROJECTION_MODE_VALUES[i] == value) {
        return i;
      }
    }
    return 0;
  }

  private long getKnownDuration() {
    if (windowsRemoteEnabled) {
      return windowsRemoteState == null ? 0L : windowsRemoteState.durationMs;
    }
    if (player == null) {
      return 0L;
    }
    if (hasLoopTimeline()) return smoothLoopFullDurationMs;
    long duration = player.getDuration();
    return duration == C.TIME_UNSET || duration < 0L ? 0L : duration;
  }

  private String formatRecentMeta(RecentVideo video) {
    if (video.durationMs <= 0L) {
      return "Ready";
    }
    if (video.lastPositionMs <= 0L) {
      return video.watchedTimeMs > 0L
          ? formatTime(video.durationMs) + " | Watched " + formatWatchedTime(video.watchedTimeMs)
          : formatTime(video.durationMs);
    }
    String meta = "Resume " + formatTime(video.lastPositionMs) + " / " + formatTime(video.durationMs);
    if (video.watchedTimeMs > 0L) {
      meta += " | Watched " + formatWatchedTime(video.watchedTimeMs);
    }
    return meta;
  }

  private void upsertServerPlayedVideo(ServerVideo video) {
    if (incognitoMode) return;
    AppLog.d(TAG, () -> "Upserting server played video: id=" + video.id
        + ", title=" + video.displayTitle()
        + ", positionMs=" + video.lastPositionMs
        + ", watchedTimeMs=" + video.watchedTimeMs);
    for (int i = 0; i < serverPlayedVideos.size(); i++) {
      if (serverPlayedVideos.get(i).id.equals(video.id)) {
        serverPlayedVideos.remove(i);
        break;
      }
    }
    serverPlayedVideos.add(0, video.copy());
  }

  private void syncCurrentServerProgressIfDue() {
    if (comparingVideos()) return;
    if (incognitoMode) return;
    if (!currentVideoFromServer || currentServerVideo == null || currentVideo == null || player == null) {
      return;
    }
    long now = SystemClock.elapsedRealtime();
    if (now - lastServerHistorySyncElapsedMs < SERVER_HISTORY_SYNC_INTERVAL_MS) {
      return;
    }
    long duration = getKnownDuration();
    long position = Math.max(0L, playbackPositionMs());
    if (duration > 0L && duration - position < 2500L) {
      position = 0L;
    }
    currentServerVideo.lastPositionMs = position;
    currentServerVideo.watchedTimeMs = currentVideo.watchedTimeMs;
    currentServerVideo.projectionMode = projectionMode;
    if (duration > 0L) {
      currentServerVideo.durationMs = duration;
    }
    upsertServerPlayedVideo(currentServerVideo);
    queueServerHistorySync(currentServerVideo, false);
    lastServerHistorySyncElapsedMs = now;
  }

  private void queueServerHistorySync(ServerVideo video, boolean played) {
    if (incognitoMode) return;
    String serverUrl = normalizeServerUrl(settingsPreferences.getString(PREF_SERVER_URL, ""));
    if (serverUrl.length() == 0) {
      AppLog.w(TAG, "Cannot queue server history without a server URL");
      return;
    }
    try {
      JSONObject payload = new JSONObject();
      payload.put("position_ms", video.lastPositionMs);
      payload.put("watched_ms", video.watchedTimeMs);
      payload.put("duration_ms", video.durationMs);
      payload.put("projection_mode", video.projectionMode);
      payload.put("loop_start_ms", video.loopStartMs == C.TIME_UNSET ? JSONObject.NULL : video.loopStartMs);
      payload.put("loop_end_ms", video.loopEndMs == C.TIME_UNSET ? JSONObject.NULL : video.loopEndMs);

      JSONObject pendingItem = new JSONObject();
      pendingItem.put("server_url", serverUrl);
      pendingItem.put("video_id", video.id);
      pendingItem.put("played", played);
      pendingItem.put("token", System.currentTimeMillis() + "-" + System.nanoTime());
      pendingItem.put("payload", payload);
      synchronized (serverHistoryPendingLock) {
        JSONObject pending = loadPendingServerHistory();
        pending.put(video.id, pendingItem);
        settingsPreferences.edit().putString(PREF_SERVER_HISTORY_PENDING, pending.toString()).commit();
      }
      submitPendingServerHistorySync(pendingItem);
    } catch (JSONException e) {
      AppLog.w(TAG, "Could not queue server history update: id=" + video.id, e);
    }
  }

  private void flushPendingServerHistorySyncs() {
    // Incognito sessions must not replay writes left over from earlier, non-private sessions.
    if (incognitoMode) return;
    JSONObject pending;
    synchronized (serverHistoryPendingLock) {
      pending = loadPendingServerHistory();
    }
    JSONArray names = pending.names();
    if (names == null) {
      return;
    }
    for (int i = 0; i < names.length(); i++) {
      JSONObject pendingItem = pending.optJSONObject(names.optString(i));
      if (pendingItem != null) {
        submitPendingServerHistorySync(pendingItem);
      }
    }
  }

  private JSONObject loadPendingServerHistory() {
    try {
      return new JSONObject(settingsPreferences.getString(PREF_SERVER_HISTORY_PENDING, "{}"));
    } catch (JSONException e) {
      AppLog.w(TAG, "Could not parse pending server history; preserving raw preference", e);
      return new JSONObject();
    }
  }

  private void submitPendingServerHistorySync(JSONObject pendingItem) {
    serverHistoryExecutor.execute(() -> {
      String videoId = pendingItem.optString("video_id", "");
      String token = pendingItem.optString("token", "");
      String serverUrl = pendingItem.optString("server_url", "");
      JSONObject payload = pendingItem.optJSONObject("payload");
      if (videoId.length() == 0 || token.length() == 0 || serverUrl.length() == 0 || payload == null) {
        AppLog.w(TAG, "Skipping invalid pending server history item");
        return;
      }
      try {
        String endpoint = serverUrl + "/videos/" + videoId + "/history?played="
            + pendingItem.optBoolean("played", false);
        executeServerHistoryRequest("PUT", endpoint, payload.toString());
        removePendingServerHistorySyncIfCurrent(videoId, token);
      } catch (ServerHistoryHttpException e) {
        if (e.statusCode == HttpURLConnection.HTTP_NOT_FOUND
            || e.statusCode == HttpURLConnection.HTTP_GONE) {
          removePendingServerHistorySyncIfCurrent(videoId, token);
          AppLog.i(TAG, "Discarded obsolete server history sync: id=" + videoId
              + ", status=" + e.statusCode);
        } else {
          AppLog.w(TAG, "Server history sync failed; update remains queued: id=" + videoId, e);
        }
      } catch (IOException e) {
        AppLog.w(TAG, "Server history sync failed; update remains queued: id=" + videoId, e);
      }
    });
  }

  private void removePendingServerHistorySyncIfCurrent(String videoId, String token) {
    synchronized (serverHistoryPendingLock) {
      JSONObject pending = loadPendingServerHistory();
      JSONObject current = pending.optJSONObject(videoId);
      if (current != null && token.equals(current.optString("token", ""))) {
        pending.remove(videoId);
        settingsPreferences.edit().putString(PREF_SERVER_HISTORY_PENDING, pending.toString()).commit();
      }
    }
  }

  private static final class ServerHistoryHttpException extends IOException {
    final int statusCode;

    ServerHistoryHttpException(int statusCode, String responseBody) {
      super("HTTP " + statusCode + (responseBody.length() > 0 ? ": " + responseBody : ""));
      this.statusCode = statusCode;
    }
  }

  private void queueClearServerHistory() {
    String serverUrl = normalizeServerUrl(settingsPreferences.getString(PREF_SERVER_URL, ""));
    if (serverUrl.length() == 0) {
      return;
    }
    serverHistoryExecutor.execute(() -> {
      try {
        executeServerHistoryRequest("DELETE", serverUrl + "/history", null);
      } catch (IOException e) {
        AppLog.w(TAG, "Could not clear server history", e);
        uiHandler.post(() -> setServerDialogStatus("Could not clear server history"));
      }
    });
  }

  private void executeServerHistoryRequest(String method, String endpoint, String body) throws IOException {
    HttpURLConnection connection = (HttpURLConnection) new URL(endpoint).openConnection();
    connection.setRequestMethod(method);
    connection.setConnectTimeout(8000);
    connection.setReadTimeout(15000);
    setServerApiKeyHeader(connection);
    if (body != null) {
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      connection.setDoOutput(true);
      connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
      connection.setFixedLengthStreamingMode(bytes.length);
      try (OutputStream output = connection.getOutputStream()) {
        output.write(bytes);
      }
    }
    int statusCode = connection.getResponseCode();
    InputStream stream = statusCode >= 200 && statusCode < 300
        ? connection.getInputStream()
        : connection.getErrorStream();
    String responseBody = readFully(stream);
    connection.disconnect();
    if (statusCode < 200 || statusCode >= 300) {
      throw new ServerHistoryHttpException(statusCode, responseBody);
    }
  }

  private ServerVideo findServerVideo(List<ServerVideo> videos, String id) {
    for (ServerVideo video : videos) {
      if (video.id.equals(id)) {
        return video;
      }
    }
    return null;
  }

  private boolean hasServerWatchHistory(ServerVideo video) {
    return findServerVideo(serverPlayedVideos, video.id) != null;
  }

  private String latestServerHistoryId() {
    return serverPlayedVideos.isEmpty() ? "" : serverPlayedVideos.get(0).id;
  }

  private static long parseModifiedMillis(String value) {
    if (value == null || value.length() == 0) {
      return 0L;
    }
    try {
      return java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli();
    } catch (RuntimeException e) {
      return 0L;
    }
  }

  private static String formatFileDate(long modifiedMs) {
    if (modifiedMs <= 0L) {
      return "";
    }
    try {
      return java.time.Instant.ofEpochMilli(modifiedMs)
          .atZone(java.time.ZoneId.systemDefault())
          .toLocalDate()
          .toString();
    } catch (RuntimeException e) {
      return "";
    }
  }

  private static String normalizeServerUrl(String value) {
    String url = value == null ? "" : value.trim();
    while (url.endsWith("/")) {
      url = url.substring(0, url.length() - 1);
    }
    if (url.length() == 0) {
      return "";
    }
    if (!url.startsWith("http://") && !url.startsWith("https://")) {
      url = "http://" + url;
    }
    return url;
  }

  private static String localHttpFallbackUrl(String value) {
    if (value != null && value.startsWith("https://")) {
      return "http://" + value.substring("https://".length());
    }
    return "";
  }

  private String getServerApiKey() {
    return settingsPreferences == null ? "" : settingsPreferences.getString(PREF_SERVER_API_KEY, "").trim();
  }

  private void setServerApiKeyHeader(HttpURLConnection connection) {
    String apiKey = getServerApiKey();
    if (apiKey.length() > 0) {
      connection.setRequestProperty("X-API-Key", apiKey);
    }
  }

  private static String readFully(InputStream stream) throws IOException {
    if (stream == null) {
      return "";
    }
    StringBuilder builder = new StringBuilder();
    try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
      char[] buffer = new char[4096];
      int read;
      while ((read = reader.read(buffer)) != -1) {
        builder.append(buffer, 0, read);
      }
    }
    return builder.toString();
  }

  private static String formatBytes(long bytes) {
    if (bytes <= 0L) {
      return "Server stream";
    }
    double value = bytes;
    String[] units = {"B", "KB", "MB", "GB", "TB"};
    int unit = 0;
    while (value >= 1024.0 && unit < units.length - 1) {
      value /= 1024.0;
      unit++;
    }
    return String.format(Locale.US, unit == 0 ? "%.0f\u00A0%s" : "%.1f\u00A0%s", value, units[unit]);
  }

  private static String formatWatchedTime(long millis) {
    long minutes = Math.max(1L, Math.round(millis / 60000.0));
    if (minutes < 60L) {
      return minutes + "m";
    }
    long hours = minutes / 60L;
    long remainder = minutes % 60L;
    return remainder == 0L ? hours + "h" : hours + "h " + remainder + "m";
  }

  private static String joinParts(List<String> parts) {
    StringBuilder builder = new StringBuilder();
    for (String part : parts) {
      if (part == null || part.length() == 0) {
        continue;
      }
      if (builder.length() > 0) {
        builder.append(" - ");
      }
      builder.append(part);
    }
    return builder.toString();
  }

  private String formatPosition(long positionMs, long durationMs) {
    return formatTime(positionMs) + " / " + (durationMs > 0L ? formatTime(durationMs) : "--:--");
  }

  @SuppressLint("DefaultLocale")
  private static String formatTime(long millis) {
    long totalSeconds = Math.max(0L, millis / 1000L);
    long seconds = totalSeconds % 60L;
    long minutes = (totalSeconds / 60L) % 60L;
    long hours = totalSeconds / 3600L;
    if (hours > 0L) {
      return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
    }
    return String.format(Locale.US, "%02d:%02d", minutes, seconds);
  }

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }

  private static float clamp(float value, float min, float max) {
    return Math.max(min, Math.min(max, value));
  }

  private static String formatDegrees(float value) {
    return String.format(Locale.US, "%+.0f deg", value);
  }

  private String currentVideoTitleForLog() {
    if (currentVideo != null) {
      return currentVideo.title;
    }
    if (currentServerVideo != null) {
      return currentServerVideo.displayTitle();
    }
    return "none";
  }

  private static String playbackStateName(int state) {
    switch (state) {
      case Player.STATE_BUFFERING:
        return "BUFFERING";
      case Player.STATE_READY:
        return "READY";
      case Player.STATE_ENDED:
        return "ENDED";
      case Player.STATE_IDLE:
      default:
        return "IDLE";
    }
  }

  private static String playWhenReadyReasonName(int reason) {
    switch (reason) {
      case Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS:
        return "AUDIO_FOCUS_LOSS";
      case Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY:
        return "AUDIO_BECOMING_NOISY";
      case Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE:
        return "REMOTE";
      case Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM:
        return "END_OF_MEDIA_ITEM";
      case Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST:
        return "USER_REQUEST";
      default:
        return "UNKNOWN(" + reason + ")";
    }
  }

  private static String projectionModeName(int mode) {
    switch (mode) {
      case Vr180Renderer.PROJECTION_FISHEYE_VR190:
        return "VR190_FISHEYE";
      case Vr180Renderer.PROJECTION_FISHEYE_VR200:
        return "VR200_FISHEYE";
      case Vr180Renderer.PROJECTION_FLAT_STEREO:
        return "FLAT_STEREO";
      case Vr180Renderer.PROJECTION_EQUIRECT_VR180:
      default:
        return "VR180_EQUIRECT";
    }
  }

  private static String displaySummary(Display display) {
    if (display == null) {
      return "none";
    }
    Display.Mode mode = display.getMode();
    if (mode == null) {
      return "id=" + display.getDisplayId() + ", name=" + display.getName();
    }
    return String.format(Locale.US,
        "id=%d, name=%s, mode=%dx%d@%.0fHz, flags=0x%X",
        display.getDisplayId(),
        display.getName(),
        mode.getPhysicalWidth(),
        mode.getPhysicalHeight(),
        mode.getRefreshRate(),
        display.getFlags());
  }

  private static void installDevelopmentHttpsTrust() {
    if (!BuildConfig.TRUST_ALL_SERVER_CERTS) {
      return;
    }
    try {
      TrustManager[] trustManagers = new TrustManager[]{
          new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
              return new X509Certificate[0];
            }
          }
      };
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, trustManagers, new SecureRandom());
      HttpsURLConnection.setDefaultSSLSocketFactory(context.getSocketFactory());
      HostnameVerifier verifier = (hostname, session) -> true;
      HttpsURLConnection.setDefaultHostnameVerifier(verifier);
    } catch (Exception e) {
      AppLog.w(TAG, "Could not install development HTTPS trust", e);
    }
  }

  private final class ServerVideoAdapter extends RecyclerView.Adapter<ServerVideoAdapter.ServerVideoViewHolder> {
    private final List<ServerVideo> videos = new ArrayList<>();

    ServerVideoAdapter() {
      setHasStableIds(true);
    }

    void setVideos(List<ServerVideo> nextVideos) {
      videos.clear();
      videos.addAll(nextVideos);
      notifyDataSetChanged();
    }

    @Override
    public long getItemId(int position) {
      return videos.get(position).id.hashCode();
    }

    @Override
    public int getItemCount() {
      return videos.size();
    }

    @Override
    public ServerVideoViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
      LinearLayout row = new LinearLayout(MainActivity.this);
      row.setOrientation(LinearLayout.VERTICAL);
      row.setMinimumHeight(dp(132));
      row.setPadding(dp(10), dp(10), dp(10), dp(10));
      row.setLayoutParams(new RecyclerView.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT
      ));

      LinearLayout titleRow = new LinearLayout(MainActivity.this);
      titleRow.setOrientation(LinearLayout.HORIZONTAL);
      titleRow.setGravity(Gravity.CENTER_VERTICAL);
      row.addView(titleRow, new LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT
      ));

      TextView title = new TextView(MainActivity.this);
      title.setTextColor(getColor(R.color.ink));
      title.setTextSize(16);
      title.setMaxLines(Integer.MAX_VALUE);
      titleRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

      MaterialButton flagButton = new MaterialButton(MainActivity.this);
      flagButton.setText("");
      flagButton.setIconPadding(0);
      flagButton.setMinWidth(0);
      flagButton.setMinimumWidth(0);
      flagButton.setPadding(0, 0, 0, 0);
      LinearLayout.LayoutParams flagParams = new LinearLayout.LayoutParams(dp(44), dp(44));
      flagParams.setMargins(dp(8), 0, 0, 0);
      titleRow.addView(flagButton, flagParams);

      LinearLayout detailRow = new LinearLayout(MainActivity.this);
      detailRow.setOrientation(LinearLayout.HORIZONTAL);
      detailRow.setGravity(Gravity.CENTER_VERTICAL);
      LinearLayout.LayoutParams detailParams = new LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT
      );
      detailParams.setMargins(0, dp(8), 0, 0);
      row.addView(detailRow, detailParams);

      ImageView thumbnail = new ImageView(MainActivity.this);
      thumbnail.setBackgroundColor(getColor(R.color.panel_alt));
      thumbnail.setScaleType(ImageView.ScaleType.CENTER_CROP);
      LinearLayout.LayoutParams imageParams = new LinearLayout.LayoutParams(dp(132), dp(76));
      imageParams.setMargins(0, 0, dp(12), 0);
      detailRow.addView(thumbnail, imageParams);

      LinearLayout textColumn = new LinearLayout(MainActivity.this);
      textColumn.setOrientation(LinearLayout.VERTICAL);
      detailRow.addView(textColumn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

      TextView meta = new TextView(MainActivity.this);
      meta.setTextColor(getColor(R.color.muted));
      meta.setTextSize(13);
      meta.setMaxLines(3);
      textColumn.addView(meta);

      return new ServerVideoViewHolder(row, thumbnail, title, meta, flagButton);
    }

    @Override
    public void onBindViewHolder(ServerVideoViewHolder holder, int position) {
      ServerVideo video = videos.get(position);
      holder.itemView.setBackgroundColor(
          currentServerVideo != null && currentServerVideo.id.equals(video.id)
              ? getColor(R.color.panel_alt)
              : getColor(R.color.panel)
      );
      holder.title.setText(video.displayTitle());
      holder.title.setTextColor(hasServerWatchHistory(video) ? getColor(R.color.primary) : getColor(R.color.ink));
      holder.title.setPaintFlags(video.flaggedForDeletion
          ? holder.title.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG
          : holder.title.getPaintFlags() & ~Paint.STRIKE_THRU_TEXT_FLAG);
      holder.meta.setText(formatServerMeta(video));
      holder.flagButton.setIconResource(video.flaggedForDeletion ? R.drawable.ic_replay_10_24 : R.drawable.ic_delete_24);
      holder.flagButton.setContentDescription(video.flaggedForDeletion ? "Undo deletion flag" : "Flag for deletion");
      holder.flagButton.setOnClickListener(v -> toggleServerDeleteFlag(video));
      holder.itemView.setOnClickListener(v -> playServerVideo(video));
      holder.itemView.setOnLongClickListener(v -> {
        new MaterialAlertDialogBuilder(MainActivity.this)
            .setItems(new String[]{"Copy stream URL"}, (dialog, which) -> {
              ClipboardManager clipboard = getSystemService(ClipboardManager.class);
              ClipData clip = ClipData.newPlainText("Stream URL", video.uri.toString());
              PersistableBundle extras = new PersistableBundle();
              extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
              clip.getDescription().setExtras(extras);
              clipboard.setPrimaryClip(clip);
              if (Build.VERSION.SDK_INT < 33) {
                Toast.makeText(MainActivity.this, "Stream URL copied", Toast.LENGTH_SHORT).show();
              }
            })
            .show();
        return true;
      });
      loadThumbnail(video, holder.thumbnail);
    }

    final class ServerVideoViewHolder extends RecyclerView.ViewHolder {
      final ImageView thumbnail;
      final TextView title;
      final TextView meta;
      final MaterialButton flagButton;

      ServerVideoViewHolder(
          View itemView,
          ImageView thumbnail,
          TextView title,
          TextView meta,
          MaterialButton flagButton) {
        super(itemView);
        this.thumbnail = thumbnail;
        this.title = title;
        this.meta = meta;
        this.flagButton = flagButton;
      }
    }
  }

  private static final class ServerListScrollAnchor {
    final String videoId;
    final int fallbackPosition;
    final int offsetPx;

    ServerListScrollAnchor(String videoId, int fallbackPosition, int offsetPx) {
      this.videoId = videoId;
      this.fallbackPosition = fallbackPosition;
      this.offsetPx = offsetPx;
    }
  }

  private static final class ServerVideoLoadResult {
    final String serverUrl;
    final List<ServerVideo> videos;
    final List<ServerVideo> playedVideos;
    final boolean refreshing;
    final long cacheAgeSeconds;

    ServerVideoLoadResult(String serverUrl, List<ServerVideo> videos, List<ServerVideo> playedVideos, boolean refreshing, long cacheAgeSeconds) {
      this.serverUrl = serverUrl;
      this.videos = videos;
      this.playedVideos = playedVideos;
      this.refreshing = refreshing;
      this.cacheAgeSeconds = cacheAgeSeconds;
    }
  }

  static final class ServerVideo {
    final String id;
    final String title;
    final String fileName;
    final String subfolder;
    final Uri uri;
    final String thumbnailUrl;
    final long size;
    long durationMs;
    final long modifiedMs;
    final String fileDate;
    final String searchText;
    boolean flaggedForDeletion;
    long lastPositionMs;
    long watchedTimeMs;
    int projectionMode;
    long loopStartMs;
    long loopEndMs;

    ServerVideo(
        String id,
        String title,
        String fileName,
        String subfolder,
        Uri uri,
        String thumbnailUrl,
        long size,
        long durationMs,
        long modifiedMs,
        String fileDate,
        boolean flaggedForDeletion,
        long lastPositionMs,
        long watchedTimeMs,
        int projectionMode,
        long loopStartMs,
        long loopEndMs) {
      this.id = id;
      this.title = title;
      this.fileName = fileName;
      this.subfolder = subfolder;
      this.uri = uri;
      this.thumbnailUrl = thumbnailUrl;
      this.size = size;
      this.durationMs = durationMs;
      this.modifiedMs = modifiedMs;
      this.fileDate = fileDate.length() == 0 ? formatFileDate(modifiedMs) : fileDate;
      this.searchText = SearchMatcher.normalize(displayTitle() + " " + this.fileDate);
      this.flaggedForDeletion = flaggedForDeletion;
      this.lastPositionMs = lastPositionMs;
      this.watchedTimeMs = watchedTimeMs;
      this.projectionMode = sanitizeProjectionMode(projectionMode);
      this.loopStartMs = loopStartMs;
      this.loopEndMs = loopEndMs;
    }

    String displayTitle() {
      return subfolder.length() == 0 ? fileName : subfolder + " / " + fileName;
    }

    ServerVideo copy() {
      return new ServerVideo(
          id,
          title,
          fileName,
          subfolder,
          uri,
          thumbnailUrl,
          size,
          durationMs,
          modifiedMs,
          fileDate,
          flaggedForDeletion,
          lastPositionMs,
          watchedTimeMs,
          projectionMode,
          loopStartMs,
          loopEndMs
      );
    }
  }
}
