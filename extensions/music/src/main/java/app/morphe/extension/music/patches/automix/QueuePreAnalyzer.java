/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.automix;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.ConnectivityManager;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.HttpURLConnection;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import app.morphe.extension.music.patches.spoof.SpoofVideoStreamsPatch;
import app.morphe.extension.music.settings.Settings;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.innertube.PlayerResponseOuterClass.Format;
import app.morphe.extension.shared.innertube.PlayerResponseOuterClass.PlayerResponse;
import app.morphe.extension.shared.requests.Requester;
import app.morphe.extension.shared.spoof.requests.StreamingDataRequest;

/**
 * Analyzes the next songs of the queue before they play, so AutoMix knows their tempo and
 * ending the first time they play.
 * <p>
 * The audio is fetched the way the Downloads patch fetches it, in its lowest bitrate,
 * decoded with the platform decoder and analyzed with the same code as the playing audio.
 * The file is deleted right after. About 1 to 2 MB of data per song.
 */
public final class QueuePreAnalyzer {

    /**
     * How many songs after the current one are analyzed ahead.
     */
    private static final int LOOKAHEAD = 2;
    private static final int MAX_ATTEMPTS_REMEMBERED = 300;
    private static final long MAX_FILE_BYTES = 25L * 1024 * 1024;
    private static final int RANGE_BYTES = 1024 * 1024;
    private static final int TIMEOUT_MS = 15_000;
    private static final long DECODE_TIMEOUT_US = 10_000;
    /**
     * Lower bitrates sound worse, but the analysis only needs the loudness and the kick.
     */
    private static final int MIN_BITRATE = 40_000;
    private static final String USER_AGENT =
            "com.google.android.youtube/19.47.53 (Linux; U; Android 14) gzip";
    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{11}");

    private static final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "MorpheAutoMixPreAnalysis");
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    /**
     * Each song is tried once per app process, also when it fails.
     */
    private static final Set<String> attempted = Collections.synchronizedSet(new LinkedHashSet<>());
    /**
     * The getter of the video id, per queue item class.
     */
    private static final Map<Class<?>, Method> videoIdGetters = new ConcurrentHashMap<>();

    @Nullable
    private static volatile String lastCurrentVideoId;
    @Nullable
    private static volatile String lastNextVideoId;

    private QueuePreAnalyzer() {
    }

    /**
     * @return The song after the current one in the last queue window, or null if unknown.
     */
    @Nullable
    public static String nextVideoId(String currentVideoId) {
        return currentVideoId.equals(lastCurrentVideoId) ? lastNextVideoId : null;
    }

    /**
     * Main thread. Called with the window of the queue the app shows to media controllers.
     */
    public static void onQueueWindow(@Nullable List<?> items, String currentVideoId, boolean verbose) {
        if (items == null || items.isEmpty()) return;

        final List<String> ids = new ArrayList<>(items.size());
        for (Object item : items) {
            ids.add(item == null ? null : videoIdOf(item, items, currentVideoId));
        }

        int current = ids.indexOf(currentVideoId);
        final List<String> upcoming = new ArrayList<>(LOOKAHEAD);
        for (int i = current + 1; i < ids.size() && upcoming.size() < LOOKAHEAD; i++) {
            final String id = ids.get(i);
            if (id != null && !id.equals(currentVideoId)) upcoming.add(id);
        }
        if (current >= 0) {
            lastCurrentVideoId = currentVideoId;
            lastNextVideoId = upcoming.isEmpty() ? null : upcoming.get(0);
        }
        if (verbose) {
            Logger.printInfo(() -> "AutoMix queue: current=" + currentVideoId + " window=" + ids + " upcoming=" + upcoming);
        }

        // The next song first, then the current one, whose beat grid the mix out of it needs.
        final List<String> toAnalyze = new ArrayList<>(upcoming);
        if (current >= 0) toAnalyze.add(Math.min(1, toAnalyze.size()), currentVideoId);
        for (String id : toAnalyze) {
            if (!attempted.add(id)) continue;
            if (attempted.size() > MAX_ATTEMPTS_REMEMBERED) {
                synchronized (attempted) {
                    attempted.remove(attempted.iterator().next());
                }
            }
            worker.execute(() -> analyze(id, verbose));
        }
    }

    /**
     * The queue items are obfuscated app classes, so the getter is found by its result:
     * a public String getter that returns the current video id for the current item.
     */
    @Nullable
    private static String videoIdOf(Object item, List<?> window, String currentVideoId) {
        final Class<?> type = item.getClass();
        Method getter = videoIdGetters.get(type);
        if (getter == null) {
            getter = findVideoIdGetter(type, window, currentVideoId);
            if (getter == null) return null;
            videoIdGetters.put(type, getter);
        }
        try {
            final Object value = getter.invoke(item);
            return value instanceof String && VIDEO_ID.matcher((String) value).matches() ? (String) value : null;
        } catch (Exception ex) {
            return null;
        }
    }

    @Nullable
    private static Method findVideoIdGetter(Class<?> type, List<?> window, String currentVideoId) {
        Method best = null;
        int bestScore = 0;
        for (Method method : type.getMethods()) {
            if (method.getParameterTypes().length != 0
                    || method.getReturnType() != String.class
                    || Modifier.isStatic(method.getModifiers())
                    || method.getDeclaringClass() == Object.class) {
                continue;
            }
            int ids = 0;
            boolean matchesCurrent = false;
            final Set<String> distinct = new LinkedHashSet<>();
            for (Object item : window) {
                if (item == null || item.getClass() != type) continue;
                try {
                    final Object value = method.invoke(item);
                    if (value instanceof String && VIDEO_ID.matcher((String) value).matches()) {
                        ids++;
                        distinct.add((String) value);
                        if (value.equals(currentVideoId)) matchesCurrent = true;
                    }
                } catch (Exception ignored) {
                    // Not a plain getter.
                }
            }
            // The id differs per item, unlike a playlist id.
            if (!matchesCurrent || distinct.size() < Math.min(2, ids)) continue;
            if (ids > bestScore) {
                bestScore = ids;
                best = method;
            }
        }
        final Method found = best;
        Logger.printInfo(() -> "AutoMix queue: video id getter of " + type.getName() + " = "
                + (found == null ? "not found" : found.getName()));
        return best;
    }

    private static boolean networkAllowed() {
        return Settings.AUTOMIX_PREANALYZE_MOBILE_DATA.get() || isUnmetered();
    }

    private static boolean isUnmetered() {
        final Context context = Utils.getContext();
        final ConnectivityManager manager = context == null ? null
                : (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        return manager != null && !manager.isActiveNetworkMetered();
    }

    private static void analyze(String videoId, boolean verbose) {
        final SongFeatures known = FeatureCache.get(videoId);
        final boolean stemTest = Settings.AUTOMIX_STEM_TEST.get() && !StemSeparationTest.hasRun();
        // Songs analyzed before the loudness and vocals were learned are analyzed again.
        if (!stemTest && known != null && known.decoded && known.bpm > 0 && known.downbeatMs >= 0
                && !Double.isNaN(known.loudnessDb)) return;
        if (!networkAllowed()) {
            // Tried again on the next queue update, maybe on Wi-Fi.
            attempted.remove(videoId);
            return;
        }

        File file = null;
        final long started = System.currentTimeMillis();
        try {
            final StreamingDataRequest request = StreamingDataRequest.fetchRequestForDownload(videoId,
                    SpoofVideoStreamsPatch.getAvailableClients(),
                    Settings.SPOOF_VIDEO_STREAMS_CLIENT_TYPE.get());
            final StreamingDataRequest.StreamData stream = request.getStream();
            if (stream == null) {
                Logger.printInfo(() -> "AutoMix pre-analysis: no stream for " + videoId);
                return;
            }
            final PlayerResponse response = PlayerResponse.parseFrom(stream.streamingData());
            // The stem test listens to the result, so it separates the best audio.
            final Format format = pickFormat(response.getStreamingData().getAdaptiveFormatsList(), stemTest);
            if (format == null) {
                Logger.printInfo(() -> "AutoMix pre-analysis: no audio url for " + videoId);
                return;
            }
            long durationMs = format.getApproxDurationMs();
            if (durationMs <= 0) durationMs = response.getVideoDetails().getLengthSeconds() * 1000L;
            if (durationMs <= 0) return;

            final Context context = Utils.getContext();
            if (context == null) return;
            file = new File(context.getCacheDir(), "morphe_automix_" + videoId + ".tmp");
            download(format.getUrl(), format.getContentLength(), file);

            final SongAnalysis analysis = new SongAnalysis(true);
            final KeyAnalyzer[] key = new KeyAnalyzer[1];
            final VocalDetector[] vocals = new VocalDetector[1];
            if (!decodeInto(file, analysis, key, vocals)) {
                Logger.printInfo(() -> "AutoMix pre-analysis: could not decode " + videoId);
                return;
            }
            final double[] keyResult = key[0] == null ? null : key[0].result();
            if (keyResult != null) analysis.setKey((int) keyResult[0], keyResult[1]);
            if (vocals[0] != null) analysis.setVocals(vocals[0].result((int) (durationMs / 1000)));
            analysis.setDecodedTimeline(videoId, durationMs);
            final SongFeatures features = analysis.computeFeatures(System.currentTimeMillis() / 1000);
            if (features == null) return;
            FeatureCache.put(videoId, features);

            final long tookMs = System.currentTimeMillis() - started;
            final long bytes = file.length();
            Logger.printInfo(() -> String.format(java.util.Locale.US,
                    "AutoMix pre-analysis: %s took %d ms, %d KB at %d kbps",
                    videoId, tookMs, bytes / 1024, format.getBitrate() / 1000));
            if (verbose) {
                Utils.runOnMainThread(() -> Utils.showToastShort("AutoMix: pre-analyzed next song, " + features));
            }
            // The model download follows the mobile data setting of the analysis ahead.
            if (stemTest) StemSeparationTest.runOnce(file, videoId,
                    isUnmetered() || Settings.AUTOMIX_PREANALYZE_MOBILE_DATA.get());
        } catch (Exception ex) {
            Logger.printInfo(() -> "AutoMix pre-analysis failure: " + videoId, ex);
        } finally {
            if (file != null && file.exists() && !file.delete()) {
                Logger.printInfo(() -> "AutoMix pre-analysis: could not delete the temporary file");
            }
        }
    }

    /**
     * The smallest audio format that is still good enough to analyze.
     */
    @Nullable
    private static Format pickFormat(List<Format> formats, boolean best) {
        final List<Format> audio = new ArrayList<>();
        for (Format format : formats) {
            if (format.getMimeType().startsWith("audio/") && !format.getUrl().isEmpty()) audio.add(format);
        }
        if (audio.isEmpty()) return null;
        audio.sort(Comparator.comparingInt(Format::getBitrate));
        if (best) return audio.get(audio.size() - 1);
        for (Format format : audio) {
            if (format.getBitrate() >= MIN_BITRATE) return format;
        }
        return audio.get(audio.size() - 1);
    }

    private static HttpURLConnection open(String url, long start, long end) throws Exception {
        final HttpURLConnection connection = Requester.openConnection(url);
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", USER_AGENT);
        connection.setRequestProperty("Referer", "https://music.youtube.com/");
        if (end >= start) connection.setRequestProperty("Range", "bytes=" + start + "-" + end);
        return connection;
    }

    /**
     * In ranges, since the stream servers throttle long single requests.
     */
    private static void download(String url, long contentLength, File destination) throws Exception {
        if (contentLength > MAX_FILE_BYTES) throw new IllegalStateException("Audio too large: " + contentLength);

        try (FileOutputStream output = new FileOutputStream(destination)) {
            final byte[] buffer = new byte[64 * 1024];
            if (contentLength <= 0) {
                final HttpURLConnection connection = open(url, 0, -1);
                try (InputStream input = connection.getInputStream()) {
                    long total = 0;
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        output.write(buffer, 0, read);
                        total += read;
                        if (total > MAX_FILE_BYTES) throw new IllegalStateException("Audio too large");
                    }
                } finally {
                    connection.disconnect();
                }
                return;
            }

            long position = 0;
            while (position < contentLength) {
                final long end = Math.min(contentLength, position + RANGE_BYTES) - 1;
                final HttpURLConnection connection = open(url, position, end);
                try {
                    final int code = connection.getResponseCode();
                    if (code != HttpURLConnection.HTTP_PARTIAL && code != HttpURLConnection.HTTP_OK) {
                        throw new IllegalStateException("HTTP " + code);
                    }
                    try (InputStream input = connection.getInputStream()) {
                        final long before = position;
                        int read;
                        while ((read = input.read(buffer)) != -1) {
                            output.write(buffer, 0, read);
                            position += read;
                        }
                        if (position == before) throw new IllegalStateException("Empty range at " + position);
                    }
                } finally {
                    connection.disconnect();
                }
            }
        }
    }

    private static PcmFeed newFeed(MediaFormat format, KeyAnalyzer[] keyOut, VocalDetector[] vocalsOut) {
        final int sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        final PcmFeed feed = new PcmFeed(sampleRate, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
        keyOut[0] = new KeyAnalyzer(sampleRate);
        feed.keyAnalyzer = keyOut[0];
        vocalsOut[0] = new VocalDetector(sampleRate);
        feed.vocalDetector = vocalsOut[0];
        return feed;
    }

    /**
     * Decodes the whole file into the analysis.
     *
     * @return If the file had an audio track that decoded to the end.
     */
    private static boolean decodeInto(File file, SongAnalysis analysis, KeyAnalyzer[] keyOut,
                                      VocalDetector[] vocalsOut) throws Exception {
        final MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(file.getAbsolutePath());
            int trackIndex = -1;
            MediaFormat inputFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                final MediaFormat format = extractor.getTrackFormat(i);
                final String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    inputFormat = format;
                    break;
                }
            }
            if (trackIndex < 0) return false;
            extractor.selectTrack(trackIndex);

            codec = MediaCodec.createDecoderByType(inputFormat.getString(MediaFormat.KEY_MIME));
            codec.configure(inputFormat, null, null, 0);
            codec.start();

            final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            PcmFeed feed = null;
            int encoding = AudioFormat.ENCODING_PCM_16BIT;
            boolean inputDone = false;
            while (true) {
                if (!inputDone) {
                    final int inputIndex = codec.dequeueInputBuffer(DECODE_TIMEOUT_US);
                    if (inputIndex >= 0) {
                        final ByteBuffer input = codec.getInputBuffer(inputIndex);
                        final int size = input == null ? -1 : extractor.readSampleData(input, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }

                final int outputIndex = codec.dequeueOutputBuffer(info, DECODE_TIMEOUT_US);
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    final MediaFormat outputFormat = codec.getOutputFormat();
                    if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        encoding = outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    }
                    if (!PcmFeed.isSupported(encoding)) return false;
                    if (feed == null) feed = newFeed(outputFormat, keyOut, vocalsOut);
                } else if (outputIndex >= 0) {
                    final ByteBuffer output = codec.getOutputBuffer(outputIndex);
                    if (output != null && info.size > 0) {
                        if (feed == null) feed = newFeed(codec.getOutputFormat(), keyOut, vocalsOut);
                        output.position(info.offset);
                        output.limit(info.offset + info.size);
                        feed.feed(output.order(java.nio.ByteOrder.nativeOrder()), encoding, analysis, null);
                    }
                    codec.releaseOutputBuffer(outputIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return feed != null;
                }
            }
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Exception ignored) {
                    // Not started.
                }
                codec.release();
            }
            extractor.release();
        }
    }
}
