/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.automix;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Locale;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * Prototype: separates the start of a song into drums, bass, other and vocals with HT-Demucs
 * on the device, to measure whether stem mixing is practical. Reports the time, the real-time
 * factor and the peak memory, and saves the stems as WAV files to Music/MorpheAutoMix.
 * <p>
 * The model is the MIT licensed HT-Demucs ONNX export with the STFT inside the graph,
 * downloaded once (304 MB) and verified by its SHA-256.
 */
public final class StemSeparationTest {
    private static final String MODEL_URL =
            "https://huggingface.co/soniqo/HTDemucs-Android/resolve/main/htdemucs.onnx";
    private static final String MODEL_SHA256 =
            "d2b401f322558cd57d67a752ed7be3fa55178a0626011eda8ac7bb74e17280c0";
    private static final long MODEL_BYTES = 304_321_552L;
    private static final String[] STEMS = {"drums", "bass", "other", "vocals"};

    private static final int MODEL_RATE = 44_100;
    private static final int DEFAULT_SEGMENT = 343_980;
    private static final double CLIP_SECONDS = 30;
    private static final double OVERLAP = 0.25;

    private static volatile boolean ranThisProcess;

    private StemSeparationTest() {
    }

    private static void report(String message) {
        Logger.printInfo(() -> "AutoMix stems: " + message);
        Utils.runOnMainThread(() -> Utils.showToastLong("AutoMix stems: " + message));
    }

    public static boolean hasRun() {
        return ranThisProcess;
    }

    /**
     * Runs once per app process, on the analysis thread, with the downloaded audio of a song.
     *
     * @param unmetered If the model may be downloaded now.
     */
    public static void runOnce(File audio, String videoId, boolean unmetered) {
        if (ranThisProcess) return;
        final Context context = Utils.getContext();
        if (context != null && !unmetered
                && new File(new File(context.getFilesDir(), "automix"), "htdemucs.onnx").length() != MODEL_BYTES) {
            report("connect to Wi-Fi, or turn on \"Analyze ahead on mobile data\", to download the model (304 MB)");
            return;
        }
        ranThisProcess = true;
        try {
            run(audio, videoId);
        } catch (Throwable ex) {
            Logger.printInfo(() -> "AutoMix stems failure", ex instanceof Exception ? (Exception) ex : new Exception(ex));
            report("failed: " + ex);
        }
    }

    private static void run(File audio, String videoId) throws Exception {
        final Context context = Utils.getContext();
        if (context == null) return;

        final OrtEnvironment environment;
        try {
            environment = OrtEnvironment.getEnvironment();
        } catch (Throwable ex) {
            report("ONNX Runtime is not in this APK: " + ex.getMessage());
            return;
        }

        final File model = new File(new File(context.getFilesDir(), "automix"), "htdemucs.onnx");
        if (model.length() != MODEL_BYTES) {
            report("downloading the model (304 MB), this takes a while");
            downloadModel(model);
            report("model downloaded");
        }

        final long peakBefore = peakMemoryKb();
        final long decodeStart = System.currentTimeMillis();
        final int[] sourceRate = new int[1];
        final float[][] source = decodeStart(audio, CLIP_SECONDS, sourceRate);
        if (source == null) {
            report("could not decode the song");
            return;
        }
        final float[][] mix = resample(source, sourceRate[0], MODEL_RATE);
        final long decodeMs = System.currentTimeMillis() - decodeStart;
        final int frames = mix[0].length;

        // Demucs normalizes the mix by the mean and deviation of its mono sum.
        double sum = 0, sumOfSquares = 0;
        for (int i = 0; i < frames; i++) {
            final double mono = (mix[0][i] + mix[1][i]) / 2;
            sum += mono;
            sumOfSquares += mono * mono;
        }
        final float mean = (float) (sum / frames);
        final float std = (float) Math.sqrt(Math.max(1e-10, sumOfSquares / frames - mean * mean));

        final long loadStart = System.currentTimeMillis();
        final OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        final int threads = Math.max(2, Math.min(6, Runtime.getRuntime().availableProcessors() - 2));
        options.setIntraOpNumThreads(threads);
        String provider = "CPU";
        try {
            options.addXnnpack(Collections.singletonMap("intra_op_num_threads", String.valueOf(threads)));
            provider = "XNNPACK";
        } catch (Exception ex) {
            Logger.printInfo(() -> "AutoMix stems: XNNPACK not available", ex);
        }

        float[][][] stems;
        final long loadMs;
        final long inferMs;
        int segments = 0;
        try (OrtSession session = environment.createSession(model.getAbsolutePath(), options)) {
            loadMs = System.currentTimeMillis() - loadStart;

            final String inputName = session.getInputNames().iterator().next();
            final NodeInfo inputInfo = session.getInputInfo().get(inputName);
            int segment = DEFAULT_SEGMENT;
            if (inputInfo != null && inputInfo.getInfo() instanceof TensorInfo) {
                final long[] shape = ((TensorInfo) inputInfo.getInfo()).getShape();
                if (shape.length == 3 && shape[2] > 0) segment = (int) shape[2];
            }

            stems = new float[STEMS.length][2][frames];
            final float[] weightSum = new float[frames];
            final float[] weight = new float[segment];
            for (int i = 0; i < segment; i++) {
                weight[i] = Math.min(i + 1, segment - i);
            }
            final int stride = (int) (segment * (1 - OVERLAP));
            final float[] input = new float[2 * segment];

            final long inferStart = System.currentTimeMillis();
            for (int offset = 0; offset < frames; offset += stride) {
                final int length = Math.min(segment, frames - offset);
                java.util.Arrays.fill(input, 0);
                for (int c = 0; c < 2; c++) {
                    for (int i = 0; i < length; i++) {
                        input[c * segment + i] = (mix[c][offset + i] - mean) / std;
                    }
                }
                try (OnnxTensor tensor = OnnxTensor.createTensor(environment, FloatBuffer.wrap(input),
                        new long[]{1, 2, segment});
                     OrtSession.Result result = session.run(Collections.singletonMap(inputName, tensor))) {
                    final FloatBuffer output = ((OnnxTensor) result.get(0)).getFloatBuffer();
                    // [1, stems, 2, segment]
                    for (int s = 0; s < STEMS.length; s++) {
                        for (int c = 0; c < 2; c++) {
                            final int base = (s * 2 + c) * segment;
                            for (int i = 0; i < length; i++) {
                                stems[s][c][offset + i] += weight[i] * output.get(base + i);
                            }
                        }
                    }
                }
                for (int i = 0; i < length; i++) weightSum[offset + i] += weight[i];
                segments++;
                if (offset + segment >= frames) break;
            }
            inferMs = System.currentTimeMillis() - inferStart;

            for (float[][] stem : stems) {
                for (float[] channel : stem) {
                    for (int i = 0; i < frames; i++) {
                        channel[i] = channel[i] / Math.max(1e-6f, weightSum[i]) * std + mean;
                    }
                }
            }
        }

        final long peakAfter = peakMemoryKb();
        final double seconds = frames / (double) MODEL_RATE;
        final String result = String.format(Locale.US,
                "%.0fs of audio in %.1fs (%.2fx real time) on %s with %d threads, %d segments, "
                        + "model load %.1fs, decode %.1fs, peak memory %d MB (was %d MB)",
                seconds, inferMs / 1000.0, inferMs / 1000.0 / seconds, provider, threads, segments,
                loadMs / 1000.0, decodeMs / 1000.0, peakAfter / 1024, peakBefore / 1024);
        report(result);

        final String prefix = videoId + "_";
        saveWav(context, prefix + "mix.wav", mix);
        for (int s = 0; s < STEMS.length; s++) saveWav(context, prefix + STEMS[s] + ".wav", stems[s]);
        report("saved the stems to Music/MorpheAutoMix");
    }

    /**
     * Peak resident memory of the app process, VmHWM.
     */
    private static long peakMemoryKb() {
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/status"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("VmHWM:")) {
                    return Long.parseLong(line.replaceAll("[^0-9]", ""));
                }
            }
        } catch (Exception ignored) {
            // Not readable.
        }
        return -1;
    }

    private static void downloadModel(File destination) throws Exception {
        //noinspection ResultOfMethodCallIgnored
        destination.getParentFile().mkdirs();
        final File partial = new File(destination.getPath() + ".part");
        final HttpURLConnection connection = (HttpURLConnection) new URL(MODEL_URL).openConnection();
        connection.setConnectTimeout(20_000);
        connection.setReadTimeout(60_000);
        connection.setInstanceFollowRedirects(true);
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = connection.getInputStream();
             OutputStream output = new FileOutputStream(partial)) {
            final byte[] buffer = new byte[256 * 1024];
            long total = 0;
            int lastPercent = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
                digest.update(buffer, 0, read);
                total += read;
                final int percent = (int) (total * 100 / MODEL_BYTES);
                if (percent >= lastPercent + 10) {
                    lastPercent = percent;
                    final int logged = percent;
                    Logger.printInfo(() -> "AutoMix stems: model download " + logged + "%");
                }
            }
        } finally {
            connection.disconnect();
        }

        final StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format(Locale.US, "%02x", b));
        if (!MODEL_SHA256.equals(hex.toString())) {
            //noinspection ResultOfMethodCallIgnored
            partial.delete();
            throw new IllegalStateException("Model checksum mismatch: " + hex);
        }
        if (!partial.renameTo(destination)) throw new IllegalStateException("Could not store the model");
    }

    /**
     * Decodes the first seconds of the file to planar stereo floats.
     */
    @Nullable
    private static float[][] decodeStart(File file, double seconds, int[] rateOut) throws Exception {
        final MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(file.getAbsolutePath());
            MediaFormat inputFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                final MediaFormat format = extractor.getTrackFormat(i);
                final String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    extractor.selectTrack(i);
                    inputFormat = format;
                    break;
                }
            }
            if (inputFormat == null) return null;

            codec = MediaCodec.createDecoderByType(inputFormat.getString(MediaFormat.KEY_MIME));
            codec.configure(inputFormat, null, null, 0);
            codec.start();

            int rate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            int encoding = AudioFormat.ENCODING_PCM_16BIT;
            int capacity = (int) (seconds * rate);
            float[][] out = new float[2][capacity];
            int frames = 0;

            final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            while (frames < capacity) {
                if (!inputDone) {
                    final int inputIndex = codec.dequeueInputBuffer(10_000);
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
                final int outputIndex = codec.dequeueOutputBuffer(info, 10_000);
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    final MediaFormat format = codec.getOutputFormat();
                    rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        encoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    }
                    if (capacity != (int) (seconds * rate)) {
                        capacity = (int) (seconds * rate);
                        out = new float[2][capacity];
                        frames = 0;
                    }
                } else if (outputIndex >= 0) {
                    final ByteBuffer output = codec.getOutputBuffer(outputIndex);
                    if (output != null && info.size > 0) {
                        output.order(ByteOrder.nativeOrder());
                        final boolean pcm16 = encoding == AudioFormat.ENCODING_PCM_16BIT;
                        final int bytesPerSample = pcm16 ? 2 : 4;
                        final int frameBytes = bytesPerSample * channels;
                        for (int i = info.offset; i + frameBytes <= info.offset + info.size && frames < capacity; i += frameBytes) {
                            for (int c = 0; c < 2; c++) {
                                final int index = i + Math.min(c, channels - 1) * bytesPerSample;
                                out[c][frames] = pcm16 ? output.getShort(index) / 32768f : output.getFloat(index);
                            }
                            frames++;
                        }
                    }
                    codec.releaseOutputBuffer(outputIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            rateOut[0] = rate;
            if (frames < capacity) {
                out[0] = java.util.Arrays.copyOf(out[0], frames);
                out[1] = java.util.Arrays.copyOf(out[1], frames);
            }
            return out;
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

    /**
     * Windowed sinc resampling, 32 zero crossings with a Blackman window.
     */
    static float[][] resample(float[][] input, int fromRate, int toRate) {
        if (fromRate == toRate) return input;
        final int zeroCrossings = 32;
        final double ratio = (double) toRate / fromRate;
        final double cutoff = Math.min(1.0, ratio) * 0.97;
        final int outFrames = (int) Math.floor(input[0].length * ratio);
        final float[][] output = new float[2][outFrames];
        for (int i = 0; i < outFrames; i++) {
            final double center = i / ratio;
            final int first = (int) Math.ceil(center - zeroCrossings / cutoff);
            final int last = (int) Math.floor(center + zeroCrossings / cutoff);
            double left = 0, right = 0;
            for (int j = Math.max(0, first); j <= last && j < input[0].length; j++) {
                final double x = (j - center) * cutoff;
                final double sinc = x == 0 ? 1 : Math.sin(Math.PI * x) / (Math.PI * x);
                final double position = (x / zeroCrossings + 1) / 2;
                final double window = 0.42 - 0.5 * Math.cos(2 * Math.PI * position)
                        + 0.08 * Math.cos(4 * Math.PI * position);
                final double tap = sinc * window * cutoff;
                left += input[0][j] * tap;
                right += input[1][j] * tap;
            }
            output[0][i] = (float) left;
            output[1][i] = (float) right;
        }
        return output;
    }

    private static void saveWav(Context context, String name, float[][] audio) throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        final ContentResolver resolver = context.getContentResolver();
        final ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "audio/x-wav");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Music/MorpheAutoMix");
        final Uri uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IllegalStateException("Could not create " + name);

        final int frames = audio[0].length;
        final int dataBytes = frames * 4;
        final ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes()).putInt(36 + dataBytes).put("WAVE".getBytes())
                .put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 2)
                .putInt(MODEL_RATE).putInt(MODEL_RATE * 4).putShort((short) 4).putShort((short) 16)
                .put("data".getBytes()).putInt(dataBytes);
        try (OutputStream output = resolver.openOutputStream(uri)) {
            if (output == null) throw new IllegalStateException("Could not write " + name);
            output.write(header.array());
            final ByteBuffer chunk = ByteBuffer.allocate(4096 * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < frames; i++) {
                for (int c = 0; c < 2; c++) {
                    chunk.putShort((short) Math.max(-32768, Math.min(32767, Math.round(audio[c][i] * 32767f))));
                }
                if (!chunk.hasRemaining()) {
                    output.write(chunk.array(), 0, chunk.position());
                    chunk.clear();
                }
            }
            output.write(chunk.array(), 0, chunk.position());
        }
    }
}
