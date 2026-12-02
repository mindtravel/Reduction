import com.mindtravel.reduction.desktop.ProcessCaptureRecording;
import com.mindtravel.reduction.data.files.media.WavEncoder;
import com.mindtravel.reduction.data.files.media.WavPcm;
import com.mindtravel.reduction.plugin.model.adapters.DeepSeekHttp;
import com.mindtravel.reduction.plugin.standard.voice.model.DeepSeekAudioApi;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.Protocol;
import okio.Buffer;
import org.json.JSONObject;

// No device, external provider, or user's library. Timing stops before checking the returned payload.
class AudioBaseline {
    private static final int RATE = 16_000;
    private static final int WARMUP = 8;
    private static final int SAMPLES = 40;
    private static final int CAPTURE_MS = 1000;

    private static void require(boolean ok, String detail) {
        if (!ok) throw new IllegalStateException(detail);
    }

    private static JSONObject distribution(long[] ns) {
        long[] sorted = ns.clone();
        Arrays.sort(sorted);
        JSONObject times = new JSONObject();
        times.put("rawNs", ns);
        for (int percentile : new int[]{50, 90, 95, 100}) {
            int rank = (int) Math.ceil(percentile * sorted.length / 100.0);
            times.put("p" + percentile + "Ms", sorted[rank-1] / 1e6);
        }
        return times;
    }

    private static WavPcm samples(byte[] wav) {
        WavPcm decoded = WavPcm.Companion.parse(wav, false);
        require(decoded.getChannels() == 1 && decoded.getSampleRate() == RATE, "Unexpected WAV format");
        return decoded;
    }

    private static JSONObject capture() throws Exception {
        long[] readyNs = new long[SAMPLES], releaseNs = new long[SAMPLES];
        byte[] expected = SyntheticAudioSource.pcm(CAPTURE_MS);
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        String java = Path.of(System.getProperty("java.home"), "bin", executable).toString();
        ProcessBuilder child = new ProcessBuilder(java, "-Xms16m", "-Xmx64m", "-cp",
            Path.of(AudioBaseline.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(),
            "SyntheticAudioSource", String.valueOf(CAPTURE_MS));
        child.redirectError(ProcessBuilder.Redirect.INHERIT);
        for (int i = -WARMUP; i < SAMPLES; i++) {
            long start = System.nanoTime();
            Process process = child.start();
            try {
                ProcessCaptureRecording recording = new ProcessCaptureRecording(process);
                require(recording.awaitReady(), "Recorder did not produce PCM while its pipe was open");
                long ready = System.nanoTime();
                byte[] wav = recording.release();
                long end = System.nanoTime();
                require(process.exitValue() == 0, "Recorder did not exit cleanly");
                require(wav != null && Arrays.equals(samples(wav).getData(), expected), "Captured samples differ");
                if (i >= 0) {
                    readyNs[i] = ready - start;
                    releaseNs[i] = end - ready;
                }
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                    require(process.waitFor(5, TimeUnit.SECONDS), "Recorder fixture did not exit");
                }
            }
        }
        return new JSONObject().put("durationMs", CAPTURE_MS)
            .put("syntheticJvmStartToFirstPcm", distribution(readyNs))
            .put("releaseToWavWithChildExited", distribution(releaseNs));
    }

    private static JSONObject recognition(int durationMs) {
        byte[] original = SyntheticAudioSource.pcm(durationMs);
        int expectedParts = (durationMs + 119_999) / 120_000;
        List<Buffer> uploads = new ArrayList<>();
        // Consume the production audio part in memory and supply a fixed transcript. Never proceed to a socket.
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            Request req = chain.request();
            require(req.url().encodedPath().equals("/v1/tools/asr"), "Unexpected request");
            MultipartBody body = (MultipartBody) req.body();
            require(body.size() == 1, "Expected one audio part");
            Buffer block = new Buffer();
            body.part(0).body().writeTo(block);
            uploads.add(block);
            String json = new JSONObject().put("text", "part" + uploads.size()).toString();
            return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(ResponseBody.create(json, MediaType.get("application/json"))).build();
        }).build();
        DeepSeekAudioApi asr = new DeepSeekAudioApi(new DeepSeekHttp(client, "http://127.0.0.1", false));
        long[] encodeNs = new long[SAMPLES], recognizeNs = new long[SAMPLES];
        String expectedText = expectedParts == 1 ? "part1" : "part1 part2";
        for (int i = -WARMUP; i < SAMPLES; i++) {
            uploads.clear();
            long start = System.nanoTime();
            byte[] wav = WavEncoder.INSTANCE.pcm16ToWav(original, RATE);
            long encoded = System.nanoTime();
            String text = asr.transcribe("fixture", wav);
            long end = System.nanoTime();
            require(expectedText.equals(text) && uploads.size() == expectedParts, "Unexpected transcript or request count");
            int from = 0;
            for (Buffer buffer : uploads) {
                WavPcm part = samples(buffer.readByteArray());
                byte[] data = part.getData();
                int to = from + data.length;
                require(part.getFrames() > 0 && part.getFrames() <= RATE * 120, "Part outside provider duration limit");
                require(to <= original.length && Arrays.equals(original, from, to, data, 0, data.length), "Audio changed");
                from = to;
            }
            require(from == original.length, "Incomplete audio");
            if (i >= 0) {
                encodeNs[i] = encoded - start;
                recognizeNs[i] = end - encoded;
            }
        }
        return new JSONObject().put("durationMs", durationMs).put("pcmBytes", original.length)
            .put("requests", expectedParts).put("pcmToWav", distribution(encodeNs))
            .put("wavToInMemoryAsrReply", distribution(recognizeNs));
    }

    public static void main(String[] args) throws Exception {
        JSONObject report = new JSONObject().put("utc", java.time.Instant.now().toString())
            .put("jvm", System.getProperty("java.runtime.version"))
            .put("warmupPerCase", WARMUP).put("samplesPerCase", SAMPLES).put("sampleRateHz", RATE)
            .put("transport", "Synthetic recorder child and local OkHttp interceptor; no microphone, network, ASR model or playback.");
        report.put("capture", capture());
        report.put("recognition", List.of(recognition(5_000), recognition(127_860)));
        System.out.println(report);
    }
}

// The timed child loads only the JDK and this synthetic source.
class SyntheticAudioSource {
    // 100 ms of digital silence per second, otherwise a deterministic triangle waveform.
    static byte[] pcm(int durationMs) {
        byte[] data = new byte[(int) ((long) WAV_RATE * durationMs / 1000) * 2];
        for (int i = 0; i < data.length / 2; i++) {
            int sample = i % WAV_RATE < WAV_RATE / 10 ? 0 : 320 * (20 - Math.abs(i % 80 - 40));
            data[2*i] = (byte) sample;
            data[2*i+1] = (byte) (sample >> 8);
        }
        return data;
    }

    private static final int WAV_RATE = 16_000;

    public static void main(String[] args) throws Exception {
        System.out.write(pcm(Integer.parseInt(args[0])));
        System.out.flush();
        System.in.read(); // Production release closes this owner pipe.
    }
}
